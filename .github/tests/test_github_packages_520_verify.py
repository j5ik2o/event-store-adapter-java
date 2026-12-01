"""Offline tests for v5.2.0 GitHub Packages fetch, POM, Gradle, and workflow verification."""

import hashlib
import http.server
import importlib.util
import json
import shutil
import tempfile
import threading
import unittest
from pathlib import Path

from release_test_support import GITHUB, WORKFLOWS, job, run_blocks

PKG_DIR = GITHUB / "github-packages-520"
COORDS_PATH = PKG_DIR / "coordinates.json"
MANIFEST_PATH = PKG_DIR / "payload.sha256"
VERIFY_WORKFLOW_PATH = WORKFLOWS / "verify-github-packages-520.yml"


def load_verify_ops():
    spec = importlib.util.spec_from_file_location("verify_ops", PKG_DIR / "verify_ops.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


verify = load_verify_ops()


def _pom_bytes(entry: dict) -> bytes:
    return (
        '<project xmlns="http://maven.apache.org/POM/4.0.0">\n'
        "  <modelVersion>4.0.0</modelVersion>\n"
        f"  <groupId>{entry['group_id']}</groupId>\n"
        f"  <artifactId>{entry['artifact_id']}</artifactId>\n"
        f"  <version>{entry['version']}</version>\n"
        "</project>\n"
    ).encode("utf-8")


def build_payload(base_dir: Path, transform=None):
    """Build synthetic coordinates and a matching manifest plus served file bytes."""
    coords = json.loads(COORDS_PATH.read_text(encoding="utf-8"))
    files: dict[str, bytes] = {}
    manifest_entries = []
    for entry in coords["coordinates"]:
        for role in verify.REQUIRED_FILE_ROLES:
            rel = entry["files"][role]
            data = _pom_bytes(entry) if role == "pom" else f"synthetic:{entry['artifact_id']}:{role}\n".encode()
            if transform is not None:
                data = transform(entry, role, data)
            files[rel] = data
            manifest_entries.append((rel, hashlib.sha256(data).hexdigest()))
    manifest_entries.sort(key=lambda item: item[0])
    manifest_text = "".join(f"{digest}  {rel}\n" for rel, digest in manifest_entries)
    manifest_path = base_dir / "payload.sha256"
    manifest_path.write_text(manifest_text, encoding="utf-8")
    coords["payload_manifest_sha256"] = hashlib.sha256(manifest_text.encode("utf-8")).hexdigest()
    return coords, manifest_path, dict(manifest_entries), files


class FakePackageServer:
    """In-process HTTP server serving Maven paths, or redirecting every GET elsewhere."""

    def __init__(self, files: dict[str, bytes], status: int = 200, redirect_to: str | None = None) -> None:
        self.files = files
        self.status = status
        self.redirect_to = redirect_to
        self.seen_authorization: list[str] = []
        outer = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):  # noqa: N802
                outer.seen_authorization.append(self.headers.get("Authorization", ""))
                if outer.redirect_to is not None:
                    self.send_response(302)
                    self.send_header("Location", f"{outer.redirect_to}{self.path}")
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                rel = self.path.lstrip("/")
                if outer.status != 200:
                    self.send_response(outer.status)
                    self.end_headers()
                    return
                if rel not in outer.files:
                    self.send_response(404)
                    self.end_headers()
                    return
                body = outer.files[rel]
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, fmt, *args):
                pass

        self._server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.base_url = f"http://127.0.0.1:{self._server.server_address[1]}"
        self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)

    def __enter__(self):
        self._thread.start()
        return self

    def __exit__(self, exc_type, exc, tb):
        self._server.shutdown()
        self._server.server_close()
        self._thread.join(timeout=5)


class FetchVerifyTest(unittest.TestCase):
    def setUp(self):
        self.tmpdir = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmpdir)
        self.token = "-".join(("gh", "test", "val", "01"))

    def test_all_thirty_files_match_hash_and_pom_coordinates(self):
        coords, _, manifest, files = build_payload(self.tmpdir)
        dest = self.tmpdir / "dest"
        with FakePackageServer(files) as srv:
            result = verify.verify_published(srv.base_url, self.token, coords, manifest, dest)
        self.assertEqual(result["file_count"], 30)
        downloaded = [path for path in dest.rglob("*") if path.is_file()]
        self.assertEqual(len(downloaded), 30)
        for rel, digest in manifest.items():
            self.assertEqual(verify.sha256_file(dest / rel), digest)
        self.assertTrue(srv.seen_authorization)
        self.assertTrue(all(value == f"Bearer {self.token}" for value in srv.seen_authorization))

    def test_cross_origin_redirect_drops_bearer_token(self):
        _, _, _, files = build_payload(self.tmpdir)
        rel = sorted(files)[0]
        with FakePackageServer(files) as target:
            with FakePackageServer(files, redirect_to=target.base_url) as origin:
                data = verify.fetch_bytes(f"{origin.base_url}/{rel}", self.token)
        self.assertEqual(data, files[rel])
        self.assertEqual(origin.seen_authorization, [f"Bearer {self.token}"])
        self.assertEqual(target.seen_authorization, [""])

    def test_hash_mismatch_fails_immediately(self):
        coords, _, manifest, files = build_payload(self.tmpdir)
        rel = next(iter(manifest))
        tampered = dict(files)
        tampered[rel] = files[rel] + b"tampered"
        with FakePackageServer(tampered) as srv:
            with self.assertRaises(verify.VerifyError) as ctx:
                verify.verify_published(srv.base_url, self.token, coords, manifest, self.tmpdir / "dest")
        self.assertIn("hash mismatch", str(ctx.exception))

    def test_http_404_401_403_fail(self):
        coords, _, manifest, files = build_payload(self.tmpdir)
        for status in (404, 401, 403):
            with self.subTest(status=status):
                with FakePackageServer(files, status=status) as srv:
                    with self.assertRaises(verify.VerifyError):
                        verify.verify_published(
                            srv.base_url, self.token, coords, manifest, self.tmpdir / f"dest-{status}"
                        )

    def test_pom_coordinate_mismatch_fails(self):
        def transform(entry, role, data):
            if role == "pom" and entry["artifact_id"] == "event-store-adapter-java-core":
                return data.replace(entry["artifact_id"].encode(), b"wrong-artifact")
            return data

        coords, _, manifest, files = build_payload(self.tmpdir, transform)
        with FakePackageServer(files) as srv:
            with self.assertRaises(verify.VerifyError) as ctx:
                verify.verify_published(srv.base_url, self.token, coords, manifest, self.tmpdir / "dest")
        self.assertIn("POM artifactId mismatch", str(ctx.exception))

    def test_manifest_hash_from_coordinates_is_enforced(self):
        _, manifest_path, _, _ = build_payload(self.tmpdir)
        with self.assertRaises(verify.MirrorError):
            verify.load_manifest(manifest_path, expected_manifest_sha256="0" * 64)


class ResetDirTest(unittest.TestCase):
    def setUp(self):
        self.tmpdir = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmpdir)

    def test_rejects_relative_and_protected_paths(self):
        with self.assertRaises(verify.VerifyError):
            verify.reset_dir(Path("relative/cache"))
        with self.assertRaises(verify.VerifyError):
            verify.reset_dir(Path("/"))
        with self.assertRaises(verify.VerifyError):
            verify.reset_dir(Path.home())

    def test_clears_and_recreates_absolute_temp_dir(self):
        target = self.tmpdir / "nested" / "cache"
        target.mkdir(parents=True)
        (target / "stale.txt").write_text("old", encoding="utf-8")
        result = verify.reset_dir(target)
        self.assertEqual(result, target.resolve())
        self.assertTrue(result.is_dir())
        self.assertEqual(list(result.iterdir()), [])


class GradleConsumerTest(unittest.TestCase):
    def setUp(self):
        self.coords = json.loads(COORDS_PATH.read_text(encoding="utf-8"))

    def test_consumer_build_applies_java_and_exclusive_content(self):
        maven_url = "https://maven.pkg.github.com/j5ik2o/event-store-adapter-java"
        text = verify.build_consumer_build_gradle(self.coords, maven_url)
        self.assertIn("plugins {", text)
        self.assertIn("id 'java'", text)
        self.assertIn("configurations.runtimeClasspath.resolve()", text)
        self.assertIn("exclusiveContent {", text)
        self.assertIn("includeModuleByRegex", text)
        self.assertIn("event-store-adapter-java.*", text)
        self.assertIn("mavenCentral()", text)
        self.assertIn(f'url = uri("{maven_url}")', text)
        self.assertIn('System.getenv("GITHUB_ACTOR")', text)
        self.assertIn('System.getenv("GITHUB_TOKEN")', text)
        for entry in self.coords["coordinates"]:
            declared = f'implementation "{entry["group_id"]}:{entry["artifact_id"]}:{entry["version"]}"'
            self.assertIn(declared, text)
        self.assertNotIn("mavenLocal()", text)

    def test_write_consumer_project_creates_minimal_project(self):
        tmpdir = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, tmpdir)
        result = verify.write_consumer_project(tmpdir / "consumer", self.coords, "https://example.test")
        consumer = Path(result["consumer_dir"])
        self.assertTrue((consumer / "settings.gradle").is_file())
        self.assertIn("rootProject.name", (consumer / "settings.gradle").read_text(encoding="utf-8"))
        self.assertEqual(Path(result["build"]), consumer / "build.gradle")


class ResolvedJarTest(unittest.TestCase):
    def setUp(self):
        self.tmpdir = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmpdir)

    def _write_jars(self, coords, files, home):
        for entry in coords["coordinates"]:
            target = (
                home
                / "caches"
                / "modules-2"
                / "files-2.1"
                / entry["group_id"]
                / entry["artifact_id"]
                / entry["version"]
                / "cachehash"
                / f"{entry['artifact_id']}-{entry['version']}.jar"
            )
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(files[entry["files"]["jar"]])
        return home

    def test_resolved_main_jars_match_six_of_six(self):
        coords, _, manifest, files = build_payload(self.tmpdir)
        home = self._write_jars(coords, files, self.tmpdir / "gradle-home")
        result = verify.verify_resolved_jars(coords, manifest, home)
        self.assertEqual(result["count"], 6)
        for entry in coords["coordinates"]:
            self.assertEqual(result["resolved"][entry["artifact_id"]], manifest[entry["files"]["jar"]])

    def test_resolved_jar_hash_mismatch_fails(self):
        coords, _, manifest, files = build_payload(self.tmpdir)
        home = self._write_jars(coords, files, self.tmpdir / "gradle-home")
        entry = coords["coordinates"][0]
        target = next(
            (home / "caches" / "modules-2" / "files-2.1").rglob(f"{entry['artifact_id']}-{entry['version']}.jar")
        )
        target.write_bytes(b"tampered")
        with self.assertRaises(verify.VerifyError):
            verify.verify_resolved_jars(coords, manifest, home)

    def test_missing_cache_fails(self):
        coords, _, manifest, _ = build_payload(self.tmpdir)
        with self.assertRaises(verify.VerifyError):
            verify.verify_resolved_jars(coords, manifest, self.tmpdir / "empty-home")


class WorkflowShapeTest(unittest.TestCase):
    def setUp(self):
        self.workflow = VERIFY_WORKFLOW_PATH.read_text(encoding="utf-8")

    def test_workflow_dispatch_only_and_read_only_packages(self):
        self.assertIn("\non:\n  workflow_dispatch:\n", self.workflow)
        for forbidden in ("\n  push:\n", "\n  pull_request:\n", "\n  schedule:\n", "\n  workflow_call:\n"):
            self.assertNotIn(forbidden, self.workflow)
        self.assertIn("\npermissions: {}\n", self.workflow)
        self.assertIn("actions/checkout@v7", self.workflow)
        self.assertIn("actions/setup-python@v7", self.workflow)
        self.assertIn("actions/setup-java@v6", self.workflow)
        self.assertNotIn("packages: write", self.workflow)
        self.assertNotIn("contents: write", self.workflow)
        self.assertNotIn("git push", self.workflow)

        verify_job = job(self.workflow, "verify")
        self.assertIn("    permissions:\n      contents: read\n      packages: read\n", verify_job)
        self.assertNotIn("packages: write", verify_job)

    def test_workflow_runs_fetch_then_fresh_gradle_resolution(self):
        fetch_index = self.workflow.index("fetch-verify")
        reset_index = self.workflow.index("reset-dir")
        consumer_index = self.workflow.index("write-consumer")
        resolve_index = self.workflow.index("verifyRuntimeClasspath")
        check_index = self.workflow.index("verify-resolved")
        self.assertLess(fetch_index, reset_index)
        self.assertLess(reset_index, consumer_index)
        self.assertLess(consumer_index, resolve_index)
        self.assertLess(resolve_index, check_index)
        self.assertIn("GRADLE_USER_HOME:", self.workflow)
        self.assertIn('--dest "${RUNNER_TEMP}/published-files"', self.workflow)
        self.assertIn('.github/github-packages-520/verify_ops.py', self.workflow)

    def test_run_blocks_have_no_expression_substitution(self):
        for block in run_blocks(self.workflow):
            self.assertNotIn("${{", block)

    def test_manifest_reference_matches_coordinates(self):
        coords = json.loads(COORDS_PATH.read_text(encoding="utf-8"))
        manifest = verify.load_manifest(MANIFEST_PATH, expected_manifest_sha256=coords["payload_manifest_sha256"])
        verify.verify_manifest_matches_coordinates(coords, manifest)
        self.assertEqual(len(manifest), 30)


if __name__ == "__main__":
    unittest.main()

"""Offline tests for v5.2.0 preflight REST pagination/decisions and Maven deploy transport."""

import http.server
import json
import os
import shutil
import subprocess
import sys
import tempfile
import threading
import unittest
from pathlib import Path

from github_packages_520_test_support import (
    COORDS_PATH,
    EXPECTED_ORDER,
    HELPER_PATH,
    build_synthetic_fixture,
    helper,
    make_test_token,
)


class FakeGitHubPackagesServer:
    """In-process HTTP server emulating GitHub Packages REST API with Link pagination."""

    def __init__(self, routes: dict[str, tuple[int, object, dict[str, str]]]) -> None:
        self.routes = routes
        self.requests: list[tuple[str, str]] = []
        outer = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):  # noqa: N802
                outer.requests.append((self.path, self.headers.get("Authorization", "")))
                if self.path not in outer.routes:
                    self.send_response(404)
                    self.send_header("Content-Type", "application/json")
                    self.end_headers()
                    self.wfile.write(json.dumps({"message": "Package not found."}).encode("utf-8"))
                    return
                status, body, extra_headers = outer.routes[self.path]
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                for key, value in extra_headers.items():
                    self.send_header(key, value)
                self.end_headers()
                raw = body.encode("utf-8") if isinstance(body, str) else json.dumps(body).encode("utf-8")
                self.wfile.write(raw)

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


class PreflightTest(unittest.TestCase):
    def setUp(self):
        self.coords = helper.load_coordinates(COORDS_PATH)
        self.token = make_test_token()

    def test_preflight_all_absent_when_packages_return_404(self):
        routes = {"/users/j5ik2o/packages?package_type=maven&per_page=100": (200, [], {})}
        with FakeGitHubPackagesServer(routes) as srv:
            res = helper.run_preflight(self.coords, self.coords["repository"], self.token, api_base=srv.base_url)
        self.assertEqual(res["decision"], "all_absent")
        self.assertEqual(res["present_coordinates"], [])
        self.assertEqual(res["absent_coordinates"], EXPECTED_ORDER)

    def test_preflight_follows_pagination_to_final_page_absent_and_present(self):
        core_pkg = "io.github.j5ik2o.event-store-adapter-java-core"
        listed = [{"name": core_pkg, "repository": {"full_name": self.coords["repository"]}}]

        with FakeGitHubPackagesServer({}) as srv:
            srv.routes.update(
                {
                    "/users/j5ik2o/packages?package_type=maven&per_page=100": (200, listed, {}),
                    f"/users/j5ik2o/packages/maven/{core_pkg}/versions?per_page=100": (
                        200,
                        [{"name": "5.0.0"}],
                        {"Link": f'<{srv.base_url}/users/j5ik2o/packages/maven/{core_pkg}/versions?per_page=100&page=2>; rel="next"'},
                    ),
                    f"/users/j5ik2o/packages/maven/{core_pkg}/versions?per_page=100&page=2": (
                        200,
                        [{"name": "5.1.0"}],
                        {},
                    ),
                }
            )
            res = helper.run_preflight(self.coords, self.coords["repository"], self.token, api_base=srv.base_url)
        self.assertEqual(res["decision"], "all_absent")
        self.assertEqual(res["coordinates"][0]["pages_fetched"], 2)
        self.assertEqual(res["coordinates"][0]["versions_checked"], 2)

        with FakeGitHubPackagesServer({}) as srv:
            srv.routes.update(
                {
                    "/users/j5ik2o/packages?package_type=maven&per_page=100": (200, listed, {}),
                    f"/users/j5ik2o/packages/maven/{core_pkg}/versions?per_page=100": (
                        200,
                        [{"name": "5.1.0"}],
                        {"Link": f'<{srv.base_url}/users/j5ik2o/packages/maven/{core_pkg}/versions?per_page=100&page=2>; rel="next"'},
                    ),
                    f"/users/j5ik2o/packages/maven/{core_pkg}/versions?per_page=100&page=2": (
                        200,
                        [{"name": "5.2.0"}],
                        {},
                    ),
                }
            )
            res = helper.run_preflight(self.coords, self.coords["repository"], self.token, api_base=srv.base_url)
        self.assertEqual(res["decision"], "conflict_partial")
        self.assertEqual(res["present_coordinates"], ["event-store-adapter-java-core"])
        self.assertEqual(len(res["absent_coordinates"]), 5)

    def test_preflight_conflict_all_exits_nonzero_in_cli(self):
        listed = [
            {"name": c["package_name"], "repository": {"full_name": self.coords["repository"]}}
            for c in self.coords["coordinates"]
        ]
        routes = {"/users/j5ik2o/packages?package_type=maven&per_page=100": (200, listed, {})}
        for coord in self.coords["coordinates"]:
            routes[f"/users/j5ik2o/packages/maven/{coord['package_name']}/versions?per_page=100"] = (
                200,
                [{"name": "5.2.0"}],
                {},
            )
        with FakeGitHubPackagesServer(routes) as srv:
            proc = subprocess.run(
                [
                    sys.executable,
                    str(HELPER_PATH),
                    "preflight",
                    "--coordinates",
                    str(COORDS_PATH),
                    "--repository",
                    self.coords["repository"],
                    "--api-base",
                    srv.base_url,
                ],
                env={**os.environ, "GITHUB_TOKEN": self.token},
                capture_output=True,
                text=True,
                check=False,
            )
        self.assertEqual(proc.returncode, 1)
        payload = json.loads(proc.stdout)
        self.assertEqual(payload["decision"], "conflict_all")
        self.assertEqual(payload["present_coordinates"], EXPECTED_ORDER)

    def test_preflight_fails_closed_on_401_403_500_inconsistent_404_and_wrong_repo(self):
        for status in (401, 403, 500):
            with self.subTest(status=status):
                routes = {
                    "/users/j5ik2o/packages?package_type=maven&per_page=100": (status, {"message": "denied"}, {})
                }
                with FakeGitHubPackagesServer(routes) as srv:
                    with self.assertRaises(helper.MirrorError):
                        helper.run_preflight(
                            self.coords, self.coords["repository"], self.token, api_base=srv.base_url
                        )

        core_pkg = "io.github.j5ik2o.event-store-adapter-java-core"
        routes = {
            "/users/j5ik2o/packages?package_type=maven&per_page=100": (
                200,
                [{"name": core_pkg, "repository": {"full_name": self.coords["repository"]}}],
                {},
            )
        }
        with FakeGitHubPackagesServer(routes) as srv:
            with self.assertRaises(helper.MirrorError):
                helper.run_preflight(self.coords, self.coords["repository"], self.token, api_base=srv.base_url)

        routes_other = {
            "/users/j5ik2o/packages?package_type=maven&per_page=100": (
                200,
                [{"name": core_pkg, "repository": {"full_name": "j5ik2o/other-repo"}}],
                {},
            )
        }
        with FakeGitHubPackagesServer(routes_other) as srv:
            with self.assertRaises(helper.MirrorError):
                helper.run_preflight(self.coords, self.coords["repository"], self.token, api_base=srv.base_url)


class PublishCommandAndExecutionTest(unittest.TestCase):
    def setUp(self):
        self.tmpdir = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmpdir)

    def test_deploy_commands_match_dependency_order_and_flags(self):
        coords, _, manifest_path, m2_dir = build_synthetic_fixture(self.tmpdir)
        archive = self.tmpdir / "payload.tar.gz"
        digest = self.tmpdir / "payload.tar.gz.sha256"
        res = helper.package_payload(coords, manifest_path, m2_dir, archive, digest)

        dry = helper.run_publish(
            coords=coords,
            repository=coords["repository"],
            work_dir=self.tmpdir / "work",
            archive=helper.ArchiveSpec(
                manifest_path=manifest_path,
                archive_path=archive,
                digest_path=digest,
                expected_archive_sha256=res["archive_sha256"],
            ),
            options=helper.DeployOptions(dry_run=True),
        )
        cmds = dry["commands"]
        self.assertEqual([c["artifact_id"] for c in cmds], EXPECTED_ORDER)
        for item in cmds:
            cmd = item["cmd"]
            self.assertIn(helper.DEPLOY_PLUGIN_GOAL, cmd)
            self.assertIn(f"-Durl={coords['maven_url']}", cmd)
            self.assertIn("-DrepositoryId=github", cmd)
            self.assertIn("-DgeneratePom=false", cmd)
            self.assertIn("-Dclassifiers=,sources,javadoc", cmd)
            self.assertIn("-Dtypes=module,jar,jar", cmd)
            self.assertIn("-DretryFailedDeploymentCount=0", cmd)
            self.assertNotIn("maven-metadata", " ".join(cmd))

        settings = (self.tmpdir / "work" / "settings.xml").read_text(encoding="utf-8")
        self.assertIn("${env.GITHUB_ACTOR}", settings)
        self.assertIn("${env.GITHUB_TOKEN}", settings)

    def test_publish_stops_immediately_on_first_failure_without_retry(self):
        coords, _, manifest_path, m2_dir = build_synthetic_fixture(self.tmpdir)
        archive = self.tmpdir / "payload.tar.gz"
        digest = self.tmpdir / "payload.tar.gz.sha256"
        res = helper.package_payload(coords, manifest_path, m2_dir, archive, digest)

        log_path = self.tmpdir / "mvn-calls.log"
        fake_mvn = self.tmpdir / "fake-mvn"
        fake_mvn.write_text(
            "#!/usr/bin/env python3\n"
            "import os, sys\n"
            "with open(os.environ['FAKE_MVN_LOG'], 'a', encoding='utf-8') as f:\n"
            "    f.write(' '.join(sys.argv[1:]) + '\\n')\n"
            "if any('event-store-adapter-java-dynamodb-5.2.0.jar' in a for a in sys.argv[1:]):\n"
            "    sys.exit(1)\n",
            encoding="utf-8",
        )
        fake_mvn.chmod(0o755)

        prev_log = os.environ.get("FAKE_MVN_LOG")
        os.environ["FAKE_MVN_LOG"] = str(log_path)
        try:
            with self.assertRaises(helper.MirrorError) as ctx:
                helper.run_publish(
                    coords=coords,
                    repository=coords["repository"],
                    work_dir=self.tmpdir / "work-fail",
                    archive=helper.ArchiveSpec(
                        manifest_path=manifest_path,
                        archive_path=archive,
                        digest_path=digest,
                        expected_archive_sha256=res["archive_sha256"],
                    ),
                    options=helper.DeployOptions(
                        repository_url=f"file://{self.tmpdir / 'dest'}",
                        mvn_bin=str(fake_mvn),
                    ),
                )
        finally:
            if prev_log is None:
                os.environ.pop("FAKE_MVN_LOG", None)
            else:
                os.environ["FAKE_MVN_LOG"] = prev_log

        self.assertIn("event-store-adapter-java-dynamodb", str(ctx.exception))
        calls = log_path.read_text(encoding="utf-8").splitlines()
        self.assertEqual(len(calls), 2)
        self.assertIn("event-store-adapter-java-core-5.2.0.jar", calls[0])
        self.assertIn("event-store-adapter-java-dynamodb-5.2.0.jar", calls[1])


if __name__ == "__main__":
    unittest.main()

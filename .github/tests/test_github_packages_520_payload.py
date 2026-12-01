"""Offline tests for v5.2.0 workflow shape, manifest, tag verification, and archive packaging."""

import gzip
import shutil
import subprocess
import tarfile
import tempfile
import unittest
from pathlib import Path

from github_packages_520_test_support import (
    COORDS_PATH,
    EXPECTED_ORDER,
    MANIFEST_PATH,
    WORKFLOW_PATH,
    build_synthetic_fixture,
    helper,
)
from release_test_support import job, run_blocks


def _git(repo_root: Path, *args: str) -> str:
    return subprocess.run(
        ["git", "-C", str(repo_root), "-c", "commit.gpgsign=false", "-c", "tag.gpgsign=false", *args],
        check=True,
        capture_output=True,
        text=True,
    ).stdout.strip()


class WorkflowAndManifestTest(unittest.TestCase):
    def test_coordinates_and_manifest_are_consistent_and_ordered(self):
        coords = helper.load_coordinates(COORDS_PATH)
        self.assertEqual([c["artifact_id"] for c in coords["coordinates"]], EXPECTED_ORDER)
        self.assertEqual(coords["repository"], "j5ik2o/event-store-adapter-java")
        self.assertEqual(coords["maven_url"], "https://maven.pkg.github.com/j5ik2o/event-store-adapter-java")
        self.assertEqual(coords["tag"], "v5.2.0")
        self.assertEqual(coords["tag_object_sha"], "8301e7defacc2dfc95317c262ea046fe71f5ac84")
        self.assertEqual(coords["commit_sha"], "0ec46b15ba44b4dfb45b4261dfafd6af6d79efbc")
        manifest = helper.load_manifest(MANIFEST_PATH, expected_manifest_sha256=coords["payload_manifest_sha256"])
        helper.verify_manifest_matches_coordinates(coords, manifest)
        self.assertEqual(len(manifest), 30)
        for rel in manifest:
            self.assertNotIn("maven-metadata", rel)

    def test_workflow_shape_and_permissions(self):
        wf = WORKFLOW_PATH.read_text(encoding="utf-8")
        self.assertIn("\non:\n  workflow_dispatch:\n", wf)
        for forbidden_trigger in ("\n  push:\n", "\n  pull_request:\n", "\n  schedule:\n"):
            self.assertNotIn(forbidden_trigger, wf)
        self.assertIn("default: preflight-only\n", wf)
        self.assertIn("- preflight-only\n", wf)
        self.assertIn("- publish\n", wf)
        self.assertIn("\npermissions: {}\n", wf)
        self.assertIn("cancel-in-progress: false\n", wf)
        self.assertNotIn("git push", wf)

        build_job = job(wf, "build")
        self.assertIn("    permissions:\n      contents: read\n", build_job)
        self.assertNotIn("packages:", build_job)

        preflight_job = job(wf, "preflight")
        self.assertIn("    needs: build\n", preflight_job)
        self.assertIn("    permissions:\n      contents: read\n      packages: read\n", preflight_job)
        self.assertNotIn("packages: write", preflight_job)

        publish_job = job(wf, "publish")
        self.assertIn("    needs: [build, preflight]\n", publish_job)
        self.assertIn("    if: inputs.mode == 'publish'\n", publish_job)
        self.assertIn("    permissions:\n      contents: read\n      packages: write\n", publish_job)
        self.assertNotIn("./gradlew", publish_job)

        for block in run_blocks(wf):
            self.assertNotIn("${{", block)

    def test_verify_tag_against_real_repo_and_rejects_tampering(self):
        base_coords = helper.load_coordinates(COORDS_PATH)
        with tempfile.TemporaryDirectory() as tmpdir:
            repo_root = Path(tmpdir)
            _git(repo_root, "init", "-q")
            _git(repo_root, "config", "user.name", "Test User")
            _git(repo_root, "config", "user.email", "test@example.com")
            _git(repo_root, "commit", "--allow-empty", "--no-verify", "-q", "-m", "release v5.2.0")
            commit_sha = _git(repo_root, "rev-parse", "HEAD")
            _git(repo_root, "tag", "-a", "v5.2.0", "-m", "v5.2.0")
            tag_object_sha = _git(repo_root, "rev-parse", "refs/tags/v5.2.0")

            coords = {**base_coords, "tag_object_sha": tag_object_sha, "commit_sha": commit_sha}
            rest_ref = {
                "ref": "refs/tags/v5.2.0",
                "object": {"type": "tag", "sha": tag_object_sha},
            }
            rest_obj = {
                "sha": tag_object_sha,
                "tag": "v5.2.0",
                "object": {"type": "commit", "sha": commit_sha},
            }
            result = helper.verify_tag(
                coords=coords,
                repository=coords["repository"],
                git_dir=repo_root,
                rest_tag_ref=rest_ref,
                rest_tag_object=rest_obj,
            )
            self.assertEqual(result["tag_object_sha"], tag_object_sha)
            self.assertEqual(result["commit_sha"], commit_sha)

            with self.assertRaises(helper.MirrorError):
                helper.verify_tag(coords=coords, repository="other/repo", git_dir=repo_root)
            with self.assertRaises(helper.MirrorError):
                helper.verify_tag(
                    coords={**coords, "tag_object_sha": "0" * 40},
                    repository=coords["repository"],
                    git_dir=repo_root,
                )
            with self.assertRaises(helper.MirrorError):
                helper.verify_tag(
                    coords={**coords, "commit_sha": "0" * 40},
                    repository=coords["repository"],
                    git_dir=repo_root,
                )
            with self.assertRaises(helper.MirrorError):
                helper.verify_tag(
                    coords=coords,
                    repository=coords["repository"],
                    git_dir=repo_root,
                    rest_tag_ref={**rest_ref, "object": {"type": "tag", "sha": "0" * 40}},
                )
            with self.assertRaises(helper.MirrorError):
                helper.verify_tag(
                    coords=coords,
                    repository=coords["repository"],
                    git_dir=repo_root,
                    rest_tag_object={**rest_obj, "object": {"type": "commit", "sha": "0" * 40}},
                )

            _git(repo_root, "tag", "-f", "v5.2.0", commit_sha)
            with self.assertRaises(helper.MirrorError) as ctx:
                helper.verify_tag(
                    coords={**coords, "tag_object_sha": commit_sha},
                    repository=coords["repository"],
                    git_dir=repo_root,
                )
            self.assertIn("annotated tag", str(ctx.exception))


class PackagingAndVerificationTest(unittest.TestCase):
    def setUp(self):
        self.tmpdir = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmpdir)

    def test_package_payload_and_verify_archive_roundtrip(self):
        coords, _, manifest_path, m2_dir = build_synthetic_fixture(self.tmpdir)
        archive1 = self.tmpdir / "out1" / "payload.tar.gz"
        digest1 = self.tmpdir / "out1" / "payload.tar.gz.sha256"
        archive2 = self.tmpdir / "out2" / "payload.tar.gz"
        digest2 = self.tmpdir / "out2" / "payload.tar.gz.sha256"

        res1 = helper.package_payload(coords, manifest_path, m2_dir, archive1, digest1)
        res2 = helper.package_payload(coords, manifest_path, m2_dir, archive2, digest2)
        self.assertEqual(res1["file_count"], 30)
        self.assertEqual(res1["archive_sha256"], res2["archive_sha256"])
        self.assertEqual(archive1.read_bytes(), archive2.read_bytes())

        with tarfile.open(archive1, "r:gz") as tar:
            names = tar.getnames()
        self.assertEqual(len(names), 30)
        self.assertFalse([n for n in names if "maven-metadata" in n])

        verified = helper.verify_and_extract_archive(
            coords=coords,
            manifest_path=manifest_path,
            archive_path=archive1,
            digest_path=digest1,
            expected_archive_sha256=res1["archive_sha256"],
            extract_dir=self.tmpdir / "extracted",
        )
        self.assertEqual(verified["file_count"], 30)

    def test_package_payload_rejects_hash_mismatch_missing_extra_and_metadata(self):
        coords, _, manifest_path, m2_dir = build_synthetic_fixture(self.tmpdir)
        target = m2_dir / coords["coordinates"][0]["files"]["jar"]
        original = target.read_bytes()

        target.write_bytes(original + b"tampered")
        with self.assertRaises(helper.MirrorError) as ctx:
            helper.package_payload(coords, manifest_path, m2_dir, self.tmpdir / "a.tgz", self.tmpdir / "a.sha")
        self.assertIn("hash mismatch", str(ctx.exception))
        target.write_bytes(original)

        bad_meta = target.parent / "maven-metadata.xml"
        bad_meta.write_text("<metadata/>", encoding="utf-8")
        with self.assertRaises(helper.MirrorError):
            helper.package_payload(coords, manifest_path, m2_dir, self.tmpdir / "b.tgz", self.tmpdir / "b.sha")
        bad_meta.unlink()

        target.unlink()
        with self.assertRaises(helper.MirrorError):
            helper.package_payload(coords, manifest_path, m2_dir, self.tmpdir / "c.tgz", self.tmpdir / "c.sha")
        target.write_bytes(original)

        bad_manifest = self.tmpdir / "bad.sha256"
        bad_manifest.write_text(manifest_path.read_text(encoding="utf-8") + "\n", encoding="utf-8")
        with self.assertRaises(helper.MirrorError):
            helper.package_payload(coords, bad_manifest, m2_dir, self.tmpdir / "d.tgz", self.tmpdir / "d.sha")

    def test_verify_archive_rejects_tampered_archive_and_symlink(self):
        coords, _, manifest_path, m2_dir = build_synthetic_fixture(self.tmpdir)
        archive = self.tmpdir / "payload.tar.gz"
        digest = self.tmpdir / "payload.tar.gz.sha256"
        res = helper.package_payload(coords, manifest_path, m2_dir, archive, digest)

        with self.assertRaises(helper.MirrorError):
            helper.verify_and_extract_archive(
                coords, manifest_path, archive, digest, "0" * 64, self.tmpdir / "ex1"
            )

        archive.write_bytes(archive.read_bytes() + b"x")
        with self.assertRaises(helper.MirrorError):
            helper.verify_and_extract_archive(
                coords, manifest_path, archive, digest, res["archive_sha256"], self.tmpdir / "ex2"
            )

        sym_archive = self.tmpdir / "sym.tar.gz"
        with sym_archive.open("wb") as raw:
            with gzip.GzipFile(filename="", mode="wb", fileobj=raw, mtime=0) as gz:
                with tarfile.open(fileobj=gz, mode="w") as tar:
                    info = tarfile.TarInfo(name="io/github/j5ik2o/evil")
                    info.type = tarfile.SYMTYPE
                    info.linkname = "/etc/passwd"
                    tar.addfile(info)
        sym_sha = helper.sha256_file(sym_archive)
        sym_digest = self.tmpdir / "sym.tar.gz.sha256"
        sym_digest.write_text(f"{sym_sha}  {sym_archive.name}\n", encoding="utf-8")
        with self.assertRaises(helper.MirrorError):
            helper.verify_and_extract_archive(
                coords, manifest_path, sym_archive, sym_digest, sym_sha, self.tmpdir / "ex3"
            )


if __name__ == "__main__":
    unittest.main()

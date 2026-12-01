"""Shared fixtures for v5.2.0 GitHub Packages mirror offline tests."""

import copy
import hashlib
import json
from pathlib import Path

from release_test_support import GITHUB, WORKFLOWS, load_script

PKG_DIR = GITHUB / "github-packages-520"
COORDS_PATH = PKG_DIR / "coordinates.json"
MANIFEST_PATH = PKG_DIR / "payload.sha256"
WORKFLOW_PATH = WORKFLOWS / "publish-github-packages-520.yml"
HELPER_PATH = PKG_DIR / "github_packages_520.py"

helper = load_script("github-packages-520/github_packages_520.py", "github_packages_520")

EXPECTED_ORDER = [
    "event-store-adapter-java-core",
    "event-store-adapter-java-dynamodb",
    "event-store-adapter-java-spanner",
    "event-store-adapter-java-bigtable",
    "event-store-adapter-java-sqlite",
    "event-store-adapter-java",
]


def make_test_token() -> str:
    return "-".join(("gh", "test", "val", "01"))


def build_synthetic_fixture(base_dir: Path) -> tuple[dict, Path, Path, Path]:
    """Create a synthetic coordinates.json, matching payload.sha256, and local m2 repo."""
    coords = copy.deepcopy(helper.load_coordinates(COORDS_PATH))
    m2_dir = base_dir / "m2"
    manifest_lines = []
    for entry in coords["coordinates"]:
        artifact_dir = m2_dir / "io" / "github" / "j5ik2o" / entry["artifact_id"]
        artifact_dir.mkdir(parents=True, exist_ok=True)
        (artifact_dir / "maven-metadata-local.xml").write_text("<metadata/>", encoding="utf-8")
        for role, rel in sorted(entry["files"].items()):
            file_path = m2_dir / rel
            file_path.parent.mkdir(parents=True, exist_ok=True)
            data = f"synthetic:{entry['artifact_id']}:{role}:5.2.0\n".encode("utf-8")
            file_path.write_bytes(data)
            manifest_lines.append((rel, hashlib.sha256(data).hexdigest()))
    manifest_lines.sort(key=lambda item: item[0])
    manifest_text = "".join(f"{digest}  {rel}\n" for rel, digest in manifest_lines)
    manifest_path = base_dir / "payload.sha256"
    manifest_path.write_text(manifest_text, encoding="utf-8")
    coords["payload_manifest_sha256"] = hashlib.sha256(manifest_text.encode("utf-8")).hexdigest()
    coords_path = base_dir / "coordinates.json"
    coords_path.write_text(json.dumps(coords, indent=2) + "\n", encoding="utf-8")
    return coords, coords_path, manifest_path, m2_dir

"""Manifest, tag, repository, and archive verification for v5.2.0 GitHub Packages mirror."""

import gzip
import hashlib
import io
import json
import re
import subprocess
import tarfile
from pathlib import Path, PurePosixPath

HEX64_RE = re.compile(r"^[0-9a-f]{64}$")
HEX40_RE = re.compile(r"^[0-9a-f]{40}$")
REQUIRED_FILE_ROLES = ("jar", "pom", "module", "sources", "javadoc")
IGNORED_LOCAL_METADATA = frozenset({"maven-metadata-local.xml", "maven-metadata.xml"})


class MirrorError(Exception):
    """Fail-closed error for verification, preflight, or publish violations."""


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(65536), b""):
            digest.update(chunk)
    return digest.hexdigest()


def validate_relative_posix_path(rel_path: str) -> str:
    if not isinstance(rel_path, str) or not rel_path:
        raise MirrorError(f"invalid empty path: {rel_path!r}")
    if "\\" in rel_path or rel_path.startswith("/"):
        raise MirrorError(f"path must be relative POSIX: {rel_path!r}")
    pure = PurePosixPath(rel_path)
    if pure.is_absolute() or ".." in pure.parts or "." in pure.parts:
        raise MirrorError(f"path contains unsafe segments: {rel_path!r}")
    normalized = pure.as_posix()
    if normalized != rel_path:
        raise MirrorError(f"path is not normalized: {rel_path!r}")
    if "maven-metadata" in pure.name:
        raise MirrorError(f"maven-metadata file is forbidden in payload: {rel_path!r}")
    return normalized


def _validate_coordinate_entry(
    entry: object,
    group_id: str,
    version: str,
    seen_artifacts: set[str],
    seen_files: set[str],
) -> None:
    if not isinstance(entry, dict):
        raise MirrorError("coordinate entry must be an object")
    for key in ("group_id", "artifact_id", "version", "package_name"):
        val = entry.get(key)
        if not isinstance(val, str) or not val:
            raise MirrorError(f"coordinate missing {key!r}")
    if entry["group_id"] != group_id or entry["version"] != version:
        raise MirrorError(f"coordinate group/version mismatch: {entry['artifact_id']}")
    if entry["artifact_id"] in seen_artifacts:
        raise MirrorError(f"duplicate artifact_id: {entry['artifact_id']}")
    seen_artifacts.add(entry["artifact_id"])
    files = entry.get("files")
    if not isinstance(files, dict) or set(files) != set(REQUIRED_FILE_ROLES):
        raise MirrorError(
            f"coordinate {entry['artifact_id']} must define {REQUIRED_FILE_ROLES}"
        )
    for role in REQUIRED_FILE_ROLES:
        rel = validate_relative_posix_path(files[role])
        if rel in seen_files:
            raise MirrorError(f"duplicate payload path: {rel}")
        seen_files.add(rel)


def load_coordinates(path: Path) -> dict:
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise MirrorError(f"failed to load coordinates {path}: {exc}") from exc
    if not isinstance(data, dict):
        raise MirrorError("coordinates.json root must be an object")
    for key in (
        "repository",
        "owner",
        "maven_url",
        "tag",
        "tag_object_sha",
        "commit_sha",
        "group_id",
        "version",
        "payload_manifest_sha256",
    ):
        if not isinstance(data.get(key), str) or not data[key]:
            raise MirrorError(f"coordinates.json missing or empty {key!r}")
    if not HEX40_RE.match(data["tag_object_sha"]) or not HEX40_RE.match(
        data["commit_sha"]
    ):
        raise MirrorError(
            "coordinates.json tag/commit SHA must be 40-char lowercase hex"
        )
    if not HEX64_RE.match(data["payload_manifest_sha256"]):
        raise MirrorError(
            "coordinates.json payload_manifest_sha256 must be 64-char lowercase hex"
        )
    coords = data.get("coordinates")
    if not isinstance(coords, list) or not coords:
        raise MirrorError("coordinates.json coordinates must be a non-empty list")
    seen_artifacts: set[str] = set()
    seen_files: set[str] = set()
    for entry in coords:
        _validate_coordinate_entry(
            entry, data["group_id"], data["version"], seen_artifacts, seen_files
        )
    return data


def expected_coordinate_files(coords: dict) -> set[str]:
    return {
        entry["files"][role]
        for entry in coords["coordinates"]
        for role in REQUIRED_FILE_ROLES
    }


def load_manifest(
    path: Path, expected_manifest_sha256: str | None = None
) -> dict[str, str]:
    try:
        raw = path.read_bytes()
    except OSError as exc:
        raise MirrorError(f"failed to read manifest {path}: {exc}") from exc
    actual_sha = sha256_bytes(raw)
    if expected_manifest_sha256 is not None and actual_sha != expected_manifest_sha256:
        raise MirrorError(
            f"manifest SHA-256 mismatch: expected {expected_manifest_sha256}, got {actual_sha}"
        )
    entries: dict[str, str] = {}
    for line_no, line in enumerate(raw.decode("utf-8").splitlines(), start=1):
        if "  " not in line:
            raise MirrorError(
                f"manifest line {line_no} malformed: expected '<sha256>  <path>'"
            )
        digest, rel_path = line.split("  ", 1)
        if not HEX64_RE.match(digest):
            raise MirrorError(f"manifest line {line_no} invalid SHA-256: {digest!r}")
        normalized = validate_relative_posix_path(rel_path)
        if normalized in entries:
            raise MirrorError(f"manifest duplicate path: {normalized}")
        entries[normalized] = digest
    if not entries:
        raise MirrorError("manifest is empty")
    return entries


def verify_manifest_matches_coordinates(coords: dict, manifest: dict[str, str]) -> None:
    expected = expected_coordinate_files(coords)
    actual = set(manifest)
    if actual != expected:
        raise MirrorError(
            f"manifest/coordinates mismatch: missing={sorted(expected - actual)}, extra={sorted(actual - expected)}"
        )


def run_git(git_dir: Path, *args: str) -> str:
    proc = subprocess.run(
        ["git", "-C", str(git_dir), *args], capture_output=True, text=True, check=False
    )
    if proc.returncode != 0:
        raise MirrorError(f"git {' '.join(args)} failed: {proc.stderr.strip()}")
    return proc.stdout.strip()


def verify_tag(
    coords: dict,
    repository: str,
    git_dir: Path | None = None,
    tag_type: str | None = None,
    tag_object_sha: str | None = None,
    commit_sha: str | None = None,
    rest_tag_ref: dict | None = None,
    rest_tag_object: dict | None = None,
) -> dict:
    if repository != coords["repository"]:
        raise MirrorError(
            f"repository mismatch: expected {coords['repository']}, got {repository}"
        )
    tag = coords["tag"]
    ref_name = f"refs/tags/{tag}"
    if git_dir is not None:
        tag_type = run_git(git_dir, "cat-file", "-t", ref_name)
        tag_object_sha = run_git(git_dir, "rev-parse", ref_name)
        commit_sha = run_git(git_dir, "rev-parse", f"{ref_name}^{{commit}}")
    if tag_type != "tag":
        raise MirrorError(f"{ref_name} must be an annotated tag, got {tag_type!r}")
    if tag_object_sha != coords["tag_object_sha"]:
        raise MirrorError(
            f"{ref_name} object SHA mismatch: expected {coords['tag_object_sha']}, got {tag_object_sha}"
        )
    if commit_sha != coords["commit_sha"]:
        raise MirrorError(
            f"{ref_name} commit SHA mismatch: expected {coords['commit_sha']}, got {commit_sha}"
        )
    if rest_tag_ref is not None:
        obj = rest_tag_ref.get("object") or {}
        if (
            rest_tag_ref.get("ref") != ref_name
            or obj.get("type") != "tag"
            or obj.get("sha") != coords["tag_object_sha"]
        ):
            raise MirrorError(f"REST tag ref mismatch: {rest_tag_ref!r}")
    if rest_tag_object is not None:
        obj = rest_tag_object.get("object") or {}
        if (
            rest_tag_object.get("sha") != coords["tag_object_sha"]
            or rest_tag_object.get("tag") != tag
            or obj.get("type") != "commit"
            or obj.get("sha") != coords["commit_sha"]
        ):
            raise MirrorError(f"REST tag object mismatch: {rest_tag_object!r}")
    return {
        "repository": repository,
        "tag": tag,
        "tag_object_sha": tag_object_sha,
        "commit_sha": commit_sha,
    }


def collect_and_verify_repository(
    coords: dict, manifest: dict[str, str], repository_dir: Path
) -> list[tuple[str, Path]]:
    verify_manifest_matches_coordinates(coords, manifest)
    group_root = repository_dir / coords["group_id"].replace(".", "/")
    if not group_root.is_dir():
        raise MirrorError(
            f"expected Maven group directory does not exist: {group_root}"
        )
    expected_artifacts = sorted(entry["artifact_id"] for entry in coords["coordinates"])
    found_artifacts = sorted(child.name for child in group_root.iterdir())
    if found_artifacts != expected_artifacts:
        raise MirrorError(
            f"artifacts under {group_root} are {found_artifacts}, expected {expected_artifacts}"
        )
    version = coords["version"]
    found_files: dict[str, Path] = {}
    for artifact in expected_artifacts:
        artifact_dir = group_root / artifact
        if not artifact_dir.is_dir() or artifact_dir.is_symlink():
            raise MirrorError(f"artifact path is not a directory: {artifact_dir}")
        non_meta = sorted(
            c.name
            for c in artifact_dir.iterdir()
            if c.name not in IGNORED_LOCAL_METADATA
        )
        if non_meta != [version]:
            raise MirrorError(
                f"{artifact_dir} contains {non_meta}, expected only version {version}"
            )
        version_dir = artifact_dir / version
        if not version_dir.is_dir() or version_dir.is_symlink():
            raise MirrorError(f"version path is not a directory: {version_dir}")
        for item in sorted(version_dir.rglob("*")):
            if item.is_symlink() or not item.is_file():
                raise MirrorError(
                    f"unexpected non-regular entry in version dir: {item}"
                )
            rel = validate_relative_posix_path(
                item.relative_to(repository_dir).as_posix()
            )
            found_files[rel] = item
    if set(found_files) != set(manifest):
        raise MirrorError(
            f"repository file set mismatch: missing={sorted(set(manifest) - set(found_files))}, "
            f"extra={sorted(set(found_files) - set(manifest))}"
        )
    mismatches = [
        f"{rel}: expected {manifest[rel]}, got {actual}"
        for rel in sorted(manifest)
        if (actual := sha256_file(found_files[rel])) != manifest[rel]
    ]
    if mismatches:
        raise MirrorError("payload hash mismatch:\n" + "\n".join(mismatches))
    return [(rel, found_files[rel]) for rel in sorted(found_files)]


def write_deterministic_tar_gz(
    files: list[tuple[str, Path]], output_archive: Path
) -> str:
    output_archive.parent.mkdir(parents=True, exist_ok=True)
    with output_archive.open("wb") as raw_out:
        with gzip.GzipFile(filename="", mode="wb", fileobj=raw_out, mtime=0) as gz_out:
            with tarfile.open(
                fileobj=gz_out, mode="w", format=tarfile.PAX_FORMAT
            ) as tar:
                for rel, src in sorted(files, key=lambda item: item[0]):
                    data = src.read_bytes()
                    info = tarfile.TarInfo(name=rel)
                    info.size = len(data)
                    info.mtime = 0
                    info.mode = 0o644
                    info.uid = 0
                    info.gid = 0
                    info.uname = ""
                    info.gname = ""
                    tar.addfile(info, io.BytesIO(data))
    return sha256_file(output_archive)


def package_payload(
    coords: dict,
    manifest_path: Path,
    repository_dir: Path,
    output_archive: Path,
    output_digest: Path,
) -> dict:
    manifest = load_manifest(
        manifest_path, expected_manifest_sha256=coords["payload_manifest_sha256"]
    )
    verified_files = collect_and_verify_repository(coords, manifest, repository_dir)
    archive_sha256 = write_deterministic_tar_gz(verified_files, output_archive)
    output_digest.parent.mkdir(parents=True, exist_ok=True)
    output_digest.write_text(
        f"{archive_sha256}  {output_archive.name}\n", encoding="utf-8"
    )
    return {
        "file_count": len(verified_files),
        "manifest_sha256": coords["payload_manifest_sha256"],
        "archive_sha256": archive_sha256,
        "archive": str(output_archive),
        "digest": str(output_digest),
    }


def parse_digest_file(path: Path, expected_filename: str) -> str:
    try:
        lines = [line for line in path.read_text(encoding="utf-8").splitlines() if line]
    except OSError as exc:
        raise MirrorError(f"failed to read digest file {path}: {exc}") from exc
    if len(lines) != 1 or "  " not in lines[0]:
        raise MirrorError(
            f"digest file {path} must contain exactly one '<sha256>  <name>' line"
        )
    digest, filename = lines[0].split("  ", 1)
    if not HEX64_RE.match(digest) or filename != expected_filename:
        raise MirrorError(
            f"digest file {path} invalid or filename mismatch ({filename!r})"
        )
    return digest


def verify_and_extract_archive(
    coords: dict,
    manifest_path: Path,
    archive_path: Path,
    digest_path: Path,
    expected_archive_sha256: str,
    extract_dir: Path,
) -> dict:
    if not HEX64_RE.match(expected_archive_sha256):
        raise MirrorError("expected_archive_sha256 must be 64-char lowercase hex")
    manifest = load_manifest(
        manifest_path, expected_manifest_sha256=coords["payload_manifest_sha256"]
    )
    verify_manifest_matches_coordinates(coords, manifest)
    file_digest = parse_digest_file(digest_path, archive_path.name)
    if file_digest != expected_archive_sha256:
        raise MirrorError(
            f"digest file mismatch: expected {expected_archive_sha256}, got {file_digest}"
        )
    actual_archive_sha = sha256_file(archive_path)
    if actual_archive_sha != expected_archive_sha256:
        raise MirrorError(
            f"archive SHA-256 mismatch: expected {expected_archive_sha256}, got {actual_archive_sha}"
        )
    extract_dir.mkdir(parents=True, exist_ok=True)
    extract_root = extract_dir.resolve()
    seen_members: set[str] = set()
    try:
        with tarfile.open(archive_path, mode="r:gz") as tar:
            members = tar.getmembers()
            for member in members:
                if not member.isfile():
                    raise MirrorError(
                        f"archive contains non-regular member: {member.name!r}"
                    )
                rel = validate_relative_posix_path(member.name)
                if rel in seen_members:
                    raise MirrorError(f"archive contains duplicate member: {rel}")
                seen_members.add(rel)
            if seen_members != set(manifest):
                raise MirrorError(
                    f"archive member set mismatch: missing={sorted(set(manifest) - seen_members)}, "
                    f"extra={sorted(seen_members - set(manifest))}"
                )
            for member in members:
                dest = (extract_root / member.name).resolve()
                if not dest.is_relative_to(extract_root):
                    raise MirrorError(f"archive extraction escaped root: {member.name}")
                extracted = tar.extractfile(member)
                if extracted is None:
                    raise MirrorError(f"unable to read member bytes: {member.name}")
                data = extracted.read()
                actual = sha256_bytes(data)
                if actual != manifest[member.name]:
                    raise MirrorError(f"extracted file hash mismatch for {member.name}")
                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_bytes(data)
    except (OSError, tarfile.TarError, EOFError) as exc:
        raise MirrorError(
            f"failed to extract verified archive {archive_path}: {exc}"
        ) from exc
    return {
        "archive_sha256": actual_archive_sha,
        "manifest_sha256": coords["payload_manifest_sha256"],
        "file_count": len(seen_members),
    }

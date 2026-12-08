#!/usr/bin/env python3
"""Verify published v5.2.0 packages by HTTP fetch, hash, POM, and Gradle resolution."""

import argparse
import hashlib
import json
import os
import shutil
import sys
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from manifest_ops import (  # noqa: E402
    MirrorError,
    load_coordinates,
    load_manifest,
    verify_manifest_matches_coordinates,
)

REQUIRED_FILE_ROLES = ("jar", "pom", "module", "sources", "javadoc")
HTTP_TIMEOUT_SECONDS = 60
POM_FIELDS = ("groupId", "artifactId", "version")


class VerifyError(MirrorError):
    """Fail-closed error for published payload and resolution verification."""


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(65536), b""):
            digest.update(chunk)
    return digest.hexdigest()


def reset_dir(path: Path) -> Path:
    """空にするディレクトリを、相対パスと保護パスの拒否のあとで用意する。"""
    raw = Path(path)
    if not raw.is_absolute():
        raise VerifyError(f"refusing relative path: {path}")
    resolved = raw.resolve()
    if resolved == Path("/") or resolved == Path.home():
        raise VerifyError(f"refusing protected path: {resolved}")
    if resolved.parent == resolved:
        raise VerifyError(f"refusing filesystem root: {resolved}")
    if resolved.exists():
        shutil.rmtree(resolved)
    resolved.mkdir(parents=True, exist_ok=True)
    return resolved


def _local_name(tag: str) -> str:
    return tag.rsplit("}", 1)[-1]


def verify_pom(pom_bytes: bytes, expected: dict) -> None:
    try:
        root = ET.fromstring(pom_bytes)
    except ET.ParseError as exc:
        raise VerifyError(f"invalid POM XML: {exc}") from exc
    fields = {}
    for child in root:
        name = _local_name(child.tag)
        if name in POM_FIELDS:
            fields[name] = (child.text or "").strip()
    for key in POM_FIELDS:
        if fields.get(key) != expected[key]:
            raise VerifyError(
                f"POM {key} mismatch: expected {expected[key]!r}, got {fields.get(key)!r}"
            )


def _origin(url: str) -> tuple[str, str, int]:
    """URL の scheme・hostname・port を、既定ポートを補って返す。"""
    parts = urllib.parse.urlsplit(url)
    scheme = parts.scheme.lower()
    try:
        port = parts.port
    except ValueError:
        port = None
    if port is None:
        port = 443 if scheme == "https" else 80
    return scheme, (parts.hostname or "").lower(), port


def _drop_header(request: urllib.request.Request, name: str) -> None:
    """ヘッダを、大小の綴り違いも含めて Request から取り除く。"""
    for store in (request.headers, request.unredirected_hdrs):
        for key in [key for key in store if key.lower() == name.lower()]:
            del store[key]


class _OriginScopedRedirectHandler(urllib.request.HTTPRedirectHandler):
    """リダイレクト先が別オリジンのとき、Authorization を落として追う。"""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        new_request = super().redirect_request(req, fp, code, msg, headers, newurl)
        if new_request is not None and _origin(req.full_url) != _origin(newurl):
            _drop_header(new_request, "Authorization")
        return new_request


def fetch_bytes(url: str, token: str) -> bytes:
    request = urllib.request.Request(
        url,
        headers={
            "Authorization": f"Bearer {token}",
            "Accept": "application/octet-stream",
            "User-Agent": "event-store-adapter-java-verify-520",
        },
    )
    opener = urllib.request.build_opener(_OriginScopedRedirectHandler())
    try:
        with opener.open(request, timeout=HTTP_TIMEOUT_SECONDS) as response:
            status = response.status
            body = response.read()
    except urllib.error.HTTPError as exc:
        exc.close()
        raise VerifyError(f"HTTP {exc.code} while fetching {url}") from exc
    except urllib.error.URLError as exc:
        raise VerifyError(
            f"transport error while fetching {url}: {exc.reason}"
        ) from exc
    if status != 200:
        raise VerifyError(f"HTTP {status} while fetching {url}")
    return body


def _expected_pom(entry: dict) -> dict:
    return {
        "groupId": entry["group_id"],
        "artifactId": entry["artifact_id"],
        "version": entry["version"],
    }


def verify_published(
    maven_url: str, token: str, coords: dict, manifest: dict, dest_dir: Path
) -> dict:
    verify_manifest_matches_coordinates(coords, manifest)
    destination = reset_dir(dest_dir)
    base_url = maven_url.rstrip("/")
    fetched = 0
    for entry in coords["coordinates"]:
        for role in REQUIRED_FILE_ROLES:
            rel = entry["files"][role]
            data = fetch_bytes(f"{base_url}/{rel}", token)
            actual = sha256_bytes(data)
            if actual != manifest[rel]:
                raise VerifyError(
                    f"hash mismatch for {rel}: expected {manifest[rel]}, got {actual}"
                )
            if role == "pom":
                verify_pom(data, _expected_pom(entry))
            target = (destination / rel).resolve()
            if not target.is_relative_to(destination):
                raise VerifyError(f"download path escaped destination: {rel}")
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
            fetched += 1
    return {"file_count": fetched, "maven_url": base_url}


def build_consumer_settings() -> str:
    return "rootProject.name = 'verify-github-packages-520'\n"


def build_consumer_build_gradle(coords: dict, maven_url: str) -> str:
    lines = [
        "plugins {",
        "    id 'java'",
        "}",
        "",
        "repositories {",
        "    exclusiveContent {",
        "        forRepository {",
        "            maven {",
        '                name = "GitHubPackages"',
        f'                url = uri("{maven_url}")',
        "                credentials {",
        '                    username = System.getenv("GITHUB_ACTOR")',
        '                    password = System.getenv("GITHUB_TOKEN")',
        "                }",
        "            }",
        "        }",
        "        filter {",
        '            includeModuleByRegex("io\\\\.github\\\\.j5ik2o", "event-store-adapter-java.*")',
        "        }",
        "    }",
        "    mavenCentral()",
        "}",
        "",
        "dependencies {",
    ]
    for entry in coords["coordinates"]:
        lines.append(
            f'    implementation "{entry["group_id"]}:{entry["artifact_id"]}:{entry["version"]}"'
        )
    lines.extend(
        [
            "}",
            "",
            "tasks.register('verifyRuntimeClasspath') {",
            "    doLast {",
            "        configurations.runtimeClasspath.resolve().each { file ->",
            '            println "RESOLVED=${file.absolutePath}"',
            "        }",
            "    }",
            "}",
            "",
        ]
    )
    return "\n".join(lines)


def write_consumer_project(consumer_dir: Path, coords: dict, maven_url: str) -> dict:
    root = reset_dir(consumer_dir)
    (root / "settings.gradle").write_text(build_consumer_settings(), encoding="utf-8")
    (root / "build.gradle").write_text(
        build_consumer_build_gradle(coords, maven_url), encoding="utf-8"
    )
    return {"consumer_dir": str(root), "build": str(root / "build.gradle")}


def _artifact_jars(gradle_home: Path, entry: dict) -> list[Path]:
    base = (
        gradle_home
        / "caches"
        / "modules-2"
        / "files-2.1"
        / entry["group_id"]
        / entry["artifact_id"]
        / entry["version"]
    )
    if not base.is_dir():
        raise VerifyError(f"Gradle cache missing for {entry['artifact_id']}: {base}")
    return sorted(base.glob(f"*/{entry['artifact_id']}-{entry['version']}.jar"))


def verify_resolved_jars(coords: dict, manifest: dict, gradle_home: Path) -> dict:
    verify_manifest_matches_coordinates(coords, manifest)
    resolved = {}
    for entry in coords["coordinates"]:
        expected = manifest[entry["files"]["jar"]]
        jars = _artifact_jars(Path(gradle_home), entry)
        if not jars:
            raise VerifyError(f"resolved jar not found for {entry['artifact_id']}")
        actual = {sha256_file(jar) for jar in jars}
        if actual != {expected}:
            raise VerifyError(
                f"resolved jar hash mismatch for {entry['artifact_id']}: "
                f"expected {expected}, got {sorted(actual)}"
            )
        resolved[entry["artifact_id"]] = expected
    return {"resolved": resolved, "count": len(resolved)}


def _cmd_fetch_verify(args: argparse.Namespace) -> int:
    coords = load_coordinates(args.coordinates)
    manifest = load_manifest(
        args.manifest, expected_manifest_sha256=coords["payload_manifest_sha256"]
    )
    token = os.environ.get(args.token_env, "")
    if not token:
        raise VerifyError(f"{args.token_env} is empty")
    result = verify_published(args.maven_url, token, coords, manifest, args.dest)
    print(json.dumps(result, indent=2))
    return 0


def _cmd_reset_dir(args: argparse.Namespace) -> int:
    print(reset_dir(args.path))
    return 0


def _cmd_write_consumer(args: argparse.Namespace) -> int:
    coords = load_coordinates(args.coordinates)
    result = write_consumer_project(args.consumer_dir, coords, args.maven_url)
    print(json.dumps(result, indent=2))
    return 0


def _cmd_verify_resolved(args: argparse.Namespace) -> int:
    coords = load_coordinates(args.coordinates)
    manifest = load_manifest(
        args.manifest, expected_manifest_sha256=coords["payload_manifest_sha256"]
    )
    result = verify_resolved_jars(coords, manifest, args.gradle_home)
    print(json.dumps(result, indent=2))
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="verify_ops.py")
    sub = parser.add_subparsers(dest="command", required=True)

    p_fetch = sub.add_parser("fetch-verify")
    p_fetch.add_argument("--coordinates", type=Path, required=True)
    p_fetch.add_argument("--manifest", type=Path, required=True)
    p_fetch.add_argument("--maven-url", required=True)
    p_fetch.add_argument("--dest", type=Path, required=True)
    p_fetch.add_argument("--token-env", default="GITHUB_TOKEN")

    p_reset = sub.add_parser("reset-dir")
    p_reset.add_argument("--path", type=Path, required=True)

    p_consumer = sub.add_parser("write-consumer")
    p_consumer.add_argument("--coordinates", type=Path, required=True)
    p_consumer.add_argument("--maven-url", required=True)
    p_consumer.add_argument("--consumer-dir", type=Path, required=True)

    p_resolved = sub.add_parser("verify-resolved")
    p_resolved.add_argument("--coordinates", type=Path, required=True)
    p_resolved.add_argument("--manifest", type=Path, required=True)
    p_resolved.add_argument("--gradle-home", type=Path, required=True)
    return parser


COMMANDS = {
    "fetch-verify": _cmd_fetch_verify,
    "reset-dir": _cmd_reset_dir,
    "write-consumer": _cmd_write_consumer,
    "verify-resolved": _cmd_verify_resolved,
}


def main(argv: list[str]) -> int:
    args = build_parser().parse_args(argv[1:])
    try:
        return COMMANDS[args.command](args)
    except (MirrorError, json.JSONDecodeError, OSError) as exc:
        print(f"::error::{exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))

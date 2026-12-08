#!/usr/bin/env python3
"""CLI entrypoint for v5.2.0 GitHub Packages mirror verification, preflight, and publish."""

import argparse
import json
import os
import sys
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from manifest_ops import (
    MirrorError,
    load_coordinates,
    load_manifest,
    package_payload,
    sha256_file,
    verify_and_extract_archive,
    verify_manifest_matches_coordinates,
    verify_tag,
)
from preflight_ops import DEFAULT_API_BASE, run_preflight
from publish_ops import (
    DEFAULT_REPOSITORY_ID,
    DEPLOY_PLUGIN_GOAL,
    ArchiveSpec,
    DeployOptions,
    build_all_deploy_commands,
    build_deploy_command,
    run_publish,
    write_maven_settings,
)

__all__ = [
    "DEFAULT_API_BASE",
    "DEFAULT_REPOSITORY_ID",
    "DEPLOY_PLUGIN_GOAL",
    "ArchiveSpec",
    "DeployOptions",
    "MirrorError",
    "build_all_deploy_commands",
    "build_deploy_command",
    "load_coordinates",
    "load_manifest",
    "package_payload",
    "run_preflight",
    "run_publish",
    "sha256_file",
    "verify_and_extract_archive",
    "verify_manifest_matches_coordinates",
    "verify_tag",
    "write_maven_settings",
]


def write_github_output(path: Path, key: str, value: str) -> None:
    with path.open("a", encoding="utf-8") as handle:
        handle.write(f"{key}={value}\n")


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="github_packages_520.py")
    sub = parser.add_subparsers(dest="command", required=True)

    p_tag = sub.add_parser("verify-tag")
    p_tag.add_argument("--coordinates", type=Path, required=True)
    p_tag.add_argument("--repository", required=True)
    p_tag.add_argument("--git-dir", type=Path, required=True)
    p_tag.add_argument("--rest-tag-ref-json", type=Path)
    p_tag.add_argument("--rest-tag-object-json", type=Path)

    p_pkg = sub.add_parser("package-payload")
    p_pkg.add_argument("--coordinates", type=Path, required=True)
    p_pkg.add_argument("--manifest", type=Path, required=True)
    p_pkg.add_argument("--repository-dir", type=Path, required=True)
    p_pkg.add_argument("--output-archive", type=Path, required=True)
    p_pkg.add_argument("--output-digest", type=Path, required=True)
    p_pkg.add_argument("--github-output", type=Path)

    p_pre = sub.add_parser("preflight")
    p_pre.add_argument("--coordinates", type=Path, required=True)
    p_pre.add_argument("--repository", required=True)
    p_pre.add_argument("--api-base", default=DEFAULT_API_BASE)
    p_pre.add_argument("--token-env", default="GITHUB_TOKEN")
    p_pre.add_argument("--json-out", type=Path)

    p_pub = sub.add_parser("publish")
    p_pub.add_argument("--coordinates", type=Path, required=True)
    p_pub.add_argument("--manifest", type=Path, required=True)
    p_pub.add_argument("--repository", required=True)
    p_pub.add_argument("--archive", type=Path, required=True)
    p_pub.add_argument("--digest", type=Path, required=True)
    p_pub.add_argument("--expected-archive-sha256", required=True)
    p_pub.add_argument("--work-dir", type=Path, required=True)
    p_pub.add_argument("--repository-url")
    p_pub.add_argument("--repository-id", default=DEFAULT_REPOSITORY_ID)
    p_pub.add_argument("--mvn-bin", default="mvn")
    p_pub.add_argument("--dry-run", action="store_true")
    return parser


def _dispatch(args: argparse.Namespace, coords: dict) -> int:
    if args.command == "verify-tag":
        rest_ref = (
            json.loads(args.rest_tag_ref_json.read_text(encoding="utf-8"))
            if args.rest_tag_ref_json
            else None
        )
        rest_obj = (
            json.loads(args.rest_tag_object_json.read_text(encoding="utf-8"))
            if args.rest_tag_object_json
            else None
        )
        result = verify_tag(
            coords=coords,
            repository=args.repository,
            git_dir=args.git_dir,
            rest_tag_ref=rest_ref,
            rest_tag_object=rest_obj,
        )
        print(json.dumps(result, indent=2))
        return 0

    if args.command == "package-payload":
        result = package_payload(
            coords=coords,
            manifest_path=args.manifest,
            repository_dir=args.repository_dir,
            output_archive=args.output_archive,
            output_digest=args.output_digest,
        )
        if args.github_output is not None:
            write_github_output(
                args.github_output, "archive_sha256", result["archive_sha256"]
            )
        print(json.dumps(result, indent=2))
        return 0

    if args.command == "preflight":
        token = os.environ.get(args.token_env, "")
        result = run_preflight(
            coords=coords,
            repository=args.repository,
            token=token,
            api_base=args.api_base,
        )
        rendered = json.dumps(result, indent=2)
        if args.json_out is not None:
            args.json_out.parent.mkdir(parents=True, exist_ok=True)
            args.json_out.write_text(rendered + "\n", encoding="utf-8")
        print(rendered)
        if result["decision"] != "all_absent":
            print(
                f"::error::preflight rejected publish: decision={result['decision']}, "
                f"present={result['present_coordinates']}, absent={result['absent_coordinates']}",
                file=sys.stderr,
            )
            return 1
        return 0

    result = run_publish(
        coords=coords,
        repository=args.repository,
        work_dir=args.work_dir,
        archive=ArchiveSpec(
            manifest_path=args.manifest,
            archive_path=args.archive,
            digest_path=args.digest,
            expected_archive_sha256=args.expected_archive_sha256,
        ),
        options=DeployOptions(
            repository_url=args.repository_url,
            repository_id=args.repository_id,
            mvn_bin=args.mvn_bin,
            dry_run=args.dry_run,
        ),
    )
    print(json.dumps(result, indent=2))
    return 0


def main(argv: list[str]) -> int:
    args = build_parser().parse_args(argv[1:])
    try:
        coords = load_coordinates(args.coordinates)
        return _dispatch(args, coords)
    except (MirrorError, json.JSONDecodeError, OSError) as exc:
        print(f"::error::{exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))

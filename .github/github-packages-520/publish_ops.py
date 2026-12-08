"""Maven deploy-file transport helper for v5.2.0 GitHub Packages mirror."""

import os
import subprocess
from dataclasses import dataclass
from pathlib import Path

from manifest_ops import MirrorError, verify_and_extract_archive

DEPLOY_PLUGIN_GOAL = "org.apache.maven.plugins:maven-deploy-plugin:3.1.4:deploy-file"
DEFAULT_REPOSITORY_ID = "github"


@dataclass(frozen=True)
class ArchiveSpec:
    manifest_path: Path
    archive_path: Path
    digest_path: Path
    expected_archive_sha256: str


@dataclass(frozen=True)
class DeployOptions:
    repository_url: str | None = None
    repository_id: str = DEFAULT_REPOSITORY_ID
    mvn_bin: str = "mvn"
    dry_run: bool = False


_DEFAULT_DEPLOY_OPTIONS = DeployOptions()


def write_maven_settings(path: Path, repository_id: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    content = (
        '<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">\n'
        "  <servers>\n"
        "    <server>\n"
        f"      <id>{repository_id}</id>\n"
        "      <username>${env.GITHUB_ACTOR}</username>\n"
        "      <password>${env.GITHUB_TOKEN}</password>\n"
        "    </server>\n"
        "  </servers>\n"
        "</settings>\n"
    )
    path.write_text(content, encoding="utf-8")


def build_deploy_command(
    coord: dict,
    extract_dir: Path,
    repository_url: str,
    repository_id: str = DEFAULT_REPOSITORY_ID,
    settings_path: Path | None = None,
    mvn_bin: str = "mvn",
) -> list[str]:
    files = coord["files"]
    cmd = [mvn_bin, "-B", "-ntp"]
    if settings_path is not None:
        cmd.extend(["-s", str(settings_path)])
    cmd.extend(
        [
            DEPLOY_PLUGIN_GOAL,
            f"-Durl={repository_url}",
            f"-DrepositoryId={repository_id}",
            f"-Dfile={extract_dir / files['jar']}",
            f"-DpomFile={extract_dir / files['pom']}",
            "-DgeneratePom=false",
            f"-Dfiles={extract_dir / files['module']},{extract_dir / files['sources']},{extract_dir / files['javadoc']}",
            "-Dclassifiers=,sources,javadoc",
            "-Dtypes=module,jar,jar",
            "-DretryFailedDeploymentCount=0",
        ]
    )
    return cmd


def build_all_deploy_commands(
    coords: dict,
    extract_dir: Path,
    repository_url: str | None = None,
    repository_id: str = DEFAULT_REPOSITORY_ID,
    settings_path: Path | None = None,
    mvn_bin: str = "mvn",
) -> list[tuple[str, list[str]]]:
    target_url = repository_url or coords["maven_url"]
    return [
        (
            coord["artifact_id"],
            build_deploy_command(
                coord,
                extract_dir=extract_dir,
                repository_url=target_url,
                repository_id=repository_id,
                settings_path=settings_path,
                mvn_bin=mvn_bin,
            ),
        )
        for coord in coords["coordinates"]
    ]


def run_publish(
    coords: dict,
    repository: str,
    work_dir: Path,
    archive: ArchiveSpec,
    options: DeployOptions = _DEFAULT_DEPLOY_OPTIONS,
) -> dict:
    if repository != coords["repository"]:
        raise MirrorError(
            f"repository mismatch: expected {coords['repository']}, got {repository}"
        )
    target_url = options.repository_url or coords["maven_url"]
    extract_dir = work_dir / "extracted"
    verified = verify_and_extract_archive(
        coords=coords,
        manifest_path=archive.manifest_path,
        archive_path=archive.archive_path,
        digest_path=archive.digest_path,
        expected_archive_sha256=archive.expected_archive_sha256,
        extract_dir=extract_dir,
    )
    settings_path: Path | None = None
    if not target_url.startswith("file://"):
        settings_path = work_dir / "settings.xml"
        write_maven_settings(settings_path, options.repository_id)
        if not options.dry_run and (
            not os.environ.get("GITHUB_ACTOR") or not os.environ.get("GITHUB_TOKEN")
        ):
            raise MirrorError(
                "GITHUB_ACTOR and GITHUB_TOKEN must be set for remote deploy"
            )

    commands = build_all_deploy_commands(
        coords=coords,
        extract_dir=extract_dir,
        repository_url=target_url,
        repository_id=options.repository_id,
        settings_path=settings_path,
        mvn_bin=options.mvn_bin,
    )
    if options.dry_run:
        return {
            "dry_run": True,
            "verified": verified,
            "commands": [{"artifact_id": aid, "cmd": cmd} for aid, cmd in commands],
        }

    deployed: list[str] = []
    for artifact_id, cmd in commands:
        print(
            f"Deploying {coords['group_id']}:{artifact_id}:{coords['version']} ...",
            flush=True,
        )
        proc = subprocess.run(cmd, check=False)
        if proc.returncode != 0:
            raise MirrorError(
                f"deploy failed for {artifact_id} (exit {proc.returncode}); "
                f"already deployed={deployed}; stopping immediately without retry or delete"
            )
        deployed.append(artifact_id)

    return {
        "dry_run": False,
        "verified": verified,
        "deployed": deployed,
    }

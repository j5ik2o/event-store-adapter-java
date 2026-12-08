"""GitHub Packages REST preflight checks for v5.2.0 mirror."""

import json
import re
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass

from manifest_ops import MirrorError

LINK_NEXT_RE = re.compile(r'<([^>]+)>\s*;\s*[^,]*\brel="next"')
MAX_API_PAGES = 100
DEFAULT_API_BASE = "https://api.github.com"


class SameOriginRedirectHandler(urllib.request.HTTPRedirectHandler):
    def __init__(self, expected_scheme: str, expected_netloc: str) -> None:
        super().__init__()
        self._expected_scheme = expected_scheme
        self._expected_netloc = expected_netloc

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        parsed = urllib.parse.urlparse(newurl)
        if (
            parsed.scheme != self._expected_scheme
            or parsed.netloc != self._expected_netloc
        ):
            raise MirrorError(
                f"refused cross-origin redirect to {parsed.scheme}://{parsed.netloc}"
            )
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def parse_next_link(link_header: str | None) -> str | None:
    if not link_header:
        return None
    match = LINK_NEXT_RE.search(link_header)
    return match.group(1) if match else None


def http_get_paginated(
    api_base: str,
    path: str,
    token: str,
    allow_404: bool = False,
    timeout: float = 30.0,
) -> tuple[int, list, int]:
    base = api_base.rstrip("/")
    parsed_base = urllib.parse.urlparse(base)
    if parsed_base.scheme not in ("http", "https") or not parsed_base.netloc:
        raise MirrorError(f"invalid api_base: {api_base!r}")

    opener = urllib.request.build_opener(
        SameOriginRedirectHandler(parsed_base.scheme, parsed_base.netloc)
    )
    url: str | None = f"{base}{path}"
    visited: set[str] = set()
    items: list = []
    pages = 0

    while url is not None:
        if url in visited:
            raise MirrorError("pagination loop detected in Link header")
        visited.add(url)
        pages += 1
        if pages > MAX_API_PAGES:
            raise MirrorError(f"pagination exceeded {MAX_API_PAGES} pages")
        parsed_url = urllib.parse.urlparse(url)
        if (
            parsed_url.scheme != parsed_base.scheme
            or parsed_url.netloc != parsed_base.netloc
        ):
            raise MirrorError("refused cross-origin pagination URL")

        req = urllib.request.Request(
            url,
            headers={
                "Accept": "application/vnd.github+json",
                "Authorization": f"Bearer {token}",
                "X-GitHub-Api-Version": "2022-11-28",
                "User-Agent": "event-store-adapter-java-gh-packages-520",
            },
            method="GET",
        )
        try:
            with opener.open(req, timeout=timeout) as resp:
                status = resp.status
                body = resp.read().decode("utf-8")
                link_header = resp.headers.get("Link")
        except urllib.error.HTTPError as err:
            code = err.code
            err.close()
            if code == 404 and allow_404 and pages == 1:
                return 404, [], 1
            raise MirrorError(
                f"GitHub API GET {parsed_url.path} failed with HTTP {code}"
            ) from None
        except (urllib.error.URLError, TimeoutError, OSError) as exc:
            raise MirrorError(
                f"GitHub API GET {parsed_url.path} transport error: {exc}"
            ) from exc

        if status != 200:
            raise MirrorError(
                f"GitHub API GET {parsed_url.path} returned unexpected HTTP {status}"
            )
        try:
            payload = json.loads(body)
        except json.JSONDecodeError as exc:
            raise MirrorError(
                f"GitHub API GET {parsed_url.path} returned invalid JSON"
            ) from exc
        if not isinstance(payload, list):
            raise MirrorError(
                f"GitHub API GET {parsed_url.path} returned non-list JSON"
            )
        items.extend(payload)
        next_url = parse_next_link(link_header)
        url = urllib.parse.urljoin(url, next_url) if next_url is not None else None

    return 200, items, pages


@dataclass(frozen=True)
class PreflightTarget:
    owner: str
    expected_repo: str
    target_version: str
    token: str
    api_base: str
    timeout: float


def _check_coordinate_versions(
    target: PreflightTarget,
    entry: dict,
    listed: dict | None,
) -> dict:
    package_name = entry["package_name"]
    if listed is not None:
        linked_repo = (listed.get("repository") or {}).get("full_name")
        if linked_repo is not None and linked_repo != target.expected_repo:
            raise MirrorError(
                f"package {package_name} is linked to {linked_repo}, expected {target.expected_repo}"
            )
    encoded_pkg = urllib.parse.quote(package_name, safe="")
    status, versions_raw, pages = http_get_paginated(
        target.api_base,
        f"/users/{target.owner}/packages/maven/{encoded_pkg}/versions?per_page=100",
        target.token,
        allow_404=True,
        timeout=target.timeout,
    )
    if status == 404:
        if listed is not None:
            raise MirrorError(
                f"inconsistent GitHub Packages state: {package_name} listed in /packages but /versions returned 404"
            )
        return {
            "artifact_id": entry["artifact_id"],
            "package_name": package_name,
            "state": "package_absent",
            "target_version_present": False,
            "versions_checked": 0,
            "pages_fetched": pages,
        }
    version_names = []
    for ver in versions_raw:
        if not isinstance(ver, dict) or not isinstance(ver.get("name"), str):
            raise MirrorError(f"unexpected version object for package {package_name}")
        version_names.append(ver["name"])
    present = target.target_version in version_names
    return {
        "artifact_id": entry["artifact_id"],
        "package_name": package_name,
        "state": "version_present" if present else "version_absent",
        "target_version_present": present,
        "versions_checked": len(version_names),
        "pages_fetched": pages,
    }


def run_preflight(
    coords: dict,
    repository: str,
    token: str,
    api_base: str = DEFAULT_API_BASE,
    timeout: float = 30.0,
) -> dict:
    if repository != coords["repository"]:
        raise MirrorError(
            f"repository mismatch: expected {coords['repository']}, got {repository}"
        )
    if not token:
        raise MirrorError("GitHub token is empty; cannot authenticate preflight")

    owner = urllib.parse.quote(coords["owner"], safe="")
    _, listed_raw, list_pages = http_get_paginated(
        api_base,
        f"/users/{owner}/packages?package_type=maven&per_page=100",
        token,
        allow_404=False,
        timeout=timeout,
    )
    listed_packages: dict[str, dict] = {}
    for item in listed_raw:
        if not isinstance(item, dict) or not isinstance(item.get("name"), str):
            raise MirrorError("unexpected package object in GitHub Packages listing")
        listed_packages[item["name"]] = item

    target_version = coords["version"]
    target = PreflightTarget(
        owner=owner,
        expected_repo=coords["repository"],
        target_version=target_version,
        token=token,
        api_base=api_base,
        timeout=timeout,
    )
    coordinate_results = [
        _check_coordinate_versions(
            target=target,
            entry=entry,
            listed=listed_packages.get(entry["package_name"]),
        )
        for entry in coords["coordinates"]
    ]
    present_coords = [
        r["artifact_id"] for r in coordinate_results if r["target_version_present"]
    ]
    absent_coords = [
        r["artifact_id"] for r in coordinate_results if not r["target_version_present"]
    ]

    if not present_coords:
        decision = "all_absent"
    elif len(present_coords) == len(coords["coordinates"]):
        decision = "conflict_all"
    else:
        decision = "conflict_partial"

    return {
        "repository": repository,
        "version": target_version,
        "decision": decision,
        "package_list_pages": list_pages,
        "present_coordinates": present_coords,
        "absent_coordinates": absent_coords,
        "coordinates": coordinate_results,
    }

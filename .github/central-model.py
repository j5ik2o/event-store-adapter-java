#! /usr/bin/env python3
"""central-rules.py と central-portal.py が共有するデータ型と応答の読み取り。"""

import json
from dataclasses import dataclass, field
from datetime import datetime
from typing import Optional

PROCESSING = frozenset({"PENDING", "VALIDATING", "VALIDATED", "PUBLISHING"})
STATES = PROCESSING | {"PUBLISHED", "FAILED"}
ABSENT = "ABSENT"  # 照会が「無い」（404・400）と返った
QUERY_FAILED = "QUERY_FAILED"
NONE = "none"


class Stop(Exception):
    """公開せずに止める。文には、人が入れる変数の行の形を含める。"""


@dataclass(frozen=True)
class Step:
    name: str
    status: Optional[str]
    conclusion: Optional[str]


@dataclass(frozen=True)
class Job:
    name: str
    run_attempt: int
    started_at: Optional[str]
    completed_at: Optional[str]
    runner_id: Optional[int]
    runner_name: Optional[str]
    steps: tuple


@dataclass(frozen=True)
class Artifact:
    name: str
    expired: bool
    expires_at: Optional[datetime]


@dataclass(frozen=True)
class Run:
    id: int
    created_at: datetime
    head_branch: Optional[str]
    event: str
    jobs: tuple = ()  # filter=all の release ジョブ（数える run だけ読む）
    artifacts: tuple = ()  # 名前が central- で始まるもの（数える run だけ読む）
    attempts: int = 1  # run の run_attempt（試みの数）


@dataclass(frozen=True)
class Status:
    state: str  # STATES、ABSENT、QUERY_FAILED のどれか
    name: Optional[str] = None
    errors: Optional[str] = None


@dataclass(frozen=True)
class Overrides:
    attempts: dict  # (run_id, attempt) -> 'none' か ID
    checked_tags: frozenset


@dataclass(frozen=True)
class Facts:
    version: str
    current_run: int
    current_attempt: int
    now: datetime
    total_runs: int
    runs: tuple
    overrides_text: str
    remote_tags: tuple  # リモートの正式版のタグの名前
    statuses: dict = field(default_factory=dict)  # ID -> Status
    repo1: dict = field(
        default_factory=dict
    )  # 成果物 -> 200・404・それ以外（数）か None（照会の失敗）


@dataclass(frozen=True)
class Decision:
    action: str  # 'upload'、'published'、'wait'
    deployment: str = ""
    waiting: tuple = ()  # 'wait' のとき、処理中の ID


def timestamp(text):
    return datetime.fromisoformat(text.replace("Z", "+00:00")) if text else None


def parse_job(job):
    return Job(
        name=job.get("name", ""),
        run_attempt=int(job.get("run_attempt") or 1),
        started_at=job.get("started_at"),
        completed_at=job.get("completed_at"),
        runner_id=job.get("runner_id"),
        runner_name=job.get("runner_name"),
        steps=tuple(
            Step(step.get("name", ""), step.get("status"), step.get("conclusion"))
            for step in job.get("steps") or ()
        ),
    )


def parse_artifact(artifact):
    return Artifact(
        artifact["name"],
        bool(artifact.get("expired")),
        timestamp(artifact.get("expires_at")),
    )


def check_build_version(output, tag):
    """`gradlew -q properties --property version` の出力から `version: ` の行を1つだけ読み、タグの版と比べる。"""
    lines = [
        line.strip()
        for line in output.replace("\r\n", "\n").replace("\r", "\n").split("\n")
    ]
    values = [
        line[len("version: ") :] for line in lines if line.startswith("version: ")
    ]
    if len(values) != 1:
        raise Stop(f'expected one "version: " line from Gradle, found {len(values)}')
    if f"v{values[0]}" != tag:
        raise Stop(f"Gradle builds {values[0]}, but the tag is {tag}")
    return values[0]


def parse_status(code, body):
    """Portal の status の応答を Status にする。"""
    if code in (400, 404):
        return Status(ABSENT)
    if code != 200:
        return Status(QUERY_FAILED)
    try:
        data = json.loads(body)
    except ValueError:
        return Status(QUERY_FAILED)
    if not isinstance(data, dict):
        return Status(QUERY_FAILED)
    state = data.get("deploymentState")
    if not isinstance(state, str) or state not in STATES:
        return Status(QUERY_FAILED)
    errors = data.get("errors")
    return Status(
        state,
        data.get("deploymentName"),
        json.dumps(errors, ensure_ascii=False) if errors else None,
    )

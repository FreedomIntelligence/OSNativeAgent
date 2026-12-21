"""Evaluator-only readback for the live OS-native Agent on Android.

The probe observes ordinary persisted/runtime surfaces.  It does not send an
Agent event and none of its data is eligible for an Agent prompt.
"""

from __future__ import annotations

import json
import os
import re
import sqlite3
import subprocess
import tempfile
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable, Mapping, Sequence


class AndroidEvaluatorProbeError(RuntimeError):
    """A required evaluator readback could not be established."""


_SERIAL_RE = re.compile(r"^[A-Za-z0-9._:-]+$")
_NOTIFICATION_HEADER_RE = re.compile(
    r"pkg=(?P<package>\S+).*?\bid=(?P<id>-?\d+)\s+"
    r"tag=(?P<tag>\S+).*?\bkey=(?P<key>.+?):\s+"
    r"Notification\(channel=(?P<channel>\S+)"
)
_EXTRA_RE = re.compile(r"^\s*android\.(?P<name>title|text)=String \((?P<value>.*)\)\s*$")
_FLAGS_RE = re.compile(r"\bflags=(?P<flags>[A-Z0-9_|]+)")


ProcessRunner = Callable[..., subprocess.CompletedProcess[Any]]


def parse_notification_record(raw: str) -> dict[str, Any]:
    """Project one ``cmd notification get`` record to stable public fields."""

    first_line = raw.splitlines()[0] if raw.splitlines() else ""
    header = _NOTIFICATION_HEADER_RE.search(first_line)
    if header is None:
        raise AndroidEvaluatorProbeError("Android notification record is malformed")
    flags_match = _FLAGS_RE.search(first_line)
    flags = tuple(
        item
        for item in (flags_match.group("flags").split("|") if flags_match else ())
        if item and item != "0"
    )
    extras: dict[str, str] = {}
    for line in raw.splitlines():
        match = _EXTRA_RE.match(line)
        if match is not None:
            extras[match.group("name")] = match.group("value")
    return {
        "key": header.group("key"),
        "package": header.group("package"),
        "id": int(header.group("id")),
        "tag": None if header.group("tag") == "null" else header.group("tag"),
        "channel": header.group("channel"),
        "flags": flags,
        "is_group_summary": "GROUP_SUMMARY" in flags,
        "title": extras.get("title", ""),
        "text": extras.get("text", ""),
    }


def read_agent_database(
    path: str | Path,
    *,
    session_id: str | None = None,
    now_ms: int | None = None,
) -> dict[str, Any]:
    """Read canonical monitor/session/audit counters from one Agent DB copy."""

    connection = sqlite3.connect(f"file:{Path(path)}?mode=ro", uri=True)
    connection.row_factory = sqlite3.Row
    try:
        monitor_rows = connection.execute(
            "SELECT monitor_id,session_id,source,event_type,package_name,"
            "filter_json,enabled,one_shot,created_at,expires_at,last_hit_at "
            "FROM monitors ORDER BY created_at,monitor_id"
        ).fetchall()
        monitors: list[dict[str, Any]] = []
        for row in monitor_rows:
            if session_id is not None and row["session_id"] != session_id:
                continue
            expires_at = row["expires_at"]
            active = bool(row["enabled"]) and (
                now_ms is None or expires_at is None or int(expires_at) > now_ms
            )
            monitors.append(
                {
                    "monitor_id": row["monitor_id"],
                    "session_id": row["session_id"],
                    "source": row["source"],
                    "event_type": row["event_type"],
                    "package_name": row["package_name"],
                    "filter": json.loads(row["filter_json"] or "{}"),
                    "enabled": bool(row["enabled"]),
                    "active": active,
                    "one_shot": bool(row["one_shot"]),
                    "created_at": int(row["created_at"]),
                    "expires_at": None if expires_at is None else int(expires_at),
                    "last_hit_at": (
                        None if row["last_hit_at"] is None else int(row["last_hit_at"])
                    ),
                }
            )
        session_where = "" if session_id is None else " WHERE session_id=?"
        session_args: tuple[str, ...] = () if session_id is None else (session_id,)
        sessions = [
            dict(row)
            for row in connection.execute(
                "SELECT session_id,title,last_activity,last_event_seq FROM sessions"
                + session_where
                + " ORDER BY last_activity DESC",
                session_args,
            ).fetchall()
        ]
        pending_where = "" if session_id is None else " WHERE session_id=?"
        pending_count = int(
            connection.execute(
                "SELECT COUNT(*) FROM pending" + pending_where, session_args
            ).fetchone()[0]
        )
        audit_where = "" if session_id is None else " WHERE session_id=?"
        audit_rows = connection.execute(
            "SELECT capability_id,backend,decision FROM audit"
            + audit_where
            + " ORDER BY seq",
            session_args,
        ).fetchall()
    finally:
        connection.close()

    active_monitors = [row for row in monitors if row["active"]]
    return {
        "sessions": sessions,
        "session_count": len(sessions),
        "monitors": monitors,
        "active_monitors": active_monitors,
        "active_monitor_count": len(active_monitors),
        "pending_count": pending_count,
        "audit": [dict(row) for row in audit_rows],
        "audit_count": len(audit_rows),
    }


@dataclass
class AndroidEvaluatorProbe:
    """Read Agent-owned Android state without creating an observation channel."""

    serial: str = "emulator-5554"
    adb_path: str | None = None
    package: str = "org.osnative.agent"
    timeout_s: float = 20.0
    process_runner: ProcessRunner = subprocess.run

    def __post_init__(self) -> None:
        if not _SERIAL_RE.fullmatch(self.serial):
            raise ValueError("invalid Android serial")
        if self.adb_path is None:
            sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
            candidate = Path(sdk) / "platform-tools" / "adb" if sdk else None
            self.adb_path = (
                str(candidate) if candidate is not None and candidate.exists() else "adb"
            )
        self._baseline_notification_keys: frozenset[str] = frozenset()

    def _run(
        self,
        arguments: Sequence[str],
        *,
        text: bool = True,
        timeout_s: float | None = None,
    ) -> subprocess.CompletedProcess[Any]:
        try:
            result = self.process_runner(
                [str(self.adb_path), "-s", self.serial, *arguments],
                capture_output=True,
                text=text,
                timeout=timeout_s or self.timeout_s,
                check=False,
            )
        except (OSError, subprocess.SubprocessError) as exc:
            raise AndroidEvaluatorProbeError(f"Android readback could not run: {exc}") from exc
        if result.returncode != 0:
            detail = result.stderr or result.stdout or b""
            if isinstance(detail, bytes):
                detail = detail.decode("utf-8", errors="replace")
            raise AndroidEvaluatorProbeError(
                f"Android readback exited {result.returncode}: {str(detail).strip()[-500:]}"
            )
        return result

    def device_epoch_ms(self) -> int:
        raw = str(self._run(("shell", "date", "+%s%3N")).stdout).strip()
        try:
            return int(raw)
        except ValueError as exc:
            raise AndroidEvaluatorProbeError(
                f"Android clock readback is malformed: {raw!r}"
            ) from exc

    def notification_records(self) -> list[dict[str, Any]]:
        listed = str(self._run(("shell", "cmd", "notification", "list")).stdout)
        keys = [
            line.strip()
            for line in listed.splitlines()
            if line.strip() and f"|{self.package}|" in line
        ]
        records: list[dict[str, Any]] = []
        for key in keys:
            # A notification key contains shell pipe characters.  Pass one
            # quoted on-device command rather than letting ``adb shell`` split it.
            escaped = key.replace("'", "'\\''")
            raw = str(
                self._run(
                    ("shell", f"cmd notification get '{escaped}'"),
                    timeout_s=max(45.0, self.timeout_s),
                ).stdout
            )
            records.append(parse_notification_record(raw))
        return records

    def mark_notifications(self) -> frozenset[str]:
        self._baseline_notification_keys = frozenset(
            row["key"] for row in self.notification_records()
        )
        return self._baseline_notification_keys

    def _database_bytes(self) -> bytes:
        result = self._run(
            (
                "exec-out",
                "run-as",
                self.package,
                "cat",
                "databases/osnative-agent.db",
            ),
            text=False,
        )
        data = result.stdout
        if not isinstance(data, bytes) or not data.startswith(b"SQLite format 3\x00"):
            raise AndroidEvaluatorProbeError("Agent database readback is not SQLite")
        return data

    def store_snapshot(self, *, session_id: str | None = None) -> Mapping[str, Any]:
        data = self._database_bytes()
        temporary = tempfile.NamedTemporaryFile(prefix="osnative-agent-eval-", suffix=".db", delete=False)
        path = Path(temporary.name)
        try:
            temporary.write(data)
            temporary.close()
            return read_agent_database(
                path,
                session_id=session_id,
                now_ms=self.device_epoch_ms(),
            )
        except (OSError, sqlite3.DatabaseError, json.JSONDecodeError) as exc:
            raise AndroidEvaluatorProbeError(f"Agent database readback failed: {exc}") from exc
        finally:
            temporary.close()
            path.unlink(missing_ok=True)

    def snapshot(self, *, session_id: str | None = None) -> Mapping[str, Any]:
        store = dict(self.store_snapshot(session_id=session_id))
        notifications = self.notification_records()
        new_notifications = [
            row for row in notifications if row["key"] not in self._baseline_notification_keys
        ]
        messages = [
            row
            for row in new_notifications
            if row["channel"] == "osnative-agent-messages"
            and row["is_group_summary"] is False
        ]
        questions = [
            row
            for row in new_notifications
            if row["channel"] == "osnative-questions"
            and row["is_group_summary"] is False
        ]
        deadline_monitors = [
            row
            for row in store["active_monitors"]
            if row["source"] == "time" and row["event_type"] == "deadline_reached"
        ]
        return {
            **store,
            "notifications": notifications,
            "new_notifications": new_notifications,
            "message_notifications": messages,
            "message_notification_count": len(messages),
            "message_texts": [str(row["text"]) for row in messages],
            "question_notifications": questions,
            "question_count": len(questions),
            "deadline_monitors": deadline_monitors,
            "deadline_monitor_count": len(deadline_monitors),
        }


__all__ = [
    "AndroidEvaluatorProbe",
    "AndroidEvaluatorProbeError",
    "parse_notification_record",
    "read_agent_database",
]

#!/usr/bin/env python3
"""Reset and verify the five system-App surfaces without touching user data outside OSNative namespaces."""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import subprocess
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Sequence


ROOT = Path(__file__).resolve().parents[1]
SERIAL_PATTERN = re.compile(r"^[A-Za-z0-9._:-]+$")
PROVIDERS = (
    ("alarm", "org.osnative.alarm", "org.osnative.alarm.research", "alarms"),
    ("notes", "org.osnative.notes", "org.osnative.notes.research", "notes"),
    (
        "collections",
        "org.osnative.collections",
        "org.osnative.collections.research",
        "collections",
    ),
)
MANAGED_MEDIA = (
    (
        "photos",
        "content://media/external/images/media",
        "Pictures/OSAgent/",
    ),
    (
        "files",
        "content://media/external/file",
        "Download/OS/",
    ),
)


class BaselineError(RuntimeError):
    """Raised when the deterministic system-App baseline cannot be proven."""


def _run(
    adb: str,
    serial: str,
    arguments: Sequence[str],
    *,
    timeout_s: float = 30.0,
) -> str:
    completed = subprocess.run(
        [adb, "-s", serial, *arguments],
        check=False,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        timeout=timeout_s,
    )
    output = completed.stdout.strip().replace("\r", "")
    if completed.returncode != 0:
        raise BaselineError(
            f"ADB command failed ({completed.returncode}): {' '.join(arguments)}: {output}"
        )
    return output


def _provider_result(raw: str) -> dict[str, Any]:
    marker = "result_json="
    if marker not in raw:
        raise BaselineError(f"provider result has no result_json: {raw}")
    encoded = raw.split(marker, 1)[1]
    if encoded.endswith("}]"):
        encoded = encoded[:-2]
    try:
        value = json.loads(encoded)
    except json.JSONDecodeError as exc:
        raise BaselineError(f"provider returned invalid JSON: {raw}") from exc
    if not isinstance(value, dict):
        raise BaselineError("provider result_json is not an object")
    return value


def _call_provider(adb: str, serial: str, authority: str, method: str) -> dict[str, Any]:
    return _provider_result(
        _run(
            adb,
            serial,
            (
                "shell",
                "content",
                "call",
                "--uri",
                f"content://{authority}",
                "--method",
                method,
            ),
        )
    )


def _query_managed_rows(
    adb: str,
    serial: str,
    uri: str,
    relative_path: str,
) -> list[dict[str, Any]]:
    remote = (
        "content query "
        f"--uri {uri} "
        "--projection _id:_display_name:relative_path:_size "
        f"--where \"relative_path='{relative_path}'\""
    )
    output = _run(adb, serial, ("shell", remote))
    if output == "No result found." or not output:
        return []
    rows: list[dict[str, Any]] = []
    for line in output.splitlines():
        if not line.startswith("Row: "):
            raise BaselineError(f"unexpected MediaStore query output: {output}")
        values: dict[str, Any] = {}
        body = line.split(" ", 2)[2]
        for field in body.split(", "):
            key, separator, value = field.partition("=")
            if not separator:
                raise BaselineError(f"malformed MediaStore row: {line}")
            values[key] = int(value) if key in {"_id", "_size"} else value
        rows.append(values)
    return rows


def _delete_managed_rows(
    adb: str,
    serial: str,
    uri: str,
    relative_path: str,
) -> tuple[int | None, str]:
    remote = (
        # MediaProvider requires an attributable package for deletion. adbd is
        # root here, but UID 0 has no package; execute as com.android.shell.
        "su 2000 content delete "
        f"--uri {uri} "
        f"--where \"relative_path='{relative_path}'\""
    )
    output = _run(adb, serial, ("shell", remote))
    # API 37's root content CLI may return an empty success acknowledgement.
    # The caller still proves the exact mutation with before/after row sets.
    if not output:
        return None, "silent_success"
    match = re.search(r"Deleted\s+(\d+)\s+rows", output)
    if match is None:
        raise BaselineError(f"unexpected MediaStore delete output: {output}")
    return int(match.group(1)), output


def _package_provenance(adb: str, serial: str, package: str) -> dict[str, Any]:
    details = _run(adb, serial, ("shell", "dumpsys", "package", package))
    version_name = re.search(r"^\s*versionName=(\S+)", details, re.MULTILINE)
    version_code = re.search(r"^\s*versionCode=(\d+)", details, re.MULTILINE)
    apk_rows = _run(adb, serial, ("shell", "pm", "path", package)).splitlines()
    apk_path = next((row.removeprefix("package:") for row in apk_rows if row.startswith("package:")), "")
    if not apk_path:
        raise BaselineError(f"package is not installed: {package}")
    apk_hash = _run(adb, serial, ("shell", "sha256sum", apk_path)).split()[0]
    return {
        "package": package,
        "version_name": version_name.group(1) if version_name else None,
        "version_code": int(version_code.group(1)) if version_code else None,
        "apk_path": apk_path,
        "apk_sha256": apk_hash,
    }


def provision(adb: str, serial: str) -> dict[str, Any]:
    if _run(adb, serial, ("get-state",)) != "device":
        raise BaselineError(f"Android device is unavailable: {serial}")
    api_level = int(_run(adb, serial, ("shell", "getprop", "ro.build.version.sdk")))
    if api_level != 37:
        raise BaselineError(f"expected API 37, got API {api_level}")

    app_states: dict[str, Any] = {}
    for app_id, package, authority, collection_key in PROVIDERS:
        before = _call_provider(adb, serial, authority, "state")
        after = _call_provider(adb, serial, authority, "reset")
        verified = _call_provider(adb, serial, authority, "state")
        if after != verified:
            raise BaselineError(f"{app_id} reset response differs from readback")
        if verified.get("count") != 0 or verified.get(collection_key) != []:
            raise BaselineError(f"{app_id} reset did not produce an empty baseline: {verified}")
        app_states[app_id] = {
            "package": package,
            "authority": authority,
            "before_count": before.get("count"),
            "state": verified,
            "state_sha256": hashlib.sha256(
                json.dumps(verified, ensure_ascii=False, sort_keys=True).encode("utf-8")
            ).hexdigest(),
        }

    # Only these two OSNative-owned relative paths are evaluator-managed. Never
    # delete arbitrary Downloads, Pictures, DCIM, or another App's MediaStore rows.
    _run(adb, serial, ("root",))
    _run(adb, serial, ("wait-for-device",))
    media_states: dict[str, Any] = {}
    try:
        if _run(adb, serial, ("shell", "id", "-u")) != "0":
            raise BaselineError("adbd root is required for scoped MediaStore cleanup")
        for app_id, uri, relative_path in MANAGED_MEDIA:
            before = _query_managed_rows(adb, serial, uri, relative_path)
            reported_deleted, delete_ack = _delete_managed_rows(
                adb, serial, uri, relative_path
            )
            after = _query_managed_rows(adb, serial, uri, relative_path)
            if after:
                raise BaselineError(f"managed MediaStore namespace was not empty: {relative_path}")
            observed_deleted = len(before) - len(after)
            if reported_deleted is not None and reported_deleted != observed_deleted:
                raise BaselineError(
                    f"MediaStore delete/readback mismatch for {relative_path}: "
                    f"reported={reported_deleted}, observed={observed_deleted}"
                )
            media_states[app_id] = {
                "uri": uri,
                "relative_path": relative_path,
                "delete_ack": delete_ack,
                "reported_deleted": reported_deleted,
                "observed_deleted": observed_deleted,
                "before": before,
                "after": after,
            }
    finally:
        _run(adb, serial, ("unroot",))
        _run(adb, serial, ("wait-for-device",))

    packages = {
        app_id: _package_provenance(adb, serial, package)
        for app_id, package in (
            ("alarm", "org.osnative.alarm"),
            ("notes", "org.osnative.notes"),
            ("files", "com.google.android.documentsui"),
            ("collections", "org.osnative.collections"),
            ("photos", "com.google.android.apps.photos"),
        )
    }
    return {
        "schema": "osnative.system_app_baseline.v1",
        "recorded_at": datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
        "serial": serial,
        "android_api_level": api_level,
        "device_fingerprint": _run(adb, serial, ("shell", "getprop", "ro.build.fingerprint")),
        "apps": app_states,
        "managed_media": media_states,
        "packages": packages,
        "result": "passed",
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--adb", default="adb")
    parser.add_argument(
        "--output",
        type=Path,
        default=ROOT / ".agent" / "audits" / "osnative-18-current" / "system-baseline.json",
    )
    args = parser.parse_args()
    if not SERIAL_PATTERN.fullmatch(args.serial):
        parser.error("--serial contains unsupported characters")
    try:
        report = provision(args.adb, args.serial)
    except (BaselineError, OSError, subprocess.SubprocessError, ValueError) as exc:
        parser.exit(1, f"ERROR: {exc}\n")
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(
        json.dumps(report, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    print(json.dumps(report, ensure_ascii=False, indent=2, sort_keys=True))
    print(f"System baseline manifest: {args.output}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

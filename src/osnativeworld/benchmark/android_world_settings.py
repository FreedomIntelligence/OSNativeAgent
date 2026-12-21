"""Restore and attest v1 App locale settings at an episode boundary.

Legacy business RESET receivers do not all reset WorldSettings. Stop product
processes before removing this one preference (and Android's backup), so both
the disk state and process-local cache use the documented v1 defaults. This
does not clear business data, credentials, permissions, or the Agent runtime.
"""
from __future__ import annotations

import shlex
import xml.etree.ElementTree as ET
from collections.abc import Callable, Sequence

V1_SETTINGS = {"world_id": "", "locale": "en-US", "currency": "USD", "timezone": "Asia/Shanghai"}
WORLD_PACKAGES = tuple(
    [f"com.dynamicworld.{app}" for app in (
        "fooddelivery", "healthmanager", "hotelbooking", "shopping", "smarthome",
        "ticketbooking", "calendar", "sms", "payment", "gallery", "email",
    )]
    + [f"com.phoneuse.{app}" for app in ("mqq", "mdidi", "mgaode", "mweibo")]
    + [f"org.osnative.{app}" for app in ("notes", "alarm", "collections")]
)
Invoke = Callable[[Sequence[str]], str]


def _path(package: str) -> str:
    if package not in WORLD_PACKAGES:
        raise ValueError(f"Not a product WorldSettings package: {package}")
    return f"/data/data/{package}/shared_prefs/osnative_world_settings.xml"


def _root(invoke: Invoke, command: str) -> str:
    return invoke(("shell", f"su 0 sh -c {shlex.quote(command)}"))


def read_world_settings(invoke: Invoke, package: str) -> dict:
    path = _path(package)
    # Never mistake an unreadable file for absent/default settings. Check the
    # backup first, matching SharedPreferences recovery on the next App start.
    raw = _root(invoke, f"if [ -e {path}.bak ]; then cat {path}.bak; "
                f"elif [ -e {path} ]; then cat {path}; else echo ABSENT; fi").strip()
    if raw == "ABSENT":
        return {"storage": "absent_defaults", "effective": dict(V1_SETTINGS)}
    try:
        tree = ET.fromstring(raw)
        if tree.tag != "map":
            raise ValueError("preference root is not map")
        values = dict(V1_SETTINGS)
        seen = set()
        for node in tree:
            key = node.get("name")
            if key in V1_SETTINGS:
                if node.tag != "string" or key in seen:
                    raise ValueError(f"invalid preference: {key}")
                seen.add(key)
                values[key] = node.text or ""
    except (ET.ParseError, ValueError) as exc:
        raise RuntimeError(f"Invalid WorldSettings readback for {package}") from exc
    return {"storage": "shared_preferences", "effective": values}


def verify_v1_world_settings(invoke: Invoke, packages: Sequence[str]) -> dict:
    observed = {package: read_world_settings(invoke, package) for package in packages}
    wrong = [package for package, value in observed.items() if value["effective"] != V1_SETTINGS]
    if wrong:
        raise RuntimeError("v1 WorldSettings mismatch: " + ", ".join(wrong))
    return {"verified": True, "expected": dict(V1_SETTINGS), "packages": observed}


def restore_v1_world_settings(invoke: Invoke) -> dict:
    installed = {line.removeprefix("package:").strip()
                 for line in invoke(("shell", "pm", "list", "packages")).splitlines()
                 if line.startswith("package:")}
    packages = [package for package in WORLD_PACKAGES if package in installed]
    if not packages:
        raise RuntimeError("No product packages found for v1 WorldSettings reset")
    before = {}
    for package in packages:
        invoke(("shell", "am", "force-stop", package))
        before[package] = read_world_settings(invoke, package)
        path = _path(package)
        _root(invoke, f"rm -f -- {path} {path}.bak")
    receipt = verify_v1_world_settings(invoke, packages)
    return {**receipt, "policy": "cold_process_v1_defaults", "before": before}

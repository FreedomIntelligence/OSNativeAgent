"""Bounded Android OS/controller bridge used by the canonical Agent body.

ADB is a research transport below this boundary, not a model capability.  The
public class deliberately exposes only fixed Android operations.  It has no
generic ``shell``/``exec`` method and never accepts a command, component, or
arbitrary Intent action from the model.
"""

from __future__ import annotations

import base64
import binascii
import hashlib
import json
import os
import re
import shlex
import struct
import subprocess
import time
import urllib.parse
import xml.etree.ElementTree as ET
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Mapping, Sequence

from .android_bridge import AndroidSystemBridge, parse_bundle_output
from .android_app_registry import AndroidAppIdentity, AndroidAppRegistry


_PACKAGE_NAME = re.compile(
    r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z0-9_]+)+"
)
_COMPONENT = re.compile(
    # Framework-owned chooser/resolver Activities use the literal package
    # ``android``; ordinary installed Apps retain the dotted package form.
    r"(?P<package>android|[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z0-9_]+)+)"
    r"/(?P<activity>[A-Za-z0-9_.$]+)"
)
_BOUNDS = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")
_IME_SOURCE = re.compile(
    r"type=ime\s+frame=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]"
    r"[^\n]*?\bvisible=(true|false)"
)
_PHONE_NUMBER = re.compile(r"[0-9+*#(). -]{1,64}")
_EMAIL = re.compile(r"[^\s@]+@[^\s@]+\.[^\s@]+")
_INTENT_ACTION = re.compile(r"(?:[A-Za-z][A-Za-z0-9_]*\.)+[A-Za-z][A-Za-z0-9_]*")
_INTENT_EXTRA_KEY = re.compile(r"[A-Za-z][A-Za-z0-9_.]{0,127}")
_MIME_TYPE = re.compile(r"[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*/(?:[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*|\*)")
_SHA256 = re.compile(r"[0-9a-f]{64}")
_RFC3339_TIMESTAMP = re.compile(
    r"\d{4}-\d{2}-\d{2}[Tt]\d{2}:\d{2}:\d{2}"
    r"(?:\.\d+)?(?:[Zz]|[+-]\d{2}:\d{2})"
)
_MAX_ADB_OUTPUT_BYTES = 8 * 1024 * 1024
_MAX_SCREENSHOT_BYTES = 12 * 1024 * 1024
_MAX_UI_XML_BYTES = 2 * 1024 * 1024
_MAX_UI_TEXT_CHARS = 512
_MAX_INPUT_TEXT_CHARS = 500
_MAX_DOCUMENT_NAME_CHARS = 128
_NORMALIZED_COORDINATE_MAX = 1_000
_SYSTEM_UI_PACKAGE = "com.android.systemui"
_CONTROLLER_RESOURCE_PREFIXES = (
    "nav_",
    "tab_",
    "mode_",
    "filter_",
    "btn_back",
    "btn_view_",
    "btn_edit_",
    "thread_",
    "event_",
    # Stable entity cards that only open a user-visible detail surface.  The
    # eventual save/send/pay/cancel controls keep their own action-prefixed
    # resource ids and therefore remain effects.  Without this distinction a
    # read-only detail visit incorrectly poisons a later ``user_ask`` as
    # ``effect_before_user_ask``.
    "contact_",
    "message_",
    "order_",
    "restaurant_",
    "trip_",
)
_CONTROLLER_RESOURCE_IDS = frozenset({
    "btn_search",
})
_DRAFT_RESOURCE_PREFIXES = (
    "draft_",
    "input_",
    "btn_schedule_",
    "duration_",
    "calendar_day_",
    "chip_",
    "room_",
    "select_variant_",
)
_DRAFT_RESOURCE_IDS = frozenset({
    "toggle_keep_event_duration",
})
_NOTIFICATION_PANEL_RESOURCE_ID = "com.android.systemui:id/notification_panel"
_PUBLIC_SYSTEM_CONTROL_RESOURCE_IDS = frozenset({
    "com.android.systemui:id/slider",
})
_PUBLIC_BRIGHTNESS_ACTIVITY = (
    "com.android.systemui.settings.brightness.BrightnessDialog"
)
_NOTIFICATION_STACK_RESOURCE_IDS = frozenset({
    "com.android.systemui:id/notification_stack_scroller",
    "com.android.systemui:id/notification_container_parent",
    "com.android.systemui:id/notification_content",
    "com.android.systemui:id/status_bar_latest_event_content",
})
_NOTIFICATION_ROW_RESOURCE_MARKER = "expandablenotificationrow"
_QUICK_SETTINGS_RESOURCE_MARKERS = (
    "quick_qs",
    "quick_settings",
    "qs_container",
    "qs_footer",
    "qs_panel",
    "tile_layout",
)
_HARNESS_PACKAGE = "com.dynamicworld.harness"
_DOCUMENT_BROKER_COMPONENT = f"{_HARNESS_PACKAGE}/.DocumentBrokerActivity"
_DOCUMENT_BROKER_ACTIVITY = f"{_HARNESS_PACKAGE}.DocumentBrokerActivity"
_PUBLIC_SHARE_SHEET_ACTIVITIES = frozenset({
    "com.android.internal.app.ChooserActivity",
    "com.android.internal.app.ResolverActivity",
})
_SAFE_SYSTEM_GUI_PACKAGES = frozenset({
    "com.android.chrome",
    "org.chromium.chrome",
    "com.google.android.contacts",
    "com.android.contacts",
    "com.google.android.dialer",
    "com.android.dialer",
    "com.google.android.gm",
    "com.android.email",
    "com.google.android.apps.maps",
    "com.android.maps",
    "com.google.android.apps.messaging",
    "com.android.messaging",
    "com.android.settings",
    "com.google.android.settings",
    "com.google.android.settings.intelligence",
    "com.google.android.documentsui",
    "com.android.documentsui",
    "com.google.android.deskclock",
    "com.android.deskclock",
})
_PUBLIC_KEYEVENTS = {
    "home": "KEYCODE_HOME",
    "recents": "KEYCODE_APP_SWITCH",
    "enter": "KEYCODE_ENTER",
    "tab": "KEYCODE_TAB",
    "escape": "KEYCODE_ESCAPE",
    "dpad_up": "KEYCODE_DPAD_UP",
    "dpad_down": "KEYCODE_DPAD_DOWN",
    "dpad_left": "KEYCODE_DPAD_LEFT",
    "dpad_right": "KEYCODE_DPAD_RIGHT",
    "dpad_center": "KEYCODE_DPAD_CENTER",
    "volume_up": "KEYCODE_VOLUME_UP",
    "volume_down": "KEYCODE_VOLUME_DOWN",
    "volume_mute": "KEYCODE_VOLUME_MUTE",
    "media_play_pause": "KEYCODE_MEDIA_PLAY_PAUSE",
}


class AndroidOSBridgeError(RuntimeError):
    """A bounded bridge operation could not produce trustworthy readback."""


@dataclass(frozen=True)
class _ADBResult:
    stdout: bytes
    stderr: bytes
    returncode: int


def _run_adb(
    adb: str,
    serial: str,
    arguments: Sequence[str],
    *,
    timeout_seconds: float,
) -> _ADBResult:
    """Run one bridge-owned ADB invocation without a host shell."""

    try:
        process = subprocess.run(
            [adb, "-s", serial, *arguments],
            check=False,
            capture_output=True,
            timeout=max(0.1, timeout_seconds),
        )
    except subprocess.TimeoutExpired as exc:
        raise AndroidOSBridgeError("android_os_transport_timeout") from exc
    stdout = bytes(process.stdout or b"")
    stderr = bytes(process.stderr or b"")
    if len(stdout) > _MAX_ADB_OUTPUT_BYTES or len(stderr) > _MAX_ADB_OUTPUT_BYTES:
        raise AndroidOSBridgeError("android_os_transport_output_too_large")
    return _ADBResult(stdout, stderr, int(process.returncode))


def _decode(raw: bytes) -> str:
    return raw.decode("utf-8", errors="replace").replace("\r\n", "\n")


def _bounded_text(value: Any, *, limit: int = _MAX_UI_TEXT_CHARS) -> str:
    rendered = str(value or "")
    return rendered if len(rendered) <= limit else rendered[:limit]


def _node_fingerprint(node: Mapping[str, Any]) -> str:
    """Hash stable target semantics while excluding layout/focus churn."""

    target_app = node.get("target_app")
    payload = {
        "package_name": str(node.get("package_name", "")),
        "resource_id": str(node.get("resource_id", "")),
        "class_name": str(node.get("class_name", "")),
        "text": str(node.get("text", "")),
        "content_description": str(node.get("content_description", "")),
        "surface_role": str(node.get("surface_role", "")),
        "clickable": node.get("clickable") is True,
        "enabled": node.get("enabled") is True,
        "checkable": node.get("checkable") is True,
        "checked": node.get("checked") is True,
        "selected": node.get("selected") is True,
        "password": node.get("password") is True,
        "scrollable": node.get("scrollable") is True,
        "target_app_id": (
            str(target_app.get("app_id", ""))
            if isinstance(target_app, Mapping)
            else ""
        ),
    }
    return hashlib.sha256(
        json.dumps(
            payload,
            ensure_ascii=False,
            sort_keys=True,
            separators=(",", ":"),
        ).encode("utf-8")
    ).hexdigest()


def _rectangles_overlap(first: Sequence[int], second: Sequence[int]) -> bool:
    return (
        len(first) == 4
        and len(second) == 4
        and first[0] < second[2]
        and first[2] > second[0]
        and first[1] < second[3]
        and first[3] > second[1]
    )


def _point_in_bounds(x: int, y: int, bounds: Sequence[int]) -> bool:
    return len(bounds) == 4 and bounds[0] <= x < bounds[2] and bounds[1] <= y < bounds[3]


def _normalized_coordinate_to_pixel(value: int, extent: int) -> int:
    if (
        isinstance(value, bool)
        or not isinstance(value, int)
        or not 0 <= value <= _NORMALIZED_COORDINATE_MAX
    ):
        raise ValueError("normalized_coordinate_out_of_range")
    if isinstance(extent, bool) or not isinstance(extent, int) or extent <= 0:
        raise ValueError("invalid_display_extent")
    return min(
        extent - 1,
        round(value * (extent - 1) / _NORMALIZED_COORDINATE_MAX),
    )


def _rfc3339_to_epoch_ms(value: str, *, field_name: str) -> int:
    raw = str(value).strip()
    if not raw:
        raise ValueError(f"{field_name}_must_not_be_empty")
    if _RFC3339_TIMESTAMP.fullmatch(raw) is None:
        raise ValueError(f"invalid_{field_name}_rfc3339")
    normalized = raw[:-1] + "+00:00" if raw.endswith(("Z", "z")) else raw
    try:
        parsed = datetime.fromisoformat(normalized)
        utc_value = parsed.astimezone(timezone.utc)
    except (OverflowError, ValueError) as exc:
        raise ValueError(f"invalid_{field_name}_rfc3339") from exc
    epoch = datetime(1970, 1, 1, tzinfo=timezone.utc)
    delta = utc_value - epoch
    milliseconds = (
        (delta.days * 86_400 + delta.seconds) * 1_000
        + delta.microseconds // 1_000
    )
    if milliseconds < 0:
        raise ValueError(f"invalid_{field_name}_rfc3339")
    return milliseconds


def _accessibility_interaction_class(
    node: Mapping[str, Any],
    nodes: Sequence[Mapping[str, Any]],
) -> str:
    """Classify a fresh accessible tap as controller, draft, or effect.

    The bridge authors this role from the stable Accessibility resource-id
    contract.  Opening an entity/detail/editor is navigation; editing an
    uncommitted field is a draft; final save/send/pay/cart controls and unknown
    targets remain effects.  This keeps the Core conservative without treating
    pure GUI traversal as a completed business intervention.
    """

    def normalized_label(value: Any) -> str:
        return str(value or "").strip().lower().lstrip("\u2190\u2039< ").strip()

    resource_id = str(node.get("resource_id", "")).strip().lower()
    if (
        resource_id in _DRAFT_RESOURCE_IDS
        or resource_id.startswith(_DRAFT_RESOURCE_PREFIXES)
    ):
        return "draft"
    if (
        resource_id in _CONTROLLER_RESOURCE_IDS
        or resource_id.startswith(_CONTROLLER_RESOURCE_PREFIXES)
    ):
        return "controller"
    if re.search(r"(?:^|_)row(?:_|$)", resource_id):
        return "controller"

    labels = {
        normalized_label(node.get("text")),
        normalized_label(node.get("content_description")),
    }
    node_id = node.get("node_id")
    labels.update(
        normalized_label(child.get(field))
        for child in nodes
        if child.get("parent_node_id") == node_id
        for field in ("text", "content_description")
    )
    if labels & {"back", "go back", "navigate up", "up"}:
        return "controller"
    return "effect"


def _launcher_app_identity(
    node: Mapping[str, Any],
    nodes: Sequence[Mapping[str, Any]],
    registry: AndroidAppRegistry,
) -> AndroidAppIdentity | None:
    """Resolve one fresh, clickable launcher icon to a semantic App.

    Launcher traversal stays bounded: only an Accessibility node from the
    current hierarchy whose own/descendant label exactly resolves in the
    task-invariant AppRegistry is accepted.  Raw launcher coordinates and
    unlabeled app-drawer gestures do not use this path.
    """

    if node.get("clickable") is not True or node.get("enabled") is not True:
        return None
    launcher = registry.known_identity_for_package(
        str(node.get("package_name", ""))
    )
    if launcher is None or launcher.app_id != "android_launcher":
        return None

    node_id = node.get("node_id")
    descendants = {node_id} if node_id is not None else set()
    changed = True
    while changed:
        changed = False
        for candidate in nodes:
            candidate_id = candidate.get("node_id")
            if (
                candidate_id is not None
                and candidate.get("parent_node_id") in descendants
                and candidate_id not in descendants
            ):
                descendants.add(candidate_id)
                changed = True

    resolved: dict[str, AndroidAppIdentity] = {}
    for candidate in nodes:
        if candidate is not node and candidate.get("node_id") not in descendants:
            continue
        for field in ("text", "content_description"):
            label = str(candidate.get(field, "")).strip()
            if not label:
                continue
            resolution = registry.resolve(app_name=label)
            identity = resolution.identity
            if (
                resolution.ok
                and identity is not None
                and identity.kind != "android_system_surface"
            ):
                resolved[identity.app_id] = identity
    if len(resolved) != 1:
        return None
    return next(iter(resolved.values()))


def _valid_package(package_name: str) -> str:
    package = str(package_name).strip()
    if _PACKAGE_NAME.fullmatch(package) is None:
        raise ValueError("invalid_android_package_name")
    return package


def _parse_component(value: str) -> tuple[str, str] | None:
    match = _COMPONENT.search(value)
    if match is None:
        return None
    package = match.group("package")
    activity = match.group("activity")
    if activity.startswith("."):
        activity = package + activity
    return package, activity


def _public_system_control_node(
    hierarchy: Mapping[str, Any],
) -> Mapping[str, Any] | None:
    """Return one bounded Settings-owned SystemUI control, never the shade."""

    if hierarchy.get("truncated") is True:
        return None
    nodes = tuple(
        node
        for node in hierarchy.get("nodes", [])
        if isinstance(node, Mapping)
    )
    packages = {
        str(node.get("package_name", "")).strip()
        for node in nodes
        if str(node.get("package_name", "")).strip()
    }
    if packages != {_SYSTEM_UI_PACKAGE}:
        return None
    for node in nodes:
        resource_id = str(node.get("resource_id", ""))
        surface_role = str(node.get("surface_role", ""))
        if (
            resource_id == _NOTIFICATION_PANEL_RESOURCE_ID
            or resource_id in _NOTIFICATION_STACK_RESOURCE_IDS
            or surface_role in {"notification_card", "quick_settings"}
            or any(marker in resource_id for marker in _QUICK_SETTINGS_RESOURCE_MARKERS)
        ):
            return None
    by_id = {node.get("node_id"): node for node in nodes}

    def has_slider_identity(node: Mapping[str, Any]) -> bool:
        if str(node.get("resource_id", "")) in _PUBLIC_SYSTEM_CONTROL_RESOURCE_IDS:
            return True
        # API 37's Compose dialog exports the stable resource ID on its
        # container, with an id-less SeekBar descendant.
        parent_id = node.get("parent_node_id")
        seen = set()
        while isinstance(parent_id, int) and parent_id not in seen:
            seen.add(parent_id)
            parent = by_id.get(parent_id)
            if parent is None:
                break
            if parent.get("resource_id") == "com.android.systemui:id/brightness_dialog_slider":
                return True
            parent_id = parent.get("parent_node_id")
        return False

    controls = [
        node
        for node in nodes
        if has_slider_identity(node)
        and str(node.get("class_name", "")).endswith("SeekBar")
        and node.get("enabled") is True
        and str(node.get("text", "")).strip().casefold() == "display brightness"
    ]
    return controls[0] if len(controls) == 1 else None


def _is_public_brightness_activity(foreground: Mapping[str, Any]) -> bool:
    return (
        foreground.get("ok") is True
        and str(foreground.get("package_name", "")) == _SYSTEM_UI_PACKAGE
        and str(foreground.get("activity", "")) == _PUBLIC_BRIGHTNESS_ACTIVITY
    )


@dataclass
class AndroidOSBridge:
    """Fixed Android OS, Intent, perception, and bounded-GUI controller.

    The bridge uses PackageManager/ActivityManager/UIAutomator/input through
    ADB because this repository runs the Agent on the host in a research
    environment.  That transport is kept entirely below the model-visible
    tool boundary.
    """

    serial: str = "emulator-5554"
    adb: str = ""
    artifact_dir: Path = Path(".osnativeworld-artifacts")
    allowed_gui_packages: tuple[str, ...] = ()
    workspace_package: str = "com.termux"
    app_registry: AndroidAppRegistry | None = None
    screenshot_retention_limit: int | None = 64
    audit_log: list[dict[str, Any]] = field(default_factory=list, init=False, repr=False)
    _notification_shade_visible_hint: bool = field(
        default=False,
        init=False,
        repr=False,
    )

    def __post_init__(self) -> None:
        if not self.adb:
            sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
            candidate = os.path.join(sdk, "platform-tools", "adb") if sdk else ""
            self.adb = os.environ.get("OSNATIVEWORLD_ADB", candidate or "adb")
        self.artifact_dir = Path(self.artifact_dir)
        if self.screenshot_retention_limit is not None and self.screenshot_retention_limit < 1:
            raise ValueError("screenshot_retention_limit must be positive or None")
        self.allowed_gui_packages = tuple(dict.fromkeys(
            _valid_package(item) for item in self.allowed_gui_packages
        ))
        self.workspace_package = _valid_package(self.workspace_package)
        if self.app_registry is None:
            # Keep one global semantic projection registry so foreground and
            # installed-App observations are named consistently.  Tool schemas
            # are narrowed to the phone profile separately.
            self.app_registry = AndroidAppRegistry.from_catalog()

    def _allowed_execution_packages(
        self,
        identity: AndroidAppIdentity,
        *,
        safe_system_only: bool = False,
    ) -> tuple[str, ...]:
        packages = tuple(identity.package_names)
        # Catalog infrastructure/evaluator Apps remain private even if a
        # malformed host configuration accidentally includes their package.
        if not identity.public_execution:
            return ()
        if not self.allowed_gui_packages:
            return packages
        if safe_system_only:
            return tuple(
                package
                for package in packages
                if package in self.allowed_gui_packages
                or package in _SAFE_SYSTEM_GUI_PACKAGES
            )
        if identity.kind != "catalog_app":
            return packages
        return tuple(
            package for package in packages if package in self.allowed_gui_packages
        )

    def _record(self, operation: str, **facts: Any) -> None:
        self.audit_log.append({"operation": operation, **facts})
        if len(self.audit_log) > 512:
            del self.audit_log[:-512]

    def _invoke(
        self,
        operation: str,
        arguments: Sequence[str],
        *,
        timeout_seconds: float,
        allow_failure: bool = False,
    ) -> _ADBResult:
        result = _run_adb(
            self.adb,
            self.serial,
            arguments,
            timeout_seconds=timeout_seconds,
        )
        self._record(
            operation,
            returncode=result.returncode,
            stdout_bytes=len(result.stdout),
            stderr_bytes=len(result.stderr),
        )
        if result.returncode != 0 and not allow_failure:
            raise AndroidOSBridgeError(f"{operation}_failed")
        return result

    def _shell(
        self,
        operation: str,
        argv: Sequence[str],
        *,
        timeout_seconds: float,
        allow_failure: bool = False,
    ) -> _ADBResult:
        # ADB's remote shell historically rejoins arguments.  Supplying one
        # shlex-quoted command preserves literal user data without allowing it
        # to become shell syntax on the device.
        return self._invoke(
            operation,
            ("shell", shlex.join([str(item) for item in argv])),
            timeout_seconds=timeout_seconds,
            allow_failure=allow_failure,
        )

    def _resolve_targeted_intent_component(
        self,
        *,
        package_name: str,
        activity_manager_argv: Sequence[str],
        timeout_seconds: float,
    ) -> str:
        """Resolve one exported public Intent handler inside a semantic App.

        Android 14's shell ActivityManager does not consistently resolve a
        data-bearing implicit Intent after ``setPackage``. PackageManager can
        enumerate the public handlers correctly, so resolution stays below
        the model boundary and the unique matching component is launched.
        """

        intent_arguments: list[str] = []
        for flag in ("-a", "-d", "-t"):
            try:
                index = activity_manager_argv.index(flag)
            except ValueError:
                continue
            if index + 1 >= len(activity_manager_argv):
                return ""
            intent_arguments.extend((flag, str(activity_manager_argv[index + 1])))

        # Prefer Android's own default-handler resolution. Some public
        # editors legitimately expose more than one matching Activity inside
        # the same App (Google Contacts does this), so requiring the raw query
        # result to be globally unique would incorrectly make a standard
        # public Intent unusable. The resolved component is accepted only when
        # it belongs to the already allowlisted semantic target package.
        preferred = self._shell(
            "package_manager_default_intent_surface",
            ["cmd", "package", "resolve-activity", "--brief", *intent_arguments],
            timeout_seconds=max(0.1, timeout_seconds),
            allow_failure=True,
        )
        if preferred.returncode == 0:
            preferred_components = tuple(dict.fromkeys(
                line.strip()
                for line in _decode(preferred.stdout).splitlines()
                if (
                    (parsed := _parse_component(line.strip())) is not None
                    and parsed[0] == package_name
                )
            ))
            if len(preferred_components) == 1:
                return preferred_components[0]

        query = [
            "cmd", "package", "query-activities", "--components",
            *intent_arguments,
        ]
        resolved = self._shell(
            "package_manager_resolve_intent_surface",
            query,
            timeout_seconds=max(0.1, timeout_seconds),
            allow_failure=True,
        )
        if resolved.returncode != 0:
            return ""
        candidates: list[str] = []
        for line in _decode(resolved.stdout).splitlines():
            component = line.strip()
            parsed = _parse_component(component)
            if parsed is not None and parsed[0] == package_name:
                candidates.append(component)
        unique = tuple(dict.fromkeys(candidates))
        return unique[0] if len(unique) == 1 else ""

    def _workspace_exec(
        self,
        *,
        operation_id: str,
        argv: Sequence[str],
        timeout_seconds: float,
    ) -> dict[str, Any]:
        """Execute as the workspace package UID via runas_app, never ADB shell UID."""

        if not operation_id or len(operation_id) > 256:
            raise ValueError("invalid_operation_id")
        package = self.workspace_package
        result = self._shell(
            "device_workspace_exec",
            ("run-as", package, *argv),
            timeout_seconds=timeout_seconds,
            allow_failure=True,
        )
        stdout = _decode(result.stdout)
        stderr = _decode(result.stderr)
        normalized_stderr = stderr.strip().lower()
        unavailable = result.returncode != 0 and (
            normalized_stderr.startswith("run-as: package")
            and (
                "is not debuggable" in normalized_stderr
                or "not found" in normalized_stderr
            )
            or normalized_stderr.startswith("run-as: unknown package")
            or normalized_stderr.startswith("run-as: exec failed for")
        )
        maximum = 64_000
        base = {
            "operation_id": operation_id,
            "attempted": not unavailable,
            "outcome_known": True,
            "command_delivered": not unavailable,
            "route": "device_app_uid_workspace_via_adb_transport",
            "readback": "workspace process exit code and bounded stdout/stderr",
            "execution_identity": "device_workspace_app_uid",
            "workspace_package": package,
            "exit_code": result.returncode,
            "stdout": stdout[:maximum],
            "stderr": stderr[:maximum],
            "stdout_truncated": len(stdout) > maximum,
            "stderr_truncated": len(stderr) > maximum,
            "task_outcome_verified": False,
        }
        if unavailable:
            return base | {
                "ok": False,
                "error": "device_workspace_unavailable",
                "command_delivered": False,
            }
        if result.returncode in {124, 137}:
            return base | {
                "ok": False,
                "error": "device_workspace_command_timeout",
            }
        if result.returncode != 0:
            return base | {"ok": False, "error": "device_workspace_command_failed"}
        return base | {"ok": True}

    def get_workspace_status(
        self,
        *,
        timeout_seconds: float = 10.0,
    ) -> dict[str, Any]:
        """Check the frozen device workspace before exposing its model tools."""

        package = self.workspace_package
        workspace_root = f"/data/data/{package}/files"
        prefix = f"{workspace_root}/usr"
        script = (
            'printf "uid="; /system/bin/id -u; '
            'for name in bash python3 timeout; do '
            'if [ -x "$1/bin/$name" ]; then value=1; else value=0; fi; '
            'printf "%s=%s\\n" "$name" "$value"; '
            'done; '
            'if [ -d "$1/../home" ] && [ -w "$1/../home" ]; '
            'then value=1; else value=0; fi; '
            'printf "home=%s\\n" "$value"'
        )
        result = self._workspace_exec(
            operation_id="workspace_preflight",
            argv=(
                "/system/bin/sh",
                "-c",
                script,
                "osnative-workspace-preflight",
                prefix,
            ),
            timeout_seconds=timeout_seconds,
        )
        if result.get("ok") is not True:
            return result | {"ready": False}

        values: dict[str, str] = {}
        for line in str(result.get("stdout", "")).splitlines():
            key, separator, value = line.partition("=")
            if separator and key in {"uid", "bash", "python3", "timeout", "home"}:
                values[key] = value.strip()
        required = ("bash", "python3", "timeout", "home")
        ready = all(values.get(name) == "1" for name in required)
        return {
            "ok": ready,
            "ready": ready,
            "error": "" if ready else "device_workspace_dependencies_missing",
            "workspace_package": package,
            "execution_identity": "device_workspace_app_uid",
            "uid": values.get("uid", ""),
            "capabilities": {name: values.get(name) == "1" for name in required},
            "route": "device_app_uid_workspace_via_adb_transport",
        }

    def execute_workspace_shell(
        self,
        *,
        operation_id: str,
        command: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        value = str(command)
        if not value.strip() or len(value) > 16_000 or "\x00" in value:
            raise ValueError("invalid_workspace_command")
        workspace_root = f"/data/data/{self.workspace_package}/files"
        prefix = f"{workspace_root}/usr"
        bash = f"{prefix}/bin/bash"
        remote_timeout = f"{max(0.1, timeout_seconds * 0.9):.3f}s"
        return self._workspace_exec(
            operation_id=operation_id,
            argv=(
                "/system/bin/env",
                f"HOME={workspace_root}/home",
                f"PREFIX={prefix}",
                f"PATH={prefix}/bin:/system/bin:/system/xbin",
                f"TMPDIR={prefix}/tmp",
                "LANG=C.UTF-8",
                f"{prefix}/bin/timeout",
                "--signal=KILL",
                remote_timeout,
                bash,
                "-lc",
                f'cd "$HOME" && {value}',
            ),
            timeout_seconds=timeout_seconds,
        )

    def execute_workspace_python(
        self,
        *,
        operation_id: str,
        code: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        value = str(code)
        if not value.strip() or len(value) > 32_000 or "\x00" in value:
            raise ValueError("invalid_workspace_code")
        workspace_root = f"/data/data/{self.workspace_package}/files"
        prefix = f"{workspace_root}/usr"
        bash = f"{prefix}/bin/bash"
        python = f"{prefix}/bin/python3"
        remote_timeout = f"{max(0.1, timeout_seconds * 0.9):.3f}s"
        return self._workspace_exec(
            operation_id=operation_id,
            argv=(
                "/system/bin/env",
                f"HOME={workspace_root}/home",
                f"PREFIX={prefix}",
                f"PATH={prefix}/bin:/system/bin:/system/xbin",
                f"TMPDIR={prefix}/tmp",
                "LANG=C.UTF-8",
                f"{prefix}/bin/timeout",
                "--signal=KILL",
                remote_timeout,
                bash,
                "-lc",
                'cd "$HOME" && exec "$PREFIX/bin/python3" -c "$1"',
                "osnative-python",
                value,
            ),
            timeout_seconds=timeout_seconds,
        )

    @staticmethod
    def _base_result(route: str, readback: str) -> dict[str, Any]:
        return {
            "ok": True,
            "route": route,
            "readback": readback,
            "execution_identity": "trusted_research_instrumentation",
        }

    def list_installed_apps(
        self,
        *,
        include_system: bool = False,
        max_results: int = 200,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        if isinstance(max_results, bool) or not 1 <= int(max_results) <= 500:
            raise ValueError("max_results_out_of_range")
        argv = ["cmd", "package", "list", "packages"]
        if not include_system:
            argv.append("-3")
        result = self._shell(
            "package_manager_list",
            argv,
            timeout_seconds=timeout_seconds,
        )
        packages = sorted({
            line.removeprefix("package:").strip()
            for line in _decode(result.stdout).splitlines()
            if line.startswith("package:")
            and _PACKAGE_NAME.fullmatch(line.removeprefix("package:").strip())
        })
        limit = int(max_results)
        return self._base_result(
            "android_package_manager_via_adb",
            "cmd package list packages",
        ) | {
            "packages": packages[:limit],
            "count": len(packages),
            "returned": min(len(packages), limit),
            "truncated": len(packages) > limit,
            "scope": "all" if include_system else "user",
        }

    def get_app_info(
        self,
        package_name: str,
        *,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        package = _valid_package(package_name)
        dump = self._shell(
            "package_manager_info",
            ("dumpsys", "package", package),
            timeout_seconds=timeout_seconds,
            allow_failure=True,
        )
        text = _decode(dump.stdout)
        installed = dump.returncode == 0 and (
            f"Package [{package}]" in text
            or re.search(r"^\s*versionCode=\d+", text, flags=re.MULTILINE) is not None
        )
        if not installed:
            return {
                "ok": False,
                "error": "app_not_installed",
                "package_name": package,
                "route": "android_package_manager_via_adb",
                "readback": "dumpsys package",
            }

        def match(pattern: str) -> str | None:
            found = re.search(pattern, text, flags=re.MULTILINE)
            return found.group(1).strip() if found else None

        launcher = self._resolve_launcher(
            package,
            timeout_seconds=max(0.1, timeout_seconds / 2),
        )
        return self._base_result(
            "android_package_manager_via_adb",
            "dumpsys package + launcher resolution",
        ) | {
            "package_name": package,
            "installed": True,
            "version_name": match(r"^\s*versionName=([^\s]+)"),
            "version_code": match(r"^\s*versionCode=(\d+)"),
            "first_install_time": match(r"^\s*firstInstallTime=(.+)$"),
            "last_update_time": match(r"^\s*lastUpdateTime=(.+)$"),
            "launcher_available": launcher is not None,
            "launcher_activity": launcher,
        }

    def _resolve_launcher(
        self,
        package: str,
        *,
        timeout_seconds: float,
    ) -> str | None:
        result = self._shell(
            "package_manager_resolve_launcher",
            (
                "cmd", "package", "resolve-activity", "--brief",
                "-a", "android.intent.action.MAIN",
                "-c", "android.intent.category.LAUNCHER",
                package,
            ),
            timeout_seconds=timeout_seconds,
            allow_failure=True,
        )
        if result.returncode != 0:
            return None
        lines = [line.strip() for line in _decode(result.stdout).splitlines() if line.strip()]
        for line in reversed(lines):
            component = _parse_component(line)
            if component is not None and component[0] == package:
                activity = component[1]
                rendered_activity = activity if activity.startswith(package) else activity
                return f"{package}/{rendered_activity}"
        return None

    def get_foreground_activity(
        self,
        *,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        result = self._shell(
            "activity_manager_foreground",
            ("dumpsys", "activity", "activities"),
            timeout_seconds=timeout_seconds,
        )
        text = _decode(result.stdout)
        candidate: tuple[str, str] | None = None
        for marker in (
            r"mResumedActivity:\s*ActivityRecord\{[^\n]*?\s(?:u\d+\s+)?([^\s}]+/[^\s}]+)",
            r"topResumedActivity=ActivityRecord\{[^\n]*?\s(?:u\d+\s+)?([^\s}]+/[^\s}]+)",
            r"ResumedActivity:\s*ActivityRecord\{[^\n]*?\s(?:u\d+\s+)?([^\s}]+/[^\s}]+)",
        ):
            found = re.search(marker, text)
            if found:
                candidate = _parse_component(found.group(1))
                if candidate is not None:
                    break
        if candidate is None:
            return {
                "ok": False,
                "error": "foreground_activity_unavailable",
                "route": "android_activity_manager_via_adb",
                "readback": "dumpsys activity activities",
            }
        package, activity = candidate
        return self._base_result(
            "android_activity_manager_via_adb",
            "dumpsys activity activities",
        ) | {
            "package_name": package,
            "activity": activity,
            "component": f"{package}/{activity}",
        }

    def get_foreground_app(
        self,
        *,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        """Return a model-facing semantic foreground identity.

        Raw package and Activity values remain available to bridge-internal
        Guard/readback code but are deliberately omitted from this projection.
        """

        raw = self.get_foreground_activity(timeout_seconds=timeout_seconds)
        if raw.get("ok") is not True:
            return raw
        identity = self._model_foreground_identity(raw)
        return self._base_result(
            "android_activity_manager_via_adb",
            "dumpsys activity + semantic AppRegistry projection",
        ) | {
            "app": identity,
        }

    def _model_foreground_identity(
        self,
        foreground: Mapping[str, Any],
    ) -> dict[str, Any]:
        """Project exact public Android surfaces without exposing infra Apps."""

        package = str(foreground.get("package_name", "")).strip()
        activity = str(foreground.get("activity", "")).strip()
        if package == "android" and activity in _PUBLIC_SHARE_SHEET_ACTIVITIES:
            return {
                "app_id": "android_share_sheet",
                "display_name": "Android Share Sheet",
                "kind": "android_system_surface",
            }
        if package == _HARNESS_PACKAGE and activity == _DOCUMENT_BROKER_ACTIVITY:
            return {
                "app_id": "android_files",
                "display_name": "Files",
                "kind": "android_system_app",
            }
        registry = self.app_registry or AndroidAppRegistry.from_catalog()
        return registry.model_identity_for_package(package)

    def get_screen_state(
        self,
        *,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        result = self._shell(
            "power_manager_state",
            ("dumpsys", "power"),
            timeout_seconds=timeout_seconds,
        )
        text = _decode(result.stdout)
        wakefulness_match = re.search(r"mWakefulness=([A-Za-z]+)", text)
        interactive_match = re.search(r"mInteractive=(true|false)", text)
        wakefulness = wakefulness_match.group(1).lower() if wakefulness_match else "unknown"
        interactive = (
            interactive_match.group(1) == "true"
            if interactive_match
            else wakefulness == "awake"
        )
        return self._base_result(
            "android_power_manager_via_adb_transport",
            "dumpsys power wakefulness and interactive-state readback",
        ) | {
            "interactive": interactive,
            "screen_state": "awake" if interactive else "asleep",
            "wakefulness": wakefulness,
        }

    def capture_screenshot(
        self,
        *,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        result = self._invoke(
            "surface_flinger_screenshot",
            ("exec-out", "screencap", "-p"),
            timeout_seconds=timeout_seconds,
        )
        png = result.stdout
        if len(png) > _MAX_SCREENSHOT_BYTES:
            raise AndroidOSBridgeError("screenshot_too_large")
        if len(png) < 24 or not png.startswith(b"\x89PNG\r\n\x1a\n"):
            raise AndroidOSBridgeError("invalid_screenshot_png")
        width, height = struct.unpack(">II", png[16:24])
        if width < 1 or height < 1 or width > 16_384 or height > 16_384:
            raise AndroidOSBridgeError("invalid_screenshot_dimensions")
        digest = hashlib.sha256(png).hexdigest()
        self.artifact_dir.mkdir(parents=True, exist_ok=True)
        path = self.artifact_dir / f"screenshot-{digest}.png"
        temporary = self.artifact_dir / f".{path.name}.{os.getpid()}.tmp"
        temporary.write_bytes(png)
        os.replace(temporary, path)
        if self.screenshot_retention_limit is not None:
            artifacts = sorted(
                self.artifact_dir.glob("screenshot-*.png"),
                key=lambda item: (item.stat().st_mtime_ns, item.name),
                reverse=True,
            )
            for stale in artifacts[self.screenshot_retention_limit:]:
                try:
                    stale.unlink()
                except FileNotFoundError:
                    pass
        return self._base_result(
            "android_surface_via_adb",
            "PNG screencap artifact",
        ) | {
            "artifact_ref": f"osnative-screenshot:{digest}",
            "artifact_path": str(path.resolve()),
            "sha256": digest,
            "media_type": "image/png",
            "width": width,
            "height": height,
            "byte_length": len(png),
        }

    def get_ui_hierarchy(
        self,
        *,
        max_nodes: int = 200,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        if isinstance(max_nodes, bool) or not 1 <= int(max_nodes) <= 500:
            raise ValueError("max_nodes_out_of_range")
        xml = self._read_ui_xml(timeout_seconds=timeout_seconds)
        try:
            root = ET.fromstring(xml)
        except ET.ParseError as exc:
            raise AndroidOSBridgeError("invalid_uiautomator_xml") from exc
        nodes: list[dict[str, Any]] = []
        total = 0
        packages: set[str] = set()
        def visit(
            element: ET.Element,
            *,
            parent_node_id: int | None = None,
            notification_surface: bool = False,
            quick_settings_surface: bool = False,
        ) -> None:
            nonlocal total
            if element.tag != "node":
                for child in element:
                    visit(
                        child,
                        parent_node_id=parent_node_id,
                        notification_surface=notification_surface,
                        quick_settings_surface=quick_settings_surface,
                    )
                return
            total += 1
            package = _bounded_text(element.attrib.get("package"), limit=256)
            if package:
                packages.add(package)
            resource_id = _bounded_text(element.attrib.get("resource-id"), limit=256)
            lowered_resource_id = resource_id.casefold()
            is_system_ui = package == _SYSTEM_UI_PACKAGE
            current_quick_settings = is_system_ui and (
                quick_settings_surface
                or any(marker in lowered_resource_id for marker in _QUICK_SETTINGS_RESOURCE_MARKERS)
            )
            current_notification_surface = is_system_ui and not current_quick_settings and (
                notification_surface
                # The stack also contains section headers and management
                # buttons.  Only an ExpandableNotificationRow subtree is a
                # concrete notification card that a GUI agent may open.
                or _NOTIFICATION_ROW_RESOURCE_MARKER in lowered_resource_id
            )
            bounds_match = _BOUNDS.fullmatch(str(element.attrib.get("bounds", "")))
            current_node_id = parent_node_id
            if bounds_match is not None and len(nodes) < int(max_nodes):
                x1, y1, x2, y2 = (int(value) for value in bounds_match.groups())
                current_node_id = len(nodes)
                surface_role = ""
                if current_quick_settings:
                    surface_role = "quick_settings"
                elif current_notification_surface:
                    surface_role = "notification_card"
                node = {
                    "node_id": current_node_id,
                    "text": _bounded_text(element.attrib.get("text")),
                    "content_description": _bounded_text(element.attrib.get("content-desc")),
                    "resource_id": resource_id,
                    "class_name": _bounded_text(element.attrib.get("class"), limit=256),
                    "package_name": package,
                    "clickable": element.attrib.get("clickable") == "true",
                    "enabled": element.attrib.get("enabled") != "false",
                    "checkable": element.attrib.get("checkable") == "true",
                    "checked": element.attrib.get("checked") == "true",
                    "selected": element.attrib.get("selected") == "true",
                    "focusable": element.attrib.get("focusable") == "true",
                    "focused": element.attrib.get("focused") == "true",
                    "password": element.attrib.get("password") == "true",
                    "scrollable": element.attrib.get("scrollable") == "true",
                    "bounds": [x1, y1, x2, y2],
                }
                if parent_node_id is not None:
                    node["parent_node_id"] = parent_node_id
                if surface_role:
                    node["surface_role"] = surface_role
                nodes.append(node)
            for child in element:
                visit(
                    child,
                    parent_node_id=current_node_id,
                    notification_surface=current_notification_surface,
                    quick_settings_surface=current_quick_settings,
                )

        visit(root)
        registry = self.app_registry or AndroidAppRegistry.from_catalog()
        node_view = tuple(nodes)
        for node in nodes:
            launcher_target = _launcher_app_identity(node, node_view, registry)
            if launcher_target is not None:
                node["surface_role"] = "launcher_app_icon"
                node["target_app"] = launcher_target.model_dict()
        for node in nodes:
            node["node_fingerprint_sha256"] = _node_fingerprint(node)
        # A focused editor may be off-screen, recreated by Compose, or omitted
        # by max_nodes while its keyboard remains visible. The bounded App
        # hierarchy cannot establish global IME visibility; ask WindowManager.
        ime_state = self._current_ime_state(
            timeout_seconds=max(0.1, timeout_seconds * 0.2),
        )
        ime_bounds = ime_state.get("ime_bounds")
        if ime_state.get("ime_visible") is True and isinstance(ime_bounds, list):
            for node in nodes:
                bounds = node.get("bounds")
                if isinstance(bounds, list) and _rectangles_overlap(bounds, ime_bounds):
                    node["occluded_by_ime"] = True
                    center_x = (bounds[0] + bounds[2]) // 2
                    center_y = (bounds[1] + bounds[3]) // 2
                    if _point_in_bounds(center_x, center_y, ime_bounds):
                        node["tap_center_occluded_by_ime"] = True
        ime_fingerprint = (
            f"known={ime_state.get('ime_state_known')};"
            f"visible={ime_state.get('ime_visible')};"
            f"bounds={ime_state.get('ime_bounds')}"
        ).encode("utf-8")
        return self._base_result(
            "android_accessibility_via_adb",
            "active-window Accessibility XML plus WindowManager IME occlusion parsed into bounded nodes",
        ) | {
            "nodes": nodes,
            "node_count": total,
            "returned": len(nodes),
            "truncated": total > len(nodes),
            "package_names": sorted(packages),
            "hierarchy_sha256": hashlib.sha256(xml + b"\0" + ime_fingerprint).hexdigest(),
            **ime_state,
        }

    def _current_ime_state(self, *, timeout_seconds: float) -> dict[str, Any]:
        """Read whether the software keyboard currently occludes the display."""

        result = self._shell(
            "window_manager_ime_state",
            ("dumpsys", "window"),
            timeout_seconds=timeout_seconds,
            allow_failure=True,
        )
        if result.returncode != 0:
            return {
                "ime_state_known": False,
                "ime_visible": False,
                "ime_bounds": None,
            }
        matches = list(_IME_SOURCE.finditer(_decode(result.stdout)))
        visible_bounds = [
            [int(match.group(index)) for index in range(1, 5)]
            for match in matches
            if match.group(5) == "true"
            and int(match.group(3)) > int(match.group(1))
            and int(match.group(4)) > int(match.group(2))
        ]
        if visible_bounds:
            bounds = max(
                visible_bounds,
                key=lambda item: (item[2] - item[0]) * (item[3] - item[1]),
            )
            return {
                "ime_state_known": True,
                "ime_visible": True,
                "ime_bounds": bounds,
            }
        return {
            "ime_state_known": bool(matches),
            "ime_visible": False,
            "ime_bounds": None,
        }

    def get_accessibility_hierarchy(
        self,
        *,
        max_nodes: int = 200,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        """Return UI nodes with semantic App ids and fresh-tree node ids."""

        raw = self.get_ui_hierarchy(
            max_nodes=max_nodes,
            timeout_seconds=timeout_seconds,
        )
        registry = self.app_registry or AndroidAppRegistry.from_catalog()
        package_overrides: dict[str, dict[str, Any]] = {}
        if {_HARNESS_PACKAGE, "android"} & set(raw.get("package_names", [])):
            foreground = self.get_foreground_activity(
                timeout_seconds=max(0.1, timeout_seconds * 0.2),
            )
            if foreground.get("ok") is True:
                foreground_package = str(foreground.get("package_name", ""))
                foreground_activity = str(foreground.get("activity", ""))
                if (
                    foreground_package == _HARNESS_PACKAGE
                    and foreground_activity == _DOCUMENT_BROKER_ACTIVITY
                ) or (
                    foreground_package == "android"
                    and foreground_activity in _PUBLIC_SHARE_SHEET_ACTIVITIES
                ):
                    package_overrides[foreground_package] = (
                        self._model_foreground_identity(foreground)
                    )
        projected_nodes: list[dict[str, Any]] = []
        visible_apps: dict[str, dict[str, Any]] = {}
        for node in raw.get("nodes", []):
            if not isinstance(node, dict):
                continue
            package = str(node.get("package_name", ""))
            identity = package_overrides.get(
                package,
                registry.model_identity_for_package(package),
            )
            visible_apps[str(identity["app_id"])] = identity
            target_app = node.get("target_app")
            if isinstance(target_app, Mapping) and target_app.get("app_id"):
                visible_apps[str(target_app["app_id"])] = dict(target_app)
            projected = {
                key: value
                for key, value in node.items()
                if key != "package_name"
            }
            projected["app_id"] = identity["app_id"]
            projected_nodes.append(projected)
        return {
            key: value
            for key, value in raw.items()
            if key not in {"nodes", "package_names"}
        } | {
            "nodes": projected_nodes,
            "visible_apps": sorted(
                visible_apps.values(),
                key=lambda item: str(item["app_id"]),
            ),
            "visible_apps_scope": "current_rendered_screen_only",
            "node_identity_contract": (
                "node_id_is_valid_only_for_this_hierarchy_sha256; "
                "a stable node_fingerprint_sha256 may rebind only to one unique "
                "current node"
            ),
        }

    def _read_ui_xml(self, *, timeout_seconds: float) -> bytes:
        # The shell `uiautomator dump` temporarily unbinds Accessibility
        # services. A concurrent common-user read must not disable the policy's
        # GUI tools. All consumers share this non-suppressing, public UI read.
        result = self._shell(
            "accessibility_hierarchy",
            ("content", "call", "--uri", "content://org.osnative.agent.research.provider/gui",
             "--method", "gui_read_hierarchy"),
            timeout_seconds=timeout_seconds,
        )
        try:
            response = parse_bundle_output(_decode(result.stdout).strip())
            if response.get("ok") is not True:
                raise ValueError("hierarchy provider unavailable")
            xml = base64.b64decode(response["xml_b64"], validate=True)
        except (ValueError, KeyError, TypeError, binascii.Error) as exc:
            raise AndroidOSBridgeError("accessibility_xml_unavailable") from exc
        if not xml or len(xml) > _MAX_UI_XML_BYTES:
            raise AndroidOSBridgeError("accessibility_xml_unavailable")
        return xml

    def _display_size(self, *, timeout_seconds: float) -> tuple[int, int]:
        result = self._shell(
            "window_manager_size",
            ("wm", "size"),
            timeout_seconds=timeout_seconds,
        )
        sizes = re.findall(r"(?:Physical|Override) size:\s*(\d+)x(\d+)", _decode(result.stdout))
        if not sizes:
            raise AndroidOSBridgeError("display_size_unavailable")
        width, height = (int(value) for value in sizes[-1])
        if width < 1 or height < 1 or width > 16_384 or height > 16_384:
            raise AndroidOSBridgeError("invalid_display_size")
        return width, height

    def _ui_fingerprint(self, *, timeout_seconds: float) -> dict[str, Any]:
        screenshot = self._invoke(
            "gui_readback_screenshot",
            ("exec-out", "screencap", "-p"),
            timeout_seconds=timeout_seconds,
        ).stdout
        if not screenshot or len(screenshot) > _MAX_SCREENSHOT_BYTES:
            raise AndroidOSBridgeError("gui_readback_unavailable")
        foreground = self.get_foreground_activity(timeout_seconds=timeout_seconds)
        return {
            "screenshot_sha256": hashlib.sha256(screenshot).hexdigest(),
            "foreground": {
                key: foreground.get(key)
                for key in ("package_name", "activity", "component")
                if key in foreground
            },
        }

    def _model_ui_fingerprint(self, fingerprint: dict[str, Any]) -> dict[str, Any]:
        projected = {
            "screenshot_sha256": fingerprint.get("screenshot_sha256"),
        }
        foreground = fingerprint.get("foreground")
        if isinstance(foreground, dict) and foreground.get("package_name"):
            projected["foreground"] = self._model_foreground_identity(foreground)
        return projected

    def _bounded_gui_action(
        self,
        operation_id: str,
        operation: str,
        argv: Sequence[str],
        *,
        timeout_seconds: float,
        allow_notification_card: bool = False,
        allow_system_control: bool = False,
        allow_launcher_icon: bool = False,
        allow_launcher_surface: bool = False,
        allow_escape_navigation: bool = False,
    ) -> dict[str, Any]:
        budget = max(0.1, timeout_seconds / 3)
        before = self._ui_fingerprint(timeout_seconds=budget)
        foreground_package = str(
            before.get("foreground", {}).get("package_name", "")
        ).strip()
        foreground_activity = str(
            before.get("foreground", {}).get("activity", "")
        ).strip()
        foreground_is_document_broker = (
            foreground_package == _HARNESS_PACKAGE
            and foreground_activity == _DOCUMENT_BROKER_ACTIVITY
        )
        foreground_is_share_sheet = (
            foreground_package == "android"
            and foreground_activity in _PUBLIC_SHARE_SHEET_ACTIVITIES
        )
        registry = self.app_registry or AndroidAppRegistry.from_catalog()
        foreground_identity = registry.known_identity_for_package(foreground_package)
        foreground_is_launcher = (
            foreground_identity is not None
            and foreground_identity.app_id == "android_launcher"
        )
        if (
            self.allowed_gui_packages
            and foreground_package not in self.allowed_gui_packages
            and foreground_package not in _SAFE_SYSTEM_GUI_PACKAGES
            and not foreground_is_document_broker
            and not foreground_is_share_sheet
            # Notification shade is a SystemUI overlay, not an ActivityManager
            # foreground Activity.  On stock Android the underlying launcher or
            # App therefore remains the reported foreground while a fresh,
            # accessibility-verified notification card is visible.  Requiring
            # ``foreground_package == SystemUI`` made every real card tap fail
            # even though the target itself had already been bounded to the
            # public notification surface above.
            and not allow_notification_card
            and not (
                allow_system_control
                and foreground_package == _SYSTEM_UI_PACKAGE
            )
            and not (
                allow_launcher_icon
                and foreground_is_launcher
            )
            and not (
                allow_launcher_surface
                and foreground_is_launcher
            )
            # Back is a controller escape hatch, not authority to interact
            # with the current package.  A launcher gesture, chooser, or OEM
            # overlay may transiently put an out-of-profile Activity in front
            # of the phone.  The GUI subject must be able to leave that
            # surface, while taps/text/swipes there remain blocked.
            and not allow_escape_navigation
        ):
            return {
                "ok": False,
                "attempted": False,
                "error": "gui_foreground_package_not_allowed",
                "operation_id": operation_id,
                "foreground": self._model_foreground_identity(
                    before.get("foreground", {})
                ),
                "route": "bounded_android_gui_via_adb",
            }
        delivered = self._shell(
            operation,
            argv,
            timeout_seconds=budget,
            allow_failure=True,
        )
        if delivered.returncode != 0:
            return {
                "ok": False,
                "attempted": True,
                "error": f"{operation}_delivery_failed",
                "operation_id": operation_id,
                "route": "bounded_android_gui_via_adb",
            }
        # Give WindowManager one bounded scheduling opportunity without hiding
        # an unbounded polling loop inside a model tool.
        time.sleep(0.1)
        after = self._ui_fingerprint(timeout_seconds=budget)
        return self._base_result(
            "bounded_android_gui_via_adb",
            "ADB input delivery + pre/post screenshot/activity fingerprints",
        ) | {
            "operation_id": operation_id,
            "command_delivered": True,
            "before": self._model_ui_fingerprint(before),
            "after": self._model_ui_fingerprint(after),
            "ui_changed": before != after,
            "task_outcome_verified": False,
        }

    def tap(
        self,
        *,
        operation_id: str,
        x: int | None = None,
        y: int | None = None,
        resource_id: str = "",
        node_id: int | None = None,
        hierarchy_sha256: str = "",
        node_fingerprint_sha256: str = "",
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        target: dict[str, Any]
        allow_notification_card = False
        allow_system_control = False
        allow_launcher_icon = False
        launcher_target: AndroidAppIdentity | None = None
        resolved_node: Mapping[str, Any] | None = None
        resolved_nodes: tuple[Mapping[str, Any], ...] = ()
        resolved_resource_id = str(resource_id).strip()
        resolved_hierarchy_sha256 = str(hierarchy_sha256).strip().lower()
        resolved_node_fingerprint = str(node_fingerprint_sha256).strip().lower()
        if resolved_node_fingerprint and node_id is None:
            raise ValueError("node_fingerprint_sha256_requires_node_id")
        if node_id is not None:
            if isinstance(node_id, bool) or not 0 <= int(node_id) <= 499:
                raise ValueError("node_id_out_of_range")
            if _SHA256.fullmatch(resolved_hierarchy_sha256) is None:
                raise ValueError("invalid_hierarchy_sha256")
            if (
                resolved_node_fingerprint
                and _SHA256.fullmatch(resolved_node_fingerprint) is None
            ):
                raise ValueError("invalid_node_fingerprint_sha256")
            if (x is None) != (y is None):
                raise ValueError("tap_coordinates_must_be_a_complete_pair")
            hierarchy = self.get_ui_hierarchy(
                max_nodes=500,
                timeout_seconds=max(0.1, timeout_seconds * 0.4),
            )
            current_sha256 = str(hierarchy.get("hierarchy_sha256", ""))
            node_rebound = False
            if current_sha256 != resolved_hierarchy_sha256:
                matches = [
                    node
                    for node in hierarchy.get("nodes", [])
                    if (
                        resolved_node_fingerprint
                        and node.get("node_fingerprint_sha256")
                        == resolved_node_fingerprint
                    )
                ]
                if len(matches) != 1:
                    return {
                        "ok": False,
                        "attempted": False,
                        "error": "gui_node_snapshot_stale",
                        "operation_id": operation_id,
                        "node_id": int(node_id),
                        "expected_hierarchy_sha256": resolved_hierarchy_sha256,
                        "current_hierarchy_sha256": current_sha256,
                        "node_fingerprint_sha256": resolved_node_fingerprint,
                        "fingerprint_match_count": len(matches),
                        "route": "bounded_android_gui_via_adb",
                    }
                node_rebound = True
            else:
                matches = [
                    node
                    for node in hierarchy.get("nodes", [])
                    if node.get("node_id") == int(node_id)
                ]
            if len(matches) != 1:
                return {
                    "ok": False,
                    "attempted": False,
                    "error": "gui_node_id_not_found",
                    "operation_id": operation_id,
                    "node_id": int(node_id),
                    "hierarchy_sha256": resolved_hierarchy_sha256,
                    "route": "bounded_android_gui_via_adb",
                }
            node = matches[0]
            if (
                resolved_node_fingerprint
                and node.get("node_fingerprint_sha256")
                != resolved_node_fingerprint
            ):
                return {
                    "ok": False,
                    "attempted": False,
                    "error": "gui_node_snapshot_stale",
                    "operation_id": operation_id,
                    "node_id": int(node_id),
                    "expected_hierarchy_sha256": resolved_hierarchy_sha256,
                    "current_hierarchy_sha256": current_sha256,
                    "node_fingerprint_sha256": resolved_node_fingerprint,
                    "fingerprint_match_count": 0,
                    "route": "bounded_android_gui_via_adb",
                }
            resolved_node = node
            resolved_nodes = tuple(
                candidate
                for candidate in hierarchy.get("nodes", [])
                if isinstance(candidate, Mapping)
            )
            node_package = str(node.get("package_name", ""))
            surface_role = str(node.get("surface_role", ""))
            allow_notification_card = (
                node_package == _SYSTEM_UI_PACKAGE
                and surface_role == "notification_card"
            )
            allow_system_control = (
                node_package == _SYSTEM_UI_PACKAGE
                and _public_system_control_node(hierarchy) is node
            )
            if allow_system_control:
                foreground = self.get_foreground_activity(
                    timeout_seconds=max(0.1, timeout_seconds * 0.15),
                )
                allow_system_control = _is_public_brightness_activity(foreground)
            if (
                node_package == _SYSTEM_UI_PACKAGE
                and not allow_notification_card
                and not allow_system_control
            ):
                return {
                    "ok": False,
                    "attempted": False,
                    "error": "gui_system_ui_target_not_notification_card",
                    "operation_id": operation_id,
                    "node_id": int(node_id),
                    "hierarchy_sha256": resolved_hierarchy_sha256,
                    "route": "bounded_android_gui_via_adb",
                }
            bounds = node.get("bounds")
            if (
                node.get("enabled") is not True
                or (
                    node.get("clickable") is not True
                    and not allow_notification_card
                    and not allow_system_control
                )
                or not isinstance(bounds, list)
                or len(bounds) != 4
                or any(isinstance(value, bool) or not isinstance(value, int) for value in bounds)
            ):
                return {
                    "ok": False,
                    "attempted": False,
                    "error": "gui_node_not_clickable",
                    "operation_id": operation_id,
                    "node_id": int(node_id),
                    "hierarchy_sha256": resolved_hierarchy_sha256,
                    "route": "bounded_android_gui_via_adb",
                }
            x1, y1, x2, y2 = bounds
            provided_coordinates = None
            if x is not None and y is not None:
                provided_coordinates = {
                    "x": x,
                    "y": y,
                    "inside_current_bounds": x1 <= x < x2 and y1 <= y < y2,
                }
            if (
                allow_system_control
                and x is not None
                and y is not None
                and x1 <= x < x2
                and y1 <= y < y2
            ):
                x, y = int(x), int(y)
            else:
                x = (x1 + x2) // 2
                y = (y1 + y2) // 2
            target = {
                "node_id": int(node.get("node_id", node_id)),
                "expected_node_id": int(node_id),
                "hierarchy_sha256": current_sha256,
                "expected_hierarchy_sha256": resolved_hierarchy_sha256,
                "node_fingerprint_sha256": resolved_node_fingerprint,
                "node_rebound": node_rebound,
                "resource_id": str(node.get("resource_id", "")),
                "bounds": list(bounds),
                "x": x,
                "y": y,
            }
            if provided_coordinates is not None:
                target["provided_coordinates"] = provided_coordinates
            resolved_resource_id = str(node.get("resource_id", "")).strip()
            ime_bounds = hierarchy.get("ime_bounds")
            if (
                hierarchy.get("ime_visible") is True
                and isinstance(ime_bounds, list)
                and _point_in_bounds(int(x), int(y), ime_bounds)
            ):
                return {
                    "ok": False,
                    "attempted": False,
                    "error": "gui_node_occluded_by_ime",
                    "operation_id": operation_id,
                    "target": target,
                    "ime_bounds": ime_bounds,
                    "route": "bounded_android_gui_via_adb",
                }
        elif resolved_resource_id:
            if resolved_hierarchy_sha256:
                raise ValueError("hierarchy_sha256_requires_node_id")
            if (x is None) != (y is None):
                raise ValueError("tap_coordinates_must_be_a_complete_pair")
            hierarchy = self.get_ui_hierarchy(
                max_nodes=500,
                timeout_seconds=max(0.1, timeout_seconds * 0.4),
            )
            matches = [
                node
                for node in hierarchy.get("nodes", [])
                if node.get("resource_id") == resolved_resource_id
            ]
            if len(matches) != 1:
                return {
                    "ok": False,
                    "attempted": False,
                    "error": (
                        "gui_resource_id_not_found"
                        if not matches
                        else "gui_resource_id_not_unique"
                    ),
                    "operation_id": operation_id,
                    "resource_id": resolved_resource_id,
                    "route": "bounded_android_gui_via_adb",
                }
            node = matches[0]
            resolved_node = node
            resolved_nodes = tuple(
                candidate
                for candidate in hierarchy.get("nodes", [])
                if isinstance(candidate, Mapping)
            )
            node_package = str(node.get("package_name", ""))
            surface_role = str(node.get("surface_role", ""))
            allow_notification_card = (
                node_package == _SYSTEM_UI_PACKAGE
                and surface_role == "notification_card"
            )
            allow_system_control = (
                node_package == _SYSTEM_UI_PACKAGE
                and _public_system_control_node(hierarchy) is node
            )
            if allow_system_control:
                foreground = self.get_foreground_activity(
                    timeout_seconds=max(0.1, timeout_seconds * 0.15),
                )
                allow_system_control = _is_public_brightness_activity(foreground)
            if (
                node_package == _SYSTEM_UI_PACKAGE
                and not allow_notification_card
                and not allow_system_control
            ):
                return {
                    "ok": False,
                    "attempted": False,
                    "error": "gui_system_ui_target_not_notification_card",
                    "operation_id": operation_id,
                    "resource_id": resolved_resource_id,
                    "route": "bounded_android_gui_via_adb",
                }
            bounds = node.get("bounds")
            if (
                node.get("enabled") is not True
                or (
                    node.get("clickable") is not True
                    and not allow_notification_card
                    and not allow_system_control
                )
                or not isinstance(bounds, list)
                or len(bounds) != 4
                or any(isinstance(value, bool) or not isinstance(value, int) for value in bounds)
            ):
                return {
                    "ok": False,
                    "attempted": False,
                    "error": "gui_resource_id_not_clickable",
                    "operation_id": operation_id,
                    "resource_id": resolved_resource_id,
                    "route": "bounded_android_gui_via_adb",
                }
            x1, y1, x2, y2 = bounds
            provided_coordinates = None
            if x is not None and y is not None:
                # Some OpenAI-compatible providers eagerly populate optional
                # integer fields (commonly with zero).  Once an exact current
                # resource-id resolves to one clickable node, it is safer and
                # more stable than either a model-estimated or stale point.
                # Retain the point as audit metadata but always tap the current
                # node centre.
                provided_coordinates = {
                    "x": x,
                    "y": y,
                    "inside_current_bounds": x1 <= x < x2 and y1 <= y < y2,
                }
            if (
                allow_system_control
                and x is not None
                and y is not None
                and x1 <= x < x2
                and y1 <= y < y2
            ):
                x, y = int(x), int(y)
            else:
                x = (x1 + x2) // 2
                y = (y1 + y2) // 2
            target = {
                "resource_id": resolved_resource_id,
                "bounds": list(bounds),
                "x": x,
                "y": y,
            }
            if provided_coordinates is not None:
                target["provided_coordinates"] = provided_coordinates
            ime_bounds = hierarchy.get("ime_bounds")
            if (
                hierarchy.get("ime_visible") is True
                and isinstance(ime_bounds, list)
                and _point_in_bounds(int(x), int(y), ime_bounds)
            ):
                return {
                    "ok": False,
                    "attempted": False,
                    "error": "gui_node_occluded_by_ime",
                    "operation_id": operation_id,
                    "target": target,
                    "ime_bounds": ime_bounds,
                    "route": "bounded_android_gui_via_adb",
                }
        else:
            if resolved_hierarchy_sha256:
                raise ValueError("hierarchy_sha256_requires_node_id")
            if x is None or y is None:
                raise ValueError("tap_requires_resource_id_or_coordinates")
            target = {"x": x, "y": y}
            if self._notification_shade_visible_hint:
                # Back/Home or a gesture can dismiss the shade without going
                # through close_notification_shade(). Reconcile the hint with
                # this fresh private hierarchy before restricting App taps.
                hierarchy = self.get_ui_hierarchy(
                    max_nodes=500,
                    timeout_seconds=max(0.1, timeout_seconds * 0.4),
                )
                nodes = hierarchy.get("nodes", [])
                app_surface = bool(nodes) and all(
                    isinstance(node, Mapping)
                    and isinstance(node.get("package_name"), str)
                    and bool(node["package_name"])
                    and node["package_name"] != _SYSTEM_UI_PACKAGE
                    for node in nodes
                )
                if app_surface:
                    self._notification_shade_visible_hint = False
                else:
                    # No node data or an actual SystemUI surface cannot prove
                    # dismissal. Continue to allow only a rendered card; no
                    # node details are exposed to the screenshot-only model.
                    notification_targets = [
                        node
                        for node in nodes
                        if (
                            isinstance(node, Mapping)
                            and node.get("package_name") == _SYSTEM_UI_PACKAGE
                            and node.get("surface_role") == "notification_card"
                            and isinstance(node.get("bounds"), list)
                            and len(node["bounds"]) == 4
                            and _point_in_bounds(int(x), int(y), node["bounds"])
                        )
                    ]
                    if not notification_targets:
                        return {
                            "ok": False,
                            "attempted": False,
                            "error": "gui_system_ui_target_not_notification_card",
                            "operation_id": operation_id,
                            "route": "bounded_android_gui_via_adb",
                        }
                    allow_notification_card = True
            foreground = self.get_foreground_activity(
                timeout_seconds=max(0.1, timeout_seconds * 0.2),
            )
            if _is_public_brightness_activity(foreground):
                # Screenshot-only agents select a point, not a node ID. Use
                # the same public slider contract as node taps and swipes;
                # keep the identity/bounds check internal to this controller.
                hierarchy = self.get_ui_hierarchy(
                    max_nodes=500,
                    timeout_seconds=max(0.1, timeout_seconds * 0.25),
                )
                control = _public_system_control_node(hierarchy)
                bounds = control.get("bounds") if control is not None else None
                allow_system_control = bool(
                    isinstance(bounds, list)
                    and len(bounds) == 4
                    and all(isinstance(value, int) and not isinstance(value, bool) for value in bounds)
                    and _point_in_bounds(int(x), int(y), bounds)
                )
            if (
                str(foreground.get("package_name", "")) == _SYSTEM_UI_PACKAGE
                and not allow_notification_card
                and not allow_system_control
            ):
                return {
                    "ok": False,
                    "attempted": False,
                    "error": "gui_system_ui_coordinate_not_allowed",
                    "operation_id": operation_id,
                    "route": "bounded_android_gui_via_adb",
                }
        if resolved_node is not None:
            registry = self.app_registry or AndroidAppRegistry.from_catalog()
            launcher_target = _launcher_app_identity(
                resolved_node,
                resolved_nodes,
                registry,
            )
            if launcher_target is not None:
                execution_packages = self._allowed_execution_packages(
                    launcher_target,
                    safe_system_only=True,
                )
                if not execution_packages:
                    self._record(
                        "semantic_app_execution_denied",
                        operation_id=operation_id,
                        app_id=launcher_target.app_id,
                        reason="semantic_app_not_allowed",
                        source="launcher_app_icon",
                    )
                    return {
                        "ok": False,
                        "attempted": False,
                        "error": "app_unavailable",
                        "operation_id": operation_id,
                        "app": launcher_target.model_dict(),
                        "route": "bounded_android_gui_via_adb",
                    }
                allow_launcher_icon = True
                target["launcher_app"] = launcher_target.model_dict()
        width, height = self._display_size(timeout_seconds=max(0.1, timeout_seconds / 4))
        if not 0 <= x < width or not 0 <= y < height:
            raise ValueError("tap_coordinate_out_of_display")
        result = self._bounded_gui_action(
            operation_id,
            "gui_tap",
            ("input", "tap", str(x), str(y)),
            timeout_seconds=timeout_seconds * 0.75,
            allow_notification_card=allow_notification_card,
            allow_system_control=allow_system_control,
            allow_launcher_icon=allow_launcher_icon,
        )
        if allow_notification_card and result.get("command_delivered") is True:
            self._notification_shade_visible_hint = False
        # The bridge, rather than the model, authors this marker from the fresh
        # accessibility target. Coordinate-only and unknown controls remain
        # task effects by default.
        interaction_class = "controller" if allow_notification_card else "effect"
        if launcher_target is not None:
            interaction_class = "controller"
        elif resolved_node is not None and not allow_notification_card:
            interaction_class = _accessibility_interaction_class(
                resolved_node,
                resolved_nodes,
            )
        return result | {
            "target": target,
            "display": {"width": width, "height": height},
            "interaction_class": interaction_class,
        }

    def tap_normalized(
        self,
        *,
        operation_id: str,
        x: int,
        y: int,
        resource_id: str = "",
        node_id: int | None = None,
        hierarchy_sha256: str = "",
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        width, height = self._display_size(
            timeout_seconds=max(0.1, timeout_seconds * 0.2),
        )
        physical_x = _normalized_coordinate_to_pixel(x, width)
        physical_y = _normalized_coordinate_to_pixel(y, height)
        result = self.tap(
            operation_id=operation_id,
            x=physical_x,
            y=physical_y,
            resource_id=resource_id,
            node_id=node_id,
            hierarchy_sha256=hierarchy_sha256,
            timeout_seconds=max(0.1, timeout_seconds * 0.8),
        )
        physical_target = result.get("target")
        return result | {
            "target": {
                "x": int(x),
                "y": int(y),
                "coordinate_space": "normalized_1000",
            },
            "physical_target": (
                dict(physical_target)
                if isinstance(physical_target, Mapping)
                else {"x": physical_x, "y": physical_y}
            ),
            "display": {"width": width, "height": height},
        }

    def type_text(
        self,
        *,
        operation_id: str,
        text: str,
        node_id: int | None = None,
        hierarchy_sha256: str = "",
        node_fingerprint_sha256: str = "",
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        value = str(text)
        if not value or len(value) > _MAX_INPUT_TEXT_CHARS:
            raise ValueError("invalid_gui_input_text_length")
        if any((ord(char) < 32 and char not in "\n\r\t") or ord(char) == 127 for char in value):
            raise ValueError("invalid_gui_input_text_characters")
        if node_id is None and any(char in "\n\r\t" for char in value):
            # Multiline text is valid editor input, but must use the identity-
            # bound/base64 Accessibility route, never shell input text.
            raise ValueError("gui_multiline_input_requires_node_target")
        unicode_input = any(ord(char) > 126 for char in value)
        node_target: dict[str, Any] | None = None
        node_package_name = ""
        node_class_name = ""
        previous_text = ""
        resolved_node_fingerprint = str(node_fingerprint_sha256).strip().lower()
        if resolved_node_fingerprint and node_id is None:
            raise ValueError("node_fingerprint_sha256_requires_node_id")
        if node_id is not None:
            if isinstance(node_id, bool) or not 0 <= int(node_id) <= 499:
                raise ValueError("node_id_out_of_range")
            expected_sha256 = str(hierarchy_sha256).strip().lower()
            if _SHA256.fullmatch(expected_sha256) is None:
                raise ValueError("invalid_hierarchy_sha256")
            if (
                resolved_node_fingerprint
                and _SHA256.fullmatch(resolved_node_fingerprint) is None
            ):
                raise ValueError("invalid_node_fingerprint_sha256")
            hierarchy = self.get_ui_hierarchy(
                max_nodes=500,
                timeout_seconds=max(0.1, timeout_seconds * 0.34),
            )
            current_sha256 = str(hierarchy.get("hierarchy_sha256", ""))
            node_rebound = False
            if current_sha256 != expected_sha256:
                matches = [
                    node
                    for node in hierarchy.get("nodes", [])
                    if (
                        resolved_node_fingerprint
                        and node.get("node_fingerprint_sha256")
                        == resolved_node_fingerprint
                    )
                ]
                if len(matches) != 1:
                    return {
                        "ok": False,
                        "attempted": False,
                        "error": "gui_node_snapshot_stale",
                        "operation_id": operation_id,
                        "node_id": int(node_id),
                        "expected_hierarchy_sha256": expected_sha256,
                        "current_hierarchy_sha256": current_sha256,
                        "node_fingerprint_sha256": resolved_node_fingerprint,
                        "fingerprint_match_count": len(matches),
                        "route": "bounded_android_gui_via_adb",
                    }
                node_rebound = True
            else:
                matches = [
                    node for node in hierarchy.get("nodes", [])
                    if node.get("node_id") == int(node_id)
                ]
            if len(matches) != 1:
                return {
                    "ok": False,
                    "attempted": False,
                    "error": "gui_node_id_not_found",
                    "operation_id": operation_id,
                    "node_id": int(node_id),
                    "hierarchy_sha256": expected_sha256,
                    "route": "bounded_android_gui_via_adb",
                }
            node = matches[0]
            if (
                resolved_node_fingerprint
                and node.get("node_fingerprint_sha256")
                != resolved_node_fingerprint
            ):
                return {
                    "ok": False,
                    "attempted": False,
                    "error": "gui_node_snapshot_stale",
                    "operation_id": operation_id,
                    "node_id": int(node_id),
                    "expected_hierarchy_sha256": expected_sha256,
                    "current_hierarchy_sha256": current_sha256,
                    "node_fingerprint_sha256": resolved_node_fingerprint,
                    "fingerprint_match_count": 0,
                    "route": "bounded_android_gui_via_adb",
                }
            if node.get("password") is True:
                return {
                    "ok": False,
                    "attempted": False,
                    "outcome_known": True,
                    "command_delivered": False,
                    "error": "gui_unicode_input_password_field_rejected",
                    "operation_id": operation_id,
                    "node_id": int(node_id),
                    "hierarchy_sha256": expected_sha256,
                    "route": "bounded_android_gui_via_adb",
                    "readback": "fresh Accessibility node marked password=true",
                }
            class_name = str(node.get("class_name", ""))
            bounds = node.get("bounds")
            if (
                node.get("enabled") is not True
                or node.get("clickable") is not True
                or not class_name.endswith(
                    ("EditText", "AutoCompleteTextView", "MultiAutoCompleteTextView")
                )
                or not isinstance(bounds, list)
                or len(bounds) != 4
                or any(
                    isinstance(coordinate, bool) or not isinstance(coordinate, int)
                    for coordinate in bounds
                )
            ):
                return {
                    "ok": False,
                    "attempted": False,
                    "error": "gui_node_not_text_editable",
                    "operation_id": operation_id,
                    "node_id": int(node_id),
                    "hierarchy_sha256": expected_sha256,
                    "route": "bounded_android_gui_via_adb",
                }
            x1, y1, x2, y2 = bounds
            focus_x = (x1 + x2) // 2
            focus_y = (y1 + y2) // 2
            width, height = self._display_size(
                timeout_seconds=max(0.1, timeout_seconds * 0.08),
            )
            if not 0 <= focus_x < width or not 0 <= focus_y < height:
                raise ValueError("tap_coordinate_out_of_display")
            node_target = {
                "node_id": int(node.get("node_id", node_id)),
                "expected_node_id": int(node_id),
                "hierarchy_sha256": current_sha256,
                "expected_hierarchy_sha256": expected_sha256,
                "node_fingerprint_sha256": resolved_node_fingerprint,
                "node_rebound": node_rebound,
                "resource_id": str(node.get("resource_id", "")),
                "bounds": list(bounds),
                "x": focus_x,
                "y": focus_y,
                "content_description": str(node.get("content_description", "")),
            }
            node_package_name = str(node.get("package_name", ""))
            node_class_name = class_name
            previous_text = str(node.get("text", ""))
        elif hierarchy_sha256:
            raise ValueError("hierarchy_sha256_requires_node_id")
        elif unicode_input:
            return {
                "ok": False,
                "attempted": False,
                "outcome_known": True,
                "command_delivered": False,
                "error": "gui_unicode_input_requires_node_target",
                "operation_id": operation_id,
                "route": "bounded_android_gui_via_adb",
                "readback": "Unicode input requires a fresh editable Accessibility node",
            }

        return self._deliver_gui_text(
            operation_id=operation_id,
            value=value,
            node_target=node_target,
            node_package_name=node_package_name,
            node_class_name=node_class_name,
            previous_text=previous_text,
            timeout_seconds=timeout_seconds,
        )

    def _deliver_gui_text(
        self,
        *,
        operation_id: str,
        value: str,
        node_target: dict[str, Any] | None,
        node_package_name: str,
        node_class_name: str,
        previous_text: str,
        timeout_seconds: float,
    ) -> dict[str, Any]:
        # A targeted fill must not tap coordinates under an open keyboard and
        # then type into whichever field retained focus. Use the existing
        # identity-bound Accessibility setter for ASCII and Unicode alike.

        if node_target is not None:
            internal = AndroidSystemBridge(
                serial=self.serial,
                adb=self.adb,
            ).gui_input_set_text(
                text=value,
                package_name=node_package_name,
                resource_id=str(node_target["resource_id"]),
                class_name=node_class_name,
                bounds=tuple(int(item) for item in node_target["bounds"]),
                previous_text=previous_text,
                readback_timeout_ms=min(
                    5_000,
                    max(500, int(timeout_seconds * 250)),
                ),
                timeout_seconds=max(1.0, timeout_seconds * 0.5),
            )
            result = {
                "ok": internal.get("ok") is True,
                "attempted": bool(internal.get("attempted", False)),
                "outcome_known": bool(internal.get("outcome_known", True)),
                "command_delivered": bool(internal.get("command_delivered", False)),
                "operation_id": operation_id,
                "route": "android_accessibility_action_set_text",
                "readback": "Accessibility target identity + ACTION_SET_TEXT result",
                "input_delivery": "accessibility_action_set_text",
            }
            if internal.get("ok") is not True:
                result["error"] = str(
                    internal.get("error") or "gui_input_set_text_failed"
                )
        else:
            operation = "gui_type_text"
            encoded = value.replace("%", "%25").replace(" ", "%s")
            argv = ("input", "text", encoded)
            result = self._bounded_gui_action(
                operation_id,
                operation,
                argv,
                timeout_seconds=timeout_seconds,
            )
        response = result | {
            "text_length": len(value),
            "text_sha256": hashlib.sha256(value.encode("utf-8")).hexdigest(),
            "replace_requested": node_target is not None,
            "previous_text_length": len(previous_text),
            # Text entry changes only an editable draft. A later explicit
            # submit/confirm control is the business effect.
            "interaction_class": "draft",
        }
        if node_target is not None:
            response["target"] = node_target
            response["node_targeted"] = True
            # The Android setter refreshes the actual Accessibility source
            # node and compares its text after the action. That identity-bound
            # receipt remains valid when the IME moves an unlabelled editor;
            # another XML dump cannot recover identity from its old bounds.
            if (
                internal.get("ok") is True
                and internal.get("outcome_known") is True
                and internal.get("command_delivered") is True
                and internal.get("target_identity_verified") is True
                and internal.get("readback_verified") is True
                and internal.get("text_sha256") == response["text_sha256"]
            ):
                response.update({
                    "text_readback_verified": True,
                    "observed_text_length": len(value),
                    "observed_text_sha256": response["text_sha256"],
                    "readback": "Accessibility source-node identity and verified text receipt",
                })
                return response
            should_reconcile = result.get("ok") is True or (
                result.get("command_delivered") is True
                and result.get("outcome_known") is False
            )
            if should_reconcile:
                try:
                    verification = self.get_ui_hierarchy(
                        max_nodes=500,
                        # UIAutomator dump commonly needs 2–3 seconds on the
                        # benchmark AVD. _read_ui_xml splits this budget across
                        # dump/read/cleanup, so a 15-second outer bound gives
                        # the dump a bounded 5 seconds rather than a flaky 2.
                        timeout_seconds=max(15.0, timeout_seconds * 0.5),
                    )
                except AndroidOSBridgeError:
                    response.update({
                        "ok": False,
                        "attempted": True,
                        "outcome_known": False,
                        "error": "gui_text_readback_unavailable",
                    })
                    return response
                # Text reflow or a keyboard can move a resource-id-less editor
                # after ACTION_SET_TEXT. Its old bounds no longer identify the
                # field (and may now belong to a different editor). Prefer an
                # explicit semantic label, scoped to the same package/class;
                # require uniqueness and still verify the exact entered text.
                candidates = []
                description = node_target.get("content_description", "")
                for node in verification.get("nodes", []):
                    if node.get("package_name") != node_package_name or node.get("class_name") != node_class_name:
                        continue
                    if node_target["resource_id"]:
                        matches = node.get("resource_id") == node_target["resource_id"]
                    elif description:
                        matches = node.get("content_description") == description
                    else:
                        matches = node.get("bounds") == node_target["bounds"]
                    if matches:
                        candidates.append(node)
                if len(candidates) == 1:
                    observed_text = str(candidates[0].get("text", ""))
                    matched = observed_text == value
                    response.update({
                        "text_readback_verified": matched,
                        "observed_text_length": len(observed_text),
                        "observed_text_sha256": hashlib.sha256(
                            observed_text.encode("utf-8")
                        ).hexdigest(),
                        "readback": "Accessibility ACTION_SET_TEXT + current node text hash",
                    })
                    if not matched:
                        response.update({
                            "ok": False,
                            "attempted": True,
                            "outcome_known": True,
                            "error": "gui_text_readback_mismatch",
                        })
                    else:
                        response.update({
                            "ok": True,
                            "attempted": True,
                            "outcome_known": True,
                        })
                        response.pop("error", None)
                else:
                    response.update({
                        "ok": False,
                        "attempted": True,
                        "outcome_known": False,
                        "error": "gui_text_readback_unavailable",
                    })
        return response

    def swipe(
        self,
        *,
        operation_id: str,
        x1: int,
        y1: int,
        x2: int,
        y2: int,
        duration_ms: int = 350,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        width, height = self._display_size(timeout_seconds=max(0.1, timeout_seconds / 4))
        if any(
            not 0 <= value < limit
            for value, limit in ((x1, width), (x2, width), (y1, height), (y2, height))
        ):
            raise ValueError("swipe_coordinate_out_of_display")
        if isinstance(duration_ms, bool) or not 50 <= int(duration_ms) <= 2_000:
            raise ValueError("swipe_duration_out_of_range")
        allow_system_control = False
        foreground = self.get_foreground_activity(
            timeout_seconds=max(0.1, timeout_seconds * 0.15),
        )
        registry = self.app_registry or AndroidAppRegistry.from_catalog()
        foreground_identity = registry.known_identity_for_package(
            str(foreground.get("package_name", ""))
        )
        allow_launcher_surface = (
            foreground_identity is not None
            and foreground_identity.app_id == "android_launcher"
        )
        if _is_public_brightness_activity(foreground):
            hierarchy = self.get_ui_hierarchy(
                max_nodes=500,
                timeout_seconds=max(0.1, timeout_seconds * 0.25),
            )
            control = _public_system_control_node(hierarchy)
            bounds = control.get("bounds") if control is not None else None
            allow_system_control = bool(
                isinstance(bounds, list)
                and len(bounds) == 4
                and all(isinstance(value, int) and not isinstance(value, bool) for value in bounds)
                and bounds[0] <= x1 < bounds[2]
                and bounds[0] <= x2 < bounds[2]
                and bounds[1] <= y1 < bounds[3]
                and bounds[1] <= y2 < bounds[3]
            )
        return self._bounded_gui_action(
            operation_id,
            "gui_swipe",
            (
                "input", "swipe", str(x1), str(y1), str(x2), str(y2),
                str(int(duration_ms)),
            ),
            timeout_seconds=timeout_seconds * 0.75,
            allow_system_control=allow_system_control,
            allow_launcher_surface=allow_launcher_surface,
        ) | {
            "gesture": {
                "x1": x1, "y1": y1, "x2": x2, "y2": y2,
                "duration_ms": int(duration_ms),
            },
            "display": {"width": width, "height": height},
            "interaction_class": (
                "controller" if allow_launcher_surface else "effect"
            ),
        }

    def swipe_normalized(
        self,
        *,
        operation_id: str,
        x1: int,
        y1: int,
        x2: int,
        y2: int,
        duration_ms: int = 350,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        width, height = self._display_size(
            timeout_seconds=max(0.1, timeout_seconds * 0.2),
        )
        physical = {
            "x1": _normalized_coordinate_to_pixel(x1, width),
            "y1": _normalized_coordinate_to_pixel(y1, height),
            "x2": _normalized_coordinate_to_pixel(x2, width),
            "y2": _normalized_coordinate_to_pixel(y2, height),
        }
        result = self.swipe(
            operation_id=operation_id,
            **physical,
            duration_ms=duration_ms,
            timeout_seconds=max(0.1, timeout_seconds * 0.8),
        )
        physical_gesture = result.get("gesture")
        return result | {
            "gesture": {
                "x1": int(x1),
                "y1": int(y1),
                "x2": int(x2),
                "y2": int(y2),
                "duration_ms": int(duration_ms),
                "coordinate_space": "normalized_1000",
            },
            "physical_gesture": (
                dict(physical_gesture)
                if isinstance(physical_gesture, Mapping)
                else physical | {"duration_ms": int(duration_ms)}
            ),
            "display": {"width": width, "height": height},
        }

    def back(
        self,
        *,
        operation_id: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        allow_system_control = False
        foreground = self.get_foreground_activity(
            timeout_seconds=max(0.1, timeout_seconds * 0.2),
        )
        if _is_public_brightness_activity(foreground):
            hierarchy = self.get_ui_hierarchy(
                max_nodes=500,
                timeout_seconds=max(0.1, timeout_seconds * 0.3),
            )
            allow_system_control = _public_system_control_node(hierarchy) is not None
        return self._bounded_gui_action(
            operation_id,
            "gui_back",
            ("input", "keyevent", "KEYCODE_BACK"),
            timeout_seconds=timeout_seconds,
            allow_system_control=allow_system_control,
            allow_escape_navigation=True,
        ) | {"interaction_class": "controller"}

    def _notification_shade_state(self, *, timeout_seconds: float) -> dict[str, Any]:
        hierarchy = self.get_ui_hierarchy(
            max_nodes=500,
            timeout_seconds=timeout_seconds,
        )
        visible = any(
            node.get("package_name") == _SYSTEM_UI_PACKAGE
            and node.get("resource_id") == _NOTIFICATION_PANEL_RESOURCE_ID
            for node in hierarchy.get("nodes", [])
            if isinstance(node, dict)
        )
        return {
            "visible": visible,
            "hierarchy_sha256": hierarchy.get("hierarchy_sha256"),
            "apps": sorted({
                str(
                    (self.app_registry or AndroidAppRegistry.from_catalog())
                    .model_identity_for_package(str(package))["app_id"]
                )
                for package in hierarchy.get("package_names", [])
            }),
        }

    def _statusbar_notification_action(
        self,
        *,
        operation_id: str,
        operation: str,
        expected_visible: bool,
        timeout_seconds: float,
    ) -> dict[str, Any]:
        budget = max(0.1, timeout_seconds / 3)
        before = self._ui_fingerprint(timeout_seconds=budget)
        delivered = self._shell(
            f"notification_shade_{operation}",
            ("cmd", "statusbar", operation),
            timeout_seconds=budget,
            allow_failure=True,
        )
        if delivered.returncode != 0:
            return {
                "ok": False,
                "attempted": True,
                "error": f"notification_shade_{operation}_delivery_failed",
                "operation_id": operation_id,
                "route": "bounded_android_system_ui_via_adb",
            }
        time.sleep(0.2)
        state = self._notification_shade_state(timeout_seconds=budget)
        self._notification_shade_visible_hint = state["visible"] is True
        after = self._ui_fingerprint(timeout_seconds=budget)
        if state["visible"] is not expected_visible:
            return {
                "ok": False,
                "attempted": True,
                "error": f"notification_shade_{operation}_not_verified",
                "operation_id": operation_id,
                "route": "bounded_android_system_ui_via_adb",
                "command_delivered": True,
                "before": self._model_ui_fingerprint(before),
                "after": self._model_ui_fingerprint(after),
                "shade_state": state,
            }
        return self._base_result(
            "bounded_android_system_ui_via_adb",
            "statusbar command + SystemUI hierarchy and screenshot readback",
        ) | {
            "operation_id": operation_id,
            "command_delivered": True,
            "before": self._model_ui_fingerprint(before),
            "after": self._model_ui_fingerprint(after),
            "ui_changed": before != after,
            "shade_state": state,
            "task_outcome_verified": False,
        }

    def open_notification_shade(
        self,
        *,
        operation_id: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        return self._statusbar_notification_action(
            operation_id=operation_id,
            operation="expand-notifications",
            expected_visible=True,
            timeout_seconds=timeout_seconds,
        )

    def scroll_notification_shade(
        self,
        *,
        operation_id: str,
        direction: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        if direction not in {"older", "newer"}:
            raise ValueError("invalid_notification_shade_scroll_direction")
        budget = max(0.1, timeout_seconds / 4)
        before_state = self._notification_shade_state(timeout_seconds=budget)
        self._notification_shade_visible_hint = before_state["visible"] is True
        if before_state["visible"] is not True:
            return {
                "ok": False,
                "attempted": False,
                "error": "notification_shade_not_open",
                "operation_id": operation_id,
                "route": "bounded_android_system_ui_via_adb",
            }
        width, height = self._display_size(timeout_seconds=budget)
        x = width // 2
        upper = max(1, int(height * 0.38))
        lower = min(height - 1, int(height * 0.82))
        y1, y2 = (lower, upper) if direction == "older" else (upper, lower)
        before = self._ui_fingerprint(timeout_seconds=budget)
        delivered = self._shell(
            "notification_shade_scroll",
            ("input", "swipe", str(x), str(y1), str(x), str(y2), "350"),
            timeout_seconds=budget,
            allow_failure=True,
        )
        if delivered.returncode != 0:
            return {
                "ok": False,
                "attempted": True,
                "error": "notification_shade_scroll_delivery_failed",
                "operation_id": operation_id,
                "route": "bounded_android_system_ui_via_adb",
            }
        time.sleep(0.2)
        after_state = self._notification_shade_state(timeout_seconds=budget)
        after = self._ui_fingerprint(timeout_seconds=budget)
        if after_state["visible"] is not True:
            recovered = self._shell(
                "notification_shade_scroll_recover",
                ("cmd", "statusbar", "expand-notifications"),
                timeout_seconds=budget,
                allow_failure=True,
            )
            time.sleep(0.2)
            recovered_state = self._notification_shade_state(timeout_seconds=budget)
            self._notification_shade_visible_hint = recovered_state["visible"] is True
            recovered_after = self._ui_fingerprint(timeout_seconds=budget)
            if recovered.returncode == 0 and recovered_state["visible"] is True:
                return self._base_result(
                    "bounded_android_system_ui_via_adb",
                    "fixed SystemUI swipe; bounded notification-panel recovery and readback",
                ) | {
                    "operation_id": operation_id,
                    "command_delivered": True,
                    "direction": direction,
                    "gesture": {
                        "x1": x,
                        "y1": y1,
                        "x2": x,
                        "y2": y2,
                        "duration_ms": 350,
                    },
                    "before": self._model_ui_fingerprint(before),
                    "after": self._model_ui_fingerprint(recovered_after),
                    "ui_changed": before != recovered_after,
                    "shade_state": recovered_state,
                    "scroll_applied": False,
                    "edge_collapse_recovered": True,
                    "task_outcome_verified": False,
                }
            return {
                "ok": False,
                "attempted": True,
                "error": "notification_shade_scroll_lost_surface",
                "operation_id": operation_id,
                "route": "bounded_android_system_ui_via_adb",
                "command_delivered": True,
                "outcome_known": True,
                "before": self._model_ui_fingerprint(before),
                "after": self._model_ui_fingerprint(recovered_after),
                "shade_state": recovered_state,
            }
        return self._base_result(
            "bounded_android_system_ui_via_adb",
            "fixed SystemUI swipe + notification-panel hierarchy and screenshot readback",
        ) | {
            "operation_id": operation_id,
            "command_delivered": True,
            "direction": direction,
            "gesture": {"x1": x, "y1": y1, "x2": x, "y2": y2, "duration_ms": 350},
            "before": self._model_ui_fingerprint(before),
            "after": self._model_ui_fingerprint(after),
            "ui_changed": before != after,
            "shade_state": after_state,
            "task_outcome_verified": False,
        }

    def close_notification_shade(
        self,
        *,
        operation_id: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        return self._statusbar_notification_action(
            operation_id=operation_id,
            operation="collapse",
            expected_visible=False,
            timeout_seconds=timeout_seconds,
        )

    def open_app(
        self,
        *,
        operation_id: str,
        app_name: str = "",
        app_id: str = "",
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        shade_cleanup: dict[str, Any] | None = None
        if self._notification_shade_visible_hint:
            # ActivityManager reports the launched App as foreground even while
            # SystemUI's notification shade still covers it.  ``open_app`` is
            # a visual AndroidWorld action, so make the requested App visible
            # before claiming success.  The hint is set only by this bounded
            # bridge's verified notification-shade operations.
            shade_cleanup = self.close_notification_shade(
                operation_id=f"{operation_id}:collapse_notification_shade",
                # The close helper already divides its budget among command,
                # hierarchy and screenshot readbacks. Passing a second sliced
                # budget makes UIAutomator receive about one second on the
                # benchmark AVD and creates a false transport timeout.
                timeout_seconds=timeout_seconds,
            )
            if shade_cleanup.get("ok") is not True:
                return {
                    "ok": False,
                    "attempted": True,
                    "outcome_known": True,
                    "error": "app_open_notification_shade_not_closed",
                    "operation_id": operation_id,
                    "notification_shade_cleanup": shade_cleanup,
                    "route": "android_activity_manager_via_adb",
                }
        registry = self.app_registry or AndroidAppRegistry.from_catalog()
        resolution = registry.resolve(app_name=app_name, app_id=app_id)
        if not resolution.ok:
            return {
                "ok": False,
                "attempted": False,
                "error": resolution.error or "semantic_app_not_found",
                "operation_id": operation_id,
                "candidates": resolution.candidate_dicts(),
                "route": "android_activity_manager_via_adb",
            }
        identity = resolution.identity
        assert identity is not None
        component: str | None = None
        package = ""
        execution_packages = self._allowed_execution_packages(
            identity,
            safe_system_only=True,
        )
        for candidate_package in execution_packages:
            candidate_component = self._resolve_launcher(
                candidate_package,
                timeout_seconds=max(0.1, timeout_seconds / max(3, len(identity.package_names) + 1)),
            )
            if candidate_component is not None:
                package = candidate_package
                component = candidate_component
                break
        if component is None:
            reason = (
                "app_has_no_launcher_activity"
                if execution_packages
                else "semantic_app_not_allowed"
            )
            if reason == "semantic_app_not_allowed":
                self._record(
                    "semantic_app_execution_denied",
                    operation_id=operation_id,
                    app_id=identity.app_id,
                    reason=reason,
                    source="semantic_app_open",
                )
            return {
                "ok": False,
                "attempted": False,
                "error": reason,
                "operation_id": operation_id,
                "app": identity.model_dict(),
                "route": "android_activity_manager_via_adb",
            }
        self._record(
            "semantic_app_resolution",
            app_id=identity.app_id,
            package_name=package,
            launcher_activity=component,
        )
        started = self._shell(
            "activity_manager_open_app",
            (
                "am",
                "start",
                "-W",
                "--activity-reorder-to-front",
                "-n",
                component,
            ),
            timeout_seconds=max(0.1, timeout_seconds / 3),
            allow_failure=True,
        )
        output = "\n".join(
            part for part in (_decode(started.stdout), _decode(started.stderr)) if part
        )
        if started.returncode != 0 or "Error:" in output:
            return {
                "ok": False,
                "attempted": True,
                "error": "app_open_delivery_failed",
                "operation_id": operation_id,
                "app": identity.model_dict(),
                "route": "android_activity_manager_via_adb",
            }
        immediate_foreground = self.get_foreground_activity(
            timeout_seconds=max(0.1, timeout_seconds / 3),
        )
        # ``am start -W`` can return during a short task-stack handoff.  Two
        # fixed delayed readbacks require the target to remain foreground
        # across a bounded stability window.  This catches both an immediate
        # bounce and the slightly later task-stack resume seen after opening an
        # App from a notification.  It is deliberately not an unbounded hidden
        # polling loop.
        time.sleep(0.25)
        first_delayed_foreground = self.get_foreground_activity(
            timeout_seconds=max(0.1, timeout_seconds / 3),
        )
        time.sleep(0.5)
        foreground = self.get_foreground_activity(
            timeout_seconds=max(0.1, timeout_seconds / 3),
        )
        verified = (
            first_delayed_foreground.get("ok") is True
            and first_delayed_foreground.get("package_name") == package
            and
            foreground.get("ok") is True
            and foreground.get("package_name") == package
        )
        foreground_identity = (
            registry.model_identity_for_package(
                str(foreground.get("package_name", ""))
            )
            if foreground.get("ok")
            else None
        )
        immediate_identity = (
            registry.model_identity_for_package(
                str(immediate_foreground.get("package_name", ""))
            )
            if immediate_foreground.get("ok")
            else None
        )
        first_delayed_identity = (
            registry.model_identity_for_package(
                str(first_delayed_foreground.get("package_name", ""))
            )
            if first_delayed_foreground.get("ok")
            else None
        )
        if not verified:
            return {
                "ok": False,
                "attempted": True,
                "outcome_known": True,
                "error": "app_open_foreground_not_verified",
                "operation_id": operation_id,
                "app": identity.model_dict(),
                "route": "android_activity_manager_via_adb",
                "readback": (
                    "am start -W --activity-reorder-to-front + delayed "
                    "foreground ActivityManager readback"
                ),
                "command_delivered": True,
                "foreground_verified": False,
                "immediate_foreground": immediate_identity,
                "first_delayed_foreground": first_delayed_identity,
                "foreground": foreground_identity,
                "task_outcome_verified": False,
            }
        result = self._base_result(
            "android_activity_manager_via_adb",
            (
                "am start -W --activity-reorder-to-front + delayed "
                "foreground ActivityManager readback"
            ),
        ) | {
            "operation_id": operation_id,
            "app": identity.model_dict(),
            "command_delivered": True,
            "foreground_verified": verified,
            "immediate_foreground": immediate_identity,
            "first_delayed_foreground": first_delayed_identity,
            "foreground": foreground_identity,
            "task_outcome_verified": False,
        }
        if shade_cleanup is not None:
            result["notification_shade_cleanup"] = shade_cleanup
        return result

    def stop_app(
        self,
        *,
        operation_id: str,
        app_name: str = "",
        app_id: str = "",
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        registry = self.app_registry or AndroidAppRegistry.from_catalog()
        resolution = registry.resolve(app_name=app_name, app_id=app_id)
        if not resolution.ok or resolution.identity is None:
            return {
                "ok": False,
                "attempted": False,
                "error": resolution.error or "semantic_app_not_found",
                "operation_id": operation_id,
                "candidates": resolution.candidate_dicts(),
                "route": "android_activity_manager_via_adb_transport",
            }
        identity = resolution.identity
        execution_packages = self._allowed_execution_packages(identity)
        if not execution_packages:
            self._record(
                "semantic_app_execution_denied",
                operation_id=operation_id,
                app_id=identity.app_id,
                reason="semantic_app_not_allowed",
                source="semantic_app_stop",
            )
            return {
                "ok": False,
                "attempted": False,
                "error": "semantic_app_not_allowed",
                "operation_id": operation_id,
                "app": identity.model_dict(),
                "route": "android_activity_manager_via_adb_transport",
            }
        package = ""
        for candidate in execution_packages:
            probe = self._shell(
                "package_manager_path_for_stop",
                ("pm", "path", candidate),
                timeout_seconds=max(0.1, timeout_seconds * 0.2),
                allow_failure=True,
            )
            if probe.returncode == 0 and _decode(probe.stdout).strip().startswith("package:"):
                package = candidate
                break
        if not package:
            return {
                "ok": False,
                "attempted": False,
                "error": "app_not_installed",
                "operation_id": operation_id,
                "app": identity.model_dict(),
                "route": "android_activity_manager_via_adb_transport",
            }

        def running() -> bool:
            probe = self._shell(
                "activity_manager_app_running",
                ("pidof", package),
                timeout_seconds=max(0.1, timeout_seconds * 0.15),
                allow_failure=True,
            )
            return probe.returncode == 0 and bool(_decode(probe.stdout).strip())

        before_running = running()
        stopped = self._shell(
            "activity_manager_stop_app",
            ("am", "force-stop", package),
            timeout_seconds=max(0.1, timeout_seconds * 0.4),
            allow_failure=True,
        )
        if stopped.returncode != 0:
            return {
                "ok": False,
                "attempted": True,
                "outcome_known": False,
                "error": "app_stop_delivery_failed",
                "operation_id": operation_id,
                "app": identity.model_dict(),
                "route": "android_activity_manager_via_adb_transport",
            }
        after_running = running()
        if after_running:
            return {
                "ok": False,
                "attempted": True,
                "outcome_known": True,
                "error": "app_stop_not_verified",
                "operation_id": operation_id,
                "app": identity.model_dict(),
                "route": "android_activity_manager_via_adb_transport",
            }
        return self._base_result(
            "android_activity_manager_via_adb_transport",
            "am force-stop + pidof process absence readback",
        ) | {
            "operation_id": operation_id,
            "app": identity.model_dict(),
            "command_delivered": True,
            "before": {"running": before_running},
            "after": {"running": False},
            "changed": before_running,
            "task_outcome_verified": True,
        }

    def start_activity_intent(
        self,
        *,
        operation_id: str,
        action: str,
        data_uri: str = "",
        mime_type: str = "",
        app_id: str = "",
        string_extras: Mapping[str, str] | None = None,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        action_name = str(action).strip()
        if _INTENT_ACTION.fullmatch(action_name) is None or len(action_name) > 256:
            raise ValueError("invalid_activity_intent_action")
        uri = str(data_uri).strip()
        if len(uri) > 2_000 or any(ord(character) < 32 for character in uri):
            raise ValueError("invalid_activity_intent_uri")
        media_type = str(mime_type).strip()
        if media_type and (_MIME_TYPE.fullmatch(media_type) is None or len(media_type) > 127):
            raise ValueError("invalid_activity_intent_mime_type")
        extras = dict(string_extras or {})
        if len(extras) > 16 or any(
            not isinstance(key, str)
            or _INTENT_EXTRA_KEY.fullmatch(key) is None
            or not isinstance(value, str)
            or len(value) > 4_000
            or "\x00" in value
            for key, value in extras.items()
        ):
            raise ValueError("invalid_activity_intent_extras")

        package = ""
        target_identity: dict[str, Any] | None = None
        if app_id:
            registry = self.app_registry or AndroidAppRegistry.from_catalog()
            resolution = registry.resolve(app_id=str(app_id))
            if not resolution.ok or resolution.identity is None:
                raise ValueError(resolution.error or "semantic_app_not_found")
            target_identity = resolution.identity.model_dict()
            execution_packages = self._allowed_execution_packages(
                resolution.identity
            )
            if not execution_packages:
                self._record(
                    "semantic_app_execution_denied",
                    operation_id=operation_id,
                    app_id=resolution.identity.app_id,
                    reason="semantic_app_not_allowed",
                    source="public_activity_intent",
                )
                raise ValueError("semantic_app_not_allowed")
            for candidate in execution_packages:
                probe = self._shell(
                    "package_manager_path_for_activity_intent",
                    ("pm", "path", candidate),
                    timeout_seconds=max(0.1, timeout_seconds * 0.1),
                    allow_failure=True,
                )
                if (
                    probe.returncode == 0
                    and _decode(probe.stdout).strip().startswith("package:")
                ):
                    package = candidate
                    break
            if not package:
                return {
                    "ok": False,
                    "attempted": False,
                    "error": "app_not_installed",
                    "operation_id": operation_id,
                    "target_app": target_identity,
                    "route": "public_android_activity_intent_via_adb_transport",
                }

        argv = ["am", "start", "-W", "-a", action_name]
        if uri:
            argv += ["-d", uri]
        if media_type:
            argv += ["-t", media_type]
        if package:
            component = self._resolve_targeted_intent_component(
                package_name=package,
                activity_manager_argv=argv,
                timeout_seconds=max(0.1, timeout_seconds * 0.15),
            )
            if not component:
                return {
                    "ok": False,
                    "attempted": False,
                    "outcome_known": True,
                    "non_delivery_proven": True,
                    "error": "activity_intent_delivery_failed",
                    "operation_id": operation_id,
                    "action": action_name,
                    "target_app": target_identity,
                    "route": "public_android_activity_intent_via_adb_transport",
                }
            argv += ["-n", component]
        for key, value in sorted(extras.items()):
            argv += ["--es", key, value]
        started = self._shell(
            "activity_manager_start_public_intent",
            argv,
            timeout_seconds=max(0.1, timeout_seconds * 0.65),
            allow_failure=True,
        )
        output = _decode(started.stdout)
        if started.returncode != 0 or "Error:" in output:
            return {
                "ok": False,
                "attempted": True,
                "outcome_known": True,
                "error": "activity_intent_delivery_failed",
                "operation_id": operation_id,
                "action": action_name,
                "route": "public_android_activity_intent_via_adb_transport",
            }
        foreground = self.get_foreground_activity(
            timeout_seconds=max(0.1, timeout_seconds * 0.35),
        )
        return self._base_result(
            "public_android_activity_intent_via_adb_transport",
            "am start -W + foreground ActivityManager readback",
        ) | {
            "operation_id": operation_id,
            "action": action_name,
            "target_app": target_identity,
            "command_delivered": True,
            "foreground": (
                self._model_foreground_identity(foreground)
                if foreground.get("ok")
                else None
            ),
            "task_outcome_verified": False,
        }

    def set_screen_state(
        self,
        *,
        operation_id: str,
        state: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        target = str(state).strip().lower()
        if target not in {"awake", "asleep"}:
            raise ValueError("unsupported_screen_state")
        before = self.get_screen_state(timeout_seconds=max(0.1, timeout_seconds * 0.3))
        if before["screen_state"] != target:
            key = "KEYCODE_WAKEUP" if target == "awake" else "KEYCODE_SLEEP"
            delivered = self._shell(
                "power_manager_set_screen_state",
                ("input", "keyevent", key),
                timeout_seconds=max(0.1, timeout_seconds * 0.3),
                allow_failure=True,
            )
            if delivered.returncode != 0:
                return {
                    "ok": False,
                    "attempted": True,
                    "outcome_known": False,
                    "error": "screen_state_delivery_failed",
                    "operation_id": operation_id,
                    "route": "android_power_manager_via_adb_transport",
                }
            time.sleep(0.15)
        after = self.get_screen_state(timeout_seconds=max(0.1, timeout_seconds * 0.4))
        if after["screen_state"] != target:
            return {
                "ok": False,
                "attempted": True,
                "outcome_known": True,
                "error": "screen_state_not_verified",
                "operation_id": operation_id,
                "before": before,
                "after": after,
                "route": "android_power_manager_via_adb_transport",
            }
        return self._base_result(
            "android_power_manager_via_adb_transport",
            "power keyevent + dumpsys power state readback",
        ) | {
            "operation_id": operation_id,
            "command_delivered": True,
            "before": before,
            "after": after,
            "changed": before["screen_state"] != after["screen_state"],
            "task_outcome_verified": True,
        }

    def press_system_key(
        self,
        *,
        operation_id: str,
        key: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        key_name = str(key).strip().lower()
        keycode = _PUBLIC_KEYEVENTS.get(key_name)
        if keycode is None:
            raise ValueError("unsupported_system_key")
        before = self._ui_fingerprint(timeout_seconds=max(0.1, timeout_seconds * 0.35))
        delivered = self._shell(
            "input_public_system_key",
            ("input", "keyevent", keycode),
            timeout_seconds=max(0.1, timeout_seconds * 0.3),
            allow_failure=True,
        )
        if delivered.returncode != 0:
            return {
                "ok": False,
                "attempted": True,
                "outcome_known": False,
                "error": "system_key_delivery_failed",
                "operation_id": operation_id,
                "key": key_name,
                "route": "android_input_manager_via_adb_transport",
            }
        after = self._ui_fingerprint(timeout_seconds=max(0.1, timeout_seconds * 0.35))
        return self._base_result(
            "android_input_manager_via_adb_transport",
            "input keyevent + foreground/screenshot readback",
        ) | {
            "operation_id": operation_id,
            "key": key_name,
            "command_delivered": True,
            "before": self._model_ui_fingerprint(before),
            "after": self._model_ui_fingerprint(after),
            "ui_changed": before != after,
            "interaction_class": (
                "controller"
                if key_name in {
                    "home", "recents", "enter", "tab", "escape", "dpad_up",
                    "dpad_down", "dpad_left", "dpad_right", "dpad_center",
                }
                else "effect"
            ),
            "task_outcome_verified": False,
        }

    def open_intent_surface(
        self,
        *,
        operation_id: str,
        surface: str,
        uri: str = "",
        app_id: str = "",
        query: str = "",
        phone_number: str = "",
        email: str = "",
        subject: str = "",
        body: str = "",
        text: str = "",
        title: str = "",
        location: str = "",
        display_name: str = "",
        start_time: int | None = None,
        end_time: int | None = None,
        start_time_iso: str = "",
        end_time_iso: str = "",
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        surface_name = str(surface).strip()
        values = {
            "uri": str(uri),
            "app_id": str(app_id),
            "query": str(query),
            "phone_number": str(phone_number),
            "email": str(email),
            "subject": str(subject),
            "body": str(body),
            "text": str(text),
            "title": str(title),
            "location": str(location),
            "display_name": str(display_name),
            "start_time": start_time,
            "end_time": end_time,
            "start_time_iso": str(start_time_iso),
            "end_time_iso": str(end_time_iso),
        }
        allowed_fields = {
            "settings": {"app_id"},
            "wifi_settings": {"app_id"},
            "bluetooth_settings": {"app_id"},
            "notification_settings": {"app_id"},
            "app_details_settings": {"app_id"},
            "browser": {"uri"},
            "map_search": {"query"},
            "dialer": {"phone_number"},
            "sms_composer": {
                "app_id", "phone_number", "body", "text", "display_name",
            },
            "email_composer": {"app_id", "email", "subject", "body"},
            "contact_insert": {"app_id", "display_name", "phone_number", "email"},
            "calendar_insert": {
                "app_id", "title", "start_time", "end_time",
                "start_time_iso", "end_time_iso", "location", "body",
            },
            "share_text": {"text"},
        }
        if surface_name not in allowed_fields:
            raise ValueError("unsupported_android_intent_surface")
        supplied = {
            name
            for name, value in values.items()
            if value is not None and (not isinstance(value, str) or bool(value))
        }
        if supplied - allowed_fields[surface_name]:
            raise ValueError("unexpected_android_intent_surface_argument")

        target_package = ""
        if values["app_id"] and surface_name not in {
            "settings", "wifi_settings", "bluetooth_settings",
            "notification_settings", "app_details_settings",
        }:
            registry = self.app_registry or AndroidAppRegistry.from_catalog()
            resolution = registry.resolve(app_id=values["app_id"])
            if not resolution.ok or resolution.identity is None:
                raise ValueError(resolution.error or "semantic_app_not_found")
            execution_packages = self._allowed_execution_packages(
                resolution.identity
            )
            if not execution_packages:
                raise ValueError("semantic_app_not_allowed")
            target_package = execution_packages[0]

        if surface_name in {
            "settings",
            "wifi_settings",
            "bluetooth_settings",
            "notification_settings",
        } and values["app_id"]:
            registry = self.app_registry or AndroidAppRegistry.from_catalog()
            resolution = registry.resolve(app_id=values["app_id"])
            if (
                not resolution.ok
                or resolution.identity is None
                or resolution.identity.app_id != "android_settings"
            ):
                raise ValueError("settings_surface_requires_android_settings_app")

        if surface_name == "settings":
            argv = ["am", "start", "-W", "-a", "android.settings.SETTINGS"]
        elif surface_name == "wifi_settings":
            argv = ["am", "start", "-W", "-a", "android.settings.WIFI_SETTINGS"]
        elif surface_name == "bluetooth_settings":
            argv = ["am", "start", "-W", "-a", "android.settings.BLUETOOTH_SETTINGS"]
        elif surface_name == "notification_settings":
            argv = ["am", "start", "-W", "-a", "android.settings.NOTIFICATION_SETTINGS"]
        elif surface_name == "app_details_settings":
            registry = self.app_registry or AndroidAppRegistry.from_catalog()
            resolution = registry.resolve(app_id=values["app_id"])
            if not resolution.ok or resolution.identity is None:
                raise ValueError(resolution.error or "semantic_app_not_found")
            execution_packages = self._allowed_execution_packages(
                resolution.identity
            )
            if not execution_packages:
                self._record(
                    "semantic_app_execution_denied",
                    operation_id=operation_id,
                    app_id=resolution.identity.app_id,
                    reason="semantic_app_not_allowed",
                    source="app_details_settings",
                )
                raise ValueError("semantic_app_not_allowed")
            package = execution_packages[0]
            argv = [
                "am", "start", "-W",
                "-a", "android.settings.APPLICATION_DETAILS_SETTINGS",
                "-d", f"package:{package}",
            ]
        elif surface_name == "browser":
            parsed = urllib.parse.urlsplit(values["uri"])
            if parsed.scheme not in {"http", "https"} or not parsed.netloc:
                raise ValueError("browser_uri_must_be_http_or_https")
            argv = [
                "am", "start", "-W", "-a", "android.intent.action.VIEW",
                "-d", urllib.parse.urlunsplit(parsed),
            ]
        elif surface_name == "map_search":
            if not values["query"] or len(values["query"]) > 500:
                raise ValueError("invalid_map_query")
            argv = [
                "am", "start", "-W", "-a", "android.intent.action.VIEW",
                "-d", "geo:0,0?q=" + urllib.parse.quote(values["query"]),
            ]
        elif surface_name == "dialer":
            number = values["phone_number"]
            if _PHONE_NUMBER.fullmatch(number) is None:
                raise ValueError("invalid_phone_number")
            argv = [
                "am", "start", "-W", "-a", "android.intent.action.DIAL",
                "-d", "tel:" + urllib.parse.quote(number, safe="+*#"),
            ]
        elif surface_name == "sms_composer":
            number = values["phone_number"]
            if _PHONE_NUMBER.fullmatch(number) is None:
                raise ValueError("invalid_phone_number")
            if values["body"] and values["text"] and values["body"] != values["text"]:
                raise ValueError("sms_composer_conflicting_body_and_text")
            message_body = values["body"] or values["text"]
            if len(message_body) > 4_000:
                raise ValueError("sms_composer_text_too_long")
            argv = [
                "am", "start", "-W", "-a", "android.intent.action.SENDTO",
                "-d", "smsto:" + urllib.parse.quote(number, safe="+*#"),
            ]
            if message_body:
                argv += ["--es", "sms_body", message_body]
            if values["display_name"]:
                argv += ["--es", "recipient_name", values["display_name"]]
        elif surface_name == "email_composer":
            address = values["email"]
            if _EMAIL.fullmatch(address) is None:
                raise ValueError("invalid_email_address")
            if len(values["subject"]) > 500 or len(values["body"]) > 4_000:
                raise ValueError("email_composer_text_too_long")
            argv = [
                "am", "start", "-W", "-a", "android.intent.action.SENDTO",
                "-d", "mailto:" + urllib.parse.quote(address, safe="@"),
            ]
            if values["subject"]:
                argv += ["--es", "android.intent.extra.SUBJECT", values["subject"]]
            if values["body"]:
                argv += ["--es", "android.intent.extra.TEXT", values["body"]]
        elif surface_name == "contact_insert":
            name = values["display_name"]
            number = values["phone_number"]
            address = values["email"]
            if not name or len(name) > 300:
                raise ValueError("invalid_contact_display_name")
            if number and _PHONE_NUMBER.fullmatch(number) is None:
                raise ValueError("invalid_phone_number")
            if address and _EMAIL.fullmatch(address) is None:
                raise ValueError("invalid_email_address")
            if not number and not address:
                raise ValueError("contact_insert_requires_phone_or_email")
            argv = [
                # Google Contacts keeps its lightweight editor warm but does
                # not reliably consume a second identical INSERT through
                # onNewIntent. CLEAR_TOP is an Activity lifecycle flag, not a
                # business shortcut: it makes the public editor represent the
                # current request while leaving the final Save under GUI/user
                # control.
                "am", "start", "-W", "--activity-clear-top",
                "-a", "android.intent.action.INSERT",
                "-t", "vnd.android.cursor.dir/contact",
                "--es", "name", name,
            ]
            if number:
                argv += ["--es", "phone", number]
            if address:
                argv += ["--es", "email", address]
        elif surface_name == "calendar_insert":
            event_title = values["title"]
            if values["start_time"] is not None and values["start_time_iso"]:
                raise ValueError("calendar_start_time_provide_one_format")
            if values["end_time"] is not None and values["end_time_iso"]:
                raise ValueError("calendar_end_time_provide_one_format")
            begins = (
                _rfc3339_to_epoch_ms(
                    values["start_time_iso"],
                    field_name="start_time_iso",
                )
                if values["start_time_iso"]
                else values["start_time"]
            )
            ends = (
                _rfc3339_to_epoch_ms(
                    values["end_time_iso"],
                    field_name="end_time_iso",
                )
                if values["end_time_iso"]
                else values["end_time"]
            )
            if not event_title or len(event_title) > 500:
                raise ValueError("invalid_calendar_title")
            if (
                isinstance(begins, bool)
                or not isinstance(begins, int)
                or isinstance(ends, bool)
                or not isinstance(ends, int)
                or begins < 0
                or ends <= begins
            ):
                raise ValueError("invalid_calendar_time_range")
            if len(values["location"]) > 500 or len(values["body"]) > 4_000:
                raise ValueError("calendar_editor_text_too_long")
            argv = [
                "am", "start", "-W", "-a", "android.intent.action.INSERT",
                "-d", "content://com.android.calendar/events",
                "--es", "title", event_title,
                "--el", "beginTime", str(begins),
                "--el", "endTime", str(ends),
            ]
            if values["location"]:
                argv += ["--es", "eventLocation", values["location"]]
            if values["body"]:
                argv += ["--es", "description", values["body"]]
        else:
            if not values["text"] or len(values["text"]) > 4_000:
                raise ValueError("invalid_share_text")
            argv = [
                "am", "start", "-W", "-a", "android.intent.action.SEND",
                "-t", "text/plain", "--es", "android.intent.extra.TEXT", values["text"],
            ]

        if target_package:
            component = self._resolve_targeted_intent_component(
                package_name=target_package,
                activity_manager_argv=argv,
                timeout_seconds=max(0.1, timeout_seconds * 0.2),
            )
            if not component:
                return {
                    "ok": False,
                    "attempted": False,
                    "outcome_known": True,
                    "non_delivery_proven": True,
                    "error": "intent_surface_delivery_failed",
                    "operation_id": operation_id,
                    "surface": surface_name,
                    "route": "allowlisted_android_intent_via_adb",
                    "command_delivered": False,
                }
            argv += ["-n", component]

        started = self._shell(
            "activity_manager_open_surface",
            argv,
            timeout_seconds=max(0.1, timeout_seconds * 0.6),
            allow_failure=True,
        )
        output = "\n".join(
            part for part in (_decode(started.stdout), _decode(started.stderr)) if part
        )
        if started.returncode != 0 or "Error:" in output:
            return {
                "ok": False,
                # ActivityManager proved that no matching Activity was
                # launched. This is a known non-delivery, not an unresolved
                # external effect; the model may recover through ordinary GUI.
                "attempted": False,
                "outcome_known": True,
                "non_delivery_proven": True,
                "error": "intent_surface_delivery_failed",
                "operation_id": operation_id,
                "surface": surface_name,
                "route": "allowlisted_android_intent_via_adb",
                "command_delivered": False,
            }
        foreground = self.get_foreground_activity(
            timeout_seconds=max(0.1, timeout_seconds * 0.4),
        )
        return self._base_result(
            "allowlisted_android_intent_via_adb",
            "am start -W + foreground ActivityManager readback",
        ) | {
            "operation_id": operation_id,
            "surface": surface_name,
            "command_delivered": True,
            "foreground": (
                self._model_foreground_identity(foreground)
                if foreground.get("ok")
                else None
            ),
            "task_outcome_verified": False,
        }

    @staticmethod
    def _validate_mime_type(mime_type: str) -> str:
        value = str(mime_type).strip()
        if not value or len(value) > 127 or _MIME_TYPE.fullmatch(value) is None:
            raise ValueError("invalid_document_mime_type")
        return value

    @staticmethod
    def _validate_document_name(name: str) -> str:
        value = str(name).strip()
        if (
            not value
            or len(value) > _MAX_DOCUMENT_NAME_CHARS
            or "/" in value
            or "\\" in value
            or any(ord(character) < 32 for character in value)
        ):
            raise ValueError("invalid_document_name")
        return value

    def _open_document_broker(
        self,
        *,
        operation_id: str,
        mode: str,
        mime_type: str = "application/octet-stream",
        suggested_name: str = "",
        timeout_seconds: float,
    ) -> dict[str, Any]:
        if mode not in {"open", "create", "manage"}:
            raise ValueError("unsupported_document_broker_mode")
        argv = [
            "am", "start", "-W", "-n", _DOCUMENT_BROKER_COMPONENT,
            "--es", "mode", mode,
            "--es", "operation_key", operation_id,
        ]
        if mode != "manage":
            argv += ["--es", "mime_type", self._validate_mime_type(mime_type)]
        if mode == "create":
            argv += ["--es", "suggested_name", self._validate_document_name(suggested_name)]
        elif suggested_name:
            raise ValueError("suggested_name_requires_create_mode")
        started = self._shell(
            "document_broker_open",
            argv,
            timeout_seconds=max(0.1, timeout_seconds * 0.6),
            allow_failure=True,
        )
        output = _decode(started.stdout)
        if started.returncode != 0 or "Error:" in output:
            return {
                "ok": False,
                "attempted": True,
                "error": "document_broker_delivery_failed",
                "operation_id": operation_id,
                "mode": mode,
                "route": "android_storage_access_framework_via_harness",
            }
        foreground = self.get_foreground_app(
            timeout_seconds=max(0.1, timeout_seconds * 0.4),
        )
        return self._base_result(
            "android_storage_access_framework_via_harness",
            "fixed Harness broker + ActivityManager foreground readback",
        ) | {
            "operation_id": operation_id,
            "mode": mode,
            "command_delivered": True,
            "foreground": foreground.get("app") if foreground.get("ok") else None,
            "selection_required": mode in {"open", "create"},
            "grant_persistence": "takePersistableUriPermission_after_user_selection",
            "task_outcome_verified": False,
        }

    def open_document_picker(
        self,
        *,
        operation_id: str,
        mode: str,
        mime_type: str = "application/octet-stream",
        suggested_name: str = "",
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        return self._open_document_broker(
            operation_id=operation_id,
            mode=mode,
            mime_type=mime_type,
            suggested_name=suggested_name,
            timeout_seconds=timeout_seconds,
        )

    def open_document_manager(
        self,
        *,
        operation_id: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        return self._open_document_broker(
            operation_id=operation_id,
            mode="manage",
            timeout_seconds=timeout_seconds,
        )

    def _start_clock_intent(
        self,
        *,
        operation_id: str,
        operation: str,
        argv: Sequence[str],
        timeout_seconds: float,
        requested: dict[str, Any],
    ) -> dict[str, Any]:
        started = self._shell(
            operation,
            argv,
            timeout_seconds=max(0.1, timeout_seconds * 0.6),
            allow_failure=True,
        )
        output = _decode(started.stdout)
        if started.returncode != 0 or "Error:" in output:
            return {
                "ok": False,
                "attempted": True,
                "error": f"{operation}_delivery_failed",
                "operation_id": operation_id,
                "route": "android_alarm_clock_intent_via_adb",
            }
        foreground = self.get_foreground_app(
            timeout_seconds=max(0.1, timeout_seconds * 0.4),
        )
        return self._base_result(
            "android_alarm_clock_intent_via_adb",
            "standard AlarmClock Intent + ActivityManager foreground readback",
        ) | {
            "operation_id": operation_id,
            "command_delivered": True,
            "requested": requested,
            "foreground": foreground.get("app") if foreground.get("ok") else None,
            "task_outcome_verified": False,
        }

    def open_clock(
        self,
        *,
        operation_id: str,
        surface: str,
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        actions = {
            "alarms": "android.intent.action.SHOW_ALARMS",
            "timers": "android.intent.action.SHOW_TIMERS",
        }
        if surface not in actions:
            raise ValueError("unsupported_clock_surface")
        return self._start_clock_intent(
            operation_id=operation_id,
            operation="clock_open_surface",
            argv=("am", "start", "-W", "-a", actions[surface]),
            timeout_seconds=timeout_seconds,
            requested={"surface": surface},
        )

    def set_alarm(
        self,
        *,
        operation_id: str,
        hour: int,
        minute: int,
        message: str = "",
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        if isinstance(hour, bool) or not 0 <= int(hour) <= 23:
            raise ValueError("alarm_hour_out_of_range")
        if isinstance(minute, bool) or not 0 <= int(minute) <= 59:
            raise ValueError("alarm_minute_out_of_range")
        label = str(message)
        if len(label) > 200 or any(ord(character) < 32 for character in label):
            raise ValueError("invalid_alarm_message")
        argv = [
            "am", "start", "-W", "-a", "android.intent.action.SET_ALARM",
            "--ei", "android.intent.extra.alarm.HOUR", str(int(hour)),
            "--ei", "android.intent.extra.alarm.MINUTES", str(int(minute)),
        ]
        if label:
            argv += ["--es", "android.intent.extra.alarm.MESSAGE", label]
        return self._start_clock_intent(
            operation_id=operation_id,
            operation="clock_set_alarm",
            argv=argv,
            timeout_seconds=timeout_seconds,
            requested={"hour": int(hour), "minute": int(minute), "message": label},
        )

    def set_timer(
        self,
        *,
        operation_id: str,
        seconds: int,
        message: str = "",
        timeout_seconds: float = 30.0,
    ) -> dict[str, Any]:
        if isinstance(seconds, bool) or not 1 <= int(seconds) <= 86_400:
            raise ValueError("timer_seconds_out_of_range")
        label = str(message)
        if len(label) > 200 or any(ord(character) < 32 for character in label):
            raise ValueError("invalid_timer_message")
        argv = [
            "am", "start", "-W", "-a", "android.intent.action.SET_TIMER",
            "--ei", "android.intent.extra.alarm.LENGTH", str(int(seconds)),
        ]
        if label:
            argv += ["--es", "android.intent.extra.alarm.MESSAGE", label]
        return self._start_clock_intent(
            operation_id=operation_id,
            operation="clock_set_timer",
            argv=argv,
            timeout_seconds=timeout_seconds,
            requested={"seconds": int(seconds), "message": label},
        )

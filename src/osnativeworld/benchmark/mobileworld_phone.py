"""MobileWorld's pinned controller, with instance-local benchmark transport.

Load the upstream file directly. Only ADB transport, artifact paths and the
public installed-App name map are bound here; action implementations stay
upstream. This module has no dependency on the OS-native Agent or its bridges.
"""
from __future__ import annotations

import hashlib
import importlib.util
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import uuid
from typing import Any, Mapping, Protocol, Sequence

ADB_KEYBOARD_IME = "com.android.adbkeyboard/.AdbIME"


class MobileWorldPhoneError(RuntimeError):
    pass


class MobileWorldDevice(Protocol):
    """Device side of the adapter; common user/model services are separate."""
    serial: str
    adb: str

    def display_size(self) -> tuple[int, int]: ...
    def prepare(self) -> Mapping[str, Any]: ...
    def capture_screenshot(self) -> Mapping[str, Any]: ...
    def execute(self, action: Any) -> Mapping[str, Any]: ...
    def open_notification_shade(self) -> Mapping[str, Any]: ...
    def close(self) -> Mapping[str, Any]: ...


class MobileWorldPhone:
    def __init__(self, *, source_root: str | Path, serial: str, adb_path: str | None,
                 artifact_dir: str | Path, app_directory: Sequence[Any],
                 process_runner: Any = subprocess.run) -> None:
        if not re.fullmatch(r"[A-Za-z0-9._:-]+", serial):
            raise ValueError("invalid Android serial")
        self.serial = serial
        self.adb = adb_path or shutil.which("adb") or "adb"
        self.artifact_dir = Path(artifact_dir).resolve()
        self.artifact_dir.mkdir(parents=True, exist_ok=True)
        self._run = process_runner
        self._previous_ime: str | None = None
        self._keyboard_was_enabled = False
        self._commands_delivered = 0
        path = Path(source_root) / "src/mobile_world/runtime/controller.py"
        spec = importlib.util.spec_from_file_location("_mobileworld_controller_" + uuid.uuid4().hex, path)
        if spec is None or spec.loader is None:
            raise MobileWorldPhoneError("MobileWorld controller source is missing")
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        # Each controller has its own globals. Never patch the imported public
        # mobile_world module or another subject's controller/ADB target.
        module.execute_adb = self._execute_adb
        mapping: dict[str, str] = {}
        for identity in app_directory:
            package = identity.package_names[0]
            for name in (identity.app_id, identity.display_name, *identity.aliases):
                mapping[str(name).lower()] = package
        module.APP_LOWER_DICT = mapping
        self.controller_source = {"path": str(path.resolve()), "sha256": hashlib.sha256(path.read_bytes()).hexdigest()}
        self._module = module
        self.controller = module.AndroidController(device=serial)
        self.display_size()

    def _adb(self, *arguments: str, timeout: float = 30.0) -> str:
        result = self._run([self.adb, "-s", self.serial, *arguments],
                           capture_output=True, stdin=subprocess.DEVNULL, text=True, timeout=timeout, check=False)
        if result.returncode:
            raise MobileWorldPhoneError(f"ADB failed: {(result.stderr or result.stdout)[-500:]}")
        return str(result.stdout).strip()

    def _execute_adb(self, command: str, **_kwargs: Any) -> Any:
        """Execute the exact upstream argv; handle screenshot redirection locally."""
        args = shlex.split(command)
        if args[:3] != ["adb", "-s", self.serial]:
            raise MobileWorldPhoneError("upstream controller selected a different device")
        args[0] = self.adb
        destination = None
        if ">" in args:
            if args[3:6] != ["exec-out", "screencap", "-p"] or args[6] != ">" or len(args) != 8:
                raise MobileWorldPhoneError("unsupported upstream shell redirection")
            destination = Path(args[-1]).resolve()
            if destination.parent != self.artifact_dir:
                raise MobileWorldPhoneError("screenshot path escaped artifact directory")
            args = args[:6]
        try:
            result = self._run(args, capture_output=True, stdin=subprocess.DEVNULL, text=destination is None,
                               timeout=30.0, check=False)
        except (OSError, subprocess.SubprocessError):
            # Do not replay an input after an ambiguous transport result.
            raise MobileWorldPhoneError("mobileworld_adb_outcome_unknown") from None
        success = result.returncode == 0
        if success:
            self._commands_delivered += 1
        if destination is not None:
            if success:
                destination.write_bytes(result.stdout)
            output = ""
            error = result.stderr.decode("utf-8", errors="replace")
        else:
            output, error = str(result.stdout).strip(), str(result.stderr).strip()
        return self._module.AdbResponse(success=success, output=output, error=error,
                                        return_code=result.returncode, command=command)

    def display_size(self) -> tuple[int, int]:
        size = (self.controller.width, self.controller.height)
        if any(not isinstance(side, int) or side <= 0 for side in size):
            raise MobileWorldPhoneError("cannot resolve MobileWorld device display")
        return size

    def prepare(self) -> Mapping[str, Any]:
        available = self._adb("shell", "ime", "list", "-s", "-a").splitlines()
        if ADB_KEYBOARD_IME not in available:
            raise MobileWorldPhoneError("ADB Keyboard is missing; run scripts/setup_mobileworld_device.py")
        if self._previous_ime is None:
            self._previous_ime = self._adb("shell", "settings", "get", "secure", "default_input_method")
            self._keyboard_was_enabled = ADB_KEYBOARD_IME in self._adb("shell", "ime", "list", "-s").splitlines()
        self._adb("shell", "ime", "enable", ADB_KEYBOARD_IME)
        self._adb("shell", "ime", "set", ADB_KEYBOARD_IME)
        if self._adb("shell", "settings", "get", "secure", "default_input_method") != ADB_KEYBOARD_IME:
            raise MobileWorldPhoneError("ADB Keyboard did not become active")
        package_paths = self._adb("shell", "pm", "path", "com.android.adbkeyboard")
        if not re.fullmatch(r"package:/[A-Za-z0-9_./=+~-]+\.apk", package_paths):
            raise MobileWorldPhoneError("invalid ADB Keyboard APK path")
        apk_sha = self._adb("shell", "sha256sum", package_paths[8:]).split()[0]
        if not re.fullmatch(r"[0-9a-f]{64}", apk_sha):
            raise MobileWorldPhoneError("invalid ADB Keyboard APK hash")
        return {"controller": "mobile_world.runtime.controller.AndroidController",
                "controller_source": self.controller_source,
                "keyboard_ime": ADB_KEYBOARD_IME, "keyboard_package_paths": package_paths,
                "keyboard_apk_sha256": apk_sha, "previous_ime": self._previous_ime}

    def close(self) -> Mapping[str, Any]:
        previous = self._previous_ime
        if previous is not None:
            if not re.fullmatch(r"[A-Za-z0-9_.$]+/[A-Za-z0-9_.$]+", previous):
                raise MobileWorldPhoneError("invalid previous input method")
            self._adb("shell", "ime", "set", previous)
            if self._adb("shell", "settings", "get", "secure", "default_input_method") != previous:
                raise MobileWorldPhoneError("previous input method was not restored")
            if not self._keyboard_was_enabled:
                self._adb("shell", "ime", "disable", ADB_KEYBOARD_IME)
            self._previous_ime = None
        return {"ok": True, "restored_ime": previous}

    def capture_screenshot(self) -> Mapping[str, Any]:
        result = self.controller.get_screenshot("screen-" + uuid.uuid4().hex, str(self.artifact_dir))
        if not result.success:
            raise MobileWorldPhoneError("MobileWorld screenshot failed")
        path = Path(result.output)
        return {"artifact_path": str(path), "sha256": hashlib.sha256(path.read_bytes()).hexdigest()}

    def _point(self, x: Any, y: Any, *, gesture: bool = False) -> tuple[int, int]:
        if x is None or y is None:
            raise ValueError("GUI action requires coordinates")
        point = int(x), int(y)
        width, height = self.display_size()
        if not (0 <= point[0] < width and 0 <= point[1] < height):
            raise ValueError("swipe_coordinate_out_of_display" if gesture else "tap_coordinate_out_of_display")
        return point

    def execute(self, action: Any) -> Mapping[str, Any]:
        kind = str(action.action_type)
        ctr = self.controller
        before = self._commands_delivered
        try:
            if kind in {"click", "double_tap", "long_press"}:
                x, y = self._point(action.x, action.y, gesture=kind == "long_press")
                method = {"click": ctr.tap, "double_tap": ctr.double_tap, "long_press": ctr.long_press}[kind]
                result = method(x, y)
            elif kind == "drag":
                start = self._point(action.start_x, action.start_y, gesture=True)
                end = self._point(action.end_x, action.end_y, gesture=True)
                result = ctr.drag(*start, *end)
            elif kind in {"scroll", "swipe"}:
                direction = getattr(action, "direction", None) or ("down" if kind == "scroll" else "up")
                if direction not in {"up", "down", "left", "right"}:
                    raise ValueError("invalid MobileWorld scroll/swipe direction")
                if kind == "scroll":
                    direction = {"up": "down", "down": "up"}.get(direction, direction)
                    x, y = None, None
                else:
                    x, y = getattr(action, "x", None), getattr(action, "y", None)
                result = ctr.swipe(x, y, direction)
            elif kind == "input_text":
                text = str(getattr(action, "text", "") or "")
                if not text:
                    return {"ok": True, "attempted": False, "skipped": "empty_input"}
                if self._adb("shell", "settings", "get", "secure", "default_input_method") != ADB_KEYBOARD_IME:
                    return {"ok": False, "attempted": False, "outcome_known": True,
                            "error": "mobileworld_adb_keyboard_not_active"}
                result = ctr.text(text)
            elif kind in {"navigate_home", "navigate_back", "keyboard_enter"}:
                result = {"navigate_home": ctr.home, "navigate_back": ctr.back, "keyboard_enter": ctr.enter}[kind]()
            elif kind == "open_app":
                result = ctr.launch_app(str(getattr(action, "app_name", "") or ""))
            else:
                raise ValueError("not a MobileWorld phone action: " + kind)
        except MobileWorldPhoneError as exc:
            return {"ok": False, "attempted": True, "outcome_known": False,
                    "error": str(exc), "route": "mobileworld_official_controller"}
        receipt = {"ok": result.success, "attempted": bool(result.command),
                   "command_delivered": self._commands_delivered > before,
                   "outcome_known": False, "readback_verified": False,
                   "route": "mobileworld_official_controller"}
        if not result.success:
            receipt["error"] = result.error or "mobileworld_adb_command_failed"
        if kind == "input_text":
            receipt.update(input_semantics="insert_at_cursor_or_replace_selection",
                           text_sha256=hashlib.sha256(text.encode()).hexdigest(), text_length=len(text))
        return receipt

    def open_notification_shade(self) -> Mapping[str, Any]:
        # Legacy fixed-poll benchmark extension, never invoked by agent timers.
        self._adb("shell", "cmd", "statusbar", "expand-notifications")
        return {"ok": True, "route": "benchmark_fixed_poll_public_notification_shade"}

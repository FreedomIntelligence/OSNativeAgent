"""Common benchmark environment boundary for independently running GUI subjects.

World control and evaluator App readbacks are shared. An independent subject
does not start another agent's runtime, clear its database, or use its state as
GUI evidence. Subject trajectory evidence is attached by the scenario runner.
"""
from __future__ import annotations

from dataclasses import dataclass
from contextlib import contextmanager
import re
import shutil
import subprocess
from typing import Any, Mapping, Sequence

from .calibration_live import CalibrationLiveTransport, OsOwnedAppProbe
from .common_user_actor import read_android_time_ms


@contextmanager
def temporarily_isolate_android_packages(*, serial: str, adb_path: str | None = None,
                                        packages: Sequence[str] = ("org.osnative.agent",),
                                        process_runner: Any = subprocess.run, checkpoint=None):
    """Prevent Android from rebinding a competing subject's enabled services.

    Caller owns the device lease. Restore exact package enabled states even
    when setup or the experiment fails; never inspect another subject's DB.
    """
    if not re.fullmatch(r"[A-Za-z0-9._:-]+", serial):
        raise ValueError("invalid Android serial")
    adb = adb_path or shutil.which("adb") or "adb"
    restored_commands = {0: "default-state", 1: "enable", 2: "disable",
                         3: "disable-user", 4: "disable-until-used"}
    saved = []
    evidence = {"route": "temporary_android_package_disable", "packages": saved,
                "restoration": [], "other_agent_database_accessed": False}
    public_settings: dict[str, str] = {}
    assistant_holders: list[str] | None = None

    def command(*args: str) -> str:
        result = process_runner([adb, "-s", serial, "shell", *args], capture_output=True,
                                stdin=subprocess.DEVNULL, text=True, timeout=30, check=False)
        if result.returncode:
            raise RuntimeError("Android package isolation command failed")
        return str(result.stdout)

    def state(package: str) -> int | None:
        output = command("dumpsys", "package", package)
        match = re.search(r"User 0:[^\n]*\binstalled=true\b[^\n]*\benabled=(\d+)\b", output)
        return int(match.group(1)) if match else None

    def role_holders() -> list[str]:
        return command("cmd", "role", "get-role-holders", "--user", "0", "android.app.role.ASSISTANT").split()

    try:
        for package in packages:
            if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+", package):
                raise ValueError("invalid competing package")
            previous = state(package)
            if previous is None:
                continue  # The competing Agent need not be installed.
            if previous not in restored_commands:
                raise RuntimeError("unknown Android package enabled state")
            if assistant_holders is None:
                # Disabling the default assistant makes Android select a
                # fallback. Save public platform settings, not Agent state.
                assistant_holders = role_holders()
                public_settings = {name: command("settings", "get", "secure", name).strip() for name in (
                    "assistant", "voice_interaction_service", "enabled_notification_listeners",
                    "enabled_accessibility_services", "accessibility_enabled",
                )}
                for value in [*assistant_holders, *public_settings.values()]:
                    if not re.fullmatch(r"[A-Za-z0-9_./:]*", value):
                        raise RuntimeError("invalid public Android component setting")
                evidence["previous_public_settings"] = dict(public_settings)
                evidence["previous_assistant_role_holders"] = list(assistant_holders)
            saved.append({"package": package, "previous_enabled_state": previous})
            if checkpoint is not None:
                checkpoint(dict(evidence, phase="before_package_disable"))
            command("pm", "disable-user", "--user", "0", package)
            if state(package) != 3:
                raise RuntimeError("competing subject was not disabled")
        evidence["verification"] = isolate_other_subjects(
            serial=serial, adb_path=adb, packages=tuple(row["package"] for row in saved),
            process_runner=process_runner,
        )
        if checkpoint is not None:
            checkpoint(dict(evidence, phase="ready"))
        yield evidence
    finally:
        errors = []
        for row in reversed(saved):
            package, previous = row["package"], row["previous_enabled_state"]
            try:
                command("pm", restored_commands[previous], "--user", "0", package)
                restored = state(package) == previous
                evidence["restoration"].append({"package": package, "restored": restored})
                if not restored:
                    errors.append(package)
            except Exception:
                errors.append(package)
        if assistant_holders is not None:
            try:
                if role_holders() != assistant_holders:
                    if not assistant_holders:
                        command("cmd", "role", "clear-role-holders", "--user", "0", "android.app.role.ASSISTANT")
                    else:
                        for package in assistant_holders:
                            command("cmd", "role", "add-role-holder", "--user", "0", "android.app.role.ASSISTANT", package)
                for name, previous in public_settings.items():
                    if command("settings", "get", "secure", name).strip() != previous:
                        if previous == "null":
                            command("settings", "delete", "secure", name)
                        else:
                            command("settings", "put", "secure", name, previous)
                restored = role_holders() == assistant_holders and all(
                    command("settings", "get", "secure", name).strip() == value
                    for name, value in public_settings.items()
                )
                evidence["public_settings_restored"] = restored
                if not restored:
                    errors.append("public_android_settings")
            except Exception:
                errors.append("public_android_settings")
        if checkpoint is not None:
            checkpoint(dict(evidence, phase="cleanup", cleanup_errors=errors))
        if errors:
            raise RuntimeError("failed to restore Android package states: " + ", ".join(errors))


class GuiEvidenceProbe:
    def __init__(self, serial: str, adb: str) -> None:
        self.serial, self.adb = serial, adb

    def mark_notifications(self) -> None:
        # GUI answer/ask_user evidence comes from the common channel ledger.
        pass

    def snapshot(self, *, session_id: str | None = None) -> Mapping[str, Any]:
        return {"evidence_source": "gui_subject_trajectory", "internal_state_observed": False}

    def device_epoch_ms(self) -> int:
        return read_android_time_ms(self.serial, self.adb)

    def store_snapshot(self, **_kwargs: Any) -> Mapping[str, Any]:
        raise RuntimeError("independent GUI subjects have no OS-native store probe")


@dataclass
class GuiWorldTransport(CalibrationLiveTransport):
    reset_all_scoped_apps: bool = False

    def __post_init__(self) -> None:
        self.agent_probe = GuiEvidenceProbe(self.serial, self.adb_path or shutil.which("adb") or "adb")
        super().__post_init__()
        if self.reset_all_scoped_apps:
            # A prior retained run may have touched these Apps even if the new
            # scene does not declare them. Reset them before any subject turn.
            for app_id in ("alarm", "collections"):
                if app_id not in self.os_owned_probes:
                    self.os_owned_probes[app_id] = OsOwnedAppProbe(
                        serial=self.serial, adb_path=self.adb_path,
                        authority=f"org.osnative.{app_id}.research", package=f"org.osnative.{app_id}",
                    )

    def readback(self) -> Mapping[str, Any]:
        snapshot = dict(super().readback())
        # Legacy calibration monitor projections describe the native subject;
        # they are not measurements of this independently running baseline.
        snapshot["agent"] = dict(self.agent_probe.snapshot())
        return snapshot


def isolate_other_subjects(*, serial: str, adb_path: str | None = None,
                          packages: Sequence[str] = ("org.osnative.agent",),
                          process_runner: Any = subprocess.run) -> Mapping[str, Any]:
    """Stop competing packages through Android; no agent API or DB dependency."""
    if not re.fullmatch(r"[A-Za-z0-9._:-]+", serial):
        raise ValueError("invalid Android serial")
    adb = adb_path or shutil.which("adb") or "adb"
    checks = []
    for package in packages:
        if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+", package):
            raise ValueError("invalid competing package")
        stopped = process_runner([adb, "-s", serial, "shell", "am", "force-stop", package],
                                 capture_output=True, text=True, timeout=30, check=False)
        if stopped.returncode:
            raise RuntimeError("cannot isolate competing subject: " + package)
        pid = process_runner([adb, "-s", serial, "shell", "pidof", package],
                             capture_output=True, text=True, timeout=10, check=False)
        if str(pid.stdout).strip() or pid.returncode not in (0, 1):
            raise RuntimeError("competing subject is still running: " + package)
        checks.append({"package": package, "process_running": False})
    return {"route": "android_package_isolation", "other_subjects": checks,
            "other_agent_runtime_required": False, "other_agent_database_accessed": False}

"""Independent public notification input; never reads World or evaluator state."""
from __future__ import annotations

import base64
from contextlib import contextmanager
import hashlib
import json
from pathlib import Path
import re
import shlex
import subprocess
import time


PROTOCOL = "mobileclaw.public_notifications.v1"
WAKE_POLICY = "mobileclaw.notification_wakeup.v2"
VISIBLE_UPDATE_COALESCE_MS = 2000
PACKAGE = "org.mobileclaw.notifications"
COMPONENT = PACKAGE + "/.PublicNotificationListener"
DEFAULT_APK = Path(__file__).resolve().parents[4] / "apps/mobileclawnotifications/app/build/outputs/apk/debug/app-debug.apk"
PUBLIC_FIELDS = {
    "sequence", "kind", "package", "key", "post_time_ms", "received_at_ms",
    "channel", "group_summary", "title", "text", "big_text", "text_lines", "truncated",
}


class PublicNotificationError(RuntimeError):
    pass


class NotificationWakeFilter:
    """Public-content dedup; preserve reposts after Android removal.

    The helper labels a new post after removal as 'posted', not 'updated'.
    A->B->A content changes also remain separate observations.
    """
    def __init__(self):
        self._last = {}

    def admit(self, event):
        key = (event["package"], event["key"])
        content = {name: event[name] for name in (
            "channel", "group_summary", "title", "text", "big_text", "text_lines", "truncated")}
        content = json.dumps(content, sort_keys=True, ensure_ascii=False)
        previous = self._last.get(key)
        self._last[key] = (content, event["received_at_ms"])
        if key[0] == "android" and event["channel"] == "PHYSICAL_KEYBOARD":
            return "keyboard_configuration_record_only"
        if (event["kind"] == "updated" and previous is not None
                and previous[0] == content
                and 0 <= event["received_at_ms"] - previous[1] <= VISIBLE_UPDATE_COALESCE_MS):
            return "unchanged_visible_update"
        return None


class AndroidNotificationSource:
    """Reads the helper's real NLS journal through a shell-guarded host transport.

    The fixed 200ms ingress grace lets asynchronous Android callbacks arrive
    before the accelerated benchmark clock advances. It is not a model poll,
    uses no expected notifications, and is independent of World contents.
    """
    def __init__(self, *, serial, adb, process_runner=subprocess.run):
        self.serial, self.adb, self.process_runner = serial, adb, process_runner
        self.epoch = None
        self.cursor = 0
        self._initial = []

    def command(self, *args, timeout=30):
        try:
            result = self.process_runner([self.adb, "-s", self.serial, *args],
                                         text=True, capture_output=True, timeout=timeout, check=True)
            return result.stdout.strip()
        except (OSError, subprocess.SubprocessError) as exc:
            raise PublicNotificationError(f"Notification Android transport failed: {type(exc).__name__}") from exc

    def shell(self, *args):
        return self.command("shell", shlex.join(args))

    def _read(self, method):
        raw = self.shell("content", "call", "--uri", "content://" + PACKAGE,
                         "--method", method, "--arg", str(self.cursor))
        match = re.fullmatch(r"(?:Result: )?Bundle\[\{data=([A-Za-z0-9+/=]+)\}\]", raw)
        if not match:
            raise PublicNotificationError("Unreadable notification helper response")
        try:
            value = json.loads(base64.b64decode(match[1], validate=True))
            if value["protocol"] != PROTOCOL or value["connected"] is not True or value["error"]:
                raise ValueError("notification listener disconnected or collection failed")
            if not isinstance(value["epoch"], str) or not value["epoch"]:
                raise ValueError("missing notification epoch")
            if self.epoch is not None and self.epoch != value["epoch"]:
                raise ValueError("notification journal replaced during run")
            if not isinstance(value["events"], list):
                raise ValueError("invalid notification events")
            events = []
            cursor = self.cursor
            for event in value["events"]:
                if not isinstance(event, dict) or set(event) != PUBLIC_FIELDS:
                    raise ValueError("unexpected notification fields")
                if type(event["sequence"]) is not int or event["sequence"] != cursor + 1:
                    raise ValueError("notification sequence gap")
                if event["kind"] not in {"posted", "updated", "current"}:
                    raise ValueError("invalid notification kind")
                for key in ("package", "key", "channel", "title", "text", "big_text"):
                    if not isinstance(event[key], str):
                        raise ValueError("invalid notification text")
                for key in ("post_time_ms", "received_at_ms"):
                    if type(event[key]) is not int or event[key] < 0:
                        raise ValueError("invalid notification timestamp")
                if (not isinstance(event["text_lines"], list)
                        or not all(isinstance(line, str) for line in event["text_lines"])
                        or type(event["truncated"]) is not bool or type(event["group_summary"]) is not bool):
                    raise ValueError("invalid notification contents")
                cursor = event["sequence"]
                events.append(dict(event, event_id=f"{value['epoch']}:{cursor}"))
            self.epoch, self.cursor = value["epoch"], cursor
            return events
        except (ValueError, TypeError, KeyError) as exc:
            raise PublicNotificationError(str(exc)) from exc

    def start(self):
        self.epoch, self.cursor = None, 0
        self._initial = self._read("begin")

    def poll(self):
        if self._initial:
            rows, self._initial = self._initial, []
            return rows
        time.sleep(0.2)
        return self._read("read")


@contextmanager
def public_notification_phone(*, serial, adb, apk=DEFAULT_APK, checkpoint=None,
                              temporarily_disabled_packages=()):
    """Caller owns the device lease. Preserve other listeners and App data."""
    source = AndroidNotificationSource(serial=serial, adb=adb)
    apk = Path(apk).resolve()
    evidence = {"protocol": PROTOCOL, "package": PACKAGE, "apk": str(apk),
                "apk_sha256": hashlib.sha256(apk.read_bytes()).hexdigest(),
                "observation_source": "Android_NotificationListenerService",
                "transport": "shell_guarded_own_inbox_provider", "model_calls": 0}
    before = source.shell("settings", "get", "secure", "enabled_notification_listeners")
    previous = [] if before in ("", "null") else before.split(":")
    disabled = set(temporarily_disabled_packages)
    if any(not re.fullmatch(r'[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+', name) for name in disabled):
        raise PublicNotificationError('Invalid caller-owned disabled package')
    # The outer package-isolation context owns these entries and restores
    # them after reenabling their packages. Android prunes disabled listeners
    # asynchronously, so this inner context must not reinstall stale entries.
    delegated = [component for component in previous if component.split('/', 1)[0] in disabled]
    restore_previous = [component for component in previous if component not in delegated]
    restore_value = ':'.join(restore_previous) if before != 'null' else 'null'
    evidence['listener_restoration_delegated_to_package_isolation'] = delegated
    expanded = PACKAGE + "/" + PACKAGE + ".PublicNotificationListener"
    already_allowed = COMPONENT in previous or expanded in previous
    evidence["previous_listeners"] = before
    if checkpoint is not None:
        checkpoint(dict(evidence, phase="before_setup"))
    try:
        source.command("install", "-r", str(apk), timeout=120)
        installed = source.shell("pm", "path", PACKAGE)
        if not re.fullmatch(r"package:/[A-Za-z0-9_./=+~-]+\.apk", installed):
            raise PublicNotificationError("Unreadable installed notification helper APK")
        installed_hash = source.command("exec-out", "sha256sum", installed[8:]).split()[0]
        evidence["installed_sha256"] = installed_hash
        if installed_hash != evidence["apk_sha256"]:
            raise PublicNotificationError("Notification helper APK hash mismatch")
        source.shell("cmd", "notification", "allow_listener", COMPONENT)
        last_error = None
        for _ in range(30):
            try:
                source.start()
                break
            except PublicNotificationError as exc:
                last_error = exc
                time.sleep(0.2)
        else:
            raise PublicNotificationError(f"Notification listener did not connect: {last_error}")
        evidence["connected"] = True
        if checkpoint is not None:
            checkpoint(dict(evidence, phase="ready"))
        yield source, evidence
    finally:
        errors = []
        if not already_allowed:
            for command in (("cmd", "notification", "disallow_listener", COMPONENT),
                            ("am", "force-stop", PACKAGE)):
                try:
                    source.shell(*command)
                except Exception as exc:
                    errors.append(f"{command[1]}:{type(exc).__name__}:{exc}")
        # Android prunes a temporarily disabled competing package's listener
        # when NotificationManager rewrites this setting during allow/disallow.
        # Restore the snapshot explicitly; the outer package-isolation owner
        # restores package states afterwards. This never enables that package.
        try:
            if restore_value == "null":
                source.shell("settings", "delete", "secure", "enabled_notification_listeners")
            else:
                source.shell("settings", "put", "secure", "enabled_notification_listeners", shlex.quote(restore_value))
            evidence["restoration_method"] = "saved_secure_setting"
        except Exception as exc:
            errors.append(f"restore_settings:{type(exc).__name__}:{exc}")
        evidence["listeners_restored"] = False
        # NotificationManager persists access settings asynchronously.
        for _ in range(30):
            try:
                after = source.shell("settings", "get", "secure", "enabled_notification_listeners")
            except Exception as exc:
                errors.append(f"verify_settings:{type(exc).__name__}:{exc}")
                break
            current = set() if after in ("", "null") else set(after.split(":"))
            if current == set(restore_previous):
                evidence["listeners_restored"] = True
                break
            time.sleep(0.2)
        evidence["cleanup_errors"] = errors
        if checkpoint is not None:
            checkpoint(dict(evidence, phase="cleanup"))
        if errors or not evidence["listeners_restored"]:
            raise PublicNotificationError("Notification listener access was not restored")

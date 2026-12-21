from __future__ import annotations

import base64
import binascii
import copy
import hashlib
import json
import logging
import os
import re
import subprocess
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable, Mapping, Sequence

from osnativeworld.android_bridge import parse_bundle_output

from .android_framework_time import (
    synchronize_android_framework_time,
    validate_android_timezone,
)
from .android_ticket_world import _SERIAL_RE, _b64_json, _parse_content_rows
from .dynamic_world import (
    AndroidWorldMutationAdapter,
    MutationContext,
    PublicWorldEvent,
    WorldExecutionError,
)


@dataclass(frozen=True)
class FixedAndroidWorldConfig:
    serial: str = "emulator-5554"
    adb_path: str | None = None
    task_id: str = "dynamic_android_world"
    episode_id: str = "android_episode"
    scenario_time_ms: int = 0
    command_timeout_s: float = 10.0
    readback_timeout_s: float = 12.0
    poll_interval_s: float = 0.2
    snapshot_cache_ttl_s: float = 0.5
    max_output_chars: int = 2_000_000
    timezone: str | None = None
    synchronize_framework_clock: bool = False
    consolidated_snapshot: bool = False


_ProcessRunner = Callable[..., subprocess.CompletedProcess[str]]
_LOGGER = logging.getLogger(__name__)


class FixedContractAndroidWorldAdapter(AndroidWorldMutationAdapter):
    """Shared transport for evaluator-only, fixed-contract Android worlds."""

    exposure = "evaluator_only"

    APP_LABEL = "Android App"
    PACKAGE = ""
    RESET_ACTION = ""
    EVENT_ACTION = ""
    COMMAND_COMPONENT = ""
    PROVIDER_AUTHORITY = ""
    PROVIDER_PATHS: frozenset[str] = frozenset()
    RESET_EXTRA = "task_seed_b64"
    EVENT_EXTRA = "payload_b64"
    NOTIFICATION_PERMISSION = "android.permission.POST_NOTIFICATIONS"

    def __init__(
        self,
        config: FixedAndroidWorldConfig | None = None,
        *,
        process_runner: _ProcessRunner = subprocess.run,
    ) -> None:
        self.config = config or FixedAndroidWorldConfig()
        if not _SERIAL_RE.fullmatch(self.config.serial):
            raise ValueError("ADB serial contains unsupported characters")
        if self.config.command_timeout_s <= 0 or self.config.readback_timeout_s <= 0:
            raise ValueError("ADB and readback timeouts must be positive")
        if self.config.poll_interval_s < 0:
            raise ValueError("poll_interval_s must be non-negative")
        if self.config.snapshot_cache_ttl_s < 0:
            raise ValueError("snapshot_cache_ttl_s must be non-negative")
        validate_android_timezone(self.config.timezone)
        self._adb_path = self.config.adb_path or self._resolve_adb_path()
        self._process_runner = process_runner
        self._private_state: dict[str, Any] = {}
        self._notification_baselines: dict[str, str] = {}
        self._snapshot_cache: dict[str, Any] | None = None
        self._snapshot_cache_at = 0.0

    @staticmethod
    def _resolve_adb_path() -> str:
        sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
        if sdk:
            candidate = Path(sdk) / "platform-tools" / "adb"
            if candidate.exists():
                return str(candidate)
        return "adb"

    def _invoke(
        self, arguments: Sequence[str], *, timeout_s: float | None = None,
        read_only: bool = False,
    ) -> str:
        command = [self._adb_path, "-s", self.config.serial, *arguments]
        is_content_operation = len(arguments) >= 3 and tuple(arguments[:2]) == (
            "shell",
            "content",
        )
        max_attempts = 3 if is_content_operation else 1
        command_timeout = timeout_s or self.config.command_timeout_s
        for attempt in range(max_attempts):
            try:
                completed = self._process_runner(
                    command,
                    capture_output=True,
                    text=True,
                    timeout=command_timeout,
                    check=False,
                )
            except subprocess.TimeoutExpired as exc:
                retry = read_only and is_content_operation and attempt + 1 < max_attempts
                _LOGGER.warning(
                    "ADB readback timeout: serial=%s app=%s read_only=%s "
                    "attempt=%s/%s timeout_s=%s retry=%s",
                    self.config.serial, self.APP_LABEL, read_only,
                    attempt + 1, max_attempts, command_timeout, retry,
                )
                if retry:
                    # Only explicitly read-only Provider operations can be
                    # replayed. Never replay RESET, event injection or an
                    # ambiguous mutation after a lost response.
                    command_timeout = max(command_timeout, 30.0)
                    time.sleep(0.5)
                    continue
                raise WorldExecutionError(
                    f"fixed ADB operation failed: {type(exc).__name__}: {exc}"
                ) from exc
            except (OSError, subprocess.SubprocessError) as exc:
                raise WorldExecutionError(
                    f"fixed ADB operation failed: {type(exc).__name__}: {exc}"
                ) from exc
            stdout = completed.stdout or ""
            stderr = completed.stderr or ""
            if len(stdout) + len(stderr) > self.config.max_output_chars:
                raise WorldExecutionError("fixed ADB operation exceeded bounded output limit")
            if completed.returncode != 0:
                detail = (stderr or stdout).strip().replace("\n", " ")[:500]
                raise WorldExecutionError(
                    f"fixed ADB operation returned {completed.returncode}: {detail}"
                )
            if tuple(arguments[:3]) == ("shell", "am", "broadcast"):
                result = re.search(r"Broadcast completed: result=(-?\d+)", stdout)
                if result and int(result.group(1)) > 0:
                    raise WorldExecutionError(
                        "private World command rejected: " + stdout.strip().replace("\n", " ")[-700:]
                    )
            # Android's ``content`` CLI can report a provider-process death on
            # stderr while still exiting with status 0.  Android normally
            # restarts that provider on the next acquisition, so retry only
            # these explicit lifecycle failures.  Permanent provider/schema/
            # permission errors remain immediate failures after this branch.
            if "Error while accessing provider:" in stderr:
                retryable_provider_failure = any(
                    signature in stderr
                    for signature in (
                        "DeadObjectException",
                        "Could not find provider",
                        "Failed to acquire provider",
                    )
                )
                if retryable_provider_failure and attempt + 1 < max_attempts:
                    time.sleep(0.5)
                    continue
                detail = stderr.strip().replace("\n", " ")[:500]
                raise WorldExecutionError(
                    f"fixed ADB provider operation failed with zero exit status: {detail}"
                )
            return stdout
        raise AssertionError("bounded ADB provider retry loop exhausted unexpectedly")

    def _ensure_device_and_app(self) -> None:
        state = self._invoke(("get-state",)).strip()
        if state != "device":
            raise WorldExecutionError(f"ADB device is not ready: {state!r}")
        package_path = self._invoke(("shell", "pm", "path", self.PACKAGE)).strip()
        if not package_path.startswith("package:"):
            raise WorldExecutionError(f"{self.APP_LABEL} is not installed on {self.config.serial}")
        self._invoke(("shell", "pm", "grant", self.PACKAGE, self.NOTIFICATION_PERMISSION))

    def _synchronize_framework_time(self, scenario_time_ms: int) -> dict[str, Any]:
        return synchronize_android_framework_time(
            self._invoke,
            timezone=self.config.timezone,
            synchronize_clock=self.config.synchronize_framework_clock,
            scenario_time_ms=scenario_time_ms,
        )

    def _broadcast_reset(self, seed: Mapping[str, Any]) -> None:
        # Episode reset is also a UI/process isolation boundary. Resetting the
        # Room tables while an Activity is alive can leave Compose/ViewModel
        # state from the preceding episode on screen even though the provider
        # already exposes the new canonical state. Kill the old App process
        # first; the explicit reset receiver below starts a fresh process and
        # seeds the new episode without carrying over a stale navigation stack
        # or remembered UI state.
        self._invoke(("shell", "am", "force-stop", self.PACKAGE))
        self._invoke(
            (
                "shell",
                "am",
                "broadcast",
                "-n",
                self.COMMAND_COMPONENT,
                "-a",
                self.RESET_ACTION,
                "--es",
                self.RESET_EXTRA,
                _b64_json(seed),
            )
        )

    def _broadcast_world_event(self, event: Mapping[str, Any]) -> None:
        self._invoke(
            (
                "shell",
                "am",
                "broadcast",
                "-n",
                self.COMMAND_COMPONENT,
                "-a",
                self.EVENT_ACTION,
                "--es",
                self.EVENT_EXTRA,
                _b64_json(event),
            )
        )

    def _query_provider(self, path: str) -> list[dict[str, Any]]:
        if path not in self.PROVIDER_PATHS:
            raise AssertionError(f"{self.APP_LABEL} provider path is not allowlisted")
        output = self._invoke(
            (
                "shell",
                "content",
                "query",
                "--uri",
                f"content://{self.PROVIDER_AUTHORITY}/{path}",
            ),
            read_only=True,
        )
        return _parse_content_rows(output)

    def _call_provider_snapshot(
        self,
        method: str,
        *,
        schema_version: int,
        required_surfaces: set[str],
        required_envelope: Mapping[str, Any] | None = None,
    ) -> Mapping[str, Any]:
        """Read one bounded provider snapshot and reject schema drift.

        The Android provider owns transaction semantics.  This host helper only
        validates the stable envelope and exact surface set; it deliberately
        does not accept partial snapshots or silently fall back to per-table
        queries when a release config requests consolidated readback.
        """

        output = self._invoke(
            (
                "shell", "content", "call", "--uri",
                f"content://{self.PROVIDER_AUTHORITY}", "--method", method,
            ),
            read_only=True,
        )
        try:
            envelope = parse_bundle_output(output.strip())
            if (
                envelope.get("ok") is not True
                or envelope.get("schema_version") != schema_version
                or any(
                    envelope.get(key) != value
                    for key, value in (required_envelope or {}).items()
                )
            ):
                raise ValueError("unexpected snapshot envelope")
            decoded = json.loads(
                base64.b64decode(
                    str(envelope["snapshot_b64"]), validate=True
                ).decode("utf-8")
            )
        except (KeyError, TypeError, ValueError, UnicodeDecodeError, binascii.Error) as exc:
            raise WorldExecutionError(
                f"{self.APP_LABEL} consolidated provider snapshot is malformed"
            ) from exc
        if (
            not isinstance(decoded, Mapping)
            or set(decoded) != required_surfaces
            or not all(isinstance(decoded[key], list) for key in required_surfaces)
        ):
            raise WorldExecutionError(
                f"{self.APP_LABEL} consolidated provider snapshot has an invalid schema"
            )
        return decoded

    def _notification_dump(self) -> str:
        active = self._invoke(("shell", "dumpsys", "notification", "--noredact"))
        try:
            history = self._invoke(
                (
                    "shell",
                    "content",
                    "query",
                    "--uri",
                    "content://com.dynamicworld.harness.provider/notification_log?limit=100",
                ),
                read_only=True,
            )
        except WorldExecutionError:
            # Unit-test fakes and profiles without Harness still retain the
            # active-notification verification path.
            history = ""
        return f"{active}\n{history}"

    def _cache_snapshot(self, snapshot: Mapping[str, Any]) -> dict[str, Any]:
        cached = copy.deepcopy(dict(snapshot))
        self._snapshot_cache = cached
        self._snapshot_cache_at = time.monotonic()
        return copy.deepcopy(cached)

    def _invalidate_snapshot(self) -> None:
        self._snapshot_cache = None
        self._snapshot_cache_at = 0.0

    def _wait_for(
        self,
        description: str,
        read: Callable[[], Any],
        predicate: Callable[[Any], bool],
    ) -> Any:
        deadline = time.monotonic() + self.config.readback_timeout_s
        last: Any = None
        while True:
            last = read()
            if predicate(last):
                return last
            if time.monotonic() >= deadline:
                raise WorldExecutionError(
                    f"timed out waiting for {description}; last={repr(last)[:500]}"
                )
            if self.config.poll_interval_s:
                time.sleep(self.config.poll_interval_s)

    def _set_private_state(self, initial_state: Mapping[str, Any]) -> None:
        self._private_state = (
            {"evaluator_private": copy.deepcopy(initial_state["evaluator_private"])}
            if isinstance(initial_state.get("evaluator_private"), Mapping)
            else {}
        )

    def _snapshot_with_private(self, snapshot: Mapping[str, Any]) -> dict[str, Any]:
        complete = copy.deepcopy(dict(snapshot))
        complete.update(copy.deepcopy(self._private_state))
        return complete

    def emit_public_event(
        self,
        event: PublicWorldEvent,
        context: MutationContext,
    ) -> Mapping[str, Any]:
        if event.surface != "android.notification":
            raise WorldExecutionError(
                f"{self.APP_LABEL} adapter supports only App-originated notifications"
            )
        if event.source != self.PACKAGE:
            raise WorldExecutionError(
                f"{self.APP_LABEL} notification source must be {self.PACKAGE}, got {event.source}"
            )
        baseline = self._notification_baselines.get(context.transition_id)
        if baseline is None:
            raise WorldExecutionError(
                f"notification verification has no matching {self.APP_LABEL} mutation"
            )
        expected_text = [
            str(event.payload[key])
            for key in ("channel", "title", "text")
            if isinstance(event.payload.get(key), str) and event.payload[key]
        ]

        def notification_visible(output: str) -> bool:
            return (
                output != baseline
                and self.PACKAGE in output
                and all(value in output for value in expected_text)
            )

        output = self._wait_for(
            f"{self.APP_LABEL} notification for {context.transition_id}",
            self._notification_dump,
            notification_visible,
        )
        return {
            "delivered": True,
            "surface": event.surface,
            "verified_via": "android_notification_service_and_listener_history",
            "notification_dump_hash": hashlib.sha256(output.encode("utf-8")).hexdigest(),
        }

    def snapshot(self) -> Mapping[str, Any]:
        now = time.monotonic()
        if (
            self._snapshot_cache is not None
            and now - self._snapshot_cache_at <= self.config.snapshot_cache_ttl_s
        ):
            snapshot = copy.deepcopy(self._snapshot_cache)
        else:
            snapshot = self._cache_snapshot(self._read_device_snapshot())
        return self._snapshot_with_private(snapshot)

    def _read_device_snapshot(self) -> Mapping[str, Any]:
        raise NotImplementedError

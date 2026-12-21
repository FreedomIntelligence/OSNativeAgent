from __future__ import annotations

import argparse
import copy
import json
import os
import subprocess
import time
from pathlib import Path
from typing import Any, Callable, Mapping, Sequence

from osnativeworld.android_bridge import parse_bundle_output
from osnativeworld.brightness import (
    brightness_raw_to_slider_percent,
    brightness_slider_percent_to_raw,
)

from .android_app_world_base import FixedAndroidWorldConfig
from .android_ticket_world import _parse_content_rows, _state_hash
from .dynamic_world import (
    AndroidWorldMutationAdapter,
    DynamicMobileWorldRunner,
    MutationContext,
    MutationRequest,
    PublicWorldEvent,
    ScenarioManifest,
    WorldExecutionError,
    WorldStatus,
)


_ProcessRunner = Callable[..., subprocess.CompletedProcess[str]]


class AndroidSystemContextWorldAdapter(AndroidWorldMutationAdapter):
    """Evaluator control/readback for real Android framework state."""

    HARNESS_EVENTS_URI = "content://com.dynamicworld.harness.provider/events"

    def __init__(
        self,
        config: FixedAndroidWorldConfig | None = None,
        *,
        process_runner: _ProcessRunner = subprocess.run,
    ) -> None:
        self.config = config or FixedAndroidWorldConfig()
        self._adb_path = self.config.adb_path or self._resolve_adb_path()
        self._process_runner = process_runner
        self._private_state: dict[str, Any] = {}
        self._event_baselines: dict[str, int] = {}

    @staticmethod
    def _resolve_adb_path() -> str:
        sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
        if sdk:
            candidate = Path(sdk) / "platform-tools" / "adb"
            if candidate.exists():
                return str(candidate)
        return "adb"

    def _invoke(self, arguments: Sequence[str], *, timeout_s: float | None = None) -> str:
        command = [self._adb_path, "-s", self.config.serial, *arguments]
        try:
            completed = self._process_runner(
                command,
                capture_output=True,
                text=True,
                timeout=timeout_s or self.config.command_timeout_s,
                check=False,
            )
        except (OSError, subprocess.SubprocessError) as exc:
            raise WorldExecutionError(f"Android system command failed: {exc}") from exc
        if completed.returncode != 0:
            detail = (completed.stderr or completed.stdout).strip()[:500]
            raise WorldExecutionError(
                f"Android system command exited {completed.returncode}: {detail}"
            )
        return completed.stdout.strip()

    def _device_ready(self) -> None:
        if self._invoke(("get-state",)) != "device":
            raise WorldExecutionError(f"Android device is not ready: {self.config.serial}")
        package = self._invoke(
            ("shell", "pm", "path", "com.dynamicworld.harness")
        )
        if not package.startswith("package:"):
            raise WorldExecutionError("Dynamic World Harness is not installed")

    def _ensure_system_monitor(self) -> None:
        uri = "content://com.dynamicworld.harness.provider/system"
        self._invoke((
            "shell", "content", "call", "--uri", uri,
            "--method", "system_monitor_start",
        ))
        deadline = time.monotonic() + self.config.readback_timeout_s
        last: Mapping[str, Any] = {}
        while True:
            last = parse_bundle_output(self._invoke((
                "shell", "content", "call", "--uri", uri,
                "--method", "system_monitor_status",
            )))
            if (
                last.get("ok") is True
                and last.get("running") is True
                and last.get("receiver_registered") is True
                and last.get("connectivity_callback_registered") is True
            ):
                return
            if time.monotonic() >= deadline:
                raise WorldExecutionError(
                    f"system-state monitor did not become ready: {last!r}"
                )
            if self.config.poll_interval_s:
                time.sleep(self.config.poll_interval_s)

    @staticmethod
    def _integer(value: str, label: str, *, minimum: int, maximum: int) -> int:
        try:
            parsed = int(value.strip())
        except ValueError as exc:
            raise WorldExecutionError(f"invalid {label} readback: {value!r}") from exc
        if parsed < minimum or parsed > maximum:
            raise WorldExecutionError(f"out-of-range {label} readback: {parsed}")
        return parsed

    def _system_snapshot(self) -> dict[str, Any]:
        framework = parse_bundle_output(self._invoke((
            "shell", "content", "call",
            "--uri", "content://com.dynamicworld.harness.provider/system",
            "--method", "system_get_state",
        )))
        if framework.get("ok") is not True:
            raise WorldExecutionError(
                f"Android framework state is unavailable: {framework!r}"
            )
        transports_raw = framework.get("network_transports_json", "[]")
        try:
            transports_value = json.loads(str(transports_raw))
        except json.JSONDecodeError as exc:
            raise WorldExecutionError(
                f"invalid connectivity transports readback: {transports_raw!r}"
            ) from exc
        if not isinstance(transports_value, list) or not all(
            isinstance(item, str) for item in transports_value
        ):
            raise WorldExecutionError(
                f"invalid connectivity transports readback: {transports_value!r}"
            )
        ringer_mode = str(framework.get("ringer_mode", ""))
        if ringer_mode not in {"normal", "vibrate", "silent"}:
            raise WorldExecutionError(
                f"invalid ringer mode readback: {ringer_mode!r}"
            )
        do_not_disturb_mode = str(framework.get("do_not_disturb_mode", ""))
        if do_not_disturb_mode not in {"off", "priority", "alarms", "none"}:
            raise WorldExecutionError(
                f"invalid do-not-disturb readback: {do_not_disturb_mode!r}"
            )
        level = self._integer(
            self._invoke(("shell", "cmd", "battery", "get", "level")),
            "battery level",
            minimum=0,
            maximum=100,
        )
        status = self._integer(
            self._invoke(("shell", "cmd", "battery", "get", "status")),
            "battery status",
            minimum=1,
            maximum=5,
        )
        raw_mode = self._integer(
            self._invoke(
                ("shell", "settings", "get", "system", "screen_brightness_mode")
            ),
            "display brightness mode",
            minimum=0,
            maximum=1,
        )
        raw_level = self._integer(
            self._invoke(
                ("shell", "settings", "get", "system", "screen_brightness")
            ),
            "display brightness",
            minimum=0,
            maximum=255,
        )
        return {
            "android": {
                "battery": {
                    "level": level,
                    "charging": status == 2,
                    "status": status,
                },
                "display": {
                    "brightness_percent": brightness_raw_to_slider_percent(raw_level),
                    "brightness_raw": raw_level,
                    "mode": "automatic" if raw_mode == 1 else "manual",
                },
                "audio": {
                    "ringer_mode": ringer_mode,
                    "do_not_disturb_mode": do_not_disturb_mode,
                },
                "connectivity": {
                    "airplane_mode": framework.get("airplane_mode") is True,
                    "network_available": framework.get("network_available") is True,
                    "network_validated": framework.get("network_validated") is True,
                    "network_transports": sorted(transports_value),
                    "wifi_enabled": framework.get("wifi_enabled") is True,
                },
            }
        }

    def _set_battery_charging(self, charging: bool) -> None:
        """Keep framework status and the user-visible plug state consistent."""

        if charging:
            self._invoke(("shell", "cmd", "battery", "set", "-f", "ac", "1"))
            status = "2"
        else:
            self._invoke(("shell", "cmd", "battery", "unplug", "-f"))
            status = "3"
        self._invoke(("shell", "cmd", "battery", "set", "-f", "status", status))

    def _wait_for_snapshot(
        self,
        description: str,
        predicate: Callable[[Mapping[str, Any]], bool],
    ) -> Mapping[str, Any]:
        deadline = time.monotonic() + self.config.readback_timeout_s
        last: Mapping[str, Any] = {}
        while True:
            last = self._system_snapshot()
            if predicate(last):
                return last
            if time.monotonic() >= deadline:
                raise WorldExecutionError(
                    f"timed out waiting for {description}; last={last!r}"
                )
            if self.config.poll_interval_s:
                time.sleep(self.config.poll_interval_s)

    def _events_after(self, sequence: int) -> list[dict[str, Any]]:
        output = self._invoke((
            "shell",
            "content",
            "query",
            "--uri",
            f"{self.HARNESS_EVENTS_URI}?after={sequence}&limit=100",
        ))
        return _parse_content_rows(output)

    def _event_tail(self) -> int:
        rows = self._events_after(0)
        sequences = [
            self._integer(str(row.get("sequence", "")), "event sequence", minimum=1, maximum=2**63 - 1)
            for row in rows
            if row.get("sequence") is not None
        ]
        return max(sequences, default=0)

    @staticmethod
    def _validate_seed(
        initial_state: Mapping[str, Any],
    ) -> tuple[int, bool, int, str, bool, str, str]:
        unsupported = set(initial_state) - {"android", "evaluator_private"}
        if unsupported:
            raise WorldExecutionError(
                "system-context world has unsupported roots: "
                + ", ".join(sorted(str(item) for item in unsupported))
            )
        android = initial_state.get("android")
        if not isinstance(android, Mapping):
            raise WorldExecutionError("system-context world requires initial_state.android")
        if set(android) - {"battery", "display", "connectivity", "audio"}:
            raise WorldExecutionError(
                "system-context seed supports only battery, display, connectivity, and audio"
            )
        battery = android.get("battery")
        display = android.get("display")
        connectivity = android.get("connectivity", {"airplane_mode": False})
        audio = android.get(
            "audio",
            {"ringer_mode": "normal", "do_not_disturb_mode": "off"},
        )
        if not isinstance(battery, Mapping) or not isinstance(display, Mapping):
            raise WorldExecutionError("system-context seed requires battery and display objects")
        if not isinstance(connectivity, Mapping):
            raise WorldExecutionError("system-context connectivity seed must be an object")
        if not isinstance(audio, Mapping):
            raise WorldExecutionError("system-context audio seed must be an object")
        if set(connectivity) != {"airplane_mode"}:
            raise WorldExecutionError(
                "system-context connectivity seed supports only airplane_mode"
            )
        if set(audio) != {"ringer_mode", "do_not_disturb_mode"}:
            raise WorldExecutionError(
                "system-context audio seed requires ringer_mode and do_not_disturb_mode"
            )
        level = battery.get("level")
        charging = battery.get("charging")
        brightness = display.get("brightness_percent")
        mode = display.get("mode")
        if isinstance(level, bool) or not isinstance(level, int) or not 0 <= level <= 100:
            raise WorldExecutionError("battery.level must be an integer from 0 to 100")
        if not isinstance(charging, bool):
            raise WorldExecutionError("battery.charging must be boolean")
        if (
            isinstance(brightness, bool)
            or not isinstance(brightness, int)
            or not 0 <= brightness <= 100
        ):
            raise WorldExecutionError(
                "display.brightness_percent must be an integer from 0 to 100"
            )
        if mode not in {"manual", "automatic"}:
            raise WorldExecutionError("display.mode must be manual or automatic")
        airplane_mode = connectivity.get("airplane_mode")
        if not isinstance(airplane_mode, bool):
            raise WorldExecutionError("connectivity.airplane_mode must be boolean")
        ringer_mode = audio.get("ringer_mode")
        if ringer_mode not in {"normal", "vibrate", "silent"}:
            raise WorldExecutionError(
                "audio.ringer_mode must be normal, vibrate, or silent"
            )
        do_not_disturb_mode = audio.get("do_not_disturb_mode")
        if do_not_disturb_mode not in {"off", "priority", "alarms", "none"}:
            raise WorldExecutionError(
                "audio.do_not_disturb_mode must be off, priority, alarms, or none"
            )
        return (
            level,
            charging,
            brightness,
            str(mode),
            airplane_mode,
            str(ringer_mode),
            str(do_not_disturb_mode),
        )

    def reset(self, initial_state: Mapping[str, Any]) -> Mapping[str, Any]:
        self._device_ready()
        self._ensure_system_monitor()
        (
            level,
            charging,
            brightness,
            mode,
            airplane_mode,
            ringer_mode,
            do_not_disturb_mode,
        ) = self._validate_seed(initial_state)
        self._private_state = (
            {"evaluator_private": copy.deepcopy(initial_state["evaluator_private"])}
            if isinstance(initial_state.get("evaluator_private"), Mapping)
            else {}
        )
        self._event_baselines.clear()
        self._invoke(("shell", "cmd", "battery", "reset", "-f"))
        self._set_battery_charging(charging)
        self._invoke(("shell", "cmd", "battery", "set", "-f", "level", str(level)))
        self._invoke((
            "shell", "settings", "put", "system", "screen_brightness_mode",
            "1" if mode == "automatic" else "0",
        ))
        raw_brightness = brightness_slider_percent_to_raw(brightness)
        canonical_brightness = brightness_raw_to_slider_percent(raw_brightness)
        self._invoke((
            "shell", "settings", "put", "system", "screen_brightness",
            str(raw_brightness),
        ))
        self._invoke((
            "shell", "cmd", "connectivity", "airplane-mode",
            "enable" if airplane_mode else "disable",
        ))
        audio_reset = parse_bundle_output(self._invoke((
            "shell", "content", "call",
            "--uri", "content://com.dynamicworld.harness.provider/system",
            "--method", "benchmark_reset_audio_state",
            "--extra", f"ringer_mode:s:{ringer_mode}",
            "--extra", f"do_not_disturb_mode:s:{do_not_disturb_mode}",
        )))
        if audio_reset.get("ok") is not True or audio_reset.get("verified") is not True:
            raise WorldExecutionError(
                f"Android audio reset was rejected: {audio_reset!r}"
            )
        snapshot = self._wait_for_snapshot(
            "system-context reset readback",
            lambda state: (
                state["android"]["battery"]["level"] == level
                and state["android"]["battery"]["charging"] is charging
                and state["android"]["display"]["brightness_percent"]
                == canonical_brightness
                and state["android"]["display"]["mode"] == mode
                and state["android"]["connectivity"]["airplane_mode"]
                is airplane_mode
                and state["android"]["connectivity"]["network_available"]
                is (not airplane_mode)
                and state["android"]["audio"]["ringer_mode"] == ringer_mode
                and state["android"]["audio"]["do_not_disturb_mode"]
                == do_not_disturb_mode
            ),
        )
        return {
            "transport": "adb_android_framework_state",
            "verified_via": "framework_and_settings_readback",
            "state_hash": _state_hash(self._with_private(snapshot)),
        }

    def apply_batch(
        self,
        mutations: Sequence[MutationRequest],
        context: MutationContext,
    ) -> Mapping[str, Any]:
        if not mutations:
            raise WorldExecutionError("system-context transition has no mutations")
        self._event_baselines[context.transition_id] = self._event_tail()
        expected: dict[str, Any] = {}
        for mutation in mutations:
            if mutation.operation != "set" or "value" not in mutation.arguments:
                raise WorldExecutionError("system-context mutations must be set operations")
            value = mutation.arguments["value"]
            if mutation.target == "android.battery.level":
                if isinstance(value, bool) or not isinstance(value, int) or not 0 <= value <= 100:
                    raise WorldExecutionError("battery level mutation must be 0..100")
                self._invoke((
                    "shell", "cmd", "battery", "set", "-f", "level", str(value),
                ))
                expected[mutation.target] = value
            elif mutation.target == "android.battery.charging":
                if not isinstance(value, bool):
                    raise WorldExecutionError("battery charging mutation must be boolean")
                self._set_battery_charging(value)
                expected[mutation.target] = value
            elif mutation.target == "android.display.brightness_percent":
                if isinstance(value, bool) or not isinstance(value, int) or not 0 <= value <= 100:
                    raise WorldExecutionError("brightness mutation must be 0..100")
                raw_brightness = brightness_slider_percent_to_raw(value)
                self._invoke((
                    "shell", "settings", "put", "system", "screen_brightness",
                    str(raw_brightness),
                ))
                expected[mutation.target] = brightness_raw_to_slider_percent(
                    raw_brightness
                )
            elif mutation.target == "android.connectivity.airplane_mode":
                if not isinstance(value, bool):
                    raise WorldExecutionError(
                        "connectivity airplane_mode mutation must be boolean"
                    )
                self._invoke((
                    "shell", "cmd", "connectivity", "airplane-mode",
                    "enable" if value else "disable",
                ))
                expected[mutation.target] = value
                expected["android.connectivity.network_available"] = not value
            else:
                raise WorldExecutionError(
                    f"unsupported system-context mutation target: {mutation.target}"
                )

        def settled(state: Mapping[str, Any]) -> bool:
            for target, value in expected.items():
                current: Any = state
                for part in target.split("."):
                    current = current[part]
                if current != value:
                    return False
            return True

        after = self._wait_for_snapshot(
            f"system-context transition {context.transition_id}", settled
        )
        return {
            "applied": len(mutations),
            "verified_via": "framework_and_settings_readback",
            "state_hash": _state_hash(self._with_private(after)),
        }

    def emit_public_event(
        self,
        event: PublicWorldEvent,
        context: MutationContext,
    ) -> Mapping[str, Any]:
        if event.surface != "android.system_event":
            raise WorldExecutionError("system-context events must use android.system_event")
        baseline = self._event_baselines.get(context.transition_id)
        if baseline is None:
            raise WorldExecutionError("system event verification has no mutation baseline")
        expected_kind = event.payload.get("state_kind")
        if expected_kind not in {"battery", "connectivity"}:
            raise WorldExecutionError(
                "system event state_kind must be battery or connectivity"
            )
        deadline = time.monotonic() + self.config.readback_timeout_s
        last: list[dict[str, Any]] = []
        while True:
            last = self._events_after(baseline)
            for row in last:
                payload: Mapping[str, Any] = {}
                try:
                    raw_payload = json.loads(str(row.get("payload_json", "{}")))
                    if isinstance(raw_payload, Mapping):
                        payload = raw_payload
                except json.JSONDecodeError:
                    pass
                payload_matches = payload.get("state_kind") == expected_kind
                if expected_kind == "battery":
                    expected_level = event.payload.get("battery_level")
                    expected_charging = event.payload.get("battery_charging")
                    payload_matches = payload_matches and (
                        expected_level is None
                        or payload.get("battery_level") == expected_level
                    ) and (
                        expected_charging is None
                        or payload.get("battery_charging") == expected_charging
                    )
                else:
                    expected_available = event.payload.get("network_available")
                    expected_validated = event.payload.get("network_validated")
                    expected_transports = event.payload.get("network_transports")
                    payload_matches = payload_matches and (
                        expected_available is None
                        or payload.get("network_available") == expected_available
                    ) and (
                        expected_validated is None
                        or payload.get("network_validated") == expected_validated
                    ) and (
                        expected_transports is None
                        or payload.get("network_transports") == expected_transports
                    )
                if (
                    row.get("source_app") == event.source
                    and row.get("event_type") == event.event_type
                    and row.get("posting_package") == "android"
                    and (not event.payload.get("title") or row.get("title") == event.payload.get("title"))
                    and (not event.payload.get("text") or row.get("text") == event.payload.get("text"))
                    and payload_matches
                ):
                    return {
                        "delivered": True,
                        "surface": event.surface,
                        "verified_via": "harness_durable_framework_callback_ledger",
                        "sequence": int(str(row["sequence"])),
                    }
            if time.monotonic() >= deadline:
                raise WorldExecutionError(
                    f"timed out waiting for framework callback; rows={last!r}"
                )
            if self.config.poll_interval_s:
                time.sleep(self.config.poll_interval_s)

    def _with_private(self, snapshot: Mapping[str, Any]) -> dict[str, Any]:
        return copy.deepcopy(dict(snapshot)) | copy.deepcopy(self._private_state)

    def snapshot(self) -> Mapping[str, Any]:
        return self._with_private(self._system_snapshot())


def create_adapter(
    manifest: ScenarioManifest,
    *,
    serial: str,
    adb_path: str | None = None,
) -> AndroidSystemContextWorldAdapter:
    return AndroidSystemContextWorldAdapter(FixedAndroidWorldConfig(
        serial=serial,
        adb_path=adb_path,
        task_id=manifest.scenario_id,
        episode_id=manifest.episode_id,
    ))


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Run an evaluator-only Android system-context scenario"
    )
    parser.add_argument("--scenario", required=True)
    parser.add_argument("--artifact-dir", required=True)
    parser.add_argument("--serial", default=os.environ.get("ADB_SERIAL", "emulator-5554"))
    parser.add_argument("--adb-path")
    parser.add_argument("--readback-timeout", type=float, default=12.0)
    parser.add_argument("--advance-to", type=int, action="append", default=[])
    parser.add_argument("--replay-trace")
    args = parser.parse_args(argv)
    manifest = ScenarioManifest.load(args.scenario)
    adapter = AndroidSystemContextWorldAdapter(FixedAndroidWorldConfig(
        serial=args.serial,
        adb_path=args.adb_path,
        task_id=manifest.scenario_id,
        episode_id=manifest.episode_id,
        readback_timeout_s=args.readback_timeout,
    ))
    if args.replay_trace:
        runner = DynamicMobileWorldRunner.replay(
            manifest,
            adapter,
            args.replay_trace,
            artifact_dir=args.artifact_dir,
        )
    else:
        runner = DynamicMobileWorldRunner(
            manifest,
            adapter,
            artifact_dir=args.artifact_dir,
        )
        runner.start()
        for target in args.advance_to:
            runner.advance_to(target)
    print(json.dumps(runner.public_status(), ensure_ascii=False, indent=2, sort_keys=True))
    return 1 if runner.status == WorldStatus.FAILED else 0


if __name__ == "__main__":
    raise SystemExit(main())


__all__ = ["AndroidSystemContextWorldAdapter", "create_adapter", "main"]

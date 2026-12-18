from __future__ import annotations

import argparse
import base64
import copy
import hashlib
import json
import os
import subprocess
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable, Mapping, Sequence

from osnativeworld.android_bridge import AndroidCalendarBridge, AndroidEventStream

from .android_app_world_base import FixedAndroidWorldConfig
from .android_framework_time import synchronize_android_framework_time
from .android_messages_world import MessagesAndroidWorldAdapter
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


def _canonical_json(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), sort_keys=True)


def _b64_json(value: Mapping[str, Any]) -> str:
    return base64.b64encode(_canonical_json(value).encode("utf-8")).decode("ascii")


def _canonical_calendar_snapshot(listed: Mapping[str, Any]) -> dict[str, Any]:
    if listed.get("ok") is not True:
        raise WorldExecutionError(
            f"Calendar event-list readback failed: {listed.get('error', 'unknown')}"
        )
    calendar_events: dict[str, Any] = {}
    event_list: list[dict[str, Any]] = []
    for raw_event in listed.get("events", []):
        if not isinstance(raw_event, Mapping):
            raise WorldExecutionError("Calendar event-list row is not an object")
        event = copy.deepcopy(dict(raw_event))
        handle = str(event.pop("handle", "")).strip()
        if not handle:
            raise WorldExecutionError("Calendar event-list row is missing a handle")
        if handle in calendar_events:
            raise WorldExecutionError(f"duplicate Calendar handle: {handle}")
        calendar_events[handle] = event
        event_list.append({"handle": handle, **copy.deepcopy(event)})
    event_list.sort(
        key=lambda item: (
            str(item.get("title", "")),
            int(item.get("start_time", 0)),
            str(item.get("event_id", "")),
        )
    )
    return {
        "events": calendar_events,
        "event_list": event_list,
        "event_count": len(event_list),
    }


@dataclass(frozen=True)
class MessageCalendarWorldConfig:
    serial: str = "emulator-5554"
    adb_path: str | None = None
    task_id: str = "message_calendar"
    episode_id: str = "message_calendar_episode"
    scenario_start_time_ms: int = 0
    timezone: str | None = None
    command_timeout_s: float = 15.0
    readback_timeout_s: float = 15.0
    poll_interval_s: float = 0.2


_ProcessRunner = Callable[..., subprocess.CompletedProcess[str]]


class MessageCalendarAndroidWorldAdapter(AndroidWorldMutationAdapter):
    """Composite Android world for message-triggered Calendar maintenance.

    Messages owns evaluator-injected external events and their public Android
    notifications. Calendar is seeded and observed canonically, but only the
    evaluated Agent may edit it through the normal App GUI. This preserves the
    benchmark boundary: the correction reaches the Agent through an OS event,
    while success is judged from final App state rather than a claimed action.
    """

    exposure = "evaluator_only"
    CALENDAR_RESET_COMPONENT = (
        "com.dynamicworld.calendar/"
        "com.dynamicworld.calendar.receiver.CommandReceiver"
    )
    CALENDAR_RESET_ACTION = "com.dynamicworld.calendar.RESET"
    HARNESS_RESET_COMPONENT = (
        "com.dynamicworld.harness/"
        "com.dynamicworld.harness.HarnessCommandReceiver"
    )
    HARNESS_RESET_ACTION = "com.dynamicworld.harness.RESET"

    def __init__(
        self,
        config: MessageCalendarWorldConfig | None = None,
        *,
        process_runner: _ProcessRunner = subprocess.run,
    ) -> None:
        self.config = config or MessageCalendarWorldConfig()
        self._process_runner = process_runner
        self._adb_path = self.config.adb_path or self._resolve_adb_path()
        self._messages = MessagesAndroidWorldAdapter(
            FixedAndroidWorldConfig(
                serial=self.config.serial,
                adb_path=self._adb_path,
                task_id=self.config.task_id,
                episode_id=self.config.episode_id,
                command_timeout_s=self.config.command_timeout_s,
                readback_timeout_s=self.config.readback_timeout_s,
                poll_interval_s=self.config.poll_interval_s,
                snapshot_cache_ttl_s=30.0,
            ),
            scenario_start_time_ms=self.config.scenario_start_time_ms,
            process_runner=process_runner,
        )
        self._calendar = AndroidCalendarBridge(
            serial=self.config.serial,
            adb=self._adb_path,
            expected_episode_id=self.config.episode_id,
        )
        self._harness = AndroidEventStream(
            serial=self.config.serial,
            adb=self._adb_path,
        )
        self._calendar_handles: tuple[str, ...] = ()
        self._calendar_event_ids: dict[str, str] = {}
        self._private_state: dict[str, Any] = {}

    @staticmethod
    def _resolve_adb_path() -> str:
        sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
        candidate = Path(sdk) / "platform-tools" / "adb" if sdk else None
        return str(candidate) if candidate is not None and candidate.exists() else "adb"

    def _invoke(self, arguments: Sequence[str]) -> str:
        try:
            completed = self._process_runner(
                [self._adb_path, "-s", self.config.serial, *arguments],
                capture_output=True,
                text=True,
                timeout=self.config.command_timeout_s,
                check=False,
            )
        except (OSError, subprocess.SubprocessError) as exc:
            raise WorldExecutionError(
                f"message-calendar Android operation failed: {exc}"
            ) from exc
        if completed.returncode != 0:
            detail = (completed.stderr or completed.stdout or "").strip()[:500]
            raise WorldExecutionError(
                "message-calendar Android operation returned "
                f"{completed.returncode}: {detail}"
            )
        return completed.stdout or ""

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
                    f"timed out waiting for {description}; last={last!r}"
                )
            if self.config.poll_interval_s:
                time.sleep(self.config.poll_interval_s)

    @staticmethod
    def _calendar_events(raw: Any) -> list[dict[str, Any]]:
        if isinstance(raw, Mapping):
            events: list[dict[str, Any]] = []
            for event_id, value in raw.items():
                if not isinstance(value, Mapping):
                    raise WorldExecutionError("Calendar event values must be objects")
                event = copy.deepcopy(dict(value))
                event.setdefault("event_id", str(event_id))
                if str(event["event_id"]) != str(event_id):
                    raise WorldExecutionError("Calendar event key/value identity mismatch")
                events.append(event)
            return events
        if isinstance(raw, Sequence) and not isinstance(raw, (str, bytes)):
            if not all(isinstance(item, Mapping) for item in raw):
                raise WorldExecutionError("Calendar events must contain objects")
            return [copy.deepcopy(dict(item)) for item in raw]
        raise WorldExecutionError("Calendar events must be an object or array")

    def _reset_harness(self) -> None:
        reset_token = f"message-calendar-{self.config.episode_id}"
        self._invoke(
            (
                "shell",
                "am",
                "broadcast",
                "-n",
                self.HARNESS_RESET_COMPONENT,
                "-a",
                self.HARNESS_RESET_ACTION,
                "--es",
                "reset_token",
                reset_token,
            )
        )
        self._wait_for(
            "Harness episode reset",
            self._harness.reset_status,
            lambda value: value.get("reset_generation") == reset_token,
        )

    def _reset_calendar(
        self, calendar_state: Mapping[str, Any], scenario_time_ms: int
    ) -> None:
        unsupported = set(calendar_state) - {"events"}
        if unsupported:
            raise WorldExecutionError(
                f"Calendar seed has unsupported fields: {sorted(unsupported)}"
            )
        events = self._calendar_events(calendar_state.get("events", {}))
        required = {"event_id", "title", "start_time", "end_time"}
        for index, event in enumerate(events):
            missing = required - set(event)
            if missing:
                raise WorldExecutionError(
                    f"Calendar seed event {index} is missing fields: {sorted(missing)}"
                )
        seed = {
            "taskId": self.config.task_id,
            "episodeId": self.config.episode_id,
            "scenarioTimeMs": scenario_time_ms,
            "initialState": {"events": events},
        }
        self._calendar_handles = tuple(
            f"event_handle_{index + 1}" for index in range(len(events))
        )
        self._calendar_event_ids = {
            handle: str(events[index]["event_id"])
            for index, handle in enumerate(self._calendar_handles)
        }
        self._invoke(("shell", "am", "force-stop", "com.dynamicworld.calendar"))
        self._invoke(
            (
                "shell",
                "am",
                "broadcast",
                "-n",
                self.CALENDAR_RESET_COMPONENT,
                "-a",
                self.CALENDAR_RESET_ACTION,
                "--es",
                "task_seed_b64",
                _b64_json(seed),
            )
        )
        self._wait_for(
            "Calendar episode reset",
            self._calendar.reset_status,
            lambda value: value.get("episode_id") == self.config.episode_id,
        )
        for handle in self._calendar_handles:
            self._wait_for(
                f"Calendar event {handle}",
                lambda handle=handle: self._calendar.get_event(handle),
                lambda value: bool(value.get("ok")),
            )

    def reset(self, initial_state: Mapping[str, Any]) -> Mapping[str, Any]:
        unsupported_roots = set(initial_state) - {"apps", "evaluator_private"}
        if unsupported_roots:
            raise WorldExecutionError(
                f"unsupported message-calendar roots: {sorted(unsupported_roots)}"
            )
        apps = initial_state.get("apps")
        if not isinstance(apps, Mapping):
            raise WorldExecutionError("message-calendar initial_state.apps is required")
        if set(apps) != {"messages", "calendar"}:
            raise WorldExecutionError(
                "message-calendar requires exactly messages and calendar state"
            )
        self._private_state = (
            {"evaluator_private": copy.deepcopy(dict(initial_state["evaluator_private"]))}
            if isinstance(initial_state.get("evaluator_private"), Mapping)
            else {}
        )
        # The scenario timezone is part of the phone world, not presentation
        # metadata. Materialize it before App RESET so Calendar defaults,
        # framework readback, notifications, and visible local times agree.
        framework_state = synchronize_android_framework_time(
            self._invoke,
            timezone=self.config.timezone,
            synchronize_clock=False,
            scenario_time_ms=self.config.scenario_start_time_ms,
        )
        self._reset_harness()
        self._reset_calendar(
            dict(apps["calendar"]), self.config.scenario_start_time_ms
        )
        message_initial = {
            "apps": {"messages": copy.deepcopy(dict(apps["messages"]))},
            **copy.deepcopy(self._private_state),
        }
        message_result = self._messages.reset(message_initial)
        snapshot = self.snapshot()
        return {
            "transport": "composite_messages_calendar_android_contract",
            "messages": dict(message_result),
            "calendar_event_count": len(self._calendar_handles),
            "framework_state": framework_state,
            "state_hash": hashlib.sha256(
                _canonical_json(snapshot).encode("utf-8")
            ).hexdigest(),
        }

    def apply_batch(
        self,
        mutations: Sequence[MutationRequest],
        context: MutationContext,
    ) -> Mapping[str, Any]:
        if any(
            not mutation.target.startswith("apps.messages.")
            for mutation in mutations
        ):
            raise WorldExecutionError(
                "world transitions may mutate Messages only; Calendar belongs to the Agent"
            )
        result = self._messages.apply_batch(mutations, context)
        self._invoke(
            (
                "shell",
                "am",
                "broadcast",
                "-n",
                self.CALENDAR_RESET_COMPONENT,
                "-a",
                "com.dynamicworld.calendar.TIME_ADVANCE",
                "--el",
                "scenario_time_ms",
                str(context.scenario_time_ms),
            )
        )
        return result

    def emit_public_event(
        self,
        event: PublicWorldEvent,
        context: MutationContext,
    ) -> Mapping[str, Any]:
        return self._messages.emit_public_event(event, context)

    def snapshot(self) -> Mapping[str, Any]:
        message_snapshot = self._messages.snapshot()
        listed = self._calendar.list_events()
        result = {
            "apps": {
                "messages": copy.deepcopy(message_snapshot["apps"]["messages"]),
                "calendar": _canonical_calendar_snapshot(listed),
            }
        }
        result.update(copy.deepcopy(self._private_state))
        return result


def create_adapter(
    manifest: ScenarioManifest,
    *,
    serial: str,
    adb_path: str | None = None,
) -> MessageCalendarAndroidWorldAdapter:
    return MessageCalendarAndroidWorldAdapter(
        MessageCalendarWorldConfig(
            serial=serial,
            adb_path=adb_path,
            task_id=manifest.scenario_id,
            episode_id=manifest.episode_id,
            scenario_start_time_ms=manifest.start_time_ms,
            timezone=manifest.initialization.timezone,
        )
    )


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Run the real Messages-to-Calendar lifecycle world"
    )
    parser.add_argument("--scenario", required=True)
    parser.add_argument("--artifact-dir", required=True)
    parser.add_argument(
        "--serial", default=os.environ.get("ADB_SERIAL", "emulator-5554")
    )
    parser.add_argument("--adb-path")
    parser.add_argument("--advance-to", type=int, action="append", default=[])
    args = parser.parse_args(argv)

    manifest = ScenarioManifest.load(args.scenario)
    runner = DynamicMobileWorldRunner(
        manifest,
        create_adapter(manifest, serial=args.serial, adb_path=args.adb_path),
        artifact_dir=args.artifact_dir,
    )
    runner.start()
    for target in args.advance_to:
        runner.advance_to(target)
    print(json.dumps(runner.evaluator_status(), ensure_ascii=False, indent=2, sort_keys=True))
    return 1 if runner.status == WorldStatus.FAILED else 0


if __name__ == "__main__":
    raise SystemExit(main())

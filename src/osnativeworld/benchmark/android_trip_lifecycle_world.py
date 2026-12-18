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

from .android_ticket_world import (
    TicketAndroidWorldAdapter,
    TicketAndroidWorldConfig,
)
from .android_message_calendar_world import _canonical_calendar_snapshot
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


@dataclass(frozen=True)
class TripLifecycleWorldConfig:
    serial: str = "emulator-5554"
    adb_path: str | None = None
    task_id: str = "trip_lifecycle"
    episode_id: str = "trip_lifecycle_episode"
    scenario_start_time_ms: int = 0
    command_timeout_s: float = 15.0
    readback_timeout_s: float = 15.0
    poll_interval_s: float = 0.2


_ProcessRunner = Callable[..., subprocess.CompletedProcess[str]]


class TripLifecycleAndroidWorldAdapter(AndroidWorldMutationAdapter):
    """Composite real-device world for a Ticket -> Calendar lifecycle task.

    Ticket owns external carrier mutations and public notifications. Calendar
    is seeded and observed canonically, but only the evaluated Agent may change
    it through normal GUI or typed OS/App capabilities.
    """

    exposure = "evaluator_only"
    CALENDAR_PACKAGE = "com.dynamicworld.calendar"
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
        config: TripLifecycleWorldConfig | None = None,
        *,
        process_runner: _ProcessRunner = subprocess.run,
    ) -> None:
        self.config = config or TripLifecycleWorldConfig()
        self._process_runner = process_runner
        self._adb_path = self.config.adb_path or self._resolve_adb_path()
        self._ticket = TicketAndroidWorldAdapter(
            TicketAndroidWorldConfig(
                serial=self.config.serial,
                adb_path=self._adb_path,
                task_id=self.config.task_id,
                episode_id=self.config.episode_id,
                scenario_start_time_ms=self.config.scenario_start_time_ms,
                readback_timeout_s=self.config.readback_timeout_s,
                poll_interval_s=self.config.poll_interval_s,
                snapshot_cache_ttl_s=30.0,
            ),
            process_runner=process_runner,
        )
        self._calendar = AndroidCalendarBridge(
            serial=self.config.serial,
            adb=self._adb_path,
            expected_episode_id=self.config.episode_id,
        )
        self._harness = AndroidEventStream(serial=self.config.serial, adb=self._adb_path)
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
            raise WorldExecutionError(f"trip lifecycle Android operation failed: {exc}") from exc
        if completed.returncode != 0:
            detail = (completed.stderr or completed.stdout or "").strip()[:500]
            raise WorldExecutionError(
                f"trip lifecycle Android operation returned {completed.returncode}: {detail}"
            )
        return completed.stdout or ""

    def _wait_for(self, description: str, read: Callable[[], Any], predicate: Callable[[Any], bool]) -> Any:
        deadline = time.monotonic() + self.config.readback_timeout_s
        last: Any = None
        while True:
            last = read()
            if predicate(last):
                return last
            if time.monotonic() >= deadline:
                raise WorldExecutionError(f"timed out waiting for {description}; last={last!r}")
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
        reset_token = f"trip-lifecycle-{self.config.episode_id}"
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

    def _reset_calendar(self, calendar_state: Mapping[str, Any], scenario_time_ms: int) -> None:
        unsupported = set(calendar_state) - {"events"}
        if unsupported:
            raise WorldExecutionError(
                f"Calendar lifecycle seed has unsupported fields: {sorted(unsupported)}"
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
            raise WorldExecutionError(f"unsupported trip lifecycle roots: {sorted(unsupported_roots)}")
        apps = initial_state.get("apps")
        if not isinstance(apps, Mapping):
            raise WorldExecutionError("trip lifecycle initial_state.apps is required")
        if set(apps) != {"ticket", "calendar"}:
            raise WorldExecutionError("trip lifecycle requires exactly ticket and calendar state")
        self._private_state = (
            {"evaluator_private": copy.deepcopy(dict(initial_state["evaluator_private"]))}
            if isinstance(initial_state.get("evaluator_private"), Mapping)
            else {}
        )
        self._reset_harness()
        start_time_ms = self.config.scenario_start_time_ms
        self._reset_calendar(dict(apps["calendar"]), start_time_ms)
        ticket_initial = {
            "apps": {"ticket": copy.deepcopy(dict(apps["ticket"]))},
            **copy.deepcopy(self._private_state),
        }
        ticket_result = self._ticket.reset(ticket_initial)
        snapshot = self.snapshot()
        return {
            "transport": "composite_ticket_calendar_android_contract",
            "ticket": dict(ticket_result),
            "calendar_event_count": len(self._calendar_handles),
            "state_hash": hashlib.sha256(_canonical_json(snapshot).encode("utf-8")).hexdigest(),
        }

    def apply_batch(
        self,
        mutations: Sequence[MutationRequest],
        context: MutationContext,
    ) -> Mapping[str, Any]:
        if any(not mutation.target.startswith("apps.ticket.") for mutation in mutations):
            raise WorldExecutionError("world transitions may mutate Ticket only; Calendar belongs to the Agent")
        result = self._ticket.apply_batch(mutations, context)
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
        return self._ticket.emit_public_event(event, context)

    def snapshot(self) -> Mapping[str, Any]:
        ticket_snapshot = self._ticket.snapshot()
        listed = self._calendar.list_events()
        result = {
            "apps": {
                "ticket": copy.deepcopy(ticket_snapshot["apps"]["ticket"]),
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
) -> TripLifecycleAndroidWorldAdapter:
    return TripLifecycleAndroidWorldAdapter(
        TripLifecycleWorldConfig(
            serial=serial,
            adb_path=adb_path,
            task_id=manifest.scenario_id,
            episode_id=manifest.episode_id,
            scenario_start_time_ms=manifest.start_time_ms,
        )
    )


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Run the real Ticket-to-Calendar lifecycle world")
    parser.add_argument("--scenario", required=True)
    parser.add_argument("--artifact-dir", required=True)
    parser.add_argument("--serial", default=os.environ.get("ADB_SERIAL", "emulator-5554"))
    parser.add_argument("--adb-path")
    parser.add_argument("--advance-to", type=int, action="append", default=[])
    args = parser.parse_args(argv)

    manifest = ScenarioManifest.load(args.scenario)
    runner = DynamicMobileWorldRunner(
        manifest,
        create_adapter(
            manifest,
            serial=args.serial,
            adb_path=args.adb_path,
        ),
        artifact_dir=args.artifact_dir,
    )
    runner.start()
    for target in args.advance_to:
        runner.advance_to(target)
    print(json.dumps(runner.evaluator_status(), ensure_ascii=False, indent=2, sort_keys=True))
    return 1 if runner.status == WorldStatus.FAILED else 0


if __name__ == "__main__":
    raise SystemExit(main())

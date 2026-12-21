from __future__ import annotations

import argparse
import copy
import json
import os
import subprocess
from typing import Any, Mapping, Sequence

from .android_app_world_base import FixedAndroidWorldConfig
from .android_health_world import HealthAndroidWorldAdapter
from .android_system_context_world import AndroidSystemContextWorldAdapter
from .android_ticket_world import _state_hash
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


class HealthConnectivityAndroidWorldAdapter(AndroidWorldMutationAdapter):
    """Composite evaluator world for Health plus real Android connectivity."""

    exposure = "evaluator_only"

    def __init__(
        self,
        config: FixedAndroidWorldConfig | None = None,
        *,
        health_adapter: HealthAndroidWorldAdapter | None = None,
        system_adapter: AndroidSystemContextWorldAdapter | None = None,
    ) -> None:
        self.config = config or FixedAndroidWorldConfig()
        self._health = health_adapter or HealthAndroidWorldAdapter(
            self.config,
            process_runner=subprocess.run,
        )
        self._system = system_adapter or AndroidSystemContextWorldAdapter(self.config)
        self._private_state: dict[str, Any] = {}

    @staticmethod
    def _split_seed(
        initial_state: Mapping[str, Any],
    ) -> tuple[dict[str, Any], dict[str, Any], dict[str, Any]]:
        unsupported = set(initial_state) - {"apps", "android", "evaluator_private"}
        if unsupported:
            raise WorldExecutionError(
                "health-connectivity world has unsupported roots: "
                + ", ".join(sorted(str(item) for item in unsupported))
            )
        apps = initial_state.get("apps")
        android = initial_state.get("android")
        if not isinstance(apps, Mapping) or set(apps) != {"health"}:
            raise WorldExecutionError(
                "health-connectivity world requires exactly apps.health"
            )
        if not isinstance(android, Mapping):
            raise WorldExecutionError(
                "health-connectivity world requires initial_state.android"
            )
        private = (
            {"evaluator_private": copy.deepcopy(dict(initial_state["evaluator_private"]))}
            if isinstance(initial_state.get("evaluator_private"), Mapping)
            else {}
        )
        health_seed = {
            "apps": {"health": copy.deepcopy(dict(apps["health"]))},
            **copy.deepcopy(private),
        }
        system_seed = {
            "android": copy.deepcopy(dict(android)),
            **copy.deepcopy(private),
        }
        return health_seed, system_seed, private

    def reset(self, initial_state: Mapping[str, Any]) -> Mapping[str, Any]:
        health_seed, system_seed, private = self._split_seed(initial_state)
        self._private_state = private
        # Establish the real network condition before resetting Health, so the
        # first public App frame and every retry use the same framework state.
        system = self._system.reset(system_seed)
        health = self._health.reset(health_seed)
        return {
            "transport": "composite_health_android_connectivity_contract",
            "system": dict(system),
            "health": dict(health),
            "state_hash": _state_hash(self.snapshot()),
        }

    def apply_batch(
        self,
        mutations: Sequence[MutationRequest],
        context: MutationContext,
    ) -> Mapping[str, Any]:
        if not mutations:
            raise WorldExecutionError("health-connectivity transition has no mutations")
        owners = {
            "health" if mutation.target.startswith("apps.health.")
            else "system" if mutation.target.startswith("android.")
            else "unsupported"
            for mutation in mutations
        }
        if "unsupported" in owners:
            raise WorldExecutionError(
                "health-connectivity mutations must target apps.health or android"
            )
        if len(owners) != 1:
            raise WorldExecutionError(
                "one health-connectivity transition may mutate only one owner"
            )
        if owners == {"health"}:
            return self._health.apply_batch(mutations, context)
        return self._system.apply_batch(mutations, context)

    def emit_public_event(
        self,
        event: PublicWorldEvent,
        context: MutationContext,
    ) -> Mapping[str, Any]:
        if event.surface == "android.system_event":
            if event.source != "android.framework.connectivity":
                raise WorldExecutionError(
                    "health-connectivity system events require the connectivity source"
                )
            return self._system.emit_public_event(event, context)
        if event.surface == "android.notification":
            return self._health.emit_public_event(event, context)
        raise WorldExecutionError(
            f"unsupported health-connectivity public surface: {event.surface}"
        )

    def snapshot(self) -> Mapping[str, Any]:
        health = self._health.snapshot()
        system = self._system.snapshot()
        return {
            "apps": {"health": copy.deepcopy(health["apps"]["health"])},
            "android": copy.deepcopy(system["android"]),
            **copy.deepcopy(self._private_state),
        }


def create_adapter(
    manifest: ScenarioManifest,
    *,
    serial: str,
    adb_path: str | None = None,
) -> HealthConnectivityAndroidWorldAdapter:
    config = FixedAndroidWorldConfig(
        serial=serial,
        adb_path=adb_path,
        task_id=manifest.scenario_id,
        episode_id=manifest.episode_id,
        scenario_time_ms=manifest.start_time_ms,
    )
    return HealthConnectivityAndroidWorldAdapter(config)


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Run a real Health plus Android connectivity scenario"
    )
    parser.add_argument("--scenario", required=True)
    parser.add_argument("--artifact-dir", required=True)
    parser.add_argument("--serial", default=os.environ.get("ADB_SERIAL", "emulator-5554"))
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


__all__ = ["HealthConnectivityAndroidWorldAdapter", "create_adapter", "main"]

"""Canonical composition and task-overlay materialization for DynamicWorld."""

from __future__ import annotations

import copy
import hashlib
import json
from pathlib import Path
from typing import Any, Mapping

from .fixture_contracts import load_suite, merge_app_state, validate_product_fixture
from .user_world import (
    apply_user_world_projections,
    load_baseline_user_world,
    public_user_world_manifest,
    validate_named_place_projection_targets,
)


PROJECT_ROOT = Path(__file__).resolve().parents[3]
DEFAULT_BASELINE = PROJECT_ROOT / "config/dynamicworld_product_baseline_v1.json"
TIMESTAMP_KEYS = {
    "added_at", "arrive_ts", "completed_at", "created_at", "delivery_eta_ms",
    "depart_ts", "end_time", "event_time_ms", "expires_at", "last_updated_at",
    "next_transition_at", "start_time", "started_at", "timestamp", "updated_at",
}


class ProductBaselineError(ValueError):
    """A named product baseline or its overlay cannot be materialized."""


def _canonical_hash(value: Any) -> str:
    payload = json.dumps(
        value, ensure_ascii=False, sort_keys=True, separators=(",", ":")
    ).encode("utf-8")
    return hashlib.sha256(payload).hexdigest()


def _file_hash(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def shift_times(value: Any, delta: int, key: str = "") -> Any:
    if isinstance(value, dict):
        return {item_key: shift_times(item, delta, item_key) for item_key, item in value.items()}
    if isinstance(value, list):
        return [shift_times(item, delta, key) for item in value]
    if key in TIMESTAMP_KEYS and isinstance(value, int) and not isinstance(value, bool) and value > 0:
        return value + delta
    return copy.deepcopy(value)


def normalize_messages(state: Mapping[str, Any]) -> dict[str, Any]:
    normalized = copy.deepcopy(dict(state))
    for key in ("contacts", "messages", "conversation_profiles"):
        collection = normalized.get(key, [])
        if isinstance(collection, dict):
            normalized[key] = list(collection.values())
    return normalized


def load_product_baseline(path: Path = DEFAULT_BASELINE) -> dict[str, Any]:
    baseline = json.loads(path.read_text(encoding="utf-8"))
    if baseline.get("protocol") != "osdynamicworld.product_baseline.v1":
        raise ProductBaselineError(f"unsupported product baseline protocol: {path}")
    if not isinstance(baseline.get("baseline_id"), str) or not baseline["baseline_id"]:
        raise ProductBaselineError("product baseline must have a non-empty baseline_id")
    return baseline


def compose_app_state(
    spec: Mapping[str, Any],
    logical_time_ms: int,
    *,
    project_root: Path = PROJECT_ROOT,
    suite: Mapping[str, Any] | None = None,
) -> dict[str, Any]:
    """Compose source scenarios, batch fixtures, and overrides as one App graph."""

    suite = suite or load_suite()
    app_id = str(spec["app_id"])
    combined: dict[str, Any] = {}
    for source in spec.get("sources", []):
        scenario_path = project_root / "src/osnativeworld/benchmark/scenarios" / source["scenario"]
        scenario = json.loads(scenario_path.read_text(encoding="utf-8"))
        state = scenario["initial_state"]["apps"][source["app"]]
        include = source.get("include")
        if include:
            state = {key: state[key] for key in include}
        shifted = shift_times(state, logical_time_ms - int(scenario["start_time_ms"]))
        if spec["state_key"] == "messages":
            shifted = normalize_messages(shifted)
        combined = merge_app_state(app_id, combined, shifted, suite=suite)
    for fixture_ref in spec.get("fixtures", []):
        fixture_path = project_root / fixture_ref["path"]
        fixture = json.loads(fixture_path.read_text(encoding="utf-8"))
        if fixture.get("protocol") != "osdynamicworld.app_fixture.v1":
            raise ProductBaselineError(f"unsupported App fixture protocol: {fixture_path}")
        if fixture.get("app_id") != app_id:
            raise ProductBaselineError(f"App fixture identity mismatch: {fixture_path}")
        if fixture.get("schema_id") != spec.get("fixture_schema"):
            raise ProductBaselineError(f"App fixture schema mismatch: {fixture_path}")
        fixture_state = fixture.get("state")
        if not isinstance(fixture_state, Mapping):
            raise ProductBaselineError(f"App fixture state must be an object: {fixture_path}")
        combined = merge_app_state(app_id, combined, fixture_state, suite=suite)
    combined = merge_app_state(app_id, combined, spec.get("overrides", {}), suite=suite)
    receipt = validate_product_fixture(app_id, combined, suite=suite)
    if receipt["schema_id"] != spec.get("fixture_schema"):
        raise ProductBaselineError(f"fixture_schema does not match suite for {app_id}")
    return combined


def compose_product_graph(
    baseline: Mapping[str, Any],
    *,
    project_root: Path = PROJECT_ROOT,
    user_world: Mapping[str, Any] | None = None,
) -> tuple[dict[str, Any], dict[str, Any]]:
    suite = load_suite(project_root / "apps/contracts/fixtures/nine_app_fixture_schema_v1.json")
    logical_time_ms = int(baseline["logical_time_ms"])
    graph: dict[str, Any] = {"apps": {}}
    receipts: dict[str, Any] = {}
    if set(baseline["reset_order"]) != set(suite["apps"]):
        raise ProductBaselineError("product baseline and fixture suite must name the same nine Apps")
    for app_id in baseline["reset_order"]:
        spec = baseline["apps"][app_id]
        fixtures = spec.get("fixtures", [])
        if spec.get("sources") or len(fixtures) != 1:
            raise ProductBaselineError(
                f"{app_id} product baseline must use exactly one self-contained fixture"
            )
        fixture_path = project_root / fixtures[0]["path"]
        fixture = json.loads(fixture_path.read_text(encoding="utf-8"))
        required = suite["fixture_envelope"]["required_fields"]
        missing = [field for field in required if field not in fixture]
        if missing:
            raise ProductBaselineError(
                f"{app_id} product fixture omits envelope fields: {missing}"
            )
        if fixture["logical_time_ms"] != baseline["logical_time_ms"]:
            raise ProductBaselineError(f"{app_id} fixture clock differs from baseline")
        if fixture["timezone"] != baseline["timezone"]:
            raise ProductBaselineError(f"{app_id} fixture timezone differs from baseline")
        state = compose_app_state(spec, logical_time_ms, project_root=project_root, suite=suite)
        graph["apps"][spec["state_key"]] = state
        receipts[app_id] = validate_product_fixture(app_id, state, suite=suite)
    selected_user_world = user_world
    if selected_user_world is None:
        selected_user_world, _ = load_baseline_user_world(baseline, project_root)
    else:
        validate_named_place_projection_targets(selected_user_world, project_root)
    graph, _ = apply_user_world_projections(graph, selected_user_world)
    # Projection targets are existing App-owned fields, but the final graph—not
    # the pre-projection fixture—is the state that must satisfy every App schema.
    for app_id in baseline["reset_order"]:
        spec = baseline["apps"][app_id]
        receipts[app_id] = validate_product_fixture(
            app_id, graph["apps"][spec["state_key"]], suite=suite
        )
    return graph, receipts


def validate_product_baseline_inputs(project_root: Path = PROJECT_ROOT) -> dict[str, Any]:
    """Read and compose local RESET dependencies before touching a device.

    Checking that a scene JSON and its APKs exist is insufficient: every scene
    RESET also reads this common baseline, schemas, fixtures and user profile.
    Use the real composition path so missing transitive inputs fail here.
    """
    baseline_path = project_root / "config/dynamicworld_product_baseline_v1.json"
    baseline = load_product_baseline(baseline_path)
    graph, _ = compose_product_graph(baseline, project_root=project_root)
    _, user_path = load_baseline_user_world(baseline, project_root)
    paths = {baseline_path, user_path,
             project_root / "apps/contracts/fixtures/nine_app_fixture_schema_v1.json"}
    paths.update(project_root / fixture["path"] for app in baseline["apps"].values()
                 for fixture in app.get("fixtures", []))
    return {"verified": True, "model_calls": 0, "device_actions": 0,
            "baseline_id": baseline["baseline_id"], "app_count": len(graph["apps"]),
            "sources": [{"path": str(path), "sha256": _file_hash(path)}
                        for path in sorted(paths)]}


def materialize_named_initial_state(
    *,
    mode: str,
    base_world_id: str,
    declared_initial_state: Mapping[str, Any],
    target_apps: tuple[str, ...] | list[str],
    project_root: Path = PROJECT_ROOT,
) -> tuple[dict[str, Any], dict[str, Any]]:
    """Resolve a sparse task overlay against a registered product baseline."""

    declared = copy.deepcopy(dict(declared_initial_state))
    baseline_path = project_root / "config/dynamicworld_product_baseline_v1.json"
    if mode != "task_overlay" or not baseline_path.is_file():
        return declared, {"strategy": "declared_state", "materialized": False}
    baseline = load_product_baseline(baseline_path)
    if baseline["baseline_id"] != base_world_id:
        return declared, {
            "strategy": "declared_state",
            "materialized": False,
            "reason": "base_world_not_registered",
        }

    declared_apps = declared.get("apps")
    if not isinstance(declared_apps, Mapping):
        raise ProductBaselineError("task overlay requires initial_state.apps")
    baseline_graph, baseline_receipts = compose_product_graph(baseline, project_root=project_root)
    user_world, user_world_path = load_baseline_user_world(baseline, project_root)
    suite = load_suite(project_root / "apps/contracts/fixtures/nine_app_fixture_schema_v1.json")
    specs_by_state_key = {
        str(spec["state_key"]): (app_id, spec)
        for app_id, spec in baseline["apps"].items()
    }
    materialized_apps: dict[str, Any] = {}
    target_receipts: dict[str, Any] = {}
    for state_key in target_apps:
        if state_key not in declared_apps:
            raise ProductBaselineError(f"task overlay omits target App root: {state_key}")
        if state_key not in specs_by_state_key:
            raise ProductBaselineError(
                f"named baseline has no App schema for target root: {state_key}"
            )
        app_id, _ = specs_by_state_key[state_key]
        overlay = declared_apps[state_key]
        if not isinstance(overlay, Mapping):
            raise ProductBaselineError(f"task overlay App root must be an object: {state_key}")
        merged = merge_app_state(
            app_id, baseline_graph["apps"][state_key], overlay, suite=suite
        )
        target_receipts[app_id] = validate_product_fixture(app_id, merged, suite=suite)
        materialized_apps[state_key] = merged

    result = copy.deepcopy(declared)
    result["apps"] = materialized_apps
    provenance = {
        "strategy": "named_product_baseline_plus_task_overlay",
        "materialized": True,
        "base_world_id": baseline["baseline_id"],
        "baseline_path": str(baseline_path.relative_to(project_root)),
        "baseline_sha256": _file_hash(baseline_path),
        "declared_overlay_sha256": _canonical_hash(declared),
        "baseline_fixture_validation": baseline_receipts,
        "target_fixture_validation": target_receipts,
        "user_world": {
            "fixture_path": str(user_world_path.relative_to(project_root)),
            **public_user_world_manifest(user_world),
        },
    }
    return result, provenance

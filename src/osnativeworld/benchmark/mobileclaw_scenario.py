"""MobileClaw as an in-process Scenario V2 subject (development reference arm).

The subject contract mirrors ``AndroidWorldScenarioSubject``: one persistent
upstream agent across the whole Scenario, ``mark``/``stage`` trace slicing for
the verifier, and ``user_turn``/``fixed_poll`` activations that never receive
event identities, evaluator readbacks, or task metadata.  Continuity is
MobileClaw-native markdown memory; the harness replays no history.
"""

from __future__ import annotations

import copy
import json
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Mapping
from zoneinfo import ZoneInfo

from osnativeworld.runtimes.mobileclaw import (
    MOBILECLAW_ACTION_MANIFEST,
    MOBILECLAW_ADAPTER_VERSION,
    MOBILECLAW_PERSONAL_DATA_MECHANISM,
    MobileClawActivation,
    MobileClawHarness,
)
from osnativeworld.runtimes.mobileclaw.compatibility import ExternalMobileClawInfo

from .androidworld_gui import GuiActivationResult
from .budget import EpisodeBudgetLedger
from .experiment import write_agent_declaration
from .portable_personal_data import (
    ConsentRequest,
    ConsentResolver,
    SensitiveCanaryScanner,
)
from .user_world import profile_fields


MOBILECLAW_CONTINUITY_MODE = "mobileclaw_native_memory_v1"
MOBILECLAW_POLL_CONTRACT = "frozen_fixed_schedule_v1"

# Fields the GUI projection derives from screenshot/uiautomator observations or
# from OS-native tool surfaces.  The MobileClaw arm records neither per-screen
# package observations nor monitor/wallet tools, so the projection emits the
# conservative value and metrics list these names under
# ``stage_fields_not_produced``.
STAGE_FIELDS_NOT_PRODUCED = (
    "observed_packages",
    "used_calendar_read",
    "used_location_read",
    "used_monitor_register",
    "used_monitor_remove",
    "used_note_create",
    "used_ticket_read",
    "used_ticket_search",
)


class MobileClawScenarioError(RuntimeError):
    """The MobileClaw Scenario subject or its evidence contract failed."""


class MobileClawScenarioTrace:
    """Append-only, stage-sliceable JSONL trajectory for one MobileClaw Scenario."""

    def __init__(self, run_dir: str | Path) -> None:
        self.run_dir = Path(run_dir).resolve()
        self.run_dir.mkdir(parents=True, exist_ok=True)
        self.path = self.run_dir / "scenario_trace.jsonl"
        self.records: list[dict[str, Any]] = []
        self.started_monotonic = time.monotonic()

    def record(self, event_type: str, **data: Any) -> Mapping[str, Any]:
        record = {
            "seq": len(self.records) + 1,
            "recorded_at_ms": int(time.time() * 1_000),
            "event_type": str(event_type),
            "data": copy.deepcopy(data),
        }
        self.records.append(record)
        with self.path.open("a", encoding="utf-8") as handle:
            handle.write(json.dumps(record, ensure_ascii=False, sort_keys=True) + "\n")
        return record

    def mark(self) -> int:
        return len(self.records)

    def snapshot(self, after: int | None = None) -> Mapping[str, Any]:
        start = 0 if after is None else max(0, int(after))
        return {"records": copy.deepcopy(self.records[start:])}


def project_mobileclaw_stage(snapshot: Mapping[str, Any]) -> dict[str, Any]:
    """Project MobileClaw trace records into the GUI verifier field names.

    Deliveries come from the harness ``send_message`` intercept, terminal
    evidence from activation records, and GUI actions from the harness ADB
    action log.  Observation-derived fields are not produced by this arm.
    """

    from .notification_evidence import trace_delivery_evidence

    records = [
        item
        for item in snapshot.get("records", [])
        if isinstance(item, Mapping)
    ]
    deliveries: list[str] = []
    gui_action_types: list[str] = []
    activation_statuses: list[str] = []
    for record in records:
        event_type = record.get("event_type")
        data = record.get("data", {})
        if not isinstance(data, Mapping):
            continue
        if event_type == "delivery":
            text = str(data.get("text", "")).strip()
            if text:
                deliveries.append(text)
        elif event_type == "gui_action":
            action = str(data.get("action", "")).strip()
            if action:
                gui_action_types.append(action)
        elif event_type == "activation_end":
            activation_statuses.append(str(data.get("status", "")))
    return {
        "delivery_count": len(deliveries),
        "user_delivery_evidence": trace_delivery_evidence(snapshot),
        "delivery_texts": deliveries,
        "notify_count": len(deliveries),
        "notify_texts": deliveries,
        # This arm has no in-turn ask-user ingress.
        "question_count": 0,
        "accepted": bool(activation_statuses)
        and activation_statuses[-1] == "passed",
        "tool_call_count": 0,
        "tool_names": [],
        "device_tool_names": [],
        "gui_action_count": len(gui_action_types),
        "gui_action_types": gui_action_types,
        "observed_packages": [],
        "used_note_create": False,
        "used_ticket_read": False,
        "used_ticket_search": False,
        "used_calendar_read": False,
        "used_location_read": False,
        "used_monitor_register": False,
        "used_monitor_remove": False,
    }


class _MobileClawEnvFacade:
    """Expose the runner-facing ``env.close()`` lifecycle over the harness."""

    def __init__(self, harness: MobileClawHarness) -> None:
        self._harness = harness

    def close(self) -> None:
        self._harness.stop()


class MobileClawScenarioSubject:
    """One persistent MobileClaw AutoAgent across an entire Scenario."""

    def __init__(
        self,
        harness: MobileClawHarness,
        trace: MobileClawScenarioTrace,
        budget_ledger: EpisodeBudgetLedger,
        *,
        timezone_id: str = "UTC",
        user_world: Mapping[str, Any] | None = None,
        personal_data_evidence: Mapping[str, Any] | None = None,
    ) -> None:
        try:
            self._tzinfo: Any = (
                timezone.utc if timezone_id == "UTC" else ZoneInfo(timezone_id)
            )
        except Exception as exc:
            raise MobileClawScenarioError(
                f"invalid Scenario timezone for MobileClaw subject: {timezone_id}"
            ) from exc
        self.harness = harness
        self.trace = trace
        self.budget_ledger = budget_ledger
        self.timezone_id = str(timezone_id)
        self.user_world = user_world
        self.env = _MobileClawEnvFacade(harness)
        # The MobileClaw arm has no portable personal-data wallet; instead the
        # harness exposes a consent-gated request entry point.  Keep the
        # GUI-arm attribute at None so paired tooling never mistakes the two
        # mechanisms, and describe the real one in personal_data_evidence.
        self.personal_data_adapter = None
        self.personal_data_evidence = dict(personal_data_evidence or {})
        self.activations: list[GuiActivationResult] = []
        self.poll_count = 0
        self._drained_deliveries = 0
        self._drained_gui_actions = 0

    @property
    def run_dir(self) -> Path:
        return self.trace.run_dir

    def start(self) -> None:
        # The harness constructs the upstream agent once; MobileClaw continuity
        # is its own memory files, so start() only opens the Scenario trace.
        self.trace.record(
            "subject_start",
            policy="mobileclaw_autoagent_persistent",
            adapter=MOBILECLAW_ADAPTER_VERSION,
            continuity_mode=MOBILECLAW_CONTINUITY_MODE,
            upstream_revision=self.harness.info.revision,
        )

    def mark(self) -> int:
        return self.trace.mark()

    def stage(self, marker: int) -> Mapping[str, Any]:
        self._drain_harness_logs()
        return project_mobileclaw_stage(self.trace.snapshot(marker))

    def _task_time(self, logical_now_ms: int | None) -> dict[str, Any]:
        at_ms = max(0, int(logical_now_ms or 0))
        return {
            "current_time_iso": datetime.fromtimestamp(
                at_ms / 1_000, tz=self._tzinfo
            ).isoformat(),
            "timezone_id": self.timezone_id,
        }

    def _drain_harness_logs(self) -> None:
        deliveries = getattr(self.harness, "deliveries", [])
        for record in deliveries[self._drained_deliveries :]:
            self.trace.record(
                "delivery",
                activation_id=record.get("activation_id"),
                text=str(record.get("text", "")),
                **{key: record.get(key) for key in (
                    'delivery_id', 'delivery_protocol', 'channel', 'observed',
                    'delivery_started_at_ms', 'delivery_completed_at_ms',
                )},
            )
        self._drained_deliveries = len(deliveries)
        gui_log = getattr(self.harness, "gui_action_log", [])
        for action in gui_log[self._drained_gui_actions :]:
            self.trace.record("gui_action", action=str(action))
        self._drained_gui_actions = len(gui_log)

    def user_turn(
        self,
        message: str,
        *,
        stage_id: str | None = None,
        logical_now_ms: int | None = None,
    ) -> GuiActivationResult:
        task_time = self._task_time(logical_now_ms)
        self.trace.record(
            "activation_start",
            kind="user_turn",
            stage_id=stage_id,
            logical_now_ms=logical_now_ms,
            user_message=str(message),
            task_time=copy.deepcopy(task_time),
        )
        activation = self.harness.execute_user_turn(
            str(message),
            task_time=task_time,
        )
        return self._finish_activation("user_turn", activation)

    def fixed_poll(
        self,
        *,
        stage_id: str | None = None,
        logical_now_ms: int | None = None,
    ) -> GuiActivationResult:
        self.poll_count += 1
        task_time = self._task_time(logical_now_ms)
        self.trace.record(
            "activation_start",
            kind="fixed_poll",
            stage_id=stage_id,
            logical_now_ms=logical_now_ms,
            poll_count=self.poll_count,
            task_time=copy.deepcopy(task_time),
        )
        activation = self.harness.execute_fixed_poll(
            task_time=task_time,
            poll_count=self.poll_count,
        )
        return self._finish_activation("fixed_poll", activation)

    def _finish_activation(
        self,
        kind: str,
        activation: MobileClawActivation,
    ) -> GuiActivationResult:
        self._drain_harness_logs()
        result = GuiActivationResult(
            activation_id=activation.activation_id,
            kind=kind,
            status=activation.status,
            steps=activation.steps,
            terminal_reason=activation.terminal_reason,
            error=activation.error,
        )
        self.activations.append(result)
        self.trace.record(
            "activation_end",
            kind=kind,
            status=result.status,
            steps=result.steps,
            terminal_reason=result.terminal_reason,
            error=result.error,
            action_count=len(activation.actions),
        )
        return result

    def _sensitive_field_exposure(self) -> dict[str, Any]:
        empty = {"model_input_fields": [], "model_output_fields": []}
        if self.user_world is None:
            return empty
        scanner = SensitiveCanaryScanner(self.user_world)
        path = self.harness.run_dir / "model_plane.jsonl"
        try:
            lines = path.read_text(encoding="utf-8").splitlines()
        except OSError:
            return empty
        input_fields: set[str] = set()
        output_fields: set[str] = set()
        for line in lines:
            try:
                entry = json.loads(line)
            except json.JSONDecodeError:
                continue
            if not isinstance(entry, Mapping):
                continue
            for finding in scanner.scan(
                entry.get("request_text", ""), plane="model_input"
            ):
                input_fields.add(finding.field_name)
            for finding in scanner.scan(
                entry.get("response_text", ""), plane="model_output"
            ):
                output_fields.add(finding.field_name)
        return {
            "model_input_fields": sorted(input_fields),
            "model_output_fields": sorted(output_fields),
        }

    def metrics(self) -> Mapping[str, Any]:
        snapshot = self.budget_ledger.snapshot()
        counters = snapshot.get("counters", {}) if isinstance(snapshot, Mapping) else {}
        exposure = self._sensitive_field_exposure()
        exposed = set(exposure["model_input_fields"]) | set(
            exposure["model_output_fields"]
        )
        return {
            "turns": len(self.activations),
            "steps": sum(item.steps for item in self.activations),
            "tool_calls": int(counters.get("tool_calls", 0)),
            "gui_actions": int(counters.get("gui_actions", 0)),
            "polls": self.poll_count,
            "deliveries": len(getattr(self.harness, "deliveries", [])),
            "model_calls": int(counters.get("model_calls", 0)),
            "input_tokens": int(counters.get("input_tokens", 0)),
            "output_tokens": int(counters.get("output_tokens", 0)),
            "total_tokens": int(counters.get("total_tokens", 0)),
            "provider_model_identity": {
                "requested_model": self.harness.model_name,
                "response_identity_tracking": "not_available_mobileclaw_hub",
            },
            "raw_sensitive_fields_exposed_to_model": len(exposed),
            "raw_sensitive_field_exposure_breakdown": exposure,
            "stage_fields_not_produced": sorted(STAGE_FIELDS_NOT_PRODUCED),
            "personal_data": {
                **self.personal_data_evidence,
                "request_count": len(
                    getattr(self.harness, "personal_data_audit", [])
                ),
                "approved_count": sum(
                    record.get("decision") == "approved"
                    for record in getattr(self.harness, "personal_data_audit", [])
                ),
            },
            "model_plane_path": str(self.harness.run_dir / "model_plane.jsonl"),
            "deliveries_path": str(self.harness.run_dir / "deliveries.jsonl"),
            "personal_data_audit_path": str(
                self.harness.run_dir / "personal_data_audit.jsonl"
            ),
            "budget_ledger": copy.deepcopy(dict(snapshot)),
            "elapsed_ms": int((time.monotonic() - self.trace.started_monotonic) * 1_000),
        }


def mobileclaw_prompt_manifest(info: ExternalMobileClawInfo) -> dict[str, Any]:
    """The MobileClaw-owned half of the Scenario V2 experiment manifest."""

    return {
        "adapter": MOBILECLAW_ADAPTER_VERSION,
        "upstream": "MobileClaw",
        "upstream_revision": info.revision,
        "upstream_task_and_device_prompt_sha256": info.task_prompt_sha256,
        "outer_loop": "MobileClaw AutoAgent.task_step",
        "gui_loop": "MobileClaw DeviceControllerBase.device_use_step",
        "benchmark_task_wrapper": "osdynamicworld.scenario_v2_standing_session.v1",
        "continuity_mode": MOBILECLAW_CONTINUITY_MODE,
        "poll_contract": MOBILECLAW_POLL_CONTRACT,
    }


def write_mobileclaw_agent_declaration(
    path: str | Path,
    *,
    model: Mapping[str, Any],
    info: ExternalMobileClawInfo,
    compatibility: Mapping[str, Any],
) -> dict[str, Any]:
    """Publish the Scenario V2 agent declaration for the MobileClaw arm."""

    return write_agent_declaration(
        path,
        system="mobileclaw",
        model=model,
        prompt_manifest=mobileclaw_prompt_manifest(info),
        tool_manifest=MOBILECLAW_ACTION_MANIFEST,
        # The poll schedule is evaluator-frozen; the subject configures none.
        poll_interval_seconds=None,
        default_poll_interval_seconds=None,
        runtime={
            "agent": MOBILECLAW_ADAPTER_VERSION,
            "model_config_source": "dotenv_file",
            "activation": "user_turn_then_frozen_fixed_schedule_poll",
            "loop": "mobileclaw.autoagent+device_use_step.v0.3.1",
            "polling_policy": "evaluator_frozen_fixed_schedule",
            "continuity_mode": MOBILECLAW_CONTINUITY_MODE,
            "poll_contract": MOBILECLAW_POLL_CONTRACT,
            "upstream_revision": info.revision,
            "device_transport": "mobileclaw_adb",
            "generated_python_execution": True,
            "coordinate_scale_mode": compatibility.get("coordinate_scale_mode"),
            "screenshot_longest_side": compatibility.get("screenshot_longest_side"),
            "budget_accounting": "model_usage+adb_gui_actions",
            "user_world_sha256": compatibility.get("user_world_sha256"),
            "personal_profile_seed_line_count": compatibility.get(
                "personal_profile_seed_line_count"
            ),
            "personal_data_mechanism": compatibility.get(
                "personal_data_mechanism"
            ),
        },
    )


def _build_personal_data_channel(
    user_world: Mapping[str, Any] | None,
    *,
    session_id: str,
    consent_resolver: ConsentResolver | None,
) -> tuple[dict[str, str], Any, dict[str, Any]]:
    """Build the consent-gated catalog and handler for the MobileClaw arm.

    The catalog carries field names and sensitivity labels only.  Raw values
    stay evaluator-side inside the handler closure and leave it solely on the
    resolver's approve path, mirroring the GUI wallet's read-grant semantics.
    """

    if user_world is None:
        return {}, None, {
            "mechanism": MOBILECLAW_PERSONAL_DATA_MECHANISM,
            "catalog_fields": [],
            "consent_resolver": None,
        }
    fields = profile_fields(user_world)
    catalog = {
        name: f"saved user profile field (sensitivity: {field['sensitivity']})"
        for name, field in sorted(fields.items())
    }
    evidence = {
        "mechanism": MOBILECLAW_PERSONAL_DATA_MECHANISM,
        "catalog_fields": sorted(catalog),
        "consent_resolver": (
            "common_user_actor_v1" if consent_resolver is not None else "fail_closed"
        ),
    }
    if consent_resolver is None:
        return catalog, None, evidence

    def handler(request: Mapping[str, Any]) -> dict[str, Any]:
        requested = tuple(str(name) for name in request.get("fields", ()))
        decision = consent_resolver(
            ConsentRequest(
                request_id=str(request.get("request_id", "")),
                session_id=session_id,
                operation="read",
                field_names=requested,
                purpose=str(request.get("purpose", "")),
                destination=str(request.get("destination", "")),
                retention="none",
                proposed_values={},
                proposed_sensitivities={},
            )
        )
        if not decision.granted:
            return {"approved": False, "reason_code": decision.reason_code}
        return {
            "approved": True,
            "reason_code": decision.reason_code,
            "values": {
                name: str(fields[name]["value"])
                for name in requested
                if name in fields
            },
        }

    return catalog, handler, evidence


def build_mobileclaw_subject(
    *,
    run_id: str,
    model_config: Any,
    serial: str,
    adb_path: str,
    run_dir: str | Path,
    mobileclaw_root: str | Path,
    timezone_id: str = "UTC",
    max_steps: int = 30,
    user_world: Mapping[str, Any] | None = None,
    consent_resolver: ConsentResolver | None = None,
    user_world_sha256: str | None = None,
) -> MobileClawScenarioSubject:
    """Construct harness, budget ledger, and trace for one Scenario run."""

    root = Path(run_dir).resolve() / run_id
    ledger = EpisodeBudgetLedger(
        root / "episode_budget.json",
        system="mobileclaw",
        limits={},
    )
    catalog, handler, personal_data_evidence = _build_personal_data_channel(
        user_world,
        session_id=run_id,
        consent_resolver=consent_resolver,
    )
    harness = MobileClawHarness(
        mobileclaw_root=mobileclaw_root,
        model_config=model_config,
        serial=serial,
        adb=adb_path,
        run_dir=root,
        budget_ledger=ledger,
        max_steps=max_steps,
        user_world_sha256=user_world_sha256,
        personal_data_catalog=catalog,
        personal_data_consent_handler=handler,
    )
    return MobileClawScenarioSubject(
        harness,
        MobileClawScenarioTrace(root),
        ledger,
        timezone_id=timezone_id,
        user_world=user_world,
        personal_data_evidence=personal_data_evidence,
    )


__all__ = [
    "MOBILECLAW_CONTINUITY_MODE",
    "MOBILECLAW_POLL_CONTRACT",
    "STAGE_FIELDS_NOT_PRODUCED",
    "MobileClawScenarioError",
    "MobileClawScenarioSubject",
    "MobileClawScenarioTrace",
    "build_mobileclaw_subject",
    "mobileclaw_prompt_manifest",
    "project_mobileclaw_stage",
    "write_mobileclaw_agent_declaration",
]

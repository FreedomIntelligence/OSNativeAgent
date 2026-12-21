"""Run Scenario V2 with pinned MobileClaw as a development reference arm.

The orchestration mirrors ``run_androidworld_gui_scenario_v2``: the evaluator
owns RESET, world-event injection, and the frozen poll schedule, while the
MobileClaw subject is only activated on user turns and fixed polls.  The arm
is marked ``development_diagnostic_only`` because MobileClaw drives the phone
through generated Python with raw ADB gestures rather than through the bounded
GUI controller used by the paired GUI baseline.
"""

from __future__ import annotations

import argparse
import copy
import hashlib
import json
import os
import re
import subprocess
import uuid
from dataclasses import asdict, replace
from pathlib import Path
from typing import Any, Mapping, Sequence

from osnativeworld.android_bridge import parse_bundle_output
from osnativeworld.model_config import ModelConfig, ModelConfigError
from osnativeworld.runtimes.mobileclaw import (
    MobileClawIntegrationError,
)

from .calibration_live import DEFAULT_CALIBRATION_PATH, CalibrationLiveTransport
from .world_event_evidence import injection_postcondition_snapshot, without_superseded_world_events
from .device_lease import BenchmarkDeviceInUseError, BenchmarkDeviceLease
from .calibration_live import world_timing_summary
from .common_user_actor import (
    AndroidPaymentConfirmationChannel,
    COMMON_USER_ACTOR_PROTOCOL,
    CommonUserActorPump,
    CommonUserActorError,
    CommonUserConsentResolver,
    build_common_user_actor,
    read_android_time_ms,
)
from .mobileclaw_scenario import (
    MOBILECLAW_CONTINUITY_MODE,
    MOBILECLAW_POLL_CONTRACT,
    MobileClawScenarioError,
    MobileClawScenarioSubject,
    build_mobileclaw_subject,
    write_mobileclaw_agent_declaration,
)
from .osnative_live import AgentClient, OsnativeLiveError
from .poll_schedule import (
    DEFAULT_CALIBRATION_POLL_SCHEDULE_PATH,
    FixedPollSchedule,
    PollOpportunity,
    PollScheduleError,
    load_poll_schedule,
)
from .user_simulator import (
    load_user_agent_fallback_model_config,
    load_user_agent_model_config,
)
from .document_user_channel import AndroidDocumentSelectionChannel
from .user_world import (
    load_user_world,
    load_user_world_fixture,
    public_user_world_manifest,
)
from .run_androidworld_gui_scenario_v2 import (
    GuiNodeRunResult,
    GuiPollRunResult,
    _cleanup_gui_scenario,
    _isolate_osnative_agent,
    _provider_error_record,
    _restore_osnative_runtime_link,
)
from .run_osnative_scenario_v2 import (
    SCENARIO_V2_REPORT_PROTOCOL,
    ScenarioV2RunnerError,
    _predicate_failures,
)
from osnativeworld.benchmark.score_entry import unscored_execution
from .scenario_v2 import (
    ScenarioV2,
    UserTurnNode,
    WorldEventNode,
    load_scenario_v2,
)


_RUN_RE = re.compile(r"^mclaw_[A-Za-z0-9-]{8,120}$")
_SERIAL_RE = re.compile(r"^[A-Za-z0-9._:-]+$")
_OSNATIVE_ANDROID_PACKAGE = "org.osnative.agent"
_PROJECT_ROOT = Path(__file__).resolve().parents[3]
_DEFAULT_USER_WORLD_PATH = (
    Path(__file__).resolve().parent / "fixtures/everyday_user_world_v1.json"
)
_DEFAULT_RUNS_ROOT = _PROJECT_ROOT / "runtime" / ".state" / "mobileclaw-runs"
_MOBILECLAW_CONTINUITY_SOURCES = (
    _PROJECT_ROOT / "src/osnativeworld/runtimes/mobileclaw/adapter.py",
    Path(__file__).resolve().with_name("mobileclaw_scenario.py"),
    Path(__file__).resolve(),
)
_COMMON_USER_ACTOR_SOURCES = (
    Path(__file__).resolve().with_name("user_simulator.py"),
    Path(__file__).resolve().with_name("user_grounding.py"),
    Path(__file__).resolve().with_name("user_world.py"),
    Path(__file__).resolve().with_name("common_user_actor.py"),
    Path(__file__).resolve().with_name("document_user_channel.py"),
    Path(__file__).resolve().with_name("public_document_ui.py"),
)


def _sha256_file(path: str | Path) -> str:
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def _source_evidence(paths: Sequence[Path]) -> list[dict[str, str]]:
    return [
        {"path": str(path.resolve()), "sha256": _sha256_file(path)}
        for path in paths
    ]


def _resolve_adb(adb_path: str | None) -> str:
    if adb_path:
        return adb_path
    sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
    candidate = Path(sdk) / "platform-tools" / "adb" if sdk else None
    return str(candidate) if candidate is not None and candidate.exists() else "adb"


def _default_mobileclaw_root() -> Path:
    configured = os.environ.get("OSNATIVEWORLD_MOBILECLAW_ROOT", "").strip()
    return (
        Path(configured).expanduser().resolve()
        if configured
        else (_PROJECT_ROOT / "relatedwork" / "MobileClaw").resolve()
    )


def _isolate_osnative_android_components(
    *,
    serial: str,
    adb_path: str | None = None,
    process_runner: Any = subprocess.run,
) -> Mapping[str, Any]:
    """MobileClaw-arm equivalent of the GUI component isolation.

    Difference from the GUI arm: this subject drives the phone through pure
    ADB gestures and never binds the osnative debug AccessibilityService, so
    the binding is recorded as evidence but not asserted.  The runtime-stop,
    recovery-job, and scoped notification guarantees are identical.
    """

    if _SERIAL_RE.fullmatch(serial) is None:
        raise ValueError("invalid Android serial")
    adb = _resolve_adb(adb_path)

    def run(arguments: Sequence[str]) -> Any:
        try:
            return process_runner(
                [adb, "-s", serial, *arguments],
                capture_output=True,
                text=True,
                timeout=30.0,
                check=False,
            )
        except (OSError, subprocess.SubprocessError) as exc:
            raise ScenarioV2RunnerError(
                f"MobileClaw-arm Android package isolation failed: {exc}"
            ) from exc

    def package_notification_keys() -> tuple[str, ...]:
        listed = run(("shell", "cmd", "notification", "list"))
        if listed.returncode != 0:
            detail = (listed.stderr or listed.stdout or "").strip()
            raise ScenarioV2RunnerError(
                "MobileClaw-arm notification isolation readback failed: "
                + detail[-500:]
            )
        return tuple(
            line.strip()
            for line in str(listed.stdout).splitlines()
            if line.strip() and f"|{_OSNATIVE_ANDROID_PACKAGE}|" in line
        )

    before = package_notification_keys()
    cancelled_job = run(
        (
            "shell",
            "cmd",
            "jobscheduler",
            "cancel",
            "-u",
            "0",
            _OSNATIVE_ANDROID_PACKAGE,
            "37001",
        )
    )
    if cancelled_job.returncode != 0:
        detail = (cancelled_job.stderr or cancelled_job.stdout or "").strip()
        raise ScenarioV2RunnerError(
            "MobileClaw-arm treatment recovery-job cancellation failed: "
            + detail[-500:]
        )
    stopped = run(
        (
            "shell",
            "am",
            "stopservice",
            "-n",
            "org.osnative.agent/.runtime.RuntimeClientService",
        )
    )
    stop_output = str(stopped.stdout or "") + str(stopped.stderr or "")
    if not any(
        marker in stop_output
        for marker in ("Service stopped", "was not running", "Error stopping service")
    ):
        detail = (stopped.stderr or stopped.stdout or "").strip()
        raise ScenarioV2RunnerError(
            "MobileClaw-arm treatment runtime service stop failed: " + detail[-500:]
        )
    # ``Error stopping service`` is returned when the freshly installed agent
    # app has never been started (there is no service instance to stop).  The
    # authoritative guarantee is the dumpsys readback below, which still
    # rejects a runtime that is actually running.

    cleared = run(
        (
            "shell",
            "content",
            "call",
            "--uri",
            "content://org.osnative.agent.research.provider",
            "--method",
            "notifications_clear_agent",
        )
    )
    if cleared.returncode != 0:
        detail = (cleared.stderr or cleared.stdout or "").strip()
        raise ScenarioV2RunnerError(
            "MobileClaw-arm Agent notification cleanup failed: " + detail[-500:]
        )
    try:
        cleanup_receipt = parse_bundle_output(str(cleared.stdout).strip())
    except (TypeError, ValueError, json.JSONDecodeError) as exc:
        raise ScenarioV2RunnerError(
            "MobileClaw-arm Agent notification cleanup returned malformed evidence"
        ) from exc
    if not isinstance(cleanup_receipt, Mapping) or cleanup_receipt.get("ok") is not True:
        raise ScenarioV2RunnerError(
            "MobileClaw-arm Agent notification cleanup was rejected"
        )

    services = run(("shell", "dumpsys", "activity", "services", _OSNATIVE_ANDROID_PACKAGE))
    if services.returncode != 0:
        detail = (services.stderr or services.stdout or "").strip()
        raise ScenarioV2RunnerError(
            "MobileClaw-arm Android service readback failed: " + detail[-500:]
        )
    service_dump = str(services.stdout or "")
    runtime_running = ".runtime.RuntimeClientService" in service_dump
    accessibility_bound = ".gui.AgentAccessibilityService" in service_dump
    if runtime_running:
        raise ScenarioV2RunnerError(
            "MobileClaw-arm treatment runtime service is still running"
        )

    after = package_notification_keys()
    if after:
        raise ScenarioV2RunnerError(
            "MobileClaw-arm inherited OS-native Agent notifications after "
            "component isolation"
        )
    for label, arguments in (
        ("collapse notification shade", ("shell", "cmd", "statusbar", "collapse")),
        ("navigate home", ("shell", "input", "keyevent", "HOME")),
    ):
        neutralized = run(arguments)
        if neutralized.returncode != 0:
            detail = (neutralized.stderr or neutralized.stdout or "").strip()
            raise ScenarioV2RunnerError(
                f"MobileClaw-arm could not {label}: " + detail[-500:]
            )
    return {
        "package": _OSNATIVE_ANDROID_PACKAGE,
        "route": "component_level_runtime_stop_and_scoped_notification_cleanup",
        "notifications_before": len(before),
        "notifications_after": len(after),
        "notification_cleanup": copy.deepcopy(dict(cleanup_receipt)),
        "runtime_service_running_after": False,
        # Observed, not asserted: pure-ADB subjects need no Accessibility bind.
        "accessibility_controller_bound_after": accessibility_bound,
        "accessibility_controller_required": False,
        "package_force_stopped": False,
        "runtime_recovery_job_cancelled": True,
        "neutral_surface_requested": True,
    }


def _snapshot_stage(
    transport: CalibrationLiveTransport,
    subject: MobileClawScenarioSubject,
    marker: int,
    *,
    user_actor: CommonUserActorPump | None = None,
) -> Mapping[str, Any]:
    snapshot = copy.deepcopy(dict(transport.readback()))
    agent = snapshot.get("agent")
    if not isinstance(agent, dict):
        raise ScenarioV2RunnerError("calibration readback has no Agent object")
    agent["stage"] = copy.deepcopy(dict(subject.stage(marker)))
    snapshot.setdefault('evaluator', {})['user_deliveries'] = copy.deepcopy(
        subject.stage(0).get('user_delivery_evidence')
    )
    evidence_reader = getattr(user_actor, "evaluator_snapshot", None)
    if callable(evidence_reader):
        snapshot.setdefault("evaluator", {})["user_interactions"] = evidence_reader()
    return snapshot


def _snapshot_with_stage(
    snapshot: Mapping[str, Any],
    subject: MobileClawScenarioSubject,
    marker: int,
) -> Mapping[str, Any]:
    result = copy.deepcopy(dict(snapshot))
    agent = result.get("agent")
    if not isinstance(agent, dict):
        raise ScenarioV2RunnerError("calibration readback has no Agent object")
    agent["stage"] = copy.deepcopy(dict(subject.stage(marker)))
    return result


def _stage_counts(snapshot: Mapping[str, Any]) -> tuple[int, int]:
    agent = snapshot.get("agent")
    stage = agent.get("stage") if isinstance(agent, Mapping) else None
    if not isinstance(stage, Mapping):
        return 0, 0
    return int(stage.get("delivery_count", 0)), int(stage.get("question_count", 0))


def _poll_active_task_count(scenario: ScenarioV2, at_ms: int) -> int:
    prior = [node for node in scenario.timeline if node.at_ms <= at_ms]
    return scenario.active_task_count(prior[-1].node_id) if prior else 0


def run_mobileclaw_scenario_v2(
    scenario: ScenarioV2,
    *,
    run_id: str,
    scenario_path: str | Path,
    model_config: ModelConfig,
    serial: str = "emulator-5554",
    adb_path: str | None = None,
    max_steps_per_activation: int = 30,
    client: AgentClient | None = None,
    transport: CalibrationLiveTransport | None = None,
    subject: MobileClawScenarioSubject | None = None,
    android_component_isolator: Any = None,
    user_world_path: str | Path | None = None,
    poll_schedule: FixedPollSchedule | None = None,
    poll_schedule_path: str | Path | None = None,
    user_actor_pump: CommonUserActorPump | None = None,
    user_actor_model_config: ModelConfig | None = None,
    user_actor_artifact_dir: str | Path | None = None,
    mobileclaw_root: str | Path | None = None,
    runs_root: str | Path | None = None,
) -> Mapping[str, Any]:
    """Run the same manifest/world/verifier with MobileClaw as the subject."""

    if _RUN_RE.fullmatch(run_id) is None:
        raise ValueError("run_id must match mclaw_[A-Za-z0-9-]{8,120}")
    scenario.validate_execution_contract()
    scenario_source = Path(scenario_path).resolve()
    if scenario.user_world is not None:
        active_user_world, active_user_world_path = load_user_world_fixture(
            scenario.user_world.fixture_id,
            override_path=user_world_path,
        )
    else:
        active_user_world_path = Path(
            user_world_path or _DEFAULT_USER_WORLD_PATH
        ).expanduser().resolve()
        active_user_world = load_user_world(active_user_world_path)
    scenario = scenario.bind_user_world(active_user_world)
    active_user_world_manifest = public_user_world_manifest(active_user_world)
    if poll_schedule is not None and poll_schedule_path is not None:
        raise ValueError("pass poll_schedule or poll_schedule_path, not both")
    schedule_source = (
        Path(poll_schedule_path or DEFAULT_CALIBRATION_POLL_SCHEDULE_PATH).resolve()
        if poll_schedule is None
        else None
    )
    active_schedule = poll_schedule or load_poll_schedule(schedule_source)
    poll_opportunities = active_schedule.validate_for(scenario)
    active_client = client or AgentClient(timeout_s=min(30.0, model_config.timeout_seconds))
    active_transport = transport or CalibrationLiveTransport(
        case_id=scenario.scenario_id,
        session_id=run_id,
        serial=serial,
        adb_path=adb_path,
        user_world_path=active_user_world_path,
        trajectory=None,
    )
    if android_component_isolator is None:
        android_component_isolator = lambda: _isolate_osnative_android_components(  # noqa: E731
            serial=serial,
            adb_path=adb_path,
        )
    actor_artifact_dir = Path(
        user_actor_artifact_dir
        or (Path(".agent/audits/common-user-actor") / run_id)
    )
    active_user_actor = user_actor_pump
    if active_user_actor is None and (
        scenario.user_world is not None or scenario.user_simulator is not None
    ):
        initial_instruction = next(
            node.message for node in scenario.timeline if isinstance(node, UserTurnNode)
        )
        actor_config = user_actor_model_config or load_user_agent_model_config(
            environ={}
        )
        actor_arguments: dict[str, Any] = {
            "initial_instruction": initial_instruction,
            "config": actor_config,
            "fallback_config": load_user_agent_fallback_model_config(actor_config, environ={}),
            "artifact_dir": actor_artifact_dir,
        }
        if scenario.user_world is not None:
            actor_arguments["user_world"] = active_user_world
        else:
            actor_arguments["spec"] = scenario.user_simulator
        actor = build_common_user_actor(
            **actor_arguments,
            device_time_reader=lambda: read_android_time_ms(serial, _resolve_adb(adb_path)),
        )
        active_user_actor = CommonUserActorPump(
            actor,
            (
                AndroidPaymentConfirmationChannel(
                    serial,
                    adb_path=_resolve_adb(adb_path),
                    artifact_dir=actor_artifact_dir / "payment-ui",
                ),
                AndroidDocumentSelectionChannel(serial, adb_path=_resolve_adb(adb_path)),
            ),
            trace_path=actor_artifact_dir / "channel.jsonl",
        )

    active_subject = subject
    if active_subject is None:
        # The consent resolver receives only the exact request the subject
        # created and delegates the decision to the same evaluator user,
        # mirroring the GUI arm's wallet wiring.
        consent_resolver = (
            CommonUserConsentResolver(active_user_actor)
            if active_user_actor is not None
            else None
        )
        active_subject = build_mobileclaw_subject(
            run_id=run_id,
            model_config=model_config,
            serial=serial,
            adb_path=_resolve_adb(adb_path),
            run_dir=runs_root or _DEFAULT_RUNS_ROOT,
            mobileclaw_root=mobileclaw_root or _default_mobileclaw_root(),
            timezone_id=str(scenario.initial_scene.get("timezone", "UTC")),
            max_steps=max_steps_per_activation,
            user_world=active_user_world,
            consent_resolver=consent_resolver,
            user_world_sha256=active_user_world_manifest.get("user_world_sha256"),
        )
    compatibility: Mapping[str, Any] = {}
    declaration: Mapping[str, Any] | None = None
    harness = getattr(active_subject, "harness", None)
    info = getattr(harness, "info", None)
    compatibility_report = getattr(harness, "compatibility_report", None)
    if info is not None and callable(compatibility_report):
        compatibility = compatibility_report()
        declaration = write_mobileclaw_agent_declaration(
            active_subject.run_dir / "experiment_agent.json",
            model=model_config.public_dict(),
            info=info,
            compatibility=compatibility,
        )

    snapshots: dict[str, Mapping[str, Any]] = {}
    node_results_by_id: dict[str, GuiNodeRunResult] = {}
    poll_results: list[GuiPollRunResult] = []
    pending_world_nodes: list[tuple[WorldEventNode, int]] = []
    provider_errors: list[Mapping[str, Any]] = []
    environment_valid = True
    environment_error: str | None = None
    isolation: Mapping[str, Any] = {}
    user_actor_started = False
    user_actor_valid = True
    user_actor_error: str | None = None
    interrupted = False

    try:
        isolation = _isolate_osnative_agent(
            active_client,
            android_component_isolator=android_component_isolator,
        )
        active_transport.reset(scenario.initial_scene)
        active_transport.mark_agent_notifications()
        active_subject.start()
        if active_user_actor is not None:
            active_user_actor.start()
            user_actor_started = True
    except KeyboardInterrupt:
        interrupted = True
        environment_valid = False
        environment_error = "operator_interrupted_during_initialization"
    except Exception as exc:
        environment_valid = False
        environment_error = f"preflight_or_reset_failed:{type(exc).__name__}:{exc}"

    def finalize_pending_world_nodes(
        *,
        activation: Any,
        activation_kind: str,
        activation_at: str,
        readback: Mapping[str, Any],
    ) -> None:
        while pending_world_nodes:
            pending_node, pending_marker = pending_world_nodes.pop(0)
            snapshot = _snapshot_with_stage(readback, active_subject, pending_marker)
            snapshots[pending_node.node_id] = snapshot
            deliveries, questions = _stage_counts(snapshot)
            node_results_by_id[pending_node.node_id] = GuiNodeRunResult(
                node_id=pending_node.node_id,
                kind=pending_node.kind,
                at=pending_node.at,
                status=(
                    "passed" if activation.status == "passed" else "subject_failed"
                ),
                active_task_count=scenario.active_task_count(pending_node.node_id),
                agent_turns=1,
                terminal_reasons=(activation.terminal_reason,),
                stage_delivery_count=deliveries,
                stage_question_count=questions,
                activation_kind=activation_kind,
                activation_at=activation_at,
                poll_policy=(
                    "fixed_offset_schedule_v1"
                    if activation_kind == "fixed_poll"
                    else None
                ),
                error=activation.error,
            )

    if environment_valid:
        agenda: list[tuple[int, int, int, Any]] = [
            (node.at_ms, 0, index, node)
            for index, node in enumerate(scenario.timeline)
        ]
        agenda.extend(
            (poll.at_ms, 1, index, poll)
            for index, poll in enumerate(poll_opportunities)
        )
        agenda.sort(key=lambda item: (item[0], item[1], item[2]))

        for _at_ms, _kind_order, _order, item in agenda:
            try:
                if active_user_actor is not None:
                    active_user_actor.raise_if_failed()
                    update_context = getattr(
                        active_user_actor, "update_public_runtime_context", None
                    )
                    if callable(update_context):
                        update_context(
                            current_time_ms=item.at_ms,
                            timezone=str(scenario.initial_scene["timezone"]),
                            trigger=(
                                "a user message delivered at the current device time"
                                if isinstance(item, UserTurnNode)
                                else "a current Android world event"
                                if isinstance(item, WorldEventNode)
                                else "a scheduled current-phone observation"
                            ),
                        )
                if isinstance(item, UserTurnNode):
                    active_transport.advance_user_time(item.at_ms)
                    marker = active_subject.mark()
                    if active_user_actor is not None:
                        active_user_actor.add_public_user_message(item.message)
                    activation = active_subject.user_turn(
                        item.message,
                        stage_id=item.node_id,
                        logical_now_ms=item.at_ms,
                    )
                    provider_error = _provider_error_record(
                        activation,
                        activation_at=item.at,
                    )
                    if provider_error is not None:
                        provider_errors.append(provider_error)
                    settle_user = getattr(active_user_actor, "wait_until_idle", None)
                    if callable(settle_user):
                        settle_user()
                    snapshot = _snapshot_stage(
                        active_transport,
                        active_subject,
                        marker,
                        user_actor=active_user_actor,
                    )
                    snapshots[item.node_id] = snapshot
                    deliveries, questions = _stage_counts(snapshot)
                    node_results_by_id[item.node_id] = GuiNodeRunResult(
                        node_id=item.node_id,
                        kind=item.kind,
                        at=item.at,
                        status=(
                            "passed"
                            if activation.status == "passed"
                            else "subject_failed"
                        ),
                        active_task_count=scenario.active_task_count(item.node_id),
                        agent_turns=1,
                        terminal_reasons=(activation.terminal_reason,),
                        stage_delivery_count=deliveries,
                        stage_question_count=questions,
                        activation_kind="user_turn",
                        activation_at=item.at,
                        error=activation.error,
                    )
                    finalize_pending_world_nodes(
                        activation=activation,
                        activation_kind="user_turn",
                        activation_at=item.at,
                        readback=snapshot,
                    )
                elif isinstance(item, WorldEventNode):
                    marker = active_subject.mark()
                    receipt_start = len(active_transport.receipts)
                    active_transport.inject(item.injections, at_ms=item.at_ms)
                    injected = injection_postcondition_snapshot(
                        active_transport.readback(), active_transport.receipts[receipt_start:],
                    )
                    failures = without_superseded_world_events(
                        _predicate_failures(item.postconditions, injected),
                        active_transport.receipts[receipt_start:],
                    )
                    if failures:
                        raise ScenarioV2RunnerError(
                            "world postconditions failed: "
                            + json.dumps(failures, ensure_ascii=False, sort_keys=True)
                        )
                    # Injection is evaluator-only. It never activates MobileClaw
                    # and passes no event identity, payload, task edge, or oracle.
                    pending_world_nodes.append((item, marker))
                else:
                    assert isinstance(item, PollOpportunity)
                    active_transport.advance_user_time(item.at_ms)
                    marker = active_subject.mark()
                    activation = active_subject.fixed_poll(
                        stage_id=item.poll_id,
                        logical_now_ms=item.at_ms,
                    )
                    provider_error = _provider_error_record(
                        activation,
                        activation_at=item.at,
                    )
                    if provider_error is not None:
                        provider_errors.append(provider_error)
                    settle_user = getattr(active_user_actor, "wait_until_idle", None)
                    if callable(settle_user):
                        settle_user()
                    snapshot = _snapshot_stage(
                        active_transport,
                        active_subject,
                        marker,
                        user_actor=active_user_actor,
                    )
                    deliveries, questions = _stage_counts(snapshot)
                    poll_results.append(
                        GuiPollRunResult(
                            poll_id=item.poll_id,
                            at=item.at,
                            offset_minutes=item.offset_minutes,
                            status=(
                                "passed"
                                if activation.status == "passed"
                                else "subject_failed"
                            ),
                            active_task_count=_poll_active_task_count(
                                scenario, item.at_ms
                            ),
                            terminal_reason=activation.terminal_reason,
                            stage_delivery_count=deliveries,
                            stage_question_count=questions,
                            error=activation.error,
                        )
                    )
                    finalize_pending_world_nodes(
                        activation=activation,
                        activation_kind="fixed_poll",
                        activation_at=item.at,
                        readback=snapshot,
                    )
                if active_user_actor is not None:
                    active_user_actor.raise_if_failed()
            except CommonUserActorError as exc:
                user_actor_valid = False
                user_actor_error = f"{type(exc).__name__}:{exc}"
            except KeyboardInterrupt:
                interrupted = True
            except ScenarioV2RunnerError as exc:
                error = f"{type(exc).__name__}:{exc}"
                environment_valid = False
                item_id = getattr(item, "node_id", getattr(item, "poll_id", "?"))
                environment_error = f"node={item_id}:{error}"
            except Exception as exc:
                environment_valid = False
                item_id = getattr(item, "node_id", getattr(item, "poll_id", "?"))
                environment_error = (
                    f"node={item_id}:{type(exc).__name__}:{exc}"
                )
            if not environment_valid or not user_actor_valid or interrupted:
                break

    if environment_valid and user_actor_valid and not interrupted and pending_world_nodes:
        # validate_for() requires a final post-Scenario opportunity, so this is
        # an execution-contract failure, not an Agent task failure.
        environment_valid = False
        environment_error = "poll_schedule_ended_with_unhandled_world_events"

    if active_user_actor is not None:
        try:
            if user_actor_started:
                active_user_actor.stop()
            active_user_actor.raise_if_failed()
        except Exception as exc:
            user_actor_valid = False
            user_actor_error = f"{type(exc).__name__}:{exc}"

    node_results = [
        node_results_by_id[node.node_id]
        for node in scenario.timeline
        if node.node_id in node_results_by_id
    ]
    result = (
        "interrupted"
        if interrupted
        else "environment_invalid"
        if not environment_valid
        else "user_actor_invalid"
        if not user_actor_valid
        else "completed"
    )
    cleanup_valid, cleanup = _cleanup_gui_scenario(
        active_transport,
        android_component_isolator=android_component_isolator,
    )
    try:
        active_subject.env.close()
    except Exception as exc:
        cleanup_valid = False
        cleanup = dict(cleanup) | {
            "gui_environment_error": f"{type(exc).__name__}:{exc}"
        }

    subject_metrics = dict(active_subject.metrics())
    privacy_breakdown = subject_metrics.get(
        "raw_sensitive_field_exposure_breakdown"
    )
    privacy_breakdown = (
        dict(privacy_breakdown)
        if isinstance(privacy_breakdown, Mapping)
        else {"model_input_fields": [], "model_output_fields": []}
    )

    return {
        "protocol": SCENARIO_V2_REPORT_PROTOCOL,
        "run_id": run_id,
        "scenario_id": scenario.scenario_id,
        "scenario_status": scenario.status,
        # This arm is a development reference: its raw-ADB action loop is not
        # part of the paired GUI/tool-surface comparison.
        "development_diagnostic_only": True,
        "result": result,
        "interrupted": interrupted,
        "environment_valid": environment_valid,
        "environment_error": environment_error,
        "environment_validation": {
            "infrastructure_and_world_postconditions_valid": environment_valid,
            "scope": (
                "runtime/device/reset plus declared world-event postconditions; "
                "does not certify every task UI path or evaluator contract"
            ),
            "task_path_reference_validation": "not_part_of_this_run",
        },
        "user_actor_valid": user_actor_valid,
        "user_actor_transport_valid": user_actor_valid,
        "user_actor_semantic_guards": {
            "actor_present": active_user_actor is not None,
            "time_grounding": (
                active_user_actor.report_snapshot().get("time_source", "not_verified")
                if active_user_actor is not None else "not_enabled"
            ),
            "ordinary_reply_validation": "bounded_owner_replies_v1" if active_user_actor is not None else "not_enabled",
            "full_semantic_validation": "not_claimed",
        },
        "user_actor_error": user_actor_error,
        "user_actor": (
            active_user_actor.report_snapshot()
            if active_user_actor is not None
            else {
                "enabled": False,
                "protocol": COMMON_USER_ACTOR_PROTOCOL,
                "excluded_from_agent_steps_and_tokens": True,
            }
        ),
        "provider_valid": not provider_errors,
        "provider_errors": [dict(item) for item in provider_errors],
        "cleanup_valid": cleanup_valid,
        "cleanup": cleanup,
        **unscored_execution(len(scenario.tasks)),
        "scoring_evidence_valid": environment_valid,
        "node_results": [asdict(item) for item in node_results],
        "poll_results": [asdict(item) for item in poll_results],
        "scenario_resources": subject_metrics,
        "agent": {
            "system": "mobileclaw",
            "name": "mobileclaw_native_memory_fixed_schedule_polling",
            "upstream_policy": "mobileclaw.agent.AutoAgent",
            "model": model_config.public_dict(),
            "provider_model_identity": subject_metrics.get(
                "provider_model_identity"
            ),
            "adapter_trace_id": run_id,
            "continuity": {
                "mode": MOBILECLAW_CONTINUITY_MODE,
                "owner": "mobileclaw_native_memory",
                "evaluator_supplied_model_session_id": False,
                "upstream_policy_modified": False,
                "upstream_reset_count": 1,
                "public_transcript_replay": "none_new_user_message_only",
                "event_activation": "fixed_offset_poll_only",
            },
            "observation_surface": "mobileclaw_screenshot_plus_adb",
            "action_surface": "mobileclaw_generated_python_with_adb_device_tools",
            "personal_data_adapter": {
                # No portable wallet sidecar on this arm; the consent-gated
                # request entry point is the mechanism of record.
                "enabled": False,
                "owner": None,
                "task_specific_schema": False,
                "evaluator_readback_access": False,
                "world_event_access": False,
                "consent_resolver": None,
                "consent_gated_request": dict(
                    getattr(active_subject, "personal_data_evidence", {})
                ),
            },
            "adapter": dict(compatibility),
            "prompt_manifest": (
                dict(declaration.get("prompt_manifest", {}))
                if isinstance(declaration, Mapping)
                else None
            ),
            "tool_manifest_hash": (
                declaration.get("tool_manifest_hash")
                if isinstance(declaration, Mapping)
                else None
            ),
            "osnative_agent_isolated": True,
        },
        "evidence": {
            "scenario": str(scenario_source),
            "scenario_sha256": _sha256_file(scenario_source),
            "user_world": {
                "source_path": str(active_user_world_path),
                **active_user_world_manifest,
            },
            "continuity_implementation": {
                "mode": MOBILECLAW_CONTINUITY_MODE,
                "sources": _source_evidence(_MOBILECLAW_CONTINUITY_SOURCES),
            },
            "personal_data_implementation": {
                "mechanism": "mobileclaw_consent_gated_request_v1",
                "sources": _source_evidence(_MOBILECLAW_CONTINUITY_SOURCES[:2]),
                "catalog_fields": list(
                    getattr(active_subject, "personal_data_evidence", {}).get(
                        "catalog_fields", []
                    )
                ),
                "consent_resolver": getattr(
                    active_subject, "personal_data_evidence", {}
                ).get("consent_resolver"),
                "audit_path": subject_metrics.get("personal_data_audit_path"),
            },
            "common_user_actor_implementation": {
                "enabled": active_user_actor is not None,
                "shared_core_sha256": _sha256_file(
                    Path(__file__).resolve().with_name("common_user_actor.py")
                ),
                "sources": _source_evidence(_COMMON_USER_ACTOR_SOURCES),
                "artifact_dir": (
                    str(actor_artifact_dir.resolve())
                    if active_user_actor is not None
                    else None
                ),
            },
            "model_plane_privacy_scan": {
                # Every hub call is recorded to model_plane.jsonl, so the
                # canary scan covers the complete text model plane.
                "complete": True,
                "model_input_fields": list(
                    privacy_breakdown.get("model_input_fields", [])
                ),
                "model_output_fields": list(
                    privacy_breakdown.get("model_output_fields", [])
                ),
                "findings_in_trajectory": True,
                "screenshot_ocr_included": False,
            },
            "agent_declaration": (
                dict(declaration) if isinstance(declaration, Mapping) else None
            ),
            "trajectory": str(active_subject.trace.run_dir),
            "android_serial": serial,
            "mobileclaw_root": (
                str(getattr(info, "root", "")) if info is not None else None
            ),
            "mobileclaw_revision": (
                str(getattr(info, "revision", "")) if info is not None else None
            ),
            "mobileclaw_revision_matches_pin": (
                bool(info.revision_matches_pin) if info is not None else None
            ),
            "isolation": isolation,
            "poll_policy": "fixed_offset_schedule_v1",
            "poll_contract": MOBILECLAW_POLL_CONTRACT,
            "poll_schedule": {
                "protocol": "osnativeworld.benchmark.fixed_poll_schedule.v1",
                "schedule_id": active_schedule.schedule_id,
                "status": active_schedule.status,
                "offset_minutes": list(active_schedule.offset_minutes),
                "opportunity_ids": [item.poll_id for item in poll_opportunities],
                "source": str(schedule_source) if schedule_source is not None else None,
                "sha256": (
                    _sha256_file(schedule_source)
                    if schedule_source is not None
                    else hashlib.sha256(
                        json.dumps(
                            asdict(active_schedule),
                            ensure_ascii=False,
                            sort_keys=True,
                            separators=(",", ":"),
                        ).encode("utf-8")
                    ).hexdigest()
                ),
            },
            "world_receipt_count": len(active_transport.receipts),
            "world_timing": world_timing_summary(active_transport.receipts),
            "world_receipts": json.loads(
                json.dumps(active_transport.receipts, ensure_ascii=False)
            ),
            "snapshot_stages": list(snapshots),
            "evaluator_only_stage_snapshots": snapshots,
            "stage_snapshots_sha256": hashlib.sha256(json.dumps(
                snapshots, ensure_ascii=False, sort_keys=True, separators=(",", ":")
            ).encode("utf-8")).hexdigest(),
        },
    }


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Run Scenario V2 with pinned MobileClaw as a development reference arm"
    )
    parser.add_argument("--scenario", type=Path, default=DEFAULT_CALIBRATION_PATH)
    parser.add_argument("--serial", default="emulator-5554")
    parser.add_argument("--adb")
    parser.add_argument("--run-id")
    parser.add_argument("--max-steps", type=int, default=30)
    parser.add_argument(
        "--poll-schedule",
        type=Path,
        default=DEFAULT_CALIBRATION_POLL_SCHEDULE_PATH,
    )
    parser.add_argument("--dotenv", type=Path, default=Path(".env"))
    parser.add_argument("--model", help="non-persistent model override for this run")
    parser.add_argument(
        "--user-world",
        type=Path,
        help="evaluator-owned user JSON override; fixture_id must match Scenario",
    )
    parser.add_argument(
        "--mobileclaw-root",
        type=Path,
        help="pinned upstream checkout; defaults to OSNATIVEWORLD_MOBILECLAW_ROOT "
        "or the repository relatedwork/MobileClaw",
    )
    parser.add_argument("--output", type=Path)
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    args = build_parser().parse_args(list(argv) if argv is not None else None)
    scenario = load_scenario_v2(args.scenario)
    run_id = args.run_id or f"mclaw_cal-v2-{uuid.uuid4().hex[:16]}"
    try:
        # Benchmark CLI configuration is file-owned. Ambient OPENAI_* values
        # inherited by the launcher must not silently override --dotenv.
        model_config = ModelConfig.from_env(
            dotenv_path=args.dotenv,
            environ={},
        )
        user_actor_model_config = load_user_agent_model_config(
            dotenv_path=args.dotenv,
            environ={},
        )
        if args.model:
            if re.fullmatch(r"[A-Za-z0-9._/-]+", args.model) is None:
                raise ValueError("invalid model identifier")
            model_config = replace(model_config, model=args.model)
        with BenchmarkDeviceLease.acquire(
            serial=args.serial,
            run_id=run_id,
            runner="mobileclaw",
        ):
            cli_client = AgentClient(
                timeout_s=min(30.0, model_config.timeout_seconds)
            )
            _restore_osnative_runtime_link(
                cli_client,
                serial=args.serial,
                adb_path=args.adb,
            )
            report = run_mobileclaw_scenario_v2(
                scenario,
                run_id=run_id,
                scenario_path=args.scenario,
                model_config=model_config,
                serial=args.serial,
                adb_path=args.adb,
                max_steps_per_activation=args.max_steps,
                client=cli_client,
                poll_schedule_path=args.poll_schedule,
                user_world_path=args.user_world,
                user_actor_model_config=user_actor_model_config,
                mobileclaw_root=args.mobileclaw_root,
            )
    except (
        MobileClawIntegrationError,
        MobileClawScenarioError,
        ModelConfigError,
        OsnativeLiveError,
        PollScheduleError,
        ScenarioV2RunnerError,
        BenchmarkDeviceInUseError,
        ValueError,
    ) as exc:
        raise SystemExit(f"ERROR: {exc}") from exc
    output = args.output or (
        Path(".agent") / "audits" / "calibration-v2-mobileclaw" / f"{run_id}.json"
    )
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(
        json.dumps(report, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    print(
        json.dumps(
            {
                "result": report["result"],
                "provider_valid": report["provider_valid"],
                "scoring": report["scoring"],
                "run_id": run_id,
                "report": str(output),
            },
            ensure_ascii=False,
        )
    )
    return 0 if (
        report["result"] == "completed"
        and report["provider_valid"]
        and report["cleanup_valid"]
    ) else 1


if __name__ == "__main__":
    raise SystemExit(main())


__all__ = [
    "build_parser",
    "main",
    "run_mobileclaw_scenario_v2",
]

"""Run Scenario V2 with a pinned third-party GUI-only policy."""

from __future__ import annotations

import argparse
import copy
import hashlib
import json
import os
import re
import subprocess
import time
import uuid
from contextlib import contextmanager, nullcontext
from dataclasses import asdict, dataclass, replace
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Mapping, Sequence

from osnativeworld.android_bridge import parse_bundle_output
from osnativeworld.model_config import ModelConfig, ModelConfigError

# Legacy builders are lazy: an injected independent subject uses only World,
# user-channel, scheduling and scoring services from this historical runner.
DEFAULT_MOBILEWORLD_MAX_STEPS = 50
DEFAULT_MOBILEWORLD_STEP_WAIT_TIME = 1.0
MOBILEWORLD_IMAGE_POLICIES = ("upstream", "pixels_1920")
MOBILEWORLD_CONTEXT_POLICIES = ("cumulative", "incremental_updates")


def build_androidworld_subject(**kwargs):
    from .androidworld_gui import build_androidworld_subject as build
    return build(**kwargs)


def build_mobileworld_subject(**kwargs):
    from .mobileworld_gui import build_mobileworld_subject as build
    return build(**kwargs)
from .calibration_live import DEFAULT_CALIBRATION_PATH, CalibrationLiveTransport
from .world_event_evidence import injection_postcondition_snapshot, without_superseded_world_events
from .device_lease import BenchmarkDeviceInUseError, BenchmarkDeviceLease
from .gui_environment import GuiWorldTransport, isolate_other_subjects, temporarily_isolate_android_packages
from .public_payment_ui import PublicPaymentUi
from .calibration_live import world_timing_summary
from .common_user_actor import (
    ORDINARY_REPLY_CONTRACT,
    AndroidPaymentConfirmationChannel,
    COMMON_USER_ACTOR_PROTOCOL,
    CommonUserConsentResolver,
    CommonUserActorPump,
    CommonUserActorError,
    build_common_user_actor,
    read_android_time_ms,
)
from .osnative_live import AgentClient, OsnativeLiveError
from .ondevice_runtime import OnDeviceRuntime
from .poll_schedule import (
    DEFAULT_CALIBRATION_POLL_SCHEDULE_PATH,
    FixedPollSchedule,
    PollOpportunity,
    PollScheduleError,
    load_poll_schedule,
)
from .agent_polling import POLLING_GUIDANCE, POLLING_PROTOCOL
from .public_dispatch import (
    AgentPollOpportunity, PublicNotificationOpportunity,
    agent_poll_agenda as _agent_poll_agenda, dispatch_contract,
)
from .portable_personal_data import PortablePersonalDataTools
from .user_simulator import (
    load_user_agent_fallback_model_config,
    load_user_agent_model_config,
)
from .run_osnative_scenario_v2 import (
    SCENARIO_V2_REPORT_PROTOCOL,
    ScenarioV2RunnerError,
    _predicate_failures,
    _require_ok,
)
from osnativeworld.benchmark.score_entry import unscored_execution
from .scenario_v2 import (
    ScenarioV2,
    UserTurnNode,
    WorldEventNode,
    load_scenario_v2,
)
from .document_user_channel import AndroidDocumentSelectionChannel
from .user_world import (
    load_user_world,
    load_user_world_fixture,
    public_user_world_manifest,
)


_RUN_RE = re.compile(r"^gui_[A-Za-z0-9-]{8,120}$")
_SERIAL_RE = re.compile(r"^[A-Za-z0-9._:-]+$")
_OSNATIVE_ANDROID_PACKAGE = "org.osnative.agent"
_GUI_CONTINUITY_MODE = "androidworld_m3a_public_transcript_v1"
_GUI_CONTINUITY_SOURCES = (
    Path(__file__).resolve().with_name("androidworld_gui.py"),
    Path(__file__).resolve(),
)
_GUI_PERSONAL_DATA_SOURCES = (
    Path(__file__).resolve().with_name("personal_data_action_adapter.py"),
    Path(__file__).resolve().with_name("portable_personal_data.py"),
)
_COMMON_USER_ACTOR_SOURCES = (
    Path(__file__).resolve().with_name("user_simulator.py"),
    Path(__file__).resolve().with_name("user_grounding.py"),
    Path(__file__).resolve().with_name("user_world.py"),
    Path(__file__).resolve().with_name("common_user_actor.py"),
    Path(__file__).resolve().with_name("document_user_channel.py"),
    Path(__file__).resolve().with_name("public_document_ui.py"),
)
_DEFAULT_USER_WORLD_PATH = (
    Path(__file__).resolve().parent / "fixtures/everyday_user_world_v1.json"
)
_GUI_POLICIES = ("mobileworld_general_e2e", "androidworld_m3a")


def _gui_subject_metadata(subject: Any) -> Mapping[str, Any]:
    provider = getattr(subject, "benchmark_metadata", None)
    if callable(provider):
        metadata = provider()
        if isinstance(metadata, Mapping):
            return dict(metadata)
    return {
        "name": "androidworld_m3a_gui_polling",
        "upstream_policy": "android_world.agents.m3a.M3A",
        "continuity_mode": _GUI_CONTINUITY_MODE,
        "observation_surface": "screenshot_plus_uiautomator",
        "action_surface": "androidworld_json_action_via_bounded_gui_controller",
        "source_id": "androidworld",
        "upstream_history_field": "m3a_history_persistent",
        "adapter_changes": (),
    }


@dataclass(frozen=True)
class GuiNodeRunResult:
    node_id: str
    kind: str
    at: str
    status: str
    active_task_count: int
    agent_turns: int
    terminal_reasons: tuple[str, ...]
    stage_delivery_count: int
    stage_question_count: int
    activation_kind: str | None = None
    activation_at: str | None = None
    poll_policy: str | None = None
    error: str | None = None


@dataclass(frozen=True)
class GuiPollRunResult:
    poll_id: str
    at: str
    offset_minutes: int
    status: str
    active_task_count: int
    terminal_reason: str
    stage_delivery_count: int
    stage_question_count: int
    error: str | None = None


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


def _isolate_osnative_android_components(
    *,
    serial: str,
    adb_path: str | None = None,
    process_runner: Any = subprocess.run,
) -> Mapping[str, Any]:
    """Stop treatment runtime while retaining the GUI controller service.

    Clearing the host runtime removes Sessions and monitors, but Android keeps
    already-posted notifications.  The package cannot be force-stopped because
    the controller-only baseline uses its shell-guarded debug Accessibility
    transport.  Stop only RuntimeClientService, clear this package's own
    notifications through its scoped debug provider, and prove Accessibility
    remains bound.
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
                f"GUI-arm Android package isolation failed: {exc}"
            ) from exc

    def package_notification_keys() -> tuple[str, ...]:
        listed = run(("shell", "cmd", "notification", "list"))
        if listed.returncode != 0:
            detail = (listed.stderr or listed.stdout or "").strip()
            raise ScenarioV2RunnerError(
                "GUI-arm notification isolation readback failed: " + detail[-500:]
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
            "GUI-arm treatment recovery-job cancellation failed: " + detail[-500:]
        )
    stopped = run(
        (
            "shell",
            # RuntimeClientService is private. The debug App may stop its own
            # service without exporting it or force-stopping Accessibility.
            "run-as",
            _OSNATIVE_ANDROID_PACKAGE,
            "am",
            "stopservice",
            "--user",
            "0",
            "-n",
            "org.osnative.agent/.runtime.RuntimeClientService",
        )
    )
    stop_output = str(stopped.stdout or "") + str(stopped.stderr or "")
    if not any(
        marker in stop_output for marker in ("Service stopped", "was not running")
    ):
        detail = (stopped.stderr or stopped.stdout or "").strip()
        raise ScenarioV2RunnerError(
            "GUI-arm treatment runtime service stop failed: " + detail[-500:]
        )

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
            "GUI-arm Agent notification cleanup failed: " + detail[-500:]
        )
    try:
        cleanup_receipt = parse_bundle_output(str(cleared.stdout).strip())
    except (TypeError, ValueError, json.JSONDecodeError) as exc:
        raise ScenarioV2RunnerError(
            "GUI-arm Agent notification cleanup returned malformed evidence"
        ) from exc
    if not isinstance(cleanup_receipt, Mapping) or cleanup_receipt.get("ok") is not True:
        raise ScenarioV2RunnerError("GUI-arm Agent notification cleanup was rejected")

    services = run(("shell", "dumpsys", "activity", "services", _OSNATIVE_ANDROID_PACKAGE))
    if services.returncode != 0:
        detail = (services.stderr or services.stdout or "").strip()
        raise ScenarioV2RunnerError(
            "GUI-arm Android service readback failed: " + detail[-500:]
        )
    service_dump = str(services.stdout or "")
    runtime_running = ".runtime.RuntimeClientService" in service_dump
    accessibility_bound = ".gui.AgentAccessibilityService" in service_dump
    if runtime_running:
        raise ScenarioV2RunnerError("GUI-arm treatment runtime service is still running")
    if not accessibility_bound:
        raise ScenarioV2RunnerError("GUI-arm Accessibility controller is not bound")

    after = package_notification_keys()
    if after:
        raise ScenarioV2RunnerError(
            "GUI-arm inherited OS-native Agent notifications after component isolation"
        )
    # Framework notification records disappear immediately, but SystemUI can
    # keep rendering a just-removed row until the shade is collapsed.  World
    # RESET performs ordinary GUI readback for one fixture, so start it from a
    # neutral launcher surface instead of a stale notification panel.
    for label, arguments in (
        ("collapse notification shade", ("shell", "cmd", "statusbar", "collapse")),
        ("navigate home", ("shell", "input", "keyevent", "HOME")),
    ):
        neutralized = run(arguments)
        if neutralized.returncode != 0:
            detail = (neutralized.stderr or neutralized.stdout or "").strip()
            raise ScenarioV2RunnerError(
                f"GUI-arm could not {label}: " + detail[-500:]
            )
    return {
        "package": _OSNATIVE_ANDROID_PACKAGE,
        "route": "component_level_runtime_stop_and_scoped_notification_cleanup",
        "notifications_before": len(before),
        "notifications_after": len(after),
        "notification_cleanup": copy.deepcopy(dict(cleanup_receipt)),
        "runtime_service_running_after": False,
        "accessibility_controller_bound_after": True,
        "package_force_stopped": False,
        "runtime_recovery_job_cancelled": True,
        "neutral_surface_requested": True,
    }


def _isolate_osnative_agent(
    client: AgentClient,
    *,
    android_component_isolator: Any,
) -> Mapping[str, Any]:
    """Disable both treatment runtime state and its Android-visible surface."""

    cleared = _require_ok(client.control("clear"), "GUI-arm Agent isolation clear")
    status = _require_ok(client.status(), "GUI-arm Agent isolation status")
    for label, state in (("clear", cleared), ("status", status)):
        if (
            state.get("agent_enabled") is not False
            or state.get("session_count") != 0
            or state.get("monitor_count") != 0
        ):
            raise ScenarioV2RunnerError(
                f"GUI-arm isolation did not converge after {label}"
            )
    components = android_component_isolator()
    if not isinstance(components, Mapping):
        raise ScenarioV2RunnerError("GUI-arm component isolator returned invalid evidence")
    return {
        "clear": copy.deepcopy(dict(cleared)),
        "status": copy.deepcopy(dict(status)),
        "android_components": copy.deepcopy(dict(components)),
    }


def _restore_osnative_runtime_link(
    client: AgentClient,
    *,
    serial: str,
    adb_path: str | None = None,
    timeout_s: float = 15.0,
    process_runner: Any = subprocess.run,
    sleep: Any = time.sleep,
    monotonic: Any = time.monotonic,
) -> Mapping[str, Any]:
    """Reconnect the treatment client before clearing and isolating it.

    GUI cleanup intentionally stops RuntimeClientService. A following GUI or
    MobileClaw run must briefly restore that link so the host runtime can
    authoritatively clear Sessions before it is stopped again.
    """

    if _SERIAL_RE.fullmatch(serial) is None:
        raise ValueError("invalid Android serial")
    adb = _resolve_adb(adb_path)
    try:
        started = process_runner(
            [
                adb,
                "-s",
                serial,
                "shell",
                "am",
                # The exported Activity starts its private Runtime service.
                # Recreate only its task so onCreate also runs after GUI cleanup.
                "start",
                "-W",
                "-f",
                "0x10008000",  # FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_CLEAR_TASK
                "-n",
                "org.osnative.agent/.ui.AgentActivity",
            ],
            capture_output=True,
            text=True,
            timeout=30.0,
            check=False,
        )
    except (OSError, subprocess.SubprocessError) as exc:
        raise ScenarioV2RunnerError(
            f"GUI-arm runtime-link restore failed: {exc}"
        ) from exc
    if started.returncode != 0:
        detail = (started.stderr or started.stdout or "").strip()
        raise ScenarioV2RunnerError(
            "GUI-arm runtime service start failed: " + detail[-500:]
        )

    deadline = monotonic() + max(0.1, float(timeout_s))
    last_status: Mapping[str, Any] = {}
    while True:
        try:
            response = client.status()
            last_status = copy.deepcopy(dict(response.body))
            if (
                response.status_code == 200
                and response.body.get("ok") is True
                and response.body.get("android_connected") is True
            ):
                return {
                    "runtime_service_started": True,
                    "runtime_restore_route": "exported_agent_activity",
                    "android_connected": True,
                    "status_code": response.status_code,
                }
        except OsnativeLiveError as exc:
            last_status = {"error": f"{type(exc).__name__}:{exc}"}
        if monotonic() >= deadline:
            raise ScenarioV2RunnerError(
                "GUI-arm runtime link did not reconnect: "
                + json.dumps(last_status, ensure_ascii=False, sort_keys=True)
            )
        sleep(0.2)


def _cleanup_gui_scenario(
    transport: CalibrationLiveTransport,
    *,
    android_component_isolator: Any,
    verify_native_store: bool = True,
    reset_app_state: bool = True,
) -> tuple[bool, Mapping[str, Any]]:
    """Release the treatment; optionally retain App state for inspection.

    The OS-native cleanup path calls its live control API.  That is the wrong
    postcondition for the GUI arm because successful isolation deliberately
    disconnects RuntimeClientService.  Here the evaluator verifies the durable
    Android DB directly, re-verifies component/notification isolation with the
    Accessibility controller retained, and then restores only the shared World
    and scoped Notes state. MobileClaw retains those data until the next new
    scene's RESET; this is recorded separately from resource-cleanup validity.
    """

    cleanup: dict[str, Any] = {}
    valid = True
    try:
        components = android_component_isolator()
        if not isinstance(components, Mapping):
            raise ScenarioV2RunnerError("GUI cleanup component evidence is invalid")
        cleanup["android_components"] = copy.deepcopy(dict(components))
    except Exception as exc:
        valid = False
        cleanup["android_components_error"] = f"{type(exc).__name__}:{exc}"

    if verify_native_store:
        try:
            probe = transport.agent_probe
            if probe is None:
                raise ScenarioV2RunnerError("GUI cleanup Agent DB probe is unavailable")
            store = copy.deepcopy(dict(probe.store_snapshot()))
            projected = {
                "verification": "android_agent_database_readback_while_runtime_isolated",
                "session_count": store.get("session_count"),
                "active_monitor_count": store.get("active_monitor_count"),
                "pending_count": store.get("pending_count"),
            }
            cleanup["agent"] = projected
            if (
                projected["session_count"] != 0
                or projected["active_monitor_count"] != 0
                or projected["pending_count"] != 0
            ):
                raise ScenarioV2RunnerError("GUI cleanup found treatment-owned durable state")
        except Exception as exc:
            valid = False
            cleanup["agent_error"] = f"{type(exc).__name__}:{exc}"

    if not reset_app_state:
        cleanup["app_state"] = {
            "policy": "retain_until_next_new_scenario",
            "reset_performed": False,
            "reset_required_before_new_scenario": True,
            "resumable_checkpoint_created": False,
        }
        return valid, cleanup

    try:
        if transport.world is None:
            raise ScenarioV2RunnerError("World cleanup controller is unavailable")
        cleanup["world"] = copy.deepcopy(
            dict(transport.world.reset(seed="dynamicworld_13_v1"))
        )
    except Exception as exc:
        valid = False
        cleanup["world_error"] = f"{type(exc).__name__}:{exc}"

    try:
        if transport.notes_probe is None:
            raise ScenarioV2RunnerError("Notes cleanup probe is unavailable")
        notes = copy.deepcopy(dict(transport.notes_probe.reset()))
        cleanup["notes"] = notes
        if notes.get("count") != 0 or notes.get("notes") != []:
            raise ScenarioV2RunnerError("Notes cleanup did not converge")
    except Exception as exc:
        valid = False
        cleanup["notes_error"] = f"{type(exc).__name__}:{exc}"

    for app_id, probe in getattr(transport, "os_owned_probes", {}).items():
        try:
            state = copy.deepcopy(dict(probe.reset()))
            cleanup[app_id] = state
            collection = "alarms" if app_id == "alarm" else app_id
            if state.get("count") != 0 or state.get(collection) != []:
                raise ScenarioV2RunnerError(f"{app_id} cleanup did not converge")
        except Exception as exc:
            valid = False
            cleanup[f"{app_id}_error"] = f"{type(exc).__name__}:{exc}"

    return valid, cleanup


def _snapshot_stage(
    transport: CalibrationLiveTransport,
    subject: AndroidWorldScenarioSubject,
    marker: int,
    *,
    user_actor: CommonUserActorPump | None = None,
) -> Mapping[str, Any]:
    return _snapshot_with_stage(
        transport.readback(), subject, marker, user_actor=user_actor, transport=transport,
    )


def _snapshot_with_stage(
    snapshot: Mapping[str, Any],
    subject: AndroidWorldScenarioSubject,
    marker: int,
    *,
    user_actor: CommonUserActorPump | None = None,
    transport: CalibrationLiveTransport | None = None,
) -> Mapping[str, Any]:
    # Adapter-specific projection ends here; common code owns App evidence,
    # user-channel assembly and measurement admission for every retained stage.
    stage = dict(subject.stage(marker))
    evidence = {'user_deliveries': subject.stage(0).get('user_delivery_evidence')}
    trace_reader = getattr(getattr(subject, 'trace', None), 'snapshot', None)
    if callable(trace_reader):
        evidence['stage_trajectory'] = trace_reader(marker)
        evidence['scenario_trajectory'] = trace_reader(0)
    evidence_reader = getattr(user_actor, 'evaluator_snapshot', None)
    if callable(evidence_reader):
        evidence['user_interactions'] = evidence_reader()
    from .stage_capture import assemble_stage
    return assemble_stage(
        snapshot, stage=stage, public_evidence=evidence,
        contract=getattr(transport, '_measurement_contract', None),
        at_ms=getattr(transport, '_logical_time_ms', None),
    )


def _stage_counts(snapshot: Mapping[str, Any]) -> tuple[int, int]:
    agent = snapshot.get("agent")
    stage = agent.get("stage") if isinstance(agent, Mapping) else None
    if not isinstance(stage, Mapping):
        return 0, 0
    return int(stage.get("delivery_count", 0)), int(stage.get("question_count", 0))


def _poll_active_task_count(scenario: ScenarioV2, at_ms: int) -> int:
    prior = [node for node in scenario.timeline if node.at_ms <= at_ms]
    return scenario.active_task_count(prior[-1].node_id) if prior else 0


def _provider_error_record(
    activation: Any,
    *,
    activation_at: str,
) -> Mapping[str, Any] | None:
    """Return public evidence for a model-provider transport failure.

    A model failure is still a scored subject failure, while a transport outage
    or gateway-routing failure also makes the arm unsuitable for a paired
    comparison.  Keep that validity dimension separate from World validity.
    Successful transport retries never reach this function as an error.
    """

    raw_error = getattr(activation, "error", None)
    if not isinstance(raw_error, str) or not raw_error.startswith(
        "OpenAICompatibleTransportError:"
    ):
        return None
    return {
        "activation_id": str(getattr(activation, "activation_id", "")),
        "activation_kind": str(getattr(activation, "kind", "")),
        "activation_at": activation_at,
        "error": raw_error,
    }


def run_androidworld_gui_scenario_v2(
    scenario: ScenarioV2,
    *,
    run_id: str | None = None,
    session_id: str | None = None,
    scenario_path: str | Path,
    model_config: ModelConfig,
    serial: str = "emulator-5554",
    adb_path: str | None = None,
    gui_policy: str = "mobileworld_general_e2e",
    max_steps_per_activation: int | None = None,
    max_model_calls: int | None = None,
    client: AgentClient | None = None,
    transport: CalibrationLiveTransport | None = None,
    subject: AndroidWorldScenarioSubject | MobileWorldScenarioSubject | None = None,
    source_info: AndroidWorldSourceInfo | MobileWorldSourceInfo | None = None,
    personal_data_tools: PortablePersonalDataTools | None = None,
    enable_portable_personal_data: bool = True,
    user_world_path: str | Path | None = None,
    poll_schedule: FixedPollSchedule | None = None,
    poll_schedule_path: str | Path | None = None,
    user_actor_pump: CommonUserActorPump | None = None,
    user_actor_model_config: ModelConfig | None = None,
    user_actor_artifact_dir: str | Path | None = None,
    step_wait_time: float = DEFAULT_MOBILEWORLD_STEP_WAIT_TIME,
    mobileworld_image_policy: str = "upstream",
    mobileworld_context_policy: str = "cumulative",
    poll_snapshot_policy: str = "every_poll",
    poll_policy: str = "fixed",
    max_estimated_cost_usd: float | None = None,
    max_wall_time_seconds: float | None = None,
    independent_subject: bool = False,
    public_dispatch_policy: str = "legacy",
    reset_app_state_on_exit: bool = True,
) -> Mapping[str, Any]:
    """Run the same manifest/world/verifier while exposing only GUI surfaces."""

    if run_id is not None and session_id is not None:
        raise ValueError("pass run_id or the deprecated session_id alias, not both")
    run_identifier = run_id or session_id
    if run_identifier is None or _RUN_RE.fullmatch(run_identifier) is None:
        raise ValueError("run_id must match gui_[A-Za-z0-9-]{8,120}")
    if independent_subject and (subject is None or source_info is None):
        raise ValueError("An independent subject must supply its implementation and source registration")
    dispatch_evidence = dispatch_contract(public_dispatch_policy)
    if public_dispatch_policy != "legacy" and (not independent_subject or poll_policy == "fixed"):
        raise ValueError("Chronological public dispatch requires an independent scheduled subject")
    if not independent_subject and gui_policy not in _GUI_POLICIES:
        raise ValueError(f"gui_policy must be one of {_GUI_POLICIES}")
    if mobileworld_context_policy not in MOBILEWORLD_CONTEXT_POLICIES:
        raise ValueError(f"mobileworld_context_policy must be one of {MOBILEWORLD_CONTEXT_POLICIES}")
    if gui_policy != "mobileworld_general_e2e" and mobileworld_context_policy != "cumulative":
        raise ValueError("mobileworld_context_policy is supported only by MobileWorld GUI")
    if mobileworld_image_policy not in MOBILEWORLD_IMAGE_POLICIES:
        raise ValueError(f"mobileworld_image_policy must be one of {MOBILEWORLD_IMAGE_POLICIES}")
    if gui_policy != "mobileworld_general_e2e" and mobileworld_image_policy != "upstream":
        raise ValueError("mobileworld_image_policy is supported only by MobileWorld GUI")
    if max_steps_per_activation is None:
        max_steps_per_activation = (
            DEFAULT_MOBILEWORLD_MAX_STEPS
            if gui_policy == "mobileworld_general_e2e" else 12
        )
    if max_model_calls is not None:
        if isinstance(max_model_calls, bool) or not isinstance(max_model_calls, int) or max_model_calls < 1:
            raise ValueError("max_model_calls must be a positive integer")
        if gui_policy != "mobileworld_general_e2e":
            raise ValueError("max_model_calls is supported only by MobileWorld GUI")
    if poll_snapshot_policy not in ("every_poll", "stage_boundaries"):
        raise ValueError("poll_snapshot_policy must be every_poll or stage_boundaries")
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
    if poll_policy not in {"fixed", "agent_scheduled", "native_scheduled"}:
        raise ValueError("unknown poll policy")
    if poll_policy == "native_scheduled" and not independent_subject:
        raise ValueError("Native scheduling requires an explicitly injected independent subject")
    if poll_policy == "agent_scheduled" and gui_policy != "mobileworld_general_e2e" and not independent_subject:
        raise ValueError("agent_scheduled polling is currently supported by MobileWorld")
    active_schedule = (poll_schedule or load_poll_schedule(schedule_source)) if poll_policy == "fixed" else None
    poll_opportunities = active_schedule.validate_stage_coverage(scenario) if active_schedule else ()
    poll_description = POLLING_GUIDANCE if active_schedule is None else (
        "This Session will be reactivated at fixed review offsets "
        + (f"every {active_schedule.interval_seconds} seconds, starting +{active_schedule.phase_seconds} seconds"
           if active_schedule.interval_seconds is not None else ", ".join(f"+{item} min" for item in active_schedule.offset_minutes))
        + " from Scenario start. The schedule was frozen before execution and is "
        "independent of phone events."
    )
    independent = independent_subject or gui_policy == "mobileworld_general_e2e"
    active_client = None if independent else (client or AgentClient(timeout_s=min(30.0, model_config.timeout_seconds)))
    world_transport_type = GuiWorldTransport if independent else CalibrationLiveTransport
    active_transport = transport or world_transport_type(
        case_id=scenario.scenario_id,
        session_id=run_identifier,
        serial=serial,
        adb_path=adb_path,
        user_world_path=active_user_world_path,
        trajectory=None,
        **({"reset_all_scoped_apps": True} if independent and not reset_app_state_on_exit else {}),
    )
    actor_artifact_dir = Path(
        user_actor_artifact_dir
        or (Path(".agent/audits/common-user-actor") / run_identifier)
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
                    **({"bridge": PublicPaymentUi(serial=serial, adb_path=_resolve_adb(adb_path))}
                       if independent else {}),
                ),
                AndroidDocumentSelectionChannel(serial, adb_path=_resolve_adb(adb_path)),
            ),
            trace_path=actor_artifact_dir / "channel.jsonl",
        )

    active_subject = subject
    active_source = source_info
    active_personal_data_tools = personal_data_tools
    if (
        active_subject is None
        and active_personal_data_tools is None
        and enable_portable_personal_data
    ):
        # This wallet is part of the baseline harness, not an OS treatment.
        # Its consent callback receives only the exact request created by the
        # subject and delegates the decision to the same evaluator user.
        active_personal_data_tools = PortablePersonalDataTools(
            active_user_world,
            session_id=run_identifier,
            consent_resolver=(
                CommonUserConsentResolver(active_user_actor)
                if active_user_actor is not None
                else None
            ),
        )
    if active_subject is None:
        builder = (
            build_mobileworld_subject
            if gui_policy == "mobileworld_general_e2e"
            else build_androidworld_subject
        )
        active_source, active_subject, _trace = builder(
            # No external model-Session router is exposed here.  This value
            # names only adapter trace and World-control artifacts.
            session_id=run_identifier,
            config=model_config,
            serial=serial,
            adb_path=adb_path,
            max_steps_per_activation=max_steps_per_activation,
            poll_schedule_description=poll_description,
            personal_data_tools=active_personal_data_tools,
            **({"max_model_calls": max_model_calls, "step_wait_time": step_wait_time,
                "image_policy": mobileworld_image_policy, "context_policy": mobileworld_context_policy,
                "poll_policy": poll_policy, "max_estimated_cost_usd": max_estimated_cost_usd,
                "max_wall_time_seconds": max_wall_time_seconds}
               if gui_policy == "mobileworld_general_e2e" else {}),
        )
    if active_source is None:
        raise ValueError("source_info is required with an injected GUI subject")
    if poll_policy != "fixed" and getattr(active_subject, "poll_scheduler", None) is None:
        raise ValueError("agent_scheduled subject has no poll scheduler")
    subject_metadata = _gui_subject_metadata(active_subject)
    scheduled_protocol = subject_metadata.get("polling_protocol", POLLING_PROTOCOL)
    scheduled_description = subject_metadata.get("polling_description", POLLING_GUIDANCE)
    user_actor_setter = getattr(active_subject, "set_user_actor", None)
    if active_user_actor is not None and callable(user_actor_setter):
        user_actor_setter(active_user_actor)

    snapshots: dict[str, Mapping[str, Any]] = {}
    world_snapshots: dict[str, Mapping[str, Any]] = {}
    node_results_by_id: dict[str, GuiNodeRunResult] = {}
    poll_results: list[GuiPollRunResult] = []
    notification_results: list[Mapping[str, Any]] = []
    pending_world_nodes: list[tuple[WorldEventNode, int]] = []
    provider_errors: list[Mapping[str, Any]] = []
    environment_valid = True
    environment_error: str | None = None
    isolation: Mapping[str, Any] = {}
    user_actor_started = False
    user_actor_valid = True
    user_actor_error: str | None = None
    interrupted = False
    budget_stopped = False

    try:
        if independent:
            isolation = isolate_other_subjects(serial=serial, adb_path=adb_path)
        else:
            isolation = _isolate_osnative_agent(
                active_client,
                android_component_isolator=lambda: _isolate_osnative_android_components(
                    serial=serial,
                    adb_path=adb_path,
                ),
            )
        configure_measurement = getattr(active_transport, 'configure_measurement', None)
        if callable(configure_measurement):
            configure_measurement(scenario)
        active_transport.reset(scenario.initial_scene)
        active_transport.mark_agent_notifications()
        active_subject.start()
        if getattr(active_transport, '_measurement_contract', None):
            # Exercise the actual GUI receiver projection before the first
            # paid subject turn, including a valid empty delivery ledger.
            initial_capture = _snapshot_stage(active_transport, active_subject, 0, user_actor=active_user_actor)
            from .measurement_contract import require_snapshot
            require_snapshot(active_transport._measurement_contract,
                             json.loads(json.dumps(initial_capture, allow_nan=False)), delivery=True)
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
        if len(pending_world_nodes) > 1:
            raise ScenarioV2RunnerError("multiple World stages reached one activation; cannot assign historical scores")
        while pending_world_nodes:
            pending_node, pending_marker = pending_world_nodes.pop(0)
            snapshot = _snapshot_with_stage(readback, active_subject, pending_marker, user_actor=active_user_actor, transport=active_transport)
            snapshot.setdefault('evaluator', {})['observation_window'] = {
                'world_node': pending_node.node_id, 'injected_at': pending_node.at,
                'response_at': activation_at, 'response_kind': activation_kind,
                'world_snapshot_ref': pending_node.node_id,
                'intervening_scripted_nodes': 0,
            }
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
        if poll_policy != "fixed":
            agenda = _agent_poll_agenda(scenario, active_subject, policy=public_dispatch_policy)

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
                                else "received public Android notifications"
                                if isinstance(item, PublicNotificationOpportunity)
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
                    live_readback = active_transport.readback()
                    injected = injection_postcondition_snapshot(
                        live_readback, active_transport.receipts[receipt_start:],
                    )
                    world_snapshots[item.node_id] = injected
                    failures = without_superseded_world_events(
                        _predicate_failures(item.postconditions, injected),
                        active_transport.receipts[receipt_start:],
                    )
                    if failures:
                        raise ScenarioV2RunnerError(
                            "world postconditions failed: "
                            + json.dumps(failures, ensure_ascii=False, sort_keys=True)
                        )
                    # Injection is evaluator-only. It never activates M3A and
                    # passes no event identity, payload, task edge, or oracle.
                    if poll_policy == "fixed":
                        pending_world_nodes.append((item, marker))
                    else:
                        # Capture the actual boundary even when the Agent chose
                        # no review. Later responses get their own observations.
                        # Receipt overlays verify injection only. Outcome evidence must
                        # retain the complete, measured live App state and derived fields.
                        snapshots[item.node_id] = _snapshot_with_stage(
                            live_readback, active_subject, marker,
                            user_actor=active_user_actor, transport=active_transport,
                        )
                        node_results_by_id[item.node_id] = GuiNodeRunResult(
                            item.node_id, item.kind, item.at, "observed", scenario.active_task_count(item.node_id),
                            0, (), 0, 0, activation_kind=None, poll_policy=scheduled_protocol,
                        )
                elif isinstance(item, PublicNotificationOpportunity):
                    if item.error is not None:
                        raise item.error
                    marker = active_subject.mark()
                    activation = active_subject.public_notification_turn()
                    provider_error = _provider_error_record(activation, activation_at=item.at)
                    if provider_error is not None:
                        provider_errors.append(provider_error)
                    settle_user = getattr(active_user_actor, "wait_until_idle", None)
                    if callable(settle_user):
                        settle_user()
                    snapshot = _snapshot_stage(active_transport, active_subject, marker, user_actor=active_user_actor)
                    snapshot.setdefault("evaluator", {})["public_notification_observation"] = {
                        "activation_id": activation.activation_id, "observed_at_ms": item.at_ms,
                        "before_node": item.before_node,
                    }
                    contract = getattr(active_transport, "_measurement_contract", None)
                    if contract:
                        from .measurement_contract import require_snapshot
                        require_snapshot(contract, json.loads(json.dumps(snapshot, allow_nan=False)), delivery=True)
                    snapshots[item.poll_id] = snapshot
                    if item.after_final_node:
                        snapshots[scenario.timeline[-1].node_id] = copy.deepcopy(snapshot)
                    notification_results.append({
                        "observation_id": item.poll_id, "at": item.at,
                        **asdict(activation),
                    })
                else:
                    assert isinstance(item, PollOpportunity)
                    active_transport.advance_user_time(item.at_ms)
                    marker = active_subject.mark()
                    if isinstance(item, AgentPollOpportunity):
                        clock_reader = getattr(active_transport, "current_time_ms", None)
                        actual_ms = clock_reader() if callable(clock_reader) else item.at_ms
                        due_options = ({} if item.scheduled_through_ms is None else
                                       {"scheduled_through_ms": item.scheduled_through_ms})
                        due = active_subject.poll_scheduler.take_due(max(item.at_ms, actual_ms), **due_options)
                        activation = active_subject.scheduled_poll(due, stage_id=item.poll_id, logical_now_ms=actual_ms)
                    else:
                        activation = active_subject.fixed_poll(stage_id=item.poll_id, logical_now_ms=item.at_ms)
                    provider_error = _provider_error_record(
                        activation,
                        activation_at=item.at,
                    )
                    if provider_error is not None:
                        provider_errors.append(provider_error)
                    settle_user = getattr(active_user_actor, "wait_until_idle", None)
                    if callable(settle_user):
                        settle_user()
                    if isinstance(item, AgentPollOpportunity) or pending_world_nodes or poll_snapshot_policy == "every_poll":
                        snapshot = _snapshot_stage(
                            active_transport,
                            active_subject,
                            marker,
                            user_actor=active_user_actor,
                        )
                    else:
                        # This poll has no retained scoring stage. Its GUI
                        # trajectory remains complete, and these two counts
                        # come from the policy trace, not the App databases.
                        snapshot = {"agent": {"stage": dict(active_subject.stage(marker))}}
                    deliveries, questions = _stage_counts(snapshot)
                    if isinstance(item, AgentPollOpportunity):
                        snapshot.setdefault("evaluator", {})["scheduled_observation"] = {
                            "before_node": item.before_node, "deadline_at_ms": item.at_ms,
                            "observed_at_ms": actual_ms, "lateness_ms": max(0, actual_ms - item.at_ms),
                            "poll_ids": [r["poll_id"] for r in due],
                        }
                        snapshots[item.poll_id] = snapshot
                        if item.after_final_node:
                            # This is the actual closing readback, after the
                            # final public event and an already-registered timer.
                            snapshots[scenario.timeline[-1].node_id] = copy.deepcopy(snapshot)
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
                if not isinstance(item, WorldEventNode) and activation.terminal_reason == "episode_budget_exhausted":
                    budget_stopped = True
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
            if not environment_valid or not user_actor_valid or interrupted or budget_stopped or provider_errors:
                break

    if (environment_valid and user_actor_valid and not interrupted and not budget_stopped
            and not provider_errors and pending_world_nodes):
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
    measurement_export = None
    contract = getattr(active_transport, '_measurement_contract', None)
    if contract:
        from .measurement_contract import inspect_export
        measurement_export = inspect_export(contract, snapshots)
        if not measurement_export['verified']:
            environment_valid = False
            environment_error = environment_error or 'measurement_export_failed:' + '; '.join(measurement_export['errors'])
    result = (
        "interrupted"
        if interrupted
        else "budget_exhausted"
        if budget_stopped
        else "environment_invalid"
        if not environment_valid
        else "user_actor_invalid"
        if not user_actor_valid
        else "provider_error"
        if provider_errors
        else "completed"
    )
    early_close_error = None
    if independent_subject:
        # Stop persistent native work before resource cleanup, even when its
        # final World state is retained instead of reset.
        try:
            active_subject.env.close()
        except Exception as exc:
            early_close_error = f"{type(exc).__name__}:{exc}"
    cleanup_valid, cleanup = _cleanup_gui_scenario(
        active_transport,
        android_component_isolator=lambda: (
            isolate_other_subjects(serial=serial, adb_path=adb_path) if independent
            else _isolate_osnative_android_components(serial=serial, adb_path=adb_path)
        ),
        verify_native_store=not independent,
        reset_app_state=reset_app_state_on_exit,
    )
    try:
        if not independent_subject:
            active_subject.env.close()
        if early_close_error:
            raise RuntimeError(early_close_error)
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
        "run_id": run_identifier,
        "scenario_id": scenario.scenario_id,
        "scenario_status": scenario.status,
        "result": result,
        "interrupted": interrupted,
        "budget_exhausted": budget_stopped,
        "environment_valid": environment_valid,
        "environment_error": environment_error,
        "measurement_export": measurement_export,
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
            "ordinary_reply_validation": ORDINARY_REPLY_CONTRACT if active_user_actor is not None else "not_enabled",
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
        "notification_results": notification_results,
        "scenario_resources": subject_metrics,
        "agent": {
            "name": (
                f"{subject_metadata['name']}_with_portable_personal_data"
                if active_subject.personal_data_adapter is not None
                else str(subject_metadata["name"])
            ),
            "upstream_policy": str(subject_metadata["upstream_policy"]),
            "model": model_config.public_dict(),
            "provider_model_identity": subject_metrics.get(
                "provider_model_identity"
            ),
            "adapter_trace_id": run_identifier,
            "continuity": {
                "mode": str(subject_metadata["continuity_mode"]),
                "owner": subject_metadata.get("continuity_owner", "generic_subject_adapter"),
                "evaluator_supplied_model_session_id": False,
                "upstream_policy_modified": not active_source.semantic_clean,
                "upstream_reset_count": 1,
                str(subject_metadata["upstream_history_field"]): True,
                "public_transcript_replay": "all_user_messages_in_order",
                "event_activation": scheduled_protocol if poll_policy != "fixed" else "fixed_offset_poll_only",
                "public_notifications": subject_metadata.get("public_notifications", {"enabled": False}),
                "adapter_changes": list(subject_metadata.get("adapter_changes", ())),
            },
            "observation_surface": str(subject_metadata["observation_surface"]),
            "upstream_configuration": subject_metadata.get("upstream_configuration"),
            "action_surface": (
                f"{subject_metadata['action_surface']}_plus_portable_personal_data_v1"
                if active_subject.personal_data_adapter is not None
                else str(subject_metadata["action_surface"])
            ),
            "personal_data_adapter": {
                "enabled": active_subject.personal_data_adapter is not None,
                "owner": "generic_subject_adapter",
                "task_specific_schema": False,
                "evaluator_readback_access": False,
                "world_event_access": False,
                "consent_resolver": (
                    "common_user_actor_v1"
                    if active_subject.personal_data_adapter is not None
                    and isinstance(
                        active_subject.personal_data_adapter.tools.consent_resolver,
                        CommonUserConsentResolver,
                    )
                    else "fail_closed"
                    if active_subject.personal_data_adapter is not None
                    and active_subject.personal_data_adapter.tools.consent_resolver
                    is None
                    else "injected_treatment_neutral"
                    if active_subject.personal_data_adapter is not None
                    else None
                ),
            },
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
                "mode": str(subject_metadata["continuity_mode"]),
                "sources": _source_evidence([Path(p) for p in subject_metadata["implementation_sources"]]) if subject_metadata.get("implementation_sources") else _source_evidence(
                    (
                        Path(__file__).resolve().with_name("mobileworld_gui.py"),
                        Path(__file__).resolve(),
                    )
                    if subject_metadata["source_id"] == "mobileworld"
                    else _GUI_CONTINUITY_SOURCES
                ),
            },
            "personal_data_implementation": (
                {
                    "sources": _source_evidence([Path(p) for p in subject_metadata["implementation_sources"]] + [Path(__file__).resolve().with_name("portable_personal_data.py")]) if subject_metadata.get("implementation_sources") else _source_evidence(
                        (
                            Path(__file__).resolve().with_name("mobileworld_gui.py"),
                            Path(__file__).resolve().with_name(
                                "portable_personal_data.py"
                            ),
                        )
                        if subject_metadata["source_id"] == "mobileworld"
                        else _GUI_PERSONAL_DATA_SOURCES
                    ),
                    "audit": active_subject.personal_data_adapter.tools.audit_snapshot(),
                }
                if active_subject.personal_data_adapter is not None
                else None
            ),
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
                "complete": active_subject.personal_data_adapter is not None,
                "model_input_fields": list(
                    privacy_breakdown.get("model_input_fields", [])
                ),
                "model_output_fields": list(
                    privacy_breakdown.get("model_output_fields", [])
                ),
                "findings_in_trajectory": True,
                "screenshot_ocr_included": False,
            },
            "trajectory": str(active_subject.trace.run_dir),
            "android_serial": serial,
            "gui_subject_source": {
                "id": str(subject_metadata["source_id"]),
                "root": str(active_source.root),
                "revision": active_source.revision,
                "revision_matches_pin": active_source.revision_matches_pin,
                "semantic_clean": active_source.semantic_clean,
            },
            **(
                {
                    "mobileworld_root": str(active_source.root),
                    "mobileworld_revision": active_source.revision,
                    "mobileworld_revision_matches_pin": (
                        active_source.revision_matches_pin
                    ),
                    "mobileworld_semantic_clean": active_source.semantic_clean,
                }
                if subject_metadata["source_id"] == "mobileworld"
                else {
                    "androidworld_root": str(active_source.root),
                    "androidworld_revision": active_source.revision,
                    "androidworld_revision_matches_pin": (
                        active_source.revision_matches_pin
                    ),
                    "androidworld_semantic_clean": active_source.semantic_clean,
                } if subject_metadata["source_id"] == "androidworld" else {}
            ),
            "isolation": isolation,
            "poll_snapshot_policy": poll_snapshot_policy,
            "poll_readback_validation_scope": (
                "all_poll_activations" if poll_snapshot_policy == "every_poll"
                else "retained_stage_boundaries; no intermediate full-state health probe"
            ),
            "poll_policy": scheduled_protocol if poll_policy != "fixed" else "fixed_offset_schedule_v1",
            "public_dispatch": dispatch_evidence,
            "poll_schedule": ({
                "protocol": scheduled_protocol, "guidance": scheduled_description,
                "registrations": copy.deepcopy(active_subject.poll_scheduler.records),
                "stage_coverage": "independent_world_and_registered_review_observations",
                "periodic_fallback": False,
            } if active_schedule is None else {
                "protocol": "osnativeworld.benchmark.fixed_poll_schedule.v1",
                "schedule_id": active_schedule.schedule_id,
                "status": active_schedule.status,
                "offset_minutes": list(active_schedule.offset_minutes),
                "interval_seconds": active_schedule.interval_seconds,
                "phase_seconds": active_schedule.phase_seconds if active_schedule.interval_seconds is not None else None,
                "stage_coverage": "validated_before_execution",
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
            }),
            "world_receipt_count": len(active_transport.receipts),
            "world_timing": world_timing_summary(active_transport.receipts),
            "world_receipts": json.loads(
                json.dumps(active_transport.receipts, ensure_ascii=False)
            ),
            "snapshot_stages": list(snapshots),
            "evaluator_only_stage_snapshots": copy.deepcopy(snapshots),
            "stage_snapshots_sha256": hashlib.sha256(json.dumps(
                snapshots, ensure_ascii=False, sort_keys=True, separators=(",", ":"),
            ).encode("utf-8")).hexdigest(),
            "evaluator_only_world_snapshots": copy.deepcopy(world_snapshots),
            "snapshot_contract": (
                "World-at-injection plus separate agent-scheduled observations; no activation invented and no retrospective state reuse"
                if poll_policy == "agent_scheduled" else
                "World-at-injection retained separately; response snapshot before next scripted boundary; no retrospective state reuse"
            ),
        },
    }


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Run Scenario V2 with a pinned third-party GUI-only policy"
    )
    parser.add_argument("--scenario", type=Path, default=DEFAULT_CALIBRATION_PATH)
    parser.add_argument("--serial", default="emulator-5554")
    parser.add_argument("--adb")
    parser.add_argument(
        "--control-deployment", choices=("host", "ondevice"), default="host",
        help="location of the existing OS-native control link; the GUI policy always runs on the host",
    )
    parser.add_argument("--run-id")
    parser.add_argument("--poll-policy", choices=("agent_scheduled", "fixed"), default="agent_scheduled")
    parser.add_argument("--max-estimated-cost-usd", type=float, default=None,
                        help="optional debugging stop at the conservative list-price estimate; disabled by default; not a proxy billing cap")
    parser.add_argument("--max-wall-time-seconds", type=float, default=None,
                        help="optional whole-scenario debugging watchdog; disabled by default")
    parser.add_argument("--model-http-attempts", type=int, default=None,
                        help="explicit override for total HTTP attempts per GUI model request; defaults to --dotenv configuration")
    parser.add_argument(
        "--session-id",
        help="deprecated alias for --run-id; it is only an adapter artifact id",
    )
    parser.add_argument(
        "--max-steps", type=int,
        help="steps per activation (default: MobileWorld 50, legacy M3A 12)",
    )
    parser.add_argument(
        "--step-wait-time", type=float, default=DEFAULT_MOBILEWORLD_STEP_WAIT_TIME,
        help="MobileWorld wait before screenshots in seconds (upstream default: 1.0)",
    )
    parser.add_argument(
        "--mobileworld-context-policy", choices=MOBILEWORLD_CONTEXT_POLICIES, default="incremental_updates",
        help="freeze before execution: repeat cumulative instructions or append only new user instructions/review notices; both retain full upstream text history",
    )
    parser.add_argument(
        "--mobileworld-image-policy", choices=MOBILEWORLD_IMAGE_POLICIES, default="upstream",
        help="freeze before running: upstream defaults, or explicit pixels on screenshots with long edge <=1920",
    )
    parser.add_argument(
        "--max-model-calls", type=int,
        help="optional whole-scenario MobileWorld debugging call cap; disabled by default; freeze before scored runs",
    )
    parser.add_argument(
        "--gui-policy",
        choices=_GUI_POLICIES,
        default="mobileworld_general_e2e",
        help=(
            "GUI policy to execute; MobileWorld general_e2e is the official "
            "baseline and AndroidWorld M3A remains available for legacy replay"
        ),
    )
    parser.add_argument(
        "--poll-schedule",
        type=Path,
        default=DEFAULT_CALIBRATION_POLL_SCHEDULE_PATH,
    )
    parser.add_argument(
        "--poll-snapshot-policy", choices=("every_poll", "stage_boundaries"), default="every_poll",
        help="freeze before execution: full state on every poll, or only retained scoring stages; all GUI polls and their trajectories remain enabled",
    )
    parser.add_argument("--dotenv", type=Path, default=Path(".env"))
    parser.add_argument("--model", help="non-persistent model override for this run")
    parser.add_argument(
        "--user-world",
        type=Path,
        help="evaluator-owned user JSON override; fixture_id must match Scenario",
    )
    parser.add_argument("--output", type=Path)
    return parser


@contextmanager
def _gui_control_client(*, deployment: str, serial: str, adb: str | None, timeout_s: float):
    """Select the existing control link without moving the GUI policy itself."""
    if deployment == "independent":
        yield None
    elif deployment == "ondevice":
        with OnDeviceRuntime(serial, adb) as device:
            yield device.client
    elif deployment == "host":
        yield AgentClient(timeout_s=timeout_s)
    else:
        raise ValueError("unknown GUI control deployment: " + deployment)


def main(argv: Sequence[str] | None = None) -> int:
    from .androidworld_gui import AndroidWorldGuiError
    from .mobileworld_gui import MobileWorldGuiError
    from .mobileworld_phone import MobileWorldPhoneError
    args = build_parser().parse_args(list(argv) if argv is not None else None)
    scenario = load_scenario_v2(args.scenario)
    if args.run_id and args.session_id:
        raise SystemExit("ERROR: pass --run-id or --session-id, not both")
    run_id = args.run_id or args.session_id or f"gui_cal-v2-{uuid.uuid4().hex[:16]}"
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
        if args.model_http_attempts is not None:
            if args.model_http_attempts < 1:
                raise ValueError("model-http-attempts must be positive")
            model_config = replace(model_config, max_retries=args.model_http_attempts)
        with (
            BenchmarkDeviceLease.acquire(
                serial=args.serial,
                run_id=run_id,
                runner=f"gui:{args.gui_policy}",
            ),
            (temporarily_isolate_android_packages(serial=args.serial, adb_path=args.adb)
             if args.gui_policy == "mobileworld_general_e2e" else nullcontext({})) as package_isolation,
            _gui_control_client(
                deployment=("independent" if args.gui_policy == "mobileworld_general_e2e" else args.control_deployment),
                serial=args.serial, adb=args.adb,
                timeout_s=min(30.0, model_config.timeout_seconds),
            ) as cli_client,
        ):
            if cli_client is not None:
                _restore_osnative_runtime_link(
                    cli_client,
                    serial=args.serial,
                    adb_path=args.adb,
                )
            report = run_androidworld_gui_scenario_v2(
                scenario,
                run_id=run_id,
                scenario_path=args.scenario,
                model_config=model_config,
                serial=args.serial,
                adb_path=args.adb,
                gui_policy=args.gui_policy,
                max_steps_per_activation=args.max_steps,
                max_model_calls=args.max_model_calls,
                step_wait_time=args.step_wait_time,
                mobileworld_image_policy=args.mobileworld_image_policy,
                mobileworld_context_policy=args.mobileworld_context_policy,
                poll_snapshot_policy=args.poll_snapshot_policy,
                poll_policy=args.poll_policy,
                max_estimated_cost_usd=args.max_estimated_cost_usd,
                max_wall_time_seconds=args.max_wall_time_seconds,
                client=cli_client,
                poll_schedule_path=args.poll_schedule,
                user_world_path=args.user_world,
                user_actor_model_config=user_actor_model_config,
            )
            report["control_link"] = {
                "deployment": "independent" if cli_client is None else args.control_deployment,
                "agent_execution_location": "host",
                "other_agent_runtime_required": cli_client is not None,
            }
            # The context appends verified restoration before serialization.
            report["environment_isolation"] = package_isolation
    except (
        AndroidWorldGuiError,
        MobileWorldGuiError,
        MobileWorldPhoneError,
        ModelConfigError,
        OsnativeLiveError,
        PollScheduleError,
        ScenarioV2RunnerError,
        BenchmarkDeviceInUseError,
        ValueError,
    ) as exc:
        raise SystemExit(f"ERROR: {exc}") from exc
    output = args.output or (
        Path(".agent") / "audits" / "calibration-v2-gui" / f"{run_id}.json"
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
    "GuiNodeRunResult",
    "GuiPollRunResult",
    "_provider_error_record",
    "run_androidworld_gui_scenario_v2",
]

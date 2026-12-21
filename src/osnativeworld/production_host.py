"""Real Android assembly and CLI for the bounded production host runner."""

from __future__ import annotations

import argparse
import json
import re
import signal
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any, Callable, Mapping, Sequence

from .android_bridge import (
    AndroidCalendarBridge,
    AndroidEventStream,
    AndroidHotelBridge,
    AndroidSystemBridge,
    AndroidUserMessageStream,
)
from .android_activation import AndroidActivationWakeStream
from .android_app_registry import AndroidAppRegistry
from .android_os_bridge import AndroidOSBridge
from .android_os_tools import register_android_os_tools
from .android_event_ingress import AndroidDeviceEventIngress
from .android_ordered_ingress import OrderedAndroidIngressCoordinator
from .android_transport import AndroidTransportEpochLost
from .android_tools import register_calendar_tools
from .android_user_ingress import AndroidUserMessageIngress
from .core.activation import ActivationBuilder
from .core.intent_store import IntentStore
from .core.orchestrator import ActivationOrchestrator
from .core.scheduler import SchedulerRegistration
from .core.session_ingress import SessionIngress
from .core.store_event_stream import IntentStoreEventStream
from .core.tool_gateway import ToolGateway
from .document_tools import register_document_tools
from .device_workspace_tools import register_device_workspace_tools
from .host_runner import (
    HostIngressPump,
    HostRunnerReport,
    HostStreamRegistration,
    ProductionHostRunner,
)
from .host_lease import AndroidHostProcessLease
from .hotel_tools import register_hotel_tools
from .event_history_tools import register_event_history_tools
from .intent_tools import register_intent_tools
from .model_config import ModelConfig
from .native_os_tools import register_native_os_tools
from .notification_tools import register_notification_tools
from .public_tools import register_user_tools
from .profile_tools import register_profile_tools
from .runtimes.openai_compat import OSNativeModelRuntime
from .system_tools import register_system_tools
from .task_check_pump import TaskCheckPump
from .task_horizon_pump import TaskHorizonPump


_DEPLOYMENT_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,127}")

# The activation already carries the task and its durable memory.  Exposing
# another set of model tools to list/get the same record encouraged redundant
# database-style reasoning and let lifecycle bookkeeping compete with the real
# OS action.  These capabilities remain available to trusted host code and
# compatibility tests, but are not published in the production model manifest.
_MODEL_HIDDEN_TASK_TOOLS = frozenset({
    "intent_list",
    "intent_get",
    "intent_update_notes",
    "intent_propose_link",
    "intent_propose_close",
})


def _model_visible_tool_schemas(gateway: ToolGateway) -> tuple[Mapping[str, Any], ...]:
    return tuple(
        schema
        for schema in gateway.schemas()
        if str(schema.get("name", "")) not in _MODEL_HIDDEN_TASK_TOOLS
    )


@dataclass(frozen=True)
class AndroidProductionConfig:
    """Non-secret, reproducible configuration for one Android host process."""

    db_path: Path
    dotenv_path: Path = Path(".env")
    primary_session_id: str = "android_primary_session_v1"
    deployment_id: str = "default"
    serial: str = "emulator-5554"
    adb: str = ""
    harness_authority: str = "com.dynamicworld.harness.provider"
    calendar_authority: str = "com.dynamicworld.calendar.provider"
    hotel_authority: str = "com.dynamicworld.hotelbooking.provider"
    core_cursor_id: str = "production-core-events-v1"
    # Safety/lease heartbeat. Android callbacks normally wake the runner before
    # this timeout; it is not the primary event transport.
    poll_interval_seconds: float = 30.0
    stream_ttl_ms: int = 900_000
    step_budget: int = 8
    deadline_ms: int = 120_000
    max_sessions: int = 64
    max_consecutive_error_cycles: int | None = 120
    user_start_sequence: int = 0
    world_start_sequence: int = 0
    allowed_tools: tuple[str, ...] | None = None
    allowed_gui_packages: tuple[str, ...] = ()
    app_capability_packs: tuple[str, ...] = ()
    workspace_package: str = "com.termux"
    model_trace_dir: Path | None = None

    def __post_init__(self) -> None:
        db_path = Path(self.db_path)
        dotenv_path = Path(self.dotenv_path)
        if str(db_path) == ":memory:":
            raise ValueError("production_host_requires_persistent_db")
        if not str(db_path).strip():
            raise ValueError("db_path_must_not_be_empty")
        if not self.primary_session_id.strip():
            raise ValueError("primary_session_id_must_not_be_empty")
        if _DEPLOYMENT_ID.fullmatch(self.deployment_id) is None:
            raise ValueError("invalid_deployment_id")
        for name, value in (
            ("serial", self.serial),
            ("harness_authority", self.harness_authority),
            ("calendar_authority", self.calendar_authority),
            ("hotel_authority", self.hotel_authority),
            ("core_cursor_id", self.core_cursor_id),
            ("workspace_package", self.workspace_package),
        ):
            if not str(value).strip():
                raise ValueError(f"{name}_must_not_be_empty")
        if self.poll_interval_seconds < 0:
            raise ValueError("poll_interval_seconds_must_not_be_negative")
        if not 1_000 <= self.stream_ttl_ms <= 86_400_000:
            raise ValueError("stream_ttl_ms_out_of_range")
        if self.step_budget < 1:
            raise ValueError("step_budget_must_be_positive")
        if self.deadline_ms < 1:
            raise ValueError("deadline_ms_must_be_positive")
        if self.max_sessions < 1:
            raise ValueError("max_sessions_must_be_positive")
        if (
            self.max_consecutive_error_cycles is not None
            and self.max_consecutive_error_cycles < 1
        ):
            raise ValueError("max_consecutive_error_cycles_must_be_positive")
        for name, value in (
            ("user_start_sequence", self.user_start_sequence),
            ("world_start_sequence", self.world_start_sequence),
        ):
            if isinstance(value, bool) or not isinstance(value, int) or value != 0:
                raise ValueError(f"{name}_must_be_zero")
        if self.allowed_tools is not None:
            normalized = tuple(dict.fromkeys(str(item).strip() for item in self.allowed_tools))
            if not normalized or any(not item for item in normalized):
                raise ValueError("allowed_tools_must_not_be_empty")
            object.__setattr__(self, "allowed_tools", normalized)
        allowed_gui_packages = tuple(dict.fromkeys(
            str(item).strip() for item in self.allowed_gui_packages
        ))
        if any(not item for item in allowed_gui_packages):
            raise ValueError("allowed_gui_packages_must_not_be_empty")
        object.__setattr__(self, "allowed_gui_packages", allowed_gui_packages)
        packs = tuple(dict.fromkeys(str(item).strip().lower() for item in self.app_capability_packs))
        if any(not item for item in packs):
            raise ValueError("app_capability_packs_must_not_be_empty")
        unsupported_packs = set(packs) - {"calendar", "hotel"}
        if unsupported_packs:
            raise ValueError(
                "unsupported_app_capability_packs:" + ",".join(sorted(unsupported_packs))
            )
        object.__setattr__(self, "app_capability_packs", packs)
        object.__setattr__(self, "db_path", db_path)
        object.__setattr__(self, "dotenv_path", dotenv_path)
        if self.model_trace_dir is not None:
            model_trace_dir = Path(self.model_trace_dir)
            if not str(model_trace_dir).strip():
                raise ValueError("model_trace_dir_must_not_be_empty")
            object.__setattr__(self, "model_trace_dir", model_trace_dir)

    @property
    def world_client_id(self) -> str:
        return f"osnativeworld.production.{self.deployment_id}.world.v1"

    @property
    def user_client_id(self) -> str:
        return f"osnativeworld.production.{self.deployment_id}.user.v1"

    @classmethod
    def from_json(cls, path: str | Path) -> "AndroidProductionConfig":
        config_path = Path(path).resolve()
        raw = json.loads(config_path.read_text(encoding="utf-8"))
        if not isinstance(raw, Mapping):
            raise ValueError("production_config_must_be_an_object")
        allowed_fields = set(cls.__dataclass_fields__)
        unknown = set(raw) - allowed_fields
        if unknown:
            raise ValueError(
                "unknown_production_config_fields:" + ",".join(sorted(unknown))
            )
        values = dict(raw)
        if "db_path" not in values:
            raise ValueError("production_config_requires_db_path")
        for field_name in ("db_path", "dotenv_path", "model_trace_dir"):
            if field_name not in values:
                continue
            if values[field_name] is None:
                continue
            candidate = Path(str(values[field_name]))
            if not candidate.is_absolute():
                candidate = config_path.parent / candidate
            values[field_name] = candidate.resolve()
        if "allowed_tools" in values and values["allowed_tools"] is not None:
            if not isinstance(values["allowed_tools"], list):
                raise ValueError("allowed_tools_must_be_an_array")
            values["allowed_tools"] = tuple(values["allowed_tools"])
        if "allowed_gui_packages" in values:
            if not isinstance(values["allowed_gui_packages"], list):
                raise ValueError("allowed_gui_packages_must_be_an_array")
            values["allowed_gui_packages"] = tuple(values["allowed_gui_packages"])
        if "app_capability_packs" in values:
            if not isinstance(values["app_capability_packs"], list):
                raise ValueError("app_capability_packs_must_be_an_array")
            values["app_capability_packs"] = tuple(values["app_capability_packs"])
        return cls(**values)


@dataclass
class QuestionDismissalRecoveryPump:
    """Retry a small, explicit number of committed native-dismiss outbox rows."""

    ingress: SessionIngress
    limit: int = 4

    def __post_init__(self) -> None:
        if (
            isinstance(self.limit, bool)
            or not isinstance(self.limit, int)
            or not 1 <= self.limit <= 1_000
        ):
            raise ValueError(
                "question_dismissal_pump_limit_must_be_between_1_and_1000"
            )

    def process_once(self) -> object | None:
        results = self.ingress.recover_pending_question_dismissals(limit=self.limit)
        return results or None


@dataclass
class HotelOutboxRecoveryPump:
    """Autonomously retry committed Hotel effects without a model tool call."""

    bridge: AndroidHotelBridge

    def process_once(self) -> object | None:
        result = self.bridge.recover_outbox(timeout_seconds=10.0)
        if not isinstance(result, Mapping) or result.get("ok") is not True:
            detail = (
                result.get("error", "unknown")
                if isinstance(result, Mapping)
                else "invalid_response"
            )
            raise RuntimeError(f"hotel_outbox_recovery_failed:{detail}")
        dispatched = result.get("dispatched_count")
        pending = result.get("pending_count")
        for name, value in (("dispatched_count", dispatched), ("pending_count", pending)):
            if isinstance(value, bool) or not isinstance(value, int) or value < 0:
                raise RuntimeError(f"hotel_outbox_recovery_invalid_{name}")
        return result if dispatched or pending else None


def _register_real_tools(
    gateway: ToolGateway,
    *,
    system: AndroidSystemBridge,
    android: AndroidOSBridge,
    calendar: AndroidCalendarBridge | None = None,
    hotel: AndroidHotelBridge | None = None,
) -> None:
    register_intent_tools(gateway)
    register_system_tools(gateway, system)
    register_native_os_tools(gateway, system)
    register_android_os_tools(gateway, android)
    register_device_workspace_tools(gateway, android)
    register_document_tools(gateway, system)
    register_event_history_tools(gateway)
    register_profile_tools(gateway)
    register_notification_tools(
        gateway,
        system,
        app_registry=(
            getattr(android, "app_registry", None)
            or AndroidAppRegistry.from_catalog()
        ),
    )
    register_user_tools(gateway, notifier=system, asker=system)
    if calendar is not None:
        register_calendar_tools(gateway, calendar)
    if hotel is not None:
        register_hotel_tools(gateway, hotel)


def _validated_reset_status(result: Mapping[str, Any]) -> tuple[str, int]:
    if not isinstance(result, Mapping) or result.get("ok") is not True:
        detail = (
            result.get("error", "unknown")
            if isinstance(result, Mapping)
            else "invalid_response"
        )
        raise RuntimeError(f"android_reset_status_failed:{detail}")
    generation = result.get("reset_generation")
    epoch = result.get("reset_epoch")
    if not isinstance(generation, str) or not generation.strip():
        raise RuntimeError("android_reset_status_invalid_generation")
    if isinstance(epoch, bool) or not isinstance(epoch, int) or epoch < 1:
        raise RuntimeError("android_reset_status_invalid_epoch")
    return generation.strip(), epoch


def _validated_capability_status(
    capability_name: str,
    authority: str,
    result: Mapping[str, Any],
) -> dict[str, str]:
    if not isinstance(result, Mapping) or result.get("ok") is not True:
        detail = (
            result.get("error", "unknown")
            if isinstance(result, Mapping)
            else "invalid_response"
        )
        raise RuntimeError(
            f"android_capability_status_failed:{capability_name}:{detail}"
        )
    episode_id = result.get("episode_id")
    if not isinstance(episode_id, str) or not episode_id.strip():
        raise RuntimeError(
            f"android_capability_status_invalid_episode:{capability_name}"
        )
    return {
        "capability_name": capability_name,
        "authority": authority,
        "episode_id": episode_id.strip(),
    }


def _validated_stream_registration(
    stream_name: str,
    client_id: str,
    result: Mapping[str, Any],
) -> dict[str, Any]:
    if not isinstance(result, Mapping) or result.get("ok") is not True:
        detail = (
            result.get("error", "unknown")
            if isinstance(result, Mapping)
            else "invalid_response"
        )
        raise RuntimeError(f"android_stream_registration_failed:{stream_name}:{detail}")
    provider_session_id = result.get("session_id")
    if not isinstance(provider_session_id, str) or not provider_session_id.strip():
        raise RuntimeError(f"android_stream_registration_invalid_session:{stream_name}")

    def integer(name: str, *, minimum: int) -> int:
        value = result.get(name)
        if isinstance(value, bool) or not isinstance(value, int) or value < minimum:
            raise RuntimeError(
                f"android_stream_registration_invalid_{name}:{stream_name}"
            )
        return value

    protocol_version = integer("protocol_version", minimum=1)
    if protocol_version != 1:
        raise RuntimeError(
            f"android_stream_registration_unsupported_protocol:{stream_name}"
        )
    ack_through = integer("ack_through", minimum=0)
    delivered_through = integer("delivered_through", minimum=0)
    if delivered_through < ack_through:
        raise RuntimeError(
            f"android_stream_registration_delivered_before_ack:{stream_name}"
        )
    resumed = result.get("resumed")
    if not isinstance(resumed, bool):
        raise RuntimeError(f"android_stream_registration_invalid_resumed:{stream_name}")
    return {
        "stream_name": stream_name,
        "client_id": client_id,
        "provider_session_id": provider_session_id.strip(),
        "protocol_version": protocol_version,
        "ack_through": ack_through,
        "delivered_through": delivered_through,
        "resumed": resumed,
    }


def build_android_production_runner(
    config: AndroidProductionConfig,
    *,
    model_config: ModelConfig | None = None,
    budget_ledger: Any | None = None,
    task_time_provider: Callable[[], Mapping[str, Any]] | None = None,
) -> ProductionHostRunner:
    """Assemble the real ADB/model host without mock transports."""

    process_lease = AndroidHostProcessLease.acquire(
        deployment_id=config.deployment_id,
        serial=config.serial,
        harness_authority=config.harness_authority,
    )
    store: IntentStore | None = None
    try:
        config.db_path.parent.mkdir(parents=True, exist_ok=True)
        effective_model = model_config or ModelConfig.from_env(
            dotenv_path=config.dotenv_path,
        )
        store = IntentStore(config.db_path)
        return _assemble_android_production_runner(
            config,
            effective_model,
            store,
            process_lease,
            budget_ledger=budget_ledger,
            task_time_provider=task_time_provider,
        )
    except BaseException:
        if store is not None:
            store.close()
        process_lease.close()
        raise


def _assemble_android_production_runner(
    config: AndroidProductionConfig,
    effective_model: ModelConfig,
    store: IntentStore,
    process_lease: AndroidHostProcessLease,
    *,
    budget_ledger: Any | None = None,
    task_time_provider: Callable[[], Mapping[str, Any]] | None = None,
) -> ProductionHostRunner:
    # This stable session is intentionally empty until the Activity commits a
    # NEW instruction. It is therefore neither scheduled nor a world fanout
    # target before a real delegation exists.
    store.create_session(
        config.primary_session_id,
        metadata={"ingress": "android.instruction_activity"},
    )
    system = AndroidSystemBridge(
        serial=config.serial,
        adb=config.adb,
        authority=config.harness_authority,
    )
    android = AndroidOSBridge(
        serial=config.serial,
        adb=config.adb,
        artifact_dir=config.db_path.parent / "artifacts",
        allowed_gui_packages=config.allowed_gui_packages,
        workspace_package=config.workspace_package,
    )
    public_app_directory = (
        getattr(android, "app_registry", None)
        or AndroidAppRegistry.from_catalog()
    ).for_profile_packages(config.allowed_gui_packages).public_directory()
    calendar = (
        AndroidCalendarBridge(
            serial=config.serial,
            adb=config.adb,
            authority=config.calendar_authority,
        )
        if "calendar" in config.app_capability_packs
        else None
    )
    hotel = (
        AndroidHotelBridge(
            serial=config.serial,
            adb=config.adb,
            authority=config.hotel_authority,
        )
        if "hotel" in config.app_capability_packs
        else None
    )
    world_stream = AndroidEventStream(
        serial=config.serial,
        adb=config.adb,
        authority=config.harness_authority,
        max_events=1,
        ttl_ms=config.stream_ttl_ms,
    )
    user_stream = AndroidUserMessageStream(
        serial=config.serial,
        adb=config.adb,
        authority=config.harness_authority,
        max_messages=1,
        ttl_ms=config.stream_ttl_ms,
    )
    activation_wake = AndroidActivationWakeStream(
        serial=config.serial,
        adb=config.adb,
        authority=config.harness_authority,
    )
    session_ingress = SessionIngress(
        store,
        question_dismisser=system,
        auto_dismissal_recovery_limit=0,
    )
    user_ingress = AndroidUserMessageIngress(
        None,
        session_ingress,
        user_stream,
        instruction_session_id=config.primary_session_id,
        dismissal_recovery_limit=0,
    )
    dismissal_pump = QuestionDismissalRecoveryPump(session_ingress, limit=4)
    hotel_outbox_pump = HotelOutboxRecoveryPump(hotel) if hotel is not None else None

    def android_user_backlog_empty() -> bool:
        """Fail closed while any already-queued user control row is unacked."""

        drained = user_stream.drain(max_messages=1)
        if not isinstance(drained, Mapping) or drained.get("ok") is not True:
            detail = (
                drained.get("error", "unknown")
                if isinstance(drained, Mapping)
                else "invalid_response"
            )
            if detail == "unknown_session":
                raise AndroidTransportEpochLost(
                    "user_backlog_gate_failed:unknown_session"
                )
            raise RuntimeError(f"user_backlog_gate_failed:{detail}")
        messages = drained.get("messages", [])
        if not isinstance(messages, list) or len(messages) > 1:
            raise RuntimeError("user_backlog_gate_returned_invalid_messages")
        return not messages

    task_check_pump = TaskCheckPump(store, ready=android_user_backlog_empty)
    task_horizon_pump = TaskHorizonPump(store, ready=android_user_backlog_empty)

    allowed = set(config.allowed_tools) if config.allowed_tools is not None else None

    def make_gateway(session_id: str, *, restricted: bool = True) -> ToolGateway:
        gateway = ToolGateway(
            store,
            session_id=session_id,
            allowed_tools=allowed if restricted else None,
        )
        _register_real_tools(
            gateway,
            system=system,
            android=android,
            calendar=calendar,
            hotel=hotel,
        )
        return gateway

    # Reject configuration typos instead of silently hiding an unknown tool.
    probe = make_gateway(config.primary_session_id, restricted=False)
    supported_tools = {str(schema["name"]) for schema in probe.schemas()}
    if allowed is not None:
        unknown_tools = allowed - supported_tools
        if unknown_tools:
            raise ValueError(
                "unknown_allowed_tools:" + ",".join(sorted(unknown_tools))
            )

    def registration_factory(session_id: str) -> SchedulerRegistration:
        # Recovery is a host safety path, not a model capability. Give it the
        # one internal capability it needs so a previously reserved user_ask
        # can always be reconciled after restart, even when the deployment's
        # model-visible allowlist intentionally excludes user_ask.
        model_gateway = make_gateway(session_id)
        recovery_gateway = ToolGateway(
            store,
            session_id=session_id,
            allowed_tools={"user_ask"},
        )
        _register_real_tools(
            recovery_gateway,
            system=system,
            android=android,
            calendar=calendar,
            hotel=hotel,
        )
        builder = ActivationBuilder(
            store,
            tool_schemas=_model_visible_tool_schemas(model_gateway),
        )
        core_stream = IntentStoreEventStream(
            store,
            session_id=session_id,
            cursor_id=config.core_cursor_id,
            max_events=1,
        )
        orchestrator = ActivationOrchestrator(
            store,
            session_id,
            builder,
            core_stream,
            question_recovery=recovery_gateway,
        )

        def runtime_factory() -> OSNativeModelRuntime:
            # A new gateway, transport, model adapter, and structured loop are
            # constructed for every activation. No hidden history survives.
            runtime_kwargs: dict[str, Any] = {
                "step_budget": config.step_budget,
                "deadline_ms": config.deadline_ms,
                "screenshot_artifact_roots": (android.artifact_dir,),
                "trace_dir": config.model_trace_dir,
                "public_app_directory": public_app_directory,
            }
            if budget_ledger is not None:
                runtime_kwargs["budget_ledger"] = budget_ledger
            if task_time_provider is not None:
                runtime_kwargs["task_time_provider"] = task_time_provider
            return OSNativeModelRuntime(
                make_gateway(session_id),
                effective_model,
                **runtime_kwargs,
            )

        runtime_factory.step_budget = config.step_budget  # type: ignore[attr-defined]
        runtime_factory.deadline_ms = config.deadline_ms  # type: ignore[attr-defined]
        return SchedulerRegistration(
            session_id,
            orchestrator,
            runtime_factory,  # type: ignore[arg-type]
            max_events=1,
        )

    def sessions_for_world_event(occurred_at: int) -> list[str]:
        session_ids = store.list_active_session_ids_at(occurred_at)
        if len(session_ids) > config.max_sessions:
            raise RuntimeError("production_session_limit_exceeded")
        return session_ids

    device_ingress = AndroidDeviceEventIngress(
        store,
        sessions_for_world_event,
        world_stream,
        app_registry=(
            getattr(android, "app_registry", None)
            or AndroidAppRegistry.from_catalog()
        ),
    )
    ordered_ingress = OrderedAndroidIngressCoordinator(
        store,
        user_ingress,
        device_ingress,
        user_stream,
        world_stream,
    )

    def acquire_android_transport_epoch() -> Mapping[str, Any]:
        """Register both global streams, then atomically bind their epoch.

        The two reset-status reads close the remote race around the sequential
        provider calls.  A crash after either remote registration but before
        the SQLite bind is recoverable only while both provider cursors remain
        at ack=delivered=0; ``IntentStore`` enforces that boundary.
        """

        reset_before = _validated_reset_status(world_stream.reset_status())
        user_receipt = _validated_stream_registration(
            "android_user_messages",
            config.user_client_id,
            user_stream.register(
                client_id=config.user_client_id,
                max_messages=1,
                ttl_ms=config.stream_ttl_ms,
                start_sequence=0,
            ),
        )
        world_receipt = _validated_stream_registration(
            "android_world_events",
            config.world_client_id,
            world_stream.register(
                client_id=config.world_client_id,
                max_events=1,
                ttl_ms=config.stream_ttl_ms,
                start_sequence=0,
            ),
        )
        reset_after = _validated_reset_status(world_stream.reset_status())
        if reset_after != reset_before:
            raise RuntimeError("android_provider_reset_during_transport_handshake")
        generation, epoch = reset_after
        bindings = store.bind_android_transport_handshake((
            user_receipt | {
                "reset_generation": generation,
                "reset_epoch": epoch,
            },
            world_receipt | {
                "reset_generation": generation,
                "reset_epoch": epoch,
            },
        ))
        return {
            "ok": True,
            "reset_generation": generation,
            "reset_epoch": epoch,
            "bindings": bindings,
        }

    def acquire_android_activation_wake() -> Mapping[str, Any]:
        """Bind the callback socket to the already-validated durable epoch."""

        receipt = activation_wake.acquire()
        world_binding = store.get_android_transport_binding("android_world_events")
        if (
            receipt.get("reset_generation") != world_binding["reset_generation"]
            or receipt.get("reset_epoch") != world_binding["reset_epoch"]
        ):
            raise AndroidTransportEpochLost(
                "activation_wake_epoch_does_not_match_durable_stream"
            )
        return receipt

    def acquire_android_capability_epochs() -> Mapping[str, Any]:
        """Bind Core to exact opt-in App-capability database episodes.

        Every subsequent typed capability request carries the bound episode;
        Providers reject it during reset or after an App database replacement.
        This prevents a pending Core operation from replaying into a different
        benchmark world after only one side has been reset.
        """

        capabilities: list[tuple[str, str, Any]] = []
        if calendar is not None:
            capabilities.append(("calendar", config.calendar_authority, calendar))
        if hotel is not None:
            capabilities.append(("hotel", config.hotel_authority, hotel))
        if not capabilities:
            raise RuntimeError("android_capability_epoch_requested_without_pack")

        def read_all() -> tuple[dict[str, str], ...]:
            return tuple(
                _validated_capability_status(name, authority, bridge.reset_status())
                for name, authority, bridge in capabilities
            )

        first = read_all()
        second = read_all()
        if first != second:
            raise RuntimeError("android_capability_reset_during_epoch_handshake")
        bindings = store.bind_android_capability_epochs(second)
        if calendar is not None:
            calendar.expected_episode_id = bindings["calendar"]["episode_id"]
        if hotel is not None:
            hotel.expected_episode_id = bindings["hotel"]["episode_id"]
        return {"ok": True, "bindings": bindings}

    ingress_pumps = []
    if hotel_outbox_pump is not None:
        ingress_pumps.append(
            HostIngressPump("android_hotel_outbox_recovery", hotel_outbox_pump)
        )
    ingress_pumps.extend((
        HostIngressPump("android_question_dismissals", dismissal_pump),
        HostIngressPump("android_ordered_ingress", ordered_ingress),
        HostIngressPump("core_task_horizons", task_horizon_pump),
        HostIngressPump("core_task_checks", task_check_pump),
        HostIngressPump(
            "android_question_dismissals_after_ingress",
            dismissal_pump,
        ),
    ))
    stream_registrations = []
    if config.app_capability_packs:
        stream_registrations.append(HostStreamRegistration(
            "android_capability_epochs",
            acquire_android_capability_epochs,
        ))
    stream_registrations.append(HostStreamRegistration(
        "android_transport_epoch",
        acquire_android_transport_epoch,
    ))
    stream_registrations.append(HostStreamRegistration(
        "android_activation_wake",
        acquire_android_activation_wake,
    ))

    return ProductionHostRunner(
        store=store,
        session_ids_provider=lambda: store.list_runnable_session_ids(
            cursor_id=config.core_cursor_id,
        ),
        registration_factory=registration_factory,
        # One composite pump freezes a Provider-owned user watermark for each
        # delivered world row. It advances bounded user work to that watermark
        # before world fanout/ACK, including across process restart.
        # User control remains ahead of Core time/event work in the list above;
        # an optional Hotel recovery pump exists only when that App capability
        # pack is explicitly enabled.
        ingress_pumps=tuple(ingress_pumps),
        stream_registrations=tuple(stream_registrations),
        poll_interval_seconds=config.poll_interval_seconds,
        max_sessions=config.max_sessions,
        max_consecutive_error_cycles=config.max_consecutive_error_cycles,
        owned_resources=(process_lease, activation_wake),
        activation_gate=android_user_backlog_empty,
        wake_source=activation_wake,
        model_tool_schemas=_model_visible_tool_schemas(
            make_gateway(config.primary_session_id)
        ),
    )


def _report_json(report: HostRunnerReport) -> str:
    return json.dumps(asdict(report), ensure_ascii=False, sort_keys=True)


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Run the persistent OSNativeWorld Android host loop.",
    )
    parser.add_argument("--config", required=True, help="Path to host JSON config")
    parser.add_argument(
        "--max-cycles",
        type=int,
        default=None,
        help="Optional finite cycle bound for smoke tests; omit for daemon mode",
    )
    args = parser.parse_args(argv)
    config = AndroidProductionConfig.from_json(args.config)
    runner = build_android_production_runner(config)

    previous_handlers: dict[int, Any] = {}

    def request_stop(_signum: int, _frame: object) -> None:
        runner.stop()

    for signum in (signal.SIGINT, signal.SIGTERM):
        previous_handlers[signum] = signal.getsignal(signum)
        signal.signal(signum, request_stop)
    try:
        report = runner.run(max_cycles=args.max_cycles)
        print(_report_json(report), flush=True)
        return 1 if report.error_count else 0
    finally:
        for signum, handler in previous_handlers.items():
            signal.signal(signum, handler)
        runner.close()


if __name__ == "__main__":
    raise SystemExit(main())

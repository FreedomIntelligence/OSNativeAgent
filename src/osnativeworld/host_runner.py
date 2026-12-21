"""Bounded, restart-safe host runner for the OS-native agent.

This module coordinates durable ingress and per-session activation.  It owns no
model conversation state: every activation is delegated to
``ProactiveScheduler``, which constructs a fresh runtime from its registered
factory.  Android cursor registration and Core SQLite state survive process
restarts under stable public identities.
"""

from __future__ import annotations

import threading
from dataclasses import dataclass
from typing import Any, Callable, Mapping, Protocol, Sequence

from .android_transport import AndroidTransportEpochLost
from .core.intent_store import IntentStore
from .core.scheduler import (
    ProactiveScheduler,
    SchedulerRegistration,
)


class IngressProcessor(Protocol):
    def process_once(self) -> object | None: ...


class OwnedHostResource(Protocol):
    def close(self) -> None: ...


class HostWakeSource(Protocol):
    def wait(self, timeout_seconds: float, stop_event: threading.Event) -> bool: ...

    def interrupt(self) -> None: ...


RegistrationFactory = Callable[[str], SchedulerRegistration]
SessionIdsProvider = Callable[[], Sequence[str]]
Waiter = Callable[[float], None]
ActivationGate = Callable[[], bool]


@dataclass(frozen=True)
class HostIngressPump:
    name: str
    processor: IngressProcessor

    def __post_init__(self) -> None:
        if not self.name.strip():
            raise ValueError("ingress_pump_name_must_not_be_empty")
        if not callable(getattr(self.processor, "process_once", None)):
            raise TypeError("ingress processor must define process_once()")


@dataclass(frozen=True)
class HostStreamRegistration:
    """One stable remote cursor registration performed at runner startup."""

    name: str
    acquire: Callable[[], Mapping[str, Any]]

    def __post_init__(self) -> None:
        if not self.name.strip():
            raise ValueError("stream_registration_name_must_not_be_empty")
        if not callable(self.acquire):
            raise TypeError("stream registration acquire must be callable")


@dataclass(frozen=True)
class HostRunnerFailure:
    cycle: int
    phase: str
    error_type: str
    message: str
    session_id: str | None = None


@dataclass(frozen=True)
class HostRunnerReport:
    cycles: int
    ingress_polls: int
    ingress_items: int
    activation_polls: int
    activations: int
    idle_activation_polls: int
    error_count: int
    last_errors: tuple[HostRunnerFailure, ...]
    registered_sessions: tuple[str, ...]
    stopped: bool
    terminal_reason: str


class ProductionHostRunner:
    """Single-process production host boundary with explicit finite work units.

    One host cycle performs at most one item from each ingress pump and at most
    one activation for each registered session.  The scheduler is otherwise
    configured with a zero poll interval; this runner owns the interruptible
    wait so ``stop()`` provides clean shutdown without abandoning an active
    activation. Production assembly additionally owns a local process lease for
    the deployment/device/provider tuple; the Core activation lease remains the
    final per-session guard inside that single host.

    Remote streams are deliberately *not* unregistered on close.  Their stable
    client IDs and provider-owned ACK cursors are the restart contract; deleting
    them during a normal shutdown would turn a restart into a lossy new client.
    """

    def __init__(
        self,
        *,
        store: IntentStore,
        session_ids_provider: SessionIdsProvider,
        registration_factory: RegistrationFactory,
        ingress_pumps: Sequence[HostIngressPump] = (),
        stream_registrations: Sequence[HostStreamRegistration] = (),
        poll_interval_seconds: float = 0.5,
        max_sessions: int = 64,
        max_consecutive_error_cycles: int | None = None,
        max_error_history: int = 32,
        require_question_recovery: bool = True,
        waiter: Waiter | None = None,
        close_store: bool = True,
        owned_resources: Sequence[OwnedHostResource] = (),
        activation_gate: ActivationGate | None = None,
        wake_source: HostWakeSource | None = None,
        model_tool_schemas: Sequence[Mapping[str, Any]] = (),
    ) -> None:
        if poll_interval_seconds < 0:
            raise ValueError("poll_interval_seconds_must_not_be_negative")
        if max_sessions < 1:
            raise ValueError("max_sessions_must_be_positive")
        if (
            max_consecutive_error_cycles is not None
            and max_consecutive_error_cycles < 1
        ):
            raise ValueError("max_consecutive_error_cycles_must_be_positive")
        if max_error_history < 1:
            raise ValueError("max_error_history_must_be_positive")
        if not callable(session_ids_provider):
            raise TypeError("session_ids_provider must be callable")
        if not callable(registration_factory):
            raise TypeError("registration_factory must be callable")
        if activation_gate is not None and not callable(activation_gate):
            raise TypeError("activation_gate must be callable")
        if any(not callable(getattr(resource, "close", None)) for resource in owned_resources):
            raise TypeError("owned host resources must define close()")

        pump_names = [pump.name for pump in ingress_pumps]
        if len(set(pump_names)) != len(pump_names):
            raise ValueError("duplicate_ingress_pump_name")
        registration_names = [item.name for item in stream_registrations]
        if len(set(registration_names)) != len(registration_names):
            raise ValueError("duplicate_stream_registration_name")

        self.store = store
        self._session_ids_provider = session_ids_provider
        self._registration_factory = registration_factory
        self._ingress_pumps = tuple(ingress_pumps)
        self._stream_registrations = tuple(stream_registrations)
        self._poll_interval_seconds = float(poll_interval_seconds)
        self._max_sessions = int(max_sessions)
        self._max_consecutive_error_cycles = max_consecutive_error_cycles
        self._max_error_history = int(max_error_history)
        self._require_question_recovery = bool(require_question_recovery)
        self._waiter = waiter
        self._close_store = close_store
        self._owned_resources = tuple(owned_resources)
        self._activation_gate = activation_gate
        self._wake_source = wake_source
        self.model_tool_schemas = tuple(dict(item) for item in model_tool_schemas)
        self._scheduler = ProactiveScheduler(poll_interval_seconds=0)
        self._started = False
        self._closed = False
        self._stop_event = threading.Event()
        self._run_lock = threading.Lock()

    @property
    def registered_sessions(self) -> tuple[str, ...]:
        return self._scheduler.session_ids

    @property
    def is_running(self) -> bool:
        return self._run_lock.locked()

    def start(self) -> None:
        """Acquire or resume every configured stable Android cursor."""

        if self._closed:
            raise RuntimeError("host_runner_closed")
        if self._started:
            return
        for registration in self._stream_registrations:
            result = registration.acquire()
            if not isinstance(result, Mapping) or result.get("ok") is not True:
                detail = (
                    result.get("error", "unknown")
                    if isinstance(result, Mapping)
                    else "invalid_response"
                )
                raise RuntimeError(
                    f"stream_registration_failed:{registration.name}:{detail}"
                )
        self._refresh_registrations()
        self._started = True

    def stop(self) -> None:
        """Request shutdown after the currently bounded activation returns."""

        self._stop_event.set()
        self._scheduler.stop()
        if self._wake_source is not None:
            self._wake_source.interrupt()

    def close(self) -> None:
        """Close local Core state after the run loop has stopped."""

        if self._closed:
            return
        self.stop()
        if self.is_running:
            raise RuntimeError("host_runner_still_running")
        failures: list[BaseException] = []
        try:
            if self._close_store:
                self.store.close()
        except BaseException as exc:
            failures.append(exc)
        for resource in reversed(self._owned_resources):
            try:
                resource.close()
            except BaseException as exc:
                failures.append(exc)
        self._closed = True
        if failures:
            raise failures[0]

    def __enter__(self) -> "ProductionHostRunner":
        self.start()
        return self

    def __exit__(self, _type, _value, _traceback) -> None:
        self.close()

    def run(self, *, max_cycles: int | None = None) -> HostRunnerReport:
        """Run until a signal calls ``stop`` or the optional cycle bound ends."""

        if max_cycles is not None and max_cycles < 0:
            raise ValueError("max_cycles_must_not_be_negative")
        if self._closed:
            raise RuntimeError("host_runner_closed")
        if not self._run_lock.acquire(blocking=False):
            raise RuntimeError("host_runner_already_running")

        cycles = ingress_polls = ingress_items = 0
        activation_polls = activations = idle_activation_polls = 0
        error_count = consecutive_error_cycles = 0
        failures: list[HostRunnerFailure] = []
        terminal_reason = "cycle_limit" if max_cycles == 0 else "running"
        try:
            if max_cycles == 0:
                return self._report(
                    cycles,
                    ingress_polls,
                    ingress_items,
                    activation_polls,
                    activations,
                    idle_activation_polls,
                    error_count,
                    failures,
                    terminal_reason,
                )
            self.start()
            while not self._stop_event.is_set() and (
                max_cycles is None or cycles < max_cycles
            ):
                cycles += 1
                cycle_failed = False
                fatal_ingress_error = False
                for pump in self._ingress_pumps:
                    if self._stop_event.is_set():
                        break
                    ingress_polls += 1
                    try:
                        if pump.processor.process_once() is not None:
                            ingress_items += 1
                    except AndroidTransportEpochLost as exc:
                        cycle_failed = True
                        fatal_ingress_error = True
                        error_count += 1
                        terminal_reason = "fatal_ingress_error"
                        self._remember_failure(
                            failures,
                            HostRunnerFailure(
                                cycles,
                                f"ingress:{pump.name}",
                                type(exc).__name__,
                                str(exc),
                            ),
                        )
                        break
                    except Exception as exc:
                        cycle_failed = True
                        error_count += 1
                        self._remember_failure(
                            failures,
                            HostRunnerFailure(
                                cycles,
                                f"ingress:{pump.name}",
                                type(exc).__name__,
                                str(exc),
                            ),
                        )

                # The provider cursor no longer belongs to the Core-bound epoch.
                # Do not run another pump or activate already-persisted work in a
                # replacement Android world; startup reconciliation must decide
                # whether this Core database can ever bind that epoch again.
                if fatal_ingress_error:
                    break

                activation_ready = True
                if not self._stop_event.is_set() and self._activation_gate is not None:
                    try:
                        activation_ready = self._activation_gate()
                        if not isinstance(activation_ready, bool):
                            raise TypeError("activation_gate_must_return_bool")
                    except AndroidTransportEpochLost as exc:
                        cycle_failed = True
                        fatal_ingress_error = True
                        error_count += 1
                        terminal_reason = "fatal_ingress_error"
                        self._remember_failure(
                            failures,
                            HostRunnerFailure(
                                cycles,
                                "activation_gate",
                                type(exc).__name__,
                                str(exc),
                            ),
                        )
                    except Exception as exc:
                        activation_ready = False
                        cycle_failed = True
                        error_count += 1
                        self._remember_failure(
                            failures,
                            HostRunnerFailure(
                                cycles,
                                "activation_gate",
                                type(exc).__name__,
                                str(exc),
                            ),
                        )

                if fatal_ingress_error:
                    break

                if not self._stop_event.is_set() and activation_ready:
                    try:
                        self._refresh_registrations()
                    except Exception as exc:
                        cycle_failed = True
                        error_count += 1
                        self._remember_failure(
                            failures,
                            HostRunnerFailure(
                                cycles,
                                "session_refresh",
                                type(exc).__name__,
                                str(exc),
                            ),
                        )
                    else:
                        scheduled = self._scheduler.run(max_cycles=1)
                        activation_polls += scheduled.polls
                        activations += scheduled.activations
                        idle_activation_polls += scheduled.idle_polls
                        for failure in scheduled.last_errors:
                            cycle_failed = True
                            error_count += 1
                            self._remember_failure(
                                failures,
                                HostRunnerFailure(
                                    cycles,
                                    "activation",
                                    failure.error_type,
                                    failure.message,
                                    failure.session_id,
                                ),
                            )

                consecutive_error_cycles = (
                    consecutive_error_cycles + 1 if cycle_failed else 0
                )
                if (
                    self._max_consecutive_error_cycles is not None
                    and consecutive_error_cycles
                    >= self._max_consecutive_error_cycles
                ):
                    terminal_reason = "consecutive_error_limit"
                    break
                if self._stop_event.is_set():
                    terminal_reason = "stop_requested"
                    break
                if max_cycles is not None and cycles >= max_cycles:
                    terminal_reason = "cycle_limit"
                    break
                self._wait_for_next_cycle()
            else:
                terminal_reason = (
                    "stop_requested" if self._stop_event.is_set() else "cycle_limit"
                )
        finally:
            self._run_lock.release()

        return self._report(
            cycles,
            ingress_polls,
            ingress_items,
            activation_polls,
            activations,
            idle_activation_polls,
            error_count,
            failures,
            terminal_reason,
        )

    def wait_for_wakeup(self, timeout_seconds: float) -> bool:
        """Wait for an external edge without performing an ingress drain."""

        if timeout_seconds < 0:
            raise ValueError("timeout_seconds_must_not_be_negative")
        if self._closed:
            raise RuntimeError("host_runner_closed")
        if not self._started:
            self.start()
        if self._stop_event.is_set():
            return False
        if self._wake_source is not None:
            return self._wake_source.wait(timeout_seconds, self._stop_event)
        return self._stop_event.wait(timeout_seconds)

    def _refresh_registrations(self) -> None:
        raw_session_ids = self._session_ids_provider()
        if isinstance(raw_session_ids, (str, bytes)):
            raise ValueError("session_ids_provider_must_return_a_sequence")
        session_ids = tuple(
            dict.fromkeys(str(item).strip() for item in raw_session_ids)
        )
        if any(not session_id for session_id in session_ids):
            raise ValueError("session_id_must_not_be_empty")
        if len(session_ids) > self._max_sessions:
            raise RuntimeError("production_session_limit_exceeded")
        desired = set(session_ids)
        registered = set(self._scheduler.session_ids)
        for session_id in session_ids:
            if session_id in registered:
                continue
            registration = self._registration_factory(session_id)
            if registration.session_id != session_id:
                raise ValueError("registration_factory_session_mismatch")
            if (
                self._require_question_recovery
                and getattr(registration.orchestrator, "question_recovery", None) is None
            ):
                raise ValueError("production_registration_requires_question_recovery")
            self._scheduler.register(registration)
            registered.add(session_id)
        for session_id in tuple(self._scheduler.session_ids):
            if session_id not in desired:
                self._scheduler.unregister(session_id)

    def _wait_for_next_cycle(self) -> None:
        if self._poll_interval_seconds <= 0:
            return
        if self._wake_source is not None:
            self._wake_source.wait(
                self._poll_interval_seconds,
                self._stop_event,
            )
        elif self._waiter is not None:
            self._waiter(self._poll_interval_seconds)
        else:
            self._stop_event.wait(self._poll_interval_seconds)

    def _remember_failure(
        self,
        failures: list[HostRunnerFailure],
        failure: HostRunnerFailure,
    ) -> None:
        failures.append(failure)
        if len(failures) > self._max_error_history:
            del failures[:-self._max_error_history]

    def _report(
        self,
        cycles: int,
        ingress_polls: int,
        ingress_items: int,
        activation_polls: int,
        activations: int,
        idle_activation_polls: int,
        error_count: int,
        failures: list[HostRunnerFailure],
        terminal_reason: str,
    ) -> HostRunnerReport:
        return HostRunnerReport(
            cycles,
            ingress_polls,
            ingress_items,
            activation_polls,
            activations,
            idle_activation_polls,
            error_count,
            tuple(failures),
            self._scheduler.session_ids,
            self._stop_event.is_set(),
            terminal_reason,
        )

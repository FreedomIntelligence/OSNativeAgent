from __future__ import annotations

import threading
from dataclasses import dataclass
from typing import Callable, Protocol

from .orchestrator import RuntimeLike
from .types import RunResult


class ActivationProcessor(Protocol):
    """The narrow scheduler-facing side of ActivationOrchestrator."""

    session_id: str

    def process_once(
        self,
        runtime: RuntimeLike,
        *,
        max_events: int = 1,
        current_time: int | None = None,
    ) -> RunResult | None: ...


class RuntimeFactory(Protocol):
    step_budget: int
    deadline_ms: int

    def __call__(self) -> RuntimeLike: ...
BenchmarkClock = Callable[[], int]
Waiter = Callable[[float], None]


@dataclass(frozen=True)
class SchedulerRegistration:
    """Explicit, reconstructable configuration for one durable session stream.

    A factory is used instead of retaining a conversational runtime. Each
    activation receives a fresh runtime whose only durable input is the
    ActivationSnapshot reconstructed by the orchestrator.
    """

    session_id: str
    orchestrator: ActivationProcessor
    runtime_factory: RuntimeFactory
    max_events: int = 1

    def __post_init__(self) -> None:
        if not self.session_id:
            raise ValueError("session_id must not be empty")
        if self.orchestrator.session_id != self.session_id:
            raise ValueError("orchestrator_session_mismatch")
        if not callable(self.runtime_factory):
            raise TypeError("runtime_factory must be callable")
        if not hasattr(self.runtime_factory, "step_budget"):
            raise ValueError("runtime_factory must declare step_budget")
        if not hasattr(self.runtime_factory, "deadline_ms"):
            raise ValueError("runtime_factory must declare deadline_ms")
        if int(self.runtime_factory.step_budget) <= 0:
            raise ValueError("runtime_factory step_budget must be positive")
        if int(self.runtime_factory.deadline_ms) <= 0:
            raise ValueError("runtime_factory deadline_ms must be positive")
        if self.max_events != 1:
            raise ValueError("one_event_per_activation_required")


@dataclass(frozen=True)
class SchedulerFailure:
    session_id: str
    cycle: int
    error_type: str
    message: str


@dataclass(frozen=True)
class SchedulerReport:
    cycles: int
    polls: int
    activations: int
    idle_polls: int
    error_count: int
    last_errors: tuple[SchedulerFailure, ...]
    stopped: bool


class _FreshRuntime:
    """Create a runtime for exactly one activation.

    The scheduler passes this adapter to the orchestrator for one bounded
    activation.  Do not retain a provider/model object across calls: durable
    Core state is the continuation boundary, not hidden runtime state.
    """

    def __init__(self, factory: RuntimeFactory):
        self._factory = factory
        self.step_budget = int(factory.step_budget)
        self.deadline_ms = int(factory.deadline_ms)

    def run(self, activation) -> RunResult:
        runtime = self._factory()
        if (
            int(getattr(runtime, "step_budget", 32)) != self.step_budget
            or int(getattr(runtime, "deadline_ms", 30_000)) != self.deadline_ms
        ):
            raise RuntimeError("runtime_factory_budget_mismatch")
        run = getattr(runtime, "run", None)
        if not callable(run):
            raise TypeError("runtime_factory must return an object with run(activation)")
        return run(activation)


class ProactiveScheduler:
    """Fair, bounded host loop over durable per-session event streams.

    The scheduler is deliberately a stateless coordinator. It does not cache
    chat history, activation snapshots, event cursors, or receipts. For each
    poll it delegates the complete drain -> activation -> run -> persist -> ack
    transaction to the registered ActivationOrchestrator.

    Scheduling is single-threaded and round-robin. Consequently each session
    can have at most one activation initiated by this scheduler at a time, and
    a busy session can consume at most one durable event per fairness cycle.
    ActivationBuilder's persisted lease remains the cross-process guard.
    """

    def __init__(
        self,
        *,
        clock: BenchmarkClock | None = None,
        poll_interval_seconds: float = 0.25,
        waiter: Waiter | None = None,
    ) -> None:
        if poll_interval_seconds < 0:
            raise ValueError("poll_interval_seconds must not be negative")
        self._clock = clock
        self._poll_interval_seconds = poll_interval_seconds
        self._waiter = waiter
        self._registrations: dict[str, SchedulerRegistration] = {}
        self._rotation = 0
        self._in_flight: set[str] = set()
        self._lock = threading.RLock()
        self._run_lock = threading.Lock()
        self._stop_event = threading.Event()

    def register(self, registration: SchedulerRegistration) -> None:
        with self._lock:
            if registration.session_id in self._registrations:
                raise ValueError(f"session already registered: {registration.session_id}")
            self._registrations[registration.session_id] = registration

    def unregister(self, session_id: str) -> SchedulerRegistration | None:
        with self._lock:
            if session_id in self._in_flight:
                raise RuntimeError(f"session has an activation in flight: {session_id}")
            return self._registrations.pop(session_id, None)

    @property
    def session_ids(self) -> tuple[str, ...]:
        with self._lock:
            return tuple(self._registrations)

    @property
    def is_running(self) -> bool:
        return self._run_lock.locked()

    def stop(self) -> None:
        """Request a bounded shutdown; the current activation is not cancelled."""

        self._stop_event.set()

    def run(self, *, max_cycles: int | None = None) -> SchedulerReport:
        """Poll registrations until stop() or a full-cycle limit is reached.

        One cycle gives every registration present at cycle start at most one
        poll, with the first session rotated each cycle. Session-local failures
        are counted and left unacked by the orchestrator, then other sessions
        continue. ``max_cycles=0`` is a valid no-op used by bounded tests.
        """

        if max_cycles is not None and max_cycles < 0:
            raise ValueError("max_cycles must not be negative")
        if not self._run_lock.acquire(blocking=False):
            raise RuntimeError("scheduler_already_running")

        cycles = polls = activations = idle_polls = error_count = 0
        last_errors: dict[str, SchedulerFailure] = {}
        try:
            while not self._stop_event.is_set() and (max_cycles is None or cycles < max_cycles):
                cycles += 1
                registrations = self._next_cycle_registrations()
                for registration in registrations:
                    if self._stop_event.is_set():
                        break
                    if not self._is_current_registration(registration):
                        continue
                    polls += 1
                    began = False
                    try:
                        self._begin_session(registration.session_id)
                        began = True
                        current_time = self._clock() if self._clock is not None else None
                        result = registration.orchestrator.process_once(
                            _FreshRuntime(registration.runtime_factory),
                            max_events=registration.max_events,
                            current_time=current_time,
                        )
                        if result is None:
                            idle_polls += 1
                        else:
                            activations += 1
                    except Exception as exc:
                        error_count += 1
                        last_errors[registration.session_id] = SchedulerFailure(
                            registration.session_id,
                            cycles,
                            type(exc).__name__,
                            str(exc),
                        )
                    finally:
                        if began:
                            self._end_session(registration.session_id)

                if self._stop_event.is_set() or (max_cycles is not None and cycles >= max_cycles):
                    break
                self._wait_for_next_cycle()
        finally:
            self._run_lock.release()

        return SchedulerReport(
            cycles,
            polls,
            activations,
            idle_polls,
            error_count,
            tuple(last_errors.values()),
            self._stop_event.is_set(),
        )

    def _next_cycle_registrations(self) -> tuple[SchedulerRegistration, ...]:
        with self._lock:
            registrations = tuple(self._registrations.values())
            if not registrations:
                self._rotation = 0
                return ()
            start = self._rotation % len(registrations)
            self._rotation = (start + 1) % len(registrations)
            return registrations[start:] + registrations[:start]

    def _is_current_registration(self, registration: SchedulerRegistration) -> bool:
        with self._lock:
            return self._registrations.get(registration.session_id) is registration

    def _begin_session(self, session_id: str) -> None:
        with self._lock:
            if session_id in self._in_flight:
                raise RuntimeError(f"session already has an activation in flight: {session_id}")
            self._in_flight.add(session_id)

    def _end_session(self, session_id: str) -> None:
        with self._lock:
            self._in_flight.discard(session_id)

    def _wait_for_next_cycle(self) -> None:
        if self._poll_interval_seconds <= 0:
            return
        if self._waiter is not None:
            self._waiter(self._poll_interval_seconds)
        else:
            self._stop_event.wait(self._poll_interval_seconds)

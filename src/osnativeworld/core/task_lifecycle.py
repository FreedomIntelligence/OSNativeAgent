from __future__ import annotations

from collections.abc import Iterable
from dataclasses import dataclass
from typing import Protocol

from .intent_store import IntentStore
from .types import (
    ActivationSnapshot,
    Intent,
    IntentLifecycle,
    RunResult,
    TaskMode,
    TaskPhase,
)


@dataclass(frozen=True)
class InitialTaskVerification:
    """Trusted evidence that one frozen task's initial outcome was verified."""

    intent_id: str
    expected_directive_version: int
    verified_effect_refs: tuple[str, ...] = ()

    def __post_init__(self) -> None:
        intent_id = str(self.intent_id).strip()
        if not intent_id:
            raise ValueError("initial_verification_intent_id_must_not_be_empty")
        if (
            isinstance(self.expected_directive_version, bool)
            or not isinstance(self.expected_directive_version, int)
            or self.expected_directive_version < 0
        ):
            raise ValueError("invalid_initial_verification_directive_version")
        if isinstance(self.verified_effect_refs, (str, bytes)):
            raise ValueError("verified_effect_refs_must_be_a_sequence")
        refs = tuple(
            dict.fromkeys(str(ref).strip() for ref in self.verified_effect_refs)
        )
        if any(not ref for ref in refs):
            raise ValueError("invalid_verified_effect_refs")
        object.__setattr__(self, "intent_id", intent_id)
        object.__setattr__(self, "verified_effect_refs", refs)


class InitialResultVerifier(Protocol):
    """Verifies goal-level outcomes from a validated, durable run result.

    The orchestrator invokes this only for ``RunStatus.SUCCEEDED`` after the
    result has crossed the runtime barrier and has been persisted. Returning no
    verification is valid and leaves every task in its current lifecycle.
    """

    def verify_initial_result(
        self,
        activation: ActivationSnapshot,
        result: RunResult,
    ) -> Iterable[InitialTaskVerification]: ...


@dataclass
class TaskLifecycleGovernor:
    """Applies verifier claims through the durable task lifecycle CAS."""

    store: IntentStore
    session_id: str

    @staticmethod
    def _is_already_applied(
        frozen: Intent,
        live: Intent,
        verification: InitialTaskVerification,
    ) -> bool:
        if live.directive_version != verification.expected_directive_version:
            return False
        if not set(verification.verified_effect_refs).issubset(
            live.verified_effect_refs
        ):
            return False
        if frozen.mode == TaskMode.ONE_SHOT:
            return (
                live.lifecycle == IntentLifecycle.CLOSED
                and live.phase == TaskPhase.FULFILLING
                and live.closure_reason == "completed"
            )
        return (
            live.lifecycle == IntentLifecycle.WATCHING
            and live.phase == TaskPhase.STEWARDING
            and live.closure_reason is None
        )

    def apply_initial_verifications(
        self,
        activation: ActivationSnapshot,
        verifications: Iterable[InitialTaskVerification],
    ) -> tuple[Intent, ...]:
        """Apply verified initial outcomes, safely replaying an earlier apply.

        A claim is eligible only when its task was OPEN/FULFILLING in the
        immutable activation and its directive version exactly matches that
        snapshot. This prevents a verifier for an old instruction from
        advancing a task modified while the activation was running.
        """

        if activation.session_id != self.session_id:
            raise ValueError("lifecycle_governor_session_mismatch")
        claims = tuple(verifications)
        if not all(isinstance(item, InitialTaskVerification) for item in claims):
            raise TypeError("invalid_initial_task_verification")
        claim_ids = tuple(item.intent_id for item in claims)
        if len(set(claim_ids)) != len(claim_ids):
            raise ValueError("duplicate_initial_task_verification")

        frozen_by_id = {task.intent_id: task for task in activation.intents}
        eligible: list[tuple[Intent, InitialTaskVerification]] = []
        for claim in claims:
            frozen = frozen_by_id.get(claim.intent_id)
            if frozen is None:
                raise ValueError("verified_task_not_in_activation")
            if (
                frozen.lifecycle != IntentLifecycle.OPEN
                or frozen.phase != TaskPhase.FULFILLING
            ):
                raise ValueError("verified_task_not_initially_fulfilling")
            if frozen.directive_version != claim.expected_directive_version:
                raise RuntimeError("verification_directive_version_mismatch")
            eligible.append((frozen, claim))

        preflight: list[tuple[InitialTaskVerification, Intent | None]] = []
        for frozen, claim in eligible:
            live = self.store.get_intent(claim.intent_id)
            if self._is_already_applied(frozen, live, claim):
                preflight.append((claim, live))
                continue
            if (
                live.lifecycle != IntentLifecycle.OPEN
                or live.phase != TaskPhase.FULFILLING
                or live.directive_version != claim.expected_directive_version
            ):
                raise RuntimeError("initial_task_verification_conflict")
            preflight.append((claim, None))

        governed: list[Intent] = []
        for claim, already_applied in preflight:
            if already_applied is not None:
                governed.append(already_applied)
                continue
            governed.append(
                self.store.mark_initial_result_verified(
                    claim.intent_id,
                    session_id=self.session_id,
                    expected_lifecycle=IntentLifecycle.OPEN,
                    expected_directive_version=claim.expected_directive_version,
                    verified_effect_refs=claim.verified_effect_refs,
                )
            )
        return tuple(governed)

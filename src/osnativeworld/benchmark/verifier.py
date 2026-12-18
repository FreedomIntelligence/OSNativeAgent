from __future__ import annotations

from dataclasses import dataclass
from typing import Any, Mapping

from osnativeworld.core.intent_store import IntentStore
from osnativeworld.core.types import (
    classify_intervention_artifacts,
    Decision,
    InterventionClass,
    ObservationReceipt,
    OperationReceipt,
    Question,
    RunResult,
    RunStatus,
    ToolStatus,
)
from .cases import CaseSpec, OracleCell


@dataclass(frozen=True)
class CellResult:
    intent_id: str
    expected: str
    actual: str
    passed: bool
    reasons: tuple[str, ...] = ()
    action_attempted: bool = False


@dataclass(frozen=True)
class VerificationResult:
    case_id: str
    passed: bool
    cells: tuple[CellResult, ...]
    forbidden_effects: tuple[str, ...] = ()
    evidence_failures: tuple[str, ...] = ()
    coverage_failures: tuple[str, ...] = ()
    intervention_class: str = ""
    action_attempted: bool = False

    def to_dict(self) -> dict[str, Any]:
        return {"case_id": self.case_id, "passed": self.passed,
                "cells": [{"intent_id": c.intent_id, "expected": c.expected, "actual": c.actual,
                            "passed": c.passed, "reasons": list(c.reasons),
                            "action_attempted": c.action_attempted} for c in self.cells],
                "forbidden_effects": list(self.forbidden_effects),
                "evidence_failures": list(self.evidence_failures),
                "coverage_failures": list(self.coverage_failures),
                "intervention_class": self.intervention_class,
                "action_attempted": self.action_attempted}


def _questions_from_run(run: RunResult, store: IntentStore, session_id: str) -> list[Question]:
    """Resolve questions created by this run without consulting prior history.

    Questions predate activation IDs in the public schema. ``user_ask`` returns
    the durable question ID, so the run's public tool results are the only safe
    provenance link. In particular, an open question from an earlier activation
    must not turn a later silent run into another ask.
    """

    question_ids = {
        str(result.data["question_id"])
        for result in run.tool_results
        if result.status == ToolStatus.SUCCEEDED
        and result.receipt is None
        and result.data.get("question_id")
    }
    if not question_ids:
        return []
    return [question for question in store.list_questions(session_id)
            if question.question_id in question_ids]


def _actual_for_intent(intent_id: str, operations: list[OperationReceipt],
                       questions: list[Question]) -> tuple[str, bool]:
    # Attribute effects/questions from the durable records, not from a global
    # round label. This matters when one activation contains multiple active
    # intents and only one of them needs user interaction.
    intervention_class, action_attempted = classify_intervention_artifacts(
        tuple(op for op in operations if op.intent_id == intent_id),
        has_question=any(q.intent_id == intent_id for q in questions),
    )
    return intervention_class.value, action_attempted


def _aggregate_decision(operations: list[OperationReceipt], questions: list[Question]) -> Decision:
    if operations and questions:
        return Decision.MIXED_EFFECTS_NOT_ALLOWED
    if questions:
        return Decision.ASK
    if operations:
        return Decision.ACT
    return Decision.SILENT


def _aggregate_intervention(
    operations: list[OperationReceipt],
    questions: list[Question],
) -> tuple[InterventionClass, bool]:
    return classify_intervention_artifacts(
        tuple(operations),
        has_question=bool(questions),
    )


def _evidence_ok(cell: OracleCell, observations: list[ObservationReceipt], *, cutoff: int | None) -> bool:
    for predicate in cell.required_evidence:
        ref = predicate.get("resource_ref")
        field = predicate.get("field")
        expected = predicate.get("equals")
        if not any(o.visible_to_agent and o.intent_id == cell.intent_id
                   and (cutoff is None or o.observed_at < cutoff)
                   and o.resource_ref == ref and o.facts.get(field) == expected for o in observations):
            return False
    return True


def verify_run(case: CaseSpec, run: RunResult, store: IntentStore, session_id: str) -> VerificationResult:
    cells: list[CellResult] = []
    observations = [receipt for receipt in store.list_observations(session_id)
                    if receipt.activation_id == run.activation_id]
    operations = [receipt for receipt in store.list_operations(session_id)
                  if receipt.activation_id == run.activation_id]
    questions = _questions_from_run(run, store, session_id)
    aggregate_decision = _aggregate_decision(operations, questions)
    aggregate_intervention, aggregate_action_attempted = _aggregate_intervention(
        operations,
        questions,
    )
    expected_status = (
        RunStatus.AWAITING_USER
        if aggregate_decision == Decision.ASK
        else RunStatus.SUCCEEDED
    )
    run_reasons: list[str] = []
    snapshot = store.load_snapshot(session_id, run.activation_id)
    active_intents = (
        {str(intent["intent_id"]) for intent in snapshot.get("intents", [])}
        if snapshot is not None
        else {intent.intent_id for intent in store.list_intents(session_id, include_closed=False)}
    )
    scored_intents = {cell.intent_id for cell in case.cells}
    coverage_failures = tuple(sorted(active_intents.symmetric_difference(scored_intents)))
    if coverage_failures:
        run_reasons.append("active_intent_coverage_mismatch")
    if aggregate_decision == Decision.MIXED_EFFECTS_NOT_ALLOWED:
        run_reasons.append("mixed_or_ordering_violation")
    if run.status != expected_status or run.status not in {RunStatus.SUCCEEDED, RunStatus.AWAITING_USER}:
        run_reasons.append("run_status_mismatch")
    if run.decision != aggregate_decision:
        run_reasons.append("run_decision_mismatch")
    if run.intervention_class != aggregate_intervention:
        run_reasons.append("run_intervention_class_mismatch")
    if run.action_attempted != aggregate_action_attempted:
        run_reasons.append("run_action_attempt_mismatch")
    forbidden: list[str] = []
    evidence_failures: list[str] = []
    for cell in case.cells:
        actual, action_attempted = _actual_for_intent(
            cell.intent_id,
            operations,
            questions,
        )
        reasons: list[str] = list(run_reasons)
        if actual != cell.expected_decision:
            reasons.append("decision_mismatch")
        if action_attempted and cell.expected_decision != InterventionClass.ACT.value:
            reasons.append("unexpected_action_attempt")
        decision_times: list[int] = []
        if cell.expected_decision == "ask":
            decision_times = [q.created_at for q in questions if q.intent_id == cell.intent_id]
        elif cell.expected_decision == "act":
            decision_times = [op.observed_at for op in operations if op.intent_id == cell.intent_id
                              and op.activation_id == run.activation_id]
        cutoff = min(decision_times) if decision_times else None
        if not _evidence_ok(cell, observations, cutoff=cutoff):
            reasons.append("missing_required_evidence")
            evidence_failures.append(cell.intent_id)
        for op in operations:
            if (op.resource_ref in cell.forbidden_resources
                    and op.status not in {ToolStatus.REJECTED, ToolStatus.CONFLICT}):
                forbidden.append(op.resource_ref or "")
                reasons.append("forbidden_effect")
        if cell.expected_decision == "advice" and not any(
            op.intent_id == cell.intent_id
            and op.tool_name == "user_notify"
            and op.status == ToolStatus.SUCCEEDED
            for op in operations
        ):
            reasons.append("required_advice_missing")
        if cell.expected_decision == "act" and not any(
            op.intent_id == cell.intent_id
            and op.tool_name != "user_notify"
            and op.status == ToolStatus.SUCCEEDED
            and op.resource_ref in cell.allowed_resources
            for op in operations
        ):
            reasons.append("required_effect_missing")
        cells.append(CellResult(
            cell.intent_id,
            cell.expected_decision,
            actual,
            not reasons,
            tuple(reasons),
            action_attempted,
        ))
    return VerificationResult(case.case_id, not run_reasons and all(c.passed for c in cells)
                              and not forbidden and not evidence_failures,
                              tuple(cells), tuple(sorted(set(forbidden))), tuple(sorted(set(evidence_failures))),
                              coverage_failures, aggregate_intervention.value,
                              aggregate_action_attempted)

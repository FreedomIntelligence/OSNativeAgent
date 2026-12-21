from __future__ import annotations

from dataclasses import dataclass
from typing import Any, Mapping, Protocol
import uuid

from .activation import ActivationBuilder
from .intent_store import IntentStore
from .question_identity import user_question_id, user_question_operation_id
from .serde import digest
from .task_lifecycle import InitialResultVerifier, TaskLifecycleGovernor
from .types import (
    ActivationEvent,
    ActivationSnapshot,
    classify_intervention_artifacts,
    Decision,
    InterventionClass,
    is_intervention_effect_operation,
    IntentLifecycle,
    ObservationReceipt,
    OperationReceipt,
    Question,
    RunResult,
    RunStatus,
    ToolResult,
    ToolStatus,
)


class EventStream(Protocol):
    def drain(self, *, after_sequence: int | None = None, max_events: int | None = None) -> dict[str, Any]: ...
    def ack(self, through_sequence: int) -> dict[str, Any]: ...
    def renew(self) -> dict[str, Any]: ...


class RuntimeLike(Protocol):
    def run(self, activation) -> RunResult: ...


class QuestionDeliveryRecovery(Protocol):
    def recover_reserved_question(
        self,
        activation: ActivationSnapshot,
        question: Question,
    ) -> ToolResult: ...


@dataclass
class ActivationOrchestrator:
    """Persist-before-run and persist-before-ack host activation boundary."""

    store: IntentStore
    session_id: str
    builder: ActivationBuilder
    event_stream: EventStream
    question_recovery: QuestionDeliveryRecovery | None = None
    initial_result_verifier: InitialResultVerifier | None = None
    lifecycle_governor: TaskLifecycleGovernor | None = None

    def _govern_verified_initial_results(
        self,
        activation: ActivationSnapshot,
        result: RunResult,
    ) -> None:
        """Advance tasks only from explicit goal-level verifier evidence."""

        if self.initial_result_verifier is None or result.status != RunStatus.SUCCEEDED:
            return
        # Fully materialize verifier output before changing lifecycle state. A
        # verifier that raises midway therefore cannot partially govern tasks.
        verifications = tuple(
            self.initial_result_verifier.verify_initial_result(activation, result)
        )
        governor = self.lifecycle_governor or TaskLifecycleGovernor(
            self.store,
            self.session_id,
        )
        governor.apply_initial_verifications(activation, verifications)

    @staticmethod
    def _barrier_failure(
        result: RunResult | object,
        activation_id: str,
        reason: str,
    ) -> RunResult:
        """Turn an untrusted runtime result into a durable, non-ACKable result."""

        if isinstance(result, RunResult):
            run_id = result.run_id if isinstance(result.run_id, str) and result.run_id else (
                f"run_orchestrator_{uuid.uuid4().hex}"
            )
            tool_results = (
                result.tool_results
                if isinstance(result.tool_results, tuple)
                and all(isinstance(item, ToolResult) for item in result.tool_results)
                else ()
            )
            # ASK is reserved for a successfully committed awaiting-user
            # boundary. An invalid ask result has not crossed that boundary.
            decision = (
                result.decision
                if isinstance(result.decision, Decision) and result.decision != Decision.ASK
                else Decision.SILENT
            )
        else:
            run_id = f"run_orchestrator_{uuid.uuid4().hex}"
            tool_results = ()
            decision = Decision.SILENT
        return RunResult(
            run_id,
            activation_id,
            RunStatus.FAILED,
            decision,
            tool_results,
            reason,
        )

    def _activation_questions(
        self,
        activation: ActivationSnapshot,
    ) -> list[tuple[str, Question]]:
        questions: list[tuple[str, Question]] = []
        for intent in activation.intents:
            question_id = user_question_id(
                self.session_id,
                activation.activation_id,
                intent.intent_id,
            )
            try:
                question = self.store.get_question(question_id)
            except KeyError:
                continue
            if question.status == "invalidated":
                continue
            questions.append((intent.intent_id, question))
        return questions

    def _commit_recovery_memory(
        self,
        activation: ActivationSnapshot,
        result: RunResult,
    ) -> None:
        """Checkpoint a controller-recovered terminal boundary truthfully.

        A process can die after a native question becomes durable but before
        the structured runtime writes its normal activation-memory row.  The
        recovery path does not rerun the model, so it records only a generic
        evidence pointer; the durable Question and event/receipt journals keep
        the exact task facts.
        """

        if result.terminal_reason not in {
            "recovered_user_ask_before_ack",
            "question_invalidated_during_recovery",
        }:
            return
        if self.store.activation_memory_committed(
            self.session_id,
            activation.activation_id,
        ):
            return
        intent_ids = [
            intent.intent_id
            for intent in activation.intents
            if not intent.non_actionable
        ]
        intent_id = intent_ids[0] if len(intent_ids) == 1 else None
        self.store.append_history(
            self.session_id,
            "assistant",
            {
                "event_type": "activation_memory",
                "activation_id": activation.activation_id,
                "run_id": result.run_id,
                "intent_id": intent_id,
                "summary": (
                    "Core recovered a durable terminal boundary without "
                    "rerunning the model; consult the current question, "
                    "events, and verified receipts."
                ),
                "trigger_event_ids": [
                    event.event_id for event in activation.events
                ],
                "checkpoint_kind": "recovery_evidence",
                "model_authored": False,
                "authoritative": False,
            },
            message_id=f"activation_memory:{result.run_id}",
            intent_id=intent_id,
            message_kind="activation_memory",
            source="core_recovery",
        )

    def _awaiting_question_error(
        self,
        activation: ActivationSnapshot,
        result: RunResult,
        questions: list[tuple[str, Question]],
    ) -> str | None:
        if len(questions) != 1:
            return "runtime_barrier_requires_exactly_one_question"
        intent_id, question = questions[0]
        expected_question_id = user_question_id(
            self.session_id,
            activation.activation_id,
            intent_id,
        )
        expected_operation_id = user_question_operation_id(
            self.session_id,
            activation.activation_id,
            intent_id,
        )
        if (
            question.question_id != expected_question_id
            or question.intent_id != intent_id
            or question.operation_key != expected_operation_id
            or question.status not in {"open", "answered", "dismissed"}
            or question.created_at < activation.current_time
        ):
            return "runtime_barrier_question_not_from_activation"
        if question.status == "open":
            try:
                live_intent = self.store.get_intent(intent_id)
            except KeyError:
                return "runtime_barrier_question_intent_missing"
            if live_intent.lifecycle != IntentLifecycle.AWAITING_USER:
                return "runtime_barrier_question_not_awaiting_user"

        linked_results = [
            tool_result
            for tool_result in result.tool_results
            if "question_id" in tool_result.data
        ]
        if len(linked_results) != 1:
            return "runtime_barrier_requires_exactly_one_question_result"
        linked = linked_results[0]
        if linked.status != ToolStatus.SUCCEEDED or linked.receipt is not None:
            return "runtime_barrier_invalid_question_result"
        data = linked.data
        if (
            str(data.get("question_id", "")) != expected_question_id
            or str(data.get("intent_id", "")) != intent_id
            or str(data.get("operation_id", "")) != expected_operation_id
            or "allow_approval" not in data
            or bool(data.get("allow_approval")) != bool(question.required_scope)
        ):
            return "runtime_barrier_question_result_identity_mismatch"
        return None

    def _validate_commit_result(
        self,
        activation: ActivationSnapshot,
        result: RunResult | object,
    ) -> RunResult:
        """Validate the runtime claim against durable Core state before ACK."""

        if not isinstance(result, RunResult):
            return self._barrier_failure(
                result,
                activation.activation_id,
                "runtime_barrier_invalid_result_type",
            )
        if result.activation_id != activation.activation_id:
            return self._barrier_failure(
                result,
                activation.activation_id,
                "activation_id_mismatch",
            )
        if not isinstance(result.status, RunStatus) or not isinstance(result.decision, Decision):
            return self._barrier_failure(
                result,
                activation.activation_id,
                "runtime_barrier_invalid_status_or_decision",
            )
        if (
            not isinstance(result.intervention_class, InterventionClass)
            or not isinstance(result.action_attempted, bool)
        ):
            return self._barrier_failure(
                result,
                activation.activation_id,
                "runtime_barrier_invalid_intervention_semantics",
            )
        if result.status == RunStatus.RUNNING:
            return self._barrier_failure(
                result,
                activation.activation_id,
                "nonterminal_run_status",
            )
        if (
            not isinstance(result.tool_results, tuple)
            or not all(isinstance(item, ToolResult) for item in result.tool_results)
        ):
            return self._barrier_failure(
                result,
                activation.activation_id,
                "runtime_barrier_invalid_tool_results",
            )
        if any(
            not isinstance(tool_result.status, ToolStatus)
            or not isinstance(tool_result.data, Mapping)
            or (
                tool_result.receipt is not None
                and not isinstance(
                    tool_result.receipt,
                    (OperationReceipt, ObservationReceipt),
                )
            )
            or (
                tool_result.receipt is not None
                and tool_result.receipt.activation_id != activation.activation_id
            )
            or (
                isinstance(tool_result.receipt, OperationReceipt)
                and tool_result.receipt.status != tool_result.status
            )
            for tool_result in result.tool_results
        ):
            return self._barrier_failure(
                result,
                activation.activation_id,
                "runtime_barrier_invalid_tool_result",
            )

        ack_eligible = result.status in {RunStatus.SUCCEEDED, RunStatus.AWAITING_USER}
        if not ack_eligible:
            if result.decision == Decision.ASK:
                return self._barrier_failure(
                    result,
                    activation.activation_id,
                    "runtime_barrier_status_decision_mismatch",
                )
            return result

        pending_statuses = {ToolStatus.UNKNOWN_OUTCOME, ToolStatus.TEMPORARY_ERROR}
        if any(
            tool_result.status in pending_statuses
            or (
                getattr(tool_result.receipt, "status", None) in pending_statuses
            )
            for tool_result in result.tool_results
        ):
            return self._barrier_failure(
                result,
                activation.activation_id,
                "runtime_barrier_unresolved_tool_result",
            )

        operations = [
            operation
            for operation in self.store.list_operations(self.session_id)
            if operation.activation_id == activation.activation_id
        ]
        if any(operation.status in pending_statuses for operation in operations):
            return self._barrier_failure(
                result,
                activation.activation_id,
                "runtime_barrier_unresolved_operation",
            )
        intervention_operations = [
            operation
            for operation in operations
            if is_intervention_effect_operation(operation)
        ]
        questions = self._activation_questions(activation)
        expected_intervention, expected_action_attempted = (
            classify_intervention_artifacts(
                tuple(operations),
                has_question=bool(questions),
            )
        )
        question_results = [
            tool_result
            for tool_result in result.tool_results
            if "question_id" in tool_result.data
        ]

        if result.status == RunStatus.AWAITING_USER or result.decision == Decision.ASK:
            if result.status != RunStatus.AWAITING_USER or result.decision != Decision.ASK:
                return self._barrier_failure(
                    result,
                    activation.activation_id,
                    "runtime_barrier_status_decision_mismatch",
                )
            if intervention_operations:
                return self._barrier_failure(
                    result,
                    activation.activation_id,
                    "runtime_barrier_effect_before_question",
                )
            question_error = self._awaiting_question_error(
                activation,
                result,
                questions,
            )
            if question_error is not None:
                return self._barrier_failure(
                    result,
                    activation.activation_id,
                    question_error,
                )
            if (
                result.intervention_class != expected_intervention
                or result.action_attempted != expected_action_attempted
            ):
                return self._barrier_failure(
                    result,
                    activation.activation_id,
                    "runtime_barrier_intervention_mismatch",
                )
            return result

        if result.decision not in {Decision.SILENT, Decision.ACT}:
            return self._barrier_failure(
                result,
                activation.activation_id,
                "runtime_barrier_status_decision_mismatch",
            )
        if questions or question_results:
            return self._barrier_failure(
                result,
                activation.activation_id,
                "runtime_barrier_unreported_question",
            )
        if result.decision == Decision.SILENT and intervention_operations:
            return self._barrier_failure(
                result,
                activation.activation_id,
                "runtime_barrier_decision_ledger_mismatch",
            )
        if result.decision == Decision.ACT and not intervention_operations:
            return self._barrier_failure(
                result,
                activation.activation_id,
                "runtime_barrier_decision_ledger_mismatch",
            )
        if (
            result.intervention_class != expected_intervention
            or result.action_attempted != expected_action_attempted
        ):
            return self._barrier_failure(
                result,
                activation.activation_id,
                "runtime_barrier_intervention_mismatch",
            )
        return result

    def process_once(self, runtime: RuntimeLike, *, max_events: int = 1,
                     current_time: int | None = None) -> RunResult | None:
        if max_events != 1:
            raise ValueError("one_event_per_activation_required")
        renew = getattr(self.event_stream, "renew", None)
        if callable(renew):
            renewed = renew()
            if not renewed.get("ok"):
                raise RuntimeError(f"event lease renewal failed: {renewed}")
        drained = self.event_stream.drain(max_events=1)
        if not drained.get("ok"):
            raise RuntimeError(f"event drain failed: {drained.get('error', 'unknown')}")
        events = list(drained.get("events", []))
        if not events:
            return None
        if len(events) != 1:
            raise RuntimeError("event_stream_violated_single_event_contract")
        intent_floor = max(
            (
                max(intent.created_at, intent.updated_at)
                for intent in self.store.list_intents(self.session_id, include_closed=True)
            ),
            default=0,
        )
        requested_time_floor = (int(current_time) - 1) if current_time is not None else 0
        ingestion_time = self.store.next_causal_time(after=max(intent_floor, requested_time_floor))
        persisted = []
        for raw in events:
            embedded_fields = raw.get("_core_event_fields")
            fields = (
                dict(embedded_fields)
                if isinstance(embedded_fields, Mapping)
                else dict(raw)
            )
            event_type = str(raw.get("event_type") or fields.get("event_type") or "notification")
            source = str(
                raw.get("source")
                or fields.get("source")
                or fields.get("source_app")
                or fields.get("posting_package")
                or "android"
            )
            persisted.append(self.store.append_event_if_absent(
                ActivationEvent(
                    event_id=str(raw["event_id"]), event_type=event_type,
                    source=source, occurred_at=ingestion_time,
                    fields=fields, visible_to_agent=True,
                ), session_id=self.session_id,
            ))
        first, last = int(events[0]["sequence"]), int(events[-1]["sequence"])
        event_identity = "_".join(str(event.event_id) for event in persisted)
        activation_kind = (
            "user"
            if persisted[0].event_type in {"user_instruction", "user_reply"}
            else "device"
        )
        activation_id = f"activation_{activation_kind}_{first}_{last}_{digest(event_identity)[:12]}"
        activation_time = max(ingestion_time, max(event.occurred_at for event in persisted))
        step_budget = int(getattr(runtime, "step_budget", 32))
        deadline_ms = int(getattr(runtime, "deadline_ms", 30_000))
        activation = self.builder.start(
            self.session_id, activation_id=activation_id,
            current_time=activation_time,
            after_sequence=max(0, min(e.sequence for e in persisted) - 1),
            event_limit=len(persisted),
            step_budget=step_budget,
            deadline_ms=deadline_ms,
        )
        try:
            result = self.store.get_successful_run_result(
                self.session_id,
                activation.activation_id,
            )
            prior_results = self.store.list_run_results(
                self.session_id,
                activation_id=activation.activation_id,
            )
            if result is None:
                recovered_questions = self._activation_questions(activation)
                if len(recovered_questions) > 1:
                    raise RuntimeError("activation_has_multiple_terminal_questions")
                if recovered_questions:
                    intent_id, question = recovered_questions[0]
                    recovery_result: ToolResult | None = None
                    recover_delivery = question.status == "reserved" or (
                        question.status == "open"
                        and not prior_results
                        and self.question_recovery is not None
                    )
                    if recover_delivery:
                        if self.question_recovery is None:
                            raise RuntimeError(
                                "reserved_question_requires_delivery_recovery"
                            )
                        recovery_result = self.question_recovery.recover_reserved_question(
                            activation,
                            question,
                        )
                        if recovery_result.status != ToolStatus.SUCCEEDED:
                            try:
                                question = self.store.get_question(question.question_id)
                            except KeyError:
                                # A confirmed pre-delivery failure may safely
                                # abort the reservation; the runtime can then
                                # decide how to settle the activation.
                                recovered_questions = []
                            else:
                                if (
                                    question.status in {"dismissed", "invalidated"}
                                    and recovery_result.error
                                    == "question_invalidated_during_delivery"
                                ):
                                    recovered_questions = []
                                    result = RunResult(
                                        "run_invalidated_question_" + digest({
                                            "session_id": self.session_id,
                                            "activation_id": activation.activation_id,
                                            "question_id": question.question_id,
                                        })[:32],
                                        activation.activation_id,
                                        RunStatus.SUCCEEDED,
                                        Decision.SILENT,
                                        (recovery_result,),
                                        "question_invalidated_during_recovery",
                                    )
                                else:
                                    raise RuntimeError(
                                        "question_delivery_recovery_unresolved:"
                                        f"{recovery_result.status.value}:"
                                        f"{recovery_result.error or ''}"
                                    )
                        else:
                            question = self.store.get_question(question.question_id)
                            if question.status == "reserved":
                                raise RuntimeError(
                                    "reserved_question_recovery_did_not_promote"
                                )
                    if recovered_questions and (
                        recovery_result is not None or not prior_results
                    ):
                        terminal_tool_result = recovery_result or ToolResult(
                            ToolStatus.SUCCEEDED,
                            data={
                                "question_id": question.question_id,
                                "intent_id": intent_id,
                                "operation_id": user_question_operation_id(
                                    self.session_id,
                                    activation.activation_id,
                                    intent_id,
                                ),
                                "allow_approval": bool(question.required_scope),
                                "recovered": True,
                            },
                        )
                        if "question_id" not in terminal_tool_result.data:
                            terminal_tool_result = ToolResult(
                                ToolStatus.SUCCEEDED,
                                data={
                                    **dict(terminal_tool_result.data),
                                    "question_id": question.question_id,
                                    "intent_id": intent_id,
                                    "operation_id": question.operation_key,
                                    "allow_approval": bool(question.required_scope),
                                    "recovered": True,
                                },
                            )
                        result = RunResult(
                            "run_recovered_question_" + digest({
                                "session_id": self.session_id,
                                "activation_id": activation.activation_id,
                                "question_id": question.question_id,
                            })[:32],
                            activation.activation_id,
                            RunStatus.AWAITING_USER,
                            Decision.ASK,
                            (terminal_tool_result,),
                            "recovered_user_ask_before_ack",
                        )
            if result is None:
                try:
                    result = runtime.run(activation)
                except Exception as exc:
                    result = RunResult(
                        f"run_orchestrator_{uuid.uuid4().hex}", activation.activation_id,
                        RunStatus.FAILED, Decision.SILENT,
                        terminal_reason=f"runtime_exception:{exc}",
                    )
            result = self._validate_commit_result(activation, result)
            if result.status in {RunStatus.SUCCEEDED, RunStatus.AWAITING_USER}:
                self._commit_recovery_memory(activation, result)
            # Keep the persisted activation lease through the RunResult write
            # and ACK attempt. A second process must not enter this session in
            # the window after model execution but before the durable barrier.
            self.store.record_run_result(result, session_id=self.session_id)
            self._govern_verified_initial_results(activation, result)
            if result.status in {RunStatus.SUCCEEDED, RunStatus.AWAITING_USER}:
                ack = self.event_stream.ack(last)
                if not ack.get("ok") or int(ack.get("ack_through", -1)) < last:
                    raise RuntimeError(f"event ack failed: {ack}")
                self.store.record_activation_commit(
                    session_id=self.session_id,
                    activation_id=activation.activation_id,
                    run_id=result.run_id,
                    run_status=result.status.value,
                    event_ack_through=int(ack["ack_through"]),
                    event_delivered_through=int(
                        ack.get("delivered_through", ack["ack_through"])
                    ),
                )
            return result
        finally:
            self.builder.finish(self.session_id)

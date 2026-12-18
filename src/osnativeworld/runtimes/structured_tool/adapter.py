from __future__ import annotations

import re
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable, Mapping, Protocol, Sequence, overload

from osnativeworld.core.tool_gateway import ToolGateway
from osnativeworld.core.types import (
    ActivationSnapshot,
    classify_intervention_artifacts,
    Decision,
    infer_intervention,
    is_intervention_effect_operation,
    is_intervention_effect_tool,
    OperationReceipt,
    RunResult,
    RunStatus,
    ToolCall,
    ToolStatus,
)
from .trace_io import append_activation_trace
from .redaction import normalized_secrets, redact_text, redact_value


@dataclass(frozen=True)
class ModelTurn:
    """One provider-neutral assistant turn inside an activation."""

    calls: tuple[ToolCall, ...] = ()
    assistant_text: str = ""


@dataclass
class ConversationExchange:
    """An assistant turn and the public runtime outputs that followed it."""

    turn: ModelTurn
    results: list[Mapping[str, object]] = field(default_factory=list)


class ActivationConversation(Sequence[Mapping[str, object]]):
    """Short-term transcript for exactly one activation.

    The object remains a ``Sequence`` of flattened public results so existing
    provider-neutral model adapters keep their old, simple contract.  Clients
    that support native tool calling can additionally use ``initial_results``
    and ``exchanges`` to render the standard assistant/tool message sequence.
    Nothing in this object survives into the next activation; durable task
    context continues to come from Core's activation snapshot.
    """

    def __init__(self) -> None:
        self._initial_results: list[Mapping[str, object]] = []
        self._exchanges: list[ConversationExchange] = []

    @property
    def initial_results(self) -> tuple[Mapping[str, object], ...]:
        return tuple(self._initial_results)

    @property
    def exchanges(self) -> tuple[ConversationExchange, ...]:
        return tuple(self._exchanges)

    def append_turn(self, turn: ModelTurn) -> None:
        self._exchanges.append(ConversationExchange(turn))

    def append_results(self, results: Sequence[Mapping[str, object]]) -> None:
        target = (
            self._exchanges[-1].results
            if self._exchanges
            else self._initial_results
        )
        target.extend(results)

    def _flattened(self) -> tuple[Mapping[str, object], ...]:
        return (
            *self._initial_results,
            *(
                result
                for exchange in self._exchanges
                for result in exchange.results
            ),
        )

    @overload
    def __getitem__(self, index: int) -> Mapping[str, object]: ...

    @overload
    def __getitem__(self, index: slice) -> tuple[Mapping[str, object], ...]: ...

    def __getitem__(
        self,
        index: int | slice,
    ) -> Mapping[str, object] | tuple[Mapping[str, object], ...]:
        return self._flattened()[index]

    def __len__(self) -> int:
        return len(self._initial_results) + sum(
            len(exchange.results) for exchange in self._exchanges
        )


ModelClient = Callable[[ActivationSnapshot, Sequence[Mapping[str, object]], int], ModelTurn]
PublicResultProjector = Callable[
    [ToolCall, Mapping[str, object]],
    Mapping[str, object],
]


_DEFAULT_AUTOMATIC_OBSERVATIONS: tuple[
    tuple[str, Mapping[str, object]], ...
] = (
    ("os_get_foreground_app", {}),
    ("os_get_ui_hierarchy", {"max_nodes": 200}),
    ("os_get_screenshot", {}),
)


class RuntimeBudgetLedger(Protocol):
    def record_activation(self, activation_id: str) -> None: ...
    def record_tool_calls(
        self,
        names: Sequence[str],
        *,
        automatic: bool = False,
    ) -> None: ...


class StructuredToolRuntime:
    """Minimal project-owned model/tool loop.

    A model client receives the immutable activation plus a short-term
    activation transcript; it cannot access the store or inject hidden state.
    The transcript is discarded at the activation boundary, while Core owns
    durable memory, events, authority, and receipts.
    """

    name = "structured_tool"
    version = "structured_tool.v1"

    def __init__(self, gateway: ToolGateway, model: ModelClient, *, step_budget: int = 16,
                 deadline_ms: int = 30_000, trace_dir: Path | None = None,
                 budget_ledger: RuntimeBudgetLedger | None = None,
                 automatic_observations: Sequence[
                     tuple[str, Mapping[str, object]]
                 ] | None = None,
                 public_result_projector: PublicResultProjector | None = None):
        self.gateway = gateway
        self.model = model
        self.step_budget = max(1, step_budget)
        self.deadline_ms = max(1, deadline_ms)
        self.trace_dir = Path(trace_dir) if trace_dir is not None else None
        self.budget_ledger = budget_ledger
        configured_observations = (
            _DEFAULT_AUTOMATIC_OBSERVATIONS
            if automatic_observations is None
            else automatic_observations
        )
        self.automatic_observations = tuple(
            (str(name), dict(arguments))
            for name, arguments in configured_observations
        )
        self.public_result_projector = public_result_projector

    def run(self, activation: ActivationSnapshot) -> RunResult:
        if self.budget_ledger is not None:
            self.budget_ledger.record_activation(activation.activation_id)
        expected_budgets = {
            "step_budget": self.step_budget,
            "deadline_ms": self.deadline_ms,
        }
        append_activation_trace(
            self.trace_dir,
            activation.activation_id,
            {
                "record_type": "activation_start",
                "activation": activation.to_dict(),
                "observable_decision_summary": (
                    "fresh_activation_started_with_no_hidden_conversation_state"
                ),
            },
        )
        if dict(activation.budgets) != expected_budgets:
            result = RunResult(
                f"run_budget_mismatch_{activation.activation_id}",
                activation.activation_id,
                RunStatus.FAILED,
                Decision.SILENT,
                terminal_reason="activation_runtime_budget_mismatch",
            )
            self._trace_result(result, elapsed_ms=0)
            return result
        run_id = self.gateway.start_run(activation)
        started = time.monotonic()
        conversation = ActivationConversation()
        results = []
        trace_redactions: set[str] = set()
        existing_operations = tuple(
            operation
            for operation in self.gateway.store.list_operations(
                self.gateway.session_id
            )
            if operation.activation_id == activation.activation_id
        )
        existing_intervention = any(
            is_intervention_effect_operation(operation)
            for operation in existing_operations
        )
        decision = Decision.ACT if existing_intervention else Decision.SILENT
        status = RunStatus.SUCCEEDED
        reason = "no_side_effect"
        effect_attempted = existing_intervention
        terminated = False
        yield_review_count = 0
        model_tool_call_seen = bool(existing_operations)
        try:
            initial_observation_calls = self._automatic_observation_calls(
                activation,
                phase="pre_model",
                step=0,
                result_count=0,
            )
            if initial_observation_calls:
                if self.budget_ledger is not None:
                    self.budget_ledger.record_tool_calls(
                        [call.name for call in initial_observation_calls],
                        automatic=True,
                    )
                initial_observation_results = self.gateway.invoke_batch(
                    list(initial_observation_calls)
                )
                results.extend(initial_observation_results)
                trace_redactions.update(
                    secret
                    for result in initial_observation_results
                    for secret in result.trace_redactions
                )
                initial_public_results = self._public_results(
                    initial_observation_calls,
                    initial_observation_results,
                    automatic=True,
                    observation_phase="pre_model",
                )
                conversation.append_results(initial_public_results)
                self._trace_tool_batch(
                    activation,
                    step=0,
                    calls=initial_observation_calls,
                    batch=initial_observation_results,
                    automatic=True,
                    observation_phase="pre_model",
                    trace_redactions=trace_redactions,
                )
            for step in range(self.step_budget):
                if (
                    (time.monotonic() - started) * 1000 >= self.deadline_ms
                    or self.gateway.deadline_remaining_seconds() <= 0
                ):
                    status, reason = RunStatus.FAILED, "deadline_exceeded"
                    terminated = True
                    break
                turn = self.model(activation, conversation, step)
                if (
                    (time.monotonic() - started) * 1000 >= self.deadline_ms
                    or self.gateway.deadline_remaining_seconds() <= 0
                ):
                    status, reason = RunStatus.FAILED, "deadline_exceeded"
                    terminated = True
                    break
                conversation.append_turn(turn)
                if not turn.calls:
                    review_reason: str | None = None
                    if (
                        yield_review_count == 0
                        and not model_tool_call_seen
                        and self._has_non_user_event(activation)
                    ):
                        review_reason = "verify_silence_against_new_event"
                    if (
                        review_reason is not None
                        and yield_review_count < 1
                        and step + 1 < self.step_budget
                    ):
                        yield_review_count += 1
                        instruction = (
                            "Re-check the newly delivered world/OS/App event against the active "
                            "delegation before accepting silence. If no action or targeted "
                            "verification is due, explicitly state which condition remains unmet "
                            "and return no tool. If action may be due, call the first authorized "
                            "execution or verification tool now."
                        )
                        review = {
                            "call_id": (
                                f"runtime_yield_review_{step}_{yield_review_count}"
                            ),
                            "tool_name": "runtime_yield_review",
                            "status": "attention_required",
                            "data": {
                                "reason": review_reason,
                                "instruction": instruction,
                            },
                            "error": None,
                            "automatic": True,
                            "observation_phase": "pre_yield_review",
                        }
                        conversation.append_results((review,))
                        append_activation_trace(
                            self.trace_dir,
                            activation.activation_id,
                            {
                                "record_type": "yield_review",
                                "step": step,
                                "assistant_text": redact_text(
                                    turn.assistant_text, trace_redactions
                                ),
                                "observable_decision_summary": review_reason,
                            },
                        )
                        continue
                    self._commit_terminal_memory(
                        activation,
                        turn.assistant_text,
                        run_id=run_id,
                        trace_redactions=trace_redactions,
                    )
                    if reason == "no_side_effect":
                        reason = "activation_yielded"
                    terminated = True
                    break
                model_tool_call_seen = True
                if self.budget_ledger is not None:
                    self.budget_ledger.record_tool_calls(
                        [call.name for call in turn.calls]
                    )
                # Reject a question before delivery when a prior task effect or
                # user-visible notification already occurred.  Controller-only
                # GUI navigation is deliberately excluded, so an agent may
                # inspect an App and then ask one terminal question.
                if effect_attempted and any(
                    call.name == "user_ask" for call in turn.calls
                ):
                    decision, status, reason = (
                        Decision.MIXED_EFFECTS_NOT_ALLOWED,
                        RunStatus.FAILED,
                        "effect_before_user_ask",
                    )
                    append_activation_trace(
                        self.trace_dir,
                        activation.activation_id,
                        {
                            "record_type": "runtime_policy_rejection",
                            "step": step,
                            "reason": reason,
                            "rejected_calls": [
                                call.call_id
                                for call in turn.calls
                                if call.name == "user_ask"
                            ],
                        },
                    )
                    terminated = True
                    break
                batch = self.gateway.invoke_batch(list(turn.calls))
                results.extend(batch)
                trace_redactions.update(
                    secret
                    for result in batch
                    for secret in result.trace_redactions
                )
                batch_public_results = self._public_results(turn.calls, batch)
                conversation.append_results(batch_public_results)
                self._trace_tool_batch(
                    activation,
                    step=step,
                    calls=turn.calls,
                    batch=batch,
                    trace_redactions=trace_redactions,
                )
                observation_calls = self._automatic_post_effect_observation_calls(
                    activation,
                    turn.calls,
                    batch,
                    step=step,
                    result_count=len(results),
                )
                if observation_calls:
                    if self.budget_ledger is not None:
                        self.budget_ledger.record_tool_calls(
                            [call.name for call in observation_calls],
                            automatic=True,
                        )
                    observation_batch = self.gateway.invoke_batch(
                        list(observation_calls)
                    )
                    results.extend(observation_batch)
                    trace_redactions.update(
                        secret
                        for result in observation_batch
                        for secret in result.trace_redactions
                    )
                    observation_public_results = self._public_results(
                        observation_calls,
                        observation_batch,
                        automatic=True,
                        observation_phase="post_effect",
                    )
                    conversation.append_results(observation_public_results)
                    self._trace_tool_batch(
                        activation,
                        step=step,
                        calls=observation_calls,
                        batch=observation_batch,
                        automatic=True,
                        observation_phase="post_effect",
                        trace_redactions=trace_redactions,
                    )
                if any(result.status == ToolStatus.UNKNOWN_OUTCOME for result in batch):
                    decision = Decision.ACT
                    status, reason = RunStatus.FAILED, "unresolved_unknown_outcome"
                    terminated = True
                    break
                if any(result.status == ToolStatus.TEMPORARY_ERROR for result in batch):
                    status, reason = RunStatus.FAILED, "retryable_tool_error"
                    terminated = True
                    break
                if any(r.error == "mixed_effects_not_allowed" for r in batch):
                    decision, status, reason = Decision.MIXED_EFFECTS_NOT_ALLOWED, RunStatus.FAILED, "mixed_effects_not_allowed"
                    terminated = True
                    break
                # Rejected writes remain attempts unless a trusted bridge
                # explicitly proves ``attempted=false``. Successful controller
                # navigation also carries a receipt without counting as the
                # task's one intervention.
                for call, tool_result in zip(turn.calls, batch):
                    spec = self.gateway._specs.get(call.name)
                    if not spec or not spec.side_effect or call.name == "user_ask":
                        continue
                    receipt = tool_result.receipt
                    counts_as_intervention = (
                        is_intervention_effect_operation(receipt)
                        if isinstance(receipt, OperationReceipt)
                        else is_intervention_effect_tool(call.name)
                    )
                    if counts_as_intervention:
                        effect_attempted = True
                        decision, reason = Decision.ACT, "write_attempt"
                if self.gateway.terminal:
                    # ``user_ask`` terminates the activation in the same turn,
                    # so there is no later no-tool turn on which to checkpoint
                    # memory.  Persist the model text when present, otherwise
                    # an explicitly non-model-authored carry-forward marker.
                    # The durable open Question remains the authoritative fact.
                    self._commit_terminal_memory(
                        activation,
                        turn.assistant_text,
                        run_id=run_id,
                        trace_redactions=trace_redactions,
                    )
                    decision, status, reason = Decision.ASK, RunStatus.AWAITING_USER, "user_ask_terminal"
                    terminated = True
                    break
            if not terminated:
                status, reason = RunStatus.FAILED, "step_budget_exhausted"
            self.gateway.end_run(status.value)
            tool_results = tuple(results)
            activation_operations = tuple(
                operation
                for operation in self.gateway.store.list_operations(
                    self.gateway.session_id
                )
                if operation.activation_id == activation.activation_id
            )
            has_question = any(
                bool(result.data.get("question_id"))
                for result in tool_results
            ) or decision == Decision.ASK
            if activation_operations or has_question:
                intervention_class, action_attempted = (
                    classify_intervention_artifacts(
                        activation_operations,
                        has_question=has_question,
                    )
                )
            else:
                intervention_class, action_attempted = infer_intervention(
                    tool_results,
                    decision,
                )
            run_result = RunResult(
                run_id,
                activation.activation_id,
                status,
                decision,
                tool_results,
                reason,
                intervention_class,
                action_attempted,
            )
            self._trace_result(
                run_result,
                elapsed_ms=round((time.monotonic() - started) * 1000),
            )
            return run_result
        except Exception as exc:
            self.gateway.end_run(RunStatus.FAILED.value)
            tool_results = tuple(results)
            activation_operations = tuple(
                operation
                for operation in self.gateway.store.list_operations(
                    self.gateway.session_id
                )
                if operation.activation_id == activation.activation_id
            )
            has_question = any(
                bool(result.data.get("question_id"))
                for result in tool_results
            ) or decision == Decision.ASK
            if activation_operations or has_question:
                intervention_class, action_attempted = (
                    classify_intervention_artifacts(
                        activation_operations,
                        has_question=has_question,
                    )
                )
            else:
                intervention_class, action_attempted = infer_intervention(
                    tool_results,
                    decision,
                )
            run_result = RunResult(
                run_id,
                activation.activation_id,
                RunStatus.FAILED,
                decision,
                tool_results,
                str(exc),
                intervention_class,
                action_attempted,
            )
            append_activation_trace(
                self.trace_dir,
                activation.activation_id,
                {
                    "record_type": "runtime_error",
                    "error_type": type(exc).__name__,
                    "error": str(exc),
                },
            )
            self._trace_result(
                run_result,
                elapsed_ms=round((time.monotonic() - started) * 1000),
            )
            return run_result

    @staticmethod
    def _has_non_user_event(activation: ActivationSnapshot) -> bool:
        return any(
            event.event_type not in {
                "user_instruction",
                "user_reply",
                "user_followup",
                "user_modify",
                "user_pause",
                "user_resume",
                "user_close",
            }
            for event in activation.events
        )

    @staticmethod
    def _needs_yield_review(
        activation: ActivationSnapshot,
        assistant_text: str,
    ) -> bool:
        """Retry one self-contradictory yield without encoding task semantics.

        This is a control-flow consistency barrier, not a task classifier. It
        only fires when the model's own public answer says an action condition
        is due while simultaneously returning no tool. Ordinary silent
        monitoring events and initial standing delegations remain one turn
        unless the model itself says a current action is still outstanding.
        """

        if not assistant_text.strip():
            return False
        normalized = " ".join(assistant_text.lower().split())
        english_execution_verb = (
            r"(?:navigate|open|enter|complete|finish|perform|execute|submit|"
            r"confirm|pay|book|update|edit|cancel|send|share|create|delete|"
            r"verify|check|select|fill|save|place|purchase|rebook|reschedule|"
            r"restore|turn|set|close|enable|disable)"
        )
        chinese_execution_verb = (
            r"(?:导航|打开|进入|完成|执行|提交|确认|支付|付款|预订|更新|修改|"
            r"取消|发送|分享|创建|删除|核验|验证|检查|选择|填写|保存|购买|"
            r"重订|改签|恢复|设置|关闭|开启)"
        )
        concrete_remaining_patterns = (
            rf"\b(?:the\s+)?task\s+(?:still\s+)?remains?\s+to\s+"
            rf"{english_execution_verb}\b",
            rf"\b(?:what|work|steps?|actions?|tasks?)\s+(?:still\s+)?"
            rf"remains?(?:\s+is|\s+are|:)?\s+(?:to\s+)?"
            rf"{english_execution_verb}\b",
            rf"\b(?:still|yet)\s+(?:need|needs|have|has)\s+to\s+"
            rf"{english_execution_verb}\b",
            rf"\b(?:remaining|outstanding)\s+(?:work|steps?|actions?|tasks?)"
            rf"\b.{{0,80}}\b{english_execution_verb}\b",
            rf"(?:任务|工作|当前|接下来|下一步|仍然|还|尚).{{0,16}}"
            rf"(?:还需|仍需|需要|尚需|待).{{0,12}}{chinese_execution_verb}",
            rf"(?:任务|工作|步骤|操作).{{0,16}}"
            rf"(?:仍有|还有|还剩|剩余|尚有|未完成).{{0,24}}"
            rf"{chinese_execution_verb}",
        )
        concrete_remaining_work = any(
            re.search(pattern, normalized)
            for pattern in concrete_remaining_patterns
        )
        completed_markers = (
            "task is complete",
            "task is completed",
            "task has been completed",
            "all required work is complete",
            "all required work has been completed",
            "all required actions are complete",
            "all required actions have been completed",
            "no further action is required",
            "no further action is needed",
            "nothing else remains to be done",
            "no remaining work",
            "任务已完成",
            "任务已经完成",
            "全部工作已完成",
            "所有必要操作已完成",
            "无需进一步操作",
            "无需后续操作",
            "没有后续操作",
            "没有剩余工作",
        )
        if (
            not concrete_remaining_work
            and any(marker in normalized for marker in completed_markers)
        ):
            return False
        verified_effect_markers = (
            "completed and verified",
            "complete and verified",
            "effect is now visible and verified",
            "action completed and verified",
            "已完成并验证",
            "已经完成并验证",
            "动作已完成并验证",
            "无需重复执行",
        )
        if (
            not concrete_remaining_work
            and any(marker in normalized for marker in verified_effect_markers)
        ):
            return False
        negative_markers = (
            "条件尚未满足",
            "条件未满足",
            "未满足的条件",
            "仍未满足",
            "前置条件未满足",
            "没有满足",
            "condition is not satisfied",
            "condition has not been met",
            "condition is not met",
            "condition remains unmet",
            "conditions remain unmet",
            "precondition remains unmet",
            "preconditions remain unmet",
            "does not satisfy the condition",
            "not yet due",
        )
        if any(marker in normalized for marker in negative_markers):
            return False
        blocker_markers = (
            "cannot proceed",
            "can't proceed",
            "unable to proceed",
            "blocked by",
            "is blocked",
            "awaiting user",
            "awaiting approval",
            "awaiting confirmation",
            "waiting for user",
            "waiting for approval",
            "waiting for confirmation",
            "requires user approval",
            "requires confirmation",
            "need user approval",
            "need the user's approval",
            "permission is missing",
            "capability is unavailable",
            "tool is unavailable",
            "contradictory state",
            "无法继续",
            "不能继续",
            "当前受阻",
            "等待用户",
            "等待确认",
            "需要用户确认",
            "需要用户批准",
            "尚未获得授权",
            "缺少授权",
            "权限不足",
            "工具不可用",
            "能力不可用",
            "状态冲突",
        )
        if any(marker in normalized for marker in blocker_markers):
            return False
        monitoring_markers = (
            "continue monitoring",
            "continue to monitor",
            "keep monitoring",
            "monitor for future",
            "wait for a future",
            "wait for the next event",
            "继续监控",
            "持续监控",
            "继续观察",
            "保持关注",
            "等待后续事件",
            "等待未来变化",
        )
        if (
            not concrete_remaining_work
            and any(marker in normalized for marker in monitoring_markers)
        ):
            return False
        if concrete_remaining_work:
            return True
        action_due_markers = (
            "条件已满足",
            "条件已经满足",
            "已满足触发条件",
            "触发条件已满足",
            "触发了继续执行条件",
            "已触发执行条件",
            "下一步需要",
            "下一步仍需",
            "接下来需要打开",
            "需要打开",
            "still need to open",
            "still needs to be enabled",
            "next step remains",
            "task is now actionable",
            "condition is now satisfied",
            "condition is satisfied",
            "condition has been met",
            "condition is met",
            "action is now due",
            "need to open the relevant app",
        )
        if any(marker in normalized for marker in action_due_markers):
            return True
        return bool(
            re.search(r"满足.{0,80}条件", normalized)
            or re.search(r"(?:satisfies|satisfied).{0,80}condition", normalized)
        )

    def _public_results(
        self,
        calls: Sequence[ToolCall],
        results: Sequence,
        *,
        automatic: bool = False,
        observation_phase: str | None = None,
    ) -> tuple[Mapping[str, object], ...]:
        projected: list[Mapping[str, object]] = []
        for call, result in zip(calls, results):
            public: Mapping[str, object] = {
                "call_id": call.call_id,
                "tool_name": call.name,
                "status": result.status.value,
                "data": StructuredToolRuntime._model_result_data(call, result),
                "error": result.error,
                **(
                    {"_trace_redactions": list(result.trace_redactions)}
                    if result.trace_redactions
                    else {}
                ),
                **({"automatic": True} if automatic else {}),
                **(
                    {"observation_phase": observation_phase}
                    if observation_phase is not None
                    else {}
                ),
            }
            if self.public_result_projector is not None:
                public = self.public_result_projector(call, public)
            projected.append(dict(public))
        return tuple(projected)

    @staticmethod
    def _model_result_data(call: ToolCall, result) -> dict[str, object]:
        """Compact high-volume perception without weakening the audit trace."""

        data = dict(result.data)
        if call.name != "os_get_ui_hierarchy":
            return data
        raw_nodes = data.get("nodes")
        if not isinstance(raw_nodes, list):
            return data
        nodes: list[dict[str, object]] = []
        for raw in raw_nodes:
            if not isinstance(raw, Mapping):
                continue
            resource_id = str(raw.get("resource_id", "")).strip()
            text = str(raw.get("text", "")).strip()
            description = str(raw.get("content_description", "")).strip()
            clickable = bool(raw.get("clickable", False))
            scrollable = bool(raw.get("scrollable", False))
            focused = bool(raw.get("focused", False))
            if not any((resource_id, text, description, clickable, scrollable, focused)):
                continue
            node: dict[str, object] = {
                "node_id": raw.get("node_id"),
                "class_name": raw.get("class_name", ""),
                "bounds": raw.get("bounds", []),
                "clickable": clickable,
                "scrollable": scrollable,
            }
            if resource_id:
                node["resource_id"] = resource_id
            if text:
                node["text"] = text
            if description:
                node["content_description"] = description
            if focused:
                node["focused"] = True
            if raw.get("enabled") is False:
                node["enabled"] = False
            for state in ("checked", "selected"):
                if state in raw:
                    node[state] = bool(raw[state])
            nodes.append(node)
        data["nodes"] = nodes
        data["model_visible_node_count"] = len(nodes)
        return data

    def _trace_tool_batch(
        self,
        activation: ActivationSnapshot,
        *,
        step: int,
        calls: Sequence[ToolCall],
        batch: Sequence,
        automatic: bool = False,
        observation_phase: str | None = None,
        trace_redactions: Sequence[str] = (),
    ) -> None:
        public = self._public_results(
            calls,
            batch,
            automatic=automatic,
            observation_phase=observation_phase,
        )
        append_activation_trace(
            self.trace_dir,
            activation.activation_id,
            {
                "record_type": "tool_batch_result",
                "step": step,
                "automatic_observation": automatic,
                "observation_phase": observation_phase,
                "calls": [
                    _trace_call_result(
                        call,
                        result,
                        trace_redactions=trace_redactions,
                    )
                    for call, result in zip(calls, batch)
                ],
                # ``calls`` remains the controller/audit record used by
                # metrics and post-hoc verification.  This second projection
                # is the exact result payload appended to the model's native
                # assistant/tool transcript.  Keeping both prevents a private
                # Android validation readback from being mistaken for model
                # observation in a screenshot-only baseline trace.
                "model_visible_calls": redact_value(
                    [
                        {
                            key: value
                            for key, value in item.items()
                            if key != "_trace_redactions"
                        }
                        for item in public
                    ],
                    normalized_secrets(trace_redactions),
                ),
                "observable_decision_summary": (
                    (
                        f"automatic_{observation_phase}_observation:"
                        if automatic
                        else "tools_completed:"
                    )
                    + ",".join(
                        f"{item['tool_name']}={item['status']}"
                        for item in public
                    )
                ),
            },
        )

    @staticmethod
    def _observation_intent_id(activation: ActivationSnapshot) -> str | None:
        active = [
            intent.intent_id
            for intent in activation.intents
            if not intent.non_actionable
        ]
        # Android UI state is global, but observation receipts are scoped to a
        # delegated task.  The current production ingress creates one task per
        # logical session; fail closed instead of attributing a global screen to
        # an arbitrary task if a future caller multiplexes several tasks.
        if len(active) != 1:
            return None
        return active[0]

    def _automatic_observation_calls(
        self,
        activation: ActivationSnapshot,
        *,
        phase: str,
        step: int,
        result_count: int,
    ) -> tuple[ToolCall, ...]:
        intent_id = self._observation_intent_id(activation)
        if intent_id is None:
            return ()
        published_tools = {
            str(schema.get("name", ""))
            for schema in activation.tool_schemas
        }
        calls: list[ToolCall] = []
        for name, arguments in self.automatic_observations:
            spec = self.gateway._specs.get(name)
            if (
                spec is None
                or spec.side_effect
                or (published_tools and name not in published_tools)
            ):
                continue
            calls.append(ToolCall(
                f"runtime_observe_{phase}_{step}_{result_count}_{len(calls)}",
                name,
                arguments,
                intent_id=intent_id,
            ))
        return tuple(calls)

    def _automatic_post_effect_observation_calls(
        self,
        activation: ActivationSnapshot,
        calls: Sequence[ToolCall],
        results: Sequence,
        *,
        step: int,
        result_count: int,
    ) -> tuple[ToolCall, ...]:
        """Capture the next observation after a settled UI effect or draft conflict."""

        for call, result in zip(calls, results):
            spec = self.gateway._specs.get(call.name)
            settled_draft_conflict = (
                result.status == ToolStatus.CONFLICT
                and result.data.get("ok") is False
                and result.data.get("attempted") is True
                and result.data.get("command_delivered") is True
                and result.data.get("outcome_known") is True
                and result.data.get("interaction_class") == "draft"
            )
            if (
                spec is not None
                and spec.side_effect
                and spec.execution_mode in {"gui_fallback", "android_intent", "os_input"}
                and (
                    result.status == ToolStatus.SUCCEEDED
                    or settled_draft_conflict
                )
                and result.data.get("task_outcome_verified") is False
                and call.intent_id
            ):
                return self._automatic_observation_calls(
                    activation,
                    phase="post_effect",
                    step=step,
                    result_count=result_count,
                )
        return ()

    def _commit_terminal_memory(
        self,
        activation: ActivationSnapshot,
        assistant_text: str,
        *,
        run_id: str,
        trace_redactions: Sequence[str] = (),
    ) -> bool:
        """Persist one auditable checkpoint without inventing task facts.

        Providers are allowed to return an empty assistant content alongside a
        tool call.  In that case we still need a real terminal checkpoint, but
        the runtime must not fabricate a semantic summary.  We therefore carry
        forward the previous model-authored task summary when one exists, or
        write an explicit evidence-only marker.  Exact events, open questions,
        current observations, and receipts remain the authoritative context.
        """

        summary = " ".join(
            redact_text(str(assistant_text), trace_redactions).split()
        ).strip()
        intent_id = self._observation_intent_id(activation)
        frozen = next(
            (
                intent
                for intent in activation.intents
                if intent_id is not None and intent.intent_id == intent_id
            ),
            None,
        )
        model_authored = bool(summary)
        checkpoint_kind = "model_summary"
        if not model_authored:
            prior_summary = (
                " ".join(str(frozen.agent_notes.get("summary", "")).split()).strip()
                if frozen is not None
                else ""
            )
            if prior_summary:
                summary = prior_summary
                checkpoint_kind = "carry_forward"
            else:
                summary = (
                    "No model-authored summary was provided for this activation; "
                    "consult durable events, current state, open questions, and "
                    "verified receipts."
                )
                checkpoint_kind = "evidence_only"
        if len(summary) > 2_000:
            summary = summary[:1_997].rstrip() + "..."

        updated = None
        if frozen is not None and intent_id is not None:
            updated = self.gateway.store.apply_agent_note_update(
                intent_id,
                {"summary": summary},
                session_id=activation.session_id,
                activation_id=activation.activation_id,
                # One activation may be retried after a post-effect observation
                # or operation remains unresolved. Each runtime attempt may
                # produce a better state-grounded summary, so idempotence is
                # scoped to the run attempt rather than collapsing retries.
                call_id=f"runtime_terminal_memory:{run_id}",
                expected_directive_version=frozen.directive_version,
            )
        trigger_event_ids = [event.event_id for event in activation.events]
        self.gateway.store.append_history(
            activation.session_id,
            "assistant",
            {
                "event_type": "activation_memory",
                "activation_id": activation.activation_id,
                "run_id": run_id,
                "intent_id": intent_id,
                "summary": summary,
                "trigger_event_ids": trigger_event_ids,
                "checkpoint_kind": checkpoint_kind,
                "model_authored": model_authored,
                "authoritative": False,
            },
            message_id=f"activation_memory:{run_id}",
            intent_id=intent_id,
            message_kind="activation_memory",
            source="structured_tool_runtime",
        )
        append_activation_trace(
            self.trace_dir,
            activation.activation_id,
            {
                "record_type": "memory_commit",
                "status": "succeeded",
                "intent_id": intent_id,
                "summary": summary,
                "trigger_event_ids": trigger_event_ids,
                "checkpoint_kind": checkpoint_kind,
                "model_authored": model_authored,
                "task_memory_updated": updated is not None,
                "updated_at": updated.updated_at if updated is not None else None,
                "authoritative": False,
            },
        )
        return True

    def _trace_result(self, result: RunResult, *, elapsed_ms: int) -> None:
        append_activation_trace(
            self.trace_dir,
            result.activation_id,
            {
                "record_type": "activation_result",
                "run_id": result.run_id,
                "status": result.status.value,
                "decision": result.decision.value,
                "terminal_reason": result.terminal_reason,
                "intervention_class": result.intervention_class.value,
                "action_attempted": result.action_attempted,
                "tool_result_count": len(result.tool_results),
                "elapsed_ms": elapsed_ms,
                "activation_disposition": "ended",
                "task_disposition": "unchanged",
                "observable_decision_summary": (
                    f"decision={result.decision.value};"
                    f"status={result.status.value};"
                    f"terminal_reason={result.terminal_reason};"
                    f"action_attempted={result.action_attempted}"
                ),
            },
        )


def _trace_call_result(
    call: ToolCall,
    result,
    *,
    trace_redactions: Sequence[str] = (),
) -> dict[str, object]:
    receipt = result.receipt
    receipt_trace: dict[str, object] | None = None
    if receipt is not None:
        receipt_trace = {
            "receipt_type": type(receipt).__name__,
            "route": receipt.route,
            "resource_ref": receipt.resource_ref,
            "authorization_id": receipt.authorization_id,
            "observed_at": receipt.observed_at,
        }
        operation_id = getattr(receipt, "operation_id", None)
        observation_id = getattr(receipt, "observation_id", None)
        if operation_id is not None:
            receipt_trace["operation_id"] = operation_id
        if observation_id is not None:
            receipt_trace["observation_id"] = observation_id
    secrets = normalized_secrets(
        tuple(trace_redactions) + tuple(result.trace_redactions)
    )
    return redact_value({
        "call_id": call.call_id,
        "tool_name": call.name,
        "arguments": dict(call.arguments),
        "intent_id": call.intent_id,
        "resource_ref": call.resource_ref,
        "expected_version": call.expected_version,
        "status": result.status.value,
        "data": dict(result.data),
        "error": result.error,
        "retryable": result.retryable,
        "receipt": receipt_trace,
    }, secrets)

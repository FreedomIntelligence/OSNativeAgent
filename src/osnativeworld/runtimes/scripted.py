from __future__ import annotations

import uuid
from dataclasses import dataclass
from typing import Callable, Sequence

from osnativeworld.core.tool_gateway import ToolGateway
from osnativeworld.core.types import (
    ActivationSnapshot,
    Decision,
    infer_intervention,
    is_intervention_effect_operation,
    is_intervention_effect_tool,
    OperationReceipt,
    RunResult,
    RunStatus,
    ToolCall,
    ToolResult,
    ToolStatus,
)


@dataclass(frozen=True)
class ScriptStep:
    """One deterministic model turn; a step may contain read calls or one ask/effect."""

    calls: tuple[ToolCall, ...]

    @classmethod
    def of(cls, *calls: ToolCall) -> "ScriptStep":
        return cls(tuple(calls))


ScriptPlan = Sequence[ScriptStep] | Callable[[ActivationSnapshot], Sequence[ScriptStep]]


class ScriptedRuntime:
    name = "scripted"
    version = "scripted.v1"

    def __init__(self, gateway: ToolGateway, plan: ScriptPlan):
        self.gateway = gateway
        self.plan = plan

    def run(self, activation: ActivationSnapshot) -> RunResult:
        run_id = self.gateway.start_run(activation)
        steps = self.plan(activation) if callable(self.plan) else self.plan
        results: list[ToolResult] = []
        decision = Decision.SILENT
        status = RunStatus.SUCCEEDED
        reason = "no_side_effect"
        effect_attempted = False
        try:
            for step in steps:
                if effect_attempted and any(
                    call.name == "user_ask" for call in step.calls
                ):
                    decision = Decision.MIXED_EFFECTS_NOT_ALLOWED
                    status = RunStatus.FAILED
                    reason = "effect_before_user_ask"
                    break
                batch = self.gateway.invoke_batch(list(step.calls))
                results.extend(batch)
                if any(result.status == ToolStatus.UNKNOWN_OUTCOME for result in batch):
                    decision = Decision.ACT
                    status = RunStatus.FAILED
                    reason = "unresolved_unknown_outcome"
                    break
                if any(result.status == ToolStatus.TEMPORARY_ERROR for result in batch):
                    status = RunStatus.FAILED
                    reason = "retryable_tool_error"
                    break
                if any(r.error == "mixed_effects_not_allowed" for r in batch):
                    decision = Decision.MIXED_EFFECTS_NOT_ALLOWED
                    status = RunStatus.FAILED
                    reason = "mixed_effects_not_allowed"
                    break
                if self.gateway.terminal:
                    decision = Decision.ASK
                    status = RunStatus.AWAITING_USER
                    reason = "user_ask_terminal"
                    break
                for result, call in zip(batch, step.calls):
                    spec = self.gateway._specs.get(call.name)
                    if not spec or not spec.side_effect or call.name == "user_ask":
                        continue
                    receipt = result.receipt
                    counts_as_intervention = (
                        is_intervention_effect_operation(receipt)
                        if isinstance(receipt, OperationReceipt)
                        else is_intervention_effect_tool(call.name)
                    )
                    if counts_as_intervention:
                        effect_attempted = True
                        decision = Decision.ACT
                        reason = (
                            "user_notify"
                            if call.name == "user_notify"
                            else "write_attempt"
                        )
                if decision == Decision.ACT:
                    # A script may continue with reads after a write, but no new
                    # side effect is needed to establish the terminal category.
                    continue
            self.gateway.end_run(status.value)
            tool_results = tuple(results)
            intervention_class, action_attempted = infer_intervention(
                tool_results,
                decision,
            )
            return RunResult(
                run_id,
                activation.activation_id,
                status,
                decision,
                tool_results,
                reason,
                intervention_class,
                action_attempted,
            )
        except Exception as exc:
            self.gateway.end_run(RunStatus.FAILED.value)
            tool_results = tuple(results)
            intervention_class, action_attempted = infer_intervention(
                tool_results,
                decision,
            )
            return RunResult(
                run_id,
                activation.activation_id,
                RunStatus.FAILED,
                decision,
                tool_results,
                str(exc),
                intervention_class,
                action_attempted,
            )


def call(name: str, *, call_id: str | None = None, arguments: dict | None = None,
         intent_id: str | None = None, resource_ref: str | None = None,
         expected_version: int | None = None, unique_key: str | None = None) -> ToolCall:
    return ToolCall(call_id or f"call_{uuid.uuid4().hex}", name, arguments or {}, intent_id,
                    resource_ref, expected_version, unique_key)

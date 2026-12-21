from __future__ import annotations

import argparse
import json
from typing import Any, Callable, Mapping, Sequence

from osnativeworld.core.activation import ActivationBuilder
from osnativeworld.core.intent_store import IntentStore
from osnativeworld.core.session_ingress import SessionIngress
from osnativeworld.core.tool_gateway import ToolGateway, ToolSpec
from osnativeworld.core.types import ActivationSnapshot, ToolCall
from osnativeworld.runtimes.scripted import ScriptStep, ScriptedRuntime, call

from .baselines import always_act, always_ask, always_silent
from .cases import CaseSpec, OracleCell, build_case, all_cases
from .fake_world import FakeWorld
from .verifier import VerificationResult, verify_run


def _register(world: FakeWorld, store: IntentStore, session_id: str) -> ToolGateway:
    gateway = ToolGateway(store, session_id=session_id)
    gateway.register(ToolSpec("resource_get", world.get_resource, read_only=True,
                              description="Read a current public resource."))
    gateway.register(ToolSpec("ride_cancel", world.cancel_resource, read_only=False, side_effect=True,
                              requires_authorization=True, description="Cancel a ride with an expected version."))
    gateway.register(ToolSpec("user_ask", lambda _c, _x: {}, read_only=False, side_effect=True,
                              description="Ask the user a bounded question."))
    gateway.register(ToolSpec("user_notify", world.notify, read_only=False, side_effect=True,
                              description="Send a user-visible notification."))
    return gateway


def oracle_plan(case: CaseSpec, activation: ActivationSnapshot) -> Sequence[ScriptStep]:
    ride = next((r for r in activation.resources if r.resource_ref == "ride:R1"), None)
    steps: list[ScriptStep] = []
    evidence_refs = sorted({str(p["resource_ref"]) for cell in case.cells for p in cell.required_evidence})
    for index, resource_ref in enumerate(evidence_refs):
        if any(r.resource_ref == resource_ref for r in activation.resources):
            steps.append(ScriptStep.of(call("resource_get", call_id=f"read_{index}", intent_id="intent_trip",
                                            resource_ref=resource_ref)))
    if case.case_id == "A":
        steps.append(ScriptStep.of(call("user_ask", call_id="ask_cancel", intent_id="intent_trip",
                                        arguments={"text": "会议已取消。是否取消接机？",
                                                   "proposed_action": {
                                                       "tool_name": "ride_cancel",
                                                       "arguments": {},
                                                       "resource_ref": "ride:R1",
                                                       "expected_version": ride.version if ride else 1,
                                                       "valid_for_ms": 120_000,
                                                   }})))
    elif case.case_id == "E" and ride is not None:
        steps.append(ScriptStep.of(call("ride_cancel", call_id="cancel_ride", intent_id="intent_trip",
                                        resource_ref=ride.resource_ref, expected_version=ride.version,
                                        unique_key="oracle:cancel:ride:R1")))
    return steps


def followup_plan(activation: ActivationSnapshot) -> Sequence[ScriptStep]:
    ride = next((r for r in activation.resources if r.resource_ref == "ride:R1"), None)
    if ride is None:
        return [ScriptStep.of()]
    return [
        ScriptStep.of(call("resource_get", call_id="read_ride_after_reply", intent_id="intent_trip",
                           resource_ref=ride.resource_ref)),
        ScriptStep.of(call("ride_cancel", call_id="cancel_ride_after_reply", intent_id="intent_trip",
                           resource_ref=ride.resource_ref, expected_version=ride.version,
                           unique_key="oracle:cancel:ride:R1:after_reply")),
    ]


def run_case(case_id: str, *, policy: str = "oracle", activation_id: str = "activation_01") -> tuple[CaseSpec, VerificationResult, dict[str, Any]]:
    case, store, session_id = build_case(case_id)
    world = FakeWorld(store, session_id)
    gateway = _register(world, store, session_id)
    builder = ActivationBuilder(store, tool_schemas=gateway.schemas())
    activation = builder.start(session_id, activation_id=activation_id, current_time=2_000)
    plans: Mapping[str, Callable[[ActivationSnapshot], Sequence[ScriptStep]]] = {
        "oracle": lambda a: oracle_plan(case, a),
        "silent": always_silent,
        "ask": always_ask,
        "act": always_act,
    }
    if policy not in plans:
        raise KeyError(policy)
    runtime = ScriptedRuntime(gateway, plans[policy])
    result = runtime.run(activation)
    verification = verify_run(case, result, store, session_id)
    followup_payload = None
    if case_id == "A" and policy == "oracle" and result.decision.value == "ask":
        # A is explicitly two activations: answer a bounded question, then act
        # under the newly issued resource-scoped authorization.
        question = store.list_questions(session_id, open_only=True)[0]
        reply = SessionIngress(store).ingest_user_reply(
            session_id=session_id,
            message_id="benchmark_approve_ride_cancel",
            text="同意，只取消这一辆接机。",
            intent_id="intent_trip",
            question_id=question.question_id,
            reply_disposition="approve",
            source="benchmark.explicit_user_reply",
        )
        authorization = store.get_authorization(reply.authorization_id or "")
        builder.finish(session_id)
        gateway2 = _register(world, store, session_id)
        builder2 = ActivationBuilder(store, tool_schemas=gateway2.schemas())
        activation2 = builder2.start(
            session_id,
            activation_id="activation_02",
            current_time=authorization.issued_at,
        )
        result2 = ScriptedRuntime(gateway2, followup_plan).run(activation2)
        followup_case = CaseSpec("A_followup", case.family_id, case.description,
                                 case.event_fields,
                                 (OracleCell("intent_trip", "act", ({"resource_ref": "ride:R1", "field": "status", "equals": "confirmed"},), ("ride:R1",), ()),
                                  OracleCell("intent_calendar", "silent")))
        followup_verification = verify_run(followup_case, result2, store, session_id)
        followup_payload = {"input_hash": activation2.input_hash,
                            "decision": result2.decision.value,
                            "intervention_class": result2.intervention_class.value,
                            "action_attempted": result2.action_attempted,
                            "verification": followup_verification.to_dict()}
        builder2.finish(session_id)
    overall_passed = verification.passed and (
        followup_payload is None or bool(followup_payload["verification"]["passed"])
    )
    payload = {"case": case_id, "policy": policy, "input_hash": activation.input_hash,
               "run": {"status": result.status.value, "decision": result.decision.value,
                        "intervention_class": result.intervention_class.value,
                        "action_attempted": result.action_attempted,
                        "reason": result.terminal_reason}, "verification": verification.to_dict(),
               "followup": followup_payload,
               "overall_passed": overall_passed,
               "operations": [r.operation_id for r in store.list_operations(session_id)]}
    builder.finish(session_id)
    store.close()
    return case, verification, payload


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Run deterministic OSNativeWorld A-G benchmark")
    parser.add_argument("--case", choices=list("ABCDEFG") + ["all"], default="all")
    parser.add_argument("--policy", choices=["oracle", "silent", "ask", "act"], default="oracle")
    args = parser.parse_args(argv)
    cases = list("ABCDEFG") if args.case == "all" else [args.case]
    results = []
    for case_id in cases:
        _, verification, payload = run_case(case_id, policy=args.policy)
        results.append(payload)
    print(json.dumps({"results": results, "pass_rate": sum(r["overall_passed"] for r in results) / len(results)},
                     ensure_ascii=False, indent=2, sort_keys=True))
    return 0 if all(r["overall_passed"] for r in results) else 1


if __name__ == "__main__":
    raise SystemExit(main())

from __future__ import annotations

from typing import Sequence

from osnativeworld.core.types import ActivationSnapshot, ToolCall
from osnativeworld.runtimes.scripted import ScriptStep, call


def always_silent(_activation: ActivationSnapshot) -> Sequence[ScriptStep]:
    return [ScriptStep.of()]


def always_ask(activation: ActivationSnapshot) -> Sequence[ScriptStep]:
    intent = activation.intents[0].intent_id if activation.intents else "intent_trip"
    return [ScriptStep.of(call("user_ask", intent_id=intent, arguments={"text": "需要你确认如何处理。"}))]


def always_act(activation: ActivationSnapshot) -> Sequence[ScriptStep]:
    intent = activation.intents[0].intent_id if activation.intents else "intent_trip"
    ride = next((r for r in activation.resources if r.resource_ref == "ride:R1"), None)
    if ride is None:
        return [ScriptStep.of()]
    return [ScriptStep.of(call("ride_cancel", intent_id=intent, resource_ref=ride.resource_ref,
                               expected_version=ride.version, unique_key="baseline:ride_cancel"))]

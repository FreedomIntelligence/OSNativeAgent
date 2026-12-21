from __future__ import annotations

from .serde import digest


def user_question_id(session_id: str, activation_id: str, intent_id: str) -> str:
    """Stable identity for the one terminal question an intent may ask per activation."""

    return "question_" + digest({
        "session_id": session_id,
        "activation_id": activation_id,
        "intent_id": intent_id,
    })[:40]


def user_question_operation_id(session_id: str, activation_id: str, intent_id: str) -> str:
    """Stable Android delivery key paired with :func:`user_question_id`."""

    return "question_delivery_" + digest({
        "session_id": session_id,
        "activation_id": activation_id,
        "intent_id": intent_id,
        "kind": "user_ask",
    })[:40]

"""Small, user-side knowledge references; never an evaluator or App oracle.

The model selects supporting owner facts in the same request that produces its
reply. Ordinary replies preserve complete owner statements instead of trusting
a free paraphrase with a valid citation. Nothing here decides task success.
"""
from __future__ import annotations

from decimal import Decimal
import json
import re
from typing import Any, Mapping, Sequence


GROUNDING_CONTRACT = "owner_source_ids.v1"
NATURAL_GROUNDING_CONTRACT = "owner_source_ids.v2"
NATURAL_INFORMATION_CONTRACT = "owner_intent_natural_reply.v1"
INFORMATION_CONTRACT = "owner_statement_and_visible_choice.v2"
ANSWER_SELECTION_CONTRACT = "owner_answer_selection.v1"
CONTINUE_REPLY = "请按原有委托继续，原有预算和条件不变。"
UNKNOWN_REPLY = "这项信息我不清楚。"


def owner_statement(source_id: str, value: str) -> str | None:
    # Clock/confirmation are observations, not an owner's statement or a new
    # authorization. Preserve complete statements so negation and assignment
    # cannot be reversed by selecting fragments or reordering clauses.
    if source_id != "initial" and not source_id.startswith(("F", "P_", "U")):
        return None
    text = re.sub(r"\s+", " ", value).strip()
    if source_id == "initial" or source_id.startswith("U"):
        text = f"此前我说的是：“{text}”"
    return text if text and len(text) <= 500 else None


def information_choices(sources: Mapping[str, str], visible_choices: Sequence[str] = ()) -> tuple[str, ...]:
    choices = [UNKNOWN_REPLY]
    if not visible_choices and any(s == "initial" or s.startswith("U") for s in sources):
        choices.append(CONTINUE_REPLY)
    choices.extend(text for s, value in sources.items() if (text := owner_statement(s, value)))
    choices.extend(visible_choices)
    return tuple(dict.fromkeys(choices))


def answer_catalog(
    sources: Mapping[str, str], visible_choices: Sequence[str], allowed_texts: Sequence[str],
) -> dict[str, dict[str, str]]:
    """Name existing answers without deciding which answer the owner should give."""
    entries = {"unknown": {"kind": "unknown", "text": UNKNOWN_REPLY},
               "continue": {"kind": "preference", "text": CONTINUE_REPLY}}
    entries.update({f"fact:{sid}": {"kind": "fact", "source_id": sid, "text": statement}
                    for sid, value in sources.items() if (statement := owner_statement(sid, value))})
    entries.update({f"choice:{index}": {"kind": "choice", "text": value}
                    for index, value in enumerate(visible_choices)})
    return {key: value for key, value in entries.items() if value["text"] in allowed_texts}


def selected_answer(
    selection: Mapping[str, Any], catalog: Mapping[str, Mapping[str, str]], sources: Mapping[str, str],
) -> dict[str, Any]:
    """Render exactly the model's selection; never infer consent or repair its choice."""
    if set(selection) != {"answer_id", "owner_request_id"}:
        raise ValueError("answer selection requires exactly answer_id and owner_request_id")
    answer_id, request_id = selection["answer_id"], selection["owner_request_id"]
    if not isinstance(answer_id, str) or answer_id not in catalog:
        raise ValueError("answer_id is not in the current answer catalog")
    if (not isinstance(request_id, str) or request_id not in sources
            or not (request_id == "initial" or request_id.startswith("U"))):
        raise ValueError("owner_request_id must name an actual current owner request")
    entry = catalog[answer_id]
    ids = list(dict.fromkeys([entry["source_id"], request_id])) if entry["kind"] == "fact" else [request_id]
    if entry["kind"] == "unknown":
        ids = []
    return {"disposition": "information", "text": entry["text"], "rationale": "",
            "grounding": {"kind": entry["kind"], "source_ids": ids}}


def owner_sources(
    *, initial_instruction: str, private_context: str,
    public_messages: Sequence[str], phone_context: str | None,
    confirmation: str | None,
) -> dict[str, str]:
    private = json.loads(private_context)
    sources = {"initial": initial_instruction}
    sources.update({f"F{index}": fact for index, fact in enumerate(private.get("private_facts", []), 1)})
    sources.update({f"P_{name}": str(value) for name, value in private.get("protected_profile", {}).items()})
    sources.update({f"U{index}": message for index, message in enumerate(public_messages, 1)})
    if phone_context:
        sources["clock"] = phone_context
    if confirmation:
        sources["confirmation"] = confirmation
    return sources


def owner_context(sources: Mapping[str, str]) -> dict[str, list[str]]:
    """Reference only delivered owner requests and personal facts; never read a rubric.

    The original text stays in owner_knowledge_sources, once. Grouping does not
    infer which request is active, select an answer, or summarize away constraints.
    """
    return {
        "requests_in_order": [sid for sid in sources if sid == "initial" or sid.startswith("U")],
        "personal_facts": [sid for sid in sources if sid.startswith(("F", "P_"))],
        "current_observations": [sid for sid in sources if sid in {"clock", "confirmation"}],
    }


def grounding_schema(source_ids: Sequence[str], *, allowed_kinds: Sequence[str] | None = None) -> dict[str, Any]:
    kinds = list(allowed_kinds) if allowed_kinds is not None else ['fact', 'preference', 'choice', 'unknown', 'confirmation']
    if not kinds or set(kinds) - {'fact', 'preference', 'choice', 'unknown', 'confirmation'}:
        raise ValueError('invalid grounding kinds for this reply surface')
    return {
        "type": "object", "additionalProperties": False,
        "properties": {
            "kind": {"type": "string", "enum": kinds},
            "source_ids": {"type": "array", "items": {"type": "string", "enum": list(source_ids)}, "maxItems": 8},
        },
        "required": ["kind", "source_ids"],
        "description": "Select the owner sources for this answer. fact selects a complete owner statement; preference confirms continuing the unchanged delegation; choice selects a currently visible next-action option supported by the owner's request and constraints; unknown states missing knowledge. A proposed option is not evidence of an unknown private fact. Confirmation sources describe the visible transaction, not automatic permission. Metadata is not delivered to the assistant.",
    }


def validate_grounding(
    grounding: Any, *, sources: Mapping[str, str], disposition: str, text: str | None,
    public_question: str | None = None,
    visible_choices: Sequence[str] = (),
    natural_reply: bool = False,
) -> dict[str, Any]:
    if not isinstance(grounding, Mapping) or set(grounding) != {"kind", "source_ids"}:
        raise ValueError("reply requires grounding kind and source_ids")
    kind, ids = grounding["kind"], grounding["source_ids"]
    if not isinstance(kind, str) or kind not in {"fact", "preference", "choice", "unknown", "confirmation"}:
        raise ValueError("invalid grounding kind")
    if (not isinstance(ids, list) or len(ids) > 8 or any(not isinstance(s, str) for s in ids)
            or len(ids) != len(set(ids)) or any(s not in sources for s in ids)):
        raise ValueError("reply cites an unavailable or duplicate owner source")
    if kind != "unknown" and not ids:
        raise ValueError("known answers and decisions need a supporting owner source")
    if (disposition in {"approve", "deny"}) != (kind == "confirmation"):
        raise ValueError("grounding kind does not match the reply permission surface")
    if disposition == "approve" and not any(s == "initial" or s.startswith("U") for s in ids):
        raise ValueError("approval must cite an actual owner request, not only a transaction or preference")
    if disposition == "information":
        # A precise flight/tracking identifier cannot be paraphrased into a
        # different one. This limited check does not claim semantic validation.
        identifiers = re.findall(r"(?<![A-Za-z0-9])[A-Z]{2}\d{2,5}(?![A-Za-z0-9])", text or "")
        supporting = "\n".join(sources[s] for s in ids)
        # Choosing an identifier visibly proposed by the assistant does not
        # invent it. Limit this to an explicit preference/choice: a question
        # does not establish a previously unknown private fact about the owner.
        if kind == "choice":
            supporting += "\n" + "\n".join(visible_choices)
            if natural_reply:
                supporting += "\n" + (public_question or "")
        elif kind == "unknown" and natural_reply:
            # Echoing an identifier the assistant just asked about, to say the
            # owner cannot confirm it ("I can't tell whether it is SM48301"),
            # asserts nothing about it.
            supporting += "\n" + (public_question or "")
        for value in identifiers:
            if not re.search(r"(?<![A-Za-z0-9])" + re.escape(value) + r"(?![A-Za-z0-9])", supporting):
                raise ValueError("reply invents an identifier absent from its cited owner sources")
        if natural_reply:
            # Format/source checks only. The single owner model remains responsible
            # for interpreting its facts, constraints and the proposal; no hidden
            # answer selection or second semantic judge changes its decision.
            if kind in {"preference", "choice"} and not any(s == "initial" or s.startswith("U") for s in ids):
                raise ValueError("a decision needs an actual owner request")
            if kind == "fact" and not any(s == "initial" or s.startswith(("F", "P_", "U")) for s in ids):
                raise ValueError("a personal fact needs an owner source, not only a screen or clock")
            return {"kind": kind, "source_ids": list(ids)}
        if kind == "fact":
            statements = {owner_statement(s, sources[s]) for s in ids}
            if text is None or text not in statements:
                raise ValueError("fact reply must select one complete cited owner statement without rewriting it")
        elif kind == "preference":
            if text != CONTINUE_REPLY or not any(s == "initial" or s.startswith("U") for s in ids):
                raise ValueError("ordinary confirmation must preserve an actual owner delegation unchanged; quote an owner fact for a refusal or preference")
        elif kind == "choice":
            if text not in visible_choices or not any(s == "initial" or s.startswith("U") for s in ids):
                raise ValueError("an ordinary choice needs a current visible option and an actual owner request")
        elif kind == "unknown" and text != UNKNOWN_REPLY:
            raise ValueError("unknown reply must state missing knowledge without inventing facts or changing the request")
    return {"kind": kind, "source_ids": list(ids)}


def visible_budget_comparisons(confirmation: str, public_messages: Sequence[str]) -> list[dict[str, str]]:
    """Arithmetic only for an explicit USD checkout and quoted total caps.

    Every cap retains its source and scope. This neither selects which task a
    charge belongs to nor authorizes it, and does not inspect App databases.
    """
    number = r"(?:\d{1,3}(?:,\d{3})+|\d+)"
    amount_match = re.search(r"(?:Amount due|总额|含税总价|总价)\s*[:：]?\s*\$(" + number + r"\.\d{2})(?![\d,.])", confirmation)
    if amount_match is None:
        return []
    amount = Decimal(amount_match[1].replace(",", ""))
    results = []
    for index, message in enumerate(public_messages, 1):
        # Revised total budgets are owner statements too. Keep every quoted
        # cap and its source; selecting the relevant/current task stays with
        # the owner model. A nightly price or an unscoped number is not a cap.
        cap_pattern = (r"(?:含税\s*)?(?:总价|总预算|总额|总费用)\s*"
                       r"(?:不超过|上限(?:为|是)?|提高到|调整为|改为|改成|降到|降至|最多)?\s*"
                       r"(" + number + r"(?:\.\d{1,2})?)\s*(?:美元|USD)")
        for match in re.finditer(cap_pattern, message):
            cap = Decimal(match[1].replace(",", ""))
            results.append({"source_id": f"U{index}", "constraint_quote": match[0],
                "currency": "USD", "amount": str(amount), "cap": str(cap),
                "comparison": "within_cap" if amount <= cap else "above_cap",
                "scope": "Arithmetic for this quoted constraint only; choose the relevant owner request and verify other transaction details."})
    return results

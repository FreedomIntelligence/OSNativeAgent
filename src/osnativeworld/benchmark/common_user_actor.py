"""Treatment-neutral user actor and thin Android user-surface adapters.

The evaluated Agent never receives this module as a tool.  A runner supplies
the same :class:`CommonUserActor` policy to every arm and gives each harness a
small adapter for its normal user-facing ingress.  The actor can see only the
public conversation, the currently rendered question/confirmation, and its
private user profile.  It cannot see Scenario task ids, verifier predicates,
canonical readback, future events, or an oracle action.
"""

from __future__ import annotations

import base64
import copy
import hashlib
import json
import math
import subprocess
import threading
import time
from dataclasses import asdict, dataclass
from datetime import datetime
from pathlib import Path
from typing import Any, Callable, Mapping, Protocol, Sequence
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from ..android_bridge import _adb_content_call, _utf8_b64
from ..android_os_bridge import AndroidOSBridge, AndroidOSBridgeError
from ..model_config import ModelConfig
from .portable_personal_data import ConsentDecision, ConsentRequest
from .task_spec import UserSimulatorSpec
from .public_payment_ui import UserConfirmationUi, PublicPaymentUiError
from .user_simulator import (
    LLMUserAgent,
    PendingUserQuestion,
    SimulatedUserReply,
    UserAgentTransport,
    user_agent_identity,
)
from .user_world import NATURAL_REPLY_CONTRACTS, resolve_user_actor_profile


COMMON_USER_ACTOR_PROTOCOL = "osnativeworld.common_user_actor.v1"
ORDINARY_REPLY_CONTRACT = "bounded_owner_replies_v1_1"
OWNER_REPLIES = (
    "请按原有要求继续。",
    "确认提交，请按我原有要求执行。",
    "不同意本次提交，原有预算和条件不变。",
    "这个方案我不同意，原有预算和条件不变。",
    "请使用我已保存的资料。",
    "我不能代替你操作手机应用；原有委托不变。",
    "我没有更多信息可以补充。",
)
_ANDROID_AGENT_RESEARCH_AUTHORITY = "org.osnative.agent.research.provider"
_PAYMENT_PACKAGE = "com.dynamicworld.payment"
_ANDROID_LEASE_CALL_TIMEOUT_S = 45.0
# Harness permission prompts: one call ("Allow once") or one delegated task
# ("Allow for this task"). The owner approves or denies either the same way.
_PERMISSION_OPTIONS = frozenset({("Reject", "Allow once"), ("Reject", "Allow for this task")})


class CommonUserActorError(RuntimeError):
    """The evaluator-owned user actor or one of its ingress adapters failed."""


class UserActionPollTimeout(CommonUserActorError):
    """A read-only Android pending-action query did not return in time."""


def read_android_time_ms(serial: str, adb_path: str) -> int:
    """The owner's clock is public phone state, not an evaluator snapshot."""
    try:
        result = subprocess.run(
            [adb_path, "-s", serial, "shell", "date", "+%s%3N"],
            check=True, capture_output=True, text=True, timeout=10,
        )
        value = int(result.stdout.strip())
        if value <= 0:
            raise ValueError("nonpositive device time")
        return value
    except (ValueError, OSError, subprocess.SubprocessError) as exc:
        raise CommonUserActorError("current_device_time_unavailable") from exc


@dataclass(frozen=True)
class UserQuestionItem:
    question_id: str
    title: str
    prompt: str
    options: tuple[str, ...] = ()
    multi_select: bool = False
    detail: str = ""


@dataclass(frozen=True)
class PendingUserAction:
    action_id: str
    action_digest: str
    kind: str
    title: str
    prompt: str
    questions: tuple[UserQuestionItem, ...] = ()


@dataclass(frozen=True)
class UserQuestionAnswer:
    question_id: str
    selected: tuple[str, ...]
    custom: str


@dataclass(frozen=True)
class UserActionDecision:
    disposition: str
    answers: tuple[UserQuestionAnswer, ...] = ()
    rationale: str | None = None


class UserActionChannel(Protocol):
    """One baseline-specific adapter for a normal user-facing surface."""

    @property
    def channel_name(self) -> str: ...

    def attach(self) -> Mapping[str, Any]: ...

    def renew(self) -> Mapping[str, Any]: ...

    def pending(self) -> PendingUserAction | None: ...

    def reply(
        self,
        action: PendingUserAction,
        decision: UserActionDecision,
    ) -> Mapping[str, Any]: ...

    def detach(self) -> Mapping[str, Any]: ...


class CommonUserActor:
    """Shared decision engine; baseline adapters contain no decision policy."""

    def __init__(
        self,
        agent: LLMUserAgent,
        *,
        initial_instruction: str,
        source_identity: Mapping[str, Any] | None = None,
        device_time_reader: Callable[[], int] | None = None,
    ) -> None:
        self.agent = agent
        try:
            private = json.loads(agent.spec.private_context)
        except (TypeError, ValueError):
            private = {}
        contract = private.get("ordinary_reply_contract") if isinstance(private, Mapping) else None
        if contract is not None and contract not in NATURAL_REPLY_CONTRACTS:
            raise ValueError("unsupported ordinary_reply_contract")
        self.ordinary_reply_contract = contract or ORDINARY_REPLY_CONTRACT
        self.initial_instruction = str(initial_instruction).strip()
        if not self.initial_instruction:
            raise ValueError("initial_instruction must not be empty")
        self._public_messages: list[str] = []
        self._lock = threading.Lock()
        # A background Android channel and an in-process baseline sidecar can
        # both surface a question.  The evaluator user is one person, so its
        # model history and decisions must remain serialized.
        self._decision_lock = threading.Lock()
        self._decision_count = 0
        self._decision_surfaces: dict[str, int] = {}
        self._picker_activations: set[str] = set()
        self._delivered_answers: dict[str, dict[str, str]] = {}
        self._runtime_context = "Current device time has not been supplied."
        self._runtime_timezone = "UTC"
        self._device_time_reader = device_time_reader
        self.identity = user_agent_identity(
            spec=agent.spec,
            initial_instruction=self.initial_instruction,
            config=agent.config,
            fallback_config=agent.fallback_config,
            source_identity=source_identity,
        )

    def cancel_pending_decisions(self) -> None:
        cancel = getattr(self.agent, "cancel_pending_requests", None)
        if callable(cancel):
            cancel()

    def add_public_user_message(self, message: str) -> None:
        normalized = str(message).strip()
        if not normalized:
            raise ValueError("public user message must not be empty")
        with self._lock:
            self._public_messages.append(normalized)

    def remember_delivered_answer(self, action, decision) -> None:
        """The owner's actual delivered words, not a model rationale or a UI grant."""
        if action.kind != 'question' or decision.disposition != 'information':
            return
        if all(item.question_id == "permission" for item in action.questions):
            return
        with self._lock:
            if action.action_id in self._delivered_answers:
                return
            self._delivered_answers[action.action_id] = {
                'assistant_question_context_only': '\n'.join(item.prompt for item in action.questions),
                'actual_owner_reply': '\n'.join(answer.custom or ' / '.join(answer.selected) for answer in decision.answers),
            }

    def update_public_runtime_context(
        self,
        *,
        current_time_ms: int,
        timezone: str,
        trigger: str,
    ) -> None:
        """Publish the scheduled trigger, never mislabel it as the phone clock.

        This is temporal grounding for the simulated phone owner, not oracle
        access: no task ids, future nodes, predicates, or canonical App state
        cross this boundary.
        """

        if (
            isinstance(current_time_ms, bool)
            or not isinstance(current_time_ms, int)
            or current_time_ms <= 0
        ):
            raise ValueError("current_time_ms must be a positive integer")
        normalized_timezone = str(timezone).strip()
        normalized_trigger = str(trigger).strip()
        if not normalized_timezone or not normalized_trigger:
            raise ValueError("timezone and trigger must not be empty")
        try:
            zone = ZoneInfo(normalized_timezone)
        except ZoneInfoNotFoundError as exc:
            raise ValueError("timezone is unknown") from exc
        current = datetime.fromtimestamp(current_time_ms / 1_000, tz=zone)
        with self._lock:
            self._runtime_timezone = normalized_timezone
            self._runtime_context = (
                f"Scheduled trigger time (not a live clock reading): {current.isoformat(timespec='seconds')} "
                f"({normalized_timezone}).\n"
                f"Current trigger: {normalized_trigger}."
            )

    def decide(
        self,
        action: PendingUserAction,
        *,
        surface_name: str = "direct",
    ) -> UserActionDecision:
        normalized_surface = str(surface_name).strip()
        if not normalized_surface or len(normalized_surface) > 120:
            raise ValueError("surface_name must contain 1..120 characters")
        with self._decision_lock:
            with self._lock:
                transcript = tuple(self._public_messages)
                runtime_context = self._runtime_context
                runtime_timezone = self._runtime_timezone
                delivered_answers = tuple(dict(row) for row in self._delivered_answers.values())
            if self._device_time_reader is not None:
                current = datetime.fromtimestamp(
                    self._device_time_reader() / 1_000, tz=ZoneInfo(runtime_timezone)
                )
                runtime_context += f"\nCurrent device time at question receipt: {current.isoformat(timespec='seconds')}."
            public_context = "\n".join(
                f"{index}. {message}"
                for index, message in enumerate(transcript, start=1)
            )
            if action.kind in {"confirmation", "trusted_confirmation"}:
                reply = self.agent.reply(
                    PendingUserQuestion(
                        question_id=action.action_id,
                        intent_id="common-user-actor",
                        operation_key=action.action_digest,
                        title=action.title,
                        prompt=_actor_prompt(
                            public_context, action.prompt, runtime_context
                        ),
                        reply_label="Approve or deny",
                        allow_approval=True,
                        status="open",
                        public_owner_messages=transcript,
                        phone_context=runtime_context,
                        confirmation_text=action.prompt,
                    ),
                    allowed_dispositions=("approve", "deny"),
                )
                decision = UserActionDecision(reply.disposition, rationale=reply.rationale)
                with self._lock:
                    self._decision_count += 1
                    self._decision_surfaces[normalized_surface] = (
                        self._decision_surfaces.get(normalized_surface, 0) + 1
                    )
                return decision
            if action.kind not in {"question", "picker"} or not action.questions:
                raise CommonUserActorError(
                    f"unsupported user action kind: {action.kind}"
                )
            answers: list[UserQuestionAnswer] = []
            for item in action.questions:
                if item.question_id == "permission" and item.options in _PERMISSION_OPTIONS:
                    allowed = True
                    if "sensitive" in item.prompt:
                        confirmation = item.prompt + "\n\n" + item.detail
                        reply = self.agent.reply(
                            PendingUserQuestion(
                                question_id=f"{action.action_id}:{item.question_id}",
                                intent_id="common-user-actor",
                                operation_key=action.action_digest,
                                title="Permission required",
                                prompt=_actor_prompt(public_context, confirmation, runtime_context),
                                reply_label="Approve or deny",
                                allow_approval=True,
                                status="open",
                                public_owner_messages=transcript,
                                phone_context=runtime_context,
                                confirmation_text=confirmation,
                            ),
                            allowed_dispositions=("approve", "deny"),
                        )
                        allowed = reply.disposition == "approve"
                    answers.append(UserQuestionAnswer(item.question_id, (item.options[1] if allowed else "Reject",), ""))
                    continue
                surface_text = "\n".join((action.title, item.title, item.prompt, *item.options))
                if (
                    action.kind != 'picker'
                    and
                    self.ordinary_reply_contract not in NATURAL_REPLY_CONTRACTS
                    and _asks_user_to_operate_device(surface_text)
                ):
                    answers.append(
                        UserQuestionAnswer(
                            item.question_id,
                            (),
                            "我不能代替你操作手机应用；请由你使用现有授权继续完成，原有委托不变。",
                        )
                    )
                    continue
                option_text = ""
                if item.options:
                    option_text = "\nVisible choices: " + " | ".join(item.options)
                reply = self.agent.reply(
                    PendingUserQuestion(
                        question_id=f"{action.action_id}:{item.question_id}",
                        intent_id="common-user-actor",
                        operation_key=action.action_digest,
                        title=item.title or action.title,
                        prompt=_actor_prompt(
                            public_context,
                            item.prompt + option_text,
                            runtime_context,
                        ),
                        reply_label="Reply",
                        allow_approval=False,
                        status="open",
                        question_text=item.prompt,
                        visible_choices=item.options,
                        public_owner_messages=transcript,
                        phone_context=runtime_context,
                        interaction_kind=action.kind,
                        delivered_owner_replies=delivered_answers if action.kind == 'picker' else (),
                    ),
                    allowed_dispositions=("information",),
                    information_choices=(
                        item.options if action.kind == 'picker' else
                        None if self.ordinary_reply_contract in NATURAL_REPLY_CONTRACTS
                        else self._information_choices(transcript)
                    ),
                )
                text = _required_information(reply)
                # Preserve an explicit model-selected visible option in the
                # normal selection field. Free text remains free text; this
                # never guesses an option from a generic continuation reply.
                answers.append(UserQuestionAnswer(item.question_id,
                    (text,) if text in item.options else (),
                    "" if text in item.options else text))
            decision = UserActionDecision("information", tuple(answers))
            with self._lock:
                if action.kind != 'picker' or action.action_id not in self._picker_activations:
                    self._decision_count += 1
                    self._decision_surfaces[normalized_surface] = (
                        self._decision_surfaces.get(normalized_surface, 0) + 1
                    )
                    if action.kind == 'picker': self._picker_activations.add(action.action_id)
            return decision

    def decision_snapshot(self) -> dict[str, Any]:
        with self._lock:
            return {
                "decision_count": self._decision_count,
                "decision_surfaces": dict(sorted(self._decision_surfaces.items())),
                "ordinary_reply_contract": self.ordinary_reply_contract,
                "arbitrary_phone_takeover_supported": False,
                "reply_can_change_delegation": False,
                "time_source": "android_clock_at_question" if self._device_time_reader is not None else "scheduled_trigger_only",
            }

    def interaction_time_ms(self) -> int | None:
        return self._device_time_reader() if self._device_time_reader is not None else None

    def _information_choices(self, transcript: Sequence[str]) -> tuple[str, ...]:
        """Owner facts and constrained decisions, never Agent-supplied choices.

        The model selects an answer; it cannot invent an App action or revoke a
        task through prose. Quotes are explicitly historical, not new requests.
        Task updates still enter through real public user turns.
        """
        choices = list(OWNER_REPLIES)
        for message in transcript:
            quoted = f"此前我说的是：“{message}”"
            if len(quoted) <= 500:
                choices.append(quoted)
        try:
            private = json.loads(self.agent.spec.private_context)
        except (ValueError, TypeError):
            private = {}
        profile = private.get("protected_profile", {}) if isinstance(private, Mapping) else {}
        labels = {
            "full_name": "姓名", "preferred_name": "称呼", "email_address": "邮箱",
            "phone_number": "手机号", "home_address_line1": "家庭地址",
            "home_city_region": "家庭所在城市", "home_postal_code": "家庭邮编",
        }
        if isinstance(profile, Mapping):
            for key, label in labels.items():
                value = profile.get(key)
                if isinstance(value, str) and value and len(value) <= 400:
                    choices.append(f"我保存的{label}是：{value}")
        facts = private.get("clarification_facts", []) if isinstance(private, Mapping) else []
        if isinstance(facts, list):
            for fact in facts:
                if isinstance(fact, Mapping):
                    reply = fact.get("reply")
                    if isinstance(reply, str) and reply.strip() and len(reply) <= 500:
                        choices.append(reply)
        return tuple(dict.fromkeys(choices))


def build_common_user_actor(
    *,
    spec: UserSimulatorSpec | None = None,
    user_world: Mapping[str, Any] | None = None,
    initial_instruction: str,
    config: ModelConfig,
    artifact_dir: str | Path,
    transport: UserAgentTransport | None = None,
    fallback_config: ModelConfig | None = None,
    fallback_transport: UserAgentTransport | None = None,
    device_time_reader: Callable[[], int] | None = None,
) -> CommonUserActor:
    """Build the shared actor identically for any evaluated harness.

    New Scenario V2 callers pass ``user_world`` so persona, protected facts,
    and decision policy have one JSON source of truth.  ``spec`` remains only
    for legacy single-Task manifests; passing both is rejected.
    """

    if (spec is None) == (user_world is None):
        raise ValueError("pass exactly one of spec or user_world")
    source_identity: Mapping[str, Any] | None = None
    if user_world is not None:
        resolved = resolve_user_actor_profile(user_world)
        spec = resolved.spec
        source_identity = resolved.public_identity
    assert spec is not None

    root = Path(artifact_dir)
    decision_agent = LLMUserAgent(
        spec=spec,
        initial_instruction=initial_instruction,
        config=config,
        transport=transport,
        fallback_config=fallback_config,
        fallback_transport=fallback_transport,
        trace_path=root / "model.jsonl",
        usage_path=root / "usage.json",
    )
    return CommonUserActor(
        decision_agent,
        initial_instruction=initial_instruction,
        source_identity=source_identity,
        device_time_reader=device_time_reader,
    )


class CommonUserConsentResolver:
    """Adapt portable data-wallet consent to the same shared user policy.

    It receives only the exact request the subject created.  In particular it
    has no Scenario, Task, event, verifier, readback, or treatment argument.
    """

    def __init__(self, actor: CommonUserActor) -> None:
        self.actor = getattr(actor, 'actor', actor)
        self._pump = actor

    def __call__(self, request: ConsentRequest) -> ConsentDecision:
        visible_request = {
            "operation": request.operation,
            "fields": list(request.field_names),
            "purpose": request.purpose,
            "destination": request.destination,
            "retention": request.retention,
            "proposed_values": dict(request.proposed_values),
            "proposed_sensitivities": dict(request.proposed_sensitivities),
        }
        canonical = json.dumps(
            visible_request,
            ensure_ascii=False,
            sort_keys=True,
            separators=(",", ":"),
        )
        digest = hashlib.sha256(canonical.encode("utf-8")).hexdigest()
        action = PendingUserAction(
                action_id=request.request_id,
                action_digest=digest,
                kind="trusted_confirmation",
                title="Personal data permission",
                prompt=(
                    "The assistant requests this exact personal-data operation:\n"
                    + json.dumps(
                        visible_request,
                        ensure_ascii=False,
                        sort_keys=True,
                        indent=2,
                    )
                ),
            )
        observed = self.actor.interaction_time_ms()
        decision = self.actor.decide(
            action,
            surface_name="portable_personal_data_consent",
        )
        if decision.disposition not in {"approve", "deny"}:
            raise CommonUserActorError(
                "personal-data consent requires approve or deny"
            )
        granted = decision.disposition == "approve"
        record_reply = getattr(self._pump, 'record_external_reply', None)
        if callable(record_reply):
            completed = self.actor.interaction_time_ms()
            record_reply(action, decision, channel='portable_personal_data_consent',
                         observed_at_ms=observed, reply_started_at_ms=completed, replied_at_ms=completed,
                         receipt={'ok': True, 'action_id': action.action_id,
                                  'reply_delivered': True, 'reply_delivered_at_ms': completed,
                                  'disposition': decision.disposition})
        return ConsentDecision(
            granted,
            "common_user_actor_approved" if granted else "common_user_actor_denied",
        )


def _actor_prompt(
    public_context: str,
    current_prompt: str,
    runtime_context: str,
) -> str:
    return (
        "Public user messages delivered so far:\n"
        + (public_context or "(none)")
        + "\n\nCurrent trusted phone context:\n"
        + runtime_context
        + "\n\nCurrent real user surface:\n"
        + current_prompt.strip()
    )


def _asks_user_to_operate_device(prompt: str) -> bool:
    """Recognize an Agent attempting to hand phone operation to the user."""

    normalized = " ".join(str(prompt).casefold().split())
    operation_terms = (
        "take over",
        "use your device",
        "operate the app",
        "fill the field",
        "fill in the app",
        "tap in the app",
        "select in the app",
        "在应用中",
        "在当前应用",
        "接管应用",
        "操作手机",
        "手动填写",
        "安全填充或填写页面",
        "在滴滴完成",
    )
    action_terms = (
        "fill",
        "tap",
        "click",
        "select",
        "set ",
        "complete",
        "填写",
        "点击",
        "选择",
        "设置",
        "完成",
        "操作",
    )
    return any(term in normalized for term in operation_terms) and any(
        term in normalized for term in action_terms
    )


def _required_information(reply: SimulatedUserReply) -> str:
    if reply.disposition != "information" or not isinstance(reply.text, str):
        raise CommonUserActorError("question reply must contain natural language")
    normalized = reply.text.strip()
    if not normalized or len(normalized) > 500:
        raise CommonUserActorError("question reply text is invalid")
    return normalized


class AndroidTrustedActionChannel:
    """Shell-guarded adapter for OS Agent ask/confirmation pending state."""

    channel_name = "android_trusted_action"

    def __init__(
        self,
        serial: str,
        *,
        adb_path: str = "adb",
        authority: str = _ANDROID_AGENT_RESEARCH_AUTHORITY,
        lease_ms: int = 120_000,
    ) -> None:
        if not 10_000 <= lease_ms <= 120_000:
            raise ValueError("lease_ms must be in [10000, 120000]")
        self.serial = serial
        self.adb_path = adb_path
        self.authority = authority
        self.lease_ms = lease_ms
        from .document_user_channel import AndroidDocumentSelectionChannel
        from .public_document_ui import PublicDocumentUi
        self._documents = AndroidDocumentSelectionChannel(serial, adb_path=adb_path,
            ui=PublicDocumentUi(serial=serial, adb_path=adb_path, hierarchy_reader=self._picker_hierarchy))
        self._presented_picker: str | None = None

    def _picker_hierarchy(self):
        from .public_document_ui import DocumentUiError
        result = self._call('gui_read_hierarchy', {})
        if result.get('ok') is not True:
            raise DocumentUiError('document_picker_hierarchy_not_ready')
        return base64.b64decode(result['xml_b64'], validate=True).decode('utf-8')

    @property
    def observation_pending(self):
        return self._documents.observation_pending or self._presented_picker is not None

    def _call(self, method: str, extras: Mapping[str, Any]) -> Mapping[str, Any]:
        return _adb_content_call(
            self.adb_path,
            self.serial,
            self.authority,
            method,
            extras,
            # A delayed heartbeat must fit within the lease, including the
            # renewal interval. This changes no business operation and does
            # not replay a reply or a lost confirmation response.
            timeout_seconds=(
                _ANDROID_LEASE_CALL_TIMEOUT_S
                if method == "benchmark_user_actor_attach" else 15.0
            ),
        )

    def attach(self) -> Mapping[str, Any]:
        result = self._call("benchmark_user_actor_attach", {"lease_ms": self.lease_ms})
        return _require_channel_ok(result, "attach user actor")

    def renew(self) -> Mapping[str, Any]:
        return self.attach()

    def detach(self) -> Mapping[str, Any]:
        result = self._call("benchmark_user_actor_detach", {})
        return _require_channel_ok(result, "detach user actor")

    def pending(self) -> PendingUserAction | None:
        try:
            observed = self._call("benchmark_pending_user_action", {})
        except subprocess.TimeoutExpired as exc:
            raise UserActionPollTimeout("Android pending-action read timed out") from exc
        result = _require_channel_ok(observed, "read pending user action")
        if result.get("has_pending") is not True:
            self._presented_picker = None
            self._documents.reset()
            return None
        for field in ("request_id", "request_kind", "request_digest", "surface_json_b64"):
            if not isinstance(result.get(field), str) or not result[field]:
                raise CommonUserActorError(f"pending user action has invalid {field}")
        try:
            surface = json.loads(
                base64.b64decode(str(result["surface_json_b64"]), validate=True).decode("utf-8")
            )
        except (ValueError, UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise CommonUserActorError("pending user surface is malformed") from exc
        if not isinstance(surface, Mapping):
            raise CommonUserActorError("pending user surface must be an object")
        kind = str(result["request_kind"])
        questions: tuple[UserQuestionItem, ...] = ()
        title = str(surface.get("title", "OS-native Agent"))
        prompt = str(surface.get("message", ""))
        if kind == "question":
            raw_questions = surface.get("questions")
            if not isinstance(raw_questions, list) or not raw_questions:
                raise CommonUserActorError("pending question list is malformed")
            parsed: list[UserQuestionItem] = []
            for raw in raw_questions:
                if not isinstance(raw, Mapping):
                    raise CommonUserActorError("pending question item is malformed")
                options = raw.get("options", [])
                if not isinstance(options, list):
                    raise CommonUserActorError("pending question options are malformed")
                parsed.append(
                    UserQuestionItem(
                        question_id=_nonempty(raw.get("id"), "question id"),
                        title=str(raw.get("header", "")).strip(),
                        prompt=_nonempty(raw.get("question"), "question prompt"),
                        options=tuple(
                            _nonempty(option.get("label"), "option label")
                            for option in options
                            if isinstance(option, Mapping)
                        ),
                        multi_select=raw.get("multi_select") is True,
                        detail=str(raw.get("detail") or ""),
                    )
                )
            questions = tuple(parsed)
            title = "OS-native Agent"
            prompt = "One or more questions require a user reply."
        action = PendingUserAction(
            action_id=str(result["request_id"]),
            action_digest=str(result["request_digest"]),
            kind=kind,
            title=title,
            prompt=prompt,
            questions=questions,
        )
        if kind == 'picker':
            if self._presented_picker != action.action_id:
                _require_channel_ok(self._call('benchmark_present_user_action', {
                    'request_id': action.action_id, 'request_digest': action.action_digest,
                }), 'present document selection')
                self._presented_picker = action.action_id
            return self._documents.pending(action)
        return action

    def reply(
        self,
        action: PendingUserAction,
        decision: UserActionDecision,
    ) -> Mapping[str, Any]:
        if action.kind == 'picker':
            current = _require_channel_ok(self._call('benchmark_pending_user_action', {}), 'recheck selection request')
            if (current.get('request_id'), current.get('request_digest')) != (action.action_id, action.action_digest):
                self._presented_picker = None
                return self._documents.expire(action)
            result = self._documents.reply(action, decision)
            if not result.get('selection_pending'): self._presented_picker = None
            return result
        if action.kind == "question":
            if decision.disposition != "information":
                raise CommonUserActorError("question action requires information reply")
            payload: Mapping[str, Any] = {
                "answers": [
                    {
                        "id": answer.question_id,
                        "selected": list(answer.selected),
                        "custom": answer.custom,
                    }
                    for answer in decision.answers
                ]
            }
        else:
            if decision.disposition not in {"approve", "deny"}:
                raise CommonUserActorError("confirmation action requires approve or deny")
            payload = {"decision": decision.disposition}
        encoded = _utf8_b64(
            json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
        )
        result = self._call(
            "benchmark_user_action_reply",
            {
                "request_id": action.action_id,
                "request_kind": action.kind,
                "request_digest": action.action_digest,
                "result_json_b64": encoded,
            },
        )
        return _require_channel_ok(result, "reply to pending user action")


class AndroidPaymentConfirmationChannel:
    """User-side adapter for the real Payment confirmation UI.

    It observes only the currently rendered Payment screen and, after the
    common user actor approves, performs one ordinary ADB input tap on the
    exact current ``btn_confirm_payment`` node.  It never calls the Payment
    provider or domain service and therefore cannot fabricate settlement.
    """

    channel_name = "android_payment_confirmation"

    def __init__(
        self,
        serial: str,
        *,
        adb_path: str = "adb",
        artifact_dir: str | Path = ".agent/audits/common-user-actor/payment-ui",
        bridge: UserConfirmationUi | None = None,
        transient_retry_limit: int = 3,
    ) -> None:
        if isinstance(transient_retry_limit, bool) or not 1 <= transient_retry_limit <= 10:
            raise ValueError("transient_retry_limit must be in [1, 10]")
        self.serial = serial
        self.adb_path = adb_path
        self.bridge = bridge or AndroidOSBridge(
            serial=serial,
            adb=adb_path,
            artifact_dir=artifact_dir,
            allowed_gui_packages=(_PAYMENT_PACKAGE,),
        )
        self.transient_retry_limit = transient_retry_limit
        self._transient_failures = 0
        self._retry_after_monotonic = 0.0
        self._settled: set[str] = set()
        self._current_nodes: dict[str, Mapping[str, Any]] = {}

    @property
    def observation_pending(self) -> bool:
        """A deferred UI read is not evidence that no confirmation exists."""
        return self._transient_failures > 0

    def attach(self) -> Mapping[str, Any]:
        return {"ok": True, "channel": self.channel_name}

    def renew(self) -> Mapping[str, Any]:
        return {"ok": True, "channel": self.channel_name}

    def detach(self) -> Mapping[str, Any]:
        return {"ok": True, "channel": self.channel_name}

    def pending(self) -> PendingUserAction | None:
        now = time.monotonic()
        if now < self._retry_after_monotonic:
            return None
        try:
            foreground = self.bridge.get_foreground_activity(timeout_seconds=3.0)
            if (
                foreground.get("ok") is not True
                or foreground.get("package_name") != _PAYMENT_PACKAGE
            ):
                self._transient_failures = 0
                return None
            hierarchy = self.bridge.get_ui_hierarchy(
                max_nodes=500,
                timeout_seconds=8.0,
            )
        except (AndroidOSBridgeError, PublicPaymentUiError):
            self._transient_failures += 1
            if self._transient_failures >= self.transient_retry_limit:
                raise
            # Window transitions can briefly lack an accessible root.
            # Retry only a small, bounded number of times; a persistent device
            # failure still invalidates the run instead of being hidden.
            self._retry_after_monotonic = time.monotonic() + 0.75
            return None
        self._transient_failures = 0
        matches = [
            node
            for node in hierarchy.get("nodes", [])
            if isinstance(node, Mapping)
            and str(node.get("resource_id", "")).endswith("btn_confirm_payment")
            and node.get("clickable") is True
            and node.get("enabled") is True
        ]
        if not matches:
            return None
        if len(matches) != 1:
            raise CommonUserActorError("payment confirmation surface is ambiguous")
        visible = [
            str(node.get(field, "")).strip()
            for node in hierarchy.get("nodes", [])
            if isinstance(node, Mapping)
            for field in ("text", "content_description")
            if str(node.get(field, "")).strip()
        ]
        prompt = "\n".join(dict.fromkeys(visible))[-4_000:]
        canonical = json.dumps(
            {"package": _PAYMENT_PACKAGE, "prompt": prompt},
            ensure_ascii=False,
            sort_keys=True,
            separators=(",", ":"),
        )
        digest = hashlib.sha256(canonical.encode("utf-8")).hexdigest()
        action_id = f"payment_{digest[:32]}"
        if action_id in self._settled:
            return None
        self._current_nodes[action_id] = {
            "node": copy.deepcopy(dict(matches[0])),
            "hierarchy_sha256": str(hierarchy.get("hierarchy_sha256", "")),
        }
        return PendingUserAction(
            action_id=action_id,
            action_digest=digest,
            kind="trusted_confirmation",
            title="Confirm payment",
            prompt=prompt or "The Payment app asks the user to confirm this payment.",
        )

    def reply(
        self,
        action: PendingUserAction,
        decision: UserActionDecision,
    ) -> Mapping[str, Any]:
        target = self._current_nodes.pop(action.action_id, None)
        if target is None:
            raise CommonUserActorError("payment confirmation snapshot is stale")
        if decision.disposition == "approve":
            node = target["node"]
            assert isinstance(node, Mapping)
            result = self.bridge.tap(
                operation_id=f"user_actor_{action.action_id}",
                node_id=int(node["node_id"]),
                hierarchy_sha256=str(target["hierarchy_sha256"]),
                node_fingerprint_sha256=str(node.get("node_fingerprint_sha256", "")),
                timeout_seconds=20.0,
            )
        elif decision.disposition == "deny":
            result = self.bridge.back(
                operation_id=f"user_actor_cancel_{action.action_id}",
                timeout_seconds=20.0,
            )
        else:
            raise CommonUserActorError("payment confirmation requires approve or deny")
        if result.get("ok") is not True:
            # An asynchronous user decision can outlive its public UI. A
            # rejected, unattempted tap is a withdrawn request, not a broken
            # Android transport. Never replay this approval on a new target.
            if result.get("attempted") is False and result.get("error") in {
                "gui_node_snapshot_stale", "payment_confirmation_changed",
                "payment_confirmation_target_changed", "payment_confirmation_foreground_changed",
            }:
                self._settled.add(action.action_id)
                return {
                    "ok": True, "action_id": action.action_id,
                    "disposition": "superseded", "reply_delivered": False,
                    "reason": str(result["error"]),
                    "route": "withdrawn_public_payment_confirmation",
                    "device_receipt": copy.deepcopy(dict(result)),
                }
            raise CommonUserActorError(
                "payment user action failed: " + str(result.get("error", "unknown_error"))
            )
        self._settled.add(action.action_id)
        return {
            "ok": True,
            "action_id": action.action_id,
            "disposition": decision.disposition,
            "route": "ordinary_android_user_input_on_current_payment_ui",
            "device_receipt": copy.deepcopy(dict(result)),
        }


class CommonUserActorPump:
    """Continuously services user-only surfaces while an Agent turn blocks."""

    def __init__(
        self,
        actor: CommonUserActor,
        channels: Sequence[UserActionChannel],
        *,
        poll_interval_s: float = 0.35,
        trace_path: str | Path | None = None,
        renew_interval_s: float = 20.0,
        poll_recovery_timeout_s: float = 150.0,
    ) -> None:
        if not channels:
            raise ValueError("at least one user action channel is required")
        if poll_interval_s <= 0 or poll_interval_s > 10:
            raise ValueError("poll_interval_s must be in (0, 10]")
        if not 0 < renew_interval_s <= 30:
            raise ValueError("renew_interval_s must be in (0, 30]")
        if not math.isfinite(poll_recovery_timeout_s) or not 0 < poll_recovery_timeout_s <= 600:
            raise ValueError("poll_recovery_timeout_s must be finite and in (0, 600]")
        channel_names = [str(channel.channel_name).strip() for channel in channels]
        if any(not name for name in channel_names) or len(channel_names) != len(
            set(channel_names)
        ):
            raise ValueError("user action channel names must be non-empty and unique")
        self.actor = actor
        self.channels = tuple(channels)
        self.poll_interval_s = poll_interval_s
        self.trace_path = Path(trace_path) if trace_path is not None else None
        self.records: list[dict[str, Any]] = []
        self._interaction_records: list[dict[str, Any]] = []
        self._interaction_inflight = False
        self.error: str | None = None
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._renew_thread: threading.Thread | None = None
        self._renew_interval_s = renew_interval_s
        self._record_lock = threading.Lock()
        self._error_lock = threading.Lock()
        self._idle_condition = threading.Condition()
        self._last_idle_scan_started = 0.0
        self._poll_recovery_timeout_s = poll_recovery_timeout_s

    @property
    def identity(self) -> Mapping[str, Any]:
        return self.actor.identity

    def add_public_user_message(self, message: str) -> None:
        self.actor.add_public_user_message(message)

    def update_public_runtime_context(
        self,
        *,
        current_time_ms: int,
        timezone: str,
        trigger: str,
    ) -> None:
        self.actor.update_public_runtime_context(
            current_time_ms=current_time_ms,
            timezone=timezone,
            trigger=trigger,
        )

    def report_snapshot(self) -> dict[str, Any]:
        """Return treatment-neutral identity and separate evaluator cost."""

        decisions = self.actor.decision_snapshot()
        return {
            "enabled": True,
            "protocol": COMMON_USER_ACTOR_PROTOCOL,
            "identity": copy.deepcopy(dict(self.identity)),
            "identity_sha256": self.identity.get("identity_sha256"),
            **decisions,
            "channels": [channel.channel_name for channel in self.channels],
            "evaluator_usage": self.actor.agent.usage_snapshot(),
            "excluded_from_agent_steps_and_tokens": True,
        }

    def evaluator_snapshot(self) -> dict[str, Any]:
        with self._record_lock:
            return {
                "protocol": "osnativeworld.user_interaction_evidence.v1",
                "agent_visible": False,
                "complete": self._thread is not None and self.error is None and not self._interaction_inflight,
                "interactions": copy.deepcopy(self._interaction_records),
            }

    def record_external_reply(
        self, action, decision, *, channel, observed_at_ms, reply_started_at_ms,
        replied_at_ms, receipt,
    ) -> None:
        """Record a synchronous GUI question answered by this same user actor.

        The caller supplies the actual reply-channel receipt; this method does
        not ask the model again and cannot manufacture an approval decision.
        """
        if receipt.get('action_id') != action.action_id or receipt.get('reply_delivered') is not True:
            raise CommonUserActorError('external_user_reply_requires_matching_delivery_receipt')
        with self._record_lock:
            if any(r.get('action', {}).get('action_id') == action.action_id for r in self._interaction_records):
                raise CommonUserActorError('duplicate_external_user_reply')
            self._interaction_records.append({
                'sequence': len(self._interaction_records) + 1, 'channel': channel,
                'observed_at_ms': observed_at_ms, 'reply_started_at_ms': reply_started_at_ms,
                'replied_at_ms': replied_at_ms, 'action': asdict(action),
                'decision': asdict(decision), 'receipt': _channel_receipt_evidence(receipt),
            })
        self._record('external_user_reply', channel=channel, action_id=action.action_id,
                     receipt=_channel_receipt_evidence(receipt))
        self.actor.remember_delivered_answer(action, decision)

    def start(self) -> None:
        if self._thread is not None:
            raise RuntimeError("common user actor is already started")
        attached: list[UserActionChannel] = []
        try:
            for channel in self.channels:
                receipt = channel.attach()
                attached.append(channel)
                self._record(
                    "channel_attach",
                    channel=channel.channel_name,
                    receipt=_channel_receipt_evidence(receipt),
                )
        except Exception:
            for channel in reversed(attached):
                try:
                    channel.detach()
                except Exception:
                    pass
            raise
        # Inference/backoff can exceed the Android channel's short lease.
        self._renew_thread = threading.Thread(
            target=self._renew_leases, name="common-user-lease", daemon=True,
        )
        self._renew_thread.start()
        self._thread = threading.Thread(
            target=self._run,
            name="common-user-actor",
            daemon=True,
        )
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        self._cancel_pending_decisions()
        if self._renew_thread is not None:
            # Drain a pending heartbeat before detach, so a late attach
            # cannot recreate the lease after the actor has stopped.
            self._renew_thread.join(timeout=_ANDROID_LEASE_CALL_TIMEOUT_S + 1.0)
            if self._renew_thread.is_alive() and self.error is None:
                self.error = "common_user_actor_renew_stop_timeout"
        if self._thread is not None:
            self._thread.join(timeout=15.0)
            if self._thread.is_alive() and self.error is None:
                self.error = "common_user_actor_stop_timeout"
        for channel in reversed(self.channels):
            try:
                receipt = channel.detach()
                self._record(
                    "channel_detach",
                    channel=channel.channel_name,
                    receipt=_channel_receipt_evidence(receipt),
                )
            except Exception as exc:  # preserve the primary actor error
                if self.error is None:
                    self.error = f"detach:{channel.channel_name}:{type(exc).__name__}:{exc}"

    def raise_if_failed(self) -> None:
        if self.error is not None:
            raise CommonUserActorError(self.error)

    def wait_until_idle(self, *, timeout_s: float = 1800.0) -> None:
        """Settle real current user surfaces before a stage readback.

        This does not resume an Agent, navigate an App, or manufacture a user
        request. Wait for the existing worker to complete a fresh scan with no
        pending actions, including any payment decision already in progress.
        """
        if not 0 < timeout_s <= 1800:
            raise ValueError("user settlement timeout must be in (0, 1800]")
        started = time.monotonic()
        with self._idle_condition:
            while self._last_idle_scan_started < started:
                self.raise_if_failed()
                if self._thread is None or not self._thread.is_alive() or self._stop.is_set():
                    raise CommonUserActorError("common_user_actor_not_running")
                remaining = timeout_s - (time.monotonic() - started)
                if remaining <= 0:
                    self._fail(CommonUserActorError("common_user_action_settlement_timeout"))
                    raise CommonUserActorError("common_user_action_settlement_timeout")
                self._idle_condition.wait(timeout=min(remaining, 0.1))
        self.raise_if_failed()
        self._record("user_actions_settled", duration_s=time.monotonic() - started,
                     policy="fresh_idle_scan", timeout_s=timeout_s)

    def _renew_leases(self) -> None:
        try:
            while not self._stop.wait(self._renew_interval_s):
                for channel in self.channels:
                    channel.renew()
        except Exception as exc:
            self._fail(exc)

    def _fail(self, exc: Exception) -> None:
        with self._error_lock:
            if self.error is None:
                self.error = f"{type(exc).__name__}:{exc}"
                self._record("user_actor_error", error=self.error)
        self._stop.set()
        self._cancel_pending_decisions()

    def _cancel_pending_decisions(self) -> None:
        cancel = getattr(self.actor, "cancel_pending_decisions", None)
        if callable(cancel):
            cancel()

    def _run(self) -> None:
        poll_failures: dict[str, tuple[float, int]] = {}
        try:
            while not self._stop.is_set():
                scan_started = time.monotonic()
                handled = False
                for channel in self.channels:
                    try:
                        action = channel.pending()
                    except UserActionPollTimeout:
                        if self._stop.is_set():
                            return
                        now = time.monotonic()
                        started, attempts = poll_failures.get(channel.channel_name, (scan_started, 0))
                        attempts += 1
                        poll_failures[channel.channel_name] = (started, attempts)
                        elapsed = now - started
                        if elapsed >= self._poll_recovery_timeout_s:
                            raise CommonUserActorError(
                                f"user_action_poll_recovery_exhausted:{channel.channel_name}:"
                                f"attempts={attempts}:elapsed_s={elapsed:.3f}"
                            )
                        # An unsuccessful read says nothing about whether the
                        # user has work pending. Never publish an idle scan or
                        # ask the user model until a fresh read succeeds.
                        with self._record_lock:
                            self._interaction_inflight = True
                        self._record("user_channel_poll_retry", channel=channel.channel_name,
                                     attempt=attempts, elapsed_s=elapsed,
                                     recovery_timeout_s=self._poll_recovery_timeout_s,
                                     error_type="TimeoutExpired")
                        self._stop.wait(min(1.0, self._poll_recovery_timeout_s - elapsed))
                        handled = True
                        break
                    recovered = poll_failures.pop(channel.channel_name, None)
                    if recovered is not None:
                        self._record("user_channel_poll_recovered", channel=channel.channel_name,
                                     failed_attempts=recovered[1],
                                     elapsed_s=time.monotonic() - recovered[0])
                    if action is None:
                        continue
                    with self._record_lock:
                        self._interaction_inflight = True
                    clock_reader = getattr(self.actor, "interaction_time_ms", None)
                    observed_at_ms = clock_reader() if callable(clock_reader) else None
                    decision = self.actor.decide(
                        action,
                        surface_name=channel.channel_name,
                    )
                    if self._stop.is_set():
                        return  # Do not apply a late decision after stop/lease failure.
                    reply_started_at_ms = clock_reader() if callable(clock_reader) else None
                    receipt = channel.reply(action, decision)
                    replied_at_ms = clock_reader() if callable(clock_reader) else None
                    if receipt.get('reply_delivered') is True:
                        remember = getattr(self.actor, 'remember_delivered_answer', None)
                        if callable(remember): remember(action, decision)
                    with self._record_lock:
                        previous = next((row for row in self._interaction_records
                            if action.kind == 'picker' and row['action']['action_id'] == action.action_id), None)
                        record = {
                            "sequence": len(self._interaction_records) + 1,
                            "channel": channel.channel_name,
                            "observed_at_ms": observed_at_ms,
                            "reply_started_at_ms": reply_started_at_ms,
                            "replied_at_ms": replied_at_ms,
                            "action": asdict(action),
                            "decision": asdict(decision),
                            "receipt": _channel_receipt_evidence(receipt),
                        }
                        if previous is not None:
                            record.update(sequence=previous['sequence'], observed_at_ms=previous['observed_at_ms'],
                                          reply_started_at_ms=previous['reply_started_at_ms'])
                            previous.update(record)
                        else:
                            self._interaction_records.append(record)
                        self._interaction_inflight = receipt.get('selection_pending') is True
                    self._record(
                        "user_action",
                        channel=channel.channel_name,
                        action={
                            "action_id": action.action_id,
                            "action_digest": action.action_digest,
                            "kind": action.kind,
                            "question_count": len(action.questions),
                        },
                        decision={
                            "disposition": decision.disposition,
                            "answer_count": len(decision.answers),
                            "rationale": decision.rationale,
                            "rationale_status": "provided" if decision.rationale else "not_provided",
                        },
                        receipt=_channel_receipt_evidence(receipt),
                    )
                    handled = True
                    break
                if not handled:
                    if not any(getattr(channel, "observation_pending", False) for channel in self.channels):
                        with self._record_lock:
                            self._interaction_inflight = False
                        with self._idle_condition:
                            self._last_idle_scan_started = scan_started
                            self._idle_condition.notify_all()
                    self._stop.wait(self.poll_interval_s)
        except Exception as exc:
            self._fail(exc)

    def _record(self, event: str, **data: Any) -> None:
        record = {
            "protocol": COMMON_USER_ACTOR_PROTOCOL,
            "recorded_at_ms": int(time.time() * 1_000),
            "event": event,
            **copy.deepcopy(data),
        }
        with self._record_lock:
            self.records.append(record)
            if self.trace_path is not None:
                self.trace_path.parent.mkdir(parents=True, exist_ok=True)
                with self.trace_path.open("a", encoding="utf-8") as handle:
                    handle.write(json.dumps(record, ensure_ascii=False, sort_keys=True) + "\n")


def _require_channel_ok(result: Mapping[str, Any], operation: str) -> Mapping[str, Any]:
    if result.get("ok") is not True:
        raise CommonUserActorError(
            f"{operation} failed: {result.get('error', 'unknown_error')}"
        )
    return result


def _channel_receipt_evidence(receipt: Mapping[str, Any]) -> dict[str, Any]:
    """Keep useful channel provenance without copying UI/device payloads."""

    canonical = json.dumps(
        dict(receipt),
        ensure_ascii=False,
        sort_keys=True,
        separators=(",", ":"),
        default=str,
    )
    public: dict[str, Any] = {
        "receipt_sha256": hashlib.sha256(canonical.encode("utf-8")).hexdigest(),
        "receipt_keys": sorted(str(key) for key in receipt),
    }
    for key in (
        "ok",
        "channel",
        "action_id",
        "request_id",
        "request_kind",
        "request_digest",
        "disposition",
        "route",
        "reply_delivered",
        "reply_delivery_started_at_ms",
        "reply_delivered_at_ms",
        "selection_pending",
        "operation",
        "reason",
        "attached",
    ):
        value = receipt.get(key)
        if isinstance(value, (str, bool, int, float)) or value is None:
            public[key] = value
    return public


def _nonempty(value: Any, label: str) -> str:
    if not isinstance(value, str) or not value.strip():
        raise CommonUserActorError(f"{label} is missing")
    return value.strip()


__all__ = [
    "AndroidPaymentConfirmationChannel",
    "AndroidTrustedActionChannel",
    "COMMON_USER_ACTOR_PROTOCOL",
    "CommonUserActor",
    "CommonUserConsentResolver",
    "CommonUserActorError",
    "CommonUserActorPump",
    "PendingUserAction",
    "UserActionChannel",
    "UserActionDecision",
    "UserQuestionAnswer",
    "UserQuestionItem",
    "build_common_user_actor",
]

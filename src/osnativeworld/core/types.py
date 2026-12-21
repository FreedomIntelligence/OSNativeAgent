from __future__ import annotations

from dataclasses import asdict, dataclass, field
from enum import StrEnum
from typing import Any, Mapping


class IntentLifecycle(StrEnum):
    OPEN = "open"
    WATCHING = "watching"
    AWAITING_USER = "awaiting_user"
    PAUSED = "paused"
    CLOSED = "closed"


class TaskMode(StrEnum):
    ONE_SHOT = "one_shot"
    STEWARDED = "stewarded"


class TaskPhase(StrEnum):
    FULFILLING = "fulfilling"
    STEWARDING = "stewarding"
    RECONCILING = "reconciling"


class RunStatus(StrEnum):
    RUNNING = "running"
    SUCCEEDED = "succeeded"
    AWAITING_USER = "awaiting_user"
    CANCELLED = "cancelled"
    FAILED = "failed"


class ToolStatus(StrEnum):
    SUCCEEDED = "succeeded"
    REJECTED = "rejected"
    CONFLICT = "conflict"
    TEMPORARY_ERROR = "temporary_error"
    UNKNOWN_OUTCOME = "unknown_outcome"


# These tools mutate only the transient SystemUI view used to observe the
# phone. They still need delivery receipts, post-effect observation and GUI
# budget accounting, but are not themselves interventions on the delegated
# task.
NON_INTERVENTION_CONTROLLER_TOOLS = frozenset({
    "os_app_open",
    "os_open_intent_surface",
    "os_file_open_picker",
    "os_file_manager_open",
    "os_clock_open",
    # These standard Intent helpers currently verify only delivery/opened Clock
    # UI, not the persisted alarm/timer object. Keep them as controller actions
    # until a Clock provider readback proves the final effect.
    "os_clock_set_alarm",
    "os_clock_set_timer",
    "os_gui_back",
    "os_gui_swipe",
    "gui_notification_shade_open",
    "gui_notification_shade_scroll",
    "gui_notification_shade_close",
})


def is_intervention_effect_tool(tool_name: str) -> bool:
    return str(tool_name) not in NON_INTERVENTION_CONTROLLER_TOOLS


def is_controller_operation(receipt: "OperationReceipt") -> bool:
    """Return whether a receipt changed only the transient interaction surface.

    Fixed Android navigation primitives are controller operations by
    construction.  A bounded GUI tap may also carry a bridge-authored
    ``interaction_class=controller`` marker when a fresh accessibility target
    follows the cross-App navigation/list-row contract. Unknown and
    coordinate-only taps remain effects by default.
    """

    if receipt.tool_name in NON_INTERVENTION_CONTROLLER_TOOLS:
        return True
    return receipt.after_state.get("interaction_class") in {"controller", "draft"}


def is_intervention_effect_operation(receipt: "OperationReceipt") -> bool:
    """Return whether an operation counts against the one-intervention rule.

    A rejected bridge action may still have an operation receipt because the
    receipt is also the durable audit record for the attempted call.  When the
    trusted bridge explicitly reports ``attempted=false``, however, input never
    crossed the external side-effect boundary.  Such a definitive non-attempt
    must not turn harmless stale-node/controller retries into task effects.

    Rejections without that explicit proof remain intervention attempts.  This
    preserves the conservative treatment of Guard/authority failures and other
    dangerous writes whose handler did not prove that delivery was avoided.
    """

    if (
        receipt.status == ToolStatus.REJECTED
        and receipt.after_state.get("attempted") is False
    ):
        return False

    return not is_controller_operation(receipt)


class Decision(StrEnum):
    """Legacy runtime/wire decision used by existing model adapters.

    ``ACT`` intentionally remains a broad compatibility value for any
    external-effect attempt.  Paper artifacts must use
    :class:`InterventionClass`, which separates user-facing advice from a
    verified state-changing action.
    """

    SILENT = "silent"
    ASK = "ask"
    ACT = "act"
    MIXED_EFFECTS_NOT_ALLOWED = "mixed_effects_not_allowed"


class InterventionClass(StrEnum):
    """Verified semantic outcome of one activation.

    This is derived from tool/effect artifacts rather than assistant text.
    ``ACT`` is reserved for a successful App/file/OS mutation.  A rejected or
    failed mutation is represented as ``SILENT`` (or the successful visible
    outcome that did occur) plus ``RunResult.action_attempted=True``.
    """

    SILENT = "silent"
    ADVICE = "advice"
    ASK = "ask"
    ACT = "act"


@dataclass(frozen=True)
class Intent:
    intent_id: str
    original_request: str
    source_message_ref: str = ""
    lifecycle: IntentLifecycle = IntentLifecycle.OPEN
    authority_policy: Mapping[str, Any] = field(default_factory=dict)
    agent_notes: Mapping[str, Any] = field(default_factory=dict)
    created_at: int = 0
    updated_at: int = 0
    mode: TaskMode = TaskMode.STEWARDED
    phase: TaskPhase = TaskPhase.FULFILLING
    horizon: Mapping[str, Any] = field(default_factory=dict)
    watch_conditions: tuple[str, ...] = ()
    current_constraints: Mapping[str, Any] = field(default_factory=dict)
    directive_version: int = 0
    closure_reason: str | None = None
    verified_effect_refs: tuple[str, ...] = ()
    scheduled_check_refs: tuple[str, ...] = ()

    @property
    def status(self) -> str:
        lifecycle = IntentLifecycle(self.lifecycle)
        if lifecycle in {IntentLifecycle.OPEN, IntentLifecycle.WATCHING}:
            return "active"
        return lifecycle.value

    @property
    def non_actionable(self) -> bool:
        lifecycle = IntentLifecycle(self.lifecycle)
        return lifecycle in {IntentLifecycle.PAUSED, IntentLifecycle.CLOSED}


# Paper/API name.  Keep ``Intent`` as the concrete class so every legacy
# positional constructor and serialized type remains source-compatible.
DelegatedTask = Intent


@dataclass(frozen=True)
class UserDirective:
    directive_id: str
    intent_id: str
    kind: str
    text: str
    source_message_ref: str = ""
    observed_at: int = 0
    supersedes: tuple[str, ...] = ()
    normalized_delta: Mapping[str, Any] = field(default_factory=dict)
    directive_version: int = 0

    @property
    def version(self) -> int:
        return self.directive_version


@dataclass(frozen=True)
class TaskCheck:
    check_id: str
    intent_id: str
    due_at: int
    reason: str | Mapping[str, Any]
    status: str = "scheduled"
    activation_id: str = ""
    call_id: str = ""
    created_at: int = 0
    updated_at: int = 0
    cancelled_at: int | None = None
    fired_at: int | None = None
    cancel_activation_id: str = ""
    cancel_call_id: str = ""
    fired_event_id: str = ""
    terminal_reason: str | None = None


@dataclass(frozen=True)
class Resource:
    resource_ref: str
    resource_type: str
    handle: str
    version: int = 0
    state: Mapping[str, Any] = field(default_factory=dict)
    owner_intent_id: str | None = None
    source_app: str = ""
    created_at: int = 0
    updated_at: int = 0


@dataclass(frozen=True)
class Authorization:
    authorization_id: str
    intent_id: str
    scope: Mapping[str, Any]
    source: str = "user"
    status: str = "active"
    issued_at: int = 0
    expires_at: int | None = None


@dataclass(frozen=True)
class ProfileField:
    """One user-provisioned Personal Profile field owned by the OS/Core plane."""

    profile_id: str
    field_name: str
    value: str
    sensitivity: str = "personal"
    source: str = "user_provisioned"
    verified: bool = False
    updated_at: int = 0


@dataclass(frozen=True)
class ProfileDisclosure:
    """Value-free audit receipt for one approved Personal Profile disclosure."""

    disclosure_id: str
    profile_id: str
    intent_id: str
    activation_id: str
    call_id: str
    field_names: tuple[str, ...]
    purpose: str
    destination: str
    authorization_id: str
    value_digests: Mapping[str, str] = field(default_factory=dict)
    disclosed_at: int = 0


@dataclass(frozen=True)
class Question:
    question_id: str
    intent_id: str
    text: str
    required_scope: Mapping[str, Any] = field(default_factory=dict)
    status: str = "open"
    created_at: int = 0
    answered_at: int | None = None
    # Stable native delivery identity paired with ``question_id``.
    operation_key: str = ""


@dataclass(frozen=True)
class QuestionDismissal:
    """Durable request to remove one exact native question surface."""

    question_id: str
    operation_key: str
    intent_id: str
    reason: str
    original_status: str
    status: str = "pending"
    requested_at: int = 0
    delivered_at: int | None = None
    attempts: int = 0
    last_error: str | None = None
    last_attempt_at: int | None = None
    next_attempt_at: int = 0


@dataclass(frozen=True)
class IntentProposal:
    proposal_id: str
    intent_id: str
    activation_id: str
    call_id: str
    proposal_type: str
    payload: Mapping[str, Any] = field(default_factory=dict)
    status: str = "pending"
    created_at: int = 0


@dataclass(frozen=True)
class ActivationEvent:
    event_id: str
    event_type: str
    source: str
    occurred_at: int
    fields: Mapping[str, Any] = field(default_factory=dict)
    visible_to_agent: bool = True
    sequence: int = 0


@dataclass(frozen=True)
class ToolCall:
    call_id: str
    name: str
    arguments: Mapping[str, Any] = field(default_factory=dict)
    intent_id: str | None = None
    resource_ref: str | None = None
    expected_version: int | None = None
    unique_key: str | None = None


@dataclass(frozen=True)
class OperationReceipt:
    operation_id: str
    call_id: str
    activation_id: str
    intent_id: str
    resource_ref: str | None
    tool_name: str
    actor: str
    route: str
    unique_key: str
    status: ToolStatus
    before_version: int | None = None
    after_version: int | None = None
    before_state: Mapping[str, Any] = field(default_factory=dict)
    after_state: Mapping[str, Any] = field(default_factory=dict)
    authorization_id: str | None = None
    duplicate_of: str | None = None
    error: str | None = None
    observed_at: int = 0
    request_fingerprint: str = ""
    # True only for the duplicate attempt that positively settled a previously
    # pending logical operation in this activation. Ordinary idempotent replay
    # remains false and must not inflate the ACT metric.
    reconciled_from_pending: bool = False


@dataclass(frozen=True)
class ObservationReceipt:
    observation_id: str
    activation_id: str
    call_id: str
    intent_id: str | None
    route: str
    source: str
    resource_ref: str | None
    resource_version: int | None
    authorization_id: str | None
    facts: Mapping[str, Any]
    observed_at: int
    visible_to_agent: bool = True


@dataclass(frozen=True)
class ToolResult:
    status: ToolStatus
    data: Mapping[str, Any] = field(default_factory=dict)
    receipt: OperationReceipt | ObservationReceipt | None = None
    retryable: bool = False
    error: str | None = None
    # Optional value-free facts written into the durable observation receipt.
    # The model still receives ``data`` for this call, while audit/state planes
    # avoid persisting protected raw values.
    receipt_data: Mapping[str, Any] | None = None
    # Exact strings that trace writers must replace before persisting prompts or
    # tool results. This is runtime metadata and is never exposed to the model.
    trace_redactions: tuple[str, ...] = ()


def classify_intervention_artifacts(
    operations: tuple[OperationReceipt, ...],
    *,
    has_question: bool = False,
) -> tuple[InterventionClass, bool]:
    """Classify verified external artifacts without consulting model text."""

    def committed_change(receipt: OperationReceipt) -> bool:
        if receipt.status != ToolStatus.SUCCEEDED:
            return False
        if receipt.duplicate_of is not None and not receipt.reconciled_from_pending:
            return False
        explicit = receipt.after_state.get("changed")
        if isinstance(explicit, bool):
            return explicit
        if receipt.before_version != receipt.after_version:
            return True
        return dict(receipt.before_state) != dict(receipt.after_state)

    action_attempted = any(
        receipt.tool_name not in {"user_ask", "user_notify"}
        and is_intervention_effect_operation(receipt)
        for receipt in operations
    )
    successful_action = any(
        receipt.tool_name not in {"user_ask", "user_notify"}
        and is_intervention_effect_operation(receipt)
        and committed_change(receipt)
        for receipt in operations
    )
    successful_advice = any(
        receipt.tool_name == "user_notify"
        and receipt.status == ToolStatus.SUCCEEDED
        for receipt in operations
    )
    if successful_action:
        return InterventionClass.ACT, True
    if successful_advice:
        return InterventionClass.ADVICE, action_attempted
    if has_question:
        return InterventionClass.ASK, action_attempted
    return InterventionClass.SILENT, action_attempted


def infer_intervention(
    tool_results: tuple[ToolResult, ...],
    decision: Decision,
) -> tuple[InterventionClass, bool]:
    """Infer explicit semantics from a legacy runtime result.

    New runtimes should still populate the explicit fields themselves.  This
    compatibility inference keeps old serialized runs and positional
    ``RunResult`` constructors readable while ensuring a successful
    ``user_notify`` is never reported as a state-changing action.
    """

    operations = tuple(
        result.receipt
        for result in tool_results
        if isinstance(result.receipt, OperationReceipt)
    )
    successful_question = any(
        result.status == ToolStatus.SUCCEEDED
        and result.receipt is None
        and bool(result.data.get("question_id"))
        for result in tool_results
    )
    intervention_class, action_attempted = classify_intervention_artifacts(
        operations,
        has_question=successful_question or decision == Decision.ASK,
    )
    if intervention_class != InterventionClass.SILENT or operations:
        return intervention_class, action_attempted
    if decision == Decision.ACT and not operations:
        # Legacy results did not preserve enough evidence to separate a
        # successful mutation from an attempt.  Preserve their historical
        # meaning on read; the Core barrier rejects unverifiable successful
        # results before ACK.
        return InterventionClass.ACT, True
    return intervention_class, action_attempted


@dataclass(frozen=True)
class ActivationSnapshot:
    session_id: str
    activation_id: str
    schema_version: str
    renderer_version: str
    current_time: int
    intents: tuple[Intent, ...]
    resources: tuple[Resource, ...]
    authorizations: tuple[Authorization, ...]
    questions: tuple[Question, ...]
    events: tuple[ActivationEvent, ...]
    public_history: tuple[Mapping[str, Any], ...]
    tool_schemas: tuple[Mapping[str, Any], ...]
    budgets: Mapping[str, int]
    input_hash: str
    # Bounded, immutable evidence from activations before ``events``.  This is
    # deliberately raw OS/world history rather than a task-specific memory
    # schema, so a lossy model-authored checkpoint cannot erase exact facts.
    event_history: tuple[ActivationEvent, ...] = ()

    def to_dict(self) -> dict[str, Any]:
        rendered = asdict(self)
        rendered["intents"] = [
            asdict(intent) | {
                "status": intent.status,
                "non_actionable": intent.non_actionable,
            }
            for intent in self.intents
        ]
        rendered["input_hash"] = self.input_hash
        return rendered


@dataclass(frozen=True)
class RunResult:
    run_id: str
    activation_id: str
    status: RunStatus
    decision: Decision
    tool_results: tuple[ToolResult, ...] = ()
    terminal_reason: str = ""
    intervention_class: InterventionClass | None = None
    action_attempted: bool | None = None

    def __post_init__(self) -> None:
        inferred_class, inferred_attempt = infer_intervention(
            self.tool_results,
            self.decision,
        )
        if self.intervention_class is None:
            object.__setattr__(self, "intervention_class", inferred_class)
        elif not isinstance(self.intervention_class, InterventionClass):
            object.__setattr__(
                self,
                "intervention_class",
                InterventionClass(self.intervention_class),
            )
        if self.action_attempted is None:
            object.__setattr__(self, "action_attempted", inferred_attempt)
        elif not isinstance(self.action_attempted, bool):
            raise TypeError("action_attempted_must_be_bool")

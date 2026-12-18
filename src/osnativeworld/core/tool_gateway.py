from __future__ import annotations

import time
import threading
import uuid
from dataclasses import dataclass, field, replace
from typing import Any, Callable, Mapping

from .intent_store import IntentStore
from .question_identity import user_question_id, user_question_operation_id
from .session_ingress import validate_bounded_authorization_scope
from .serde import canonical_json, digest
from .trace import Trace
from .types import (
    ActivationSnapshot,
    Decision,
    IntentLifecycle,
    ObservationReceipt,
    OperationReceipt,
    Question,
    ToolCall,
    ToolResult,
    ToolStatus,
)


Handler = Callable[[ToolCall, Mapping[str, Any]], Any]
Reconciler = Callable[[ToolCall, OperationReceipt, Mapping[str, Any]], Any]


@dataclass(frozen=True)
class ResourceRefresh:
    """Verified monotonic projection of a read into one Core Resource."""

    resource_ref: str
    expected_version: int
    version: int
    state: Mapping[str, Any]


ResourceProjector = Callable[
    [ToolCall, Mapping[str, Any], Mapping[str, Any]],
    ResourceRefresh,
]


_PENDING_EFFECT_STATUSES = {
    ToolStatus.TEMPORARY_ERROR,
    ToolStatus.UNKNOWN_OUTCOME,
}

_EXACT_ONE_SHOT_SCOPE_KEYS = {
    "tools",
    "resources",
    "arguments",
    "expected_version",
    "max_uses",
    "valid_for_ms",
}


_PAUSED_INTERNAL_LIFECYCLE_TOOLS = frozenset({
    "task_schedule_check",
    "task_cancel_check",
})


_EXECUTION_MODE_BY_LEGACY_ROUTE = {
    "android_intent": "android_intent",
    "bounded_gui": "gui_fallback",
    "gui": "gui_fallback",
    "gui_fallback": "gui_fallback",
    "public_android_intent": "android_intent",
    "system_ui": "user_mediated",
    "user_mediated": "user_mediated",
}


def _tool_metadata_value(name: str, value: Any, default: str) -> str:
    """Normalize extensible manifest metadata without inventing a closed registry."""

    if value is None:
        return default
    if not isinstance(value, str) or not value.strip():
        raise ValueError(f"invalid_tool_metadata:{name}")
    return value.strip()


@dataclass
class ToolSpec:
    name: str
    handler: Handler
    read_only: bool = True
    side_effect: bool = False
    requires_authorization: bool = False
    protected_data: bool = False
    route: str = "structured_capability"
    description: str = ""
    input_schema: Mapping[str, Any] = field(default_factory=dict)
    internal: bool = False
    requires_intent: bool = False
    reconciler: Reconciler | None = None
    idempotency_scope: str = "request"
    resource_projector: ResourceProjector | None = None
    risk: str | None = None
    execution_mode: str | None = None
    execution_identity: str | None = None
    fallback_policy: str | None = None
    verification: str | None = None

    def __post_init__(self) -> None:
        explicit_verification = self.verification is not None
        legacy_route = self.route.strip().lower() if isinstance(self.route, str) else ""
        default_mode = _EXECUTION_MODE_BY_LEGACY_ROUTE.get(legacy_route, "typed_direct")
        default_risk = "R2" if self.side_effect else ("R1" if self.internal else "R0")
        default_verification = (
            "operation_or_delivery_receipt"
            if self.side_effect
            else ("core_state_transition" if self.internal else "observation_receipt")
        )
        self.risk = _tool_metadata_value("risk", self.risk, default_risk)
        self.execution_mode = _tool_metadata_value(
            "execution_mode", self.execution_mode, default_mode)
        self.execution_identity = _tool_metadata_value(
            "execution_identity", self.execution_identity, "agent_core")
        self.fallback_policy = _tool_metadata_value(
            "fallback_policy", self.fallback_policy, "never")
        self.verification = _tool_metadata_value(
            "verification", self.verification, default_verification)
        if self.execution_mode == "gui_fallback" and not explicit_verification:
            raise ValueError("gui_fallback_requires_explicit_verification")
        if self.fallback_policy != "never" and not explicit_verification:
            raise ValueError("fallback_policy_requires_explicit_verification")

    def intent_required(self) -> bool:
        required = self.input_schema.get("required", [])
        return self.requires_intent or (
            isinstance(required, (list, tuple)) and "intent_id" in required
        )

    def schema(self) -> dict[str, Any]:
        input_schema = dict(self.input_schema)
        properties = dict(input_schema.get("properties") or {})
        required = list(input_schema.get("required") or [])
        if self.intent_required():
            properties.setdefault("intent_id", {"type": "string"})
            if "intent_id" not in required:
                required.append("intent_id")
        # Idempotency is a Core responsibility. Programmatic callers may still
        # provide a compatibility key through ToolCall, but models never see or
        # choose this field in the public schema.
        if self.side_effect:
            required = [field for field in required if field != "unique_key"]
            properties.pop("unique_key", None)
        input_schema["properties"] = properties
        input_schema["required"] = required
        return {
            "name": self.name,
            "description": self.description,
            "read_only": self.read_only,
            "side_effect": self.side_effect,
            "requires_authorization": self.requires_authorization,
            "protected_data": self.protected_data,
            "route": self.route,
            "internal": self.internal,
            "requires_intent": self.intent_required(),
            "idempotency_scope": self.idempotency_scope if self.side_effect else None,
            "risk": self.risk,
            "execution_mode": self.execution_mode,
            "execution_identity": self.execution_identity,
            "fallback_policy": self.fallback_policy,
            "verification": self.verification,
            "input_schema": input_schema,
        }


class ToolGateway:
    """Single guarded entry point for observations, questions, and writes."""

    def __init__(self, store: IntentStore, *, session_id: str, allowed_tools: set[str] | None = None):
        self.store = store
        self.session_id = session_id
        self._specs: dict[str, ToolSpec] = {}
        self._allowed = allowed_tools
        self._lock = threading.RLock()
        self._active_run: str | None = None
        self._terminal = False
        self._activation: ActivationSnapshot | None = None
        self._activation_manifest_enforced = False
        self._activation_tool_names: frozenset[str] = frozenset()
        self._trace: Trace | None = None
        self._deadline_monotonic: float | None = None

    def register(self, spec: ToolSpec | None = None, *, name: str | None = None, handler: Handler | None = None,
                 read_only: bool = True, side_effect: bool = False, requires_authorization: bool = False,
                 protected_data: bool = False,
                 route: str = "structured_capability", description: str = "",
                 input_schema: Mapping[str, Any] | None = None, internal: bool = False,
                 requires_intent: bool = False, reconciler: Reconciler | None = None,
                 idempotency_scope: str = "request",
                 resource_projector: ResourceProjector | None = None,
                 risk: str | None = None, execution_mode: str | None = None,
                 execution_identity: str | None = None, fallback_policy: str | None = None,
                 verification: str | None = None) -> ToolSpec:
        if spec is None:
            if not name or handler is None:
                raise TypeError("register requires a ToolSpec or name + handler")
            spec = ToolSpec(
                name=name,
                handler=handler,
                read_only=read_only,
                side_effect=side_effect,
                requires_authorization=requires_authorization,
                protected_data=protected_data,
                route=route,
                description=description,
                input_schema=input_schema or {},
                internal=internal,
                requires_intent=requires_intent,
                reconciler=reconciler,
                idempotency_scope=idempotency_scope,
                resource_projector=resource_projector,
                risk=risk,
                execution_mode=execution_mode,
                execution_identity=execution_identity,
                fallback_policy=fallback_policy,
                verification=verification,
            )
        if spec.internal and (spec.read_only or spec.side_effect):
            raise ValueError("internal tools must be non-read-only and non-side-effecting")
        if spec.protected_data and (
            spec.internal
            or not spec.read_only
            or spec.side_effect
            or not spec.requires_authorization
        ):
            raise ValueError(
                "protected_data_tools_must_be_authorized_read_only_observations"
            )
        if spec.reconciler is not None and not spec.side_effect:
            raise ValueError("only side-effecting tools may register a reconciler")
        if spec.idempotency_scope not in {"request", "event"}:
            raise ValueError("unsupported idempotency scope")
        if spec.idempotency_scope != "request" and not spec.side_effect:
            raise ValueError("only side-effecting tools may use a non-request idempotency scope")
        if spec.resource_projector is not None and (not spec.read_only or spec.side_effect or spec.internal):
            raise ValueError("resource projectors are only valid for read-only tools")
        if spec.name in self._specs:
            raise ValueError(f"duplicate tool: {spec.name}")
        self._specs[spec.name] = spec
        return spec

    def schemas(self) -> list[dict[str, Any]]:
        names = self._allowed if self._allowed is not None else set(self._specs)
        return [self._specs[n].schema() for n in sorted(names) if n in self._specs]

    def start_run(self, activation: ActivationSnapshot, *, run_id: str | None = None) -> str:
        with self._lock:
            if activation.session_id != self.session_id:
                raise ValueError("activation_out_of_session")
            if self._active_run is not None:
                raise RuntimeError("a session can run only one activation at a time")
            self._active_run = run_id or f"run_{uuid.uuid4().hex}"
            self._terminal = False
            self._activation = activation
            self._activation_manifest_enforced = bool(activation.tool_schemas)
            self._activation_tool_names = frozenset(
                name
                for schema in activation.tool_schemas
                if isinstance(schema, Mapping)
                for name in [str(schema.get("name", "")).strip()]
                if name
            )
            self._trace = Trace(self._active_run, activation.activation_id)
            self._trace.append("run_start", input_hash=activation.input_hash)
            self._deadline_monotonic = time.monotonic() + (
                int(activation.budgets.get("deadline_ms", 30_000)) / 1_000
            )
            return self._active_run

    def end_run(self, status: str = "completed") -> None:
        with self._lock:
            if self._trace:
                self._trace.append("run_terminal", status=status)
            self._active_run = None
            self._activation = None
            self._activation_manifest_enforced = False
            self._activation_tool_names = frozenset()
            self._terminal = False
            self._deadline_monotonic = None

    @property
    def trace(self) -> Trace | None:
        return self._trace

    @property
    def terminal(self) -> bool:
        return self._terminal

    def invoke_batch(self, calls: list[ToolCall]) -> list[ToolResult]:
        """Preflight a model tool batch, especially ask + side-effect mixing."""
        with self._lock:
            if self._active_run is None or self._activation is None:
                return [ToolResult(ToolStatus.REJECTED, error="no_active_run") for _ in calls]
            if self._terminal:
                return [ToolResult(ToolStatus.REJECTED, error="run_is_terminal") for _ in calls]
            try:
                specs = [self._spec_for(call.name) for call in calls]
            except ValueError as exc:
                return [ToolResult(ToolStatus.REJECTED, error=str(exc)) for _ in calls]
            has_ask = any(call.name == "user_ask" for call in calls)
            has_effect = any(spec.side_effect for spec in specs if spec.name != "user_ask")
            if has_ask and has_effect:
                if self._trace:
                    self._trace.append("tool_batch_rejected", reason=Decision.MIXED_EFFECTS_NOT_ALLOWED.value,
                                       calls=[c.call_id for c in calls])
                return [
                    self._reject_effect_attempt(call, spec, "mixed_effects_not_allowed")
                    if spec.side_effect and call.name != "user_ask"
                    else ToolResult(ToolStatus.REJECTED, error="mixed_effects_not_allowed")
                    for call, spec in zip(calls, specs)
                ]
            gui_effect_indices = [
                index
                for index, spec in enumerate(specs)
                if spec.side_effect and spec.execution_mode == "gui_fallback"
            ]
            has_gui_observation = any(
                not spec.side_effect and spec.execution_mode == "gui_fallback"
                for spec in specs
            )
            blocked_gui_effects: dict[int, str] = {}
            if has_gui_observation:
                blocked_gui_effects.update({
                    index: "gui_observe_then_act_requires_next_turn"
                    for index in gui_effect_indices
                })
            elif len(gui_effect_indices) > 1:
                blocked_gui_effects.update({
                    index: "one_gui_effect_per_model_turn"
                    for index in gui_effect_indices[1:]
                })
            if blocked_gui_effects and self._trace:
                self._trace.append(
                    "gui_tool_batch_guarded",
                    calls=[calls[index].call_id for index in blocked_gui_effects],
                    reasons=[blocked_gui_effects[index] for index in blocked_gui_effects],
                )
            results: list[ToolResult] = []
            for index, (call, spec) in enumerate(zip(calls, specs)):
                if index in blocked_gui_effects:
                    result = self._reject_effect_attempt(
                        call,
                        spec,
                        blocked_gui_effects[index],
                    )
                else:
                    result = self.invoke(call)
                results.append(result)
                if self._terminal:
                    break
            return results

    def invoke(self, call: ToolCall) -> ToolResult:
        with self._lock:
            if self._active_run is None or self._activation is None:
                return ToolResult(ToolStatus.REJECTED, error="no_active_run")
            if self._terminal:
                return ToolResult(ToolStatus.REJECTED, error="run_is_terminal")
            if self.deadline_remaining_seconds() <= 0:
                return ToolResult(ToolStatus.TEMPORARY_ERROR, error="deadline_exceeded")
            try:
                spec = self._spec_for(call.name)
            except ValueError as exc:
                return ToolResult(ToolStatus.REJECTED, error=str(exc))
            if self._trace:
                self._trace.append("tool_call", call_id=call.call_id, logical_tool=call.name,
                                   intent_id=call.intent_id, resource_ref=call.resource_ref)
            if call.name == "user_ask":
                return self._ask(call, spec)
            if spec.internal:
                return self._internal(call, spec)
            if not spec.read_only:
                return self._write(call, spec)
            return self._observe(call, spec)

    def deadline_remaining_seconds(self) -> float:
        deadline = getattr(self, "_deadline_monotonic", None)
        if deadline is None:
            return 0.0
        return max(0.0, deadline - time.monotonic())

    def _spec_for(self, name: str) -> ToolSpec:
        if self._allowed is not None and name not in self._allowed:
            raise ValueError(f"tool_not_allowed:{name}")
        if name not in self._specs:
            raise ValueError(f"unknown_tool:{name}")
        # Empty manifests are retained as a legacy/programmatic compatibility
        # mode. Once an activation publishes any model-visible tool, however,
        # that immutable manifest is the exact invocation ceiling.
        if self._activation_manifest_enforced and name not in self._activation_tool_names:
            raise ValueError(f"tool_not_in_activation:{name}")
        return self._specs[name]

    def _validate_frozen_intent(self, call: ToolCall) -> str | None:
        if not call.intent_id:
            return None
        if not self.store.intent_belongs_to_session(call.intent_id, self.session_id):
            raise ValueError("intent_out_of_session")
        if self._activation is not None:
            snapshotted = next((
                intent
                for intent in self._activation.intents
                if intent.intent_id == call.intent_id
            ), None)
            if snapshotted is None:
                raise ValueError("intent_not_in_activation")
        return call.intent_id

    def _validate_intent(self, call: ToolCall) -> str | None:
        intent_id = self._validate_frozen_intent(call)
        if intent_id is None:
            return None
        snapshotted = None
        if self._activation is not None:
            snapshotted = next(
                intent
                for intent in self._activation.intents
                if intent.intent_id == intent_id
            )
        intent = self.store.get_intent(intent_id)
        if (
            snapshotted is not None
            and intent.directive_version != snapshotted.directive_version
        ):
            raise ValueError("intent_directive_version_changed_since_activation")
        if intent.lifecycle == IntentLifecycle.CLOSED:
            raise ValueError("intent_closed")
        return intent_id

    def _activation_directive_version(self, intent_id: str) -> int:
        if self._activation is None:
            raise ValueError("no_active_run")
        return self._activation_intent_directive_version(self._activation, intent_id)

    @staticmethod
    def _activation_intent_directive_version(
        activation: ActivationSnapshot,
        intent_id: str,
    ) -> int:
        snapshotted = next((
            intent
            for intent in activation.intents
            if intent.intent_id == intent_id
        ), None)
        if snapshotted is None:
            raise ValueError("intent_not_in_activation")
        return snapshotted.directive_version

    def _intent_is_paused(
        self,
        intent_id: str,
        *,
        activation: ActivationSnapshot | None = None,
    ) -> bool:
        snapshot = activation if activation is not None else self._activation
        if snapshot is not None:
            snapshotted = next((
                intent for intent in snapshot.intents
                if intent.intent_id == intent_id
            ), None)
            if snapshotted is not None and snapshotted.lifecycle.value == "paused":
                return True
        return self.store.get_intent(intent_id).lifecycle.value == "paused"

    @staticmethod
    def _paused_error(operation_class: str) -> str:
        return f"intent_paused_non_actionable:{operation_class}"

    def _validate_resource(self, call: ToolCall, *, intent_id: str | None = None,
                           for_write: bool = False):
        if not call.resource_ref:
            return None
        if not self.store.resource_belongs_to_session(call.resource_ref, self.session_id):
            raise ValueError("resource_out_of_session")
        if (
            self._activation is not None
            and call.resource_ref
            not in {resource.resource_ref for resource in self._activation.resources}
        ):
            raise ValueError("resource_not_in_activation")
        resource = self.store.get_resource(call.resource_ref)
        if for_write and resource.owner_intent_id and resource.owner_intent_id != intent_id:
            raise ValueError("resource_not_owned_by_intent")
        return resource

    def _unique_key(self, call: ToolCall, spec: ToolSpec) -> str:
        if spec.idempotency_scope == "event" and call.unique_key:
            raise ValueError("core_owned_idempotency_key")
        if call.unique_key and call.unique_key.startswith("__osnative_"):
            raise ValueError("reserved_idempotency_key")
        if call.unique_key:
            return call.unique_key
        return self._derived_unique_key(call, spec)

    def _derived_unique_key(self, call: ToolCall, spec: ToolSpec) -> str:
        assert self._activation is not None
        trigger_event_ids = [event.event_id for event in self._activation.events]
        if spec.idempotency_scope == "event" and trigger_event_ids:
            # Advice is at most once per durable native episode. The model may
            # phrase a retry differently, but that must never create a second
            # real notification; the request fingerprint will fail closed.
            return "__osnative_effect__:" + digest({
                "session_id": self.session_id,
                "tool_name": spec.name,
                "intent_id": call.intent_id,
                "resource_ref": call.resource_ref,
                "trigger_event_ids": trigger_event_ids,
            })
        latest_by_source: dict[str, ObservationReceipt] = {}
        for observation in self.store.list_observations(self.session_id):
            if (observation.activation_id == self._activation.activation_id
                    and observation.intent_id == call.intent_id
                    and observation.visible_to_agent):
                latest_by_source[observation.source] = observation
        # Transport identifiers are excluded. Immutable trigger IDs and current
        # public evidence distinguish real-world episodes while retries of the
        # same episode converge across activations and process restarts.
        return "__osnative_effect__:" + digest({
            "session_id": self.session_id,
            "tool_name": spec.name,
            "intent_id": call.intent_id,
            "resource_ref": call.resource_ref,
            "arguments": dict(call.arguments),
            "trigger_event_ids": trigger_event_ids,
            "current_evidence": {
                source: {
                    "resource_ref": observation.resource_ref,
                    "resource_version": observation.resource_version,
                    "facts": dict(observation.facts),
                }
                for source, observation in sorted(latest_by_source.items())
            },
        })

    def _rejection_key(self, call: ToolCall, spec: ToolSpec, error: str) -> str:
        """Keep rejected attempts from reserving the future valid effect key."""

        assert self._activation is not None
        return "__osnative_rejected__:" + digest({
            "session_id": self.session_id,
            "activation_id": self._activation.activation_id,
            "call_id": call.call_id,
            "tool_name": spec.name,
            "intent_id": call.intent_id,
            "resource_ref": call.resource_ref,
            "expected_version": call.expected_version,
            "arguments": dict(call.arguments),
            "error": error,
        })

    @staticmethod
    def _request_fingerprint(call: ToolCall, spec: ToolSpec) -> str:
        return digest({
            "tool_name": spec.name,
            "intent_id": call.intent_id,
            "resource_ref": call.resource_ref,
            "expected_version": call.expected_version,
            "arguments": dict(call.arguments),
        })

    def _duplicate_result(self, call: ToolCall, spec: ToolSpec, intent_id: str,
                          unique_key: str) -> ToolResult | None:
        duplicate = self.store.get_operation_by_unique_key(self.session_id, unique_key)
        if duplicate is None:
            return None
        fingerprint = self._request_fingerprint(call, spec)
        mismatch = (duplicate.intent_id != intent_id
                    or duplicate.tool_name != spec.name
                    or duplicate.request_fingerprint != fingerprint)
        receipt_resource_ref = call.resource_ref if mismatch else duplicate.resource_ref
        assert self._activation is not None
        attempt_key = "__osnative_attempt__:" + digest({
            "session_id": self.session_id,
            "logical_key": unique_key,
            "activation_id": self._activation.activation_id,
            "call_id": call.call_id,
        })
        if not mismatch:
            prior_status = duplicate.status
            duplicate = self._reconcile_pending(call, spec, duplicate)
            reconciled_from_pending = (
                prior_status in _PENDING_EFFECT_STATUSES
                and duplicate.status == ToolStatus.SUCCEEDED
            )
            receipt_resource_ref = duplicate.resource_ref
        else:
            reconciled_from_pending = False
        existing_attempt = self.store.get_operation_by_unique_key(self.session_id, attempt_key)
        if existing_attempt is not None:
            if (existing_attempt.activation_id != self._activation.activation_id
                    or existing_attempt.call_id != call.call_id
                    or existing_attempt.intent_id != intent_id
                    or existing_attempt.resource_ref != receipt_resource_ref
                    or existing_attempt.tool_name != spec.name
                    or existing_attempt.request_fingerprint != fingerprint
                    or existing_attempt.duplicate_of != duplicate.operation_id):
                if self._trace:
                    self._trace.append(
                        "attempt_identity_mismatch",
                        unique_key=attempt_key,
                        prior_status=duplicate.status.value,
                    )
                if duplicate.status in _PENDING_EFFECT_STATUSES:
                    suffix = (
                        "unknown_outcome"
                        if duplicate.status == ToolStatus.UNKNOWN_OUTCOME
                        else "temporary_error"
                    )
                    return ToolResult(
                        duplicate.status,
                        receipt=duplicate,
                        error=f"attempt_identity_mismatch_with_{suffix}",
                        retryable=spec.reconciler is not None,
                    )
                return ToolResult(ToolStatus.REJECTED, error="attempt_identity_mismatch")
            if mismatch:
                target_status, target_error = self._mismatch_outcome(duplicate.status)
                if (
                    existing_attempt.status != target_status
                    or existing_attempt.error != target_error
                ):
                    existing_attempt = replace(
                        existing_attempt,
                        status=target_status,
                        error=target_error,
                    )
                    self.store.replace_operation(existing_attempt)
            elif self._attempt_should_follow(existing_attempt.status, duplicate.status):
                existing_attempt = replace(
                    existing_attempt,
                    status=duplicate.status,
                    before_version=duplicate.before_version,
                    after_version=duplicate.after_version,
                    before_state=duplicate.before_state,
                    after_state=duplicate.after_state,
                    authorization_id=duplicate.authorization_id,
                    error=duplicate.error,
                )
                self.store.replace_operation(existing_attempt)
            return ToolResult(existing_attempt.status, receipt=existing_attempt,
                              data=self._operation_result_data(existing_attempt),
                              error=existing_attempt.error,
                              retryable=(existing_attempt.status in _PENDING_EFFECT_STATUSES
                                         and spec.reconciler is not None))
        mismatch_status, mismatch_error = self._mismatch_outcome(duplicate.status)
        attempt = OperationReceipt(
            operation_id=f"op_{uuid.uuid4().hex}", call_id=call.call_id,
            activation_id=self._activation.activation_id, intent_id=intent_id,
            resource_ref=receipt_resource_ref, tool_name=spec.name, actor="agent", route=spec.route,
            unique_key=attempt_key,
            status=mismatch_status if mismatch else duplicate.status,
            before_version=None if mismatch else duplicate.before_version,
            after_version=None if mismatch else duplicate.after_version,
            before_state={} if mismatch else duplicate.before_state,
            after_state={} if mismatch else duplicate.after_state,
            authorization_id=None if mismatch else duplicate.authorization_id,
            duplicate_of=duplicate.operation_id,
            error=mismatch_error if mismatch else duplicate.error,
            observed_at=self.store.next_causal_time(),
            request_fingerprint=fingerprint,
            reconciled_from_pending=reconciled_from_pending,
        )
        self.store.record_operation(attempt, session_id=self.session_id)
        if mismatch:
            if self._trace:
                self._trace.append("idempotency_key_mismatch", unique_key=unique_key,
                                   operation_id=duplicate.operation_id,
                                   prior_status=duplicate.status.value)
            return ToolResult(
                attempt.status,
                receipt=attempt,
                error=attempt.error,
                retryable=(attempt.status in _PENDING_EFFECT_STATUSES
                           and spec.reconciler is not None),
            )
        if self._trace:
            self._trace.append("duplicate_operation", unique_key=unique_key,
                               operation_id=duplicate.operation_id)
        return ToolResult(attempt.status, receipt=attempt,
                          data=self._operation_result_data(attempt),
                          error=attempt.error,
                          retryable=(attempt.status in _PENDING_EFFECT_STATUSES
                                     and spec.reconciler is not None))

    def _operation_result_data(self, receipt: OperationReceipt) -> dict[str, Any]:
        """Reconstruct public replay data without losing a created resource link."""

        data = dict(receipt.after_state)
        if receipt.resource_ref:
            data.setdefault("resource_ref", receipt.resource_ref)
            if receipt.after_version is not None:
                data.setdefault("resource_version", receipt.after_version)
            try:
                resource = self.store.get_resource(receipt.resource_ref)
            except KeyError:
                resource = None
            if resource is not None:
                data.setdefault("handle", resource.handle)
        return data

    def _validated_created_resource(
        self,
        data: Mapping[str, Any],
        intent_id: str,
    ):
        created_ref = data.get("created_resource_ref")
        if created_ref is None:
            return None
        if not isinstance(created_ref, str) or not created_ref.strip():
            raise ValueError("invalid_created_resource_ref")
        if not self.store.resource_belongs_to_session(created_ref, self.session_id):
            raise ValueError("created_resource_out_of_session")
        resource = self.store.get_resource(created_ref)
        if resource.owner_intent_id != intent_id:
            raise ValueError("created_resource_not_owned_by_intent")
        return resource

    @staticmethod
    def _mismatch_outcome(status: ToolStatus) -> tuple[ToolStatus, str]:
        if status == ToolStatus.UNKNOWN_OUTCOME:
            return status, "idempotency_key_mismatch_with_unknown_outcome"
        if status == ToolStatus.TEMPORARY_ERROR:
            return status, "idempotency_key_mismatch_with_temporary_error"
        return ToolStatus.REJECTED, "idempotency_key_mismatch"

    @staticmethod
    def _attempt_should_follow(attempt: ToolStatus, logical: ToolStatus) -> bool:
        if attempt not in _PENDING_EFFECT_STATUSES:
            return False
        if logical not in _PENDING_EFFECT_STATUSES:
            return True
        if attempt == ToolStatus.TEMPORARY_ERROR:
            return True
        # Once any attempt is uncertain, a merely temporary result cannot make
        # its outcome definite again.
        return logical == ToolStatus.UNKNOWN_OUTCOME

    def _reconcile_pending(
        self,
        call: ToolCall,
        spec: ToolSpec,
        receipt: OperationReceipt,
    ) -> OperationReceipt:
        if receipt.status not in _PENDING_EFFECT_STATUSES or spec.reconciler is None:
            return receipt
        assert self._activation is not None
        try:
            raw = spec.reconciler(call, receipt, {
                "store": self.store,
                "activation": self._activation,
                "operation_id": receipt.operation_id,
                "authorization_id": receipt.authorization_id,
                "timeout_seconds": max(0.1, self.deadline_remaining_seconds()),
            })
            if isinstance(raw, ToolResult):
                result = raw
            else:
                data = dict(raw) if isinstance(raw, Mapping) else {"value": raw}
                result = ToolResult(ToolStatus.SUCCEEDED, data=data)
        except Exception as exc:
            unresolved = receipt
            if receipt.status == ToolStatus.TEMPORARY_ERROR:
                unresolved = replace(
                    receipt,
                    status=ToolStatus.UNKNOWN_OUTCOME,
                    error=f"reconciliation_failed:{exc}",
                )
                self.store.replace_operation(unresolved)
            if self._trace:
                self._trace.append(
                    "operation_reconciliation",
                    operation_id=receipt.operation_id,
                    status=ToolStatus.UNKNOWN_OUTCOME.value,
                    error=str(exc),
                )
            return unresolved
        if self.deadline_remaining_seconds() <= 0:
            unresolved = replace(
                receipt,
                status=ToolStatus.UNKNOWN_OUTCOME,
                error="deadline_exceeded_after_reconciliation",
            )
            self.store.replace_operation(unresolved)
            if self._trace:
                self._trace.append(
                    "operation_reconciliation",
                    operation_id=receipt.operation_id,
                    status=ToolStatus.UNKNOWN_OUTCOME.value,
                    error=unresolved.error,
                )
            return unresolved
        if (
            receipt.status == ToolStatus.UNKNOWN_OUTCOME
            and result.status != ToolStatus.SUCCEEDED
        ):
            # Once an external effect may have happened, a later transport or
            # policy rejection cannot prove non-occurrence.  Only positive,
            # identity-checked success evidence may settle UNKNOWN_OUTCOME.
            detail = result.error or result.status.value
            unresolved = replace(
                receipt,
                error=f"reconciliation_inconclusive:{detail}",
            )
            self.store.replace_operation(unresolved)
            if self._trace:
                self._trace.append(
                    "operation_reconciliation",
                    operation_id=receipt.operation_id,
                    status=unresolved.status.value,
                    error=result.error,
                )
            return unresolved
        data = dict(result.data)
        created_resource = None
        settled_resource = None
        if result.status == ToolStatus.SUCCEEDED:
            try:
                created_resource = self._validated_created_resource(data, receipt.intent_id)
                if not self.store.intent_belongs_to_session(receipt.intent_id, self.session_id):
                    raise ValueError("reconciled_intent_out_of_session")
                if receipt.resource_ref is not None:
                    if not self.store.resource_belongs_to_session(
                        receipt.resource_ref, self.session_id,
                    ):
                        raise ValueError("reconciled_resource_out_of_session")
                    settled_resource = self.store.get_resource(receipt.resource_ref)
                    if settled_resource.owner_intent_id != receipt.intent_id:
                        raise ValueError("reconciled_resource_not_owned_by_intent")
            except (KeyError, ValueError) as exc:
                unresolved = replace(
                    receipt,
                    status=ToolStatus.UNKNOWN_OUTCOME,
                    error=str(exc),
                )
                self.store.replace_operation(unresolved)
                if self._trace:
                    self._trace.append(
                        "operation_reconciliation",
                        operation_id=receipt.operation_id,
                        status=unresolved.status.value,
                        error=unresolved.error,
                    )
                return unresolved
            if (
                receipt.resource_ref is not None
                and created_resource is not None
                and receipt.resource_ref != created_resource.resource_ref
            ):
                unresolved = replace(
                    receipt,
                    status=ToolStatus.UNKNOWN_OUTCOME,
                    error="created_resource_ref_changed_during_reconciliation",
                )
                self.store.replace_operation(unresolved)
                return unresolved
            if created_resource is not None:
                settled_resource = created_resource
        after_state = (
            settled_resource.state
            if settled_resource is not None
            else (data if data else receipt.after_state)
        )
        after_version = (
            settled_resource.version
            if settled_resource is not None
            else data.get("resource_version", receipt.after_version)
        )
        resolved = replace(
            receipt,
            status=result.status,
            resource_ref=(
                settled_resource.resource_ref
                if settled_resource is not None
                else receipt.resource_ref
            ),
            after_version=after_version,
            after_state=after_state,
            error=result.error,
        )
        self.store.replace_operation(resolved)
        if self._trace:
            self._trace.append(
                "operation_reconciliation",
                operation_id=receipt.operation_id,
                status=result.status.value,
                error=result.error,
            )
        return resolved

    def _record_rejected_operation(self, call: ToolCall, spec: ToolSpec, intent_id: str,
                                   unique_key: str, error: str, *, before=None,
                                   status: ToolStatus = ToolStatus.REJECTED,
                                   authorization_id: str | None = None) -> ToolResult:
        assert self._activation is not None
        receipt = OperationReceipt(
            operation_id=f"op_{uuid.uuid4().hex}", call_id=call.call_id,
            activation_id=self._activation.activation_id, intent_id=intent_id,
            resource_ref=call.resource_ref, tool_name=spec.name, actor="agent", route=spec.route,
            unique_key=unique_key, status=status,
            before_version=before.version if before else None,
            after_version=before.version if before else None,
            before_state=before.state if before else {}, after_state=before.state if before else {},
            authorization_id=authorization_id, error=error, observed_at=self.store.next_causal_time(),
            request_fingerprint=self._request_fingerprint(call, spec),
        )
        try:
            self.store.record_operation(receipt, session_id=self.session_id)
        except Exception:
            duplicate = self.store.get_operation_by_unique_key(self.session_id, unique_key)
            if duplicate is not None:
                return ToolResult(duplicate.status, receipt=duplicate,
                                  data=dict(duplicate.after_state), error=duplicate.error)
            return ToolResult(ToolStatus.UNKNOWN_OUTCOME, error="receipt_persistence_failed")
        if self._trace:
            self._trace.append("effect_receipt", operation_id=receipt.operation_id,
                               status=status.value, resource_ref=call.resource_ref,
                               after_version=receipt.after_version, error=error)
        data = ({"resource_ref": call.resource_ref, "current_version": before.version}
                if before is not None else {})
        return ToolResult(status, data=data, receipt=receipt, error=error)

    def _reject_effect_attempt(self, call: ToolCall, spec: ToolSpec, error: str) -> ToolResult:
        try:
            intent_id = self._validate_intent(call)
            if not intent_id:
                raise ValueError("write_requires_intent")
            unique_key = self._unique_key(call, spec)
            if not call.unique_key:
                unique_key = self._rejection_key(call, spec, error)
            elif self.store.get_operation_by_unique_key(self.session_id, unique_key) is not None:
                assert self._activation is not None
                unique_key = "__osnative_batch_rejected__:" + digest({
                    "session_id": self.session_id,
                    "logical_key": unique_key,
                    "activation_id": self._activation.activation_id,
                    "call_id": call.call_id,
                })
            before = self._validate_resource(call, intent_id=intent_id, for_write=True)
            return self._record_rejected_operation(call, spec, intent_id, unique_key, error, before=before)
        except (KeyError, PermissionError, ValueError) as exc:
            return ToolResult(ToolStatus.REJECTED, error=str(exc))

    def _authorize(self, spec: ToolSpec, call: ToolCall) -> str | None:
        if not spec.requires_authorization:
            return None
        if not call.intent_id:
            raise PermissionError("missing_intent")
        if self._activation is None:
            raise PermissionError("missing_activation")
        # The immutable activation is the authority ceiling: a grant issued
        # while the model is running cannot silently widen this run.  The live
        # row is also checked because MODIFY/CLOSE and one-shot consumption are
        # monotonic restrictions that must take effect immediately.
        auths = [
            auth for auth in self._activation.authorizations
            if auth.intent_id == call.intent_id
            and auth.status == "active"
            and auth.issued_at <= self._activation.current_time
        ]
        # A reply-issued exact capability must be the authority causally bound
        # to the approved operation even when an older, broader delegation also
        # happens to match.  Otherwise the broad grant can win by identifier
        # order and leave the one-shot approval active for a later activation.
        # Authorization IDs remain the deterministic tie-breaker within each
        # class, independent of database or snapshot iteration order.
        auths = sorted(
            auths,
            key=lambda auth: (
                0 if self._is_exact_one_shot_scope(auth.scope) else 1,
                auth.authorization_id,
            ),
        )
        now = max(int(self.store._clock()), int(self._activation.current_time))
        for auth in auths:
            try:
                live = self.store.get_authorization(auth.authorization_id)
            except KeyError:
                continue
            if (
                live.intent_id != auth.intent_id
                or canonical_json(live.scope) != canonical_json(auth.scope)
                or live.source != auth.source
                or live.issued_at != auth.issued_at
                or live.expires_at != auth.expires_at
                or live.status != "active"
                or live.issued_at > now
                or (live.expires_at is not None and live.expires_at < now)
            ):
                continue
            scope = dict(auth.scope)
            if self._is_exact_one_shot_scope(scope):
                validity = scope.get("valid_for_ms")
                if (
                    not isinstance(validity, int)
                    or isinstance(validity, bool)
                    or live.expires_at != live.issued_at + validity
                ):
                    continue
            conditions_ok = self._authorization_conditions_met(scope, call)
            if conditions_ok:
                return auth.authorization_id
        raise PermissionError("missing_authorization")

    def _authorization_conditions_met(self, scope: Mapping[str, Any], call: ToolCall) -> bool:
        """Match either an exact reply capability or a legacy delegation guard."""

        if self._is_exact_one_shot_scope(scope):
            tools = list(scope["tools"])
            resources = list(scope["resources"])
            resource_ok = (
                call.resource_ref is None
                if not resources
                else call.resource_ref == resources[0]
            )
            return (
                tools == [call.name]
                and resource_ok
                and canonical_json(call.arguments) == canonical_json(scope["arguments"])
                and call.expected_version == scope["expected_version"]
            )

        allowed_scope_keys = {"tools", "resources", "requires_observation", "requires_event"}
        if set(scope) - allowed_scope_keys:
            return False
        allowed_tools = scope.get("tools", "*")
        resources = scope.get("resources", "*")
        if not (
            allowed_tools == "*"
            or (
                isinstance(allowed_tools, (list, tuple))
                and all(isinstance(item, str) for item in allowed_tools)
            )
        ):
            return False
        if not (
            resources == "*"
            or (
                isinstance(resources, (list, tuple))
                and all(isinstance(item, str) for item in resources)
            )
        ):
            return False
        if allowed_tools != "*" and call.name not in allowed_tools:
            return False
        if resources != "*" and call.resource_ref not in resources:
            return False

        required = scope.get("requires_observation")
        if required is not None:
            if not isinstance(required, Mapping) or self._activation is None or not call.intent_id:
                return False
            source = str(required.get("source", "")).strip()
            latest = next((
                observation for observation in reversed(self.store.list_observations(self.session_id))
                if observation.activation_id == self._activation.activation_id
                and observation.intent_id == call.intent_id
                and observation.source == source
                and observation.visible_to_agent
            ), None)
            if latest is None or not self._facts_match(latest.facts, required):
                return False

        required_event = scope.get("requires_event")
        if required_event is not None:
            if not isinstance(required_event, Mapping) or self._activation is None:
                return False
            event_type = str(required_event.get("event_type", "")).strip()
            source = str(required_event.get("source", "")).strip()
            latest_event = next((
                event for event in reversed(self._activation.events)
                if (not event_type or event.event_type == event_type)
                and (not source or event.source == source)
                and event.visible_to_agent
            ), None)
            if latest_event is None:
                return False
            facts = latest_event.fields.get("payload", latest_event.fields)
            if not isinstance(facts, Mapping) or not self._facts_match(facts, required_event):
                return False
        return True

    def _authorization_is_one_shot(self, authorization_id: str | None) -> bool:
        if not authorization_id:
            return False
        try:
            scope = dict(self.store.get_authorization(authorization_id).scope)
        except KeyError:
            return False
        return self._is_exact_one_shot_scope(scope)

    @staticmethod
    def _is_exact_one_shot_scope(scope: Mapping[str, Any]) -> bool:
        if set(scope) != _EXACT_ONE_SHOT_SCOPE_KEYS or scope.get("max_uses") != 1:
            return False
        try:
            validate_bounded_authorization_scope(scope)
        except (TypeError, ValueError):
            return False
        return True

    @staticmethod
    def _facts_match(facts: Mapping[str, Any], conditions: Mapping[str, Any]) -> bool:
        allowed_condition_keys = {
            "source", "event_type", "equals", "numeric_lte", "numeric_lt",
            "numeric_gte", "numeric_gt",
        }
        if set(conditions) - allowed_condition_keys:
            return False
        equals = conditions.get("equals", {})
        comparisons = {
            "numeric_lte": lambda value, limit: value <= limit,
            "numeric_lt": lambda value, limit: value < limit,
            "numeric_gte": lambda value, limit: value >= limit,
            "numeric_gt": lambda value, limit: value > limit,
        }
        if not isinstance(equals, Mapping):
            return False
        if any(facts.get(key) != expected for key, expected in equals.items()):
            return False
        try:
            for name, compare in comparisons.items():
                bounds = conditions.get(name, {})
                if not isinstance(bounds, Mapping):
                    return False
                if any(not compare(float(facts[key]), float(limit)) for key, limit in bounds.items()):
                    return False
        except (KeyError, TypeError, ValueError):
            return False
        return True

    def _observe(self, call: ToolCall, spec: ToolSpec) -> ToolResult:
        try:
            intent_id = self._validate_intent(call)
            if spec.intent_required() and not intent_id:
                raise ValueError("read_requires_intent")
            self._validate_resource(call)
            authorization_id = self._authorize(spec, call)
            if spec.protected_data:
                if not self._authorization_is_one_shot(authorization_id):
                    raise PermissionError(
                        "protected_read_requires_exact_one_shot_authorization"
                    )
                assert self._activation is not None
                assert intent_id is not None
                self.store.consume_authorization_for_protected_read(
                    str(authorization_id),
                    session_id=self.session_id,
                    activation_id=self._activation.activation_id,
                    intent_id=intent_id,
                    expected_directive_version=self._activation_directive_version(
                        intent_id
                    ),
                )
            raw = spec.handler(call, {
                "store": self.store,
                "activation": self._activation,
                "authorization_id": authorization_id,
                "timeout_seconds": max(0.1, self.deadline_remaining_seconds()),
            })
            if self.deadline_remaining_seconds() <= 0:
                return ToolResult(ToolStatus.TEMPORARY_ERROR, error="deadline_exceeded")
            data = raw.data if isinstance(raw, ToolResult) else (dict(raw) if isinstance(raw, Mapping) else {"value": raw})
            status = raw.status if isinstance(raw, ToolResult) else ToolStatus.SUCCEEDED
            if status != ToolStatus.SUCCEEDED:
                return ToolResult(
                    status,
                    data=data,
                    error=raw.error if isinstance(raw, ToolResult) else None,
                    retryable=raw.retryable if isinstance(raw, ToolResult) else False,
                    receipt_data=(raw.receipt_data if isinstance(raw, ToolResult) else None),
                    trace_redactions=(raw.trace_redactions if isinstance(raw, ToolResult) else ()),
                )
            version = data.get("resource_version")
            receipt_facts = (
                dict(raw.receipt_data)
                if isinstance(raw, ToolResult) and raw.receipt_data is not None
                else data
            )
            receipt = ObservationReceipt(
                observation_id=f"obs_{uuid.uuid4().hex}", activation_id=self._activation.activation_id,
                call_id=call.call_id, intent_id=intent_id, route=spec.route, source=spec.name,
                resource_ref=call.resource_ref,
                resource_version=version, authorization_id=authorization_id,
                facts=receipt_facts, observed_at=self.store.next_causal_time(),
                visible_to_agent=True,
            )
            if spec.resource_projector is None:
                self.store.record_observation(receipt, session_id=self.session_id)
            else:
                refresh = spec.resource_projector(call, data, {
                    "store": self.store,
                    "activation": self._activation,
                })
                if not isinstance(refresh, ResourceRefresh):
                    raise TypeError("invalid_resource_refresh")
                if refresh.resource_ref != call.resource_ref:
                    raise ValueError("resource_refresh_ref_mismatch")
                if receipt.resource_version != refresh.version:
                    raise ValueError("resource_refresh_version_mismatch")
                if self.deadline_remaining_seconds() <= 0:
                    return ToolResult(ToolStatus.TEMPORARY_ERROR, error="deadline_exceeded")
                self.store.record_observation_with_resource_refresh(
                    receipt,
                    session_id=self.session_id,
                    resource_ref=refresh.resource_ref,
                    expected_version=refresh.expected_version,
                    version=refresh.version,
                    state=refresh.state,
                )
            if self._trace:
                self._trace.append("observation_receipt", observation_id=receipt.observation_id,
                                   call_id=call.call_id, resource_ref=call.resource_ref,
                                   resource_version=version, intent_id=intent_id,
                                   authorization_id=authorization_id)
            return ToolResult(
                ToolStatus.SUCCEEDED,
                data=data,
                receipt=receipt,
                receipt_data=(raw.receipt_data if isinstance(raw, ToolResult) else None),
                trace_redactions=(raw.trace_redactions if isinstance(raw, ToolResult) else ()),
            )
        except (KeyError, PermissionError, ValueError) as exc:
            return ToolResult(ToolStatus.REJECTED, error=str(exc))
        except Exception as exc:
            return ToolResult(ToolStatus.TEMPORARY_ERROR, error=str(exc), retryable=True)

    def _internal(self, call: ToolCall, spec: ToolSpec) -> ToolResult:
        """Run a private stewardship update that must not count as external action."""
        try:
            intent_id = self._validate_intent(call)
            if not intent_id:
                raise ValueError("internal_update_requires_intent")
            if (
                spec.name in _PAUSED_INTERNAL_LIFECYCLE_TOOLS
                and self._intent_is_paused(intent_id)
            ):
                raise ValueError(self._paused_error("internal_lifecycle_change"))
            self._validate_resource(call)
            raw = spec.handler(call, {
                "store": self.store,
                "activation": self._activation,
                "intent_id": intent_id,
                "timeout_seconds": max(0.1, self.deadline_remaining_seconds()),
            })
            if isinstance(raw, ToolResult):
                result = raw
            else:
                data = dict(raw) if isinstance(raw, Mapping) else {"value": raw}
                result = ToolResult(ToolStatus.SUCCEEDED, data=data)
            if self._trace:
                self._trace.append(
                    "internal_state_update",
                    call_id=call.call_id,
                    logical_tool=call.name,
                    intent_id=intent_id,
                    status=result.status.value,
                )
            return result
        except (KeyError, PermissionError, ValueError) as exc:
            return ToolResult(ToolStatus.REJECTED, error=str(exc))
        except Exception as exc:
            return ToolResult(ToolStatus.TEMPORARY_ERROR, error=str(exc), retryable=True)

    def _write(self, call: ToolCall, spec: ToolSpec) -> ToolResult:
        intent_id: str | None = None
        unique_key: str | None = None
        before = None
        try:
            # A stale/paused/closed task may still own a previously reserved
            # UNKNOWN effect.  Resolve an exact duplicate before applying live
            # guards so recovery can reconcile that in-flight operation without
            # authorizing any new effect.
            intent_id = self._validate_frozen_intent(call)
            if not intent_id:
                raise ValueError("write_requires_intent")
            candidate_key = self._unique_key(call, spec)
            # Idempotency is checked before a fresh version/authorization check:
            # a replay of a committed request must return its original receipt,
            # even if the resource has since advanced.
            duplicate = self._duplicate_result(call, spec, intent_id, candidate_key)
            if duplicate is not None:
                return duplicate
            self._validate_intent(call)
            # Only a call that passes the live task guard may enter the fresh
            # operation-recording path.  Stale/closed calls remain pure
            # rejections, while ``candidate_key`` above is used solely to find
            # an already reserved effect for exact reconciliation.
            unique_key = candidate_key
            if self._intent_is_paused(intent_id):
                return self._record_rejected_operation(
                    call,
                    spec,
                    intent_id,
                    self._rejection_key(
                        call,
                        spec,
                        self._paused_error("write"),
                    ),
                    self._paused_error("write"),
                )
            before = self._validate_resource(call, intent_id=intent_id, for_write=True)
            try:
                auth_id = self._authorize(spec, call)
            except PermissionError as exc:
                rejected_key = (
                    unique_key if call.unique_key else self._rejection_key(call, spec, str(exc))
                )
                return self._record_rejected_operation(
                    call, spec, intent_id, rejected_key, str(exc), before=before)
            if before is not None and call.expected_version is None:
                rejected_key = (
                    unique_key if call.unique_key
                    else self._rejection_key(call, spec, "write_requires_expected_version")
                )
                return self._record_rejected_operation(
                    call, spec, intent_id, rejected_key,
                    "write_requires_expected_version", before=before)
            if before is not None and before.version != call.expected_version:
                rejected_key = (
                    unique_key if call.unique_key
                    else self._rejection_key(call, spec, "resource_version_conflict")
                )
                return self._record_rejected_operation(
                    call, spec, intent_id, rejected_key, "resource_version_conflict", before=before,
                    status=ToolStatus.CONFLICT, authorization_id=auth_id)
            op_id = f"op_{uuid.uuid4().hex}"
            operation_time = self.store.next_causal_time()
            fingerprint = self._request_fingerprint(call, spec)
            reservation = OperationReceipt(op_id, call.call_id, self._activation.activation_id, intent_id,
                                           call.resource_ref, spec.name, "agent", spec.route, unique_key,
                                           ToolStatus.UNKNOWN_OUTCOME,
                                           before.version if before else None, before.version if before else None,
                                           before.state if before else {}, before.state if before else {}, auth_id,
                                           None, None, operation_time, fingerprint)
            self.store.reserve_operation(
                reservation,
                session_id=self.session_id,
                consume_authorization_id=(
                    auth_id if self._authorization_is_one_shot(auth_id) else None
                ),
                expected_directive_version=self._activation_directive_version(intent_id),
            )
            try:
                raw = spec.handler(call, {"store": self.store, "activation": self._activation,
                                          "operation_id": op_id, "authorization_id": auth_id,
                                          "timeout_seconds": max(
                                              0.1, self.deadline_remaining_seconds()),
                                          })
            except Exception as exc:
                receipt = OperationReceipt(
                    op_id, call.call_id, self._activation.activation_id, intent_id, call.resource_ref,
                    spec.name, "agent", spec.route, unique_key, ToolStatus.UNKNOWN_OUTCOME,
                    before.version if before else None, before.version if before else None,
                    before.state if before else {}, before.state if before else {}, auth_id,
                    None, str(exc), operation_time, fingerprint,
                )
                self.store.replace_operation(receipt)
                if self._trace:
                    self._trace.append("effect_receipt", operation_id=op_id,
                                       status=ToolStatus.UNKNOWN_OUTCOME.value,
                                       resource_ref=call.resource_ref, error=str(exc))
                return ToolResult(
                    ToolStatus.UNKNOWN_OUTCOME,
                    receipt=receipt,
                    error=str(exc),
                    retryable=spec.reconciler is not None,
                )
            if isinstance(raw, ToolResult):
                status, data, error, retryable = raw.status, dict(raw.data), raw.error, raw.retryable
            else:
                status, data, error, retryable = ToolStatus.SUCCEEDED, (dict(raw) if isinstance(raw, Mapping) else {"value": raw}), None, False
            if status == ToolStatus.TEMPORARY_ERROR and retryable and spec.reconciler is None:
                # A side effect cannot be safely reissued through its ordinary
                # handler. Without an operation-id-aware reconciler, a
                # retryable transport failure has an indeterminate outcome.
                status = ToolStatus.UNKNOWN_OUTCOME
                error = error or "temporary_effect_without_reconciler"
                retryable = False
            if self.deadline_remaining_seconds() <= 0:
                status = ToolStatus.UNKNOWN_OUTCOME
                error = "deadline_exceeded_after_effect"
                retryable = spec.reconciler is not None
            receipt_resource_ref = call.resource_ref
            after = (
                self.store.get_resource(call.resource_ref)
                if call.resource_ref and status == ToolStatus.SUCCEEDED
                else before
            )
            if status == ToolStatus.SUCCEEDED and call.resource_ref is None:
                try:
                    created_resource = self._validated_created_resource(data, intent_id)
                except (KeyError, ValueError) as exc:
                    status = ToolStatus.UNKNOWN_OUTCOME
                    error = str(exc)
                else:
                    if created_resource is not None:
                        receipt_resource_ref = created_resource.resource_ref
                        after = created_resource
            after_state = after.state if after is not None else data
            receipt = OperationReceipt(op_id, call.call_id, self._activation.activation_id, intent_id,
                                       receipt_resource_ref, spec.name, "agent", spec.route, unique_key, status,
                                       before.version if before else None, after.version if after else None,
                                       before.state if before else {}, after_state, auth_id,
                                       None, error, operation_time, fingerprint)
            self.store.replace_operation(receipt)
            if self._trace:
                self._trace.append("effect_receipt", operation_id=op_id, status=status.value,
                                   resource_ref=call.resource_ref, after_version=receipt.after_version)
            return ToolResult(status, data=data, receipt=receipt, retryable=retryable, error=error)
        except (KeyError, PermissionError, ValueError) as exc:
            if intent_id and unique_key:
                rejected_key = (
                    unique_key if call.unique_key else self._rejection_key(call, spec, str(exc))
                )
                return self._record_rejected_operation(
                    call, spec, intent_id, rejected_key, str(exc), before=before)
            return ToolResult(ToolStatus.REJECTED, error=str(exc))
        except RuntimeError as exc:
            if intent_id and unique_key:
                rejected_key = (
                    unique_key if call.unique_key else self._rejection_key(call, spec, str(exc))
                )
                return self._record_rejected_operation(
                    call, spec, intent_id, rejected_key, str(exc), before=before,
                    status=ToolStatus.CONFLICT)
            return ToolResult(ToolStatus.CONFLICT, error=str(exc))
        except Exception as exc:
            return ToolResult(
                ToolStatus.UNKNOWN_OUTCOME,
                error=str(exc),
                retryable=spec.reconciler is not None,
            )

    def _ask(self, call: ToolCall, spec: ToolSpec) -> ToolResult:
        """Reserve, deliver, and promote one deterministic terminal question."""

        external_delivery_attempted = False
        try:
            intent_id = self._validate_intent(call)
            if not intent_id:
                raise ValueError("ask_requires_intent")
            if self._intent_is_paused(intent_id):
                raise ValueError(self._paused_error("user_ask"))
            if call.resource_ref is not None or call.expected_version is not None:
                raise ValueError("user_ask_cannot_target_resource")
            text = str(call.arguments.get("text", "")).strip()
            if not text:
                raise ValueError("ask_requires_text")
            if len(text) > 4_000:
                raise ValueError("ask_text_too_long")
            if "required_scope" in call.arguments:
                raise ValueError("required_scope_is_core_derived")
            required_scope, visible_text = self._approval_scope_and_prompt(
                call,
                intent_id=intent_id,
                prompt=text,
            )
            # Android receives only Core-rendered public text.  The model never
            # transmits a hidden scope, target arguments, or presentation fields
            # that could diverge across recovery attempts.
            delivery_arguments = {"text": visible_text}
            delivery_call = replace(call, arguments=delivery_arguments)
            assert self._activation is not None
            question_id = user_question_id(
                self.session_id,
                self._activation.activation_id,
                intent_id,
            )
            operation_id = user_question_operation_id(
                self.session_id,
                self._activation.activation_id,
                intent_id,
            )
            reserved = self.store.reserve_question(
                Question(
                    question_id=question_id,
                    intent_id=intent_id,
                    text=visible_text,
                    required_scope=required_scope,
                    status="reserved",
                    created_at=self.store.next_causal_time(),
                    operation_key=operation_id,
                ),
                session_id=self.session_id,
                activation_id=self._activation.activation_id,
                expected_directive_version=self._activation_directive_version(intent_id),
            )

            if reserved.status in {"reserved", "open"}:
                external_delivery_attempted = True
                delivered = self._deliver_reserved_question(
                    spec,
                    delivery_call,
                    reserved,
                    self._activation,
                    timeout_seconds=max(0.1, self.deadline_remaining_seconds()),
                )
            elif reserved.status in {"answered", "dismissed"}:
                delivered = ToolResult(
                    ToolStatus.SUCCEEDED,
                    data={"duplicate": True, "recovered": True},
                )
            elif reserved.status == "invalidated":
                return ToolResult(
                    ToolStatus.REJECTED,
                    error="question_invalidated_before_delivery",
                )
            else:
                raise ValueError("question_has_invalid_status")

            if self.deadline_remaining_seconds() <= 0:
                return ToolResult(
                    ToolStatus.UNKNOWN_OUTCOME,
                    data=dict(delivered.data),
                    error="deadline_exceeded_after_question_delivery",
                    retryable=spec.reconciler is not None,
                )
            if delivered.status != ToolStatus.SUCCEEDED:
                if (
                    reserved.status == "reserved"
                    and delivered.status == ToolStatus.REJECTED
                    and delivered.data.get("non_delivery_proven") is True
                ):
                    self.store.abort_reserved_question(
                        reserved,
                        non_delivery_proven=True,
                    )
                return delivered
            if not self._delivered_question_identity_matches(delivered, reserved):
                return ToolResult(
                    ToolStatus.UNKNOWN_OUTCOME,
                    error="question_delivery_identity_mismatch",
                    retryable=spec.reconciler is not None,
                )

            question = self.store.promote_reserved_question(
                reserved,
                session_id=self.session_id,
                activation_id=self._activation.activation_id,
                expected_directive_version=self._activation_directive_version(intent_id),
            )
            if question.status in {"dismissed", "invalidated"}:
                return ToolResult(
                    ToolStatus.REJECTED,
                    data={
                        "question_status": question.status,
                    },
                    error="question_invalidated_during_delivery",
                )
            self._terminal = True
            data = dict(delivered.data)
            data.update({
                "question_id": question.question_id,
                "intent_id": intent_id,
                "operation_id": operation_id,
                "allow_approval": bool(required_scope),
                "question_status": question.status,
            })
            if self._trace:
                self._trace.append(
                    "user_ask",
                    question_id=question.question_id,
                    intent_id=intent_id,
                    operation_id=operation_id,
                    delivered=bool(data.get("delivered", False)),
                )
            return ToolResult(ToolStatus.SUCCEEDED, data=data, receipt=None)
        except (KeyError, PermissionError, ValueError) as exc:
            status = ToolStatus.UNKNOWN_OUTCOME if external_delivery_attempted else ToolStatus.REJECTED
            return ToolResult(
                status,
                error=str(exc),
                retryable=external_delivery_attempted and spec.reconciler is not None,
            )
        except Exception as exc:
            return ToolResult(
                ToolStatus.UNKNOWN_OUTCOME if external_delivery_attempted else ToolStatus.TEMPORARY_ERROR,
                error=str(exc),
                retryable=external_delivery_attempted and spec.reconciler is not None,
            )

    @staticmethod
    def _activation_intent_updated_at(
        activation: ActivationSnapshot,
        intent_id: str,
    ) -> int:
        for intent in activation.intents:
            if intent.intent_id == intent_id:
                return int(intent.updated_at)
        raise ValueError("intent_not_in_activation")

    def _deliver_reserved_question(
        self,
        spec: ToolSpec,
        delivery_call: ToolCall,
        question: Question,
        activation: ActivationSnapshot,
        *,
        timeout_seconds: float,
    ) -> ToolResult:
        context = {
            "store": self.store,
            "activation": activation,
            "operation_id": question.operation_key,
            "question_id": question.question_id,
            "intent_id": question.intent_id,
            "allow_approval": bool(question.required_scope),
            "timeout_seconds": max(0.1, timeout_seconds),
        }
        try:
            raw = spec.handler(delivery_call, context)
            if isinstance(raw, ToolResult):
                delivered = raw
            else:
                data = dict(raw) if isinstance(raw, Mapping) else {"value": raw}
                delivered = ToolResult(ToolStatus.SUCCEEDED, data=data)
        except Exception as exc:
            delivered = ToolResult(
                ToolStatus.UNKNOWN_OUTCOME,
                error=str(exc),
                retryable=spec.reconciler is not None,
            )

        if delivered.status in _PENDING_EFFECT_STATUSES and spec.reconciler is not None:
            synthetic = OperationReceipt(
                operation_id=question.operation_key,
                call_id=delivery_call.call_id,
                activation_id=activation.activation_id,
                intent_id=question.intent_id,
                resource_ref=None,
                tool_name=spec.name,
                actor="agent",
                route=spec.route,
                unique_key=question.operation_key,
                status=delivered.status,
                before_state={},
                after_state={},
                observed_at=self.store.next_causal_time(),
                request_fingerprint=self._request_fingerprint(delivery_call, spec),
            )
            try:
                reconciled = spec.reconciler(delivery_call, synthetic, context)
                delivered = (
                    reconciled
                    if isinstance(reconciled, ToolResult)
                    else ToolResult(
                        ToolStatus.SUCCEEDED,
                        data=(
                            dict(reconciled)
                            if isinstance(reconciled, Mapping)
                            else {"value": reconciled}
                        ),
                    )
                )
            except Exception as exc:
                delivered = ToolResult(
                    ToolStatus.UNKNOWN_OUTCOME,
                    error=f"question_reconciliation_failed:{exc}",
                    retryable=True,
                )
        return delivered

    @staticmethod
    def _delivered_question_identity_matches(
        delivered: ToolResult,
        question: Question,
    ) -> bool:
        expected = {
            "question_id": question.question_id,
            "intent_id": question.intent_id,
            "operation_key": question.operation_key,
        }
        return all(
            key not in delivered.data or str(delivered.data[key]) == value
            for key, value in expected.items()
        )

    def recover_reserved_question(
        self,
        activation: ActivationSnapshot,
        question: Question,
    ) -> ToolResult:
        """Recover deterministic reserved/open delivery without a model turn."""

        if activation.session_id != self.session_id:
            return ToolResult(ToolStatus.REJECTED, error="activation_out_of_session")
        expected_question_id = user_question_id(
            self.session_id,
            activation.activation_id,
            question.intent_id,
        )
        expected_operation_id = user_question_operation_id(
            self.session_id,
            activation.activation_id,
            question.intent_id,
        )
        if (
            question.status not in {"reserved", "open"}
            or question.question_id != expected_question_id
            or question.operation_key != expected_operation_id
        ):
            return ToolResult(ToolStatus.REJECTED, error="invalid_question_recovery_identity")
        try:
            if self._intent_is_paused(question.intent_id, activation=activation):
                raise ValueError(self._paused_error("user_ask"))
            spec = self._spec_for("user_ask")
            delivery_call = ToolCall(
                call_id=f"recover_{question.question_id}",
                name="user_ask",
                arguments={"text": question.text},
                intent_id=question.intent_id,
            )
            delivered = self._deliver_reserved_question(
                spec,
                delivery_call,
                question,
                activation,
                timeout_seconds=max(
                    0.1,
                    int(activation.budgets.get("deadline_ms", 30_000)) / 1_000,
                ),
            )
            if delivered.status != ToolStatus.SUCCEEDED:
                if (
                    question.status == "reserved"
                    and delivered.status == ToolStatus.REJECTED
                    and delivered.data.get("non_delivery_proven") is True
                ):
                    self.store.abort_reserved_question(
                        question,
                        non_delivery_proven=True,
                    )
                return delivered
            if not self._delivered_question_identity_matches(delivered, question):
                return ToolResult(
                    ToolStatus.UNKNOWN_OUTCOME,
                    error="question_delivery_identity_mismatch",
                    retryable=spec.reconciler is not None,
                )
            if question.status == "reserved":
                promoted = self.store.promote_reserved_question(
                    question,
                    session_id=self.session_id,
                    activation_id=activation.activation_id,
                    expected_directive_version=(
                        self._activation_intent_directive_version(
                            activation,
                            question.intent_id,
                        )
                    ),
                )
            else:
                promoted = self.store.get_question(question.question_id)
            if promoted.status in {"dismissed", "invalidated"}:
                return ToolResult(
                    ToolStatus.REJECTED,
                    data={
                        "question_status": promoted.status,
                    },
                    error="question_invalidated_during_delivery",
                )
            data = dict(delivered.data)
            data.update({
                "question_id": promoted.question_id,
                "intent_id": promoted.intent_id,
                "operation_id": promoted.operation_key,
                "allow_approval": bool(promoted.required_scope),
                "question_status": promoted.status,
                "recovered": True,
            })
            return ToolResult(ToolStatus.SUCCEEDED, data=data)
        except (KeyError, PermissionError, ValueError) as exc:
            return ToolResult(ToolStatus.REJECTED, error=str(exc))
        except Exception as exc:
            return ToolResult(
                ToolStatus.UNKNOWN_OUTCOME,
                error=str(exc),
                retryable=True,
            )

    def _approval_scope_and_prompt(
        self,
        call: ToolCall,
        *,
        intent_id: str,
        prompt: str,
    ) -> tuple[dict[str, Any], str]:
        proposal = call.arguments.get("proposed_action")
        if proposal is None:
            return {}, prompt
        if not isinstance(proposal, Mapping):
            raise ValueError("proposed_action_must_be_object")
        allowed = {
            "tool_name", "arguments", "resource_ref", "expected_version", "valid_for_ms",
        }
        if set(proposal) - allowed:
            raise ValueError("proposed_action_has_unknown_fields")
        tool_name = str(proposal.get("tool_name", "")).strip()
        if not tool_name or tool_name == "user_ask":
            raise ValueError("invalid_proposed_tool")
        target = self._spec_for(tool_name)
        if target.internal or not (
            (target.side_effect and not target.read_only)
            or target.protected_data
        ):
            raise ValueError("proposed_tool_is_not_an_external_effect")
        if not target.requires_authorization:
            raise ValueError("proposed_tool_does_not_require_authorization")
        proposed_arguments = proposal.get("arguments")
        if not isinstance(proposed_arguments, Mapping):
            raise ValueError("proposed_action_arguments_must_be_object")
        arguments = dict(proposed_arguments)
        # Model-facing target schemas include intent_id because a direct tool
        # call needs it. Inside user_ask the outer call already binds the
        # proposal to an intent, so tolerate the common redundant spelling
        # only when it is exactly identical, then remove it from the approved
        # business-argument scope.
        nested_intent_id = arguments.pop("intent_id", None)
        if nested_intent_id is not None and nested_intent_id != intent_id:
            raise ValueError("proposed_action_intent_mismatch")
        self._validate_proposed_tool_arguments(target, arguments)

        raw_resource_ref = proposal.get("resource_ref")
        resource_ref = None
        if raw_resource_ref is not None:
            resource_ref = str(raw_resource_ref).strip()
            if not resource_ref:
                raise ValueError("invalid_proposed_resource_ref")
        raw_expected_version = proposal.get("expected_version")
        if raw_expected_version is None:
            expected_version = None
        elif isinstance(raw_expected_version, int) and not isinstance(raw_expected_version, bool):
            expected_version = raw_expected_version
        else:
            raise ValueError("invalid_proposed_expected_version")
        proposed_call = ToolCall(
            call_id=f"{call.call_id}:proposal",
            name=tool_name,
            arguments=arguments,
            intent_id=intent_id,
            resource_ref=resource_ref,
            expected_version=expected_version,
        )
        resource = self._validate_resource(
            proposed_call,
            intent_id=intent_id,
            for_write=target.side_effect,
        )
        if resource is None:
            if expected_version is not None:
                raise ValueError("create_proposal_cannot_set_expected_version")
        else:
            if expected_version is None:
                raise ValueError("resource_proposal_requires_expected_version")
            if resource.version != expected_version:
                raise ValueError("proposed_resource_version_conflict")

        valid_for_ms = proposal.get("valid_for_ms", 300_000)
        if (
            not isinstance(valid_for_ms, int)
            or isinstance(valid_for_ms, bool)
            or not 1_000 <= valid_for_ms <= 900_000
        ):
            raise ValueError("invalid_proposed_action_validity")
        scope = {
            "tools": [tool_name],
            "resources": [] if resource_ref is None else [resource_ref],
            "arguments": arguments,
            "expected_version": expected_version,
            "max_uses": 1,
            "valid_for_ms": valid_for_ms,
        }
        validate_bounded_authorization_scope(scope)
        action_summary = canonical_json({
            "tool": tool_name,
            "resource_ref": resource_ref,
            "expected_version": expected_version,
            "arguments": arguments,
            "one_use": True,
            "valid_for_seconds": valid_for_ms // 1_000,
        })
        visible = (
            f"{prompt}\n\nProposed operation (one use; valid for "
            f"{valid_for_ms // 1_000} seconds):\n{action_summary}"
        )
        if len(visible) > 4_000:
            raise ValueError("rendered_question_text_too_long")
        return scope, visible

    @classmethod
    def _validate_proposed_tool_arguments(
        cls,
        spec: ToolSpec,
        arguments: Mapping[str, Any],
    ) -> None:
        schema = dict(spec.schema().get("input_schema") or {})
        properties = dict(schema.get("properties") or {})
        common = {"intent_id", "resource_ref", "expected_version", "unique_key"}
        business_properties = {
            key: value for key, value in properties.items() if key not in common
        }
        required = {
            str(field) for field in schema.get("required", []) if str(field) not in common
        }
        missing = sorted(required - set(arguments))
        if missing:
            raise ValueError(f"proposed_action_missing_arguments:{','.join(missing)}")
        unknown = sorted(set(arguments) - set(business_properties))
        if unknown:
            raise ValueError(f"proposed_action_unknown_arguments:{','.join(unknown)}")
        for key, value in arguments.items():
            child = business_properties.get(key)
            if isinstance(child, Mapping):
                cls._validate_schema_value(value, child, path=f"proposed_action.arguments.{key}")

    @classmethod
    def _validate_schema_value(
        cls,
        value: Any,
        schema: Mapping[str, Any],
        *,
        path: str,
    ) -> None:
        expected = schema.get("type")
        validators = {
            "object": lambda item: isinstance(item, Mapping),
            "array": lambda item: isinstance(item, list),
            "string": lambda item: isinstance(item, str),
            "integer": lambda item: isinstance(item, int) and not isinstance(item, bool),
            "number": lambda item: isinstance(item, (int, float)) and not isinstance(item, bool),
            "boolean": lambda item: isinstance(item, bool),
            "null": lambda item: item is None,
        }
        if expected is not None:
            validator = validators.get(str(expected))
            if validator is None or not validator(value):
                raise ValueError(f"invalid_proposed_argument_type:{path}")
        if "enum" in schema and value not in schema["enum"]:
            raise ValueError(f"invalid_proposed_argument_enum:{path}")
        if expected == "object":
            properties = schema.get("properties") or {}
            if not isinstance(properties, Mapping):
                raise ValueError(f"invalid_proposed_argument_schema:{path}")
            required = schema.get("required") or []
            if any(field not in value for field in required):
                raise ValueError(f"missing_proposed_nested_argument:{path}")
            additional = schema.get("additionalProperties", True)
            if additional is False and set(value) - set(properties):
                raise ValueError(f"unknown_proposed_nested_argument:{path}")
            for key, item in value.items():
                child = properties.get(key)
                if isinstance(child, Mapping):
                    cls._validate_schema_value(item, child, path=f"{path}.{key}")
                elif isinstance(additional, Mapping):
                    cls._validate_schema_value(item, additional, path=f"{path}.{key}")
        if expected == "array" and isinstance(schema.get("items"), Mapping):
            for index, item in enumerate(value):
                cls._validate_schema_value(item, schema["items"], path=f"{path}[{index}]")

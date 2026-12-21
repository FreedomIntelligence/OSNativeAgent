from __future__ import annotations

import threading
import uuid
from typing import Any, Mapping

from .intent_store import IntentStore
from .serde import digest
from .types import (ActivationEvent, ActivationSnapshot, Authorization, Intent, IntentLifecycle,
                    Question, Resource, TaskMode, TaskPhase)


class ActivationBuilder:
    """Reconstructs the complete, public input for one wake-up."""

    SCHEMA_VERSION = "activation.v4"
    RENDERER_VERSION = "public-renderer.v4"
    EVENT_HISTORY_LIMIT = 64

    def __init__(self, store: IntentStore, *, tool_schemas: list[Mapping[str, Any]] | None = None):
        self.store = store
        self.tool_schemas = list(tool_schemas or [])
        self._lock = threading.RLock()
        self._active: dict[str, str] = {}

    def start(
        self,
        session_id: str,
        *,
        activation_id: str | None = None,
        current_time: int | None = None,
        after_sequence: int = 0,
        event_limit: int = 100,
        step_budget: int = 32,
        deadline_ms: int = 30_000,
    ) -> ActivationSnapshot:
        """Create and persist an immutable activation snapshot.

        A session has at most one live activation in this process. The persisted
        snapshot itself is sufficient for a new process to replay or inspect it.
        """
        aid = activation_id or f"activation_{uuid.uuid4().hex}"
        with self._lock:
            if session_id in self._active:
                raise RuntimeError(f"session already has a running activation: {session_id}")
            if not self.store.acquire_activation(session_id, aid, lease_ms=deadline_ms + 30_000):
                raise RuntimeError(f"session already has a persisted activation lease: {session_id}")
            self._active[session_id] = aid
        try:
            saved = self.store.load_snapshot(session_id, aid)
            if saved is not None:
                if saved.get("session_id") != session_id:
                    raise RuntimeError("snapshot_session_mismatch")
                if (
                    saved.get("schema_version") != self.SCHEMA_VERSION
                    or saved.get("renderer_version") != self.RENDERER_VERSION
                ):
                    raise RuntimeError("snapshot_contract_version_mismatch")
                return self._restore(saved)
            now = current_time if current_time is not None else self.store._clock()
            events = tuple(self.store.list_events(session_id, after_sequence=after_sequence, limit=event_limit))
            first_current_sequence = min(
                (event.sequence for event in events),
                default=None,
            )
            event_history = tuple(self.store.list_recent_events(
                session_id,
                before_sequence=first_current_sequence,
                limit=self.EVENT_HISTORY_LIMIT,
            ))
            intents = tuple(self.store.list_intents(session_id, include_closed=False))
            resources = tuple(self.store.list_resources(session_id))
            authorizations = tuple(
                auth
                for intent in intents
                for auth in self.store.list_authorizations(intent.intent_id)
                if auth.status == "active"
                and auth.issued_at <= now
                and (auth.expires_at is None or auth.expires_at >= now)
            )
            questions = tuple(self.store.list_questions(session_id, open_only=True))
            # Transport quarantine is durable audit evidence, not a new user
            # instruction. Keep it queryable through IntentStore history while
            # excluding it from the model-visible activation surface.
            history = tuple(
                item
                for item in self.store.list_history(session_id)
                if not (
                    isinstance(item.get("content"), Mapping)
                    and item["content"].get("event_type") == "user_reply_rejected"
                )
            )
            schemas = tuple(sorted((dict(s) for s in self.tool_schemas), key=lambda x: str(x.get("name", ""))))
            payload: dict[str, Any] = {
                "session_id": session_id,
                "activation_id": aid,
                "schema_version": self.SCHEMA_VERSION,
                "renderer_version": self.RENDERER_VERSION,
                "current_time": now,
                "intents": tuple(self._render_intent(intent) for intent in intents),
                "resources": resources,
                "authorizations": authorizations,
                "questions": questions,
                "events": events,
                "event_history": event_history,
                "public_history": history,
                "tool_schemas": schemas,
                "budgets": {"step_budget": step_budget, "deadline_ms": deadline_ms},
            }
            input_hash = digest(payload)
            budgets = {"step_budget": step_budget, "deadline_ms": deadline_ms}
            snapshot = ActivationSnapshot(
                session_id, aid, self.SCHEMA_VERSION, self.RENDERER_VERSION, now,
                intents, resources, authorizations, questions, events, history,
                schemas, budgets, input_hash, event_history,
            )
            self.store.save_snapshot(session_id, aid, input_hash, payload | {"input_hash": input_hash})
            return snapshot
        except Exception:
            with self._lock:
                self._active.pop(session_id, None)
            self.store.release_activation(session_id, aid)
            raise

    @staticmethod
    def _render_intent(intent: Intent) -> dict[str, Any]:
        """Render authoritative task state, including computed guard fields."""

        return {
            "intent_id": intent.intent_id,
            "original_request": intent.original_request,
            "source_message_ref": intent.source_message_ref,
            "lifecycle": intent.lifecycle.value,
            "authority_policy": dict(intent.authority_policy),
            "agent_notes": dict(intent.agent_notes),
            "created_at": intent.created_at,
            "updated_at": intent.updated_at,
            "mode": intent.mode.value,
            "phase": intent.phase.value,
            "horizon": dict(intent.horizon),
            "watch_conditions": list(intent.watch_conditions),
            "current_constraints": dict(intent.current_constraints),
            "directive_version": intent.directive_version,
            "closure_reason": intent.closure_reason,
            "verified_effect_refs": list(intent.verified_effect_refs),
            "scheduled_check_refs": list(intent.scheduled_check_refs),
            "status": intent.status,
            "non_actionable": intent.non_actionable,
        }

    @staticmethod
    def _restore(data: Mapping[str, Any]) -> ActivationSnapshot:
        intents = tuple(Intent(
            intent_id=i["intent_id"],
            original_request=i["original_request"],
            source_message_ref=i.get("source_message_ref", ""),
            lifecycle=IntentLifecycle(i.get("lifecycle", IntentLifecycle.OPEN.value)),
            authority_policy=i.get("authority_policy", {}),
            agent_notes=i.get("agent_notes", {}),
            created_at=i.get("created_at", 0),
            updated_at=i.get("updated_at", 0),
            mode=TaskMode(i.get("mode", TaskMode.STEWARDED.value)),
            phase=TaskPhase(i.get("phase", TaskPhase.FULFILLING.value)),
            horizon=i.get("horizon", {}),
            watch_conditions=tuple(i.get("watch_conditions", ())),
            current_constraints=i.get("current_constraints", {}),
            directive_version=int(i.get("directive_version", 0)),
            closure_reason=i.get("closure_reason"),
            verified_effect_refs=tuple(i.get("verified_effect_refs", ())),
            scheduled_check_refs=tuple(i.get("scheduled_check_refs", ())),
        ) for i in data.get("intents", []))
        resources = tuple(Resource(**r) for r in data.get("resources", []))
        authorizations = tuple(Authorization(**a) for a in data.get("authorizations", []))
        questions = tuple(Question(**q) for q in data.get("questions", []))
        events = tuple(ActivationEvent(**e) for e in data.get("events", []))
        event_history = tuple(ActivationEvent(**e) for e in data.get("event_history", []))
        return ActivationSnapshot(
            data["session_id"], data["activation_id"], data["schema_version"], data["renderer_version"],
            data["current_time"], intents, resources, authorizations, questions, events,
            tuple(data.get("public_history", [])), tuple(data.get("tool_schemas", [])),
            {
                "step_budget": int(data.get("budgets", {}).get("step_budget", 32)),
                "deadline_ms": int(data.get("budgets", {}).get("deadline_ms", 30_000)),
            },
            data["input_hash"],
            event_history,
        )

    def finish(self, session_id: str) -> None:
        with self._lock:
            activation_id = self._active.pop(session_id, None)
        if activation_id is not None:
            self.store.release_activation(session_id, activation_id)

    def __enter__(self) -> "ActivationBuilder":
        return self

    def __exit__(self, *_: Any) -> None:
        for session_id in tuple(self._active):
            self.finish(session_id)

from __future__ import annotations

import json
import sqlite3
import threading
import time
import uuid
from contextlib import contextmanager
from pathlib import Path
from typing import Any, Callable, Iterable, Iterator, Mapping, Sequence

from .serde import canonical_json, digest, loads_object
from .types import (
    ActivationEvent,
    Authorization,
    Decision,
    InterventionClass,
    Intent,
    IntentLifecycle,
    IntentProposal,
    ObservationReceipt,
    OperationReceipt,
    ProfileDisclosure,
    ProfileField,
    Question,
    QuestionDismissal,
    Resource,
    RunResult,
    RunStatus,
    TaskCheck,
    TaskMode,
    TaskPhase,
    ToolResult,
    ToolStatus,
    UserDirective,
)


def _now() -> int:
    return int(time.time() * 1000)


_ANDROID_TRANSPORT_STREAMS = frozenset({
    "android_user_messages",
    "android_world_events",
})
_ANDROID_CAPABILITIES = frozenset({"calendar", "hotel"})
_NO_CHANGE = object()
_DIRECTIVE_KINDS = frozenset({
    "followup", "modify", "pause", "resume", "close", "reply",
})
_TASK_CHECK_STATUSES = frozenset({"scheduled", "cancelled", "fired"})
_CLOSURE_REASONS = frozenset({
    "completed", "user_closed", "revoked", "expired", "invalidated",
})


class IntentStore:
    """SQLite-backed source of truth for public session state.

    The store deliberately exposes small, transaction-safe operations. Runtime
    processes may be destroyed at any point; reopening the same database is
    sufficient to reconstruct all authority, resources, events, and receipts.
    """

    def __init__(self, path: str | Path = ":memory:", *, clock: Callable[[], int] | None = None):
        self.path = str(path)
        self._clock = clock or _now
        self._lock = threading.RLock()
        self._last_causal_time = 0
        self._db = sqlite3.connect(self.path, check_same_thread=False)
        self._db.row_factory = sqlite3.Row
        self._db.execute("PRAGMA foreign_keys=ON")
        self._db.execute("PRAGMA journal_mode=WAL")
        self._init_schema()
        self._initialize_causal_clock()

    def close(self) -> None:
        with self._lock:
            self._db.close()

    def reopen(self) -> "IntentStore":
        self.close()
        return IntentStore(self.path, clock=self._clock)

    @contextmanager
    def transaction(self) -> Iterator[sqlite3.Connection]:
        with self._lock:
            try:
                self._db.execute("BEGIN IMMEDIATE")
                yield self._db
                self._db.commit()
            except Exception:
                self._db.rollback()
                raise

    def _init_schema(self) -> None:
        with self._lock:
            self._db.executescript(
                """
                CREATE TABLE IF NOT EXISTS sessions (
                    session_id TEXT PRIMARY KEY,
                    metadata_json TEXT NOT NULL DEFAULT '{}',
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS intents (
                    intent_id TEXT PRIMARY KEY,
                    session_id TEXT NOT NULL REFERENCES sessions(session_id),
                    original_request TEXT NOT NULL,
                    source_message_ref TEXT NOT NULL DEFAULT '',
                    lifecycle TEXT NOT NULL,
                    authority_json TEXT NOT NULL DEFAULT '{}',
                    notes_json TEXT NOT NULL DEFAULT '{}',
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    mode TEXT NOT NULL DEFAULT 'stewarded',
                    phase TEXT NOT NULL DEFAULT 'fulfilling',
                    horizon_json TEXT NOT NULL DEFAULT '{}',
                    watch_conditions_json TEXT NOT NULL DEFAULT '[]',
                    current_constraints_json TEXT NOT NULL DEFAULT '{}',
                    directive_version INTEGER NOT NULL DEFAULT 0,
                    closure_reason TEXT,
                    verified_effect_refs_json TEXT NOT NULL DEFAULT '[]',
                    scheduled_check_refs_json TEXT NOT NULL DEFAULT '[]'
                );
                CREATE INDEX IF NOT EXISTS intents_session_idx ON intents(session_id, lifecycle);
                CREATE TABLE IF NOT EXISTS user_directives (
                    directive_id TEXT PRIMARY KEY,
                    intent_id TEXT NOT NULL REFERENCES intents(intent_id),
                    directive_version INTEGER NOT NULL,
                    kind TEXT NOT NULL,
                    text TEXT NOT NULL,
                    source_message_ref TEXT NOT NULL DEFAULT '',
                    observed_at INTEGER NOT NULL,
                    supersedes_json TEXT NOT NULL DEFAULT '[]',
                    normalized_delta_json TEXT NOT NULL DEFAULT '{}',
                    UNIQUE(intent_id, directive_version)
                );
                CREATE INDEX IF NOT EXISTS user_directives_intent_idx
                    ON user_directives(intent_id, directive_version);
                CREATE TABLE IF NOT EXISTS task_checks (
                    check_id TEXT PRIMARY KEY,
                    intent_id TEXT NOT NULL REFERENCES intents(intent_id),
                    due_at INTEGER NOT NULL,
                    reason_json TEXT NOT NULL,
                    status TEXT NOT NULL DEFAULT 'scheduled',
                    activation_id TEXT NOT NULL,
                    call_id TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    cancelled_at INTEGER,
                    fired_at INTEGER,
                    cancel_activation_id TEXT NOT NULL DEFAULT '',
                    cancel_call_id TEXT NOT NULL DEFAULT '',
                    fired_event_id TEXT NOT NULL DEFAULT '',
                    terminal_reason TEXT,
                    UNIQUE(intent_id, activation_id, call_id)
                );
                CREATE INDEX IF NOT EXISTS task_checks_due_idx
                    ON task_checks(status, due_at, check_id);
                CREATE INDEX IF NOT EXISTS task_checks_intent_idx
                    ON task_checks(intent_id, status, due_at, check_id);
                CREATE TABLE IF NOT EXISTS resources (
                    resource_ref TEXT PRIMARY KEY,
                    session_id TEXT NOT NULL REFERENCES sessions(session_id),
                    resource_type TEXT NOT NULL,
                    handle TEXT NOT NULL,
                    version INTEGER NOT NULL,
                    state_json TEXT NOT NULL DEFAULT '{}',
                    owner_intent_id TEXT REFERENCES intents(intent_id),
                    source_app TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                );
                CREATE INDEX IF NOT EXISTS resources_session_idx ON resources(session_id);
                CREATE TABLE IF NOT EXISTS authorizations (
                    authorization_id TEXT PRIMARY KEY,
                    intent_id TEXT NOT NULL REFERENCES intents(intent_id),
                    scope_json TEXT NOT NULL,
                    source TEXT NOT NULL,
                    status TEXT NOT NULL,
                    issued_at INTEGER NOT NULL,
                    expires_at INTEGER
                );
                CREATE TABLE IF NOT EXISTS profile_fields (
                    profile_id TEXT NOT NULL,
                    field_name TEXT NOT NULL,
                    value TEXT NOT NULL,
                    sensitivity TEXT NOT NULL,
                    source TEXT NOT NULL,
                    verified INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL,
                    PRIMARY KEY(profile_id, field_name)
                );
                CREATE INDEX IF NOT EXISTS profile_fields_updated_idx
                    ON profile_fields(profile_id, updated_at, field_name);
                CREATE TABLE IF NOT EXISTS profile_disclosures (
                    disclosure_id TEXT PRIMARY KEY,
                    profile_id TEXT NOT NULL,
                    intent_id TEXT NOT NULL REFERENCES intents(intent_id),
                    activation_id TEXT NOT NULL,
                    call_id TEXT NOT NULL,
                    field_names_json TEXT NOT NULL,
                    purpose TEXT NOT NULL,
                    destination TEXT NOT NULL,
                    authorization_id TEXT NOT NULL REFERENCES authorizations(authorization_id),
                    value_digests_json TEXT NOT NULL,
                    disclosed_at INTEGER NOT NULL,
                    UNIQUE(activation_id, call_id)
                );
                CREATE INDEX IF NOT EXISTS profile_disclosures_intent_idx
                    ON profile_disclosures(intent_id, disclosed_at, disclosure_id);
                CREATE TABLE IF NOT EXISTS questions (
                    question_id TEXT PRIMARY KEY,
                    intent_id TEXT NOT NULL REFERENCES intents(intent_id),
                    text TEXT NOT NULL,
                    required_scope_json TEXT NOT NULL DEFAULT '{}',
                    operation_key TEXT NOT NULL DEFAULT '',
                    status TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    answered_at INTEGER
                );
                CREATE TABLE IF NOT EXISTS question_dismissals (
                    question_id TEXT PRIMARY KEY REFERENCES questions(question_id),
                    operation_key TEXT NOT NULL,
                    intent_id TEXT NOT NULL REFERENCES intents(intent_id),
                    reason TEXT NOT NULL,
                    original_status TEXT NOT NULL DEFAULT 'open',
                    status TEXT NOT NULL DEFAULT 'pending',
                    requested_at INTEGER NOT NULL,
                    delivered_at INTEGER,
                    attempts INTEGER NOT NULL DEFAULT 0,
                    last_error TEXT,
                    last_attempt_at INTEGER,
                    next_attempt_at INTEGER NOT NULL DEFAULT 0
                );
                CREATE UNIQUE INDEX IF NOT EXISTS question_dismissals_operation_idx
                    ON question_dismissals(operation_key);
                CREATE TABLE IF NOT EXISTS intent_proposals (
                    proposal_id TEXT PRIMARY KEY,
                    intent_id TEXT NOT NULL REFERENCES intents(intent_id),
                    activation_id TEXT NOT NULL,
                    call_id TEXT NOT NULL,
                    proposal_type TEXT NOT NULL,
                    payload_json TEXT NOT NULL DEFAULT '{}',
                    status TEXT NOT NULL DEFAULT 'pending',
                    created_at INTEGER NOT NULL
                );
                CREATE INDEX IF NOT EXISTS intent_proposals_intent_idx
                    ON intent_proposals(intent_id, status, created_at);
                CREATE TABLE IF NOT EXISTS intent_note_updates (
                    update_id TEXT PRIMARY KEY,
                    intent_id TEXT NOT NULL REFERENCES intents(intent_id),
                    activation_id TEXT NOT NULL,
                    call_id TEXT NOT NULL,
                    patch_json TEXT NOT NULL,
                    before_json TEXT NOT NULL,
                    after_json TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    UNIQUE(intent_id, activation_id, call_id)
                );
                CREATE INDEX IF NOT EXISTS intent_note_updates_intent_idx
                    ON intent_note_updates(intent_id, created_at);
                CREATE TABLE IF NOT EXISTS events (
                    sequence INTEGER PRIMARY KEY AUTOINCREMENT,
                    event_id TEXT NOT NULL,
                    session_id TEXT NOT NULL REFERENCES sessions(session_id),
                    event_type TEXT NOT NULL,
                    source TEXT NOT NULL,
                    occurred_at INTEGER NOT NULL,
                    fields_json TEXT NOT NULL DEFAULT '{}',
                    visible_to_agent INTEGER NOT NULL DEFAULT 1,
                    UNIQUE(session_id, event_id)
                );
                CREATE INDEX IF NOT EXISTS events_session_idx ON events(session_id, sequence);
                CREATE TABLE IF NOT EXISTS history (
                    history_id INTEGER PRIMARY KEY AUTOINCREMENT,
                    session_id TEXT NOT NULL REFERENCES sessions(session_id),
                    message_id TEXT,
                    event_id TEXT,
                    intent_id TEXT,
                    message_kind TEXT NOT NULL DEFAULT 'legacy',
                    source TEXT NOT NULL DEFAULT '',
                    role TEXT NOT NULL,
                    content_json TEXT NOT NULL,
                    created_at INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS event_cursors (
                    session_id TEXT NOT NULL REFERENCES sessions(session_id),
                    cursor_id TEXT NOT NULL,
                    filter_json TEXT NOT NULL DEFAULT '{}',
                    ack_through INTEGER NOT NULL DEFAULT 0,
                    delivered_through INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    PRIMARY KEY(session_id, cursor_id)
                );
                CREATE TABLE IF NOT EXISTS operations (
                    operation_id TEXT PRIMARY KEY,
                    unique_key TEXT NOT NULL,
                    session_id TEXT NOT NULL REFERENCES sessions(session_id),
                    call_id TEXT NOT NULL,
                    activation_id TEXT NOT NULL,
                    intent_id TEXT NOT NULL,
                    resource_ref TEXT,
                    tool_name TEXT NOT NULL,
                    actor TEXT NOT NULL,
                    route TEXT NOT NULL,
                    status TEXT NOT NULL,
                    receipt_json TEXT NOT NULL,
                    observed_at INTEGER NOT NULL,
                    UNIQUE(session_id, unique_key)
                );
                CREATE INDEX IF NOT EXISTS operations_intent_idx ON operations(session_id, intent_id);
                CREATE TABLE IF NOT EXISTS observations (
                    observation_id TEXT PRIMARY KEY,
                    session_id TEXT NOT NULL REFERENCES sessions(session_id),
                    activation_id TEXT NOT NULL,
                    call_id TEXT NOT NULL,
                    intent_id TEXT,
                    route TEXT NOT NULL,
                    source TEXT NOT NULL,
                    resource_ref TEXT,
                    resource_version INTEGER,
                    authorization_id TEXT,
                    facts_json TEXT NOT NULL,
                    observed_at INTEGER NOT NULL,
                    visible_to_agent INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS run_results (
                    run_id TEXT NOT NULL,
                    session_id TEXT NOT NULL REFERENCES sessions(session_id),
                    activation_id TEXT NOT NULL,
                    status TEXT NOT NULL,
                    decision TEXT NOT NULL,
                    intervention_class TEXT NOT NULL DEFAULT 'silent',
                    action_attempted INTEGER NOT NULL DEFAULT 0,
                    result_json TEXT NOT NULL,
                    completed_at INTEGER NOT NULL,
                    PRIMARY KEY(session_id, run_id)
                );
                CREATE INDEX IF NOT EXISTS run_results_activation_idx
                    ON run_results(session_id, activation_id, completed_at);
                CREATE TABLE IF NOT EXISTS snapshots (
                    activation_id TEXT NOT NULL,
                    session_id TEXT NOT NULL REFERENCES sessions(session_id),
                    input_hash TEXT NOT NULL,
                    snapshot_json TEXT NOT NULL,
                    created_at INTEGER NOT NULL,
                    PRIMARY KEY(session_id, activation_id)
                );
                CREATE TABLE IF NOT EXISTS activation_leases (
                    session_id TEXT PRIMARY KEY REFERENCES sessions(session_id),
                    activation_id TEXT NOT NULL,
                    acquired_at INTEGER NOT NULL,
                    expires_at INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS activation_commits (
                    session_id TEXT NOT NULL REFERENCES sessions(session_id),
                    activation_id TEXT NOT NULL,
                    run_id TEXT NOT NULL,
                    run_status TEXT NOT NULL,
                    event_ack_through INTEGER NOT NULL,
                    event_delivered_through INTEGER NOT NULL,
                    operations_terminal INTEGER NOT NULL,
                    effects_settled INTEGER NOT NULL,
                    memory_committed INTEGER NOT NULL,
                    exit_drain_complete INTEGER NOT NULL DEFAULT 0,
                    exit_drain_ack_through INTEGER,
                    exit_drain_delivered_through INTEGER,
                    committed_at INTEGER NOT NULL,
                    exit_drain_completed_at INTEGER,
                    PRIMARY KEY(session_id, activation_id)
                );
                CREATE UNIQUE INDEX IF NOT EXISTS activation_commits_run_idx
                    ON activation_commits(session_id, run_id);
                CREATE TABLE IF NOT EXISTS android_transport_bindings (
                    stream_name TEXT PRIMARY KEY,
                    client_id TEXT NOT NULL,
                    provider_session_id TEXT NOT NULL,
                    reset_generation TEXT NOT NULL,
                    reset_epoch INTEGER NOT NULL,
                    protocol_version INTEGER NOT NULL,
                    ack_through_at_bind INTEGER NOT NULL,
                    delivered_through_at_bind INTEGER NOT NULL,
                    bound_at INTEGER NOT NULL,
                    validated_at INTEGER NOT NULL
                );
                CREATE UNIQUE INDEX IF NOT EXISTS android_transport_client_idx
                    ON android_transport_bindings(client_id);
                CREATE TABLE IF NOT EXISTS android_capability_bindings (
                    capability_name TEXT PRIMARY KEY,
                    authority TEXT NOT NULL,
                    episode_id TEXT NOT NULL,
                    bound_at INTEGER NOT NULL,
                    validated_at INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS android_world_ingress_barriers (
                    reset_generation TEXT NOT NULL,
                    reset_epoch INTEGER NOT NULL,
                    world_provider_session_id TEXT NOT NULL,
                    world_sequence INTEGER NOT NULL,
                    world_event_id TEXT NOT NULL,
                    payload_fingerprint TEXT NOT NULL,
                    user_provider_session_id TEXT NOT NULL,
                    frozen_user_sequence INTEGER NOT NULL,
                    status TEXT NOT NULL DEFAULT 'pending',
                    frozen_at INTEGER NOT NULL,
                    core_settled_at INTEGER,
                    PRIMARY KEY(reset_generation, reset_epoch, world_sequence)
                );
                CREATE UNIQUE INDEX IF NOT EXISTS android_world_barrier_session_sequence_idx
                    ON android_world_ingress_barriers(
                        world_provider_session_id, world_sequence
                    );
                CREATE TABLE IF NOT EXISTS android_user_dead_letters (
                    stream_name TEXT NOT NULL,
                    provider_session_id TEXT NOT NULL,
                    reset_generation TEXT NOT NULL,
                    reset_epoch INTEGER NOT NULL,
                    sequence INTEGER NOT NULL,
                    message_id TEXT,
                    reason TEXT NOT NULL,
                    payload_json TEXT NOT NULL,
                    quarantined_at INTEGER NOT NULL,
                    PRIMARY KEY(stream_name, reset_generation, reset_epoch, sequence)
                );
                CREATE UNIQUE INDEX IF NOT EXISTS android_user_dead_letter_session_sequence_idx
                    ON android_user_dead_letters(provider_session_id, sequence);
                CREATE TABLE IF NOT EXISTS android_world_dead_letters (
                    stream_name TEXT NOT NULL,
                    provider_session_id TEXT NOT NULL,
                    reset_generation TEXT NOT NULL,
                    reset_epoch INTEGER NOT NULL,
                    sequence INTEGER NOT NULL,
                    event_id TEXT,
                    reason TEXT NOT NULL,
                    payload_json TEXT NOT NULL,
                    quarantined_at INTEGER NOT NULL,
                    PRIMARY KEY(stream_name, reset_generation, reset_epoch, sequence)
                );
                CREATE UNIQUE INDEX IF NOT EXISTS android_world_dead_letter_session_sequence_idx
                    ON android_world_dead_letters(provider_session_id, sequence);
                """
            )
            intent_columns = {
                row["name"]
                for row in self._db.execute("PRAGMA table_info(intents)").fetchall()
            }
            intent_migrations = {
                "mode": "TEXT NOT NULL DEFAULT 'stewarded'",
                "phase": "TEXT NOT NULL DEFAULT 'fulfilling'",
                "horizon_json": "TEXT NOT NULL DEFAULT '{}'",
                "watch_conditions_json": "TEXT NOT NULL DEFAULT '[]'",
                "current_constraints_json": "TEXT NOT NULL DEFAULT '{}'",
                "directive_version": "INTEGER NOT NULL DEFAULT 0",
                "closure_reason": "TEXT",
                "verified_effect_refs_json": "TEXT NOT NULL DEFAULT '[]'",
                "scheduled_check_refs_json": "TEXT NOT NULL DEFAULT '[]'",
            }
            for name, declaration in intent_migrations.items():
                if name not in intent_columns:
                    self._db.execute(
                        f"ALTER TABLE intents ADD COLUMN {name} {declaration}"
                    )
            # Pre-DelegatedTask WATCHING rows represented work that the legacy
            # reducer already considered initially fulfilled.  Normalize their
            # newly added progress phase accordingly instead of treating them as
            # unfinished after migration.
            self._db.execute(
                """UPDATE intents SET phase=?
                   WHERE lifecycle=? AND phase=?""",
                (
                    TaskPhase.STEWARDING.value,
                    IntentLifecycle.WATCHING.value,
                    TaskPhase.FULFILLING.value,
                ),
            )
            task_check_columns = {
                row["name"]
                for row in self._db.execute("PRAGMA table_info(task_checks)").fetchall()
            }
            if "terminal_reason" not in task_check_columns:
                self._db.execute("ALTER TABLE task_checks ADD COLUMN terminal_reason TEXT")
            observation_columns = {
                row["name"] for row in self._db.execute("PRAGMA table_info(observations)").fetchall()
            }
            if "intent_id" not in observation_columns:
                self._db.execute("ALTER TABLE observations ADD COLUMN intent_id TEXT")
            if "authorization_id" not in observation_columns:
                self._db.execute("ALTER TABLE observations ADD COLUMN authorization_id TEXT")
            history_columns = {
                row["name"] for row in self._db.execute("PRAGMA table_info(history)").fetchall()
            }
            history_migrations = {
                "message_id": "TEXT",
                "event_id": "TEXT",
                "intent_id": "TEXT",
                "message_kind": "TEXT NOT NULL DEFAULT 'legacy'",
                "source": "TEXT NOT NULL DEFAULT ''",
            }
            for name, declaration in history_migrations.items():
                if name not in history_columns:
                    self._db.execute(f"ALTER TABLE history ADD COLUMN {name} {declaration}")
            self._db.execute(
                """CREATE UNIQUE INDEX IF NOT EXISTS history_session_message_idx
                   ON history(session_id, message_id) WHERE message_id IS NOT NULL"""
            )
            event_cursor_columns = {
                row["name"] for row in self._db.execute("PRAGMA table_info(event_cursors)").fetchall()
            }
            if "filter_json" not in event_cursor_columns:
                self._db.execute(
                    "ALTER TABLE event_cursors ADD COLUMN filter_json TEXT NOT NULL DEFAULT '{}'"
                )
            question_columns = {
                row["name"] for row in self._db.execute("PRAGMA table_info(questions)").fetchall()
            }
            if "operation_key" not in question_columns:
                self._db.execute(
                    "ALTER TABLE questions ADD COLUMN operation_key TEXT NOT NULL DEFAULT ''"
                )
            self._db.execute(
                """CREATE UNIQUE INDEX IF NOT EXISTS questions_operation_key_idx
                   ON questions(operation_key) WHERE operation_key != ''"""
            )
            dismissal_columns = {
                row["name"]
                for row in self._db.execute(
                    "PRAGMA table_info(question_dismissals)"
                ).fetchall()
            }
            if "original_status" not in dismissal_columns:
                self._db.execute(
                    """ALTER TABLE question_dismissals
                       ADD COLUMN original_status TEXT NOT NULL DEFAULT 'open'"""
                )
                # The pre-migration mutation maps reserved -> invalidated and
                # open -> dismissed, so the terminal Core row preserves enough
                # evidence to reconstruct the original delivery state.
                self._db.execute(
                    """UPDATE question_dismissals
                       SET original_status=CASE
                           WHEN EXISTS(
                               SELECT 1 FROM questions q
                               WHERE q.question_id=question_dismissals.question_id
                                 AND q.status='invalidated'
                           ) THEN 'reserved'
                           ELSE 'open'
                       END"""
                )
            if "last_attempt_at" not in dismissal_columns:
                self._db.execute(
                    "ALTER TABLE question_dismissals ADD COLUMN last_attempt_at INTEGER"
                )
            if "next_attempt_at" not in dismissal_columns:
                self._db.execute(
                    """ALTER TABLE question_dismissals
                       ADD COLUMN next_attempt_at INTEGER NOT NULL DEFAULT 0"""
                )
                self._db.execute(
                    """UPDATE question_dismissals
                       SET next_attempt_at=COALESCE(last_attempt_at,requested_at)
                       WHERE next_attempt_at=0"""
                )
            self._db.execute(
                """CREATE INDEX IF NOT EXISTS question_dismissals_pending_due_idx
                   ON question_dismissals(
                       status,next_attempt_at,requested_at,question_id
                   )"""
            )
            run_result_columns = {
                row["name"]
                for row in self._db.execute(
                    "PRAGMA table_info(run_results)"
                ).fetchall()
            }
            if "intervention_class" not in run_result_columns:
                self._db.execute(
                    """ALTER TABLE run_results ADD COLUMN intervention_class
                       TEXT NOT NULL DEFAULT 'silent'"""
                )
            if "action_attempted" not in run_result_columns:
                self._db.execute(
                    """ALTER TABLE run_results ADD COLUMN action_attempted
                       INTEGER NOT NULL DEFAULT 0"""
                )
            # Upgrade legacy JSON artifacts in place.  Old ``Decision.ACT``
            # rows remain readable, while receipts allow notify-only runs to
            # be recovered precisely as advice and rejected writes as action
            # attempts without a successful act.
            for row in self._db.execute(
                """SELECT rowid,result_json,intervention_class,action_attempted
                   FROM run_results"""
            ).fetchall():
                try:
                    result = self._run_result_from_json(row["result_json"])
                except (KeyError, TypeError, ValueError):
                    continue
                upgraded = canonical_json(result)
                if (
                    row["result_json"] == upgraded
                    and row["intervention_class"] == result.intervention_class.value
                    and bool(row["action_attempted"]) == result.action_attempted
                ):
                    continue
                self._db.execute(
                    """UPDATE run_results
                       SET intervention_class=?,action_attempted=?,result_json=?
                       WHERE rowid=?""",
                    (
                        result.intervention_class.value,
                        1 if result.action_attempted else 0,
                        upgraded,
                        row["rowid"],
                    ),
                )
            self._db.commit()

    def _initialize_causal_clock(self) -> None:
        row = self._db.execute(
            """SELECT MAX(value) AS latest FROM (
                   SELECT created_at AS value FROM sessions
                   UNION ALL SELECT updated_at FROM sessions
                   UNION ALL SELECT created_at FROM intents
                   UNION ALL SELECT updated_at FROM intents
                   UNION ALL SELECT observed_at FROM user_directives
                   UNION ALL SELECT created_at FROM task_checks
                   UNION ALL SELECT updated_at FROM task_checks
                   UNION ALL SELECT cancelled_at FROM task_checks
                   UNION ALL SELECT fired_at FROM task_checks
                   UNION ALL SELECT created_at FROM resources
                   UNION ALL SELECT updated_at FROM resources
                   UNION ALL SELECT issued_at FROM authorizations
                   UNION ALL SELECT updated_at FROM profile_fields
                   UNION ALL SELECT disclosed_at FROM profile_disclosures
                   UNION ALL SELECT occurred_at FROM events
                   UNION ALL SELECT created_at FROM history
                   UNION ALL SELECT created_at FROM snapshots
                   UNION ALL SELECT observed_at FROM operations
                   UNION ALL SELECT observed_at FROM observations
                   UNION ALL SELECT created_at FROM questions
                   UNION ALL SELECT answered_at FROM questions
                   UNION ALL SELECT requested_at FROM question_dismissals
                   UNION ALL SELECT delivered_at FROM question_dismissals
                   UNION ALL SELECT last_attempt_at FROM question_dismissals
                   UNION ALL SELECT created_at FROM intent_proposals
                   UNION ALL SELECT created_at FROM intent_note_updates
                   UNION ALL SELECT completed_at FROM run_results
                   UNION ALL SELECT created_at FROM event_cursors
                   UNION ALL SELECT updated_at FROM event_cursors
                   UNION ALL SELECT bound_at FROM android_transport_bindings
                   UNION ALL SELECT validated_at FROM android_transport_bindings
                   UNION ALL SELECT frozen_at FROM android_world_ingress_barriers
                   UNION ALL SELECT core_settled_at FROM android_world_ingress_barriers
                   UNION ALL SELECT quarantined_at FROM android_user_dead_letters
                   UNION ALL SELECT quarantined_at FROM android_world_dead_letters
               )"""
        ).fetchone()
        self._last_causal_time = int(row["latest"] or 0)

    def next_causal_time(self, *, after: int | None = None) -> int:
        """Return a session-store-wide timestamp with strict causal ordering."""
        with self._lock:
            lower_bound = (after + 1) if after is not None else 0
            self._last_causal_time = max(self._clock(), self._last_causal_time + 1, lower_bound)
            return self._last_causal_time

    # ---- sessions and intents -------------------------------------------------

    def create_session(self, session_id: str | None = None, metadata: Mapping[str, Any] | None = None) -> str:
        session_id = session_id or f"session_{uuid.uuid4().hex}"
        now = self._clock()
        with self.transaction() as db:
            db.execute(
                "INSERT OR IGNORE INTO sessions(session_id, metadata_json, created_at, updated_at) VALUES(?,?,?,?)",
                (session_id, canonical_json(metadata or {}), now, now),
            )
        return session_id

    def list_session_ids(self, *, active_only: bool = False) -> list[str]:
        """Return durable logical sessions in deterministic creation order.

        ``active_only`` means that at least one delegation in the session has
        not reached ``closed``.  Production device-event fanout uses this view
        so a newly created session sees only future world changes and dormant
        sessions do not accumulate unrelated device traffic.
        """

        if active_only:
            rows = self._db.execute(
                """SELECT s.session_id
                   FROM sessions s
                   WHERE EXISTS (
                       SELECT 1 FROM intents i
                       WHERE i.session_id=s.session_id AND i.lifecycle NOT IN (?,?)
                   )
                   ORDER BY s.created_at,s.session_id""",
                (IntentLifecycle.CLOSED.value, IntentLifecycle.PAUSED.value),
            ).fetchall()
        else:
            rows = self._db.execute(
                "SELECT session_id FROM sessions ORDER BY created_at,session_id"
            ).fetchall()
        return [str(row["session_id"]) for row in rows]

    def list_active_session_ids_at(self, occurred_at: int) -> list[str]:
        """Sessions whose current delegation already existed at event time."""

        if isinstance(occurred_at, bool) or not isinstance(occurred_at, int):
            raise ValueError("occurred_at_must_be_an_integer")
        if occurred_at < 1:
            raise ValueError("occurred_at_must_be_positive")
        rows = self._db.execute(
            """SELECT DISTINCT s.session_id,s.created_at
               FROM sessions s JOIN intents i ON i.session_id=s.session_id
               WHERE i.lifecycle NOT IN (?,?) AND (
                   i.created_at<=? OR EXISTS (
                       SELECT 1
                       FROM history h JOIN events e
                         ON e.session_id=h.session_id AND e.event_id=h.event_id
                       WHERE h.session_id=s.session_id
                         AND h.intent_id=i.intent_id
                         AND h.message_kind='new'
                         AND e.occurred_at<=?
                   )
               )
               ORDER BY s.created_at,s.session_id""",
            (
                IntentLifecycle.CLOSED.value,
                IntentLifecycle.PAUSED.value,
                occurred_at,
                occurred_at,
            ),
        ).fetchall()
        return [str(row["session_id"]) for row in rows]

    def list_runnable_session_ids(self, *, cursor_id: str) -> list[str]:
        """Return active sessions plus sessions with an unprocessed Core event."""

        normalized_cursor = str(cursor_id).strip()
        if not normalized_cursor:
            raise ValueError("cursor_id_must_not_be_empty")
        rows = self._db.execute(
            """SELECT s.session_id,s.created_at
               FROM sessions s
               WHERE EXISTS (
                   SELECT 1 FROM intents i
                   WHERE i.session_id=s.session_id AND i.lifecycle NOT IN (?,?)
               ) OR EXISTS (
                   SELECT 1 FROM events e
                   WHERE e.session_id=s.session_id
                     AND e.visible_to_agent=1
                     AND e.sequence>COALESCE((
                         SELECT c.ack_through FROM event_cursors c
                         WHERE c.session_id=s.session_id AND c.cursor_id=?
                     ),0)
               )
               ORDER BY s.created_at,s.session_id""",
            (
                IntentLifecycle.CLOSED.value,
                IntentLifecycle.PAUSED.value,
                normalized_cursor,
            ),
        ).fetchall()
        return [str(row["session_id"]) for row in rows]

    # ---- Android transport epoch --------------------------------------------

    def bind_android_capability_epochs(
        self,
        capabilities: Iterable[Mapping[str, Any]],
    ) -> dict[str, dict[str, Any]]:
        """Bind durable Core state to the current App-domain episodes.

        Optional App capability packs own databases and idempotency ledgers
        outside the Core SQLite file. Production validates only the packs that
        are explicitly enabled for this deployment; disabled packs expose no
        model tool and therefore create no startup APK/provider dependency.
        """

        normalized: list[dict[str, str]] = []
        for raw in capabilities:
            name = str(raw.get("capability_name", "")).strip()
            authority = str(raw.get("authority", "")).strip()
            episode_id = str(raw.get("episode_id", "")).strip()
            if name not in _ANDROID_CAPABILITIES:
                raise ValueError("invalid_android_capability_name")
            if not authority or len(authority) > 256:
                raise ValueError(f"invalid_android_capability_authority:{name}")
            if not episode_id or len(episode_id) > 256:
                raise ValueError(f"invalid_android_capability_episode:{name}")
            normalized.append({
                "capability_name": name,
                "authority": authority,
                "episode_id": episode_id,
            })
        names = [item["capability_name"] for item in normalized]
        if not names:
            raise ValueError("android_capability_binding_requires_enabled_pack")
        if len(set(names)) != len(names):
            raise ValueError("duplicate_android_capability_binding")

        now = self.next_causal_time()
        with self.transaction() as db:
            for item in normalized:
                name = item["capability_name"]
                existing = db.execute(
                    "SELECT * FROM android_capability_bindings WHERE capability_name=?",
                    (name,),
                ).fetchone()
                if existing is None:
                    durable = db.execute(
                        """SELECT 1 FROM operations
                           WHERE tool_name LIKE ? LIMIT 1""",
                        (f"{name}_%",),
                    ).fetchone()
                    resource = db.execute(
                        """SELECT 1 FROM resources
                           WHERE resource_type=? OR source_app LIKE ? LIMIT 1""",
                        (name, f"%{name}%"),
                    ).fetchone()
                    if durable is not None or resource is not None:
                        raise RuntimeError(
                            f"android_capability_unbound_core_state:{name}"
                        )
                    db.execute(
                        """INSERT INTO android_capability_bindings(
                           capability_name,authority,episode_id,bound_at,validated_at
                           ) VALUES(?,?,?,?,?)""",
                        (name, item["authority"], item["episode_id"], now, now),
                    )
                    continue
                expected = {
                    "authority": str(existing["authority"]),
                    "episode_id": str(existing["episode_id"]),
                }
                actual = {
                    "authority": item["authority"],
                    "episode_id": item["episode_id"],
                }
                if actual != expected:
                    raise RuntimeError(
                        f"android_capability_identity_changed:{name}"
                    )
                db.execute(
                    """UPDATE android_capability_bindings SET validated_at=?
                       WHERE capability_name=?""",
                    (now, name),
                )
        return {
            name: self.get_android_capability_binding(name)
            for name in sorted(names)
        }

    def get_android_capability_binding(self, capability_name: str) -> dict[str, Any]:
        name = str(capability_name).strip()
        if name not in _ANDROID_CAPABILITIES:
            raise ValueError("invalid_android_capability_name")
        row = self._db.execute(
            "SELECT * FROM android_capability_bindings WHERE capability_name=?",
            (name,),
        ).fetchone()
        if row is None:
            raise KeyError(name)
        return {
            "capability_name": str(row["capability_name"]),
            "authority": str(row["authority"]),
            "episode_id": str(row["episode_id"]),
            "bound_at": int(row["bound_at"]),
            "validated_at": int(row["validated_at"]),
        }

    def list_android_capability_bindings(self) -> list[dict[str, Any]]:
        rows = self._db.execute(
            "SELECT capability_name FROM android_capability_bindings ORDER BY capability_name"
        ).fetchall()
        return [
            self.get_android_capability_binding(str(row["capability_name"]))
            for row in rows
        ]

    def bind_android_transport_handshake(
        self,
        handshakes: Iterable[Mapping[str, Any]],
    ) -> dict[str, dict[str, Any]]:
        """Atomically bind the two provider cursors to this Core database.

        The Android provider owns cursor progress while Core owns all accepted
        user/world state.  Neither side is safe by itself after one database is
        reset or replaced, so startup persists and validates the complete
        identity tuple for both streams in one SQLite transaction.

        A missing Core binding may resume a provider cursor only at the exact
        zero/zero boundary and only while Core has no durable state for that
        stream.  This narrowly permits a crash after remote registration but
        before the first local handshake commit; every non-zero resumed cursor
        fails closed instead of silently skipping external rows.
        """

        normalized = [self._normalize_android_transport_handshake(item) for item in handshakes]
        names = [item["stream_name"] for item in normalized]
        if set(names) != _ANDROID_TRANSPORT_STREAMS or len(names) != len(
            _ANDROID_TRANSPORT_STREAMS
        ):
            raise ValueError("android_transport_handshake_requires_user_and_world")
        if len({item["client_id"] for item in normalized}) != len(normalized):
            raise ValueError("android_transport_client_ids_must_be_distinct")
        if len({item["provider_session_id"] for item in normalized}) != len(normalized):
            raise ValueError("android_transport_provider_sessions_must_be_distinct")
        epoch_identities = {
            (item["reset_generation"], item["reset_epoch"])
            for item in normalized
        }
        if len(epoch_identities) != 1:
            raise ValueError("android_transport_streams_have_different_reset_epochs")

        now = self.next_causal_time()
        with self.transaction() as db:
            for item in normalized:
                existing = db.execute(
                    "SELECT * FROM android_transport_bindings WHERE stream_name=?",
                    (item["stream_name"],),
                ).fetchone()
                if existing is None:
                    if item["ack_through"] != 0 or item["delivered_through"] != 0:
                        raise RuntimeError(
                            f"android_transport_unbound_nonzero_cursor:{item['stream_name']}"
                        )
                    if self._android_transport_has_durable_state(
                        db,
                        stream_name=item["stream_name"],
                    ):
                        raise RuntimeError(
                            f"android_transport_unbound_core_state:{item['stream_name']}"
                        )
                    db.execute(
                        """INSERT INTO android_transport_bindings(
                           stream_name,client_id,provider_session_id,
                           reset_generation,reset_epoch,protocol_version,
                           ack_through_at_bind,delivered_through_at_bind,
                           bound_at,validated_at
                           ) VALUES(?,?,?,?,?,?,?,?,?,?)""",
                        (
                            item["stream_name"],
                            item["client_id"],
                            item["provider_session_id"],
                            item["reset_generation"],
                            item["reset_epoch"],
                            item["protocol_version"],
                            item["ack_through"],
                            item["delivered_through"],
                            now,
                            now,
                        ),
                    )
                    continue

                expected = {
                    "client_id": str(existing["client_id"]),
                    "provider_session_id": str(existing["provider_session_id"]),
                    "reset_generation": str(existing["reset_generation"]),
                    "reset_epoch": int(existing["reset_epoch"]),
                    "protocol_version": int(existing["protocol_version"]),
                }
                actual = {name: item[name] for name in expected}
                if actual != expected:
                    raise RuntimeError(
                        f"android_transport_identity_changed:{item['stream_name']}"
                    )
                if item["resumed"] is not True:
                    raise RuntimeError(
                        f"android_transport_bound_cursor_not_resumed:{item['stream_name']}"
                    )
                if (
                    item["ack_through"] < int(existing["ack_through_at_bind"])
                    or item["delivered_through"]
                    < int(existing["delivered_through_at_bind"])
                ):
                    raise RuntimeError(
                        f"android_transport_cursor_regressed:{item['stream_name']}"
                    )
                db.execute(
                    """UPDATE android_transport_bindings SET
                       ack_through_at_bind=?,delivered_through_at_bind=?,validated_at=?
                       WHERE stream_name=?""",
                    (
                        item["ack_through"],
                        item["delivered_through"],
                        now,
                        item["stream_name"],
                    ),
                )

        return {
            stream_name: self.get_android_transport_binding(stream_name)
            for stream_name in sorted(_ANDROID_TRANSPORT_STREAMS)
        }

    def get_android_transport_binding(self, stream_name: str) -> dict[str, Any]:
        normalized = str(stream_name).strip()
        if normalized not in _ANDROID_TRANSPORT_STREAMS:
            raise ValueError("invalid_android_transport_stream_name")
        row = self._db.execute(
            "SELECT * FROM android_transport_bindings WHERE stream_name=?",
            (normalized,),
        ).fetchone()
        if row is None:
            raise KeyError(f"unbound Android transport: {normalized}")
        return dict(row)

    def list_android_transport_bindings(self) -> list[dict[str, Any]]:
        return [
            dict(row)
            for row in self._db.execute(
                "SELECT * FROM android_transport_bindings ORDER BY stream_name"
            ).fetchall()
        ]

    def freeze_android_world_ingress_barrier(
        self,
        *,
        reset_generation: str,
        reset_epoch: int,
        world_provider_session_id: str,
        world_sequence: int,
        world_event_id: str,
        payload_fingerprint: str,
        user_provider_session_id: str,
        frozen_user_sequence: int,
    ) -> tuple[dict[str, Any], bool]:
        """Persist one immutable cross-stream watermark before world ACK.

        The Android Provider captures the exact world row and current user tail
        in one Room read transaction.  Core freezes that watermark against the
        already-bound reset epoch so a crash or continuous later user traffic
        cannot move the ordering boundary for this world sequence.
        """

        generation = str(reset_generation).strip()
        world_session = str(world_provider_session_id).strip()
        user_session = str(user_provider_session_id).strip()
        event_id = str(world_event_id)
        fingerprint = str(payload_fingerprint).strip()
        for name, value in (
            ("reset_generation", generation),
            ("world_provider_session_id", world_session),
            ("user_provider_session_id", user_session),
            ("payload_fingerprint", fingerprint),
        ):
            if not value:
                raise ValueError(f"android_world_barrier_{name}_must_not_be_empty")
            if len(value) > 512:
                raise ValueError(f"android_world_barrier_{name}_is_too_long")
        if len(event_id) > 4_096:
            raise ValueError("android_world_barrier_event_id_is_too_long")
        for name, value, minimum in (
            ("reset_epoch", reset_epoch, 1),
            ("world_sequence", world_sequence, 1),
            ("frozen_user_sequence", frozen_user_sequence, 0),
        ):
            if isinstance(value, bool) or not isinstance(value, int) or value < minimum:
                raise ValueError(f"android_world_barrier_{name}_is_out_of_range")

        frozen_at = self.next_causal_time()
        created = False
        identity = {
            "reset_generation": generation,
            "reset_epoch": reset_epoch,
            "world_provider_session_id": world_session,
            "world_sequence": world_sequence,
            "world_event_id": event_id,
            "payload_fingerprint": fingerprint,
            "user_provider_session_id": user_session,
            "frozen_user_sequence": frozen_user_sequence,
        }
        with self.transaction() as db:
            user_binding = db.execute(
                """SELECT * FROM android_transport_bindings
                   WHERE stream_name='android_user_messages'"""
            ).fetchone()
            world_binding = db.execute(
                """SELECT * FROM android_transport_bindings
                   WHERE stream_name='android_world_events'"""
            ).fetchone()
            if user_binding is None or world_binding is None:
                raise RuntimeError("android_world_barrier_requires_bound_transport")
            expected_epoch = (
                str(world_binding["reset_generation"]),
                int(world_binding["reset_epoch"]),
            )
            if (
                expected_epoch != (generation, reset_epoch)
                or str(user_binding["reset_generation"]) != generation
                or int(user_binding["reset_epoch"]) != reset_epoch
                or str(world_binding["provider_session_id"]) != world_session
                or str(user_binding["provider_session_id"]) != user_session
            ):
                raise RuntimeError("android_world_barrier_transport_identity_mismatch")
            existing = db.execute(
                """SELECT * FROM android_world_ingress_barriers
                   WHERE reset_generation=? AND reset_epoch=? AND world_sequence=?""",
                (generation, reset_epoch, world_sequence),
            ).fetchone()
            if existing is None:
                db.execute(
                    """INSERT INTO android_world_ingress_barriers(
                       reset_generation,reset_epoch,world_provider_session_id,
                       world_sequence,world_event_id,payload_fingerprint,
                       user_provider_session_id,frozen_user_sequence,status,frozen_at
                       ) VALUES(?,?,?,?,?,?,?,?,'pending',?)""",
                    (
                        generation,
                        reset_epoch,
                        world_session,
                        world_sequence,
                        event_id,
                        fingerprint,
                        user_session,
                        frozen_user_sequence,
                        frozen_at,
                    ),
                )
                created = True
            elif any(existing[name] != value for name, value in identity.items()):
                raise RuntimeError("android_world_barrier_identity_conflict")
            persisted = db.execute(
                """SELECT * FROM android_world_ingress_barriers
                   WHERE reset_generation=? AND reset_epoch=? AND world_sequence=?""",
                (generation, reset_epoch, world_sequence),
            ).fetchone()
        return dict(persisted), created

    def mark_android_world_ingress_barrier_core_settled(
        self,
        *,
        reset_generation: str,
        reset_epoch: int,
        world_sequence: int,
        payload_fingerprint: str,
    ) -> dict[str, Any]:
        """Record that Core fanout/dead-letter is durable before Android ACK."""

        generation = str(reset_generation).strip()
        fingerprint = str(payload_fingerprint).strip()
        if not generation or not fingerprint:
            raise ValueError("android_world_barrier_settlement_requires_identity")
        settled_at = self.next_causal_time()
        with self.transaction() as db:
            row = db.execute(
                """SELECT * FROM android_world_ingress_barriers
                   WHERE reset_generation=? AND reset_epoch=? AND world_sequence=?""",
                (generation, reset_epoch, world_sequence),
            ).fetchone()
            if row is None:
                raise KeyError(f"unknown Android world barrier: {world_sequence}")
            if row["payload_fingerprint"] != fingerprint:
                raise RuntimeError("android_world_barrier_identity_conflict")
            if row["status"] == "pending":
                db.execute(
                    """UPDATE android_world_ingress_barriers
                       SET status='core_settled',core_settled_at=?
                       WHERE reset_generation=? AND reset_epoch=?
                         AND world_sequence=? AND status='pending'""",
                    (settled_at, generation, reset_epoch, world_sequence),
                )
            elif row["status"] != "core_settled":
                raise RuntimeError("android_world_barrier_invalid_status")
            persisted = db.execute(
                """SELECT * FROM android_world_ingress_barriers
                   WHERE reset_generation=? AND reset_epoch=? AND world_sequence=?""",
                (generation, reset_epoch, world_sequence),
            ).fetchone()
        return dict(persisted)

    def get_android_world_ingress_barrier(
        self,
        *,
        world_provider_session_id: str,
        world_sequence: int,
    ) -> dict[str, Any]:
        session_id = str(world_provider_session_id).strip()
        if not session_id:
            raise ValueError("world_provider_session_id_must_not_be_empty")
        if (
            isinstance(world_sequence, bool)
            or not isinstance(world_sequence, int)
            or world_sequence < 1
        ):
            raise ValueError("world_sequence_must_be_positive")
        row = self._db.execute(
            """SELECT * FROM android_world_ingress_barriers
               WHERE world_provider_session_id=? AND world_sequence=?""",
            (session_id, world_sequence),
        ).fetchone()
        if row is None:
            raise KeyError(f"unknown Android world barrier: {world_sequence}")
        return dict(row)

    def list_android_world_ingress_barriers(self) -> list[dict[str, Any]]:
        return [
            dict(row)
            for row in self._db.execute(
                """SELECT * FROM android_world_ingress_barriers
                   ORDER BY reset_epoch,world_sequence"""
            ).fetchall()
        ]

    def quarantine_android_user_message(
        self,
        *,
        provider_session_id: str,
        sequence: int,
        message_id: str | None,
        reason: str,
        payload: Mapping[str, Any],
    ) -> tuple[dict[str, Any], bool]:
        """Durably dead-letter one permanent poison row in the bound epoch.

        This path deliberately writes no History, Intent, Authorization, or
        agent-visible Event.  The caller may acknowledge Android only after
        this transaction returns, and an ACK-loss replay validates the exact
        same payload before returning the existing quarantine record.
        """

        session_identity = str(provider_session_id).strip()
        if not session_identity:
            raise ValueError("provider_session_id_must_not_be_empty")
        if isinstance(sequence, bool) or not isinstance(sequence, int) or sequence < 1:
            raise ValueError("android_user_dead_letter_sequence_must_be_positive")
        normalized_message_id = None
        if message_id is not None:
            normalized_message_id = str(message_id).strip() or None
            if normalized_message_id is not None and len(normalized_message_id) > 512:
                raise ValueError("android_user_dead_letter_message_id_is_too_long")
        normalized_reason = str(reason).strip()
        if not normalized_reason:
            raise ValueError("android_user_dead_letter_reason_must_not_be_empty")
        normalized_reason = normalized_reason[:512]
        payload_json = canonical_json(dict(payload))
        created = False
        with self.transaction() as db:
            binding = db.execute(
                """SELECT * FROM android_transport_bindings
                   WHERE stream_name='android_user_messages'"""
            ).fetchone()
            if binding is None:
                raise RuntimeError("android_user_dead_letter_requires_bound_transport")
            if binding["provider_session_id"] != session_identity:
                raise RuntimeError("android_user_dead_letter_transport_identity_mismatch")
            existing = db.execute(
                """SELECT * FROM android_user_dead_letters
                   WHERE stream_name='android_user_messages'
                     AND reset_generation=? AND reset_epoch=? AND sequence=?""",
                (
                    binding["reset_generation"],
                    binding["reset_epoch"],
                    sequence,
                ),
            ).fetchone()
            if existing is None:
                quarantined_at = self.next_causal_time()
                db.execute(
                    """INSERT INTO android_user_dead_letters(
                       stream_name,provider_session_id,reset_generation,reset_epoch,
                       sequence,message_id,reason,payload_json,quarantined_at
                       ) VALUES('android_user_messages',?,?,?,?,?,?,?,?)""",
                    (
                        session_identity,
                        binding["reset_generation"],
                        binding["reset_epoch"],
                        sequence,
                        normalized_message_id,
                        normalized_reason,
                        payload_json,
                        quarantined_at,
                    ),
                )
                created = True
            elif (
                existing["provider_session_id"] != session_identity
                or existing["message_id"] != normalized_message_id
                or existing["reason"] != normalized_reason
                or existing["payload_json"] != payload_json
            ):
                raise RuntimeError("android_user_dead_letter_identity_conflict")
            persisted = db.execute(
                """SELECT * FROM android_user_dead_letters
                   WHERE stream_name='android_user_messages'
                     AND reset_generation=? AND reset_epoch=? AND sequence=?""",
                (
                    binding["reset_generation"],
                    binding["reset_epoch"],
                    sequence,
                ),
            ).fetchone()
        return dict(persisted), created

    def list_android_user_dead_letters(self) -> list[dict[str, Any]]:
        return [
            dict(row) | {"payload": loads_object(row["payload_json"], {})}
            for row in self._db.execute(
                """SELECT * FROM android_user_dead_letters
                   ORDER BY reset_epoch,sequence"""
            ).fetchall()
        ]

    def quarantine_android_world_event(
        self,
        *,
        provider_session_id: str,
        sequence: int,
        event_id: str | None,
        reason: str,
        payload: Mapping[str, Any],
    ) -> tuple[dict[str, Any], bool]:
        """Durably quarantine one permanent world-row poison before ACK.

        The exact provider epoch and session are part of the identity. A lost
        Android ACK therefore replays into the same immutable Core row, while
        an unbound or replacement transport cannot use this path to discard an
        external event.
        """

        session_identity = str(provider_session_id).strip()
        if not session_identity:
            raise ValueError("provider_session_id_must_not_be_empty")
        if isinstance(sequence, bool) or not isinstance(sequence, int) or sequence < 1:
            raise ValueError("android_world_dead_letter_sequence_must_be_positive")
        normalized_event_id = None
        if event_id is not None:
            normalized_event_id = str(event_id).strip() or None
            if normalized_event_id is not None and len(normalized_event_id) > 512:
                raise ValueError("android_world_dead_letter_event_id_is_too_long")
        normalized_reason = str(reason).strip()
        if not normalized_reason:
            raise ValueError("android_world_dead_letter_reason_must_not_be_empty")
        normalized_reason = normalized_reason[:512]
        payload_json = canonical_json(dict(payload))
        created = False
        with self.transaction() as db:
            binding = db.execute(
                """SELECT * FROM android_transport_bindings
                   WHERE stream_name='android_world_events'"""
            ).fetchone()
            if binding is None:
                raise RuntimeError("android_world_dead_letter_requires_bound_transport")
            if binding["provider_session_id"] != session_identity:
                raise RuntimeError("android_world_dead_letter_transport_identity_mismatch")
            existing = db.execute(
                """SELECT * FROM android_world_dead_letters
                   WHERE stream_name='android_world_events'
                     AND reset_generation=? AND reset_epoch=? AND sequence=?""",
                (
                    binding["reset_generation"],
                    binding["reset_epoch"],
                    sequence,
                ),
            ).fetchone()
            if existing is None:
                quarantined_at = self.next_causal_time()
                db.execute(
                    """INSERT INTO android_world_dead_letters(
                       stream_name,provider_session_id,reset_generation,reset_epoch,
                       sequence,event_id,reason,payload_json,quarantined_at
                       ) VALUES('android_world_events',?,?,?,?,?,?,?,?)""",
                    (
                        session_identity,
                        binding["reset_generation"],
                        binding["reset_epoch"],
                        sequence,
                        normalized_event_id,
                        normalized_reason,
                        payload_json,
                        quarantined_at,
                    ),
                )
                created = True
            elif (
                existing["provider_session_id"] != session_identity
                or existing["event_id"] != normalized_event_id
                or existing["reason"] != normalized_reason
                or existing["payload_json"] != payload_json
            ):
                raise RuntimeError("android_world_dead_letter_identity_conflict")
            persisted = db.execute(
                """SELECT * FROM android_world_dead_letters
                   WHERE stream_name='android_world_events'
                     AND reset_generation=? AND reset_epoch=? AND sequence=?""",
                (
                    binding["reset_generation"],
                    binding["reset_epoch"],
                    sequence,
                ),
            ).fetchone()
        return dict(persisted), created

    def list_android_world_dead_letters(self) -> list[dict[str, Any]]:
        return [
            dict(row) | {"payload": loads_object(row["payload_json"], {})}
            for row in self._db.execute(
                """SELECT * FROM android_world_dead_letters
                   ORDER BY reset_epoch,sequence"""
            ).fetchall()
        ]

    @staticmethod
    def _normalize_android_transport_handshake(
        handshake: Mapping[str, Any],
    ) -> dict[str, Any]:
        if not isinstance(handshake, Mapping):
            raise TypeError("android_transport_handshake_must_be_an_object")
        stream_name = str(handshake.get("stream_name", "")).strip()
        if stream_name not in _ANDROID_TRANSPORT_STREAMS:
            raise ValueError("invalid_android_transport_stream_name")
        client_id = str(handshake.get("client_id", "")).strip()
        provider_session_id = str(handshake.get("provider_session_id", "")).strip()
        reset_generation = str(handshake.get("reset_generation", "")).strip()
        for name, value in (
            ("client_id", client_id),
            ("provider_session_id", provider_session_id),
            ("reset_generation", reset_generation),
        ):
            if not value:
                raise ValueError(f"android_transport_{name}_must_not_be_empty")
            if len(value) > 512:
                raise ValueError(f"android_transport_{name}_is_too_long")

        def integer(name: str, *, minimum: int) -> int:
            value = handshake.get(name)
            if isinstance(value, bool) or not isinstance(value, int) or value < minimum:
                raise ValueError(f"android_transport_{name}_is_out_of_range")
            return value

        protocol_version = integer("protocol_version", minimum=1)
        if protocol_version != 1:
            raise RuntimeError("unsupported_android_transport_protocol")
        ack_through = integer("ack_through", minimum=0)
        delivered_through = integer("delivered_through", minimum=0)
        if delivered_through < ack_through:
            raise ValueError("android_transport_delivered_before_ack")
        resumed = handshake.get("resumed")
        if not isinstance(resumed, bool):
            raise ValueError("android_transport_resumed_must_be_boolean")
        return {
            "stream_name": stream_name,
            "client_id": client_id,
            "provider_session_id": provider_session_id,
            "reset_generation": reset_generation,
            "reset_epoch": integer("reset_epoch", minimum=1),
            "protocol_version": protocol_version,
            "ack_through": ack_through,
            "delivered_through": delivered_through,
            "resumed": resumed,
        }

    @staticmethod
    def _android_transport_has_durable_state(
        db: sqlite3.Connection,
        *,
        stream_name: str,
    ) -> bool:
        if stream_name == "android_user_messages":
            return db.execute(
                "SELECT 1 FROM history WHERE message_id IS NOT NULL LIMIT 1"
            ).fetchone() is not None or db.execute(
                "SELECT 1 FROM android_user_dead_letters LIMIT 1"
            ).fetchone() is not None
        if stream_name == "android_world_events":
            return db.execute(
                "SELECT 1 FROM events LIMIT 1"
            ).fetchone() is not None or db.execute(
                "SELECT 1 FROM android_world_dead_letters LIMIT 1"
            ).fetchone() is not None or db.execute(
                "SELECT 1 FROM android_world_ingress_barriers LIMIT 1"
            ).fetchone() is not None
        raise ValueError("invalid_android_transport_stream_name")

    def _touch_session(self, db: sqlite3.Connection, session_id: str, now: int | None = None) -> None:
        db.execute("UPDATE sessions SET updated_at=? WHERE session_id=?", (now or self._clock(), session_id))

    def acquire_activation(self, session_id: str, activation_id: str, *, lease_ms: int) -> bool:
        now = self._clock()
        with self.transaction() as db:
            db.execute("DELETE FROM activation_leases WHERE session_id=? AND expires_at<=?", (session_id, now))
            row = db.execute("SELECT activation_id FROM activation_leases WHERE session_id=?", (session_id,)).fetchone()
            if row is not None:
                return False
            db.execute(
                "INSERT OR REPLACE INTO activation_leases(session_id,activation_id,acquired_at,expires_at) VALUES(?,?,?,?)",
                (session_id, activation_id, now, now + max(1_000, lease_ms)),
            )
        return True

    def release_activation(self, session_id: str, activation_id: str) -> None:
        with self.transaction() as db:
            db.execute("DELETE FROM activation_leases WHERE session_id=? AND activation_id=?", (session_id, activation_id))

    def add_intent(self, intent: Intent, *, session_id: str) -> Intent:
        now = intent.created_at or self._clock()
        updated = intent.updated_at or now
        if not isinstance(intent.horizon, Mapping):
            raise ValueError("task_horizon_must_be_an_object")
        horizon = dict(intent.horizon)
        expires_at = horizon.get("expires_at")
        if expires_at is not None and (
            isinstance(expires_at, bool)
            or not isinstance(expires_at, int)
            or expires_at < 0
        ):
            raise ValueError("invalid_task_horizon_expiry")
        if len(canonical_json(horizon).encode("utf-8")) > 16_000:
            raise ValueError("task_horizon_is_too_large")
        phase = TaskPhase(intent.phase)
        if (
            IntentLifecycle(intent.lifecycle) == IntentLifecycle.WATCHING
            and phase == TaskPhase.FULFILLING
        ):
            phase = TaskPhase.STEWARDING
        with self.transaction() as db:
            db.execute(
                """INSERT INTO intents(
                   intent_id,session_id,original_request,source_message_ref,lifecycle,
                   authority_json,notes_json,created_at,updated_at,mode,phase,
                   horizon_json,watch_conditions_json,current_constraints_json,
                   directive_version,closure_reason,verified_effect_refs_json,
                   scheduled_check_refs_json
                   ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                (intent.intent_id, session_id, intent.original_request, intent.source_message_ref,
                 intent.lifecycle.value, canonical_json(intent.authority_policy), canonical_json(intent.agent_notes),
                 now, updated, TaskMode(intent.mode).value, phase.value,
                 canonical_json(horizon), canonical_json(tuple(intent.watch_conditions)),
                 canonical_json(intent.current_constraints), int(intent.directive_version),
                 intent.closure_reason, canonical_json(tuple(intent.verified_effect_refs)),
                 canonical_json(tuple(intent.scheduled_check_refs))),
            )
            self._touch_session(db, session_id, updated)
        return self.get_intent(intent.intent_id)

    def get_intent(self, intent_id: str) -> Intent:
        row = self._db.execute("SELECT * FROM intents WHERE intent_id=?", (intent_id,)).fetchone()
        if row is None:
            raise KeyError(f"unknown intent: {intent_id}")
        return self._intent_from_row(row)

    def intent_belongs_to_session(self, intent_id: str, session_id: str) -> bool:
        return self._db.execute("SELECT 1 FROM intents WHERE intent_id=? AND session_id=?",
                                (intent_id, session_id)).fetchone() is not None

    def list_intents(self, session_id: str, *, include_closed: bool = True) -> list[Intent]:
        sql = "SELECT * FROM intents WHERE session_id=?"
        args: list[Any] = [session_id]
        if not include_closed:
            sql += " AND lifecycle != ?"
            args.append(IntentLifecycle.CLOSED.value)
        sql += " ORDER BY intent_id"
        return [self._intent_from_row(r) for r in self._db.execute(sql, args).fetchall()]

    def list_expired_tasks(self, now: int, *, limit: int = 1) -> list[Intent]:
        """Return non-closed tasks whose trusted wall-clock horizon has elapsed."""

        if isinstance(now, bool) or not isinstance(now, int) or now < 0:
            raise ValueError("task_horizon_now_must_not_be_negative")
        if isinstance(limit, bool) or not isinstance(limit, int) or not 1 <= limit <= 1_000:
            raise ValueError("task_horizon_limit_must_be_between_1_and_1000")
        rows = self._db.execute(
            "SELECT * FROM intents WHERE lifecycle!=? ORDER BY intent_id",
            (IntentLifecycle.CLOSED.value,),
        ).fetchall()
        due: list[tuple[int, Intent]] = []
        for row in rows:
            horizon = loads_object(row["horizon_json"], {})
            if not isinstance(horizon, Mapping):
                # Corrupt legacy rows remain fail-closed at every action path,
                # but must not starve the global expiry scan.
                continue
            expires_at = horizon.get("expires_at")
            if expires_at is None:
                continue
            if (
                isinstance(expires_at, bool)
                or not isinstance(expires_at, int)
                or expires_at < 0
            ):
                continue
            if now > expires_at:
                due.append((expires_at, self._intent_from_row(row)))
        due.sort(key=lambda item: (item[0], item[1].intent_id))
        return [intent for _expires_at, intent in due[:limit]]

    def _activation_task_directive_version_txn(
        self,
        db: sqlite3.Connection,
        *,
        session_id: str,
        activation_id: str,
        intent_id: str,
        expected_directive_version: int | None,
    ) -> int:
        """Return the immutable task version authorized by one activation.

        Store mutators use this inside the same ``BEGIN IMMEDIATE`` transaction
        as their write.  A caller therefore cannot substitute the task's newer
        live version to let a stale activation cross a user directive.
        """

        if expected_directive_version is not None and (
            isinstance(expected_directive_version, bool)
            or not isinstance(expected_directive_version, int)
            or expected_directive_version < 0
        ):
            raise ValueError("invalid_expected_directive_version")
        row = db.execute(
            "SELECT snapshot_json FROM snapshots WHERE session_id=? AND activation_id=?",
            (session_id, activation_id),
        ).fetchone()
        if row is None:
            raise ValueError("activation_out_of_session")
        snapshot = loads_object(row["snapshot_json"], {})
        if not isinstance(snapshot, Mapping):
            raise RuntimeError("invalid_activation_snapshot")
        snapshotted_version: int | None = None
        intents = snapshot.get("intents", ())
        if isinstance(intents, (list, tuple)):
            for item in intents:
                if isinstance(item, Mapping) and item.get("intent_id") == intent_id:
                    raw_version = item.get("directive_version", 0)
                    if (
                        isinstance(raw_version, bool)
                        or not isinstance(raw_version, int)
                        or raw_version < 0
                    ):
                        raise RuntimeError("invalid_activation_task_directive_version")
                    snapshotted_version = raw_version
                    break
        if snapshotted_version is None:
            raise ValueError("intent_not_in_activation")
        if (
            expected_directive_version is not None
            and expected_directive_version != snapshotted_version
        ):
            raise ValueError("expected_directive_version_not_from_activation")
        return snapshotted_version

    # ---- delegated-task directives and lifecycle -----------------------------

    @staticmethod
    def _bounded_identifier(name: str, value: str, *, maximum: int = 512) -> str:
        rendered = str(value).strip()
        if not rendered:
            raise ValueError(f"{name}_must_not_be_empty")
        if len(rendered) > maximum:
            raise ValueError(f"{name}_is_too_long")
        return rendered

    @staticmethod
    def _normalized_string_refs(name: str, values: Iterable[str]) -> tuple[str, ...]:
        if isinstance(values, (str, bytes)):
            raise ValueError(f"{name}_must_be_a_sequence")
        normalized = tuple(dict.fromkeys(str(value).strip() for value in values))
        if any(not value or len(value) > 512 for value in normalized):
            raise ValueError(f"invalid_{name}")
        if len(normalized) > 1_000:
            raise ValueError(f"too_many_{name}")
        return normalized

    @staticmethod
    def _lifecycle_transition_allowed(
        before: IntentLifecycle,
        after: IntentLifecycle,
    ) -> bool:
        if before == after:
            return True
        allowed = {
            IntentLifecycle.OPEN: {
                IntentLifecycle.WATCHING,
                IntentLifecycle.AWAITING_USER,
                IntentLifecycle.PAUSED,
                IntentLifecycle.CLOSED,
            },
            IntentLifecycle.WATCHING: {
                IntentLifecycle.OPEN,
                IntentLifecycle.AWAITING_USER,
                IntentLifecycle.PAUSED,
                IntentLifecycle.CLOSED,
            },
            IntentLifecycle.AWAITING_USER: {
                IntentLifecycle.OPEN,
                IntentLifecycle.WATCHING,
                IntentLifecycle.PAUSED,
                IntentLifecycle.CLOSED,
            },
            IntentLifecycle.PAUSED: {
                IntentLifecycle.OPEN,
                IntentLifecycle.WATCHING,
                IntentLifecycle.CLOSED,
            },
            IntentLifecycle.CLOSED: set(),
        }
        return after in allowed[before]

    @staticmethod
    def _normalized_closure_reason(value: str | None) -> str | None:
        if value is None:
            return None
        rendered = str(value).strip()
        if rendered not in _CLOSURE_REASONS:
            raise ValueError("invalid_task_closure_reason")
        return rendered

    def list_user_directives(
        self,
        intent_id: str,
        *,
        session_id: str | None = None,
        limit: int | None = None,
    ) -> list[UserDirective]:
        iid = self._bounded_identifier("intent_id", intent_id)
        if limit is not None and (
            isinstance(limit, bool)
            or not isinstance(limit, int)
            or not 1 <= limit <= 1_000
        ):
            raise ValueError("directive_limit_must_be_between_1_and_1000")
        sql = (
            "SELECT d.* FROM user_directives d "
            "JOIN intents i ON i.intent_id=d.intent_id WHERE d.intent_id=?"
        )
        args: list[Any] = [iid]
        sid: str | None = None
        if session_id is not None:
            sid = self._bounded_identifier("session_id", session_id)
            sql += " AND i.session_id=?"
            args.append(sid)
        if limit is None:
            sql += " ORDER BY d.directive_version,d.directive_id"
        else:
            sql += " ORDER BY d.directive_version DESC,d.directive_id DESC LIMIT ?"
            args.append(limit)
        rows = self._db.execute(sql, args).fetchall()
        if sid is not None and not self.intent_belongs_to_session(iid, sid):
            raise ValueError("directive_intent_out_of_session")
        if session_id is None and self._db.execute(
            "SELECT 1 FROM intents WHERE intent_id=?", (iid,)
        ).fetchone() is None:
            raise KeyError(f"unknown intent: {iid}")
        directives = [self._directive_from_row(row) for row in rows]
        return directives if limit is None else list(reversed(directives))

    # Compatibility spelling for early task-surface callers.
    def list_intent_directives(
        self,
        intent_id: str,
        *,
        session_id: str | None = None,
        limit: int | None = None,
    ) -> list[UserDirective]:
        return self.list_user_directives(
            intent_id,
            session_id=session_id,
            limit=limit,
        )

    def append_user_directive(
        self,
        intent_id: str,
        kind: str,
        text: str,
        *,
        session_id: str,
        directive_id: str | None = None,
        source_message_ref: str = "",
        observed_at: int | None = None,
        normalized_delta: Mapping[str, Any] | None = None,
        supersedes: Iterable[str] = (),
        expected_directive_version: int | None = None,
        lifecycle: IntentLifecycle | str | None = None,
        phase: TaskPhase | str | None = None,
        closure_reason: str | None | object = _NO_CHANGE,
    ) -> UserDirective:
        iid = self._bounded_identifier("intent_id", intent_id)
        did = directive_id or f"directive_{uuid.uuid4().hex}"
        with self.transaction() as db:
            return self._append_user_directive(
                db,
                session_id=session_id,
                intent_id=iid,
                directive_id=did,
                kind=kind,
                text=text,
                source_message_ref=source_message_ref,
                observed_at=observed_at,
                normalized_delta=normalized_delta,
                supersedes=supersedes,
                expected_directive_version=expected_directive_version,
                lifecycle=lifecycle,
                phase=phase,
                closure_reason=closure_reason,
            )

    def _append_user_directive(
        self,
        db: sqlite3.Connection,
        *,
        session_id: str,
        intent_id: str,
        directive_id: str,
        kind: str,
        text: str,
        source_message_ref: str = "",
        observed_at: int | None = None,
        normalized_delta: Mapping[str, Any] | None = None,
        supersedes: Iterable[str] = (),
        expected_directive_version: int | None = None,
        lifecycle: IntentLifecycle | str | None = None,
        phase: TaskPhase | str | None = None,
        closure_reason: str | None | object = _NO_CHANGE,
        updated_at: int | None = None,
    ) -> UserDirective:
        """Append and materialize one directive inside the caller's transaction."""

        sid = self._bounded_identifier("session_id", session_id)
        iid = self._bounded_identifier("intent_id", intent_id)
        did = self._bounded_identifier("directive_id", directive_id)
        directive_kind = str(kind).strip().lower()
        if directive_kind not in _DIRECTIVE_KINDS:
            raise ValueError("invalid_user_directive_kind")
        directive_text = str(text)
        if not directive_text.strip():
            raise ValueError("user_directive_text_must_not_be_empty")
        if len(directive_text) > 64_000:
            raise ValueError("user_directive_text_is_too_long")
        source_ref = str(source_message_ref).strip()
        if len(source_ref) > 1_024:
            raise ValueError("source_message_ref_is_too_long")
        delta = dict(normalized_delta or {})
        encoded_delta = canonical_json(delta)
        if len(encoded_delta.encode("utf-8")) > 32_000:
            raise ValueError("normalized_directive_delta_is_too_large")
        superseded = self._normalized_string_refs("supersedes", supersedes)
        encoded_supersedes = canonical_json(superseded)
        if expected_directive_version is not None and (
            isinstance(expected_directive_version, bool)
            or not isinstance(expected_directive_version, int)
            or expected_directive_version < 0
        ):
            raise ValueError("invalid_expected_directive_version")

        intent = db.execute(
            "SELECT * FROM intents WHERE intent_id=? AND session_id=?",
            (iid, sid),
        ).fetchone()
        if intent is None:
            raise ValueError("directive_intent_out_of_session")
        existing = db.execute(
            "SELECT * FROM user_directives WHERE directive_id=?",
            (did,),
        ).fetchone()
        if existing is not None:
            identity_matches = (
                existing["intent_id"] == iid
                and existing["kind"] == directive_kind
                and existing["text"] == directive_text
                and existing["source_message_ref"] == source_ref
                and existing["supersedes_json"] == encoded_supersedes
                and existing["normalized_delta_json"] == encoded_delta
            )
            if observed_at is not None:
                identity_matches = identity_matches and int(existing["observed_at"]) == int(
                    observed_at
                )
            if not identity_matches:
                raise ValueError("directive_id_reused_with_different_payload")
            return self._directive_from_row(existing)

        current_version = int(intent["directive_version"])
        if (
            expected_directive_version is not None
            and current_version != expected_directive_version
        ):
            raise RuntimeError("directive_version_conflict")
        if superseded:
            placeholders = ",".join("?" for _ in superseded)
            known = {
                str(row["directive_id"])
                for row in db.execute(
                    f"""SELECT directive_id FROM user_directives
                        WHERE intent_id=? AND directive_id IN ({placeholders})""",
                    (iid, *superseded),
                ).fetchall()
            }
            if known != set(superseded):
                raise ValueError("directive_supersedes_unknown_directive")

        before_lifecycle = IntentLifecycle(intent["lifecycle"])
        target_lifecycle = (
            before_lifecycle if lifecycle is None else IntentLifecycle(lifecycle)
        )
        if not self._lifecycle_transition_allowed(before_lifecycle, target_lifecycle):
            raise ValueError("invalid_task_lifecycle_transition")
        target_phase = TaskPhase(intent["phase"]) if phase is None else TaskPhase(phase)
        target_closure = (
            intent["closure_reason"]
            if closure_reason is _NO_CHANGE
            else self._normalized_closure_reason(closure_reason)
        )
        if target_lifecycle == IntentLifecycle.CLOSED and target_closure is None:
            raise ValueError("closed_task_requires_closure_reason")
        if target_lifecycle != IntentLifecycle.CLOSED and target_closure is not None:
            raise ValueError("active_task_cannot_have_closure_reason")

        event_time = (
            self.next_causal_time()
            if observed_at is None
            else int(observed_at)
        )
        if event_time < 0:
            raise ValueError("directive_observed_at_must_not_be_negative")
        record_time = (
            self.next_causal_time(after=event_time)
            if updated_at is None
            else int(updated_at)
        )
        if record_time < event_time:
            raise ValueError("directive_updated_at_precedes_observed_at")
        next_version = current_version + 1
        constraints = loads_object(intent["current_constraints_json"], {})
        if not isinstance(constraints, Mapping):
            raise RuntimeError("invalid_materialized_task_constraints")
        materialized = dict(constraints)
        materialized.update(delta)

        db.execute(
            """INSERT INTO user_directives(
               directive_id,intent_id,directive_version,kind,text,
               source_message_ref,observed_at,supersedes_json,normalized_delta_json
               ) VALUES(?,?,?,?,?,?,?,?,?)""",
            (
                did,
                iid,
                next_version,
                directive_kind,
                directive_text,
                source_ref,
                event_time,
                encoded_supersedes,
                encoded_delta,
            ),
        )
        changed = db.execute(
            """UPDATE intents SET
               lifecycle=?,phase=?,current_constraints_json=?,directive_version=?,
               closure_reason=?,updated_at=?
               WHERE intent_id=? AND session_id=? AND directive_version=?""",
            (
                target_lifecycle.value,
                target_phase.value,
                canonical_json(materialized),
                next_version,
                target_closure,
                record_time,
                iid,
                sid,
                current_version,
            ),
        ).rowcount
        if changed != 1:
            raise RuntimeError("directive_version_conflict")
        self._touch_session(db, sid, record_time)
        persisted = db.execute(
            "SELECT * FROM user_directives WHERE directive_id=?",
            (did,),
        ).fetchone()
        return self._directive_from_row(persisted)

    def transition_task(
        self,
        intent_id: str,
        *,
        session_id: str,
        expected_lifecycle: IntentLifecycle | str,
        expected_directive_version: int,
        lifecycle: IntentLifecycle | str | None = None,
        phase: TaskPhase | str | None = None,
        closure_reason: str | None | object = _NO_CHANGE,
        verified_effect_refs: Iterable[str] | None = None,
    ) -> Intent:
        """CAS a trusted lifecycle transition; model RunResult never calls this implicitly."""

        sid = self._bounded_identifier("session_id", session_id)
        iid = self._bounded_identifier("intent_id", intent_id)
        expected = IntentLifecycle(expected_lifecycle)
        if (
            isinstance(expected_directive_version, bool)
            or not isinstance(expected_directive_version, int)
            or expected_directive_version < 0
        ):
            raise ValueError("invalid_expected_directive_version")
        with self.transaction() as db:
            row = db.execute(
                "SELECT * FROM intents WHERE intent_id=? AND session_id=?",
                (iid, sid),
            ).fetchone()
            if row is None:
                raise ValueError("task_out_of_session")
            before = IntentLifecycle(row["lifecycle"])
            if before != expected:
                raise RuntimeError("task_lifecycle_conflict")
            if int(row["directive_version"]) != expected_directive_version:
                raise RuntimeError("directive_version_conflict")
            target = before if lifecycle is None else IntentLifecycle(lifecycle)
            if not self._lifecycle_transition_allowed(before, target):
                raise ValueError("invalid_task_lifecycle_transition")
            target_phase = TaskPhase(row["phase"]) if phase is None else TaskPhase(phase)
            target_closure = (
                row["closure_reason"]
                if closure_reason is _NO_CHANGE
                else self._normalized_closure_reason(closure_reason)
            )
            if target == IntentLifecycle.CLOSED and target_closure is None:
                raise ValueError("closed_task_requires_closure_reason")
            if target != IntentLifecycle.CLOSED and target_closure is not None:
                raise ValueError("active_task_cannot_have_closure_reason")
            existing_effects = tuple(loads_object(row["verified_effect_refs_json"], []))
            effects = existing_effects
            if verified_effect_refs is not None:
                additions = self._normalized_string_refs(
                    "verified_effect_refs", verified_effect_refs,
                )
                effects = tuple(dict.fromkeys(existing_effects + additions))
            now = self.next_causal_time()
            if target in {IntentLifecycle.PAUSED, IntentLifecycle.CLOSED}:
                self._cancel_task_checks_txn(
                    db,
                    intent_id=iid,
                    cancelled_at=now,
                    reason=(
                        "task_paused" if target == IntentLifecycle.PAUSED else "task_closed"
                    ),
                )
                self._enqueue_question_dismissals(
                    db,
                    intent_id=iid,
                    reason=(
                        "intent_paused"
                        if target == IntentLifecycle.PAUSED
                        else "intent_closed"
                    ),
                    requested_at=now,
                )
                db.execute(
                    """UPDATE authorizations SET status='revoked'
                       WHERE intent_id=? AND status='active'""",
                    (iid,),
                )
                db.execute(
                    """UPDATE questions SET
                       status=CASE WHEN status='reserved' THEN 'invalidated'
                                   ELSE 'dismissed' END,
                       answered_at=?
                       WHERE intent_id=? AND status IN ('reserved','open')""",
                    (now, iid),
                )
            changed = db.execute(
                """UPDATE intents SET lifecycle=?,phase=?,closure_reason=?,
                   verified_effect_refs_json=?,updated_at=?
                   WHERE intent_id=? AND session_id=? AND lifecycle=?
                     AND directive_version=?""",
                (
                    target.value,
                    target_phase.value,
                    target_closure,
                    canonical_json(effects),
                    now,
                    iid,
                    sid,
                    expected.value,
                    expected_directive_version,
                ),
            ).rowcount
            if changed != 1:
                raise RuntimeError("task_transition_cas_failed")
            self._touch_session(db, sid, now)
        return self.get_intent(iid)

    def mark_initial_result_verified(
        self,
        intent_id: str,
        *,
        session_id: str,
        expected_directive_version: int,
        expected_lifecycle: IntentLifecycle | str = IntentLifecycle.OPEN,
        verified_effect_refs: Iterable[str] = (),
    ) -> Intent:
        """Advance only after a trusted initial-result verifier has succeeded."""

        task = self.get_intent(intent_id)
        if not self.intent_belongs_to_session(intent_id, session_id):
            raise ValueError("task_out_of_session")
        if task.mode == TaskMode.ONE_SHOT:
            return self.transition_task(
                intent_id,
                session_id=session_id,
                expected_lifecycle=expected_lifecycle,
                expected_directive_version=expected_directive_version,
                lifecycle=IntentLifecycle.CLOSED,
                phase=TaskPhase.FULFILLING,
                closure_reason="completed",
                verified_effect_refs=verified_effect_refs,
            )
        return self.transition_task(
            intent_id,
            session_id=session_id,
            expected_lifecycle=expected_lifecycle,
            expected_directive_version=expected_directive_version,
            lifecycle=IntentLifecycle.WATCHING,
            phase=TaskPhase.STEWARDING,
            closure_reason=None,
            verified_effect_refs=verified_effect_refs,
        )

    # ---- durable delegated-task checks ---------------------------------------

    @staticmethod
    def _normalized_task_check_reason(
        reason: Mapping[str, Any] | str,
    ) -> str | dict[str, Any]:
        if isinstance(reason, str):
            text = reason.strip()
            if not text:
                raise ValueError("task_check_reason_must_not_be_empty")
            normalized: str | dict[str, Any] = text
        elif isinstance(reason, Mapping):
            normalized = dict(reason)
            if not normalized:
                raise ValueError("task_check_reason_must_not_be_empty")
        else:
            raise ValueError("task_check_reason_must_be_string_or_object")
        encoded = canonical_json(normalized)
        if len(encoded.encode("utf-8")) > 16_000:
            raise ValueError("task_check_reason_is_too_large")
        return normalized

    def get_task_check(self, check_id: str) -> TaskCheck:
        cid = self._bounded_identifier("check_id", check_id)
        row = self._db.execute(
            "SELECT * FROM task_checks WHERE check_id=?",
            (cid,),
        ).fetchone()
        if row is None:
            raise KeyError(f"unknown task check: {cid}")
        return self._task_check_from_row(row)

    def list_task_checks(
        self,
        intent_id: str,
        session_id: str | None = None,
        include_terminal: bool = True,
        limit: int | None = None,
    ) -> list[TaskCheck]:
        iid = self._bounded_identifier("intent_id", intent_id)
        if limit is not None and (
            isinstance(limit, bool)
            or not isinstance(limit, int)
            or not 1 <= limit <= 1_000
        ):
            raise ValueError("task_check_limit_must_be_between_1_and_1000")
        sql = (
            "SELECT c.* FROM task_checks c "
            "JOIN intents i ON i.intent_id=c.intent_id WHERE c.intent_id=?"
        )
        args: list[Any] = [iid]
        if session_id is not None:
            sid = self._bounded_identifier("session_id", session_id)
            sql += " AND i.session_id=?"
            args.append(sid)
        if not include_terminal:
            sql += " AND c.status='scheduled'"
        if include_terminal and limit is not None:
            sql += " ORDER BY c.updated_at DESC,c.check_id DESC LIMIT ?"
            args.append(limit)
        else:
            sql += " ORDER BY c.due_at,c.check_id"
            if limit is not None:
                sql += " LIMIT ?"
                args.append(limit)
        rows = self._db.execute(sql, args).fetchall()
        if session_id is not None and not self.intent_belongs_to_session(iid, sid):
            raise ValueError("task_check_intent_out_of_session")
        if session_id is None and self._db.execute(
            "SELECT 1 FROM intents WHERE intent_id=?", (iid,)
        ).fetchone() is None:
            raise KeyError(f"unknown intent: {iid}")
        checks = [self._task_check_from_row(row) for row in rows]
        if include_terminal and limit is not None:
            checks.reverse()
        return checks

    def schedule_task_check(
        self,
        intent_id: str,
        due_at: int,
        reason: Mapping[str, Any] | str,
        session_id: str,
        activation_id: str,
        call_id: str,
        *,
        expected_directive_version: int | None = None,
    ) -> TaskCheck:
        iid = self._bounded_identifier("intent_id", intent_id)
        sid = self._bounded_identifier("session_id", session_id)
        aid = self._bounded_identifier("activation_id", activation_id)
        cid = self._bounded_identifier("call_id", call_id)
        if isinstance(due_at, bool) or not isinstance(due_at, int) or due_at < 1:
            raise ValueError("task_check_due_at_must_be_positive_integer")
        normalized_reason = self._normalized_task_check_reason(reason)
        encoded_reason = canonical_json(normalized_reason)
        check_id = "task_check_" + digest({
            "session_id": sid,
            "intent_id": iid,
            "activation_id": aid,
            "call_id": cid,
        })[:40]
        record_time = self.next_causal_time()
        with self.transaction() as db:
            wall_now = int(self._clock())
            intent = db.execute(
                "SELECT * FROM intents WHERE intent_id=? AND session_id=?",
                (iid, sid),
            ).fetchone()
            if intent is None:
                raise ValueError("task_check_intent_out_of_session")
            existing = db.execute(
                "SELECT * FROM task_checks WHERE check_id=?",
                (check_id,),
            ).fetchone()
            if existing is not None:
                if (
                    existing["intent_id"] != iid
                    or int(existing["due_at"]) != due_at
                    or existing["reason_json"] != encoded_reason
                    or existing["activation_id"] != aid
                    or existing["call_id"] != cid
                ):
                    raise ValueError("task_check_identity_mismatch")
                return self._task_check_from_row(existing)
            activation_version = self._activation_task_directive_version_txn(
                db,
                session_id=sid,
                activation_id=aid,
                intent_id=iid,
                expected_directive_version=expected_directive_version,
            )
            if int(intent["directive_version"]) != activation_version:
                raise RuntimeError("intent_directive_version_changed_since_activation")
            if IntentLifecycle(intent["lifecycle"]) in {
                IntentLifecycle.PAUSED,
                IntentLifecycle.CLOSED,
            }:
                raise ValueError("task_check_requires_actionable_task")
            horizon = loads_object(intent["horizon_json"], {})
            if not isinstance(horizon, Mapping):
                raise RuntimeError("invalid_task_horizon")
            expires_at = horizon.get("expires_at")
            if expires_at is not None:
                if (
                    isinstance(expires_at, bool)
                    or not isinstance(expires_at, int)
                    or expires_at < 0
                ):
                    raise RuntimeError("invalid_task_horizon_expiry")
                if wall_now > expires_at:
                    raise ValueError("task_horizon_expired")
                if due_at > expires_at:
                    raise ValueError("task_check_exceeds_horizon")
            refs = tuple(loads_object(intent["scheduled_check_refs_json"], []))
            if len(refs) >= 100:
                raise ValueError("too_many_scheduled_task_checks")
            db.execute(
                """INSERT INTO task_checks(
                   check_id,intent_id,due_at,reason_json,status,activation_id,call_id,
                   created_at,updated_at
                   ) VALUES(?,?,?,?,'scheduled',?,?,?,?)""",
                (
                    check_id,
                    iid,
                    due_at,
                    encoded_reason,
                    aid,
                    cid,
                    record_time,
                    record_time,
                ),
            )
            updated_refs = tuple(dict.fromkeys(refs + (check_id,)))
            db.execute(
                """UPDATE intents SET scheduled_check_refs_json=?,updated_at=?
                   WHERE intent_id=?""",
                (canonical_json(updated_refs), record_time, iid),
            )
            self._touch_session(db, sid, record_time)
            persisted = db.execute(
                "SELECT * FROM task_checks WHERE check_id=?",
                (check_id,),
            ).fetchone()
        return self._task_check_from_row(persisted)

    def cancel_task_check(
        self,
        check_id: str,
        intent_id: str,
        session_id: str,
        activation_id: str,
        call_id: str,
        *,
        expected_directive_version: int | None = None,
    ) -> TaskCheck:
        check = self._bounded_identifier("check_id", check_id)
        iid = self._bounded_identifier("intent_id", intent_id)
        sid = self._bounded_identifier("session_id", session_id)
        aid = self._bounded_identifier("activation_id", activation_id)
        cid = self._bounded_identifier("call_id", call_id)
        now = self.next_causal_time()
        with self.transaction() as db:
            row = db.execute(
                """SELECT c.*,i.session_id,i.scheduled_check_refs_json
                   FROM task_checks c JOIN intents i ON i.intent_id=c.intent_id
                   WHERE c.check_id=?""",
                (check,),
            ).fetchone()
            if row is None:
                raise KeyError(f"unknown task check: {check}")
            if row["intent_id"] != iid or row["session_id"] != sid:
                raise ValueError("task_check_out_of_session_or_intent")
            if row["status"] == "cancelled":
                return self._task_check_from_row(row)
            if row["status"] == "fired":
                raise ValueError("fired_task_check_cannot_be_cancelled")
            if row["status"] != "scheduled":
                raise RuntimeError("invalid_task_check_status")
            activation_version = self._activation_task_directive_version_txn(
                db,
                session_id=sid,
                activation_id=aid,
                intent_id=iid,
                expected_directive_version=expected_directive_version,
            )
            live_intent = db.execute(
                "SELECT directive_version,lifecycle FROM intents WHERE intent_id=?",
                (iid,),
            ).fetchone()
            if live_intent is None:
                raise ValueError("task_check_intent_out_of_session")
            if int(live_intent["directive_version"]) != activation_version:
                raise RuntimeError("intent_directive_version_changed_since_activation")
            if IntentLifecycle(live_intent["lifecycle"]) in {
                IntentLifecycle.PAUSED,
                IntentLifecycle.CLOSED,
            }:
                raise ValueError("task_check_requires_actionable_task")
            db.execute(
                """UPDATE task_checks SET status='cancelled',updated_at=?,cancelled_at=?,
                   cancel_activation_id=?,cancel_call_id=?,terminal_reason='cancelled'
                   WHERE check_id=? AND status='scheduled'""",
                (now, now, aid, cid, check),
            )
            refs = tuple(loads_object(row["scheduled_check_refs_json"], []))
            db.execute(
                """UPDATE intents SET scheduled_check_refs_json=?,updated_at=?
                   WHERE intent_id=?""",
                (canonical_json(tuple(ref for ref in refs if ref != check)), now, iid),
            )
            self._touch_session(db, sid, now)
            persisted = db.execute(
                "SELECT * FROM task_checks WHERE check_id=?",
                (check,),
            ).fetchone()
        return self._task_check_from_row(persisted)

    def _cancel_task_checks_txn(
        self,
        db: sqlite3.Connection,
        *,
        intent_id: str,
        cancelled_at: int,
        reason: str,
        activation_id: str = "",
        call_id: str = "",
    ) -> list[TaskCheck]:
        """Cancel every future check inside an existing lifecycle transaction."""

        iid = self._bounded_identifier("intent_id", intent_id)
        terminal_reason = str(reason).strip()
        if not terminal_reason or len(terminal_reason) > 512:
            raise ValueError("invalid_task_check_cancellation_reason")
        if isinstance(cancelled_at, bool) or not isinstance(cancelled_at, int) or cancelled_at < 0:
            raise ValueError("invalid_task_check_cancelled_at")
        aid = str(activation_id).strip()
        cid = str(call_id).strip()
        rows = db.execute(
            "SELECT check_id FROM task_checks WHERE intent_id=? AND status='scheduled'",
            (iid,),
        ).fetchall()
        check_ids = tuple(str(row["check_id"]) for row in rows)
        intent = db.execute(
            "SELECT scheduled_check_refs_json FROM intents WHERE intent_id=?",
            (iid,),
        ).fetchone()
        if intent is None:
            raise KeyError(f"unknown intent: {iid}")
        refs = tuple(loads_object(intent["scheduled_check_refs_json"], []))
        if not check_ids:
            if refs:
                db.execute(
                    """UPDATE intents SET scheduled_check_refs_json='[]',updated_at=?
                       WHERE intent_id=?""",
                    (cancelled_at, iid),
                )
            return []
        placeholders = ",".join("?" for _ in check_ids)
        db.execute(
            f"""UPDATE task_checks SET status='cancelled',updated_at=?,cancelled_at=?,
                cancel_activation_id=?,cancel_call_id=?,terminal_reason=?
                WHERE check_id IN ({placeholders}) AND status='scheduled'""",
            (cancelled_at, cancelled_at, aid, cid, terminal_reason, *check_ids),
        )
        cancelled = set(check_ids)
        db.execute(
            """UPDATE intents SET scheduled_check_refs_json=?,updated_at=?
               WHERE intent_id=?""",
            (
                canonical_json(tuple(ref for ref in refs if ref not in cancelled)),
                cancelled_at,
                iid,
            ),
        )
        settled = db.execute(
            f"SELECT * FROM task_checks WHERE check_id IN ({placeholders}) ORDER BY due_at,check_id",
            check_ids,
        ).fetchall()
        return [self._task_check_from_row(row) for row in settled]

    def list_due_task_checks(
        self,
        now: int,
        limit: int = 1,
        session_id: str | None = None,
    ) -> list[TaskCheck]:
        if isinstance(now, bool) or not isinstance(now, int) or now < 0:
            raise ValueError("task_check_now_must_not_be_negative")
        if isinstance(limit, bool) or not isinstance(limit, int) or not 1 <= limit <= 1_000:
            raise ValueError("task_check_limit_must_be_between_1_and_1000")
        sql = (
            """SELECT c.* FROM task_checks c
               JOIN intents i ON i.intent_id=c.intent_id
               WHERE c.status='scheduled' AND c.due_at<=?
                 AND i.lifecycle NOT IN (?,?)"""
        )
        args: list[Any] = [
            now,
            IntentLifecycle.PAUSED.value,
            IntentLifecycle.CLOSED.value,
        ]
        if session_id is not None:
            sql += " AND i.session_id=?"
            args.append(self._bounded_identifier("session_id", session_id))
        sql += " ORDER BY c.due_at,c.check_id LIMIT ?"
        args.append(limit)
        return [
            self._task_check_from_row(row)
            for row in self._db.execute(sql, args).fetchall()
        ]

    def fire_task_check(
        self,
        check_id: str,
        event: ActivationEvent,
        intent_id: str | None = None,
        session_id: str | None = None,
        *,
        current_time: int | None = None,
    ) -> tuple[TaskCheck, ActivationEvent]:
        """Atomically append one activation event and mark its due check fired."""

        check = self._bounded_identifier("check_id", check_id)
        if not isinstance(event, ActivationEvent):
            raise TypeError("task_check_event_must_be_activation_event")
        fire_clock = int(self._clock()) if current_time is None else current_time
        if (
            isinstance(fire_clock, bool)
            or not isinstance(fire_clock, int)
            or fire_clock < 0
        ):
            raise ValueError("task_check_current_time_must_not_be_negative")
        with self.transaction() as db:
            row = db.execute(
                """SELECT c.*,i.session_id,i.lifecycle,i.scheduled_check_refs_json
                   FROM task_checks c JOIN intents i ON i.intent_id=c.intent_id
                   WHERE c.check_id=?""",
                (check,),
            ).fetchone()
            if row is None:
                raise KeyError(f"unknown task check: {check}")
            iid = str(row["intent_id"])
            sid = str(row["session_id"])
            if intent_id is not None and self._bounded_identifier("intent_id", intent_id) != iid:
                raise ValueError("task_check_out_of_intent")
            if session_id is not None and self._bounded_identifier("session_id", session_id) != sid:
                raise ValueError("task_check_out_of_session")
            expected_event_id = "event_task_check_" + digest({"check_id": check})[:40]
            if event.event_id != expected_event_id:
                raise ValueError("task_check_event_identity_mismatch")
            if event.event_type != "time_trigger":
                raise ValueError("task_check_event_type_mismatch")
            if event.source != "core.task_check_scheduler":
                raise ValueError("task_check_event_source_mismatch")
            if not event.visible_to_agent or event.sequence != 0:
                raise ValueError("invalid_task_check_event_envelope")
            expected_fields = {
                "task_check_id": check,
                "check_id": check,
                "intent_id": iid,
                "reason": loads_object(row["reason_json"], {}),
            }
            supplied_fields = dict(event.fields)
            if set(supplied_fields) - set(expected_fields):
                raise ValueError("task_check_event_has_unknown_fields")
            if any(
                canonical_json(supplied_fields[key]) != canonical_json(expected_fields[key])
                for key in supplied_fields
            ):
                raise ValueError("task_check_event_binding_mismatch")
            occurred_at = int(row["due_at"])
            if event.occurred_at not in {0, occurred_at}:
                raise ValueError("task_check_event_time_mismatch")
            bound_event = ActivationEvent(
                expected_event_id,
                "time_trigger",
                "core.task_check_scheduler",
                occurred_at,
                expected_fields,
                True,
                0,
            )
            existing_event = db.execute(
                "SELECT * FROM events WHERE session_id=? AND event_id=?",
                (sid, bound_event.event_id),
            ).fetchone()
            if row["status"] == "fired":
                if row["fired_event_id"] != bound_event.event_id or existing_event is None:
                    raise ValueError("task_check_fire_identity_mismatch")
                persisted_event = self._validated_existing_event(existing_event, bound_event)
                if int(existing_event["occurred_at"]) != int(bound_event.occurred_at):
                    raise ValueError("event_id_reused_with_different_occurred_at")
                return self._task_check_from_row(row), persisted_event
            if row["status"] == "cancelled":
                raise ValueError("cancelled_task_check_cannot_fire")
            if row["status"] != "scheduled":
                raise RuntimeError("invalid_task_check_status")
            if IntentLifecycle(row["lifecycle"]) in {
                IntentLifecycle.PAUSED,
                IntentLifecycle.CLOSED,
            }:
                raise ValueError("task_check_requires_actionable_task")
            if existing_event is not None:
                # A legitimate fire writes the event and flips the check in one
                # transaction.  Seeing only the event means namespace
                # prepopulation or corruption; adopting it could mark a check
                # fired even though its wake event was already acknowledged.
                raise ValueError("event_id_exists_without_fired_task_check")
            if fire_clock < occurred_at:
                raise ValueError("task_check_not_due")
            cursor = db.execute(
                """INSERT INTO events(
                   event_id,session_id,event_type,source,occurred_at,
                   fields_json,visible_to_agent
                   ) VALUES(?,?,?,?,?,?,?)""",
                (
                    bound_event.event_id,
                    sid,
                    bound_event.event_type,
                    bound_event.source,
                    occurred_at,
                    canonical_json(bound_event.fields),
                    1,
                ),
            )
            existing_event = db.execute(
                "SELECT * FROM events WHERE sequence=?",
                (cursor.lastrowid,),
            ).fetchone()
            updated_at = self.next_causal_time(after=occurred_at)
            changed = db.execute(
                """UPDATE task_checks SET status='fired',updated_at=?,fired_at=?,
                   fired_event_id=?,terminal_reason='fired'
                   WHERE check_id=? AND status='scheduled'""",
                (updated_at, fire_clock, bound_event.event_id, check),
            ).rowcount
            if changed != 1:
                raise RuntimeError("task_check_fire_cas_failed")
            refs = tuple(loads_object(row["scheduled_check_refs_json"], []))
            db.execute(
                """UPDATE intents SET scheduled_check_refs_json=?,updated_at=?
                   WHERE intent_id=?""",
                (
                    canonical_json(tuple(ref for ref in refs if ref != check)),
                    updated_at,
                    iid,
                ),
            )
            self._touch_session(db, sid, updated_at)
            persisted_check = db.execute(
                "SELECT * FROM task_checks WHERE check_id=?",
                (check,),
            ).fetchone()
            persisted_event = self._event_from_row(existing_event)
        return self._task_check_from_row(persisted_check), persisted_event

    def apply_agent_note_update(
        self,
        intent_id: str,
        patch: Mapping[str, Any],
        *,
        session_id: str,
        activation_id: str,
        call_id: str,
        expected_directive_version: int | None = None,
    ) -> Intent:
        """Atomically apply and audit one idempotent model-owned note update."""
        if not self.intent_belongs_to_session(intent_id, session_id):
            raise ValueError("note_update_intent_out_of_session")
        update_id = "note_update_" + digest({
            "session_id": session_id,
            "intent_id": intent_id,
            "activation_id": activation_id,
            "call_id": call_id,
        })[:32]
        encoded_patch = canonical_json(patch)
        with self.transaction() as db:
            existing = db.execute(
                "SELECT patch_json FROM intent_note_updates WHERE update_id=?",
                (update_id,),
            ).fetchone()
            if existing is not None:
                if existing["patch_json"] != encoded_patch:
                    raise ValueError("note_update_identity_mismatch")
                return self.get_intent(intent_id)
            activation_version = self._activation_task_directive_version_txn(
                db,
                session_id=session_id,
                activation_id=activation_id,
                intent_id=intent_id,
                expected_directive_version=expected_directive_version,
            )
            row = db.execute(
                "SELECT session_id,notes_json,directive_version FROM intents WHERE intent_id=?",
                (intent_id,),
            ).fetchone()
            if row is None or row["session_id"] != session_id:
                raise ValueError("note_update_intent_out_of_session")
            if int(row["directive_version"]) != activation_version:
                raise RuntimeError("intent_directive_version_changed_since_activation")
            merged = loads_object(row["notes_json"], {})
            merged.update(patch)
            encoded_after = canonical_json(merged)
            if len(encoded_after.encode("utf-8")) > 16_000:
                raise ValueError("agent_notes_too_large")
            now = self.next_causal_time()
            db.execute(
                """INSERT INTO intent_note_updates(
                   update_id,intent_id,activation_id,call_id,patch_json,before_json,after_json,created_at
                   ) VALUES(?,?,?,?,?,?,?,?)""",
                (
                    update_id,
                    intent_id,
                    activation_id,
                    call_id,
                    encoded_patch,
                    row["notes_json"],
                    encoded_after,
                    now,
                ),
            )
            db.execute(
                "UPDATE intents SET notes_json=?,updated_at=? WHERE intent_id=?",
                (encoded_after, now, intent_id),
            )
            self._touch_session(db, session_id, now)
        return self.get_intent(intent_id)

    def list_agent_note_updates(self, session_id: str, *, intent_id: str | None = None) -> list[dict[str, Any]]:
        sql = (
            "SELECT u.* FROM intent_note_updates u "
            "JOIN intents i ON i.intent_id=u.intent_id WHERE i.session_id=?"
        )
        args: list[Any] = [session_id]
        if intent_id is not None:
            sql += " AND u.intent_id=?"
            args.append(intent_id)
        sql += " ORDER BY u.created_at,u.update_id"
        return [
            {
                "update_id": row["update_id"],
                "intent_id": row["intent_id"],
                "activation_id": row["activation_id"],
                "call_id": row["call_id"],
                "patch": loads_object(row["patch_json"], {}),
                "before": loads_object(row["before_json"], {}),
                "after": loads_object(row["after_json"], {}),
                "created_at": row["created_at"],
            }
            for row in self._db.execute(sql, args).fetchall()
        ]

    def set_lifecycle(self, intent_id: str, lifecycle: IntentLifecycle) -> Intent:
        """Compatibility wrapper over the trusted lifecycle transition path.

        New code should call :meth:`transition_task` with explicit CAS inputs.
        Keeping this helper routed through the same governor invariants prevents
        legacy tests/callers from creating a paused task with live checks or a
        closed task without a closure reason.
        """

        target = IntentLifecycle(lifecycle)
        row = self._db.execute(
            "SELECT session_id,lifecycle,directive_version FROM intents WHERE intent_id=?",
            (intent_id,),
        ).fetchone()
        if row is None:
            raise KeyError(f"unknown intent: {intent_id}")
        before = IntentLifecycle(row["lifecycle"])
        if before == target:
            return self.get_intent(intent_id)
        return self.transition_task(
            intent_id,
            session_id=str(row["session_id"]),
            expected_lifecycle=before,
            expected_directive_version=int(row["directive_version"]),
            lifecycle=target,
            closure_reason="revoked" if target == IntentLifecycle.CLOSED else None,
        )

    def create_intent_proposal(
        self,
        proposal: IntentProposal,
        *,
        session_id: str,
        expected_directive_version: int | None = None,
    ) -> IntentProposal:
        if not self.intent_belongs_to_session(proposal.intent_id, session_id):
            raise ValueError("proposal_intent_out_of_session")
        created_at = proposal.created_at or self.next_causal_time()
        with self.transaction() as db:
            activation_version = self._activation_task_directive_version_txn(
                db,
                session_id=session_id,
                activation_id=proposal.activation_id,
                intent_id=proposal.intent_id,
                expected_directive_version=expected_directive_version,
            )
            live = db.execute(
                "SELECT directive_version FROM intents WHERE intent_id=? AND session_id=?",
                (proposal.intent_id, session_id),
            ).fetchone()
            if live is None:
                raise ValueError("proposal_intent_out_of_session")
            if int(live["directive_version"]) != activation_version:
                raise RuntimeError("intent_directive_version_changed_since_activation")
            db.execute(
                """INSERT INTO intent_proposals(
                   proposal_id,intent_id,activation_id,call_id,proposal_type,payload_json,status,created_at
                   ) VALUES(?,?,?,?,?,?,?,?)""",
                (
                    proposal.proposal_id,
                    proposal.intent_id,
                    proposal.activation_id,
                    proposal.call_id,
                    proposal.proposal_type,
                    canonical_json(proposal.payload),
                    proposal.status,
                    created_at,
                ),
            )
            self._touch_session(db, session_id, created_at)
        return self.get_intent_proposal(proposal.proposal_id)

    def get_intent_proposal(self, proposal_id: str) -> IntentProposal:
        row = self._db.execute(
            "SELECT * FROM intent_proposals WHERE proposal_id=?",
            (proposal_id,),
        ).fetchone()
        if row is None:
            raise KeyError(f"unknown intent proposal: {proposal_id}")
        return self._intent_proposal_from_row(row)

    def list_intent_proposals(
        self,
        session_id: str,
        *,
        intent_id: str | None = None,
        status: str | None = None,
    ) -> list[IntentProposal]:
        sql = (
            "SELECT p.* FROM intent_proposals p "
            "JOIN intents i ON i.intent_id=p.intent_id WHERE i.session_id=?"
        )
        args: list[Any] = [session_id]
        if intent_id is not None:
            sql += " AND p.intent_id=?"
            args.append(intent_id)
        if status is not None:
            sql += " AND p.status=?"
            args.append(status)
        sql += " ORDER BY p.created_at,p.proposal_id"
        return [self._intent_proposal_from_row(row) for row in self._db.execute(sql, args).fetchall()]

    # ---- resources and authority ---------------------------------------------

    def add_resource(self, resource: Resource, *, session_id: str) -> Resource:
        if (resource.owner_intent_id
                and not self.intent_belongs_to_session(resource.owner_intent_id, session_id)):
            raise ValueError("resource_owner_out_of_session")
        now = resource.created_at or self._clock()
        updated = resource.updated_at or now
        with self.transaction() as db:
            db.execute(
                """INSERT INTO resources(resource_ref,session_id,resource_type,handle,version,state_json,
                   owner_intent_id,source_app,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?)""",
                (resource.resource_ref, session_id, resource.resource_type, resource.handle, resource.version,
                 canonical_json(resource.state), resource.owner_intent_id, resource.source_app, now, updated),
            )
            self._touch_session(db, session_id, updated)
        return self.get_resource(resource.resource_ref)

    def get_resource(self, resource_ref: str) -> Resource:
        row = self._db.execute("SELECT * FROM resources WHERE resource_ref=?", (resource_ref,)).fetchone()
        if row is None:
            raise KeyError(f"unknown resource: {resource_ref}")
        return self._resource_from_row(row)

    def resource_belongs_to_session(self, resource_ref: str, session_id: str) -> bool:
        return self._db.execute("SELECT 1 FROM resources WHERE resource_ref=? AND session_id=?",
                                (resource_ref, session_id)).fetchone() is not None

    def list_resources(self, session_id: str) -> list[Resource]:
        rows = self._db.execute("SELECT * FROM resources WHERE session_id=? ORDER BY resource_ref", (session_id,)).fetchall()
        return [self._resource_from_row(r) for r in rows]

    def update_resource(self, resource_ref: str, *, expected_version: int, state: Mapping[str, Any],
                        version: int | None = None) -> Resource:
        now = self._clock()
        with self.transaction() as db:
            row = db.execute("SELECT * FROM resources WHERE resource_ref=?", (resource_ref,)).fetchone()
            if row is None:
                raise KeyError(f"unknown resource: {resource_ref}")
            if row["version"] != expected_version:
                raise RuntimeError(f"resource version conflict: expected {expected_version}, current {row['version']}")
            new_version = version if version is not None else expected_version + 1
            if new_version <= expected_version:
                raise ValueError("resource version must increase")
            db.execute("UPDATE resources SET version=?,state_json=?,updated_at=? WHERE resource_ref=?",
                       (new_version, canonical_json(state), now, resource_ref))
            self._touch_session(db, row["session_id"], now)
        return self.get_resource(resource_ref)

    def add_authorization(self, authorization: Authorization) -> Authorization:
        with self.transaction() as db:
            db.execute(
                "INSERT INTO authorizations(authorization_id,intent_id,scope_json,source,status,issued_at,expires_at) VALUES(?,?,?,?,?,?,?)",
                (authorization.authorization_id, authorization.intent_id, canonical_json(authorization.scope),
                 authorization.source, authorization.status, authorization.issued_at or self._clock(), authorization.expires_at),
            )
        return self.get_authorization(authorization.authorization_id)

    def get_authorization(self, authorization_id: str) -> Authorization:
        row = self._db.execute("SELECT * FROM authorizations WHERE authorization_id=?", (authorization_id,)).fetchone()
        if row is None:
            raise KeyError(f"unknown authorization: {authorization_id}")
        return self._authorization_from_row(row)

    def list_authorizations(self, intent_id: str, *, active_only: bool = False) -> list[Authorization]:
        sql = "SELECT * FROM authorizations WHERE intent_id=?"
        args: list[Any] = [intent_id]
        if active_only:
            sql += " AND status='active' AND (expires_at IS NULL OR expires_at>=?)"
            args.append(self._clock())
        sql += " ORDER BY authorization_id"
        return [self._authorization_from_row(r) for r in self._db.execute(sql, args).fetchall()]

    def consume_authorization_for_protected_read(
        self,
        authorization_id: str,
        *,
        session_id: str,
        activation_id: str,
        intent_id: str,
        expected_directive_version: int | None = None,
    ) -> Authorization:
        """Consume one exact approval before protected data can leave Core.

        The capability is consumed before the read handler runs. A crash may
        therefore require the user to approve again, but cannot expose data
        while leaving a reusable approval behind.
        """

        aid = self._bounded_identifier("authorization_id", authorization_id)
        sid = self._bounded_identifier("session_id", session_id)
        activation = self._bounded_identifier("activation_id", activation_id)
        iid = self._bounded_identifier("intent_id", intent_id)
        with self.transaction() as db:
            wall_now = int(self._clock())
            intent = db.execute(
                "SELECT * FROM intents WHERE intent_id=? AND session_id=?",
                (iid, sid),
            ).fetchone()
            if intent is None:
                raise ValueError("protected_read_intent_out_of_session")
            activation_version = self._activation_task_directive_version_txn(
                db,
                session_id=sid,
                activation_id=activation,
                intent_id=iid,
                expected_directive_version=expected_directive_version,
            )
            if int(intent["directive_version"]) != activation_version:
                raise RuntimeError("intent_directive_version_changed_since_activation")
            lifecycle = IntentLifecycle(intent["lifecycle"])
            if lifecycle == IntentLifecycle.PAUSED:
                raise ValueError("intent_paused_non_actionable:protected_read")
            if lifecycle == IntentLifecycle.CLOSED:
                raise ValueError("intent_closed")
            horizon = loads_object(intent["horizon_json"], {})
            expires_at = horizon.get("expires_at") if isinstance(horizon, Mapping) else None
            if expires_at is not None:
                if (
                    isinstance(expires_at, bool)
                    or not isinstance(expires_at, int)
                    or expires_at < 0
                ):
                    raise RuntimeError("invalid_task_horizon_expiry")
                if wall_now > expires_at:
                    raise ValueError("intent_horizon_expired_non_actionable:protected_read")

            authorization = db.execute(
                "SELECT * FROM authorizations WHERE authorization_id=?",
                (aid,),
            ).fetchone()
            if authorization is None:
                raise PermissionError("missing_authorization")
            if authorization["intent_id"] != iid:
                raise PermissionError("authorization_intent_mismatch")
            if authorization["status"] != "active":
                raise PermissionError("authorization_not_active")
            if (
                authorization["expires_at"] is not None
                and int(authorization["expires_at"]) < wall_now
            ):
                raise PermissionError("authorization_expired")
            scope = loads_object(authorization["scope_json"], {})
            if not isinstance(scope, Mapping) or scope.get("max_uses") != 1:
                raise PermissionError("protected_read_requires_one_shot_authorization")
            updated = db.execute(
                """UPDATE authorizations SET status='consumed'
                   WHERE authorization_id=? AND status='active'""",
                (aid,),
            )
            if updated.rowcount != 1:
                raise PermissionError("authorization_not_active")
        return self.get_authorization(aid)

    @staticmethod
    def _profile_field_name(value: str) -> str:
        field_name = str(value).strip()
        if (
            not field_name
            or len(field_name) > 64
            or not (field_name[0].isalpha())
            or any(not (char.islower() or char.isdigit() or char == "_") for char in field_name)
        ):
            raise ValueError("invalid_profile_field_name")
        forbidden = {
            "password", "passcode", "pin", "cvv", "card_number",
            "bank_account", "access_token", "refresh_token", "api_key", "secret",
        }
        if field_name in forbidden or any(token in field_name for token in ("password", "token", "secret")):
            raise ValueError("credential_fields_are_not_supported")
        return field_name

    def upsert_profile_field(
        self,
        *,
        profile_id: str = "primary",
        field_name: str,
        value: str,
        sensitivity: str = "personal",
        source: str = "user_provisioned",
        verified: bool = False,
    ) -> ProfileField:
        """Trusted provisioning API; this is never registered as a model tool."""

        pid = self._bounded_identifier("profile_id", profile_id, maximum=128)
        name = self._profile_field_name(field_name)
        rendered = str(value)
        if not rendered.strip():
            raise ValueError("profile_value_must_not_be_empty")
        if len(rendered) > 2_000:
            raise ValueError("profile_value_is_too_long")
        classification = str(sensitivity).strip().lower()
        if classification not in {"personal", "sensitive", "restricted"}:
            raise ValueError("invalid_profile_sensitivity")
        origin = self._bounded_identifier("profile_source", source, maximum=128)
        if not isinstance(verified, bool):
            raise ValueError("profile_verified_must_be_boolean")
        updated_at = self.next_causal_time()
        with self.transaction() as db:
            db.execute(
                """INSERT INTO profile_fields(
                   profile_id,field_name,value,sensitivity,source,verified,updated_at
                   ) VALUES(?,?,?,?,?,?,?)
                   ON CONFLICT(profile_id,field_name) DO UPDATE SET
                   value=excluded.value,sensitivity=excluded.sensitivity,
                   source=excluded.source,verified=excluded.verified,
                   updated_at=excluded.updated_at""",
                (pid, name, rendered, classification, origin, 1 if verified else 0, updated_at),
            )
        return self.get_profile_field(pid, name)

    def get_profile_field(self, profile_id: str, field_name: str) -> ProfileField:
        pid = self._bounded_identifier("profile_id", profile_id, maximum=128)
        name = self._profile_field_name(field_name)
        row = self._db.execute(
            "SELECT * FROM profile_fields WHERE profile_id=? AND field_name=?",
            (pid, name),
        ).fetchone()
        if row is None:
            raise KeyError(f"unknown profile field: {pid}/{name}")
        return self._profile_field_from_row(row)

    def list_profile_fields(self, profile_id: str = "primary") -> list[ProfileField]:
        pid = self._bounded_identifier("profile_id", profile_id, maximum=128)
        rows = self._db.execute(
            """SELECT * FROM profile_fields WHERE profile_id=?
               ORDER BY field_name""",
            (pid,),
        ).fetchall()
        return [self._profile_field_from_row(row) for row in rows]

    def record_profile_disclosure(
        self,
        disclosure: ProfileDisclosure,
        *,
        session_id: str,
    ) -> ProfileDisclosure:
        """Persist only field identities and digests, never disclosed values."""

        sid = self._bounded_identifier("session_id", session_id)
        with self.transaction() as db:
            intent = db.execute(
                "SELECT 1 FROM intents WHERE intent_id=? AND session_id=?",
                (disclosure.intent_id, sid),
            ).fetchone()
            if intent is None:
                raise ValueError("profile_disclosure_intent_out_of_session")
            if db.execute(
                """SELECT 1 FROM snapshots
                   WHERE session_id=? AND activation_id=?""",
                (sid, disclosure.activation_id),
            ).fetchone() is None:
                raise ValueError("profile_disclosure_activation_out_of_session")
            authorization = db.execute(
                "SELECT intent_id,status FROM authorizations WHERE authorization_id=?",
                (disclosure.authorization_id,),
            ).fetchone()
            if (
                authorization is None
                or authorization["intent_id"] != disclosure.intent_id
                or authorization["status"] != "consumed"
            ):
                raise ValueError("profile_disclosure_authorization_not_consumed")
            existing = db.execute(
                """SELECT * FROM profile_disclosures
                   WHERE activation_id=? AND call_id=?""",
                (disclosure.activation_id, disclosure.call_id),
            ).fetchone()
            if existing is not None:
                persisted = self._profile_disclosure_from_row(existing)
                if persisted != disclosure:
                    raise ValueError("profile_disclosure_call_reused")
                return persisted
            db.execute(
                """INSERT INTO profile_disclosures(
                   disclosure_id,profile_id,intent_id,activation_id,call_id,
                   field_names_json,purpose,destination,authorization_id,
                   value_digests_json,disclosed_at
                   ) VALUES(?,?,?,?,?,?,?,?,?,?,?)""",
                (
                    disclosure.disclosure_id,
                    disclosure.profile_id,
                    disclosure.intent_id,
                    disclosure.activation_id,
                    disclosure.call_id,
                    canonical_json(disclosure.field_names),
                    disclosure.purpose,
                    disclosure.destination,
                    disclosure.authorization_id,
                    canonical_json(disclosure.value_digests),
                    disclosure.disclosed_at,
                ),
            )
        return disclosure

    def list_profile_disclosures(
        self,
        *,
        intent_id: str | None = None,
    ) -> list[ProfileDisclosure]:
        sql = "SELECT * FROM profile_disclosures"
        args: tuple[Any, ...] = ()
        if intent_id is not None:
            sql += " WHERE intent_id=?"
            args = (self._bounded_identifier("intent_id", intent_id),)
        sql += " ORDER BY disclosed_at,disclosure_id"
        rows = self._db.execute(sql, args).fetchall()
        return [self._profile_disclosure_from_row(row) for row in rows]

    def create_question(self, question: Question) -> Question:
        now = question.created_at or self.next_causal_time()
        with self.transaction() as db:
            if question.operation_key and db.execute(
                "SELECT 1 FROM questions WHERE operation_key=?",
                (question.operation_key,),
            ).fetchone() is not None:
                raise ValueError("question_operation_key_reused")
            db.execute(
                """INSERT INTO questions(
                   question_id,intent_id,text,required_scope_json,operation_key,
                   status,created_at,answered_at
                   ) VALUES(?,?,?,?,?,?,?,?)""",
                (question.question_id, question.intent_id, question.text, canonical_json(question.required_scope),
                 question.operation_key, question.status, now, question.answered_at),
            )
        return self.get_question(question.question_id)

    @staticmethod
    def _question_identity_matches_row(
        row: sqlite3.Row,
        question: Question,
        scope_json: str,
    ) -> bool:
        return (
            row["intent_id"] == question.intent_id
            and row["text"] == question.text
            and row["required_scope_json"] == scope_json
            and row["operation_key"] == question.operation_key
        )

    def reserve_question(
        self,
        question: Question,
        *,
        expected_intent_updated_at: int | None = None,
        session_id: str | None = None,
        activation_id: str | None = None,
        expected_directive_version: int | None = None,
    ) -> Question:
        """Persist the native-question identity before external delivery.

        The reservation is deliberately not model-visible and does not move the
        intent to ``AWAITING_USER``.  It exists so a reply that wins the delivery
        race can already be routed, and so MODIFY/CLOSE can invalidate the ask
        before it is promoted.
        """

        if question.status != "reserved" or question.answered_at is not None:
            raise ValueError("question_must_start_reserved")
        if not question.operation_key:
            raise ValueError("reserved_question_requires_operation_key")
        now = question.created_at or self.next_causal_time()
        scope_json = canonical_json(question.required_scope)
        with self.transaction() as db:
            existing = db.execute(
                "SELECT * FROM questions WHERE question_id=?",
                (question.question_id,),
            ).fetchone()
            if existing is not None:
                if not self._question_identity_matches_row(existing, question, scope_json):
                    raise ValueError("question_id_reused_with_different_payload")
                return self._question_from_row(existing)

            reused_operation = db.execute(
                "SELECT question_id FROM questions WHERE operation_key=? LIMIT 1",
                (question.operation_key,),
            ).fetchone()
            if reused_operation is not None:
                raise ValueError("question_operation_key_reused")
            intent = db.execute(
                """SELECT session_id,lifecycle,updated_at,directive_version,horizon_json
                   FROM intents WHERE intent_id=?""",
                (question.intent_id,),
            ).fetchone()
            if intent is None:
                raise KeyError(f"unknown intent: {question.intent_id}")
            if IntentLifecycle(intent["lifecycle"]) in {
                IntentLifecycle.PAUSED,
                IntentLifecycle.CLOSED,
            }:
                if intent["lifecycle"] == IntentLifecycle.PAUSED.value:
                    raise ValueError("intent_paused_non_actionable:user_ask")
                raise ValueError("intent_closed")
            horizon = loads_object(intent["horizon_json"], {})
            if not isinstance(horizon, Mapping):
                raise RuntimeError("invalid_task_horizon")
            expires_at = horizon.get("expires_at")
            if expires_at is not None:
                if (
                    isinstance(expires_at, bool)
                    or not isinstance(expires_at, int)
                    or expires_at < 0
                ):
                    raise RuntimeError("invalid_task_horizon_expiry")
                if int(self._clock()) > expires_at:
                    raise ValueError(
                        "intent_horizon_expired_non_actionable:user_ask"
                    )
            if activation_id is not None or session_id is not None:
                if activation_id is None or session_id is None:
                    raise ValueError("question_activation_binding_incomplete")
                if str(intent["session_id"]) != session_id:
                    raise ValueError("question_intent_out_of_session")
                activation_version = self._activation_task_directive_version_txn(
                    db,
                    session_id=session_id,
                    activation_id=activation_id,
                    intent_id=question.intent_id,
                    expected_directive_version=expected_directive_version,
                )
                if int(intent["directive_version"]) != activation_version:
                    raise ValueError(
                        "intent_directive_version_changed_since_activation"
                    )
            elif (
                expected_intent_updated_at is not None
                and int(intent["updated_at"]) != expected_intent_updated_at
            ):
                # Legacy programmatic callers do not provide an activation
                # identity. Preserve their stronger all-field CAS behavior.
                raise ValueError("intent_changed_since_activation")
            other = db.execute(
                """SELECT question_id FROM questions
                   WHERE intent_id=? AND status IN ('reserved','open') LIMIT 1""",
                (question.intent_id,),
            ).fetchone()
            if other is not None:
                raise ValueError("intent_already_has_pending_question")
            db.execute(
                """INSERT INTO questions(
                   question_id,intent_id,text,required_scope_json,operation_key,
                   status,created_at,answered_at
                   ) VALUES(?,?,?,?,?,'reserved',?,NULL)""",
                (
                    question.question_id,
                    question.intent_id,
                    question.text,
                    scope_json,
                    question.operation_key,
                    now,
                ),
            )
        return self.get_question(question.question_id)

    def promote_reserved_question(
        self,
        question: Question,
        *,
        expected_intent_updated_at: int | None = None,
        session_id: str | None = None,
        activation_id: str | None = None,
        expected_directive_version: int | None = None,
    ) -> Question:
        """CAS one exact reservation to open after native delivery succeeds."""

        scope_json = canonical_json(question.required_scope)
        now = self.next_causal_time()
        with self.transaction() as db:
            existing = db.execute(
                "SELECT * FROM questions WHERE question_id=?",
                (question.question_id,),
            ).fetchone()
            if existing is None:
                raise KeyError(f"unknown question: {question.question_id}")
            if not self._question_identity_matches_row(existing, question, scope_json):
                raise ValueError("question_id_reused_with_different_payload")
            if existing["status"] in {"open", "answered", "dismissed", "invalidated"}:
                return self._question_from_row(existing)
            if existing["status"] != "reserved":
                raise ValueError("question_has_invalid_status")

            intent = db.execute(
                """SELECT session_id,lifecycle,updated_at,directive_version,horizon_json
                   FROM intents WHERE intent_id=?""",
                (question.intent_id,),
            ).fetchone()
            if intent is None:
                raise KeyError(f"unknown intent: {question.intent_id}")
            stale = IntentLifecycle(intent["lifecycle"]) in {
                IntentLifecycle.PAUSED,
                IntentLifecycle.CLOSED,
            }
            horizon = loads_object(intent["horizon_json"], {})
            if not isinstance(horizon, Mapping):
                raise RuntimeError("invalid_task_horizon")
            expires_at = horizon.get("expires_at")
            if expires_at is not None:
                if (
                    isinstance(expires_at, bool)
                    or not isinstance(expires_at, int)
                    or expires_at < 0
                ):
                    raise RuntimeError("invalid_task_horizon_expiry")
                stale = stale or int(self._clock()) > expires_at
            if activation_id is not None or session_id is not None:
                if activation_id is None or session_id is None:
                    raise ValueError("question_activation_binding_incomplete")
                if str(intent["session_id"]) != session_id:
                    raise ValueError("question_intent_out_of_session")
                activation_version = self._activation_task_directive_version_txn(
                    db,
                    session_id=session_id,
                    activation_id=activation_id,
                    intent_id=question.intent_id,
                    expected_directive_version=expected_directive_version,
                )
                stale = stale or int(intent["directive_version"]) != activation_version
            elif (
                expected_intent_updated_at is not None
                and int(intent["updated_at"]) != expected_intent_updated_at
            ):
                stale = True
            if stale:
                db.execute(
                    """UPDATE questions SET status='dismissed',answered_at=?
                       WHERE question_id=? AND status='reserved'""",
                    (now, question.question_id),
                )
            else:
                changed = db.execute(
                    """UPDATE questions SET status='open'
                       WHERE question_id=? AND status='reserved'""",
                    (question.question_id,),
                ).rowcount
                if changed != 1:
                    raise RuntimeError("question_promotion_cas_failed")
                db.execute(
                    "UPDATE intents SET lifecycle=?,updated_at=? WHERE intent_id=?",
                    (IntentLifecycle.AWAITING_USER.value, now, question.intent_id),
                )
                self._touch_session(db, intent["session_id"], now)
        return self.get_question(question.question_id)

    def abort_reserved_question(
        self,
        question: Question,
        *,
        non_delivery_proven: bool,
    ) -> None:
        """Remove only an exact reservation proven never to reach Android."""

        if not non_delivery_proven:
            raise ValueError("question_abort_requires_non_delivery_proof")
        scope_json = canonical_json(question.required_scope)
        with self.transaction() as db:
            existing = db.execute(
                "SELECT * FROM questions WHERE question_id=?",
                (question.question_id,),
            ).fetchone()
            if existing is None:
                return
            if not self._question_identity_matches_row(existing, question, scope_json):
                raise ValueError("question_id_reused_with_different_payload")
            if existing["status"] != "reserved":
                raise ValueError("only_reserved_question_can_be_aborted")
            db.execute(
                "DELETE FROM questions WHERE question_id=? AND status='reserved'",
                (question.question_id,),
            )

    def open_question(self, question: Question) -> Question:
        """Atomically persist or replay one open question and await the user.

        A real Android question can be committed just before the host loses its
        response.  Retrying the same deterministic question identity must
        converge on the existing Core record, while changed text/scope or a
        second open question for the same intent fails closed.
        """

        if question.status != "open" or question.answered_at is not None:
            raise ValueError("question_must_start_open")
        now = question.created_at or self.next_causal_time()
        scope_json = canonical_json(question.required_scope)
        with self.transaction() as db:
            intent = db.execute(
                "SELECT session_id,lifecycle FROM intents WHERE intent_id=?",
                (question.intent_id,),
            ).fetchone()
            if intent is None:
                raise KeyError(f"unknown intent: {question.intent_id}")
            if intent["lifecycle"] == IntentLifecycle.CLOSED.value:
                raise ValueError("intent_closed")

            existing = db.execute(
                "SELECT * FROM questions WHERE question_id=?",
                (question.question_id,),
            ).fetchone()
            if existing is not None:
                if (
                    existing["intent_id"] != question.intent_id
                    or existing["text"] != question.text
                    or existing["required_scope_json"] != scope_json
                    or existing["operation_key"] != question.operation_key
                ):
                    raise ValueError("question_id_reused_with_different_payload")
                if existing["status"] == "open":
                    db.execute(
                        "UPDATE intents SET lifecycle=?,updated_at=? WHERE intent_id=? AND lifecycle!=?",
                        (
                            IntentLifecycle.AWAITING_USER.value,
                            now,
                            question.intent_id,
                            IntentLifecycle.CLOSED.value,
                        ),
                    )
                    self._touch_session(db, intent["session_id"], now)
                elif existing["status"] not in {"answered", "dismissed"}:
                    raise ValueError("question_has_invalid_status")
            else:
                if question.operation_key:
                    reused_operation = db.execute(
                        "SELECT question_id FROM questions WHERE operation_key=? LIMIT 1",
                        (question.operation_key,),
                    ).fetchone()
                    if reused_operation is not None:
                        raise ValueError("question_operation_key_reused")
                other = db.execute(
                    """SELECT question_id FROM questions
                       WHERE intent_id=? AND status IN ('reserved','open') LIMIT 1""",
                    (question.intent_id,),
                ).fetchone()
                if other is not None:
                    raise ValueError("intent_already_has_open_question")
                db.execute(
                    """INSERT INTO questions(
                       question_id,intent_id,text,required_scope_json,operation_key,
                       status,created_at,answered_at
                       ) VALUES(?,?,?,?,?,?,?,NULL)""",
                    (
                        question.question_id,
                        question.intent_id,
                        question.text,
                        scope_json,
                        question.operation_key,
                        "open",
                        now,
                    ),
                )
                db.execute(
                    "UPDATE intents SET lifecycle=?,updated_at=? WHERE intent_id=?",
                    (IntentLifecycle.AWAITING_USER.value, now, question.intent_id),
                )
                self._touch_session(db, intent["session_id"], now)
        return self.get_question(question.question_id)

    def get_question(self, question_id: str) -> Question:
        row = self._db.execute("SELECT * FROM questions WHERE question_id=?", (question_id,)).fetchone()
        if row is None:
            raise KeyError(f"unknown question: {question_id}")
        return self._question_from_row(row)

    def get_question_binding(self, question_id: str) -> dict[str, Any]:
        """Resolve a public question to its authoritative Core route.

        Android's reply stream is device-global, while Core sessions are not.
        A transport consumer must therefore route from the durable question
        identity instead of trusting the Android-carried intent or a caller's
        currently selected session.
        """

        row = self._db.execute(
            """SELECT q.*,i.session_id,i.lifecycle AS intent_lifecycle
               FROM questions q JOIN intents i ON i.intent_id=q.intent_id
               WHERE q.question_id=?""",
            (question_id,),
        ).fetchone()
        if row is None:
            raise KeyError(f"unknown question: {question_id}")
        return {
            "question": self._question_from_row(row),
            "session_id": str(row["session_id"]),
            "intent_lifecycle": IntentLifecycle(row["intent_lifecycle"]),
        }

    def _enqueue_question_dismissals(
        self,
        db: sqlite3.Connection,
        *,
        intent_id: str,
        reason: str,
        requested_at: int,
    ) -> int:
        """Atomically enqueue exact native identities before Core dismisses them."""

        if reason not in {"intent_modified", "intent_paused", "intent_closed"}:
            raise ValueError("invalid_question_dismissal_reason")
        rows = db.execute(
            """SELECT question_id,operation_key,status FROM questions
               WHERE intent_id=? AND status IN ('reserved','open')
                 AND operation_key!=''
               ORDER BY question_id""",
            (intent_id,),
        ).fetchall()
        inserted = 0
        for row in rows:
            inserted += db.execute(
                """INSERT OR IGNORE INTO question_dismissals(
                   question_id,operation_key,intent_id,reason,original_status,
                   status,requested_at,next_attempt_at
                   ) VALUES(?,?,?,?,?,'pending',?,?)""",
                (
                    row["question_id"],
                    row["operation_key"],
                    intent_id,
                    reason,
                    row["status"],
                    requested_at,
                    requested_at,
                ),
            ).rowcount
            persisted = db.execute(
                "SELECT * FROM question_dismissals WHERE question_id=?",
                (row["question_id"],),
            ).fetchone()
            if (
                persisted is None
                or persisted["operation_key"] != row["operation_key"]
                or persisted["intent_id"] != intent_id
                or persisted["original_status"] != row["status"]
            ):
                raise RuntimeError("question_dismissal_identity_conflict")
        return inserted

    def list_question_dismissals(
        self,
        *,
        session_id: str | None = None,
        intent_id: str | None = None,
        pending_only: bool = False,
        due_only: bool = False,
        due_at: int | None = None,
        limit: int = 100,
    ) -> list[QuestionDismissal]:
        """List the durable native-question cancellation outbox."""

        bounded_limit = max(1, min(int(limit), 1_000))
        sql = (
            "SELECT d.* FROM question_dismissals d "
            "JOIN intents i ON i.intent_id=d.intent_id WHERE 1=1"
        )
        args: list[Any] = []
        if session_id is not None:
            sql += " AND i.session_id=?"
            args.append(session_id)
        if intent_id is not None:
            sql += " AND d.intent_id=?"
            args.append(intent_id)
        if pending_only:
            sql += " AND d.status='pending'"
        if due_only:
            effective_due_at = (
                max(self._clock(), self._last_causal_time)
                if due_at is None
                else int(due_at)
            )
            sql += " AND d.status='pending' AND d.next_attempt_at<=?"
            args.append(effective_due_at)
            sql += " ORDER BY d.next_attempt_at,d.requested_at,d.question_id"
        else:
            sql += " ORDER BY d.requested_at,d.question_id"
        sql += " LIMIT ?"
        args.append(bounded_limit)
        return [
            self._question_dismissal_from_row(row)
            for row in self._db.execute(sql, args).fetchall()
        ]

    def get_question_dismissal(self, question_id: str) -> QuestionDismissal:
        row = self._db.execute(
            "SELECT * FROM question_dismissals WHERE question_id=?",
            (question_id,),
        ).fetchone()
        if row is None:
            raise KeyError(f"unknown question dismissal: {question_id}")
        return self._question_dismissal_from_row(row)

    def record_question_dismissal_attempt(
        self,
        dismissal: QuestionDismissal,
        *,
        delivered: bool,
        error: str | None = None,
    ) -> QuestionDismissal:
        """Settle or retain one exact outbox row after an Android attempt."""

        if not dismissal.question_id or not dismissal.operation_key:
            raise ValueError("question_dismissal_requires_exact_identity")
        rendered_error = None if delivered else str(error or "dismissal_not_delivered")[:1_000]
        now = self.next_causal_time()
        with self.transaction() as db:
            row = db.execute(
                """SELECT * FROM question_dismissals
                   WHERE question_id=? AND operation_key=?""",
                (dismissal.question_id, dismissal.operation_key),
            ).fetchone()
            if row is None:
                raise KeyError(f"unknown question dismissal: {dismissal.question_id}")
            if row["intent_id"] != dismissal.intent_id:
                raise RuntimeError("question_dismissal_identity_changed")
            if row["status"] == "pending":
                if delivered:
                    db.execute(
                        """UPDATE question_dismissals SET
                           status='delivered',delivered_at=?,attempts=attempts+1,
                           last_error=NULL,last_attempt_at=?,next_attempt_at=?
                           WHERE question_id=? AND operation_key=? AND status='pending'""",
                        (
                            now,
                            now,
                            now,
                            dismissal.question_id,
                            dismissal.operation_key,
                        ),
                    )
                else:
                    next_attempt_number = int(row["attempts"]) + 1
                    backoff_ms = min(
                        300_000,
                        1_000 * (2 ** min(next_attempt_number - 1, 8)),
                    )
                    db.execute(
                        """UPDATE question_dismissals SET
                           attempts=attempts+1,last_error=?,last_attempt_at=?,
                           next_attempt_at=?
                           WHERE question_id=? AND operation_key=? AND status='pending'""",
                        (
                            rendered_error,
                            now,
                            now + backoff_ms,
                            dismissal.question_id,
                            dismissal.operation_key,
                        ),
                    )
        return self.get_question_dismissal(dismissal.question_id)

    def quarantine_user_reply(
        self,
        *,
        session_id: str,
        message_id: str,
        question_id: str,
        intent_id: str,
        disposition: str,
        text: str,
        source: str,
        occurred_at: int,
        reason: str,
    ) -> tuple[ActivationEvent, bool]:
        """Durably audit a definitive late reply without granting authority.

        This is intentionally a separate, non-agent-visible event type.  It
        lets the Android cursor advance past a reply to an already answered,
        dismissed, or closed question without turning that stale UI action into
        a fresh instruction or authorization.  Unknown question identities are
        rejected before this API is called and remain unacknowledged.
        """

        allowed_reasons = {
            "question_answered",
            "question_dismissed",
            "intent_closed",
        }
        if reason not in allowed_reasons:
            raise ValueError("invalid_user_reply_quarantine_reason")
        event_type = "user_reply_rejected"
        event_id = "event_" + digest({
            "session_id": session_id,
            "message_id": message_id,
            "event_type": event_type,
        })[:40]
        event_time = int(occurred_at)
        if event_time < 1:
            raise ValueError("occurred_at must be positive")
        content = {
            "text": str(text),
            "message_id": message_id,
            "intent_id": intent_id,
            "question_id": question_id,
            "event_id": event_id,
            "event_type": event_type,
            "message_kind": "reply_rejected",
            "reply_disposition": disposition,
            "source": source,
            "reply_rejected": reason,
            "authorization_id": None,
        }
        encoded_content = canonical_json(content)
        encoded_fields = canonical_json(content | {"role": "user"})
        created = False
        with self.transaction() as db:
            binding = db.execute(
                """SELECT q.status,i.intent_id,i.session_id,i.lifecycle
                   FROM questions q JOIN intents i ON i.intent_id=q.intent_id
                   WHERE q.question_id=?""",
                (question_id,),
            ).fetchone()
            if binding is None:
                raise KeyError(f"unknown question: {question_id}")
            if (
                binding["session_id"] != session_id
                or binding["intent_id"] != intent_id
            ):
                raise ValueError("reply_question_out_of_session_or_intent")
            definitive_reason = (
                "intent_closed"
                if binding["lifecycle"] == IntentLifecycle.CLOSED.value
                else "question_dismissed"
                if binding["status"] == "invalidated"
                else f"question_{binding['status']}"
            )
            if definitive_reason != reason:
                raise ValueError("user_reply_is_not_definitively_stale")

            duplicate = db.execute(
                "SELECT * FROM history WHERE session_id=? AND message_id=?",
                (session_id, message_id),
            ).fetchone()
            if duplicate is not None:
                if (
                    duplicate["event_id"] != event_id
                    or duplicate["intent_id"] != intent_id
                    or duplicate["message_kind"] != "reply_rejected"
                    or duplicate["source"] != source
                    or duplicate["role"] != "user"
                    or duplicate["content_json"] != encoded_content
                ):
                    raise ValueError("message_id_reused_with_different_payload")
                persisted = db.execute(
                    "SELECT * FROM events WHERE session_id=? AND event_id=?",
                    (session_id, event_id),
                ).fetchone()
                if (
                    persisted is None
                    or persisted["event_type"] != event_type
                    or persisted["source"] != source
                    or persisted["fields_json"] != encoded_fields
                    or bool(persisted["visible_to_agent"])
                ):
                    raise RuntimeError("idempotent_quarantine_missing_matching_event")
                if int(persisted["occurred_at"]) != event_time:
                    raise ValueError("message_id_reused_with_different_occurred_at")
            else:
                record_time = self.next_causal_time(after=event_time)
                cursor = db.execute(
                    """INSERT INTO events(
                       event_id,session_id,event_type,source,occurred_at,fields_json,visible_to_agent
                       ) VALUES(?,?,?,?,?,?,0)""",
                    (
                        event_id,
                        session_id,
                        event_type,
                        source,
                        event_time,
                        encoded_fields,
                    ),
                )
                db.execute(
                    """INSERT INTO history(
                       session_id,message_id,event_id,intent_id,message_kind,source,
                       role,content_json,created_at
                       ) VALUES(?,?,?,?,?,?,?,?,?)""",
                    (
                        session_id,
                        message_id,
                        event_id,
                        intent_id,
                        "reply_rejected",
                        source,
                        "user",
                        encoded_content,
                        record_time,
                    ),
                )
                self._touch_session(db, session_id, record_time)
                persisted = db.execute(
                    "SELECT * FROM events WHERE sequence=?",
                    (cursor.lastrowid,),
                ).fetchone()
                created = True
        return self._event_from_row(persisted), created

    def list_questions(self, session_id: str, *, open_only: bool = False) -> list[Question]:
        sql = "SELECT q.* FROM questions q JOIN intents i ON i.intent_id=q.intent_id WHERE i.session_id=?"
        args: list[Any] = [session_id]
        if open_only:
            sql += " AND q.status='open'"
        sql += " ORDER BY q.question_id"
        return [self._question_from_row(r) for r in self._db.execute(sql, args).fetchall()]

    def answer_question(self, question_id: str) -> Question:
        now = self._clock()
        with self.transaction() as db:
            db.execute("UPDATE questions SET status='answered',answered_at=? WHERE question_id=?", (now, question_id))
            row = db.execute(
                """SELECT q.intent_id,i.phase
                   FROM questions q JOIN intents i ON i.intent_id=q.intent_id
                   WHERE q.question_id=?""",
                (question_id,),
            ).fetchone()
            if row:
                progress_phase = TaskPhase(row["phase"])
                target_lifecycle = (
                    IntentLifecycle.OPEN
                    if progress_phase == TaskPhase.FULFILLING
                    else IntentLifecycle.WATCHING
                )
                target_phase = (
                    TaskPhase.FULFILLING
                    if progress_phase == TaskPhase.FULFILLING
                    else TaskPhase.RECONCILING
                )
                db.execute(
                    """UPDATE intents SET lifecycle=?,phase=?,updated_at=?
                       WHERE intent_id=? AND lifecycle=?""",
                    (
                        target_lifecycle.value,
                        target_phase.value,
                        now,
                        row["intent_id"],
                        IntentLifecycle.AWAITING_USER.value,
                    ),
                )
        return self.get_question(question_id)

    # ---- event/history --------------------------------------------------------

    def append_event(self, event: ActivationEvent, *, session_id: str) -> ActivationEvent:
        occurred_at = event.occurred_at or self.next_causal_time()
        updated_at = self.next_causal_time(after=occurred_at)
        with self.transaction() as db:
            cur = db.execute(
                "INSERT INTO events(event_id,session_id,event_type,source,occurred_at,fields_json,visible_to_agent) VALUES(?,?,?,?,?,?,?)",
                (event.event_id, session_id, event.event_type, event.source, occurred_at,
                 canonical_json(event.fields), 1 if event.visible_to_agent else 0),
            )
            sequence = cur.lastrowid
            self._touch_session(db, session_id, updated_at)
        return ActivationEvent(event.event_id, event.event_type, event.source, occurred_at,
                               event.fields, event.visible_to_agent, sequence)

    def append_event_if_absent(self, event: ActivationEvent, *, session_id: str) -> ActivationEvent:
        row = self._db.execute("SELECT * FROM events WHERE session_id=? AND event_id=?",
                               (session_id, event.event_id)).fetchone()
        if row is not None:
            return self._validated_existing_event(row, event)
        try:
            return self.append_event(event, session_id=session_id)
        except sqlite3.IntegrityError:
            row = self._db.execute("SELECT * FROM events WHERE session_id=? AND event_id=?",
                                   (session_id, event.event_id)).fetchone()
            if row is None:
                raise
            return self._validated_existing_event(row, event)

    def fanout_event_if_absent(
        self,
        event: ActivationEvent,
        *,
        session_ids: Iterable[str],
    ) -> dict[str, ActivationEvent]:
        """Atomically copy one external event into each configured session.

        A device-global Android cursor must not be acknowledged until every
        intended Core session owns a durable copy.  Doing the fanout in one
        SQLite transaction makes that boundary explicit; a process crash
        before commit leaves no partial new fanout, while an ACK failure after
        commit is absorbed by the same per-session event identities on retry.

        Existing copies are accepted only when their public identity matches
        exactly.  This prevents a reused external ``event_id`` from silently
        changing meaning in one of the sessions.
        """

        normalized = tuple(dict.fromkeys(str(item).strip() for item in session_ids))
        if not normalized or any(not item for item in normalized):
            raise ValueError("fanout_requires_nonempty_session_ids")
        occurred_at = event.occurred_at or self.next_causal_time()
        fields_json = canonical_json(event.fields)
        visible = 1 if event.visible_to_agent else 0
        persisted: dict[str, ActivationEvent] = {}
        with self.transaction() as db:
            placeholders = ",".join("?" for _ in normalized)
            known = {
                str(row["session_id"])
                for row in db.execute(
                    f"SELECT session_id FROM sessions WHERE session_id IN ({placeholders})",
                    normalized,
                ).fetchall()
            }
            missing = [session_id for session_id in normalized if session_id not in known]
            if missing:
                raise KeyError(f"unknown fanout session: {missing[0]}")

            touched_at = self.next_causal_time(after=occurred_at)
            for session_id in normalized:
                row = db.execute(
                    "SELECT * FROM events WHERE session_id=? AND event_id=?",
                    (session_id, event.event_id),
                ).fetchone()
                if row is None:
                    cursor = db.execute(
                        """INSERT INTO events(
                           event_id,session_id,event_type,source,occurred_at,
                           fields_json,visible_to_agent
                           ) VALUES(?,?,?,?,?,?,?)""",
                        (
                            event.event_id,
                            session_id,
                            event.event_type,
                            event.source,
                            occurred_at,
                            fields_json,
                            visible,
                        ),
                    )
                    self._touch_session(db, session_id, touched_at)
                    row = db.execute(
                        "SELECT * FROM events WHERE sequence=?",
                        (cursor.lastrowid,),
                    ).fetchone()
                validated = self._validated_existing_event(row, event)
                if int(row["occurred_at"]) != occurred_at:
                    raise ValueError("event_id_reused_with_different_occurred_at")
                persisted[session_id] = validated
        return persisted

    def _validated_existing_event(
        self,
        row: sqlite3.Row,
        event: ActivationEvent,
    ) -> ActivationEvent:
        if (
            row["event_type"] != event.event_type
            or row["source"] != event.source
            or row["fields_json"] != canonical_json(event.fields)
            or bool(row["visible_to_agent"]) != bool(event.visible_to_agent)
        ):
            raise ValueError("event_id_reused_with_different_payload")
        # ``occurred_at`` is the Core's first-ingestion causal timestamp. On an
        # at-least-once redelivery the newly computed ingestion time may differ;
        # the first persisted value remains authoritative while the raw source
        # timestamp stays inside the identity-checked public fields.
        return self._event_from_row(row)

    def list_events(self, session_id: str, *, after_sequence: int = 0, limit: int = 100,
                    visible_only: bool = True) -> list[ActivationEvent]:
        sql = "SELECT * FROM events WHERE session_id=? AND sequence>?"
        args: list[Any] = [session_id, after_sequence]
        if visible_only:
            sql += " AND visible_to_agent=1"
        sql += " ORDER BY sequence LIMIT ?"
        args.append(max(1, min(limit, 1000)))
        return [self._event_from_row(r) for r in self._db.execute(sql, args).fetchall()]

    def list_recent_events(
        self,
        session_id: str,
        *,
        before_sequence: int | None = None,
        limit: int = 64,
        visible_only: bool = True,
    ) -> list[ActivationEvent]:
        """Return a bounded raw event tail in chronological order.

        ``list_events`` serves the durable delivery cursor.  This method is a
        read-only context view: it never changes delivery/ACK state and can be
        reconstructed after a process restart.
        """

        sql = "SELECT * FROM events WHERE session_id=?"
        args: list[Any] = [session_id]
        if before_sequence is not None:
            sql += " AND sequence<?"
            args.append(max(0, int(before_sequence)))
        if visible_only:
            sql += " AND visible_to_agent=1"
        sql += " ORDER BY sequence DESC LIMIT ?"
        args.append(max(1, min(limit, 1000)))
        rows = self._db.execute(sql, args).fetchall()
        return [self._event_from_row(row) for row in reversed(rows)]

    def search_events(
        self,
        session_id: str,
        *,
        source: str = "",
        event_types: Sequence[str] = (),
        query: str = "",
        occurred_after: int | None = None,
        occurred_before: int | None = None,
        limit: int = 20,
        visible_only: bool = True,
    ) -> list[ActivationEvent]:
        """Search the durable public event journal without changing its ACK cursor.

        Filters are intentionally generic OS/event fields.  The store never
        interprets task predicates or promotes a matching event into authority
        or effect evidence.
        """

        normalized_source = str(source).strip()
        normalized_types = tuple(dict.fromkeys(
            str(item).strip() for item in event_types if str(item).strip()
        ))
        if len(normalized_source) > 256:
            raise ValueError("event_search_source_too_long")
        if len(normalized_types) > 20 or any(len(item) > 200 for item in normalized_types):
            raise ValueError("invalid_event_search_types")
        normalized_query = str(query).strip().casefold()
        if len(normalized_query) > 200:
            raise ValueError("event_search_query_too_long")
        bounded_limit = max(1, min(int(limit), 100))
        sql = "SELECT * FROM events WHERE session_id=?"
        args: list[Any] = [session_id]
        if visible_only:
            sql += " AND visible_to_agent=1"
        if normalized_source:
            sql += " AND source=?"
            args.append(normalized_source)
        if normalized_types:
            placeholders = ",".join("?" for _ in normalized_types)
            sql += f" AND event_type IN ({placeholders})"
            args.extend(normalized_types)
        if occurred_after is not None:
            sql += " AND occurred_at>=?"
            args.append(int(occurred_after))
        if occurred_before is not None:
            sql += " AND occurred_at<=?"
            args.append(int(occurred_before))
        # Query filtering is performed over the already bounded public fields;
        # fetch a bounded superset so SQLite JSON extensions are not required.
        candidate_limit = min(1000, max(bounded_limit, bounded_limit * 10))
        sql += " ORDER BY sequence DESC LIMIT ?"
        args.append(candidate_limit)
        rows = self._db.execute(sql, args).fetchall()
        events = [self._event_from_row(row) for row in rows]
        if normalized_query:
            events = [
                event for event in events
                if normalized_query in canonical_json({
                    "event_type": event.event_type,
                    "source": event.source,
                    "fields": event.fields,
                }).casefold()
            ]
        return events[:bounded_limit]

    def append_history(
        self,
        session_id: str,
        role: str,
        content: Mapping[str, Any] | str,
        *,
        message_id: str | None = None,
        event_id: str | None = None,
        intent_id: str | None = None,
        message_kind: str = "legacy",
        source: str = "",
    ) -> None:
        payload = {"text": content} if isinstance(content, str) else dict(content)
        encoded = canonical_json(payload)
        created_at = self.next_causal_time()
        with self.transaction() as db:
            if message_id is not None:
                duplicate = db.execute(
                    "SELECT * FROM history WHERE session_id=? AND message_id=?",
                    (session_id, message_id),
                ).fetchone()
                if duplicate is not None:
                    if (
                        duplicate["event_id"] != event_id
                        or duplicate["intent_id"] != intent_id
                        or duplicate["message_kind"] != message_kind
                        or duplicate["source"] != source
                        or duplicate["role"] != role
                        or duplicate["content_json"] != encoded
                    ):
                        raise ValueError("message_id_reused_with_different_payload")
                    return
            db.execute(
                """INSERT INTO history(
                   session_id,message_id,event_id,intent_id,message_kind,source,
                   role,content_json,created_at
                   ) VALUES(?,?,?,?,?,?,?,?,?)""",
                (
                    session_id,
                    message_id,
                    event_id,
                    intent_id,
                    message_kind,
                    source,
                    role,
                    encoded,
                    created_at,
                ),
            )
            self._touch_session(db, session_id, created_at)

    def list_history(self, session_id: str, *, limit: int = 100) -> list[dict[str, Any]]:
        rows = self._db.execute(
            """SELECT role,content_json,created_at FROM (
                   SELECT history_id,role,content_json,created_at
                   FROM history WHERE session_id=?
                   ORDER BY history_id DESC LIMIT ?
               ) ORDER BY history_id""",
            (session_id, max(1, min(limit, 1000))),
        ).fetchall()
        return [{"role": r["role"], "content": loads_object(r["content_json"], {}), "created_at": r["created_at"]} for r in rows]

    # ---- persistent store-event cursors --------------------------------------

    def open_event_cursor(
        self,
        session_id: str,
        cursor_id: str,
        *,
        start_sequence: int = 0,
        event_types: Iterable[str] | None = None,
        sources: Iterable[str] | None = None,
    ) -> dict[str, Any]:
        if not cursor_id.strip():
            raise ValueError("cursor_id must not be empty")
        if start_sequence < 0:
            raise ValueError("start_sequence must not be negative")
        filter_json = canonical_json(self._event_filter(event_types=event_types, sources=sources))
        now = self.next_causal_time()
        with self.transaction() as db:
            if db.execute("SELECT 1 FROM sessions WHERE session_id=?", (session_id,)).fetchone() is None:
                raise KeyError(f"unknown session: {session_id}")
            existing = db.execute(
                "SELECT * FROM event_cursors WHERE session_id=? AND cursor_id=?",
                (session_id, cursor_id),
            ).fetchone()
            if existing is None:
                maximum = db.execute(
                    "SELECT COALESCE(MAX(sequence),0) AS maximum FROM events WHERE session_id=?",
                    (session_id,),
                ).fetchone()["maximum"]
                start = min(start_sequence, int(maximum))
                db.execute(
                    """INSERT INTO event_cursors(
                       session_id,cursor_id,filter_json,ack_through,delivered_through,created_at,updated_at
                       ) VALUES(?,?,?,?,?,?,?)""",
                    (session_id, cursor_id, filter_json, start, start, now, now),
                )
            else:
                if existing["filter_json"] != filter_json:
                    raise ValueError("event_cursor_filter_mismatch")
                db.execute(
                    "UPDATE event_cursors SET updated_at=? WHERE session_id=? AND cursor_id=?",
                    (now, session_id, cursor_id),
                )
        return self.get_event_cursor(session_id, cursor_id)

    def get_event_cursor(self, session_id: str, cursor_id: str) -> dict[str, Any]:
        row = self._db.execute(
            "SELECT * FROM event_cursors WHERE session_id=? AND cursor_id=?",
            (session_id, cursor_id),
        ).fetchone()
        if row is None:
            raise KeyError(f"unknown event cursor: {session_id}/{cursor_id}")
        return {
            "session_id": row["session_id"],
            "cursor_id": row["cursor_id"],
            "filter": loads_object(row["filter_json"], {}),
            "ack_through": row["ack_through"],
            "delivered_through": row["delivered_through"],
            "created_at": row["created_at"],
            "updated_at": row["updated_at"],
        }

    def drain_event_cursor(
        self,
        session_id: str,
        cursor_id: str,
        *,
        max_events: int = 1,
        after_sequence: int | None = None,
    ) -> tuple[list[ActivationEvent], dict[str, Any], bool]:
        limit = max(1, min(int(max_events), 1000))
        with self.transaction() as db:
            cursor = db.execute(
                "SELECT * FROM event_cursors WHERE session_id=? AND cursor_id=?",
                (session_id, cursor_id),
            ).fetchone()
            if cursor is None:
                raise KeyError(f"unknown event cursor: {session_id}/{cursor_id}")
            acknowledged = int(cursor["ack_through"])
            if after_sequence is not None and int(after_sequence) != acknowledged:
                raise ValueError("after_sequence_must_equal_ack_through")
            event_filter = loads_object(cursor["filter_json"], {})
            sql = "SELECT * FROM events WHERE session_id=? AND sequence>? AND visible_to_agent=1"
            args: list[Any] = [session_id, acknowledged]
            event_types = tuple(event_filter.get("event_types", ()))
            sources = tuple(event_filter.get("sources", ()))
            if event_types:
                sql += " AND event_type IN (" + ",".join("?" for _ in event_types) + ")"
                args.extend(event_types)
            if sources:
                sql += " AND source IN (" + ",".join("?" for _ in sources) + ")"
                args.extend(sources)
            sql += " ORDER BY sequence LIMIT ?"
            args.append(limit + 1)
            page = db.execute(sql, args).fetchall()
            rows = page[:limit]
            delivered = max(
                int(cursor["delivered_through"]),
                int(rows[-1]["sequence"]) if rows else acknowledged,
            )
            now = self.next_causal_time()
            db.execute(
                """UPDATE event_cursors SET delivered_through=?,updated_at=?
                   WHERE session_id=? AND cursor_id=?""",
                (delivered, now, session_id, cursor_id),
            )
        events = [self._event_from_row(row) for row in rows]
        return events, self.get_event_cursor(session_id, cursor_id), len(page) > limit

    @staticmethod
    def _event_filter(
        *,
        event_types: Iterable[str] | None,
        sources: Iterable[str] | None,
    ) -> dict[str, list[str]]:
        def values(items: Iterable[str] | None) -> Iterable[str]:
            if isinstance(items, str):
                return (items,)
            return items or ()

        result: dict[str, list[str]] = {}
        normalized_types = sorted({str(item).strip() for item in values(event_types) if str(item).strip()})
        normalized_sources = sorted({str(item).strip() for item in values(sources) if str(item).strip()})
        if normalized_types:
            result["event_types"] = normalized_types
        if normalized_sources:
            result["sources"] = normalized_sources
        return result

    def ack_event_cursor(
        self,
        session_id: str,
        cursor_id: str,
        through_sequence: int,
    ) -> dict[str, Any]:
        through = int(through_sequence)
        if through < 0:
            raise ValueError("through_sequence must not be negative")
        with self.transaction() as db:
            cursor = db.execute(
                "SELECT * FROM event_cursors WHERE session_id=? AND cursor_id=?",
                (session_id, cursor_id),
            ).fetchone()
            if cursor is None:
                raise KeyError(f"unknown event cursor: {session_id}/{cursor_id}")
            acknowledged = int(cursor["ack_through"])
            delivered = int(cursor["delivered_through"])
            if through > delivered:
                raise ValueError("ack_beyond_delivered")
            if through > acknowledged:
                now = self.next_causal_time()
                db.execute(
                    """UPDATE event_cursors SET ack_through=?,updated_at=?
                       WHERE session_id=? AND cursor_id=?""",
                    (through, now, session_id, cursor_id),
                )
        return self.get_event_cursor(session_id, cursor_id)

    # ---- receipts and snapshots ----------------------------------------------

    def record_operation(self, receipt: OperationReceipt, *, session_id: str) -> OperationReceipt:
        if not self.intent_belongs_to_session(receipt.intent_id, session_id):
            raise ValueError("operation_intent_out_of_session")
        with self.transaction() as db:
            db.execute(
                """INSERT INTO operations(operation_id,unique_key,session_id,call_id,activation_id,intent_id,
                   resource_ref,tool_name,actor,route,status,receipt_json,observed_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                (receipt.operation_id, receipt.unique_key, session_id, receipt.call_id, receipt.activation_id,
                 receipt.intent_id, receipt.resource_ref, receipt.tool_name, receipt.actor, receipt.route,
                 receipt.status.value, canonical_json(receipt), receipt.observed_at or self.next_causal_time()),
            )
        return receipt

    def replace_operation(self, receipt: OperationReceipt) -> OperationReceipt:
        """Atomically replace a reserved receipt after an external call returns."""
        with self.transaction() as db:
            row = db.execute("SELECT operation_id FROM operations WHERE operation_id=?", (receipt.operation_id,)).fetchone()
            if row is None:
                raise KeyError(f"unknown operation: {receipt.operation_id}")
            db.execute(
                """UPDATE operations
                   SET resource_ref=?,status=?,receipt_json=?,observed_at=?
                   WHERE operation_id=?""",
                (receipt.resource_ref, receipt.status.value, canonical_json(receipt),
                 receipt.observed_at or self.next_causal_time(), receipt.operation_id),
            )
        return receipt

    def reserve_operation(
        self,
        receipt: OperationReceipt,
        *,
        session_id: str,
        consume_authorization_id: str | None = None,
        expected_directive_version: int | None = None,
    ) -> OperationReceipt:
        """Atomically authorize and reserve an external effect.

        A reply-issued approval is an exact one-shot capability.  Its state must
        move from ``active`` to ``consumed`` in the same transaction that makes
        the UNKNOWN_OUTCOME operation durable.  A crash can therefore leave an
        operation to reconcile, but can never leave an unrecorded effect with a
        reusable approval.  The live task lifecycle, activation directive
        version, horizon, and every referenced authorization are checked under
        that same SQLite write lock; a concurrent user pause/modify/close either
        linearizes before this reservation and rejects it, or after the effect is
        already durably recorded as potentially in flight.
        """

        sid = self._bounded_identifier("session_id", session_id)
        iid = self._bounded_identifier("intent_id", receipt.intent_id)
        if receipt.status != ToolStatus.UNKNOWN_OUTCOME:
            raise ValueError("operation_reservation_requires_unknown_outcome")
        if (
            consume_authorization_id is not None
            and receipt.authorization_id != consume_authorization_id
        ):
            raise ValueError("operation_authorization_mismatch")

        with self.transaction() as db:
            wall_now = int(self._clock())
            intent = db.execute(
                "SELECT * FROM intents WHERE intent_id=? AND session_id=?",
                (iid, sid),
            ).fetchone()
            if intent is None:
                raise ValueError("operation_intent_out_of_session")
            activation_version = self._activation_task_directive_version_txn(
                db,
                session_id=sid,
                activation_id=receipt.activation_id,
                intent_id=iid,
                expected_directive_version=expected_directive_version,
            )
            if int(intent["directive_version"]) != activation_version:
                raise RuntimeError("intent_directive_version_changed_since_activation")
            lifecycle = IntentLifecycle(intent["lifecycle"])
            if lifecycle == IntentLifecycle.PAUSED:
                raise ValueError("intent_paused_non_actionable:write")
            if lifecycle == IntentLifecycle.CLOSED:
                raise ValueError("intent_closed")
            horizon = loads_object(intent["horizon_json"], {})
            if not isinstance(horizon, Mapping):
                raise RuntimeError("invalid_task_horizon")
            expires_at = horizon.get("expires_at")
            if expires_at is not None:
                if (
                    isinstance(expires_at, bool)
                    or not isinstance(expires_at, int)
                    or expires_at < 0
                ):
                    raise RuntimeError("invalid_task_horizon_expiry")
                if wall_now > expires_at:
                    raise ValueError("intent_horizon_expired_non_actionable:write")

            authorization = None
            if receipt.authorization_id is not None:
                authorization = db.execute(
                    "SELECT * FROM authorizations WHERE authorization_id=?",
                    (receipt.authorization_id,),
                ).fetchone()
                if authorization is None:
                    raise PermissionError("missing_authorization")
                if authorization["intent_id"] != iid:
                    raise PermissionError("authorization_intent_mismatch")
                if authorization["status"] != "active":
                    raise PermissionError("authorization_not_active")
                if (
                    authorization["expires_at"] is not None
                    and int(authorization["expires_at"]) < wall_now
                ):
                    raise PermissionError("authorization_expired")
                scope = loads_object(authorization["scope_json"], {})
                if (
                    isinstance(scope, Mapping)
                    and scope.get("max_uses") == 1
                    and consume_authorization_id != receipt.authorization_id
                ):
                    raise PermissionError("one_shot_authorization_must_be_consumed")
            elif consume_authorization_id is not None:
                raise ValueError("operation_authorization_mismatch")

            db.execute(
                """INSERT INTO operations(
                   operation_id,unique_key,session_id,call_id,activation_id,intent_id,
                   resource_ref,tool_name,actor,route,status,receipt_json,observed_at
                   ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                (
                    receipt.operation_id,
                    receipt.unique_key,
                    sid,
                    receipt.call_id,
                    receipt.activation_id,
                    receipt.intent_id,
                    receipt.resource_ref,
                    receipt.tool_name,
                    receipt.actor,
                    receipt.route,
                    receipt.status.value,
                    canonical_json(receipt),
                    receipt.observed_at or self.next_causal_time(),
                ),
            )
            if consume_authorization_id is not None:
                updated = db.execute(
                    """UPDATE authorizations SET status='consumed'
                       WHERE authorization_id=? AND status='active'""",
                    (consume_authorization_id,),
                )
                if updated.rowcount != 1:
                    raise PermissionError("authorization_not_active")
        return receipt

    def get_operation_by_unique_key(self, session_id: str, unique_key: str) -> OperationReceipt | None:
        row = self._db.execute(
            "SELECT receipt_json FROM operations WHERE session_id=? AND unique_key=?",
            (session_id, unique_key),
        ).fetchone()
        if row is None:
            return None
        return self._operation_from_json(row["receipt_json"])

    def list_operations(self, session_id: str) -> list[OperationReceipt]:
        rows = self._db.execute("SELECT receipt_json FROM operations WHERE session_id=? ORDER BY observed_at,operation_id",
                                (session_id,)).fetchall()
        return [self._operation_from_json(r["receipt_json"]) for r in rows]

    def record_observation(self, receipt: ObservationReceipt, *, session_id: str) -> ObservationReceipt:
        if receipt.intent_id and not self.intent_belongs_to_session(receipt.intent_id, session_id):
            raise ValueError("observation_intent_out_of_session")
        if receipt.authorization_id:
            authorization = self.get_authorization(receipt.authorization_id)
            if receipt.intent_id is None or authorization.intent_id != receipt.intent_id:
                raise ValueError("observation_authorization_mismatch")
        if self.load_snapshot(session_id, receipt.activation_id) is None:
            raise ValueError("observation_activation_out_of_session")
        with self.transaction() as db:
            db.execute(
                "INSERT INTO observations(observation_id,session_id,activation_id,call_id,intent_id,route,source,resource_ref,resource_version,authorization_id,facts_json,observed_at,visible_to_agent) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                (receipt.observation_id, session_id, receipt.activation_id, receipt.call_id, receipt.intent_id,
                 receipt.route, receipt.source,
                 receipt.resource_ref, receipt.resource_version, receipt.authorization_id,
                 canonical_json(receipt.facts), receipt.observed_at,
                 1 if receipt.visible_to_agent else 0),
            )
        return receipt

    def record_observation_with_resource_refresh(
        self,
        receipt: ObservationReceipt,
        *,
        session_id: str,
        resource_ref: str,
        expected_version: int,
        version: int,
        state: Mapping[str, Any],
    ) -> ObservationReceipt:
        """Atomically CAS-refresh one owned Resource and persist its observation.

        A native read is not allowed to change Core state before its provenance
        receipt is durable. The snapshot/session/owner checks and the version
        compare therefore live in the same transaction as both writes.
        """

        if receipt.resource_ref != resource_ref:
            raise ValueError("observation_resource_ref_mismatch")
        if receipt.resource_version != version:
            raise ValueError("observation_resource_version_mismatch")
        if receipt.intent_id is None:
            raise ValueError("resource_refresh_requires_intent")
        if (
            not isinstance(expected_version, int)
            or isinstance(expected_version, bool)
            or not isinstance(version, int)
            or isinstance(version, bool)
            or expected_version < 0
            or version < 0
        ):
            raise ValueError("invalid_resource_refresh_version")

        encoded_state = canonical_json(state)
        with self.transaction() as db:
            intent = db.execute(
                "SELECT 1 FROM intents WHERE intent_id=? AND session_id=?",
                (receipt.intent_id, session_id),
            ).fetchone()
            if intent is None:
                raise ValueError("observation_intent_out_of_session")
            if receipt.authorization_id:
                authorization = db.execute(
                    "SELECT intent_id FROM authorizations WHERE authorization_id=?",
                    (receipt.authorization_id,),
                ).fetchone()
                if authorization is None or authorization["intent_id"] != receipt.intent_id:
                    raise ValueError("observation_authorization_mismatch")
            snapshot_row = db.execute(
                "SELECT snapshot_json FROM snapshots WHERE session_id=? AND activation_id=?",
                (session_id, receipt.activation_id),
            ).fetchone()
            if snapshot_row is None:
                raise ValueError("observation_activation_out_of_session")
            snapshot = loads_object(snapshot_row["snapshot_json"], {})
            snapshot_intents = {
                str(item.get("intent_id", ""))
                for item in snapshot.get("intents", ())
                if isinstance(item, Mapping)
            }
            snapshot_resources = {
                str(item.get("resource_ref", ""))
                for item in snapshot.get("resources", ())
                if isinstance(item, Mapping)
            }
            if receipt.intent_id not in snapshot_intents:
                raise ValueError("observation_intent_not_in_activation")
            if resource_ref not in snapshot_resources:
                raise ValueError("observation_resource_not_in_activation")

            resource = db.execute(
                "SELECT * FROM resources WHERE resource_ref=? AND session_id=?",
                (resource_ref, session_id),
            ).fetchone()
            if resource is None:
                raise ValueError("observation_resource_out_of_session")
            if resource["owner_intent_id"] != receipt.intent_id:
                raise ValueError("observation_resource_not_owned_by_intent")
            current_version = int(resource["version"])
            if current_version != expected_version:
                raise RuntimeError("resource_refresh_compare_and_swap_conflict")
            if version < current_version:
                raise ValueError("resource_refresh_version_regressed")
            if version == current_version and encoded_state != resource["state_json"]:
                raise ValueError("resource_refresh_state_changed_without_version")
            if version > current_version:
                db.execute(
                    "UPDATE resources SET version=?,state_json=?,updated_at=? WHERE resource_ref=?",
                    (version, encoded_state, receipt.observed_at, resource_ref),
                )
                self._touch_session(db, session_id, receipt.observed_at)

            db.execute(
                "INSERT INTO observations(observation_id,session_id,activation_id,call_id,intent_id,route,source,resource_ref,resource_version,authorization_id,facts_json,observed_at,visible_to_agent) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                (receipt.observation_id, session_id, receipt.activation_id, receipt.call_id,
                 receipt.intent_id, receipt.route, receipt.source, receipt.resource_ref,
                 receipt.resource_version, receipt.authorization_id, canonical_json(receipt.facts),
                 receipt.observed_at, 1 if receipt.visible_to_agent else 0),
            )
        return receipt

    def list_observations(self, session_id: str) -> list[ObservationReceipt]:
        rows = self._db.execute("SELECT * FROM observations WHERE session_id=? ORDER BY observed_at,observation_id", (session_id,)).fetchall()
        return [ObservationReceipt(r["observation_id"], r["activation_id"], r["call_id"], r["intent_id"],
                                    r["route"], r["source"],
                                    r["resource_ref"], r["resource_version"], r["authorization_id"],
                                    loads_object(r["facts_json"], {}),
                                    r["observed_at"], bool(r["visible_to_agent"])) for r in rows]

    def record_run_result(self, result: RunResult, *, session_id: str) -> None:
        """Atomically record a terminal result without inferring task progress.

        Lifecycle advancement belongs to the trusted governor. A model/runtime
        success alone is not evidence that initial fulfillment, stewardship, or
        closure conditions have been verified.
        """
        # A protected observation may be model-visible for the current turn,
        # but raw Personal Profile values must not become durable run history.
        # Its value-free receipt_data is the persisted representation.
        persisted = loads_object(canonical_json(result), {})
        for item in persisted.get("tool_results", []):
            if not isinstance(item, dict):
                continue
            receipt_data = item.get("receipt_data")
            if isinstance(receipt_data, Mapping):
                item["data"] = dict(receipt_data)
            item["trace_redactions"] = []
        payload = canonical_json(persisted)
        with self.transaction() as db:
            existing = db.execute(
                "SELECT activation_id,result_json FROM run_results WHERE session_id=? AND run_id=?",
                (session_id, result.run_id),
            ).fetchone()
            if existing is not None:
                if existing["activation_id"] != result.activation_id or existing["result_json"] != payload:
                    raise ValueError("run_id_reused_with_different_result")
                return
            completed_at = self.next_causal_time()
            db.execute(
                """INSERT INTO run_results(
                   run_id,session_id,activation_id,status,decision,
                   intervention_class,action_attempted,result_json,completed_at
                   ) VALUES(?,?,?,?,?,?,?,?,?)""",
                (result.run_id, session_id, result.activation_id, result.status.value,
                 result.decision.value, result.intervention_class.value,
                 1 if result.action_attempted else 0, payload, completed_at),
            )

    def list_run_results(self, session_id: str, *, activation_id: str | None = None) -> list[dict[str, Any]]:
        sql = "SELECT result_json FROM run_results WHERE session_id=?"
        args: list[Any] = [session_id]
        if activation_id is not None:
            sql += " AND activation_id=?"
            args.append(activation_id)
        sql += " ORDER BY completed_at,run_id"
        return [
            loads_object(canonical_json(self._run_result_from_json(row["result_json"])), {})
            for row in self._db.execute(sql, args).fetchall()
        ]

    def record_activation_commit(
        self,
        *,
        session_id: str,
        activation_id: str,
        run_id: str,
        run_status: str,
        event_ack_through: int,
        event_delivered_through: int,
    ) -> dict[str, Any]:
        """Commit the Core-owned half of an activation terminal barrier.

        This row is written only after the RunResult and every preceding
        runtime mutation are durable and the event cursor ACK succeeded.  Exit
        drain is deliberately separate: the host marks it only after a later
        ingress cycle proves that no causal App/OS effect remains queued.
        """

        ack = int(event_ack_through)
        delivered = int(event_delivered_through)
        if ack < 0 or delivered < ack:
            raise ValueError("invalid_activation_commit_cursor")
        terminal_statuses = {
            ToolStatus.SUCCEEDED,
            ToolStatus.REJECTED,
            ToolStatus.CONFLICT,
            ToolStatus.TEMPORARY_ERROR,
            ToolStatus.UNKNOWN_OUTCOME,
        }
        settled_statuses = {
            ToolStatus.SUCCEEDED,
            ToolStatus.REJECTED,
            ToolStatus.CONFLICT,
        }
        operations = [
            item
            for item in self.list_operations(session_id)
            if item.activation_id == activation_id
        ]
        operations_terminal = all(item.status in terminal_statuses for item in operations)
        effects_settled = all(item.status in settled_statuses for item in operations)
        with self.transaction() as db:
            memory_committed = self._activation_memory_committed_txn(
                db,
                session_id=session_id,
                activation_id=activation_id,
            )
            result_row = db.execute(
                """SELECT status FROM run_results
                   WHERE session_id=? AND activation_id=? AND run_id=?""",
                (session_id, activation_id, run_id),
            ).fetchone()
            if result_row is None:
                raise ValueError("activation_commit_run_result_missing")
            if str(result_row["status"]) != str(run_status):
                raise ValueError("activation_commit_run_status_mismatch")
            if db.execute(
                "SELECT 1 FROM snapshots WHERE session_id=? AND activation_id=?",
                (session_id, activation_id),
            ).fetchone() is None:
                raise ValueError("activation_commit_snapshot_missing")
            existing = db.execute(
                """SELECT * FROM activation_commits
                   WHERE session_id=? AND activation_id=?""",
                (session_id, activation_id),
            ).fetchone()
            if existing is not None:
                immutable = (
                    existing["run_id"] == run_id
                    and existing["run_status"] == run_status
                    and int(existing["event_ack_through"]) == ack
                    and int(existing["event_delivered_through"]) == delivered
                    and bool(existing["operations_terminal"]) == operations_terminal
                    and bool(existing["effects_settled"]) == effects_settled
                    and bool(existing["memory_committed"]) == memory_committed
                )
                if not immutable:
                    raise ValueError("activation_commit_identity_mismatch")
            else:
                db.execute(
                    """INSERT INTO activation_commits(
                       session_id,activation_id,run_id,run_status,
                       event_ack_through,event_delivered_through,
                       operations_terminal,effects_settled,memory_committed,
                       exit_drain_complete,committed_at
                       ) VALUES(?,?,?,?,?,?,?,?,?,?,?)""",
                    (
                        session_id,
                        activation_id,
                        run_id,
                        run_status,
                        ack,
                        delivered,
                        1 if operations_terminal else 0,
                        1 if effects_settled else 0,
                        1 if memory_committed else 0,
                        0,
                        self.next_causal_time(),
                    ),
                )
        return self.get_activation_commit(session_id, activation_id)

    @staticmethod
    def _activation_memory_committed_txn(
        db: sqlite3.Connection,
        *,
        session_id: str,
        activation_id: str,
    ) -> bool:
        """Return whether this activation has a real durable memory row.

        The terminal ledger must describe persisted evidence, not infer a
        checkpoint from a successful RunResult.  Requiring the activation ID
        and a non-empty summary also prevents an earlier activation's memory or
        a placeholder history row from satisfying the barrier.
        """

        rows = db.execute(
            """SELECT content_json FROM history
               WHERE session_id=? AND message_kind='activation_memory'""",
            (session_id,),
        ).fetchall()
        for row in rows:
            content = loads_object(row["content_json"], {})
            if not isinstance(content, Mapping):
                continue
            if (
                content.get("event_type") == "activation_memory"
                and content.get("activation_id") == activation_id
                and bool(str(content.get("summary", "")).strip())
            ):
                return True
        return False

    def activation_memory_committed(
        self,
        session_id: str,
        activation_id: str,
    ) -> bool:
        """Expose the evidence check used by the terminal ledger."""

        return self._activation_memory_committed_txn(
            self._db,
            session_id=session_id,
            activation_id=activation_id,
        )

    def mark_activation_exit_drain_complete(
        self,
        session_id: str,
        *,
        event_ack_through: int,
        event_delivered_through: int,
    ) -> list[dict[str, Any]]:
        """Seal ACKed activation commits after one empty ingress/drain cycle."""

        ack = int(event_ack_through)
        delivered = int(event_delivered_through)
        if ack < 0 or delivered < 0 or delivered > ack:
            raise ValueError("activation_exit_drain_cursor_not_settled")
        with self.transaction() as db:
            completed_at = self.next_causal_time()
            db.execute(
                """UPDATE activation_commits
                   SET exit_drain_complete=1,
                       exit_drain_ack_through=?,
                       exit_drain_delivered_through=?,
                       exit_drain_completed_at=?
                   WHERE session_id=?
                     AND exit_drain_complete=0
                     AND event_ack_through<=?""",
                (ack, delivered, completed_at, session_id, ack),
            )
        return self.list_activation_commits(session_id)

    def get_activation_commit(
        self,
        session_id: str,
        activation_id: str,
    ) -> dict[str, Any]:
        row = self._db.execute(
            """SELECT * FROM activation_commits
               WHERE session_id=? AND activation_id=?""",
            (session_id, activation_id),
        ).fetchone()
        if row is None:
            raise KeyError(f"unknown activation commit: {session_id}/{activation_id}")
        return self._activation_commit_from_row(row)

    def list_activation_commits(self, session_id: str) -> list[dict[str, Any]]:
        rows = self._db.execute(
            """SELECT * FROM activation_commits WHERE session_id=?
               ORDER BY committed_at,activation_id""",
            (session_id,),
        ).fetchall()
        return [self._activation_commit_from_row(row) for row in rows]

    def get_successful_run_result(
        self,
        session_id: str,
        activation_id: str,
    ) -> RunResult | None:
        """Return a persisted ACK-eligible result for activation replay."""

        row = self._db.execute(
            """SELECT result_json FROM run_results
               WHERE session_id=? AND activation_id=?
               AND status IN (?,?)
               ORDER BY completed_at DESC,run_id DESC LIMIT 1""",
            (
                session_id,
                activation_id,
                RunStatus.SUCCEEDED.value,
                RunStatus.AWAITING_USER.value,
            ),
        ).fetchone()
        if row is None:
            return None
        return self._run_result_from_json(row["result_json"])

    @staticmethod
    def _activation_commit_from_row(row: sqlite3.Row) -> dict[str, Any]:
        return {
            "session_id": str(row["session_id"]),
            "activation_id": str(row["activation_id"]),
            "run_id": str(row["run_id"]),
            "run_status": str(row["run_status"]),
            "event_ack_through": int(row["event_ack_through"]),
            "event_delivered_through": int(row["event_delivered_through"]),
            "operations_terminal": bool(row["operations_terminal"]),
            "effects_settled": bool(row["effects_settled"]),
            "memory_committed": bool(row["memory_committed"]),
            "exit_drain_complete": bool(row["exit_drain_complete"]),
            "exit_drain_ack_through": (
                int(row["exit_drain_ack_through"])
                if row["exit_drain_ack_through"] is not None
                else None
            ),
            "exit_drain_delivered_through": (
                int(row["exit_drain_delivered_through"])
                if row["exit_drain_delivered_through"] is not None
                else None
            ),
            "committed_at": int(row["committed_at"]),
            "exit_drain_completed_at": (
                int(row["exit_drain_completed_at"])
                if row["exit_drain_completed_at"] is not None
                else None
            ),
        }

    def save_snapshot(self, session_id: str, activation_id: str, input_hash: str, snapshot: Mapping[str, Any]) -> None:
        with self.transaction() as db:
            db.execute("INSERT OR REPLACE INTO snapshots(activation_id,session_id,input_hash,snapshot_json,created_at) VALUES(?,?,?,?,?)",
                       (activation_id, session_id, input_hash, canonical_json(snapshot), self._clock()))

    def load_snapshot(self, session_id: str, activation_id: str) -> dict[str, Any] | None:
        row = self._db.execute("SELECT snapshot_json FROM snapshots WHERE session_id=? AND activation_id=?",
                               (session_id, activation_id)).fetchone()
        return loads_object(row["snapshot_json"], None) if row else None

    # ---- row conversion ------------------------------------------------------

    @staticmethod
    def _intent_from_row(row: sqlite3.Row) -> Intent:
        return Intent(
            row["intent_id"],
            row["original_request"],
            row["source_message_ref"],
            IntentLifecycle(row["lifecycle"]),
            loads_object(row["authority_json"], {}),
            loads_object(row["notes_json"], {}),
            row["created_at"],
            row["updated_at"],
            TaskMode(row["mode"]),
            TaskPhase(row["phase"]),
            loads_object(row["horizon_json"], {}),
            tuple(loads_object(row["watch_conditions_json"], [])),
            loads_object(row["current_constraints_json"], {}),
            int(row["directive_version"]),
            row["closure_reason"],
            tuple(loads_object(row["verified_effect_refs_json"], [])),
            tuple(loads_object(row["scheduled_check_refs_json"], [])),
        )

    @staticmethod
    def _directive_from_row(row: sqlite3.Row) -> UserDirective:
        return UserDirective(
            directive_id=str(row["directive_id"]),
            intent_id=str(row["intent_id"]),
            kind=str(row["kind"]),
            text=str(row["text"]),
            source_message_ref=str(row["source_message_ref"]),
            observed_at=int(row["observed_at"]),
            supersedes=tuple(loads_object(row["supersedes_json"], [])),
            normalized_delta=loads_object(row["normalized_delta_json"], {}),
            directive_version=int(row["directive_version"]),
        )

    @staticmethod
    def _task_check_from_row(row: sqlite3.Row) -> TaskCheck:
        return TaskCheck(
            check_id=str(row["check_id"]),
            intent_id=str(row["intent_id"]),
            due_at=int(row["due_at"]),
            reason=loads_object(row["reason_json"], {}),
            status=str(row["status"]),
            activation_id=str(row["activation_id"]),
            call_id=str(row["call_id"]),
            created_at=int(row["created_at"]),
            updated_at=int(row["updated_at"]),
            cancelled_at=(
                int(row["cancelled_at"]) if row["cancelled_at"] is not None else None
            ),
            fired_at=int(row["fired_at"]) if row["fired_at"] is not None else None,
            cancel_activation_id=str(row["cancel_activation_id"]),
            cancel_call_id=str(row["cancel_call_id"]),
            fired_event_id=str(row["fired_event_id"]),
            terminal_reason=row["terminal_reason"],
        )

    @staticmethod
    def _resource_from_row(row: sqlite3.Row) -> Resource:
        return Resource(row["resource_ref"], row["resource_type"], row["handle"], row["version"],
                        loads_object(row["state_json"], {}), row["owner_intent_id"], row["source_app"],
                        row["created_at"], row["updated_at"])

    @staticmethod
    def _authorization_from_row(row: sqlite3.Row) -> Authorization:
        return Authorization(row["authorization_id"], row["intent_id"], loads_object(row["scope_json"], {}),
                             row["source"], row["status"], row["issued_at"], row["expires_at"])

    @staticmethod
    def _profile_field_from_row(row: sqlite3.Row) -> ProfileField:
        return ProfileField(
            profile_id=str(row["profile_id"]),
            field_name=str(row["field_name"]),
            value=str(row["value"]),
            sensitivity=str(row["sensitivity"]),
            source=str(row["source"]),
            verified=bool(row["verified"]),
            updated_at=int(row["updated_at"]),
        )

    @staticmethod
    def _profile_disclosure_from_row(row: sqlite3.Row) -> ProfileDisclosure:
        return ProfileDisclosure(
            disclosure_id=str(row["disclosure_id"]),
            profile_id=str(row["profile_id"]),
            intent_id=str(row["intent_id"]),
            activation_id=str(row["activation_id"]),
            call_id=str(row["call_id"]),
            field_names=tuple(loads_object(row["field_names_json"], [])),
            purpose=str(row["purpose"]),
            destination=str(row["destination"]),
            authorization_id=str(row["authorization_id"]),
            value_digests=loads_object(row["value_digests_json"], {}),
            disclosed_at=int(row["disclosed_at"]),
        )

    @staticmethod
    def _question_from_row(row: sqlite3.Row) -> Question:
        return Question(row["question_id"], row["intent_id"], row["text"],
                        loads_object(row["required_scope_json"], {}), row["status"],
                        row["created_at"], row["answered_at"], row["operation_key"])

    @staticmethod
    def _question_dismissal_from_row(row: sqlite3.Row) -> QuestionDismissal:
        return QuestionDismissal(
            row["question_id"],
            row["operation_key"],
            row["intent_id"],
            row["reason"],
            row["original_status"],
            row["status"],
            row["requested_at"],
            row["delivered_at"],
            row["attempts"],
            row["last_error"],
            row["last_attempt_at"],
            row["next_attempt_at"],
        )

    @staticmethod
    def _intent_proposal_from_row(row: sqlite3.Row) -> IntentProposal:
        return IntentProposal(
            row["proposal_id"],
            row["intent_id"],
            row["activation_id"],
            row["call_id"],
            row["proposal_type"],
            loads_object(row["payload_json"], {}),
            row["status"],
            row["created_at"],
        )

    @staticmethod
    def _event_from_row(row: sqlite3.Row) -> ActivationEvent:
        return ActivationEvent(row["event_id"], row["event_type"], row["source"], row["occurred_at"],
                               loads_object(row["fields_json"], {}), bool(row["visible_to_agent"]), row["sequence"])

    @staticmethod
    def _operation_from_json(raw: str) -> OperationReceipt:
        data = loads_object(raw, {})
        data["status"] = ToolStatus(data["status"])
        return OperationReceipt(**data)

    @staticmethod
    def _run_result_from_json(raw: str) -> RunResult:
        data = loads_object(raw, {})
        tool_results: list[ToolResult] = []
        for item in data.get("tool_results", []):
            receipt_data = item.get("receipt")
            receipt = None
            if isinstance(receipt_data, Mapping):
                if "operation_id" in receipt_data:
                    operation = dict(receipt_data)
                    operation["status"] = ToolStatus(operation["status"])
                    receipt = OperationReceipt(**operation)
                elif "observation_id" in receipt_data:
                    receipt = ObservationReceipt(**receipt_data)
            tool_results.append(ToolResult(
                status=ToolStatus(item["status"]),
                data=dict(item.get("data", {})),
                receipt=receipt,
                retryable=bool(item.get("retryable", False)),
                error=item.get("error"),
            ))
        return RunResult(
            run_id=str(data["run_id"]),
            activation_id=str(data["activation_id"]),
            status=RunStatus(data["status"]),
            decision=Decision(data["decision"]),
            tool_results=tuple(tool_results),
            terminal_reason=str(data.get("terminal_reason", "")),
            intervention_class=(
                InterventionClass(data["intervention_class"])
                if data.get("intervention_class") is not None
                else None
            ),
            action_attempted=(
                data["action_attempted"]
                if data.get("action_attempted") is not None
                else None
            ),
        )

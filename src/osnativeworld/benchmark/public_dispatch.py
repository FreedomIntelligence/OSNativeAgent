"""Evaluator-side ordering of public inputs and agent-owned timers.

Private timeline boundaries stay in this dispatcher; subjects receive only
public inputs and their own consumed timer notes. Legacy ordering is retained
for existing baseline entrypoints and archived execution comparisons.
"""
from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime, timezone
import hashlib
from pathlib import Path

from .poll_schedule import PollOpportunity

DISPATCH_POLICIES = ("legacy", "chronological")
DISPATCH_PROTOCOL = "osnativeworld.public_dispatch.chronological.v1"


def dispatch_contract(policy):
    if policy not in DISPATCH_POLICIES:
        raise ValueError("Unknown public dispatch policy")
    return {
        "policy": policy,
        "protocol": DISPATCH_PROTOCOL if policy == "chronological" else "legacy_public_dispatch",
        "nonpreemptive": True,
        "overdue_timers_cross_pending_world_boundary": policy == "legacy",
        "notifications_preempt_overdue_timeline": policy == "legacy",
        "future_timers_after_scene_end": policy == "legacy",
        "source_sha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
    }


@dataclass(frozen=True)
class AgentPollOpportunity(PollOpportunity):
    before_node: str
    after_final_node: bool = False
    scheduled_through_ms: int | None = None


@dataclass(frozen=True)
class PublicNotificationOpportunity:
    poll_id: str
    at_ms: int
    at: str
    before_node: str
    after_final_node: bool = False
    error: Exception | None = None


def legacy_agent_poll_agenda(scenario, subject):
    """Re-read the subject's timers after every activation. Never invent a tick."""
    public_index = 0

    def notification(before_node, final=False):
        nonlocal public_index
        ready = getattr(subject, "pending_public_notifications", None)
        if not callable(ready):
            return None
        try:
            if not ready():
                return None
            now = subject.clock_ms()
            error = None
        except Exception as exc:
            # Yield failures into the runner's environment-error boundary.
            now, error = scenario.start_at_ms, exc
        public_index += 1
        return PublicNotificationOpportunity(
            f"public-notification-{public_index}", now,
            datetime.fromtimestamp(now / 1000, timezone.utc).isoformat(), before_node, final, error,
        )

    for index, node in enumerate(scenario.timeline):
        while True:
            # Same-time public inputs precede notification/timer activations.
            if index == 0 or scenario.timeline[index - 1].at_ms < node.at_ms:
                event = notification(node.node_id)
                if event is not None:
                    yield event.at_ms, 1, index, event
                    continue
            pending = subject.poll_scheduler.pending()
            if not pending or pending[0]["at_ms"] >= node.at_ms:
                break
            row = pending[0]
            opportunity = AgentPollOpportunity(row["poll_id"], (row["at_ms"] - scenario.start_at_ms) / 60_000,
                                              row["at_ms"], row["at"], node.node_id)
            yield opportunity.at_ms, 1, index, opportunity
        # Same-time public World/user input is processed before the due timer.
        yield node.at_ms, 0, index, node
    final = scenario.timeline[-1]
    while True:
        event = notification(final.node_id, True)
        if event is not None:
            yield event.at_ms, 1, len(scenario.timeline), event
            continue
        pending = subject.poll_scheduler.pending()
        if not pending or pending[0]["at_ms"] > final.at_ms:
            break
        row = pending[0]
        opportunity = AgentPollOpportunity(row["poll_id"], (row["at_ms"] - scenario.start_at_ms) / 60_000,
                                          row["at_ms"], row["at"], final.node_id, True)
        yield opportunity.at_ms, 1, len(scenario.timeline), opportunity


def agent_poll_agenda(scenario, subject, *, policy="legacy"):
    """Select a dispatch policy explicitly; existing callers retain their order."""
    dispatch_contract(policy)
    if policy == "legacy":
        yield from legacy_agent_poll_agenda(scenario, subject)
    else:
        yield from chronological_agent_poll_agenda(scenario, subject)


def chronological_agent_poll_agenda(scenario, subject):
    """Merge scheduled events without letting slow calls reorder future events.

    Android time is never rewound. Catch-up is nonpreemptive: at each return
    from the subject, process overdue timeline/timer entries in scheduled order
    before another notification activation. Consume timers only up to the next
    unprocessed timeline boundary, even when Android time is much later.
    """
    public_index = 0

    def failed_boundary(node, error, final=False):
        # Enter the runner's existing environment-error/cleanup boundary. The
        # timestamp is only the planned location of the failure, never claimed
        # as an actual phone read or delivered notification.
        return PublicNotificationOpportunity(
            "public-dispatch-error", node.at_ms,
            datetime.fromtimestamp(node.at_ms / 1000, timezone.utc).isoformat(),
            node.node_id, final, error,
        )

    def notification(before_node, now, final=False):
        nonlocal public_index
        ready = getattr(subject, "pending_public_notifications", None)
        if not callable(ready):
            return None
        try:
            if not ready():
                return None
            error = None
        except Exception as exc:
            error = exc
        public_index += 1
        return PublicNotificationOpportunity(
            f"public-notification-{public_index}", now,
            datetime.fromtimestamp(now / 1000, timezone.utc).isoformat(), before_node, final, error,
        )

    def review(row, node, *, final=False):
        # Equal-time World/user inputs precede timers. At closing, include only
        # timers within the declared scene, never later ones swept in by lag.
        return AgentPollOpportunity(
            row["poll_id"], (row["at_ms"] - scenario.start_at_ms) / 60_000,
            row["at_ms"], row["at"], node.node_id, final,
            node.at_ms if final else node.at_ms - 1,
        )

    for index, node in enumerate(scenario.timeline):
        while True:
            try:
                now = subject.clock_ms()
                pending = subject.poll_scheduler.pending()
            except Exception as exc:
                yield node.at_ms, 1, index, failed_boundary(node, exc)
                return
            row = pending[0] if pending and pending[0]["at_ms"] < node.at_ms else None
            # A ready notification must not starve already due World/user input.
            if node.at_ms <= now or (row is not None and row["at_ms"] <= now):
                if row is None:
                    break
            else:
                # Keep all equal-time timeline inputs together, as in legacy.
                if index == 0 or scenario.timeline[index - 1].at_ms < node.at_ms:
                    event = notification(node.node_id, now)
                    if event is not None:
                        yield event.at_ms, 1, index, event
                        continue
                if row is None:
                    break
            opportunity = review(row, node)
            yield opportunity.at_ms, 1, index, opportunity
        yield node.at_ms, 0, index, node

    final = scenario.timeline[-1]
    while True:
        try:
            pending = subject.poll_scheduler.pending()
            now = subject.clock_ms()
        except Exception as exc:
            yield final.at_ms, 1, len(scenario.timeline), failed_boundary(final, exc, True)
            return
        if pending and pending[0]["at_ms"] <= final.at_ms:
            opportunity = review(pending[0], final, final=True)
            yield opportunity.at_ms, 1, len(scenario.timeline), opportunity
            continue
        event = notification(final.node_id, now, True)
        if event is None:
            break
        yield event.at_ms, 1, len(scenario.timeline), event

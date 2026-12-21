"""Evaluator scheduling of deadlines registered by the subject itself.

Reading the Android monitor store only determines the next clock boundary.
Android remains responsible for delivering the alarm to its owning Session;
the evaluator never sends a replacement prompt or selects an Agent action.
"""

from dataclasses import dataclass
from typing import Any, Callable, Iterator, Mapping


class DeadlineScheduleError(RuntimeError):
    """The evaluator cannot establish a trustworthy scheduling boundary."""


class DeadlineWakeupStalled(RuntimeError):
    """A subject deadline remained armed after its delivery opportunity."""


@dataclass(frozen=True)
class DeadlineWakeup:
    at_ms: int
    monitor_ids: tuple[str, ...]
    session_ids: tuple[str, ...]


def pending_deadlines(state: Mapping[str, Any], *, before_ms: int) -> tuple[DeadlineWakeup, ...]:
    now = state.get("observed_at_ms")
    records = state.get("monitors")
    if type(now) is not int or not isinstance(records, list):
        raise DeadlineScheduleError("Android clock/monitor readback is incomplete")
    groups: dict[int, list[Mapping[str, Any]]] = {}
    for record in records:
        if not isinstance(record, Mapping):
            raise DeadlineScheduleError("Android monitor readback contains a malformed record")
        if record.get("source") != "time" or record.get("event_type") != "deadline_reached":
            continue
        if record.get("enabled") is not True or record.get("last_hit_at") is not None:
            continue
        expiry = record.get("expires_at")
        if expiry is not None and type(expiry) is not int:
            raise DeadlineScheduleError("Android monitor expiry is malformed")
        filters = record.get("filter")
        if not isinstance(filters, Mapping):
            raise DeadlineScheduleError("Android time monitor filter is malformed")
        deadline = filters.get("deadline_at")
        if type(deadline) is not int or deadline <= 0:
            raise DeadlineScheduleError("Android time monitor has no canonical deadline")
        if not all(isinstance(record.get(key), str) and record[key] for key in ("monitor_id", "session_id")):
            raise DeadlineScheduleError("Android time monitor has no owning identity")
        # Expired registrations and registrations expiring before their alarm
        # provide no observation opportunity. Already-hit persistent records
        # must not turn into an evaluator-created recurring poll.
        if expiry is not None and expiry <= max(now, deadline):
            continue
        if deadline < before_ms:
            groups.setdefault(deadline, []).append(record)
    return tuple(
        DeadlineWakeup(at, tuple(sorted(row["monitor_id"] for row in rows)),
                       tuple(sorted({row["session_id"] for row in rows})))
        for at, rows in sorted(groups.items())
    )


def registered_wakeups_before(
    before_ms: int, read_state: Callable[[], Mapping[str, Any]],
) -> Iterator[DeadlineWakeup]:
    """Re-read after every activation so cancellations/re-arming take effect.

The caller advances the real phone clock and drains the runtime after each
yield. Deadlines at the next scripted timestamp are drained with that node.
A missed alarm is surfaced rather than silently skipped or retried forever.
"""
    previous: DeadlineWakeup | None = None
    while True:
        pending = pending_deadlines(read_state(), before_ms=before_ms)
        if not pending:
            return
        wakeup = pending[0]
        if previous is not None and set(previous.monitor_ids) & set(wakeup.monitor_ids):
            raise DeadlineWakeupStalled(
                "registered deadline was not consumed after clock advance: "
                + ",".join(wakeup.monitor_ids)
            )
        previous = wakeup
        yield wakeup

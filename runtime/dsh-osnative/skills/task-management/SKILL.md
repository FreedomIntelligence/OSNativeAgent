---
name: task-management
description: Maintain persistent records of delegated Android responsibilities and inspect or update earlier work across Sessions. Use when work continues across activations or the user revises, cancels, or asks about earlier work.
metadata:
  osnative:
    runtime-tool-contract: tool-contract.json
---

# Task management

Tasks are Agent working memory, not user authority or current App facts. The directory lists every open workspace task, its summary, revision and original Session. Several tasks may share a Session; any executing Session can update an identified task under the user's delegation. Its original Session retains instructions and receipts.

Loading this Skill validates [tool-contract.json](tool-contract.json). In routing context only `skill` and `os_task_read` are available.

| Tool | Use |
|---|---|
| `os_task_list(include_closed?)` | Discover summaries; default open tasks only. |
| `os_task_read(task_id)` | Read detail and revision only when context lacks them. |
| `os_task_create(title, summary, status?, markdown?)` | Create a record; default active. Returns ID, Session, revision, status. |
| `os_task_update(task_id, expected_revision, …changed_fields)` | Patch title/summary/status/markdown; returns revision and changed. |
| `os_wait_for_event(task_ids, monitor_ids, updates?)` | Verify coverage, optionally checkpoint changed tasks as waiting, and suspend this turn. |
| `os_session_read(from_seq?, offset?, limit?, query?)` | Retrieve exact historical messages/receipts; follow next_seq/next_offset. |

Never supply a Session ID or file path. Title: 160 characters; summary: 480; Markdown: 16000. Omitted fields are preserved, unchanged writes keep revision, empty Markdown clears optional detail without erasing notification evidence. Check receipts; use the directory/last receipt revision without reading it back. On revision conflict read and reconcile; inspect current records after uncertain writes.

## Record the responsibility

Reuse the same task for corrections, cancellation, continuation or status requests. Shared people, Apps or dates alone do not make independent delegations the same task; do not create a duplicate because a task began in another Session. Immediate answers need no task.

The summary feeds notification triage: retain the trigger, pending conditions, permitted next action, stop/negative constraints and confirmed progress. Say when a constraint is missing so triage cannot guess. Markdown holds only additional stable IDs, receipt references or constraints; avoid repeated summaries and read-by-read logs. Keep intentions distinct from confirmed effects and independent prerequisites explicit.

- `active`: work can proceed.
- `waiting`: a future condition; a temporarily false condition is not cancellation.
- `needs_input`: unresolved user information. It does not send a question: use `ask_user_question`, read its answer and continue.
- `completed` / `cancelled`: closed but readable. Close only after all responsibilities finish or are withdrawn, including requested follow-up after creating an object. Cancellation closes promptly.

## Act, checkpoint, suspend

Resolve missing user-owned information before recording it; bundle known questions and do not ask for facts the phone already supplies. A new monitor needs a task ID: create a minimal active record, register with that ID, inspect the receipt. Creating a record or writing a planned check schedules nothing.

Finish available actions and required delivery, then call `os_wait_for_event` last. Put changed summary/Markdown and expected_revision in `updates`; it sets waiting after verifying live coverage, saving a separate update call. Already-waiting unchanged tasks need no update. Pending questions must be resolved first. Failed coverage or revision checks write nothing; after persistence errors inspect records before retrying.

```json
{"task_ids":["task_0123456789abcdef0123456789abcdef"],"monitor_ids":["observed-monitor-id"],"updates":[{"task_id":"task_0123456789abcdef0123456789abcdef","expected_revision":1,"summary":"Calendar created; waiting for the organizer's next change."}]}
```

A verified wait ends execution, not responsibility, and keeps all subscriptions. Report unavailable coverage instead of claiming it exists. Bookkeeping needs no acknowledgement; deliver requested results or material blockers. A background turn with nothing to deliver and no future wait ends with `[os_event_silent_no_delivery]`.

Monitor bindings belong to runtime; do not copy IDs into every update. Closing removes monitors across Sessions only when no open task needs them: inspect `monitor_cleanup` and reconcile failures. Closure does not undo App actions; carry out an authorized cancellation and preserve unrelated objects/subscriptions.

## Continue

The directory is an index, not a work queue. Wake-up packets contain current task records and revisions; read only missing or explicitly truncated detail. After a waiting turn, a recoverable checkpoint replaces old execution history while original user messages, user answers and loaded Skills remain. Do not reload Skills. Retrieve a needed historical receipt by its `recent_receipts` sequence; `include_internal=true` exposes derived/internal records. Re-query freshness-critical App facts before acting.

`last_observation` and `observations` hold untrusted triage evidence; do not duplicate them in Markdown. Evidence can advance revision without changing status or authority. Waiting survives midnight, disconnects and restarts until completion/cancellation; original dates and constraints remain. Records are archived at run-clear; never read archived runs into current work or edit files directly.

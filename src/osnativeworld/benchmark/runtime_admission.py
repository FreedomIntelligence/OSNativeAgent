"""Native runtime admission receipts, independent of task collection and scoring."""
from __future__ import annotations
from typing import Any, Mapping

class ScenarioV2RunnerError(RuntimeError):
    """The live subject or a required barrier failed."""


def _require_ok(response: Any, label: str, *, accepted: bool = False) -> Mapping[str, Any]:
    okay = response.status_code == (202 if accepted else 200)
    body = response.body
    okay = okay and (body.get("accepted") is True if accepted else body.get("ok", True) is True)
    if not okay:
        code = body.get("code") or body.get("error") or response.status_code
        raise ScenarioV2RunnerError(f"{label} failed: {code}")
    return body


def _cleared_memory_status(body: Mapping[str, Any]) -> Mapping[str, Any]:
    memory = body.get("memory")
    if (
        not isinstance(memory, Mapping)
        or not isinstance(memory.get("enabled"), bool)
        or type(memory.get("entry_count")) is not int
        or memory.get("entry_count") != 0
        or type(memory.get("pending_recaps")) is not int
        or memory.get("pending_recaps") != 0
    ):
        raise ScenarioV2RunnerError("Runtime Memory isolation missing or not empty after clear")
    return dict(memory)


def _task_store_status(body: Mapping[str, Any], *, require_empty: bool = False) -> Mapping[str, Any] | None:
    """Validate optional task-store receipts without inspecting subject task contents."""
    if "tasks" not in body:
        return None  # Historical runtimes predate the task store.
    tasks = body["tasks"]
    if (
        not isinstance(tasks, Mapping)
        or tasks.get("protocol") != "osnative-task-store-v1"
        or type(tasks.get("task_count")) is not int
        or type(tasks.get("open_task_count")) is not int
        or not 0 <= tasks["open_task_count"] <= tasks["task_count"]
        or (require_empty and tasks["task_count"] != 0)
    ):
        raise ScenarioV2RunnerError("Runtime task isolation receipt is invalid or not empty after clear")
    return dict(tasks)


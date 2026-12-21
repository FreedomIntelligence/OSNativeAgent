"""Declared ownership repair for the pinned upstream shared task stack.

Keep the upstream (task, history) frames and latest-frame selection. Completion
removes only that execution's frame, even when another thread has pushed above
it. The short lock protects stack operations, never model or device execution.
"""
from __future__ import annotations

import ast
import hashlib
from pathlib import Path
import threading


TASK_STACK_PROTOCOL = "mobileclaw.task_stack_ownership.v1"


def patch_task_stack(method):
    """Patch a verified copy of execute_task; leave the upstream checkout intact."""
    push = ast.parse("self._current_task_stack.append((task, actions_and_results))").body[0]
    cleanup = ast.parse(
        "if self._current_task_stack and self._current_task_stack[-1][0] == task:\n"
        "    self._current_task_stack.pop()\n"
    ).body[0]
    pushes = [node for node in method.body if ast.dump(node) == ast.dump(push)]
    owners = [node for node in method.body if isinstance(node, ast.Try)
              and len(node.finalbody) == 1
              and ast.dump(node.finalbody[0]) == ast.dump(cleanup)]
    frame_name = "_mobileclaw_task_frame"
    if (len(pushes) != 1 or len(owners) != 1
            or method.body.index(pushes[0]) + 1 != method.body.index(owners[0])
            or any(isinstance(node, ast.Name) and node.id == frame_name for node in ast.walk(method))):
        raise ValueError("MobileClaw task stack repair no longer matches pinned push/finally")
    index = method.body.index(pushes[0])
    method.body[index:index + 1] = ast.parse(
        f"{frame_name} = self._task_stack_ownership.push(task, actions_and_results)"
    ).body
    owners[0].finalbody = ast.parse(f"self._task_stack_ownership.remove({frame_name})").body
    return {
        "protocol": TASK_STACK_PROTOCOL,
        "repair_source_sha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
        "change": "remove_executions_own_frame_by_identity_with_locked_stack_operations",
        "current_task_selection": "latest_live_frame_with_original_history_reference",
        "lock_scope": "push_read_remove_only",
        "memory_contents_modified": False,
        "extra_model_calls_or_wakeups": False,
        "upstream_checkout_modified": False,
    }


class TaskStackOwnership:
    def __init__(self, agent):
        self.agent = agent
        self._lock = threading.Lock()
        agent.get_current_task_info = self.current

    def push(self, task, history):
        frame = (task, history)
        with self._lock:
            self.agent._current_task_stack.append(frame)
        return frame

    def current(self):
        with self._lock:
            stack = self.agent._current_task_stack
            return stack[-1] if stack else (None, [])

    def remove(self, frame):
        with self._lock:
            stack = self.agent._current_task_stack
            for index, candidate in enumerate(stack):
                if candidate is frame:
                    del stack[index]
                    break

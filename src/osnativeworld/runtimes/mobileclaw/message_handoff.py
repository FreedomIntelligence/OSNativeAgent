"""Declared repair for cached context across upstream message handling.

Only completed public-message handling invalidates an executing task's cached
context. Ordinary model steps, Memory writes, and timers do not. The upstream
planner, Memory contents, history, and message/serve loops remain in control.
"""
from __future__ import annotations

import ast
from functools import wraps
import hashlib
from pathlib import Path
import threading


MESSAGE_HANDOFF_PROTOCOL = "mobileclaw.message_context_handoff.v1"


def patch_message_context(method):
    """Patch a verified copy of the pinned execute_task AST, never its checkout."""
    initial = ast.parse("agent_info = self.get_agent_info()").body[0]
    matches = [node for node in method.body if ast.dump(node) == ast.dump(initial)]
    if len(matches) != 1:
        raise ValueError("MobileClaw message handoff no longer matches context initialization")
    index = method.body.index(matches[0])
    method.body[index:index] = ast.parse(
        "message_context_generation = self._message_context_handoff.generation"
    ).body
    # The refresh must follow the native pause/shutdown gate, before params are
    # assembled. It also handles a message interrupting an existing task.
    loops = [node for node in ast.walk(method) if isinstance(node, ast.For)
             and ast.unparse(node.iter) == "range(max_steps)"]
    if len(loops) != 1:
        raise ValueError("MobileClaw message handoff no longer matches the task loop")
    loop = loops[0]
    gates = [node for node in loop.body if isinstance(node, ast.If)
             and ast.unparse(node.test) == "mode == 'normal'"]
    if len(gates) != 1:
        raise ValueError("MobileClaw message handoff no longer matches the native pause gate")
    index = loop.body.index(gates[0]) + 1
    loop.body[index:index] = ast.parse(
        "if mode == 'normal':\n"
        "    message_context_generation, agent_info, available_files = "
        "self._message_context_handoff.refresh("
        "message_context_generation, agent_info, available_files)\n"
    ).body
    return {
        "protocol": MESSAGE_HANDOFF_PROTOCOL,
        "repair_source_sha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
        "change": "refresh_cached_context_after_completed_public_message_handling",
        "scope": "normal_task_first_or_resumed_step_after_message_generation_change",
        "memory_contents_modified": False,
        "extra_model_calls_or_wakeups": False,
        "upstream_checkout_modified": False,
    }


class MessageContextHandoff:
    def __init__(self, agent):
        self.agent = agent
        self.generation = 0
        self._lock = threading.RLock()
        original = agent.handle_message

        @wraps(original)
        def handle_message(*args, **kwargs):
            # Upstream releases its pause event before returning. Keep refresh
            # serialized until the completion generation is published as well.
            with self._lock:
                try:
                    return original(*args, **kwargs)
                finally:
                    # Budget/service exceptions also release the handoff. They
                    # do not grant another call or restart an exhausted turn.
                    self.generation += 1

        agent.handle_message = handle_message

    def refresh(self, generation, agent_info, available_files):
        with self._lock:
            if generation != self.generation:
                agent_info = self.agent.get_agent_info()
                available_files = self.agent.get_available_files_info()
            return self.generation, agent_info, available_files

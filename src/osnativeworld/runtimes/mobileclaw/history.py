"""Declared repair for the pinned upstream task-history reference defect.

Compile the verified upstream method with an in-place history trim. Optionally
compose the separately declared message-context and task-stack repairs. Preserve task modes,
limits, and default history continuity. A new function per subject also gives
each subject its own default list, retained across that subject's tasks.
The upstream checkout is never modified.
"""
from __future__ import annotations

import ast
import copy
import hashlib
from pathlib import Path


HISTORY_REPAIR_PROTOCOL = "mobileclaw.history_inplace_trim.v1"
PINNED_AGENT_SHA256 = "0955d1d4b539bc0230b24f826f99fed4aae86fdff5e708ec3bb6d8c6563316a4"


def repaired_execute_task(original, *, source_root, message_handoff=False, task_stack=False):
    source = Path(source_root).resolve() / "mobileclaw/agent.py"
    raw = source.read_bytes()
    if (hashlib.sha256(raw).hexdigest() != PINNED_AGENT_SHA256
            or Path(original.__code__.co_filename).resolve() != source
            or original.__qualname__ != "AutoAgent.execute_task"):
        raise ValueError("MobileClaw history repair requires the exact pinned upstream method")
    tree = ast.parse(raw, filename=str(source))
    owner = next(n for n in tree.body if isinstance(n, ast.ClassDef) and n.name == "AutoAgent")
    method = copy.deepcopy(next(n for n in owner.body
                               if isinstance(n, ast.FunctionDef) and n.name == "execute_task"))
    expected = ast.parse(
        "actions_and_results = actions_and_results[-self.actions_and_results_max_len:]"
    ).body[0]
    matches = [n for n in ast.walk(method) if isinstance(n, ast.Assign)
               and ast.dump(n) == ast.dump(expected)]
    if len(matches) != 1:
        raise ValueError("MobileClaw history repair no longer matches the pinned trimming statement")
    # Preserve the references held by AgentAPI and the current task stack.
    assignment = matches[0]
    assignment.targets[0] = ast.copy_location(
        ast.Subscript(value=ast.Name(id="actions_and_results", ctx=ast.Load()),
                      slice=ast.Slice(), ctx=ast.Store()), assignment.targets[0])
    composed_repairs = []
    if message_handoff:
        from .message_handoff import patch_message_context
        composed_repairs.append(patch_message_context(method))
    if task_stack:
        from .task_stack import patch_task_stack
        composed_repairs.append(patch_task_stack(method))
    module = ast.fix_missing_locations(ast.Module(body=[method], type_ignores=[]))
    namespace = dict(original.__globals__)
    exec(compile(module, str(source), "exec"), namespace)
    repaired = namespace["execute_task"]
    repaired.__qualname__ = original.__qualname__
    repaired.__module__ = original.__module__
    evidence = {
        "protocol": HISTORY_REPAIR_PROTOCOL,
        "upstream_agent_sha256": PINNED_AGENT_SHA256,
        "repair_source_sha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
        "repaired_method_ast_sha256": hashlib.sha256(ast.dump(module).encode()).hexdigest(),
        "change": "replace_history_slice_rebinding_with_inplace_slice_assignment",
        "history_limit": 100,
        "default_history_scope": "per_subject_retained_across_tasks",
        "upstream_checkout_modified": False,
    }
    if composed_repairs:
        evidence["composed_repairs"] = composed_repairs
    return repaired, evidence

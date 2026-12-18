from __future__ import annotations

import json
import re
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Mapping, Sequence

from .experiment import sha256_file
from .task_spec import TaskSpec


class ExecutionPlanError(ValueError):
    pass


@dataclass(frozen=True)
class RunAssignment:
    run_id: str
    task_id: str
    task_file: str
    serial: str
    repeat_index: int
    snapshot: str | None
    artifact_dir: str

    def to_dict(self) -> dict[str, Any]:
        return {
            "run_id": self.run_id,
            "task_id": self.task_id,
            "task_file": self.task_file,
            "serial": self.serial,
            "repeat_index": self.repeat_index,
            "snapshot": self.snapshot,
            "artifact_dir": self.artifact_dir,
        }


def build_execution_plan(
    task_files: Sequence[str | Path],
    serials: Sequence[str],
    *,
    repeats: int,
    artifact_root: str | Path,
    snapshot: str | None,
) -> dict[str, Any]:
    if not task_files:
        raise ExecutionPlanError("at least one task file is required")
    if not serials:
        raise ExecutionPlanError("at least one worker serial is required")
    if repeats <= 0 or repeats > 10_000:
        raise ExecutionPlanError("repeats must be in [1, 10000]")
    for serial in serials:
        if not re.fullmatch(r"[A-Za-z0-9._:-]+", serial):
            raise ExecutionPlanError(f"invalid worker serial: {serial}")
    if len(set(serials)) != len(serials):
        raise ExecutionPlanError("worker serials must be unique")
    if snapshot is not None and not re.fullmatch(r"[A-Za-z0-9._-]+", snapshot):
        raise ExecutionPlanError("snapshot name contains unsupported characters")
    tasks = [TaskSpec.load(path) for path in task_files]
    task_ids = [task.task_id for task in tasks]
    if len(task_ids) != len(set(task_ids)):
        raise ExecutionPlanError("task files contain duplicate task ids")
    root = Path(artifact_root).resolve()
    assignments: list[RunAssignment] = []
    for repeat_index in range(1, repeats + 1):
        for task_index, task in enumerate(tasks):
            # Rotate a task to another worker on each repeat. A flat global
            # sequence maps the same task to the same worker whenever the
            # task count is divisible by the worker count, silently weakening
            # cross-worker determinism checks.
            serial = serials[(task_index + repeat_index - 1) % len(serials)]
            run_id = f"{task.task_id}__r{repeat_index:04d}"
            assignments.append(
                RunAssignment(
                    run_id,
                    task.task_id,
                    str(task.source_path),
                    serial,
                    repeat_index,
                    snapshot,
                    str(root / run_id),
                )
            )
    return {
        "schema_version": 1,
        "plan_id": f"plan_{len(tasks)}tasks_{repeats}repeats_{len(serials)}workers",
        "task_count": len(tasks),
        "repeat_count": repeats,
        "worker_count": len(serials),
        "run_count": len(assignments),
        "workers": list(serials),
        "snapshot": snapshot,
        "assignments": [assignment.to_dict() for assignment in assignments],
    }


def load_execution_plan(path: str | Path) -> Mapping[str, Any]:
    source = Path(path)
    try:
        raw = json.loads(source.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise ExecutionPlanError(f"cannot load execution plan {source}: {exc}") from exc
    if not isinstance(raw, Mapping) or raw.get("schema_version") != 1:
        raise ExecutionPlanError("execution plan must be a schema_version 1 object")
    assignments = raw.get("assignments")
    if not isinstance(assignments, list) or not assignments:
        raise ExecutionPlanError("execution plan assignments must be a non-empty array")
    run_ids: set[str] = set()
    for index, assignment in enumerate(assignments):
        if not isinstance(assignment, Mapping):
            raise ExecutionPlanError(f"assignments[{index}] must be an object")
        for field in ("run_id", "task_id", "task_file", "serial", "artifact_dir"):
            if not isinstance(assignment.get(field), str) or not assignment[field]:
                raise ExecutionPlanError(f"assignments[{index}].{field} is invalid")
        run_id = str(assignment["run_id"])
        if run_id in run_ids:
            raise ExecutionPlanError(f"duplicate run_id: {run_id}")
        run_ids.add(run_id)
        task = TaskSpec.load(str(assignment["task_file"]))
        if task.task_id != assignment["task_id"]:
            raise ExecutionPlanError(
                f"assignments[{index}].task_id does not match task_file"
            )
        expected_task_hash = assignment.get("task_sha256")
        if expected_task_hash is not None:
            if not isinstance(expected_task_hash, str) or not expected_task_hash:
                raise ExecutionPlanError(
                    f"assignments[{index}].task_sha256 is invalid"
                )
            if sha256_file(task.source_path) != expected_task_hash:
                raise ExecutionPlanError(
                    f"assignments[{index}] frozen task hash mismatch"
                )
        expected_scenario_hash = assignment.get("scenario_sha256")
        if expected_scenario_hash is not None:
            if not isinstance(expected_scenario_hash, str) or not expected_scenario_hash:
                raise ExecutionPlanError(
                    f"assignments[{index}].scenario_sha256 is invalid"
                )
            if sha256_file(task.scenario_path) != expected_scenario_hash:
                raise ExecutionPlanError(
                    f"assignments[{index}] frozen scenario hash mismatch"
                )
    return raw

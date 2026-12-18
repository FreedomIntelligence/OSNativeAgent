from __future__ import annotations

import copy
import json
import re
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Mapping, Sequence

from .scenario_templates import ScenarioTemplate, ScenarioTemplateError, expand_parameter_matrix


class TaskSuiteError(ValueError):
    pass


@dataclass(frozen=True)
class TaskSuiteFamily:
    family_id: str
    template: ScenarioTemplate
    fixed: Mapping[str, Any]
    matrix: Mapping[str, Sequence[Any]]
    expected_cases: int

    def expand(self, *, max_cases: int) -> list[dict[str, Any]]:
        rows = expand_parameter_matrix(
            self.template,
            self.matrix,
            fixed=self.fixed,
            max_cases=max_cases,
        )
        if len(rows) != self.expected_cases:
            raise TaskSuiteError(
                f"suite family {self.family_id} expands to {len(rows)} cases; "
                f"expected {self.expected_cases}"
            )
        return rows


@dataclass(frozen=True)
class TaskSuite:
    suite_id: str
    description: str
    target_generated_cases: int
    families: tuple[TaskSuiteFamily, ...]
    source_path: Path

    @classmethod
    def load(cls, path: str | Path) -> TaskSuite:
        source_path = Path(path).resolve()
        try:
            raw = json.loads(source_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            raise TaskSuiteError(f"cannot load task suite {source_path}: {exc}") from exc
        if not isinstance(raw, Mapping) or raw.get("schema_version") != 1:
            raise TaskSuiteError("task suite root must be a schema_version 1 object")
        suite_id = raw.get("suite_id")
        description = raw.get("description", "")
        target = raw.get("target_generated_cases")
        families_raw = raw.get("families")
        if not isinstance(suite_id, str) or not re.fullmatch(
            r"[A-Za-z0-9][A-Za-z0-9._-]{0,159}", suite_id
        ):
            raise TaskSuiteError("suite_id is missing or unsafe")
        if not isinstance(description, str):
            raise TaskSuiteError("description must be a string")
        if isinstance(target, bool) or not isinstance(target, int) or target <= 0:
            raise TaskSuiteError("target_generated_cases must be a positive integer")
        if (
            isinstance(families_raw, (str, bytes))
            or not isinstance(families_raw, Sequence)
            or not families_raw
        ):
            raise TaskSuiteError("families must be a non-empty array")

        families: list[TaskSuiteFamily] = []
        family_ids: set[str] = set()
        for index, item in enumerate(families_raw):
            label = f"families[{index}]"
            if not isinstance(item, Mapping):
                raise TaskSuiteError(f"{label} must be an object")
            family_id = item.get("id")
            if not isinstance(family_id, str) or not re.fullmatch(
                r"[A-Za-z0-9][A-Za-z0-9._-]{0,159}", family_id
            ):
                raise TaskSuiteError(f"{label}.id is missing or unsafe")
            if family_id in family_ids:
                raise TaskSuiteError(f"duplicate suite family id: {family_id}")
            family_ids.add(family_id)
            template_value = item.get("template")
            if not isinstance(template_value, str) or not template_value:
                raise TaskSuiteError(f"{label}.template must be a non-empty string")
            template_path = (source_path.parent / template_value).resolve()
            benchmark_root = Path(__file__).resolve().parent
            if benchmark_root not in template_path.parents:
                raise TaskSuiteError(f"{label}.template escapes the benchmark package")
            fixed = item.get("fixed", {})
            matrix = item.get("matrix")
            expected_cases = item.get("expected_cases")
            if not isinstance(fixed, Mapping):
                raise TaskSuiteError(f"{label}.fixed must be an object")
            if not isinstance(matrix, Mapping) or not matrix:
                raise TaskSuiteError(f"{label}.matrix must be a non-empty object")
            normalized_matrix: dict[str, Sequence[Any]] = {}
            for name, values in matrix.items():
                if (
                    not isinstance(name, str)
                    or isinstance(values, (str, bytes))
                    or not isinstance(values, Sequence)
                    or not values
                ):
                    raise TaskSuiteError(f"{label}.matrix.{name} must be a non-empty array")
                normalized_matrix[name] = tuple(copy.deepcopy(list(values)))
            if (
                isinstance(expected_cases, bool)
                or not isinstance(expected_cases, int)
                or expected_cases <= 0
            ):
                raise TaskSuiteError(f"{label}.expected_cases must be a positive integer")
            try:
                template = ScenarioTemplate.load(template_path)
            except ScenarioTemplateError as exc:
                raise TaskSuiteError(f"{label}.template is invalid: {exc}") from exc
            families.append(
                TaskSuiteFamily(
                    family_id,
                    template,
                    copy.deepcopy(dict(fixed)),
                    normalized_matrix,
                    expected_cases,
                )
            )

        suite = cls(suite_id, description, target, tuple(families), source_path)
        suite.expand(max_cases=target)
        return suite

    def expand(
        self, *, max_cases: int = 10_000
    ) -> list[tuple[TaskSuiteFamily, dict[str, Any]]]:
        if self.target_generated_cases > max_cases:
            raise TaskSuiteError(
                f"suite targets {self.target_generated_cases} cases; maximum is {max_cases}"
            )
        expanded: list[tuple[TaskSuiteFamily, dict[str, Any]]] = []
        for family in self.families:
            remaining = max_cases - len(expanded)
            if remaining <= 0:
                raise TaskSuiteError(f"suite exceeds maximum of {max_cases} cases")
            expanded.extend((family, row) for row in family.expand(max_cases=remaining))
        if len(expanded) != self.target_generated_cases:
            raise TaskSuiteError(
                f"suite expands to {len(expanded)} cases; "
                f"target_generated_cases is {self.target_generated_cases}"
            )
        return expanded

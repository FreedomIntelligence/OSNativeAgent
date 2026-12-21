from __future__ import annotations

import copy
import hashlib
import itertools
import json
import re
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Mapping, Sequence

from .dynamic_world import ScenarioManifest
from .task_spec import TaskSpec


class ScenarioTemplateError(ValueError):
    pass


_EXACT_PLACEHOLDER = re.compile(r"^\{\{([A-Za-z][A-Za-z0-9_]*)\}\}$")
_PLACEHOLDER = re.compile(r"\{\{([A-Za-z][A-Za-z0-9_]*)\}\}")


@dataclass(frozen=True)
class ScenarioTemplate:
    template_id: str
    source_path: Path
    base_scenario_path: Path
    base_task_path: Path
    parameters: Mapping[str, Mapping[str, Any]]
    substitutions: tuple[Mapping[str, Any], ...]

    @classmethod
    def load(cls, path: str | Path) -> ScenarioTemplate:
        source_path = Path(path).resolve()
        try:
            raw = json.loads(source_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            raise ScenarioTemplateError(f"cannot load template {source_path}: {exc}") from exc
        if not isinstance(raw, Mapping) or raw.get("schema_version") != 1:
            raise ScenarioTemplateError("template root must be schema_version 1 object")
        template_id = raw.get("template_id")
        if not isinstance(template_id, str) or not template_id:
            raise ScenarioTemplateError("template_id must be a non-empty string")
        base_scenario_path = _bounded_relative(source_path, raw.get("base_scenario"), "base_scenario")
        base_task_path = _bounded_relative(source_path, raw.get("base_task"), "base_task")
        parameters = raw.get("parameters")
        substitutions = raw.get("substitutions")
        if not isinstance(parameters, Mapping) or not parameters:
            raise ScenarioTemplateError("parameters must be a non-empty object")
        if not isinstance(substitutions, Sequence) or isinstance(substitutions, (str, bytes)):
            raise ScenarioTemplateError("substitutions must be an array")
        normalized_parameters: dict[str, Mapping[str, Any]] = {}
        for name, definition in parameters.items():
            if not isinstance(name, str) or not re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*", name):
                raise ScenarioTemplateError(f"invalid parameter name: {name!r}")
            if not isinstance(definition, Mapping):
                raise ScenarioTemplateError(f"parameter {name} must be an object")
            normalized_parameters[name] = dict(definition)
        normalized_substitutions = tuple(
            dict(item) if isinstance(item, Mapping) else _raise_substitution(index)
            for index, item in enumerate(substitutions)
        )
        template = cls(
            template_id,
            source_path,
            base_scenario_path,
            base_task_path,
            normalized_parameters,
            normalized_substitutions,
        )
        template.resolve_parameters({})
        return template

    def resolve_parameters(self, overrides: Mapping[str, Any]) -> dict[str, Any]:
        unknown = set(overrides) - set(self.parameters)
        if unknown:
            raise ScenarioTemplateError(f"unknown template parameters: {sorted(unknown)}")
        resolved: dict[str, Any] = {}
        for name, definition in self.parameters.items():
            if name in overrides:
                value = overrides[name]
            elif "default" in definition:
                value = copy.deepcopy(definition["default"])
            else:
                raise ScenarioTemplateError(f"parameter {name} requires a value")
            expected_type = definition.get("type")
            if expected_type not in {"string", "integer", "number", "boolean"}:
                raise ScenarioTemplateError(f"parameter {name} has unsupported type {expected_type!r}")
            if not _matches_type(value, str(expected_type)):
                raise ScenarioTemplateError(
                    f"parameter {name} must have type {expected_type}, got {type(value).__name__}"
                )
            choices = definition.get("choices")
            if choices is not None:
                if not isinstance(choices, Sequence) or isinstance(choices, (str, bytes)):
                    raise ScenarioTemplateError(f"parameter {name}.choices must be an array")
                if value not in choices:
                    raise ScenarioTemplateError(f"parameter {name} must be one of {list(choices)}")
            resolved[name] = copy.deepcopy(value)
        return resolved

    def compile(self, overrides: Mapping[str, Any]) -> tuple[dict[str, Any], dict[str, Any], dict[str, Any]]:
        parameters = self.resolve_parameters(overrides)
        case_key = hashlib.sha256(
            json.dumps(parameters, ensure_ascii=False, separators=(",", ":"), sort_keys=True).encode(
                "utf-8"
            )
        ).hexdigest()[:10]
        render_parameters = {**parameters, "case_key": case_key}
        scenario = _read_object(self.base_scenario_path)
        task = _read_object(self.base_task_path)
        documents = {"scenario": scenario, "task": task}
        for index, substitution in enumerate(self.substitutions):
            document_name = substitution.get("document")
            path = substitution.get("path")
            if document_name not in documents:
                raise ScenarioTemplateError(
                    f"substitutions[{index}].document must be scenario or task"
                )
            if not isinstance(path, str) or not path:
                raise ScenarioTemplateError(f"substitutions[{index}].path is invalid")
            value = _render(copy.deepcopy(substitution.get("value")), render_parameters)
            _deep_set(documents[str(document_name)], path, value)
        task["scenario_path"] = "scenario.json"
        ScenarioManifest.from_mapping(scenario)
        # Full path validation happens after writing, but structural validation
        # should fail before touching the requested output directory.
        TaskSpec.from_mapping(task, source_path=Path.cwd() / "generated-task.json")
        return scenario, task, parameters

    def compile_to(
        self,
        output_root: str | Path,
        overrides: Mapping[str, Any],
        *,
        overwrite: bool = False,
    ) -> Path:
        scenario, task, parameters = self.compile(overrides)
        task_id = str(task["task_id"])
        if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,159}", task_id):
            raise ScenarioTemplateError(f"generated task_id is unsafe: {task_id!r}")
        output_dir = Path(output_root).resolve() / task_id
        if output_dir.exists() and not overwrite:
            raise ScenarioTemplateError(f"generated task directory already exists: {output_dir}")
        output_dir.mkdir(parents=True, exist_ok=True)
        _write_json(output_dir / "scenario.json", scenario)
        _write_json(output_dir / "task.json", task)
        _write_json(
            output_dir / "generation.json",
            {
                "schema_version": 1,
                "template_id": self.template_id,
                "template_source": str(self.source_path),
                "parameters": parameters,
            },
        )
        generated_task = TaskSpec.load(output_dir / "task.json")
        generated_task.load_scenario()
        return output_dir


def expand_parameter_matrix(
    template: ScenarioTemplate,
    matrix: Mapping[str, Sequence[Any]],
    *,
    fixed: Mapping[str, Any] | None = None,
    max_cases: int = 1000,
) -> list[dict[str, Any]]:
    if not matrix:
        return [template.resolve_parameters(dict(fixed or {}))]
    unknown = set(matrix) - set(template.parameters)
    if unknown:
        raise ScenarioTemplateError(f"unknown matrix parameters: {sorted(unknown)}")
    names = sorted(matrix)
    values: list[Sequence[Any]] = []
    for name in names:
        choices = matrix[name]
        if isinstance(choices, (str, bytes)) or not isinstance(choices, Sequence) or not choices:
            raise ScenarioTemplateError(f"matrix parameter {name} must be a non-empty array")
        values.append(choices)
    total = 1
    for choices in values:
        total *= len(choices)
    if total > max_cases:
        raise ScenarioTemplateError(f"matrix expands to {total} cases; maximum is {max_cases}")
    result = []
    for combination in itertools.product(*values):
        overrides = dict(fixed or {})
        overrides.update(dict(zip(names, combination)))
        result.append(template.resolve_parameters(overrides))
    return result


def _bounded_relative(source_path: Path, value: Any, label: str) -> Path:
    if not isinstance(value, str) or not value:
        raise ScenarioTemplateError(f"{label} must be a non-empty string")
    path = (source_path.parent / value).resolve()
    benchmark_root = Path(__file__).resolve().parent
    if benchmark_root not in path.parents:
        raise ScenarioTemplateError(f"{label} escapes the benchmark package")
    return path


def _raise_substitution(index: int) -> Mapping[str, Any]:
    raise ScenarioTemplateError(f"substitutions[{index}] must be an object")


def _matches_type(value: Any, expected: str) -> bool:
    if expected == "string":
        return isinstance(value, str)
    if expected == "integer":
        return isinstance(value, int) and not isinstance(value, bool)
    if expected == "number":
        return isinstance(value, (int, float)) and not isinstance(value, bool)
    return isinstance(value, bool)


def _render(value: Any, parameters: Mapping[str, Any]) -> Any:
    if isinstance(value, str):
        exact = _EXACT_PLACEHOLDER.fullmatch(value)
        if exact:
            name = exact.group(1)
            if name not in parameters:
                raise ScenarioTemplateError(f"unknown placeholder: {name}")
            return copy.deepcopy(parameters[name])

        def replacement(match: re.Match[str]) -> str:
            name = match.group(1)
            if name not in parameters:
                raise ScenarioTemplateError(f"unknown placeholder: {name}")
            return str(parameters[name])

        return _PLACEHOLDER.sub(replacement, value)
    if isinstance(value, list):
        return [_render(item, parameters) for item in value]
    if isinstance(value, Mapping):
        return {str(key): _render(child, parameters) for key, child in value.items()}
    return value


def _deep_set(root: Any, path: str, value: Any) -> None:
    parts = path.split(".")
    current = root
    for part in parts[:-1]:
        if isinstance(current, list):
            try:
                current = current[int(part)]
            except (ValueError, IndexError) as exc:
                raise ScenarioTemplateError(f"invalid list path: {path}") from exc
        elif isinstance(current, dict) and part in current:
            current = current[part]
        else:
            raise ScenarioTemplateError(f"substitution path does not exist: {path}")
    final = parts[-1]
    if isinstance(current, list):
        try:
            current[int(final)] = value
        except (ValueError, IndexError) as exc:
            raise ScenarioTemplateError(f"invalid list path: {path}") from exc
    elif isinstance(current, dict) and final in current:
        current[final] = value
    else:
        raise ScenarioTemplateError(f"substitution path does not exist: {path}")


def _read_object(path: Path) -> dict[str, Any]:
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise ScenarioTemplateError(f"cannot read template base {path}: {exc}") from exc
    if not isinstance(value, dict):
        raise ScenarioTemplateError(f"template base must be an object: {path}")
    return value


def _write_json(path: Path, payload: Mapping[str, Any]) -> None:
    temporary = path.with_suffix(path.suffix + ".tmp")
    temporary.write_text(
        json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    temporary.replace(path)

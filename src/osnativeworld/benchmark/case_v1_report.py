from __future__ import annotations

import copy
import json
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any, Mapping

from .case_v1 import CaseV1, CaseV1Result, InjectStep


MAIN_RESULTS = frozenset(
    {
        "passed",
        "agent_checkpoint_failed",
        "outcome_failed",
        "environment_invalid",
    }
)
EXPECTED_RESPONSES = frozenset({"ignore", "inform", "ask", "act"})
ACTUAL_RESPONSES = frozenset({"silent", "inform", "ask", "act"})
TRACE_METADATA_FIELDS = frozenset(
    {"agent", "model", "backend", "caller", "evidence"}
)


class CaseV1ReportError(ValueError):
    """Raised when evaluator diagnostics cannot form a valid report."""


def response_policy_diagnostic(expected: str, actual: str) -> str | None:
    """Classify one response mismatch without changing the case result."""

    if not isinstance(expected, str) or expected not in EXPECTED_RESPONSES:
        raise CaseV1ReportError(f"unsupported expected response: {expected}")
    if not isinstance(actual, str) or actual not in ACTUAL_RESPONSES:
        raise CaseV1ReportError(f"unsupported actual response: {actual}")
    if expected == "ignore":
        return None if actual == "silent" else "unnecessary_interruption"
    if actual == "silent":
        return "missed_response"
    if actual != expected:
        return "wrong_intervention"
    return None


def _nonnegative_integer(value: Any, label: str) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or value < 0:
        raise CaseV1ReportError(f"{label} must be a non-negative integer")
    return value


@dataclass(frozen=True)
class SessionDiagnostics:
    token_usage: Mapping[str, Any]
    elapsed_ms: int
    tool_counts: Mapping[str, Any]
    tool_surface: Mapping[str, Any]

    @classmethod
    def load(cls, path: str | Path) -> "SessionDiagnostics":
        source = Path(path)
        try:
            raw = json.loads(source.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            raise CaseV1ReportError(f"cannot load session metrics: {exc}") from exc
        if not isinstance(raw, Mapping):
            raise CaseV1ReportError("session metrics must be an object")

        token_usage = raw.get("token_usage")
        if not isinstance(token_usage, Mapping):
            raise CaseV1ReportError("session metrics token_usage must be an object")
        if "available" in token_usage and not isinstance(
            token_usage["available"], bool
        ):
            raise CaseV1ReportError("token_usage.available must be a boolean")
        for key in (
            "input_tokens",
            "output_tokens",
            "cache_read_tokens",
            "cache_write_tokens",
            "total_tokens",
        ):
            value = token_usage.get(key)
            if value is not None:
                _nonnegative_integer(value, f"token_usage.{key}")

        count_names = (
            "tool_calls",
            "tool_results",
            "successful_tool_results",
            "unsuccessful_tool_results",
            "tool_use_rounds",
        )
        counts = {
            name: _nonnegative_integer(raw.get(name), name) for name in count_names
        }
        calls_by_name = raw.get("tool_calls_by_name")
        if not isinstance(calls_by_name, Mapping) or not all(
            isinstance(name, str)
            and bool(name)
            and not isinstance(value, bool)
            and isinstance(value, int)
            and value >= 0
            for name, value in calls_by_name.items()
        ):
            raise CaseV1ReportError(
                "tool_calls_by_name must map names to non-negative integers"
            )
        counts["tool_calls_by_name"] = copy.deepcopy(dict(calls_by_name))
        raw_surface = raw.get("tool_surface")
        if raw_surface is None:
            tool_surface: Mapping[str, Any] = {"available": False}
        elif not isinstance(raw_surface, Mapping):
            raise CaseV1ReportError("tool_surface must be an object")
        else:
            snapshot_count = _nonnegative_integer(
                raw_surface.get("snapshot_count"), "tool_surface.snapshot_count"
            )
            for name in ("first", "latest"):
                value = raw_surface.get(name)
                if value is not None:
                    if not isinstance(value, Mapping):
                        raise CaseV1ReportError(f"tool_surface.{name} must be an object or null")
                    _nonnegative_integer(value.get("total"), f"tool_surface.{name}.total")
                    app = _nonnegative_integer(value.get("app"), f"tool_surface.{name}.app")
                    if app > int(value["total"]):
                        raise CaseV1ReportError(f"tool_surface.{name}.app exceeds total")
            for name in ("min_total", "max_total", "min_app", "max_app"):
                value = raw_surface.get(name)
                if value is not None:
                    _nonnegative_integer(value, f"tool_surface.{name}")
            if snapshot_count == 0 and any(
                raw_surface.get(name) is not None
                for name in ("first", "latest", "min_total", "max_total", "min_app", "max_app")
            ):
                raise CaseV1ReportError("empty tool_surface cannot contain observations")
            tool_surface = copy.deepcopy(dict(raw_surface))
        return cls(
            token_usage=copy.deepcopy(dict(token_usage)),
            elapsed_ms=_nonnegative_integer(raw.get("elapsed_ms"), "elapsed_ms"),
            tool_counts=counts,
            tool_surface=tool_surface,
        )

    def to_dict(self) -> dict[str, Any]:
        return {
            "token_usage": copy.deepcopy(dict(self.token_usage)),
            "elapsed_ms": self.elapsed_ms,
            "tool_counts": copy.deepcopy(dict(self.tool_counts)),
            "tool_surface": copy.deepcopy(dict(self.tool_surface)),
        }


@dataclass(frozen=True)
class StageResponseDiagnostic:
    step_id: str
    relevance: str
    expected: str
    actual: str
    diagnostic: str | None


@dataclass(frozen=True)
class CaseV1Report:
    case_id: str
    result: str
    execution: CaseV1Result
    stage_responses: tuple[StageResponseDiagnostic, ...]
    session: SessionDiagnostics | None
    trace_metadata: Mapping[str, Any]

    def to_dict(self) -> dict[str, Any]:
        return {
            "schema_version": 1,
            "case_id": self.case_id,
            "result": self.result,
            "diagnostics": {
                "execution": asdict(self.execution),
                "stage_responses": [asdict(item) for item in self.stage_responses],
                "session": self.session.to_dict() if self.session else None,
                "trace_metadata": copy.deepcopy(dict(self.trace_metadata)),
            },
        }


def _trace_metadata(raw: Mapping[str, Any] | None) -> Mapping[str, Any]:
    if raw is None:
        return {}
    if not isinstance(raw, Mapping):
        raise CaseV1ReportError("trace_metadata must be an object")
    unexpected = set(raw) - TRACE_METADATA_FIELDS
    if unexpected:
        raise CaseV1ReportError(
            f"unsupported trace metadata fields: {sorted(unexpected)}"
        )
    copied = copy.deepcopy(dict(raw))
    try:
        json.dumps(copied, ensure_ascii=False)
    except (TypeError, ValueError) as exc:
        raise CaseV1ReportError("trace_metadata must be JSON-serializable") from exc
    return copied


def build_case_v1_report(
    case: CaseV1,
    execution: CaseV1Result,
    *,
    actual_responses: Mapping[str, str] | None = None,
    session_metrics_path: str | Path | None = None,
    trace_metadata: Mapping[str, Any] | None = None,
) -> CaseV1Report:
    """Build one route-neutral report from a completed Case V1 execution."""

    if execution.case_id != case.case_id:
        raise CaseV1ReportError("case and execution case_id must match")
    if execution.status not in MAIN_RESULTS:
        raise CaseV1ReportError(f"unsupported main result: {execution.status}")

    step_status = {item.step_id: item.status for item in execution.step_results}
    policy_steps = {
        step.step_id: step
        for step in case.steps
        if isinstance(step, InjectStep)
        and step.evaluator.get("expected_response") is not None
        and step_status.get(step.step_id) == "passed"
    }
    actual = dict(actual_responses or {})
    missing = set(policy_steps) - set(actual)
    unexpected = set(actual) - set(policy_steps)
    if missing:
        raise CaseV1ReportError(
            f"missing actual responses for steps: {sorted(missing)}"
        )
    if unexpected:
        raise CaseV1ReportError(
            f"actual responses reference unscored steps: {sorted(unexpected)}"
        )

    stages = []
    for step_id, step in policy_steps.items():
        expected = step.evaluator["expected_response"]
        observed = actual[step_id]
        stages.append(
            StageResponseDiagnostic(
                step_id=step_id,
                relevance=step.evaluator["relevance"],
                expected=expected,
                actual=observed,
                diagnostic=response_policy_diagnostic(expected, observed),
            )
        )

    session = (
        SessionDiagnostics.load(session_metrics_path)
        if session_metrics_path is not None
        else None
    )
    return CaseV1Report(
        case_id=case.case_id,
        result=execution.status,
        execution=execution,
        stage_responses=tuple(stages),
        session=session,
        trace_metadata=_trace_metadata(trace_metadata),
    )

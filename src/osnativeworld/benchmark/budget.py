from __future__ import annotations

import json
import math
import threading
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Mapping, Sequence

from .experiment import write_json_atomic


BUDGET_LEDGER_PROTOCOL = "osnativeworld.episode_budget.v1"
GUI_ACTION_TOOL_NAMES = frozenset({
    "os_app_open",
    "os_open_intent_surface",
    "os_file_open_picker",
    "os_file_manager_open",
    "os_clock_open",
    "os_clock_set_alarm",
    "os_clock_set_timer",
    "gui_notification_shade_open",
    "gui_notification_shade_scroll",
    "gui_notification_shade_close",
})


class EpisodeBudgetExceeded(RuntimeError):
    pass


def summarize_model_usage(records: Sequence[Mapping[str, Any]]) -> dict[str, Any]:
    """Sum reported response usage without treating an absent field as zero.

    Chat-compatible cached tokens are a subset of input, not an extra charge.
    Known partial sums remain diagnostic; only fully observed fields are totals.
    """
    rows = [row for row in records if row.get("event_type") == "model_response"]
    fields = ("input_tokens", "output_tokens", "cache_read_tokens")
    sums = dict.fromkeys(fields, 0)
    counts = dict.fromkeys(fields, 0)
    for row in rows:
        data = row.get("data", row)
        usage = data.get("usage") if isinstance(data, Mapping) else None
        usage = usage if isinstance(usage, Mapping) else {}
        details = usage.get("prompt_tokens_details") or usage.get("input_tokens_details")
        values = {
            "input_tokens": usage.get("prompt_tokens", usage.get("input_tokens")),
            "output_tokens": usage.get("completion_tokens", usage.get("output_tokens")),
            "cache_read_tokens": details.get("cached_tokens") if isinstance(details, Mapping) else None,
        }
        for key, value in values.items():
            if isinstance(value, int) and not isinstance(value, bool) and value >= 0:
                sums[key] += value
                counts[key] += 1
    result = {key: sums[key] if counts[key] == len(rows) else None for key in fields}
    result["total_tokens"] = (
        result["input_tokens"] + result["output_tokens"]
        if result["input_tokens"] is not None and result["output_tokens"] is not None else None
    )
    result["token_usage_coverage"] = {
        "model_responses": len(rows), "reported_calls": counts, "known_sums": sums,
        "complete": {key: counts[key] == len(rows) for key in fields},
        "scope": "completed_model_responses",
    }
    return result


class EpisodeBudgetLedger:
    """Durable, treatment-neutral accounting across every activation/poll."""

    def __init__(
        self,
        path: str | Path,
        *,
        system: str,
        limits: Mapping[str, Any],
        clock: Any = time.monotonic,
        resume_existing: bool = False,
    ) -> None:
        self.path = Path(path)
        self.system = str(system)
        self.limits = dict(limits)
        if self.limits.get("max_estimated_cost_usd") is not None:
            for key in ("max_estimated_cost_usd", "cost_input_usd_per_million", "cost_output_usd_per_million"):
                value = self.limits.get(key)
                if isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(value) or value <= 0:
                    raise ValueError("invalid_cost_budget_limit:" + key)
        self._clock = clock
        self._lock = threading.RLock()
        now = float(clock())
        if resume_existing and self.path.exists():
            existing = load_budget_ledger(self.path)
            if existing is None:
                raise ValueError("invalid_existing_episode_budget_ledger")
            if existing.get("system") != self.system:
                raise ValueError("episode_budget_system_mismatch")
            if existing.get("limits") != self.limits:
                raise ValueError("episode_budget_limits_mismatch")
            previous_wall = existing.get("wall_time_seconds", 0.0)
            if (
                isinstance(previous_wall, bool)
                or not isinstance(previous_wall, (int, float))
                or previous_wall < 0
            ):
                raise ValueError("invalid_existing_episode_budget_wall_time")
            self._started_monotonic = now - float(previous_wall)
            self._state = json.loads(json.dumps(existing))
            self._state["finished_at"] = None
            self._state["resume_count"] = int(
                self._state.get("resume_count", 0)
            ) + 1
            self._write()
            return
        self._started_monotonic = now
        self._state: dict[str, Any] = {
            "protocol": BUDGET_LEDGER_PROTOCOL,
            "system": self.system,
            "limits": dict(self.limits),
            "counters": {
                "activations": 0,
                "polls": 0,
                "model_calls": 0,
                "input_tokens": 0,
                "output_tokens": 0,
                "total_tokens": 0,
                "tool_calls": 0,
                "automatic_observations": 0,
                "gui_actions": 0,
            },
            "activation_ids": [],
            "started_at": datetime.now(timezone.utc).isoformat(),
            "finished_at": None,
            "wall_time_seconds": 0.0,
            "exhausted": False,
            "exhausted_reason": None,
            "resume_count": 0,
            "token_counter_semantics": "known_usage_lower_bounds; use report token_usage_coverage for complete totals",
        }
        self._write()

    def _write(self) -> None:
        self._state["wall_time_seconds"] = round(
            max(0.0, float(self._clock()) - self._started_monotonic),
            3,
        )
        write_json_atomic(self.path, self._state)

    def _limit(self, name: str) -> int | float | None:
        value = self.limits.get(name)
        if value is None:
            return None
        if isinstance(value, bool) or not isinstance(value, (int, float)):
            raise ValueError(f"invalid_episode_budget_limit:{name}")
        return value

    def _exhaust(self, reason: str) -> None:
        self._state["exhausted"] = True
        self._state["exhausted_reason"] = reason
        self._write()
        raise EpisodeBudgetExceeded(reason)

    def _raise_if_exhausted(self) -> None:
        if self._state.get("exhausted") is True:
            raise EpisodeBudgetExceeded(
                str(self._state.get("exhausted_reason") or "episode_budget_exhausted")
            )

    def record_activation(self, activation_id: str) -> None:
        with self._lock:
            self._raise_if_exhausted()
            ids = self._state["activation_ids"]
            if activation_id not in ids:
                ids.append(activation_id)
                self._state["counters"]["activations"] += 1
            self._write()

    def record_poll(self) -> int:
        with self._lock:
            self._raise_if_exhausted()
            self._state["counters"]["polls"] += 1
            count = int(self._state["counters"]["polls"])
            max_polls = self._limit("max_polls")
            if max_polls is not None and count > max_polls:
                self._exhaust("episode_budget_max_polls_exceeded")
            self._write()
            return count

    def begin_model_call(self) -> int:
        with self._lock:
            self._raise_if_exhausted()
            cost_limit = self._limit("max_estimated_cost_usd")
            if cost_limit is not None:
                if self._state.get("cost_usage_missing"):
                    self._exhaust("episode_budget_cost_usage_missing")
                if self._state.get("estimated_uncached_cost_usd", 0.0) >= cost_limit:
                    self._exhaust("episode_budget_estimated_cost_exceeded")
            wall_limit = self._limit("max_wall_time_seconds")
            elapsed = float(self._clock()) - self._started_monotonic
            if wall_limit is not None and elapsed >= wall_limit:
                self._exhaust("episode_budget_wall_time_exceeded")
            next_count = int(self._state["counters"]["model_calls"]) + 1
            max_calls = self._limit("max_model_calls")
            if max_calls is not None and next_count > max_calls:
                self._exhaust("episode_budget_model_calls_exceeded")
            self._state["counters"]["model_calls"] = next_count
            self._write()
            return next_count

    def record_model_usage(self, usage: Mapping[str, Any] | None) -> None:
        if self._limit("max_estimated_cost_usd") is not None:
            fields = [usage.get(a, usage.get(b)) if isinstance(usage, Mapping) else None
                      for a, b in (("prompt_tokens", "input_tokens"), ("completion_tokens", "output_tokens"))]
            with self._lock:
                if any(type(value) is not int or value < 0 for value in fields):
                    self._state["cost_usage_missing"] = True
                    # A failed request can leave an upstream policy's history
                    # unfinished, so it may never reach begin_model_call again.
                    # Stop this episode now, while letting the caller record
                    # the original transport error before it unwinds.
                    self._state["exhausted"] = True
                    self._state["exhausted_reason"] = "episode_budget_cost_usage_missing"
                else:
                    inp, out = fields
                    long = inp > self.limits.get("cost_long_context_threshold", float("inf"))
                    cost = (inp * self.limits["cost_input_usd_per_million"] * (2 if long else 1)
                            + out * self.limits["cost_output_usd_per_million"] * (1.5 if long else 1)) / 1_000_000
                    self._state["estimated_uncached_cost_usd"] = self._state.get("estimated_uncached_cost_usd", 0.0) + cost
                self._state["cost_estimate_basis"] = "registered list rates, no cache discount; completed responses only; stop before next request; not a provider invoice"
                self._write()
        if not isinstance(usage, Mapping):
            return

        def integer(*names: str) -> int:
            for name in names:
                value = usage.get(name)
                if isinstance(value, int) and not isinstance(value, bool) and value >= 0:
                    return value
            return 0

        input_tokens = integer("prompt_tokens", "input_tokens")
        output_tokens = integer("completion_tokens", "output_tokens")
        total_tokens = integer("total_tokens") or input_tokens + output_tokens
        with self._lock:
            counters = self._state["counters"]
            counters["input_tokens"] += input_tokens
            counters["output_tokens"] += output_tokens
            counters["total_tokens"] += total_tokens
            self._write()

    def record_tool_calls(
        self,
        names: Sequence[str],
        *,
        automatic: bool = False,
    ) -> None:
        normalized = tuple(str(name) for name in names if str(name))
        if not normalized:
            return
        with self._lock:
            self._raise_if_exhausted()
            counters = self._state["counters"]
            counters["tool_calls"] += len(normalized)
            if automatic:
                counters["automatic_observations"] += len(normalized)
            counters["gui_actions"] += sum(
                name.startswith("os_gui_") or name in GUI_ACTION_TOOL_NAMES
                for name in normalized
            )
            max_tools = self._limit("max_tool_calls")
            if max_tools is not None and counters["tool_calls"] > max_tools:
                self._exhaust("episode_budget_tool_calls_exceeded")
            max_gui = self._limit("max_gui_actions")
            if max_gui is not None and counters["gui_actions"] > max_gui:
                self._exhaust("episode_budget_gui_actions_exceeded")
            self._write()

    def finish(self) -> dict[str, Any]:
        with self._lock:
            self._state["finished_at"] = datetime.now(timezone.utc).isoformat()
            self._write()
            return json.loads(json.dumps(self._state))

    def snapshot(self) -> dict[str, Any]:
        with self._lock:
            self._write()
            return json.loads(json.dumps(self._state))


def load_budget_ledger(path: str | Path) -> dict[str, Any] | None:
    try:
        raw = json.loads(Path(path).read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return None
    if not isinstance(raw, Mapping) or raw.get("protocol") != BUDGET_LEDGER_PROTOCOL:
        return None
    return dict(raw)

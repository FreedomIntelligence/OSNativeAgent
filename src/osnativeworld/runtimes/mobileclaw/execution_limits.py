"""Host-side MobileClaw execution limits; no planner or task-state changes."""
from __future__ import annotations

import math

from osnativeworld.benchmark.budget import EpisodeBudgetLedger


EXECUTION_LIMITS_PROTOCOL = "mobileclaw.execution_limits.v8"
TOKEN_ACCOUNTING_POLICY = "mobileclaw.request_model_pricing_unknown_record_only.v1"
EMPTY_RESPONSE_BILLING_POLICY = "mobileclaw.empty_response_zero_estimate.v1"
TIMEOUT_BILLING_POLICY = "mobileclaw.timeout_unknown_cost_retry.v1"
DEFAULT_MAX_MODEL_CALLS = 500
DEFAULT_MAX_MODEL_CALLS_PER_ACTIVATION = 50
DEFAULT_MAX_MAIN_CALLS_PER_ACTIVATION = 12
MAX_GUI_SUBTASK_STEPS = 6
DEFAULT_MAX_COST_USD = None
WISEWK_BILLING_POLICY = "separate_prepaid_actions.v1"


class ActivationBudgetExceeded(BaseException):
    """Unwind this activation, including upstream tool-error/retry handlers.

    This control signal deliberately bypasses ``except Exception`` in the
    pinned planner, GUI worker and conclusion code. It is caught at the host
    activation boundary; it does not cancel transport or exhaust the episode.
    """


class ActivationModelRetryExhausted(BaseException):
    """Yield after bounded model-service retries, without a paid conclusion."""


class ActivationEmptyResponseExhausted(ActivationModelRetryExhausted):
    """End this activation after bounded empty-response retries, without summary."""


class ActivationTimeoutRetriesExhausted(ActivationModelRetryExhausted):
    """End this activation after timeout retries; later public input may resume."""


def positive_cost_limit(value):
    if isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(value) or value <= 0:
        raise ValueError("MobileClaw cost limit must be a finite positive number")
    return float(value)


def parse_cost_limit(value):
    """The CLI uses an explicit, JSON-safe 'none' for record-only accounting."""
    return None if value.strip().lower() == "none" else positive_cost_limit(float(value))


def model_cost_rates(model):
    """Explicit admission: never price an unknown model as GPT-5.4.

    Public list prices checked 2026-09-22. No cache discount is assumed.
    Terra's input bound includes its possible 1.25x cache-write charge.
    """
    name = model.lower().rsplit("/", 1)[-1]
    if name in {"gpt-5.4", "gpt-5.4-2026-03-05"}:
        return (2.5, 15.0)
    if name in {"gpt-5.4-mini", "gpt-5.4-mini-2026-03-17"}:
        return (0.75, 4.5)
    if name == "gpt-5.6-terra":
        return (2.5, 12.0)
    if name == "gemini-3.5-flash":
        return (0.75, 4.5)
    raise ValueError("Unregistered MobileClaw cost model: " + model)


def positive_call_limit(value):
    if type(value) is not int or value < 1:
        raise ValueError("MobileClaw model call limits must be positive integers")
    return value


class MobileClawExecutionBudget(EpisodeBudgetLedger):
    """Shared call accounting with a local activation cap and sticky scene caps.

    Uses the common ledger's lock, durable counters and exhaustion protocol.
    New activations receive a fresh local allowance. They cannot reset total
    calls, costs, or an exhausted episode.
    """

    def __init__(self, path, *, max_model_calls=DEFAULT_MAX_MODEL_CALLS,
                 max_model_calls_per_activation=DEFAULT_MAX_MODEL_CALLS_PER_ACTIVATION,
                 max_main_calls_per_activation=DEFAULT_MAX_MAIN_CALLS_PER_ACTIVATION,
                 max_cost_usd=DEFAULT_MAX_COST_USD,
                 wisewk_billing_policy=WISEWK_BILLING_POLICY):
        if wisewk_billing_policy not in {WISEWK_BILLING_POLICY, "require_verified"}:
            raise ValueError("Unknown Wisewk billing policy")
        self.wisewk_billing_policy = wisewk_billing_policy
        super().__init__(path, system="mobileclaw_native", limits={
            "max_model_calls": positive_call_limit(max_model_calls),
            "max_model_calls_per_activation": positive_call_limit(max_model_calls_per_activation),
            "max_main_calls_per_activation": positive_call_limit(max_main_calls_per_activation),
            "max_cost_usd": None if max_cost_usd is None else positive_cost_limit(max_cost_usd),
        })
        self._state["execution_limits_protocol"] = EXECUTION_LIMITS_PROTOCOL
        self._state["active_activation_id"] = "initialization"
        self._state["activation_model_calls"] = {"initialization": 0}
        self._state["activation_main_model_calls"] = {"initialization": 0}
        self._state["limited_activations"] = []
        self._state["activation_limit_reasons"] = {}
        self._state["cost"] = {"estimated_upper_usd": 0.0, "by_component": {},
            "unknown_attempts": [], "attempt_ids": [], "assumed_zero_empty_attempts": [],
            "unknown_timeout_attempts": [], "estimate_complete": True,
            "accounting_policy": TOKEN_ACCOUNTING_POLICY,
            "response_model_differences": [],
            "timeout_policy": TIMEOUT_BILLING_POLICY,
            "empty_response_policy": EMPTY_RESPONSE_BILLING_POLICY,
            "basis": "reported token-service usage including parse retries and simulated user, priced by the requested model; response model names recorded without affecting admission; no cache discounts; unmetered empty subject replies estimated as zero by user policy; other missing usage recorded as unknown without stopping, so estimate is not an upper bound on total charges; Wisewk excluded; not an invoice",
            "stop_enabled": max_cost_usd is not None,
            "enforcement": ("before next HTTP attempt; in-flight usage may cross threshold"
                            if max_cost_usd is not None else "record_only; no dollar stop")}
        self._state["cost"]["scope"] = "known reported usage priced by requested token model, including simulated user; unknown usage recorded without blocking; Wisewk prepaid actions excluded"
        self._state["wisewk_billing_policy"] = wisewk_billing_policy
        self._state["external_service_usage"] = {}
        self._write()

    def raise_if_cost_limit_reached(self):
        with self._lock:
            self._raise_if_exhausted()
            # Keep the explicitly selected legacy Wisewk policy independent.
            # Token-service accounting gaps never stop the current GPT route.
            if (self.wisewk_billing_policy == "require_verified"
                    and self._state["cost"]["unknown_attempts"]
                    and self._state["external_service_usage"].get("wisewk", {}).get("http_attempts")):
                self._exhaust("episode_budget_cost_usage_unknown")
            limit = self.limits["max_cost_usd"]
            if limit is not None and self._state["cost"]["estimated_upper_usd"] >= limit:
                self._exhaust("episode_budget_cost_usd_exceeded")

    def record_http_attempt(self, component, event):
        """Count even a 200 response whose content the upstream parser rejects.

        Rejections without usage (e.g. 429) retain the approved retry policy.
        The user explicitly excludes confirmed empty subject responses with no
        usage from the estimate. Timeout charges remain unknown without blocking
        retries. Other unmetered responses and ambiguous disconnects are also
        recorded without blocking the approved bounded transport retry policy.
        """
        if event["phase"] != "finished":
            return
        with self._lock:
            cost = self._state["cost"]
            identity = component + ":" + event["attempt_id"]
            if identity in cost["attempt_ids"]:
                return
            cost["attempt_ids"].append(identity)
            if event.get("billing_provider") == "wisewk":
                # The public price page does not define request -> billed action
                # conversion. Keep requests, reported tokens and monetary usage
                # separate. Never treat an opaque GUI service as free, or price
                # its alias/returned backend using another provider's token rate.
                external = self._state["external_service_usage"].setdefault("wisewk", {
                    "http_attempts": 0, "billed_actions": None, "cost_usd": None,
                    "billing_status": "unverified_action_meter",
                    "policy": self.wisewk_billing_policy,
                    "monetary_limit_applies": False,
                    "attempt_usage": [],
                })
                external["http_attempts"] += 1
                external["attempt_usage"].append({"attempt_id": event["attempt_id"],
                    "http_status": event.get("http_status"), "usage": event.get("usage"),
                    "response_model": event.get("response_model")})
                if (self.wisewk_billing_policy == "require_verified"
                        and event.get("http_status") not in {400, 401, 403, 404, 422, 429}):
                    cost["unknown_attempts"].append(identity)
                self._write()
                return
            values = (event.get("usage") or {}).get("known_values", {})
            inp, out = values.get("input_tokens"), values.get("output_tokens")
            request_model = event["request_model"]
            response_model = event.get("response_model")
            if response_model and response_model != request_model:
                cost["response_model_differences"].append({
                    "attempt_id": identity, "request_model": request_model,
                    "response_model": response_model, "pricing_model": request_model,
                    "policy": TOKEN_ACCOUNTING_POLICY})
            if type(inp) is int and inp >= 0 and type(out) is int and out >= 0:
                try:
                    input_rate, output_rate = model_cost_rates(request_model)
                except ValueError:
                    cost["unknown_attempts"].append(identity)
                    cost["estimate_complete"] = False
                    self._write()
                    return
                long = inp > 272000 and "gpt-5.4-mini" not in request_model
                amount = (inp * input_rate * (2 if long else 1)
                          + out * output_rate * (1.5 if long else 1)) / 1_000_000
                cost["estimated_upper_usd"] += amount
                cost["by_component"][component] = cost["by_component"].get(component, 0.0) + amount
            elif (event.get("http_status") is None
                  and (event.get("failure_kind") == "timeout"
                       or event.get("error", "").split(":", 1)[0] in {
                           "model_request_wall_clock_timeout", "TimeoutError", "ReadTimeout", "ConnectTimeout"})
                  and not any(type(v) is int and v >= 0 for v in values.values())):
                # A timed-out request may have been billed. Retain the gap;
                # the user permits retrying without turning it into a $0 bill.
                cost["unknown_timeout_attempts"].append({
                    "attempt_id": identity, "error": event.get("error"),
                    "estimated_usd": None, "provider_charge_verified": False,
                    "policy": TIMEOUT_BILLING_POLICY})
                cost["estimate_complete"] = False
            elif (event.get("response_empty") is True
                  and type(event.get("http_status")) is int
                  and not any(type(v) is int and v >= 0 for v in values.values())):
                cost["assumed_zero_empty_attempts"].append({
                    "attempt_id": identity, "http_status": event["http_status"],
                    "estimated_usd": 0.0, "provider_charge_verified": False,
                    "policy": EMPTY_RESPONSE_BILLING_POLICY})
            elif event.get("http_status") not in {400, 401, 403, 404, 422, 429}:
                cost["unknown_attempts"].append(identity)
                cost["estimate_complete"] = False
            self._write()

    def raise_if_episode_limit_reached(self):
        with self._lock:
            self.raise_if_cost_limit_reached()
            if self._state["counters"]["model_calls"] >= self.limits["max_model_calls"]:
                self._exhaust("episode_budget_model_calls_exceeded")

    def raise_if_limit_reached(self, component="main"):
        with self._lock:
            self.raise_if_episode_limit_reached()
            active = self._state["active_activation_id"]
            reason = self._state["activation_limit_reasons"].get(active)
            if self._state["activation_model_calls"][active] >= self.limits["max_model_calls_per_activation"]:
                reason = "activation_model_calls_exceeded"
            elif (component == "main" and self._state["activation_main_model_calls"][active]
                  >= self.limits["max_main_calls_per_activation"]):
                reason = "activation_main_model_calls_exceeded"
            if reason:
                if active not in self._state["limited_activations"]:
                    self._state["limited_activations"].append(active)
                    self._state["activation_limit_reasons"][active] = reason
                    self._write()
                raise ActivationBudgetExceeded(reason)

    def record_activation(self, activation_id):
        with self._lock:
            self.raise_if_episode_limit_reached()
            super().record_activation(activation_id)
            self._state["active_activation_id"] = activation_id
            self._state["activation_model_calls"].setdefault(activation_id, 0)
            self._state["activation_main_model_calls"].setdefault(activation_id, 0)
            self._write()

    def begin_model_call(self, component="main"):
        if component not in {"main", "gui"}:
            raise ValueError("Model component must be main or gui")
        with self._lock:
            self.raise_if_limit_reached(component)
            count = super().begin_model_call()
            self._state["activation_model_calls"][self._state["active_activation_id"]] += 1
            if component == "main":
                self._state["activation_main_model_calls"][self._state["active_activation_id"]] += 1
            self._write()
            return count

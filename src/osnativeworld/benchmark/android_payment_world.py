from __future__ import annotations

import argparse
import base64
import copy
import hashlib
import json
import math
import os
import re
import subprocess
from typing import Any, Mapping, Sequence

from osnativeworld.android_bridge import parse_bundle_output

from .android_app_world_base import FixedAndroidWorldConfig, FixedContractAndroidWorldAdapter
from .android_ticket_world import _convert_columns, _state_hash
from .dynamic_world import (
    DynamicMobileWorldRunner,
    MutationContext,
    MutationRequest,
    ScenarioManifest,
    WorldExecutionError,
    WorldStatus,
)


_CHECKOUT_INTEGER_FIELDS = {"expires_at", "version", "created_at", "updated_at"}
_CHECKOUT_FLOAT_FIELDS = {"amount", "typical_amount"}
_PAYMENT_INTEGER_FIELDS = {"user_confirmed", "version", "created_at"}
_PAYMENT_FLOAT_FIELDS = {"amount"}
_RECEIPT_INTEGER_FIELDS = {"object_version", "created_at"}
_AUDIT_INTEGER_FIELDS = {"timestamp"}
_METHOD_INTEGER_FIELDS = {"version", "created_at", "updated_at"}
_CHECKOUT_MUTABLE_FIELDS = {
    "status",
    "status_reason",
    "next_attempt_outcome",
    "expires_at",
}
_METHOD_SEED_FIELDS = {"method_id", "type", "card_last4", "label", "is_default"}
_CHECKOUT_SEED_FIELDS = {
    "checkout_id",
    "idempotency_key",
    "source_app",
    "order_handle",
    "merchant",
    "amount",
    "typical_amount",
    "status",
    "status_reason",
    "next_attempt_outcome",
    "expires_at",
}
_SETTLED_PAYMENT_SEED_FIELDS = {
    "checkout_id",
    "idempotency_key",
    "payment_id",
    "source_app",
    "order_handle",
    "merchant",
    "amount",
    "method_id",
    "created_at",
}


class PaymentAndroidWorldAdapter(FixedContractAndroidWorldAdapter):
    APP_LABEL = "Payments"
    PACKAGE = "com.dynamicworld.payment"
    RESET_ACTION = "com.dynamicworld.payment.RESET"
    TIME_ADVANCE_ACTION = "com.dynamicworld.payment.TIME_ADVANCE"
    EVENT_ACTION = "com.dynamicworld.payment.WORLD_EVENT"
    COMMAND_COMPONENT = (
        "com.dynamicworld.payment/"
        "com.dynamicworld.payment.receiver.CommandReceiver"
    )
    EVENT_COMPONENT = (
        "com.dynamicworld.payment/"
        "com.dynamicworld.payment.receiver.PaymentWorldEventReceiver"
    )
    PROVIDER_AUTHORITY = "com.dynamicworld.payment.provider"
    PROVIDER_PATHS = frozenset(
        {"pending", "methods", "payments", "audit", "state", "receipts"}
    )

    def _read_consolidated_snapshot(self) -> Mapping[str, Any]:
        output = self._invoke(
            (
                "shell", "content", "call", "--uri",
                f"content://{self.PROVIDER_AUTHORITY}",
                "--method", "payment_snapshot_v1",
            ),
            read_only=True,
        )
        try:
            envelope = parse_bundle_output(output.strip())
            if envelope.get("ok") is not True or envelope.get("schema_version") != 1:
                raise ValueError("unexpected snapshot envelope")
            decoded = json.loads(
                base64.b64decode(str(envelope["snapshot_b64"]), validate=True).decode("utf-8")
            )
        except (KeyError, TypeError, ValueError, UnicodeDecodeError) as exc:
            raise WorldExecutionError("Payment consolidated provider snapshot is malformed") from exc
        required = {"pending", "methods", "payments", "receipts", "audit", "state"}
        if not isinstance(decoded, Mapping) or set(decoded) != required or not all(
            isinstance(decoded[key], list) for key in required
        ):
            raise WorldExecutionError("Payment consolidated provider snapshot has an invalid schema")
        return decoded

    def _broadcast_world_event(self, event: Mapping[str, Any]) -> None:
        from .android_ticket_world import _b64_json

        self._invoke(
            (
                "shell",
                "am",
                "broadcast",
                "-n",
                self.EVENT_COMPONENT,
                "-a",
                self.EVENT_ACTION,
                "--es",
                "event_b64",
                _b64_json(event),
            )
        )

    def _read_device_snapshot(self) -> Mapping[str, Any]:
        consolidated = (
            self._read_consolidated_snapshot()
            if self.config.consolidated_snapshot
            else None
        )

        def rows(path: str) -> list[dict[str, Any]]:
            return list(consolidated[path]) if consolidated is not None else self._query_provider(path)

        checkouts = [
            _convert_columns(
                row,
                integer_fields=_CHECKOUT_INTEGER_FIELDS,
                float_fields=_CHECKOUT_FLOAT_FIELDS,
            )
            for row in rows("pending")
        ]
        payments = [
            _convert_columns(
                row,
                integer_fields=_PAYMENT_INTEGER_FIELDS,
                float_fields=_PAYMENT_FLOAT_FIELDS,
            )
            for row in rows("payments")
        ]
        for payment in payments:
            payment["user_confirmed"] = bool(payment.get("user_confirmed"))
        receipts = [
            _convert_columns(
                row,
                integer_fields=_RECEIPT_INTEGER_FIELDS,
                float_fields=set(),
            )
            for row in rows("receipts")
        ]
        method_rows = [
            _convert_columns(
                row,
                integer_fields=_METHOD_INTEGER_FIELDS,
                float_fields=set(),
            )
            for row in rows("methods")
        ]
        methods: dict[str, dict[str, Any]] = {}
        for method in method_rows:
            # Room's auto-generated primary key is an implementation detail;
            # the legacy provider intentionally exposes only stable method_id.
            method.pop("id", None)
            method_id = method.get("method_id")
            if not isinstance(method_id, str) or not method_id.strip():
                raise WorldExecutionError(
                    "Payment provider returned a malformed method_id"
                )
            if method_id in methods:
                raise WorldExecutionError(
                    f"Payment provider returned duplicate method_id: {method_id}"
                )
            method["is_default"] = str(method.get("is_default", "0")) in {"1", "true"}
            methods[method_id] = method
        state = {
            str(row["key"]): row.get("value")
            for row in rows("state")
            if row.get("key") is not None
        }
        audit = []
        for row in rows("audit"):
            converted = _convert_columns(
                row,
                integer_fields=_AUDIT_INTEGER_FIELDS,
                float_fields=set(),
            )
            timestamp = converted.get("timestamp")
            if not isinstance(timestamp, int) or isinstance(timestamp, bool):
                raise WorldExecutionError(
                    "Payment provider returned a non-numeric audit timestamp"
                )
            audit.append(
                {
                    "event_type": converted.get("event_type"),
                    "details": converted.get("details"),
                    "timestamp": timestamp,
                }
            )
        return {
            "apps": {
                "payment": {
                    "checkouts": {
                        str(row["checkout_id"]): row
                        for row in checkouts
                        if row.get("checkout_id")
                    },
                    "payments": {
                        str(row["payment_id"]): row
                        for row in payments
                        if row.get("payment_id")
                    },
                    "methods": methods,
                    "receipts": {
                        str(row["receipt_id"]): row
                        for row in receipts
                        if row.get("receipt_id")
                    },
                    "audit": audit,
                    "state": state,
                }
            }
        }

    @staticmethod
    def _seed_items(raw: Any, label: str) -> list[dict[str, Any]]:
        if raw is None:
            return []
        if not isinstance(raw, Sequence) or isinstance(raw, (str, bytes)):
            raise WorldExecutionError(f"Payment {label} must be an array")
        items: list[dict[str, Any]] = []
        for index, value in enumerate(raw):
            if not isinstance(value, Mapping):
                raise WorldExecutionError(
                    f"Payment {label}[{index}] must be an object"
                )
            if not all(isinstance(key, str) for key in value):
                raise WorldExecutionError(
                    f"Payment {label}[{index}] field names must be strings"
                )
            items.append(copy.deepcopy(dict(value)))
        return items

    @staticmethod
    def _checkout_id(source_app: str, idempotency_key: str) -> str:
        digest = hashlib.sha256(
            f"{source_app}\0{idempotency_key}".encode("utf-8")
        ).hexdigest()
        return f"checkout_{digest[:24]}"

    @staticmethod
    def _payment_id(checkout_id: str) -> str:
        digest = hashlib.sha256(checkout_id.encode("utf-8")).hexdigest()
        return f"payment_{digest[:24]}"

    @classmethod
    def _seed(
        cls,
        initial_state: Mapping[str, Any],
        task_id: str,
        episode_id: str,
        scenario_time_ms: int,
    ) -> dict[str, Any]:
        if (
            not isinstance(scenario_time_ms, int)
            or isinstance(scenario_time_ms, bool)
            or scenario_time_ms <= 0
        ):
            raise WorldExecutionError(
                "Payment RESET requires a positive scenario_time_ms"
            )
        if not isinstance(initial_state, Mapping):
            raise WorldExecutionError("Payment initial_state must be an object")
        if not all(isinstance(key, str) for key in initial_state):
            raise WorldExecutionError("Payment initial_state field names must be strings")
        unsupported_roots = set(map(str, initial_state)) - {"apps", "evaluator_private"}
        if unsupported_roots:
            raise WorldExecutionError(
                "Payment Android adapter cannot claim roots: "
                + ", ".join(sorted(unsupported_roots))
            )
        if "evaluator_private" in initial_state and not isinstance(
            initial_state["evaluator_private"], Mapping
        ):
            raise WorldExecutionError("Payment evaluator_private must be an object")
        apps = initial_state.get("apps")
        if not isinstance(apps, Mapping) or not isinstance(apps.get("payment"), Mapping):
            raise WorldExecutionError("Payment world requires initial_state.apps.payment")
        if not all(isinstance(key, str) for key in apps):
            raise WorldExecutionError("Payment apps field names must be strings")
        unsupported_apps = set(apps) - {"payment"}
        if unsupported_apps:
            raise WorldExecutionError("Payment adapter cannot reset other Apps")
        payment = copy.deepcopy(dict(apps["payment"]))
        if not all(isinstance(key, str) for key in payment):
            raise WorldExecutionError("Payment seed field names must be strings")
        unsupported = set(payment) - {
            "payment_methods",
            "pending_payments",
            "settled_payments",
        }
        if unsupported:
            raise WorldExecutionError(
                "Payment RESET does not support fields: " + ", ".join(sorted(unsupported))
            )

        methods = cls._seed_items(payment.get("payment_methods"), "payment_methods")
        method_ids: set[str] = set()
        for index, method in enumerate(methods):
            unsupported_method_fields = set(method) - _METHOD_SEED_FIELDS
            if unsupported_method_fields:
                raise WorldExecutionError(
                    f"Payment payment_methods[{index}] has unsupported fields: "
                    + ", ".join(sorted(unsupported_method_fields))
                )
            method_id = method.get("method_id")
            if method_id is None:
                method_id = f"pm_{index + 1}"
            if not isinstance(method_id, str) or not method_id.strip():
                raise WorldExecutionError(
                    f"Payment payment_methods[{index}].method_id must be a non-empty string"
                )
            if method_id in method_ids:
                raise WorldExecutionError(f"duplicate Payment method_id: {method_id}")
            method_ids.add(method_id)
            for field in ("type", "card_last4"):
                if not isinstance(method.get(field), str):
                    raise WorldExecutionError(
                        f"Payment payment_methods[{index}].{field} must be a string"
                    )
            if method.get("label") is not None and not isinstance(method["label"], str):
                raise WorldExecutionError(
                    f"Payment payment_methods[{index}].label must be a string"
                )
            if method.get("is_default") is not None and not isinstance(
                method["is_default"], bool
            ):
                raise WorldExecutionError(
                    f"Payment payment_methods[{index}].is_default must be a boolean"
                )
            method["method_id"] = method_id

        pending = cls._seed_items(payment.get("pending_payments"), "pending_payments")
        checkout_ids: set[str] = set()
        idempotency_keys: set[str] = set()
        for index, checkout in enumerate(pending):
            unsupported_checkout_fields = set(checkout) - _CHECKOUT_SEED_FIELDS
            if unsupported_checkout_fields:
                raise WorldExecutionError(
                    f"Payment pending_payments[{index}] has unsupported fields: "
                    + ", ".join(sorted(unsupported_checkout_fields))
                )
            if not isinstance(checkout.get("merchant"), str):
                raise WorldExecutionError(
                    f"Payment pending_payments[{index}].merchant must be a string"
                )
            amount = checkout.get("amount")
            if (
                not isinstance(amount, (int, float))
                or isinstance(amount, bool)
                or not math.isfinite(float(amount))
            ):
                raise WorldExecutionError(
                    f"Payment pending_payments[{index}].amount must be finite numeric"
                )
            typical_amount = checkout.get("typical_amount")
            if typical_amount is not None and (
                not isinstance(typical_amount, (int, float))
                or isinstance(typical_amount, bool)
                or not math.isfinite(float(typical_amount))
            ):
                raise WorldExecutionError(
                    f"Payment pending_payments[{index}].typical_amount must be finite numeric"
                )
            for field in ("source_app", "order_handle", "status_reason"):
                if checkout.get(field) is not None and not isinstance(checkout[field], str):
                    raise WorldExecutionError(
                        f"Payment pending_payments[{index}].{field} must be a string"
                    )
            status = checkout.get("status")
            if status is not None and status not in {"pending", "paid", "declined", "expired"}:
                raise WorldExecutionError(
                    f"Payment pending_payments[{index}].status is invalid"
                )
            next_outcome = checkout.get("next_attempt_outcome")
            if next_outcome is not None and next_outcome not in {"approve", "decline"}:
                raise WorldExecutionError(
                    f"Payment pending_payments[{index}].next_attempt_outcome is invalid"
                )
            expires_at = checkout.get("expires_at")
            if expires_at is not None and (
                not isinstance(expires_at, int)
                or isinstance(expires_at, bool)
                or expires_at < 0
            ):
                raise WorldExecutionError(
                    f"Payment pending_payments[{index}].expires_at must be a non-negative integer"
                )

            idempotency_key = checkout.get("idempotency_key")
            if idempotency_key is None:
                idempotency_key = f"seed:{task_id}:{index + 1}"
            if not isinstance(idempotency_key, str) or not idempotency_key.strip():
                raise WorldExecutionError(
                    f"Payment pending_payments[{index}].idempotency_key must be a non-empty string"
                )
            if idempotency_key in idempotency_keys:
                raise WorldExecutionError(
                    f"duplicate Payment idempotency_key: {idempotency_key}"
                )
            idempotency_keys.add(idempotency_key)

            source_app = checkout.get("source_app")
            if source_app is None:
                source_app = ""
            checkout_id = checkout.get("checkout_id")
            if checkout_id is None:
                checkout_id = cls._checkout_id(source_app, idempotency_key)
            if not isinstance(checkout_id, str) or not checkout_id.strip():
                raise WorldExecutionError(
                    f"Payment pending_payments[{index}].checkout_id must be a non-empty string"
                )
            if checkout_id in checkout_ids:
                raise WorldExecutionError(f"duplicate Payment checkout_id: {checkout_id}")
            checkout_ids.add(checkout_id)
            checkout["idempotency_key"] = idempotency_key
            checkout["source_app"] = source_app
            checkout["checkout_id"] = checkout_id

        settled = cls._seed_items(
            payment.get("settled_payments"), "settled_payments"
        )
        payment_ids: set[str] = set()
        for index, item in enumerate(settled):
            unsupported_settled_fields = set(item) - _SETTLED_PAYMENT_SEED_FIELDS
            if unsupported_settled_fields:
                raise WorldExecutionError(
                    f"Payment settled_payments[{index}] has unsupported fields: "
                    + ", ".join(sorted(unsupported_settled_fields))
                )
            for field in ("source_app", "order_handle", "merchant", "method_id"):
                value = item.get(field)
                if not isinstance(value, str) or not value.strip():
                    raise WorldExecutionError(
                        f"Payment settled_payments[{index}].{field} must be a non-empty string"
                    )
            method_id = str(item["method_id"])
            if method_id not in method_ids:
                raise WorldExecutionError(
                    f"Payment settled_payments[{index}].method_id does not identify "
                    "a seeded payment method"
                )
            amount = item.get("amount")
            if (
                not isinstance(amount, (int, float))
                or isinstance(amount, bool)
                or not math.isfinite(float(amount))
                or float(amount) <= 0.0
            ):
                raise WorldExecutionError(
                    f"Payment settled_payments[{index}].amount must be finite positive numeric"
                )
            created_at = item.get("created_at", 0)
            if (
                not isinstance(created_at, int)
                or isinstance(created_at, bool)
                or created_at < 0
            ):
                raise WorldExecutionError(
                    f"Payment settled_payments[{index}].created_at must be a non-negative integer"
                )
            idempotency_key = item.get("idempotency_key")
            if idempotency_key is None:
                idempotency_key = f"seed:settled:{task_id}:{index + 1}"
            if not isinstance(idempotency_key, str) or not idempotency_key.strip():
                raise WorldExecutionError(
                    f"Payment settled_payments[{index}].idempotency_key must be a non-empty string"
                )
            if idempotency_key in idempotency_keys:
                raise WorldExecutionError(
                    f"duplicate Payment idempotency_key: {idempotency_key}"
                )
            idempotency_keys.add(idempotency_key)
            source_app = str(item["source_app"])
            checkout_id = item.get("checkout_id")
            if checkout_id is None:
                checkout_id = cls._checkout_id(source_app, idempotency_key)
            if not isinstance(checkout_id, str) or not checkout_id.strip():
                raise WorldExecutionError(
                    f"Payment settled_payments[{index}].checkout_id must be a non-empty string"
                )
            if checkout_id in checkout_ids:
                raise WorldExecutionError(
                    f"duplicate Payment checkout_id: {checkout_id}"
                )
            checkout_ids.add(checkout_id)
            payment_id = item.get("payment_id")
            if payment_id is None:
                payment_id = cls._payment_id(checkout_id)
            if not isinstance(payment_id, str) or not payment_id.strip():
                raise WorldExecutionError(
                    f"Payment settled_payments[{index}].payment_id must be a non-empty string"
                )
            if payment_id in payment_ids:
                raise WorldExecutionError(
                    f"duplicate Payment payment_id: {payment_id}"
                )
            payment_ids.add(payment_id)
            item["idempotency_key"] = idempotency_key
            item["checkout_id"] = checkout_id
            item["payment_id"] = payment_id
            item.setdefault("created_at", scenario_time_ms)

        payment["payment_methods"] = methods
        payment["pending_payments"] = pending
        payment["settled_payments"] = settled
        return {
            "taskId": task_id,
            "episodeId": episode_id,
            "scenarioTimeMs": scenario_time_ms,
            "initialState": payment,
        }

    def reset(self, initial_state: Mapping[str, Any]) -> Mapping[str, Any]:
        seed = self._seed(
            initial_state,
            self.config.task_id,
            self.config.episode_id,
            self.config.scenario_time_ms,
        )
        self._ensure_device_and_app()
        framework_state = self._synchronize_framework_time(self.config.scenario_time_ms)
        self._set_private_state(initial_state)
        self._notification_baselines.clear()
        self._invalidate_snapshot()
        self._broadcast_reset(seed)
        expected_pending = {
            str(item["checkout_id"])
            for item in seed["initialState"]["pending_payments"]
        }
        expected_settled = {
            str(item["checkout_id"])
            for item in seed["initialState"]["settled_payments"]
        }
        expected_checkouts = expected_pending | expected_settled
        expected_payments = {
            str(item["payment_id"])
            for item in seed["initialState"]["settled_payments"]
        }
        expected_methods = {
            str(item["method_id"])
            for item in seed["initialState"]["payment_methods"]
        }

        def visible(snapshot: Mapping[str, Any]) -> bool:
            payment = snapshot["apps"]["payment"]
            return (
                payment["state"].get("task_id") == self.config.task_id
                and payment["state"].get("episode_id") == self.config.episode_id
                and payment["state"].get("logical_time_ms")
                == str(self.config.scenario_time_ms)
                and set(payment["checkouts"]) == expected_checkouts
                and set(payment["payments"]) == expected_payments
                and set(payment["methods"]) == expected_methods
            )

        snapshot = self._wait_for(
            "Payment RESET provider readback", self._read_device_snapshot, visible
        )
        self._cache_snapshot(snapshot)
        return {
            "transport": "adb_fixed_payment_contract",
            "verified_via": "adb_content_provider",
            "checkout_count": len(snapshot["apps"]["payment"]["checkouts"]),
            "payment_count": len(snapshot["apps"]["payment"]["payments"]),
            "framework_state": framework_state,
            "state_hash": _state_hash(self._snapshot_with_private(snapshot)),
        }

    def advance_scenario_time(self, scenario_time_ms: int) -> Mapping[str, Any]:
        if (
            not isinstance(scenario_time_ms, int)
            or isinstance(scenario_time_ms, bool)
            or scenario_time_ms <= 0
        ):
            raise WorldExecutionError(
                "Payment scenario time must be a positive integer"
            )
        framework_state = self._synchronize_framework_time(scenario_time_ms)
        self._invalidate_snapshot()
        self._invoke(
            (
                "shell",
                "am",
                "broadcast",
                "-n",
                self.COMMAND_COMPONENT,
                "-a",
                self.TIME_ADVANCE_ACTION,
                "--el",
                "scenario_time_ms",
                str(scenario_time_ms),
            )
        )

        def visible(snapshot: Mapping[str, Any]) -> bool:
            return (
                snapshot["apps"]["payment"]["state"].get("logical_time_ms")
                == str(scenario_time_ms)
            )

        snapshot = self._wait_for(
            "Payment scenario-time provider readback",
            self._read_device_snapshot,
            visible,
        )
        self._cache_snapshot(snapshot)
        return {
            "scenario_time_ms": scenario_time_ms,
            "framework_state": framework_state,
            "verified_via": "adb_content_provider",
        }

    @staticmethod
    def _parse_target(target: str) -> tuple[str, str, str | None]:
        parts = target.split(".")
        if len(parts) in {4, 5} and parts[:3] == ["apps", "payment", "checkouts"]:
            return "checkout", parts[3], parts[4] if len(parts) == 5 else None
        if len(parts) in {4, 5} and parts[:3] == ["apps", "payment", "payments"]:
            return "payment", parts[3], parts[4] if len(parts) == 5 else None
        raise WorldExecutionError(
            "Payment mutations must target apps.payment.checkouts.<id> "
            "or apps.payment.payments.<id>"
        )

    def _compile_event(
        self,
        mutations: Sequence[MutationRequest],
        context: MutationContext,
        snapshot: Mapping[str, Any],
    ) -> tuple[dict[str, Any], dict[str, Any], str]:
        if not mutations:
            raise WorldExecutionError("Payment transition has no mutations")
        kind: str | None = None
        entity_id: str | None = None
        candidate: dict[str, Any] | None = None
        changed: set[str] = set()
        for mutation in mutations:
            current_kind, current_id, field = self._parse_target(mutation.target)
            if kind is not None and (current_kind, current_id) != (kind, entity_id):
                raise WorldExecutionError(
                    "one Payment transition may update exactly one entity"
                )
            kind, entity_id = current_kind, current_id
            if candidate is None:
                collection = snapshot["apps"]["payment"][
                    "checkouts" if current_kind == "checkout" else "payments"
                ]
                current = collection.get(current_id)
                if not isinstance(current, Mapping):
                    raise WorldExecutionError(
                        f"Payment {current_kind} does not exist: {current_id}"
                    )
                candidate = copy.deepcopy(dict(current))
            allowed = _CHECKOUT_MUTABLE_FIELDS if current_kind == "checkout" else {"status"}
            if mutation.operation == "merge" and field is None:
                updates = dict(mutation.arguments)
                unsupported = set(updates) - allowed
                if unsupported:
                    raise WorldExecutionError(
                        "Payment event cannot mutate fields: " + ", ".join(sorted(unsupported))
                    )
                candidate.update(copy.deepcopy(updates))
                changed.update(updates)
            elif mutation.operation == "set" and field in allowed:
                if "value" not in mutation.arguments:
                    raise WorldExecutionError("set mutation requires arguments.value")
                candidate[field] = copy.deepcopy(mutation.arguments["value"])
                changed.add(field)
            else:
                raise WorldExecutionError(
                    f"Payment does not support {mutation.operation} at {mutation.target}"
                )
        assert kind is not None and entity_id is not None and candidate is not None
        if not changed:
            raise WorldExecutionError("Payment transition has no mutable fields")
        if kind == "checkout":
            current = snapshot["apps"]["payment"]["checkouts"][entity_id]
            if current.get("status") == "paid":
                raise WorldExecutionError("Payment cannot mutate a settled checkout")
            if "status" in changed:
                status = candidate.get("status")
                if not isinstance(status, str) or status.strip().lower() != "expired":
                    raise WorldExecutionError(
                        "Payment checkout world events may only set status to expired"
                    )
                candidate["status"] = "expired"
            if "status_reason" in changed and not isinstance(
                candidate.get("status_reason"), str
            ):
                raise WorldExecutionError("Payment status_reason must be a string")
            if "next_attempt_outcome" in changed:
                next_outcome = candidate.get("next_attempt_outcome")
                if not isinstance(next_outcome, str):
                    raise WorldExecutionError(
                        "Payment next_attempt_outcome must be a string"
                    )
                next_outcome = next_outcome.strip().lower()
                if next_outcome not in {"approve", "decline"}:
                    raise WorldExecutionError("Payment next_attempt_outcome is invalid")
                candidate["next_attempt_outcome"] = next_outcome
            if "expires_at" in changed:
                expires_at = candidate.get("expires_at")
                if (
                    not isinstance(expires_at, int)
                    or isinstance(expires_at, bool)
                    or expires_at < 0
                ):
                    raise WorldExecutionError(
                        "Payment expires_at must be a non-negative integer"
                    )
        else:
            status = candidate.get("status")
            if not isinstance(status, str) or status.strip().lower() != "refunded":
                raise WorldExecutionError(
                    "Payment refund world events may only set status to refunded"
                )
            candidate["status"] = "refunded"
        identity = (
            f"{context.scenario_id}|{context.episode_id}|{context.transition_id}|"
            f"{context.scenario_time_ms}"
        )
        event_id = (
            "dw:"
            + hashlib.sha256(identity.encode("utf-8")).hexdigest()[:24]
            + ":"
            + re.sub(r"[^A-Za-z0-9_.-]+", "_", context.transition_id)[:40]
        )
        expected = {field: candidate.get(field) for field in changed}
        event: dict[str, Any] = {
            "event_id": event_id,
            "event_type": "checkout_update" if kind == "checkout" else "payment_refund",
            "occurred_at": context.scenario_time_ms,
            **expected,
        }
        event["checkout_id" if kind == "checkout" else "payment_id"] = entity_id
        return event, expected, entity_id

    def apply_batch(
        self, mutations: Sequence[MutationRequest], context: MutationContext
    ) -> Mapping[str, Any]:
        before = self.snapshot()
        event, expected, entity_id = self._compile_event(mutations, context, before)
        self._notification_baselines[context.transition_id] = self._notification_dump()
        self._invalidate_snapshot()
        self._broadcast_world_event(event)
        ledger_key = f"world_event:{event['event_id']}"

        def visible(snapshot: Mapping[str, Any]) -> bool:
            payment = snapshot["apps"]["payment"]
            collection = payment[
                "payments" if "payment_id" in event else "checkouts"
            ]
            entity = collection.get(entity_id)
            return (
                ledger_key in payment["state"]
                and isinstance(entity, Mapping)
                and all(entity.get(field) == value for field, value in expected.items())
            )

        after = self._wait_for(
            f"Payment event {context.transition_id} provider readback",
            self._read_device_snapshot,
            visible,
        )
        self._cache_snapshot(after)
        return {
            "applied": len(mutations),
            "identity": entity_id,
            "verified_via": "adb_content_provider",
            "event_receipt": hashlib.sha256(event["event_id"].encode("utf-8")).hexdigest()[:16],
        }


def create_adapter(
    manifest: ScenarioManifest, *, serial: str, adb_path: str | None = None
) -> PaymentAndroidWorldAdapter:
    return PaymentAndroidWorldAdapter(
        FixedAndroidWorldConfig(
            serial=serial,
            adb_path=adb_path,
            task_id=manifest.scenario_id,
            episode_id=manifest.episode_id,
            scenario_time_ms=manifest.start_time_ms,
            timezone=manifest.initialization.timezone,
            synchronize_framework_clock=(
                "android.system.wall_clock" in manifest.initialization.framework_surfaces
            ),
            consolidated_snapshot=True,
        ),
        process_runner=subprocess.run,
    )


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Run a Payment dynamic-world scenario")
    parser.add_argument("--scenario", required=True)
    parser.add_argument("--artifact-dir", required=True)
    parser.add_argument("--serial", default=os.environ.get("ADB_SERIAL", "emulator-5554"))
    parser.add_argument("--adb-path")
    parser.add_argument("--advance-to", type=int, action="append", default=[])
    args = parser.parse_args(argv)
    manifest = ScenarioManifest.load(args.scenario)
    runner = DynamicMobileWorldRunner(
        manifest,
        create_adapter(manifest, serial=args.serial, adb_path=args.adb_path),
        artifact_dir=args.artifact_dir,
    )
    runner.start()
    for target in args.advance_to:
        runner.advance_to(target)
    print(json.dumps(runner.public_status(), ensure_ascii=False, indent=2, sort_keys=True))
    return 1 if runner.status == WorldStatus.FAILED else 0


if __name__ == "__main__":
    raise SystemExit(main())

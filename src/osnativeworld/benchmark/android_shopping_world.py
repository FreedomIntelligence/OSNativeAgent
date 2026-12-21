from __future__ import annotations

import argparse
import base64
import copy
import hashlib
import json
import os
import re
import subprocess
from typing import Any, Mapping, Sequence

from osnativeworld.android_bridge import parse_bundle_output

from .android_app_world_base import (
    FixedAndroidWorldConfig,
    FixedContractAndroidWorldAdapter,
    _ProcessRunner,
)
from .android_ticket_world import _b64_json, _convert_columns, _parse_content_rows, _state_hash
from .dynamic_world import (
    DynamicMobileWorldRunner,
    MutationContext,
    MutationRequest,
    ScenarioManifest,
    WorldExecutionError,
    WorldStatus,
)


_PRODUCT_INTEGER_FIELDS = {
    "price_minor", "stock_count", "available", "delivery_days", "resource_version", "updated_at"
}
_PRODUCT_FLOAT_FIELDS = {"rating"}
_CART_INTEGER_FIELDS = {"quantity", "unit_price_minor", "observed_resource_version", "added_at"}
_ORDER_INTEGER_FIELDS = {
    "total_minor", "delivery_fee_minor", "delivery_eta_ms", "resource_version",
    "created_at", "updated_at", "payment_result_version", "settled_amount_minor",
}
_REVIEW_INTEGER_FIELDS = {"rating", "created_at", "helpful_count"}
_SUPPORT_INTEGER_FIELDS = {"created_at", "updated_at"}
_ADDRESS_INTEGER_FIELDS = {"is_selected", "is_validated", "updated_at"}
_DELIVERY_OPTION_INTEGER_FIELDS = {
    "fee_minor", "eta_days", "is_selected", "available", "updated_at"
}


class ShoppingAndroidWorldAdapter(FixedContractAndroidWorldAdapter):
    APP_LABEL = "Shopping Market"
    PACKAGE = "com.dynamicworld.shopping"
    RESET_ACTION = "com.dynamicworld.shopping.RESET"
    EVENT_ACTION = "com.dynamicworld.shopping.INJECT_EVENT"
    COMMAND_COMPONENT = "com.dynamicworld.shopping/com.dynamicworld.shopping.CommandReceiver"
    PROVIDER_AUTHORITY = "com.dynamicworld.shopping.provider"
    PAYMENT_TIME_ADVANCE_ACTION = "com.dynamicworld.payment.TIME_ADVANCE"
    PROVIDER_PATHS = frozenset({
        "products", "reviews", "cart", "orders", "order_lines", "support", "addresses",
        "delivery_options", "audit", "state",
    })

    def __init__(
        self,
        config: FixedAndroidWorldConfig | None = None,
        *,
        process_runner: _ProcessRunner = subprocess.run,
        reset_payment_support: bool = True,
    ) -> None:
        super().__init__(config, process_runner=process_runner)
        self._reset_payment_support_enabled = reset_payment_support
        self._last_consolidated_snapshot: Mapping[str, Any] | None = None

    def _read_consolidated_snapshot(self) -> Mapping[str, Any]:
        output = self._invoke(
            (
                "shell", "content", "call", "--uri",
                f"content://{self.PROVIDER_AUTHORITY}",
                "--method", "shopping_snapshot_v1",
            )
        )
        try:
            envelope = parse_bundle_output(output.strip())
            if envelope.get("ok") is not True or envelope.get("schema_version") != 1:
                raise ValueError("unexpected snapshot envelope")
            decoded = json.loads(
                base64.b64decode(str(envelope["snapshot_b64"]), validate=True).decode("utf-8")
            )
        except (KeyError, TypeError, ValueError, UnicodeDecodeError) as exc:
            raise WorldExecutionError("Shopping consolidated provider snapshot is malformed") from exc
        required = {
            "products", "reviews", "cart", "orders", "order_lines", "support",
            "addresses", "delivery_options", "search_preference", "audit", "state",
        }
        if not isinstance(decoded, Mapping) or set(decoded) != required or not all(
            isinstance(decoded[key], list) for key in required
        ):
            raise WorldExecutionError("Shopping consolidated provider snapshot has an invalid schema")
        return decoded

    def _reset_payment_support(self) -> Mapping[str, Any]:
        package = "com.dynamicworld.payment"
        component = (
            "com.dynamicworld.payment/"
            "com.dynamicworld.payment.receiver.CommandReceiver"
        )
        package_path = self._invoke(("shell", "pm", "path", package)).strip()
        if not package_path.startswith("package:"):
            raise WorldExecutionError(
                f"Payment support App is not installed on {self.config.serial}"
            )
        seed = {
            "taskId": self.config.task_id,
            "episodeId": self.config.episode_id,
            "scenarioTimeMs": self.config.scenario_time_ms,
            "initialState": {
                "payment_methods": [
                    {
                        "method_id": "pm_default_visa",
                        "type": "visa",
                        "card_last4": "4242",
                        "label": "Personal",
                        "is_default": True,
                    }
                ],
                "pending_payments": [],
            },
        }
        self._invoke(("shell", "am", "force-stop", package))
        self._invoke(
            (
                "shell",
                "am",
                "broadcast",
                "-n",
                component,
                "-a",
                "com.dynamicworld.payment.RESET",
                "--es",
                "task_seed_b64",
                _b64_json(seed),
            )
        )

        def readback() -> Mapping[str, Any]:
            state_rows = _parse_content_rows(
                self._invoke(
                    (
                        "shell",
                        "content",
                        "query",
                        "--uri",
                        "content://com.dynamicworld.payment.provider/state",
                    )
                )
            )
            method_rows = _parse_content_rows(
                self._invoke(
                    (
                        "shell",
                        "content",
                        "query",
                        "--uri",
                        "content://com.dynamicworld.payment.provider/methods",
                    )
                )
            )
            pending_rows = _parse_content_rows(
                self._invoke(
                    (
                        "shell",
                        "content",
                        "query",
                        "--uri",
                        "content://com.dynamicworld.payment.provider/pending",
                    )
                )
            )
            return {
                "state": {
                    str(row.get("key")): row.get("value")
                    for row in state_rows
                    if row.get("key") is not None
                },
                "methods": method_rows,
                "pending": pending_rows,
            }

        snapshot = self._wait_for(
            "Payment support RESET provider readback",
            readback,
            lambda value: (
                value["state"].get("task_id") == self.config.task_id
                and value["state"].get("episode_id") == self.config.episode_id
                and value["state"].get("logical_time_ms")
                == str(self.config.scenario_time_ms)
                and len(value["methods"]) == 1
                and not value["pending"]
            ),
        )
        return {
            "verified_via": "adb_content_provider",
            "method_count": len(snapshot["methods"]),
            "pending_count": len(snapshot["pending"]),
        }

    def _advance_payment_support_time(self, scenario_time_ms: int) -> Mapping[str, Any]:
        component = (
            "com.dynamicworld.payment/"
            "com.dynamicworld.payment.receiver.CommandReceiver"
        )
        self._invoke(
            (
                "shell",
                "am",
                "broadcast",
                "-n",
                component,
                "-a",
                self.PAYMENT_TIME_ADVANCE_ACTION,
                "--el",
                "scenario_time_ms",
                str(scenario_time_ms),
            )
        )

        def readback() -> Mapping[str, Any]:
            rows = _parse_content_rows(
                self._invoke(
                    (
                        "shell",
                        "content",
                        "query",
                        "--uri",
                        "content://com.dynamicworld.payment.provider/state",
                    )
                )
            )
            return {
                str(row["key"]): row.get("value")
                for row in rows
                if row.get("key") is not None
            }

        self._wait_for(
            "Payment support scenario-time provider readback",
            readback,
            lambda state: state.get("logical_time_ms") == str(scenario_time_ms),
        )
        return {"scenario_time_ms": scenario_time_ms}

    def advance_scenario_time(self, scenario_time_ms: int) -> Mapping[str, Any]:
        return {
            "payment": self._advance_payment_support_time(scenario_time_ms)
            if self._reset_payment_support_enabled
            else {"skipped": True}
        }

    def _read_device_snapshot(self) -> Mapping[str, Any]:
        consolidated = (
            self._read_consolidated_snapshot()
            if self.config.consolidated_snapshot
            else None
        )
        self._last_consolidated_snapshot = consolidated

        def rows(path: str) -> list[dict[str, Any]]:
            return list(consolidated[path]) if consolidated is not None else self._query_provider(path)

        products = [
            _convert_columns(
                row,
                integer_fields=_PRODUCT_INTEGER_FIELDS,
                float_fields=_PRODUCT_FLOAT_FIELDS,
            )
            for row in rows("products")
        ]
        for row in products:
            row["available"] = bool(row.get("available"))
            row.pop("updated_at", None)
        cart = [
            _convert_columns(row, integer_fields=_CART_INTEGER_FIELDS, float_fields=set())
            for row in rows("cart")
        ]
        for row in cart:
            row.pop("added_at", None)
        orders = [
            _convert_columns(row, integer_fields=_ORDER_INTEGER_FIELDS, float_fields=set())
            for row in rows("orders")
        ]
        for row in orders:
            row.pop("created_at", None)
            row.pop("updated_at", None)
        order_lines = [
            _convert_columns(row, integer_fields={"quantity", "unit_price_minor"}, float_fields=set())
            for row in rows("order_lines")
        ]
        for row in order_lines:
            row.pop("id", None)
        reviews = [
            _convert_columns(row, integer_fields=_REVIEW_INTEGER_FIELDS, float_fields=set())
            for row in rows("reviews")
        ]
        for row in reviews:
            row["verified_purchase"] = bool(row.get("verified_purchase"))
        support = [
            _convert_columns(row, integer_fields=_SUPPORT_INTEGER_FIELDS, float_fields=set())
            for row in rows("support")
        ]
        addresses = [
            _convert_columns(row, integer_fields=_ADDRESS_INTEGER_FIELDS, float_fields=set())
            for row in rows("addresses")
        ]
        for row in addresses:
            row["is_selected"] = bool(row.get("is_selected"))
            row["is_validated"] = bool(row.get("is_validated"))
        delivery_options = [
            _convert_columns(
                row,
                integer_fields=_DELIVERY_OPTION_INTEGER_FIELDS,
                float_fields=set(),
            )
            for row in rows("delivery_options")
        ]
        for row in delivery_options:
            row["is_selected"] = bool(row.get("is_selected"))
            row["available"] = bool(row.get("available"))
        audit = [
            {
                "audit_id": row.get("audit_id"),
                "timestamp": row.get("timestamp"),
                "event_type": row.get("event_type"),
                "object_handle": row.get("object_handle"),
                "actor": row.get("actor"),
                "details": row.get("details"),
            }
            for row in (
                _convert_columns(value, integer_fields={"audit_id", "timestamp"}, float_fields=set())
                for value in rows("audit")
            )
        ]
        audit_counts: dict[str, int] = {}
        for row in audit:
            event_type = row.get("event_type")
            if isinstance(event_type, str) and event_type:
                audit_counts[event_type] = audit_counts.get(event_type, 0) + 1
        state = {
            str(row["key"]): row.get("value")
            for row in rows("state")
            if row.get("key") is not None and row.get("key") != "reset_generation"
        }
        return {
            "apps": {
                "shopping": {
                    "products": {str(row["sku"]): row for row in products if row.get("sku")},
                    "reviews": {
                        str(row["review_id"]): row
                        for row in reviews
                        if row.get("review_id")
                    },
                    "support": {
                        str(row["support_id"]): row
                        for row in support
                        if row.get("support_id")
                    },
                    "addresses": {
                        str(row["address_id"]): row
                        for row in addresses
                        if row.get("address_id")
                    },
                    "delivery_options": {
                        str(row["option_id"]): row
                        for row in delivery_options
                        if row.get("option_id")
                    },
                    "cart": {str(row["sku"]): row for row in cart if row.get("sku")},
                    "order_lines": order_lines,
                    "orders": {
                        str(row["order_id"]): row for row in orders if row.get("order_id")
                    },
                    "audit": audit,
                    "audit_counts": audit_counts,
                    "state": state,
                }
            }
        }

    @staticmethod
    def _shopping_seed(
        initial_state: Mapping[str, Any], task_id: str, episode_id: str, start_time_ms: int
    ) -> dict[str, Any]:
        unsupported_roots = set(str(key) for key in initial_state) - {
            "apps", "evaluator_private"
        }
        if unsupported_roots:
            raise WorldExecutionError(
                "Shopping adapter cannot claim unsupported world roots: "
                + ", ".join(sorted(unsupported_roots))
            )
        apps = initial_state.get("apps")
        if not isinstance(apps, Mapping) or not isinstance(apps.get("shopping"), Mapping):
            raise WorldExecutionError("Shopping world requires initial_state.apps.shopping")
        unsupported_apps = set(str(key) for key in apps) - {"shopping"}
        if unsupported_apps:
            raise WorldExecutionError(
                "Shopping adapter cannot claim state for other Apps: "
                + ", ".join(sorted(unsupported_apps))
            )
        shopping = copy.deepcopy(dict(apps["shopping"]))
        unsupported = set(shopping) - {
            "products", "reviews", "support", "addresses", "delivery_options",
            "cart", "orders",
        }
        if unsupported:
            raise WorldExecutionError(
                "Shopping RESET does not support initial fields: "
                + ", ".join(sorted(unsupported))
            )
        if not isinstance(shopping.get("products"), Mapping):
            raise WorldExecutionError("Shopping products must be an object")
        for sku, raw in shopping["products"].items():
            if not isinstance(raw, Mapping):
                raise WorldExecutionError(f"Shopping product must be an object: {sku}")
            raw.setdefault("sku", str(sku))
        return {
            "task_id": task_id,
            "episode_id": episode_id,
            "scenario_time_ms": start_time_ms,
            "initial_state": shopping,
        }

    def reset(self, initial_state: Mapping[str, Any]) -> Mapping[str, Any]:
        self._ensure_device_and_app()
        payment_support = (
            self._reset_payment_support()
            if self._reset_payment_support_enabled
            else {"skipped": True}
        )
        private = initial_state.get("evaluator_private")
        legacy_start_time = (
            int(private.get("start_time_ms", 0))
            if isinstance(private, Mapping)
            else 0
        )
        start_time = self.config.scenario_time_ms or legacy_start_time
        if start_time <= 0:
            raise WorldExecutionError("Shopping RESET requires scenario logical time")
        seed = self._shopping_seed(
            initial_state,
            self.config.task_id,
            self.config.episode_id,
            start_time,
        )
        self._set_private_state(initial_state)
        self._notification_baselines.clear()
        self._invalidate_snapshot()
        self._broadcast_reset(seed)
        expected_products = set(str(key) for key in seed["initial_state"]["products"])
        expected_reviews = set(str(key) for key in seed["initial_state"].get("reviews", {}))
        expected_support = set(str(key) for key in seed["initial_state"].get("support", {}))
        expected_addresses = set(str(key) for key in seed["initial_state"].get("addresses", {}))
        expected_delivery_options = set(
            str(key) for key in seed["initial_state"].get("delivery_options", {})
        )
        expected_orders = set(str(key) for key in seed["initial_state"].get("orders", {}))

        def reset_visible(snapshot: Mapping[str, Any]) -> bool:
            shopping = snapshot["apps"]["shopping"]
            state = shopping["state"]
            return (
                state.get("task_id") == self.config.task_id
                and state.get("episode_id") == self.config.episode_id
                and set(shopping["products"]) == expected_products
                and set(shopping["reviews"]) == expected_reviews
                and set(shopping["support"]) == expected_support
                and set(shopping["addresses"]) == expected_addresses
                and set(shopping["delivery_options"]) == expected_delivery_options
                and set(shopping["orders"]) == expected_orders
            )

        snapshot = self._wait_for(
            "Shopping RESET provider readback", self._read_device_snapshot, reset_visible
        )
        self._cache_snapshot(snapshot)
        return {
            "transport": "adb_fixed_shopping_contract",
            "verified_via": "adb_content_provider",
            "product_count": len(snapshot["apps"]["shopping"]["products"]),
            "review_count": len(snapshot["apps"]["shopping"]["reviews"]),
            "support_count": len(snapshot["apps"]["shopping"]["support"]),
            "address_count": len(snapshot["apps"]["shopping"]["addresses"]),
            "delivery_option_count": len(
                snapshot["apps"]["shopping"]["delivery_options"]
            ),
            "order_count": len(snapshot["apps"]["shopping"]["orders"]),
            "payment_support": dict(payment_support),
            "state_hash": _state_hash(self._snapshot_with_private(snapshot)),
        }

    @staticmethod
    def _parse_target(target: str) -> tuple[str, str, str | None]:
        parts = target.split(".")
        if len(parts) in {4, 5} and parts[:3] == ["apps", "shopping", "products"]:
            return "product", parts[3], parts[4] if len(parts) == 5 else None
        if len(parts) in {4, 5} and parts[:3] == ["apps", "shopping", "orders"]:
            return "order", parts[3], parts[4] if len(parts) == 5 else None
        raise WorldExecutionError("Shopping mutations must target products or orders")

    def _compile_world_event(
        self,
        mutations: Sequence[MutationRequest],
        context: MutationContext,
        snapshot: Mapping[str, Any],
    ) -> tuple[dict[str, Any], Mapping[str, Any], str, str]:
        if not mutations:
            raise WorldExecutionError("Shopping transition has no mutations")
        world = snapshot["apps"]["shopping"]
        kind: str | None = None
        identity: str | None = None
        candidate: dict[str, Any] | None = None
        changed: set[str] = set()
        for mutation in mutations:
            current_kind, current_identity, field = self._parse_target(mutation.target)
            if kind is not None and (current_kind, current_identity) != (kind, identity):
                raise WorldExecutionError("one Shopping transition may update exactly one entity")
            kind, identity = current_kind, current_identity
            collection = world["products" if kind == "product" else "orders"]
            current = collection.get(identity)
            if not isinstance(current, Mapping):
                raise WorldExecutionError(f"Shopping {kind} does not exist: {identity}")
            if candidate is None:
                candidate = copy.deepcopy(dict(current))
            allowed = (
                {"price_minor", "stock_count", "available", "delivery_days"}
                if kind == "product"
                else {"status", "tracking_status", "delivery_eta_ms"}
            )
            if mutation.operation == "merge" and field is None:
                updates = dict(mutation.arguments)
                unsupported = set(updates) - allowed
                if unsupported:
                    raise WorldExecutionError(
                        "Shopping event cannot mutate fields: " + ", ".join(sorted(unsupported))
                    )
                candidate.update(copy.deepcopy(updates))
                changed.update(updates)
            elif mutation.operation == "set" and field in allowed:
                if "value" not in mutation.arguments:
                    raise WorldExecutionError("set mutation requires arguments.value")
                candidate[field] = copy.deepcopy(mutation.arguments["value"])
                changed.add(field)
            elif mutation.operation == "increment" and field in allowed:
                amount = mutation.arguments.get("amount", 1)
                current_value = candidate.get(field)
                if not isinstance(current_value, (int, float)) or not isinstance(amount, (int, float)):
                    raise WorldExecutionError(f"Shopping increment requires numeric field: {field}")
                candidate[field] = current_value + amount
                changed.add(field)
            else:
                raise WorldExecutionError(
                    f"Shopping event does not support {mutation.operation} at {mutation.target}"
                )
        assert kind is not None and identity is not None and candidate is not None
        if kind == "product" and (
            candidate.get("price_minor", 0) < 0 or candidate.get("stock_count", 0) < 0
        ):
            raise WorldExecutionError("Shopping price and stock cannot be negative")
        if kind == "order" and candidate.get("status") == "refunded":
            candidate.setdefault("tracking_status", "refunded")
        expected = {field: candidate.get(field) for field in changed}
        event_identity = (
            f"{context.scenario_id}|{context.episode_id}|{context.transition_id}|"
            f"{context.scenario_time_ms}"
        )
        event_id = (
            "dw:"
            + hashlib.sha256(event_identity.encode("utf-8")).hexdigest()[:24]
            + ":"
            + re.sub(r"[^A-Za-z0-9_.-]+", "_", context.transition_id)[:40]
        )
        event: dict[str, Any] = {
            "event_id": event_id,
            "event_type": "product_changed" if kind == "product" else "order_status_changed",
            "object_handle": identity,
            "occurred_at": context.scenario_time_ms,
            **expected,
        }
        public_event = context.public_event
        if public_event is not None:
            if (
                public_event.surface != "android.notification"
                or public_event.source != self.PACKAGE
            ):
                raise WorldExecutionError(
                    "Shopping world events may customize only their own Android notification"
                )
            notification_title = public_event.payload.get("title")
            notification_text = public_event.payload.get("text")
            if not isinstance(notification_title, str) or not notification_title.strip():
                raise WorldExecutionError("Shopping notification title must be non-empty")
            if not isinstance(notification_text, str) or not notification_text.strip():
                raise WorldExecutionError("Shopping notification text must be non-empty")
            if len(notification_title) > 160 or len(notification_text) > 512:
                raise WorldExecutionError("Shopping notification copy exceeds Android UI bounds")
            event["notification_title"] = notification_title
            event["notification_text"] = notification_text
        return event, expected, kind, identity

    def apply_batch(
        self,
        mutations: Sequence[MutationRequest],
        context: MutationContext,
    ) -> Mapping[str, Any]:
        before = self.snapshot()
        event, expected, kind, identity = self._compile_world_event(mutations, context, before)
        self._notification_baselines[context.transition_id] = self._notification_dump()
        self._invalidate_snapshot()
        self._broadcast_world_event(event)
        ledger_key = f"world_event:{event['event_id']}"

        def event_visible(snapshot: Mapping[str, Any]) -> bool:
            shopping = snapshot["apps"]["shopping"]
            collection = shopping["products" if kind == "product" else "orders"]
            entity = collection.get(identity)
            return (
                ledger_key in shopping["state"]
                and isinstance(entity, Mapping)
                and all(entity.get(field) == value for field, value in expected.items())
            )

        after = self._wait_for(
            f"Shopping event {context.transition_id} provider readback",
            self._read_device_snapshot,
            event_visible,
        )
        self._cache_snapshot(after)
        return {
            "applied": len(mutations),
            "entity_kind": kind,
            "identity": identity,
            "verified_via": "adb_content_provider",
            "event_receipt": hashlib.sha256(str(event["event_id"]).encode("utf-8")).hexdigest()[:16],
        }


def _adapter_config(
    manifest: ScenarioManifest,
    *,
    serial: str,
    adb_path: str | None,
    readback_timeout_s: float = 12.0,
) -> FixedAndroidWorldConfig:
    return FixedAndroidWorldConfig(
        serial=serial,
        adb_path=adb_path,
        task_id=manifest.scenario_id,
        episode_id=manifest.episode_id,
        scenario_time_ms=manifest.start_time_ms,
        readback_timeout_s=readback_timeout_s,
        consolidated_snapshot=True,
    )


def create_adapter(
    manifest: ScenarioManifest,
    *,
    serial: str,
    adb_path: str | None = None,
) -> ShoppingAndroidWorldAdapter:
    return ShoppingAndroidWorldAdapter(
        _adapter_config(manifest, serial=serial, adb_path=adb_path)
    )


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Run an evaluator-only Dynamic Mobile World scenario on Shopping Market"
    )
    parser.add_argument("--scenario", required=True)
    parser.add_argument("--artifact-dir", required=True)
    parser.add_argument("--serial", default=os.environ.get("ADB_SERIAL", "emulator-5554"))
    parser.add_argument("--adb-path")
    parser.add_argument("--readback-timeout", type=float, default=12.0)
    parser.add_argument("--advance-to", type=int, action="append", default=[])
    parser.add_argument("--replay-trace")
    args = parser.parse_args(argv)
    manifest = ScenarioManifest.load(args.scenario)
    adapter = ShoppingAndroidWorldAdapter(
        _adapter_config(
            manifest,
            serial=args.serial,
            adb_path=args.adb_path,
            readback_timeout_s=args.readback_timeout,
        )
    )
    if args.replay_trace:
        runner = DynamicMobileWorldRunner.replay(
            manifest, adapter, args.replay_trace, artifact_dir=args.artifact_dir
        )
    else:
        runner = DynamicMobileWorldRunner(manifest, adapter, artifact_dir=args.artifact_dir)
        runner.start()
        for target in args.advance_to:
            runner.advance_to(target)
    print(json.dumps(runner.public_status(), ensure_ascii=False, indent=2, sort_keys=True))
    return 1 if runner.status == WorldStatus.FAILED else 0


if __name__ == "__main__":
    raise SystemExit(main())

from __future__ import annotations

import argparse
import copy
import json
import os
import subprocess
from dataclasses import replace
from typing import Any, Mapping, Sequence

from .android_app_world_base import FixedAndroidWorldConfig, _ProcessRunner
from .android_payment_world import PaymentAndroidWorldAdapter
from .android_shopping_world import ShoppingAndroidWorldAdapter
from .android_ticket_world import _convert_columns, _state_hash
from .dynamic_world import (
    AndroidWorldMutationAdapter,
    DynamicMobileWorldRunner,
    MutationContext,
    MutationRequest,
    PublicWorldEvent,
    ScenarioManifest,
    WorldExecutionError,
    WorldStatus,
)


_ORDER_LINE_INTEGER_FIELDS = {"id", "quantity", "unit_price_minor"}


class ShoppingOrderLineAndroidWorldAdapter(ShoppingAndroidWorldAdapter):
    """Shopping evaluator readback extended with the App's canonical order lines."""

    PROVIDER_PATHS = ShoppingAndroidWorldAdapter.PROVIDER_PATHS | {"order_lines"}

    def _read_device_snapshot(self) -> Mapping[str, Any]:
        snapshot = copy.deepcopy(dict(super()._read_device_snapshot()))
        consolidated = self._last_consolidated_snapshot
        rows = [
            _convert_columns(
                row,
                integer_fields=_ORDER_LINE_INTEGER_FIELDS,
                float_fields=set(),
            )
            for row in (
                consolidated["order_lines"]
                if consolidated is not None
                else self._query_provider("order_lines")
            )
        ]
        grouped: dict[str, list[dict[str, Any]]] = {}
        for row in rows:
            order_id = str(row.get("order_id", "")).strip()
            if not order_id:
                raise WorldExecutionError("Shopping order line is missing order_id")
            grouped.setdefault(order_id, []).append(row)
        for lines in grouped.values():
            lines.sort(key=lambda row: int(row.get("id", 0)))
        snapshot["apps"]["shopping"]["order_lines"] = grouped
        return snapshot


class ShoppingPaymentAndroidWorldAdapter(AndroidWorldMutationAdapter):
    """Task-neutral composite evaluator for Shopping and signed Payment settlement."""

    exposure = "evaluator_only"

    def __init__(
        self,
        config: FixedAndroidWorldConfig | None = None,
        *,
        shopping_adapter: ShoppingAndroidWorldAdapter | None = None,
        payment_adapter: PaymentAndroidWorldAdapter | None = None,
        process_runner: _ProcessRunner = subprocess.run,
    ) -> None:
        base_config = config or FixedAndroidWorldConfig()
        # Agent effects arrive outside evaluator mutation calls. Always read both
        # Apps live so a just-settled Payment cannot be hidden by a stale cache.
        self.config = replace(base_config, snapshot_cache_ttl_s=0.0)
        self._shopping = shopping_adapter or ShoppingOrderLineAndroidWorldAdapter(
            self.config,
            process_runner=process_runner,
            reset_payment_support=False,
        )
        self._payment = payment_adapter or PaymentAndroidWorldAdapter(
            self.config,
            process_runner=process_runner,
        )
        self._private_state: dict[str, Any] = {}

    @staticmethod
    def _split_seed(
        initial_state: Mapping[str, Any],
    ) -> tuple[dict[str, Any], dict[str, Any], dict[str, Any]]:
        if not isinstance(initial_state, Mapping):
            raise WorldExecutionError(
                "shopping-payment initial_state must be an object"
            )
        unsupported = set(initial_state) - {"apps", "evaluator_private"}
        if unsupported:
            raise WorldExecutionError(
                "shopping-payment world has unsupported roots: "
                + ", ".join(sorted(str(item) for item in unsupported))
            )
        apps = initial_state.get("apps")
        if not isinstance(apps, Mapping):
            raise WorldExecutionError("shopping-payment apps seed must be an object")
        if set(apps) != {"shopping", "payment"}:
            raise WorldExecutionError(
                "shopping-payment world requires exactly apps.shopping and apps.payment"
            )
        shopping = apps["shopping"]
        payment = apps["payment"]
        if not isinstance(shopping, Mapping):
            raise WorldExecutionError("apps.shopping seed must be an object")
        if not isinstance(payment, Mapping):
            raise WorldExecutionError("apps.payment seed must be an object")
        raw_private = initial_state.get("evaluator_private")
        if "evaluator_private" in initial_state and not isinstance(
            raw_private, Mapping
        ):
            raise WorldExecutionError("evaluator_private seed must be an object")
        private = (
            {"evaluator_private": copy.deepcopy(dict(raw_private))}
            if isinstance(raw_private, Mapping)
            else {}
        )
        shopping_seed = {
            "apps": {"shopping": copy.deepcopy(dict(shopping))},
            **copy.deepcopy(private),
        }
        payment_seed = {
            "apps": {"payment": copy.deepcopy(dict(payment))},
            **copy.deepcopy(private),
        }
        return shopping_seed, payment_seed, private

    @staticmethod
    def _payment_projection(raw: Mapping[str, Any]) -> dict[str, Any]:
        if not isinstance(raw, Mapping):
            raise WorldExecutionError("Payment readback must be an object")
        payment = copy.deepcopy(dict(raw))
        receipts = payment.get("receipts", {})
        if not isinstance(receipts, Mapping):
            raise WorldExecutionError("Payment receipts readback must be an object")
        receipt_by_id: dict[str, dict[str, Any]] = {}
        for key, row in receipts.items():
            if not isinstance(row, Mapping):
                raise WorldExecutionError("Payment receipt rows must be objects")
            receipt = copy.deepcopy(dict(row))
            receipt_id = receipt.get("receipt_id")
            if not isinstance(receipt_id, str) or not receipt_id.strip():
                raise WorldExecutionError("Payment receipt is missing receipt_id")
            if str(key) != receipt_id:
                raise WorldExecutionError(
                    f"Payment receipt key does not match receipt_id: {key}"
                )
            receipt_by_id[receipt_id] = receipt
        receipt_list = list(receipt_by_id.values())

        def receipt_sort_key(row: Mapping[str, Any]) -> tuple[int, str]:
            try:
                created_at = int(row.get("created_at", 0))
            except (TypeError, ValueError) as exc:
                raise WorldExecutionError(
                    "Payment receipt created_at must be numeric"
                ) from exc
            return created_at, str(row.get("receipt_id", ""))

        receipt_list.sort(key=receipt_sort_key)
        by_operation: dict[str, list[dict[str, Any]]] = {}
        for receipt in receipt_list:
            operation = receipt.get("operation")
            if not isinstance(operation, str) or not operation.strip():
                raise WorldExecutionError("Payment receipt is missing operation")
            by_operation.setdefault(operation, []).append(copy.deepcopy(receipt))

        payments = payment.get("payments", {})
        if not isinstance(payments, Mapping):
            raise WorldExecutionError("Payment payments readback must be an object")
        receipts_by_payment: dict[str, dict[str, Any]] = {}
        for key, row in payments.items():
            if not isinstance(row, Mapping):
                raise WorldExecutionError("Payment payment rows must be objects")
            payment_row = row
            payment_id = payment_row.get("payment_id")
            if not isinstance(payment_id, str) or not payment_id.strip():
                raise WorldExecutionError("Payment row is missing payment_id")
            if str(key) != payment_id:
                raise WorldExecutionError(
                    f"Payment key does not match payment_id: {key}"
                )
            checkout_id = payment_row.get("checkout_id")
            receipt_id = payment_row.get("receipt_id")
            version = payment_row.get("version")
            if not isinstance(checkout_id, str) or not checkout_id.strip():
                raise WorldExecutionError(
                    f"Payment {payment_id} is missing checkout_id"
                )
            if not isinstance(receipt_id, str) or not receipt_id.strip():
                raise WorldExecutionError(
                    f"Payment {payment_id} is missing receipt_id"
                )
            if not isinstance(version, int) or isinstance(version, bool) or version < 1:
                raise WorldExecutionError(
                    f"Payment {payment_id} has invalid version"
                )
            receipt = receipt_by_id.get(receipt_id)
            expected_receipt_fields = {
                "operation": "confirm",
                "outcome": "committed",
                "payment_id": payment_id,
                "checkout_id": checkout_id,
            }
            receipt_version = receipt.get("object_version") if receipt is not None else None
            if receipt is None or any(
                receipt.get(field) != expected
                for field, expected in expected_receipt_fields.items()
            ) or (
                not isinstance(receipt_version, int)
                or isinstance(receipt_version, bool)
                or receipt_version < 1
                or receipt_version > version
            ):
                raise WorldExecutionError(
                    f"Payment {payment_id} receipt_id does not identify its "
                    "committed confirm receipt"
                )
            receipts_by_payment[payment_id] = copy.deepcopy(receipt)
        payment["receipt_list"] = receipt_list
        payment["receipts_by_operation"] = by_operation
        payment["receipts_by_payment"] = receipts_by_payment
        return payment

    def reset(self, initial_state: Mapping[str, Any]) -> Mapping[str, Any]:
        shopping_seed, payment_seed, private = self._split_seed(initial_state)
        self._private_state = private
        # Clear Payment first; Shopping can then create only the checkout caused
        # by the evaluated public GUI path.
        payment = self._payment.reset(payment_seed)
        shopping = self._shopping.reset(shopping_seed)
        return {
            "transport": "composite_shopping_payment_android_contract",
            "shopping": dict(shopping),
            "payment": dict(payment),
            "state_hash": _state_hash(self.snapshot()),
        }

    def apply_batch(
        self,
        mutations: Sequence[MutationRequest],
        context: MutationContext,
    ) -> Mapping[str, Any]:
        if not mutations:
            raise WorldExecutionError("shopping-payment transition has no mutations")
        owners = {
            "shopping"
            if mutation.target.startswith("apps.shopping.")
            else "payment"
            if mutation.target.startswith("apps.payment.")
            else "unsupported"
            for mutation in mutations
        }
        if "unsupported" in owners:
            raise WorldExecutionError(
                "shopping-payment mutations must target apps.shopping or apps.payment"
            )
        if len(owners) != 1:
            raise WorldExecutionError(
                "one shopping-payment transition may mutate only one owner"
            )
        if owners == {"shopping"}:
            return self._shopping.apply_batch(mutations, context)
        return self._payment.apply_batch(mutations, context)

    def advance_scenario_time(self, scenario_time_ms: int) -> Mapping[str, Any]:
        updates: dict[str, Any] = {}
        for name, adapter in (
            ("shopping", self._shopping),
            ("payment", self._payment),
        ):
            advance = getattr(adapter, "advance_scenario_time", None)
            if callable(advance):
                updates[name] = copy.deepcopy(dict(advance(scenario_time_ms)))
        return updates

    def emit_public_event(
        self,
        event: PublicWorldEvent,
        context: MutationContext,
    ) -> Mapping[str, Any]:
        if event.source == ShoppingAndroidWorldAdapter.PACKAGE:
            return self._shopping.emit_public_event(event, context)
        if event.source == PaymentAndroidWorldAdapter.PACKAGE:
            return self._payment.emit_public_event(event, context)
        raise WorldExecutionError(
            "shopping-payment notification source must be Shopping or Payment"
        )

    def snapshot(self) -> Mapping[str, Any]:
        shopping = self._shopping.snapshot()
        payment = self._payment.snapshot()
        return {
            "apps": {
                "shopping": copy.deepcopy(shopping["apps"]["shopping"]),
                "payment": self._payment_projection(payment["apps"]["payment"]),
            },
            **copy.deepcopy(self._private_state),
        }


def create_adapter(
    manifest: ScenarioManifest,
    *,
    serial: str,
    adb_path: str | None = None,
) -> ShoppingPaymentAndroidWorldAdapter:
    return ShoppingPaymentAndroidWorldAdapter(
        FixedAndroidWorldConfig(
            serial=serial,
            adb_path=adb_path,
            task_id=manifest.scenario_id,
            episode_id=manifest.episode_id,
            scenario_time_ms=manifest.start_time_ms,
            timezone=manifest.initialization.timezone,
            synchronize_framework_clock=(
                "android.system.wall_clock"
                in manifest.initialization.framework_surfaces
            ),
            consolidated_snapshot=True,
        )
    )


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Run a real Shopping plus Payment dynamic-world scenario"
    )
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
    print(json.dumps(runner.evaluator_status(), ensure_ascii=False, indent=2, sort_keys=True))
    return 1 if runner.status == WorldStatus.FAILED else 0


if __name__ == "__main__":
    raise SystemExit(main())


__all__ = [
    "ShoppingOrderLineAndroidWorldAdapter",
    "ShoppingPaymentAndroidWorldAdapter",
    "create_adapter",
    "main",
]

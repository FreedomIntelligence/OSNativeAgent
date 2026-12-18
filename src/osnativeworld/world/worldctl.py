"""CLI for the small World control slice.

Run from the source tree with ``python -m osnativeworld.world.worldctl``.
"""

from __future__ import annotations

import argparse
import json
import os
import sys
from pathlib import Path
from typing import Any, Mapping, Sequence, TextIO

from .android_app_backend import AndroidAppBackend, AppBackend, AppBackendError
from .catalog import CatalogError, WorldCatalog
from .controller import ReceiptError, WorldControlError, WorldController, parse_at
from .protocol import (
    ApplyCommand,
    ProtocolValidationError,
    ReadbackCommand,
    ResetCommand,
    ResetScene,
    parse_command,
)
from .system_backend import SystemBackend
from .transport import AndroidEmulatorTransport, WorldTransport


APP_IDS = (
    "calendar",
    "fooddelivery",
    "shopping",
    "payment",
    "ticketbooking",
    "hotelbooking",
    "healthmanager",
    "smarthome",
    "sms",
    "mqq",
    "mdidi",
    "mweibo",
    "mgaode",
)


def _json_object(raw: str) -> Mapping[str, Any]:
    source = raw
    if raw.startswith("@"):
        try:
            source = Path(raw[1:]).read_text(encoding="utf-8")
        except OSError as exc:
            raise argparse.ArgumentTypeError(f"cannot read JSON file {raw[1:]!r}: {exc}") from exc
    try:
        value = json.loads(source)
    except json.JSONDecodeError as exc:
        raise argparse.ArgumentTypeError(f"value is not valid JSON: {exc.msg}") from exc
    if not isinstance(value, Mapping):
        raise argparse.ArgumentTypeError("value must decode to a JSON object")
    return value


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="osnativeworld-worldctl",
        description="Reset, inject, and read back the evaluator-owned phone World",
    )
    parser.add_argument("--serial", default=os.environ.get("ADB_SERIAL", "emulator-5554"))
    parser.add_argument("--adb", dest="adb_path")
    parser.add_argument("--timeout", type=float, default=10.0)
    subparsers = parser.add_subparsers(dest="command", required=True)

    list_parser = subparsers.add_parser("list", help="List system or App world controls")
    list_parser.add_argument(
        "target",
        nargs="?",
        choices=(
            "all",
            "system",
            "apps",
            "places",
            "routes",
            *APP_IDS,
        ),
    )

    reset_parser = subparsers.add_parser("reset", help="Call the existing 13-App baseline provisioner")
    reset_parser.add_argument("--seed", default="dynamicworld_13_v1")
    reset_parser.add_argument("--at", help="Must match the frozen baseline clock when supplied")
    reset_parser.add_argument(
        "--scene",
        type=_json_object,
        help="Strict ResetScene JSON object, or @path to a JSON file",
    )

    inject_parser = subparsers.add_parser("inject", help="Apply one supported World template")
    inject_parser.add_argument("template_id")
    inject_parser.add_argument("--at", required=True)
    inject_parser.add_argument("--params", required=True, type=_json_object)

    apply_parser = subparsers.add_parser(
        "apply", help="Apply one semantic App operation after writing Android time"
    )
    apply_parser.add_argument("app", choices=("system", *APP_IDS))
    apply_parser.add_argument("operation")
    apply_parser.add_argument("--at", required=True)
    apply_parser.add_argument("--event-id", required=True)
    apply_parser.add_argument("--payload", required=True, type=_json_object)
    apply_parser.add_argument("--scene-id", default="worldctl_manual_v1")
    apply_parser.add_argument(
        "--scene-start-at",
        help="Adapter scene clock; defaults to this APPLY --at for standalone use",
    )

    readback_parser = subparsers.add_parser("readback", help="Read a canonical World projection")
    readback_parser.add_argument("target", choices=("system", "all", *APP_IDS))
    readback_parser.add_argument("--scene-id", default="worldctl_readback_v1")

    execute_parser = subparsers.add_parser(
        "execute", help="Execute one strict RESET/APPLY/READBACK control envelope"
    )
    execute_parser.add_argument("--request", required=True, type=_json_object)
    execute_parser.add_argument("--scene-id", default="worldctl_manual_v1")
    return parser


def _print_json(stream: TextIO, value: Mapping[str, Any]) -> None:
    print(json.dumps(value, ensure_ascii=False, indent=2, sort_keys=True), file=stream)


def main(
    argv: Sequence[str] | None = None,
    *,
    transport: WorldTransport | None = None,
    app_backend: AppBackend | None = None,
    system_backend: SystemBackend | None = None,
    catalog: WorldCatalog | None = None,
    stdout: TextIO | None = None,
    stderr: TextIO | None = None,
) -> int:
    output = stdout or sys.stdout
    errors = stderr or sys.stderr
    args = build_parser().parse_args(list(argv) if argv is not None else None)
    try:
        selected_catalog = catalog or WorldCatalog.load()
        if args.command == "list":
            # Listing never initializes ADB, which keeps catalog inspection
            # usable on development machines without an emulator.
            inert = transport or _NoopTransport()
            controller = WorldController(inert, catalog=selected_catalog)
            _print_json(output, controller.list_capabilities(args.target))
            return 0

        active_transport = transport or AndroidEmulatorTransport(
            serial=args.serial,
            adb_path=args.adb_path,
            timeout_s=args.timeout,
        )
        active_app_backend = app_backend or AndroidAppBackend(
            serial=args.serial,
            adb_path=args.adb_path,
            postcondition_timeout_s=args.timeout,
        )
        active_system_backend = system_backend
        if active_system_backend is None and transport is None:
            active_system_backend = SystemBackend(
                serial=args.serial,
                adb_path=args.adb_path,
                postcondition_timeout_s=args.timeout,
            )
        controller = WorldController(
            active_transport,
            catalog=selected_catalog,
            app_backend=active_app_backend,
            system_backend=active_system_backend,
            readback_timeout_s=args.timeout,
        )
        if args.command == "reset":
            if args.scene is None:
                result = controller.reset(seed=args.seed, at=args.at)
            else:
                result = controller.execute(ResetCommand(ResetScene.from_mapping(args.scene)))
        elif args.command == "inject":
            result = controller.inject(
                template_id=args.template_id,
                parameters=args.params,
                at=args.at,
            )
        elif args.command == "apply":
            scene_start_at = args.scene_start_at or args.at
            active_app_backend.begin_scene(args.scene_id, parse_at(scene_start_at)[1])
            result = controller.execute(
                ApplyCommand(
                    args.at,
                    args.event_id,
                    args.app,
                    args.operation,
                    args.payload,
                )
            )
        elif args.command == "execute":
            request = parse_command(args.request)
            if isinstance(request, ApplyCommand):
                active_app_backend.begin_scene(args.scene_id, parse_at(request.at)[1])
            elif isinstance(request, ReadbackCommand):
                system = active_transport.read_system()
                epoch_ms = system.get("time", {}).get("epoch_ms")
                if not isinstance(epoch_ms, int):
                    raise WorldControlError("Android system readback has no epoch_ms")
                active_app_backend.begin_scene(args.scene_id, epoch_ms)
            result = controller.execute(request)
        else:
            if args.target == "system":
                result = controller.readback("system")
            else:
                system = active_transport.read_system()
                epoch_ms = system.get("time", {}).get("epoch_ms")
                if not isinstance(epoch_ms, int):
                    raise WorldControlError("Android system readback has no epoch_ms")
                active_app_backend.begin_scene(args.scene_id, epoch_ms)
                if args.target == "all":
                    result = {
                        "protocol": "osnativeworld.world.readback.v1",
                        "target": "all",
                        "system": system,
                        "apps": {
                            app_id: controller.execute(ReadbackCommand(app_id))["state"]
                            for app_id in APP_IDS
                        },
                    }
                else:
                    result = controller.execute(ReadbackCommand(args.target))
        _print_json(output, result)
        return 0
    except ReceiptError as exc:
        _print_json(errors, exc.receipt)
        return 3 if exc.receipt.get("status") == "environment_invalid" else 2
    except (
        AppBackendError,
        CatalogError,
        ProtocolValidationError,
        WorldControlError,
        ValueError,
    ) as exc:
        _print_json(
            errors,
            {
                "protocol": "osnativeworld.world.error.v1",
                "status": "invalid_request",
                "error": str(exc),
            },
        )
        return 2


class _NoopTransport:
    """Only lets ``list`` share the same controller without opening ADB."""

    def __getattr__(self, name: str) -> Any:
        raise AssertionError(f"list unexpectedly used transport method {name}")


if __name__ == "__main__":
    raise SystemExit(main())

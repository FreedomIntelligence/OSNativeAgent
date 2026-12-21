from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor, as_completed
import hashlib
import importlib
import json
import os
import re
import shutil
import subprocess
import sys
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Mapping, Sequence

from osnativeworld.android_bridge import parse_bundle_output
from osnativeworld.android_os_bridge import AndroidOSBridge

from .dynamic_world import ScenarioManifest
from .episode import EpisodeOrchestrator
from .experiment import AgentPresetError, formal_agent_preset_names
from .execution_plan import (
    ExecutionPlanError,
    build_execution_plan,
    load_execution_plan,
)
from .scenario_templates import (
    ScenarioTemplate,
    ScenarioTemplateError,
    expand_parameter_matrix,
)
from .task_spec import TaskSpec, TaskSpecError
from .task_suite import TaskSuite, TaskSuiteError
from .world_catalog import MobileWorldCatalog, WorldCatalogError, WorldProfile


_SERIAL_RE = re.compile(r"^[A-Za-z0-9._:-]+$")


def project_root() -> Path:
    return Path(__file__).resolve().parents[3]


def resolve_adb() -> str:
    explicit = os.environ.get("OSNATIVEWORLD_ADB")
    if explicit:
        return explicit
    for sdk_name in ("ANDROID_SDK_ROOT", "ANDROID_HOME"):
        sdk = os.environ.get(sdk_name)
        if sdk:
            candidate = Path(sdk) / "platform-tools" / "adb"
            if candidate.exists():
                return str(candidate)
    return shutil.which("adb") or "adb"


def _run(command: Sequence[str], *, env: Mapping[str, str] | None = None) -> None:
    rendered = " ".join(command)
    print(f"+ {rendered}", flush=True)
    try:
        completed = subprocess.run(command, env=env, check=False)
    except OSError as exc:
        raise WorldCatalogError(f"cannot execute {command[0]}: {exc}") from exc
    if completed.returncode != 0:
        raise WorldCatalogError(f"command failed with exit code {completed.returncode}: {rendered}")


def _adb_capture(serial: str, *arguments: str, timeout: float = 10.0) -> tuple[int, str]:
    try:
        completed = subprocess.run(
            [resolve_adb(), "-s", serial, *arguments],
            capture_output=True,
            text=True,
            timeout=timeout,
            check=False,
        )
    except (OSError, subprocess.SubprocessError) as exc:
        return 127, str(exc)
    output = (completed.stdout or completed.stderr or "").strip()
    return completed.returncode, output


def _package_status(serial: str, app: Mapping[str, Any]) -> dict[str, Any]:
    package = str(app["package"])
    returncode, package_path = _adb_capture(serial, "shell", "pm", "path", package)
    installed = returncode == 0 and package_path.startswith("package:")
    version_name: str | None = None
    version_code: int | None = None
    if installed:
        _, details = _adb_capture(serial, "shell", "dumpsys", "package", package)
        version_name_match = re.search(r"\bversionName=([^\s]+)", details)
        version_code_match = re.search(r"\bversionCode=(\d+)", details)
        version_name = version_name_match.group(1) if version_name_match else None
        version_code = int(version_code_match.group(1)) if version_code_match else None
    return {
        "id": app["id"],
        "display_name": app["display_name"],
        "package": package,
        "kind": app["kind"],
        "benchmark_role": app.get("benchmark_role"),
        "readiness": app.get("readiness"),
        "installed": installed,
        "version_name": version_name,
        "version_code": version_code,
    }


def doctor_payload(
    catalog: MobileWorldCatalog,
    profile_name: str,
    serial: str,
    *,
    app_ids: Sequence[str] | None = None,
) -> dict[str, Any]:
    if not _SERIAL_RE.fullmatch(serial):
        raise WorldCatalogError("ADB serial contains unsupported characters")
    profile = catalog.profile(profile_name)
    selected_ids = tuple(app_ids) if app_ids is not None else profile.app_ids
    returncode, state = _adb_capture(serial, "get-state")
    device_ready = returncode == 0 and state == "device"
    device: dict[str, Any] = {"serial": serial, "ready": device_ready, "state": state}
    if device_ready:
        for key, prop in (
            ("fingerprint", "ro.build.fingerprint"),
            ("sdk", "ro.build.version.sdk"),
            ("model", "ro.product.model"),
        ):
            _, value = _adb_capture(serial, "shell", "getprop", prop)
            device[key] = value
    apps = [
        _package_status(serial, catalog.app(app_id))
        if device_ready
        else {
            "id": app_id,
            "display_name": catalog.app(app_id)["display_name"],
            "package": catalog.app(app_id)["package"],
            "kind": catalog.app(app_id)["kind"],
            "benchmark_role": catalog.app(app_id).get("benchmark_role"),
            "readiness": catalog.app(app_id).get("readiness"),
            "installed": False,
            "version_name": None,
            "version_code": None,
        }
        for app_id in selected_ids
    ]
    missing = [item["id"] for item in apps if not item["installed"]]
    selected_set = set(selected_ids)
    managed_extra_apps: list[dict[str, Any]] = []
    if device_ready:
        for app_id, app in catalog.apps.items():
            if app_id in selected_set:
                continue
            if app.get("isolation_exempt") is True:
                continue
            status = _package_status(serial, app)
            if status["installed"]:
                managed_extra_apps.append(status)
    ready = device_ready and not missing
    isolated = device_ready and not managed_extra_apps
    return {
        "schema_version": 1,
        "catalog_id": catalog.raw["catalog_id"],
        "profile": profile.name,
        "install_mode": profile.install_mode,
        "ready": ready,
        "isolated": isolated,
        "benchmark_ready": ready and isolated,
        "device": device,
        "apps": apps,
        "missing_apps": missing,
        "managed_extra_apps": managed_extra_apps,
    }


def _write_json(path: Path, payload: Mapping[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(
        json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )


def initialize_profile(
    catalog: MobileWorldCatalog,
    profile: WorldProfile,
    *,
    serial: str,
    build_mode: str,
    artifact_dir: Path,
    clean: bool = False,
) -> dict[str, Any]:
    root = project_root()
    env = dict(os.environ)
    env["ADB_SERIAL"] = serial
    removed_managed_apps: list[str] = []

    if clean and profile.install_mode == "device":
        selected = set(profile.app_ids)
        for app_id, app in catalog.apps.items():
            if app_id in selected:
                continue
            if app.get("isolation_exempt") is True:
                continue
            status = _package_status(serial, app)
            if not status["installed"]:
                continue
            returncode, output = _adb_capture(
                serial, "uninstall", str(app["package"]), timeout=30.0
            )
            if returncode != 0 or "Success" not in output:
                raise WorldCatalogError(
                    f"cannot remove managed App outside profile: {app_id}: {output}"
                )
            removed_managed_apps.append(app_id)

    frozen_installer_profile = profile.name in {"dynamicworld-13", "osnative-18"}
    if frozen_installer_profile:
        command = [
            str(root / "scripts" / "install_apks.sh"),
            "--serial",
            serial,
            "--profile",
            profile.name,
        ]
        if build_mode == "skip":
            command.append("--no-build")
        command.append("--fresh" if clean else "--reset")
        _run(command, env=env)

    if profile.first_party and not frozen_installer_profile:
        selectors = ",".join(
            str(catalog.app(app_id)["install_selector"]) for app_id in profile.first_party
        )
        command = [str(root / "scripts" / "install_apks.sh")]
        if build_mode == "skip":
            command.extend(["--no-build", "--apps", selectors])
        elif build_mode == "force":
            command.extend(["--build", selectors])
        else:
            command.extend(["--apps", selectors])
        if clean:
            command.append("--clean-install")
        _run(command, env=env)

    if profile.external and not frozen_installer_profile:
        phoneworld_apps = [
            app_id
            for app_id in profile.external
            if catalog.app(app_id).get("kind") == "phoneworld_adapted"
        ]
        upstream_apps = [
            app_id for app_id in profile.external if app_id not in set(phoneworld_apps)
        ]
        if upstream_apps:
            selectors = ",".join(
                str(catalog.app(app_id)["install_selector"]) for app_id in upstream_apps
            )
            command = [
                str(root / "scripts" / "install_mobile_world_apps.sh"),
                "--serial",
                serial,
                "--apps",
                selectors,
            ]
            if profile.install_mode == "download_only":
                command.append("--download-only")
            elif clean:
                command.append("--clean-install")
            _run(command, env=env)
        if phoneworld_apps:
            selectors = ",".join(
                str(catalog.app(app_id)["install_selector"]) for app_id in phoneworld_apps
            )
            command = [
                str(root / "scripts" / "install_phoneworld_apps.sh"),
                "--serial",
                serial,
                "--apps",
                selectors,
            ]
            if clean:
                command.append("--clean-install")
            _run(command, env=env)

    if profile.install_mode == "device":
        payload = doctor_payload(catalog, profile.name, serial)
        if not payload["ready"]:
            raise WorldCatalogError(
                f"profile installation finished but device is not healthy; missing Apps: "
                f"{payload['missing_apps']}"
            )
    else:
        payload = {
            "schema_version": 1,
            "catalog_id": catalog.raw["catalog_id"],
            "profile": profile.name,
            "install_mode": profile.install_mode,
            "ready": True,
            "isolated": True,
            "benchmark_ready": True,
            "device": None,
            "apps": [dict(catalog.app(app_id)) for app_id in profile.app_ids],
            "missing_apps": [],
            "managed_extra_apps": [],
        }
    payload["initialized_at"] = datetime.now(timezone.utc).isoformat()
    payload["removed_managed_apps"] = removed_managed_apps
    payload["benchmark_sources"] = catalog.raw.get("benchmark_sources", [])
    payload["scenario_ids"] = list(catalog.compatible_scenario_ids(profile.name))
    manifest_path = artifact_dir / "environment_manifest.json"
    _write_json(manifest_path, payload)
    print(f"Environment manifest: {manifest_path}")
    return payload


def _cmd_validate(args: argparse.Namespace, catalog: MobileWorldCatalog) -> int:
    print(
        json.dumps(
            {
                "valid": True,
                "catalog_id": catalog.raw["catalog_id"],
                "apps": len(catalog.apps),
                "profiles": len(catalog.profiles),
                "scenarios": len(catalog.scenario_runners),
                "adapters": len(catalog.world_adapters),
                "tasks": len(catalog.task_specs),
            },
            indent=2,
            sort_keys=True,
        )
    )
    return 0


def _cmd_catalog(args: argparse.Namespace, catalog: MobileWorldCatalog) -> int:
    if args.profile:
        payload: Any = catalog.profile_payload(args.profile)
    else:
        payload = {
            "catalog_id": catalog.raw["catalog_id"],
            "phone_roster": catalog.raw.get("phone_roster"),
            "profiles": {
                name: catalog.profile_payload(name) for name in catalog.profiles
            },
            "scenario_families": catalog.raw.get("scenario_families", []),
        }
    print(json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True))
    return 0


def _cmd_doctor(args: argparse.Namespace, catalog: MobileWorldCatalog) -> int:
    payload = doctor_payload(catalog, args.profile, args.serial)
    print(json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True))
    return 0 if payload["benchmark_ready" if args.strict else "ready"] else 1


def _canonical_file_hash(path: Path) -> str:
    try:
        payload = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise WorldCatalogError(f"cannot load canonical state artifact {path}: {exc}") from exc
    rendered = json.dumps(
        payload,
        ensure_ascii=False,
        separators=(",", ":"),
        sort_keys=True,
    )
    return hashlib.sha256(rendered.encode("utf-8")).hexdigest()


def readiness_payload(
    catalog: MobileWorldCatalog,
    *,
    profile_name: str,
    serials: Sequence[str],
    snapshot: str,
    acceptance_result: str | Path,
) -> dict[str, Any]:
    if not serials or len(serials) != len(set(serials)):
        raise WorldCatalogError("readiness serials must be non-empty and unique")
    if not re.fullmatch(r"[A-Za-z0-9._-]+", snapshot):
        raise WorldCatalogError("snapshot name contains unsupported characters")
    worker_results: list[dict[str, Any]] = []
    for serial in serials:
        health = doctor_payload(catalog, profile_name, serial)
        returncode, output = _adb_capture(
            serial, "emu", "avd", "snapshot", "list", timeout=30.0
        )
        snapshot_present = returncode == 0 and bool(
            re.search(rf"(?m)^--\s+{re.escape(snapshot)}\s+", output)
        )
        worker_results.append(
            {
                "serial": serial,
                "benchmark_ready": bool(health["benchmark_ready"]),
                "isolated": bool(health["isolated"]),
                "missing_apps": list(health["missing_apps"]),
                "managed_extra_apps": [
                    item["id"] for item in health["managed_extra_apps"]
                ],
                "snapshot": snapshot,
                "snapshot_present": snapshot_present,
                "ready": bool(health["benchmark_ready"] and snapshot_present),
            }
        )

    acceptance_path = Path(acceptance_result).resolve()
    try:
        aggregate = json.loads(acceptance_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise WorldCatalogError(
            f"cannot load acceptance result {acceptance_path}: {exc}"
        ) from exc
    if not isinstance(aggregate, Mapping) or aggregate.get("schema_version") != 1:
        raise WorldCatalogError("acceptance result must be a schema_version 1 object")
    run_entries = aggregate.get("results")
    if not isinstance(run_entries, list) or not run_entries:
        raise WorldCatalogError("acceptance result must contain non-empty results")

    artifact_errors: list[str] = []
    acceptance_workers: set[str] = set()
    state_groups: dict[str, dict[str, list[str]]] = {}
    for index, item in enumerate(run_entries):
        if not isinstance(item, Mapping):
            artifact_errors.append(f"results[{index}] is not an object")
            continue
        serial = str(item.get("serial", ""))
        task_id = str(item.get("task_id", ""))
        acceptance_workers.add(serial)
        result_path_raw = item.get("result_path")
        if not item.get("passed") or not isinstance(result_path_raw, str):
            artifact_errors.append(f"results[{index}] did not pass or has no result_path")
            continue
        result_path = Path(result_path_raw)
        if not result_path.is_absolute():
            result_path = (acceptance_path.parent / result_path).resolve()
        try:
            run_result = json.loads(result_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            artifact_errors.append(f"cannot load {result_path}: {exc}")
            continue
        if not run_result.get("passed"):
            artifact_errors.append(f"run result is not passed: {result_path}")
            continue
        world_dir = result_path.parent / "world"
        initial_path = world_dir / "canonical_initial_state.json"
        final_path = world_dir / "canonical_final_state.json"
        try:
            initial_hash = _canonical_file_hash(initial_path)
            final_hash = _canonical_file_hash(final_path)
        except WorldCatalogError as exc:
            artifact_errors.append(str(exc))
            continue
        group = state_groups.setdefault(task_id, {"initial": [], "final": []})
        group["initial"].append(initial_hash)
        group["final"].append(final_hash)

    determinism = {
        task_id: {
            "run_count": len(values["initial"]),
            "initial_hashes": sorted(set(values["initial"])),
            "final_hashes": sorted(set(values["final"])),
            "deterministic": len(values["initial"]) >= 2
            and len(set(values["initial"])) == 1
            and len(set(values["final"])) == 1,
        }
        for task_id, values in sorted(state_groups.items())
    }
    requested_workers = set(serials)
    workers_covered = requested_workers.issubset(acceptance_workers)
    deterministic = bool(determinism) and all(
        item["deterministic"] for item in determinism.values()
    )
    acceptance_ready = bool(
        aggregate.get("passed")
        and workers_covered
        and not artifact_errors
        and deterministic
    )
    ready = all(item["ready"] for item in worker_results) and acceptance_ready
    return {
        "schema_version": 1,
        "catalog_id": catalog.raw["catalog_id"],
        "profile": catalog.resolve_profile_name(profile_name),
        "snapshot": snapshot,
        "ready": ready,
        "workers": worker_results,
        "acceptance": {
            "path": str(acceptance_path),
            "passed": bool(aggregate.get("passed")),
            "workers_covered": workers_covered,
            "artifact_errors": artifact_errors,
            "determinism": determinism,
            "ready": acceptance_ready,
        },
    }


def _cmd_readiness(args: argparse.Namespace, catalog: MobileWorldCatalog) -> int:
    serials = [item.strip() for item in args.serials.split(",") if item.strip()]
    payload = readiness_payload(
        catalog,
        profile_name=args.profile,
        serials=serials,
        snapshot=args.snapshot,
        acceptance_result=args.acceptance_result,
    )
    if args.output:
        _write_json(Path(args.output), payload)
    print(json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True))
    return 0 if payload["ready"] else 1


def _cmd_init(args: argparse.Namespace, catalog: MobileWorldCatalog) -> int:
    profile = catalog.profile(args.profile)
    artifact_dir = (
        Path(args.artifact_dir)
        if args.artifact_dir
        else project_root() / "build" / "mobile-world" / profile.name
    )
    payload = initialize_profile(
        catalog,
        profile,
        serial=args.serial,
        build_mode=args.build_mode,
        artifact_dir=artifact_dir,
        clean=args.clean,
    )
    print(json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True))
    return 0


def _cmd_list_scenarios(args: argparse.Namespace, catalog: MobileWorldCatalog) -> int:
    payload = []
    for scenario_id, runner in catalog.scenario_runners.items():
        manifest = ScenarioManifest.load(catalog.manifest_path(scenario_id))
        payload.append(
            {
                "scenario_id": scenario_id,
                "profile": runner["profile"],
                "required_apps": runner["required_apps"],
                "start_time_ms": manifest.start_time_ms,
                "end_time_ms": max(item.at_ms for item in manifest.checkpoints),
                "transitions": len(manifest.transitions),
                "checkpoints": len(manifest.checkpoints),
            }
        )
    print(json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True))
    return 0


def _cmd_list_tasks(args: argparse.Namespace, catalog: MobileWorldCatalog) -> int:
    payload = []
    for task_id, entry in catalog.task_specs.items():
        task = TaskSpec.load(catalog.task_path(task_id))
        payload.append(
            {
                **task.public_payload(),
                "benchmark_status": task.benchmark_status,
                "annotations": task.annotations.to_dict(),
                "adapter_id": task.adapter_id,
                "profile": task.profile,
                "required_apps": list(task.required_apps),
                "capability_axes": list(task.capability_axes),
                "tags": list(task.tags),
                # Developer/evaluator inspection only.  This field is not
                # written to public/task.json or delivered to an Agent.
                "evaluator_context": dict(task.agent_context),
                "scenario_id": task.load_scenario().scenario_id,
                "source_path": str(catalog.task_path(task_id)),
                "catalog_status": entry.get("benchmark_status"),
            }
        )
    print(json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True))
    return 0


def _cmd_list_task_packs(args: argparse.Namespace, catalog: MobileWorldCatalog) -> int:
    payload = [
        {
            "id": pack_id,
            "description": entry.get("description", ""),
            "task_ids": list(entry.get("task_ids", [])),
        }
        for pack_id, entry in catalog.task_packs.items()
    ]
    print(json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True))
    return 0


def _cmd_run(args: argparse.Namespace, catalog: MobileWorldCatalog) -> int:
    runner = catalog.scenario(args.scenario)
    required_apps = tuple(runner.get("required_apps", []))
    health = doctor_payload(
        catalog,
        str(runner["profile"]),
        args.serial,
        app_ids=required_apps,
    )
    if not health["ready"]:
        raise WorldCatalogError(
            f"scenario {args.scenario} cannot start; missing Apps: {health['missing_apps']}. "
            f"Run scripts/worldctl.sh init --profile {runner['profile']} first."
        )
    manifest_path = catalog.manifest_path(args.scenario)
    manifest = ScenarioManifest.load(manifest_path)
    artifact_dir = (
        Path(args.artifact_dir)
        if args.artifact_dir
        else project_root()
        / "build"
        / "mobile-world"
        / "runs"
        / f"{args.scenario}-{datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')}"
    )
    module = importlib.import_module(str(runner["module"]))
    module_main = getattr(module, "main", None)
    if not callable(module_main):
        raise WorldCatalogError(f"scenario module has no callable main(): {runner['module']}")
    module_args = [
        "--scenario",
        str(manifest_path),
        "--artifact-dir",
        str(artifact_dir),
        "--serial",
        args.serial,
    ]
    targets = args.advance_to or sorted(
        {checkpoint.at_ms for checkpoint in manifest.checkpoints if checkpoint.at_ms > manifest.start_time_ms}
    )
    for target in targets:
        module_args.extend(["--advance-to", str(target)])
    result = int(module_main(module_args))
    print(f"Scenario artifacts: {artifact_dir}")
    return result


def _cmd_snapshot(args: argparse.Namespace, catalog: MobileWorldCatalog) -> int:
    if not _SERIAL_RE.fullmatch(args.serial):
        raise WorldCatalogError("ADB serial contains unsupported characters")
    name = getattr(args, "name", None)
    if name is not None and not re.fullmatch(r"[A-Za-z0-9._-]+", name):
        raise WorldCatalogError("snapshot name contains unsupported characters")
    if args.snapshot_command == "list":
        returncode, output = _adb_capture(args.serial, "emu", "avd", "snapshot", "list")
    elif args.snapshot_command == "save":
        health = doctor_payload(catalog, args.profile, args.serial)
        if not health["benchmark_ready"]:
            extras = [item["id"] for item in health["managed_extra_apps"]]
            raise WorldCatalogError(
                "refusing to freeze a non-isolated profile; "
                f"missing={health['missing_apps']} extra_catalog_apps={extras}"
            )
        returncode, output = _adb_capture(
            args.serial, "emu", "avd", "snapshot", "save", name, timeout=120.0
        )
    else:
        _restore_snapshot(args.serial, str(name))
        returncode, output = 0, "OK"
    print(output)
    if returncode != 0 or "KO:" in output:
        raise WorldCatalogError(f"emulator snapshot {args.snapshot_command} failed")
    return 0


def _load_task(args: argparse.Namespace, catalog: MobileWorldCatalog) -> TaskSpec:
    if args.task_file:
        task = TaskSpec.load(args.task_file)
    else:
        task = TaskSpec.load(catalog.task_path(args.task_id))
    task.validate_against(
        known_profiles=set(catalog.profiles),
        known_adapters=set(catalog.world_adapters),
        known_apps=set(catalog.apps),
        known_capabilities=set(catalog.raw.get("capability_axes", [])),
    )
    return task


def _restore_snapshot(serial: str, snapshot: str) -> None:
    if not re.fullmatch(r"[A-Za-z0-9._-]+", snapshot):
        raise WorldCatalogError("snapshot name contains unsupported characters")
    returncode, output = _adb_capture(
        serial, "emu", "avd", "snapshot", "load", snapshot, timeout=120.0
    )
    if returncode != 0 or "KO:" in output:
        raise WorldCatalogError(f"cannot restore snapshot {snapshot}: {output}")
    deadline = time.monotonic() + 60.0
    stable_checks = 0
    reconnect_attempts = 0
    while time.monotonic() < deadline:
        state_code, state = _adb_capture(serial, "get-state", timeout=3.0)
        if "offline" in state.lower() and reconnect_attempts < 3:
            _adb_capture(serial, "reconnect", "offline", timeout=5.0)
            reconnect_attempts += 1
        boot_code, boot = _adb_capture(
            serial, "shell", "getprop", "sys.boot_completed", timeout=3.0
        )
        package_code, package_output = _adb_capture(
            serial,
            "shell",
            "cmd",
            "package",
            "path",
            "android",
            timeout=5.0,
        )
        healthy = (
            state_code == 0
            and state == "device"
            and boot_code == 0
            and boot == "1"
            and package_code == 0
            and "package:" in package_output
        )
        stable_checks = stable_checks + 1 if healthy else 0
        if stable_checks >= 3:
            _synchronize_device_clock(serial)
            return
        time.sleep(1.0)
    raise WorldCatalogError(f"device did not return after snapshot restore: {serial}")


def _synchronize_device_clock(serial: str) -> None:
    """Repair the wall-clock rollback caused by loading an emulator snapshot.

    Android snapshots restore ``System.currentTimeMillis()`` as well as App
    state.  A durable notification posted after that restore can therefore
    carry a timestamp older than the delegation that is about to be created on
    the host.  The event fanout correctly rejects such an event as historical,
    which would silently remove the callback treatment from the episode.

    Clock repair belongs to the evaluator setup plane: it runs before world
    reset and before either formal Agent starts, and is never model-visible.
    ``cmd alarm set-time`` is a fixed Android shell contract available on the
    benchmark's userdebug emulator; no root or App-private provider is used.
    """

    max_skew_ms = 5_000
    last_error = "unknown"
    for _ in range(3):
        target_ms = int(time.time() * 1_000)
        set_code, set_output = _adb_capture(
            serial,
            "shell",
            "cmd",
            "alarm",
            "set-time",
            str(target_ms),
            timeout=5.0,
        )
        if set_code != 0:
            last_error = f"set-time failed: {set_output}"
            time.sleep(0.2)
            continue
        read_code, raw_device_ms = _adb_capture(
            serial,
            "shell",
            "date",
            "+%s%3N",
            timeout=5.0,
        )
        try:
            device_ms = int(raw_device_ms)
        except ValueError:
            last_error = f"invalid device clock readback: {raw_device_ms!r}"
            time.sleep(0.2)
            continue
        if read_code != 0:
            last_error = f"device clock readback failed: {raw_device_ms}"
            time.sleep(0.2)
            continue
        host_ms = int(time.time() * 1_000)
        skew_ms = abs(device_ms - host_ms)
        if skew_ms <= max_skew_ms:
            return
        last_error = f"device clock skew remains {skew_ms}ms"
        time.sleep(0.2)
    raise WorldCatalogError(
        f"device clock did not synchronize after snapshot restore: {serial}: {last_error}"
    )


def _scenario_owns_connectivity(manifest: ScenarioManifest) -> bool:
    """Return whether the scenario explicitly owns Android connectivity.

    Snapshot state is not part of an ordinary task's public world contract. A
    connectivity-focused scenario, however, must be allowed to seed airplane
    mode itself so the evaluator does not erase the condition under test.
    """

    android = manifest.initial_state.get("android")
    return isinstance(android, Mapping) and isinstance(
        android.get("connectivity"), Mapping
    )


def _ensure_default_episode_connectivity(serial: str) -> None:
    """Restore the connected default for scenarios that do not own networking.

    Emulator snapshots preserve airplane mode. A snapshot captured after a
    connectivity task can therefore make unrelated Hotel, Messages, Calendar,
    Health, Smart Home, or Food UI read-only/offline. This evaluator-only reset
    runs before App/world reset and before either formal Agent starts. The
    Harness framework monitor supplies the readback; no model-visible event or
    task-specific fact is injected.
    """

    mode_code, mode = _adb_capture(
        serial, "shell", "cmd", "connectivity", "airplane-mode", timeout=5.0
    )
    normalized_mode = mode.strip().lower()
    if mode_code != 0 or normalized_mode not in {"enabled", "disabled"}:
        raise WorldCatalogError(
            f"cannot read airplane mode before episode: {serial}: {mode}"
        )
    if normalized_mode == "enabled":
        disable_code, disable_output = _adb_capture(
            serial,
            "shell",
            "cmd",
            "connectivity",
            "airplane-mode",
            "disable",
            timeout=10.0,
        )
        if disable_code != 0:
            raise WorldCatalogError(
                f"cannot restore default episode connectivity: {serial}: "
                f"{disable_output}"
            )

    start_code, start_output = _adb_capture(
        serial,
        "shell",
        "content",
        "call",
        "--uri",
        "content://com.dynamicworld.harness.provider/system",
        "--method",
        "system_monitor_start",
        timeout=10.0,
    )
    if start_code != 0:
        raise WorldCatalogError(
            f"cannot start connectivity readback monitor: {serial}: {start_output}"
        )

    deadline = time.monotonic() + 30.0
    last_state: Mapping[str, Any] = {}
    last_error = "unknown"
    while time.monotonic() < deadline:
        state_code, state_output = _adb_capture(
            serial,
            "shell",
            "content",
            "call",
            "--uri",
            "content://com.dynamicworld.harness.provider/system",
            "--method",
            "system_get_state",
            timeout=10.0,
        )
        if state_code == 0:
            try:
                last_state = parse_bundle_output(state_output)
            except ValueError as exc:
                last_error = f"invalid framework state readback: {exc}"
            else:
                if (
                    last_state.get("ok") is True
                    and last_state.get("airplane_mode") is False
                    and last_state.get("network_available") is True
                ):
                    return
                last_error = f"framework connectivity has not settled: {last_state!r}"
        else:
            last_error = f"framework state readback failed: {state_output}"
        time.sleep(0.5)
    raise WorldCatalogError(
        f"default episode connectivity did not settle: {serial}: {last_error}"
    )


def _prepare_episode_connectivity(serial: str, task: TaskSpec) -> None:
    manifest = ScenarioManifest.load(task.scenario_path)
    if not _scenario_owns_connectivity(manifest):
        _ensure_default_episode_connectivity(serial)


def _cmd_episode_run(args: argparse.Namespace, catalog: MobileWorldCatalog) -> int:
    task = _load_task(args, catalog)
    if args.snapshot:
        _restore_snapshot(args.serial, args.snapshot)
    _prepare_episode_connectivity(args.serial, task)
    health = doctor_payload(catalog, task.profile, args.serial)
    required_missing = [
        app_id for app_id in task.required_apps if app_id in health["missing_apps"]
    ]
    if not health["device"]["ready"] or required_missing:
        raise WorldCatalogError(
            f"episode device is not ready; missing required Apps: {required_missing}"
        )
    if args.strict and not health["benchmark_ready"]:
        extras = [item["id"] for item in health["managed_extra_apps"]]
        raise WorldCatalogError(f"strict episode isolation failed; extra Apps: {extras}")
    agent_command = _agent_command_argument(args.agent_command_json)
    artifact_dir = (
        Path(args.artifact_dir)
        if args.artifact_dir
        else project_root()
        / "build"
        / "mobile-world"
        / "episodes"
        / f"{task.task_id}-{datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')}"
    )
    result = EpisodeOrchestrator(
        catalog,
        task,
        serial=args.serial,
        artifact_dir=artifact_dir,
        adb_path=args.adb_path,
        avd_snapshot=args.snapshot,
    ).run(agent_command=agent_command, agent_preset=args.agent_preset)
    print(json.dumps(result, ensure_ascii=False, indent=2, sort_keys=True))
    print(f"Episode artifacts: {artifact_dir}")
    return 0 if result["passed"] else 1


def _json_object_argument(raw: str | None, label: str) -> dict[str, Any]:
    if not raw:
        return {}
    try:
        value = json.loads(raw)
    except json.JSONDecodeError as exc:
        raise WorldCatalogError(f"invalid {label}: {exc}") from exc
    if not isinstance(value, dict):
        raise WorldCatalogError(f"{label} must be a JSON object")
    return value


def _cmd_generate_tasks(args: argparse.Namespace, catalog: MobileWorldCatalog) -> int:
    template = ScenarioTemplate.load(args.template)
    fixed = _json_object_argument(args.set_json, "--set-json")
    matrix_raw = _json_object_argument(args.matrix_json, "--matrix-json")
    matrix: dict[str, Sequence[Any]] = {}
    for name, values in matrix_raw.items():
        if isinstance(values, (str, bytes)) or not isinstance(values, list):
            raise WorldCatalogError(f"matrix parameter {name} must be a JSON array")
        matrix[name] = values
    parameter_sets = expand_parameter_matrix(
        template,
        matrix,
        fixed=fixed,
        max_cases=args.max_cases,
    )
    output_root = Path(args.output_dir)
    generated = []
    task_ids: set[str] = set()
    for parameters in parameter_sets:
        _, task_raw, _ = template.compile(parameters)
        task_id = str(task_raw["task_id"])
        if task_id in task_ids:
            raise WorldCatalogError(
                "template matrix generated duplicate task ids; include varying parameters in task_id"
            )
        task_ids.add(task_id)
    task_ids.clear()
    for parameters in parameter_sets:
        output_dir = template.compile_to(
            output_root,
            parameters,
            overwrite=args.overwrite,
        )
        task = TaskSpec.load(output_dir / "task.json")
        task_ids.add(task.task_id)
        task.validate_against(
            known_profiles=set(catalog.profiles),
            known_adapters=set(catalog.world_adapters),
            known_apps=set(catalog.apps),
            known_capabilities=set(catalog.raw.get("capability_axes", [])),
        )
        generated.append(
            {
                "task_id": task.task_id,
                "task_file": str(output_dir / "task.json"),
                "scenario_file": str(output_dir / "scenario.json"),
                "parameters": parameters,
            }
        )
    index = {
        "schema_version": 1,
        "template_id": template.template_id,
        "generated_count": len(generated),
        "tasks": generated,
    }
    _write_json(output_root / "task_matrix.json", index)
    print(json.dumps(index, ensure_ascii=False, indent=2, sort_keys=True))
    return 0


def _cmd_generate_suite(args: argparse.Namespace, catalog: MobileWorldCatalog) -> int:
    suite = TaskSuite.load(args.suite)
    expanded = suite.expand(max_cases=args.max_cases)
    output_root = Path(args.output_dir)
    preflight: list[tuple[Any, Mapping[str, Any], str]] = []
    task_ids: set[str] = set()
    for family, parameters in expanded:
        _, task_raw, _ = family.template.compile(parameters)
        task_id = str(task_raw["task_id"])
        if task_id in task_ids:
            raise WorldCatalogError(f"suite generated duplicate task id: {task_id}")
        task_ids.add(task_id)
        preflight.append((family, parameters, task_id))

    generated: list[dict[str, Any]] = []
    family_counts: dict[str, int] = {}
    for family, parameters, expected_task_id in preflight:
        output_dir = family.template.compile_to(
            output_root,
            parameters,
            overwrite=args.overwrite,
        )
        task = TaskSpec.load(output_dir / "task.json")
        if task.task_id != expected_task_id:
            raise WorldCatalogError(
                f"suite task id changed between preflight and write: {expected_task_id}"
            )
        task.validate_against(
            known_profiles=set(catalog.profiles),
            known_adapters=set(catalog.world_adapters),
            known_apps=set(catalog.apps),
            known_capabilities=set(catalog.raw.get("capability_axes", [])),
        )
        family_counts[family.family_id] = family_counts.get(family.family_id, 0) + 1
        generated.append(
            {
                "task_id": task.task_id,
                "task_file": str(output_dir / "task.json"),
                "scenario_file": str(output_dir / "scenario.json"),
                "family_id": family.family_id,
                "template_id": family.template.template_id,
                "parameters": parameters,
            }
        )
    index = {
        "schema_version": 1,
        "suite_id": suite.suite_id,
        "description": suite.description,
        "generated_count": len(generated),
        "family_counts": family_counts,
        "tasks": generated,
    }
    _write_json(output_root / "task_matrix.json", index)
    print(json.dumps(index, ensure_ascii=False, indent=2, sort_keys=True))
    return 0


def _agent_command_argument(raw: str | None) -> list[str] | None:
    if not raw:
        return None
    try:
        parsed = json.loads(raw)
    except json.JSONDecodeError as exc:
        raise WorldCatalogError(f"invalid --agent-command-json: {exc}") from exc
    if (
        not isinstance(parsed, list)
        or not parsed
        or not all(isinstance(item, str) and item for item in parsed)
    ):
        raise WorldCatalogError("--agent-command-json must be a non-empty JSON string array")
    return parsed


def _cmd_plan_runs(args: argparse.Namespace, catalog: MobileWorldCatalog) -> int:
    task_files = list(args.task_file or [])
    for task_id in args.task_id or []:
        task_files.append(str(catalog.task_path(task_id)))
    for pack_id in args.task_pack or []:
        for task_id in catalog.task_pack(pack_id).get("task_ids", []):
            task_files.append(str(catalog.task_path(str(task_id))))
    if args.task_matrix:
        matrix = _json_object_argument(
            Path(args.task_matrix).read_text(encoding="utf-8"),
            "task matrix",
        )
        for item in matrix.get("tasks", []):
            if not isinstance(item, Mapping) or not isinstance(item.get("task_file"), str):
                raise WorldCatalogError("task matrix contains an invalid task entry")
            task_files.append(str(item["task_file"]))
    if not task_files:
        raise WorldCatalogError("plan-runs requires --task-file, --task-id, or --task-matrix")
    for task_file in task_files:
        task = TaskSpec.load(task_file)
        task.validate_against(
            known_profiles=set(catalog.profiles),
            known_adapters=set(catalog.world_adapters),
            known_apps=set(catalog.apps),
            known_capabilities=set(catalog.raw.get("capability_axes", [])),
        )
    serials = [item.strip() for item in args.serials.split(",") if item.strip()]
    plan = build_execution_plan(
        task_files,
        serials,
        repeats=args.repeats,
        artifact_root=args.artifact_root,
        snapshot=args.snapshot,
    )
    output = Path(args.output)
    _write_json(output, plan)
    print(json.dumps(plan, ensure_ascii=False, indent=2, sort_keys=True))
    return 0


def _preflight_run_plan_device_workspaces(
    assignments: Sequence[Mapping[str, Any]],
    *,
    agent_preset: str | None,
    adb_path: str | None,
) -> None:
    """Verify each restored device image can host the formal OS-native Agent.

    Benchmark App readiness and the device-resident execution workspace are
    independent contracts.  Checking the latter here prevents a missing or
    stale workspace snapshot from producing a queue of invalid episode
    artifacts.  GUI and external development Agents do not depend on this
    workspace and therefore deliberately skip this preflight.
    """

    if agent_preset != "os_native":
        return

    workspace_package = (
        os.environ.get("OSNATIVEWORLD_DEVICE_WORKSPACE_PACKAGE", "").strip()
        or "com.termux"
    )
    adb = adb_path or resolve_adb()
    checked: set[tuple[str, str | None]] = set()
    for assignment in assignments:
        serial = str(assignment["serial"])
        raw_snapshot = assignment.get("snapshot")
        snapshot = str(raw_snapshot) if raw_snapshot is not None else None
        identity = (serial, snapshot)
        if identity in checked:
            continue
        checked.add(identity)

        if snapshot:
            _restore_snapshot(serial, snapshot)
        try:
            status = AndroidOSBridge(
                adb=adb,
                serial=serial,
                workspace_package=workspace_package,
            ).get_workspace_status()
        except Exception as exc:
            raise WorldCatalogError(
                "OS-native device workspace preflight failed: "
                f"serial={serial} snapshot={snapshot or 'current'} "
                f"package={workspace_package} transport_error="
                f"{type(exc).__name__}: {exc}"
            ) from exc
        if status.get("ready") is not True:
            error = str(status.get("error") or "device_workspace_preflight_failed")
            capabilities = json.dumps(
                status.get("capabilities", {}),
                ensure_ascii=True,
                sort_keys=True,
            )
            raise WorldCatalogError(
                "OS-native device workspace preflight failed: "
                f"serial={serial} snapshot={snapshot or 'current'} "
                f"package={workspace_package} error={error} "
                f"capabilities={capabilities}"
            )


def _bind_paired_plan_agent_preset(
    plan: Mapping[str, Any],
    args: argparse.Namespace,
) -> None:
    """Bind a formal paired plan to its frozen treatment Agent.

    Ordinary development plans keep their existing CLI behavior. A formal
    paired plan, however, must not depend on an operator remembering which
    preset belongs to which crossover file.
    """

    paired_run = plan.get("paired_run")
    if paired_run is None:
        return
    if not isinstance(paired_run, Mapping):
        raise WorldCatalogError("paired run plan metadata must be an object")
    expected = paired_run.get("system")
    if expected not in formal_agent_preset_names():
        raise WorldCatalogError(
            f"paired run plan has unsupported frozen system: {expected}"
        )
    if args.agent_command_json is not None:
        raise WorldCatalogError(
            "paired run plans require the evaluator-owned frozen Agent preset"
        )
    if args.agent_preset is None:
        args.agent_preset = expected
    elif args.agent_preset != expected:
        raise WorldCatalogError(
            "paired run plan treatment mismatch: "
            f"plan={expected} requested={args.agent_preset}"
        )


def _cmd_run_plan(args: argparse.Namespace, catalog: MobileWorldCatalog) -> int:
    plan = load_execution_plan(args.plan)
    _bind_paired_plan_agent_preset(plan, args)
    command = _agent_command_argument(args.agent_command_json)
    grouped: dict[str, list[Mapping[str, Any]]] = {}
    for assignment in plan["assignments"]:
        grouped.setdefault(str(assignment["serial"]), []).append(assignment)

    def run_worker(serial: str, assignments: Sequence[Mapping[str, Any]]) -> list[dict[str, Any]]:
        results: list[dict[str, Any]] = []
        for assignment in assignments:
            try:
                snapshot = assignment.get("snapshot")
                if snapshot:
                    _restore_snapshot(serial, str(snapshot))
                task = TaskSpec.load(str(assignment["task_file"]))
                task.validate_against(
                    known_profiles=set(catalog.profiles),
                    known_adapters=set(catalog.world_adapters),
                    known_apps=set(catalog.apps),
                    known_capabilities=set(catalog.raw.get("capability_axes", [])),
                )
                _prepare_episode_connectivity(serial, task)
                health = doctor_payload(catalog, task.profile, serial)
                if not health["ready"] or (args.strict and not health["benchmark_ready"]):
                    raise WorldCatalogError(
                        f"worker health failed: ready={health['ready']} "
                        f"benchmark_ready={health['benchmark_ready']}"
                    )
                result = EpisodeOrchestrator(
                    catalog,
                    task,
                    serial=serial,
                    artifact_dir=str(assignment["artifact_dir"]),
                    adb_path=args.adb_path,
                    avd_snapshot=(
                        str(snapshot) if snapshot is not None else None
                    ),
                ).run(agent_command=command, agent_preset=args.agent_preset)
                results.append(
                    {
                        "run_id": assignment["run_id"],
                        "task_id": assignment["task_id"],
                        "serial": serial,
                        "agent_preset": args.agent_preset,
                        "passed": bool(result["passed"]),
                        "result_path": str(
                            Path(str(assignment["artifact_dir"])) / "evaluator" / "result.json"
                        ),
                    }
                )
            except Exception as exc:
                results.append(
                    {
                        "run_id": assignment.get("run_id"),
                        "task_id": assignment.get("task_id"),
                        "serial": serial,
                        "passed": False,
                        "error": f"{type(exc).__name__}: {exc}",
                    }
                )
        return results

    all_results: list[dict[str, Any]] = []
    if args.max_workers is not None and args.max_workers <= 0:
        raise WorldCatalogError("--max-workers must be positive")
    _preflight_run_plan_device_workspaces(
        plan["assignments"],
        agent_preset=args.agent_preset,
        adb_path=args.adb_path,
    )
    max_workers = min(args.max_workers or len(grouped), len(grouped))
    with ThreadPoolExecutor(max_workers=max_workers) as executor:
        futures = {
            executor.submit(run_worker, serial, assignments): serial
            for serial, assignments in grouped.items()
        }
        for future in as_completed(futures):
            all_results.extend(future.result())
    all_results.sort(key=lambda item: str(item.get("run_id")))
    passed_count = sum(bool(item["passed"]) for item in all_results)
    aggregate = {
        "schema_version": 1,
        "plan_id": plan.get("plan_id"),
        "run_count": len(all_results),
        "passed_count": passed_count,
        "pass_rate": passed_count / len(all_results),
        "passed": passed_count == len(all_results),
        "results": all_results,
    }
    output = Path(args.output) if args.output else Path(args.plan).with_suffix(".result.json")
    _write_json(output, aggregate)
    print(json.dumps(aggregate, ensure_ascii=False, indent=2, sort_keys=True))
    return 0 if aggregate["passed"] else 1


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="osnativeworld-worldctl",
        description="Initialize, inspect, and run the scalable Dynamic Mobile World",
    )
    parser.add_argument("--catalog", help="Override the mobile-world catalog JSON")
    subparsers = parser.add_subparsers(dest="command", required=True)

    subparsers.add_parser("validate", help="Validate Apps, profiles, modules, and scenarios")

    catalog_parser = subparsers.add_parser("catalog", help="Print classified App inventory")
    catalog_parser.add_argument("--profile")

    doctor_parser = subparsers.add_parser("doctor", help="Check device and required packages")
    doctor_parser.add_argument("--profile", default="benchmark-core")
    doctor_parser.add_argument("--serial", default=os.environ.get("ADB_SERIAL", "emulator-5554"))
    doctor_parser.add_argument(
        "--strict",
        action="store_true",
        help="Also reject catalog-managed Apps outside the selected profile",
    )

    readiness_parser = subparsers.add_parser(
        "readiness",
        help="Gate a worker fleet on profile isolation, snapshots, acceptance, and determinism",
    )
    readiness_parser.add_argument("--profile", default="benchmark-core")
    readiness_parser.add_argument("--serials", required=True)
    readiness_parser.add_argument("--snapshot", required=True)
    readiness_parser.add_argument("--acceptance-result", required=True)
    readiness_parser.add_argument("--output")

    init_parser = subparsers.add_parser("init", help="Install and initialize a profile")
    init_parser.add_argument("--profile", default="benchmark-core")
    init_parser.add_argument("--serial", default=os.environ.get("ADB_SERIAL", "emulator-5554"))
    init_parser.add_argument("--build-mode", choices=("auto", "skip", "force"), default="auto")
    init_parser.add_argument("--artifact-dir")
    init_parser.add_argument(
        "--clean",
        action="store_true",
        help="Reinstall only the selected profile Apps with fresh App data",
    )

    subparsers.add_parser("list-scenarios", help="List runnable real-device scenarios")
    subparsers.add_parser("list-tasks", help="List longitudinal Agent task specs")
    subparsers.add_parser("list-task-packs", help="List curated executable task packs")

    run_parser = subparsers.add_parser("run", help="Run one registered real-device scenario")
    run_parser.add_argument("--scenario", required=True)
    run_parser.add_argument("--serial", default=os.environ.get("ADB_SERIAL", "emulator-5554"))
    run_parser.add_argument("--artifact-dir")
    run_parser.add_argument("--advance-to", type=int, action="append", default=[])

    snapshot_parser = subparsers.add_parser(
        "snapshot", help="List, save, or load Android emulator snapshots"
    )
    snapshot_subparsers = snapshot_parser.add_subparsers(
        dest="snapshot_command", required=True
    )
    snapshot_list = snapshot_subparsers.add_parser("list")
    snapshot_list.add_argument(
        "--serial", default=os.environ.get("ADB_SERIAL", "emulator-5554")
    )
    snapshot_save = snapshot_subparsers.add_parser("save")
    snapshot_save.add_argument("--name", required=True)
    snapshot_save.add_argument("--profile", default="benchmark-core")
    snapshot_save.add_argument(
        "--serial", default=os.environ.get("ADB_SERIAL", "emulator-5554")
    )
    snapshot_load = snapshot_subparsers.add_parser("load")
    snapshot_load.add_argument("--name", required=True)
    snapshot_load.add_argument(
        "--serial", default=os.environ.get("ADB_SERIAL", "emulator-5554")
    )

    episode_parser = subparsers.add_parser(
        "episode-run",
        help="Restore, schedule, and score one longitudinal Agent task",
    )
    task_group = episode_parser.add_mutually_exclusive_group(required=True)
    task_group.add_argument("--task-id")
    task_group.add_argument("--task-file")
    episode_parser.add_argument(
        "--serial", default=os.environ.get("ADB_SERIAL", "emulator-5554")
    )
    episode_parser.add_argument("--snapshot")
    episode_parser.add_argument("--strict", action="store_true")
    episode_parser.add_argument("--artifact-dir")
    episode_parser.add_argument("--adb-path")
    episode_agent = episode_parser.add_mutually_exclusive_group()
    episode_agent.add_argument(
        "--agent-preset",
        choices=formal_agent_preset_names(),
        help="Registered benchmark Agent or external harness preset",
    )
    episode_agent.add_argument(
        "--agent-command-json",
        help=(
            "Untrusted external development Agent argv, "
            'e.g. ["python","-m","my_agent"]'
        ),
    )

    generate_parser = subparsers.add_parser(
        "generate-tasks",
        help="Compile a parameter matrix into validated scenario/task bundles",
    )
    generate_parser.add_argument("--template", required=True)
    generate_parser.add_argument("--output-dir", required=True)
    generate_parser.add_argument("--set-json")
    generate_parser.add_argument("--matrix-json")
    generate_parser.add_argument("--max-cases", type=int, default=1000)
    generate_parser.add_argument("--overwrite", action="store_true")

    suite_parser = subparsers.add_parser(
        "generate-suite",
        help="Compile a validated multi-family task suite into one task matrix",
    )
    suite_parser.add_argument("--suite", required=True)
    suite_parser.add_argument("--output-dir", required=True)
    suite_parser.add_argument("--max-cases", type=int, default=10_000)
    suite_parser.add_argument("--overwrite", action="store_true")

    plan_parser = subparsers.add_parser(
        "plan-runs", help="Assign task repetitions deterministically across emulator workers"
    )
    plan_parser.add_argument("--task-id", action="append")
    plan_parser.add_argument("--task-file", action="append")
    plan_parser.add_argument("--task-pack", action="append")
    plan_parser.add_argument("--task-matrix")
    plan_parser.add_argument("--serials", required=True)
    plan_parser.add_argument("--repeats", type=int, default=1)
    plan_parser.add_argument("--snapshot")
    plan_parser.add_argument("--artifact-root", required=True)
    plan_parser.add_argument("--output", required=True)

    run_plan_parser = subparsers.add_parser(
        "run-plan", help="Run one sequential queue per emulator and workers in parallel"
    )
    run_plan_parser.add_argument("--plan", required=True)
    run_plan_agent = run_plan_parser.add_mutually_exclusive_group()
    run_plan_agent.add_argument(
        "--agent-preset",
        choices=formal_agent_preset_names(),
        help="Registered benchmark Agent or external harness preset",
    )
    run_plan_agent.add_argument(
        "--agent-command-json",
        help="Untrusted external development Agent argv",
    )
    run_plan_parser.add_argument("--strict", action="store_true")
    run_plan_parser.add_argument("--adb-path")
    run_plan_parser.add_argument("--max-workers", type=int)
    run_plan_parser.add_argument("--output")
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        catalog = MobileWorldCatalog.load(args.catalog)
        commands = {
            "validate": _cmd_validate,
            "catalog": _cmd_catalog,
            "doctor": _cmd_doctor,
            "readiness": _cmd_readiness,
            "init": _cmd_init,
            "list-scenarios": _cmd_list_scenarios,
            "list-tasks": _cmd_list_tasks,
            "list-task-packs": _cmd_list_task_packs,
            "run": _cmd_run,
            "snapshot": _cmd_snapshot,
            "episode-run": _cmd_episode_run,
            "generate-tasks": _cmd_generate_tasks,
            "generate-suite": _cmd_generate_suite,
            "plan-runs": _cmd_plan_runs,
            "run-plan": _cmd_run_plan,
        }
        return commands[args.command](args, catalog)
    except (
        WorldCatalogError,
        TaskSpecError,
        ScenarioTemplateError,
        TaskSuiteError,
        ExecutionPlanError,
        AgentPresetError,
        OSError,
    ) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())

from __future__ import annotations

import hashlib
import json
import os
import subprocess
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Mapping, Sequence

from osnativeworld.core.serde import canonical_json
from osnativeworld.benchmark.user_simulator import USER_AGENT_PROMPT_VERSION


EXPERIMENT_MANIFEST_PROTOCOL = "osnativeworld.experiment_manifest.v1"
AGENT_DECLARATION_PROTOCOL = "osnativeworld.experiment_agent.v1"
SOURCE_IDENTITY_PROTOCOL = "osnativeworld.source_identity.v1"
COMMON_RELEASE_PROTOCOL = "osnativeworld.common_release.v1"
RUNTIME_CONFIG_PROTOCOL = "osnativeworld.runtime_config.v1"

_BENCHMARK_STATUS_TO_ANALYSIS_ROLE = {
    "scored_candidate": "semantic_primary",
    "development_candidate": "semantic_development",
    "mechanism_probe": "mechanism_probe",
    "case_study_candidate": "case_study",
    "regression_candidate": "regression",
}


_RELEASE_ROOT_FILES = frozenset({
    "pyproject.toml",
    "uv.lock",
    "apps/registry.yaml",
})
_RELEASE_SOURCE_PREFIXES = ("src/osnativeworld/", "apps/")
_GENERATED_PATH_PARTS = frozenset({
    ".git",
    ".gradle",
    ".pytest_cache",
    ".venv",
    "__pycache__",
    "artifacts",
    "build",
    "captures",
    "logs",
    "node_modules",
    "relatedwork",
    "results",
})
_RUNTIME_PREFIXES = (
    "src/osnativeworld/core/",
    "src/osnativeworld/runtimes/",
    "src/osnativeworld/benchmark/agents/",
)
_RUNTIME_BENCHMARK_FILES = frozenset({
    "src/osnativeworld/benchmark/budget.py",
    "src/osnativeworld/benchmark/experiment.py",
})
_SENSITIVE_CONFIG_MARKERS = (
    "api_key",
    "apikey",
    "authorization",
    "cookie",
    "credential",
    "password",
    "secret",
)
_SENSITIVE_CONFIG_KEYS = frozenset({
    "access_token",
    "bearer_token",
    "id_token",
    "refresh_token",
    "token",
})


class AgentPresetError(ValueError):
    pass


FORMAL_AGENT_PRESETS: dict[str, dict[str, Any]] = {
    "os_native": {
        "module": "osnativeworld.benchmark.agents.current_osnative",
        "system": "os_native",
        "runtime": {
            "agent": "current_osnative.v2",
            "model_config_source": "explicit_dotenv_file",
            "activation": "android_callback+durable_core_event",
            "loop": "structured_tool.v1",
        },
    },
    "gui_polling": {
        "module": "osnativeworld.benchmark.agents.current_gui_polling",
        "system": "gui_polling",
        "runtime": {
            "agent": "current_gui_polling.v2",
            "model_config_source": "explicit_dotenv_file",
            "activation": "initial_task_then_agent_periodic_timer",
            "loop": "structured_tool.v1",
            "polling_policy": "agent_configured_periodic_polling",
            "logical_poll_gate": "evaluator_private_periodic_poll_gate.v1",
        },
    },
    "mobileclaw": {
        "module": "osnativeworld.benchmark.agents.mobileclaw",
        "system": "mobileclaw",
        "trust": "external_harness",
        "runtime": {
            "agent": "mobileclaw.v0.3.1+osnativeworld.v2",
            "model_config_source": "dotenv_or_process_credentials_fixed_model",
            "activation": "initial_task_then_periodic_harness_poll",
            "loop": "mobileclaw.autoagent+device_use_step.v0.3.1",
            "polling_policy": "agent_configured_periodic_polling",
            "logical_poll_gate": "evaluator_private_periodic_poll_gate.v1",
            "upstream_revision": "1c553fdd606474e7275f9b730f196f6020214c60",
            "device_transport": "mobileclaw_adb",
            "generated_python_execution": True,
            "coordinate_scale_mode": "scale_1000",
            "screenshot_longest_side": 1000,
            "budget_accounting": "model_usage+adb_gui_actions",
        },
    },
}


_EXPECTED_POLL_UNSET = object()


def formal_agent_preset_names() -> tuple[str, ...]:
    return tuple(sorted(FORMAL_AGENT_PRESETS))


def resolve_formal_agent_preset(name: str) -> dict[str, Any]:
    try:
        descriptor = FORMAL_AGENT_PRESETS[name]
    except KeyError as exc:
        raise AgentPresetError(f"unknown formal Agent preset: {name}") from exc
    interpreter = Path(__file__).resolve().parents[3] / ".venv" / "bin" / "python"
    if not interpreter.is_file() or not os.access(interpreter, os.X_OK):
        raise AgentPresetError(
            f"formal Agent preset requires repository interpreter: {interpreter}"
        )
    return {
        "mode": "formal_preset",
        "preset": name,
        "trust": str(descriptor.get("trust", "evaluator_owned")),
        "command": [str(interpreter), "-m", str(descriptor["module"])],
        "expected_system": str(descriptor["system"]),
        "expected_runtime": dict(descriptor["runtime"]),
    }


def sha256_bytes(value: bytes) -> str:
    return hashlib.sha256(value).hexdigest()


def sha256_file(path: str | Path) -> str:
    return sha256_bytes(Path(path).read_bytes())


def manifest_hash(value: Any) -> str:
    return sha256_bytes(canonical_json(value).encode("utf-8"))


def _is_release_source_path(relative: str) -> bool:
    normalized = relative.replace("\\", "/").lstrip("./")
    if not normalized or any(
        part in _GENERATED_PATH_PARTS for part in normalized.split("/")
    ):
        return False
    return normalized in _RELEASE_ROOT_FILES or normalized.startswith(
        _RELEASE_SOURCE_PREFIXES
    )


def _discover_release_source_paths(root: Path) -> tuple[tuple[str, ...], str]:
    """List behaviorally relevant source files from the current worktree.

    ``git ls-files`` deliberately includes tracked and untracked, non-ignored
    files.  Reading their current bytes (rather than hashing ``HEAD`` or a
    textual diff) means edits, additions, and deletions all change the source
    identity.  The scope excludes papers, docs, tests, build output, runtime
    artifacts, and local secrets because none of those bytes execute in a
    formal episode.
    """

    try:
        completed = subprocess.run(
            [
                "git",
                "ls-files",
                "--cached",
                "--others",
                "--exclude-standard",
                "-z",
            ],
            cwd=root,
            capture_output=True,
            check=False,
            timeout=30,
        )
    except (OSError, subprocess.TimeoutExpired):
        completed = None
    if completed is not None and completed.returncode == 0:
        candidates = (
            item.decode("utf-8", errors="surrogateescape")
            for item in completed.stdout.split(b"\0")
            if item
        )
        return (
            tuple(sorted(
                relative
                for relative in candidates
                if _is_release_source_path(relative)
                and (root / relative).is_file()
            )),
            "git_worktree",
        )

    return (
        tuple(sorted(
            path.relative_to(root).as_posix()
            for path in root.rglob("*")
            if path.is_file()
            and _is_release_source_path(path.relative_to(root).as_posix())
        )),
        "filesystem_fallback",
    )


def _component_identity(
    records: Mapping[str, str],
    *,
    paths: Sequence[str] | None = None,
    extra_identity: Mapping[str, Any] | None = None,
) -> dict[str, Any]:
    selected = tuple(sorted(paths if paths is not None else records))
    entries = [
        {"path": relative, "sha256": records[relative]}
        for relative in selected
        if relative in records
    ]
    payload: dict[str, Any] = {"files": entries}
    if extra_identity:
        payload["identity"] = dict(extra_identity)
    return {
        "available": bool(entries),
        "file_count": len(entries),
        "sha256": manifest_hash(payload) if entries else None,
    }


def _git_worktree_identity(root: Path) -> dict[str, Any]:
    try:
        head_result = subprocess.run(
            ["git", "rev-parse", "HEAD"],
            cwd=root,
            capture_output=True,
            text=True,
            check=False,
            timeout=15,
        )
        status_result = subprocess.run(
            [
                "git",
                "status",
                "--porcelain=v1",
                "--untracked-files=all",
                "--",
                "src/osnativeworld",
                "apps",
                "pyproject.toml",
                "uv.lock",
            ],
            cwd=root,
            capture_output=True,
            text=True,
            check=False,
            timeout=30,
        )
    except (OSError, subprocess.TimeoutExpired):
        return {"head": None, "dirty": None, "available": False}
    head = head_result.stdout.strip() if head_result.returncode == 0 else None
    dirty = (
        bool(status_result.stdout.strip())
        if status_result.returncode == 0
        else None
    )
    return {
        "head": head or None,
        "dirty": dirty,
        "available": head_result.returncode == 0 or status_result.returncode == 0,
    }


def collect_source_identity(
    *,
    repository_root: str | Path | None = None,
    world_adapter_module: str | None = None,
) -> dict[str, Any]:
    """Hash the executable worktree without hashing generated research data.

    The source-tree hash is common to both treatments because the release
    contains both formal Agents.  Runtime/evaluator hashes are diagnostic
    component projections of that same tree; the active adapter hash also
    binds the module name so two identically sized modules cannot alias.
    """

    root = (
        Path(repository_root).resolve()
        if repository_root is not None
        else Path(__file__).resolve().parents[3]
    )
    paths, discovery = _discover_release_source_paths(root)
    records = {
        relative: sha256_file(root / relative)
        for relative in paths
    }
    runtime_paths = [
        relative
        for relative in paths
        if relative.startswith(_RUNTIME_PREFIXES)
        or relative in _RUNTIME_BENCHMARK_FILES
        or (
            relative.startswith("src/osnativeworld/")
            and relative.count("/") == 2
        )
    ]
    evaluator_paths = [
        relative
        for relative in paths
        if relative.startswith("src/osnativeworld/benchmark/")
        and relative.count("/") == 3
        and relative.endswith(".py")
    ]
    adapter_paths: list[str] = []
    if world_adapter_module:
        module_stem = "src/" + world_adapter_module.replace(".", "/")
        adapter_paths = [
            candidate
            for candidate in (f"{module_stem}.py", f"{module_stem}/__init__.py")
            if candidate in records
        ]
    return {
        "protocol": SOURCE_IDENTITY_PROTOCOL,
        "discovery": discovery,
        "scope": "runtime_source+android_source+release_locks",
        "git": _git_worktree_identity(root),
        "source_tree": _component_identity(records),
        "runtime": _component_identity(records, paths=runtime_paths),
        "evaluator": _component_identity(records, paths=evaluator_paths),
        "world_adapter": {
            "module": world_adapter_module,
            "source_paths": adapter_paths,
            **_component_identity(
                records,
                paths=adapter_paths,
                extra_identity={"module": world_adapter_module},
            ),
        },
    }


def collect_catalog_identity(
    path: str | Path,
    *,
    catalog_id: str | None = None,
    repository_root: str | Path | None = None,
) -> dict[str, Any]:
    source = Path(path).resolve()
    root = (
        Path(repository_root).resolve()
        if repository_root is not None
        else Path(__file__).resolve().parents[3]
    )
    try:
        relative = source.relative_to(root).as_posix()
    except ValueError:
        relative = source.name
    return {
        "catalog_id": catalog_id,
        "source_path": relative,
        "sha256": sha256_file(source),
    }


def _nonsecret_runtime_value(value: Any) -> Any:
    if isinstance(value, Mapping):
        return {
            str(key): _nonsecret_runtime_value(candidate)
            for key, candidate in sorted(
                value.items(), key=lambda item: str(item[0])
            )
            if not any(
                marker in str(key).lower()
                for marker in _SENSITIVE_CONFIG_MARKERS
            )
            and str(key).lower().replace("-", "_") not in _SENSITIVE_CONFIG_KEYS
            and str(key).lower() not in {"base_url", "endpoint", "url"}
        }
    if isinstance(value, Sequence) and not isinstance(value, (str, bytes)):
        return [_nonsecret_runtime_value(item) for item in value]
    if isinstance(value, (str, int, float, bool)) or value is None:
        return value
    return str(type(value).__name__)


def _runtime_config_hash(
    *,
    system: str,
    execution_mode: str,
    execution: Mapping[str, Any],
    declaration: Mapping[str, Any],
    validation: Mapping[str, Any],
    episode_budget: Mapping[str, Any],
) -> str:
    model = declaration.get("model")
    runtime = declaration.get("runtime")
    payload = {
        "protocol": RUNTIME_CONFIG_PROTOCOL,
        "system": system,
        "agent_preset": execution.get("preset"),
        "agent_execution_mode": execution_mode,
        "model": (
            _nonsecret_runtime_value(model)
            if isinstance(model, Mapping)
            else None
        ),
        "prompt_hash": validation.get("recomputed_prompt_hash"),
        "tool_manifest_hash": validation.get("recomputed_tool_manifest_hash"),
        "poll_interval_seconds": declaration.get("poll_interval_seconds"),
        "default_poll_interval_seconds": declaration.get(
            "default_poll_interval_seconds"
        ),
        "expected_runtime": _nonsecret_runtime_value(
            execution.get("expected_runtime") or {}
        ),
        "declared_runtime": _nonsecret_runtime_value(runtime) if isinstance(
            runtime, Mapping
        ) else None,
        "episode_budget": _nonsecret_runtime_value(episode_budget),
    }
    return manifest_hash(payload)


def _common_release_identity(
    source_identity: Mapping[str, Any] | None,
    catalog_identity: Mapping[str, Any] | None,
) -> dict[str, Any]:
    source = dict(source_identity or {})
    catalog = dict(catalog_identity or {})

    def component_hash(name: str) -> Any:
        component = source.get(name)
        return component.get("sha256") if isinstance(component, Mapping) else None

    adapter = source.get("world_adapter")
    payload = {
        "protocol": COMMON_RELEASE_PROTOCOL,
        "source_tree_sha256": component_hash("source_tree"),
        "runtime_sha256": component_hash("runtime"),
        "evaluator_sha256": component_hash("evaluator"),
        "world_adapter_module": (
            adapter.get("module") if isinstance(adapter, Mapping) else None
        ),
        "world_adapter_sha256": (
            adapter.get("sha256") if isinstance(adapter, Mapping) else None
        ),
        "catalog_sha256": catalog.get("sha256"),
    }
    complete = all(
        isinstance(payload[field], str) and bool(payload[field])
        for field in (
            "source_tree_sha256",
            "runtime_sha256",
            "evaluator_sha256",
            "world_adapter_module",
            "world_adapter_sha256",
            "catalog_sha256",
        )
    )
    return {
        **payload,
        "complete": complete,
        "sha256": manifest_hash(payload) if complete else None,
    }


def normalize_tool_manifest(
    tool_manifest: Sequence[Mapping[str, Any]],
) -> tuple[dict[str, Any], ...]:
    if isinstance(tool_manifest, (str, bytes)) or not isinstance(
        tool_manifest, Sequence
    ):
        raise ValueError("tool manifest must be an array of objects")
    normalized: list[dict[str, Any]] = []
    for item in tool_manifest:
        if not isinstance(item, Mapping):
            raise ValueError("tool manifest entries must be objects")
        normalized.append(dict(item))
    return tuple(
        sorted(normalized, key=lambda item: str(item.get("name", "")))
    )


def write_json_atomic(path: str | Path, payload: Mapping[str, Any]) -> None:
    destination = Path(path)
    destination.parent.mkdir(parents=True, exist_ok=True)
    temporary = destination.with_suffix(destination.suffix + ".tmp")
    temporary.write_text(
        json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    temporary.replace(destination)


def write_agent_declaration(
    path: str | Path,
    *,
    system: str,
    model: Mapping[str, Any],
    prompt_manifest: Mapping[str, Any],
    tool_manifest: Sequence[Mapping[str, Any]],
    poll_interval_seconds: float | None,
    runtime: Mapping[str, Any],
    default_poll_interval_seconds: float | None = None,
) -> dict[str, Any]:
    """Publish the treatment-owned half of a common experiment manifest.

    The evaluator owns Apps, AVD, task, scenario, and episode budget.  The
    external Agent alone knows its exact prompt package, model configuration,
    and model-visible tool schemas.  This declaration joins those two planes
    without putting evaluator metadata into the model prompt.
    """

    normalized_tools = normalize_tool_manifest(tool_manifest)
    payload = {
        "protocol": AGENT_DECLARATION_PROTOCOL,
        "system": str(system),
        "model": dict(model),
        "prompt_hash": manifest_hash(prompt_manifest),
        "prompt_manifest": dict(prompt_manifest),
        "tool_manifest_hash": manifest_hash(normalized_tools),
        "tool_manifest": list(normalized_tools),
        "poll_interval_seconds": poll_interval_seconds,
        "default_poll_interval_seconds": default_poll_interval_seconds,
        "runtime": dict(runtime),
        "declared_at": datetime.now(timezone.utc).isoformat(),
    }
    write_json_atomic(path, payload)
    return payload


def read_agent_declaration(path: str | Path) -> dict[str, Any] | None:
    try:
        raw = json.loads(Path(path).read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return None
    if not isinstance(raw, Mapping):
        return None
    if raw.get("protocol") != AGENT_DECLARATION_PROTOCOL:
        return None
    return dict(raw)


def validate_agent_declaration(
    declaration: Mapping[str, Any] | None,
    *,
    required: bool = False,
    expected_system: str | None = None,
    expected_runtime: Mapping[str, Any] | None = None,
    expected_poll_interval_seconds: float | None | object = _EXPECTED_POLL_UNSET,
    expected_default_poll_interval_seconds: float | None | object = (
        _EXPECTED_POLL_UNSET
    ),
) -> dict[str, Any]:
    """Recompute declaration hashes and enforce evaluator-owned expectations."""

    errors: list[str] = []
    if declaration is None:
        if required:
            errors.append("agent_declaration_missing")
        return {
            "present": False,
            "required": required,
            "valid": not errors,
            "errors": errors,
            "declared_system": None,
            "declared_prompt_hash": None,
            "recomputed_prompt_hash": None,
            "prompt_hash_verified": False,
            "declared_tool_manifest_hash": None,
            "recomputed_tool_manifest_hash": None,
            "tool_manifest_hash_verified": False,
        }

    raw = dict(declaration)
    if raw.get("protocol") != AGENT_DECLARATION_PROTOCOL:
        errors.append("agent_declaration_protocol_mismatch")
    declared_system = raw.get("system")
    if not isinstance(declared_system, str) or not declared_system:
        errors.append("agent_declaration_system_invalid")
    if expected_system is not None and declared_system != expected_system:
        errors.append("agent_declaration_system_mismatch")
    if not isinstance(raw.get("model"), Mapping):
        errors.append("agent_declaration_model_invalid")

    recomputed_prompt_hash: str | None = None
    prompt_manifest = raw.get("prompt_manifest")
    if isinstance(prompt_manifest, Mapping):
        recomputed_prompt_hash = manifest_hash(dict(prompt_manifest))
    else:
        errors.append("agent_declaration_prompt_manifest_invalid")
    declared_prompt_hash = raw.get("prompt_hash")
    prompt_hash_verified = (
        recomputed_prompt_hash is not None
        and declared_prompt_hash == recomputed_prompt_hash
    )
    if not prompt_hash_verified:
        errors.append("agent_declaration_prompt_hash_mismatch")

    recomputed_tool_hash: str | None = None
    tool_manifest = raw.get("tool_manifest")
    try:
        normalized_tools = normalize_tool_manifest(tool_manifest)  # type: ignore[arg-type]
    except ValueError:
        errors.append("agent_declaration_tool_manifest_invalid")
        normalized_tools = ()
    else:
        tool_names = [str(item.get("name", "")).strip() for item in normalized_tools]
        if not tool_names or any(not name for name in tool_names):
            errors.append("agent_declaration_tool_names_invalid")
        if len(tool_names) != len(set(tool_names)):
            errors.append("agent_declaration_tool_names_duplicate")
        recomputed_tool_hash = manifest_hash(normalized_tools)
    declared_tool_hash = raw.get("tool_manifest_hash")
    tool_hash_verified = (
        recomputed_tool_hash is not None
        and declared_tool_hash == recomputed_tool_hash
    )
    if not tool_hash_verified:
        errors.append("agent_declaration_tool_manifest_hash_mismatch")

    runtime = raw.get("runtime")
    if not isinstance(runtime, Mapping):
        errors.append("agent_declaration_runtime_invalid")
        runtime = {}
    for key, expected_value in dict(expected_runtime or {}).items():
        if runtime.get(key) != expected_value:
            errors.append(f"agent_declaration_runtime_mismatch:{key}")

    if expected_poll_interval_seconds is not _EXPECTED_POLL_UNSET:
        if raw.get("poll_interval_seconds") != expected_poll_interval_seconds:
            errors.append("agent_declaration_poll_interval_mismatch")
    if expected_default_poll_interval_seconds is not _EXPECTED_POLL_UNSET:
        if (
            raw.get("default_poll_interval_seconds")
            != expected_default_poll_interval_seconds
        ):
            errors.append("agent_declaration_default_poll_interval_mismatch")

    return {
        "present": True,
        "required": required,
        "valid": not errors,
        "errors": errors,
        "declared_system": declared_system,
        "declared_prompt_hash": declared_prompt_hash,
        "recomputed_prompt_hash": recomputed_prompt_hash,
        "prompt_hash_verified": prompt_hash_verified,
        "declared_tool_manifest_hash": declared_tool_hash,
        "recomputed_tool_manifest_hash": recomputed_tool_hash,
        "tool_manifest_hash_verified": tool_hash_verified,
    }


def _run_adb(
    adb: str,
    serial: str,
    arguments: Sequence[str],
    *,
    timeout: float = 20.0,
) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [adb, "-s", serial, *arguments],
        capture_output=True,
        text=True,
        timeout=timeout,
        check=False,
    )


def collect_installed_apk_hashes(
    *,
    adb: str,
    serial: str,
    packages: Sequence[str],
) -> dict[str, Any]:
    """Hash the exact installed split/base APK set for every experiment App."""

    result: dict[str, Any] = {}
    for package in packages:
        package_name = str(package).strip()
        if not package_name:
            continue
        try:
            paths_result = _run_adb(
                adb,
                serial,
                ("shell", "pm", "path", package_name),
            )
        except (OSError, subprocess.TimeoutExpired) as exc:
            result[package_name] = {
                "available": False,
                "error": f"{type(exc).__name__}:{exc}",
            }
            continue
        paths = sorted(
            line.split("package:", 1)[1].strip()
            for line in paths_result.stdout.splitlines()
            if line.startswith("package:") and line.split("package:", 1)[1].strip()
        )
        if paths_result.returncode != 0 or not paths:
            result[package_name] = {
                "available": False,
                "error": (paths_result.stderr or paths_result.stdout).strip()[:500]
                or "installed_apk_path_unavailable",
            }
            continue
        splits: list[dict[str, Any]] = []
        content_set: list[dict[str, str]] = []
        failed = False
        for apk_path in paths:
            try:
                digest_result = _run_adb(
                    adb,
                    serial,
                    ("shell", "sha256sum", apk_path),
                )
            except (OSError, subprocess.TimeoutExpired) as exc:
                splits.append({
                    "path": apk_path,
                    "error": f"{type(exc).__name__}:{exc}",
                })
                failed = True
                continue
            digest = (digest_result.stdout.strip().split() or [""])[0]
            if (
                digest_result.returncode != 0
                or len(digest) != 64
                or any(char not in "0123456789abcdefABCDEF" for char in digest)
            ):
                splits.append({
                    "path": apk_path,
                    "error": (digest_result.stderr or digest_result.stdout).strip()[:500]
                    or "sha256sum_unavailable",
                })
                failed = True
                continue
            split_name = Path(apk_path).name
            normalized_digest = digest.lower()
            splits.append({
                "path": apk_path,
                "split_name": split_name,
                "sha256": normalized_digest,
            })
            content_set.append({
                "split_name": split_name,
                "sha256": normalized_digest,
            })
        content_set.sort(key=lambda item: (item["split_name"], item["sha256"]))
        result[package_name] = {
            "available": not failed,
            "splits": splits,
            # Android installation directories contain per-device random
            # components.  Preserve those paths for audit, but exclude them
            # from the cross-worker content identity.
            "set_sha256": manifest_hash(content_set) if not failed else None,
        }
    return result


def collect_avd_identity(
    *,
    adb: str,
    serial: str,
    snapshot_name: str | None,
) -> dict[str, Any]:
    avd_name: str | None = None
    android_build_fingerprint: str | None = None
    timezone_id: str | None = None
    try:
        completed = _run_adb(adb, serial, ("emu", "avd", "name"), timeout=10.0)
        candidates = [
            line.strip()
            for line in completed.stdout.splitlines()
            if line.strip() and line.strip() != "OK"
        ]
        if completed.returncode == 0 and candidates:
            avd_name = candidates[0]
    except (OSError, subprocess.TimeoutExpired):
        pass
    try:
        completed = _run_adb(
            adb,
            serial,
            ("shell", "getprop", "ro.build.fingerprint"),
            timeout=10.0,
        )
        candidate = completed.stdout.strip()
        if completed.returncode == 0 and candidate:
            android_build_fingerprint = candidate
    except (OSError, subprocess.TimeoutExpired):
        pass
    try:
        completed = _run_adb(
            adb,
            serial,
            ("shell", "getprop", "persist.sys.timezone"),
            timeout=10.0,
        )
        candidate = completed.stdout.strip()
        if completed.returncode == 0 and candidate:
            timezone_id = candidate
    except (OSError, subprocess.TimeoutExpired):
        pass
    return {
        "avd_name": avd_name,
        "snapshot_name": snapshot_name,
        "frozen": bool(snapshot_name),
        "source": "worldctl--snapshot" if snapshot_name else "live_or_unspecified",
        "android_build_fingerprint": android_build_fingerprint,
        "timezone_id": timezone_id,
    }


def build_experiment_manifest(
    *,
    task_id: str,
    scenario_id: str,
    episode_id: str,
    task_path: str | Path,
    scenario_path: str | Path,
    agent_command: Sequence[str],
    agent_declaration: Mapping[str, Any] | None,
    apk_hashes: Mapping[str, Any],
    avd_identity: Mapping[str, Any],
    episode_budget: Mapping[str, Any],
    task_annotations: Mapping[str, Any],
    benchmark_status: str | None = None,
    serial: str,
    agent_execution: Mapping[str, Any] | None = None,
    declaration_validation: Mapping[str, Any] | None = None,
    source_identity: Mapping[str, Any] | None = None,
    catalog_identity: Mapping[str, Any] | None = None,
    user_simulator_identity: Mapping[str, Any] | None = None,
) -> dict[str, Any]:
    declaration = dict(agent_declaration or {})
    execution = dict(agent_execution or {})
    execution_mode = str(
        execution.get("mode")
        or ("external_development" if agent_command else "evaluator_only")
    )
    expected_system = execution.get("expected_system")
    if execution_mode == "formal_preset" and isinstance(expected_system, str):
        system = expected_system
    elif execution_mode == "external_development":
        system = "external_untrusted"
    else:
        system = "evaluator_only"
    validation = dict(declaration_validation or {})
    declaration_valid = bool(validation.get("valid", False))
    declaration_trusted = execution_mode == "formal_preset" and declaration_valid
    declared_runtime = declaration.get("runtime")
    source = dict(source_identity or {})
    catalog = dict(catalog_identity or {})
    common_release = _common_release_identity(source, catalog)
    runtime_config_hash = _runtime_config_hash(
        system=system,
        execution_mode=execution_mode,
        execution=execution,
        declaration=declaration,
        validation=validation,
        episode_budget=episode_budget,
    )
    normalized_user_simulator = dict(user_simulator_identity or {
        "mode": "none",
        "prompt_version": USER_AGENT_PROMPT_VERSION,
    })
    normalized_user_simulator.pop("identity_sha256", None)
    user_simulator_identity_hash = hashlib.sha256(
        json.dumps(
            normalized_user_simulator,
            ensure_ascii=False,
            sort_keys=True,
            separators=(",", ":"),
        ).encode("utf-8")
    ).hexdigest()
    normalized_user_simulator["identity_sha256"] = (
        user_simulator_identity_hash
    )
    return {
        "protocol": EXPERIMENT_MANIFEST_PROTOCOL,
        "task_id": task_id,
        "scenario_id": scenario_id,
        "episode_id": episode_id,
        "system": system,
        "agent_preset": execution.get("preset"),
        "agent_execution_mode": execution_mode,
        "agent_declaration_trusted": declaration_trusted,
        "expected_agent": {
            "preset": execution.get("preset"),
            "system": expected_system,
            "runtime": dict(execution.get("expected_runtime") or {}),
            "poll_interval_seconds": execution.get(
                "expected_poll_interval_seconds"
            ),
            "default_poll_interval_seconds": execution.get(
                "expected_default_poll_interval_seconds"
            ),
        } if execution_mode == "formal_preset" else None,
        "agent_declaration_validation": validation,
        "declared_system": declaration.get("system"),
        "model": declaration.get("model"),
        "prompt_hash": validation.get("recomputed_prompt_hash"),
        "tool_manifest_hash": validation.get("recomputed_tool_manifest_hash"),
        "apk_hashes": dict(apk_hashes),
        "avd_snapshot": dict(avd_identity),
        "android_build_fingerprint": avd_identity.get(
            "android_build_fingerprint"
        ),
        "source_identity": source or None,
        "catalog_identity": catalog or None,
        "catalog_hash": catalog.get("sha256"),
        "common_release_identity": common_release,
        "common_release_hash": common_release.get("sha256"),
        # This is intentionally treatment-specific.  It hashes public model
        # settings, prompt/tool hashes, runtime declarations and episode
        # budgets, but excludes endpoints, credentials, tokens and arbitrary
        # secret-bearing fields.
        "runtime_config_hash": runtime_config_hash,
        "user_simulator_identity": normalized_user_simulator,
        "user_simulator_identity_hash": user_simulator_identity_hash,
        "task_hash": sha256_file(task_path),
        "scenario_hash": sha256_file(scenario_path),
        "poll_interval_seconds": declaration.get("poll_interval_seconds"),
        "default_poll_interval_seconds": declaration.get(
            "default_poll_interval_seconds"
        ),
        "episode_budget": dict(episode_budget),
        "benchmark_status": benchmark_status,
        "analysis_role": _BENCHMARK_STATUS_TO_ANALYSIS_ROLE.get(
            benchmark_status or "",
            "unclassified",
        ),
        "task_annotations": dict(task_annotations),
        "agent_command": list(agent_command),
        "agent_runtime": dict(declared_runtime) if (
            declaration_trusted and isinstance(declared_runtime, Mapping)
        ) else None,
        "declared_agent_runtime": (
            dict(declared_runtime) if isinstance(declared_runtime, Mapping) else None
        ),
        "serial": serial,
        "finalized_at": datetime.now(timezone.utc).isoformat(),
    }


def declaration_path_from_env(default: str | Path) -> Path:
    return Path(
        os.environ.get("OSNATIVEWORLD_EXPERIMENT_DECLARATION_FILE", str(default))
    ).resolve()

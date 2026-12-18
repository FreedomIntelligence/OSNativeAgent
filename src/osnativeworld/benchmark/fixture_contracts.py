"""Versioned validation and identity-aware merging for App fixtures."""

from __future__ import annotations

import copy
import json
from pathlib import Path
from typing import Any, Mapping


PROJECT_ROOT = Path(__file__).resolve().parents[3]
DEFAULT_SCHEMA = PROJECT_ROOT / "apps/contracts/fixtures/nine_app_fixture_schema_v1.json"


class FixtureContractError(ValueError):
    """A fixture does not satisfy its declared canonical App schema."""


def load_suite(path: Path = DEFAULT_SCHEMA) -> dict[str, Any]:
    suite = json.loads(path.read_text(encoding="utf-8"))
    if suite.get("protocol") != "osdynamicworld.nine_app_fixture_schema.v1":
        raise FixtureContractError("unsupported fixture schema suite")
    return suite


def _resolve(value: Mapping[str, Any], path: str) -> Any:
    current: Any = value
    for part in path.split("."):
        if not isinstance(current, Mapping) or part not in current:
            raise FixtureContractError(f"missing fixture path: {path}")
        current = current[part]
    return current


def _rows(raw: Any, kind: str, path: str) -> list[tuple[str, Mapping[str, Any]]]:
    if kind == "object":
        if not isinstance(raw, Mapping):
            raise FixtureContractError(f"{path} must be an object")
        values = list(raw.items())
    elif kind == "array":
        if not isinstance(raw, list):
            raise FixtureContractError(f"{path} must be an array")
        values = [(str(index), row) for index, row in enumerate(raw)]
    else:
        raise FixtureContractError(f"{path} declares unsupported collection kind: {kind}")
    for key, row in values:
        if not isinstance(row, Mapping):
            raise FixtureContractError(f"{path}[{key}] must be an object")
    return [(str(key), row) for key, row in values]


def _identities(
    state: Mapping[str, Any], collection_path: str, spec: Mapping[str, Any]
) -> tuple[list[tuple[str, Mapping[str, Any]]], set[str]]:
    rows = _rows(_resolve(state, collection_path), str(spec["kind"]), collection_path)
    identity = str(spec["identity"])
    resolved: list[str] = []
    for key, row in rows:
        value = row.get(identity, key if spec["kind"] == "object" else None)
        if value is None or not str(value).strip():
            raise FixtureContractError(
                f"{collection_path}[{key}] is missing stable identity {identity}"
            )
        resolved.append(str(value))
        missing = [field for field in spec.get("required", []) if field not in row]
        if missing:
            raise FixtureContractError(
                f"{collection_path}[{key}] is missing fields: {', '.join(missing)}"
            )
    if len(resolved) != len(set(resolved)):
        raise FixtureContractError(f"{collection_path} has duplicate {identity}")
    return rows, set(resolved)


def validate_product_fixture(
    app_id: str,
    state: Mapping[str, Any],
    *,
    suite: Mapping[str, Any] | None = None,
    enforce_product_minimums: bool = True,
) -> dict[str, Any]:
    suite = suite or load_suite()
    apps = suite.get("apps", {})
    if app_id not in apps:
        raise FixtureContractError(f"fixture schema missing App: {app_id}")
    spec = apps[app_id]
    if not isinstance(state, Mapping):
        raise FixtureContractError(f"{app_id} fixture state must be an object")
    for required in spec.get("required_objects", []):
        if not isinstance(_resolve(state, str(required)), Mapping):
            raise FixtureContractError(f"{app_id}.{required} must be an object")

    row_sets: dict[str, tuple[list[tuple[str, Mapping[str, Any]]], set[str]]] = {}
    counts: dict[str, int] = {}
    for collection_path, collection_spec in spec["collections"].items():
        rows, identities = _identities(state, collection_path, collection_spec)
        row_sets[collection_path] = (rows, identities)
        counts[collection_path] = len(rows)
        minimum = int(collection_spec.get("product_min_rows", 0))
        if enforce_product_minimums and len(rows) < minimum:
            raise FixtureContractError(
                f"{app_id}.{collection_path} has {len(rows)} rows; product minimum is {minimum}"
            )

    for relation in spec.get("relations", []):
        source = str(relation["from"])
        target = str(relation["to"])
        field = str(relation["field"])
        target_ids = row_sets[target][1]
        for key, row in row_sets[source][0]:
            if field not in row or str(row[field]) not in target_ids:
                raise FixtureContractError(
                    f"{app_id}.{source}[{key}].{field} does not resolve into {target}"
                )

    distinct_counts: dict[str, int] = {}
    for requirement in spec.get("distinct_minimums", []):
        collection = str(requirement["collection"])
        field = str(requirement["field"])
        values = {
            str(row[field]).strip()
            for _, row in row_sets[collection][0]
            if field in row and str(row[field]).strip()
        }
        key = f"{collection}.{field}"
        distinct_counts[key] = len(values)
        minimum = int(requirement["count"])
        if enforce_product_minimums and len(values) < minimum:
            raise FixtureContractError(
                f"{app_id}.{key} has {len(values)} distinct values; product minimum is {minimum}"
            )

    return {
        "schema_id": spec["schema_id"],
        "state_key": spec["state_key"],
        "counts": counts,
        "distinct_counts": distinct_counts,
        "relations_checked": len(spec.get("relations", [])),
        "product_minimums_enforced": enforce_product_minimums,
        "valid": True,
    }


def merge_app_state(
    app_id: str,
    base: Mapping[str, Any],
    overlay: Mapping[str, Any],
    *,
    suite: Mapping[str, Any] | None = None,
) -> dict[str, Any]:
    """Identity-aware layer merge which never erases omitted baseline entities."""

    suite = suite or load_suite()
    try:
        app_spec = suite["apps"][app_id]
    except (KeyError, TypeError) as exc:
        raise FixtureContractError(f"fixture schema missing App: {app_id}") from exc
    array_identities = {
        path: str(spec["identity"])
        for path, spec in app_spec["collections"].items()
        if spec.get("kind") == "array"
    }

    def merge(left: Any, right: Any, path: str) -> Any:
        if isinstance(left, Mapping) and isinstance(right, Mapping):
            result = copy.deepcopy(dict(left))
            for key, value in right.items():
                child = f"{path}.{key}" if path else str(key)
                result[key] = (
                    merge(result[key], value, child)
                    if key in result
                    else copy.deepcopy(value)
                )
            return result
        if isinstance(left, list) and isinstance(right, list) and path in array_identities:
            identity = array_identities[path]
            result = copy.deepcopy(left)
            positions: dict[str, int] = {}
            for index, row in enumerate(result):
                if not isinstance(row, Mapping) or identity not in row:
                    raise FixtureContractError(
                        f"{app_id}.{path}[{index}] is missing stable identity {identity}"
                    )
                positions[str(row[identity])] = index
            for index, row in enumerate(right):
                if not isinstance(row, Mapping) or identity not in row:
                    raise FixtureContractError(
                        f"{app_id}.{path} overlay[{index}] is missing stable identity {identity}"
                    )
                row_id = str(row[identity])
                if row_id in positions:
                    position = positions[row_id]
                    result[position] = merge(result[position], row, f"{path}[]")
                else:
                    positions[row_id] = len(result)
                    result.append(copy.deepcopy(row))
            return result
        return copy.deepcopy(right)

    return merge(base, overlay, "")

"""Offline schema and reference checks for declarative App integration bundles.

A successful result describes a consistent declaration. It does not certify
business handlers, Android APKs, rendered interfaces, or GUI/tool equivalence.
"""
from __future__ import annotations

import argparse
import json
import re
from urllib.parse import unquote
from pathlib import Path, PurePosixPath, PureWindowsPath
from typing import Any, Sequence

DEFAULT_SCHEMA_DIR = Path(__file__).resolve().parents[2] / "apps/contracts/bundles"
SCHEMA_NAMES = ("bundle", "domain", "bindings", "world", "interaction")


def _field(parts: Sequence[Any]) -> str:
    return "$" + "".join(f"[{p}]" if isinstance(p, int) else f".{p}" for p in parts)



def _schema_reference_errors(schema: Any) -> list[tuple[list[Any], str]]:
    """Check supported schema references without resolving remote resources.

    V1 supports empty fragments and JSON Pointers within one schema resource.
    Named anchors and nested resource ids require a registry and are rejected.
    Literal defaults/examples are data unless reached through a schema reference.
    """
    from jsonschema import Draft202012Validator

    errors: list[tuple[list[Any], str]] = []
    visited: set[int] = set()
    schema_maps = ("$defs", "definitions", "properties", "patternProperties", "dependentSchemas")
    schema_arrays = ("allOf", "anyOf", "oneOf", "prefixItems")
    schema_children = (
        "not", "if", "then", "else", "items", "contains", "propertyNames",
        "additionalProperties", "unevaluatedProperties", "unevaluatedItems", "contentSchema",
    )

    def resolve(ref: str) -> tuple[Any, list[Any]]:
        if not ref.startswith("#"):
            raise ValueError("Only local fragment references are supported; remote or file references are forbidden.")
        fragment = unquote(ref[1:])
        if not fragment:
            return schema, []
        if not fragment.startswith("/"):
            raise ValueError("Named anchors are unsupported; use a local JSON Pointer or the empty fragment.")
        target = schema
        target_parts: list[Any] = []
        for token in fragment[1:].split("/"):
            if re.search(r"~(?![01])", token):
                raise ValueError("Invalid JSON Pointer escape.")
            token = token.replace("~1", "/").replace("~0", "~")
            if isinstance(target, dict):
                if token not in target:
                    raise ValueError(f"Local reference target does not exist: {ref!r}")
                target_parts.append(token)
                target = target[token]
            elif isinstance(target, list):
                if not re.fullmatch(r"0|[1-9][0-9]*", token) or int(token) >= len(target):
                    raise ValueError(f"Local reference target does not exist: {ref!r}")
                target_parts.append(int(token))
                target = target[int(token)]
            else:
                raise ValueError(f"Local reference target does not exist: {ref!r}")
        if not isinstance(target, (dict, bool)):
            raise ValueError(f"Local reference must target a schema object or boolean: {ref!r}")
        try:
            Draft202012Validator.check_schema(target)
        except Exception as exc:
            raise ValueError(f"Local reference target is not a valid schema: {ref!r}: {exc}") from exc
        return target, target_parts

    def walk(node: Any, parts: list[Any]) -> None:
        if not isinstance(node, dict) or id(node) in visited:
            return
        visited.add(id(node))
        if "$schema" in node and node["$schema"] not in (
            "https://json-schema.org/draft/2020-12/schema",
            "https://json-schema.org/draft/2020-12/schema#",
        ):
            errors.append((parts + ["$schema"],
                           "Only the canonical HTTPS JSON Schema 2020-12 dialect is supported."))
        if parts and "$id" in node:
            errors.append((parts + ["$id"], "Nested schema resource ids are unsupported by the offline fragment resolver."))
        for keyword in ("$anchor", "$dynamicAnchor"):
            if keyword in node:
                errors.append((parts + [keyword], "Named schema anchors are unsupported by the offline fragment resolver."))
        for keyword in ("$ref", "$dynamicRef"):
            if keyword in node:
                try:
                    target, target_parts = resolve(node[keyword])
                    walk(target, target_parts)
                except ValueError as exc:
                    errors.append((parts + [keyword], str(exc)))
        for keyword in schema_maps:
            children = node.get(keyword)
            if isinstance(children, dict):
                for key, child in children.items():
                    walk(child, parts + [keyword, key])
        for keyword in schema_arrays:
            children = node.get(keyword)
            if isinstance(children, list):
                for index, child in enumerate(children):
                    walk(child, parts + [keyword, index])
        for keyword in schema_children:
            if keyword in node:
                walk(node[keyword], parts + [keyword])
    walk(schema, [])
    return errors


class _Inspector:
    def __init__(self, bundle_path: Path, schema_dir: Path) -> None:
        self.bundle_path = bundle_path.absolute()
        self.base = self.bundle_path.parent
        self.schema_dir = schema_dir
        self.errors: list[dict[str, str]] = []
        self.validators: dict[str, Any] = {}
        try:
            self.base = self.base.resolve()
            resolved_manifest = self.bundle_path.resolve()
            if not resolved_manifest.is_relative_to(self.base):
                self.error(self.bundle_path, "$", "path_escape",
                           "Manifest symlink escapes its bundle directory.")
            else:
                self.bundle_path = resolved_manifest
        except (OSError, RuntimeError) as exc:
            self.error(self.bundle_path, "$", "path_escape", str(exc))

    def error(self, file: Path, field: str, code: str, message: str) -> None:
        self.errors.append({
            "file": str(file), "field": field, "code": code, "message": message,
        })

    def load_json(self, path: Path) -> Any | None:
        try:
            return json.loads(path.read_text(encoding="utf-8"))
        except (OSError, UnicodeError, ValueError) as exc:
            self.error(path, "$", "load", str(exc))
            return None

    def load_schemas(self) -> bool:
        try:
            from jsonschema import Draft202012Validator
        except ImportError:
            self.error(self.bundle_path, "$", "dependency",
                       "jsonschema is required; install the app-bundles extra.")
            return False

        for name in SCHEMA_NAMES:
            path = self.schema_dir / f"{name}.schema.json"
            schema = self.load_json(path)
            if schema is None:
                continue
            try:
                Draft202012Validator.check_schema(schema)
            except Exception as exc:
                self.error(path, "$", "schema_definition", str(exc))
                continue
            reference_errors = _schema_reference_errors(schema)
            for parts, message in reference_errors:
                self.error(path, _field(parts), "schema_definition", message)
            if reference_errors:
                continue
            self.validators[name] = Draft202012Validator(schema)
        return len(self.validators) == len(SCHEMA_NAMES)

    def validate_schema(self, name: str, path: Path, value: Any) -> bool:
        validator = self.validators[name]
        try:
            errors = sorted(validator.iter_errors(value), key=lambda e: str(list(e.path)))
        except Exception as exc:
            self.error(path, "$", "schema_definition", str(exc))
            return False
        for error in errors:
            self.error(path, _field(list(error.path)), "schema", error.message)
        return not errors

    def spec_path(self, ref: str, field: str) -> Path | None:
        posix = PurePosixPath(ref)
        windows = PureWindowsPath(ref)
        if (posix.is_absolute() or windows.is_absolute() or windows.drive
                or "\\" in ref or ".." in posix.parts):
            self.error(self.bundle_path, field, "path_escape",
                       f"Expected a bundle-relative path without parent traversal: {ref!r}")
            return None
        try:
            path = (self.base / ref).resolve()
        except (OSError, RuntimeError) as exc:
            self.error(self.bundle_path, field, "path_escape", str(exc))
            return None
        if not path.is_relative_to(self.base):
            self.error(self.bundle_path, field, "path_escape",
                       f"Resolved spec path escapes the bundle directory: {ref!r}")
            return None
        return path

    def document(self, name: str, ref: str, field: str) -> tuple[Path, dict[str, Any]] | None:
        path = self.spec_path(ref, field)
        if path is None:
            return None
        value = self.load_json(path)
        if value is None or not self.validate_schema(name, path, value):
            return None
        return path, value

    def unique(self, values: list[Any], path: Path, field: str,
               key: str | None = None) -> dict[str, Any]:
        indexed: dict[str, Any] = {}
        for index, item in enumerate(values):
            identifier = item[key] if key is not None else item
            location = f"{field}[{index}]" + (f".{key}" if key else "")
            if identifier in indexed:
                self.error(path, location, "duplicate_id", f"Duplicate identifier: {identifier!r}")
            else:
                indexed[identifier] = item
        return indexed

    def reference(self, value: str, target: dict[str, Any], path: Path,
                  field: str, registry: str) -> Any | None:
        if value not in target:
            self.error(path, field, "unknown_reference",
                       f"Unknown {registry} reference: {value!r}")
            return None
        return target[value]


def validate_app_bundle(bundle_path: str | Path,
                        schema_dir: str | Path | None = None) -> dict[str, Any]:
    """Check local contracts/references and return a JSON-serializable report."""
    inspector = _Inspector(Path(bundle_path), Path(schema_dir) if schema_dir else DEFAULT_SCHEMA_DIR)
    inventory: dict[str, Any] = {
        "commands": [], "queries": [], "tools": [], "frontends": [], "world_events": [],
    }

    def report() -> dict[str, Any]:
        return {
            "valid": not inspector.errors,
            "verification_scope": "contract_and_reference_checks",
            "runtime_verified": False,
            "runtime_binding_verified": False,
            "bundle": str(inspector.bundle_path),
            "errors": inspector.errors,
            "inventory": inventory,
        }

    if inspector.errors or not inspector.load_schemas():
        return report()
    bundle = inspector.load_json(inspector.bundle_path)
    if bundle is None or not inspector.validate_schema("bundle", inspector.bundle_path, bundle):
        return report()
    inspector.unique(bundle["frontends"], inspector.bundle_path, "$.frontends", "id")
    domain_doc = inspector.document("domain", bundle["domain"]["spec"], "$.domain.spec")
    bindings_doc = inspector.document("bindings", bundle["bindings"], "$.bindings")
    world_doc = inspector.document("world", bundle["world"]["spec"], "$.world.spec")
    frontends = [
        (entry, inspector.document("interaction", entry["interaction"], f"$.frontends[{index}].interaction"))
        for index, entry in enumerate(bundle["frontends"])
    ]
    if domain_doc is None or bindings_doc is None or world_doc is None:
        return report()
    domain_path, domain = domain_doc
    bindings_path, bindings = bindings_doc
    world_path, world = world_doc
    bundle_id = bundle["id"]
    if domain["id"] != bundle["domain"]["id"]:
        inspector.error(domain_path, "$.id", "identity", "Domain id does not match the bundle declaration.")
    if domain["version"] != bundle["domain"]["version"]:
        inspector.error(domain_path, "$.version", "identity", "Domain version does not match the bundle declaration.")
    inventory["domain"] = {"id": domain["id"], "version": domain["version"]}
    for path, value in (domain_doc, bindings_doc, world_doc):
        if "app_id" in value and value["app_id"] != bundle_id:
            inspector.error(path, "$.app_id", "identity", f"Expected bundle App id {bundle_id!r}")

    commands = inspector.unique(domain["commands"], domain_path, "$.commands", "id")
    queries = inspector.unique(domain["queries"], domain_path, "$.queries", "id")
    for identifier in commands.keys() & queries.keys():
        inspector.error(domain_path, "$.queries", "duplicate_id",
                        f"Command and query identifiers must be unambiguous: {identifier!r}")
    conditions = inspector.unique(domain["conditions"], domain_path, "$.conditions")
    observations = inspector.unique(domain["observations"], domain_path, "$.observations")
    readbacks = inspector.unique(domain["readbacks"], domain_path, "$.readbacks")
    input_bindings = inspector.unique(bindings["input_bindings"], bindings_path, "$.input_bindings", "id")
    feedbacks = inspector.unique(bindings["feedbacks"], bindings_path, "$.feedbacks")
    handoffs = inspector.unique(bindings["handoffs"], bindings_path, "$.handoffs")
    local_states = inspector.unique(bindings["local_states"], bindings_path, "$.local_states")
    tool_bindings = inspector.unique(bindings["tool_bindings"], bindings_path, "$.tool_bindings", "capability_id")

    from jsonschema import Draft202012Validator
    for section, entries in (("commands", domain["commands"]), ("queries", domain["queries"])):
        for index, entry in enumerate(entries):
            for schema_key in ("input_schema", "output_schema"):
                try:
                    Draft202012Validator.check_schema(entry[schema_key])
                except Exception as exc:
                    inspector.error(domain_path, f"$.{section}[{index}].{schema_key}",
                                    "schema_definition", str(exc))
                    continue
                for parts, message in _schema_reference_errors(entry[schema_key]):
                    inspector.error(domain_path,
                                    f"$.{section}[{index}].{schema_key}" + _field(parts)[1:],
                                    "schema_definition", message)
            if section == "commands" and entry.get("recovery_command_ref"):
                field = f"$.commands[{index}].recovery_command_ref"
                recovery = inspector.reference(entry["recovery_command_ref"], commands, domain_path, field, "command")
                if recovery and recovery["side_effect"] != "none":
                    inspector.error(domain_path, field, "recovery_write",
                                    "Recovery must reference an explicitly read-only command (side_effect=none).")
                if recovery and recovery["exposure"] != "public":
                    inspector.error(domain_path, field, "private_binding",
                                    "Recovery must reference a public command.")

    for index, entry in enumerate(bindings["input_bindings"]):
        ref_key = "command_ref" if "command_ref" in entry else "query_ref"
        registry = commands if ref_key == "command_ref" else queries
        target = inspector.reference(entry[ref_key], registry, bindings_path,
                                     f"$.input_bindings[{index}].{ref_key}", ref_key.removesuffix("_ref"))
        if target and target["exposure"] != "public":
            inspector.error(bindings_path, f"$.input_bindings[{index}].{ref_key}", "private_binding",
                            "GUI inputs cannot expose evaluator-only domain capabilities.")
    for index, entry in enumerate(bindings["tool_bindings"]):
        ref_key = "command_ref" if "command_ref" in entry else "query_ref"
        registry = commands if ref_key == "command_ref" else queries
        target = inspector.reference(entry[ref_key], registry, bindings_path,
                                     f"$.tool_bindings[{index}].{ref_key}", ref_key.removesuffix("_ref"))
        if target and target["exposure"] != "public":
            inspector.error(bindings_path, f"$.tool_bindings[{index}].{ref_key}", "private_binding",
                            "Agent tools cannot expose evaluator-only domain capabilities.")
    inventory["commands"] = [
        {"id": entry["id"], "side_effect": entry["side_effect"], "exposure": entry["exposure"]}
        for entry in domain["commands"]
    ]
    inventory["queries"] = [
        {"id": entry["id"], "side_effect": entry["side_effect"], "exposure": entry["exposure"]}
        for entry in domain["queries"]
    ]
    for entry in bindings["tool_bindings"]:
        ref_key = "command_ref" if "command_ref" in entry else "query_ref"
        registry = commands if ref_key == "command_ref" else queries
        target = registry.get(entry[ref_key])
        projection = {
            **entry, "transport": "transport_neutral_declaration",
            "runtime_binding_verified": False,
        }
        if target is not None:
            for key in ("input_schema", "output_schema", "side_effect", "exposure"):
                projection[key] = target[key]
        inventory["tools"].append(projection)

    for declaration, document in frontends:
        if document is None:
            continue
        path, interaction = document
        if interaction["app_id"] != bundle_id:
            inspector.error(path, "$.app_id", "identity", f"Expected bundle App id {bundle_id!r}")
        if interaction["frontend_id"] != declaration["id"]:
            inspector.error(path, "$.frontend_id", "identity",
                            f"Expected frontend id {declaration['id']!r}")
        if interaction["frontend_version"] != declaration["version"]:
            inspector.error(path, "$.frontend_version", "identity", "Frontend version does not match the bundle declaration.")
        expected_domain = {"id": bundle["domain"]["id"], "version": bundle["domain"]["version"]}
        if interaction["domain_ref"] != expected_domain:
            inspector.error(path, "$.domain_ref", "identity", "Frontend must bind the declared domain id and version.")
        screens = inspector.unique(interaction["screens"], path, "$.screens", "id")
        actions = inspector.unique(interaction["actions"], path, "$.actions", "id")
        controls: list[dict[str, Any]] = []
        gui_actions: set[str] = set()
        for screen_index, screen in enumerate(interaction["screens"]):
            prefix = f"$.screens[{screen_index}]"
            query = inspector.reference(screen["data_query_ref"], queries, path, prefix + ".data_query_ref", "query")
            if query and query["exposure"] != "public":
                inspector.error(path, prefix + ".data_query_ref", "private_binding",
                                "GUI screens cannot expose evaluator-only queries.")
            inspector.reference(screen["observation_ref"], observations, path, prefix + ".observation_ref", "observation")
            screen_controls: set[str] = set()
            for control_index, control in enumerate(screen["controls"]):
                control_prefix = prefix + f".controls[{control_index}]"
                if control["id"] in screen_controls:
                    inspector.error(path, control_prefix + ".id", "duplicate_id",
                                    f"Duplicate control identifier in screen: {control['id']!r}")
                screen_controls.add(control["id"])
                controls.append({"screen_id": screen["id"], **control})
                if "action_ref" in control:
                    inspector.reference(control["action_ref"], actions, path, control_prefix + ".action_ref", "action")
                    gui_actions.add(control["action_ref"])
                if "input_ref" in control:
                    inspector.reference(control["input_ref"], input_bindings, path, control_prefix + ".input_ref", "input binding")
                for condition_key in ("visible_condition_refs", "enabled_condition_refs"):
                    for ref_index, ref in enumerate(control.get(condition_key, [])):
                        inspector.reference(ref, conditions, path,
                                            control_prefix + f".{condition_key}[{ref_index}]", "condition")
        coverage_inventory = []
        for action_index, action in enumerate(interaction["actions"]):
            prefix = f"$.actions[{action_index}]"
            ref_key = "command_ref" if "command_ref" in action else "query_ref" if "query_ref" in action else None
            target = None
            if ref_key is not None:
                registry = commands if ref_key == "command_ref" else queries
                target = inspector.reference(action[ref_key], registry, path, prefix + "." + ref_key,
                                             ref_key.removesuffix("_ref"))
                if target and target["exposure"] != "public":
                    inspector.error(path, prefix + "." + ref_key, "private_binding",
                                    "GUI actions cannot expose evaluator-only domain capabilities.")
                if target and action["side_effect"] != target["side_effect"]:
                    inspector.error(path, prefix + ".side_effect", "side_effect",
                                    f"Declared {action['side_effect']!r}, domain target declares {target['side_effect']!r}.")
            command = target if ref_key == "command_ref" else None
            for key, target, registry in (
                ("target_screen_ref", screens, "screen"),
                ("input_binding_ref", input_bindings, "input binding"),
                ("feedback_ref", feedbacks, "feedback"),
                ("handoff_ref", handoffs, "handoff"),
                ("local_state_ref", local_states, "local state"),
                ("readback_ref", readbacks, "readback"),
            ):
                if key in action:
                    resolved = inspector.reference(action[key], target, path, prefix + "." + key, registry)
                    if key == "input_binding_ref" and resolved:
                        binding_key = "command_ref" if "command_ref" in resolved else "query_ref"
                        if binding_key != ref_key or resolved[binding_key] != action.get(ref_key):
                            inspector.error(path, prefix + "." + key, "binding_mismatch",
                                            "Input binding and action must reference the same domain target.")
            for ref_index, ref in enumerate(action.get("precondition_refs", [])):
                inspector.reference(ref, conditions, path, prefix + f".precondition_refs[{ref_index}]", "condition")
            if "execution" in action:
                ref = action["execution"]["unknown_recovery_ref"]
                recovery = inspector.reference(ref, commands, path, prefix + ".execution.unknown_recovery_ref", "command")
                if recovery and recovery["side_effect"] != "none":
                    inspector.error(path, prefix + ".execution.unknown_recovery_ref", "recovery_write",
                                    "Unknown-outcome recovery must be explicitly read-only.")
                if recovery and recovery["exposure"] != "public":
                    inspector.error(path, prefix + ".execution.unknown_recovery_ref", "private_binding",
                                    "Unknown-outcome recovery must reference a public command.")
                if command and command.get("recovery_command_ref") != ref:
                    inspector.error(path, prefix + ".execution.unknown_recovery_ref", "binding_mismatch",
                                    "Action recovery must match the domain command recovery.")
            coverage = action["coverage"]
            action_controls = [
                {"screen_id": control["screen_id"], "id": control["id"]}
                for control in controls if control.get("action_ref") == action["id"]
            ]
            if coverage["gui"] != (action["id"] in gui_actions):
                inspector.error(path, prefix + ".coverage.gui", "coverage",
                                "GUI coverage must agree with controls referencing this action.")
            for tool_index, capability_id in enumerate(coverage["tool_capability_ids"]):
                binding = inspector.reference(capability_id, tool_bindings, path,
                                              prefix + f".coverage.tool_capability_ids[{tool_index}]", "tool capability")
                if binding:
                    binding_key = "command_ref" if "command_ref" in binding else "query_ref"
                    if binding_key != ref_key or binding[binding_key] != action.get(ref_key):
                        inspector.error(path, prefix + f".coverage.tool_capability_ids[{tool_index}]", "binding_mismatch",
                                        "GUI action and claimed tool capability must bind the same domain target.")
            coverage_inventory.append({
                "action_id": action["id"], "command_ref": action.get("command_ref"),
                "query_ref": action.get("query_ref"),
                "controls": action_controls, "tool_capability_ids": coverage["tool_capability_ids"],
                "equivalence_declared": coverage["equivalence"],
            })
        inventory["frontends"].append({
            "id": declaration["id"], "version": declaration["version"],
            "screens": [{"id": screen["id"], "route": screen["route"]} for screen in interaction["screens"]],
            "controls": controls,
            "actions": coverage_inventory,
        })

    inspector.unique(world["events"], world_path, "$.events", "id")
    for index, event in enumerate(world["events"]):
        command = inspector.reference(event["command_ref"], commands, world_path,
                                      f"$.events[{index}].command_ref", "command")
        if command and command["exposure"] != "evaluator_only":
            inspector.error(world_path, f"$.events[{index}].command_ref", "world_binding",
                            "World injections must use evaluator-only commands.")
        inspector.reference(event["public_observation_ref"], observations, world_path,
                            f"$.events[{index}].public_observation_ref", "observation")
    for key in ("reset_ref", "seed_ref", "snapshot_ref"):
        command = inspector.reference(world["lifecycle"][key], commands, world_path, "$.lifecycle." + key, "command")
        if command and command["exposure"] != "evaluator_only":
            inspector.error(world_path, "$.lifecycle." + key, "world_binding",
                            "World lifecycle controls must use evaluator-only commands.")
    inspector.reference(world["lifecycle"]["readback_ref"], readbacks, world_path,
                        "$.lifecycle.readback_ref", "readback")
    inventory["world_events"] = world["events"]
    return report()


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Check App bundle contracts and local references offline.")
    parser.add_argument("bundle", type=Path, help="Path to a bundle.json manifest")
    parser.add_argument("--json", action="store_true", help="Print a structured validation report")
    args = parser.parse_args(argv)
    result = validate_app_bundle(args.bundle)
    if args.json:
        print(json.dumps(result, ensure_ascii=False, indent=2))
    else:
        print(f"{'PASS' if result['valid'] else 'FAIL'}: {result['bundle']}")
        print("Scope: contract/reference checks; handlers, APKs, and GUI are not verified.")
        for error in result["errors"]:
            print(f"{error['file']}:{error['field']}: {error['message']}")
        if result["valid"]:
            inventory = result["inventory"]
            print(f"{len(inventory['commands'])} commands, {len(inventory['tools'])} tools, "
                  f"{len(inventory['frontends'])} frontends, {len(inventory['world_events'])} world events")
    return 0 if result["valid"] else 1


if __name__ == "__main__":
    raise SystemExit(main())

"""App bundle admission checks declaration consistency without a device."""
from __future__ import annotations

import copy
import json
from pathlib import Path
import shutil
import subprocess
import sys

import pytest

pytest.importorskip("jsonschema", reason="Install the app-bundles extra to run admission checks.")

from osnativeworld.app_bundle import DEFAULT_SCHEMA_DIR, validate_app_bundle

ROOT = Path(__file__).resolve().parents[1]
SAMPLE = ROOT / "apps/bundles/email-demo"


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def write(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


@pytest.fixture
def bundle(tmp_path):
    destination = tmp_path / "email-demo"
    shutil.copytree(SAMPLE, destination)
    return destination / "bundle.json"


def spec(bundle, key):
    manifest = read(bundle)
    ref = manifest[key]["spec"] if key in ("domain", "world") else manifest[key]
    return bundle.parent / ref


def frontend(bundle):
    return bundle.parent / read(bundle)["frontends"][0]["interaction"]


def mutate(path, change):
    value = read(path)
    change(value)
    write(path, value)
    return value


def failure(bundle, code, field=None):
    result = validate_app_bundle(bundle)
    assert not result["valid"], result
    matching = [error for error in result["errors"] if error["code"] == code]
    assert matching, result["errors"]
    if field:
        assert any(field in error["field"] for error in matching), matching
    assert all(error["file"] and error["field"] and error["message"] for error in matching)
    return result


def tool_action(interaction):
    return next(action for action in interaction["actions"] if action["coverage"]["tool_capability_ids"])


def public_command(domain, excluding=None):
    return next(command for command in domain["commands"]
                if command["exposure"] == "public" and command["id"] != excluding)


def test_repository_sample_accepts_multiple_frontends_without_runtime_claims():
    result = validate_app_bundle(SAMPLE / "bundle.json")
    assert result["valid"], result["errors"]
    assert result["verification_scope"] == "contract_and_reference_checks"
    assert result["runtime_verified"] is False
    inventory = result["inventory"]
    assert len(inventory["frontends"]) == 2
    assert inventory["tools"] and inventory["world_events"]
    for presentation in inventory["frontends"]:
        assert presentation["screens"] and presentation["controls"] and presentation["actions"]
    a, b = [read(SAMPLE / entry["interaction"]) for entry in read(SAMPLE / "bundle.json")["frontends"]]
    assert a["presentation"] != b["presentation"]
    a_commands = {action.get("command_ref") for action in a["actions"] if action.get("command_ref")}
    b_commands = {action.get("command_ref") for action in b["actions"] if action.get("command_ref")}
    assert a_commands & b_commands
    # Frontends may expose different subsets while sharing the same domain.
    assert a_commands != b_commands


def test_dangling_control_action_has_file_and_field_context(bundle):
    path = frontend(bundle)
    def change(value):
        control = next(control for screen in value["screens"] for control in screen["controls"]
                       if control["kind"] == "action")
        control["action_ref"] = "missing_action"
    mutate(path, change)
    result = failure(bundle, "unknown_reference", ".action_ref")
    assert any(error["file"] == str(path) for error in result["errors"])


def test_control_input_and_conditions_are_checked(bundle):
    def change(value):
        control = next(control for screen in value["screens"] for control in screen["controls"]
                       if control["kind"] == "input")
        control["input_ref"] = "missing_input"
        control["enabled_condition_refs"] = ["missing_condition"]
    mutate(frontend(bundle), change)
    result = failure(bundle, "unknown_reference", ".input_ref")
    assert any(".enabled_condition_refs" in error["field"] for error in result["errors"])


def test_domain_side_effect_is_authoritative(bundle):
    interaction = read(frontend(bundle))
    action = next(action for action in interaction["actions"] if action["kind"] == "mutation")
    def change(value):
        command = next(command for command in value["commands"] if command["id"] == action["command_ref"])
        command["side_effect"] = "external_write" if command["side_effect"] == "domain_write" else "domain_write"
    mutate(spec(bundle, "domain"), change)
    failure(bundle, "side_effect", ".side_effect")


def test_query_action_does_not_override_command_side_effect(bundle):
    def change(value):
        action = next(action for action in value["actions"] if action["kind"] == "mutation")
        action["kind"] = "query"
        action["side_effect"] = "none"
        action.pop("execution", None)
    mutate(frontend(bundle), change)
    failure(bundle, "side_effect", ".side_effect")


def test_tool_equivalence_requires_same_command_not_name(bundle):
    action = tool_action(read(frontend(bundle)))
    other = public_command(read(spec(bundle, "domain")), action["command_ref"])
    capability = action["coverage"]["tool_capability_ids"][0]
    def change(value):
        binding = next(binding for binding in value["tool_bindings"] if binding["capability_id"] == capability)
        binding["command_ref"] = other["id"]
    mutate(spec(bundle, "bindings"), change)
    failure(bundle, "binding_mismatch", ".coverage.tool_capability_ids")


def test_input_binding_must_match_action_command(bundle):
    action = tool_action(read(frontend(bundle)))
    other = public_command(read(spec(bundle, "domain")), action["command_ref"])
    def change(value):
        binding = next(binding for binding in value["input_bindings"]
                       if binding["id"] == action["input_binding_ref"])
        binding["command_ref"] = other["id"]
    mutate(spec(bundle, "bindings"), change)
    failure(bundle, "binding_mismatch", ".input_binding_ref")


def test_write_recovery_is_rejected(bundle):
    def change(value):
        command = next(command for command in value["commands"]
                       if command["exposure"] == "public" and command["side_effect"] != "none")
        command["recovery_command_ref"] = command["id"]
    mutate(spec(bundle, "domain"), change)
    failure(bundle, "recovery_write", ".recovery_command_ref")


def test_private_command_cannot_leak_through_gui_and_tools(bundle):
    action = tool_action(read(frontend(bundle)))
    def change(value):
        command = next(command for command in value["commands"] if command["id"] == action["command_ref"])
        command["exposure"] = "evaluator_only"
    mutate(spec(bundle, "domain"), change)
    result = failure(bundle, "private_binding")
    assert any(".tool_bindings" in error["field"] for error in result["errors"])
    assert any(".actions" in error["field"] for error in result["errors"])


def test_private_queries_cannot_drive_gui_screens(bundle):
    query_id = read(frontend(bundle))["screens"][0]["data_query_ref"]
    def change(value):
        query = next(query for query in value["queries"] if query["id"] == query_id)
        query["exposure"] = "evaluator_only"
    mutate(spec(bundle, "domain"), change)
    failure(bundle, "private_binding", ".data_query_ref")


def test_world_control_must_use_private_commands(bundle):
    command = public_command(read(spec(bundle, "domain")))
    def change(value):
        value["lifecycle"]["reset_ref"] = command["id"]
        value["events"][0]["command_ref"] = command["id"]
    mutate(spec(bundle, "world"), change)
    result = failure(bundle, "world_binding")
    assert any(".lifecycle.reset_ref" in error["field"] for error in result["errors"])
    assert any(".events[0].command_ref" in error["field"] for error in result["errors"])


def test_dynamic_event_requires_registered_public_observation(bundle):
    mutate(spec(bundle, "world"), lambda value:
           value["events"][0].update(public_observation_ref="missing_observation"))
    failure(bundle, "unknown_reference", ".public_observation_ref")


@pytest.mark.parametrize("ref", ["../outside.json", "/tmp/outside.json", "C:/outside.json", r"..\outside.json"])
def test_spec_paths_cannot_escape_bundle(bundle, ref):
    mutate(bundle, lambda value: value["domain"].update(spec=ref))
    failure(bundle, "path_escape", ".domain.spec")


def test_symlink_cannot_escape_bundle(bundle, tmp_path):
    outside = tmp_path / "outside.json"
    outside.write_text("{}", encoding="utf-8")
    link = bundle.parent / "escape.json"
    link.symlink_to(outside)
    mutate(bundle, lambda value: value["domain"].update(spec="escape.json"))
    failure(bundle, "path_escape", ".domain.spec")


def test_duplicate_command_ids_are_rejected(bundle):
    def change(value):
        value["commands"].append(dict(value["commands"][0]))
    mutate(spec(bundle, "domain"), change)
    failure(bundle, "duplicate_id", ".commands")


def test_embedded_api_schemas_are_validated(bundle):
    def change(value):
        value["commands"][0]["input_schema"] = {"type": "invalid_type"}
    mutate(spec(bundle, "domain"), change)
    failure(bundle, "schema_definition", ".input_schema")


def test_malformed_spec_reports_load_error(bundle):
    path = spec(bundle, "domain")
    path.write_text("{", encoding="utf-8")
    failure(bundle, "load")


def test_missing_required_effect_is_schema_error(bundle):
    def change(value):
        value["queries"][0].pop("side_effect")
    mutate(spec(bundle, "domain"), change)
    failure(bundle, "schema", ".queries")


def test_offline_schema_never_resolves_external_reference(bundle, tmp_path):
    schemas = tmp_path / "schemas"
    shutil.copytree(DEFAULT_SCHEMA_DIR, schemas)
    mutate(schemas / "domain.schema.json",
           lambda value: value.update({"$ref": "https://invalid.example/schema.json"}))
    result = validate_app_bundle(bundle, schemas)
    assert not result["valid"]
    assert any(error["code"] == "schema_definition" for error in result["errors"])


def test_cli_reports_success_and_nonzero_failure_as_json(bundle):
    script = ROOT / "scripts/checks/validate_app_bundle.py"
    completed = subprocess.run([sys.executable, str(script), str(bundle), "--json"],
                               capture_output=True, text=True, check=False)
    assert completed.returncode == 0, completed.stdout + completed.stderr
    assert json.loads(completed.stdout)["valid"]
    mutate(bundle, lambda value: value["domain"].update(spec="../escape.json"))
    completed = subprocess.run([sys.executable, str(script), str(bundle), "--json"],
                               capture_output=True, text=True, check=False)
    assert completed.returncode == 1
    result = json.loads(completed.stdout)
    assert result["errors"] and not result["valid"]


def test_tools_can_bind_explicit_public_read_queries(bundle):
    query = next(query for query in read(spec(bundle, "domain"))["queries"]
                 if query["exposure"] == "public")
    def change(value):
        value["tool_bindings"].append({"capability_id": "test.read.query", "query_ref": query["id"]})
    mutate(spec(bundle, "bindings"), change)
    result = validate_app_bundle(bundle)
    assert result["valid"], result["errors"]
    assert any(tool.get("query_ref") == query["id"] for tool in result["inventory"]["tools"])


def test_tool_binding_requires_exactly_one_target(bundle):
    query = read(spec(bundle, "domain"))["queries"][0]
    def change(value):
        binding = next(binding for binding in value["tool_bindings"] if "command_ref" in binding)
        binding["query_ref"] = query["id"]
    mutate(spec(bundle, "bindings"), change)
    failure(bundle, "schema", ".tool_bindings")


def test_control_id_is_scoped_to_screen(bundle):
    def change(value):
        screen = copy.deepcopy(value["screens"][0])
        screen["id"] = "additional_screen"
        screen["route"] += "/additional"
        value["screens"].append(screen)
    mutate(frontend(bundle), change)
    result = validate_app_bundle(bundle)
    assert result["valid"], result["errors"]
    controls = result["inventory"]["frontends"][0]["controls"]
    assert any(control["screen_id"] == "additional_screen" for control in controls)


def test_duplicate_control_within_screen_is_rejected(bundle):
    def change(value):
        value["screens"][0]["controls"].append(copy.deepcopy(value["screens"][0]["controls"][0]))
    mutate(frontend(bundle), change)
    failure(bundle, "duplicate_id", ".controls")


@pytest.mark.parametrize("target,field", [
    ("frontend", "frontend_version"), ("frontend", "domain_ref"), ("domain", "version"),
])
def test_declared_versions_must_match_manifest(bundle, target, field):
    path = frontend(bundle) if target == "frontend" else spec(bundle, "domain")
    def change(value):
        if field == "domain_ref":
            value[field]["version"] = "different"
        else:
            value[field] = "different"
    mutate(path, change)
    failure(bundle, "identity", "." + field)


def test_claimed_verified_equivalence_requires_future_evidence_protocol(bundle):
    def change(value):
        action = tool_action(value)
        action["coverage"]["equivalence"] = "verified"
        action["coverage"]["evidence_refs"] = ["unverified_file.json"]
    mutate(frontend(bundle), change)
    failure(bundle, "schema", ".coverage")


def test_manifest_symlink_cannot_move_bundle_boundary(bundle, tmp_path):
    outside = tmp_path / "outside-manifest.json"
    shutil.copyfile(bundle, outside)
    bundle.unlink()
    bundle.symlink_to(outside)
    failure(bundle, "path_escape")


def test_tool_schemas_are_projected_from_the_single_domain_definition(bundle):
    bindings = read(spec(bundle, "bindings"))
    binding = next(entry for entry in bindings["tool_bindings"] if "command_ref" in entry)
    before = validate_app_bundle(bundle)
    assert before["valid"], before["errors"]
    def change(value):
        command = next(command for command in value["commands"] if command["id"] == binding["command_ref"])
        command["input_schema"].setdefault("properties", {})["new_contract_field"] = {"type": "string"}
    domain = mutate(spec(bundle, "domain"), change)
    after = validate_app_bundle(bundle)
    assert after["valid"], after["errors"]
    canonical = next(command for command in domain["commands"] if command["id"] == binding["command_ref"])
    projected = next(tool for tool in after["inventory"]["tools"]
                     if tool["capability_id"] == binding["capability_id"])
    assert projected["input_schema"] == canonical["input_schema"]
    assert projected["output_schema"] == canonical["output_schema"]
    assert projected["input_schema"] != next(tool for tool in before["inventory"]["tools"]
                                            if tool["capability_id"] == binding["capability_id"])["input_schema"]
    assert all(tool["exposure"] == "public" for tool in after["inventory"]["tools"])
    assert all(tool["side_effect"] == "none" for tool in after["inventory"]["tools"] if "query_ref" in tool)
    assert all(tool["runtime_binding_verified"] is False for tool in after["inventory"]["tools"])
    assert all(tool["transport"] == "transport_neutral_declaration" for tool in after["inventory"]["tools"])


@pytest.mark.parametrize("schema_key,ref_key,ref", [
    ("input_schema", "$ref", "https://invalid.example/schema.json"),
    ("output_schema", "$ref", "https://invalid.example/schema.json"),
    ("input_schema", "$dynamicRef", "https://invalid.example/schema.json"),
    ("input_schema", "$ref", "#/$defs/missing"),
    ("output_schema", "$dynamicRef", "#/$defs/missing"),
    ("input_schema", "$ref", "#named_anchor"),
])
def test_embedded_schema_references_fail_closed(bundle, schema_key, ref_key, ref):
    def change(value):
        value["commands"][0][schema_key] = {ref_key: ref}
    mutate(spec(bundle, "domain"), change)
    failure(bundle, "schema_definition", "." + schema_key)


def test_embedded_local_defs_pointers_are_supported(bundle):
    schema = {
        "type": "object",
        "$defs": {"identifier": {"type": "string"}, "a/b": {"type": "integer"}},
        "properties": {
            "id": {"$ref": "#/$defs/identifier"},
            "escaped": {"$ref": "#/$defs/a~1b"},
        },
    }
    mutate(spec(bundle, "domain"), lambda value: value["commands"][0].update(input_schema=schema))
    result = validate_app_bundle(bundle)
    assert result["valid"], result["errors"]


@pytest.mark.parametrize("schema", [
    {"$defs": {"nested": {"$id": "https://invalid.example/nested", "type": "string"}}},
    {"$defs": {"named": {"$anchor": "named", "type": "string"}}},
    {"$defs": {"named": {"$dynamicAnchor": "named", "type": "string"}}},
    {"$ref": "#/default", "default": {"$ref": "https://invalid.example/schema.json"}},
    {"$ref": "#/default", "default": "not a schema"},
])
def test_unsupported_resources_and_referenced_data_cannot_bypass_ref_checks(bundle, schema):
    mutate(spec(bundle, "domain"), lambda value: value["commands"][0].update(input_schema=schema))
    failure(bundle, "schema_definition", ".input_schema")


def test_literal_default_is_not_mistaken_for_a_schema_reference(bundle):
    schema = {"type": "object", "default": {"$ref": "https://invalid.example/literal-data"}}
    mutate(spec(bundle, "domain"), lambda value: value["commands"][0].update(input_schema=schema))
    result = validate_app_bundle(bundle)
    assert result["valid"], result["errors"]


def test_admission_schema_dangling_pointer_is_rejected(bundle, tmp_path):
    schemas = tmp_path / "schemas"
    shutil.copytree(DEFAULT_SCHEMA_DIR, schemas)
    mutate(schemas / "domain.schema.json", lambda value: value.update({"$ref": "#/$defs/missing"}))
    result = validate_app_bundle(bundle, schemas)
    assert not result["valid"]
    assert any(error["code"] == "schema_definition" for error in result["errors"])


def add_query_button(bundle):
    domain = read(spec(bundle, "domain"))
    query = next(entry for entry in domain["queries"] if entry["exposure"] == "public")
    bindings_path = spec(bundle, "bindings")
    bindings = read(bindings_path)
    tool = next(entry for entry in bindings["tool_bindings"] if entry.get("query_ref") == query["id"])
    bindings["input_bindings"].append({"id": "test.query_request", "query_ref": query["id"]})
    write(bindings_path, bindings)
    interaction_path = frontend(bundle)
    interaction = read(interaction_path)
    action = copy.deepcopy(next(entry for entry in interaction["actions"] if entry["kind"] == "mutation"))
    action.update(id="test.read_query", kind="query", side_effect="none",
                  query_ref=query["id"], input_binding_ref="test.query_request")
    action.pop("command_ref")
    action.pop("execution")
    action["coverage"] = {"gui": True, "tool_capability_ids": [tool["capability_id"]], "equivalence": "planned"}
    interaction["actions"].append(action)
    interaction["screens"][0]["controls"].append({
        "id": "test_refresh", "kind": "action", "role": "secondary",
        "label": "Refresh data", "action_ref": action["id"],
    })
    write(interaction_path, interaction)
    return query, action


def test_pure_read_gui_query_uses_same_query_as_tool_without_command_facade(bundle):
    query, action = add_query_button(bundle)
    result = validate_app_bundle(bundle)
    assert result["valid"], result["errors"]
    projected = next(entry for entry in result["inventory"]["frontends"][0]["actions"]
                     if entry["action_id"] == action["id"])
    assert projected["query_ref"] == query["id"]
    assert projected["command_ref"] is None


@pytest.mark.parametrize("invalid", ["both_targets", "execution"])
def test_pure_query_action_rejects_mixed_target_and_execution(bundle, invalid):
    query, action = add_query_button(bundle)
    interaction_path = frontend(bundle)
    def change(value):
        entry = next(entry for entry in value["actions"] if entry["id"] == action["id"])
        if invalid == "both_targets":
            entry["command_ref"] = public_command(read(spec(bundle, "domain")))["id"]
        else:
            entry["execution"] = copy.deepcopy(next(entry for entry in value["actions"]
                                                   if entry["kind"] == "mutation")["execution"])
    mutate(interaction_path, change)
    failure(bundle, "schema", ".actions")


def test_query_input_binding_requires_same_query_target(bundle):
    query, action = add_query_button(bundle)
    other = next(entry for entry in read(spec(bundle, "domain"))["queries"] if entry["id"] != query["id"])
    def change(value):
        binding = next(entry for entry in value["input_bindings"] if entry["id"] == "test.query_request")
        binding["query_ref"] = other["id"]
    mutate(spec(bundle, "bindings"), change)
    failure(bundle, "binding_mismatch", ".input_binding_ref")


@pytest.mark.parametrize("location", ["root", "nested", "referenced_default"])
@pytest.mark.parametrize("dialect", [
    "http://json-schema.org/draft-07/schema#",
    "https://json-schema.org/draft/2019-09/schema",
    "https://invalid.example/unknown-dialect",
])
def test_other_schema_dialects_cannot_hide_remote_dependency_refs(bundle, location, dialect):
    legacy = {
        "$schema": dialect, "type": "object",
        "dependencies": {"x": {"$ref": "https://invalid.example/schema.json"}},
    }
    if location == "root":
        schema = legacy
    elif location == "nested":
        schema = {"type": "object", "properties": {"p": legacy}}
    else:
        schema = {"$ref": "#/default", "default": legacy}
    mutate(spec(bundle, "domain"), lambda value: value["commands"][0].update(input_schema=schema))
    failure(bundle, "schema_definition", ".$schema")


@pytest.mark.parametrize("suffix", ["", "#"])
def test_canonical_2020_dialect_is_supported_for_actual_schema_nodes(bundle, suffix):
    dialect = "https://json-schema.org/draft/2020-12/schema" + suffix
    schema = {
        "$schema": dialect, "type": "object",
        "properties": {"p": {"$schema": dialect, "type": "string"}},
    }
    mutate(spec(bundle, "domain"), lambda value: value["commands"][0].update(input_schema=schema))
    result = validate_app_bundle(bundle)
    assert result["valid"], result["errors"]


def test_unreferenced_literal_default_may_contain_dialect_data(bundle):
    schema = {
        "type": "object",
        "default": {
            "$schema": "http://json-schema.org/draft-07/schema#",
            "dependencies": {"x": {"$ref": "https://invalid.example/literal-data"}},
        },
    }
    mutate(spec(bundle, "domain"), lambda value: value["commands"][0].update(input_schema=schema))
    result = validate_app_bundle(bundle)
    assert result["valid"], result["errors"]

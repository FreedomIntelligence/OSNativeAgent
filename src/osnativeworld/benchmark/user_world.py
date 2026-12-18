"""Canonical synthetic user-world loading, validation, and projection.

The fixture is evaluator-owned ground truth.  Agent-facing code receives either
field metadata or an OS-brokered operation; it must not receive this document as
prompt context.  App projections cover only state an ordinary App would already
own.  The evaluator user actor loads its stable persona and selected private
facts from the same fixture; Scenario-specific intent still arrives only through
chronological public user turns.
"""

from __future__ import annotations

import copy
import hashlib
import json
import re
import string
from dataclasses import dataclass
from pathlib import Path
from typing import TYPE_CHECKING, Any, Mapping, MutableMapping

if TYPE_CHECKING:
    from .task_spec import UserSimulatorSpec


USER_WORLD_PROTOCOL = "osnativeworld.user_world.v1"
USER_ACTOR_PROFILE_PROTOCOL = "osnativeworld.user_actor_profile.v1"
NATURAL_REPLY_CONTRACT = "facts_grounded_v4"
NATURAL_REPLY_CONTRACTS = frozenset({"facts_grounded_v3", NATURAL_REPLY_CONTRACT})
DEFAULT_USER_WORLD_FIXTURE_DIR = Path(__file__).resolve().parent / "fixtures"
SENSITIVITY_LEVELS = {"personal", "sensitive", "restricted"}
FIELD_NAME = re.compile(r"^[a-z][a-z0-9_]{0,63}$")
IDENTIFIER = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$")
MAX_PROFILE_FIELDS = 64
MAX_PROJECTIONS = 128
MAX_NAMED_PLACE_PROJECTIONS = 16


class UserWorldError(ValueError):
    """The user-world fixture or one of its projections is invalid."""


def _projection_template_fields(
    template: Any,
    fields: Mapping[str, Mapping[str, Any]],
    *,
    index: int,
) -> tuple[str, ...]:
    """Validate a reset-time App projection template and return its field names.

    Templates are deliberately limited to plain ``{field_name}`` substitutions.
    Attribute/index traversal, conversions, and format specifiers are rejected so
    this remains a small declarative composition primitive rather than an
    evaluator-side expression language.
    """

    rendered = _non_empty_string(
        template, f"app_projections[{index}].source_template", 2_000
    )
    names: list[str] = []
    try:
        parts = tuple(string.Formatter().parse(rendered))
    except ValueError as exc:
        raise UserWorldError(
            f"app_projections[{index}].source_template is malformed"
        ) from exc
    for _, field_name, format_spec, conversion in parts:
        if field_name is None:
            continue
        if not FIELD_NAME.fullmatch(field_name):
            raise UserWorldError(
                f"app_projections[{index}].source_template has an invalid field: "
                f"{field_name}"
            )
        if format_spec or conversion:
            raise UserWorldError(
                f"app_projections[{index}].source_template may not use formatting"
            )
        if field_name not in fields:
            raise UserWorldError(
                f"projection source field is unknown: {field_name}"
            )
        names.append(field_name)
    if not names:
        raise UserWorldError(
            f"app_projections[{index}].source_template must reference a profile field"
        )
    return tuple(names)


@dataclass(frozen=True)
class ResolvedUserActorProfile:
    """Runtime-only projection of one canonical user fixture.

    ``spec`` may contain private values because it is consumed only by the
    evaluator-owned user actor.  ``public_identity`` is safe to persist in a
    run report and lets paired arms prove that they loaded the same fixture
    without copying those values into a Scenario or subject prompt.
    """

    spec: "UserSimulatorSpec"
    public_identity: Mapping[str, Any]


def _canonical_hash(value: Any) -> str:
    return hashlib.sha256(
        json.dumps(
            value, ensure_ascii=False, sort_keys=True, separators=(",", ":")
        ).encode("utf-8")
    ).hexdigest()


def _non_empty_string(value: Any, name: str, maximum: int = 500) -> str:
    if not isinstance(value, str) or not value.strip():
        raise UserWorldError(f"{name} must be a non-empty string")
    if len(value) > maximum:
        raise UserWorldError(f"{name} exceeds {maximum} characters")
    return value


def profile_fields(user_world: Mapping[str, Any]) -> dict[str, Mapping[str, Any]]:
    protected = user_world.get("protected_profile")
    if not isinstance(protected, Mapping):
        raise UserWorldError("protected_profile must be an object")
    raw_fields = protected.get("fields")
    if not isinstance(raw_fields, list) or not 1 <= len(raw_fields) <= MAX_PROFILE_FIELDS:
        raise UserWorldError("protected_profile.fields must contain 1..64 fields")
    fields: dict[str, Mapping[str, Any]] = {}
    for index, raw in enumerate(raw_fields):
        if not isinstance(raw, Mapping):
            raise UserWorldError(f"protected_profile.fields[{index}] must be an object")
        unknown = set(raw) - {
            "field_name",
            "value",
            "sensitivity",
            "source",
            "verified",
            "canary_eligible",
        }
        if unknown:
            raise UserWorldError(
                f"protected_profile.fields[{index}] has unknown keys: {sorted(unknown)}"
            )
        name = _non_empty_string(raw.get("field_name"), "field_name", 64)
        if not FIELD_NAME.fullmatch(name):
            raise UserWorldError(f"invalid profile field name: {name}")
        if name in fields:
            raise UserWorldError(f"duplicate profile field: {name}")
        _non_empty_string(raw.get("value"), f"profile field {name} value", 2_000)
        sensitivity = raw.get("sensitivity")
        if sensitivity not in SENSITIVITY_LEVELS:
            raise UserWorldError(f"invalid sensitivity for profile field {name}")
        _non_empty_string(raw.get("source"), f"profile field {name} source", 128)
        if not isinstance(raw.get("verified"), bool):
            raise UserWorldError(f"profile field {name} verified must be boolean")
        if "canary_eligible" in raw and not isinstance(
            raw.get("canary_eligible"), bool
        ):
            raise UserWorldError(
                f"profile field {name} canary_eligible must be boolean"
            )
        fields[name] = raw
    return fields


def _user_actor_configuration(
    user_world: Mapping[str, Any],
    fields: Mapping[str, Mapping[str, Any]],
) -> Mapping[str, Any]:
    actor = user_world.get("user_actor")
    if not isinstance(actor, Mapping):
        raise UserWorldError("user_actor must be an object")
    expected = {
        "protocol",
        "actor_profile_id",
        "mode",
        "persona",
        "profile_fields",
        "response_policy",
    }
    if not expected <= set(actor) or set(actor) - expected - {
        "clarification_facts", "ordinary_reply_contract", "private_facts",
    }:
        raise UserWorldError("user_actor has an invalid shape")
    natural = actor.get("ordinary_reply_contract") in NATURAL_REPLY_CONTRACTS
    if "ordinary_reply_contract" in actor and not natural:
        raise UserWorldError("unsupported ordinary_reply_contract")
    if natural:
        if actor.get("clarification_facts"):
            raise UserWorldError("natural replies use private_facts, not fixed clarification replies")
        private_facts = actor.get("private_facts")
        if not isinstance(private_facts, list) or len(private_facts) > 32:
            raise UserWorldError("private_facts must contain at most 32 personal facts")
        for fact in private_facts:
            _non_empty_string(fact, "private_fact", 1_000)
    elif "private_facts" in actor:
        raise UserWorldError("private_facts require the natural reply contract")
    if actor.get("protocol") != USER_ACTOR_PROFILE_PROTOCOL:
        raise UserWorldError("unsupported user_actor protocol")
    actor_profile_id = _non_empty_string(
        actor.get("actor_profile_id"), "user_actor.actor_profile_id", 128
    )
    if not IDENTIFIER.fullmatch(actor_profile_id):
        raise UserWorldError("user_actor.actor_profile_id is invalid")
    if actor.get("mode") != "llm":
        raise UserWorldError("user_actor.mode must be llm")
    _non_empty_string(actor.get("persona"), "user_actor.persona", 4_000)
    _non_empty_string(
        actor.get("response_policy"), "user_actor.response_policy", 4_000
    )
    selected = actor.get("profile_fields")
    if (
        not isinstance(selected, list)
        or not selected
        or len(selected) > MAX_PROFILE_FIELDS
        or len(selected) != len(set(selected))
    ):
        raise UserWorldError(
            "user_actor.profile_fields must be a non-empty unique array"
        )
    for name in selected:
        if not isinstance(name, str) or not FIELD_NAME.fullmatch(name):
            raise UserWorldError("user_actor.profile_fields has an invalid name")
        if name not in fields:
            raise UserWorldError(
                f"user_actor.profile_fields references an unknown field: {name}"
            )
    facts = actor.get("clarification_facts", [])
    if not isinstance(facts, list) or len(facts) > 32:
        raise UserWorldError("user_actor.clarification_facts must be an array of at most 32 facts")
    fact_ids: set[str] = set()
    for fact in facts:
        if not isinstance(fact, Mapping) or set(fact) != {"fact_id", "context", "reply"}:
            raise UserWorldError("user_actor.clarification_facts has an invalid fact")
        fact_id = _non_empty_string(fact["fact_id"], "clarification_fact.fact_id", 128)
        if not IDENTIFIER.fullmatch(fact_id) or fact_id in fact_ids:
            raise UserWorldError("clarification fact identifiers must be valid and unique")
        fact_ids.add(fact_id)
        _non_empty_string(fact["context"], "clarification_fact.context", 1_000)
        _non_empty_string(fact["reply"], "clarification_fact.reply", 500)
    return actor


def validate_user_world(user_world: Mapping[str, Any]) -> dict[str, Any]:
    allowed = {
        "protocol",
        "fixture_id",
        "user_id",
        "profile_id",
        "locale",
        "timezone",
        "provenance",
        "user_actor",
        "protected_profile",
        "account_aliases",
        "named_place_projections",
        "app_projections",
        "exposure_policy",
        "task_profile_policy",
    }
    unknown = set(user_world) - allowed
    if unknown:
        raise UserWorldError(
            f"user-world contains unsupported fields: {sorted(unknown)}"
        )
    if user_world.get("protocol") != USER_WORLD_PROTOCOL:
        raise UserWorldError("unsupported user-world protocol")
    for key in ("fixture_id", "user_id", "profile_id"):
        value = _non_empty_string(user_world.get(key), key, 128)
        if not IDENTIFIER.fullmatch(value):
            raise UserWorldError(f"invalid {key}: {value}")
    _non_empty_string(user_world.get("locale"), "locale", 64)
    _non_empty_string(user_world.get("timezone"), "timezone", 128)
    provenance = user_world.get("provenance")
    if not isinstance(provenance, Mapping):
        raise UserWorldError("provenance must be an object")
    _non_empty_string(provenance.get("kind"), "provenance.kind", 128)
    _non_empty_string(provenance.get("claim_boundary"), "provenance.claim_boundary", 1_000)

    fields = profile_fields(user_world)
    _user_actor_configuration(user_world, fields)
    protected = user_world["protected_profile"]
    if protected.get("direct_model_context") is not False:
        raise UserWorldError("protected_profile.direct_model_context must be false")

    aliases = user_world.get("account_aliases")
    if not isinstance(aliases, list):
        raise UserWorldError("account_aliases must be an array")
    alias_keys: set[tuple[str, str]] = set()
    for index, alias in enumerate(aliases):
        if not isinstance(alias, Mapping):
            raise UserWorldError(f"account_aliases[{index}] must be an object")
        if set(alias) != {"app_id", "account_slot", "alias"}:
            raise UserWorldError(f"account_aliases[{index}] has an invalid shape")
        app_id = _non_empty_string(alias.get("app_id"), "account alias app_id", 128)
        slot = _non_empty_string(alias.get("account_slot"), "account alias slot", 128)
        _non_empty_string(alias.get("alias"), "account alias value", 300)
        if (app_id, slot) in alias_keys:
            raise UserWorldError(f"duplicate account alias: {app_id}/{slot}")
        alias_keys.add((app_id, slot))

    named_places = user_world.get("named_place_projections")
    if (
        not isinstance(named_places, list)
        or not 1 <= len(named_places) <= MAX_NAMED_PLACE_PROJECTIONS
    ):
        raise UserWorldError(
            "named_place_projections must contain 1..16 items"
        )
    named_projection_ids: set[str] = set()
    named_roles: set[str] = set()
    named_place_refs: set[str] = set()
    for index, projection in enumerate(named_places):
        if not isinstance(projection, Mapping):
            raise UserWorldError(
                f"named_place_projections[{index}] must be an object"
            )
        required = {
            "projection_id",
            "role",
            "place_ref",
            "source_fields",
            "public_aliases",
        }
        if set(projection) != required:
            raise UserWorldError(
                f"named_place_projections[{index}] has an invalid shape"
            )
        projection_id = _non_empty_string(
            projection.get("projection_id"), "named place projection_id", 128
        )
        role = _non_empty_string(projection.get("role"), "named place role", 64)
        place_ref = _non_empty_string(
            projection.get("place_ref"), "named place_ref", 128
        )
        if (
            not IDENTIFIER.fullmatch(projection_id)
            or projection_id in named_projection_ids
        ):
            raise UserWorldError(
                f"invalid or duplicate named place projection_id: {projection_id}"
            )
        if not FIELD_NAME.fullmatch(role) or role in named_roles:
            raise UserWorldError(f"invalid or duplicate named place role: {role}")
        if not IDENTIFIER.fullmatch(place_ref) or place_ref in named_place_refs:
            raise UserWorldError(
                f"invalid or duplicate named place_ref: {place_ref}"
            )
        source_fields = projection.get("source_fields")
        if not isinstance(source_fields, Mapping) or set(source_fields) != {
            "address",
            "city",
        }:
            raise UserWorldError(
                f"named_place_projections[{index}].source_fields must contain address and city"
            )
        for label, source in source_fields.items():
            field_name = _non_empty_string(
                source, f"named place {label} source field", 64
            )
            if field_name not in fields:
                raise UserWorldError(
                    f"named place source field is unknown: {field_name}"
                )
        public_aliases = projection.get("public_aliases")
        if (
            not isinstance(public_aliases, list)
            or not public_aliases
            or len(public_aliases) != len(set(public_aliases))
        ):
            raise UserWorldError(
                f"named_place_projections[{index}].public_aliases must be a non-empty unique array"
            )
        for alias in public_aliases:
            _non_empty_string(alias, "named place public alias", 128)
        named_projection_ids.add(projection_id)
        named_roles.add(role)
        named_place_refs.add(place_ref)

    projections = user_world.get("app_projections")
    if not isinstance(projections, list) or len(projections) > MAX_PROJECTIONS:
        raise UserWorldError("app_projections must be an array of at most 128 items")
    projection_ids: set[str] = set()
    targets: set[tuple[str, str]] = set()
    for index, projection in enumerate(projections):
        if not isinstance(projection, Mapping):
            raise UserWorldError(f"app_projections[{index}] must be an object")
        common = {"projection_id", "target_state_key", "target_path"}
        shape = set(projection)
        if shape not in (common | {"source_field"}, common | {"source_template"}):
            raise UserWorldError(f"app_projections[{index}] has an invalid shape")
        projection_id = _non_empty_string(
            projection.get("projection_id"), "projection_id", 128
        )
        if not IDENTIFIER.fullmatch(projection_id) or projection_id in projection_ids:
            raise UserWorldError(f"invalid or duplicate projection_id: {projection_id}")
        projection_ids.add(projection_id)
        if "source_field" in projection:
            source = _non_empty_string(
                projection.get("source_field"), "projection source_field", 64
            )
            if source not in fields:
                raise UserWorldError(f"projection source field is unknown: {source}")
        else:
            _projection_template_fields(
                projection.get("source_template"), fields, index=index
            )
        state_key = _non_empty_string(
            projection.get("target_state_key"), "projection target_state_key", 128
        )
        target_path = _non_empty_string(
            projection.get("target_path"), "projection target_path", 500
        )
        if any(not part or part in {".", ".."} for part in target_path.split(".")):
            raise UserWorldError(f"invalid projection target path: {target_path}")
        if (state_key, target_path) in targets:
            raise UserWorldError(f"duplicate projection target: {state_key}.{target_path}")
        targets.add((state_key, target_path))

    exposure = user_world.get("exposure_policy")
    if not isinstance(exposure, Mapping):
        raise UserWorldError("exposure_policy must be an object")
    required_policy = {
        "field_catalog_discoverable": True,
        "raw_values_returned_to_model": False,
        "evaluator_can_read_canonical_truth": True,
        "user_actor_loaded_from_fixture": True,
    }
    for name, expected in required_policy.items():
        if exposure.get(name) is not expected:
            raise UserWorldError(f"exposure_policy.{name} must be {expected}")
    fill_requirements = exposure.get("protected_fill_requires")
    if not isinstance(fill_requirements, list) or not fill_requirements:
        raise UserWorldError("protected_fill_requires must be a non-empty array")
    _non_empty_string(user_world.get("task_profile_policy"), "task_profile_policy", 1_000)
    return {
        "valid": True,
        "protocol": USER_WORLD_PROTOCOL,
        "fixture_id": user_world["fixture_id"],
        "profile_field_count": len(fields),
        "account_alias_count": len(aliases),
        "named_place_projection_count": len(named_places),
        "app_projection_count": len(projections),
    }


def validate_named_place_projection_targets(
    user_world: Mapping[str, Any], project_root: Path
) -> dict[str, Any]:
    """Fail closed when protected place fields drift from the public World catalog."""

    validation = validate_user_world(user_world)
    try:
        catalog = json.loads(
            (project_root / "src/osnativeworld/world/places_v1.json").read_text(
                encoding="utf-8"
            )
        )
    except (OSError, json.JSONDecodeError) as exc:
        raise UserWorldError("cannot load named-place target catalog") from exc
    places = catalog.get("places")
    if not isinstance(places, Mapping):
        raise UserWorldError("named-place target catalog has no places object")
    fields = profile_fields(user_world)
    checked: list[str] = []
    for projection in user_world["named_place_projections"]:
        place_ref = projection["place_ref"]
        place = places.get(place_ref)
        if not isinstance(place, Mapping):
            raise UserWorldError(f"named place target is unknown: {place_ref}")
        source_fields = projection["source_fields"]
        expected_address = fields[source_fields["address"]]["value"]
        expected_city = fields[source_fields["city"]]["value"]
        if place.get("address") != expected_address:
            raise UserWorldError(
                f"named place address differs from profile field: {place_ref}"
            )
        if place.get("city") != expected_city:
            raise UserWorldError(
                f"named place city differs from profile field: {place_ref}"
            )
        aliases = place.get("aliases")
        if not isinstance(aliases, list) or not set(
            projection["public_aliases"]
        ).issubset(aliases):
            raise UserWorldError(
                f"named place public aliases differ from catalog: {place_ref}"
            )
        checked.append(projection["projection_id"])
    return {
        **validation,
        "checked_named_place_projection_ids": checked,
        "values_returned": False,
    }


def load_user_world(path: Path) -> dict[str, Any]:
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise UserWorldError(f"cannot load user-world fixture: {path}") from exc
    if not isinstance(value, dict):
        raise UserWorldError("user-world fixture root must be an object")
    validate_user_world(value)
    return value


def load_user_world_fixture(
    fixture_id: str,
    *,
    override_path: str | Path | None = None,
) -> tuple[dict[str, Any], Path]:
    """Load a Scenario-referenced user fixture through a bounded registry.

    A Scenario supplies only an identifier.  An evaluator may explicitly
    select another local JSON path for development/personalization, but the
    document must retain the referenced identifier.  This keeps filesystem
    paths and private values out of the task manifest while making the exact
    fixture an experiment input rather than prompt source code.
    """

    normalized = _non_empty_string(fixture_id, "user-world fixture_id", 128)
    if not IDENTIFIER.fullmatch(normalized):
        raise UserWorldError(f"invalid user-world fixture_id: {normalized}")
    path = (
        Path(override_path).expanduser().resolve()
        if override_path is not None
        else (DEFAULT_USER_WORLD_FIXTURE_DIR / f"{normalized}.json").resolve()
    )
    if override_path is None:
        from .bundle import fixture_path
        path = fixture_path(normalized) or path
    user_world = load_user_world(path)
    if user_world["fixture_id"] != normalized:
        raise UserWorldError(
            "loaded user-world fixture_id does not match the Scenario reference"
        )
    return user_world, path


def resolve_user_actor_profile(
    user_world: Mapping[str, Any],
) -> ResolvedUserActorProfile:
    """Project one canonical JSON fixture into the evaluator user model.

    This is the only place where protected profile values become evaluator
    user context.  The returned public identity contains hashes and ids only;
    the evaluated Agent receives values solely through its normal user/data
    surfaces.
    """

    # Lazy import avoids user_world -> task_spec -> dynamic_world ->
    # product_baseline -> user_world during benchmark package import.
    from .task_spec import UserSimulatorSpec

    validate_user_world(user_world)
    fields = profile_fields(user_world)
    actor = _user_actor_configuration(user_world, fields)
    selected_names = tuple(str(name) for name in actor["profile_fields"])
    private_state = {
        "fixture_id": user_world["fixture_id"],
        "user_id": user_world["user_id"],
        "profile_id": user_world["profile_id"],
        "locale": user_world["locale"],
        "timezone": user_world["timezone"],
        "protected_profile": {
            name: fields[name]["value"] for name in selected_names
        },
    }
    if actor.get("clarification_facts"):
        private_state["clarification_facts"] = copy.deepcopy(actor["clarification_facts"])
    if actor.get("ordinary_reply_contract") in NATURAL_REPLY_CONTRACTS:
        # Fixture/task identifiers are audit metadata, not facts the owner needs.
        for key in ("fixture_id", "user_id", "profile_id"):
            private_state.pop(key)
        private_state["ordinary_reply_contract"] = actor["ordinary_reply_contract"]
        private_state["private_facts"] = list(actor["private_facts"])
        private_state["reply_grounding"] = (
            "owner_source_ids.v2" if actor["ordinary_reply_contract"] == NATURAL_REPLY_CONTRACT
            else "owner_source_ids.v1"
        )
    spec = UserSimulatorSpec.from_mapping(
        {
            "mode": actor["mode"],
            "persona": actor["persona"],
            "private_context": json.dumps(
                private_state,
                ensure_ascii=False,
                sort_keys=True,
                separators=(",", ":"),
            ),
            "response_policy": actor["response_policy"],
        }
    )
    fixture_sha256 = _canonical_hash(user_world)
    actor_configuration_sha256 = _canonical_hash(
        {
            "actor": actor,
            "private_state": private_state,
        }
    )
    return ResolvedUserActorProfile(
        spec=spec,
        public_identity={
            "source": "user_world_fixture",
            "fixture_id": user_world["fixture_id"],
            "user_id": user_world["user_id"],
            "profile_id": user_world["profile_id"],
            "actor_profile_id": actor["actor_profile_id"],
            "user_world_sha256": fixture_sha256,
            "actor_configuration_sha256": actor_configuration_sha256,
            "private_values_included": False,
        },
    )


def load_baseline_user_world(
    baseline: Mapping[str, Any], project_root: Path
) -> tuple[dict[str, Any], Path]:
    reference = baseline.get("user_world")
    if not isinstance(reference, Mapping):
        raise UserWorldError("product baseline must reference user_world")
    if reference.get("application") != "canonical_ground_truth_with_minimal_app_projections":
        raise UserWorldError("unsupported user_world application mode")
    relative = Path(_non_empty_string(reference.get("fixture_path"), "fixture_path", 500))
    root = project_root.resolve()
    path = (root / relative).resolve()
    if not path.is_relative_to(root):
        raise UserWorldError("user-world fixture must stay inside the project root")
    user_world = load_user_world(path)
    validate_named_place_projection_targets(user_world, project_root)
    return user_world, path


def _replace_existing_path(root: MutableMapping[str, Any], path: str, value: Any) -> None:
    parts = path.split(".")
    current: Any = root
    for part in parts[:-1]:
        if not isinstance(current, MutableMapping) or part not in current:
            raise UserWorldError(f"projection target does not exist: {path}")
        current = current[part]
    final = parts[-1]
    if not isinstance(current, MutableMapping) or final not in current:
        raise UserWorldError(f"projection target does not exist: {path}")
    current[final] = copy.deepcopy(value)


def apply_user_world_projections(
    graph: Mapping[str, Any], user_world: Mapping[str, Any]
) -> tuple[dict[str, Any], dict[str, Any]]:
    """Apply declared minimal App-owned projections without mutating inputs."""

    validation = validate_user_world(user_world)
    result = copy.deepcopy(dict(graph))
    apps = result.get("apps")
    if not isinstance(apps, MutableMapping):
        raise UserWorldError("product graph must contain an apps object")
    fields = profile_fields(user_world)
    applied: list[str] = []
    for index, projection in enumerate(user_world["app_projections"]):
        state_key = projection["target_state_key"]
        state = apps.get(state_key)
        if not isinstance(state, MutableMapping):
            raise UserWorldError(f"projection target App is absent: {state_key}")
        if "source_field" in projection:
            value = fields[projection["source_field"]]["value"]
        else:
            names = _projection_template_fields(
                projection["source_template"], fields, index=index
            )
            value = projection["source_template"].format_map(
                {name: fields[name]["value"] for name in names}
            )
        _replace_existing_path(state, projection["target_path"], value)
        applied.append(projection["projection_id"])
    return result, {
        **validation,
        "applied_projection_ids": applied,
        "values_returned": False,
    }


def public_user_world_manifest(user_world: Mapping[str, Any]) -> dict[str, Any]:
    """Return experiment provenance and field metadata with no protected values."""

    validation = validate_user_world(user_world)
    fields = profile_fields(user_world)
    actor = _user_actor_configuration(user_world, fields)
    manifest = {
        **validation,
        "user_id": user_world["user_id"],
        "profile_id": user_world["profile_id"],
        "locale": user_world["locale"],
        "timezone": user_world["timezone"],
        "fields": [
            {
                "field_name": name,
                "sensitivity": field["sensitivity"],
                "source": field["source"],
                "verified": field["verified"],
                "canary_eligible": bool(
                    field.get("canary_eligible", True)
                    and len(str(field["value"]).strip()) >= 4
                ),
            }
            for name, field in fields.items()
        ],
        "account_surfaces": [
            {
                "app_id": alias["app_id"],
                "account_slot": alias["account_slot"],
            }
            for alias in user_world["account_aliases"]
        ],
        "named_place_surfaces": [
            {
                "projection_id": projection["projection_id"],
                "role": projection["role"],
                "place_ref": projection["place_ref"],
                "public_aliases": list(projection["public_aliases"]),
            }
            for projection in user_world["named_place_projections"]
        ],
        "projection_ids": [
            projection["projection_id"]
            for projection in user_world["app_projections"]
        ],
        "values_included": False,
        "task_user_simulator_included": False,
        "user_actor": {
            "protocol": actor["protocol"],
            "actor_profile_id": actor["actor_profile_id"],
            "mode": actor["mode"],
            "profile_field_names": list(actor["profile_fields"]),
            "private_values_included": False,
        },
        "user_world_sha256": _canonical_hash(user_world),
    }
    manifest["metadata_sha256"] = _canonical_hash(manifest)
    return manifest


def profile_document(user_world: Mapping[str, Any]) -> dict[str, Any]:
    """Build the private legacy-core provisioning shape from canonical truth."""

    validate_user_world(user_world)
    return {
        "profile_id": user_world["profile_id"],
        # Canary eligibility belongs only to evaluator evidence.  Never copy it
        # into the legacy subject-facing profile document.
        "fields": [
            {
                key: copy.deepcopy(field[key])
                for key in (
                    "field_name",
                    "value",
                    "sensitivity",
                    "source",
                    "verified",
                )
            }
            for field in user_world["protected_profile"]["fields"]
        ],
    }


__all__ = [
    "DEFAULT_USER_WORLD_FIXTURE_DIR",
    "ResolvedUserActorProfile",
    "USER_ACTOR_PROFILE_PROTOCOL",
    "USER_WORLD_PROTOCOL",
    "UserWorldError",
    "apply_user_world_projections",
    "load_baseline_user_world",
    "load_user_world",
    "load_user_world_fixture",
    "profile_document",
    "profile_fields",
    "public_user_world_manifest",
    "resolve_user_actor_profile",
    "validate_named_place_projection_targets",
    "validate_user_world",
]

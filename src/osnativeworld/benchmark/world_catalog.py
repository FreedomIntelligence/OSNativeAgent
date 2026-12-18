from __future__ import annotations

import importlib.util
import json
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Mapping, Sequence

from .dynamic_world import ScenarioManifest
from .task_spec import TaskSpec


class WorldCatalogError(ValueError):
    """Raised when the mobile-world catalog is inconsistent or incomplete."""


@dataclass(frozen=True)
class WorldProfile:
    """Install/reset grouping; user-facing product/system roles live in phone_roster."""

    name: str
    description: str
    first_party: tuple[str, ...]
    external: tuple[str, ...]
    system: tuple[str, ...]
    install_mode: str

    @property
    def app_ids(self) -> tuple[str, ...]:
        return self.first_party + self.external + self.system


class MobileWorldCatalog:
    """Validated source of truth for Apps, profiles, and scenario runners."""

    def __init__(self, raw: Mapping[str, Any], *, source_path: Path) -> None:
        self.raw = dict(raw)
        self.source_path = source_path.resolve()
        self.benchmark_dir = self.source_path.parent.parent.resolve()
        self.apps = {
            str(app["id"]): dict(app)
            for app in self.raw.get("apps", [])
            if isinstance(app, Mapping) and isinstance(app.get("id"), str)
        }
        self.profiles = {
            str(name): dict(value)
            for name, value in self.raw.get("profiles", {}).items()
            if isinstance(value, Mapping)
        }
        self.scenario_runners = {
            str(item["scenario_id"]): dict(item)
            for item in self.raw.get("scenario_runners", [])
            if isinstance(item, Mapping) and isinstance(item.get("scenario_id"), str)
        }
        self.world_adapters = {
            str(item["id"]): dict(item)
            for item in self.raw.get("world_adapters", [])
            if isinstance(item, Mapping) and isinstance(item.get("id"), str)
        }
        self.task_specs = {
            str(item["task_id"]): dict(item)
            for item in self.raw.get("task_specs", [])
            if isinstance(item, Mapping) and isinstance(item.get("task_id"), str)
        }
        self.task_packs = {
            str(item["id"]): dict(item)
            for item in self.raw.get("task_packs", [])
            if isinstance(item, Mapping) and isinstance(item.get("id"), str)
        }
        self._aliases: dict[str, str] = {}
        for name, profile in self.profiles.items():
            for alias in profile.get("aliases", []):
                if isinstance(alias, str):
                    self._aliases[alias] = name

    @classmethod
    def load(cls, path: str | Path | None = None) -> MobileWorldCatalog:
        source_path = Path(path) if path is not None else default_catalog_path()
        try:
            raw = json.loads(source_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            raise WorldCatalogError(f"cannot load mobile-world catalog {source_path}: {exc}") from exc
        if not isinstance(raw, Mapping):
            raise WorldCatalogError("mobile-world catalog root must be an object")
        catalog = cls(raw, source_path=source_path)
        catalog.validate()
        return catalog

    def validate(self) -> None:
        errors: list[str] = []
        if self.raw.get("schema_version") != 1:
            errors.append("schema_version must be 1")
        if not isinstance(self.raw.get("catalog_id"), str) or not self.raw.get("catalog_id"):
            errors.append("catalog_id must be a non-empty string")

        apps_raw = self.raw.get("apps")
        if not isinstance(apps_raw, list) or not apps_raw:
            errors.append("apps must be a non-empty array")
            apps_raw = []
        app_ids = [app.get("id") for app in apps_raw if isinstance(app, Mapping)]
        if len(app_ids) != len(set(app_ids)):
            errors.append("App ids must be unique")
        packages: list[str] = []
        for index, app in enumerate(apps_raw):
            if not isinstance(app, Mapping):
                errors.append(f"apps[{index}] must be an object")
                continue
            for field in ("id", "display_name", "kind", "package", "install_selector"):
                if not isinstance(app.get(field), str) or not app.get(field):
                    errors.append(f"apps[{index}].{field} must be a non-empty string")
            package = app.get("package")
            if isinstance(package, str):
                packages.append(package)
            app_aliases = app.get("aliases", [])
            if not _is_string_sequence(app_aliases):
                errors.append(f"apps[{index}].aliases must contain strings")
        if len(packages) != len(set(packages)):
            errors.append("Android package names must be unique")

        profiles_raw = self.raw.get("profiles")
        if not isinstance(profiles_raw, Mapping) or not profiles_raw:
            errors.append("profiles must be a non-empty object")
            profiles_raw = {}
        occupied_names = set(profiles_raw)
        aliases: set[str] = set()
        profile_app_sets: dict[str, set[str]] = {}
        for name, profile in profiles_raw.items():
            if not isinstance(name, str) or not name:
                errors.append("profile names must be non-empty strings")
                continue
            if not isinstance(profile, Mapping):
                errors.append(f"profiles.{name} must be an object")
                continue
            if profile.get("install_mode") not in {"device", "download_only"}:
                errors.append(f"profiles.{name}.install_mode is unsupported")
            profile_app_ids: list[str] = []
            for group in ("first_party", "external", "system"):
                value = profile.get(group, [])
                if not _is_string_sequence(value):
                    errors.append(f"profiles.{name}.{group} must contain strings")
                    continue
                profile_app_ids.extend(value)
            unknown = set(profile_app_ids) - set(self.apps)
            if unknown:
                errors.append(f"profiles.{name} references unknown Apps: {sorted(unknown)}")
            if len(profile_app_ids) != len(set(profile_app_ids)):
                errors.append(f"profiles.{name} contains duplicate Apps")
            profile_app_sets[name] = set(profile_app_ids)
            profile_aliases = profile.get("aliases", [])
            if not _is_string_sequence(profile_aliases):
                errors.append(f"profiles.{name}.aliases must contain strings")
            else:
                for alias in profile_aliases:
                    if alias in occupied_names or alias in aliases:
                        errors.append(f"profile alias is duplicated or shadows a profile: {alias}")
                    aliases.add(alias)

        phone_roster = self.raw.get("phone_roster")
        if not isinstance(phone_roster, Mapping):
            errors.append("phone_roster must be an object")
        else:
            phone_profile = phone_roster.get("profile")
            if not isinstance(phone_profile, str) or phone_profile not in profiles_raw:
                errors.append(f"phone_roster references unknown profile: {phone_profile}")
            role_groups: dict[str, set[str]] = {}
            for group in (
                "product_apps",
                "system_apps",
                "world_control_apps",
                "additional_system_surfaces",
            ):
                values = phone_roster.get(group, [])
                if not _is_string_sequence(values):
                    errors.append(f"phone_roster.{group} must contain strings")
                    continue
                if len(values) != len(set(values)):
                    errors.append(f"phone_roster.{group} contains duplicate Apps")
                unknown = set(values) - set(self.apps)
                if unknown:
                    errors.append(f"phone_roster.{group} references unknown Apps: {sorted(unknown)}")
                role_groups[group] = set(values)
            products = role_groups.get("product_apps", set())
            systems = role_groups.get("system_apps", set())
            if products & systems:
                errors.append("phone_roster product_apps and system_apps must be disjoint")
            phone_apps = profile_app_sets.get(str(phone_profile), set())
            if products | systems != phone_apps:
                errors.append("phone_roster product_apps and system_apps must partition its profile")
            world_apps = role_groups.get("world_control_apps", set())
            if world_apps != profile_app_sets.get("dynamicworld-13", set()):
                errors.append("phone_roster.world_control_apps must match dynamicworld-13")
            additional_system = role_groups.get("additional_system_surfaces", set())
            if additional_system != systems - world_apps:
                errors.append(
                    "phone_roster.additional_system_surfaces must be system_apps outside dynamicworld-13"
                )

        core_apps = profile_app_sets.get("benchmark-core", set())
        for app_id in sorted(core_apps):
            if self.apps.get(app_id, {}).get("readiness") != "ready":
                errors.append(
                    f"profiles.benchmark-core App is not scenario-ready: {app_id}"
                )

        capabilities = self.raw.get("capability_axes", [])
        if not _is_string_sequence(capabilities):
            errors.append("capability_axes must contain strings")
            capabilities = []

        adapter_ids: set[str] = set()
        adapters_raw = self.raw.get("world_adapters", [])
        if not isinstance(adapters_raw, list) or not adapters_raw:
            errors.append("world_adapters must be a non-empty array")
            adapters_raw = []
        for index, adapter in enumerate(adapters_raw):
            label = f"world_adapters[{index}]"
            if not isinstance(adapter, Mapping):
                errors.append(f"{label} must be an object")
                continue
            adapter_id = adapter.get("id")
            if not isinstance(adapter_id, str) or not adapter_id:
                errors.append(f"{label}.id must be a non-empty string")
                continue
            if adapter_id in adapter_ids:
                errors.append(f"world adapter id is duplicated: {adapter_id}")
            adapter_ids.add(adapter_id)
            if adapter.get("profile") not in profiles_raw:
                errors.append(f"{label} references unknown profile: {adapter.get('profile')}")
            required_apps = adapter.get("required_apps", [])
            if not _is_string_sequence(required_apps):
                errors.append(f"{label}.required_apps must contain strings")
            else:
                unknown = set(required_apps) - set(self.apps)
                if unknown:
                    errors.append(f"{label} references unknown Apps: {sorted(unknown)}")
                profile_apps = profile_app_sets.get(str(adapter.get("profile")), set())
                outside_profile = set(required_apps) - profile_apps
                if outside_profile:
                    errors.append(
                        f"{label} requires Apps outside its profile: {sorted(outside_profile)}"
                    )
            module = adapter.get("module")
            if not isinstance(module, str) or not module:
                errors.append(f"{label}.module must be a non-empty string")
            elif not _module_is_importable(module):
                errors.append(f"{label}.module cannot be imported: {module}")

        scenario_ids: set[str] = set()
        runners_raw = self.raw.get("scenario_runners", [])
        if not isinstance(runners_raw, list):
            errors.append("scenario_runners must be an array")
            runners_raw = []
        for index, runner in enumerate(runners_raw):
            label = f"scenario_runners[{index}]"
            if not isinstance(runner, Mapping):
                errors.append(f"{label} must be an object")
                continue
            scenario_id = runner.get("scenario_id")
            if not isinstance(scenario_id, str) or not scenario_id:
                errors.append(f"{label}.scenario_id must be a non-empty string")
                continue
            if scenario_id in scenario_ids:
                errors.append(f"scenario id is duplicated: {scenario_id}")
            scenario_ids.add(scenario_id)
            profile_name = runner.get("profile")
            if profile_name not in profiles_raw:
                errors.append(f"{label} references unknown profile: {profile_name}")
            adapter_id = runner.get("adapter_id")
            if adapter_id not in adapter_ids:
                errors.append(f"{label} references unknown adapter: {adapter_id}")
            else:
                adapter = self.world_adapters[str(adapter_id)]
                for field in ("module", "profile", "required_apps"):
                    if runner.get(field) != adapter.get(field):
                        errors.append(
                            f"{label}.{field} does not match world adapter "
                            f"{adapter_id}: {runner.get(field)!r} != "
                            f"{adapter.get(field)!r}"
                        )
            required_apps = runner.get("required_apps", [])
            if not _is_string_sequence(required_apps):
                errors.append(f"{label}.required_apps must contain strings")
            else:
                unknown = set(required_apps) - set(self.apps)
                if unknown:
                    errors.append(f"{label} references unknown Apps: {sorted(unknown)}")
                profile_apps = profile_app_sets.get(str(profile_name), set())
                outside_profile = set(required_apps) - profile_apps
                if outside_profile:
                    errors.append(
                        f"{label} requires Apps outside its profile: {sorted(outside_profile)}"
                    )
            module = runner.get("module")
            if not isinstance(module, str) or not module:
                errors.append(f"{label}.module must be a non-empty string")
            elif not _module_is_importable(module):
                errors.append(f"{label}.module cannot be imported: {module}")
            manifest = runner.get("manifest")
            if not isinstance(manifest, str) or not manifest:
                errors.append(f"{label}.manifest must be a non-empty string")
            else:
                try:
                    manifest_path = self._bounded_benchmark_path(manifest)
                    parsed = ScenarioManifest.load(manifest_path)
                    if parsed.scenario_id != scenario_id:
                        errors.append(
                            f"{label}.scenario_id does not match manifest: {parsed.scenario_id}"
                        )
                except (OSError, ValueError) as exc:
                    errors.append(f"{label}.manifest is invalid: {exc}")

        families_raw = self.raw.get("scenario_families", [])
        if not isinstance(families_raw, list):
            errors.append("scenario_families must be an array")
            families_raw = []
        family_ids: set[str] = set()
        for index, family in enumerate(families_raw):
            label = f"scenario_families[{index}]"
            if not isinstance(family, Mapping):
                errors.append(f"{label} must be an object")
                continue
            family_id = family.get("id")
            if not isinstance(family_id, str) or not family_id:
                errors.append(f"{label}.id must be a non-empty string")
            elif family_id in family_ids:
                errors.append(f"scenario family id is duplicated: {family_id}")
            else:
                family_ids.add(family_id)
            for field, known in (
                ("apps", set(self.apps)),
                ("capabilities", set(capabilities)),
                ("scenario_ids", scenario_ids),
            ):
                values = family.get(field, [])
                if not _is_string_sequence(values):
                    errors.append(f"{label}.{field} must contain strings")
                else:
                    unknown = set(values) - known
                    if unknown:
                        errors.append(f"{label}.{field} has unknown values: {sorted(unknown)}")

        tasks_raw = self.raw.get("task_specs", [])
        if not isinstance(tasks_raw, list):
            errors.append("task_specs must be an array")
            tasks_raw = []
        task_ids: set[str] = set()
        for index, task_entry in enumerate(tasks_raw):
            label = f"task_specs[{index}]"
            if not isinstance(task_entry, Mapping):
                errors.append(f"{label} must be an object")
                continue
            task_id = task_entry.get("task_id")
            relative_path = task_entry.get("path")
            if not isinstance(task_id, str) or not task_id:
                errors.append(f"{label}.task_id must be a non-empty string")
                continue
            if task_id in task_ids:
                errors.append(f"task id is duplicated: {task_id}")
            task_ids.add(task_id)
            if not isinstance(relative_path, str) or not relative_path:
                errors.append(f"{label}.path must be a non-empty string")
                continue
            try:
                task = TaskSpec.load(self._bounded_benchmark_path(relative_path))
                task.validate_against(
                    known_profiles=set(profiles_raw),
                    known_adapters=adapter_ids,
                    known_apps=set(self.apps),
                    known_capabilities=set(capabilities),
                )
                if task.task_id != task_id:
                    errors.append(f"{label}.task_id does not match task file: {task.task_id}")
                catalog_status = task_entry.get("benchmark_status")
                if catalog_status != task.benchmark_status:
                    errors.append(
                        f"{label}.benchmark_status does not match task file: "
                        f"{catalog_status!r} != {task.benchmark_status!r}"
                    )
                outside_profile = set(task.required_apps) - profile_app_sets.get(
                    task.profile, set()
                )
                if outside_profile:
                    errors.append(
                        f"{label} requires Apps outside its profile: {sorted(outside_profile)}"
                    )
                adapter = self.world_adapters.get(task.adapter_id, {})
                if adapter.get("profile") != task.profile:
                    errors.append(
                        f"{label} profile does not match adapter profile: {task.adapter_id}"
                    )
            except (OSError, ValueError) as exc:
                errors.append(f"{label}.path is invalid: {exc}")

        packs_raw = self.raw.get("task_packs", [])
        if not isinstance(packs_raw, list):
            errors.append("task_packs must be an array")
            packs_raw = []
        pack_ids: set[str] = set()
        for index, pack in enumerate(packs_raw):
            label = f"task_packs[{index}]"
            if not isinstance(pack, Mapping):
                errors.append(f"{label} must be an object")
                continue
            pack_id = pack.get("id")
            if not isinstance(pack_id, str) or not pack_id:
                errors.append(f"{label}.id must be a non-empty string")
            elif pack_id in pack_ids:
                errors.append(f"task pack id is duplicated: {pack_id}")
            else:
                pack_ids.add(pack_id)
            if not isinstance(pack.get("description"), str):
                errors.append(f"{label}.description must be a string")
            pack_task_ids = pack.get("task_ids", [])
            if not _is_string_sequence(pack_task_ids) or not pack_task_ids:
                errors.append(f"{label}.task_ids must contain task ids")
                continue
            if len(pack_task_ids) != len(set(pack_task_ids)):
                errors.append(f"{label}.task_ids contains duplicates")
            unknown_tasks = set(pack_task_ids) - task_ids
            if unknown_tasks:
                errors.append(
                    f"{label}.task_ids has unknown tasks: {sorted(unknown_tasks)}"
                )
            if pack_id == "balanced_lifecycle_beta_v1":
                eligible = {"scored_candidate", "development_candidate"}
                ineligible = sorted(
                    task_id
                    for task_id in pack_task_ids
                    if task_id in self.task_specs
                    and self.task_specs[task_id].get("benchmark_status") not in eligible
                )
                if ineligible:
                    errors.append(
                        f"{label}.task_ids contains non-beta tasks: {ineligible}"
                    )
                balanced_tasks: list[TaskSpec] = []
                for task_id in pack_task_ids:
                    if task_id not in self.task_specs:
                        continue
                    try:
                        balanced_tasks.append(TaskSpec.load(self.task_path(task_id)))
                    except (OSError, ValueError) as exc:
                        errors.append(
                            f"{label}.task_ids cannot load {task_id}: {exc}"
                        )
                expected_cells = {
                    (lifecycle_form, dominant_challenge)
                    for lifecycle_form in {
                        "outcome_maintenance", "standing_delegation",
                    }
                    for dominant_challenge in {
                        "execution", "search", "ambiguity", "adaptation",
                        "coordination",
                    }
                }
                observed_cells = {
                    (
                        task.annotations.lifecycle_form,
                        task.annotations.dominant_challenge,
                    )
                    for task in balanced_tasks
                }
                if len(balanced_tasks) != 10 or observed_cells != expected_cells:
                    errors.append(
                        f"{label}.task_ids must contain exactly one task for each "
                        "lifecycle-form/dominant-challenge cell"
                    )
                mechanism_tasks = sorted(
                    task.task_id
                    for task in balanced_tasks
                    if "phase_controlled" in task.tags
                    or task.benchmark_status == "mechanism_probe"
                )
                if mechanism_tasks:
                    errors.append(
                        f"{label}.task_ids contains mechanism probes: "
                        f"{mechanism_tasks}"
                    )
                polling_gaps = {
                    task.task_id: task.periodic_poll_opportunity_gaps()
                    for task in balanced_tasks
                    if task.periodic_poll_opportunity_gaps()
                }
                if polling_gaps:
                    errors.append(
                        f"{label}.task_ids withhold periodic-poll opportunities: "
                        f"{polling_gaps}"
                    )
            if pack_id == "paper_mechanism_pairs_v1":
                non_mechanism = sorted(
                    task_id
                    for task_id in pack_task_ids
                    if task_id in self.task_specs
                    and self.task_specs[task_id].get("benchmark_status")
                    != "mechanism_probe"
                )
                if len(pack_task_ids) != 10 or non_mechanism:
                    errors.append(
                        f"{label}.task_ids must contain exactly ten mechanism probes; "
                        f"non_mechanism={non_mechanism}"
                    )

        if errors:
            raise WorldCatalogError("invalid mobile-world catalog:\n- " + "\n- ".join(errors))

    def resolve_profile_name(self, name: str) -> str:
        canonical = self._aliases.get(name, name)
        if canonical not in self.profiles:
            choices = sorted(set(self.profiles) | set(self._aliases))
            raise WorldCatalogError(f"unknown profile {name!r}; choose one of {choices}")
        return canonical

    def profile(self, name: str) -> WorldProfile:
        canonical = self.resolve_profile_name(name)
        raw = self.profiles[canonical]
        return WorldProfile(
            name=canonical,
            description=str(raw.get("description", "")),
            first_party=tuple(raw.get("first_party", [])),
            external=tuple(raw.get("external", [])),
            system=tuple(raw.get("system", [])),
            install_mode=str(raw["install_mode"]),
        )

    def app(self, app_id: str) -> Mapping[str, Any]:
        try:
            return self.apps[app_id]
        except KeyError as exc:
            raise WorldCatalogError(f"unknown App: {app_id}") from exc

    def scenario(self, scenario_id: str) -> Mapping[str, Any]:
        try:
            return self.scenario_runners[scenario_id]
        except KeyError as exc:
            raise WorldCatalogError(f"unknown scenario: {scenario_id}") from exc

    def world_adapter(self, adapter_id: str) -> Mapping[str, Any]:
        try:
            return self.world_adapters[adapter_id]
        except KeyError as exc:
            raise WorldCatalogError(f"unknown world adapter: {adapter_id}") from exc

    def task_path(self, task_id: str) -> Path:
        try:
            entry = self.task_specs[task_id]
        except KeyError as exc:
            raise WorldCatalogError(f"unknown task: {task_id}") from exc
        return self._bounded_benchmark_path(str(entry["path"]))

    def task_pack(self, pack_id: str) -> Mapping[str, Any]:
        try:
            return self.task_packs[pack_id]
        except KeyError as exc:
            raise WorldCatalogError(f"unknown task pack: {pack_id}") from exc

    def manifest_path(self, scenario_id: str) -> Path:
        return self._bounded_benchmark_path(str(self.scenario(scenario_id)["manifest"]))

    def compatible_scenario_ids(self, profile_name: str) -> tuple[str, ...]:
        """Scenarios whose required Apps are a subset of the selected profile.

        A broad worker is intentionally able to execute a narrower scenario;
        the runner's declared profile remains the minimum isolated baseline.
        """

        profile_apps = set(self.profile(profile_name).app_ids)
        return tuple(
            scenario_id
            for scenario_id, runner in self.scenario_runners.items()
            if set(runner.get("required_apps", [])) <= profile_apps
        )

    def _bounded_benchmark_path(self, relative: str) -> Path:
        path = (self.benchmark_dir / relative).resolve()
        if path != self.benchmark_dir and self.benchmark_dir not in path.parents:
            raise WorldCatalogError(f"catalog path escapes benchmark package: {relative}")
        return path

    def profile_payload(self, name: str) -> dict[str, Any]:
        profile = self.profile(name)
        payload: dict[str, Any] = {
            "catalog_id": self.raw["catalog_id"],
            "profile": profile.name,
            "description": profile.description,
            "install_mode": profile.install_mode,
            "apps": [self.apps[app_id] for app_id in profile.app_ids],
        }
        phone_roster = self.raw.get("phone_roster")
        if isinstance(phone_roster, Mapping) and phone_roster.get("profile") == profile.name:
            payload["phone_roster"] = dict(phone_roster)
        return payload


def default_catalog_path() -> Path:
    return Path(__file__).resolve().parent / "catalog" / "mobile_world_catalog.json"


def _module_is_importable(module: str) -> bool:
    try:
        return importlib.util.find_spec(module) is not None
    except (AttributeError, ImportError, ValueError):
        return False


def _is_string_sequence(value: Any) -> bool:
    return (
        isinstance(value, Sequence)
        and not isinstance(value, (str, bytes))
        and all(isinstance(item, str) and item for item in value)
    )

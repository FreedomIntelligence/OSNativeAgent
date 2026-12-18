from __future__ import annotations

"""Attributable product-workflow references for DynamicWorld.

PhoneWorld-style ordinary-use traces remain the only evidence that may ground
page/transition frequency.  This module covers a deliberately weaker evidence
class: official product documentation and official storefront screenshots.
Those sources can ground an interaction sequence or visual grammar, but may
never be promoted to an observed trajectory or a frequency claim.
"""

import hashlib
import json
from pathlib import Path
from typing import Any, Mapping, Sequence
from urllib.parse import urlparse


PROTOCOL = "osdynamicworld.workflow_reference.v1"
STATUS = "official_documentation_grounded_not_frequency_grounded"
ALLOWED_SOURCE_TYPES = {
    "official_storefront",
    "official_help",
    "official_developer_documentation",
    "official_product_guide",
    "research_method",
}
ALLOWED_RELATIONS = {"direct", "adjacent", "dynamicworld_extension"}
ALLOWED_MAPPING = {"exact", "combined", "intentional_extension", "partial"}
ALLOWED_GAP_STATUS = {"released", "partial", "external_boundary"}
REQUIRED_DIMENSIONS = {"business", "interaction", "data", "interface", "dynamic"}
OFFICIAL_HOST_SUFFIXES = (
    "trip.com",
    "google.com",
    "android.com",
    "antom.com",
    "arxiv.org",
)


def _is_sequence(value: Any) -> bool:
    return isinstance(value, Sequence) and not isinstance(value, (str, bytes))


def _is_sha256(value: Any) -> bool:
    return (
        isinstance(value, str)
        and len(value) == 64
        and all(character in "0123456789abcdef" for character in value)
    )


def _string(value: Any) -> bool:
    return isinstance(value, str) and bool(value.strip())


def _strings(value: Any, *, allow_empty: bool = False) -> bool:
    return (
        _is_sequence(value)
        and (allow_empty or bool(value))
        and all(_string(item) for item in value)
    )


def _safe_relative(value: Any) -> bool:
    if not _string(value):
        return False
    path = Path(value)
    return not path.is_absolute() and ".." not in path.parts


def _official_https_url(value: Any) -> bool:
    if not _string(value):
        return False
    parsed = urlparse(value)
    host = (parsed.hostname or "").lower()
    return parsed.scheme == "https" and any(
        host == suffix or host.endswith(f".{suffix}")
        for suffix in OFFICIAL_HOST_SUFFIXES
    )


def _hash_file(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def validate_workflow_reference(
    reference: Mapping[str, Any], *, project_root: str | Path | None = None
) -> tuple[str, ...]:
    """Validate evidence semantics and, when possible, bind local artifacts."""

    errors: list[str] = []
    if reference.get("protocol") != PROTOCOL:
        errors.append(f"protocol must be {PROTOCOL!r}")
    for key in ("reference_id", "workflow_id", "title"):
        if not _string(reference.get(key)):
            errors.append(f"{key} must be a non-empty string")
    if reference.get("status") != STATUS:
        errors.append(f"status must be {STATUS!r}")

    scope = reference.get("scope")
    if not isinstance(scope, Mapping):
        errors.append("scope must be an object")
        scope = {}
    app_ids = scope.get("app_ids")
    if not _strings(app_ids):
        errors.append("scope.app_ids must be a non-empty string array")
        app_ids = []
    elif len(set(app_ids)) != len(app_ids):
        errors.append("scope.app_ids must be unique")
    if len(app_ids) > 1 and scope.get("composed_cross_product") is not True:
        errors.append("multi-App references must declare scope.composed_cross_product=true")
    if scope.get("single_product_observed_trajectory") is not False:
        errors.append("scope.single_product_observed_trajectory must be false")

    claims = reference.get("claims")
    if not isinstance(claims, Mapping):
        errors.append("claims must be an object")
        claims = {}
    if claims.get("ordinary_use_trace_count") != 0:
        errors.append("claims.ordinary_use_trace_count must remain 0")
    if claims.get("frequency_grounded") is not False:
        errors.append("claims.frequency_grounded must be false")
    if claims.get("raw_reference_assets_committed") is not False:
        errors.append("claims.raw_reference_assets_committed must be false")
    for key in (
        "supports_visual_grammar",
        "supports_documented_interaction_order",
        "supports_state_semantics",
    ):
        if not isinstance(claims.get(key), bool):
            errors.append(f"claims.{key} must be boolean")

    sources = reference.get("sources")
    if not _is_sequence(sources) or not sources:
        errors.append("sources must be a non-empty array")
        sources = []
    source_ids: set[str] = set()
    for index, raw in enumerate(sources):
        where = f"sources[{index}]"
        if not isinstance(raw, Mapping):
            errors.append(f"{where} must be an object")
            continue
        source_id = raw.get("source_id")
        if not _string(source_id):
            errors.append(f"{where}.source_id must be a non-empty string")
        elif source_id in source_ids:
            errors.append(f"{where}.source_id is duplicated")
        else:
            source_ids.add(str(source_id))
        for key in ("publisher", "product", "accessed_at", "evidence_limit"):
            if not _string(raw.get(key)):
                errors.append(f"{where}.{key} must be a non-empty string")
        if raw.get("source_type") not in ALLOWED_SOURCE_TYPES:
            errors.append(f"{where}.source_type is unsupported")
        if not _official_https_url(raw.get("url")):
            errors.append(f"{where}.url must be an approved official HTTPS URL")
        if not _strings(raw.get("supports")):
            errors.append(f"{where}.supports must be a non-empty string array")

    visual = reference.get("visual_evidence")
    if not _is_sequence(visual) or not visual:
        errors.append("visual_evidence must be a non-empty array")
        visual = []
    for index, raw in enumerate(visual):
        where = f"visual_evidence[{index}]"
        if not isinstance(raw, Mapping):
            errors.append(f"{where} must be an object")
            continue
        if raw.get("source_id") not in source_ids:
            errors.append(f"{where}.source_id must reference sources")
        path = raw.get("contact_sheet")
        if not _safe_relative(path) or not str(path).startswith(
            ".agent/reference-corpus/official-play/"
        ):
            errors.append(f"{where}.contact_sheet must stay in the local reference corpus")
        if not _is_sha256(raw.get("sha256")):
            errors.append(f"{where}.sha256 must be lowercase SHA-256")
        indices = raw.get("screenshot_indices")
        if (
            not _is_sequence(indices)
            or not indices
            or any(isinstance(item, bool) or not isinstance(item, int) or item < 0 for item in indices)
        ):
            errors.append(f"{where}.screenshot_indices must be non-negative integers")
        if not _strings(raw.get("page_types")):
            errors.append(f"{where}.page_types must be a non-empty string array")
        if raw.get("distribution") != "local_research_only_not_an_apk_asset":
            errors.append(f"{where}.distribution must forbid APK reuse")

    release = reference.get("dynamicworld_release")
    if not isinstance(release, Mapping):
        errors.append("dynamicworld_release must be an object")
        release = {}
    if not _safe_relative(release.get("manifest")):
        errors.append("dynamicworld_release.manifest must be a safe relative path")
    if not _is_sha256(release.get("manifest_sha256")):
        errors.append("dynamicworld_release.manifest_sha256 must be lowercase SHA-256")
    if release.get("android_release") != "17" or release.get("api_level") != 37:
        errors.append("dynamicworld_release must bind Android 17/API37")

    steps = reference.get("steps")
    if not _is_sequence(steps) or not steps:
        errors.append("steps must be a non-empty array")
        steps = []
    seen_step_ids: set[str] = set()
    prd_bindings: list[tuple[str, str, str]] = []
    capture_names: set[str] = set()
    for index, raw in enumerate(steps):
        where = f"steps[{index}]"
        if not isinstance(raw, Mapping):
            errors.append(f"{where} must be an object")
            continue
        if raw.get("index") != index + 1:
            errors.append(f"{where}.index must be contiguous from 1")
        step_id = raw.get("step_id")
        if not _string(step_id):
            errors.append(f"{where}.step_id must be a non-empty string")
        elif step_id in seen_step_ids:
            errors.append(f"{where}.step_id is duplicated")
        else:
            seen_step_ids.add(str(step_id))
        app_id = raw.get("app_id")
        if app_id not in app_ids:
            errors.append(f"{where}.app_id must be in scope.app_ids")
        for key in ("page_type", "action", "precondition"):
            if not _string(raw.get(key)):
                errors.append(f"{where}.{key} must be a non-empty string")
        if not _strings(raw.get("visible_truth")):
            errors.append(f"{where}.visible_truth must be a non-empty string array")
        if not _string(raw.get("canonical_effect")):
            errors.append(f"{where}.canonical_effect must be a non-empty string")
        if not isinstance(raw.get("commit_boundary"), bool):
            errors.append(f"{where}.commit_boundary must be boolean")
        relation = raw.get("evidence_relation")
        if relation not in ALLOWED_RELATIONS:
            errors.append(f"{where}.evidence_relation is unsupported")
        refs = raw.get("source_refs")
        if not _strings(refs, allow_empty=relation == "dynamicworld_extension"):
            errors.append(f"{where}.source_refs are required for direct/adjacent evidence")
            refs = []
        for source_ref in refs:
            if source_ref not in source_ids:
                errors.append(f"{where}.source_refs contains unknown source {source_ref!r}")
        if relation == "dynamicworld_extension" and not _string(
            raw.get("extension_rationale")
        ):
            errors.append(f"{where}.extension_rationale is required for extensions")

        mapping = raw.get("dynamicworld_mapping")
        if not isinstance(mapping, Mapping):
            errors.append(f"{where}.dynamicworld_mapping must be an object")
            continue
        if mapping.get("mapping_status") not in ALLOWED_MAPPING:
            errors.append(f"{where}.dynamicworld_mapping.mapping_status is unsupported")
        prd = mapping.get("page_prd")
        mapped_page = mapping.get("page_type")
        if not _safe_relative(prd):
            errors.append(f"{where}.dynamicworld_mapping.page_prd must be a safe path")
        elif _string(mapped_page):
            prd_bindings.append((str(prd), str(mapped_page), where))
        else:
            errors.append(f"{where}.dynamicworld_mapping.page_type must be non-empty")
        captures = mapping.get("capture_names")
        if not _strings(captures):
            errors.append(f"{where}.dynamicworld_mapping.capture_names must not be empty")
        else:
            capture_names.update(str(name) for name in captures)
        if not _string(mapping.get("implementation_note")):
            errors.append(f"{where}.dynamicworld_mapping.implementation_note must be non-empty")

    invariants = reference.get("cross_app_invariants")
    if not _is_sequence(invariants) or not invariants:
        errors.append("cross_app_invariants must be a non-empty array")
        invariants = []
    invariant_ids: set[str] = set()
    for index, raw in enumerate(invariants):
        where = f"cross_app_invariants[{index}]"
        if not isinstance(raw, Mapping):
            errors.append(f"{where} must be an object")
            continue
        invariant_id = raw.get("invariant_id")
        if not _string(invariant_id) or invariant_id in invariant_ids:
            errors.append(f"{where}.invariant_id must be non-empty and unique")
        else:
            invariant_ids.add(str(invariant_id))
        if not _strings(raw.get("fields")):
            errors.append(f"{where}.fields must be a non-empty string array")
        if not _string(raw.get("assertion")) or not _string(raw.get("evidence")):
            errors.append(f"{where} must include assertion and evidence")

    gaps = reference.get("gap_assessment")
    if not _is_sequence(gaps):
        errors.append("gap_assessment must be an array")
        gaps = []
    dimensions: set[str] = set()
    for index, raw in enumerate(gaps):
        where = f"gap_assessment[{index}]"
        if not isinstance(raw, Mapping):
            errors.append(f"{where} must be an object")
            continue
        dimension = raw.get("dimension")
        if dimension not in REQUIRED_DIMENSIONS or dimension in dimensions:
            errors.append(f"{where}.dimension must be unique and cover the five required axes")
        else:
            dimensions.add(str(dimension))
        if raw.get("status") not in ALLOWED_GAP_STATUS:
            errors.append(f"{where}.status is unsupported")
        if not _strings(raw.get("grounded_by")):
            errors.append(f"{where}.grounded_by must be a non-empty string array")
        if not _string(raw.get("current_judgement")):
            errors.append(f"{where}.current_judgement must be non-empty")
        if raw.get("status") != "released" and not _string(raw.get("remaining_gap")):
            errors.append(f"{where}.remaining_gap is required unless released")
    if dimensions != REQUIRED_DIMENSIONS:
        errors.append(f"gap_assessment must cover exactly {sorted(REQUIRED_DIMENSIONS)}")

    if not _string(reference.get("claim_boundary")):
        errors.append("claim_boundary must be a non-empty string")

    if project_root is not None:
        root = Path(project_root).resolve()
        for index, raw in enumerate(visual):
            if not isinstance(raw, Mapping) or not _safe_relative(raw.get("contact_sheet")):
                continue
            path = root / str(raw["contact_sheet"])
            if not path.is_file():
                errors.append(f"visual_evidence[{index}].contact_sheet does not exist")
            elif _hash_file(path) != raw.get("sha256"):
                errors.append(f"visual_evidence[{index}].contact_sheet hash mismatch")

        manifest: Mapping[str, Any] = {}
        if _safe_relative(release.get("manifest")):
            path = root / str(release["manifest"])
            if not path.is_file():
                errors.append("dynamicworld_release.manifest does not exist")
            else:
                if _hash_file(path) != release.get("manifest_sha256"):
                    errors.append("dynamicworld_release.manifest hash mismatch")
                try:
                    loaded = json.loads(path.read_text(encoding="utf-8"))
                    if isinstance(loaded, Mapping):
                        manifest = loaded
                except json.JSONDecodeError:
                    errors.append("dynamicworld_release.manifest is invalid JSON")
        manifest_capture_names = {
            str(item.get("name"))
            for item in manifest.get("captures", [])
            if isinstance(item, Mapping) and _string(item.get("name"))
        }
        missing_captures = sorted(capture_names - manifest_capture_names)
        if missing_captures:
            errors.append(
                f"dynamicworld mappings reference captures absent from release: {missing_captures}"
            )
        for prd_path, page_type, where in prd_bindings:
            path = root / prd_path
            if not path.is_file():
                errors.append(f"{where}.dynamicworld_mapping.page_prd does not exist")
                continue
            try:
                prd = json.loads(path.read_text(encoding="utf-8"))
            except json.JSONDecodeError:
                errors.append(f"{where}.dynamicworld_mapping.page_prd is invalid JSON")
                continue
            page_types = {
                str(page.get("page_type"))
                for page in prd.get("pages", [])
                if isinstance(page, Mapping)
            }
            if page_type not in page_types:
                errors.append(
                    f"{where}.dynamicworld_mapping.page_type {page_type!r} is absent from PRD"
                )

    return tuple(errors)


def validate_workflow_reference_file(
    path: str | Path, *, project_root: str | Path | None = None
) -> tuple[str, ...]:
    source = Path(path)
    try:
        value = json.loads(source.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        return (f"{source}: {exc}",)
    if not isinstance(value, Mapping):
        return (f"{source}: root must be an object",)
    return validate_workflow_reference(value, project_root=project_root)

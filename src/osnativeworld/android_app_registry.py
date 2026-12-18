"""Semantic Android App identities for model-facing phone tools.

Package names and launcher components are controller implementation details.
The model addresses Apps by a stable catalog id or user-visible display name;
this registry resolves those names below the tool boundary and projects raw
foreground/package observations back to semantic identities.
"""

from __future__ import annotations

import difflib
import hashlib
import json
import unicodedata
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Iterable, Mapping


# ``benchmark_role`` is catalog metadata, not a per-task permission.  The
# roles below describe user-facing Android Apps that may be reached through
# the fixed public phone surface of a declared device profile.  Infrastructure
# and any future unrecognised/private roles stay controller-only by default.
PUBLIC_EXECUTION_BENCHMARK_ROLES = frozenset({
    "scored_world_app",
    "scored_support_app",
    # Launcher-visible OS-owned/frozen Apps are part of the same public phone
    # surface as product Apps.  Keeping them controller-only made a GUI subject
    # unable to open Notes, Alarm, Files, Collections, or Photos even though a
    # human can launch all five from the frozen osnative-18 image.
    "system_support_app",
    "upstream_world_candidate",
    "optional_reference",
    "backend_candidate",
    "archive_candidate",
})


def is_public_catalog_app(descriptor: Mapping[str, Any]) -> bool:
    """Return whether one catalog App belongs to the public phone surface."""

    return (
        str(descriptor.get("benchmark_role", "")).strip()
        in PUBLIC_EXECUTION_BENCHMARK_ROLES
    )


def _normalized(value: str) -> str:
    rendered = unicodedata.normalize("NFKC", str(value)).casefold()
    return "".join(character for character in rendered if character.isalnum())


@dataclass(frozen=True)
class AndroidAppIdentity:
    app_id: str
    display_name: str
    package_names: tuple[str, ...]
    aliases: tuple[str, ...] = ()
    kind: str = "catalog_app"
    public_execution: bool = True

    def model_dict(self) -> dict[str, Any]:
        return {
            "app_id": self.app_id,
            "display_name": self.display_name,
            "kind": self.kind,
        }

    def semantic_names(self) -> tuple[str, ...]:
        return tuple(dict.fromkeys((self.app_id, self.display_name, *self.aliases)))


@dataclass(frozen=True)
class AndroidAppResolution:
    identity: AndroidAppIdentity | None
    error: str = ""
    candidates: tuple[AndroidAppIdentity, ...] = ()

    @property
    def ok(self) -> bool:
        return self.identity is not None and not self.error

    def candidate_dicts(self) -> list[dict[str, Any]]:
        return [item.model_dict() for item in self.candidates]


_SYSTEM_IDENTITIES = (
    AndroidAppIdentity(
        "android_browser",
        "Browser",
        ("com.android.chrome", "org.chromium.chrome"),
        aliases=("Chrome", "Web browser"),
        kind="android_system_app",
    ),
    AndroidAppIdentity(
        "android_contacts",
        "Contacts",
        ("com.google.android.contacts", "com.android.contacts"),
        aliases=("People", "Address book"),
        kind="android_system_app",
    ),
    AndroidAppIdentity(
        "android_dialer",
        "Phone",
        ("com.google.android.dialer", "com.android.dialer"),
        aliases=("Dialer",),
        kind="android_system_app",
    ),
    AndroidAppIdentity(
        "android_email",
        "Email",
        ("com.google.android.gm", "com.android.email"),
        aliases=("Gmail", "Mail"),
        kind="android_system_app",
    ),
    AndroidAppIdentity(
        "android_clock",
        "Clock",
        ("com.google.android.deskclock", "com.android.deskclock"),
        aliases=("Alarms", "Timer"),
        kind="android_system_app",
    ),
    AndroidAppIdentity(
        "android_files",
        "Files",
        ("com.google.android.documentsui", "com.android.documentsui"),
        aliases=("Documents", "Document picker"),
        kind="android_system_app",
    ),
    AndroidAppIdentity(
        "android_launcher",
        "Android Launcher",
        (
            "com.google.android.apps.nexuslauncher",
            "com.android.launcher3",
            "com.android.launcher",
        ),
        aliases=("Home",),
        kind="android_system_surface",
    ),
    AndroidAppIdentity(
        "android_maps",
        "Maps",
        ("com.google.android.apps.maps", "com.android.maps"),
        aliases=("Google Maps",),
        kind="android_system_app",
    ),
    AndroidAppIdentity(
        "android_messages",
        "System Messages",
        ("com.google.android.apps.messaging", "com.android.messaging"),
        aliases=("Google Messages",),
        kind="android_system_app",
    ),
    AndroidAppIdentity(
        "android_system_ui",
        "Android System UI",
        ("com.android.systemui",),
        aliases=("System UI", "Notification shade"),
        kind="android_system_surface",
    ),
    AndroidAppIdentity(
        "android_settings",
        "Settings",
        (
            "com.android.settings",
            "com.google.android.settings",
            "com.google.android.settings.intelligence",
        ),
        aliases=("Android Settings",),
        kind="android_system_app",
    ),
)


def default_catalog_path() -> Path:
    return (
        Path(__file__).resolve().parent
        / "benchmark"
        / "catalog"
        / "mobile_world_catalog.json"
    )


class AndroidAppRegistry:
    """Resolve semantic App names without exposing package names to models."""

    def __init__(self, identities: Iterable[AndroidAppIdentity]) -> None:
        stable: list[AndroidAppIdentity] = []
        seen_ids: set[str] = set()
        for identity in identities:
            if identity.app_id in seen_ids:
                continue
            seen_ids.add(identity.app_id)
            stable.append(identity)
        self.identities = tuple(stable)
        self._by_package = {
            package: identity
            for identity in self.identities
            for package in identity.package_names
        }

    @classmethod
    def from_catalog(
        cls,
        path: Path | None = None,
        *,
        include_system: bool = True,
        allowed_catalog_packages: Iterable[str] | None = None,
    ) -> "AndroidAppRegistry":
        """Build the semantic namespace for one frozen phone profile.

        ``allowed_catalog_packages`` is profile-level, never task-level.  It
        prevents optional reference Apps that are absent from the declared
        phone image from appearing in the model tool schema, while every task
        and treatment on the same profile still receives the same namespace.
        Fixed Android system identities remain available independently.
        """

        source = Path(path or default_catalog_path())
        allowed = (
            frozenset(str(item).strip() for item in allowed_catalog_packages)
            if allowed_catalog_packages is not None
            else None
        )
        identities: list[AndroidAppIdentity] = []
        if source.exists():
            raw = json.loads(source.read_text(encoding="utf-8"))
            apps = raw.get("apps", []) if isinstance(raw, Mapping) else []
            for item in apps:
                if not isinstance(item, Mapping):
                    continue
                app_id = str(item.get("id", "")).strip()
                display_name = str(item.get("display_name", "")).strip()
                package = str(item.get("package", "")).strip()
                aliases_raw = item.get("aliases", [])
                aliases = tuple(
                    str(alias).strip()
                    for alias in aliases_raw
                    if isinstance(alias, str) and alias.strip()
                ) if isinstance(aliases_raw, list) else ()
                if not app_id or not display_name or not package:
                    continue
                if allowed is not None and package not in allowed:
                    continue
                identities.append(AndroidAppIdentity(
                    app_id=app_id,
                    display_name=display_name,
                    package_names=(package,),
                    aliases=aliases,
                    public_execution=is_public_catalog_app(item),
                ))
        if include_system:
            identities.extend(_SYSTEM_IDENTITIES)
        return cls(identities)

    def resolve(self, *, app_name: str = "", app_id: str = "") -> AndroidAppResolution:
        raw_name = str(app_name).strip()
        raw_id = str(app_id).strip()
        if bool(raw_name) == bool(raw_id):
            return AndroidAppResolution(None, "provide_exactly_one_of_app_name_or_app_id")
        query = raw_id if raw_id else raw_name
        normalized = _normalized(query)
        if not normalized:
            return AndroidAppResolution(None, "invalid_semantic_app_identity")

        exact: list[AndroidAppIdentity] = []
        for identity in self.identities:
            names = (identity.app_id,) if raw_id else identity.semantic_names()
            if normalized in {_normalized(name) for name in names}:
                exact.append(identity)
        if len(exact) == 1:
            return AndroidAppResolution(exact[0])
        if len(exact) > 1:
            return AndroidAppResolution(None, "semantic_app_identity_ambiguous", tuple(exact[:5]))

        scored: list[tuple[float, AndroidAppIdentity]] = []
        for identity in self.identities:
            scores = [
                difflib.SequenceMatcher(None, normalized, _normalized(name)).ratio()
                for name in identity.semantic_names()
                if _normalized(name)
            ]
            score = max(scores, default=0.0)
            if score >= 0.45 or any(
                normalized in _normalized(name) or _normalized(name) in normalized
                for name in identity.semantic_names()
                if _normalized(name)
            ):
                scored.append((score, identity))
        scored.sort(key=lambda item: (-item[0], item[1].display_name.casefold()))
        return AndroidAppResolution(
            None,
            "semantic_app_not_found",
            tuple(identity for _, identity in scored[:5]),
        )

    def for_profile_packages(
        self,
        allowed_packages: Iterable[str],
    ) -> "AndroidAppRegistry":
        """Return the fixed semantic namespace for one phone profile."""

        allowed = frozenset(
            str(item).strip()
            for item in allowed_packages
            if str(item).strip()
        )
        if not allowed:
            return self
        return AndroidAppRegistry(
            identity
            for identity in self.identities
            if identity.kind.startswith("android_system_")
            or any(package in allowed for package in identity.package_names)
        )

    def public_directory(self) -> tuple[dict[str, str], ...]:
        """Project the model-selectable App namespace without Android ids."""

        return tuple(
            {
                "app_id": identity.app_id,
                "display_name": identity.display_name,
            }
            for identity in sorted(self.identities, key=lambda item: item.app_id)
            if identity.kind != "android_system_surface"
            and identity.public_execution
        )

    def identity_for_package(self, package_name: str) -> AndroidAppIdentity:
        package = str(package_name).strip()
        known = self._by_package.get(package)
        if known is not None:
            return known
        suffix = hashlib.sha256(package.encode("utf-8")).hexdigest()[:12]
        return AndroidAppIdentity(
            app_id=f"external_app_{suffix}",
            display_name="External App",
            package_names=(package,),
            kind="unregistered_android_app",
        )

    def known_identity_for_package(
        self,
        package_name: str,
    ) -> AndroidAppIdentity | None:
        """Return a known identity without inventing an anonymous external App."""

        return self._by_package.get(str(package_name).strip())

    def model_identity_for_package(self, package_name: str) -> dict[str, Any]:
        return self.identity_for_package(package_name).model_dict()

    def packages_for(self, identity: AndroidAppIdentity) -> tuple[str, ...]:
        return identity.package_names

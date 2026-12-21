"""Versioned place and route catalogs owned by the World control layer."""

from __future__ import annotations

import json
import math
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Mapping


EARTH_RADIUS_M = 6_371_008.8


class CatalogError(ValueError):
    """A catalog is malformed or a stable reference cannot be resolved."""


def _number(value: Any, label: str) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise CatalogError(f"{label} must be a number")
    parsed = float(value)
    if not math.isfinite(parsed):
        raise CatalogError(f"{label} must be finite")
    return parsed


def _text(value: Any, label: str) -> str:
    if not isinstance(value, str) or not value.strip():
        raise CatalogError(f"{label} must be a non-empty string")
    return value.strip()


@dataclass(frozen=True)
class Place:
    place_id: str
    name: str
    aliases: tuple[str, ...]
    address: str
    city: str
    district: str
    latitude: float
    longitude: float
    arrival_radius_m: float
    app_refs: Mapping[str, str | int]

    def public_dict(self) -> dict[str, Any]:
        return {
            "place_id": self.place_id,
            "name": self.name,
            "aliases": list(self.aliases),
            "address": self.address,
            "city": self.city,
            "district": self.district,
            "latitude": self.latitude,
            "longitude": self.longitude,
            "arrival_radius_m": self.arrival_radius_m,
            "app_refs": dict(self.app_refs),
        }


@dataclass(frozen=True)
class Route:
    route_id: str
    origin_place_ref: str
    destination_place_ref: str
    distance_m: int
    duration_s_by_mode: Mapping[str, int]
    app_refs: Mapping[str, str | int]

    def public_dict(self) -> dict[str, Any]:
        return {
            "route_id": self.route_id,
            "origin_place_ref": self.origin_place_ref,
            "destination_place_ref": self.destination_place_ref,
            "distance_m": self.distance_m,
            "duration_s_by_mode": dict(self.duration_s_by_mode),
            "app_refs": dict(self.app_refs),
        }


class WorldCatalog:
    """Validated immutable view over the two small JSON catalogs."""

    def __init__(
        self,
        *,
        places: Mapping[str, Place],
        routes: Mapping[str, Route],
        places_catalog_id: str,
        routes_catalog_id: str,
    ) -> None:
        self.places = dict(places)
        self.routes = dict(routes)
        self.places_catalog_id = places_catalog_id
        self.routes_catalog_id = routes_catalog_id

    @classmethod
    def load(
        cls,
        *,
        places_path: Path | None = None,
        routes_path: Path | None = None,
    ) -> "WorldCatalog":
        root = Path(__file__).resolve().parent
        return cls.from_documents(
            json.loads((places_path or root / "places_v1.json").read_text(encoding="utf-8")),
            json.loads((routes_path or root / "routes_v1.json").read_text(encoding="utf-8")),
        )

    @classmethod
    def from_documents(
        cls,
        places_document: Mapping[str, Any],
        routes_document: Mapping[str, Any],
    ) -> "WorldCatalog":
        if places_document.get("schema_version") != 1:
            raise CatalogError("places catalog must use schema_version 1")
        if routes_document.get("schema_version") != 1:
            raise CatalogError("routes catalog must use schema_version 1")
        raw_places = places_document.get("places")
        raw_routes = routes_document.get("routes")
        if not isinstance(raw_places, Mapping) or not raw_places:
            raise CatalogError("places catalog must contain a non-empty places object")
        if not isinstance(raw_routes, Mapping):
            raise CatalogError("routes catalog must contain a routes object")

        places: dict[str, Place] = {}
        aliases_seen: dict[str, str] = {}
        for place_id, raw in raw_places.items():
            place_ref = _text(place_id, "place id")
            if not place_ref.startswith("place_"):
                raise CatalogError(f"place id must start with place_: {place_ref}")
            if not isinstance(raw, Mapping):
                raise CatalogError(f"place must be an object: {place_ref}")
            aliases_raw = raw.get("aliases", [])
            if not isinstance(aliases_raw, list) or not all(
                isinstance(item, str) and item.strip() for item in aliases_raw
            ):
                raise CatalogError(f"aliases must be non-empty strings: {place_ref}")
            aliases = tuple(str(item).strip() for item in aliases_raw)
            latitude = _number(raw.get("latitude"), f"{place_ref}.latitude")
            longitude = _number(raw.get("longitude"), f"{place_ref}.longitude")
            radius = _number(raw.get("arrival_radius_m"), f"{place_ref}.arrival_radius_m")
            if latitude < -90 or latitude > 90:
                raise CatalogError(f"latitude out of range: {place_ref}")
            if longitude < -180 or longitude > 180:
                raise CatalogError(f"longitude out of range: {place_ref}")
            if radius <= 0:
                raise CatalogError(f"arrival radius must be positive: {place_ref}")
            app_refs = raw.get("app_refs", {})
            if not isinstance(app_refs, Mapping) or not all(
                isinstance(key, str)
                and key.strip()
                and isinstance(value, (str, int))
                and not isinstance(value, bool)
                for key, value in app_refs.items()
            ):
                raise CatalogError(f"app_refs must contain scalar references: {place_ref}")
            place = Place(
                place_id=place_ref,
                name=_text(raw.get("name"), f"{place_ref}.name"),
                aliases=aliases,
                address=_text(raw.get("address"), f"{place_ref}.address"),
                city=_text(raw.get("city"), f"{place_ref}.city"),
                district=_text(raw.get("district"), f"{place_ref}.district"),
                latitude=latitude,
                longitude=longitude,
                arrival_radius_m=radius,
                app_refs=dict(app_refs),
            )
            places[place_ref] = place
            for alias in (place.name, *place.aliases):
                normalized = alias.casefold()
                other = aliases_seen.get(normalized)
                if other is not None and other != place_ref:
                    raise CatalogError(f"ambiguous place alias {alias!r}: {other}, {place_ref}")
                aliases_seen[normalized] = place_ref

        routes: dict[str, Route] = {}
        for route_id, raw in raw_routes.items():
            stable_route_id = _text(route_id, "route id")
            if not stable_route_id.startswith("route_"):
                raise CatalogError(f"route id must start with route_: {stable_route_id}")
            if not isinstance(raw, Mapping):
                raise CatalogError(f"route must be an object: {stable_route_id}")
            origin = _text(raw.get("origin_place_ref"), f"{stable_route_id}.origin_place_ref")
            destination = _text(
                raw.get("destination_place_ref"),
                f"{stable_route_id}.destination_place_ref",
            )
            if origin not in places or destination not in places:
                raise CatalogError(f"route references an unknown place: {stable_route_id}")
            distance = raw.get("distance_m")
            if isinstance(distance, bool) or not isinstance(distance, int) or distance <= 0:
                raise CatalogError(f"route distance_m must be a positive integer: {stable_route_id}")
            durations = raw.get("duration_s_by_mode")
            if not isinstance(durations, Mapping) or not durations or not all(
                isinstance(mode, str)
                and mode.strip()
                and isinstance(duration, int)
                and not isinstance(duration, bool)
                and duration > 0
                for mode, duration in durations.items()
            ):
                raise CatalogError(f"route durations must be positive integers: {stable_route_id}")
            app_refs = raw.get("app_refs", {})
            if not isinstance(app_refs, Mapping) or not all(
                isinstance(key, str)
                and key.strip()
                and isinstance(value, (str, int))
                and not isinstance(value, bool)
                for key, value in app_refs.items()
            ):
                raise CatalogError(f"route app_refs must contain scalar references: {stable_route_id}")
            routes[stable_route_id] = Route(
                route_id=stable_route_id,
                origin_place_ref=origin,
                destination_place_ref=destination,
                distance_m=distance,
                duration_s_by_mode=dict(durations),
                app_refs=dict(app_refs),
            )

        return cls(
            places=places,
            routes=routes,
            places_catalog_id=_text(places_document.get("catalog_id"), "places catalog_id"),
            routes_catalog_id=_text(routes_document.get("catalog_id"), "routes catalog_id"),
        )

    def resolve_place(self, place_ref: str) -> Place:
        try:
            return self.places[place_ref]
        except KeyError as exc:
            raise CatalogError(f"unknown place_ref: {place_ref}") from exc

    def resolve_coordinates(
        self,
        place_ref: str,
        *,
        north_m: float = 0.0,
        east_m: float = 0.0,
    ) -> tuple[Place, float, float]:
        place = self.resolve_place(place_ref)
        north = _number(north_m, "offset_m.north")
        east = _number(east_m, "offset_m.east")
        if abs(north) > 100_000 or abs(east) > 100_000:
            raise CatalogError("location offsets must be within 100 km")
        latitude_radians = math.radians(place.latitude)
        longitude_scale = math.cos(latitude_radians)
        if abs(longitude_scale) < 1e-9:
            raise CatalogError("east/west offsets are undefined at the poles")
        latitude = place.latitude + math.degrees(north / EARTH_RADIUS_M)
        longitude = place.longitude + math.degrees(
            east / (EARTH_RADIUS_M * longitude_scale)
        )
        if latitude < -90 or latitude > 90 or longitude < -180 or longitude > 180:
            raise CatalogError("resolved coordinates are outside WGS84 bounds")
        return place, round(latitude, 8), round(longitude, 8)

    def listing(self, selector: str | None = None) -> dict[str, Any]:
        requested = selector or "all"
        if requested not in {"all", "places", "routes"}:
            raise CatalogError(f"unsupported catalog selector: {requested}")
        result: dict[str, Any] = {
            "schema_version": 1,
            "selector": requested,
        }
        if requested in {"all", "places"}:
            result["places_catalog_id"] = self.places_catalog_id
            result["places"] = {
                place_id: self.places[place_id].public_dict()
                for place_id in sorted(self.places)
            }
        if requested in {"all", "routes"}:
            result["routes_catalog_id"] = self.routes_catalog_id
            result["routes"] = {
                route_id: self.routes[route_id].public_dict()
                for route_id in sorted(self.routes)
            }
        return result

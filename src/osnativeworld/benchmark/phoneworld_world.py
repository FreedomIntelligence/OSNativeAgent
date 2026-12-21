from __future__ import annotations

import hashlib
import json
import shlex
import sqlite3
import subprocess
import tempfile
from dataclasses import dataclass, field
from typing import Any, Mapping, Sequence

from .android_app_world_base import (
    FixedAndroidWorldConfig,
    FixedContractAndroidWorldAdapter,
    _ProcessRunner,
)
from .dynamic_world import (
    MutationContext,
    MutationRequest,
    ScenarioManifest,
    WorldExecutionError,
)


# ---------------------------------------------------------------------------
# Declarative per-App configuration
#
# Each adapted PhoneWorld App exposes the same three evaluator channels:
#   1. RESET broadcast: explicit WorldCommandReceiver + RESET action
#   2. WORLD_EVENT broadcast (legacy action name INJECT): the same explicit
#      receiver plus the App's flat extras contract
#      with flat --es/--ei/--el extras documented in the App's ADAPTATION.md.
#   3. Readout: adb exec-out run-as <pkg> cat databases/<db> projected to
#      JSON through sqlite (mirrors scripts/phoneworld/<app>_readout.sh).
#
# `projections` maps a snapshot surface name to one SELECT statement.
# `volatile_fields` are dropped recursively from the snapshot: they are
# written from the device clock (e.g. INJECT timestamps) and would otherwise
# break cross-worker canonical-state hashing for the same baseline.
# `mutation_targets` / `seed_mappings` map bench-side state roots onto the
# flat INJECT extras contract; everything else is reported as a warning.
# ---------------------------------------------------------------------------


@dataclass(frozen=True)
class InjectEventSpec:
    kind: str
    event_log_type: str
    # (payload key, extra name, extra type, required)
    extras: tuple[tuple[str, str, str, bool], ...]
    fixed_extras: tuple[tuple[str, str], ...] = ()


@dataclass(frozen=True)
class PhoneworldAppSpec:
    app_id: str
    package: str
    db_name: str
    reset_action: str
    inject_action: str | None
    projections: Mapping[str, str]
    volatile_fields: frozenset[str]
    inject_events: Mapping[str, InjectEventSpec] = field(default_factory=dict)
    mutation_targets: Mapping[str, str] = field(default_factory=dict)
    seed_mappings: Mapping[str, str] = field(default_factory=dict)


_MQQ_MESSAGE = InjectEventSpec(
    kind="incoming_message",
    event_log_type="inject_incoming_message",
    fixed_extras=(("event_type", "incoming_message"),),
    extras=(
        ("event_id", "event_id", "es", True),
        ("conversation_id", "conversation_id", "ei", True),
        ("sender_id", "sender_id", "ei", True),
        ("logical_ts", "logical_ts", "el", True),
        ("content", "content", "es", True),
        ("sender_name", "sender_name", "es", False),
    ),
)

_MDIDI_ORDER_STATUS = InjectEventSpec(
    kind="order_status",
    event_log_type="inject_order_status",
    fixed_extras=(("event_type", "order_status"),),
    extras=(
        ("event_id", "event_id", "es", True),
        ("order_id", "order_id", "ei", True),
        ("logical_ts", "logical_ts", "el", True),
        ("status", "status", "es", True),
        ("driver_name", "driver_name", "es", False),
        ("car_number", "car_number", "es", False),
    ),
)

_MDIDI_DRIVER_LOCATION = InjectEventSpec(
    kind="driver_location",
    event_log_type="inject_driver_location",
    fixed_extras=(("event_type", "driver_location"),),
    extras=(
        ("event_id", "event_id", "es", True),
        ("order_id", "order_id", "ei", True),
        ("logical_ts", "logical_ts", "el", True),
        ("latitude", "latitude", "es", True),
        ("longitude", "longitude", "es", True),
        ("route_progress", "route_progress", "ei", True),
        ("eta_minutes", "eta_minutes", "ei", True),
    ),
)

_MWEIBO_POST = InjectEventSpec(
    kind="new_post",
    event_log_type="inject_new_post",
    fixed_extras=(("event_type", "post"),),
    extras=(
        ("event_id", "event_id", "es", True),
        ("post_id", "post_id", "ei", True),
        ("user_id", "user_id", "ei", True),
        ("logical_ts", "logical_ts", "el", True),
        ("content", "content", "es", True),
        ("topic", "topic", "es", False),
    ),
)

_MWEIBO_HOT_SEARCH = InjectEventSpec(
    kind="hot_search",
    event_log_type="inject_hot_search",
    fixed_extras=(("event_type", "hot_search"),),
    extras=(
        ("event_id", "event_id", "es", True),
        ("hot_search_id", "hot_search_id", "es", True),
        ("logical_ts", "logical_ts", "el", True),
        ("title", "title", "es", True),
        ("tag", "tag", "es", False),
        ("view_count", "view_count", "el", True),
    ),
)

_MGAODE_ROUTE_UPDATE = InjectEventSpec(
    kind="route_update",
    event_log_type="inject_route_update",
    fixed_extras=(("event_type", "route_update"),),
    extras=(
        ("event_id", "event_id", "es", True),
        ("route_id", "route_id", "ei", True),
        ("logical_ts", "logical_ts", "el", True),
        ("mode", "mode", "es", True),
        ("eta_minutes", "eta_minutes", "ei", True),
        ("traffic_level", "traffic_level", "es", True),
        ("incident", "incident", "es", False),
    ),
)

_MQQ_PROJECTIONS = {
    "seed_conversations": (
        "SELECT id, contact_id, group_id, type, name, last_message, time, unread,"
        " avatar_emoji, is_muted, is_pinned, resource_version, updated_at"
        " FROM seed_conversations ORDER BY id"
    ),
    "user_conversations": (
        "SELECT id, name, type, avatar_emoji, last_message, member_ids, created_at"
        " FROM user_conversations ORDER BY id"
    ),
    "seed_messages": (
        "SELECT id, conversation_id, sender_id, sender_name, content, time, is_self"
        " FROM seed_messages ORDER BY conversation_id, id"
    ),
    "user_messages": (
        "SELECT id, conversation_id, conversation_name, content, created_at,"
        " CAST(created_at AS INTEGER) AS sent_at_ms"
        " FROM user_messages ORDER BY id"
    ),
    "contacts": (
        "SELECT id, nickname, qq_number, signature, gender, age, constellation,"
        " location, online_status, avatar_emoji, group_name, level"
        " FROM seed_contacts ORDER BY id"
    ),
}

_MDIDI_ORDER_COLS = (
    "id, service_type, vehicle_type, from_name, from_address, to_name,"
    " to_address, price, driver_name, car_number, status, date, duration, distance,"
    " rating, driver_lat, driver_lng, route_progress, eta_minutes, resource_version,"
    " updated_at"
)

_MDIDI_PROJECTIONS = {
    "seed_orders": f"SELECT {_MDIDI_ORDER_COLS} FROM seed_orders ORDER BY id",
    "user_orders": (
        "SELECT id, service_type, vehicle_type, from_name, from_address, to_name,"
        " to_address, price, driver_name, car_number, status, driver_lat, driver_lng,"
        " route_progress, eta_minutes, resource_version, created_at,"
        " CAST(created_at AS INTEGER) AS created_at_ms, updated_at"
        " FROM user_orders ORDER BY id"
    ),
    "messages": (
        "SELECT id, title, content, type, date, is_read FROM seed_messages ORDER BY id"
    ),
    "locations": (
        "SELECT id, name, address, city, distance, category, latitude, longitude"
        " FROM seed_locations ORDER BY id"
    ),
}

_MWEIBO_PROJECTIONS = {
    "feed": (
        "SELECT f.id AS feed_id, f.post_id, f.reason, p.user_id, p.content,"
        " p.topic, p.category, p.created_at, p.like_count, p.comment_count,"
        " p.repost_count, p.resource_version, p.updated_at FROM seed_feed_items f"
        " JOIN seed_posts p ON p.id = f.post_id ORDER BY f.id"
    ),
    "posts": (
        "SELECT p.id, p.user_id, u.nickname AS author, p.content, p.topic,"
        " p.category, p.source, p.created_at, p.like_count, p.comment_count,"
        " p.repost_count, p.resource_version, p.updated_at FROM seed_posts p"
        " LEFT JOIN seed_users u ON u.id = p.user_id ORDER BY p.id"
    ),
    "hot_searches": (
        "SELECT rank, entry_id, title, tag, view_count, resource_version, updated_at"
        " FROM seed_hot_searches ORDER BY rank"
    ),
    "user_collections": (
        "SELECT id, post_id, created_at FROM user_collections ORDER BY id"
    ),
    "user_posts": (
        "SELECT id, content, topic, created_at FROM user_posts ORDER BY id"
    ),
}

_MGAODE_PROJECTIONS = {
    "seed_provenance": (
        "SELECT seed_version, seed_schema_version, database_schema_version,"
        " source, seed_sha256, reset_generation, poi_count, route_count"
        " FROM seed_provenance WHERE singleton_id=1"
    ),
    "pois": (
        "SELECT id, name, category, sub_category, rating, review_count, address,"
        " phone, city, district, latitude, longitude, open_time, price_range,"
        " distance, tags FROM seed_pois ORDER BY id"
    ),
    "hotels": (
        "SELECT id, name, rating, review_count, rating_text, type, price,"
        " original_price, address, distance, city, tags FROM seed_hotels ORDER BY id"
    ),
    "messages": (
        "SELECT id, title, content, time, type, read FROM seed_messages ORDER BY id"
    ),
    "user_favorites": (
        "SELECT id, poi_id, poi_name, poi_category, created_at"
        " FROM user_favorites ORDER BY id"
    ),
    "user_reviews": (
        "SELECT id, poi_id, poi_name, content, rating, created_at FROM user_reviews ORDER BY id"
    ),
    "navigation_events": (
        "SELECT id, event_type, target_type, target_id, payload, created_at FROM event_log"
        " WHERE event_type IN ('start_navigation', 'overview_route', 'exit_navigation') ORDER BY id"
    ),
    "route_query_events": (
        "SELECT id, event_type, target_type, target_id, payload, created_at FROM event_log"
        " WHERE event_type='route_plan' ORDER BY id"
    ),
    "favorite_events": (
        "SELECT id, event_type, target_type, target_id, result, payload FROM event_log"
        " WHERE event_type IN ('add_favorite', 'remove_favorite') ORDER BY id"
    ),
    "favorite_audit_status": (
        "SELECT payload FROM event_log WHERE event_type='world_reset' ORDER BY id DESC LIMIT 1"
    ),
    "routes": (
        "SELECT id, start_name, end_name, options FROM seed_routes ORDER BY id"
    ),
    "controlled_routes": (
        "SELECT route_id, mode, eta_minutes, traffic_level, incident,"
        " resource_version, updated_at FROM controlled_route_state"
        " ORDER BY route_id, mode"
    ),
}

PHONEWORLD_APP_SPECS: Mapping[str, PhoneworldAppSpec] = {
    "mqq": PhoneworldAppSpec(
        app_id="mqq",
        package="com.phoneuse.mqq",
        db_name="qq.db",
        reset_action="com.phoneuse.mqq.RESET",
        inject_action="com.phoneuse.mqq.INJECT",
        projections=_MQQ_PROJECTIONS,
        volatile_fields=frozenset({"time", "created_at"}),
        inject_events={"incoming_message": _MQQ_MESSAGE},
        mutation_targets={"apps.mqq.incoming_messages": "incoming_message"},
        seed_mappings={"incoming_messages": "incoming_message"},
    ),
    "mdidi": PhoneworldAppSpec(
        app_id="mdidi",
        package="com.phoneuse.mdidi",
        db_name="didi.db",
        reset_action="com.phoneuse.mdidi.RESET",
        inject_action="com.phoneuse.mdidi.INJECT",
        projections=_MDIDI_PROJECTIONS,
        volatile_fields=frozenset({"created_at"}),
        inject_events={
            "order_status": _MDIDI_ORDER_STATUS,
            "driver_location": _MDIDI_DRIVER_LOCATION,
        },
        mutation_targets={
            "apps.mdidi.orders": "order_status",
            "apps.mdidi.driver_locations": "driver_location",
        },
        seed_mappings={
            "order_updates": "order_status",
            "driver_locations": "driver_location",
        },
    ),
    "mweibo": PhoneworldAppSpec(
        app_id="mweibo",
        package="com.phoneuse.mweibo",
        db_name="weibo.db",
        reset_action="com.phoneuse.mweibo.RESET",
        inject_action="com.phoneuse.mweibo.INJECT",
        projections=_MWEIBO_PROJECTIONS,
        volatile_fields=frozenset({"created_at"}),
        inject_events={"new_post": _MWEIBO_POST, "hot_search": _MWEIBO_HOT_SEARCH},
        mutation_targets={
            "apps.mweibo.posts": "new_post",
            "apps.mweibo.hot_searches": "hot_search",
        },
        seed_mappings={"posts": "new_post", "hot_searches": "hot_search"},
    ),
    "mgaode": PhoneworldAppSpec(
        app_id="mgaode",
        package="com.phoneuse.mgaode",
        db_name="gaode.db",
        reset_action="com.phoneuse.mgaode.RESET",
        inject_action="com.phoneuse.mgaode.INJECT",
        projections=_MGAODE_PROJECTIONS,
        volatile_fields=frozenset({"created_at"}),
        inject_events={"route_update": _MGAODE_ROUTE_UPDATE},
        mutation_targets={"apps.mgaode.routes": "route_update"},
        seed_mappings={"route_updates": "route_update"},
    ),
}


def _normalize(value: Any, volatile_fields: frozenset[str]) -> Any:
    """Drop device-clock fields so equal baselines hash equally everywhere."""

    if isinstance(value, Mapping):
        return {
            str(key): _normalize(child, volatile_fields)
            for key, child in value.items()
            if str(key) not in volatile_fields
        }
    if isinstance(value, list):
        return [_normalize(item, volatile_fields) for item in value]
    return value


def _map_favorite_evidence(projections: Mapping[str, Any]) -> Mapping[str, Any]:
    def payload(row):
        if not isinstance(row, Mapping):
            return None
        try:
            value = json.loads(row.get('payload') or '{}')
        except (TypeError, ValueError):
            return None
        return value if isinstance(value, Mapping) else None

    status = projections.get('favorite_audit_status')
    marker = payload(status[0]) if isinstance(status, list) and len(status) == 1 else None
    complete = marker is not None and marker.get('favorite_audit_protocol') == 'osnativeworld.map_favorite_audit.v1'
    rows = projections.get('favorite_events')
    if not isinstance(rows, list):
        return {'favorite_events': [], 'favorite_events_complete': False}
    events = []
    identifiers = set()
    for row in rows:
        details = payload(row)
        if not isinstance(row, Mapping) or details is None:
            complete = False
            continue
        event = dict(row)
        for field in ('affected_rows', 'mutation_started_at_ms', 'observed_at_ms'):
            event[field] = details.get(field)
        integers = all(isinstance(event.get(field), int) and not isinstance(event[field], bool)
                       for field in ('id', 'target_id', 'affected_rows', 'mutation_started_at_ms', 'observed_at_ms'))
        valid = integers and event['id'] > 0 and event['target_id'] > 0 and event['affected_rows'] >= 0
        valid = valid and 0 < event['mutation_started_at_ms'] <= event['observed_at_ms']
        valid = valid and event.get('result') == 'succeeded' and event.get('target_type') == 'poi'
        valid = valid and event.get('event_type') in {'add_favorite', 'remove_favorite'}
        if not valid or event.get('id') in identifiers:
            complete = False
        if integers:
            identifiers.add(event['id'])
        events.append(event)
    return {'favorite_events': events, 'favorite_events_complete': complete}


def build_inject_extras(
    spec: InjectEventSpec, arguments: Mapping[str, Any]
) -> list[tuple[str, str, str]]:
    """Compile one seed/mutation payload into flat (flag, name, value) extras."""

    extras = [("--es", name, value) for name, value in spec.fixed_extras]
    for payload_key, extra_name, extra_type, required in spec.extras:
        value = arguments.get(payload_key)
        if value is None:
            if required:
                raise WorldExecutionError(
                    f"{spec.kind} injection requires {payload_key!r}"
                )
            continue
        if extra_type in {"ei", "el"}:
            if isinstance(value, bool) or not isinstance(value, int):
                raise WorldExecutionError(
                    f"{spec.kind} extra {payload_key!r} must be an integer"
                )
        extras.append((f"--{extra_type}", extra_name, str(value)))
    unknown = set(arguments) - {key for key, _name, _type, _req in spec.extras}
    if unknown:
        raise WorldExecutionError(
            f"{spec.kind} injection has unsupported fields: {sorted(unknown)}"
        )
    return extras


class PhoneworldWorldAdapter(FixedContractAndroidWorldAdapter):
    """Evaluator-only world adapter for broadcast-adapted PhoneWorld Apps.

    The App-side contract is deliberately smaller than the first-party fixed
    contract (no provider, no per-episode payload, no logical clock).  RESET
    replays the App's bundled seed.json baseline; episode-specific initial
    state is layered on top as INJECT broadcasts translated from
    ``initial_state.apps.<app_id>``.  Readout pulls the App sqlite database
    through ``adb exec-out run-as`` and projects the same tables as the
    ``scripts/phoneworld/<app>_readout.sh`` scripts.
    """

    exposure = "evaluator_only"

    def __init__(
        self,
        spec: PhoneworldAppSpec,
        config: FixedAndroidWorldConfig | None = None,
        *,
        process_runner: _ProcessRunner = subprocess.run,
    ) -> None:
        super().__init__(config, process_runner=process_runner)
        self.spec = spec
        self.PACKAGE = spec.package

    # -- transport ---------------------------------------------------------

    def _broadcast_phoneworld(self, action: str, extras: Sequence[tuple[str, str, str]]) -> None:
        # A single shell argument preserves the on-device quoting: extras with
        # spaces or '#' must reach the device sh quoted, otherwise the device
        # shell re-splits them (see mweibo ADAPTATION.md).
        # Use the exported component explicitly. Android intentionally refuses
        # to wake a force-stopped package for a package-scoped implicit
        # broadcast; RESET after APK installation would otherwise be a silent
        # no-op and leave an old sqlite seed behind.
        parts = [
            "am",
            "broadcast",
            "-n",
            f"{self.spec.package}/.receiver.WorldCommandReceiver",
            "-a",
            action,
        ]
        for flag, name, value in extras:
            parts.extend([flag, name, shlex.quote(value)])
        self._invoke(("shell", " ".join(parts)))

    def _pull_database(self) -> bytes:
        command = [
            self._adb_path,
            "-s",
            self.config.serial,
            "exec-out",
            "run-as",
            self.spec.package,
            "cat",
            f"databases/{self.spec.db_name}",
        ]
        try:
            completed = self._process_runner(
                command,
                capture_output=True,
                timeout=self.config.command_timeout_s,
                check=False,
            )
        except (OSError, subprocess.SubprocessError) as exc:
            raise WorldExecutionError(
                f"{self.spec.app_id} database pull failed: {type(exc).__name__}: {exc}"
            ) from exc
        if completed.returncode != 0:
            detail = completed.stderr
            if isinstance(detail, bytes):
                detail = detail.decode("utf-8", errors="replace")
            raise WorldExecutionError(
                f"{self.spec.app_id} database pull returned "
                f"{completed.returncode}: {str(detail).strip()[:300]}"
            )
        data = completed.stdout
        if isinstance(data, str):
            data = data.encode("utf-8")
        if not data.startswith(b"SQLite format 3"):
            raise WorldExecutionError(
                f"{self.spec.app_id} database pull did not return a sqlite file"
            )
        return data

    def _query_projections(self, projections: Mapping[str, str]) -> dict[str, Any]:
        data = self._pull_database()
        with tempfile.NamedTemporaryFile(suffix=".db") as handle:
            handle.write(data)
            handle.flush()
            connection = sqlite3.connect(handle.name)
            try:
                connection.row_factory = sqlite3.Row
                return {
                    name: [dict(row) for row in connection.execute(sql).fetchall()]
                    for name, sql in projections.items()
                }
            except sqlite3.Error as exc:
                raise WorldExecutionError(
                    f"{self.spec.app_id} readout projection failed: {exc}"
                ) from exc
            finally:
                connection.close()

    def _event_log(self) -> list[dict[str, Any]] | None:
        try:
            return self._query_projections(
                {
                    "event_log": (
                        "SELECT id, event_type, target_type, target_id, payload,"
                        " created_at FROM event_log ORDER BY id"
                    )
                }
            )["event_log"]
        except WorldExecutionError:
            # The App has not seeded yet (database absent); the barrier poll
            # simply keeps waiting for the broadcast receiver to create it.
            return None

    @staticmethod
    def _latest_event_id(events: list[dict[str, Any]] | None, event_type: str) -> int:
        if not events:
            return 0
        ids = [
            int(row["id"])
            for row in events
            if row.get("event_type") == event_type and isinstance(row.get("id"), int)
        ]
        return max(ids, default=0)

    def _wait_for_event(self, event_type: str, after_id: int, description: str) -> None:
        self._wait_for(
            description,
            self._event_log,
            lambda events: self._latest_event_id(events, event_type) > after_id,
        )

    @staticmethod
    def _event_outcome(
        events: list[dict[str, Any]] | None, event_type: str, after_id: int
    ) -> tuple[str, str | None]:
        matching = [
            row
            for row in (events or [])
            if row.get("event_type") == event_type
            and isinstance(row.get("id"), int)
            and int(row["id"]) > after_id
        ]
        if not matching:
            raise WorldExecutionError(f"missing acknowledgement for {event_type}")
        row = max(matching, key=lambda item: int(item["id"]))
        try:
            payload = json.loads(row.get("payload") or "{}")
        except (TypeError, json.JSONDecodeError):
            payload = {}
        if not isinstance(payload, Mapping):
            payload = {}
        return str(payload.get("result", "accepted")), (
            str(payload["reason"]) if payload.get("reason") is not None else None
        )

    # -- world contract ------------------------------------------------------

    def reset(self, initial_state: Mapping[str, Any]) -> Mapping[str, Any]:
        if not isinstance(initial_state, Mapping):
            raise WorldExecutionError("phoneworld initial_state must be an object")
        apps = initial_state.get("apps", {})
        if not isinstance(apps, Mapping) or set(apps) != {self.spec.app_id}:
            raise WorldExecutionError(
                f"phoneworld initial_state.apps must contain exactly "
                f"apps.{self.spec.app_id}"
            )
        app_state = apps[self.spec.app_id]
        if not isinstance(app_state, Mapping):
            raise WorldExecutionError(
                f"phoneworld initial_state.apps.{self.spec.app_id} must be an object"
            )
        catalog_variant = app_state.get('catalog_variant') if self.spec.app_id == 'mgaode' else None
        if self.spec.app_id == 'mgaode' and 'catalog_variant' in app_state and catalog_variant not in ('volunteer_ambiguous_parks_v1', 'management_locations_v3'):
            raise WorldExecutionError('Unsupported map catalog_variant')
        self._ensure_device_and_app()
        self._set_private_state(initial_state)
        self._notification_baselines.clear()
        self._invalidate_snapshot()

        # Do not force-stop: the adapted receivers bump an in-process WorldBus
        # so a foregrounded App refreshes without a restart, and the broadcast
        # itself starts a stopped process and seeds the database on demand.
        reset_marker = self._latest_event_id(self._event_log(), "world_reset")
        reset_extras = (("--es", "catalog_variant", catalog_variant),) if catalog_variant is not None else ()
        if self.spec.app_id == 'mgaode' and 'initial_favorites' in app_state:
            reset_extras += (("--es", "initial_favorites", json.dumps(app_state['initial_favorites'])),)
        self._broadcast_phoneworld(self.spec.reset_action, reset_extras)
        self._wait_for_event(
            "world_reset",
            reset_marker,
            f"{self.spec.app_id} RESET event_log barrier",
        )

        warnings: list[str] = []
        injected = 0
        for key in sorted(app_state):
            if self.spec.app_id == 'mgaode' and key in {'catalog_variant', 'initial_favorites'}:
                continue
            kind = self.spec.seed_mappings.get(key)
            value = app_state[key]
            if kind is None:
                warnings.append(
                    f"initial_state.apps.{self.spec.app_id}.{key} has no INJECT "
                    "mapping; left at App baseline"
                )
                continue
            items = value if isinstance(value, list) else [value]
            for item in items:
                if not isinstance(item, Mapping):
                    raise WorldExecutionError(
                        f"seed {self.spec.app_id}.{key} entries must be objects"
                    )
                injected += self._inject(kind, item, f"seed:{key}")
        snapshot = self.snapshot()
        if catalog_variant is not None:
            catalog = snapshot['apps']['mgaode']
            provenance = catalog.get('seed_provenance', [])
            if len(provenance) != 1 or provenance[0].get('source') != f'asset:seed.json#{catalog_variant}':
                raise WorldExecutionError('Map RESET did not install the requested catalog variant')
            actual = {row.get('id'): row for row in catalog.get('pois', [])}
            expected = ((36, '中关村软件园', '北京'), (901, '浦江软件园', '上海'), (902, '软件园便民书店', '上海')) if catalog_variant == 'volunteer_ambiguous_parks_v1' else (
                (911, '杭州东站', '杭州'), (912, '杭州站（城站）', '杭州'), (913, '杭州西湖大酒店', '杭州'), (914, '家（望京街10号）', '北京'))
            if 'initial_favorites' in app_state:
                actual_favorites = [row['poi_id'] for row in catalog['user_favorites']]
                if sorted(actual_favorites) != sorted(app_state['initial_favorites']):
                    raise WorldExecutionError('Map initial favorites were not restored')
            for poi_id, name, city in expected:
                if actual.get(poi_id, {}).get('name') != name or actual.get(poi_id, {}).get('city') != city:
                    raise WorldExecutionError('Map variant canonical POIs do not match the requested catalog')
        result: dict[str, Any] = {
            "transport": "phoneworld_broadcast_contract",
            "verified_via": "sqlite_readout",
            "app_id": self.spec.app_id,
            "seed_injected": injected,
            "seed_warnings": warnings,
            "state_hash": hashlib.sha256(
                json.dumps(
                    snapshot, ensure_ascii=False, separators=(",", ":"), sort_keys=True
                ).encode("utf-8")
            ).hexdigest(),
        }
        if self.spec.app_id == "mgaode":
            provenance = snapshot["apps"]["mgaode"].get("seed_provenance", [])
            if len(provenance) != 1:
                raise WorldExecutionError(
                    "mgaode RESET did not establish exactly one seed provenance row"
                )
            result["reset_provenance"] = dict(provenance[0])
        return result

    def _inject(self, kind: str, arguments: Mapping[str, Any], label: str) -> int:
        event = self.spec.inject_events.get(kind)
        if event is None or self.spec.inject_action is None:
            raise WorldExecutionError(
                f"{self.spec.app_id} has no INJECT contract for {label}"
            )
        extras = build_inject_extras(event, arguments)
        marker = self._latest_event_id(self._event_log(), event.event_log_type)
        self._invalidate_snapshot()
        self._broadcast_phoneworld(self.spec.inject_action, extras)
        self._wait_for_event(
            event.event_log_type,
            marker,
            f"{self.spec.app_id} INJECT {event.kind} event_log barrier ({label})",
        )
        outcome, reason = self._event_outcome(
            self._event_log(), event.event_log_type, marker
        )
        if outcome == "rejected":
            detail = f": {reason}" if reason else ""
            raise WorldExecutionError(
                f"{self.spec.app_id} rejected {event.kind} injection{detail}"
            )
        return 0 if outcome == "duplicate" else 1

    def apply_batch(
        self,
        mutations: Sequence[MutationRequest],
        context: MutationContext,
    ) -> Mapping[str, Any]:
        if not mutations:
            raise WorldExecutionError(f"{self.spec.app_id} transition has no mutations")
        self._notification_baselines[context.transition_id] = self._notification_dump()
        targets: list[str] = []
        applied = 0
        for mutation in mutations:
            kind = next(
                (
                    kind
                    for root, kind in self.spec.mutation_targets.items()
                    if mutation.target == root or mutation.target.startswith(root + ".")
                ),
                None,
            )
            if kind is None:
                raise WorldExecutionError(
                    f"{self.spec.app_id} adapter has no injection contract for "
                    f"mutation target {mutation.target!r}"
                )
            applied += self._inject(kind, mutation.arguments, mutation.target)
            targets.append(mutation.target)
        self._invalidate_snapshot()
        return {
            "applied": applied,
            "requested": len(mutations),
            "targets": targets,
            "verified_via": "sqlite_event_log",
            "app_id": self.spec.app_id,
        }

    def _read_device_snapshot(self) -> Mapping[str, Any]:
        projections = dict(self._query_projections(self.spec.projections))
        if self.spec.app_id == 'mgaode':
            projections.update(_map_favorite_evidence(projections))
        return {
            "apps": {
                self.spec.app_id: _normalize(projections, self.spec.volatile_fields)
            }
        }


def create_adapter(
    manifest: ScenarioManifest,
    *,
    serial: str,
    adb_path: str | None = None,
) -> PhoneworldWorldAdapter:
    """Select the PhoneWorld App contract declared by a manifest's seed state."""

    apps = manifest.initial_state.get("apps", {})
    requested = set(apps) if isinstance(apps, Mapping) else set()
    supported = requested & set(PHONEWORLD_APP_SPECS)
    if len(supported) != 1 or requested != supported:
        raise WorldExecutionError(
            "phoneworld world requires exactly one supported App in "
            f"initial_state.apps; got {sorted(requested)} "
            f"(supported: {sorted(PHONEWORLD_APP_SPECS)})"
        )
    spec = PHONEWORLD_APP_SPECS[sorted(supported)[0]]
    return PhoneworldWorldAdapter(
        spec,
        FixedAndroidWorldConfig(
            serial=serial,
            adb_path=adb_path,
            task_id=manifest.scenario_id,
            episode_id=manifest.episode_id,
            scenario_time_ms=manifest.start_time_ms,
            snapshot_cache_ttl_s=0.0,
        ),
    )


__all__ = [
    "InjectEventSpec",
    "PHONEWORLD_APP_SPECS",
    "PhoneworldAppSpec",
    "PhoneworldWorldAdapter",
    "build_inject_extras",
    "create_adapter",
]

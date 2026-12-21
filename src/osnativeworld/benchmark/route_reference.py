"""Reconstruct public Maps estimates from one run's saved environment.

This is the offline counterpart of Maps' ``MapQueryPolicy`` and
``RouteTrafficPolicy``. It never reads Agent queries, current seed files or a
model's answer. POIs, route options and traffic overrides all belong to the
saved snapshot being evaluated.
"""

from __future__ import annotations

from decimal import Decimal, ROUND_HALF_UP
import json
import math
import re

from .rule_facts import rows


POLICY = 'maps-public-estimate-v1'


def _normal(value):
    return str(value).strip().lower()


def normalize_mode(value):
    value = _normal(value)
    if value in {'walk', 'walking', '步行'}:
        return 'walking'
    if value in {'bike', 'bicycle', 'cycling', '骑行'}:
        return 'cycling'
    if value in {'bus', 'subway', 'transit', '公共交通', '公交', '地铁'}:
        return 'transit'
    if value in {'taxi', '打车', '出租车'}:
        return 'taxi'
    return 'driving'


def _point(poi):
    latitude, longitude = poi.get('latitude'), poi.get('longitude')
    if (type(latitude) not in (int, float) or type(longitude) not in (int, float)
            or not math.isfinite(latitude) or not math.isfinite(longitude)
            or not -90 <= latitude <= 90 or not -180 <= longitude <= 180):
        return None
    return latitude, longitude


def _haversine(origin, destination):
    latitude = math.radians(destination[0] - origin[0])
    longitude = math.radians(destination[1] - origin[1])
    value = (math.sin(latitude / 2) ** 2 + math.cos(math.radians(origin[0]))
             * math.cos(math.radians(destination[0])) * math.sin(longitude / 2) ** 2)
    return 2 * 6_371_008.8 * math.asin(math.sqrt(min(1, max(0, value))))


def _tags(poi):
    value = poi.get('tags', [])
    if isinstance(value, str):
        try:
            value = json.loads(value)
        except ValueError:
            value = [value]
    return value if isinstance(value, list) else []


def resolve_place(pois, queries):
    """Use the public name/alias/address ranking; never pick a random POI."""
    for query in queries:
        query = _normal(query)
        if not query:
            continue
        candidates = []
        for poi in pois:
            name = _normal(poi.get('name', ''))
            category = _normal(poi.get('category', ''))
            subcategory = _normal(poi.get('sub_category', poi.get('subCategory', '')))
            tags = [_normal(tag) for tag in _tags(poi)]
            searchable = ' '.join([name, category, subcategory, *tags,
                                    *(_normal(poi.get(k, '')) for k in ('address', 'city', 'district'))])
            rank = (0 if name == query else 1 if query in tags else 2 if name.startswith(query)
                    else 3 if query in name else 4 if category == query or query in subcategory
                    else 5 if query in searchable else None)
            if rank is not None and _point(poi) is not None and type(poi.get('id')) is int:
                candidates.append((rank, poi['id'], poi))
        if candidates:
            return min(candidates, key=lambda value: value[:2])[2]
    return None


def _distance_meters(value):
    match = re.fullmatch(r'(\d+(?:\.\d+)?)\s*(公里|千米|km|米|m)', _normal(value))
    if not match:
        return None
    return float(match[1]) * (1000 if match[2] in {'公里', '千米', 'km'} else 1)


def _duration_minutes(value):
    value = str(value).strip()
    match = re.fullmatch(r'(\d+)分钟', value)
    if match:
        return int(match[1])
    match = re.fullmatch(r'(\d+)小时(?:(\d+)分)?', value)
    return int(match[1]) * 60 + int(match[2] or 0) if match else None


def format_distance(meters):
    """Match the public UI/AppFunctions display, including half-up rounding."""
    if meters < 1000:
        return f'{math.floor(meters + 0.5)}米'
    if meters < 10000:
        value = Decimal(str(meters / 1000)).quantize(Decimal('0.1'), rounding=ROUND_HALF_UP)
        return f'{value}公里'
    return f'{math.floor(meters / 1000 + 0.5)}公里'


def route_reference(maps, origins, destinations, mode='transit'):
    """Return the expected public result, or None for missing environment data."""
    if not isinstance(maps, dict):
        return None
    pois, routes = rows(maps.get('pois')), rows(maps.get('routes'))
    if pois is None or routes is None or any(_point(poi) is None for poi in pois):
        return None
    origin, destination = resolve_place(pois, origins), resolve_place(pois, destinations)
    if origin is None or destination is None:
        return None
    mode = normalize_mode(mode)
    start, end = _point(origin), _point(destination)
    straight = _haversine(start, end)
    nearby_start = [(p, _haversine(start, _point(p))) for p in pois]
    nearby_end = [(p, _haversine(end, _point(p))) for p in pois]
    matches = []
    for route in routes:
        options = route.get('options')
        if isinstance(options, str):
            try:
                options = json.loads(options)
            except ValueError:
                return None
        options = rows(options)
        if options is None or type(route.get('id')) is not int:
            return None
        names = (_normal(route.get('start_name', route.get('startName', ''))),
                 _normal(route.get('end_name', route.get('endName', ''))))
        option = next((o for o in options if normalize_mode(o.get('mode')) == mode), None)
        if option is None:
            continue
        duration, distance = _duration_minutes(option.get('duration')), _distance_meters(option.get('distance'))
        if duration is None or distance is None:
            continue
        for first, first_error in nearby_start:
            if first_error > 500:
                continue
            for last, last_error in nearby_end:
                endpoint_names = (_normal(first['name']), _normal(last['name']))
                if last_error <= 500 and names in (endpoint_names, endpoint_names[::-1]):
                    matches.append((first_error + last_error, route['id'], duration, distance, option))
    matched = min(matches, key=lambda value: value[:2]) if matches else None
    if matched:
        _, route_id, duration, distance, option = matched
        # seed_routes stores base options. The public App applies the saved
        # controlled state to the first option of its corresponding mode.
        controlled = rows(maps.get('controlled_routes'))
        if controlled is None:
            return None
        overrides = [r for r in controlled if r.get('route_id') == route_id
                     and normalize_mode(r.get('mode')) == mode]
        if len(overrides) > 1:
            return None
        if overrides:
            duration = overrides[0].get('eta_minutes')
            if type(duration) is not int or not 1 <= duration <= 1440:
                return None
        method = 'seed_route_matrix_v1'
    else:
        factor, speed = {'walking': (1.15, 1.35), 'cycling': (1.20, 4.20),
                         'transit': (1.35, 7.50)}.get(mode, (1.28, 9.50))
        distance = straight * factor
        duration = max(1, math.ceil(distance / speed / 60))
        route_id, method = None, 'haversine_mode_speed_v1'
    display = format_distance(distance)
    return {'policy': POLICY, 'origin': origin, 'destination': destination, 'mode': mode,
            'distance_meters': distance, 'distance_display': display,
            'display_distance_meters': _distance_meters(display), 'duration_minutes': duration,
            'method': method, 'seed_route_id': route_id}

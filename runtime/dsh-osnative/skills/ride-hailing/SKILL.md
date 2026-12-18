---
name: ride-hailing
description: Use the installed Android Map and Ride apps to estimate taxi prices, compare vehicle products, create or inspect a ride order, locate its driver, cancel it, or generate a Ride app link. Use for taxi and ride-hailing requests, not route-only navigation or flight booking.
metadata:
  osnative:
    appfunction-contract: tool-contract.json
---

# Ride hailing

Loading this Skill makes its bridge-available `maps_*` and `taxi_*` AppFunctions direct tools for this Session. Do not request a DiDi key, use MCP/network commands, or read host preference files.

## Resolve and estimate

1. `maps_textsearch(city, keywords, location?)` is city-scoped; the separate `osnative.maps.resolve_place.v1` capability accepts a place query without a city. Coordinates are strings in `lng,lat` order and must refer to actual locations.
2. Call `taxi_estimate` with exactly six required strings: `from_lat`, `from_lng`, `from_name`, `to_lat`, `to_lng`, and `to_name`.
3. Read the returned `traceId` and offered `items[].productName/productCategory/priceText`. An estimate is not an order.

## Orders

- Only create an order when the user asked to place it and the selected product is known. `taxi_create_order` accepts required `estimate_trace_id` and `product_category`, plus optional `caller_car_phone`.
- A scheduled ride places an order now for a later pickup. If the user specifies a later time to **place the order**, or forbids advance ordering, wait for that execution time using event-monitoring; a scheduled order does not satisfy that wait.
- Local booking extension: `service_kind` is `immediate` (default), `scheduled`, `airport_pickup`, or `airport_dropoff`. Scheduled rides require `scheduled_at` as RFC3339 with an explicit offset (for example `2026-10-16T10:00:00+08:00`) and `time_zone` as the matching IANA zone (for example `Asia/Shanghai`). Airport service requires `airport_terminal` equal to the quoted origin for pickup or quoted destination for dropoff. Resolve and quote the actual direction first; airport service does not automatically track flights.
- Supply a fresh stable `request_id` for a new order. If the response is lost, inspect the order or retry the same request ID and identical arguments; reusing it with changed arguments is rejected. Without a request ID, identical active requests reuse the active order; a later ride after the terminal state may create a new order.
- Queries return the stored service kind, scheduled epoch, timezone, airport terminal and endpoints. A confirmed future reservation is `待出发`; future time is not a reason to keep polling.
- Use `taxi_query_order(order_id?)` for status and `taxi_get_driver_location(order_id)` only after an order exists.
- Only cancel after an explicit cancellation request and confirmation. `taxi_cancel_order` accepts required `order_id` and optional `reason`.
- `taxi_generate_ride_app_link` accepts required `from_lat/from_lng/to_lat/to_lng` strings and optional `product_category`.
- Make one state-changing call. Do not add Skill-level retry or polling loops.
- Driver position and ETA updates may be silent. Use the `event-monitoring` Skill for an ongoing watch and re-query the actual order after wake-up. Order-status notifications alone do not guarantee position or ETA coverage.

The environment profile enables state-changing AppFunctions. Use available order tools directly for user-authorized actions. If a required function is unavailable in another deployment, continue through the Ride app's visible GUI and report only Android-confirmed state.

Map results, estimates, and orders are deterministic local benchmark product state, not live commercial traffic, prices, or drivers. The machine-verifiable mirror of all thirteen referenced schemas is `tool-contract.json`.

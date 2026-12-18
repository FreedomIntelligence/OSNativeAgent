---
name: map-navigation
description: Use the installed Android Map app for named-place search, nearby search, reverse geocoding, and walking, cycling, driving, or transit directions. Use for map and navigation requests that do not ask for a taxi, flight, or train.
metadata:
  osnative:
    appfunction-contract: tool-contract.json
---

# Map navigation

Loading this Skill makes its bridge-available Map AppFunctions direct tools for this Session. Do not request an API key, call an external map service, or use host networking.

## Tool choice

- `maps_textsearch(city, keywords, location?)`: resolve a named place. `city` and `keywords` are required strings.
- `maps_place_around(keywords, location, max_distance?)`: search around a `lng,lat` coordinate. `max_distance` remains a string when supplied.
- `maps_regeocode(location)`: describe the nearest known place for a `lng,lat` coordinate.
- `maps_direction_walking(destination, need_geo?, origin)`
- `maps_direction_bicycling(destination, need_geo?, origin)`
- `maps_direction_driving(destination, need_geo?, origin)`
- `maps_direction_transit(city, destination, origin)`

For every direction function, `origin` and `destination` are required strings in `lng,lat` order. Transit also requires `city`.

## Input contract

Route functions require actual `lng,lat` endpoints. `maps_textsearch` is city-scoped; the separate `osnative.maps.resolve_place.v1` capability accepts a place query without a city. Use returned coordinates, not invented coordinates.

For saved labels such as home or company, inspect the App's public favorites/collections through a discovered capability or the visible Map UI before asking the owner to repeat a saved address. A generic label can match several places: bind the intended city, address and source announcement before selecting the POI. Do not equate a similarly named café or branch with an authoritative venue change.

The results come from the Map app's deterministic local product state. Preserve any “not live traffic” or local-basis label, and do not describe the result as current commercial map traffic.

The machine-verifiable mirror of these seven schemas is `tool-contract.json`; the Android AppFunction descriptors remain the model's executable parameter authority.

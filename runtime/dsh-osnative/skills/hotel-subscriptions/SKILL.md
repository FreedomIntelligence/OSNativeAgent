---
name: hotel-subscriptions
description: Search current Stay hotel room offers and create, list or cancel date-specific room price and availability alerts through AppFunctions. Use for hotel subscriptions and monitoring, not booking or payment.
metadata:
  osnative:
    appfunction-contract: tool-contract.json
---

# Hotel subscriptions

These public AppFunctions are supplied by `com.dynamicworld.hotelbooking`. Call them directly; they operate the App-owned subscriptions.

## Exact stay alerts

- `searchAlertOffers(query?)` discovers current hotel/room offers, including sold-out rooms. Match hotel, location and room type; `offer_id` is a room ID, not a hotel ID. Do not invent IDs.
- `subscribePriceAlert(offer_id, start_date, end_date, quantity, guests, currency, mode, maximum_price_minor?)` registers a subscription: start/end are check-in/check-out YYYY-MM-DD; quantity is room count; guests is total guests. Currency must match the offer. `below_price` is strictly below the target; `at_or_below_price` includes equality; both require an integer `maximum_price_minor` in currency minor units (200 dollars = 20000). The threshold covers the entire stay across all requested rooms, using the same room-night inventory as booking. `any_change` reports price or room-availability changes for that exact stay.
- `listPriceAlerts()` returns active IDs, exact criteria, last checked offer snapshots and notification status. It is the same list shown in the App; list cards open the matching room detail with dates, guest and room counts.
- `cancelPriceAlert(subscription_id)` cancels just that alert and withdraws its notification, preserving bookings, saved hotels and other alerts.

Results are JSON in `result_json`. Identical criteria are idempotent; different dates, room types or conditions create separate alerts. Preserve returned IDs in task state. To replace a condition, create the replacement then cancel the old ID when that replacement is authorized. Registration does not book or favorite a hotel; a separate request to save a hotel still requires its ordinary save action.

The App emits Android notifications on `price_alerts`, including an initial notification if a newly registered price condition already matches. For ongoing OS-native work, register the OS notification monitor for this package before subscribing, then inspect the returned current snapshot to cover setup races. A task marked waiting and an OS monitor do not register an App subscription. Check `notification_status`: restoring a missing notification permission requires the ordinary App settings/user interaction, not an assertion that delivery works. Recheck current availability and quote before any booking.

## Legacy property-wide updates

`searchHotels(query?)` reads the current public hotel catalogue; `subscribeHotel(hotel_id)`, `listHotelWatches()` and `unsubscribeHotel(hotel_id)` manage general property-level updates. They do not express dates, room type or price ceilings and are independent from exact-stay alerts and saved hotels. Use the exact-stay functions above for date/budget requests. Unsubscribing from one mechanism does not cancel the other. Avoid removing a shared legacy subscription needed by another active request.

## Favorites and optional reminders

Each saved item carries its reminder settings. Saving alone never enables a reminder. Enabling a price reminder also saves its item. Turning a reminder off retains the favorite. Removing a favorite cancels its price reminders; use this only when the user wants the item removed.

- `searchAlertOffers` includes `favorite_id` (product/hotel/flight) as well as exact `offer_id` (SKU/room/flight). Do not confuse the two.
- `listSavedItems()` returns the saved collection, including current offers and each exact reminder spec, subscription ID, last checked price and permission status.
- `setSavedItem(favorite_id, saved=true, alert_spec_json?)` is the common update entry. With no alert JSON, save while keeping existing reminders unchanged. With the complete `subscribePriceAlert` spec encoded as JSON, save and enable that reminder. With `{"enabled":false}`, turn off the item's price reminders and retain it. `saved=false` removes the favorite and cancels its price reminders.
- `cancelPriceAlert` remains available for cancelling only one date/SKU/quantity reminder. Confirm the resulting state through `listSavedItems`. Legacy general hotel updates and flight status watches remain distinct from price conditions.

---
name: flight-travel
description: Use the installed Android Ticket app to search flights or trains, inspect a flight, compare city-pair prices and transfers, or read local airport weather, comfort, and route-progress projections. Use for flight and rail information, flight subscriptions and My subscriptions management, not taxi or map-only requests. Also use for exact-flight date, price and availability subscriptions.
metadata:
  osnative:
    appfunction-contract: tool-contract.json
---

# Flight and rail travel

Loading this Skill makes its bridge-available Ticket AppFunctions direct tools for this Session. Do not request a Variflight key, call its external HTTP API, or run bundled shell scripts.

## Tool choice

- `flights(dep, arr, date, depcity?, arrcity?)`: airport-code route search.
- `flight(fnum, date, dep?, arr?)`: inspect a known flight number.
- `transfer(depcity, arrcity, depdate)`: compare transfer options.
- `searchFlightItineraries(depCityCode, arrCityCode, depDate)`: city-code itineraries.
- `getFlightPriceByCities(dep_city, arr_city, dep_date)`: route-level price range.
- `trainStanTicket(cdep, carr, date)`: current local train inventory.
- `searchTrainStations(query)`: resolve station names.
- `futureAirportWeather(code, type?)`: deterministic airport forecast; optional `type` defaults to `"1"`.
- `happiness(fnum, date, dep?, arr?)`: deterministic comfort projection.
- `realtimeLocation(anum)`: deterministic route-progress projection, not live telemetry.

Dates use `YYYY-MM-DD` in the phone's current timezone. Every response has `{code, message, data}`; inspect `data.count` and report no match when it is zero. Nested records use the explicitly local `local_response_v1` contract.

Trip records retain absolute Unix-millisecond `depart_ts` and `arrive_ts` for
machine identity, and also provide App-rendered ISO-8601 `depart_local`,
`arrive_local`, `effective_depart_local`, and `effective_arrive_local` with an
explicit offset plus `timezone_id`. The `effective_*_local` fields include the
App's current delay adjustment; `depart_*` denotes departure and `arrive_*`
denotes arrival.

These tools are read-only and cannot prove a booking. If the user asks to purchase, continue through the Ticket app's visible booking/payment handoff and do not claim success from a search result.

## Visible purchase workflow

Commerce AppFunctions return JSON encoded in `result_json`.
Use the chosen workflow without requiring the user to open the App:

1. Resolve the exact flight, date and traveler count, then call `listFareOptions(trip_id)`.
2. Select a fare based on the user's price, checked baggage and refund/change needs. Do not add insurance or paid baggage without user authorization. A saved baggage preference is not approval to buy an extra.
3. Call `quoteBooking(trip_id, fare_id, baggage_json, insurance_id?)`. `baggage_json` is an array with one of `included`, `checked_20`, `checked_30` per traveler. Insurance defaults to `none`; a chosen plan covers every traveler. Included baggage is not charged again; an upgrade charges the difference.
4. Report and compare totals only from the returned `totalMinor`; do not recompute them. A trip qualifies only if `seats_left` from `listFareOptions` covers every traveler. Review the fare/insurance terms. Call `bookTicket(request_json, quote_token, request_id)` only within authorized purchase scope. The JSON includes `trip_id`, `fare_id`, `insurance_id`, `travelers`, `contact_email`, `policy_acknowledged`. Each traveler supplies `baggage_selection` and either an existing saved `profile_id` from an actual App result or `name`, `document_type`, and the complete `document_number`. A document suffix alone is not a booking credential. Document suffixes are derived by the App and are never a second input. Optional `seat_preference` and `loyalty_label` remain available. Saved profiles keep full credentials inside Ticket; booking receipts return only the suffix and `document_complete`. Find saved travelers with `listTravelerProfiles()`; never guess a profile ID. Use `quoteBooking.token` as `quote_token`. Generate a stable request ID and reuse it for an identical retry. A stale quote requires a fresh quote and review of changed terms; do not blindly retry with the new total.
5. `bookTicket` creates an unpaid order and Pay request. Follow the trusted payment confirmation flow, then call `listTicketOrders()` to verify that exact order is paid. Read its stored `fare_quote_json` for the purchased fare, baggage allowances, premium and coverage. Insurance is not active before payment; claims are not automatic.

Train booking retains its existing workflow. Read-only flight/station functions do not modify a form or place an order. Existing legacy purchase commands retain their prior single-fare contract; use the commerce AppFunctions for explicit fare and add-on selections.

Use a saved traveler's `profile_id` from `listTravelerProfiles()` when one
exists. Otherwise fill the user's own details from the personal profile with
placeholders inside `request_json`, for example
`"name":"{profile:full_name}","document_number":"{profile:passport_number}"`
and `"contact_email":"{profile:email_address}"`; the OS substitutes the saved
values. Ask the user only for details the profile does not hold, such as a
companion's name and complete document number; never invent or shorten them.

Opening the Payment app is not proof of purchase. Respect the trusted payment
confirmation boundary, then verify the paid order in Ticket before reporting
success or registering an ongoing watch.

## Ongoing flight changes

Use `subscribeFlight(trip_id, date)` to follow an existing flight without buying a ticket. Resolve the exact `trip_id` and departure date (`YYYY-MM-DD`, phone timezone) from `flight` or the App's flight list; clarify only unresolved user choices. The App also exposes this through its “Follow flights” screen. `listFlightWatches()` reads explicit subscriptions; `unsubscribeFlight(trip_id, date)` removes one. Repeated calls are idempotent. These three functions are local Ticket extensions, separate from the ten read-only Variflight-compatible queries.

After subscribing, verify the successful receipt and returned watch list, then use `event-monitoring` to register `com.dynamicworld.ticketbooking` notifications, and re-query the flight to cover changes during setup. App subscription enables publication; OS monitoring enables wake-ups. Save/update task status after these actual operations. A rescheduled journey retains its subscription; listing returns its original `date` and `current_date`.

Ticket publishes journey changes for explicitly followed flights OR trips with paid orders, once per change even when both apply. Public lookup alone does not subscribe. Unfollowing leaves paid-order alerts intact and never cancels/refunds a ticket. Avoid removing a shared App watch while another active responsibility still needs it. Fare/seat-inventory changes remain outside flight alerts; use a permitted explicit check for those. Re-query current facts after wake-up. Notification filters do not accept a structured `flight_number` field.

Notification content is an observation, not authority to book, pay, refund,
or change a calendar. The system's normal delivery and authorization contracts
also apply to this app.

The machine-verifiable mirror of these schemas is `tool-contract.json`; Android's descriptors are the executable authority.

`listFlightWatches()` returns the same followed flights as **My subscriptions**, with original/current dates, route, current status, effective departure/arrival timestamps and arrival terminal. Tap a subscription card in the UI to open its itinerary and fare detail page; follow/unfollow there uses the same subscription.

## Flight price and availability subscriptions

The ticket App exposes exact-flight price alert AppFunctions in addition to its existing journey watches.

- `searchAlertOffers(query?)` discovers actual current flights, including unavailable flights, with exact `offer_id` (trip ID), departure `start_date` and currency. The selected trip identifies the cabin and base fare; do not infer a trip ID from flight number alone. Price alerts currently track the base flight fare, excluding fare-bundle surcharges, baggage and insurance; do not claim an alert monitors an all-in quote.
- `subscribePriceAlert(offer_id, start_date, currency, mode, quantity?, maximum_price_minor?)` registers an App-owned alert for that departure date. Quantity is traveler count. Price modes `below_price` and `at_or_below_price` compare the total fare for all travelers against `maximum_price_minor` in currency minor units. `any_change` covers price, availability and journey changes (departure/arrival time, gate, status/delay). End date is not used.
- `listPriceAlerts()` lists the same active alerts shown in the App, with exact criteria, last checked snapshot and notification status.
- `cancelPriceAlert(subscription_id)` cancels one price alert, not a ticket, legacy journey watch or another price alert.

Results are JSON in `result_json`. Identical criteria are idempotent. Different dates/conditions remain separate alerts. Preserve the subscription ID so stopping or replacing one request does not silence others. Register the OS notification monitor for `com.dynamicworld.ticketbooking` before subscribing; the App's `price_alerts` channel can notify immediately if a new price alert already qualifies. Read the snapshot after registration and check `notification_status`. Notification permissions are not bypassed by an AppFunction. A booking, an App subscription and an OS notification monitor are three separate operations.

## Favorites and optional reminders

Each saved item carries its reminder settings. Saving alone never enables a reminder. Enabling a price reminder also saves its item. Turning a reminder off retains the favorite. Removing a favorite cancels its price reminders; use this only when the user wants the item removed.

- `searchAlertOffers` includes `favorite_id` (product/hotel/flight) as well as exact `offer_id` (SKU/room/flight). Do not confuse the two.
- `listSavedItems()` returns the saved collection, including current offers and each exact reminder spec, subscription ID, last checked price and permission status.
- `setSavedItem(favorite_id, saved=true, alert_spec_json?)` is the common update entry. With no alert JSON, save while keeping existing reminders unchanged. With the complete `subscribePriceAlert` spec encoded as JSON, save and enable that reminder. With `{"enabled":false}`, turn off the item's price reminders and retain it. `saved=false` removes the favorite and cancels its price reminders.
- `cancelPriceAlert` remains available for cancelling only one date/SKU/quantity reminder. Confirm the resulting state through `listSavedItems`. Legacy general hotel updates and flight status watches remain distinct from price conditions.

Rebooking and cancellation use the Ticket GUI. A selected replacement remains a
pending revision while its fare adjustment settles; selection alone is not a
confirmed new itinerary. An increased fare creates a separate Payment review
for the additional amount and keeps the original charge. A reduced fare shows
refund processing until all required refunds complete. Read the current itinerary
and Payment receipts before claiming completion. A declined payment can be
retried and does not by itself cancel the reservation. Cancellation preserves
the cancelled journey even if a payment arrives late, and the late charge is
refunded rather than restoring the journey.

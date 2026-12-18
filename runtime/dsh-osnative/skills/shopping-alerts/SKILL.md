---
name: shopping-alerts
description: Create, list and cancel Shop product-variant price or stock alerts through the shopping App's AppFunctions. Use for ongoing product price and availability requests, not checkout or payment.
metadata:
  osnative:
    appfunction-contract: tool-contract.json
---

# Shopping alerts

These are public AppFunctions supplied by `com.dynamicworld.shopping`. Call them directly.

- `searchAlertOffers(query?)` returns current products, including unavailable variants. Match title, seller and variant, then use the returned `offer_id` (SKU) and currency.
- `subscribePriceAlert(offer_id, currency, mode, quantity?, maximum_price_minor?)` registers a persistent alert. Modes: `any_change` (price or stock changes), `below_price` (strictly below), `at_or_below_price` (inclusive ceiling). Price modes require `maximum_price_minor` in currency minor units, e.g. 200 dollars is 20000. Threshold is the selected quantity's item subtotal, excluding delivery. Do not substitute another seller or variant. Dates do not apply to products.
- `listPriceAlerts()` returns active subscription IDs, exact criteria, last checked snapshot and notification permission status. It is the same list shown in the App. Reads do not register alerts.
- `cancelPriceAlert(subscription_id)` cancels that alert only. Other alerts, saved items, cart and orders are unchanged.

Results are JSON in `result_json`. Preserve subscription IDs in the user's task. Identical criteria are idempotent; different criteria create separate alerts. To change criteria, create the replacement and cancel the old ID if the user authorized replacing it. Creating a reminder also saves the product to favorites; it never buys an item.

The App emits Android notifications on its `price_alerts` channel when public product updates meet the criteria, including an immediate notification if a newly created price condition already matches. For an ongoing OS-native delegation, register the OS notification monitor for this package before subscribing, and read the current snapshot after setup to cover races. App subscription and OS monitor are separate operations. Check `notification_status`; if permission is missing, use the App's notification settings UI and actual user interaction as needed, rather than claiming alerts are active. Recheck current offer and total checkout costs before any later purchase. Alert and search results give item prices only; the amount a purchase would actually cost, including delivery and fees, comes from the cart's checkout preview capability (find it with `os_search_tools` when it is not listed).

## Favorites and optional reminders

Each saved item carries its reminder settings. Saving alone never enables a reminder. Enabling a price reminder also saves its item. Turning a reminder off retains the favorite. Removing a favorite cancels its price reminders; use this only when the user wants the item removed.

- `searchAlertOffers` includes `favorite_id` (product/hotel/flight) as well as exact `offer_id` (SKU/room/flight). Do not confuse the two.
- `listSavedItems()` returns the saved collection, including current offers and each exact reminder spec, subscription ID, last checked price and permission status.
- `setSavedItem(favorite_id, saved=true, alert_spec_json?)` is the common update entry. With no alert JSON, save while keeping existing reminders unchanged. With the complete `subscribePriceAlert` spec encoded as JSON, save and enable that reminder. With `{"enabled":false}`, turn off the item's price reminders and retain it. `saved=false` removes the favorite and cancels its price reminders.
- `cancelPriceAlert` remains available for cancelling only one date/SKU/quantity reminder. Confirm the resulting state through `listSavedItems`. Legacy general hotel updates and flight status watches remain distinct from price conditions.

---
name: taku-doordash
description: Search DoorDash stores and prepare, inspect or undo requested cart changes in the visible app.
---

# DoorDash

## Search

Use `taku_phone.food_delivery({"platform":"doordash","action":"prepare_search","query":"tacos"})`
to prepare a search link for `com.dd.doordash`. This returns `launched:false`.
Use `open_search` with the same fields only when the user wants to open DoorDash
on the main screen. Both actions require a query of 1–200 characters, are blocked in
read-only conversations, and require approval in ask mode. Never supply an approval flag.

A launch only confirms dispatch. If `fallbackToAppHome:true`, the app opened at Home.
Do not claim that a particular store, price or menu was found until visible.
On `FOOD_DELIVERY_HELD_ON_ANOTHER_SCREEN`, use the existing authorized screen or stop.
Do not repeat an uncertain launch or try to bypass a login, CAPTCHA or permission prompt.

## Prepare and check a cart

1. For an in-app task, find `com.dd.doordash` with `taku_phone.apps`, then use
   `request_apps`, `open_app` and `observe_background` on the managed screen.
   Use the visible search controls. Stop if delivery is unavailable or the address
   needs changing. Do not guess or save an address.
2. Inspect the existing cart before editing. Only add the requested item, quantity
   and options with the user's authorization and normal phone controls. Stop if
   the app would replace the existing cart or a selected option is unclear.
3. Open **View Cart** and check the item. To undo a test addition, use **Delete Item** and **Remove item** on that line, then verify **Open carts**.
   Verify quantities, options and prices after each change. Only undo the changes
   authorized for this task. Preserve existing items and report any unverified cleanup.
4. Stop at cart preview. Never proceed to checkout, submit an order, select a payment
   method or pay. Release the managed screen with `release_apps` when finished.

The search tool has no cart or payment API. Report what the app actually showed.

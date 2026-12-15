---
name: taku-doordash
description: Search DoorDash stores and prepare and inspect requested cart changes or undo an addition made by this task.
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
2. Before the first edit, record a cart snapshot with the store, any visible cart identifier
   and every line's item name, selected options and quantity. Record displayed prices as well. Keep
   the original snapshot and track the quantity changes this task verifies. Stop if a line
   or option is ambiguous or the app would replace the cart.
3. Before every add, decrement or delete, use `taku_phone.confirm_action` in every permission
   mode that allows cart edits. Show the store, operation (add or remove), exact item, options
   and quantity to change, including the resulting quantity. Wait for `decision:"confirm"`
   and `userProvided:true`. Changed details require a fresh confirmation.
4. After confirmation, re-read the cart immediately before each change. Compare it with the
   original snapshot plus the changes already verified in this task. If the cart, lines,
   options, quantities or displayed prices differ, stop and report what changed. If the
   snapshot cannot be verified, report the uncertainty and stop. Perform only the confirmed
   change, then verify the resulting quantities, options and prices before continuing.
5. To undo an item this task added, remove only the quantity added by this task. If the
   line already existed, decrement it back to its original quantity. If multiple decrements
   are needed, confirm, re-read and verify each one. Delete the entire line only if it was absent
   from the original snapshot and its current quantity consists entirely of this task's addition.
   On DoorDash, use **Delete Item** or **Remove item** only for a line this task
   created. Verify **Open carts** if the last item was removed.
6. Stop at cart preview. Never proceed to checkout, submit an order, select a payment
   method or pay. Release the managed screen with `release_apps` when finished.

The search tool has no cart or payment API. Report what the app actually showed.

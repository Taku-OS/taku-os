# OpenTable reconnect acceptance

Build the System Assistant and task broker with
`bash system/assistant/build.sh`, then use both components in a development
Taku OS build on a Pixel. Use a signed-in OpenTable test account and a
reservation the test owner is authorized to place at a venue with no deposit or
cancellation fee. Use English for the first run and record the Android,
Taku OS and OpenTable app versions. Keep the same OpenTable account on the
test phone throughout.

Record the dining watch ID before approving the booking. Read the booking
ledger and the Home Feed through the same on-device interfaces the Agent uses:

```sh
adb -s "$serial" shell 'content call --uri content://org.agentos.assistant.open-access --method dining/poll/state --arg "{}"'
adb -s "$serial" shell 'content call --uri content://org.agentos.agent.home-feed --method feed/list --arg "{}"'
```

## Accepted by OpenTable before the phone receives a receipt

1. Connect the test phone through a Wi-Fi access point you can cut off
   independently and disable cellular data on that phone. Start the normal
   dining flow, approve the test booking once, and let the checkout reach its
   final submission. Cut off the phone's connection after submission and before
   Taku reads a confirmation. Keep a second, independently connected device
   available to verify the outcome.
2. On the second device, verify from the test account or its confirmation email
   that OpenTable accepted exactly one reservation with the expected branch,
   date, local time and party size. On the test phone, record the original
   `openTableSubmission`, pending status and unchanged Feed. If the phone
   already stored a verified receipt, repeat the fault timing. If OpenTable
   never accepted the booking, this run exercises the negative case.
3. Restore Wi-Fi without opening OpenTable. On the first run, leave the original
   execution screen intact. Require automatic confirmation from its receipt
   after the prior task finishes and the broker is idle.
4. Repeat with a separate authorized test reservation. Before restoring
   Wi-Fi, let the original execution screen be reclaimed. Leave another app
   foregrounded and restore Wi-Fi. Require Taku to open OpenTable on a separate
   execution screen, find the record via Profile and Reservations, verify the
   detail and publish the Feed card. The foreground app must stay in place.
5. Compare the branch, local date and time, party size and card ID in the Feed
   with the watch and the independent OpenTable confirmation. Toggle the
   tested network again. There must still be one OpenTable reservation, one
   original submission record and one Feed card with the same ID. No checkout,
   change or cancel control may be invoked during recovery.

## Missing and unresolved results

- Repeat with a cutoff after the claim is saved and before OpenTable accepts
  the request. Two separate checks of a fully loaded current-account list with
  no exact match can produce `NOT_FOUND`. On an uncertain or incomplete view,
  keep the result unverified. Neither path creates
  a success card or opens checkout again.
- Temporarily make OpenTable unavailable or disconnect again during recovery.
  Verify bounded retries and the eventual `EXHAUSTED` or `EXPIRED` status.
  After a restart between attempts, the watch and claim should still exist.
  Verify the interface agrees with the user-facing status and there is no
  additional booking or card.
- Lock the phone before a due recovery. Verify that recovery delays the
  next lookup by 15 minutes or stops at expiry, without using an attempt.
  Repeat with the phone locking during a read. Unlock before the next
  scheduled lookup.
- While a background receipt read waits on OpenTable, use a separate poll
  to record a vote and open its booking form. The poll state and UI should
  advance while the receipt read is still pending.
- On a development emulator, introduce an unowned task onto the reserved
  recovery display. The broker must stop reading that display, release its
  own display generation, and allow the next lookup to launch a new one.
  An app on another display must keep its task.
- Check the booking list with another branch of the same restaurant, and with a
  different time or party size. The detail must be refused if its full date or
  other required evidence cannot be verified.

Keep sanitized timestamps, the watch ID, the error/status codes and the card ID.
Avoid saving sign-in screens or personal reservation information in the repo.

## OpenTable date formats

OpenTable 26.27.0 (build 2116293) can show only the weekday and time in both
the reservation list and the confirmed detail. In the verified Android build,
the detail formatter uses that form exclusively for reservations two to six
days ahead in the device's local calendar. Taku can resolve that weekday
against a stable device date, then verify the exact restaurant address, date,
time, and party size. An unrecognized build requires independent full-date
evidence. Recovery never opens the calendar, modification, or cancellation
actions.

## Local verification

The dining and native-routing host suites cover durable claims, fallback
selection, read-only navigation, receipt evidence, idempotent publication and
retry outcomes. Host regressions also cover lockscreen deferral, poll vote
progress while a recovery worker waits, and cleanup and reuse of the reserved
display after task contamination. The Assistant and broker builds succeeded. The broker's
Android API check reported zero missing references.

On an isolated Android 36 emulator, an OpenTable test fixture supplied a
confirmed reservation. Taku read a visible receipt directly after Wi-Fi
reconnection. With the original page missing, Wi-Fi reconnection
started Profile → Reservations → detail on an independent display while
Settings stayed foregrounded. Taku verified the detail and published one card.
Two more reconnections left the original claim and card ID unchanged. A
separate empty-list fixture stayed pending after the first read and closed as
`NOT_FOUND` after the second, with the original claim and no Feed card.

On a Pixel 9 running Android 17 (API 37, arm64) with real OpenTable 26.27.0,
the test used temporary Assistant and broker components. Reinstalling the
test Assistant while offline restored the existing pending claim and
registered its deferred Android job again. Restoring Wi-Fi then started the
job on its own. The background screen went from Search to Profile,
Reservations, and the confirmed detail. Taku verified the address, full date,
time, and party and published one Feed card. Another disconnect and reconnect
left the same claim and card ID in place. Restoring the original components
and connectivity settings preserved that card.

The real booking was confirmed when read back. Independent evidence of
server acceptance before the first reconnection remains unavailable. This
device test used component updates on the existing system image.

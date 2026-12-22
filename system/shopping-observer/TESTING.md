# Observer verification

Run `bash system/shopping-observer/test-host.sh` and `bash system/shopping-observer/build.sh` from the repository root. Scripts produce only ignored build/test artifacts and perform no device installation or model call. The production `main` SDK sources are the compile input; no older generated SDK JAR is used.

The LIVE suite, Pixel compatibility suite, and `bash system/proactivity/test-prompts.sh` are manual checks, not CI jobs.

Runtime checks must name an isolated emulator/device with `adb -s`. Installation, granting notification permission, enabling accessibility, and cloud generation are separate operations. A source build or a host fixture is not proof of a real TikTok/Lucy round trip.

## Local / emulator checks without a model call

1. Install the APK on the named isolated emulator. Read `status` while accessibility is disconnected: all three switches and command discovery remain available; no camera service exists.
2. Use `configure` to change each switch; open the UI and verify the same switch values. Change them back through UI and read the same flat values through `status`. Unknown keys or string booleans must reject the complete mutation.
3. Enable accessibility only on that isolated emulator. With observation disabled, `tryOn` returns `disabled`; with enabled observation and a non-TikTok foreground app, it returns a fixed `source_…` reason. Neither path produces a screenshot model request, admission, camera or RTC service.
4. Ordinary app calls must receive permission denied even after explicit `taku.control` and `taku.root` approval. Shell/self/platform-signed callers remain direct. Global LIVE state has no per-UID ownership model.
5. Invalid `redeem` calls, including from shell, must return only `invalid_admission` without revealing reference/prompt/ticket.

6. With all three switches on, upgrade a signed 39 or 40 installation in place to 41 with Proactivity 11. Confirm the new registration awaits approval and the old approval cannot publish. Before and after approval, check that the GUI and `status` both show `enabled` and `classification` on and `vision` off. With a simulated image model, verify that a visible card without a readable title causes no image request until an explicit opt-in. Repeat step 2. Grant and revoke each app's notifications separately in the isolated environment. Compare the setup page, `progressNotifications` and Proactivity `inspect`. Outside a room, `reminderState=not_connected` is normal.
7. On an isolated Android guest use a signed observer fixture with no capture handler to emit a synthetic garment event. Check that only Try on produces `accepted/choice/accept`. After the cooldown, Not now must produce `dismissed/choice/cancel`. A stock emulator tests Android callbacks only.

## UI-only device checks without a paid session

Use a separate test application with a local image and no capture, model client, camera, or handoff implementation. Publish the normal production choice and progress components through SystemUI. Put the local image in a separate foreground activity belonging to a different package so that SystemUI does not suppress the publisher's island. Never issue an actual `tryOn` or `retry` command for this review.

1. Compare the settings page before and after a same-signer update. Check DayNight, the three independent switches and the five setup rows. Use an isolated settings instance to check both disclosures without changing existing approvals. Decline, reopen, and verify no permission was enabled.
2. Check the actual compact label, expand, and tap the card body. The sample should remain visible. Only explicit buttons dispatch actions. Inspect `adb -s <device> shell cmd statusbar island state` for the available actions, primary action, and deadline.
3. Inject unclear and timed-out results. From Select outfit, press a point inside the image, cancel a dragged gesture, then release a valid tap and inspect the selected-top progress. During cleanup and during room verification check that no retry runs automatically. Retry should update the same notification. Verify Cancel and swiping the Close-only notification both remove the current state.
4. Report which screens used local callbacks and which ran in the installed app. Exclude unrelated notifications from shared evidence. A simulated result cannot establish real room continuity, ticket redemption, or a decoded camera frame.

## Named real LIVE integration (explicit cloud authorization required)

1. Before entering LIVE, authorize system AI usage, review the updated observer and allow both apps' notifications. Enable only the identification option under test. Text mode sends a readable product title. Image mode can send one screenshot before Try on if the title is missing. Check provider billing and reference retention with the participant. Then enter an unlocked clothing LIVE with a clear view of the presenter's top.
2. Entering the room may produce an opted-in recognition/reminder. It must not start a camera/RTC session. Verify the actual v2 card, not only a published receipt. The initial alert can collapse after five seconds and the capsule should reopen the choice until expiry (up to 60 seconds). Verify Not now first. Reenter after cooldown for acceptance. A legacy **Viewed** only opens confirmation.
3. Choose **Try on** once. Matching appears through main's notification/island path. At most three screenshots / one automatic localization occur within 20 seconds. Native's visible entry redeems a fresh one-use admission and starts the front-camera service only after successful redemption.
4. Switch presenter/package/window, open the keyboard, rotate, lock, or disable observation during each asynchronous boundary. Any stale image/model callback must be rejected; returning to the page must not revive that attempt.
5. Use unclear/multiple garments to reach Select outfit. Tap the same retained frozen preview or use API normalized coordinates; both invoke the same selection guards. A late completed localization can be retained briefly but cannot auto-open a native session. A fresh explicit Try on / Retry is required after expiry.
6. Cancel/close at every preparation stage and verify notification/picker disappear. After handoff verify a decoded cloud frame with the correct garment before counting success. Close the native window or use its `stop` API and verify the camera, RTC and remote generation session stop. Test manual initiation separately with automatic identification disabled.
   While Native is compact, floating or fullscreen, read Observer `status`: `phase=preview_active` must accompany the actual visible Native accessibility root. No new automatic offer may cover that preview. Close Native and verify ordinary observation resumes without resetting settings or waiting for an artificial global timer; switching to an unrelated Taku settings/Assistant window must not report a live preview.
7. Test admission replay, target UID/signing change, and exact TTL boundaries with an isolated instrumentation fixture, never by publishing private tickets/images to logs. Host tests already verify the pure one-use/identity/time policy.

On TikTok 48.2.4 test a room with and without the bottom pinned card. Confirm the complete header, close, audience and composer controls identify the room. A geometry-only card provides no readable product title. Verify `liveRoomVerified=true` before checking image classification. An invitation receipt alone does not establish visual presentation. Check the matching `cmd statusbar island state` entry and the actual expanded card, then the capsule, without issuing an expand or action command.

Repeat room detection in the verified `com.ss.android.ugc.aweme.detail.ui.DetailActivity` LIVE container with the gift widget showing a completed goal instead of a gift label. The full native room anchors must keep `liveRoomVerified=true` without repeated host reconnection as that widget rotates. A normal short video in the same Activity, a missing/hidden/ambiguous room anchor, another package or an unverified Activity alias must remain rejected. Retaining an existing invitation behind its trusted host must never authorize a screenshot: its exit still requires a fresh strong room/layout read.

When an integration supplies an existing host presentation session, repeat steps 3–6 through that host: Matching must not lose its session between reminder acceptance and the first update; Select outfit / Retry / Try on confirmation must appear as expanded needs-action cards without opening a notification. Keep an action card visible for more than five seconds and exercise its button once. Explicit retry must retain the original acceptance deadline, and cancellation, lock, handoff, expiry or service teardown must release the accepted reminder binding. Do not reuse an acceptance session from before an APK replacement.

Report source/host tests, emulator runtime, real TikTok/Lucy runtime, and full ROM/Soong checks separately, including any part not executed.

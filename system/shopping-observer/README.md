# TikTok LIVE outfit observer

Normal-UID Android accessibility app (`org.agentos.shopping`). It discovers supported TikTok LIVE rooms, optionally suggests a try-on, and prepares one immutable outfit reference after an explicit **Try on** action. `system/tryon` owns the visible camera window and the selected try-on model session.

This module is optional. All three observation switches default off. A LIVE visit never starts the camera or a model preview. Automatic title classification and image classification when a product title is unavailable require their separate switches, the configured system AI model/access, and a user grant in Taku Agent Settings → Proactivity → LIVE try-on. The global 60-second invitation and image recognition intervals survive reconnection.

Automatic screenshot recognition is attempted once per visit. Once the host acknowledges publishing an invitation, that visit cannot automatically show another. Product changes, a temporary unreadable window, and opening or closing the try-on preview preserve the visit. A confirmed exit followed by reentry or switching presenters starts a fresh visit, subject to the global intervals.

## Main integration

The observer publishes through the platform-signed `org.agentos.assistant.event-sources` provider under the private `live_tryon` source. The event bus is the sole grant authority; setup opens `taku-agent://proactive-events?source=live_tryon`. Existing legacy approval is not migrated. The source requires a fresh explicit grant, uses the same binding enable/disable and quiet hours as the Agent API, and enforces a durable global 60-second invitation cooldown. Quiet-hour invitations are skipped, never replayed after the LIVE moment has passed.

The observer owns the **Not now** / **Try on** Island v2 notification, including swipe-to-cancel, immutable one-shot callbacks and 60-second expiry. Before returning an acceptance receipt, the bus checks the live binding ID/revision, enable state, quiet hours and original expiry, then consumes the invitation token once. Only that explicit `choice` / `accept` receipt starts preparation. No model job is queued by the invitation. The existing settings Try on button and authenticated `tryOn` command remain explicit actions. Notifications for invitations and preparation both belong to **Live Try-On Suggestions**; the invitation channel is `live_outfit_choices`. App/channel-disabled checks gate classification, publication and acceptance. The connection polls authoritative state once per second off the main thread and cancels unfinished work when authorization changes or becomes unavailable. Neither APK variant requires TakuProactivity or a Surfaces lease.

The optional image classifier may send a screenshot **before** Try on when no title is readable, including rooms with a visible card. Upgrading from the older no-card policy keeps observation and title classification settings but leaves image classification off. Ask for consent to the expanded scope before enabling it in settings or sending `configure` with `vision=true`. Approving the observer alone leaves this switch off. XMax stores the uploaded outfit reference separately from the running video session. Stopping the session does not delete that object.

No old Proactivity ActionSpec, platform action-ticket authority, Surfaces remote-view host, SDK snapshot, or replacement platform service is included. The frozen-image outfit picker remains an app-owned accessibility overlay.

A system integration may install a `LiveFrameProgressHost.Factory` to use its existing host-issued presentation session instead of notifications. The accepted reminder connection stays bound across matching, selection and explicit retry until cancellation, handoff or the original 120-second acceptance deadline; retry never extends that binding. Working updates use the host's compact state, while selection, retry and confirmation cards use its expanded needs-action state so their buttons appear directly. Missing optional sessions retain the ordinary notification path.

After an explicit Try on receipt, the observer can wait up to four seconds for the invitation to detach, bounded by the invitation's original expiry. A fresh read of the same LIVE is still required before capture. The `accept_deadline` status and a short on-screen message report a timeout.

## Capture and handoff

- Validate the actual TikTok package, sole full-screen application window, LIVE markers, current presenter, and an unlocked interactive screen. Leaving the room, opening an incompatible window, rotation, or disabling observation invalidates unfinished work.
- Strong reads at screenshot boundaries use one fresh root for both page and layout. Passive content churn is coalesced for 700 ms; structural changes and expiry bypass that delay.
- Within one 20-second preparation attempt, capture at most three frames, score quality locally, and send one selected video ROI to system image AI. There is no automatic retry of the paid recognition call. Within the active attempt, a real user/API selection may authorize one additional localization on the retained frozen frame. After expiry, selection only stores the point and presents a new explicit Try on confirmation; it does not start another paid attempt.
- After validated localization, freeze the tight garment JPEG. For clothing worn by the presenter, also freeze a crop of the same frame that extends above the garment within the verified video region. Both JPEGs expire after 120 seconds. The native foreground entry must redeem a separate 30-second, one-use admission bound to the reference, request, source room/window, and target's installed UID/signing identity. Successful redemption supplies the garment read grant and, when a portrait exists, its sibling `portraitReferenceUri` and read grant to `org.taku.tryon`. A manually selected held garment retains its tight crop.
- The same notification covers sampling, matching, selection and retry. Its body never opens settings or confirms an action. A swipe during preparation uses the same Cancel callback across progress updates. A recovery notification uses Close. Collapsing the island leaves the attempt intact.
- Offer manual selection for ambiguous garments with a valid frozen frame. Show how to fix missing AI access or a missing app instead of suggesting a different garment. While the previous request finishes or the room is being verified, keep Close available. Recovery restores the choices and never retries automatically.
- A fresh selection enters `live_frame_checking_selection` and shows **Checking the LIVE room** with Cancel. Matching begins only after the observer verifies the original room during the active attempt. Retry takes a new frame unless a selection is retained. After expiry, the retained selection requires a new confirmation, even if a previous confirmation lost focus while checking the room. The original deadlines still apply. The API's availability flags describe command eligibility, independent of the buttons recommended by the current card.

Selectors currently cover `com.zhiliaoapp.musically` and `com.ss.android.ugc.trill`. TikTok UI changes can make a room unrecognizable; the app then fails closed with a fixed source reason. Short-video character replacement is outside this LIVE observer port.

LIVE parsing supports the original `.LivePlayActivity` container and the exact `com.ss.android.ugc.aweme.detail.ui.DetailActivity` container. Both still require the complete, unique native presenter/header/close/viewer/composer anchors with matching identity and positions; an Activity alone never verifies a room. The shared container check also applies when retaining an existing invitation behind its trusted system host. Rotating gift/goal text does not invalidate an otherwise verified room in either container.

While the actual Native try-on/cosplay preview is present, passive observation withdraws its offer and pauses automatic classification/reminders. Detection uses a bounded accessibility scan of the Native root's existing fixed description and package, including its trusted system host; it never reads preview text or calls another app's control API. `status.phase=preview_active` and the fixed window-read reason `try_on_preview` expose this state. The previous verified room/generation remains intact across preview presentation changes. Removing the preview resumes ordinary observation without a global cooldown. Strong screenshot/explicit-start source checks are unchanged.

## Agent / ADB API

`content://org.agentos.shopping.api` implements `ContentProvider.call`. Root, system, shell, self, and platform-signed callers are direct. Other apps are denied even with `taku.control` or `taku.root`: these are the user's global LIVE state and controls, not caller-owned resources. UI and Agent commands use the same Preferences and main-thread runtime handlers.

```sh
adb -s <isolated-device> shell content call --uri content://org.agentos.shopping.api --method status
adb -s <isolated-device> shell content call --uri content://org.agentos.shopping.api --method configure --extra enabled:b:true --extra classification:b:false --extra vision:b:false
adb -s <isolated-device> shell content call --uri content://org.agentos.shopping.api --method tryOn
adb -s <isolated-device> shell content call --uri content://org.agentos.shopping.api --method cancel
adb -s <isolated-device> shell content call --uri content://org.agentos.shopping.api --method retry
adb -s <isolated-device> shell content call --uri content://org.agentos.shopping.api --method select
adb -s <isolated-device> shell content call --uri content://org.agentos.shopping.api --method select --extra x:i:500 --extra y:i:500
```

| Method | Input | Result / behavior |
| --- | --- | --- |
| `status` | none | `ok`, `code`, `connected`, three flat boolean settings, supported commands. When connected, includes `visionAttemptedThisVisit` and `reminderShownThisVisit`, fixed `acceptanceStage` / `acceptanceCode`, phase/recognition code, busy/selection/retry/confirmation flags, counters and timing. No image, room text, prompt or admission. |
| `configure` | one or more actual boolean `enabled`, `classification`, `vision` | Validate all keys/types before a single settings commit. Readable even without a connected accessibility service. UI consent dialogs write through this same adapter. |
| `tryOn` | none | Explicit user-authorized capture/model/camera workflow. Requires enabled observation, connected accessibility, unlocked screen, verified current LIVE and no recognition in flight. It does not implicitly enable automatic classification switches. |
| `cancel` | none | Same cancel handler as notification/picker; cancels observer preparation/confirmation only. Stop a handed-off native camera using the native API. |
| `retry` | none | Same explicit retry as the failure notification. Reverify the same room and start a new bounded attempt; never automatically loops. |
| `select` | none, or integer `x` and `y` in 0..1000 | Open the same frozen-image picker, or select a normalized point in that retained frame using the same guarded handler. Requires a current retained frame, idle model and valid room. |

`cancel` only cancels preparation, retry state, or an open confirmation. With none active it returns `no_active_attempt` and leaves any invitation visible. `runtime_busy` means the command could not begin on the observer thread within three seconds. A command that began reports its actual result.

While accessibility is connected, `progressNotifications` reports `ready`, `notifications_disabled` or `channel_disabled` for the observer. With blocked controls the v2 automatic flow pauses at `needs_progress_notifications`. Manual preparation reports `acceptanceStage=progress_unavailable` and the reason in `acceptanceCode`.

`reminderState` describes the runtime connection, which is normally `not_connected` outside LIVE. In a verified room look for `connecting`, `ready`, `quiet_hours`, `cooldown`, `not_authorized`, `disconnected`, `notifications_disabled`, `channel_disabled` or `notification_unavailable`. The last three refer to **Live Try-On Suggestions**. Recheck after returning from settings. Publication records submission to Android, not visual confirmation of the island.

Common fixed codes include `service_not_connected`, `disabled`, `screen_locked`, `recognition_busy`, `use_retry_or_cancel`, `source_<fixed reason>`, `no_active_attempt`, `selection_unavailable`, `invalid_coordinates`, `invalid_setting`, and `settings_write_failed`. Unauthorized callers receive `SecurityException("permission_denied")`. Unknown commands/parameters are rejected. `status` remains readable and reports the three settings when accessibility is disconnected.

`redeem` is a separate native-only protocol, not an Agent control: exactly `requestId` and `admissionToken` in its Bundle, the actual Binder UID and signing identity must match the target bound at issue. A fresh read must verify the same TikTok package, window and presenter before the 30-second admission expires. The one-use redemption grants access to the immutable JPEGs and returns the reference and prompt to that target. Root/shell and unrelated apps cannot redeem it. The reference provider is not exported; only an exact temporary read grant can open a single JPEG. Neither provider offers directory search or writes.

## Build and validation

```sh
bash system/shopping-observer/test-host.sh
bash system/shopping-observer/build.sh
```

Host tests require JDK 17+. Host checks use a SHA-256-pinned Maven JSON test dependency in their own temporary directories. `TAKU_TEST_JSON_JAR` may supply the pinned dependency offline.

Both APK targets use `scripts/android-env.sh` (Android SDK 36 by default) and a local Kotlin JVM compiler. Set `TAKU_KOTLINC` to the path of `bin/kotlinc` if it is outside the locations checked by `scripts/kotlin-env.sh`. They compile the system AI client, shared try-on code and Taku design system from source, including fonts and day/night resources. The standalone APK is written to `out/TakuShoppingObserver.apk` under this module. For Pixel signing and output, see [Pixel compatibility](pixel-compat/README.md).

The standalone build creates an ignored development keystore, or accepts `TAKU_OBSERVER_KEYSTORE`, `TAKU_OBSERVER_KEY_ALIAS`, `TAKU_OBSERVER_STORE_PASS`, `TAKU_OBSERVER_KEY_PASS`. No signing material belongs in Git. Soong module `TakuShoppingObserver` uses the platform certificate with its own ordinary UID, so trusted system integrations can call its global controls. Ordinary callers are never promoted by an App Permission Center grant.

Host coverage includes LIVE structural parsing, room/window continuity, deadlines, bounded capture, local frame quality and ROI transforms, manual selection, 700 ms read throttling and exact-root layout snapshots, durable cost/history limits, shared UI/Agent settings validation, and target-bound admission replay/TTL/concurrency. Host tests do not emulate a camera or call cloud AI. APK compilation is separate from a full Soong/ROM build.

On a Pixel `userdebug` or `eng` product, `TAKU_PREINSTALL_LIVE_TRYON=true` opts in to Taku Shopping Observer and Taku Try-On. Prepare the pinned native dependencies with `python3 system/tryon/app/prepare-native-deps.py --download --soong` before building the image. Enable accessibility and grant LIVE try-on in Taku Agent Proactivity settings. Check the image classification consent described above after an upgrade.

See [TESTING.md](TESTING.md) for isolated runtime scenarios. Never install or enable this service on an unspecified personal device as part of a build/test script.

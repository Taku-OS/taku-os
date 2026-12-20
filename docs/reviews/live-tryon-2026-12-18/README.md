# TikTok LIVE automatic invitation on Pixel 9, 2026-12-18

Tested the in-place updates from `01b17e243` and `d35a4e77a` on TakuOS 1.4.4 userdebug (Android 17), TikTok 48.2.4, Proactivity 11, Pixel Observer 41 and the installed Try-On 119. The ROM and Try-On were unchanged. The participant authorized cloud image recognition and paid generation, tapped Try on personally and confirmed the returned outfit matched the presenter's top.

This device run predates the consent migration. The [isolated Android upgrade test](#isolated-android-upgrade-test) below covers the new permission and notification failure behavior.

## Reproduction and observations

1. With Observer 40, two real apparel search results opened TikTok LivePlayActivity. Both stayed idle with zero image requests. The new native header, close, audience and composer IDs differed from the 48.0.4 layout. The 48.2.4 fixture failed before the change. With the new mapping the window suite passed 206 assertions, including rejection of mixed layouts. The LIVE and Pixel suites, both observer builds, structure and raw-interface checks passed.
2. Replaced Observer 40 with the same-signer 41 and confirmed the update. Registration showed approved and enabled with active revision 41, pending revision 0. Accessibility reconnected, and the observation, classification and vision switches remained enabled. Both apps retained notification access and SystemUI custom island eligibility.
3. Reopened the LIVE results from the same clothing search. The observer verified each room in about three seconds. Neither exposed a usable product title. Two pre-click image requests completed. The first visit produced no invitation. The available diagnostics do not separate a negative classification from malformed model output. The second produced one automatic invitation after the global recognition interval.
4. Without a manual try-on, synthetic event or expand command, SystemUI reported an active, selected, non-stale custom v2 activity from Proactivity with alert enabled, a 60-second timeout, cancel and accept actions and no fallback. Its matching expanded card reported nativeReady with a measured size of 1038 × 513 pixels. This ROM omits the optional presentation.surface field.
5. After the participant tapped Try on, observer counters showed one acceptance, three sampled frames, one localization, one reference capture and one handoff. The observer paused at preview_active. Native diagnostics reported XMax Global shopping mode, a supplied reference, a decoded remote stream at 960 × 1280 and 247 returned frames. The participant verified the visual result directly.
6. The 60-second limit ended the session. Native diagnostics reported session_limit, closed, restoreConfirmed=true and cloudCleanupConfirmed=true. Status showed active=false and cleanupPending=false. The camera service had no active clients and the try-on foreground service was absent. Observation resumed without a second invitation on that visit.

This run covered the image-based automatic path and timeout. The product-title path, independent manual start and manual close require separate device tests. Session cleanup does not establish deletion of the uploaded garment reference. This record contains no LIVE images, camera media, credentials, participant identifiers or room identifiers.

## Isolated Android upgrade test

On 2026-12-20, a fresh Android 16 API 36 arm64-v8a userdebug emulator (BE2A.250530.026.D1) ran Proactivity 11. Observer 39 built from `69b1e81ee` and Observer 41 with the review fixes used the same development signer. APK SHA-256 prefixes were `17ca462b510f` and `552e4749dba4`, respectively. Installed 41 with `adb install -r` without clearing app data. Accessibility was connected throughout the room checks.

An offline fixture reproduced the 48.2.4 room anchors from `WindowSnapshotReadTest.tiktok4824Room` with a visible `kkz` card at (0, 1967)–(1048, 2213) and no readable title. A local provider counted image requests, returned a negative garment decision and stored only counts. No external model, real TikTok stream, camera or paid session was used. The provider count survives leaving the room, unlike the observer's per-visit counter.

| Step | Observed result | Cumulative image requests |
| --- | --- | --- |
| Enable all three settings on 39 and approve its registration | UI and `status` both reported all three on | 0 |
| Upgrade to 41, open the fixture for 12 seconds | Observation and classification stayed on, vision was off in the UI and `status`. Proactivity displayed Update awaiting confirmation for 41. The verified room reported `pending_approval`. | 0 |
| Confirm the update and return to the same fixture for 14 seconds | UI and `status` retained on/on/off. The verified room reported `ready`, zero captures and zero image requests. | 0 |
| Turn on image recognition in the GUI and tap Allow | `status` showed vision on. In the verified room the observer reported one capture and one image request. | 1 |
| Turn it off in the GUI | `status` showed vision off | 1 |
| Set off/off/on with `configure`, switch to on/on/off in the GUI, then toggle vision on and off with `configure` | UI and provider agreed in both directions. Reentering the verified room for 73 seconds after revocation produced no further requests. | 1 |

In separate permission checks, revoking Proactivity notifications produced `reminderState=notifications_disabled` and the setup page directed the user to Proactivity settings. Restoring permission restored `ready`. Revoking Observer notifications produced `progressNotifications=notifications_disabled`. With vision opted in and the prior cooldown elapsed, a manual `tryOn` returned `start_unavailable` with no capture. Restoring notification permission without leaving the room or changing preferences yielded a new automatic image request at the five-second check, well before the 60-second offer expiry. Vision was turned off again. The legacy Viewed cancellation path was tested separately on the host.

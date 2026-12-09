# Foreground Mobile Use

Draft implementation based on main `431ff241`. The Assistant/broker, Agent UI and
pinned framework changes must ship together. The matching Taku emulator image and
five device acceptance groups have not been verified yet; host results are not
device evidence. Live integration is outside this change.

## Which screen (decided 2026-12-08)

- The user asks to open, show or use an App for them ("open Xiaohongshu",
  "open X on my phone"): main screen 0. That request is the explicit
  main-screen request; `foreground_start` takes `explicit:true` without the user
  having to say "main screen". Flow: `foreground_observe` → `foreground_start` →
  `open_foreground_app` / `foreground_act`.
- The Agent operates Apps itself to reach a goal (lookups, price comparison,
  editing, background collection, scheduled or multi-step work): background
  BScreen via `request_apps` → `open_app`.
- A screen the user names wins. `APP_ON_BACKGROUND_DISPLAY` from a main-screen
  open means the App is still on a background screen: `release_apps` it if this
  conversation holds it and open again, otherwise tell the user.
- The rule lives in the `execution` harness module and the `taku_phone` tool
  descriptions; `tests/foreground-routing.test.py` keeps them aligned.
  `APP_ON_BACKGROUND_DISPLAY` is not released automatically.

## Runtime boundaries

- `ForegroundControl` is the single dispatcher for native `taku_phone` tools and
  `open-access` `foreground/{observe,act,start,stop,status,audit}`. Binder identity
  is captured before clearing it. Only the system provider can attest that UID
  to the broker. Ordinary apps have no grant path, even with `taku.root`.
- `ForegroundSession` binds an owner, foreground window, user, dimensions,
  rotation, physical-key/focus epochs and a short-lived, single-use frame.
  Images and redacted accessibility trees must agree across observation and
  again before the first input. Stop advances an atomic epoch without waiting
  for an accessibility or input lock. Each subsequent gesture event checks it.
- The pinned framework adds `cmd window taku-foreground state|capture`.
  WindowManager supplies keyguard, display, foreground UID/window, secure-layer
  and focus facts. InputManagerService counts non-injected key downs. Capture
  targets the App surface, excludes sibling Taku overlays, and asks SurfaceFlinger
  to fail on secure/protected content. The result is rechecked before returning.
  No dumpsys heuristic, black-pixel inference or unrestricted capture fallback.
- Input uses the three-argument `InputManagerGlobal.injectInputEvent` with the
  observed App UID. System UIDs and Taku's overlay UID are not injectable targets.
  Unicode entry acts on the observed focused, non-sensitive editor. The App
  catalog and workspace policy still control launches; background-display tasks
  cannot be stolen by foreground open/switch.
- `BrokerUiAutomation` owns one long-lived connection, connected with
  `FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES`. Background Unicode input, Chrome
  address reads, foreground draft preparation and Uber reads now share it instead
  of spawning independent accessibility clients. `AUTOMATION_LOCK` serializes
  those clients and foreground tree/input access. No BScreen display-0 lease is
  fabricated.
- `WorkingGlowOverlay` increases shader intensity while controlling. A separate
  touchable Take Over window is acknowledged before control starts. It expires
  after 6 s without a broker heartbeat (each heartbeat forks `content call`,
  about 1.2 s on Pixel 9); a heartbeat cannot recreate a dismissed control.
  Ordinary pointer touches do not revoke ownership. A user Stop/Take Over prevents
  the same Agent turn from restarting control. Physical keys, foreground
  changes, lock, explicit Stop, Take Over and turn/policy cancellation do.
  Heartbeat expiry (`HEARTBEAT_LOST`) and overlay transport failures only stop
  the session: the turn may observe and start again. The audit records
  `TAKEN_OVER`, `STOPPED` or `HEARTBEAT_LOST` for each stop.
  All broker calls to the overlay (`foreground/overlay`: start, heartbeats,
  hides) are serialized by `ForegroundOverlayGate`, and idle cleanup never hides
  an overlay whose start has not finished `SESSION.start()`. When the broker
  hides its own controls the overlay reports `OVERLAY_HIDDEN`, which never
  revokes the turn.

Foreground changes, including Agent navigation, end ownership conservatively.
The next destination needs a new observation and explicit start. This avoids
silently adopting an arbitrary newly focused App. A frame is bound to the WMS
state (window, activity, UID, user, size, rotation, key/focus epochs, lock/secure)
and the accessibility tree, read once before and once after the screenshot; both
reads must be identical. Pixel-only motion (caret, spinner, thinking animation,
video) therefore no longer invalidates observe or the pre-dispatch re-check, while
any tree change (node, bounds, text, flags) still returns `FRAME_CHANGED`. Pages
with no usable tree (no matching root, or only the root node) stay bound to exact
screenshot bytes. Trade-off: on pages with a real tree, a pixel-only change that
the tree does not describe (e.g. a canvas redraw) is no longer caught; pay/send/
delete actions still need a confirmation card.
Framework checks and Binder input dispatch are separate operations, so this PR
must not be described as proving atomic lock/secure/input behavior. Race handling
and target-UID rejection require the device acceptance below.

## Confirmation, settings and audit

Ordinary navigation, scrolling and editing follow the user's explicit request
directly. In-app actions declare their `effect`; payment/send/delete require the
existing native `confirm_action` card with actual business details. Observed
pay/send/delete labels and resource IDs independently escalate a target, so a
caller cannot downgrade a known control by declaring navigation. Generic GUI
semantics are not provable from pixels: image-only buttons and swipe-to-delete
still depend on the Agent correctly declaring their effect. This is an Agent
contract plus known-control checks, not universal transaction detection. Ask mode
also gates ordinary actions and navigation. The card
binds exact arguments and App content; only the actual validated card response
creates a single-use five-minute receipt. Control pauses for the card and the
caller must observe/start again before consuming the receipt. No model-supplied
approval Boolean is accepted. Standalone shell callers need an active Agent
thread/turn for consequential confirmation; ordinary interactions and read-only
inspection remain available directly.

System AI → Foreground control and content access share the same persistent
exclusion list and revision check. Defaults include banking, payments, password
managers and Android security/permission settings. Users can remove entries; lock
and secure protection remain mandatory. V1 is limited to Android user 0.

The seven-day journal explicitly allows only time, caller, thread, action,
package/activity, node summary, outcome and screenshot hash. No screenshot,
typed text or UI text is written to the journal. An ATTEMPTED entry precedes
mutation; an uncertain dispatch is not recorded as a verified UI result.

The preinstalled `taku-open-access/SKILL.md` documents commands and failures.
The default list is an explicit, editable package list, not a classifier for every
bank worldwide. Taiwanese package identities were checked against the publishers’
Play listings: [CTBC](https://play.google.com/store/apps/details?id=com.chinatrust.mobilebank),
[E.SUN](https://play.google.com/store/apps/details?id=com.esunbank),
[Cathay](https://play.google.com/store/apps/details?id=com.cathaybk.mymobibank.android),
[Fubon](https://play.google.com/store/apps/details?id=com.fubon.aibank) and
[Mega](https://play.google.com/store/apps/details?id=tw.com.megabank.mobilebank.pre).

## Verification

Host commands:

```sh
bash system/assistant/test-foreground-host.sh
bash system/assistant/test-main-screen-admission-host.sh
python3 tests/foreground-patch.test.py
bash system/assistant/test-phone-draft-host.sh
bash system/assistant/test-dedicated-screens-host.sh
bash system/assistant/test-confirmation-host.sh
bash system/assistant/test-agent-gateway-host.sh
bash system/assistant/test-ride-review-host.sh
bash system/assistant/build.sh
cd system/agent-app && npm run typecheck && npm run lint && npm run build:android
```

`MainScreenAdmission` is the earlier pure admission model, kept as a regression
specification. The production state machine is `ForegroundSession`; neither
host suite is evidence of platform keyguard, UiAutomation or InputDispatcher
behavior. Framework source application receipts explicitly leave framework-build
and device-verification flags false.

The legacy `PhoneTextInputAcceptanceProbe` and `PhoneDraftHandoffAcceptanceProbe`
are standalone fixtures. They reserve the broker socket and refuse to run while
the broker owns it, so a test cannot create a competing UiAutomation connection.
On a running Taku image, exercise these clients through the actual native tools;
do not stop the broker to claim a shared-connection or Memory regression pass.

Use a new isolated Taku AVD with hardware GPU and an explicit serial, matching
framework pin, component input SHA and image hashes. Never modify Pixel or
another task's AVD. Record actual results for all five groups before independent
review:

| Group | Required device evidence |
| --- | --- |
| Navigation | Home, catalog launch, recent tasks, switch and Back; actual display/task; reject stealing BScreen tasks |
| Observe/input | PNG + tree + frame; tap, Unicode type, continuous swipe; stale/replayed/expired frame and changed confirmation rejection |
| Takeover | Enhanced glow, visible Take Over; ordinary touches preserve ownership; explicit click/key/lock/manual switch/Stop revoke; target UID cannot hit Taku button |
| Protection | readOnly/Ask/full; real ordinary UID denial despite granted root; secure window and locked keyguard tree/input refusal; defaults and removed exclusions; no raw audit images/text; seven-day cleanup |
| BScreen regression | Existing screen leases, text/browser/draft/Uber clients, simultaneous displays, one UiAutomation connection and Memory service remains bound |

The physical-key hook and secure capture patch must be built and exercised on the
candidate image. The stock P0a probe results do not substitute for this step.

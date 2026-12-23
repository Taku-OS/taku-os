# Native AI try-on

`TakuTryOn` is a native Android app (`org.taku.tryon`, ordinary app UID). It owns the front-camera preview, bounded reference decoding, Lucy or XMax video transport, and a floating/full-screen result. The app exposes separate, permission-checked handoffs for confirmed screen outfits, interactive character requests and LIVE preview. Those handoffs are used by optional callers; installing this app alone does not add a Home gesture or automatic LIVE observation. There is no bundled model account, credential, browser relay or demo-success mode.

Selecting a reference, editing a draft, saving a model, or reading the API never starts a model. Each explicit start/retry opens at most one cloud session, for at most 60 seconds. There is no automatic paid retry. Provider billing may apply. Screen-off, stop, service destruction, timeout, camera failure, and provider failure stop the camera and transport. A new attempt waits for camera `onClosed`, preparation cancellation and the transport cleanup callback. Unconfirmed cleanup blocks another attempt; `status.cleanupPending` and `diagnostics` expose that condition. Lucy's callback confirms local RTC/signaling closure, not a server-side session-release or billing receipt; a provider can still reject a new session while releasing its previous one.

When XMax cleanup remains unconfirmed after three quick attempts, the same
cleanup continues with delays of 30 seconds up to five minutes. The camera stays
off and the runtime waits for provider confirmation. The settings page's **Stop**
button or the Agent `stop` call can bring forward a scheduled retry. The wait is
bounded: five minutes after the first unconfirmed result the runtime allows a new
attempt again (`status.cleanupPending` returns to `false`). The retries continue,
and `diagnostics` keeps `cloudCleanupConfirmed:false` until the provider confirms.

Only a decoded cloud frame changes Preparing to Live. For screen outfits, Taku Agent publishes the waiting capsule and Try-On publishes the minimized preview’s countdown. The camera notification keeps its Stop action throughout. An unsupported or disabled island falls back to local controls. Editor, LIVE and character previews keep their existing hosts and result notifications.

`ShoppingPreviewHost` transports the existing camera/video tree. An integration can register an explicit `Factory` before creating a preview. Otherwise, devices retaining the platform-signed `org.agentos.assistant/org.agentos.surfaces.IslandViewHostService` and granting `org.agentos.surfaces.permission.HOST_ISLAND_VIEW` use the original system-owned SurfaceControlViewHost transport. This restores the capsule's input above the status bar. The module bundles only its permission-checked client; it does not add a privileged host service or a shared UID. The application-overlay fallback places its capsule below the status bar so the restore and stop actions can receive touches. Host attachment is asynchronous, has a five-second deadline and gates camera start on the actual attached root. Capture/layout updates also reach pending attachment; a late callback cannot restart a closing camera.

A host failure uses the existing failed-state/error-card path after camera closure, never the user-stop path. `status.code` and `diagnostics.failureCode` preserve the fixed codes `system_island_timeout`, `system_island_unavailable`, `system_island_disconnected`, `system_island_binding_died`, `system_island_bind_failed`, `system_island_layout_failed`, `system_island_error`, `system_island_invalid_display`, `system_island_missing_surface`, `system_island_attach_failed`, and `system_island_connection_lost`. An unrecognized integration response becomes `preview_host_failed`; raw host text is never published. The error does not start or retry a model, and late failure/ready callbacks after close are ignored.

After the character confirmation's Try on, a movable small window shows the actual front camera while the connection starts. Camera/Connecting labels remain until a returned frame is decoded; only then can it show Character/Live. The character result stays small until the user or API explicitly chooses full screen. Its toolbar sits outside the video; the video and empty grip area both support dragging. Position is clamped to the display safe area and retained across compact/fullscreen transitions. For a screen outfit requested through the main Agent, the first decoded frame opens a floating preview. Editor outfits and TikTok LIVE invitations retain their automatic full-screen reveal.

## Build and offline tests

From repository root, with JDK 17+:

```sh
bash system/tryon/test-host.sh
# Manual UI matrices and transport diagnostics
bash system/tryon/test-host.sh --extended
```

The extended host suite checks all 512 combinations of preview prerequisites and session flags, including
stop and retry availability, and verifies that unknown errors never echo service responses.
It also covers the API argument and credential-write gates, credential pipes, manifest and source
boundaries, and the system preview host and its failure path with deterministic Android doubles.
Editor checks cover Stop during incoming frames, late taps after closure and stale start or retry
requests. Preview host tests verify that frame counters keep advancing without redrawing unchanged
controls and that a stopped session reports a closed presentation. The same fixture checks
first-result behavior for screen, LIVE, editor and character requests, explicit retry,
manual fullscreen, minimize, restore and close. Video tests cover the I420
sample conversion, plane strides and the provider-specific units in the diagnostics dialog.
The layout suite checks 9,600 combinations of screen size, density, display cutout, window size,
position, mode and presentation. These offline checks do not exercise camera frames, RTC transport
or a live model session. The observed Lucy/fal `INTERNAL_ERROR` during initialization remains unresolved.

The standalone APK needs the Android SDK, build tools and Kotlin JVM compiler. The environment
scripts `scripts/android-env.sh` and `scripts/kotlin-env.sh` locate them. With Kotlin 2.3.20,
export `TAKU_BUILD_TOOLS=37.0.0` to use a D8 version that supports its metadata.

```sh
python3 system/tryon/app/prepare-native-deps.py --download
bash system/tryon/app/build.sh
```

Native dependency preparation is the only dependency download step. SHA-256 and size are pinned in `app/dependencies.lock.json`; subsequent native dependency use is offline. The default signer helper may fetch missing, hash-pinned public AOSP development test material, exactly as Home's build does; cached signing material is verified before reuse. Default dependencies and outputs are in ignored repository `out/`. `TAKU_TRYON_NATIVE_DEPS` may select another verified cache. Standalone builds use `scripts/aosp-test-keys.py` and the shared public development `out/development-signing/platform.pk8`/`platform.x509.pem`, matching Home while retaining an ordinary app UID. `TAKU_TRYON_KEYSTORE`, `TAKU_TRYON_KEY_ALIAS` and `TAKU_TRYON_KEYSTORE_PASS_SPEC` can explicitly select an existing keystore, including the approved Pixel compatibility signer. Generated signers, archives, APKs and JARs are not source contributions. No build command installs to a phone or starts a model.

Native dependencies and the RTC host-test JSON dependency share the verified downloader. Transient download errors (including HTTP 429 and 503) are retried up to six total attempts, with 2–32 second backoff and Retry-After honoured up to 60 seconds; interrupted temporary files are removed before retrying. Size or checksum mismatches fail immediately, and offline preparation never starts a download.

For a Soong source build, set `TAKU_PREINSTALL_TRYON=true` in the product before inheriting the Taku product and prepare the same verified archives in ignored module downloads:

```sh
python3 system/tryon/app/prepare-native-deps.py --download --soong
```

`Android.bp` statically links the pinned WebRTC, Java-WebSocket/SLF4J, and Agora AARs. The product flag enables the app and its binary dependencies in Soong and adds the app to the debug image. The shared Java contracts remain available in a source-only build. The built-in app uses the platform certificate with an ordinary UID. The versioned character handoff contract is shared with Home, and application permission and notification helpers remain app-owned.

Both builds use `system/design-system` for Android components, icons, bundled fonts and day/night
resources. Soong links `taku-design-system` and the standalone builder compiles the same Kotlin
sources and resources. Standalone APKs include the font and Kotlin notices alongside the verified
dependency receipt and the third-party notices from `app/third-party/`.

## GUI and Agent API

Choose Outfit or Character, add a photo and optionally describe the look. Each mode keeps its
own provider and XMax region. The primary button shows the next missing prerequisite. Granting
a permission or saving a key returns to the editor and never starts the preview. The overflow
menu links to model settings, voice requests and diagnostics. The editor supports both system
appearances, including its picker sheets, key dialogs and error feedback.

The GUI and API check the overlay permission of Taku Try-On itself, even for privileged callers.
During a preview, the floating toolbar stays above the video. Hold the video or the full-screen
comparison button to see local camera frames, then release to return to the result. The comparison
path does not open a second camera or store frames on disk.

Video diagnostics shows XMax upload and decoder rates from the Agora callback. These rates do
not count frames drawn to the screen. The local pipeline still admits only one frame at a time.
For standard, even-sized returns it packs the I420 planes for JPEG encoding directly and preserves
the existing rotation and byte limits. Other sizes use the bitmap path for scaling and odd edges.

Open the native editor and inspect its state with the following commands.

```sh
adb shell am start -n org.taku.tryon/.realtime.TryOnActivity
adb shell content call --uri content://org.taku.tryon.api --method describe
adb shell content call --uri content://org.taku.tryon.api --method status
```

Root, system, shell, self, and platform-signed callers have direct access. Other app UIDs are checked against the central App Permission Center (`taku.control`), with failure closed. There is no separate API state or alternate validation. The UI's persisted draft, model choices, permission metadata, session state, and credential-configured metadata are readable through `status`; credentials and invocation tickets are never returned. `query` returns the same status JSON in one `json` column.

`call` returns a Bundle with `ok:boolean` and a fixed `code:string`. `status` adds `json`, schema `taku.tryon.v1`, containing `referenceImport`, `draft`, `outfit`, `character`, `foreground`, `cameraPermission`, `overlayPermission`, `lucyKeyConfigured`, `xmaxKeyConfigured`, `mattingKeyConfigured`, `state`, `detail`, `code`, `active`, `cleanupPending`, `remainingSeconds`, `sourceFrames`, `returnedFrames`, `presentation`, and `position`. `position` reads the current GUI window on its main thread: `x`, `y`, `width`, `height` are display pixels and `canMove` reports current move eligibility. With no available window, or an unavailable main-thread read, it contains only `canMove:false`; missing bounds are not guessed from a previous frame. GUI dragging is reflected on the next status read. `diagnostics` adds the bounded, sanitized last-attempt JSON (fixed stages, HTTP status, WebRTC/Agora media and cleanup evidence; no keys, tokens, reference pixels, URLs, prompts or raw exceptions). Invalid types, unknown fields, malformed JSON, mixed non-empty extras plus `arg`, or an `arg` on a no-argument method produce `invalid_arguments` before mutation. `configure`, `draft`, `start`, `clearCredential`, and `move` also accept their fields as a strict JSON object in `arg` (32 KiB UTF-8 maximum). Values are strings except integer `referenceExpires` (stored as Long) and `move` coordinates (signed 32-bit range); duplicates, nested values, booleans, nulls, floating point and numeric coercion are rejected. Both carriers use the same Controller validation.

| Method | Extras and result |
| --- | --- |
| `configure` | Optional `mode:string` (`outfit` default or `character`), `provider:string` (`lucy`/`xmax`), `region:string` (`global`/`china`). Missing provider/region retains saved values. Returns status. Writes are blocked while an attempt/cleanup owns resources. |
| `draft` | No extras reads the persisted draft. Optional string `mode`, `referenceUri` (`content://`, empty clears), `prompt` (max 2000), and long `referenceExpires` (elapsed-realtime deadline, 0 means a user-picked persistent URI). Returns the same draft fields plus a revision. The UI uses the same method. No image read/network request occurs. |
| `start` | Same fields as draft, with missing values taken from the saved draft. Requires a non-empty readable `content://` reference. Uses the mode's current saved configuration. The camera permission, overlay permission, visible Activity, reference expiry, key-configured state and exclusive resource ownership are validated before launch. |
| `retry` | No extras. A screen outfit returns `confirmation_required`. For other requests this reuses the previous explicit reference/prompt, revalidates expiry/permissions, and uses current saved model settings. If the previous imported image has been replaced, returns `reference_changed`. Requires the visible Activity. Never retries automatically. |
| `stop` | No extras. Stops active attempt; idempotent when already stopped. |
| `minimize`, `expand`, `fullscreen` | No extras. Same window handlers used by GUI controls and gestures. Returns `ok:false` when no active host exists. |
| `move` | Required integer `x`, `y`: absolute top-left of the floating window in display pixels. JSON integers or integer/long extras within signed 32-bit range are accepted. Uses the GUI's same safe-area clamping; read `status.position` for actual bounds. Only an attached, movable preview accepts it; compact/fullscreen, capture-hidden, moving or closing windows return `presentation_unavailable`. Does not expand a window, start a camera/model, or alter the session. |
| `clearCredential` | Required string `provider` (`lucy`/`xmax`/`matting`). Uses the same encrypted store as the UI. |
| `describe`, `status`, `diagnostics` | No extras; read only. |

Examples below run inside the device shell (`adb shell` first, or directly from the on-device Agent). Configuration and draft operations do not contact a model. Use JSON `--arg` for content URIs: Android 36's `content --extra` splits every colon in a binding, so shell quoting cannot make a `content://` value valid there.

```sh
content call --uri content://org.taku.tryon.api --method configure --arg '{"mode":"outfit","provider":"lucy","region":"global"}'
content call --uri content://org.taku.tryon.api --method configure --arg '{"mode":"character","provider":"xmax","region":"china"}'
content call --uri content://org.taku.tryon.api --method draft --arg '{"mode":"character","referenceUri":"content://org.taku.tryon.api/reference/current","prompt":"robot","referenceExpires":0}'
content call --uri content://org.taku.tryon.api --method move --arg '{"x":24,"y":360}'
# Explicit billed operation, only after camera/overlay permission and visible UI:
content call --uri content://org.taku.tryon.api --method start
content call --uri content://org.taku.tryon.api --method stop
```

An Agent can import the current screen through a bounded content pipe (no global storage grant is needed):

```sh
adb shell 'screencap -p | content write --uri content://org.taku.tryon.api/reference/current'
adb shell content call --uri content://org.taku.tryon.api --method status
```

`referenceImport.state` is `writing`, `ready`, or `failed`; wait for `ready` and a new `revision` before explicit `start`. This asynchronous pipe never implies a successful import merely because `content write` returned. Inputs are limited to 4 MiB, JPG/PNG/WebP and 32 million decoded pixels; decoding is sampled and the normalized JPEG replaces the private file atomically. Malformed/oversized uploads retain the previous file/draft and report `invalid_reference`. A 30-second pipe timeout bounds abandoned writers. Imports and starts cannot race an active attempt. The imported reference appears in the same visible draft as `content://org.taku.tryon.api/reference/current`; authorized Agents may read it. This is the actual source reference, not an automatic garment crop or scene classifier.

For an external reference URI, the API requires an Android URI read grant for the caller and Try-On needs read access to open the image. The caller grant is checked for draft writes, starts, and retries, including saved references. Without it the API returns `reference_permission_denied`. Use the import pipe for image sources that cannot provide a URI grant. The GUI uses Android's document picker with its own persistable read grant. Unreadable, malformed, oversized or unsupported images fail before cloud authorization.

In Try-On settings, use **Save fal matting key** and **Remove fal matting key** for XMax reference preparation. Its configured status is listed separately from the Lucy and XMax keys and is available to Agents as `mattingKeyConfigured`.

Write a credential through the matching UTF-8 content pipe (`/credentials/lucy`, `/credentials/xmax`, or `/credentials/matting`). Use stdin so the key stays out of command arguments and responses.

```sh
# Feed the real key through stdin from the caller's secure secret source.
adb shell content write --uri content://org.taku.tryon.api/credentials/matting < /secure/local-key-file
adb shell content call --uri content://org.taku.tryon.api --method status
adb shell content call --uri content://org.taku.tryon.api --method clearCredential --extra provider:s:matting
```

The GUI and Agent use the same store validation. After trimming, Lucy and matting accept 8–1,024 allowed ASCII characters, and XMax accepts 8–4,096. The pipe accepts at most 4,098 bytes, enough for the longest key plus a CRLF line ending. Malformed or oversized inputs return `invalid_credential`. One credential write may be active at a time. Another open while a write owns the pipe returns `credential_write_busy`. EOF and admission to the synchronous credential store must occur within 30 seconds, otherwise the pipe closes with `credential_write_timeout` and cannot change the key later. Validate success using the configured status. Keys are AES-GCM encrypted with app-owned Android Keystore keys and are unavailable in reads, Intents, or status.

Fixed preflight codes include `invalid_arguments`, `invalid_mode`, `invalid_provider`, `invalid_configuration`, `invalid_prompt`, `reference_required`, `reference_permission_denied`, `reference_expired`, `foreground_required`, `camera_permission_required`, `overlay_permission_required`, `missing_key`, `busy`, `no_previous_request`, `foreground_service_denied`, and storage/credential errors. Asynchronous decoding/camera/cloud errors are in `status.code` and sanitized diagnostics. A provider `INTERNAL_ERROR` is reported as cloud failure, never as successful try-on. Input-frame counters, signaling readiness and model acknowledgement do not count as a displayed result.

## Outfit from a system assistant invocation

Open a photo in a gallery or another app that allows screen capture. Invoke Taku
over that image and describe what you want by voice or text, for example “我想要换成这个衣服”
or “试试这件外套”. Home starts finding garment candidates on the device as the
composer opens. The main Agent interprets the request and calls the
[local `try_on_outfit` tool](../../spec/tryon.md) with an optional garment type.
Home resolves the reference from the submitted turn and matches the candidates.
Without the native tool, older builds use the current `outfitReference.invocationId`
from `assistant/get` to call `assistant/outfit-request`. Plain backgrounds and separated
items work best. The selection is a rectangle and may include a layered shirt or
nearby background. When there are several likely matches or no reliable match,
tap a marked item or choose **Select manually**. Frame one item with the corners and
tap **Use crop**. **Reset** restores the original selection. **Adjust crop** returns
to the editor. Only the user can tap **Try on** to approve the reviewed image.
The signed Home app sends the confirmed crop to
Try-On. No LIVE observer, accessibility monitoring, or character setting is required.
The system can still deny access to a secure or sensitive screen.

Home bundles the [EfficientNet-Lite0 int8 classifier](https://ai.google.dev/edge/mediapipe/solutions/vision/image_classifier)
for local selection. The Android build verifies the model digest in
`system/agent-app/modules/taku-home/android/build.gradle`. For an offline build,
set `TAKU_GARMENT_MODEL_FILE` to the absolute path of the same model file.
There is no remote fallback for selection. Garment types are hints for cropping,
not a product identifier or a change to the Outfit generation prompt.

Read readiness without starting a session.

```sh
content call --uri content://org.taku.tryon.api --method outfitStatus
```

The response includes `schema=taku.tryon.screen.v2`, `ok`, `ready`, `setupRequired`
and `userMessage`. A missing provider key sets `setupRequired=true`. After a user
confirms, the bridge can open setup guidance without starting any model. Add the
Outfit key in Try-On, then ask again from the photo. A busy preview or reference
import leaves both readiness flags false. The bridge requests missing camera and
display-over-apps permissions in the foreground.

Only the installed signed Home app may call `prepareOutfit`. The Bundle contains
the exact schema, `command=outfit_current_screen_v1`, `sourcePackage`, a 32-character
lowercase hex `requestId`, Long `invokedAtElapsedMs`, `capturedAtElapsedMs` and `confirmedAtElapsedMs`, and
`jpeg` bytes (320 KiB maximum, at most 1920 pixels per edge). The provider rejects
unexpected fields, invalid images, excluded sources, replay and stale timestamps.
The screen must have been captured within 120 seconds of invocation. Home keeps
the frozen image for this input and its corresponding Agent turn. Waiting to
speak or for the Agent to reply can take longer than 120 seconds. Home records
`confirmedAtElapsedMs` only when the user taps **Try on** on the crop card, and
preserves both original timestamps. Successful preparation returns a single-use
ticket valid for up to 15 seconds within the confirmation window.
`cancelOutfit` accepts only the schema and pending ticket. Neither method starts a
camera or calls a model. Failure replies include `ok=false` and a fixed `userMessage`.

The explicit `DirectOutfitTryOnActivity` accepts only that ticket via
`org.taku.tryon.OUTFIT_TICKET`. The controller keeps the selected reference in
process memory for at most the remainder of the 120-second confirmation
window, including an explicit retry. The editor draft and imported image are
untouched. The regular Outfit provider receives the selected crop and a fixed
garment instruction. The first decoded result opens a floating window over the
original app (`status.presentation=preview`). Later frames preserve the user's
window choice. Drag anywhere on the window, pinch to resize, or hold still on
the video to compare. Use `fullscreen` to enter full screen, `minimize` for the
capsule, `expand` to return to the floating window and `stop` to end the session.

While waiting for the first frame, Try-On binds explicitly to Taku Agent’s
`OutfitPreparingService`. The apps verify caller UIDs and signatures. The
`Messenger` exchange carries only status signals and a callback for this attempt.
It carries no image, camera frame or ticket. Taku Agent publishes **Preparing…**
using SystemUI’s native `ai-working` animation. **Stop try-on** ends the attempt.
**Minimize** folds the card and leaves the first result set to open in a floating
window. The first decoded frame or the end of the attempt clears **Preparing…**.

Try-On keeps its `tryon-camera` foreground notification (ID 401). Only a minimized
live preview adds the **Live** countdown to that notification. To check both
publishers, verify the active Android user’s notification permissions and run
`cmd statusbar island canShowIsland org.agentos.agent` and
`cmd statusbar island canShowIsland org.taku.tryon`. In `cmd statusbar island state`,
look for `org.agentos.agent` during preparation and `org.taku.tryon` after minimizing
the live preview.

After an interrupted screen preview, **Review item** shows the approved crop
in memory. Only a new **Try on** tap starts another session. The original
120-second window still applies. A normal stop discards the crop. Requesting
another item or changing the crop requires a new screen invocation.

## TikTok character handoff

Open Taku Try-On and use **TikTok character requests** to enable the entry and allow
camera preview after Try on. Both switches call the same `configureCosplay` gateway
used by the Agent API. Defaults remain disabled and voice-only. Voice-only means no
camera/cloud preview; it never manufactures a successful result. Selecting Lucy or
XMax still uses the Character model settings above.

Home (`org.agentos.agent`, ordinary app UID) owns the real system gesture, the
current screen frame and recognition. Its existing Audio Engine dictation uses
`settingsScope: "assistant-entry"`; Try-On has no separate ASR or language preference.
The **Assistant voice language** button opens the real Taku Audio
`org.agentos.audio/.DictationSettingsActivity`. A legacy `speechLanguage` field to
`configureCosplay` is explicitly rejected, rather than silently changing an unused
Try-On preference. The same authoritative settings are available to Agents:

```sh
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"read"}'
# Supply the desired profiles as well as language; retain the user's existing choices.
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"configureDictation","scope":"assistant-entry","primaryProfileId":"zipformer","fallbackProfileId":null,"language":"en-US"}'
```

`org.taku.cosplay.api.CosplayContract` lives in this module's `contract/` directory
and is compiled by both apps. The wire remains `taku.cosplay.voice.v1` at
`content://org.taku.tryon.api`:

| Method | Meaning |
| --- | --- |
| `cosplayStatus` | Exact eight-field status: `schema`, `ok`, `enabled`, `ready`, `keyConfigured`, `permissionsReady`, `voiceOnly`, `userMessage`. No capture, microphone, or model work. |
| `cosplayModelStatus` | Adds the saved Character provider/region/model label, requested outfit/accessory scope, and the authoritative `speechSettingsScope`/settings Activity. It does not invent a recognition language. |
| `configureCosplay` | Bundle `schema`, optional booleans `enabled`/`voiceOnly`, and optional strings `provider`/`environment`. Uses the same Character configuration and encrypted stores as the native UI. No model work. |
| `prepareCosplay` | Authenticated Home-only seven-field Bundle: `schema`, bounded JPEG `jpeg`, original `capturedAtElapsedMs`/`invokedAtElapsedMs`, fixed `command`, TikTok `sourcePackage`, and 32-lower-hex `requestId`. Returns exactly `schema`, `ok`, `ticket`, `expiresAtElapsedMs`, `userMessage`. |
| `cancelCosplay` | Authenticated Home-only `schema` and pending `ticket`; wipes an unclaimed frame. |
| `reportCosplayVoice` | Returns an explicit unavailable response. This app does not store recognition metrics. |

The frame is limited to 320 KiB and 1920 pixels per edge. Original invocation and
reference timestamps expire after 120 seconds; request replay is rejected. The
random one-use ticket lasts 15 seconds and keeps only an independent in-memory JPEG
copy, erased on cancellation/expiry or after bounded import. Only an installed,
verified Home package/UID may mint or cancel these invocation tickets; package
names and caller-supplied identity fields never establish trust. Authorized Agents
can use the ordinary import/draft/start API without fabricating an Assistant gesture.

The explicit `org.taku.tryon.realtime.DirectCosplayActivity` accepts only that ticket.
It retains a transparent, non-touchable 1×1 foreground bridge until the existing
camera-window ACK, then finishes. Normal preparation shows no intermediate page.
Its separate character task prevents NEW_TASK from bringing an existing settings back stack behind the transparent bridge.
Only a failure displays an actionable English alert; pause/destroy cancel pending
work and suppress late failures. Camera and paid work still run through the same
Controller and Service as a native Start. The imported reference's original deadline
is preserved. The current voice route requests the character's outfit and worn
accessories while preserving the live person's face and hair; this is a requested
model constraint, not a pixel-level identity-lock guarantee.

Examples for setup (no model request):

```sh
content call --uri content://org.taku.tryon.api --method cosplayStatus
content call --uri content://org.taku.tryon.api --method configureCosplay --extra schema:s:taku.cosplay.voice.v1 --extra enabled:b:true --extra voiceOnly:b:false
```

### Signing for the two-app development flow

ROM builds sign Home and Try-On with the installed Android platform certificate.
Each side verifies the exact installed package/UID/provider ownership and accepts
that platform-signed path. The only additional approved development pins are fixed
in `CosplayContract`: Home `c8a2e9bccf597c2fb6dc66bee293fc13f2fc47ec77bc6b2b0d52c11f51192ab8`
and Try-On `093755c8c6f8c0fd1fd9ceab905f53c139e257e1d019942faebcc6f30448c9f5`.
Unknown signers, a different package sharing a UID, or a self-asserted certificate
are not accepted. No private signer is part of the source contribution.

The default standalone builder uses the same public AOSP platform-development
identity as Home's normal build, through `scripts/aosp-test-keys.py`; it does not
generate a random app signer. This keeps a clean development checkout's two apps
mutually trusted under the fixed contract. These are public development keys, not
production signing material, and neither app gains a shared UID.

For an existing Pixel installation signed with the approved Try-On development pin,
explicitly select that existing keystore with `TAKU_TRYON_KEYSTORE`,
`TAKU_TRYON_KEY_ALIAS` and `TAKU_TRYON_KEYSTORE_PASS_SPEC`. An arbitrary explicit
keystore may build a standalone native app, but it is not automatically trusted by
Home. Confirm public fingerprints using `apksigner verify --print-certs` before
installation; keep the runtime trust list fixed.

For a data-preserving development test over an older prototype with a higher
version code, `TAKU_TRYON_VERSION_CODE` optionally overrides that metadata through
`aapt2 link --replace-version`. Match the installed test version to allow both
`install -r` and restoration of its backed-up APK. This does not edit a built APK
or change the manifest's default release version. Verify package, version and
signer before installation. The backend's equivalent build parameter is
`TAKU_ASSISTANT_VERSION_CODE`; its existing manifest default is also retained.

Runtime acceptance must be recorded separately for host tests, isolated Android,
physical device, provider/account/region, and full ROM. Compiling the package or
running the bounded handoff fixtures does not establish paid model availability or
exact visual quality on a Pixel. Automatic LIVE suggestions are excluded from this
module and this handoff.

## LIVE preview delivery

For an XMax business rejection, `diagnostics.rtc.providerApiCode` reports a recognized numeric XMax code when available. For example, `46017` means insufficient account balance. The same codes drive the fixed messages shown after a failed start.

The optional `system/shopping-observer` owns LIVE observation and its source-bound reference. The native app only redeems the one-use LIVE admission, starts the existing preview and owns camera/model cleanup. The shared `contract/LiveTryOnContract.java` is compiled by both applications. See the credentials section above for user-owned provider setup. A source build requires its own runtime acceptance.

On `Try on` or the Observer's authorized `tryOn` command, XMax prepares one reference from the tight upper-body garment crop with SAM 3 garment segmentation before opening the camera. The result is a 768×1024 white-background JPEG. A selected held garment uses its own crop. The still supplies the garment appearance, and the front-camera video supplies the face, body, pose, and movement. Lucy keeps the existing garment reference. XMax requires the separate fal matting key shown by `mattingKeyConfigured` in native `status`. During preparation `diagnostics` reports `stage=reference_matting`. A preparation error ends the attempt with `reference_matting_failed` or `reference_matting_timeout`. Use native `stop` to cancel after handoff.

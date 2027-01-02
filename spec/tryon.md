# Native real-time try-on

TakuTryOn is the ordinary-UID owner of reference preparation, live front-camera
frames, provider sessions, result-window controls, and shutdown. The same native
controller validates app UI actions and calls to the
[try-on ContentProvider](../system/tryon/README.md#gui-and-agent-api).

| Interface | Owner and contract |
| --- | --- |
| `content://org.taku.tryon.api` | Native controller. `describe` and `status` discover configuration, admission and window state, and `diagnostics` returns the last attempt's bounded lifecycle evidence. |
| `taku.tryon.screen.v2` | [Screen Outfit contract](../system/tryon/contract/org/taku/tryon/contract/OutfitContract.java). The main Agent requests the frozen frame of the current input or its submitted turn. Home proposes a matching top locally or opens manual selection. Only the user's explicit confirmation starts the handoff deadline. Home transfers the selected crop with its original capture times and the confirmation time using a short-lived, single-use ticket. |
| `taku.cosplay.voice.v1` | [Character contract](../system/tryon/contract/org/taku/cosplay/api/CosplayContract.java). Validated installed Home package and signer, current invocation, bounded reference JPEG, and short-lived one-use ticket. |
| `redeem at content://org.agentos.shopping.api` | [LIVE contract](../system/tryon/contract/org/taku/tryon/contract/LiveTryOnContract.java). A source-issued, one-use admission bound to the target's identity and expiring source reference. Native redeems the admission only after the caller's explicit start. |

The built-in `taku_phone.try_on` receives a semantic mode (outfit, character, meeting or choose).
For screen clothing, target is optional. For meeting, screen=true selects a garment from this
invocation. Otherwise the user can provide a brief. No external registration is needed.
The trusted broker supplies threadId and turnId to `assistant/try-on` separately from request.
Home checks both against its active turn. INVALID_ARGUMENT rejects unsupported parameters.
NO_FRESH_REFERENCE means that a new system invocation on a permitted image is required.
Never retry with another tool. Read `assistant/get` for outfitReference and outfitTryOn.mode.
Home releases unclaimed frames on dismissal before send, replacement, lock, cancel or turn end.
A claimed review has a 120-second deadline. Only the user may tap Try on.

For development diagnostics, `adb -s "$TAKU_SERIAL" logcat -d -v time -s TakuOutfit:I`
shows a process-local sequence (`ref`), events such as `captured`, `submitted`,
`claimed`, `confirming`, `released` and fixed reason codes. The sequence cannot
be used as an invocation ID. No images, transcripts or tickets are logged.

For screen outfits, **Use crop** returns to the confirmation card. Only the
user can approve **Try on**. On supported devices Taku Agent publishes
**Preparing…** with SystemUI’s native `ai-working` animation. Tap the capsule
to choose **Stop try-on** or **Minimize**. Minimizing just folds the card.
The capsule disappears when the attempt ends or the first decoded result
opens in a floating window (`presentation=preview`).

Drag the window from anywhere, pinch to resize, or hold the video to compare.
Full screen requires an explicit choice. When the user minimizes a running
preview, Try-On publishes the **Live** countdown in the island. Tapping it
restores the same session.

For a screen reference, API `retry` returns `confirmation_required`. After a
failure the user may choose **Review item** and explicitly tap **Try on** again
before the original confirmation expires. All three editor modes open floating
previews. Only the separate LIVE flow keeps its full-screen default.

## Meeting camera output

Without a screen garment, Home presents the Agent’s clothing suggestion. On the
user’s tap, signed Home can ask the app for a 15-second, single-use suggestion
ticket. The ticket binds a single garment description and cannot start video.
Lock, cancellation, expiration, missing setup or a changed draft prevent deferred
generation. A subsequent **Try on** tap on the rendered garment starts a private
preview. Supplying an approved screen crop skips garment generation entirely.

Only **Apply to call** on a decoded private meeting preview can request output.
A read-only check precedes camera release. The app waits for Camera2 closure
before acquiring the system relay. `status.callOutput` distinguishes waiting
for a call frame from an acknowledged return frame. This cannot prove that a
remote attendee has received the frame. Stop, timeout, lock, loss of the client
or a stream identity change ends the lease. Unconfirmed recovery is an error.

The Pixel relay needs the protected control, source, lease and return directories
under `/data/misc/taku-meeting-camera-relay` and the matching effect reader.
An image with only the original `taku-camera-effect/cloud-relay` does not expose
this channel. A client allowlist alone is insufficient. The app keeps the preview
private on unsupported builds. No fallback writes the camera process’s private
directory or changes its permissions.

## LIVE and provider lifecycle

The LIVE launch Intent does not carry prepared image data. A successful
redemption can include an optional portrait reference URI. Its absence remains
valid, and the returned URI still has to pass the source and expiry checks.
Screen Outfit and Character ticket text and LIVE admissions are not exposed in the public status
or diagnostics APIs.

A setting change, reference import, or status read never starts the camera or a
provider session. The explicit start path validates camera and overlay
permissions, source expiry, configured credentials and exclusive ownership.
Provider credentials use bounded write-only pipes and encrypted device storage.
The UI and `configure` accept a source per mode. Both JSON and extras support
`source=taku` or `source=byok`. Read `source` and `effectiveSource` in each mode's
status. Taku XMax uses Global. A confirmed sign-out with a saved provider key
allows the own-key fallback. An unavailable account check does not.
Vidu and explicit BYOK use only personal keys, including the fal key for meeting
images and a separate fal matting key where required. The video session lasts
up to three minutes or the shorter provider limit.

For XMax BYOK reference preparation, save or remove the independent fal matting key
in Try-On settings. Agents write it to `content://org.taku.tryon.api/credentials/matting`
or remove it with `clearCredential` using `provider=matting`. Both surfaces use
the same store and show its configured state as `mattingKeyConfigured` in the
API. Lucy and matting keys accept up to 1,024 ASCII characters after trimming,
and XMax and Vidu each accept up to 4,096. The pipe limit is 4,098 bytes.

A valid result requires a decoded returned model frame. Retry is explicit.
Stop, expiry, screen-off, and terminal failures release resources or hold the
admission until cleanup is confirmed.

Stopping an XMax attempt stops local capture and starts cloud cleanup. After three
quick attempts, the try-on process retries cleanup of the same attempt with the
camera off, starting at 30 seconds between attempts and backing off to five
minutes. Stop can bring forward a scheduled retry. A new attempt within the
process requires confirmed cleanup.

Use `npm run check:tryon` for SDK-free host tests, or prepare the pinned
dependencies and run `npm run build:tryon` for the standalone Android app.
CI runs only the host tests, which cover where try-on meets the OS. Host fixtures do not
verify the installed permission policy, a physical camera, or provider service
availability. Device and ROM acceptance are separate from source and APK builds.

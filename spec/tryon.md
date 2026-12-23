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
before the original confirmation expires. Editor outfits and LIVE invitations
still expand to full screen by default.

The LIVE launch Intent does not carry prepared image data. A successful
redemption can include an optional portrait reference URI. Its absence remains
valid, and the returned URI still has to pass the source and expiry checks.
Screen Outfit and Character ticket text and LIVE admissions are not exposed in the public status
or diagnostics APIs.

A setting change, reference import, or status read never starts the camera or a
provider session. The explicit start path validates camera and overlay
permissions, source expiry, configured credentials and exclusive ownership.
Provider credentials use bounded write-only pipes and encrypted device storage.
For XMax reference preparation, save or remove the independent fal matting key
in Try-On settings. Agents write it to `content://org.taku.tryon.api/credentials/matting`
or remove it with `clearCredential` using `provider=matting`. Both surfaces use
the same store and show its configured state as `mattingKeyConfigured` in the
API. Lucy and matting keys accept up to 1,024 ASCII characters after trimming,
and XMax accepts up to 4,096. The pipe limit is 4,098 bytes.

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

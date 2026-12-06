# Native real-time try-on

TakuTryOn is the ordinary-UID owner of reference preparation, live front-camera
frames, provider sessions, result-window controls, and shutdown. The same native
controller validates app UI actions and calls to the
[try-on ContentProvider](../system/tryon/README.md#gui-and-agent-api).

| Interface | Owner and contract |
| --- | --- |
| `content://org.taku.tryon.api` | Native controller. `describe` and `status` discover configuration, admission and window state, and `diagnostics` returns the last attempt's bounded lifecycle evidence. |
| `taku.cosplay.voice.v1` | [Character contract](../system/tryon/contract/org/taku/cosplay/api/CosplayContract.java). Validated installed Home package and signer, current invocation, bounded reference JPEG, and short-lived one-use ticket. |
| `redeem at content://org.agentos.shopping.api` | [LIVE contract](../system/tryon/contract/org/taku/tryon/contract/LiveTryOnContract.java). A source-issued, one-use admission bound to the target's identity and expiring source reference. Native redeems the admission only after the caller's explicit start. |

The LIVE launch Intent does not carry prepared image data. A successful
redemption can include an optional portrait reference URI. Its absence remains
valid, and the returned URI still has to pass the source and expiry checks.
Character ticket text and LIVE admissions are not exposed in the public status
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
`bash system/tryon/test-rtc-cleanup.sh` compiles provider and lifecycle fixtures
against the Android SDK with prepared dependencies. Host fixtures do not
verify the installed permission policy, a physical camera, or provider service
availability. Device and ROM acceptance are separate from source and APK builds.

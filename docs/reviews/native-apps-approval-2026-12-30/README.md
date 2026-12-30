# Native phone approvals on an isolated emulator

On 2026-12-30, an Android 16 (API 36) ARM64 userdebug AVD ran the Assistant
background task dialog with enforcing SELinux, emulated cameras, Wi-Fi off
and mobile data off. All data was synthetic. The image was AOSP
`sdk_phone64_arm64` build `BE2A.250530.026.D1/13818094` with a Pixel 5 profile.
Assistant `20261207-assistant` (83) ran as UID 1000. The broker driver ran as
UID 0 and provider smoke checks as shell UID 2000. The fixture seeded a running
task and labeled its state file for Assistant access. No physical device or
full ROM build was used for this run.

A local driver started a broker turn for a running background task and
called `NativeBridge.acpTool` with the three requests below. The production
broker, Assistant question card, voucher issuer and provider checks ran on
the emulator. Each decision came from tapping the on-screen card. This run
covered the native background task surface, not the chat composer.

The test APK replaced `TelecomManager.placeCall` with a log and skipped carrier
subscription selection, staging and delivery for MMS, inspecting the encoded
PDU in memory. The camera used the emulator's back camera and MediaStore.
After the first voucher consumption, test instrumentation retried consumption
with identical provider input and recorded the refusal. No voucher values
were logged. These substitutions were confined to the local test APK.

## Results

Each request ran once in `readOnly` and twice in `full`.

| Permission and decision | Observed for each request |
| --- | --- |
| `readOnly` | Blocked immediately, no card, no action dispatched. |
| `full`, Don't allow | The broker waited for a decision. Cancellation returned `success:false`, with no action dispatched. |
| `full`, Allow once | The broker waited for a decision. Exactly one authorized action reached the provider. Reusing its voucher failed as shown below. |

The screenshots link to the corresponding native cards. Dispatched arguments
below omit the single-use confirmation. The call log, SMS and MMS stores
remained empty. No real call or message was placed.

| Request | Displayed details | Authorized provider arguments | Reuse error |
| --- | --- | --- | --- |
| [`calls.place_call`](calls.png) | Unknown contact, `****0123`, carrier charge warning | `{"number":"+12025550123","contactName":""}` | `CALLS_CONFIRMATION_REQUIRED` |
| [`sms.send_mms`](sms.png) | `****0123`, caption `Fixture 406`, image #18, outgoing `image.png`, `image/png`, 2191 bytes, 256 × 160, SHA-256 below | `{"address":"+12025550123","body":"Fixture 406","mediaId":18,"attachmentSha256":"4ef703e9830540206995c8f91f66d51397ed1d7271c627ab3efd9a668ffba440"}` | `SMS_CONFIRMATION_REQUIRED` |
| [`camera.record_video`](camera.png) | Back lens, 2 seconds, microphone off, `Movies/Taku/` | `{"lens":"back","durationSeconds":2,"saveTo":"taku","withAudio":false}` | `CAMERA_CONFIRMATION_REQUIRED` |

While the MMS card was open, the local file was renamed from
`private-before.png` to `private-after.png`. The ID and bytes stayed the same.
The card and provider agreed on SHA-256
`4ef703e9830540206995c8f91f66d51397ed1d7271c627ab3efd9a668ffba440`.
Both the WSP part name and Content-Location were `image.png`. Neither local
filename appeared in the encoded PDU.

The accepted capture produced one published MP4 (ID 20, `is_pending=0`) in
`Movies/Taku/`, 1280 × 720, 1969 ms, 561556 bytes. Inspecting the MP4 track
handlers found one video track and no audio track.

## Additional provider checks

After the approval run, the same emulator received the normal Assistant APK
without the transport substitutions. No call or messaging action was exercised
with this APK.

- Changing the favorite flag on image 18 preserved its name and size. A move
  with the old revision returned `PHOTO_CHANGED_SINCE_APPROVAL`. A fresh
  revision moved the file into `Pictures/Review406/` with all 2191 bytes.
- A single `files.copy` submission returned a ticket. Polling from the same
  UID returned the new row (ID 23, source 21). The destination text matched.
- Playing a 12-second silent WAV via a ticket started at 400 ms. Pause and
  resume agreed at 2301 ms, and stop returned the player to idle.
- `10^-309` and `1e-309` returned the same nonzero value. Both `10^-1025`
  and `1e-1025` returned `NUMERIC_OVERFLOW`.

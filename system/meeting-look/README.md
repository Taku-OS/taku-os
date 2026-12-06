# Meeting Look

This module restores the previous meeting recommendation, garment approval, private live preview,
and confirmed Zoom handoff into the current `org.taku.tryon` app. The original current LIVE and
character entry points remain in that app. Colliding legacy implementation names have a
`MeetingLegacy` prefix; both modes share the current key stores and a camera admission gate.
`provenance.json` records the source baseline and deliberate integration edits.

The private meeting preview and its confirmed handoff to Zoom use XMax. Use a
separate Zoom participant to verify the video delivered to the meeting.

## Components and credentials

Meeting Look uses the Native APK, matching Assistant APK and task-broker JAR. The
private preview uses the app's front Camera2 stream. The separate Zoom handoff needs the Pixel
system camera bridge and matching camera-effect payload. The Agent entry uses the Surfaces/SystemUI
host, Home voice entry and Audio runtime.

The Pixel Zoom relay is provisioned by init on the opt-in camera `userdebug`
image. The non-root task broker owns the session lease and return frames, while
the camera effect service owns source frames. The broker keeps its recovery
journal in a separate private directory. A live relay temporarily bypasses the
local LUT and restores the previous camera-effect switch when it stops, while
the device's saved camera settings stay in the effect service's private directory.
The same handoff and stop actions and status work from the UI and Agent API.
If switch restoration cannot be confirmed, status reports `recovery_required`.

Open **AI try-on → Outfit** and set **XMax region** to match the account. **Save model settings**
saves both the Outfit model selection and its region. The meeting preview always uses XMax,
regardless of the Outfit model selection. To save the meeting video key, select **XMax** in
**Model provider**, enter your XMax key under **Provider key**, and tap **Save encrypted key**.
The still outfit photo uses fal FLUX Schnell. To save its fal API key, select **Lucy** temporarily
and tap **Save encrypted key** with the fal key, then return to the desired Outfit provider.
The key button writes only the selected credential and does not change the saved model selection.
Keys are never packaged or returned by the API.
Other apps require the central permission center's `taku.control` grant for the meeting providers;
root/system/shell use the existing direct-access policy. No development-certificate exception
replaces that permission check.

The existing Home hold/release voice entry remains the owner of speech. The default Agent's
`prepare_meeting_look` tool opens the meeting UI and submits the request once. On successful
handoff, Home hides the current turn's island card and keeps the conversation in chat. When
the outfit is ready, the system island offers **Change outfit** and **Try this**. Its header
control opens the conversation and outfit photo. **Try this** accepts the current garment and
requests the private XMax preview. Zoom still requires the separate confirmation in the
preview. The restored legacy global-voice client is not installed as a second speech owner.

## Standard on-device interface

```bash
adb -s SERIAL shell content call --uri content://org.taku.tryon.api --method describe
adb -s SERIAL shell content call --uri content://org.taku.tryon.api --method zoomMeetingLookOpen \
  --arg '{"schema":"taku.zoom-meeting-look.v1","prompt":"Help me dress for my interview.","meetingTitle":"Design: interview"}'
adb -s SERIAL shell content call --uri content://org.taku.tryon.api --method zoomMeetingLookStatus
```

`zoomMeetingLookOpen` may prefill `prompt`, `meetingTitle` and an optional validated `meetingUrl`.
Opening a page starts no camera or model. The strict JSON `arg` carrier preserves `https:` and
colons in titles; it is mutually exclusive with nonempty Bundle extras. Duplicate JSON fields,
unknown fields, non-string values and input over 32 KiB are rejected.

`zoomMeetingLookStatus` exposes `previewProvider=xmax`, the configured `previewRegion`, and
the separate `previewKeyConfigured` and `garmentImageKeyConfigured` flags. The preview reads
the saved Outfit region and snapshots it when starting. To update only the region, call
`configure` with `{"mode":"outfit","region":"global"}` (or `china`) on the same provider URI.
If the XMax key is missing, preview remains stopped and offers Connection settings. A missing
fal key prevents photo generation and reports `garment_missing_key`.
`previewLoading` and `previewLoadingMessage` reflect the visible loading indicator during try-on.
The indicator clears when the new look is displayed or the attempt ends.

Read the current visible `requestId` and `allowedActions` before responding:

```bash
adb -s SERIAL shell content call --uri content://org.taku.tryon.api --method zoomMeetingLookRespond \
  --arg '{"schema":"taku.zoom-meeting-look.v1","requestId":"CURRENT_ID","action":"cancel"}'
```

`anotherProposal` and `acceptProposal` correspond to **Change outfit** and **Try this**,
respectively. `openConversation` opens the expanded outfit details and photo from the island.
When the recommendation approval expires, `recommendationPhase` becomes `failed`. The card's
**Try again** action (`retryRecommendation`) starts a fresh recommendation for the retained request.
The expanded card shows progress while the recommendation and outfit image are prepared. The
new proposal still requires **Try this** before the camera opens.
Home's `assistant/get` reports `turn.meetingLookPresentationHandedOff` on the turn that
successfully handed its presentation to Meeting Look.

GUI and API use the same draft, proposal authority, permission gate, action lease and lifecycle.
A stale or consumed ID cannot act on a later page. The current-generation result must pass the
original accepted-frame, acquired-frame and actually-displayed-frame callbacks before `confirm`
is offered. Only subsequent explicit confirmation enables the Zoom handoff. Taku waits for the
system camera relay to start before opening Zoom and reports a failed handoff in the preview.
Navigation, typing,
permission metadata, expanding a card, or receiving a transport connection do not constitute READY.
After a failed preview has closed the camera, `retry` starts a new session with the accepted garment.
Garment image reads are authorized, proposal-bound and memory-only at
`content://org.taku.tryon.api/meeting-look-garments/PROPOSAL_ID`; workers and abandoned pipes are bounded.

## Video quality and measurement

The local candidate prefers a supported 1280×960 Camera2/YUV buffer, with the existing smaller-size
fallback. The XMax preview submits frames to the codec within its current upload bound. The Zoom source relay preserves at most
720×960 portrait / 960×720 landscape instead of always reducing to 640×480 sensor coordinates.
Low-resolution input is never upscaled. The camera-source and return JPEG ladders now begin at
94 and fall back within the existing 400 KiB limit. Returned cloud frames preserve rotation
and aspect ratio within a separate 1280×960 landscape / 960×1280 portrait bound. The actual
cloud resolution and bitrate depend on the provider and session.

**AI try-on → Video diagnostics** and the following command read the same safe diagnostic store:

```bash
adb -s SERIAL shell content call --uri content://org.taku.tryon.api --method diagnostics
```

`rtc.inputWidth/Height` are frames delivered to the encoder, `sentVideoWidth/Height` are actual
outbound RTP geometry when the SDK reports it, `remoteDecodedWidth/Height` are actual received
frame geometry, and `outputWidth/Height`, `outputJpegBytes/Quality` describe local return encoding.
`sentVideoBitrateBps` and `receivedVideoBitrateBps` show the rates reported by the XMax Agora
SDK. Lucy diagnostics in the other flows use byte-counter differences and include the observed
`videoBitrateIntervalMs` when available. Unknown measurements are omitted. No SDP, addresses,
stream IDs, image bytes or credentials enter these diagnostics.
Cloud return size and the video actually transmitted by Zoom require separate real-device readings;
the configured upload bound does not prove either one.

## Build and checks

Use the normal source builders from the repository root, with the signing identity of the
installed development image. Do not uninstall the app to work around signing or version errors.

```bash
bash system/tryon/app/build.sh
bash system/assistant/build.sh
bash system/tryon/test-host.sh
bash system/tryon/test-rtc-cleanup.sh
bash system/meeting-look/test-host.sh
bash system/assistant/test-native-routing-host.sh
bash system/assistant/test-meeting-look-host.sh
TAKU_TEST_EMULATOR=emulator-5580 bash system/meeting-look/test-device.sh
```

The device test requires the candidate and matching test-keystore on an isolated emulator. It
checks actual Activity/provider GUI parity, JSON URL/title preservation, missing-host fallback,
permission callback invalidation, stale/duplicate action rejection and that navigation/diagnostic
reads start no media. Speech and permission state fixtures do not create a recognizer, camera,
paid model request or meeting join. It is not a live quality benchmark.

For Pixel 9, use a `userdebug` image with the opt-in try-on app, Assistant,
task broker and Pixel camera-effect bridge built from the same checkout. Follow
the [Try-On archive setup](../tryon/README.md) and the
[Pixel camera bridge build guide](../camera-pipeline/README.md) to stage those inputs.
Verify the private Taku preview, return-frame readiness, and Zoom's local camera
preview before checking the video received by another participant.

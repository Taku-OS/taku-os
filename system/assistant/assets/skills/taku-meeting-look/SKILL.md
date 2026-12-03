---
name: taku-meeting-look
description: Prepare a meeting outfit, approve a real garment, preview privately and hand off a confirmed look to Zoom on the development Pixel.
---

The default Home voice entry owns speech. Use `prepare_meeting_look` for a user-requested
foreground preparation; it opens and submits once through the visible meeting UI. Do not start a
second speech owner. Navigation does not start media, accept a proposal or join a meeting.
After successful handoff, Home hides that turn's island card and preserves the chat. Read
`turn.meetingLookPresentationHandedOff` via `assistant/get` at
`content://org.agentos.agent.home-assistant` to check that transition. The Meeting Look UI
automatically shows the actual photo with **换一套** and **试穿这套** when the image is ready.

The native UI and Agent gateway share all validation at `content://org.taku.tryon.api`:

```sh
content call --uri content://org.taku.tryon.api --method describe
content call --uri content://org.taku.tryon.api --method zoomMeetingLookOpen \
  --arg '{"schema":"taku.zoom-meeting-look.v1","prompt":"Help me dress for my interview.","meetingTitle":"Design: interview"}'
content call --uri content://org.taku.tryon.api --method zoomMeetingLookStatus
```

`zoomMeetingLookOpen` accepts optional `prompt`, `meetingTitle`, and validated `meetingUrl`.
Use strict JSON `arg` for URLs/titles containing colons, not shell `--extra` string splitting.
JSON and nonempty Bundle extras are mutually exclusive. Duplicate/unknown/non-string fields
and inputs above 32 KiB are rejected. Read the current visible `requestId` and `allowedActions`:

```sh
content call --uri content://org.taku.tryon.api --method zoomMeetingLookRespond \
  --arg '{"schema":"taku.zoom-meeting-look.v1","requestId":"CURRENT_ID","action":"cancel"}'
```

Use only currently allowed actions. Stale/consumed IDs cannot act on a later UI. A proposal must
have a real current garment image before acceptance. `anotherProposal` corresponds to **换一套**.
`acceptProposal` corresponds to **试穿这套** and requests the XMax preview. Actual accepted/acquired/displayed-frame
callbacks of the current generation determine READY; a connected transport, submitted frame,
previous image or screenshot is not a substitute. Confirmation and subsequent Zoom handoff
require the user's explicit actions. The gateway does not expose a meeting invitation in status.

Meeting video always uses XMax. In **AI try-on → Outfit**, save the XMax region that matches
the account, select **XMax**, and use **Provider key → Save encrypted key**. Still outfit
images use FLUX Schnell and require a separate fal API key stored via the **Lucy** credential
selector. Each user supplies their own keys in the settings UI.
`zoomMeetingLookStatus` returns `previewProvider`, `previewRegion`, `previewKeyConfigured`,
and `garmentImageKeyConfigured`. To change the region, call `configure` with
`{"mode":"outfit","region":"global"}` or `china` on the same provider URI. A missing XMax
key blocks preview startup. A missing fal key is reported as `garment_missing_key`.
During try-on, `previewLoading` and `previewLoadingMessage` mirror the visible loading indicator.
Loading clears when the current look is displayed or the attempt ends.
The original central permission center controls `taku.control` for ordinary app callers.
The installed image also needs its matching Assistant/broker and existing camera/Surfaces runtimes.
Do not replace those with an old standalone APK.

For measurements, use **AI try-on → Video diagnostics** or:

```sh
content call --uri content://org.taku.tryon.api --method diagnostics
```

The same safe store provides actual encoder input, outbound video geometry when available,
received decoded geometry, local return-image geometry and JPEG quality, and measured
bitrates from XMax's Agora SDK. Missing measurements are omitted.
Configured limits, available bandwidth and cumulative byte counts do not prove actual bitrate,
cloud output resolution or Zoom's transmitted resolution. Current upstream interfaces do not
expose a trustworthy per-account Decart session-owner list; do not invent one. A concurrency
rejection cannot be resolved by automatically opening more paid sessions or changing the model/key.

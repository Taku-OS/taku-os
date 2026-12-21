---
name: taku-open-access
description: Use Android commands to inspect and operate Taku OS conversations, drafts, accounts, approvals, skills, plugins, Notebook, Memory, Audio, Surf browser, workspaces, Panels, Feed, widgets, the phone photo library, automatic Camera Menu Scan and the Dynamic Island. Also use it whenever the user asks to react to, like or put an emoji on their chat message (a reaction badge on the bubble, such as "add a 🎉 reaction" or "给这条消息点个赞") — reactions/set does that, so never just type the emoji or refuse. Also use this for TikTok character or outfit try-on requests, including “Change me to this character” and “帮我换成这个角色”.
---

# TakuOS open access

## Find the command for this task

Start with the caller rules and shell helpers in this file. Open **only the relevant reference** below, relative to this skill's directory. Search for the named heading or method within it. Read its arguments, caller restrictions, response and error handling together before acting. Follow a second link only when the operation crosses into another subsystem. The examples are independent. Some blocks redefine a provider variable locally, so restore the helpers before switching topics.

| Task or method | Reference and section |
| --- | --- |
| Install an aligned unsigned local APK, check the installer or diagnose a rejected install | [Local app installation](references/device.md#local-app-installation) |
| Identify the default desktop, inspect Quickstep recent tasks or check hardware and ROM support | [Desktop](references/device.md#default-desktop-on-taku-images) · [Recents](references/device.md#taku-recent-tasks-quickstep-presentation) · [Capabilities](references/device.md#device-capabilities) |
| <a name="photo-library"></a>Scan a menu, locate a published photo in MediaStore or deliver a video | [Camera Menu Scan](references/device.md#automatic-camera-menu-scan) · [Photo library](references/device.md#photo-library) · [Video delivery](references/device.md#native-video-delivery) |
| <a name="taku-surf"></a>Open a URL, manage the browser or interact with a page using the native Surf tool | [Taku Surf](references/device.md#taku-surf) |
| Read threads, goals, queued messages, files, usage or task status. Manage skills, harness, plugins, God Mode, MCP or App Permission Center | [Advanced assistant management](references/assistant.md#advanced-assistant-management) · [Skill upgrades](references/assistant.md#builtin-instructions-after-an-apk-upgrade) |
| Save a knowledge note, browse memories, query the graph or revise a record | [Notebook](references/assistant.md#notebook) · [Memory](references/assistant.md#memory) |
| Configure agent runtimes or check accounts, models, keys, pending questions, approvals or task errors | [Settings and authorization](references/assistant.md#assistant-settings-and-authorization) · [Gemini and Magpie](references/assistant.md#gemini-through-magpie-agy) |
| Use the optional Go2 development panel and phone CLI | [Go2](references/device.md#go2-development-panel) |
| <a name="assistant-drafts"></a>Inspect a screen suggestion or manage composer drafts, attachments, quotes, options and submission receipts | [Screen suggestions](references/assistant.md#screen-suggestions) · [Assistant drafts](references/assistant.md#assistant-drafts) |
| Put a reaction on a chat bubble with `reactions/set`, remove one or inspect a structured response | [Message reactions](references/assistant.md#message-reactions) · [Primary conversation replies](references/assistant.md#primary-conversation-replies) |
| <a name="connectors"></a>Connect an external account, list its tools, check permission or call an allowed tool | [Connectors](references/services.md#connectors) |
| <a name="taku-proxy-services"></a>Discover a gateway service, read its API, make a call or reconcile a paid receipt | [Taku Proxy services](references/services.md#taku-proxy-services) |
| Configure the root network proxy or inspect computer pairing and shared projects | [Network proxy](references/services.md#network-proxy-for-root-runtimes) · [Taku Relay](references/services.md#taku-relay) |
| Verify Yelp results, share a WhatsApp poll, book through OpenTable, add a Calendar event or prepare an Uber ride | [Dining and follow-up actions](references/services.md#share-dining-options-as-a-whatsapp-poll) |
| <a name="background-workspace-app-access"></a>Configure background screens, observe input, inspect controls, edit Chrome fields, preview a lease or close a workspace | [Background workspace App access](references/workspaces.md#background-workspace-app-access) |
| Archive or delete a session, hand a screen to the user or diagnose a retained display | [Session cleanup](references/workspaces.md#delete-or-archive-a-session-and-track-cleanup) · [Turn-end cleanup](references/workspaces.md#turn-end-cleanup) |
| <a name="proactive-events"></a>Subscribe, emit, wait, authorize, check proposals or monitor an arrival | [Proactive events](references/automation.md#proactive-events) · [Location arrival events](references/automation.md#location-arrival-events) |
| Record or repair app actions, compile a shortcut, configure triggers or inspect execution state | [Shortcuts and Action Recorder](references/automation.md#shortcuts-and-action-recorder) |
| Walk the setup cards, replay onboarding or check ChatGPT and Jev connections | [First-run onboarding](references/home.md#first-run-onboarding) · [Onboarding accounts and Jev](references/home.md#onboarding-accounts-and-jev) |
| Read or change Feed cards, app placement, folders, widgets, weather, alarms and media | [Home feed](references/home.md#home-feed) · [Home layout](references/home.md#home-apps-layout-and-widgets) · [Android App Widgets](references/home.md#standard-android-app-widgets) |
| Pin or open a Panel, act on a matter, edit card state or read a large result URI | [Panels](references/home.md#panels) |
| Configure audio, Live Talk privacy, dictation or reply playback | [Taku Audio](references/voice.md#taku-audio-settings) · [Live Talk privacy](references/voice.md#live-talk-privacy-choices) · [Chat voice](references/voice.md#full-chat-dictation-and-reply-playback) |
| Use the Home Assistant, gesture handle, temporary voice, Dynamic Island or handoff to chat | [Assistant gestures](references/voice.md#assistant-gestures) · [Home AI and Dynamic Island](references/voice.md#home-ai-entry-and-dynamic-island) · [Card dismissal](references/voice.md#native-assistant-card-dismissal) |
| Open, read, configure or stop a Taku Live screen session, or read its session logs | [Taku Live](references/voice.md#taku-live-real-time-screen-and-voice-control) |
| Respond to “Change me to this character” in TikTok or preview an outfit in a LIVE stream | [Character confirmation](references/voice.md#tiktok-character-try-on) · [LIVE outfit preview](references/device.md#optional-tiktok-live-outfit-preview) |
| Inspect the lock screen, shortcuts, wallpaper, notifications or an AI action offered by an app | [Lock screen](references/notifications.md#lock-screen) · [Notification AI actions](references/notifications.md#notification-ai-actions) |
| Locate a login, card, key or OTP, request a blind fill, manage an origin or await confirmation | [Vault tools and provider](references/vault.md) |

Use the shared local installer for `org.agentos.localapp.*`. Even trusted callers need approval for the exact APK. For Vault operations, keep plaintext secrets out of the conversation and shell. Only the user can complete a required confirmation.

## Run commands on the device

Run these commands on the device (from a host, enter `adb shell` first). Define these helpers once. Replace placeholder IDs and example revisions with values from the corresponding read before making a call.

```sh
D=content://org.agentos.assistant.open-access
A=content://org.agentos.agent.home-assistant
M=content://org.agentos.memory.open-access
F=content://org.agentos.agent.home-feed
L=content://org.agentos.agent.home-layout
V=content://org.agentos.audio.open-access
S=content://org.taku.surf.open-access
Q=content://org.agentos.assistant.permissions
taku_call() {
    if [ "$#" -eq 3 ]; then
        content call --uri "$1" --method "$2" --arg "$3"
    else
        content call --uri "$1" --method "$2"
    fi
}
```

Check the JSON in `Bundle.result` for `ok` before using `result`. Error shape varies by provider (`code,message` or `error`). If a mutation's reply is lost, read back state or the receipt before retrying. Root, system and ADB shell (UID 0/1000/2000) and trusted platform-signed components pass the ordinary app permission check. Operation-specific user, state and caller requirements still apply. Where App Permission Center policy applies, ordinary third-party apps use `$Q` (default `deny`). App callers may need the provider authorities in manifest `<queries>`. See [Taku system AI settings](../taku-system-ai-settings/SKILL.md) for permissions, model routing, usage and Jev settings, and [Taku Island](../taku-island/SKILL.md) for the SystemUI interface.

### Open-access permission boundary

On `$D`, third-party callers need an explicit `taku.root` grant for `manageAssistant`
(the whole endpoint, regardless of its inner `operation`), plugin installation/removal,
configuration writes/reloads, System AI mutations, and writes under `accounts/` and
`skills/`. This includes account login/cancel/refresh/key changes.
Answers to requests (`requests/respond`, `requests/submit`, `requests/cancel`), every
`composer/*` write (drafts, attachments, quotes, options including `permissionMode`,
`submit`, `restoreTask`) and every `events/*` call are for trusted callers only (root,
system, shell, platform-signed): a third-party app gets `PERMISSION_DENIED` whatever it
was granted, because an answer confirms, approves or chooses for the user, a composer
write is the user's message or a conversation's options, and the event bus acts as the user.
All `capture/*`, `jev/*` and `account/login/*` operations (including reads) also require root:
capture can analyze screenshots and start tasks. `interrupt`, `cancelQueued` and
`readTaskDetail` are for trusted callers only, like answers to requests: they stop or read
any conversation's tasks, and no conversation belongs to a third-party app.
`taku.control` alone returns `PERMISSION_DENIED` before argument parsing or execution,
including in auto and yolo mode: `taku.root` always needs a manual grant for that app,
bound to its signing certificate (a reinstalled, differently signed app loses it).
`allowRootInYolo` is always `false`; setting it returns `ROOT_FOR_ALL_UNSUPPORTED`.

The family read exceptions remain `taku.control`: `requests/list`, `requests/read`,
`accounts/read`, `accounts/keys`, `composer/read`, `composer/receipt`,
`composer/options/read`, `skills/read`, `skills/community/catalog`,
`skills/community/detail`, `skills/community/check-update` and
`skills/credentials/status`. `readSystemAi` also remains a control read.
`requests/read` of a secret request, phone card, question or approval still returns
`SECURE_INPUT_REQUIRED` to a third-party app, whatever it was granted.

Home follows the same boundary. On `$A`, `taku.control` covers only `assistant/get`,
`system/open`, `assistant/hint`, `assistant/expand`, `assistant/collapse`,
`assistant/dismiss`, `assistant/close-input`, `assistant/open-conversation` and
`assistant/open` with `mode:"text"`. For a third-party app, `assistant/get` and the
other control methods return UI state only (`contentRedacted:true`): no draft, prompt,
reply, steps, suggestions, transcripts or task details. An app with `taku.root` adds
`"content":true` to the argument to get the full state; that call is checked as `taku.root`.
Every other `$A` method
(sending, retrying, replying, drafts, stop, `system/capture`, voice, Live Talk, chat voice,
speech, gestures, handoff, reset and any future method) needs `taku.root`. On the Home
feed, `feed/ask-taku` needs `taku.root`. On onboarding, `onboarding/cancel-sign-in` is
for trusted callers only, like `onboarding/connect`.
UID 0/1000/2000 retain direct access; the first-party GUI uses the signature-protected
`AgentGatewayProvider` for these operations. Workspace calls remain local-agent-only.

## Shared card access boundary

`panels/*`, `card-view/*`, `matter/*` and `reply/read` on Assistant open access,
all `feed/*` calls and `/events` streams on `org.agentos.agent.home-feed`, and
`navigation` on `org.agentos.agent.panel-navigation` are trusted-only. UID 0,
1000, 2000 and platform-signed components retain the existing commands and shared
GUI state. Ordinary third-party apps receive `PERMISSION_DENIED` even with
`taku.control` or `taku.root`: these resources have no per-UID ownership model.
The denial occurs before parsing the request or clearing Binder identity.

Home Assistant (`org.agentos.agent.home-assistant`) methods require UID 0/1000/2000 or platform-signature trust. Ordinary app scope grants do not authorize shared Home session reads or actions. Character confirmation requires the visible user action; its API returns `USER_CONFIRMATION_REQUIRED`.
`assistant/live-wake` is the Hey Taku hand-off: only the platform-signed Taku Audio (`org.agentos.audio`) may call it, so every other caller, root and shell included, gets `PERMISSION_DENIED`. To start Live Talk yourself, use the Live Talk methods; to turn wake listening on or off, use Taku Audio's `configureWake` and `wakeControl` (taku-system-ai-settings skill).

### Local recordings (Taku Audio)

Use `content call --uri content://org.agentos.audio.open-access --method METHOD --arg 'JSON'`.
The response has the standard `ok`, `result` or `code` fields.

- `recording/status`: `{}`; enabled, recording, pause reason and configuration.
- `recording/start`: `{}`; opens the local owner confirmation screen, returning
  `CONFIRM_ON_DEVICE`. Do not simulate the confirmation.
- `recording/pause`, `recording/resume`, `recording/stop`: `{}`.
- `recording/configure`: e.g. `{"segmentSeconds":300,"maxBytes":524288000,"vad":false}`.
  Segment range 60–900 seconds; 10–2048 MiB; optional local speech labels retain silence.
  `autoTranscribe` defaults to true for new recordings. Change it only
  while stopped. The start confirmation explains local recognition. The
  separate vad switch controls timeline labels. Status.asr and asrCost
  show audioMs processed, workMs elapsed, cpuMs for the worker thread,
  vadMs, queue depth, thermalDeferred, dropped and failures. No speech
  leaves the device through automatic transcription.
  Engine v6 exposes the process-local choice as status.asrModel, even
  while stopped. The active worker reports asr.model. On an unlocked
  device with recording stopped, the following shell commands select
  the old Chinese decoder or restore the default punctuated bilingual
  decoder. These match the legacy checkbox in 录音设置.

  ```sh
  content call --uri content://org.agentos.audio.open-access --method recording/configure --arg '{"asrModel":"zipformer-zh-14m"}'
  content call --uri content://org.agentos.audio.open-access --method recording/configure --arg '{"asrModel":"x-asr-zh-en-punct-int8"}'
  content call --uri content://org.agentos.audio.open-access --method recording/status
  ```

  Changing model while enabled (including paused) returns RESOURCE_BUSY.
  Unknown names or non-strings return INVALID_ARGUMENT. An omitted model
  preserves the current selection. Restarting the engine restores X-ASR.
  Start still requires visible confirmation. This controls future automatic
  utterances only. No model ID is available for individual historical lines.
  asr.recognized counts nonblank results submitted to the index. asr.empty
  counts blank results that remain unresolved, separate from exceptions in
  asr.failures. Add both for comparison with v5. Queue drops remain separate.
- `recording/list`: optional `from`, `until` (epoch milliseconds), `offset`,
  `limit` (1–100), returning metadata without transcript text.
- `recording/read`: `{"segmentId":"UUID"}`, returns metadata and transcript if present.
- `recording/transcribe`: `{"segmentId":"UUID","language":"zh-CN"}` (or `en-US`);
  asynchronous local transcription, read the segment again to see completion.
- `recording/delete`: `{"segmentId":"UUID"}`.

`PERMISSION_DENIED` for ordinary third-party callers; `UNLOCK_REQUIRED` when
locked for all content access and start/resume/configure/delete. Stop and Pause
remain available without revealing archive history. `INVALID_ARGUMENT`,
`NOT_FOUND`, `MODEL_UNAVAILABLE`, `STORAGE_UNAVAILABLE`, and `RESOURCE_BUSY`
report invalid parameters, missing data/models, or temporary contention.

Read the same timeline shown by the notification and 查看录音时间线.

```sh
AUDIO=content://org.agentos.audio.open-access
content call --uri "$AUDIO" --method recording/status --arg '{}'
content call --uri "$AUDIO" --method recording/events --arg '{"since":0,"limit":50}'
content call --uri "$AUDIO" --method recording/visualiser --arg '{}'
```

- Status returns enabled, recording, manuallyPaused, lastStopReason, reason,
  source (starting, ambient, call, gap, paused or off), context (ambient,
  cellular, communication or live when known), route, silenced (any input),
  rms and peak (PCM16 magnitude, 0–32768), segmentSeconds, maxBytes, vad
  and autoTranscribe. Unlocked clients contain uid, package, source (Android
  source integer) and silenced. Unknown identities can be -1 or empty.
- Events are oldest first. Pass the returned next as the exclusive since
  cursor (nonnegative integer, default 0), limit 1–100 (default 50). Continue
  while more is true. latest is the high-water mark. truncated means older
  entries rotated out. Invalid parameters return INVALID_ARGUMENT. The log
  reserves 2 MiB of the configured cap, so available history varies.
- Each entry contains seq, at (epoch ms) and type. Look for started, paused,
  resumed, stopped, sourceChanged (from, to, context, route, reason), gap,
  recovered, silenced, unsilenced, clientJoined/Left (client), mode, battery,
  thermal, powerSave, doze, error, signalRestored and optional speech.
  segmentOpened/Closed include segmentId, source, route, startedAt, durationMs
  and sizeBytes. List/read return source and route. level entries summarize
  about five seconds or a shorter interval at a change, with rms, peak,
  localPeak, callPeak and durationMs. No transcripts or raw audio in events.
- visualiser returns OPEN_REQUESTED. If background launch is blocked, open
  the notification or Taku Audio → Recordings. Events and visualiser require
  unlock. User confirmation remains mandatory for start. Never automate it.
- A call label indicates context. mic means local only. playback is an
  eligible UID’s communication output. mic+playback mixes it with the local
  mic. voiceCall requests both cellular directions, mic+voiceCall also has
  a local fallback, downlink and uplink request individual directions, and
  mic+downlink mixes local and incoming. Platform delivery can be silent or
  incomplete. Audio mode alone does not identify a peer. Live is inferred
  from the Agent's communication microphone. Zero levels cannot prove mute.
- Battery, saver and competing clients do not pause recording. Temporary
  input loss opens a gap. Manual pause requires resume. Disabled
  notifications and process death stop capture. PROCESS_LOST marks an unfinished log on next open. Recording
  remains off on restart. Never copy transcripts into Memory automatically.

- Local recording starts on owner confirmation even while the configuration
  broker is unreachable. Status shows configState (off, connecting, available,
  unavailable or disabled), configError (stage and failure code or null),
  configFailures (run total) and configBlocked. An unavailable broker alone
  does not predict a gap. A positive system or voice disable causes a
  POLICY_DISABLED gap until both are confirmed enabled, even across a
  disconnect. Manual pause still takes precedence.
- Events include configUnavailable (first failure, then at most once per
  30 seconds), configRecovered, configDisabled and configEnabled. Each
  carries reason, count and blocked. FIRST_FRAME_EOF means the connection
  closed before any snapshot. STREAM_TIMEOUT means the heartbeat stopped.
  Neither identifies the underlying broker exception.

### Recent local speech

Call `recording/transcript` on the same audio URI with JSON
`{"sinceMinutes":5,"maxChars":8000}` or `{"from":1797782600000,"to":1797782900000}`.
Only trusted callers with an interactive, unlocked device can read it.
Use the Agent's own active session only when the user requests recall.
Never log the result or copy it automatically to Memory. Handle PERMISSION_DENIED,
UNLOCK_REQUIRED, INVALID_ARGUMENT and CONFIG_UNAVAILABLE. An older engine can
return UNSUPPORTED_OPERATION. Minutes are integers 1–60. Explicit windows
are positive, at most an hour, in Unix ms, start inclusive, end exclusive.
Optional maxChars is 1–12000 UTF-16 units, default 8000. Read result.utterances
in order (start, end, source, text). The newest 256 overlapping utterances
fit within the text limit. The oldest may be clipped. Check truncated.
Coverage includes windowMs, transcribedMs, silenceMs, pendingMs and missingMs
before truncation. Missing time has no retained capture. Pending includes
unresolved speech and stalled or unavailable processing. Silence is estimated.
The call source may represent local audio alone. A capture route alone does not identify a person.

For a consented device test, `recording/configure` accepts two more
booleans while stopped. Both default to false. `diagnostics` enables a
volatile meter for that run. `discardOnStop` marks this run's segments
and transcripts for deletion on Stop or next archive recovery. The Start
dialog shows both choices. Settings are process-local. With diagnostics
enabled, `recording/status` with `{"metrics":true}` includes metrics or
null if unavailable. This trusted status call works while locked. It
contains counters, the last 120 one-second pre-encoder RMS and peak values
and the last 20 close summaries, without archive IDs, client names or
text in metrics. Deduplicate by second and number respectively. Check
finishing before reinstalling. Archive history and transcript reads
remain unlock-only. Unattended tests cannot retrieve audio via this API.

### Sealed recording audio (engine 5)

Use `content call --uri content://org.agentos.audio.open-access --method recording/list --arg '{"offset":0,"limit":50}'`
for sealed segmentId, startedAt, durationMs and source. Limit is 1–100.
For requested local playback use ContentResolver.openFileDescriptor with
`content://org.agentos.audio.open-access/recording/audio/<segmentId>` and mode
`r`. The equivalent shell command is `content read --uri content://org.agentos.audio.open-access/recording/audio/<segmentId> >/dev/null`
for a silent availability check on device. Never log or export the bytes.
Only trusted callers while interactive and unlocked. PERMISSION_DENIED or
UNLOCK_REQUIRED throws SecurityException. Missing, rotated, active, malformed
or unsupported paths and write modes throw FileNotFoundException. Release the
descriptor and stop playback immediately at lock. An open descriptor is not revocable.

### 隨記 local journal (optional org.agentos.suiji APK)

Only use private results on an unlocked, interactive device at the owner's request.
Do not log or export content. Root, system, shell and platform signatures have
access. Like recording/transcript, a general App Permission Center control grant
does not authorize private speech. Missing provider means the separate APK isn't installed.

```sh
J=content://org.agentos.suiji
content call --uri "$J" --method help
content call --uri "$J" --method status
content call --uri "$J" --method sync
content call --uri "$J" --method days
content call --uri "$J" --method day --arg '{"date":"2026-12-21","offset":0}'
content call --uri "$J" --method lines --arg '{"date":"2026-12-21","start":1797822000000,"offset":0}'
content call --uri "$J" --method search --arg '{"q":"甘特 圖"}'
am start -n org.agentos.suiji/.MainActivity
content call --uri "$J" --method open --arg '{"screen":"script","date":"2026-12-21","start":1797822000000,"index":0}'
content call --uri "$J" --method play --arg '{"index":0,"silent":true}'
content call --uri "$J" --method pausePlayback
content call --uri "$J" --method closePlayback
```

Read Bundle.result as JSON, ok with result or false with code. Dates default
to today in local time. sync merges the last 24 hours of retained speech.
days lists stored dates newest first. day returns count, spokenMs, gaps
and talks including fragments, title, gist (empty for extracts), citations
(zero-based line indices), call and start/end Unix ms. Pass the actual talk
start to lines for text and segmentId when known. day and lines offset is
zero-based, 100 items per page. search returns up to 30 newest hits including
fragments. status exposes engine state, rms, stored bytes, retention, foreground
screen, appearance, counts and player state. Speaker estimates require the optional v4 interface below. Transcription accuracy and independent switches for calls and lock are unavailable.

open queues day, month, sheet, search (optional q), note or script in the
foreground app. Omitting start selects the latest card or fragment. play
uses the current script's zero-based index. Always set silent true in tests.
Omitting silent permits audible playback. Audio requires a sealed segment
with an exact link. Rotation or correction policy can delete it. With the owner's
authorization, use start, pause, resume or stop without arguments. start
opens engine consent and returns current state. Check status again after
confirmation. Pause and resume are asynchronous. Stop affects shared capture.

Errors include PERMISSION_DENIED, UNLOCK_REQUIRED, UNAVAILABLE, INVALID_ARGUMENT,
UNSUPPORTED_OPERATION, FOREGROUND_REQUIRED, LINE_REQUIRED, NOT_FOUND and engine
errors. REQUESTED means queued, check status for actual playback or screen.

### 隨記 v4 and engine v8 speaker trial

Only on builds with these versions or later. Use an unlocked, interactive device and a trusted caller as above. Check support with help. Do not enrol anyone, or analyse historical conversations, without the owner's explicit consent to the specific audio. No microphone is used for enrolment. Never send voiceprints or label data to a cloud service.

```sh
J=content://org.agentos.suiji
content call --uri "$J" --method speakers
# After explicit agreement only. Substitute actual local date, talk start in ms and raw IDs from lines.
content call --uri "$J" --method speakers --arg '{"action":"enrol","date":"2026-12-21","start":1000,"rawIds":["id1","id2","id3","id4","id5","id6"],"confirmSoloOwner":true}'
content call --uri "$J" --method speakers --arg '{"action":"list","date":"2026-12-21","start":1000,"offset":0}'
content call --uri "$J" --method speakers --arg '{"action":"analyse","date":"2026-12-21","start":1000,"confirm":true}'
content call --uri "$J" --method speakers --arg '{"action":"assign","date":"2026-12-21","start":1000,"rawId":"id1","label":"A"}'
content call --uri "$J" --method speakers --arg '{"action":"rename","date":"2026-12-21","start":1000,"label":"A","name":"Example"}'
content call --uri "$J" --method speakers --arg '{"action":"remove"}'
```

The GUI shortcut 正在聽 → 說話人 · 本機試用 → 建立我的聲紋 opens the most recent conversation on the displayed day with at least 30 s of eligible clips, with none selected. An individual talk also offers 逐字稿 → 辨識我的聲音 · 未啟用. The owner must choose solo clips and confirm. The Agent can use day and lines to locate the same eligible IDs.

Status returns enabled, since (Unix ms), model and crossConversationOthers (always false). Enrolment activates the trial. Select retained ambient speech only with offsetMs 0, each 3000–7999 ms, no media, no other speakers. Supply distinct IDs in order until the first 30 s are covered, maximum 16. Inconsistent samples may fail. Remove before replacing. New conversations starting after enrolment become eligible after two minutes of inactivity at unlocked sync. Explicit analyse can also process a closed earlier talk with retained speech.
For on-demand anonymous grouping use action cluster with the same date, start and confirm true. Only closed ambient talks up to 300 s with 2–128 retained non-media speech spans qualify. Keep the phone unlocked throughout. Results can be sparse. Automatic groups have a group- key and a letter. Use the exact key for rename. Aliases follow identical group membership only. A plain analyse can replace automatic groups. No group implies the same speaker in another talk. The journal keeps manual labels on recomputation.

List, analyse, assign and rename return total and up to 100 rows from zero-based offset. Rows include rawId, index, label (unknown if absent), display when known, and model and createdAt when processed. Owner cosine confidence is similarity, never proof of identity. Confidence 1 for route/1 and manual/1 describes the source, not verified human identity. Local and remote denote call sides. Assign accepts owner, A through F or an empty string for unknown. Rename uses the existing label key, including local or remote, and up to 32 characters. Empty name restores the default. Removing enrolment also clears names and labels. There is no automatic cross-conversation recognition of other people.

Cluster confidence is the cosine between halves, not the probability that a speaker identity is correct. The engine also accepts recording/voices on content://org.agentos.audio.open-access with JSON action status (default), enrol (ids containing segment IDs and confirmSoloOwner true), analyse (ids of at most 16 retained segments), cluster (confirm true and up to 128 chronological, nonoverlapping ambient speech ids within 300 s), or remove. This lower-level operation returns only state and matching labels with segment times and scores. Use the journal API for talk membership, consent, persistence and removal of journal labels. No embedding read operation exists. Errors include PERMISSION_DENIED, UNLOCK_REQUIRED, ENROL_REQUIRED, NOT_FOUND, INVALID_ARGUMENT (including open talk or unsuitable samples), RESOURCE_BUSY (thermal pause) and UNAVAILABLE. Check status before retrying.

### 隨記 v0.3 cloud titles, gists and text cleaning

Only enable with the owner's explicit permission to send new conversations'
transcript text to OpenRouter and Google AI Studio for Gemini Helium.
No audio. No retrospective upload. The same unlocked trusted-caller gate
applies to key management and the listening sheet's 雲端標題、摘要與逐字稿清理 switch.

```sh
J=content://org.agentos.suiji
content call --uri "$J" --method key/status
content call --uri "$J" --method cloud
content call --uri "$J" --method cloud --arg '{"enabled":true}'
content call --uri "$J" --method cloud --arg '{"enabled":false}'
content call --uri "$J" --method key/remove
```

For provisioning only, stream one credential on stdin to
`content write --uri content://org.agentos.suiji/key/save` from a trusted
secret source. Never put a key in a shell argument, script, log or chat.
Alternatively a trusted Android caller uses ContentResolver.call with
method key/save, null arg and a Bundle containing the String key named
`key`. The input must be a single OpenRouter token (maximum 486 ASCII
characters). After EOF poll key/status. A pipe write is asynchronous.
A rejected write preserves the old setting. No read-back is available.

key/status and cloud return configured, enabled, since (Unix ms or zero),
model, attempted and cached. configured reports local decryption, not account
credit or online validation. key/remove disables future requests and removes
the credential. KEY_REQUIRED means provision before enabling. INVALID_ARGUMENT
covers wrong types or malformed input. PERMISSION_DENIED and UNLOCK_REQUIRED
are SecurityExceptions on the write URI. No provider fallback is permitted.

A conversation must start at or after since and have 120 seconds without
further speech. Processing runs after unlocked sync, including an explicit
sync. No network defers work. Once attempted, a failure leaves local excerpts
without automatic resubmission. Off shows local titles and extracts. Matching
cached results reappear when enabled. For a nonempty day.talks[].gist, the
first citation array contains its zero-based source indices in lines. A
citation links to evidence and does not guarantee model accuracy.

### Engine 7 speech spans and journal 3 evidence

Use the trusted and unlocked commands below. Only change capture settings
while stopped. Do not start recording without the consent screen. Changing
the storage cap may evict files immediately. The default is 524288000 bytes.

```sh
A=content://org.agentos.audio.open-access
J=content://org.agentos.suiji
content call --uri "$A" --method recording/status
content call --uri "$A" --method recording/configure --arg '{"speechOnly":true}'
content call --uri "$A" --method recording/audioState --arg '{"ids":["SEGMENT_UUID"]}'
content call --uri "$A" --method recording/transcribe --arg '{"segmentId":"SEGMENT_UUID","asrModel":"x-asr-zh-en-punct-int8"}'
content call --uri "$A" --method recording/read --arg '{"segmentId":"SEGMENT_UUID"}'
content call --uri "$J" --method correction
content call --uri "$J" --method correction --arg '{"retention":"cap"}'
content call --uri "$J" --method correction --arg '{"enabled":false}'
```

Replace SEGMENT_UUID with an actual ID. speechOnly defaults true. False
stores continuous files. vad only controls activity markers. In speech
mode gaps may be deliberate silence removal or missed speech. list and
transcript expose speech and media. utterances include segmentId, offsetMs,
audioState, model and modelVersion. Legacy values may be null. audioState
accepts 1–200 UUIDs and returns pending, available or deleted by ID.
transcribe with asrModel requires a retained speech file. Omit asrModel for
language zh-CN or en-US. Poll read for transcribing, transcribed or failed.
rawVersions appends each successful local decode. Removing a segment removes
its archive versions. RESOURCE_BUSY requires waiting for the current job
or stopping capture for configuration. MODEL_UNAVAILABLE indicates missing
resources. STORAGE_UNAVAILABLE indicates a storage failure.

Journal lines returns text unchanged, id, source, start/end, segmentId,
offsetMs, audioState (also unknown), model, modelVersion, speech, deviceMedia,
modelMedia, cleaned and corrected. Search checks all three texts and returns
line metadata. In script open pass index and layer default, raw, cleaned or
corrected. Default prefers corrected, then cleaned. Each derived text maps
to exactly one rawId and interval and includes model, createdAt and
promptVersion. Audio correction adds audioSha256 and confidence. Word timings are unavailable. Use speakers with action list for optional
line-level labels. They are estimates or manual tags. Treat deleted audio as
原音已删除，无法核对. Never present generated text as verified speech.

The correction method reads or patches the listening sheet's audio
settings. It is independent of cloud. **Never enable it without separate
explicit authorization to send actual recordings, including others'
voices, to OpenRouter and Google.** The calls field needs additional
explicit authorization for both sides of calls. Both default false.
With authorization use `--method correction --arg '{"enabled":true,"calls":false}'`.
Enabling stores a separately wrapped key usable while locked. Disabling
clears call consent and the wrapped copy. since and callsSince are Unix ms.
Only newly consented closed conversations with synced linked speech are
eligible. Charging, screen off, unmetered validated network and cool device
are required. The engine's private recording/correction bridge allows the
matching signed journal to sample a single sealed span while idle, without
general locked reads. Never retrieve or log the sample.

dailyCapCents is 1–10000 (default 100). usedMicros counts estimated daily
USD millionths including uncertain reservations. last reports none,
reserved, accepted, rejected or failed. retention is cap (default since 隨記 v4), immediate,
or days (days 1–3650 since validation). Cap keeps audio under ordinary
oldest-first engine rotation after correction. Existing explicit choices
survive upgrades. Read `correction` to check the effective setting. A policy change affects
already corrected recordings, even with upload off. Immediate deletion is
irreversible. Failed, skipped and rejected audio stays under the ordinary
storage cap. KEY_REQUIRED means provision first. INVALID_ARGUMENT includes
invalid types, ranges and enabling calls without audio.

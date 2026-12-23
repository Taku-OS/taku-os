# Audio, voice and Assistant interactions

Use the [shell helpers and access rules](../SKILL.md) for these commands.

## Taku Audio settings

The GUI for these settings is Settings › Voice in Taku Agent (`/system-ai?section=voice`; keys in Settings › Account › Voice). Video and call translation use `readTranslation`, `configureTranslation`, `startTranslation`, `stopTranslation` and `setTranslationOverlay` (see the taku-system-ai-settings skill); they are for trusted callers only, and an app gets `PERMISSION_DENIED` for them whatever it is granted.

```sh
taku_call "$V" settings '{"action":"read"}'
taku_call "$V" settings '{"action":"setAudioEnabled","enabled":false}'
taku_call "$V" settings '{"action":"configureReading","language":"zh-CN","voiceId":"zh-CN-local-3","speed":1.0}'
taku_call "$V" settings '{"action":"resetReading","language":"zh-CN"}'
taku_call "$V" settings '{"action":"configureDictation","scope":"assistant-entry","primaryProfileId":"zipformer","fallbackProfileId":null,"language":"system"}'
taku_call "$V" settings '{"action":"resetDictation","scope":"assistant-entry"}'
taku_call "$V" settings '{"action":"selectLiveProvider","profileId":"gemini-live"}'
taku_call "$V" settings '{"action":"saveLiveKey","key":"GEMINI_API_KEY"}'
taku_call "$V" settings '{"action":"removeLiveKey"}'
taku_call "$V" settings '{"action":"selectLiveProvider","profileId":"moss-live"}'
taku_call "$V" settings '{"action":"saveMossKey","key":"MOSS_API_KEY"}'
taku_call "$V" settings '{"action":"removeMossKey"}'
taku_call "$V" settings '{"action":"removeFalKey"}'
```

Use `$V`, method `settings`, JSON `action`. Supply only the fields listed for each action.
Third-party apps need `taku.control` for these actions, and `saveFalKey`, `removeFalKey`,
`saveLiveKey`, `removeLiveKey`, `saveMossKey` and `removeMossKey` are for trusted callers only (root, system, shell,
platform-signed): an app gets `PERMISSION_DENIED` for them whatever it is granted.

| Action | Fields |
|---|---|
| `read`, `removeFalKey`, `removeLiveKey`, `removeMossKey` | none |
| `saveFalKey`, `saveLiveKey`, `saveMossKey` | `key` (trimmed 1–4096 characters, no internal whitespace, control characters or commas) |
| `selectLiveProvider` | `profileId` (`moss-live`, `fal-grok` or `gemini-live`), effective on next open |
| `selectFalModel` | `model` from `fal.models`; needs a readable key |
| `setAudioEnabled` | boolean `enabled`; disabling revokes managed sessions |
| `configureReading`, `resetReading` | `language` (`zh-CN` or `en-US`); configure also needs `voiceId` (shipped choices, `LANG-local-N`) and `speed` (0.5–2.0) |
| `configureDictation`, `resetDictation` | `scope:"assistant-entry"`; configure also requires `primaryProfileId`, `fallbackProfileId`, `language` |

Live Talk's locked-reads switch (`configureLiveTalk`, reported as `live.allowLockedReads`) is documented with the other audio settings in the `taku-system-ai-settings` skill.

Dictation defaults to `zipformer`, null fallback, and `system` language. The other profile is `fal-whisper`. A fallback must differ from the primary, and any cloud route needs a readable key. `language` accepts `system/zh-CN/en-US`; unsupported system language returns `UNSUPPORTED_LANGUAGE`. Existing sessions retain their settings. Full chat dictation uses the same saved settings as the home entry (primary, fallback and language), so choosing `fal-whisper` applies there too.

Read returns `enabled,audioEnabled,systemRevision,audioRevision,reading,dictation,fal,live`. `enabled` (global AI) is read-only here. Dictation backend rows expose availability reasons, processing location, languages and capture/drain limits. `fal` returns `configured,masked,model,models,realtimeAvailable:false,error`; configured means readable, not remotely validated. `KEY_UNREADABLE/MODEL_UNREADABLE` indicate saved-state problems. Replacing/removing keys retains model preference. This API starts no inference/capture and cannot return plaintext keys. Keep real keys out of conversations, task files, logs, Intents and shell history. Enter real credentials in Settings › Account › Voice (Taku Agent). Errors include `INVALID_ARGUMENT`, `UNSUPPORTED_OPERATION`, `PROVIDER_NOT_CONFIGURED`, `SETTINGS_UNREADABLE`, `SETTINGS_NOT_SAVED`, `CONFIG_UNAVAILABLE`.


## Assistant gestures

Double tapping the navigation bar, holding the power button and saying “Hey Taku” require
[device setup](home.md#device-setup) to be complete and the user to have unlocked once since
boot. Authorized requests such as `taku_call "$A" system/open` return `PHONE_NOT_READY`
until then. Inspect the entry with `taku_call "$A" assistant/get` and the wake listener
with `taku_call "$V" settings '{"action":"read"}'`. The saved `wake.enabled` preference may
be true while `wake.state` stays `off`. After first unlock, ordinary screen locks follow
`wake.allowWhenLocked` and existing microphone policy.

```sh
settings get secure navigation_mode          # 2 = gesture (default), 0 = three-button
cmd overlay list | grep navbar               # [x] marks the enabled mode
cmd overlay enable-exclusive --category com.android.internal.systemui.navbar.gestural
cmd overlay enable-exclusive --category com.android.internal.systemui.navbar.threebutton
```

```sh
am start -a android.intent.action.MAIN -n org.agentos.agent/.MainActivity
am start -a android.intent.action.MAIN -n org.agentos.agent/.MainActivity --es threadId THREAD_UUID
am start -a android.intent.action.ASSIST
taku_call "$A" system/open
am start -a org.agentos.action.AI_SETTINGS -p org.agentos.agent
```

```sh
settings get secure assist_touch_gesture_enabled     # unset/0 = off (TakuOS default), 1 = on
settings put secure assist_touch_gesture_enabled 1
```

Taku defaults to gesture mode, using the standard navigation-bar overlay. Quickstep's double tap is built into the ROM. Read `assistant/get` after system assist; `cmd voiceinteraction show` can time out despite opening. Older keyboard links targeting `org.agentos.assistant` redirect to the same Taku AI settings. Legacy `PanelActivity` notifications keep `task_id`; expired tasks open unavailable details. The older bottom-corner swipe is off by default. The platform patch provides hardware voice-key routing.

## Home AI entry and Dynamic Island

```sh
taku_call "$A" assistant/get                         # state (below)
taku_call "$A" assistant/hint '{"expanded":true}' # bottom hint; auto-collapses after 4 s; false closes it
taku_call "$A" assistant/open '{"mode":"text"}'  # or "voice"; shows the island
taku_call "$A" assistant/draft '{"text":"Can you check"}'
taku_call "$A" assistant/ask '{"text":"Find a flight to Kyoto"}'  # steers an active turn
taku_call "$A" assistant/reply '{"suggestionId":"ID"}'  # a reply chip the agent offered
taku_call "$A" assistant/retry                       # checks a pending ID, or retries after confirmed failure
taku_call "$A" assistant/release                     # keep original content and release an unresolved submission
taku_call "$A" assistant/stop                        # interrupt the turn / cancel the queued task
taku_call "$A" assistant/expand '{"full":true}' # read the whole reply; false = ⅓ screen
taku_call "$A" assistant/collapse                    # camera pill while working
taku_call "$A" assistant/dismiss                     # pill if working, otherwise ends the session
taku_call "$A" assistant/open-conversation           # continue in the full chat
taku_call "$A" assistant/resume '{"threadId":"ID"}'  # full chat's collapse: island shows ID, Home comes forward
taku_call "$A" assistant/handoff '{"threadId":"ID","turnId":"TURN"}'  # leaving the chat: follow ID in a capsule, open its result once
taku_call "$A" assistant/reclaim '{"threadId":"ID"}' # the chat shows ID again: cancel the reveal, hide its card
taku_call "$A" assistant/close-input
taku_call "$A" assistant/reset
# Voice (hold to talk, or dictation when the text field is open):
taku_call "$A" assistant/voice-start
taku_call "$A" assistant/voice-finish                # hold: release sends after successful finalization; dictation: appends once
taku_call "$A" assistant/voice-cancel                # revoke this operation; retain the existing draft
taku_call "$A" assistant/voice-to-text               # finish the same capture and append its complete result to Text
```

Home, system gesture and full chat share the native conversation. `assistant/get` projects `entry,island,threadId,working,needsUser,pending,task,error,draft,failedText,online,voice,turn`; `turn` has active/failed state, user text, reply, steps and offered suggestions. Draft attachments appear in `draftAttachmentNames`; `ask` preserves them when sending matching text (empty text allowed with attachments). Different text uses handoff to retain displaced content. `resume` expands the current thread (empty/omitted starts fresh) and brings Home forward unless `home:false`. `open` accepts text or voice. Text open leaves active capture/finalization unchanged; use voice-to-text or cancel first.

Leaving the full chat (Home, Back, Recents) while its turn runs, is queued or is still being sent calls `assistant/handoff`; Agents call it the same way. Home shows a compact capsule while the task is running, then expands the card once when that turn completes, needs the user or fails; a cancelled task opens nothing. A reply ending with a figurine receipt leaves the island to the Assistant's ready reminder: Home asks `figurine/island` once a second (`handoffReminder` in `assistant/get` names the package) and shows nothing once the reminder is posted or viewed; after 10 s without one it claims the island and reveals its card unless the reminder won the claim, and an Assistant without `figurine/island` gets the card at once. Params: `threadId` (required, `[A-Za-z0-9._:-]{1,128}`), optional `turnId` (the turn to wait for), `taskId` (a queued task) and `knownTurnIds` (array of at most 200 turn ids the conversation had before the send; without `turnId`, the first other turn is awaited even if already finished, otherwise the first turn seen running). The chat also hands off when the user leaves while the message is still being sent, as soon as the conversation is known. Result `{handedOff, reason}`: `HANDED_OFF`, or `ALREADY_SHOWN` when Home already shows that thread (after Collapse). `HOME_BUSY` when Home holds another conversation that is working, needs the user or has its card expanded, or Home input, a microphone or Live Talk is active; nothing changes and no reveal happens. The revealed card stays until tapped, swiped up or the chat returns. Home only asks SystemUI to draw it while the screen is on and unlocked; with the screen off, locked, the shade open or in landscape, `revealPending` stays true and Home asks again on unlock and every 3 s while usable. `assistant/reclaim` (the chat shows the thread again) returns `{reclaimed}`, cancels a pending reveal and hides that thread's card. Read `handoff`, `handoffTurnId`, `revealPending` and `islandRequest` from `assistant/get`, and the drawn card from `cmd statusbar island state`. Opening Home input or Live Talk, `open-conversation`, `dismiss`, `reset` and `resume` also cancel a handoff.

On failed send or turn (`THREAD_BUSY`, `THREAD_QUEUED`, `GATEWAY_UNAVAILABLE`, `TASK_FAILED`, `TURN_FAILED`), text is retained/restored without overwriting a newer draft. After 30 s offline the UI reports `NETWORK_UNAVAILABLE` and keeps the request even if the broker still works. Retry checks pending ID before resending; edit with open/draft. `failedText` clears on next send/reset. Other errors: `INVALID_TEXT` (max 16,000 characters), `BUSY`, `NOT_WORKING`, `NOTHING_TO_RETRY`, `SUGGESTION_NOT_FOUND`, `INVALID_ARGUMENT`, `TIMEOUT`, `UNKNOWN_METHOD`. There is no external transcript injection.

### System gesture handle and temporary voice

```sh
taku_call "$A" assistant/app-build '{"threadId":"CURRENT_THREAD","turnId":"CURRENT_ACTIVE_TURN","active":true}'
```

```sh
taku_call "$A" assistant/voice-continue   # Keep talking → existing chat
taku_call "$A" assistant/live-start '{"threadId":"ID"}'
taku_call "$A" assistant/live-toggle-mic
taku_call "$A" assistant/live-set-mic '{"sessionId":"SESSION_ID","muted":true}'
taku_call "$A" assistant/live-set-video '{"sessionId":"SESSION_ID","source":"screen"}'
taku_call "$A" assistant/live-text '{"sessionId":"SESSION_ID","text":"Describe what is on screen"}'
taku_call "$A" assistant/live-get
taku_call "$A" assistant/live-open '{"sessionId":"SESSION_ID"}'
taku_call "$A" assistant/live-stop
taku_call "$A" assistant/voice-finish     # release: finalize and submit once
# Legacy operation without a button on 1-1:
taku_call "$A" assistant/voice-to-text    # finalize into the editable draft
```

Patched Quickstep double-tap opens focused text over the current app; hold starts the selected Taku voice service. Recognition runs only while held; pauses never send. The microphone starts before the speech model or fal key is ready, retaining early audio. During `voice.phase:"Preparing"`, the island shows no listening text or animation; `Capturing` shows “Taku is listening...” and triggers the hold's only vibration, indicating it is time to speak. Releasing stops and finalizes capture, sending a successful nonempty transcript once and leaving the card open for progress and the reply. Releasing before capture starts or with an empty result sends nothing and closes the voice page; errors remain visible. A hold on an idle conversation starts from a clean card: the previous finished turn leaves the session (`assistant/get` `turn` becomes null) and never shows again, even if the hold is cancelled or empty, in which case the island closes. The thread continues, so the next message keeps its context; a running turn, a question or approval stays on the card. Tapping the expanded island card outside suggestion chips runs its primary action (open conversation or missing-fal-key setup); swiping up still collapses it. Cancel revokes undelivered capture. Keep talking enters the same conversation in Live Talk without dropping the active recording. Live utterances resume after the reply; microphone toggles pause/resume and close returns to chat. Hold-to-talk audio stops when leaving foreground or turning off the screen; a connected Live Talk session keeps listening with the screen off or locked (unless Keep listening when locked is off in Settings › Voice, which ends it with `DEVICE_LOCKED`) and continues in the island's Live capsule when its chat leaves the screen; rotation and Keep talking handoff retain capture. The Live Talk panel's video button turns screen sharing on and off; it is enabled only on an active, unmuted MOSS-Live connection. Outside text, Agent voice-start/open(voice) act as the press: recording continues through pauses until voice-finish releases and sends, or voice-cancel cancels. An unfinished hold is cancelled without sending at 120 s. voice-to-text appends into the draft. Failed/partial/cancelled speech never delivers. Overflow retains the full result for recovery.

`assistant/live-start` takes `threadId` (empty begins a new conversation on send); stop/toggle take optional threadId and leave other chats untouched. `voice-continue` requires active (held) recording; `THREAD_UNAVAILABLE` leaves listening open. `assistant/choose-prompt {"text":"PROMPT"}` cancels undelivered capture and opens an editable draft (1–16,000 characters). It does not send.

Recording uses Taku Audio's `assistant-entry` settings. Local Zipformer stays on device; Whisper cloud or an explicitly configured fallback uploads audio to fal for transcription. Fallback applies before capture, not as runtime replay. Cloud bounds: 60 s capture and 100 s finalization. Local drain: 5 s. Transport grace: 3 s beyond the engine deadline. `voice.phase` exposes Preparing/Capturing/Finalizing/Closed and `outcome` exposes success/failure/cancel. `voice.ready` means actual capture and `voice.levels` has up to 48 measured PCM RMS samples. `voice.enginePrewarmed` is true while the home holds a handshaken Engine connection for the next hold (kept while the home is in front, renewed by touching the entry, released 60 s after the last renewal or when the home leaves); it never opens the microphone, and a hold without it is only slower to reach `ready`. Inspect `voice.error` for engine code, e.g. `MODEL_MISSING` or `PROVIDER_NOT_CONFIGURED`. `VOICE_DISABLED` means policy/consumer denial; `NETWORK_FAILED` maps to `VOICE_NETWORK_FAILED`, provider/processing timeouts to `VOICE_TIMEOUT`, invalid credentials to `VOICE_AUTH_FAILED`, and provider/rate failures to `VOICE_PROVIDER_UNAVAILABLE`. Voice commands return `DEVICE_LOCKED` until awake/unlocked.

Check recording permission with `cmd appops get org.agentos.audio RECORD_AUDIO` and `dumpsys package org.agentos.audio`. Use Settings › Voice › Allow microphone or `pm grant org.agentos.audio android.permission.RECORD_AUDIO` as shell; `pm revoke` revokes. Missing permission yields `PERMISSION_DENIED` / `VOICE_PERMISSION_REQUIRED`. On Mac, `adb -s SERIAL emu avd hostmicon` enables host mic forwarding and `hostmicoff` disables it; Android cannot inspect or change macOS consent. Nonzero PCM levels verify input reception.

`assistant/app-build` takes the current `threadId,turnId` and boolean `active`. Set false on completion. It toggles presentation only; only actual app builds may show a compact pill (also while handed off from the chat). Errors: `INVALID_ARGUMENT`, `STALE_TURN`, `NOT_WORKING`. Read `buildingApp,appBuildTurnId` and `cmd statusbar island state` (`compactVisible`).

Live Talk works like a phone call: it is connecting, in the call, or ended. Locking the phone or
turning off the screen never ends or pauses a connected Live Talk. The Keyguard Action Gate
(D3) blocks phone actions and private task details until unlock, video is masked, and the locked
capsule contains no captions, private history or task details and offers Stop only. Android must
allow the normal microphone foreground-service promotion; a refused promotion on the first
connection yields `FOREGROUND_REQUIRED`. No alternate service-start or permission bypass is used.
Without working AEC the session runs in turn-taking, as when unlocked.

The chat waveform button starts Live Talk with one tap. The Live Talk panel
displays the provider disclosure during the session.

Use these `assistant/live-*` operations for Agent access. Direct Audio Engine starts,
stops and binds (including `ACTION_PROMOTE_LIVE`) require the signature permission
`org.agentos.audio.USE_AUDIO`; the signed TakuAgent requests it and performs the
foreground start. Shell/root audio protocol calls keep the existing protected CLI
bridge. A raw `am start-foreground-service` is not a replacement for `live-start`.

`live-start` accepts the visible chat's `threadId`. Pass `""` for a new chat.
The first successful connection binds a new chat to a conversation. Read the assigned
`threadId` from `result.liveTalk` and use that ID for subsequent operations. An
initial connection failure creates no call record. Repeating `live-start` for the same
active or connecting session returns its current state. During automatic recovery,
wait for the Audio Engine. After closure, `live-start` opens a new session.
Muting stops microphone upload while keeping playback and the connection active.

`live-set-video` requires a nonempty `sessionId` and `source` (`none` or `screen`); starting
`screen` requires an unlocked device. Screen sharing always starts off, for every provider and
every connection: only the user turns it on (the session's video button or `live-set-video`).
The model can turn sharing off, mute, or stop Live Talk directly via `taku_agent` (subject to
the Keyguard Action Gate). Video works only with MOSS-Live (`VIDEO_UNSUPPORTED`
otherwise, or when that connection has no video stream). Read `result.liveTalk.video`
(`source`, `active`, `masked`, `reason`, `phase`): `phase` is `off`, `switching`, `active`, `paused`,
`masked` or `error`; `masked:true` with `DEVICE_LOCKED` or `FLAG_SECURE` means frames are withheld for
privacy, `NETWORK_THROTTLED` (`phase:"paused"`) means video paused for a slow network while audio
continues, and a refused request reports `phase:"error"` with its error code as `reason`. Screen
sharing dynamically resizes on orientation/resolution changes (such as full-screen landscape games).
`live-text` sends typed text (1–12,000 chars) to an active, unmuted Live Talk session and returns only
after Taku Audio accepted it; otherwise it fails with the engine's code (`INVALID_PARAMS`,
`SESSION_CHANGED`, `TIMEOUT`, or `LIVE_CONNECTING` while connecting or reconnecting: send the text
again once `connection.phase` is `connected`). Call it off the main thread.
`live-open` opens the unlocked call in chat. Pass the current `result.liveTalk.sessionId`
from `live-get`. For a Hey Taku call this creates the conversation if needed, even before
speech. A simultaneous first utterance and tap share one `threadId`. On `THREAD_UNAVAILABLE`
the call continues. Retry with the same ID. `DEVICE_LOCKED` requires unlocking first.
`SESSION_CHANGED` means the call ended, changed, or has no eligible conversation.
A missing or non-string ID returns `INVALID_ARGUMENT`.

`live-get` returns the same snapshot without changing anything, including `result.liveTalk.connection`
(`phase`, `attempt`, `maxAttempts`, `rttMs`, `quality`, `uploadQueueBytes`, and `timings`), `error`, and `lastError`
(retained across `closed`). `connection.timings` is the breakdown of the latest connect attempt, kept after a
failure and after close: `entry` (`chat`, `keep_talking`, `reconnect`,
`unmute`), `ok`, `failure`, app stages `createThreadMs`, `preConnectMs`,
`bindAndCapsMs`, `spareClient`, `configRefreshMs`, `configCacheHit`, engine stages `credentialMs`, `dnsMs`, `tcpMs`,
`tlsMs`, `wsUpgradeMs`, `connectionReused`, `attachRttMs`, `configureRttMs`, `updateRttMs`, `resumeRejected`,
`attempts`, `audioIoStartMs`, `routeMs`, `recordAecMs`, `trackMs`, `audioParallel`, `audioWaitMs`, `videoStartMs`,
`totalEngineMs`, and `totalConnectMs` (milliseconds; a stage not reached, or skipped by a pooled connection, is null).
Taku Audio's `audio.session.status` carries the engine part as `connectTiming`, also after a failed connect.
Distinct failure codes include `PROVIDER_BILLING` (HTTP 402 / insufficient
credits), `PROVIDER_AUTH_FAILED` (401/403), `PROVIDER_RATE_LIMITED` (429), `PROVIDER_NOT_CONFIGURED`,
`PROVIDER_PROTOCOL_ERROR`, `CONNECT_TIMEOUT`, `NETWORK_FAILED`, `PERMISSION_DENIED`, `AEC_UNAVAILABLE`,
and `DEVICE_LOCKED`. For every provider the Audio Engine handles reconnects.
During recovery, `lifecycle:"active"` and `connection.phase:"reconnecting"` mean
the call is still running. Wait for `connection.phase:"connected"` or a terminal
`lifecycle:"closed"`. A closed call with `endReason:"call_interrupted"` previously
connected. `endReason:"connect_failed"` means the initial connection failed.
Read `error` for the cause. Start a new call with `live-start` only after closure.
Billing/auth/config/protocol failures never auto-retry. `lockScreenMode:true` means the phone is locked: every
delegated `submit`, `steer`, `cancel` and `confirm` is refused with `state:"blocked"` and
`code:"UNLOCK_REQUIRED"`, while `status` and `history` answer as usual (they only read), and a finished task is announced only
as "A background task has finished. Unlock your phone to see the details." (a task waiting for the
user as "A task needs your input. Unlock your phone to answer it."); its result or question is spoken
after unlock. While the user shares the screen, a MOSS-Live
`submit` may ask to attach it: Live Talk takes one still image (secure windows black) and sends the task
through `live/sendMessage`; when the screen is not shared, masked, locked, a sensitive app
(payments, banking, wallets, password managers, authenticators, Taku Vault) or an app blocked for
workspaces is in front, or assistant screenshots are off, the task goes as text only and the receipt says so. MOSS-Live delegates new tasks through
its async tool `taku_agent_submit` (`execution_mode:"async_effect"`): the model says it is on it and
the conversation goes on with no receipt; when the task finishes or asks the user something, its
outcome answers that call and the model speaks it in full. If the call can no longer carry it (more
than 110 s old, cancelled by the provider, a reconnect, or a refused answer), the
outcome is announced as an ordinary task update. While locked the call carries only the lock-screen
notice. With MOSS-Live, delegated task state changes and throttled live execution steps (`progress` from `live/task-read`) are shared with the model as silent context (omitting task IDs and step details while locked), so it can perceive progress without interrupting. `progress` names a step by its tool or command only, never its arguments (`Running curl`, `Opening an app`, `Searching the web`), a page by its host alone without `user:pass@`, and leaves out agent messages, reasoning summaries, plan steps and questions that look like a one-time code or credential. Live Talk sends the model's structured `text` argument directly for `submit`, `correct` and `steer` (falling back to the confirmed spoken transcript only if blank). The model ends Live Talk itself with `taku_agent` `stop` (MOSS-Live, Gemini Live and Grok Voice alike) when the user asks to hang up, end or be quiet; this takes the same path as the End button (the island capsule goes, the microphone and video are released, delegated tasks keep running). With `silent:true` ("闭嘴", "shut up", "be quiet") it closes at once, even if the user has started speaking again, and sends the model no receipt, so nothing more is said; otherwise the receipt goes first and the session closes 300 ms later. `stop` is allowed while locked. Turning off sharing is `video` `none`, which does not end the session. The model has no mute: the user pauses their own microphone with the mute button (chat or island capsule), which does not end the session either. The model's actions are `submit`, `correct`, `steer`, `cancel`, `confirm`, `status`, `history`, `video` and `stop`. When Live Talk opens on a conversation it reads that chat's recent turns (user messages and final replies, at most 24 turns and 12,000 characters) from the Agent gateway beside the connection, never delaying it: read in time, they are the open's history; read later, MOSS-Live and Grok Voice receive them as silent context that they do not answer, and again after each engine reconnect; Gemini Live gets them with its next normal connection (such as the provider's periodic connection replacement or resuming after a pause), never in the middle of the current one. MOSS-Live is also told the session's task IDs, since only it has `status` and `history`. While locked, Live Talk only restores earlier chat context, answers status and history, and speaks finished task results if locked reads are allowed (Taku Audio `live.allowLockedReads`, on unless the user turned it off; an unreadable value counts as off); otherwise it speaks only a notice without the result, which follows after unlock. Otherwise those tools return `UNLOCK_REQUIRED`, and the Agent gateway enforces the same switch on Live Talk's reads: `live/task-read` returns task state only (no result, progress or question text, `unlockRequired:true`) and Live's `readSession`/`readTaskDetail` (`live:true`) fail with `UNLOCK_REQUIRED`. Finished tasks whose outcome was reported leave the task list but stay queryable: `status` with their `taskId` still answers (the 20 most recent are kept), and a `status` for the latest task lists them. MOSS-Live history supports `scope:"session"` for the current conversation, newest turn first, and `scope:"task"` for a task in one of this Live Talk's conversations. Task history includes the result and steps; the gateway projects the steps like `progress` (tool and command names, page hosts, no arguments, one-time codes or credentials). `limit` (1–50, default 10) caps turns. The receipt is `state:"history"` with `page:{content,hasMore,nextCursor,offset,totalLength,truncated}`; `content` is a 2,400-character slice of one JSON text, and `cursor:nextCursor` returns the next slice of the same snapshot (`HISTORY_CURSOR_EXPIRED` asks for a new query). A query whose JSON text exceeds 1,000,000 characters keeps only its beginning (never splitting a surrogate pair), so it is not complete JSON: every page then has `truncated:true` and `fullLength` (the length of the whole text; `totalLength` is what was kept), and the last page is answered with code `HISTORY_TRUNCATED`, saying the rest was not returned. Ask a narrower query (a smaller `limit`, or `scope:"task"` for one task). Otherwise `truncated` is `false` and the last page says the history is complete. Gateway `readTaskDetail` returns `threadId`, `turnId` (only when the task's own runtime record names it), `reply`/`resultAvailable`/`resultCode` to trusted Taku callers. Completed tasks always announce their outcome aloud in an unlocked session (including vibrate mode), falling back to a completion summary when a completed action produces no final reply text.

`live-set-mic` requires a nonempty `sessionId` and a JSON boolean `muted`. A repeated
setter with the same target state makes no change. `live-stop` accepts an optional
`sessionId` and `threadId`. `live-toggle-mic` accepts an optional `threadId`.
Wrong IDs return `SESSION_CHANGED`. Missing or mistyped required fields return
`INVALID_ARGUMENT`. Chat starts require an unlocked device and the visible chat.
Resuming a connected session requires an unlocked device.

Once connected, Live Talk keeps running for its own thread when the chat leaves the
screen (Home, another app, Collapse) or when another conversation opens; only
`live-stop`, the panel's close or Back, or ending from the island stops it; locking the phone or
turning off the screen does not. A chat session still connecting or handing off from Keep talking ends
instead.
While it runs without its chat, the island shows a separate Live capsule
(notification tag `taku-island:live`, read it with `cmd statusbar island state`):
the capsule text is `Live`, `Listening`, `Speaking`, `Muted`, `Sharing`,
`Connecting` or `Reconnecting`, and its card offers Open chat (`live_open`), Pause/Resume mic
(`live_mute`, only while active) and End (`live_stop`). With a Chinese system language the capsule,
card and buttons are Simplified Chinese (for example `实时`; 打开对话, 暂停麦克风/恢复麦克风, 结束);
the action keys stay the same. Agents use the
same `live-set-mic` and `live-stop` methods. Automatic reconnect continues while the chat is off screen. The errors are `DEVICE_LOCKED`, `HOST_REQUIRED`, and `VOICE_UNAVAILABLE`
when Taku Audio is absent. Audio Engine errors appear in `result.liveTalk.error`.
`PROVIDER_NOT_CONFIGURED` means the selected provider's key is missing or
unreadable. `PROVIDER_AUTH_FAILED` means the provider rejected the key. For
either error, update that provider's key in Settings › Account › Voice before reconnecting.
`PROVIDER_REMOVED` means the session's key was removed.
`result.liveTalk.setup` is `fal` when the failure is a missing fal key for Grok
Voice (`PROVIDER_NOT_CONFIGURED` or `PROVIDER_REMOVED`). It is null for every
other failure, including a missing Gemini Live key. With `setup:"fal"` the chat
prompts for the key and shows Add fal key next to Reconnect. Add fal key, in the
prompt or the panel, opens the fal connection card, the same page as
`ai-setup/open {"service":"fal"}`. Save
the key there, then repeat `live-start`. If the engine refuses the open request
before naming a provider, Live Talk asks Taku Audio's settings read which key is
missing. In that case `setup` arrives in a later snapshot with a higher
`sequence`. A reconnect or stop discards the answer.
Other errors include `NETWORK_FAILED` and `RESOURCE_BUSY`. A voice session that just ended keeps the
microphone until its recognizer finishes loading, so Live Talk and dictation ask Taku Audio again for
up to 8 s while the open is refused with `RESOURCE_BUSY`, and report it only after that. Between those retries no open is outstanding, so Live Talk taking the microphone over then ends the dictation at once instead of waiting for an Engine answer.

Missing echo cancellation no longer ends Live Talk. `result.liveTalk.duplex` is
`full-duplex` or `turn-taking`. In `turn-taking` the microphone stays open but the
engine ignores it while a reply plays and for 400 ms after, so speak after Taku
finishes; barge-in is not available. `result.liveTalk.degradedReason` says why:
`AEC_UNAVAILABLE` (the device has no AEC), `AEC_ENABLE_FAILED` (AEC could not be
enabled for this session) or `AEC_STOPPED` (AEC stopped mid-session; the session
switches without reconnecting). It is null in `full-duplex`. The chat shows the
same notice.

`assistant/get` and Live Talk actions return the same `result.liveTalk` shown by the GUI.
It is null before the first session. Read `sessionId`, `threadId`, `sequence`, `generation`,
`lifecycle`, `provider`, `connectedAt`, `capabilities` (`{screenShare}`), `endReason`, `muted`, `capturing`, `speech`, `playback`, `input`, `output`, `transcript` (`[{id,role,text,final,at}]`),
`levels`, `task`, `error`, `setup`, `duplex`, and `degradedReason`. `provider` is the effective `moss-live`, `fal-grok` or
`gemini-live` returned by the Audio Engine. It is null until the engine
accepts the open request for that connection. `liveTalkDisclosure` names the
provider while that connection is in use and explains the selection otherwise.
Lifecycle values are `connecting`, `active`, and `closed` (all three providers reconnect inside the Audio Engine and run continuously in background and while locked; `connectedAt` is the wall-clock epoch ms when the call first connected and persists across reconnects). In-call mute (`live-set-mic`) stops user microphone upload only while keeping the call connection and AI speech playback alive. Calls auto-hangup after 10 minutes of inactivity (`endReason:"idle_timeout"`), or close with `endReason:"call_interrupted"` if the engine exhausts reconnect retries, or `endReason:"connect_failed"` if opening failed before connecting.

Completed (connected) Live Talk calls are persisted as call records in the originating conversation and returned both inside `readSession` (as `liveCalls` and inline `liveCall` turns) and via open access:
```sh
taku_call "$D" live/calls '{"threadId":"THREAD_UUID"}'
```
`live/calls` uses the same third-party App Permission Center rules as chat messages (`taku.control`, default `deny`). Each record contains `{callId, threadId, title, startedAt, endedAt, durationSec, provider, endReason, transcript:[{role,text,at}]}`. Up to the latest 8,000 characters of each call transcript are injected into subsequent chat turns and Live Talk sessions in that conversation; archiving the conversation preserves the records and a confirmed deletion removes them. The client saves up to 400 finalized entries per call (12,000 characters each). Check `lastError` for `LIVE_CALL_SAVE_FAILED` if saving failed. Pending records are retried by call ID when Live Talk opens again.

`playback` exposes a local response ID and state. `input` has
`itemId`, `text`, and `final`. `output` has `responseId`, `text`, `final`, and
`source:"generated"`. Generated subtitles have no sample-aligned timestamps.
`task` carries `requestId`, `taskId`, `turnId`, `state`, `version`, `error` and `progress` (the latest bounded execution step while running, null when terminal). `tasks` lists every
task the session tracks, oldest first, with the same fields: when the user asks for something
new while a task still runs, the running task keeps going in the background and the new one
starts in its own conversation (at most 8 tasks; a ninth is refused until one finishes, and a new
submit is also refused with `RESULTS_PENDING` while 8 finished results still wait to be reported;
unreported results are never dropped). Each
background outcome is announced once, and so is each distinct question a task (main or background)
asks the user: `live/task-read` reports the waiting request's identity as `pendingKey`, so a second
question asked right after the first is announced too, while re-reading the same one is not. Ordinary
background steps stay silent context. A finished result the user has not heard yet (for example, it
arrived while they were speaking) stays tracked when they delegate something new, and a refused or
failed `steer`, `correct`, `cancel` or `confirm` leaves its task reported. By voice, the model can `submit` a task, `steer` a running
task (sent to its exact running turn; a task still queued without a turn takes the read-only
correction path instead), `cancel` only on an explicit cancellation, ask for `status` (refreshes active tasks via read-only `live/task-read` and returns observed states, live progress and task outcomes directly to the model: a single task's whole stored result, up to 2,400 characters, or 600 characters each when several tasks are summarized; a result counts as reported only once the provider confirms it received the reply; a mute or reconnect before that leaves it to be announced), and `confirm` only two kinds of
answer: picking one of a `phone/askUser` question's options, and an explicit spoken cancellation
of a `phone/confirmAction`. Confirming a high-risk action, `phone/action/requestApproval`,
free-text questions and secret answers are always answered on screen. Read the
original chat for full task replies, references, approval and user-input requests. An
uncertain receipt is reconciled with its original ID. Only a verified `readOnly` task
can be automatically replaced. If replacement is blocked, use the original chat.
`voice-continue` requires an active hold. A handoff that cannot open the
thread reports `THREAD_UNAVAILABLE`.

Grok Voice uses the shared fal key. Gemini Live uses the separate key managed by `saveLiveKey` and `removeLiveKey`; MOSS-Live uses the separate key managed by `saveMossKey` and `removeMossKey`. Third-party apps cannot save or remove any voice key, even with a `taku.control` grant (`PERMISSION_DENIED`). Removing a key ends sessions that depend on it. Provider selection takes effect on the next open, including reconnect, with no automatic fallback. Until the user selects a provider, the default follows the keys present each time it is read: a MOSS key gives `moss-live`, otherwise a fal key `fal-grok`, otherwise a Gemini key `gemini-live`, and no key at all `fal-grok`. Saving or removing a key never stores a selection, so adding a MOSS key to a fal device moves an unselected default to `moss-live`. `selectLiveProvider` always stores the choice, even one equal to the current default, and a stored choice wins over every later key change. Settings `live.profileId` reports the selection and `live.configured` reports whether its key is readable. `live.gemini` and `live.moss` expose `configured`, `masked`, and `error` whichever provider is selected. Each error is null or `KEY_UNREADABLE`. Any provider can be selected before saving its key. Translation model selection is independent.

### Full chat dictation and reply playback

```sh
taku_call "$A" assistant/chat-voice-get
taku_call "$A" assistant/chat-voice-start '{"threadId":""}'
# Use the integer operationId returned by start or get. The value 1 is an example.
taku_call "$A" assistant/chat-voice-finish '{"operationId":1}'
taku_call "$A" assistant/chat-voice-cancel '{"operationId":1}'
taku_call "$A" assistant/reply-speak '{"threadId":"THREAD_UUID","replyId":"REPLY_ID","text":"Reply text to read aloud."}'
taku_call "$A" assistant/reply-stop '{"threadId":"THREAD_UUID","replyId":"REPLY_ID"}'
```

Open the target chat first; use `threadId:""` for the new-chat draft. Responses are `{dictation,speech}`. Dictation uses the saved dictation settings (local Zipformer or fal Whisper, as configured; a cloud route uploads the audio to fal) and appends only a successful result to the original selection if draft revision still matches. Finish/cancel require the current integer `operationId`; stale IDs leave current capture alone. `speech` is null or contains thread ID, reply ID, phase (preparing/speaking/failed) and error. Speak at most 12,000 readable characters. Stop is scoped to the exact reply/thread. Starting capture stops playback; leaving chat releases both. Errors: `CHAT_NOT_VISIBLE`, `DEVICE_LOCKED`, `VOICE_BUSY`, `VOICE_UNAVAILABLE`. A failed recording's engine code (e.g. `PROVIDER_NOT_CONFIGURED` when fal Whisper is chosen without a key, `MODEL_MISSING`, `NETWORK_FAILED`) is in the dictation outcome; cloud capture has the same 60 s bound as the home entry.

Gesture producers use `gesture/event` with `action:"prepare"`, `id` (8–128 ASCII letters/digits/underscore/hyphen), optional `source` (system default, desktop, agent), and device uptime `time` (use `SystemClock.uptimeMillis()`). Then `gesture/activate {"id":"ID"}` acknowledges UI readiness. `move,heartbeat,end,cancel` take matching id, strictly increasing integer `sequence` starting at 1, and uptime time. Move adds finite `x,y` and positive `width,height` in full-window pixels. System heartbeat is 500 ms; 3 s lease and 120 s cap apply only while held. End chooses Cancel/Keep talking by release zone, otherwise finalizes and sends. End/cancel before readiness prevents late mic opening. Wrong/old/repeated events have no effect. Competing gestures return `VOICE_BUSY`; future or >5 s old timestamps return `STALE_GESTURE`. Invalid values return `INVALID_ARGUMENT`; stop retrying that gesture after `TIMEOUT`. Read `assistant/get.gesture` (id, source, phase, sequence and times), `holdZone,voiceContinuous,voicePaused`.

Replace the example time with current device uptime in milliseconds.

```sh
taku_call "$A" gesture/event '{"action":"prepare","id":"my-gesture-001","source":"agent","time":1234567}'
taku_call "$A" gesture/activate '{"id":"my-gesture-001"}'
```

### Current screen outfit

Interpret the intent of the user's spoken or typed message. When they want to see themselves wearing clothing on the current screen, open the Outfit confirmation in this turn. No fixed command or keyword is required. This applies to gallery photos, shopping pages, chat images and video, including TikTok. Keep the source app open. Do not just describe the look, route clothing to `assistant/character-request`, or start a LIVE observer. Reserve the character flow for an explicit request to become a character. Respect negations and distinguish an actual preview request from a question about price, sizing or how the feature works.

For a request to wear clothing visible on screen, including “帮我换装我想试穿这个衣服”, call `taku_outfit.try_on_outfit` once in this turn. Use no arguments for a sweater or an unspecified top. Supply only the optional `target` for a specific garment type. Home checks the current frozen image and the Outfit service. No message attachment, ID lookup or shell command is needed. Leave the crop for the user and never tap **Try on**. If the tool reports no screen, ask the user to invoke Taku on the clothing again. Do not retry a missing reference through another route.

Use `prepare_meeting_look` only when the user explicitly wants styling for an interview, Zoom or a video meeting. A photo, a suit or a request to change clothes alone gives no meeting intent. If that tool was called by mistake for a visible garment and returns `MEETING_LOOK_UNAVAILABLE`, continue immediately with `try_on_outfit` in the same turn. The failure concerns only the meeting tool. Do not claim that screen try-on is unavailable or ask for another picture on that basis. For an actual meeting request, keep the meeting intent and report any meeting-specific limitation.

For a submitted screen request, Home checks `content call --uri content://org.taku.tryon.api --method outfitStatus` independently after the native meeting tool reports `MEETING_LOOK_UNAVAILABLE`. While the same reference is unclaimed, `assistant/get` can include `outfitReference.readiness` (`checking`, `ready`, `setup_required` or `unavailable`). The check does not consume the image, authorize a card or start a camera. Requesting the card checks availability again. Use the compatibility steps below for a visible garment if the native outfit tool is missing.

For diagnostics, `content call --uri content://org.agentos.agent.home-assistant --method assistant/outfit-mcp --arg '{"jsonrpc":"2.0","id":1,"method":"tools/list"}'` lists the native tool. Only the active tool call in the submitted turn can request a card. A mismatched turn or missing screen returns an MCP tool error. Unknown fields or targets return `-32602`.

Use the following compatibility instructions only when the native tool is not installed.

1. Call `assistant/get` first and inspect the complete JSON without shell filters. A greedy pattern can drop `outfitReference` while keeping `outfitTryOn:null`. That null only means no card is open. If a card exists, check its `requestId`, `phase` and `message` instead of opening another. Otherwise use `outfitReference.invocationId` from this invocation. The frozen screen belongs to the open input and then its submitted turn. Its metadata includes `sourcePackage` and `input`. A null `expiresAtElapsedMs` means the reference lasts for this input or turn, even after two minutes. Closing the keyboard after submission does not end the turn. A missing message attachment does not invalidate `outfitReference`.
2. Call `assistant/outfit-request` once with that exact ID while the turn is active. Infer `target` from what the user wants to wear. Omit it for an unspecified top. Do not guess a type or ask the user to repeat a command in a prescribed form.
3. A success returns `phase:"confirming"`, `requestId`, `sourcePackage` and `message`. Leave the card for the user to review. End your reply without waiting for a tap. Never tap **Try on** for the user, including via UI automation, or bypass the card with a direct start command.

| Examples of user intent | Optional `target` |
|---|---|
| 我想要换成这个衣服 · 帮我看看这件穿我身上怎么样 · put me in that outfit | omit (defaults to `top`) |
| 试试这件外套 · 我想穿她的夹克 | `jacket` |
| 帮我试穿这件西装 · show me in his blazer | `suit` |
| 衬衫 · T-shirt | `shirt` |
| 开衫 | `cardigan` |
| 卫衣 | `sweatshirt` |

```sh
taku_call "$A" assistant/get
# Example for “试试这件外套”. Substitute only the ID from the preceding read.
taku_call "$A" assistant/outfit-request '{"invocationId":"ID_FROM_THIS_INVOCATION","target":"jacket"}'
```

Only `invocationId` and the optional supported `target` are accepted. Other fields or unknown types return `INVALID_ARGUMENT`. An unclaimed reference expires on completion, cancellation, replacement or timeout. If missing, changed, expired or blocked, ask the user to reopen the image and invoke Taku with assistant screenshots allowed. Never substitute a later screenshot, an attachment, a different invocation or a fabricated ID. To cancel an open card at the user's request, use `taku_call "$A" assistant/outfit-cancel '{"requestId":"ID_FROM_THIS_CARD"}'`.

Read `assistant/get.outfitTryOn.target` and wait for `selectionSource`. Home looks for a matching top locally in the frozen image. With `automatic` the card shows one crop for review. With `required` there was no reliable unique match. If `candidates` lists multiple matching rectangles, the user can tap one outlined garment. They can also drag the corners to frame a top and tap **Use crop**, or cancel. Each candidate has `left`, `top`, `right` and `bottom` in the same coordinates as `selection`. Only use those coordinates with `assistant/outfit-select` when the user identifies a specific choice. The displayed rectangle is only a starting area. Never choose an arbitrary garment. A user-adjusted selection reports `manual`. The user can use **Adjust crop** before tapping **Try on** or **Not now**. Never click on their behalf. `assistant/outfit-confirm` returns `USER_CONFIRMATION_REQUIRED`. A cancelled, stale or expired card cannot start a preview. `BUSY` means to leave the current operation alone. `NO_FRESH_REFERENCE` needs another invocation, `STALE_REQUEST` means the request changed, and `OUTFIT_UNAVAILABLE` includes a readiness message.

The editable crop is in `assistant/get.outfitTryOn.selection` after the card image loads. `width` and `height` are the encoded image dimensions, which can differ from display pixels. On an explicit request to adjust the box, use `assistant/outfit-select` with the current `requestId` and integer `left`, `top`, `right`, `bottom` in those pixels (right and bottom exclusive). Keep at least 128 pixels on each axis and stay within the image or the call returns `INVALID_ARGUMENT`. The user can review and change the selection on the same card. This operation cannot start a preview.

After confirmation, Try-On can request permissions or guide model setup. The selected image and front-camera video are used for a possibly billable cloud preview of up to 60 seconds. Read `content://org.taku.tryon.api` via `status` or `diagnostics`. On supported devices, Taku Agent shows **Preparing…** in the system island using `ai-working`. **Minimize** folds the waiting card. **Stop try-on** ends the attempt.

Only a decoded result frame proves the preview is live. Its first result opens a movable floating window that stays in `preview` until the user chooses another presentation. Full screen is optional. Try-On shows a **Live** countdown when the user minimizes the running preview. Use `minimize`, `expand`, `fullscreen` or `stop` for an existing preview. For a screen outfit, `retry` returns `confirmation_required`. If interrupted, the user can choose **Review item** and tap **Try on** again within the original confirmation window. Do not import the image into the user's editor draft, call start again, or retry automatically.

### TikTok character try-on

Use the native character confirmation for requests such as “Change me to this character”, “Turn me into this character”, or “帮我换成这个角色”. Clothing-only requests use [Current screen outfit](#current-screen-outfit). The user can invoke Taku by holding the bottom navigation handle on the video, waiting for the listening cue, speaking, and releasing, or by double-tapping on the video and sending the request from the opened input.

Read `assistant/get` first. Use `assistant/character-request` only when `characterReference` is present and its `sourcePackage` is TikTok (`com.zhiliaoapp.musically` or `com.ss.android.ugc.trill`). This reference comes from the real system invocation on the user's screen. If the reference is absent or the request returns `NO_FRESH_REFERENCE`, ask the user to invoke Taku again from the video. A screenshot attachment or a synthetic gesture cannot supply this reference.

```sh
taku_call "$A" assistant/get
taku_call "$A" assistant/character-request '{}'
```

Send an empty JSON object unless a short label is useful. The only supported field is `label`, an optional string of up to 60 characters (the displayed label is limited to 48). A successful request returns `phase:"confirming"`, `requestId`, `sourcePackage`, `label` and `message`. On that response, stop and wait for the user to tap **Try on** or **Not now** on the card. The request itself only opens the confirmation. It does not open the camera or start a model session. If the call returns `BUSY`, leave the existing confirmation in place. On `CHARACTER_UNAVAILABLE`, explain the returned reason.

`assistant/get.characterReference` exposes only the source, input mode and expiry. `characterTryOn` exposes `requestId`, `phase`, `label` and `message`. Only the user's **Try on** selection hands the reference to Taku Try-On, which can open the front camera and start a billable model session. Direct `assistant/character-confirm` calls return `USER_CONFIRMATION_REQUIRED`, and the Island command also requires the user to confirm through the card. A trusted Taku caller, system, root or ADB shell can call `assistant/character-cancel` with the current 32-character lowercase hexadecimal `requestId`. A cancel for a replaced request returns `STALE_REQUEST`. An expired reference cannot start a preview.

### Open-access boundary and request behavior

Audio, Feed events, widget actions, alarms/media and voice can expose personal data or act on the device. Check the per-provider permission policy and Android runtime restrictions. Gesture IDs only sequence operations. SystemUI supplies the native island; `listeningHeaderHost:"unavailable"` means its ROM provider is absent. Use `cmd statusbar island state` for renderer/native readiness, visible text and suggestion count, and `cmd statusbar island action 'KEY' '{"id":"ID"}'` for card actions that allow Agent access.

### Native assistant card dismissal

Use `cmd statusbar island collapse` for the same presentation dismissal as the accessible Dismiss action or upward swipe. Read back `presentation.card` (null) and `presentation.reason`. Collapse leaves tasks and voice running; use `assistant/voice-cancel` to stop input separately. New explicit interaction increments `assistant/get.expansionRequest`; passive updates honor dismissal. See the installed Taku Island skill for its provider and Quickstep recents.

### Live Talk privacy choices

Locked reads decide whether Live Talk may restore chat history and read task results, progress
and questions while the phone is locked. They are on until the user turns them off in Settings › Voice
→ Live Talk; Agents use the same `configureLiveTalk` setting, documented in the
`taku-system-ai-settings` skill. Screen sharing has no default: it starts off in every
conversation, and only the user turns it on. Locking the phone never ends the conversation.

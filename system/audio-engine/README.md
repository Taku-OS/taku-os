# Taku Audio

Experimental media translation has Kotlin direct Kotoba/Grok paths and a local-ASR/cloud-text/local-TTS path. Open Taku Audio → Video translation · Experimental, select the playing application, language direction, captions/speech and original-audio mode. Kotoba/Grok upload audio to fal using device BYOK. `local-hybrid` keeps audio local and sends only finalized text to the configured system text model. The scope is the whole app UID (including all browser media). `fal-whisper` adds experimental segmented captions: short WAV files go to fal temporary storage and Whisper, then recognized text goes to the configured system text model. It only supports CAPTIONS + KEEP, creates no TTS/player and is not a realtime speech profile. The native UI and fal settings expose it; Kotoba remains the default. This is not yet a completed S3 acceptance.

Open **Taku Audio** from a Home page to manage fal and open translation settings. The existing **Realtime translation · Ready** floating entry opens the media settings directly. Starting a session replaces the entry with the live caption window; stopping returns the idle entry. Closing the floating window is done from **Close overlay** in settings and persists until **Open overlay** is used. The session is owned by `MediaTranslationController` in the audio process: finishing or recreating the settings page does not stop it, and reopening settings attaches to the same session and restores its real mode, target app, languages, model, voice and output/disclosure. The provider-default lookup never overwrites an active request. The call and video pages share one overlay switch through `OverlayPreference`. Media preferences keep the app, languages, model, voice and output mode independently of call settings.

`audio.session.open` also accepts `purpose: "MEDIA_TRANSLATE"`, `profileId: "fal-kotoba" | "fal-grok" | "local-hybrid" | "fal-whisper"`, `language`, `targetLanguage`, `targetPackage`, `output: "CAPTIONS" | "SPEECH"`, and `originalAudio: "KEEP" | "REPLACE"`. Caption-only sessions require KEEP. Kotoba uses its model voice/speed. Grok exposes five voice IDs; local-hybrid uses per-language Kokoro voices and reading defaults. Hybrid currently supports English/Chinese. Text events are marked `textKind: "target"`; PCM and keys stay inside the engine. Finish commits the input tail and waits for the provider completion event and consumed playback, with a finite deadline; close cancels.

Paid direct-model smoke: `adb -s emulator-5582 shell am instrument -w org.agentos.audio.tests/.FalDirectProbe`. It requires the existing synthetic PCM fixture and device BYOK, and does not certify quality or speaker output. `tests/media-smoke.mjs` additionally requires the separate synthetic media fixture playing behind the visible developer host; it exercises capture, model, playback and release. Use `-e model whisper` on the same direct probe for Whisper captions, or `TAKU_MEDIA_PROFILE=fal-whisper` for the same media runner. That runner now stops its synthetic player in `finally`; do not leave a looping fixture audible. These are explicit network tests, outside routine unit tests.

Kotlin audio host shared by the Agent composer, completed-reply reading, and the JS SDK/CLI. The independent, platform-signed `org.agentos.audio` APK owns local ASR/TTS, microphone/playback resources, connection-owned sessions and a root-owned policy subscription. Local dictation/reading keep audio and inference on device; the experimental Kotoba profile uploads selected app audio to fal.

S1/S2 are under acceptance. Emulator microphone lifecycle, local inference, reading/playback, native reply controls and preference roundtrips have passed. Representative human quality, physical speaker checks, Android 17/Pixel 9 and ROM integration remain pending. S3 direct fal/media is under acceptance; call routing is implemented and under real-app acceptance; ROM integration and complete continuous-conversation acceptance remain pending. The fal adapters consume device BYOK through the private configuration socket; hybrid requires a configured system text generation model.

See the [spec](../../docs/audio-engine-spec.md), [implementation progress](../../docs/audio-engine-progress.md) and [public request Schema](../../spec/audio.schema.json).

ROM source integration and local acceptance are documented in [ROM.md](ROM.md). Full Pixel ROM/OTA and physical-device acceptance remain separate gates.

## App settings and on-device Agent access

The existing `org.agentos.audio` package has the **Taku Audio** launcher entry. Its home page contains fal key management, the translation default model, voice enablement, and links to desktop voice input, video translation, call translation, local reading, and audio status. Adding the app entry uses Android launcher discovery. Existing Home placement and audio preferences remain in place.

The icon uses Memory's original Taku brand vector. The hub, reading, translation, and status pages follow `MemoryUi` and Memory's settings layout through the app-local `AudioUi`: the same colors, typography, cards, actions, and system-bar treatment. Labels use English defaults and Chinese resources selected by Android's app locale.

The GUI and the standard Agent endpoint use the same settings commands and root configuration owner. `configureLiveStandby`, `configureWake` and `configureLiveRobot` are patches. `configureLiveStandby` takes any non-empty subset of `enabled` (Boolean), `hotTimeoutSec` (Integer 5-120), `coldTimeoutSec` (Integer 15-600) and `lockScreenWakeEnabled` (Boolean); `configureWake` takes any non-empty subset of `alwaysOnWake` (Boolean), `wakeMode` (`keyword` or `speech`) and `keywords` (one or both of `Hey Taku` and `嘿 Taku`; when present it replaces the whole list). A field left out keeps its saved value: the configuration service merges under its own lock, validates the merged settings and returns the full snapshot, so sending every field still works. No field, an unknown field, or a field that is `null`, of another type or outside its own range is `INVALID_ARGUMENT`. Every switch and dialog of the Taku Audio page sends one request carrying only what the user changed (the standby timeouts are one choice and travel as a pair), so a page left open cannot put back a value the Agent saved meanwhile. `configureWake` also arms or disarms the listener to match the merged `alwaysOnWake`; when arming fails, only the fields that command changed are set back. The engine applies wake commands one at a time (read, save, arm, undo), so that undo never replaces a value another caller saved after it.

While the Taku Audio page is in front it follows the configuration service's subscription. Each pushed snapshot, the first one after subscribing included, is compared with the `systemRevision` and `audioRevision` of the settings the page shows; when they differ the page reads the settings again, at once or after the request it is busy with, so a change made by the Agent or a `content call` shows up on the open page. A repeated push (the service's keepalive) and the push for the page's own save cause no read. The page also reads when it returns to the front. The configuration service has four subscriber slots and notices a closed subscriber only at its next write (the 10 s keepalive at the latest), so the page keeps one subscription per engine process: a page that returns within 12 s (rotation, a child page and back) takes over the open stream, and the stream is closed 12 s after the last page left. The page therefore holds at most two slots, one live and one the service has yet to notice.

```sh
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"read"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"selectFalModel","model":"grok"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"setAudioEnabled","enabled":true}'
am start -n org.agentos.audio/.AudioHomeActivity
```

`Bundle.result` contains `{ok:true,result:...}` or `{ok:false,code,message}`. The snapshot includes voice policy, revisions, reading profiles, and the fal configured state, masked key, model catalog, and configuration error. Saving a key does not authenticate it with fal. Settings reads and saves make no provider inference requests and do not depend on OpenRouter. The full command and error contract is in the preinstalled [system AI settings instructions](../assistant/assets/skills/taku-system-ai-settings/SKILL.md).

Desktop voice input saves `primaryProfileId` (`zipformer` or `fal-whisper`), `fallbackProfileId` (null or the other profile), and `language` (`system`, `zh-CN`, or `en-US`) under `assistant-entry`. Use `configureDictation` with all three fields and `scope:"assistant-entry"`, or `resetDictation` with that scope. The GUI and Agent use the same root file and validator. Settings reads expose resolved system language, default provenance, errors and backend prerequisites without starting recognition. Corrupt preferences are reported as unreadable instead of displayed as defaults.

The desktop opens `DICTATION` with `settingsScope:"assistant-entry"`; explicit language/profile and other purposes cannot be combined with that scope. Defaults remain local Zipformer, system language and no fallback. Explicit fal Whisper dictation transcribes the source audio without translation or a text model. Cloud capture is bounded to 60 seconds and finalization to 100 seconds. Local finalization is bounded to 5 seconds. Backend metadata exposes the absolute drain deadline. A saved fallback is selected once before capture for missing models, unsupported language or a missing fal key; runtime failures do not replay audio to another backend. Full chat and unscoped SDK requests retain their existing defaults.

Dictation `Level` events report microphone PCM RMS loudness normalized from -60 dBFS to 0 dBFS into 0..1, measured over 100 ms windows. The desktop and Agent share the same bounded history with `levelSource:"pcm-rms"`; text arrivals do not drive the waveform. fal Whisper transcribes successive non-overlapping audio ranges during capture and publishes their accumulated text as replaceable previews. After capture, one whole-recording transcription replaces the preview, including an empty final result. One serial worker coalesces pending audio, so application-submitted preview audio is bounded to one recording duration plus the final recording. This is incremental file transcription, with updates dependent on provider completion.

The key and selected model stay in the existing root credential store. Public settings cannot retrieve the runtime key; its private engine channel and session access remain separate. The launcher and settings passed offline GUI/Agent checks on an isolated copy of the existing Android 17/API 37 AVD, including invalid-request preservation, corrupt-file recovery, and retained key/model/reading data across APK replacement. These checks do not certify cloud authorization, translation quality, physical calls, or a new ROM build.

### Live robot logs

Taku Audio → Live robot logs shows the in-memory Gemini robot log. Scroll up for earlier events or tap Latest.
Read and clear the same log from Android shell with the following commands.

```sh
R=content://org.agentos.audio.open-access
content call --uri "$R" --method robotTrace --arg read
content call --uri "$R" --method robotTrace --arg 16
content call --uri "$R" --method robotTrace --arg clear
```

Use the returned next ID instead of 16 until next equals last. Pages contain up to 16 rows with id,
timeMs (Unix milliseconds) and text. Clear removes all rows. IDs restart on process restart.
The oldest rows expire after 8192 rows or 2 million characters. The dropped count shows evictions.
Robot transcripts, model requests, tool data and receipts may be sensitive. No raw media, private
reasoning or authentication headers are collected. Do not share logs without checking the contents.
The caller needs trusted access or a taku.control grant (PERMISSION_DENIED otherwise).
Invalid cursors or nonempty extras return INVALID_ARGUMENT.

### Shared Gemini Live and Astra robot session

Gemini Live stays in the foreground. It talks to the user, conveys intent and can start a clear
first action immediately. Astra works in the background to break goals into steps, revise a motion
and ask Gemini for clarification. Both use the same Pixel executor. Either can stop a motion.
A conversational interruption alone does not cancel the task. Use the robot stop control for an
immediate halt. Treat a tool request as a proposal until the gateway acknowledges it, and check
the final receipt before reporting completion. The paired MCU runs the individual movements.

Gemini is the only voice. Background observations, motion calls and their receipts update private
context without requesting a new spoken turn. Astra can use report_progress(message, continue_goal)
for a meaningful milestone or verified outcome, and robot_ask_user for a clarification. Gemini
receives these when the channel is quiet. Private here means internal to the session. Provider
sharing still applies and the diagnostic log includes internal events.

For task tools, use operation=append to queue a step or operation=replace to revise the current plan.
A tactical robot_stop with continue_goal=true requests reassessment after a confirmed stop and a new
view. A user emergency stop takes precedence. robot_ask_user sends a question to Gemini for the user.
These are model tools within the Live session. They do not expose a new Android motion endpoint.
Astra receives a rolling window of up to 12 camera frames and up to 128,000 text characters within
2,048 observations. Older observations expire. A long session can outlive the original goal text.
Use Live robot logs to correlate the original tool call ID with its receipt and any replacement.

In Taku Audio → Robot remote control, save a separate OpenAI API key and enable **Plan with Astra**.
Use Gemini Live and a paired robot with the rear camera. Start a new Live session after changing
settings. The Audio Engine keeps the event stream on the phone and calls Google and OpenAI over
the network. Enabling this shares conversation text, robot tool traffic, telemetry and camera frames
with OpenAI. The board needs neither cloud key. The switch defaults to off. Saving or replacing a key
turns it off again. The saved key is encrypted with an app-specific Android Keystore key.

The same controls are available via the Audio provider. Import from stdin with tracing disabled,
then poll read until configured. Key import is asynchronous. Use remove first before a replacement
if you need a fresh false-to-true confirmation. Never put a key in a command argument.

```sh
V=content://org.agentos.audio.open-access
content call --uri "$V" --method astra --arg read
content write --uri "$V/astra/key" < "$PRIVATE_KEY_FILE"
content call --uri "$V" --method astra --arg read
content call --uri "$V" --method astra --arg enable
content call --uri "$V" --method astra --arg disable
content call --uri "$V" --method astra --arg remove
content call --uri "$V" --method robot --arg status
content call --uri "$V" --method robot --arg stop
```

Read returns only configured and enabled. These describe stored settings, not cloud connectivity.
Use an ASCII OpenAI key starting with sk- (16–1024 non-whitespace characters). Invalid imports
leave the old value intact. Root, system, shell and platform-signed components may change credentials
and sharing. Other apps need taku.control for read and cannot write. Errors include PERMISSION_DENIED,
ASTRA_NOT_CONFIGURED, INVALID_ARGUMENT, SETTINGS_NOT_SAVED and CONFIG_UNAVAILABLE.
Gemini receives live audio; Astra receives the available transcription. Neither provider exposes
its private reasoning. Use structured drive, turn, side_step, gesture, recovery, routine and stop
tools. The gateway does not need to parse natural language. Odometry is relative, can drift and does
not establish arrival. Sensors absent from the board cannot be inferred from simulator truth.

## Build and checks

Use JDK 17+, Android SDK platform/build-tools 36, and a Kotlin JVM compiler (`TAKU_KOTLINC` selects it). Existing local compiler/dependency caches are reusable.

```sh
bash system/audio-engine/test.sh
python3 system/audio-engine/tests/overlay-lifecycle-device.py --serial emulator-5582
bash system/audio-engine/build.sh --with-tts
bash system/assistant/build.sh
npm test
```

`--with-tts` prepares the optional Kokoro pack; a clean build without it prepares recognition only. An already prepared TTS pack is preserved. Preparation verifies pinned archives/notices and writes a separate manifest with per-file hashes. Kotlin/sherpa native runtime and notices are packaged in the APK; weights stay in `out/model-pack`. ASR-only resources are about 96.27 MB; the combined ASR/Kokoro pack is 522,853,769 bytes. These are unpacked development-resource sizes, not APK sizes or RAM use.

For an authorized rooted development emulator:

```sh
python3 system/audio-engine/install.py --serial emulator-5582
```

The installer checks source/device hashes, installs the module/CLI bridge, stages and replaces only its model directory, and keeps one previous model directory for development rollback. It preserves user accounts/preferences. The updated assistant APK and root Broker must also be deployed through the existing development workflow; the installer does not change the running Broker or its mounts.

## Native and JS access

`out/audio-client.jar` provides `AudioClient`, typed `AudioRequest`, and the higher-level `AudioReader`. Connect/callbacks run on the main thread; inference, recording and playback use engine workers. Kotlin/Java callers can use typed requests or JSON. JSON fields omitted from SPEAK requests inherit saved voice/speed preferences; concrete typed request values are per-request overrides.

Direct native clients must request `org.agentos.audio.USE_AUDIO` and share the engine's signing certificate. Android checks this signature permission for **all** starts, stops and binds of `AudioEngineService`, including `ACTION_PROMOTE_LIVE`; a rejected caller gets `SecurityException` before service dispatch. TakuAgent and the native assistant request it. Live promotion still calls `startForegroundService` directly from the foreground TakuAgent process so the while-in-use attribution path is preserved. The 30-second unclaimed-promotion cleanup is a lifecycle safeguard, not authorization. Shell/root keep the existing DUMP-protected `AudioBridgeReceiver` bootstrap and peer-UID-checked socket; they do not need a new unprotected binding service. Update TakuAgent together with the engine when installing this permission change. See [the focused security review](../../docs/audio-live-promotion-security.md) for the threat model and device checks.

Taku Audio → Audio status opens a read-only page showing local model resources, permission/feature prerequisites, current resource use and media volume. It never opens an audio session or changes volume. `audio.capabilities` accepts optional `purpose` and `language` filters; these select `availability` entries, while existing compatibility fields (voices, mediaProfiles, defaults and permission summary) remain global. Each entry reports `available`, `unavailableReasons`, required/missing permissions and model readiness. These are local prerequisites; source capture, remote authorization and network connectivity are checked when starting. A request that arrives before the engine has the settings (a process started for this call, or the configuration service gone) waits up to 3 s for them. It is then answered from the saved settings, or fails with `CONFIG_UNAVAILABLE` and the reason the service could not be read; it never reports the default Live provider or `consumerAuthorized:false` in their place. `resourceState` shows busy/purpose/profile/phase, whether the lease belongs to the caller, and the previous release result within the current service lifetime. It contains no session ID, other caller identity, transcript or PCM. A Stopping lease remains busy until resource release.

Only capabilities/open/append/finish/close/status are registered. DICTATION supports Zipformer and fal Whisper; SPEAK uses Kokoro. Text chunks are numbered from zero, limited to 500 characters and accepted in order. Native reply reading supports both completed replies and live sentence input. It sends completed sentences through one reading session and waits for chunk playback before advancing. Code/markup filtering remains in the native reply view; the incomplete final sentence waits for reply completion. Pending client input is bounded to 12,000 characters. No arbitrary PCM, paths, endpoint URLs or credentials are public inputs.

An open `requestKey` deduplicates within the caller connection and the retained 32-session window. Identical replay returns the same handle (including a completed one); conflicting content is rejected. Append retains the last 32 accepted indices; identical replay does not synthesize twice. No automatic reconnect/replay is performed.

Open/status expose the selected profile/language/voice/speed. Events carry device monotonic timestamps captured when the event is created, not when a UI later renders it. Closed confirms resource release; accepted input is not the same as completed playback. The native realtime entry uses a separate internal compatibility lease and is not advertised as a local model.

Native composer behavior: partial text previews, final segments enter the bound draft, edit/send/thread/navigation/hide cancel, and long-press microphone selects Chinese/English. Completed assistant replies have reading/stop controls; tools, plans, code blocks and raw Markdown markup are not submitted as speech. Starting dictation stops active reading first. Long-press reading or use Taku Audio → Local reading for voice/speed settings. Preferences are held in the root-owned `ai/audio-settings.json`, updated through the shared GUI and Agent settings operation, and apply to the next session.

Media/call sessions opened without `profileId` use the fal model selected in Taku Audio (`AudioProfiles.defaultMedia`; calls fall back from captions-only Whisper to Kotoba). Parameter validation checks the same resolved profile, so an unsupported combination fails as `INVALID_PARAMS` before opening.

`Closed.reason` for call translation reports the actual cause: `CALL_ENDED` (target stopped call capture or the audio mode changed), `CAPTURE_SILENCED`, `CALL_STATE_UNAVAILABLE`, `CAPTURE_FAILED` (capture path broke), or the model's own code such as `QUEUE_BACKLOG`. Configuration failures from the Broker keep their reason: `PROVIDER_NOT_CONFIGURED` (missing/unreadable fal key), `POLICY_REVOKED` (system or voice AI paused), `TEXT_TRANSLATION_FAILED`, `CONFIG_UNAVAILABLE`. The fal settings object (`fal` in the config snapshot, `falSpeech` in the Taku AI read) carries `error`: `null`, `KEY_UNREADABLE` or `MODEL_UNREADABLE`; an unreadable file reads as not configured instead of failing the read.

Capabilities can be queried with the engine stopped and no visible developer host:

```sh
node sdk/cli/taku.mjs call audio.capabilities --transport adb --serial emulator-5582 --params '{"purpose":"SPEAK","language":"en-US"}'
```

The shell/root bridge uses a DUMP-protected bootstrap receiver to bind inside the application. The temporary binding is released after the last authenticated socket disconnects, or if startup receives no socket. This does not open recording/playback. `app_process` cannot directly bind as an Android application process. CLI **audio sessions** still need an explicitly visible device host:

```sh
adb -s emulator-5582 shell am start -n org.agentos.audio/.AudioHostActivity
node sdk/cli/taku.mjs call audio.capabilities --transport adb --serial emulator-5582
node sdk/cli/taku.mjs audio dictation --transport adb --serial emulator-5582 --params '{"language":"en-US"}'
node sdk/cli/taku.mjs audio speak --transport adb --serial emulator-5582 --params '{"language":"zh-CN","text":"你好，这是本地朗读测试。"}'
```

Ctrl-C finishes a dictation tail or cancels reading. Leaving the host cancels developer sessions. ROMs deliver the bridge at `/system_ext/etc/taku-audio/taku-audio-bridge.jar`; development installs use `/data/local/tmp/taku-audio-bridge.jar`. Native business callers use Binder; CLI uses a persistent root/shell-only socket into the same runtime. Unix peer/Binder identities and connection ownership determine access; a session ID alone is insufficient.

```js
const client = new TakuClient({transport: 'adb', serial: 'emulator-5582'});
const events = client.audioEvents(); // Subscribe before opening.
try {
  const session = await client.call('audio.session.open', {purpose: 'SPEAK', language: 'en-US'});
  await client.call('audio.session.append', {sessionId: session.sessionId, index: 0, text: 'Hello.'});
  await client.call('audio.session.finish', {sessionId: session.sessionId});
  for await (const event of events) {
    if (event.data.sessionId !== session.sessionId) continue;
    if (event.data.kind === 'Closed') break;
  }
} finally {
  await events.return();
  client.close();
}
```

Create a new event iterator for a later session after breaking a for-await loop; JavaScript closes that iterator on break. One transport can remain connected across sessions. Slow event consumers close with an explicit error; audio/transcripts are not persisted by the engine.

## Verification

```sh
TAKU_OS_SERIAL=emulator-5582 node system/audio-engine/tests/device-smoke.mjs
TAKU_OS_SERIAL=emulator-5582 node system/audio-engine/tests/speech-smoke.mjs
python3 system/audio-engine/tests/composer-smoke.py --serial emulator-5582
bash system/audio-engine/tests/build.sh
adb -s emulator-5582 install -r system/audio-engine/out/AudioEngineTests.apk
adb -s emulator-5582 shell am instrument -w org.agentos.audio.tests/.ReadingSettingsProbe
adb -s emulator-5582 shell am instrument -w org.agentos.audio.tests/org.agentos.assistant.ReadingUiProbe
```

The microphone/speech smokes require AudioHostActivity visible. They check actual recording/synthesis/playback lifecycle, ownership, conflicts, deduplication and cancellation. `ReadingUiProbe` renders a synthetic completed reply with the production view, filters Markdown/code, and restores the original page without creating an Agent turn. `ReadingSettingsProbe` verifies actual root preference save/read/revision/error behavior and restores an absent preference as absent.

`RecognitionProbe` separately exercises the production StreamingRecognizer using prepared synthetic PCM16 mono/16kHz files `/data/local/tmp/taku-audio-incoming.pcm` and `taku-audio-outgoing.pcm`. These fixture checks do not certify human ASR/TTS quality. `policy-smoke.mjs` requires the freshly compiled NativeSocketProbe at `/data/local/tmp/taku-audio-native-probe.jar`; it disables the voice switch during recording, checks revocation, then restores its previous effective value.

The mediaPlayback foreground service and focus lifecycle follow the [Android audio-focus requirements](https://developer.android.com/media/optimize/audio-focus). Model configuration follows the [official sherpa-onnx Java API examples](https://github.com/k2-fsa/sherpa-onnx/tree/master/java-api-examples); actual supported quality/voices require the project's separate acceptance.

## Experimental call and continuous modes

Taku AI → Call translation · Experimental opens the same native setup with independent incoming/outgoing models and voices. Establish the selected app's call first. `CALL_TRANSLATE` uses `language` for the remote language and `targetLanguage` for the local language; outgoing reverses them. Set `output: "SPEECH"` and `originalAudio: "REPLACE"`. Optional `outgoingProfileId`, `outgoingVoiceId`, and `outgoingSpeed` control that direction. Both directions share one audio lease; a fal direction requires device BYOK. The two-UID route and a short connect/cancel check passed; WeChat/LINE spoken quality has not been verified.

Tap Continuous conversation beside the Agent microphone for the experimental half-duplex mode; the microphone long-press menu also retains this entry. Enable only with an empty draft and no active task. Speech endpoints automatically use the original Agent submission, filtered reply sentences are read locally, and the next listening turn begins after playback release. Tap Leave conversation or the microphone to exit. Synthetic speech has reached local ASR, the real Agent submission and local reply playback. One synthetic native roundtrip has now passed including automatic return to listening. Human/device acceptance remains pending. The preserved Codex realtime entry separately requires an OpenAI API Key and is outside this local ASR/text Agent/local TTS path.

Long-press Continuous conversation (or the microphone menu) to explicitly choose **Interruptible · Experimental**. The default click still uses half-duplex. This option uses `audio.session.open` with `purpose: "SPEAK", interruptible: true`; normal reading leaves it false. The engine owns ASR, microphone, enabled device AEC and TTS under one resource lease. The first recognized speech stops queued/output reading; the same recognizer keeps the entire interruption through its final phrase. Events are `Interrupted` → final source `Text` → `Closed` with `reason: "interrupted"`, `completion: "incomplete"` for the interrupted reading and a separate release result. No replacement listening session is opened while the old capture remains active. The original Agent task is asked to stop; its terminal snapshot, rather than cancellation acceptance, gates the next automatic submission. Failure or a 5-second task-settlement timeout preserves the final phrase in an empty original-thread draft and exits the mode.

This option requires local ASR/TTS resources, microphone permission and AEC that can actually be created/enabled. Missing AEC is explicitly unavailable; it does not silently fall back to simultaneous unprocessed recording. Capabilities expose experimental `speechInterruption` metadata; `echoCancelerAvailable` is a platform declaration, not proof of echo suppression or recognition quality. Real speaker echo, false interruptions and interruption latency have not passed acceptance. No recording/playback test was run for this addition; related lifecycle/contract checks and compilation are separate evidence.

### Whisper silent-input boundary

Before any file upload/transcription, `WhisperSignalGate` checks each 16 kHz PCM range.
It removes the DC component from 20 ms windows and requires at least 100 ms above the
180 RMS floor, including a 60 ms run. Empty PCM, near-silence, DC offsets and isolated
startup clicks return an empty transcript without contacting FAL. Previews and final
recognition use this same gate; words are never blacklisted. This is an energy floor,
not a general speech/noise classifier. Audible speech still uses `fal-ai/whisper`.
`WhisperSilenceProbe` exercises the actual transcriber with silent inputs and an invalid
credential, confirming it returns before network authentication. The authoritative
`assistant/get.voice` state and ordinary audio events continue to expose the result.

Whisper transport interruptions receive at most one retry per HTTP request, within the original
final drain deadline. Authentication/protocol failures are not retried. A transient preview
failure retains the unprocessed PCM and waits for additional audio; it does not terminate capture
or busy-loop. Final recognition must still succeed before any transcript is submitted. Safe logs
include only the provider host and exception type, never credentials, audio addresses or text.
`WhisperNetworkProbe` checks timeout recovery and non-retryable authentication offline; its
explicit `-e mode live` mode uploads `/data/local/tmp/taku-voice-check.pcm` using the device's saved
FAL credential. Supply synthetic test audio only. It reports the real transcript and elapsed time.

## Live Talk robot mode

With a Live provider whose `robot` capability is true selected (`moss-live` or `gemini-live`),
`live.robot.enabled` on, a robot address and a saved robot token, Live Talk
declares five extra tools (`robot_execute_motion`, `robot_recover`, `robot_play_motion`,
`robot_gesture`, `robot_stop`) and runs them inside this process against the robot gateway
(`taku-robot/1`, HTTP/JSON). They never become `Tool` events and never reach Taku Agent. With robot
mode off none of this exists: no tools, no prompt text, no heartbeat, no HTTP call, no `Robot` event.

What a Live provider supports is one table, `AudioProfiles.liveProviders` in
`contract/org/agentos/audio/AudioContract.kt`. The engine, the settings read, `audio.capabilities` and
Live Talk all decide by it, and nothing else compares profile ids to find out what a provider can do.
The settings read returns it as `live.providers`, keyed by profile id, and `audio.capabilities`
carries the same object under `live.providers`; its `live.video.providers` lists the providers
with a video source (`["gemini-live","moss-live"]`). The table is read-only: it has no setting, no
action and no permission of its own.

| Profile | `camera` | `screen` | `robot` | `videoTransport` | `maxCameraFps` | `standby` | `engineReconnect` | `silentContext` |
|---|---|---|---|---|---|---|---|---|
| `fal-grok` | false | false | false | `none` | 5 | false | false | false |
| `gemini-live` | true | true | true | `jpeg_frames` | 1 | false | false | false |
| `moss-live` | true | true | true | `encoded_stream` | 5 | true | true | true |

`videoTransport` is how the picture leaves the phone: `encoded_stream` is an H.264 or VP8 stream,
`jpeg_frames` is single JPEG pictures. `maxCameraFps` is the most camera pictures per second the
provider takes in; `live.robot.fps` stays within it. `standby` covers hot and cold standby and the
always-on wake word. `engineReconnect` means the driver replaces a lost connection by itself.
`silentContext` means the driver can give the model a context note during the conversation without
a turn.

`live.robot` (`endpoint`, `token`, `fps`, `enabled`) belongs to the phone, not to a provider.
Switching between `moss-live` and `gemini-live` with `selectLiveProvider` keeps the address, the
token, the frame rate and the switch, and applies to the next Live Talk session.

- Settings (`content://org.agentos.audio.open-access`, method `settings`):
  `{"action":"configureLiveRobot","enabled":true,"endpoint":"http://192.168.1.20:8785","fps":4}`,
  `{"action":"saveRobotToken","key":"<token>"}`, `{"action":"removeRobotToken"}`.
  `configureLiveRobot` is a patch: it takes any non-empty subset of `enabled` (Boolean), `endpoint`
  (String) and `fps` (Integer 1-5), for example `{"action":"configureLiveRobot","fps":5}`. A field
  left out keeps its saved value; the configuration service merges under its own lock, validates the
  merged settings (`enabled:true` with no address saved is refused) and returns the full snapshot. No
  field, an unknown field, or a field that is `null` or of another type is `INVALID_ARGUMENT`. Each
  control of the robot section in Taku Audio sends only the field it changes (clearing the address
  also sends `enabled:false`). The address is
  `http|https://host[:port]` only; plain `http` is accepted for loopback, RFC 1918, link-local and
  `.local` hosts. The token commands are credential commands (trusted callers only); the snapshot's
  `live.robot` shows `tokenConfigured` and `tokenMasked`, never the token. The address decides where
  that token is sent, so setting, changing or clearing it is limited to the same trusted callers
  (UID 0/1000/2000, the engine itself, platform-signed apps); an app with the `taku.control` grant
  may send `configureLiveRobot` without `endpoint`, or with the saved address, to change `enabled`
  and `fps`. Changes
  apply to the next Live Talk session. A running session stops the robot and ends its robot mode
  when robot control is turned off, a Live provider without the `robot` capability is chosen, or the
  address or token changes.
- Method `robot` on the same provider: `status` returns `{state, reason, endpoint, enabled}` (`state`
  is `off` when robot control is off or incomplete, else the link state below); `stop` sends
  `/api/robot/stop` now (up to three tries, 250 ms apart) and returns the gateway's answer or
  `ROBOT_UNREACHABLE`, `ROBOT_UNAUTHORIZED`, `ROBOT_DISABLED`, `ROBOT_NOT_CONFIGURED`.
  `ROBOT_DISABLED` means `live.robot.enabled` is false or the selected Live provider's `robot`
  capability is false (`fal-grok`). With a robot
  session running the stop leaves before any settings or token read. Trusted callers pass; other apps
  need `taku.control`.
- IPC `audio.live.robot` `{sessionId, action:"stop", reason}` is the GUI/Agent emergency stop. Live
  events gain `{"kind":"Robot","state","reason","motion"}` with `state` one of `connecting`, `ready`,
  `moving`, `fallen`, `stopped`, `unreachable`, `unauthorized`, sent on change only.
- Safety: the phone feeds the robot's 2.5 s watchdog every 0.8 s only while the Live connection is
  ready. It sends a stop at once when Live Talk ends or fails, loses or replaces its connection, enters
  standby with a motion running or cold standby, is muted, the phone locks, or the picture stops; when
  the model calls `robot_stop`; and when the user says a stop word while the robot moves. "The
  picture stops" covers every way the camera's frames stop reaching the provider while the robot
  moves: the capture ends or fails, the source is switched, upload congestion pauses video
  (`NETWORK_THROTTLED`), a privacy mask withholds the frames, or no frame was sent for 3 s although
  the camera is on. Each loss sends one stop. "Moving"
  includes a call that was answered while its motion runs on (a looping routine, a walk that
  outlasted its call; see Ownership), from the moment it is answered, and what the gateway reports
  (`is_moving`, `active_task`). A task that can no longer be polled is stopped, when it is the task the
  gateway accepted last, and so is the robot when a task command got no usable answer from the
  gateway (see Ownership). A heartbeat is not sent while
  the driver's worker thread is dead or has not gone round its loop for 2 s.
- Heartbeat timing: a heartbeat leaves every 0.8 s whether or not the one before it was answered.
  The ticker thread only keeps time and hands each heartbeat to a worker (at most three wait for an
  answer at once, since a request gives up after 2 s); a stop that is repeated goes out on a stop
  thread, and the pairing token and the record of an ended task are read on other threads. So a
  healthy gateway sees heartbeats 0.8 s apart also while one answer is slow or lost, and 1.6 s
  apart (plus the time to open a connection) when one request never arrives; it takes three in a
  row that never arrive (2.4 s) to reach the 2.5 s watchdog. The answers are taken in the order
  the heartbeats left: one that comes back after a later heartbeat's is dropped.
  `tests/robot/RobotHeartbeatTest.kt` measures this on the real clock with the production threads
  and gateway client against a local gateway.
- Stop delivery: every stop is tried up to three times, 250 ms apart, on its own thread and
  connection. From the moment a stop is issued no heartbeat is sent until the gateway has
  acknowledged a stop; once the tries are spent each heartbeat tick has the stop sent again instead, on a stop thread. A
  stop that cannot get through therefore ends in the robot's own watchdog (2.5 s), the link state is
  `unreachable` meanwhile, and no new command starts behind it (`ROBOT_UNREACHABLE`,
  `stop_unconfirmed`).
- Order: robot commands are sent to the gateway one at a time in the order the model issued them. A
  `robot_execute_motion`, `robot_recover` or `robot_play_motion` call that a newer one replaced before
  it was sent is never sent (its answer is `outcome:"preempted"`). Following a started task to its
  end, heartbeats and stops do not wait in that line. `robot_gesture` carries `expected_stop_epoch`
  like the task routes, so the gateway refuses one that arrives after a stop (`409
  superseded_by_stop`, answered as `ROBOT_STOPPED`).
- Ownership: who holds the robot is the order in which the gateway accepted task commands, never
  what the model asked for last. `RobotOwnership.kt` holds the rules, and `RobotFastPath` only
  carries out what it decides. A task call is in one of these states:

  | State | Meaning |
  |---|---|
  | Queued | taken in, not sent yet |
  | Submitting | on the wire, outcome unknown |
  | Owning | the gateway accepted it last: it holds the robot, and its call waits for the task's end |
  | Detached | answered while its task runs on (a looping routine is answered when it starts, a task still running after the 100 s wait as "still executing"): the call is over, the motion still holds the robot |
  | Replaced | the gateway accepted a later task command |
  | Stopped | a stop was issued, or one made at the robot was seen, while it was on the wire or held the robot |
  | Refused | the gateway refused it; whatever held the robot before still does |
  | Lost | no usable answer came back for its submit, so it may be running |
  | Dropped | never sent: replaced while queued, cancelled, or a stop came first |
  | Done | its task is over |

  A call and the motion it started end at different times. The call ends when the provider has its
  answer or gives up on it; the motion ends at the gateway, when it finishes, is replaced or is
  stopped. A Detached call holds the robot exactly like an Owning one and is as healthy: it runs
  because the user asked for it, and nothing that happens to another call stops it. Its end is
  learned from the heartbeat: a heartbeat sent after the call was answered that shows no
  `active_task` and `is_moving:false` ends it. The model then gets a late result (next item).

  A newer task command that is queued or on the wire is the "command on its way". Two things wait
  for its outcome and nothing else: a stop that is owed, and the answers of older task calls.

  | Event | Who holds the robot afterwards | Stop | Answer of the call |
  |---|---|---|---|
  | the model issues a newer task command | unchanged | none | older commands still Queued will be dropped (`preempted`, quiet) |
  | the gateway accepts a command | that command; the previous holder is Replaced | an owed stop is cancelled; if the provider cancelled this command while it was on the wire, the stop is owed again | given when its task ends; answers held back for it are released quietly |
  | the gateway refuses a command | unchanged | none of its own | the refusal, aloud |
  | a submit gets no usable answer | unknown | owed | `ROBOT_UNREACHABLE`, aloud |
  | a task ends at the gateway | nobody, if it held the robot | none | holder: its result, aloud; Replaced: quiet |
  | a task's poll fails | unchanged | owed if it held the robot | holder: `ROBOT_UNREACHABLE`, aloud; Replaced: `preempted`, quiet |
  | the provider cancels the holder | unchanged | owed | none |
  | the provider cancels a command on the wire | unchanged | sent at once when no healthy task (followed or Detached) holds the robot and nothing is on its way; else owed once the gateway accepts it or its answer is lost | none |
  | a call is answered while its task runs on | unchanged: it is Detached and holds on | none | "looping" or "still executing", aloud |
  | a heartbeat shows a Detached call's motion over | nobody | none | no tool answer; its late result is told to the model once (below), unless a stop, a replacement, a cancel or a lost connection came first |
  | the provider cancels a queued command | unchanged; the command is dropped | none of its own (it did nothing at the gateway); a stop already owed that waited for this command is sent now | none |
  | the provider cancels the id of a Detached call | unchanged | none once its answer was sent (the call is not pending any more; `robot_stop` ends the motion); owed, as for the holder, while its answer is still held back | none |
  | the provider cancels a Replaced or finished call | unchanged | none | none |
  | a stop (user, lifecycle, picture, `robot_stop`, or one owed here) | nobody | this stop | commands accepted before it are dropped (`ROBOT_STOPPED`); a result that asked for a next step, and an answer the model does not have yet that says the motion goes on ("looping", "still executing"), turn into `ROBOT_STOPPED` |
  | a stop made at the robot is seen in the gateway's stop counter (see Stops at the robot) | nobody | none: the robot is stopped already | as for a stop; a Detached motion is told once that it was stopped there |
  | the connection is lost | nobody (a stop follows) | sent | none |

  "Owed" means sent at once when no command is on its way; otherwise that command decides: the stop
  is dropped if the gateway accepts it (it replaced the task there) and sent if it is refused, lost,
  cancelled or dropped. "Aloud" means `response.create` follows the answer and the stall reminders
  are armed from it; an answer that would be aloud is held back while a command is on its way and
  becomes quiet if the gateway accepts that command. Held answers are released newest first, so the
  result of the task that held the robot is the last one the model is asked about. A call the
  provider cancelled is never answered. So after a refused replacement the old task is still the
  robot's: cancelling it or losing its poll stops the robot, and its fall, arrival or blocked path
  asks the model for the next step as usual. After an accepted replacement nothing that comes back
  for the old task stops the robot, changes the published link state or wakes the model; a "still
  executing" that arrives for it ends its call quietly as `preempted`. The newest
  pending task call that was not replaced at the gateway counts as moving (for the stops above,
  standby and the published `Robot` state with its `motion`), and so does a Detached call until
  its motion is over. For a Detached call the other rows read: a later command the gateway accepts
  replaces it without a stop, a refused one leaves it running, a lost submit stops the robot, and
  every stop (user, `robot_stop`, picture, lock, standby, connection, or one made at the robot) ends it.
  `tests/robot/RobotOwnershipTest.kt` runs every ordering of these events against a small gateway
  and checks: no task moves the robot without a healthy call (followed or Detached), a stop on its
  way or a command that will decide; no stop is owed to an event of a call that does not hold the
  robot while a healthy one does; a cancelled call never keeps the robot; the gateway sees commands
  in order and never a dropped one; the holder's end is answered aloud once and a replaced task's
  end quietly; a Detached motion that ends by itself while it still holds the robot is told to the
  model exactly once, and never after a stop, a replacement, a cancel, the user's stop or a lost
  connection, whichever of its two reports (the heartbeat's state, the task's record) arrives
  first or again; the active call is a pending one and the Detached holder is known until its end
  was reported; and once an answer showed a stop made at the robot, no call from before it is sent,
  no result or late result of one asks the model to go on, no answer of one says its motion goes
  on (the same holds after the phone's own stops), the phone sends no stop for it, and
  neither the phone's own stop nor a recovery's own advance of the counter is read as one. The
  sweep is bounded, per configuration: two calls (either may loop, two waits may
  run out, four losses); three calls without Detached events (three losses); three calls with one
  loop and one wait running out (one loss, tasks end in a fall, the end reported by the heartbeat
  only); two calls with stops that travel, get lost and are sent again (with the user's stop, or
  with a connection loss); and four with stops made at the robot beside recoveries (two calls;
  two calls with travelling stops of the user and the model; two calls with two such stops; three
  calls), where every answer carries the stop counter of the moment it was made and arrives in any
  order; in the last two a wait can also run out on a "running" answer that the task's end, a
  replacement or a stop has overtaken. In the two-call configurations a Detached motion
  ends as arrived or fallen, and both reports travel independently. It covers those orderings of the model, not the threads of `RobotFastPath`, the driver or
  a real gateway; `tests/live-driver/MossLiveRobotTest.kt` runs the reported sequences on real
  threads. One ordering it shows and does not forbid: a stop still on its way can end a command
  that was sent after it was issued.
- Late results: a looping routine is answered when it starts and a task still running after the
  100 s wait is answered "still executing", so when such a motion later ends there is no tool call
  left to answer. When the heartbeat finds nothing running any more, the engine reads the task once
  (`GET /api/robot/tasks/{id}`, no waiting; the gateway keeps a finished task among its last 64) and
  builds the same result a tool call would have had: `outcome`, steps, the `state` fields, `code`,
  and the same `next` hint. It reaches the model in two messages on the connection the call was
  answered on. First the whole result as `session.thinking.append` (silent, trusted context: "Robot
  control note, not said by the user: ... Its final result: {...}"). Then, when the result needs
  acting on, one `session.commentary.append` that names the outcome and repeats `next`; MOSS-Live
  has no text input, and commentary is its one message that gives the model a turn. That covers a
  fall (`robot_recover`), a walk that arrived, was blocked or stood up again (look at the picture,
  next segment), and a stop the record tells of or a failed walk (tell the user; no retry). From
  that turn on the stall reminders run exactly as after a tool result with the same hint, at most
  twice. A routine that simply finished is context only. The turn waits while the user or the
  model is speaking or the camera picture is not reaching the provider; if the user says something
  new or the model calls a robot tool first, the context stays and the extra turn is dropped.
  The record is read beside the heartbeat, never on it: one short request at a time (the 2 s limits
  of a state read, not a long-poll), repeated when the next heartbeat still finds nothing running,
  three times at most; a stop, a newer accepted command or the end of the session ends it, and a
  newly accepted motion is fed all the while. A record is only taken for this motion's when it is
  done, of the same kind and from a gateway whose `stop_epoch` has not fallen behind the one the
  motion was accepted under (a restarted gateway numbers its tasks from one again).
  When the task's record cannot be had (`unknown_task`, or three reads failed) nobody knows why the
  motion ended, and MOZI's posture does not tell: it lies on the floor after a fall and after a
  stop alike. Only what is observed is said, marked `outcome_source: robot_state`, and nothing asks
  the model to move: no `robot_recover`, no next segment, no stall reminder. The watchdog's status
  in the state is a stop (`outcome: watchdog_stopped`, `ROBOT_STOPPED`); motors off are reported as
  such; anything else is `outcome: unknown` with the `state` fields and "do not claim MOZI arrived
  or finished, and do not move MOZI again until the user asks". The model gets its one turn to tell
  the user, except for a routine that is just no longer running with MOZI on its feet, which is
  context only. A stop made at the robot that the gateway's stop counter shows ends the motion
  before any of this (see Stops at the robot).
  A task the gateway reports as `preempted` is not told. A late result is told
  once and only for the motion that still held the robot when it ended: never after a stop of any
  kind (the user's, `robot_stop`, picture, lock, standby, one owed for a lost command, one made at
  the robot), after the
  gateway accepted a newer command, for a cancelled call, on another connection or while muted.
  These conditions are checked when the end is decided (`RobotOwnership.ended`, with the lock held)
  and again when the worker sends it. A command on its way when the motion ends decides as for
  any result: refused or never sent, the late result is told after that command's answer;
  accepted, it is dropped. How the real provider reacts to the commentary turn is not covered by
  the host tests.
- Stops at the robot: MOZI can be stopped without the phone: its stop button, its dashboard (a
  stop, a reset, a mode change), its 2.5 s watchdog, another client. Each advances the gateway's
  `stop_epoch`, and so do exactly two things the phone does: its own stop, and a `robot_recover`
  that starts a recovery. The phone keeps the `stop_epoch` it caused or accepted (the one in the
  answer to its stop, and the one in the `202` that accepted a task, which already holds a
  recovery's own advance), and every answer that carries a `stop_epoch` goes through one intake: a
  heartbeat, a state read, a task's record, a stop's answer, a command's answer. A value other
  than the kept one is a stop made at the robot. Answers are compared by value, not by arrival: an
  older value is ignored, and a lower one after an outage is a restarted gateway, which counts the
  same. While a command of the phone's that advances the counter is unanswered (a stop that is not
  acknowledged or whose request is still out, a task command on the wire), nothing is decided;
  when its answer is in, what was seen meanwhile is compared with the value that answer names. So
  a heartbeat that shows a recovery's or a stop's own advance before the `202` or the stop's
  answer arrives is not taken for a stop at the robot, and one that shows one advance more is.
  A stop at the robot is handled as a stop, through the same stop generation as the phone's own:

  | What | After a stop seen at the robot |
  |---|---|
  | the task that held the robot (followed or Detached) | ended (Stopped); a newer command the gateway accepted is the one that is ended, the one it replaced stays silent |
  | commands not sent yet | dropped, `ROBOT_STOPPED` (`stopped_before_start`); none is sent |
  | a pending call's answer | the gateway's record when it names a stop (`superseded_by_stop`, `watchdog_stopped`); a result that would ask for a next step (arrived, fallen, blocked, recovered) is `ROBOT_STOPPED` (`stopped_at_robot`) instead, also when the stop is seen during the 400 ms pause or while the answer waits in the worker's queue; one `response.create` |
  | an answer that says the motion goes on ("looping", "still executing") and has not reached the provider | `ROBOT_STOPPED` (`stopped_at_robot`, `motion_finished`) instead, without "keeps repeating", "still executing" or the promise of a later result: the loop's `202` or the wait's last "running" answer was on its way when the stop was seen, the answer was held back for a newer command, or it waited in the worker's queue. No late result follows; in the last case the late notice below is dropped, because the answer has said it |
  | an answer the provider already holds | stays as it was sent; the context note corrects it and no reminder follows |
  | a late result (queued, or in the model's context with its turn waiting) | not sent; the waiting turn is dropped |
  | a Detached motion that still held the robot | told once: `ROBOT_STOPPED` (`stopped_at_robot`) as context, and one turn to tell the user |
  | stall reminders | disarmed |
  | stop latch | closed, as after the user's stop: robot commands are refused with `ROBOT_STOPPED` (`stopped_at_robot`) until the user gives a new instruction |
  | requests to the robot | no `/api/robot/stop` (the robot is stopped, and a stop would advance the counter again); heartbeats go on |
  | context for the model | one silent note ("MOZI was stopped at the robot itself ... wait for what the user says next") |

  The latch closes because somebody stopped MOZI by hand, or its watchdog did because the phone
  could not be heard; either way the earlier goal is not the model's to resume. The model's own
  `robot_stop` still does not latch. Three limits: any advance the phone did not cause is read as
  a stop, so a recovery or mode change made at the dashboard ends the model's goal too; when a
  command of the phone's got no usable answer and the counter then differs, the phone cannot tell
  that command's own advance from a stop at the robot, so it sends the stop it owes for the lost
  command and claims nothing; and a stop request of the phone's that got no answer, after another
  one was acknowledged, is read as a stop at the robot if it did land. While a stop of the phone's
  is unanswered and the counter has moved, no new command is sent (`stop_unconfirmed`) and no
  result asks for a next step.
- Results: how a task ended comes before the robot's posture, and a posture without a known ending
  asks for nothing. `stopped`, `superseded_by_stop`,
  `watchdog_stopped`, `recover_failed`, `failed`, `timeout`, `estop` and `disarm` are reported to the
  user and the model waits for an instruction, also when MOZI is lying on the floor; none of them
  arms the stall reminders. Only a walk that ended in a fall asks for `robot_recover` by itself.
- Stop latch: a command is stamped with the stop generation when its frame arrives on the socket
  thread, so one accepted or already on its way before a stop never starts after it; a stop that
  lands after a task ended turns its answer into `ROBOT_STOPPED` (`stopped_by_user` for the user's
  stop, `stopped_at_robot` for one made at the robot, `stopped_after_finish` otherwise). The same
  goes for an answer that says the motion goes on, "looping" or "still executing", when any stop
  comes before the provider has it: the stop ended that motion, so the answer is `ROBOT_STOPPED`
  with `motion_finished` (`stopped_by_user`, `stopped_at_robot`, or `stopped_while_running` for
  the model's `robot_stop` and a stop the phone owed) and no late result follows. With no stop both
  answers are sent as they are. After a stop the user made (GUI or
  Agent, the open-access `stop`, a voice stop word, locking the phone) `robot_execute_motion`,
  `robot_play_motion`, `robot_recover` and `robot_gesture` are refused with `ROBOT_STOPPED`
  (`stopped_by_user`) until the user gives a new instruction: a final transcript of an utterance
  begun after the stop, or typed text, that is not itself a stop word. The model gets one silent
  context note about it. A stop made at the robot latches the same way (`stopped_at_robot`). The
  model's own `robot_stop` does not latch.
- Sight: `robot_execute_motion` and `robot_play_motion` need the camera as the active video source,
  sending, not masked and not held back by backpressure. Otherwise `CAMERA_UNAVAILABLE` with
  `device_locked`, `camera_not_active`, `camera_starting`, `camera_paused`, `camera_masked`,
  `camera_backlogged` or `camera_stalled` (no frame sent for 3 s). A robot session always asks the provider for the camera frame rate, whatever
  source it starts on.
- Arguments are checked against the gateway's ranges before anything is sent (`ROBOT_REJECTED`,
  `invalid_argument:<field>` plus `detail`); `speed` and `duration_s` are brought into range, a
  distance, angle or direction is never altered. After a reconnect that cut off a robot command the
  model gets one silent note that the link dropped and the robot was stopped.
- Prompt: both providers get the same robot instruction block. It tells the model to call
  `robot_recover` only when a tool result says `fallen: true` or the picture clearly shows MOZI lying
  flat on the floor. A camera looking down from above foreshortens a standing MOZI and hides its
  legs, and the block says that this is not a fall.
- Gemini Live video: `gemini-live` accepts `SetVideo` `camera`, `screen` and `none`. Capture, upright
  rotation, the viewfinder, lock masking and the `FLAG_SECURE` screen mask are the code MOSS-Live
  uses. Only the last step differs: each picture is one JPEG (long side at most 640 px, quality 75 or lower)
  sent as `realtimeInput.video` `{mimeType:"image/jpeg", data:<base64>}` on the
  `BidiGenerateContent` socket; the deprecated `mediaChunks` is not used. Camera pictures leave at
  most once per second, the provider's limit, and a changing screen at most once per second. A
  plain Gemini conversation opens without video, robot mode opens with the back camera, and a source
  chosen earlier in the conversation is restored. `RequestKeyframe` is accepted and does nothing,
  because every picture is complete. Pictures share the socket with the microphone, and a message
  already on the socket cannot be taken back, so a picture holds up what is queued behind it for as
  long as it takes to send. A picture is therefore sized to the connection: the engine measures how
  fast earlier pictures left and compresses the next one (softer, then smaller) so that at most
  about half a second of microphone audio waits behind it. A new connection starts with small
  pictures (about 18 kB) and reaches full size on a fast one. No picture is ever larger than 72 kB
  as sent, however fast the connection was measured: that is what may wait behind a picture in all,
  less a reserve for tool answers, so a connection that slows down under the largest picture lasts
  as long as it still carries the microphone. A picture goes out only when the
  socket's queue is nearly empty, one at a time; one that is over the budget or meets a busy queue
  is dropped, never queued. The bytes of a picture still waiting are not counted against the
  microphone's 48,000-byte backlog allowance. If the connection slows down after a picture was
  admitted, the audio that piles up behind that
  picture is forgiven: up to another 48,000 bytes, plus one tool answer of at most 16,000 bytes
  that is being written, and only for as long as a connection draining it at 500 bytes a second
  would need. A connection that cannot carry the microphone still ends with `QUEUE_BACKLOG`.
  A tool answer queued behind a picture waits for that picture, normally well under a second. When
  no camera picture has left the phone for 3 s while the robot moves, the robot is stopped (`camera_stalled`), as with MOSS-Live. Every Gemini session
  requests `contextWindowCompression.slidingWindow` in its setup, because the provider limits an
  audio and video session without it to about 2 minutes. Standby stays unsupported
  (`UNSUPPORTED_PROFILE`), and the delegated-task screen snapshot (`attachScreen`) stays with
  MOSS-Live.
- Gemini Live robot tools: in robot mode the Gemini session declares the same five tools as
  `functionDeclarations` with upper-case schema types (`robot_execute_motion`, `robot_recover` and
  `robot_play_motion` as `NON_BLOCKING`, `robot_gesture` and `robot_stop` as `BLOCKING`) and appends
  the same instruction block. Results return as `toolResponse.functionResponses`: `scheduling`
  is `"WHEN_IDLE"` for a motion result the model should act on and `"SILENT"` for one that asks for
  nothing, and the two blocking tools carry none. Everything in the Safety, Heartbeat timing, Order,
  Ownership, Results, Sight and Arguments items above is shared code and applies unchanged,
  including the stop latch, `expected_stop_epoch`, the local voice stop from the first partial
  transcript and `robot_stop` acting on the socket thread before the worker. When the provider
  retires a connection (`goAway`) or it is lost, the robot is stopped first, before the old
  connection is let go, and the model on the new connection is told the command was cut off.
- Gemini Live differences: Gemini has no silent-context channel during an open conversation
  (`silentContext` false), so three things differ from MOSS-Live. A late result that needs the
  model's attention, and the bounded stall reminder, are each sent as one complete client turn
  (`clientContent`, `turnComplete:true`), and only while nobody is speaking, because a client turn
  cuts off a reply. A silent robot note (for example "the user stopped MOZI") travels with the
  opening context of a new connection, or else rides the next robot tool answer as `robot_notes`,
  and is dropped once the user says something new. Reconnects are started by the provider
  (`goAway`) and replay the history; there is no engine-side resume as with MOSS-Live.
- Model id: the Gemini Live model is the constant `GeminiLiveDriver.MODEL`
  (`models/gemini-3.8-live`), also a constructor parameter, so another Gemini Live model is a
  one-line change.

Structure: `RobotProtocol.kt` holds the tool specifications, instructions, stop words and results
for every provider. `RobotWire.kt` holds `MossRobotWire` and `GeminiRobotWire`, the only
provider-specific robot code. `LiveRobotBridge.kt` is the driver-side robot glue both drivers
use. `LiveVideoShare.kt` runs a share and hands its frames to `LiveVideoIo.Output` (`H264`, `VP8`
or `JPEG`), and `LiveFrameBackpressure.kt` decides when a picture may be sent. A third Live
provider with robot mode and video is one driver, one `RobotWire` object and one row in
`AudioProfiles.liveProviders`.

Cleartext: the manifest sets `usesCleartextTraffic="true"` for the whole process, because a network
security config cannot list private address ranges. The only plain-`http` destination is the robot
gateway, and `RobotEndpoint.normalize` admits it for loopback, RFC 1918, link-local and `.local`
hosts only; it is applied when the address is saved and again in `RobotControlBridge`.
`tests/EntryPointSecurityTest.py` fails when any `http://` or `ws://` URL, or a bare `"http"`/`"ws"`
scheme outside `RobotSettings.kt`, appears in `src/`, `client/` or `contract/`.

Host tests: `tests/robot/` (gateway client against a local gateway, rules, prompt, stall guard,
ownership, and the heartbeat and record threads on the real clock),
`tests/live-driver/MossLiveRobotTest.kt`, `tests/live-driver-basic/GeminiLiveRobotTest.kt` (Gemini
video and robot tools against a scripted gateway), `tests/open-access/RobotOpenAccessTest.kt` and
`tests/open-access/AudioSettingsEditsTest.kt` (what each control of the Taku Audio page sends, when
the page reads again after a push, and how its subscription is kept across visits), all
run by `test.sh`. The page's views, dialogs and its subscription socket are not run on the host. `tests/robot/RobotContractProbe.kt` runs the same client against a real gateway:

```sh
bash system/audio-engine/test.sh   # builds out/tests/robot.jar
CP=system/audio-engine/out/tests/robot.jar:system/audio-engine/out/network/okhttp-4.12.0.jar:system/audio-engine/out/network/okio-jvm-3.6.0.jar:system/audio-engine/out/tests/json-20240303.jar
ROBOT_API_TOKEN=<token> java -cp "$CP" org.agentos.audio.RobotContractProbeKt http://127.0.0.1:8785
```

`tests/robot-contract/GeminiRobotContractProbe.kt` does the same for Gemini Live robot mode, one layer
up: the real `GeminiLiveDriver` with its robot bridge, fast path (production threads and heartbeat) and
gateway client against a running gateway. Gemini's frames are fed in as the provider sends them and the
driver's `toolResponse` answers are read back; only the provider and Android are stand-ins. It walks the
robot through the five tools, a spoken stop with the stop latch, and a session closed mid-walk:

```sh
bash system/audio-engine/test.sh                          # fetches the JSON and OkHttp jars
bash system/audio-engine/tests/robot-contract/build.sh    # builds the probe and prints its java command
```

How the real MOSS-Live provider reacts to the robot prompt, to results that arrive through an async
call, and to the stall reminders (sent as `session.commentary.append`) is not covered by host tests.
The MOSS-Live path was run on a Pixel 9. Gemini Live video and robot control are covered by host
tests against fakes and a scripted gateway only: they have not been run on a real phone or against
the real Gemini provider.

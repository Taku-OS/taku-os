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

`org.agentos.audio` has no launcher entry and no settings screen of its own: its settings are **Settings › Voice** in Taku Agent (TAKU-581), its keys are in Settings › Account › Voice, and video and call translation are started and stopped there. `AudioHomeActivity` and the old page activities (`DictationSettingsActivity`, `AudioSettingsActivity`, `MediaTranslationActivity`, `AudioStatusActivity`) only forward to the matching Settings page (`TakuSettingsLink.kt`), so notifications, the floating translation entry and other apps keep working. `AudioPermissionActivity` (signature only) asks for the microphone and notification permissions over Settings. `TranslationSettings.kt` owns the video and call translation settings and session commands for Settings and Agents.

The GUI and the standard Agent endpoint use the same settings commands and root configuration owner:

```sh
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"read"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"selectFalModel","model":"grok"}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"setAudioEnabled","enabled":true}'
content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"readTranslation"}'
am start -a org.agentos.action.AI_SETTINGS -p org.agentos.agent --es section voice
```

**Hey Taku** (Settings › Voice › Hey Taku, or `configureWake` / `wakeControl` through the same provider) listens on the device with Silero VAD and the bilingual sherpa-onnx keyword spotter as a microphone foreground service with a Pause/Resume and Stop notification. Nothing goes to the network before a keyword hit. It yields the microphone during calls, while another app records, while any engine session runs and (when "Also when locked" is off) while the keyguard is locked. On a hit the engine plays its start cue, keeps up to 8 s of what follows under a one-time `wakeId` (expires after 10 s) and calls Taku Agent's `assistant/live-wake`; Taku Agent opens an ordinary Live call with `wake:<wakeId>`, whose first input is that audio, or a one-time greeting when there was no speech. Listening requires `device_provisioned=1`, `user_setup_complete=1` and the current user's first unlock after boot. Until then the saved preference is retained and `wake.state` reports `off`. The lock-screen preference only applies to subsequent locks. Listening resumes after setup and unlock when Taku Agent's home screen sends `ENSURE_WAKE`. A notification Stop or a force stop keeps it off until it is turned on again or the phone restarts. See [the specification](../../docs/audio-engine-spec.md#64-hey-taku).

`Bundle.result` contains `{ok:true,result:...}` or `{ok:false,code,message}`. The snapshot includes voice policy, revisions, reading profiles, and the fal configured state, masked key, model catalog, and configuration error. Saving a key does not authenticate it with fal. Settings reads and saves make no provider inference requests and do not depend on OpenRouter. The full command and error contract is in the preinstalled [system AI settings instructions](../assistant/assets/skills/taku-system-ai-settings/SKILL.md).

Desktop voice input saves `primaryProfileId` (`zipformer` or `fal-whisper`), `fallbackProfileId` (null or the other profile), and `language` (`system`, `zh-CN`, or `en-US`) under `assistant-entry`. Use `configureDictation` with all three fields and `scope:"assistant-entry"`, or `resetDictation` with that scope. The GUI and Agent use the same root file and validator. Settings reads expose resolved system language, default provenance, errors and backend prerequisites without starting recognition. Corrupt preferences are reported as unreadable instead of displayed as defaults.

The desktop opens `DICTATION` with `settingsScope:"assistant-entry"`; explicit language/profile and other purposes cannot be combined with that scope. Defaults remain local Zipformer, system language and no fallback, also when a fal key is configured; a key saved for translation or Grok Voice never sends dictation audio to fal. After a fal key is saved while the scope is default, Settings asks whether to use fal Whisper and saves that choice only on confirmation. Explicit fal Whisper dictation transcribes the source audio without translation or a text model. Cloud capture is bounded to 60 seconds and finalization to 100 seconds. Local finalization is bounded to 5 seconds. Backend metadata exposes the absolute drain deadline. A saved fallback is selected once before capture for missing models, unsupported language or a missing fal key; runtime failures do not replay audio to another backend. Full chat and unscoped SDK requests retain their existing defaults.

Dictation `Level` events report microphone PCM RMS loudness normalized from -60 dBFS to 0 dBFS into 0..1, measured over 100 ms windows. The desktop and Agent share the same bounded history with `levelSource:"pcm-rms"`; text arrivals do not drive the waveform. fal Whisper transcribes successive non-overlapping audio ranges during capture and publishes their accumulated text as replaceable previews. After capture, one whole-recording transcription replaces the preview, including an empty final result. One serial worker coalesces pending audio, so application-submitted preview audio is bounded to one recording duration plus the final recording. This is incremental file transcription, with updates dependent on provider completion.

The key and selected model stay in the existing root credential store. Public settings cannot retrieve the runtime key; its private engine channel and session access remain separate. The launcher and settings passed offline GUI/Agent checks on an isolated copy of the existing Android 17/API 37 AVD, including invalid-request preservation, corrupt-file recovery, and retained key/model/reading data across APK replacement. These checks do not certify cloud authorization, translation quality, physical calls, or a new ROM build.

## Live models

`AudioProfiles.liveProfiles` in `contract/` is the one list of Live Talk models: id, model name, service, account and capabilities. `capabilities` and `settings` publish it. A model that is not on the list is refused with `UNSUPPORTED_PROFILE`; nothing takes its place.

| Profile | Service | Needs | The phone itself |
| --- | --- | --- | --- |
| `skydive` | ChatGPT over WebRTC (`:live_rtc`) | the phone's ChatGPT login (`chatgptLiveSignedIn`) | speaks |
| `qwen-omni` | Alibaba Cloud Model Studio, WebSocket | Qwen key, optional workspace | finds sentences, speaks |
| `moss-live`, `gemini-live`, `fal-grok` | their own realtime services | their key | |
| `local` | a server in the user's network: `https` chat completions turn by turn (`http` on the phone itself), or `wss` with the Qwen Omni protocol | address and model name | over `http(s)`: listens and speaks |

`LiveConversationDriver` holds what the models with a phone voice share: the recorder and playback lease, the words after "Hey Taku", mute, tool ownership and the one reconnect budget. `SkydiveDriver`, `QwenOmniDriver` and `LocalCustomDriver` only speak their protocols.

- **Login.** The Skydive offer goes to the broker (`exchangeSkydiveOffer`), which alone reads the ChatGPT login and knows the address. The engine gets an SDP answer or a code. A call belongs to one sign-in: the broker names it in the engine's snapshot (`live.skydiveAuthorization`, an opaque value that no settings read returns), every offer presents it, and the broker checks it before every request to ChatGPT, retries and renewed tokens included, and again before it hands the answer over. Another account, a sign-out or a new sign-in, also of the same person, ends the call; locking the phone does not.
- **Acting for the user.** What a model does counts as asked for only while it answers the user's words directly. An answer to a tool result, a task update, the history of the call or the phone's own notes has no `itemId`, and `submit`, `steer`, `correct`, `cancel` and `confirm` are refused for it. Skydive does not say what it answers, so its claim ends with the first receipt that reports something done, with the next message of the phone, or 10 s after the answer. The phone's own messages, the state of the screen included, wait until no answer to the user is on its way. Notes from `audio.live.context` are never part of the message that holds the user's words.
- **`Tool.evidence`.** `transcript`: an `Input` with this `itemId` holds the words. `speech` (Skydive): the phone heard the user speak, and there will be no `Input`. Whoever carries the call out may refuse it (`USER_REQUEST_REQUIRED`) or ask the user first, and answers with `audio.live.tool` only then. Skydive's `@taku task` has no receipt until that answer: `accepted` and `queued` succeed, everything else fails with the reason as text. After 120 s the call is withdrawn (`ToolCancelled`, `timeout`); an answer from then on is refused with `SESSION_CHANGED`.
- **Screen.** No model needs it. While the screen is not shared, locked, or shows a protected window or app, no picture of it leaves and the voice goes on. The Skydive service answers neither speech nor text without incoming video, so `SkydiveDriver` then sends one fixed black 320x176 picture every second. It is made without the screen, has a permission (epoch) of its own, and counts as no picture: the model is still told that it cannot see the screen, and every step is refused. `LiveScreenShare` is the only guard: withholding closes the mirror and forgets its last picture, each new permission starts a new mirror, and every picture is checked before capture, after it, and once more when it has been encoded. The newest `audio.live.video` choice decides, also over `video` in the open request; turning it off voids pictures on their way before the command returns. A lost connection closes the mirror (`RECONNECTING`), and the next one opens it again only if the user still shares. The same holds while a WebRTC connection falters and until it has recovered. A step is handed to the caller under the lock that `audio.live.video` takes, so none follows after sharing was turned off. After any interruption a step of the model is refused until it was sent a picture of the new permission.
- **Screen actions.** A caller that opens with `screenActions:true` receives `ScreenAction {callId,itemId,action,args,seenAt,deadline}` events and answers each with `audio.live.tool` (`{"state":"done"}` or `{"state":"failed","message":"…"}`) within 20 s. Points in `args` count in a grid of `width` x `height` that spans the screen. Actions: `tap`, `long_press`, `swipe`, `zoom`, `text`, `key`, `edit`, `back`, `home`, `open_app`, `draw`, `clear_marks`. `itemId` is empty for a step that does not answer the user directly, such as the next one of a sequence. Without the flag no model is told that it can do this. `seenAt` is when the newest picture the model can have gone by was taken (`elapsedRealtime`), so the caller can refuse a step aimed at a screen that has moved since. A picture sent again keeps its age. The mirror gets no new picture of a still screen, so one older than 1 s is taken again through a new surface; if none comes, the old one stays as old as it is. A step whose picture nobody can date, or that names a time at which none was sent, is refused. So is one aimed at a picture taken more than 8 s ago, however recently it was sent again, and one whose time fits several pictures, a black one, or a permission that began later. `open_app` names its target, so it only needs a model that has seen the screen under the present permission; without a certain picture its `seenAt` is that of the newest one sent before the command. From `deadline` on (20 s, the same clock) nothing may begin any more, and `ToolCancelled` (`timeout`) says so. Taku Agent opens with the flag while its screen service is on and assistant screenshots are allowed.
- **Local server.** `LocalEndpoint` accepts private and loopback addresses, never link-local (169.254/16, fe80::/10), shared (100.64/10, where Alibaba Cloud serves its metadata), multicast or unspecified ones, nor the unique local addresses of cloud metadata services such as fd00:ec2::254. A Tailscale server is therefore reachable by its IPv6 address only. It checks each resolved address again, uses no proxy and follows no redirect. It sends no credential unless the user saved a key for that address (`localCredential`); the broker answers only for the address the key was saved with. The broker counts every change of the address and of the key, and names the count in the engine's snapshot (`live.localRevision`, which no settings read returns): a change ends the calls at once, and a key read under an older count is refused. Both report `PROVIDER_CHANGED` while there is a server, since a new call can start at once; without one the call ends with `PROVIDER_REMOVED` and the read is refused with `PROVIDER_NOT_CONFIGURED`. `res/xml/network_security_config.xml` allows plain HTTP to `localhost` and `127.0.0.1` only, so a server elsewhere in the network needs `https` or `wss` with a certificate Android trusts.
- **Reconnects.** One outage has one budget of 60 s. For `local`, reaching the server again does not end the outage before an answer is complete or the user interrupts. Idle time does not end it either: after the 60 s the connection stays, but the next loss ends the call. A question is asked again only as long as none of its answer was spoken.
- **After "Hey Taku".** The kept words go first. They are the user's: a task Skydive makes of them carries `evidence:"speech"`, also when the user says nothing more. WebRTC plays audio out in real time, so after a second the engine leaves out the middle of pauses until the model hears the user as they speak. What still waits is dropped on mute, on a lost connection, and after 15 s behind. For `local`, both also restart the recognizer, and words it still makes of earlier sound are dropped.
- **Log.** `command refused` names the rule, the time the command gives, the picture it matched, the newest one and the difference, all on WebRTC's clock; never words of the user or the model. `connection ended` has the audio packets, audio energy and video frames of the last sample, taken every 5 s.
- **Limits.** The Skydive service is not a published API and can change without notice. It never says what it heard, so spoken requests have no `Input` event.

## Realtime peer transport

`org.agentos.audio.realtime` is the WebRTC transport of the Skydive driver. It knows media, ICE and data channels, and no provider: SDP exchange, channel messages and readiness belong to the driver that will use it. `LiveRtcBinding.transport(context)` returns a `WebRtcPeerTransport` for one connection. The native library (WebRTC 150.7871.10) and `RtcPeer` run only in the private `org.agentos.audio:live_rtc` process, on one thread. When that process dies, the owner gets `onClosed(WORKER_DIED)` once, and the engine and Taku Agent keep running.

- **Microphone.** The engine's recorder stays the only one. It writes 16 kHz PCM16 to `transport.audio`, a one-second ring in shared memory. WebRTC's `JavaAudioDeviceModule` runs with `setAudioRecordEnabled(false)`, so it creates no `AudioRecord`; its `AudioBufferCallback` fills each 10 ms buffer from the ring and keeps the time. Missing PCM is sent as silence, counted in `PeerStats.starvedFrames`, and reported after 500 ms through `onAudioStarved`. Call `setActive(true)` only after `CONNECTED`; what was queued before it is never sent.
- **Speaker.** The peer never opens an output. Remote audio can be negotiated but is not delivered yet.
- **Video.** Frames are I420 in shared memory, one in flight, and carry an epoch, whose number `permit()` gives out. `revoke()` stops queued frames in both processes at once; a frame already in the encoder may still be sent. WebRTC names frames to the far end by a wall clock it reads once in the life of its process; `onFrameClock` reports that reading before the offer, because the phone's own clock can be corrected later while `:live_rtc` lives on. If the device encodes none of the requested codecs the peer closes with `VIDEO_CODEC_UNAVAILABLE`.

`network/webrtc/` pins the AAR and its notices. `build.sh` runs `verify-webrtc.sh`, because the library aborts its process if `JniZero.init()` is missing from the APK. On an isolated emulator with the engine and `tests/build.sh` APKs installed and Taku Agent running, `tests/realtime-device.py --serial emulator-N` checks what a second peer hears, then kills the worker.

## Build and checks

Use JDK 17+, Android SDK platform/build-tools 36, and a Kotlin JVM compiler (`TAKU_KOTLINC` selects it). Existing local compiler/dependency caches are reusable.

```sh
bash system/audio-engine/test.sh
python3 system/audio-engine/tests/overlay-lifecycle-device.py --serial emulator-5582
bash system/audio-engine/build.sh --with-tts
bash system/assistant/build.sh
npm test
```

`--with-tts` prepares the optional Kokoro pack; a clean build without it prepares recognition only. Preparation verifies pinned archives/notices and extracts models into the `out/model-cache` extraction cache, which keeps an already prepared TTS pack for a later `--with-tts` run. Each run then rebuilds `out/model-pack`, the install payload, with only the requested models and a manifest of their per-file hashes, so `install.py` never pushes a model the manifest omits. Kotlin/sherpa native runtime and notices are packaged in the APK; weights stay in `out/model-pack`. ASR-only resources are about 96.27 MB; the combined ASR/Kokoro pack is 522,853,769 bytes. These are unpacked development-resource sizes, not APK sizes or RAM use.

For an authorized rooted development emulator:

```sh
python3 system/audio-engine/install.py --serial emulator-5582
```

The installer checks source/device hashes, installs the module/CLI bridge, stages and replaces only its model directory, and keeps one previous model directory for development rollback. It preserves user accounts/preferences. The updated assistant APK and root Broker must also be deployed through the existing development workflow; the installer does not change the running Broker or its mounts.

## Native and JS access

`out/audio-client.jar` provides `AudioClient`, typed `AudioRequest`, and the higher-level `AudioReader`. Connect/callbacks run on the main thread; inference, recording and playback use engine workers. Kotlin/Java callers can use typed requests or JSON. JSON fields omitted from SPEAK requests inherit saved voice/speed preferences; concrete typed request values are per-request overrides.

Direct native clients must request `org.agentos.audio.USE_AUDIO` and share the engine's signing certificate. Android checks this signature permission for **all** starts, stops and binds of `AudioEngineService`, including `ACTION_PROMOTE_LIVE`; a rejected caller gets `SecurityException` before service dispatch. TakuAgent and the native assistant request it. Live promotion still calls `startForegroundService` directly from the foreground TakuAgent process so the while-in-use attribution path is preserved. The 30-second unclaimed-promotion cleanup is a lifecycle safeguard, not authorization. Shell/root keep the existing DUMP-protected `AudioBridgeReceiver` bootstrap and peer-UID-checked socket; they do not need a new unprotected binding service. Update TakuAgent together with the engine when installing this permission change. See [the focused security review](../../docs/audio-live-promotion-security.md) for the threat model and device checks.

Taku Audio → Audio status opens a read-only page showing local model resources, permission/feature prerequisites, current resource use and media volume. It never opens an audio session or changes volume. `audio.capabilities` accepts optional `purpose` and `language` filters; these select `availability` entries, while existing compatibility fields (voices, mediaProfiles, defaults and permission summary) remain global. Each entry reports `available`, `unavailableReasons`, required/missing permissions and model readiness. These are local prerequisites; source capture, remote authorization and network connectivity are checked when starting. `resourceState` shows busy/purpose/profile/phase, whether the lease belongs to the caller, and the previous release result within the current service lifetime. It contains no session ID, other caller identity, transcript or PCM. A Stopping lease remains busy until resource release.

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

Whisper allows 30 seconds for reads within each 30-second HTTP call. Final requests may
retry a transport interruption once within the original drain deadline. Recording stops cancel
any outstanding preview before the full recording is submitted. Preview requests, authentication
failures and protocol failures are never retried. A transient preview
failure retains the unprocessed PCM and waits for additional audio; it does not terminate capture
or busy-loop. Final recognition must still succeed before any transcript is submitted. Safe logs
include only the provider host and exception type, never credentials, audio addresses or text.
`WhisperNetworkProbe` checks timeout recovery and non-retryable authentication offline; its
explicit `-e mode live` mode uploads `/data/local/tmp/taku-voice-check.pcm` using the device's saved
FAL credential. Supply synthetic test audio only. It reports the real transcript and elapsed time.

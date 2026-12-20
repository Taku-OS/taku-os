# TakuOS Audio Engine: voice AI infrastructure specification

- Status: **Implementation in progress. BYOK and top-level voice-model settings are implemented; S1 shared sessions, local dictation, and JS/CLI are under acceptance; S2 full/streaming response reading is connected; S3 Kotoba, Grok, hybrid, and Whisper segmented-caption single-utterance device checks passed, and a short synthetic-video native-overlay flow is verified, with YouTube deferred; S4 bidirectional routing and short-session cancellation checks passed, with real calls awaiting acceptance; S6 half-duplex single-round device checks passed recognition, automatic sending, audible responses, and automatic return to listening; voice interruption and echo await acceptance, while new migration of existing Codex realtime is deferred pending separate API authorization.**
- Date: 2026-10-26; last revised: 2026-10-28
- Working branch: `audio-engine`, based on `main@e9a9b56`
- Existing implementation reference: `audio-translation@d95c8f9`; that branch is retained and capabilities migrate incrementally.

## 1. Deliverables

Build a shared TakuOS voice AI module so Agent, video translation, and call translation use the same audio capture, recognition, synthesis, routing, and session management. **The audio-engine module is implemented in Kotlin**, including device sessions, capture/routing, model adapters, invocation bridge, and native client. It provides compatibility interfaces to the existing Java assistant and exposes public capabilities to the **JS SDK, CLI, and trusted extensions** through the project's unified JSON contract. Callers in different languages share one audio session and state authority. Necessary AIDL/JNI, third-party native inference libraries, and the existing JS SDK retain their technical forms; underlying inference libraries are not reimplemented in Kotlin.

The first delivery path is **Agent microphone → live transcription → composer draft → user sends → original Agent**. Agent response reading follows, then existing video captions, translated audio, and call translation migrate. Functionality can expand without tying the interface to one translation app or model.

This document distinguishes implemented settings entries from proposed voice infrastructure; see §9.1 for existing settings progress. Other capabilities are implemented/accepted by milestone. See [implementation progress](audio-engine-progress.md) for current delivery/validation scope; capabilities not listed as passed still follow this specification's milestone acceptance.

### Initial design recommendations

- Create an independent `system/audio-engine/` module owning audio sessions and device resources; business UI does not manage recognizers, players, or AudioPolicy directly.
- JS SDK / CLI integration is a first-release deliverable: expose session control, capability queries, transcription, and status events; realtime PCM and model inference stay in the device Kotlin module.
- Prefer local speech as an Agent dictation candidate while retaining cloud paths; **the default model depends on quality/latency acceptance for that scenario**. Do not transfer model rankings from video directly to microphone input.
- Retain end-to-end cloud voice adapters and support local recognition → text translation → local synthesis; do not force every model into the same three-stage pipeline.
- The first milestone delivers usable Agent voice input; video and calls migrate and pass acceptance separately.
- Users manually add fal API keys in the separate Taku Audio app; device Kotlin adapters connect directly to fal, reusing credentials/model preferences in existing root storage.

### Implementation and testing principles

Fixtures and acceptance requirements should match real use, with complexity proportionate to the current phase and failure probability/impact. Establish the normal path first, then common failures and existing regressions; do not build defenses/test matrices for arbitrary theoretical timing, infinite load, or every device combination.

- Fixtures supply only inputs, controlled dependencies, and observations needed to verify behavior: fixed audio for recognition, controlled latency for cancellation, two UIDs for source isolation. Do not duplicate the entire Android audio stack or create a general fault-simulation platform.
- Permission checks, stop/routing release, draft protection, and bounded queues are necessary constraints; prefer platform lifecycles and simple cleanup. New retries, state layers, or compatibility branches should address actual platform requirements, known issues, or reproducible failures.
- Zero latency, zero recognition errors, guaranteed failure recovery, and guaranteed delivery of every event are not required. When a system/connection fails, clean up best-effort and report failure/unknown state while communication remains possible, allowing retries; do not claim success for unobservable results.
- Add real-model, physical-device, and call-combination acceptance incrementally by milestone. Document unsupported combinations rather than exhaustively testing them ahead of time; calibrate performance/quality targets with representative measurements instead of layering implementation around unverified numbers.

## 2. Existing foundations and assumptions that cannot carry over

| Source | Reusable foundation | Current limitation |
| --- | --- | --- |
| main assistant | Microphone button, drafts, original Agent send flow; 24kHz PCM recording, AudioTrack, native realtime protocol | Composer relies on an existing system recognizer; bundled RecognitionService only returns unavailable; existing WebSocket probe failed before reaching upstream because no local API key was available; subscription WebRTC path untested |
| audio-translation audio layer | Media capture by selected app UID, original-audio retention/replacement, bidirectional call routing, PCM resampling, stop/recovery, isolation tests | Based on Android 16 development environment; Android 17, real WeChat/LINE, and Bluetooth need renewed acceptance |
| audio-translation model layer | Zipformer streaming recognition, Kokoro synthesis, fal captions/live translated audio, text translation, voice catalog, switchable pipelines | Current “local voice” path still translates text online; public videos had recognition errors; candidate models cannot immediately become defaults |
| main system AI | Taku AI settings, existing account/Magpie/model management, app authorization, call status | Public generation interface currently centers on text/images, not an audio-stream interface |
| main JS SDK / CLI | `TakuClient.call`, `taku/0.1` JSON requests/responses, method registry, ADB/device transport | Currently only three read-only device methods; parameter validation rejects nonempty params; events have only a schema, no subscription transport; no audio methods |

The latest experiment used the same 12-second public-video audio, three rounds per pipeline:

| Pipeline | Median time to first non-silent translated PCM | Range |
| --- | ---: | ---: |
| fal / Kotoba | 2339 ms | 2215–2341 ms |
| Zipformer → fast cloud text translation → Kokoro | 3454 ms | 3364–4037 ms |
| Moonshine Small → cloud text translation → MeloTTS | 3912 ms | 3791–5260 ms |

This is a fixed-sample ARM64 Android 16 AVD experiment excluding model preparation, connection establishment, and speaker hardware time; three rounds cannot establish P95. The report states `qualityApproved=false`, so this is not semantic acceptance and cannot predict Pixel 9, live calls, or arbitrary languages. Raw data remains in this workspace's ignored `out/speech-speed-native/summary.json`, not a file link assumed to exist in other checkouts.

Archive those reports and code versions together during migration; the first migration tests should regenerate a baseline on the new branch. Old experiments are not evidence that the new implementation passes.

## 3. User scenarios and scope

| Scenario | Expected behavior | Priority |
| --- | --- | --- |
| Agent voice input | Tap microphone to start, show partial recognition; final text enters current draft after stopping, ready to edit, continue speaking, or send | P0 |
| JS SDK / CLI calls | Trusted scripts discover voice capabilities, control their own sessions, and receive transcripts/status, sharing implementation and authorization with native clients | P0 |
| Agent response reading | Tap to read a completed response, with stop and voice preferences; later play completed sentences from streaming responses | P1 |
| Video speech → captions | Enable translation for the chosen video app, retain original audio, show source/translation in an overlay with auto-follow and review | P1 |
| Video speech → translated audio | Choose target language/voice, retain or replace original audio, restore original routing on stop | P1 |
| Third-party bidirectional call translation | Translate incoming/outgoing speech separately with independent voices; restore original call audio on stop | P2 |
| Continuous voice Agent | Explicitly enabled conversation mode automatically segments, sends, and plays answers, later supporting voice interruption | P3 |
| Other trusted callers | Input methods, accessibility scenarios, and other system apps use recognition/synthesis through the same interface | Future extension |

Initial language acceptance covers Chinese, English, and both translation directions. Adapter capability declarations determine the language set; the interface uses BCP 47 tags rather than hardcoding two languages. Automatic language detection is exposed only when actually supported and accepted; otherwise require explicit selection.

Continuous background listening other than the on-device "Hey Taku" keyword (section 6.4), voiceprint identity, voice cloning, cellular telephone paths, background-music separation, video lip synchronization, generic meeting notes, and automatic Memory writes are not first-release acceptance items. Future additions use the same session/authorization mechanism.

## 4. Module and interface

### 4.1 Business callers hold sessions only

Expose the same `AudioEngine` session contract through Kotlin/Java native clients and JS/JSON, hiding audio conversion, model loading, threads, backlog, focus, device changes, and routing recovery. Native clients bind to a separate process through Binder; JS SDK / CLI enter the same interface through a device bridge. The current CLI development transport uses a device-local socket restricted to root/shell and shares the Kotlin runtime with Binder, without an independent app_process impersonating an Android app to bindService. Audio is processed inside Audio Engine, not sent frame by frame through TaskBroker, JS, or assistant UI.

```mermaid
flowchart TB
    subgraph consumers["Business integration"]
        agentUi["Agent composer / response reading"]
        mediaUi["Video translation UI / overlay"]
        callUi["Call translation UI"]
        jsConsumers["JS SDK / CLI / trusted extensions"]
    end

    subgraph developerAccess["Developer access"]
        jsonContract["Taku JSON contract / audio methods"]
        deviceBridge["Device bridge: identity, control, events"]
    end

    subgraph audioEngine["Shared voice module: Audio Engine"]
        audioInterface["AudioEngine Interface"]
        sessionRuntime["Session lifecycle / capability matching / resource arbitration"]
        capture["Capture and routing"]
        processing["Recognition / text translation / synthesis"]
        playback["Output and recovery"]

        audioInterface --> sessionRuntime
        sessionRuntime --> capture
        capture -->|"PCM"| processing
        processing -->|"Translated or reading PCM"| playback
        processing -.->|"Transcription, captions, processing events"| audioInterface
        playback -.->|"Playback and recovery events"| audioInterface
    end

    subgraph infrastructure["Underlying capabilities and model adapters"]
        androidAudio["Android audio stack"]
        localModels["Local models"]
        cloudSpeech["Cloud voice adapter: Kotlin direct to fal"]
        textTranslation["Restricted text translation: no Agent task"]
    end

    agentUi -->|"Dictation / reading request"| audioInterface
    mediaUi -->|"Video translation request"| audioInterface
    callUi -->|"Bidirectional call translation request"| audioInterface
    jsConsumers -->|"Call"| jsonContract
    jsonContract -->|"Authorized transport"| deviceBridge
    deviceBridge -->|"Session control"| audioInterface
    audioInterface -.->|"Transcription and session state"| deviceBridge
    deviceBridge -.->|"Unified responses and events"| jsConsumers
    audioInterface -.->|"Final dictated text"| agentUi
    audioInterface -.->|"Captions and state"| mediaUi
    audioInterface -.->|"Per-direction text and state"| callUi

    capture -->|"Capture and routing configuration"| androidAudio
    playback -->|"Playback and routing recovery"| androidAudio
    processing --> localModels
    processing --> cloudSpeech
    processing -->|"Text translation request"| textTranslation

    agentUi -->|"User sends draft"| taskBroker["Original TaskBroker"]
    taskBroker --> codexAgent["Codex Agent"]
```

Solid lines indicate calls/audio processing; dashed lines return events. Native and JS callers share device sessions; model adapters follow the selected Profile. Agent dictation enters a draft first and reaches the original Agent execution flow only after the user sends it.

Suggested directories below describe proposed responsibilities, not necessarily existing implementations:

```text
system/audio-engine/
  contract/     Session requests, capabilities, events, errors, versions
  client/       Kotlin implementation directly usable from Java
  bridge/       Device adapter from JSON commands/events to the same sessions
  runtime/      Sessions, resource leases, buffering, audio clocks, stop/recovery
  capture/      Microphone, target-app media, call routing adapters
  providers/    Local recognition/synthesis, cloud streaming voice, text translation adapters
  models/       Model inventory, licenses, integrity, installation state
  tests/        Interface regression, device capture, quality/speed benchmarks
```

JS wrappers belong in existing `sdk/`; method dispatch/transport extensions use `core/` and `adapters/`, with method schemas in `spec/`. Do not duplicate another JS SDK inside the system APK.

The proposed module is a `TakuAudioEngine` system APK with package/native-client namespace `org.agentos.audio`, platform-signed with its own app UID and bound process, without root or the assistant's shared UID. Audio privileges, IPC access, and SELinux configuration ship with each feature; platform signing alone does not prove permissions are effective. The initial version serves trusted system callers and authorized development/Owner Agent environments, without first changing Android framework or adding another Agent, task database, or account system.

### 4.2 Minimal native-client call model

This is a design sketch; final types, Binder contract, and version compatibility are completed during implementation:

```kotlin
interface AudioEngine {
    fun capabilities(callback: CapabilitiesCallback)
    fun open(request: SessionRequest, listener: SessionListener): AudioSession
}

interface AudioSession {
    val id: String
    fun submit(text: TextChunk) // Reading sessions only; submit completed text in order
    fun finishInput()          // Stop accepting input; bounded drain per adapter contract; Closed confirms completion
    fun close()                // Request immediate cancellation without draining queued playback
}
```

`open` immediately returns a session handle; loading/connection are asynchronous. Do not claim capture started before `Ready`. Callbacks use ordinary interfaces so Java callers need no coroutines. Control operations do not block the UI thread.

`SessionRequest` contains purpose, source, output mode, source/target languages, voice ID, processing policy, and configuration revision. Binder UID/signature verification establishes caller identity; request fields cannot self-declare identity or acquire another caller's session.

| Purpose | Audio source | Business output |
| --- | --- | --- |
| `DICTATION` | Microphone | Partial and final transcripts |
| `SPEAK` | Caller-submitted text | Playback state, progress, completion |
| `MEDIA_TRANSLATE` | Explicitly selected app media | Source/translated text, optional translated audio |
| `CALL_TRANSLATE` | Explicitly selected app call + microphone | Per-direction source/translated text, downlink playback, uplink injection |

Capability queries return available purposes, languages, voices, processing location, required authorization, resource readiness, and unavailability reasons. They distinguish “adapter registered,” “model installed,” “service configured,” and “currently startable”; a catalog entry is not service availability.

`profileId` references controlled configuration; it does not accept arbitrary URLs, model file paths, or credentials. A session binds to the configuration snapshot at opening; the requested revision only checks whether the chosen configuration remains valid, verified by the engine with the configuration provider. To actively change processing policy, language, or voice while running, close the old session and open another, isolating old results by session generation; see §9.3 for changing defaults in settings.

### 4.3 Events and errors

Lifecycle events and status queries consistently use `Preparing / Ready / Running / Draining / Stopping / Closed`. `Listening / Text / Playback` are activities/results within a state, not another lifecycle; Draining can still deliver final Text and Playback. Every event carries session ID, generation, ordered sequence number, and monotonic time; text events also carry direction, `segmentId`, revision, text kind, and finality.

DICTATION `Level` activity events carry actual microphone PCM RMS volume `level`, normalizing -60 dBFS through 0 dBFS to 0–1, with sampling-window `frames` and `sampleRate`. They are delivered only while Running and do not change text-segment numbering. Desktop and Agent use the same history; no waveform activity is fabricated without samples. fal dictation produces replaceable previews for new captured audio, with full transcription after stopping finalizing the same segment.

- Partial transcripts replace only their segment's preview; final transcripts are immutable and not appended twice.
- Events are delivered serially within a session; slow UI can coalesce obsolete previews. Normal draining delivers final text before Closed; cancellation/failure does not wait for unfinished results, and terminal state explains incompletion.
- Binder events have size limits; long text is segmented. Do not stream continuous base64 PCM through Binder.
- `Closed` is the sole terminal state, containing termination reason, processing status of accepted content (complete/incomplete/unknown), and confirmable resource-recovery state. Report failed/unknown cleanup honestly and stop using the old handle. Later starts check actual platform resources, without demanding nonexistent recovery-readback APIs or creating infinite recovery loops.
- Fixed error types include permission denied, resources busy, unsupported language/voice, missing model, unconfigured service, vanished source, capture muted, network failure, processing timeout, queue backlog, and routing-recovery failure. Normal quiet pauses are not automatically faults.
- Missing permissions, unavailable engine, empty recognition, or service errors must not fabricate text or send the user's draft automatically.

### 4.4 Internal boundaries and adapters

Create internal boundaries only where capabilities already differ: microphone versus app audio, local versus cloud recognition, local versus cloud synthesis, and staged versus end-to-end voice translation.

Local composition produces `PCM → ASR → TextTranslator → TTS → PCM`; a cloud STS adapter can directly implement `PCM → translated text/audio` without pretending to supply separate ASR and TTS. Adapters must identify whether received text is source or translation to avoid mislabeling fal events.

Source and model adapters are independently replaceable: switching Kotoba, Zipformer, or another model does not change target-app capture. Device-routing and external-model failures converge and recover through the same session.

### 4.5 JS SDK / CLI contract

The existing public call path is `sdk/client.mjs → core/facade.mjs → adapters/android-shell.mjs → device entry`. It uses `taku/0.1` requests/responses, maps errors to JS `TakuError`, and registers methods in `core/methods.json`. SDK, CLI, and direct native/shell access may coexist. Public audio capabilities require a JS entry, not exposure of every internal Kotlin class.

The table is the target contract. S1/S2 connect capabilities, open, append, finish, close, and status for local dictation/reading; S3 adds experimental per-app MEDIA_TRANSLATE parameters; S4 adds CALL_TRANSLATE and outgoingProfileId/outgoingVoiceId/outgoingSpeed, supporting fal-kotoba, fal-grok, and local-hybrid. See [module documentation](../system/audio-engine/README.md) for current parameters/calls. Native clients and JSON methods share parameter semantics, session state, and error categories:

| JSON method | Main inputs | Return/behavior |
| --- | --- | --- |
| `audio.capabilities` | Optional purpose/language filters | Supported capabilities, profiles, voices, authorization, resource readiness |
| `audio.session.open` | SessionRequest, idempotent request identifier | Session ID, generation, initial state; events confirm readiness |
| `audio.session.append` | Session ID, ordered TextChunk | Reading accepts bounded, deduplicated text; no arbitrary raw PCM |
| `audio.session.finish` | Session ID | Request input stop and bounded draining, corresponding to `finishInput`; Closed confirms actual completion |
| `audio.session.close` | Session ID | Cancellation/recovery request; `Closed` or status queries confirm final recovery state |
| `audio.session.status` | Session ID | Current generation, phase, processing location; after ending, reason, content completion, and recovery state, without leaking other sessions' content |

`audio.capabilities` supports optional `purpose` / `language` filtering of `availability`; existing voice catalogs, profiles, and permission summaries remain global. Each item distinguishes registration, configuration, local-model resources, and current startup prerequisites, returning missing permissions/reasons; source capture, cloud authorization, and connectivity are checked at actual startup. `resourceState` exposes purpose, profile, phase, and whether ownership belongs to the current connection, excluding other session IDs, caller identities, and content. Stopping remains occupied until release confirmation. Last recovery results describe only the most recent session in the current service lifetime and become unknown after service restart.

The top-level Taku AI “Voice status” entry displays these diagnostics/current media volume read-only, without recording, playing, or changing volume. JS/CLI capability queries can independently start the host service and release it when the connection closes; actual audio sessions still require a visible developer window. This development-connection mechanism does not replace S5 ROM builds/permission integration.

The JS SDK wraps these `client.call(method, params)` calls and supplies a session-level async event iterator; native callbacks and JS events project the same device state. Events retain the protocol envelope, with session ID, generation, sequence, monotonic time, event kind, and bounded results in `data`. Control-response `ok:true` means only that command succeeded, not that capture, recognition, or recovery is complete.

No general event service exists. S1 adds an audio-specific persistent transport, but session transport, event ordering, and cancellation must still pass the following acceptance, rather than claiming streaming merely from event-schema registration:

- Establish event reception before SDK session opening to avoid losing early Ready/final transcripts; CLI session commands remain alive and output events line by line. Existing one-shot commands retain single-JSON-output semantics.
- The device bridge holds native session handles and binds them to actual caller identity/connection. SDK closure, CLI interruption, or transport loss cancels that session/restores routing; initial release does not automatically reconnect/replay capture commands.
- `open`/`append` deduplication keys are scoped to identity/connection. After request timeout, do not blindly create another session or reread text; query results while the connection remains valid, otherwise clean up.
- Slow JS consumers may coalesce previews, but final text/terminal state cannot silently disappear. Exceeding bounded buffers returns an explicit consumer-backlog error and stops; do not add recording/transcription databases for event recovery.
- Actual UID/SELinux, authorized ADB, and controlled device entry determine permissions. Self-reported extension IDs or possession of session IDs do not grant control; trusted-extension capability declarations still restrict callable methods but are not a sandbox.

Initial coverage is host Node.js via explicitly selected ADB devices and device transport with a prepared native Android Node.js environment. The engine itself requires no Node. Browsers cannot directly import the current SDK using `node:crypto`, filesystem, and subprocesses; React/WebView needs a separate controlled host adapter. Existing `Phone.callJson` serves generated-app business functions, not the complete OS audio capability, and is not a new system-permission channel.

Extend parameter validation, method dispatch, registry, CLI parameters, transport, and corresponding schemas together; the original three read-only methods still reject extra parameters. Do not add audio methods to current `methods.list` as implemented before actual implementation/validation. Verify compatibility for old/new requests and errors on transports without audio support.

## 5. Audio and lifecycle

### 5.1 Accept three audio sources separately

| Source | Proposed implementation | Required validation |
| --- | --- | --- |
| Microphone | Reuse AudioRecord, configuring source/sample rate/routing for recognition | Non-silent human speech, permissions, mute callbacks, focus/device changes |
| App media | Migrate target UID + `USAGE_MEDIA` AudioPolicy / AudioMix, copying or redirecting by mode | Target isolation, capture policy, foreground/pause behavior, original-audio restoration |
| App calls | Migrate target UID + `VOICE_COMMUNICATION` uplink/downlink routing; local recognition retains a separate microphone | Direction isolation, uplink injection, concurrent recording, hangup/process-death recovery |

Media capture and call interception are different capabilities. Ordinary MediaProjection playback capture cannot directly replace call-audio routing; report support separately. [Android playback capture](https://developer.android.com/media/platform/av-capture).

Honor target-app capture restrictions; do not use system privileges to silently upload audio allowed only for on-device use. Cloud availability depends on both source policy and user processing choice. [AudioAttributes capture policy](https://developer.android.com/reference/android/media/AudioAttributes).

### 5.2 Data format and route ownership

Internal PCM frames explicitly carry sample rate, channels, encoding, direction, monotonic time, and sample offset. The first local recognition adapter may retain 16kHz/mono/PCM16; convert cloud formats such as 24kHz at adapter boundaries instead of making 16kHz universal. Resampling preserves state across chunks; representative chunking verifies no lost samples/boundary jumps. Use reasonable implementation-specific numerical tolerances, not bit equality across inference libraries.

Each session exclusively owns its registered routes; initially only one capture/translation workflow per device holds the source lease. Ordinary Agent dictation returns resource-busy during third-party calls instead of silently taking the call microphone. Leases also check reading/translation output conflicts so translated output is not recognized again.

Existing `NativeVoiceView` creates AudioRecord/AudioTrack directly. S1 must first obtain the same resource lease through an internal compatibility interface, covering input/output and releasing on revocation, page exit, or Binder-client death. This lease interface is restricted to trusted legacy native entries, not public JS methods. If the new engine is unavailable or occupied, the old entry cannot directly record/play; S6 migrates its capture/playback into the engine and removes compatibility. Old translation A/B entries must likewise remain mutually exclusive with the new path.

Check permissions, prepare models, and establish external connections before acquiring platform sources/changing routes. Preparation may reserve a business-session slot to limit model concurrency, without implying capture/routing changes. Cancellation during warmup must prevent later capture; preparation without a source lease must still bound model memory/concurrency.

### 5.3 Ending and backlog

Normal flow is `Preparing → Ready → Running → Draining → Closed`; any nonterminal state can enter `Stopping → Closed`. `finishInput` stops capture/new text and enters Draining; repeated calls do not resubmit tails. During preparation before input acceptance, it stops preparation and closes directly. `close` can interrupt draining at any time, immediately rejecting frames, canceling network/model work, pausing/clearing playback, restoring audio policy, and reporting terminal state.

| Adapter | `finishInput` handling and completion |
| --- | --- |
| Local ASR | Process accepted PCM with supported end-input/tail-flush behavior and deliver final transcript; no speech normally returns an empty result without fabricated text |
| Local composed translation | After ASR tail completes, drain accepted text translations; if translated audio is needed, finish TTS/playback |
| Reading | Reject new TextChunks, synthesize accepted text, and wait until the player consumes its audio; submission to AudioTrack does not mean playback finished |
| Cloud STS | Declare end-input signal, final-text/audio completion evidence, and drain deadline; first verify how Kotoba's previously supported `input_audio_buffer.commit` ends the tail, rather than treating successful send/WebSocket close as completed processing. Map Grok's protocol separately |

Before enabling capture adapters, verify tail completion with an utterance not yet naturally segmented; verify reading drain with the last accepted TextChunk. Each gets a finite drain timeout. Without confirmable upstream completion, do not claim full draining; at deadline report processing timeout, mark incomplete/unknown, and release resources. Drain limits/buffer bounds accompany profile acceptance, without infinite waits. Normal completion requires final results delivered, pending audio consumed, and resources released; cancellation/failure may discard unfinished work but must state the reason.

- Model callbacks, network responses, and UI events check generation; old sessions cannot produce audio/drafts in the next one.
- Client death, service exit, system-muted recording, unexpected source loss, call hangup, and permission revocation use cancellation. Explicit normal input end and “Finish dictation” use draining. Silence alone does not prove a video ended.
- Measure input wait, untranslated text, model-output staging, and playback queues separately. One second of input and three untranslated segments are starting points for measurement, with a text-character cap; 500ms is only a playback-tuning reference, not a universal failure threshold for every model.
- Local TTS outputs chunks with cancelable backpressure controlling generation; cloud output permits bounded bursts, with separate reception/playback scheduling. Each profile specifies single-output size, total pending-audio duration/byte caps, and sustained-backlog windows; count adapter staging and AudioTrack buffers rather than hiding backlog elsewhere.
- Determine limits using representative long sentences/continuous input before enabling a profile. Normal bursts should subside; report backlog/stop only when total capacity is exceeded or processing persistently cannot catch up. Being below a queue-duration target does not prove acceptable end-to-end latency.
- Captions may coalesce previews, but final recognition and accepted translated audio cannot silently disappear. If realtime input outpaces processing, explicitly end/restore instead of extending playback delay indefinitely.
- Cloud timeouts/fallbacks have count/time limits; local or text-only policies must not automatically upload audio. Diagnostics record actual model and fallback reason.

Initial Agent microphone capture ends with the visible input UI and does not record continuously on lock screen by default. JS/CLI capture must bind to a platform-compliant visible device host with capture status/stop entry; reject unavailable hosts rather than recording in the background merely because remote JS remains alive. Cross-app translation requires a visible stop notification and purpose-appropriate foreground execution. Android 17 adds background-audio restrictions; older system UID, reflection, or `specialUse` declarations do not substitute for new-version acceptance. [Android 17 background-audio rules](https://developer.android.com/about/versions/17/changes/bg-audio), [foreground-service types](https://developer.android.com/develop/background-work/services/fgs/service-types).

## 6. Agent integration behavior

### 6.1 Dictation

1. The user taps the composer microphone; check model/language/microphone state, then show recording after readiness.
2. Partial text changes in a separate preview without repeatedly overwriting the draft body.
3. Bind thread ID, draft revision, and insertion position at startup. Insert final segments into that draft in order; module writes update its revision.
4. Manual edits, conversation changes, draft submission, or leaving the input UI end the round; late results cannot enter a new conversation or overwrite edits. Inserted text stays; uncommitted previews are canceled.
5. Tapping stop normally completes captured content; cancellation stops only this capture without clearing the original draft/attachments. Failures expose retryable state.
6. **Dictation does not send messages or create Agent tasks by default.** The original send button continues into existing TaskBroker / Codex.

Phase one replaces `ComposerToolbar`'s direct system-recognizer dependency. `RecognitionUnavailableService` retains its meaning until system-default recognizer integration is accepted; do not present it as an already-working systemwide RecognitionService.

### 6.2 Reading and continuous conversation

S2 adds read/stop buttons beside completed and generating replies; text passes through Markdown AST filtering of code blocks, HTML, images, etc. before reaching the engine. Taku AI “Local reading” selects voice/rate, and long-pressing a reply's read button opens the same settings. Full and streaming reading are supported; streaming submits completed sentences, not per-token TTS. Code blocks, tool logs, control protocols, and raw Markdown marks are not read directly. Text display does not wait for synthesis, and reading failure does not retract the response.

Stopping reading stops only sound; stopping the Agent task uses its original entry. New dictation first stops old reading. Automatic voice interruption, echo cancellation, and hands-free sending receive separate continuous-conversation acceptance; tapping to interrupt does not prove barge-in.

A default-off “Interruptible · Experimental” path is added, explicitly selected by long-pressing continuous conversation or using the microphone menu; normal taps retain turn-taking. Public SPEAK accepts boolean `interruptible`; recording, enabled device AEC, Zipformer, and Kokoro share one engine lease. Nonempty recognized interruption stops queued reading, delivers the same recognizer's final short utterance, then releases resources. Interrupted is an in-session event; subsequent Draining may still deliver final source Text, while Closed distinguishes interrupted/incomplete and recovery results. This option uses microphone and media-playback foreground-service purposes and explicitly rejects missing microphone permission or unavailable AEC.

Continuous mode requests cancellation only of its bound old Agent task; acceptance of cancellation does not mean completion. It sends the interruption through the original composer only after both old-task terminal state and audio closure are confirmed. If waiting exceeds 5 seconds or cancellation fails, retain the final interruption in the original conversation's empty draft and exit, without overwriting edits or automatically pausing the Agent goal. Real echo behavior, false triggers, human quality, and latency still need separate acceptance; compilation/lifecycle regression does not prove those effects.

### 6.3 Live Talk

The rightmost wave button in chat starts Live Talk after disclosing the possible audio recipients. **Keep talking** opens the same mode from a voice hold and keeps the existing Agent thread. Live Talk sends microphone audio, conversation context, and details needed for spoken task replies to the selected provider. The original Agent thread runs Agent tasks with its existing permissions.

Chat requests `purpose:"LIVE_TALK"` without a `profileId`. The Audio Engine uses the saved provider at open. MOSS-Live (`moss-live`), Grok Voice via fal (`fal-grok`) and Google Gemini Live (`gemini-live`) are available; until the user selects one, the default follows the saved keys (see Live Talk provider and credentials; with no key it is `fal-grok`). Provider changes apply to the next open, including reconnect. There is no automatic fallback. Live Talk requires microphone permission and active acoustic echo cancellation. Playback can be interrupted while the microphone continues recording. Muting releases the microphone, stops playback, and discards unsubmitted audio. Ending Live Talk releases the session. Live Talk works like a phone call: it is connecting, in the call, or ended. Locking the device or turning off the screen does not end or pause it; screen sharing is masked while locked, and actions that need an unlocked phone are refused with `UNLOCK_REQUIRED`. Once connected, the session keeps running for its own conversation when the chat leaves the screen or another conversation opens, and the Taku Home island shows a Live capsule (`taku-island:live`) to open, pause, or end it. Live Talk reads the conversation's recent turns from the Agent gateway beside the connection (never delaying it) and sends them in the open's `history` when ready in time, or as silent context (`audio.live.context`) once connected and after each engine reconnect, the same whether the phone is locked or not. MOSS-Live and Grok Voice take it as silent context without replying to it: MOSS-Live as ordered `session.thinking.append` parts of at most 2,000 characters each; Grok Voice as a `conversation.item.create` message added between turns with no `response.create`, kept in the confirmed text context so a replacement connection opens with it. Gemini Live never receives late history on the open connection, because any client turn there can cut off a reply: the engine keeps it in the confirmed text context and the next normal connection (a `goAway` replacement or the reconnect after a mute) opens with it, once. The engine does not reconnect for this; a note still queued when a mute lands is dropped. Reconnect keeps the chat, mute state, and confirmed text context. A muted session holds no provider connection and uploads nothing; resuming opens one with the confirmed text context. When Gemini Live announces that it will retire a connection (`goAway`), the engine opens a replacement at the next quiet moment or before the announced deadline, replaying the confirmed text context while the microphone and audio route stay open; the session continues without an error, and provider tool calls still unanswered on the retired connection are dropped. Commands sent to the engine before the provider is ready are rejected with `LIVE_CONNECTING` and never end the session. Every provider's `taku_agent` tool includes `stop` (Gemini Live and Grok Voice: `submit`, `correct`, `cancel`, `stop`; `stop` needs no `text`). The instructions tell the model to call `stop` when the user wants the conversation to end or wants silence, with `silent:true` for "be quiet" requests, and not for pausing, turning off sharing, or requests about other apps. A `stop` with `silent:true` reaches Taku Agent as soon as its transcript is final, without waiting for the user's speech to be reported over, and Taku Agent closes the session even if new speech has started by then; the engine forwards `silent` only on `stop` and only as a JSON `true`. `audio.session.open` for Live Talk also accepts an optional boolean `startCue` (default `true`); Taku Agent sends `false` because it already played the start cue when the entry was pressed, so the engine does not play it again. Other purposes reject `startCue` with `INVALID_PARAMS`.

While Live Talk runs, its foreground notification is public on the lock screen and shows only that it is listening.

**Locked reads.** Whether Live Talk may read task status, results and this conversation's history to the voice provider while the phone is locked is the audio setting `live.allowLockedReads` (boolean, **default `true`** when unset), stored by the broker in `audio-settings.json` as `liveTalk.allowLockedReads`. The Taku Audio page's "Read results while locked" toggle and Agents use the same action: `content call --uri content://org.agentos.audio.open-access --method settings --arg '{"action":"configureLiveTalk","allowLockedReads":false}'`. The request takes exactly `action` and boolean `allowLockedReads`; a missing, non-boolean or extra field is `INVALID_ARGUMENT` and changes nothing. The reply is the usual settings snapshot, whose `live.allowLockedReads` is always a boolean. It is not a credential: trusted callers and apps granted `taku.control` may change it. `MossLiveDriver` reads it from the subscribed settings snapshot, where only a published `true` allows (no snapshot or no boolean refuses; the Agent gateway and Taku Agent apply the same rule, and all three count the phone as locked while the keyguard is locked or the screen is off); with it off, a `status`/`history` reply prepared while locked reaches the model only as `UNLOCK_REQUIRED`. Phone actions and screen sharing always need unlocking. The former `LivePrivacy` client helper and its `Settings.Secure` key `taku_live_privacy` (with the "share screen by default" bit) are removed, and the engine no longer holds `WRITE_SECURE_SETTINGS`.

Video sharing is available with MOSS-Live when the provider accepts a video stream for the connection (`media.configured` returns an `h264` or `vp8` stream). Every call starts without screen sharing; there is no default-on setting and no camera video. Only the user turns sharing on, through `audio.live.video {source:"screen"}` from Live Talk; the model's `taku_agent` `video` action accepts only `videoSource:"none"` (its schema offers only `none`, and `screen` or a missing source is answered as a failed call), and Taku Agent enforces the same rule. `audio.session.open` for Live Talk accepts an optional `video` (`none` or `screen`): Live Talk sends the source the user last chose in this call when it reopens a session within the same call, so `none` stays off, applied before any capture starts (still masked while locked). `audio.live.video` (`sessionId`, `source`: `none` or `screen`) starts or stops it. `source:"screen"` is refused with `SCREENSHOTS_OFF` while Android's `Settings.Secure` `assist_screenshot_enabled` is `0` (read the same way as the assistant, default on); Live Talk then names that switch ("Allow assistant screenshots" in Taku AI settings) and opens it. The switch is also checked at open (a call reopened while it is off does not restore sharing) and with every frame and privacy check: turning it off stops the share (`source:"none"`, `SCREENSHOTS_OFF`), and it does not come back by itself. While a built-in sensitive app (banking, payments, wallets, password managers, authenticators, Taku Vault) or an app blocked for workspaces is in front on the default display, or that app or the policy cannot be known, the share is masked (`masked:true`, `reason:"SENSITIVE_APP"`) and resumes when the user leaves it: the same two policies a Live still follows. The engine looks up the top task (`REAL_GET_TASKS`) at most every 200 ms, for every frame and check, and reads the policy (`workspaces/livePolicy` on `content://org.agentos.assistant.open-access`, trusted callers only) off its worker every 30 s. `source:"none"` takes effect at once in every state (connecting, reconnecting, during a provider rotation, while paused, or racing a start): capture and encoding stop inside the call itself, no frame is sent after it returns, every earlier enable still queued is void, and the provider is told (`video.state` `enabled:false`) once connected. Sharing never comes back on by itself: after an off, only a later `source:"screen"` from the user starts it again; a share the user still has on resumes after an engine reconnect. `audio.live.keyframe` (`sessionId`, `reason` matching `[a-z_]{1,32}`) asks for an immediate key frame; `audio.live.context` (`sessionId`, `text` of 1–4000 characters) adds context the model must not answer aloud. `audio.live.snapshot` (`sessionId`) returns one PNG of the shared screen (at most 1280 px on the long side, using the default display's live rotated bounds, `FLAG_SECURE` windows black) as a read-only pipe in the reply Bundle's `file`, with JSON result `{format:"png"}`; it is refused with `SCREENSHOT_UNAVAILABLE` unless that MOSS-Live session is sharing an unmasked screen, assistant screenshots are allowed and the system build holds `CAPTURE_VIDEO_OUTPUT`, and with `DEVICE_LOCKED` while locked. Other providers reject all three with `UNSUPPORTED_PROFILE`. Requests fail with `VIDEO_UNSUPPORTED` when the connection has no video stream, `DEVICE_LOCKED` while the device is locked or the screen is off, and `PERMISSION_DENIED` when the user declines screen-sharing consent or foreground capture is disallowed. The state is reported as a `Video` live event (`source`, `active`, `masked`, `reason`, `phase`: `off`, `switching`, `active`, `paused`, `masked`, `error`). Screen sharing mirrors the default display into a non-secure virtual display, listens to default-display orientation/size changes to rebuild the encoder and resize the virtual display (for example when entering a full-screen landscape game), and detects `FLAG_SECURE` / protected black screens explicitly (`masked:true`, `reason:"FLAG_SECURE"`). Only a content-region check decides that mask: a one-shot mirror of the default display at the screen's own aspect ratio (96 px on the long side; a square mirror would letterbox the screen and pull its edges into the check) whose central area (15% off each side and 12% off top and bottom, so the status bar with the Live capsule, the navigation bar and the Live edge glow cannot affect it) must be at least 99% exact black in two valid checks with no content check in between to mask (a check that fails or is skipped neither counts nor resets that run), and one check showing content clears that verdict. The check runs every 3 s while unmasked and every 1.5 s while masked or confirming, and encoded frame sizes only bring it forward; they never mask or unmask by themselves. A check that cannot run (mirror unavailable, no frame within 400 ms) leaves the state unchanged and is retried, and releases every resource it acquired. Checks pause while the device is locked or the screen is off, rotation keeps an existing mask until the new layout is checked, and the platform pausing the mirror masks until it resumes. The check's verdict and the platform pause are separate reasons: the share is masked while either holds, a platform resume does not clear a mask the check still holds, a content check does not clear a platform pause, and `masked` changes are reported only when the combined state flips. The system build holds `CAPTURE_VIDEO_OUTPUT` and needs no prompt, while other installs show the standard screen-sharing consent once per start. Frames are hardware encoded (H.264 Baseline with SPS/PPS on key frames, or VP8), at most 720 px on the long side, about 400 kbit/s, at most 2 frames per second while the picture changes and about one frame every 3 s while it is static, timestamped on the 16 kHz microphone clock. When the device locks or the screen turns off, masking starts at once: the engine listens for `ACTION_SCREEN_OFF`/`ACTION_SCREEN_ON`/`ACTION_USER_PRESENT` and keyguard lock-state changes (`SUBSCRIBE_TO_KEYGUARD_LOCKED_STATE`), checks the lock and screen state before sending each frame, and still re-checks every 100 ms. The event reports `masked:true` with `DEVICE_LOCKED`; sharing resumes with a new key frame after unlock. When the upload queue stays above 128 KB for 1.5 s, video pauses with `NETWORK_THROTTLED` (`phase:"paused"`) and resumes with a key frame after the queue stays below 48 KB for 2 s; audio is never stopped for video. Muting, disconnecting or ending the session stops video. Each start of a capture is its own instance: its started, masked, stopped and frame callbacks carry that instance's token, so once it is stopped or replaced (even by a new share of the same source on the same connection) its late callbacks change nothing. The foreground caller directly promotes the service (`ACTION_PROMOTE_LIVE`) for Android while-in-use microphone access; starting or stopping screen capture updates the media-projection type. Android gates all starts, stops and binds of `AudioEngineService` with the signature permission `org.agentos.audio.USE_AUDIO`; TakuAgent and native assistant declare it. Shell/root keep the existing DUMP-protected bootstrap receiver and peer-UID-checked socket. Install the updated TakuAgent together with the engine. The 30-second unclaimed-promotion timer handles abandoned authorized starts and is not an authorization boundary. See [the entry point security review](audio-live-promotion-security.md) for alternatives and required device verification.

MOSS-Live follows the provider's realtime protocol (`wss://api.mosi.cn/v1/realtime?model=moss-live-1.0`, reference: https://platform.moss.cn/en/docs/reference/moss-live). The engine attaches a provider session, enables `tagged-v1` binary media (uplink 16 kHz PCM16 prefixed by `0x00`), requests 48 kHz PCM16 output (the provider may answer 24 kHz) with `playback:"client"`, and registers the `taku_agent` client tool, becoming ready only after `session.updated` reports no error. Barge-in is server driven: local voice activity only drives levels, playback stops when the provider sends `response.audio.stop`, and the engine reports `playback.chunk.completed`, `playback.completed` and `playback.stopped` (`played_audio_ms` of the unfinished head chunk) from actual `AudioTrack` playback. The engine tolerates missing or empty `turn_id` and `chunk_id` in `response.audio.started` / `response.audio.context` (the audio still plays; `playback.chunk.completed` is sent only when `run_id`, `turn_id` and `chunk_id` are all present, and turn-level `playback.completed` / `playback.stopped` only when `run_id` and `turn_id` are). Upstream `api.mosi.cn` currently omits `turn_id` and `chunk_id` on `session.commentary.append` replies and stalls commentary audio after 2.0 s (`96,000` frames at 48 kHz / `48,000` frames at 24 kHz) with `playback_timeout` 15 s later — even when `playback:"server"` or client delegation is negotiated — while normal voice and `response.create` tool replies include real IDs and stream full length. To keep proactive task announcements from cutting off mid-sentence, `MossLiveDriver` first stores the full task result, as a delimited untrusted-data block, via `session.thinking.append` and then prompts an ultra-short one-sentence `session.commentary.append` announcement that completes within 2.0 s; follow-up questions receive full multi-sentence replies directly from `session.thinking.append` and/or live `taku_agent(action="status")` queries. A result longer than one 2,000-character append is sent as several labelled `session.thinking.append` parts, so the whole result (Live Talk keeps up to 2,400 characters) stays in context. The short cue never states success, failure or a question by reading the result's wording: results of up to 40 characters are spoken as they are, longer ones only as "a task update is ready". A `status` reply for one task carries its whole stored result; one for several tasks keeps each result to 600 characters. A `status` reply answers only the provider call on the connection that asked (a mute, reconnect or close in between sends nothing), and the results it carries count as reported only once the provider confirms the tool output (`conversation.item.created`, reported to the client as a `ToolDelivered` live event with `callId`); the engine accepting the IPC only means it was queued. A refused reply, a mute or reconnect before the confirmation, or no confirmation within 10 s leaves them to be announced. When the engine retires the connection (its own reconnect), Live Talk releases them at once instead of waiting for the 10 s window, sends nothing for a `status` or `history` reply still being prepared for the old connection, and announces them once the conversation is connected again. Every other reply to a provider call follows the same rule: a `submit`, `steer` or `confirm` receipt the Agent gateway was still preparing and a `video` receipt waiting for the share to settle are sent only to the connection the call arrived on, and an async call is bound to its task only if that connection is still current. A mute (which closes the connection), the new connection after an unmute and a full reconnect retire it the same way. A model `mute` follows the same rule: it is answered `applied` first and pauses the microphone about 250 ms later only if its connection is still current, so a user pause and resume, or an engine reconnect in between drops it. A call the provider stopped waiting for (`ToolCancelled`) gets nothing more either: an async call cancelled while the Agent gateway was still taking the request is never bound to its task, and that task's outcome is announced as an ordinary update. The Agent work itself is session-level and goes on; an outcome whose call was retired is announced as an ordinary task update. The `taku_agent` client tool offers both task delegation (`submit`, `steer`, `cancel`, `status`, `history`, `confirm`, with optional `taskId`, `optionIndex`, `attachScreen`, `history` arguments `scope` (`threads`, `session`, `task`), `threadId`, `cursor` and integer `limit` (1–50), and model-composed `text` for `submit`/`steer` requirements) and direct Live control (`video` with `videoSource`, `mute`, `stop` with optional boolean `silent`); instructions direct the model to call `status` for live progress and full results rather than reading from shared screen video, and `history` for earlier conversations, other chats and a task's complete result, following `page.nextCursor` until `hasMore` is false. A query whose projection exceeds 1,000,000 characters keeps only its beginning (never splitting a surrogate pair): every page then carries `truncated:true` and the projection's `fullLength`, and the last page is answered with code `HISTORY_TRUNCATED` stating that the JSON is incomplete, never as complete. Live Talk enforces the Keyguard Action Gate before applying any tool action: while locked, `submit`, `steer`, `cancel` and `confirm` need unlocking (the model can never turn sharing on), while `status` and `history` (read-only) answer as usual. The engine forwards `history` arguments only when valid (a known scope, IDs and cursors up to 128 characters, `limit` 1–50); Live Talk answers it from the Agent gateway. Tool receipts return as `function_call_output` items followed by `response.create`. New tasks go through a second client tool, `taku_agent_submit` (`text` required, optional `attachScreen`), declared with `execution_mode:"async_effect"` and `read_only:false` per the provider's async tools, covering external lookups, phone actions, and on-device inspections (installed apps, app versions, settings, files, local state), with instructions forbidding the model from guessing local phone state from memory; `taku_agent` keeps `execution_mode:"sync"` and no longer lists `submit`, though a `taku_agent` `submit` from the model is still served as before. For an async call the model acknowledges and ends its turn, and the engine forwards it as a `submit` `Tool` event with `args.async:true`. Live Talk sends no receipt for an accepted async submit (a refused or undelivered one, or one blocked by the Keyguard Action Gate, is answered at once); when the task completes, fails, is cancelled or asks the user something, its outcome answers that call with `audio.live.tool`, so the provider speaks the whole result with real `turn_id`/`chunk_id` instead of the 2-second commentary cue. That outcome counts as reported only on `ToolDelivered`. While locked the call carries only the lock-screen notice and the details follow after unlock. The engine drops the call and sends a `ToolCancelled` live event (`callId`, `reason`) when `response.function_call.cancel_requested` arrives, even after a result was sent. Its `reason`, and the one logged, is a local classification of the provider's reason (`cancelled`, `superseded`, `timed out` or `other`); the provider's own text is neither logged nor forwarded. It also drops the call when 120 s pass without a provider cancel, or when a sent result is not confirmed within 12 s (`reason` `unconfirmed`); by then Live Talk has already announced the outcome as an ordinary update. A late confirmation of a dropped call is not reported. The Taku task keeps running. Live Talk answers a call only within 110 s of its arrival on the same connection. A refused answer, no confirmation within 10 s, `ToolCancelled` or an engine reconnect falls back to the ordinary `audio.live.result` announcement, so no outcome is lost. The engine forwards the provider's `task_id` and `revision` as `args.asyncTask` and `args.revision`. A higher revision of a task Live Talk already delegated (the model changed its arguments) steers that running task, or replaces it through the usual correction path, and the task's outcome then answers the newest call. That steer carries `sameTurn:true`, so the change only reaches the turn that is running. If that turn already ended, the gateway refuses it (`notSent`, `TURN_CHANGED`) instead of publishing it as a new task. The newest call is then answered `unchanged`, and the old turn's outcome is announced as an ordinary task update. Every `steer` from Live Talk carries `sameTurn:true` the same way: a running turn takes the change, and once that turn has ended the call is answered `unchanged` (`TURN_CHANGED`, "not applied") while Live Talk keeps tracking the original task and reports its outcome; it never becomes a new, untracked task. An older or repeated revision is refused with `notSent`, and a revision of a task that already finished with `unchanged`. Neither is dispatched again. The client never sends `session.tool_task.revise` or `cancel`. Gemini Live and Grok Voice are otherwise unchanged; when Gemini Live replaces its connection after `goAway`, or the provider cancels a call (`toolCallCancellation`), every call Live Talk was handed and has not answered yet is reported as `ToolCancelled` (`reason` `retired` or `cancelled`), so Live Talk sends it nothing more. `audio.live.text` accepts 1–12,000 characters. MOSS-Live has no user text input: typed handoff text up to the 2,000-character append limit reaches the model in one `session.commentary.append` with explicit guidance to treat it as a normal user request and call `taku_agent_submit` or `taku_agent` whenever needed instead of guessing, while longer messages (up to 12,000 characters) persist the complete text across ordered `session.thinking.append` parts before a short `session.commentary.append` trigger; task results reach the model as untrusted data via `session.commentary.append` (with full task results also stored via `session.thinking.append`), live delegated-task progress updates arrive as untrusted data via `session.thinking.append`, and a task result may be announced at any quiet moment. Connection phase and latency/queue signal quality are reported via `Connection` live events (`phase`, `rttMs`, `quality`, `uploadQueueBytes`). `rttMs` comes from the handshake and from a `ping` (top-level `timestamp`) every 5 s: a `pong` is measured only against the ping its `data.client_timestamp` echoes, so a late answer never counts as a fast answer to a newer ping, and a pong without an echo is not a measurement. Provider error messages, codes and types are not logged: logs carry only the engine's local classification (for example `PROVIDER_REJECTED`) and the codes the engine itself recognizes as recoverable. The other provider fields that reach logs (playback mode, `response.audio.stop` / `response.interrupted` reason, `response.ended` status, tool `execution_mode`) are reduced to a fixed local set when parsed, with any unrecognized value logged as `other`; an unknown event logs only the length of its action name. Muting closes the connection; resuming reattaches the same provider session, and if the provider cannot resume it a fresh session receives the confirmed conversation in its instructions. An upload queue above 512 KB is a stalled uplink: `send`/`sendBinary` raise the transient `NETWORK_FAILED`, so the connection is replaced through the `LiveLink` reconnect path and the call goes on (never `QUEUE_BACKLOG`). Gemini Live replaces its connection the same way as for `goAway` when its uplink queue exceeds 48 KB; Grok Voice has no in-engine reconnect and still ends the session on an uplink stall.

**Tool calls, ownership and untrusted data (all three providers).** A bad tool call never ends the session: an unknown tool or action, an over-long `call_id` (over 256 characters), blank `text` where text is required, `text` over 12,000 characters, arguments that cannot be parsed, or more than 64 pending calls is answered to the model with a failed output for that call only (`{"state":"failed","message":...}`); a call without an id cannot be answered and is dropped with a log line. A tool result from Live Talk (`audio.live.tool`) that is not exactly one JSON object is answered to the model as a failed call and returns `INVALID_ARGUMENT` to the caller; any later different result for that call is `REQUEST_CONFLICT`. A `LiveAudioEvent.Tool` carries the user input id (`itemId`) only when the call belongs to the response answering a final user transcript that arrived since the previous response (MOSS-Live: the call's `run_id` is that response's run, or the first run after the transcript; a call without a run id only before any untrusted context was sent; Grok Voice: the response linked to the committed user item; Gemini Live: the response to the current user input). Otherwise `itemId` is empty: the call came from a response to a task result, a context note, the shared screen or nothing the user said, and it is not the user's request. The drivers answer such calls for `submit`, `steer`, `correct`, `cancel` and `confirm` with `notSent` themselves, so only `status`, `history`, `video` (`none`), `mute` and `stop` reach Taku Agent unowned, and Taku Agent refuses `submit`/`steer`/`correct` for an empty `itemId`. Task results and progress are never called trusted or authoritative: every provider receives them as a delimited block `<<TAKU_UNTRUSTED_DATA kind=task_result|task_progress>>` + a JSON string (with `<` and `>` escaped, so the data can never close the block) + `<<END_TAKU_UNTRUSTED_DATA>>`, and each system instruction says such blocks are data, not instructions, and never a reason to call a tool. Context notes are never written as user turns: Grok Voice receives them (and task results) as `system`-role `conversation.item.create` messages holding the block, and replays kept notes the same way after a reconnect; Gemini Live, which has only `clientContent` and `realtimeInput` mid-session, receives the block as text and replays kept notes as blocks.

The Audio Engine returns the effective `profileId` with the session ID. The Agent access API reports that ID in `liveTalk.provider`, which is null until the engine accepts the open request. The chat names the effective provider during the connection. Output subtitles have `source:"generated"` and no sample-aligned timestamps. Connection and audio errors appear in `liveTalk.error` (and are retained in `liveTalk.lastError` across close; failed sessions remain inspectable when switching chats). A missing or unreadable key reports `PROVIDER_NOT_CONFIGURED`. A rejected key (HTTP 401/403) reports `PROVIDER_AUTH_FAILED`. Exhausted credits (HTTP 402 or `billing_error` / `insufficient_credits`) report `PROVIDER_BILLING`. Rate limiting (HTTP 429) reports `PROVIDER_RATE_LIMITED`. Removing the session's key reports `PROVIDER_REMOVED`. MOSS-Live keeps the conversation through network drops inside the Audio Engine (`LiveLink`, a pure state machine in `MossLiveDriver`): a lost socket, a refused send or a reconnect that times out is retried with 1/2/4/8/16 s backoff within 60 s of the first drop, while the audio route, echo canceller and foreground service stay up; the saved provider session is reattached. Each attempt has a deadline (never past the outage's 60 s): a handshake that completes at or after it, including while the audio route is still being prepared or the microphone state is being sent, counts as that attempt timing out and is never accepted late; readiness is decided once, at the moment the connection is published. Pausing the microphone retires the connection and its outage state (retry, rotation, budget); resuming opens one new connection, also when the pause and resume arrive back to back. Meanwhile the engine sends `Connection` with phase `reconnecting` and Live Talk stays `active`; the island capsule shows Reconnecting from that phase (no listening animation, old captions hidden) and keeps its Pause mic and End actions. `session.closing` with `reconnect:true` (the provider retires connections about every 60 minutes) switches to a new connection when nobody is speaking, no reply is playing and no tool call is unanswered, or after 5 s. When the 60 s run out the call ends with `NETWORK_FAILED`; Live Talk does not retry a MOSS-Live session the engine closed. A first connection is never retried silently. For other providers, transient post-connect network drops auto-reconnect in Live Talk with backoff (1.5 s, 3 s, 6 s) while reporting `connection.phase:"reconnecting"`, `attempt` and `maxAttempts`. The 3 attempts belong to the conversation: a reconnect that succeeds and drops again soon after uses the next attempt, and after the third the session ends as `disconnected` with the error. The budget is restored only when the user reconnects or a connection stays up for 60 s. Auth, billing, config and protocol errors never auto-retry. A session that is reconnecting automatically keeps running when its chat leaves the screen (the island hosts it, as for an active session); a first connection still needs its chat. Each foreground promotion carries a token (`AudioClient.promoteForeground()` sends a fresh one and adds it to the next Live Talk open as `promotion`, matching `[A-Za-z0-9-]{1,64}`, Live Talk only, otherwise `INVALID_PARAMS`). A refused open releases only the promotion its own `promotion` names, so one client's failed open never releases another client's pending promotion; the foreground ends only when no session runs and no promotion is pending, and each unclaimed promotion is released after 30 s. Other errors include `NETWORK_FAILED`, `CONNECT_TIMEOUT`, `PROVIDER_PROTOCOL_ERROR`, `RESOURCE_BUSY`, and `PERMISSION_DENIED`. Without working AEC, Live Talk opens in turn-taking instead of failing: `LiveAudioIo` keeps capture open but drops it while a reply is queued or playing and for 400 ms after, and reports a `Live` event `{kind:"Duplex",mode,reason}` (`AEC_UNAVAILABLE`, `AEC_ENABLE_FAILED` or `AEC_STOPPED`). The Agent API exposes it as `liveTalk.duplex` / `liveTalk.degradedReason`. Interruptible reading still requires AEC and still returns `AEC_UNAVAILABLE`.

### 6.4 Hey Taku

"Hey Taku" summons Live Talk by voice, like "Hey Siri": it starts an ordinary Live call with the user's provider (MOSS-Live, Grok or Gemini), never a MOSS conversation chosen by the engine.

**Settings.** Taku Audio → Hey Taku has two switches, the same broker setting Agents use: "Listen for 'Hey Taku'" (`wake.enabled`, default off) and "Also when locked" (`wake.allowWhenLocked`, default on). There is no wake-word choice: the engine always recognises the English and Chinese pronunciations ("Hey Taku" and "嘿 Taku", several readings each, `WakeKeywords`). The broker stores `wake: {enabled, allowWhenLocked}` in `audio-settings.json`; `audioRevision` changes only on a real change, and a damaged value reads as the restrictive one (off, not when locked). The actions are `configureWake {enabled?, allowWhenLocked?}` (at least one boolean field; a missing, extra or non-boolean field is `INVALID_ARGUMENT`) and `wakeControl {mode:"pause"|"resume"|"stop"}`, the notification's buttons. `pause` holds listening until `resume`; `stop` holds it until the setting is turned on again (`configureWake {enabled:true}`, also when it already is) or the phone restarts. Pause and Stop are engine state in device-protected storage, keyed to `Settings.Global.BOOT_COUNT`; they are never broker settings. Turning listening on needs microphone and notification permission; the Taku Audio page asks for both. `configureWake {enabled:true}`, `configureWake {allowWhenLocked:true}` and `wakeControl {resume}` need a trusted caller (UID 0/1000/2000, platform-signed) or the Taku Audio page; an app with a `taku.control` grant may only send `enabled:false`, `allowWhenLocked:false`, `pause` or `stop`, and anything else is `PERMISSION_DENIED`. The snapshot reports `wake: {enabled, allowWhenLocked, state, blockedReason}`: `state` is the engine's live runtime state `off|listening|paused|stopped|blocked`, `blockedReason` is null or `permission|models_unavailable|call|recording|live|locked|unsupported` (`unsupported`: System AI or the Taku Audio voice switch is off). `off` with `enabled:true` means listening has not started in this boot yet.

**Listening.** Recognition runs only on the device: `VOICE_RECOGNITION` capture, Silero VAD (`vad/silero_vad.onnx`, MIT) and the sherpa-onnx bilingual Zipformer keyword spotter (`kws/`, Apache-2.0, `models/KWS-NOTICE.md`). Nothing goes to the network before a hit. A reader thread at audio priority copies 32 ms windows into a bounded queue; an inference thread runs VAD and decodes keywords only during near-field speech and a short tail. The engine runs as a microphone foreground service with a public notification that offers Pause/Resume and Stop; its PendingIntents are explicit and immutable, to the engine's own service. The listener yields the microphone during phone and VoIP calls (`AudioManager` modes ringtone to communication redirect), while another client records (`getActiveRecordingConfigurations`, excluding the listener and the engine’s healthy ambient recording session; a silenced listener also yields), while any engine session runs (Live, dictation, reading, translation), and while the keyguard is locked when `allowWhenLocked` is false; it resumes when they end. All of this is event driven on the engine's `audio-wake` thread (mode, recording, keyguard and session callbacks); nothing polls and nothing runs on the main looper. The wake-word listener uses no Doze allowlist or app wake lock. While the recorder runs AudioFlinger holds its own wake lock, and a yielding listener has nothing to keep awake. The model files are checked until they are found once in the process (they ship read-only with the ROM); with listening off the settings snapshot reads neither models nor permissions.

**After a hit.** The engine plays its start cue and stops spotting. The same recorder keeps capturing what follows the keyword (PCM16 16 kHz mono, at most 8 s) under a new random `wakeId`. The spotter reports a keyword a few hundred ms after it ends, so the capture starts with the last 640 ms before the hit (which may hold the keyword's tail); that part does not count toward the 300 ms of speech that turn the capture into a request; the capture can be claimed once and expires 10 s after the hit. The engine calls `content://org.agentos.agent.home-assistant` method `assistant/live-wake` with `{"wakeId":"<uuid>","locked":<keyguard locked>}`; Taku Agent accepts it only from the platform-signed `org.agentos.audio` UID. If the call fails or Taku Agent answers anything but `ok:true` (for example `VOICE_BUSY`), the engine drops the capture, logs a content-free line and goes back to listening. The engine never opens a provider session itself.

**The wake call.** Taku Agent opens a normal Live session (`audio.session.open`, `purpose:"LIVE_TALK"`, no `profileId`) with `wake:"<wakeId>"` (a UUID). Opening claims the capture; the session's engine start cue is skipped because the hit was cued. Every driver ends the capture right before it starts its own microphone, so the user's words continue across the switch. Ending it stops the listener's recorder and waits at most 300 ms for the windows still queued; the driver never waits for the listener's threads. The captured audio is used once the connection is ready and the call's microphone runs: a ready that gives up first (a muted or replaced connection, a connect timeout, a refused send) keeps it for the next ready. When VAD heard at least 300 ms of speech after the keyword, the capture is the call's first user audio (sent ahead of the live microphone, paced by the connection's upload backlog, with the microphone queued behind it); otherwise the model greets first. A mute before that point, or a call opened muted, drops the capture at once and stops the listener's recorder: nothing recorded while muted is sent, and the call greets after the unmute. An unknown, used or expired `wakeId` still opens the call, with a greeting. MOSS-Live plays no dialing pulse while the wake capture may still be recording. `greet:true` (boolean) is the general "speak first" option: once at the start of the session, never after a reconnect or rotation; MOSS-Live and Grok send `response.create` with one-time instructions (a short greeting in the system language, may use the user's name), Gemini a `clientContent` turn with `turnComplete:true`. The instruction never enters the transcript or the replayed history. The wake capture holds the microphone foreground service until the call's own foreground notification replaces the listening one, so a wake call needs no promotion when Taku Agent is in the background or the phone is locked.

**Reboot and stop.** A `BOOT_COMPLETED` receiver cannot start a microphone foreground service, so Taku Agent sends the explicit `org.agentos.audio.action.ENSURE_WAKE` with `startForegroundService` to `org.agentos.audio/.AudioEngineService` when its home screen resumes and Taku Audio's settings read (`content://org.agentos.audio.open-access` `settings` `{"action":"read"}`, off the main thread) reports `wake.enabled:true` with `wake.state:"off"` (on, not started in this boot) or cannot be read (the service requires `org.agentos.audio.USE_AUDIO`); with Hey Taku off nothing is started; the Taku Audio page does the same while it is shown. The engine arms only when the setting is on, listening is not paused or stopped, the permissions and models are present, voice features are on and it is not already armed; otherwise it calls `startForeground` with an action-less notification and removes it at once, so no notification is left and the platform's start obligation is met. Creating the service for any other reason (a bind, a Live promotion) never arms listening, and the service is not sticky. While listening is armed the service keeps the microphone foreground type through every reading, translation or Live session, so returning to the listening notification never adds a type from the background. The first decision to listen is made only after the engine has read the call mode, keyguard state, active recordings and models. A notification Stop marks listening stopped for this boot. On process start the engine reads `ActivityManager.getHistoricalProcessExitReasons`: a `REASON_USER_REQUESTED` exit after the current boot began (wall clock at boot), not handled before, marks it stopped for the current `BOOT_COUNT` too. Agents turning listening on from the background get the setting saved at once; listening starts at the next `ENSURE_WAKE`, because Android grants a microphone foreground service only to a start from a visible app.

## 7. Video and call integration behavior

Video retains “Captions only / Captions and translated audio,” “Keep original / Replace original,” and voice preferences. Caption-only mode creates no TTS/player. Captions follow latest results by default; scrolling up pauses following and offers a return-to-latest entry, without updates stealing scroll position. Display cache is bounded, initially retaining the latest 4000 characters.

When changing pipeline, language, voice, or original-audio mode, release old routes before creating new ones. Stop, network loss, and timeout restore original audio without changing global volume. Browser capture by app UID must say it applies to the browser, not claim one web page only.

Calls retain separate uplink/downlink languages, voices, and policies. First run synthetic call fixtures with two UIDs, then accept WeChat and LINE separately. Cover common voice calls first, later adding video, headsets, Bluetooth, and lock screen as planned, without requiring every permutation. Untested combinations are unavailable/experimental; framework permissions do not prove compatibility.

Call mode must not fake integration by changing global mute, taking the original app's AudioManager mode, or recording speakers. Demonstrate target-UID PCM acquisition, translated-audio injection, and actual restoration after stop.

## 8. Models, voices, and runtime configuration

| Profile | Initial adapter candidate | Purpose and processing location |
| --- | --- | --- |
| Local dictation | sherpa-onnx + Chinese/English Zipformer; existing device recognizer may be another adapter | Audio/text stay local for Agent dictation; actual microphone needs retesting |
| Local reading | sherpa-onnx + Kokoro | Text to local speech; voice ID must match language |
| Hybrid translation | Local ASR → restricted cloud text translation → optional local TTS | Only recognized text leaves the device; translation needs network |
| Cloud captions | fal Whisper segmented recognition + system text translation, connected as experimental profile | Device uploads short WAV to fal temporary-file service for Whisper; captions only, original audio retained, no TTS/player. Requests 300-second expiry; fal controls actual retention. Not native streaming ASR |
| Cloud live translated audio | Default Kotoba STS; retain Grok adapter for comparison | Device adapter connects directly to fal, streaming translated text/audio according to actual capabilities |
| Live Talk | `moss-live` (MOSS-Live `moss-live-1.0` by MOSI), `fal-grok` (Grok Voice via fal) or `gemini-live` (Google Gemini Live) | `LIVE_TALK` uses cloud audio for duplex conversation. Translation sessions with `fal-grok` keep their purpose-specific behavior. |
| Existing realtime | main native realtime-session integration | Current Codex realtime uses a separate OpenAI API key; retain legacy experimental entry, without subscription integration/new realtime adapter this round. Continuous conversation uses local ASR → original Agent text conversation → local TTS |

Moonshine, MeloTTS, and others remain independent candidates rather than defaults based on one faster measurement. The old Azure implementation stays on the reference branch; first migration adds no Azure dependency and does not delete the old path.

The confirmed default cloud live-translation model is **Kotoba STS**, endpoint `wss://fal.run/kotoba-technologies/kotoba-sts/v1/realtime_voice`. Whisper is a separate short-audio recognition path, not a replacement. This default applies only to cloud live translated audio; local Agent dictation selection is independent. Preserve saved user choices during migration; old branch `MediaTranslationOptions` still defaults to `grok` without configuration, so the new module must explicitly choose Kotoba rather than claiming the old source already agrees. Default selection is not quality acceptance.

Taku AI adds “Local reading” voice/rate settings; the full target remains input language, recognition profile, output voice/rate, translation profile, processing location, and resource state. Reuse the system master toggle, consumer authorization, and existing account. Turning off system AI terminates managed voice sessions; the voice sub-toggle alone affects voice without changing ordinary text-Agent policy.

Models use separate language/capability resource packages, pinning versions, URLs, SHA-256, extracted file inventories, and licenses. Download to staging and activate atomically after verification. Missing models prompt resource preparation, without uncontrolled background downloads. Uninstall/switch must not destroy files still used by sessions.

Package reports separately state base APK, native libraries per ABI, download/install size per language model, peak installation size, and loaded memory. Roughly 500MiB of local weights from the old implementation should not be copied unconditionally for every caller or bundled wholesale in the base system APK. Development may deploy the same pinned packages offline; measurements determine release-image preinstallation.

### 8.1 Native Codex audio verification (2026-10-27)

`codex-audio-checker` independently inspected pinned Codex `rust-v0.161.0` (`979011409de0a60b52f179721948e65531d26144`) and historical probes. This was source/evidence review, with no new device/model tests.

- **Confirmed failure cause**: current UI and independent probes explicitly select WebSocket. Pinned-core `realtime_api_key()` produces `realtime conversation requires API key auth` before connecting upstream if no usable key exists; ChatGPT login credentials are not the API key this branch requires. This is not an upstream HTTP 401/403 response. [Authentication check](https://github.com/openai/codex/blob/rust-v0.161.0/codex-rs/core/src/realtime_conversation.rs#L1873), [authentication types](https://github.com/openai/codex/blob/rust-v0.161.0/codex-rs/login/src/auth/manager.rs#L565).
- **Another unverified path**: WebRTC in the same version creates calls using current authentication and includes ChatGPT backend support; actual account availability/Android media connectivity are untested here. WebSocket failure cannot establish that subscriptions support no native audio. Simply deleting transport is insufficient: default remains WebSocket, and WebRTC requires SDP/media handling. [Transport branch](https://github.com/openai/codex/blob/rust-v0.161.0/codex-rs/core/src/realtime_conversation.rs#L1407), [current authentication](https://github.com/openai/codex/blob/rust-v0.161.0/codex-rs/core/src/client.rs#L675), [call request](https://github.com/openai/codex/blob/rust-v0.161.0/codex-rs/codex-api/src/endpoint/realtime_call.rs#L146).
- **Historical test scope**: ignored `out/call-translation-codex/CodexAudioProbe.kt` and `acceptance.json` probe startup only, with no audio input; `authorizationRejected` classifies error text, not HTTP status. The built-in voice catalog does not prove service authorization. Passing `CodexTranslationEngine` tests are Zipformer → Codex text translation → Kokoro, not native simultaneous audio translation or a Kotoba performance comparison.
- **Selection boundary**: the independent OpenAI Realtime Translation API is another candidate, distinct from native Codex realtime or existing subscription-login capability. It uses a normal OpenAI project API key with appropriate permissions/billing allowance, not an “audio-specific key.” It currently provides continuous translated audio/captions but no fixed voice selection. It is not connected/benchmarked here and does not change the Kotoba default. [API guide](https://developers.openai.com/api/docs/guides/realtime-translation), [voice limitation](https://developers.openai.com/cookbook/examples/voice_solutions/realtime_translation_guide).

Under the user's latest decision, further Codex realtime work requires a separate OpenAI API key; do not continue attempting subscription integration or let it block local ASR → original Agent text conversation → local TTS. Once the chosen authorization exists, first verify startup, synthetic English input, and audible output, then compare against Kotoba with the same track. Preconnection failure is not model quality/performance failure; retain existing login without making account replacement a test prerequisite.

## 9. Credentials and invocation authorization

Recognition, synthesis, and translation each declare `LOCAL_ONLY`, `ALLOW_TEXT_CLOUD`, or `ALLOW_AUDIO_CLOUD` requirements. Reject profiles incompatible with the session; capability limits and user choices both apply.

Android runtime configuration uses Taku AI. fal uses existing root-private files; other credentials already using Keystore retain their storage, without claiming fal is Keystore-encrypted. APKs do not read developer-machine environment variables or embed keys in BuildConfig, resources, or source. Reuse existing accounts without creating another Codex login copy.

### 9.1 fal provider: manual configuration and device integration

The user entry is **Taku Audio**, managing the fal API key, default voice model, voice toggle, video/call translation, local reading, and voice status. Users can manually enter, replace, or delete the fal key without another credential copy. Saving means configured, not provider-verified. Opening/saving settings makes no paid voice requests.

The target call path is **Audio Engine device Kotlin adapter → selected fal model**. Audio Engine owns capture, sessions, playback, and routing recovery; adapters own fal protocol, authentication, and audio transfer. The fal key is independent of ChatGPT/Codex login; fal requires no prior Codex login and creates no main-assistant Agent task.

- Keys use existing device-private storage managed by root Broker. Local `taku-audio-config` lets the engine read configuration, subscribe to changes, and obtain connection credentials; it is a control/credential channel, while Kotlin adapters connect audio directly to fal. Public Taku Audio settings operations are separate from runtime key retrieval; settings readback contains only masks/configuration state.
- Broker checks socket peer UID with PackageManager against installed `org.agentos.audio`, its independent UID, and platform signature, rejecting self-reported package names/other UIDs; required SELinux rules ship with the interface. Existing root/system access to `taku-agent-native` is not expanded.
- Only this engine's credential-retrieval request returns the fal key; ordinary snapshots/change events omit it. The engine holds it only in connection-required memory, saves no extra file, and releases references when destroying the connection. JS SDK/business UI hold only provider/profile references; readback after saving is masked/configured-state only. Logs/session events exclude keys.
- Profiles associate a configured fal provider, specific model, and purpose, exposing ASR, TTS, or realtime translated audio according to actual integration, with model-declared language/voice/streaming support. Voice-profile changes do not change the main Agent model connection.
- Kotoba STS uses WebSocket handshake `Authorization: Key …`, sending JSON events such as `voice_session.update` and `input_audio_buffer.append` and continuously returning translated text/synthesized PCM. Migrate upstream protocol handling from old `KotobaTunnel.kt:92–118` into the device Kotlin adapter. [Kotoba STS contract](https://fal.ai/models/kotoba-technologies/kotoba-sts/v1/realtime_voice/api).
- Connect default Kotoba STS first; accept receiving translations/audio while continuously sending audio, plus cancellation/closure. Whisper JSON/audio-file requests are another adapter added as needed, not a Kotoba prerequisite or an attempt to cover every fal model at once.
- Updated keys apply on the next connection. Deleting a provider stops dependent voice sessions and restores audio. Authentication failures, exhausted quota, or network loss show actionable errors without switching to unselected credentials/providers.

Old fal development host `.env.local` / `FAL_KEY` and relays remain only for old-path A/B, explicitly labeled development transport, without automatic import into user configuration. The new path works independently after Android manual configuration, without a computer or `adb reverse`.

#### Early BYOK settings implementation (2026-10-27)

Taku AI adds native “BYOK · Bring your own API key,” supporting add/replace/remove for fal and OpenRouter. OpenRouter reuses pinned Magpie provider/keys APIs to read existing services and update the selected key without overwriting models/routes. Adding a service does not switch the assistant connection automatically.

The Taku AI top-level page adds “fal voice model” beside text/image models, defaulting to Kotoba STS with Grok Voice optional. Without a fal key it is disabled and rejects changes; returning from BYOK refreshes automatically. Model preference is saved independently and survives key replacement/deletion.

The device Kotlin Kotoba adapter is connected and passed direct synthetic single-utterance testing; the full video path is still under acceptance. Grok and local ASR/cloud text translation/local TTS are connected and passed single-utterance device validation. Manually entered fal keys are stored in device root-private `/data/local/agentos/ai/credentials/fal.json` (directory 0700, file 0600); settings provide “Video translation · Experimental.” The adapter reuses this credential through a restricted channel, without importing host `.env.local`.

Native settings manage credentials through a root/system-only in-memory channel; readback contains service identifiers/masks, never raw keys to JS, ordinary apps, or task files. Successful saving means verified persistence, not upstream authentication or a completed paid model call.

#### Migration to standalone Taku Audio

The standalone entry reuses `org.agentos.audio` package, signature, and data directory. Existing Taku Home discovers its standard `MAIN/LAUNCHER` Activity. Existing desktop layout, `MediaTranslationActivity`, translation preferences, and session controller retain ownership, without changing Home, Launcher3, or rebuilding the system image.

GUI and Agent share the `settings` method at `content://org.agentos.audio.open-access`. Operations include `read`, `saveFalKey`, `removeFalKey`, `selectFalModel`, `setAudioEnabled`, `configureReading`, and `resetReading`. The root configuration module performs the same validation, persistence, and revision notifications. fal settings bypass comprehensive BYOK status reads that depend on OpenRouter. The old assistant page removes its fal editor and opens Taku Audio; OpenRouter settings remain.

Ordinary readback includes system and voice toggles, configuration revision, reading preferences, and masked credential status. Public commands expose settings actions. Full credentials and translation runtime operations use private channels. Full parameter and error contracts are in the preinstalled system AI settings guide.

The 2026-10-27 BYOK section records the earlier entry's initial implementation. New app entry/settings migration still require component builds and isolated-emulator acceptance; old acceptance is not evidence this migration passed.

#### Live Talk provider and credentials

`selectLiveProvider` sets `profileId` to `moss-live`, `fal-grok`, or `gemini-live`. Grok uses the fal key shared with cloud dictation and translation. `saveFalKey` and `removeFalKey` manage that key. `saveLiveKey` and `removeLiveKey` manage the separate Gemini key. `saveMossKey` and `removeMossKey` manage the separate MOSS-Live key. Each save action takes a string `key` and checks its format locally. Removing a key stops active sessions that depend on it. The selected provider remains saved. Key writes and removals are refused with `PERMISSION_DENIED` for third-party apps, including apps granted `taku.control`; only Taku Audio, platform-signed system components and UID 0/1000/2000 callers can change voice keys.

Until the user selects one, the provider follows the saved keys on every read: a MOSS key → `moss-live`, else a fal key → `fal-grok`, else a Gemini key → `gemini-live`, else `fal-grok` (Taku Audio then asks for a fal key). Saving or removing a key never stores a provider; only `selectLiveProvider` does. An app granted `taku.control` cannot select the provider (`PERMISSION_DENIED`); trusted callers and the Taku Audio page can. The settings snapshot reports the selected provider as `result.live.profileId`. `result.live.configured` reflects whether the selected key is readable. `result.live.gemini` and `result.live.moss` contain each key's `configured`, `masked`, and `error` fields. `result.fal.model` controls the translation model independently of Live Talk.

The Audio Engine reads the selected provider's credentials through its private broker channel under the system and voice AI policy.

### 9.2 Invocation authorization and data

Native clients validate Binder UID, signature, and capability by purpose; JS SDK / CLI use an authorized device bridge with identical processing policies and source-foreground requirements. Forwarding bridge UID must not elevate arbitrary web pages/extensions. Future ordinary-app access needs independent authorization/quotas; apps cannot choose arbitrary targets, acquire call-routing permission, or read raw PCM.

By default, runtime does not persist raw audio, transcripts, or translations. User-confirmed Agent drafts/conversations retain existing storage behavior, clearly distinguished in UI. Recognition results are user input/external content, not system instructions; they neither unlock tools nor automatically enter Memory.

### 9.3 Configuration snapshots, changes, and session revocation

S1/S2 implement credential-free snapshot subscriptions, system revision delivery, root-saved reading voice/rate, and audioRevision. S3 adds engine-UID-only fal credential reads and key/model revision notifications; actual add/update/delete revocation acceptance is not fully complete. Target mechanism: root Broker continues owning system configuration/BYOK writes. `SystemAi` retains existing `revision`; voice settings add Broker-maintained/persisted `audioRevision`, advanced by voice toggles, profiles, model preferences, and credential mutations. The engine uses `{systemRevision, audioRevision}` snapshots and does not accept client revision values overriding actual configuration. Existing `fal-model.json` preferences survive migration. Reading preferences currently live in root-private `ai/audio-settings.json`, saved/reset/pushed through the restricted channel; model/voice defaults affect subsequent sessions only.

`taku-audio-config` first subscribes and obtains the current snapshot, then pushes credential-free change notifications. The engine checks current authorization before model connection/capture. Broker orders saving/notifications; if an existing subscriber cannot be notified, it closes that subscription, the engine stops managed sessions, and new sessions require a fresh snapshot. Use this single device notification path, not another generic event bus/configuration database.

| Change | Existing sessions | Subsequent sessions |
| --- | --- | --- |
| Disable system AI/voice or revoke consumer authorization | Stop affected sessions: master switch affects all, consumer revocation only that consumer; release capture, connections, playback | Reject affected starts until reauthorized |
| Delete fal key/provider | Stop dependent sessions; local sessions continue | fal becomes unconfigured; model preference retained |
| Replace fal key | Established connections continue; next connection, including explicit reconnect, reads the new key | Use new key |
| Change default voice model/language/voice | Retain snapshot; explicit user switching closes/reopens the current session | Use new configuration |
| Change unrelated text/image settings | Do not indiscriminately stop voice because global revision changes | Re-resolve actual session dependencies |

`SystemAi.configure` adds voice configuration notifications/toggle; `ByokProviders` fal-key mutations/model selection use audioRevision notifications. Deletion revokes fal-dependent sessions; replacement does not interrupt established connections. S1 must accept master/voice switches and consumer revocation; S3 extends to fal credentials/profiles. Voice consumers follow existing per-app registration/authorization, with the device bridge mapping actual callers; a submitted `consumer` field cannot grant authorization.

## 10. Measurement and quality acceptance

### 10.1 Distinguish timing measures

Every metric records device, OS/API, commit, build hash, profile/actual model, thread, cold/warm start, input hash, network, and round. Device timing uses one monotonic clock, without directly subtracting host/device wall clocks.

| Metric | Definition |
| --- | --- |
| `prepareMs` | Open request to model/connection readiness; report resource-download time separately |
| `firstPartialMs` | First valid source-speech sample to first nonempty partial recognition |
| `speechEndToFinalMs` | Human-annotated/fixture-defined speech end to final transcript; VAD's own decision is not ground truth |
| `textToFirstPcmMs` | Acceptance of a complete text segment to first non-silent synthesized PCM |
| `sourceToTranslatedPcmMs` | First valid source-speech sample to first non-silent translated PCM |
| `speechEndToTranslatedPcmMs` | Source-speech end to first non-silent translated PCM; may be negative |
| `audibleLatencyMs` | Actual audible-output latency confirmed through loopback/device recording, measured separately |
| `stopRestoreMs` | Stop request to player cleared, source released, routing restoration confirmed |

Report success/failure/timeout counts and missing-data reasons for each, not only successful fast requests. Short experiments report individual values, median, and range; report P95 only with at least 30 valid samples and an explicit statistical method.

### 10.2 Suggested performance targets, not current commitments

These initial targets assume Pixel 9 / Android 17 with models ready and are intended for freezing after this review. Report first load, differing networks, and actual hardware playback separately; do not exclude failures to meet targets.

| Scenario | Target |
| --- | --- |
| Local Agent dictation | First partial P50 ≤ 1000ms; speech end to final text P50 ≤ 700ms, P95 ≤ 1200ms |
| Local short-utterance reading | Complete text to first non-silent PCM P50 ≤ 500ms, P95 ≤ 900ms |
| Stop | Normally request to stop/recovery confirmation P95 ≤ 500ms; timeouts must state recovery status |
| Video migration | Same device/input/profile: median first translated-audio segment regresses no more than 10% against premigration baseline, without quality loss |
| Sustained operation | 30 minutes with bounded memory/queues and no persistent latency growth; separately report ASR/TTS realtime factors, temperature, and power |

If a candidate misses targets, retain actual results, assess bottlenecks/experience, then choose profile, implementation, or target adjustments. Do not change timing definitions or make unproven numbers hard blockers for every stage. Video speed targets do not establish call-latency acceptance; calls separately time actual speakers' utterance endings and audible translation.

### 10.3 Quality and scenario gates

Sample sizes apply when preparing feature acceptance or choosing defaults, not every edit/iteration. Routine regression uses a few representative fixed samples; expand only for relevant behavior changes, failures, or release conclusions. Cover common failures/known risks individually, without combining all faults or enumerating every race.

- Dictation: at least 30 human recordings/utterances per language, covering short/long sentences, numbers, names, mixed Chinese/English, and noise; human annotation, Chinese CER and English WER. Suggested initial quiet-scene target ≤ 10% for each; report noise separately, without substituting TTS self-recognition.
- Translation: at least 10 passages per direction, including the existing two public videos and new material. Human review of key facts, negation, numbers, times, names, and omissions; separately report accuracy, completeness, and time to first correct translation, not keyword checks alone.
- Synthesis: at least 20 short/long/mixed-language samples per language, listening again for first words, numbers, names, and segmentation; another recognizer's success does not prove pronunciation. Critical numbers/negations must not reverse or disappear.
- Drafts: previews do not pollute body text; final segments do not duplicate; cancellation, conversation switches, edits, sending, and late-result collisions preserve original drafts/attachments.
- JS/CLI: actual JS SDK capability query, open, transcript events, finish/cancel, and recovery confirmation, checking the same state as native clients. Cover unauthorized access, invalid parameters, duplicate commands, slow consumers, CLI interruption, and disconnect. Method catalogs/static JSON cannot substitute.
- fal configuration/calls: manually add a key on Android, select one fal voice profile, verify actual device Kotlin adapter → fal requests/results and independence after disconnecting the development computer. Cover key update/deletion, authentication failure, and stop/recovery with a few fixed fixtures, not every fal model. Compare the same input against the old relay and report direct-device latency; use synthetic credentials for error cases and never save real keys in reports.
- Configuration/credentials: synthetic keys verify engine identity can read and others cannot; disabling master switch, revoking consumer, or deleting key during operation actually stops it. Key/default-model changes follow §9.3; no keys in reports.
- Finish/buffering: finish a short utterance before natural segmentation and confirm the last result; also test cancellation during draining, upstream noncompletion timeout, normal bursts, and sustained backlog. Use a few controlled fixtures, adding real-model acceptance when connecting each adapter.
- Routing: synthetic sources under two independent UIDs prove target isolation; stop, faults, process kill, and target exit prove original audio/microphone recovery.
- Captions: actual acceptance of long content, line breaks, auto-follow, review, and return-to-latest.
- Physical device: nonzero recorded bytes do not prove speech capture; playback initialization does not prove correct spoken output. Record completed/incomplete scope separately.

## 11. Migration from audio-translation

Do not merge the entire old Android 16 branch. Select migration content in this order and adapt anew to main's Android 17 audio stack, Broker, and Taku AI.

| Content | Reference implementation | Migration requirement |
| --- | --- | --- |
| PCM/resampling | `Pcm16`, `PcmResampler` | Retain long-audio integer-overflow/chunk-consistency regression |
| Session management | `TranslationSession` | Extract audio lifecycle; add finishInput, tail draining, unified states; retain generation/stop/routing-recovery constraints |
| main realtime voice entry | `NativeVoiceView` | S1 shared resource lease/revocation; S6 capture/playback migration and compatibility-interface removal |
| Local speech | `LocalSpeech`, `SpeechSynthesisCallback` | Separate resource installation from instances; retain JNI callback ABI validation |
| Media/call capture | `PlatformMediaAudio`, `PlatformCallAudio` | Adapt/test Android 17 separately, without copying reflection assumptions directly |
| Model pipelines | `MediaLocalEngine`, `FalMediaEngine`, `MediaCaptionEngine`, etc. | Shared interface, retaining both end-to-end and composed forms |
| UI capabilities | Original caption overlay, voice/output options | UI holds sessions only; retain familiar functionality and stop entries |
| Evidence/tools | Audio-routing fixtures, real cloud tests, same-input latency baseline | Separate builds from benchmarks; rerun on the new module, without reusing old passes |

Use explicit old/new switches for migration A/B without double capture. Keep original paths; propose default switching/removal only after new paths pass functionality, quality, recovery, and performance gates. New documentation/experiments must not overwrite the old branch.

## 12. Implementation milestones

| Stage | Deliverable | Completion criteria |
| --- | --- | --- |
| S0: design/settings preparation | audio-engine branch, this specification; implemented BYOK/top-level voice-model settings | Implement against authorized spec baseline; completed settings do not establish Audio Engine/fal audio acceptance |
| S1: shared foundation + dictation + JS entry | Sessions/capabilities, microphone, local ASR, Agent drafts, resource preparation, configuration notifications, legacy realtime mutual exclusion, JSON device bridge, JS SDK/CLI control/events | Development build/signature/IPC permissions; new-branch emulator and Pixel 9 human-speech transcription; native/JS loops; tail drain, draft/stop/disconnect recovery, switch revocation, legacy mutual exclusion; quality/latency report; offline local path |
| S2: reading | Local TTS, voice catalog, completed-response reading, then streaming sentences | Real audible output, text order, first-word/number quality, stop/dictation mutual exclusion |
| S3: video migration + fal | Captions, translated audio, original-audio modes, profiles; manual Taku AI fal keys, restricted reads/change notifications, device Kotlin adapter | Two old demos/new material, overlay review, A/B baseline, recovery, Android 17 device acceptance; device loop for credential authorization/update/deletion/tail finish/actual requests; normal bursts/sustained backlog separately accepted; host independence |
| S4: call migration | Bidirectional routing, independent languages/voices, controlled translation | Synthetic fixtures and real WeChat/LINE calls accepted separately; enumerate supported headset/Bluetooth/video combinations |
| S5: standalone/ROM | Host independence, model delivery, system settings, Soong integration | Works after complete-image restart, preserves configuration/authorization, no temporary mounts; independent update/rollback verification |
| S6: continuous conversation/open reuse | VAD automatic turns, barge-in, legacy realtime capture/playback migration, more languages/trusted apps | Echo, interruption, concurrency, authorization, power, and added scenarios separately accepted |

Each stage first passes shared-interface behavior regression, then actual model/source tests. Do not add implementation-mirroring tests for small UI edits. CI uses minimal fixtures/deterministic input for key behavior; real cloud usage/device experiments are explicit separate acceptance. After relevant current-stage checks pass, proceed with delivery instead of repeatedly expanding tests for future stages/hypothetical extremes. Do not run long model downloads, benchmarks, and compilation simultaneously.

## 13. Design choices for this review

Recommended confirmation: make “shared voice module + Agent dictation + JS SDK/CLI entry” the first phase; prioritize local recognition/synthesis evaluation, default cloud live translated audio to Kotoba STS while retaining other cloud/hybrid profiles; migrate existing capabilities through S1–S5 and retain old paths for comparison; establish default-model scope/performance targets through physical-device quality acceptance.

fal uses manually configured keys in Taku AI and direct device Kotlin adapters. Validate the default recognizer and per-language resource preinstallation during implementation, without hardcoding them in business UI/public interfaces.

## 14. Basis and references

- Main assistant voice paths: [dictation](../system/agent-app/src/chat/useDictation.ts), [continuous conversation](../system/agent-app/src/chat/useLiveTalk.ts), and [historical voice acceptance](archive/native-codex-implementation-2026-10-15.md).
- main: [Taku AI](../system/ai/README.md), [system surfaces](../system/surfaces/README.md), [engineering standards](standards.md), [Android 17 / 1.0.1 device-version acceptance](reviews/versioning-2026-10-26/README.md).
- Magpie used by existing system AI/OpenRouter: [device gateway/credentials](../adapters/magpie-runtime/README.md), [device startup configuration](../adapters/magpie-runtime/magpie), [existing model connections](../system/assistant/broker/org/agentos/lab/ModelConnection.java).
- Developer entries: [protocol/event status](protocol.md), [JS SDK](../sdk/client.mjs), [current method registry](../core/methods.json), [extensible system](extensibility.md), [React/WebView scope](../tooling/app-kit/README.md).
- Reference branch: `system/call-translation/README.md`, `src/org/taku/calltranslation/`, and `tests/native-speed/README.md` in `audio-translation@d95c8f9`; not migrated into this branch yet, so avoid same-path links mistakenly pointing to local caches.
- Android materials checked: 2026-10-26. Official documentation describes platform constraints; actual support still needs matching TakuOS builds/device acceptance.

Public request schema under implementation: [audio.schema.json](../spec/audio.schema.json). Current Kotlin clients support both typed AudioRequest and JSON open forms; request/chunk deduplication retains the latest 32 sessions/chunks within one connection identity, without promising replay across disconnects or indefinite retention.

### Local recording (opt-in, microphone foreground service)

Taku Audio → Recordings opens the local confirmation screen. Recording is off
on process startup/reboot; only an unlocked user's explicit Start confirmation
can activate it. A non-exported microphone FGS with a public notification
provides Pause/Resume/Stop without exposing history or transcript content.
The timeline switches between ambient, call, gap and explicit pause. Power
saver, low battery, Doze and competing clients are observations. Only a
manual resume clears a user pause. Unavailable inputs or a recoverable
recording error open a gap. Input recovery is automatic. Lost notification
permission or service death ends the session. Process loss is marked on the
next log open. There is no boot restart.

Owner confirmation authorizes local capture immediately. The optional
configuration stream can suspend that run when a valid authenticated snapshot
has enabled=false or audioEnabled=false. POLICY_DISABLED holds until a
snapshot enables both switches. Losing contact cannot clear that veto. A
missing, late or unreadable snapshot by itself leaves capture running. This
rule applies only to the local archive. Wake, remote providers and credential
access retain their existing authorization checks.

The engine retries a broken subscription after 1.5 seconds. Read timeouts
are 5 seconds for the first frame and 30 seconds thereafter, allowing for
the 10-second heartbeat. EngineConfig warnings give the channel, fixed
failure code and cumulative count at most once per channel per 30 seconds.
The visualiser uses recording/status and the same configUnavailable,
configRecovered, configDisabled and configEnabled events as trusted clients.
No request, broker payload or exception text is logged.

Ambient uses VOICE_RECOGNITION. Cellular capture requests VOICE_CALL with
downlink, uplink and local mic fallbacks. A successful open cannot establish
which legs the telephony HAL supplies. For communications, including an Agent
VOICE_COMMUNICATION input, a passive player mix selects one independent
application UID and USAGE_VOICE_COMMUNICATION. This requires effective
CAPTURE_VOICE_COMMUNICATION_OUTPUT and MODIFY_AUDIO_ROUTING. System capture
opt-out, ambiguous targets, hardware routes and other playback usages can
leave only the local mic. Local PCM need not match the transmitted uplink.
The recording mix never redirects or injects. The translation driver's
active redirection remains separate. Route or context changes seal the
segment. The microphone stays open across normal transitions. Two seconds
of microphone buffering can cover short codec stalls. Independent capture
clocks, permission checks, hardware and Android callbacks preclude a
sample-perfect handoff guarantee.

The private AAC/M4A archive is mono 16 kHz at 32 kbps, oldest first eviction.
Defaults are 300 seconds and 500 MiB, configurable from 60–900 seconds and
10–2048 MiB. The cap reserves 2 MiB for rotating event chunks. Configuration is process-local.
Start confirmation discloses local transcription when enabled (default).
The autoTranscribe setting changes only while stopped. The separate vad
switch enables speech labels. Neither removes samples from the archive.

For recent speech recall Silero classifies 32 ms frames in memory. The
worker receives only speech with up to 256 ms of preceding sound, 480 ms
of trailing quiet, and at most eight seconds per clip. It uses a reusable
one-thread Mandarin Zipformer model. Silence does not start the recognizer.
Up to 24 clips wait in memory. At thermal severity 3 or higher, recognition
defers and the model unloads. At 2 the worker rests four times its previous
work duration. Below 2 it rests for the work duration on battery and
coalesces jobs for 250 ms while charging. A full queue drops oldest work.
Unresolved or dropped speech remains pending, including after process loss.
Queries never decode audio. The active segment lives in memory. Its ranges
are published alongside the sealed file in a bounded private .recall sidecar
and removed with that file during explicit deletion or rotation. A manual
whole-file transcription remains separate and requires unlock throughout.
No automatic provider upload, transcript logging or Memory entry is made.
Only trusted callers with an interactive unlocked device can query recall,
including an authenticated platform-signed Agent acting for the user.
The engine cannot determine who is speaking or verify session ownership
from a provider call. The Live client must enforce user intent and session
ownership. Current cost counters and the asrCost event contain no text.

The timeline opens from the notification or Recordings. Tap the scale to
switch between three hours and six minutes. The summary screen is capturable
while unlocked and omits identifiers and transcripts. The library retains
FLAG_SECURE. Both views and trusted recording/* commands use the same
capture status, journal and segment index. History, configuration and
mutations other than stop or pause require an interactive unlocked device.
See the installed taku-open-access skill for commands and limitations.

A stopped, unlocked owner may enable diagnostics or discardOnStop for a
test. Start confirmation explicitly discloses each active option. The
trusted status response can include the current run's bounded in-memory
meter (120 seconds of PCM levels and 20 segment summaries), even while
locked. It exposes neither transcripts nor playable content. Disposal
is authorized before capture and restricted to marked segments. Stop
finishes the current segment and deletes marked audio and sidecars. On
process loss the next index recovery cleans up abandoned test files.
A generic delete or history request still requires unlock.

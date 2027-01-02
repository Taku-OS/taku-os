// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/** Device-independent session semantics. PCM and credentials stay behind the driver. */
enum class AudioPhase { Preparing, Ready, Running, Draining, Stopping, Closed }
data class AudioRequest @JvmOverloads constructor(val purpose: String = "DICTATION", val language: String = "zh-CN",
    /** Empty for Live Talk means the model the user selected; the engine refuses any other name than that one. */
    val profileId: String = if(purpose=="LIVE_TALK") "" else if(purpose=="LEGACY_REALTIME") "native-realtime" else if(purpose=="SPEAK") "kokoro" else if(purpose in listOf("MEDIA_TRANSLATE","CALL_TRANSLATE")) "fal-kotoba" else "zipformer", val voiceId: String = "", val speed: Float = 1f,
    val targetLanguage: String = "zh-CN", val targetPackage: String = "", val output: String = "CAPTIONS", val originalAudio: String = "KEEP",
    val outgoingProfileId: String = profileId, val outgoingVoiceId: String = "", val outgoingSpeed: Float = 1f,
    val interruptible: Boolean = false, val muted: Boolean = false, val history: List<LiveHistoryTurn> = emptyList(),
    /** Live Talk only: the video source the user chose earlier in this conversation (`none` or `screen`), or null for the default. */
    val video: String? = null,
    /**
     * Live Talk only: the `wakeId` of a "Hey Taku" hit. The session uses the words spoken after the
     * keyword as its first user input, or greets when there were none (or the id is unknown or expired).
     */
    val wake: String? = null,
    /** Live Talk only: the model speaks first, once at the start of the session (never after a reconnect). */
    val greet: Boolean = false,
    /**
     * Live Talk only: the caller carries out [LiveAudioEvent.ScreenAction] and answers each one. Without
     * it no model is told that it can operate the phone or draw on it.
     */
    val screenActions: Boolean = false)

data class AudioEvent(val sessionId: String, val sequence: Long, val phase: AudioPhase, val type: String,
    val text: String = "", val segment: Long = 0, val final: Boolean = false,
    val reason: String = "", val completion: String = "unknown", val restored: Boolean = false,
    val chunkIndex: Long = -1, val playbackState: String = "", val frames: Long = 0,
    val sampleRate: Int = 0, val nonSilent: Boolean = false, val monotonicMs: Long = 0,
    val textKind: String = "source", val direction: String = "input",
    val dictation: DictationSessionMetadata? = null, val profileId: String = "", val language: String = "",
    val drainDeadlineMonotonicMs: Long? = null, val level: Float = 0f, val live: LiveAudioEvent? = null)
sealed interface LiveAudioEvent {
    data class Input(val itemId: String, val text: String, val final: Boolean) : LiveAudioEvent
    data class Output(val responseId: String, val text: String, val final: Boolean) : LiveAudioEvent
    data class Playback(val responseId: String, val state: String) : LiveAudioEvent
    data class ResponseDone(val responseId: String, val itemId: String) : LiveAudioEvent
    /**
     * A provider tool call for Taku Agent. [args] is the provider's complete argument object as JSON
     * (e.g. `taskId`, `optionIndex`). [itemId] is the user input the call answers: set only when the
     * call comes from the response answering a final user transcript that arrived since the previous
     * response. An empty or blank [itemId] means the call is NOT the user's request (the model made it
     * while answering a task result, a context note, the shared screen or nothing the user said): Taku
     * Agent must refuse `submit`, `steer` and `correct` for it. Drivers already answer such calls for
     * `submit`, `steer`, `correct`, `cancel` and `confirm` with `notSent` themselves, so only
     * `status`, `history`, `video` (`videoSource:"none"` only), `mute` and `stop` arrive unowned.
     *
     * [evidence] says how the phone knows what the user asked for: [TRANSCRIPT] when an [Input] with this
     * [itemId] carries the words, [SPEECH] when the phone only heard the user speak and the model never tells
     * the words (there will be no [Input]; [text] is what the model made of them), [NONE] without [itemId].
     * [SPEECH] does not prove a request. Whoever carries it out may refuse it (`notSent` with
     * `USER_REQUEST_REQUIRED`) or ask the user first, and answers the call only once that is settled: the
     * model is told nothing until then, and a [ToolCancelled] ends the wait.
     */
    data class Tool(val callId: String, val itemId: String, val action: String, val text: String, val args: String = "{}",
        val evidence: String = if(itemId.isBlank()) NONE else TRANSCRIPT) : LiveAudioEvent {
        companion object { const val TRANSCRIPT = "transcript"; const val SPEECH = "speech"; const val NONE = "none" }
    }
    /**
     * One step the model takes on the screen, for a caller that opened with [AudioRequest.screenActions].
     * [args] is a JSON object; points count from the top left in a grid of `width` x `height` that spans
     * the whole screen, whatever its real size. The caller decides whether the step is allowed, carries it
     * out and answers with [LiveAudioCommand.ToolResult] (`state` `done` or `failed`, and `message`).
     * [itemId] is the user input this step answers directly. It is empty for a step the model takes on its
     * own, after seeing what an earlier one did or because of anything else than the user's words.
     * [seenAt] is when the newest picture the model can have gone by was taken (`elapsedRealtime`
     * milliseconds), also if it was sent again later. What moved on the screen since, the model has not seen.
     * From [deadline] (the same clock) on nothing may begin any more; a [ToolCancelled] then says so too.
     */
    data class ScreenAction(val callId: String, val action: String, val args: String, val itemId: String = "", val seenAt: Long = 0, val deadline: Long = 0) : LiveAudioEvent
    data class Mic(val muted: Boolean) : LiveAudioEvent
    data class Speech(val active: Boolean) : LiveAudioEvent
    data class TaskResult(val offerId: String, val sent: Boolean) : LiveAudioEvent
    /** The provider confirmed it received the output of tool call [callId] (MOSS-Live `conversation.item.created`). */
    data class ToolDelivered(val callId: String) : LiveAudioEvent
    /**
     * The provider stopped waiting for async tool call [callId] (MOSS-Live `taku_agent_submit`): it was
     * cancelled or superseded, or its 120 s wait ran out ([reason]). The task keeps running; its outcome
     * is reported as an ordinary task update instead of through the call.
     */
    data class ToolCancelled(val callId: String, val reason: String) : LiveAudioEvent
    /**
     * Video sharing state. [source] is `none` or `screen`; [masked] means frames are
     * withheld for privacy (locked device or `FLAG_SECURE`); [phase] is `off`, `switching`,
     * `active`, `paused`, `masked` or `error`; [reason] explains a stop or pause (`DEVICE_LOCKED`,
     * `FLAG_SECURE`, `NETWORK_THROTTLED`, `VIDEO_UNSUPPORTED`, `PERMISSION_DENIED`, `CAPTURE_FAILED`, ...).
     */
    data class Video(
        val source: String,
        val active: Boolean,
        val masked: Boolean = false,
        val reason: String = "",
        val phase: String = if(active) "active" else if(masked) "masked" else if(reason.isNotBlank()) "error" else "off",
    ) : LiveAudioEvent
    /**
     * Live connection phase and signal quality. [phase] is `connecting`, `handshaking`, `reconnecting` or
     * `connected`; [rttMs] is measured WebSocket ping/pong latency when available; [quality] is
     * `good`, `fair`, `poor` or `unknown`. [timings] is the per-stage connect breakdown (monotonic
     * milliseconds, `null` for a stage not reached or skipped by a reused connection); it is sent on
     * the `connected` and `failed` phases and contains no credential, URL or speech.
     */
    data class Connection(val phase: String, val rttMs: Int? = null, val quality: String = "unknown", val uploadQueueBytes: Long = 0L,
        val timings: Map<String, Any?>? = null) : LiveAudioEvent
    /**
     * Live audio moved to another communication device mid-session. [device] is the device kind
     * (`speaker`, `bluetooth_sco`, `ble_headset`, `usb_headset`, `wired_headset`, ...; never an address
     * or product name); [reason] is `device_added`, `device_removed` or `platform_changed`.
     */
    data class Route(val device: String, val reason: String) : LiveAudioEvent
    /** `full-duplex` with echo cancellation, else `turn-taking` with the reason it degraded. */
    data class Duplex(val mode: String, val reason: String?) : LiveAudioEvent
}
sealed interface LiveAudioCommand {
    data class Mute(val muted: Boolean) : LiveAudioCommand
    data class Text(val text: String) : LiveAudioCommand
    data class ToolResult(val callId: String, val result: String) : LiveAudioCommand
    data class Result(val offerId: String, val afterInput: String, val text: String) : LiveAudioCommand
    /** Share `screen` frames with the provider, or `none` to stop. */
    data class SetVideo(val source: String) : LiveAudioCommand
    data class RequestKeyframe(val reason: String) : LiveAudioCommand
    /** Context for the model that must not prompt a reply (background task progress). */
    data class ContextNote(val text: String) : LiveAudioCommand
}
data class LiveHistoryTurn(val role: String, val text: String)
data class DictationBackend(
    val profileId: String,
    val languages: List<String>,
    val processing: String,
    val requiresLocalModels: Boolean,
    val requiresFalKey: Boolean,
    val maxCaptureMs: Long?,
    val drainTimeoutMs: Long,
)
data class DictationSessionMetadata(
    val settingsScope: String?,
    val settingsRevision: Long?,
    val requestedProfileId: String,
    val processing: String,
    val fallbackReason: String?,
    val maxCaptureMs: Long?,
    val drainTimeoutMs: Long,
)
/** Shared resource metadata only. No session ID, caller identity, transcript or PCM. */
data class AudioResourceState(val busy: Boolean,val purpose: String="",val profileId: String="",val phase: AudioPhase?=null,
    val ownedByCaller: Boolean=false,val previousRestoreConfirmed: Boolean?=null)
class AudioFailure(val code: String, message: String) : Exception(message)
interface AudioDriver {
    interface Sink {
        fun ready()
        fun progress(message: String) {}
        fun inputEnded() {}
        fun text(text: String, final: Boolean)
        fun level(level: Float, frames: Int) {}
        fun translation(text: String, final: Boolean) {}
        fun directionalText(direction: String,kind: String,text: String,final: Boolean) {}
        fun playback(index: Long, state: String, frames: Long, rate: Int, nonSilent: Boolean) {}
        fun directionalPlayback(direction: String,index: Long,state: String,frames: Long,rate: Int,nonSilent: Boolean){playback(index,state,frames,rate,nonSilent)}
        fun interrupted() {}
        fun live(event: LiveAudioEvent) {}
        /**
         * Hands [event] on only if [allowed] holds at that moment, and returns its answer. [AudioRuntime] asks it under
         * the lock under which it passes commands to the driver: once the command that withdrew a permission has
         * returned, nothing follows that needed it. Never call this while holding a lock that [allowed] or
         * [AudioDriver.live] takes.
         */
        fun liveIf(event: LiveAudioEvent, allowed: () -> Boolean): Boolean = allowed().also { if(it) live(event) }
        fun completed()
        fun failed(code: String)
        fun released(restored: Boolean = true)
    }
    fun start(sink: Sink)
    fun submit(index: Long, text: String) { throw AudioFailure("UNEXPECTED_INPUT", "This session does not accept text") }
    fun live(command: LiveAudioCommand) { throw AudioFailure("UNEXPECTED_INPUT", "This session does not accept live commands") }
    fun finish()
    fun drainTimeoutMs(): Long = 5000
    /** Request cancellation; Sink.released confirms native resources are no longer in use. */
    fun close()
}

/** What a Live Talk driver can do. What one call may do is less: the caller, the user and the lock screen narrow it. */
enum class LiveCapability(val id: String) {
    /** The model receives the shared screen. */
    SCREEN_SHARE("screenShare"),
    /** `audio.live.snapshot` hands out one still of the shared screen. */
    SNAPSHOT("snapshot"),
    /** The model is told the controls on the screen, not only its picture. */
    OBSERVE_NODES("observeNodes"),
    /** The model operates the phone through [LiveAudioEvent.ScreenAction]. */
    ACT("act"),
    /** The model draws on the screen through [LiveAudioEvent.ScreenAction]. */
    ANNOTATE("annotate"),
    /** The model hands work to Taku Agent. */
    DELEGATE("delegate"),
    /** Speaking over the model stops it. */
    INTERRUPT("interrupt"),
    /** The user's words come back as text ([LiveAudioEvent.Input]). */
    INPUT_TRANSCRIPT("inputTranscript"),
}

/** One Live Talk model as the phone knows it. The only place that says what it is and what it can do. */
class LiveProfile(
    val id: String,
    /** The provider's model name; empty when the user names it. */
    val modelId: String,
    /** Which service answers. A name, never an address. */
    val endpointRef: String,
    /** Whose login or key pays for it: the entry of the settings snapshot that says whether it is there. */
    val account: String,
    val capabilities: Set<LiveCapability>,
    /** The phone reads the answers aloud itself, so the reading voices must be installed. */
    val speaksOnPhone: Boolean = false,
    /** The phone writes down the user's words itself, so the recognition model must be installed. */
    val hearsOnPhone: Boolean = false,
    val processing: String = "CLOUD_AUDIO",
    /** Says when it received the answer to a tool call ([LiveAudioEvent.ToolDelivered]). */
    val confirmsResults: Boolean = false,
)

/** Implemented cloud profiles and the voices exposed by this build. */
object AudioProfiles {
    const val LIVE_GROK = "fal-grok"
    const val LIVE_GEMINI = "gemini-live"
    const val LIVE_MOSS = "moss-live"
    const val LIVE_SKYDIVE = "skydive"
    const val LIVE_QWEN = "qwen-omni"
    const val LIVE_LOCAL = "local"
    private val conversation = setOf(LiveCapability.DELEGATE, LiveCapability.INTERRUPT, LiveCapability.INPUT_TRANSCRIPT)
    private val screen = setOf(LiveCapability.SCREEN_SHARE, LiveCapability.ACT, LiveCapability.ANNOTATE)
    /** The broker saves only these ids; tests/LiveProfileRegistryTest.py keeps both lists the same. */
    val liveProfiles = listOf(
        // Skydive never says what it heard.
        LiveProfile(LIVE_SKYDIVE, "skydive", "chatgpt-realtime", "chatgpt", screen + LiveCapability.DELEGATE + LiveCapability.INTERRUPT, speaksOnPhone = true),
        LiveProfile(LIVE_QWEN, "qwen3.8-omni-flash-realtime", "dashscope-realtime", "qwen", conversation + screen, speaksOnPhone = true),
        LiveProfile(LIVE_MOSS, "moss-live-1.0", "mosi-realtime", "moss", conversation + LiveCapability.SCREEN_SHARE + LiveCapability.SNAPSHOT, confirmsResults = true),
        LiveProfile(LIVE_GEMINI, "gemini-3.8-live", "google-live", "gemini", conversation),
        LiveProfile(LIVE_GROK, "grok-voice", "fal-realtime", "fal", conversation),
        LiveProfile(LIVE_LOCAL, "", "own-network", "local", conversation, speaksOnPhone = true, hearsOnPhone = true, processing = "OWN_NETWORK"),
    )
    val live = liveProfiles.mapTo(linkedSetOf()) { it.id }
    /** The profile called [id], or null. An unknown one is refused, never replaced: each sends the user's voice somewhere else. */
    fun live(id: String?): LiveProfile? = liveProfiles.firstOrNull { it.id == id }
    val dictation: Map<String,DictationBackend> = linkedMapOf(
        "zipformer" to DictationBackend("zipformer",listOf("zh-CN","en-US"),"LOCAL",true,false,null,5000),
        "fal-whisper" to DictationBackend("fal-whisper",listOf("zh-CN","en-US"),"CLOUD_AUDIO",false,true,60000,100000),
    )
    val fal=linkedSetOf("fal-kotoba","fal-grok","fal-whisper")
    val media=linkedSetOf("fal-kotoba","fal-grok","local-hybrid","fal-whisper")
    val grokVoices=linkedMapOf("eve" to "Eve","ara" to "Ara","rex" to "Rex","sal" to "Sal","leo" to "Leo")
    /**
     * The profile a media/call session uses when the caller names none: the fal model chosen in
     * BYOK (Whisper is captions-only, so calls fall back to Kotoba). Validation and session
     * opening both use this, so a request is checked against the profile it will actually get.
     */
    fun defaultMedia(falModel: String?,call: Boolean): String {
        val model=falModel?.takeIf{it in listOf("kotoba","grok","whisper")} ?: "kotoba"
        return "fal-"+(if(call && model=="whisper")"kotoba" else model)
    }
}

// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/** Device-independent session semantics. PCM and credentials stay behind the driver. */
enum class AudioPhase { Preparing, Ready, Running, Draining, Stopping, Closed }
data class AudioRequest @JvmOverloads constructor(val purpose: String = "DICTATION", val language: String = "zh-CN",
    val profileId: String = if(purpose=="LIVE_TALK") AudioProfiles.LIVE_GROK else if(purpose=="LEGACY_REALTIME") "native-realtime" else if(purpose=="SPEAK") "kokoro" else if(purpose in listOf("MEDIA_TRANSLATE","CALL_TRANSLATE")) "fal-kotoba" else "zipformer", val voiceId: String = "", val speed: Float = 1f,
    val targetLanguage: String = "zh-CN", val targetPackage: String = "", val output: String = "CAPTIONS", val originalAudio: String = "KEEP",
    val outgoingProfileId: String = profileId, val outgoingVoiceId: String = "", val outgoingSpeed: Float = 1f,
    val interruptible: Boolean = false, val muted: Boolean = false, val history: List<LiveHistoryTurn> = emptyList(),
    /** Live Talk only: the video source the user chose earlier in this conversation (`none`, `screen` or `camera`), or null for the default. */
    val video: String? = null)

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
    /** [args] is the provider's complete argument object as JSON (e.g. `taskId`, `optionIndex`). */
    data class Tool(val callId: String, val itemId: String, val action: String, val text: String, val args: String = "{}") : LiveAudioEvent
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
     * Video sharing state. [source] is `none`, `screen` or `camera`; [masked] means frames are
     * withheld for privacy (locked device or `FLAG_SECURE`); [phase] is `off`, `switching`,
     * `active`, `paused`, `masked` or `error`; [reason] explains a stop or pause (`DEVICE_LOCKED`,
     * `FLAG_SECURE`, `NETWORK_THROTTLED`, `VIDEO_UNSUPPORTED`, `PERMISSION_DENIED`, `CAMERA_UNAVAILABLE`, `CAPTURE_FAILED`, ...).
     */
    data class Video(
        val source: String,
        val active: Boolean,
        val masked: Boolean = false,
        val reason: String = "",
        val phase: String = if(active) "active" else if(masked) "masked" else if(reason.isNotBlank()) "error" else "off",
    ) : LiveAudioEvent
    /**
     * [state] is `active`, `hot_standby` or `cold_standby`; [reason] says why it changed (`quiet`, `speech_wake`, `task_event`, `manual`, `locked`, ...).
     * In cold standby [wakeMode] is what the local listener reconnects on, `keyword` or `speech`, and
     * [wakeWord] the first wake keyword it listens for (empty for `speech`); both are empty otherwise.
     */
    data class Standby(val state: String, val reason: String, val wakeMode: String = "", val wakeWord: String = "") : LiveAudioEvent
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
    /** Robot link state for Live Talk robot mode. [state]: connecting, ready, moving, fallen, stopped, unreachable, unauthorized.
     *  [reason]: error code from section 2 or "" ; [motion]: active tool (robot_execute_motion, ...) or "". */
    data class Robot(val state: String, val reason: String = "", val motion: String = "") : LiveAudioEvent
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
    /**
     * `hot` or `cold` enters that standby now; `wake` returns to active. With [callId] the request
     * answers that provider tool call: the driver sends the receipt itself, before the transition,
     * and the receipt never counts as conversation activity.
     */
    data class SetStandby(val mode: String, val callId: String? = null) : LiveAudioCommand
    /** Emergency stop from the GUI or the Agent: sends /api/robot/stop at once, ahead of any queued work. */
    data class RobotStop(val reason: String) : LiveAudioCommand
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

/** How a Live provider takes video: not at all, as an encoded H.264/VP8 stream, or as single JPEG pictures. */
enum class LiveVideoTransport(val wire: String) { NONE("none"), ENCODED_STREAM("encoded_stream"), JPEG_FRAMES("jpeg_frames") }

/**
 * What one Live Talk provider's engine driver supports ([AudioProfiles.liveProviders]).
 *
 * [supportsCamera], [supportsScreen]: the driver accepts that video source, sent as [videoTransport].
 * [maxCameraFps]: the most camera pictures per second the provider takes in (the robot's frame rate setting
 * stays within it). [supportsRobot]: robot mode (the `robot_*` tools, the camera on the robot and the
 * emergency stop) runs with this provider. [supportsStandby]: hot and cold standby, and the always-on wake
 * word that opens a session. [engineReconnect]: the driver replaces a lost connection by itself and Live
 * Talk only shows its state. [silentContext]: the driver gives a context note to the model during the
 * conversation, without a turn.
 */
data class LiveProviderCapabilities(val profileId: String, val supportsCamera: Boolean = false, val supportsScreen: Boolean = false,
    val supportsRobot: Boolean = false, val videoTransport: LiveVideoTransport = LiveVideoTransport.NONE, val maxCameraFps: Int = 5,
    val supportsStandby: Boolean = false, val engineReconnect: Boolean = false, val silentContext: Boolean = false) {
    init {
        require((videoTransport != LiveVideoTransport.NONE) == (supportsCamera || supportsScreen)) { "video transport and sources disagree for $profileId" }
        // The robot is steered by sight: without the camera there is no robot mode.
        require(!supportsRobot || supportsCamera) { "robot mode needs the camera for $profileId" }
    }
    val supportsVideo: Boolean get() = supportsCamera || supportsScreen
    fun supports(source: String): Boolean = when(source) { "camera" -> supportsCamera; "screen" -> supportsScreen; else -> false }
    /** The video sources the driver accepts, in the order Live Talk offers them. */
    val videoSources: List<String> get() = listOfNotNull("screen".takeIf { supportsScreen }, "camera".takeIf { supportsCamera })
}

/** Implemented cloud profiles and the voices exposed by this build. */
object AudioProfiles {
    const val LIVE_GROK = "fal-grok"
    const val LIVE_GEMINI = "gemini-live"
    const val LIVE_MOSS = "moss-live"
    /**
     * What each Live Talk provider's driver can do: the one table the engine, Taku Audio's settings read
     * (`live.providers`), `audio.capabilities` and Live Talk decide by. A new provider is one driver and
     * one row here; nothing else compares profile ids to find out what a provider supports.
     */
    val liveProviders: Map<String, LiveProviderCapabilities> = linkedMapOf(
        LIVE_GROK to LiveProviderCapabilities(LIVE_GROK),
        LIVE_GEMINI to LiveProviderCapabilities(LIVE_GEMINI, supportsCamera = true, supportsScreen = true, supportsRobot = true,
            videoTransport = LiveVideoTransport.JPEG_FRAMES, maxCameraFps = 1),
        LIVE_MOSS to LiveProviderCapabilities(LIVE_MOSS, supportsCamera = true, supportsScreen = true, supportsRobot = true,
            videoTransport = LiveVideoTransport.ENCODED_STREAM, supportsStandby = true, engineReconnect = true, silentContext = true),
    )
    val live: Set<String> = liveProviders.keys
    /** The capabilities of [profileId]; a profile this build does not know can do nothing. */
    fun liveCapabilities(profileId: String?): LiveProviderCapabilities = liveProviders[profileId] ?: LiveProviderCapabilities(profileId.orEmpty())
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

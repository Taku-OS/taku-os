package org.agentos.agent.home.assistant

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.agentos.audio.AudioClient
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class LiveCaption(val id: String, val text: String, val final: Boolean) {
  fun json(idKey: String) = JSONObject().put(idKey, id).put("text", text).put("final", final)
}

internal data class LiveTaskView(val requestId: String?, val taskId: String?, val turnId: String?, val state: String, val version: Long, val error: String? = null, val progress: String? = null) {
  fun json() = JSONObject().put("requestId", requestId ?: JSONObject.NULL).put("taskId", taskId ?: JSONObject.NULL)
    .put("turnId", turnId ?: JSONObject.NULL).put("state", state).put("version", version).put("error", error ?: JSONObject.NULL)
    .put("progress", progress ?: JSONObject.NULL)
}

/** Shared screen or camera state reported by the Audio Engine; `masked` means frames are withheld for privacy. */
internal data class LiveVideoView(
  val source: String = "none",
  val active: Boolean = false,
  val masked: Boolean = false,
  val reason: String? = null,
  val phase: String = "off",
) {
  fun json() = JSONObject().put("source", source).put("active", active).put("masked", masked)
    .put("reason", reason ?: JSONObject.NULL).put("phase", phase)
}

/**
 * The robot link in Live Talk robot mode, exactly as the Audio Engine reports it. [state]: `connecting`,
 * `ready`, `moving`, `fallen`, `stopped`, `unreachable` or `unauthorized`; [reason]: an engine error code
 * (`ROBOT_UNREACHABLE`, `ROBOT_STOPPED`, ...) or empty; [motion]: the running robot tool or empty.
 */
internal data class LiveRobotView(val state: String, val reason: String = "", val motion: String = "") {
  fun json() = JSONObject().put("state", state).put("reason", reason).put("motion", motion)
}

/**
 * An emergency stop that got through. [via] is `session` when this conversation's engine session took
 * it (the engine sends the gateway's stop at once; what the gateway answered follows as the snapshot's
 * `robot`), or `provider` when Taku Audio's own `robot stop` sent it and the gateway confirmed, with
 * the robot [state] it returned.
 */
internal data class LiveRobotStop(val via: String, val state: JSONObject? = null) {
  fun json() = JSONObject().put("ok", true).put("via", via).put("state", state ?: JSONObject.NULL)
}

/** Connection phase, auto-reconnect progress and measured signal quality shared by GUI and Agent. */
internal data class LiveConnectionView(
  val phase: String = "connecting",
  val attempt: Int = 0,
  val maxAttempts: Int = 0,
  val rttMs: Int? = null,
  val quality: String = "unknown",
  val uploadQueueBytes: Long = 0L,
  /**
   * Breakdown of the latest connect attempt (success or failure), in monotonic milliseconds: the
   * entry, app-side stages and the engine's network/handshake/audio stages. A stage not reached is
   * null. Kept across reconnects and close so GUI and Agent can read it afterwards.
   */
  val timings: JSONObject? = null,
) {
  fun json() = JSONObject().put("phase", phase).put("attempt", attempt).put("maxAttempts", maxAttempts)
    .put("rttMs", rttMs ?: JSONObject.NULL).put("quality", quality).put("uploadQueueBytes", uploadQueueBytes)
    .put("timings", timings?.let { JSONObject(it.toString()) } ?: JSONObject.NULL)
}

internal data class LiveTalkSnapshot(
  val sessionId: String,
  val threadId: String?,
  val provider: String? = null,
  val sequence: Long = 0,
  val generation: Long = 0,
  val lifecycle: String = "connecting",
  val muted: Boolean = false,
  val capturing: Boolean = false,
  val speech: Boolean = false,
  val playback: String = "stopped",
  val responseId: String? = null,
  val input: LiveCaption? = null,
  val output: LiveCaption? = null,
  val levels: List<Float> = emptyList(),
  val task: LiveTaskView? = null,
  val error: String? = null,
  /** Last failure code observed in this session; retained across close so GUI and Agent can inspect it. */
  val lastError: String? = null,
  /** The `ai-setup` service whose setup page fixes [error] (`fal` for a missing fal key), else null. */
  val setup: String? = null,
  val video: LiveVideoView = LiveVideoView(),
  /** Connection phase, reconnect attempt count and signal quality (RTT / upload queue). */
  val connection: LiveConnectionView = LiveConnectionView(),
  /** Every task this session tracks: the most recent ([task]) and older ones still running or unannounced. */
  val tasks: List<LiveTaskView> = emptyList(),
  /** `active`, `hot_standby` or `cold_standby`, as reported by the Audio Engine. */
  val standby: String = "active",
  /**
   * In cold standby, what reconnects it as the Audio Engine reports: `keyword` (say [wakeWord]) or
   * `speech` (any speech); null outside cold standby.
   */
  val wakeMode: String? = null,
  val wakeWord: String? = null,
  /**
   * The latest standby outcome observed in this session, not a receipt for one request: why [standby]
   * last changed, as the Audio Engine reports it (lowercase, e.g. `manual`, `quiet`, `locked`, `speech`,
   * `reconnected`), or the code of the latest refused standby request (uppercase, e.g. `COLD_UNAVAILABLE`,
   * `WAKE_REQUIRED`, `LIVE_CONNECTING`), in which case [standby] did not change. A later automatic
   * transition replaces it. It stays after a cold-standby wake reconnects; it is null at the start of a
   * session or explicit reconnect, after a new Agent request until the engine reports its outcome, and
   * after a request for the state already reached.
   */
  val standbyReason: String? = null,
  /** The phone is locked: phone actions and private details wait until it is unlocked. */
  val lockScreenMode: Boolean = false,
  /** The robot link the Audio Engine reported in this connection; null outside robot mode or before its first report. */
  val robot: LiveRobotView? = null,
  /**
   * This conversation runs in robot mode: Taku Audio's robot mode read for this entry said so, or the
   * engine reported a robot link. It holds across reconnects and lost connections, where [robot] is null.
   */
  val robotMode: Boolean = false,
  /**
   * The code of the last emergency stop that did not get through (`ROBOT_UNREACHABLE`,
   * `ENGINE_UNAVAILABLE`, ...); null once a later stop gets through or the engine reports another robot state.
   */
  val robotStopError: String? = null,
  /** Bumped by every engine report that the camera is starting or running: a viewfinder lends its surface again. */
  val cameraEpoch: Long = 0,
  /**
   * The video sources [provider]'s engine driver accepts (`screen`, `camera`, in that order), from
   * Taku Audio's capability table; empty for a provider without video and before the provider is known.
   */
  val videoSources: List<String> = emptyList(),
) {
  val open get() = lifecycle != "closed"
  val disclosure get() = when (provider.takeIf { lifecycle == "connecting" || lifecycle == "active" }) {
    "fal-grok" -> "Live Talk sends microphone audio, conversation context, and task details for spoken replies to Grok Voice via fal."
    "gemini-live" -> "Live Talk sends microphone audio, conversation context, and task details for spoken replies to Google Gemini Live."
    "moss-live" -> "Live Talk sends microphone audio, conversation context, and task details for spoken replies to MOSS-Live by MOSI."
    else -> LiveTalk.DISCLOSURE
  }

  fun json() = JSONObject().put("sessionId", sessionId).put("threadId", threadId ?: JSONObject.NULL)
    .put("sequence", sequence).put("generation", generation).put("lifecycle", lifecycle)
    .put("provider", provider ?: JSONObject.NULL).put("muted", muted).put("capturing", capturing).put("speech", speech)
    .put("playback", JSONObject().put("state", playback).put("responseId", responseId ?: JSONObject.NULL))
    .put("input", input?.json("itemId") ?: JSONObject.NULL)
    .put("output", output?.json("responseId")?.put("source", "generated") ?: JSONObject.NULL)
    .put("levels", JSONArray(levels)).put("task", task?.json() ?: JSONObject.NULL).put("error", error ?: JSONObject.NULL)
    .put("lastError", lastError ?: JSONObject.NULL)
    .put("setup", setup ?: JSONObject.NULL).put("video", video.json()).put("connection", connection.json())
    .put("tasks", JSONArray(tasks.map(LiveTaskView::json))).put("standbyState", standby).put("lockScreenMode", lockScreenMode)
    .put("wakeMode", wakeMode ?: JSONObject.NULL).put("wakeWord", wakeWord ?: JSONObject.NULL)
    .put("standbyReason", standbyReason ?: JSONObject.NULL)
    .put("robot", robot?.json() ?: JSONObject.NULL).put("robotMode", robotMode)
    .put("robotStopError", robotStopError ?: JSONObject.NULL).put("cameraEpoch", cameraEpoch)
    .put("videoSources", JSONArray(videoSources))
}

internal class LiveTalk(
  private val context: Context,
  private val scope: CoroutineScope,
  private val delivery: LiveTalkDelivery,
  private val publish: (LiveTalkSnapshot) -> Unit,
  private val recoverHandoff: (String) -> Unit,
  /** Plays the start cue for a user entry the moment it is accepted (see [LiveStartCue]). */
  private val startCue: (entry: String) -> Unit = {},
  /**
   * Ends Live Talk the way the close button does (the owner's end path, which also hides the island
   * and releases voice); without an owner it is [close].
   */
  private val endRequested: (() -> Unit)? = null,
  /**
   * Taku Audio's settings read (null when it did not answer), made once per entry beside the
   * connection. It says whether robot mode is on ([LiveRobotMode]; such a conversation opens with the
   * back camera) and what each Live provider can do ([LiveProviderCapabilities]).
   */
  private val audioSettings: suspend () -> JSONObject? = { null },
  /**
   * Taku Audio's own emergency stop (its provider's `robot` `stop`): the envelope it answered
   * (`ok` with `result`, or `code`), null when it did not answer. Used when this conversation's
   * engine session cannot carry the stop.
   */
  private val robotFallback: suspend () -> JSONObject? = { null },
) {
  private class Permit {
    @Volatile var valid = true
  }

  /**
   * [at] is when the provider's call arrived (elapsed realtime); an async call's wait is counted from it.
   * [generation] and [link] are the conversation and provider connection the call arrived on: the Agent
   * work it started goes on whatever happens to that connection, but its reply (or async binding) is only
   * ever sent back to that same connection (see [commandReply], [bindAsync]).
   */
  private data class Command(val callId: String, val action: String, val inputs: List<LiveInput>, val version: Long, val permit: Permit,
    val target: Task? = null, val args: JSONObject = JSONObject(), val at: Long = android.os.SystemClock.elapsedRealtime(),
    val generation: Long = -1L, val link: Long = -1L)
  /** What a progress note changed on [task], so a refused note can be undone and sent again. */
  private data class ProgressNote(val task: Task, val state: String?, val progress: String?, val at: Long,
    val sentState: String? = null, val sentProgress: String? = null) {
    fun restore() { task.notedState = state; task.notedProgress = progress; task.lastProgressNotedAt = at }
    /** Only while nothing newer was noted since. */
    fun rollback() { if (task.notedState == sentState && task.notedProgress == sentProgress) restore() }
  }

  private class Task(val request: LiveRequest) {
    var receipt: LiveReceipt? = null
    var turnId: String? = null
    var state = "submitting"
    var terminal = false
    var replacementRequested = false
    var result: String? = null
    /** Identity of the pending user request (`live/task-read` `pendingKey`) while the task waits for the user. */
    var pendingKey: String? = null
    /** Outcome already announced, by [outcomeKey]: one announcement per terminal state or per distinct question. */
    var announcedKey: String? = null
    /** Latest bounded real-time step/activity summary reported by `live/task-read` while running. */
    var progress: String? = null
    /** Last state shared with the model as silent context. */
    var notedState: String? = null
    /** Last live step progress shared with the model as silent context. */
    var notedProgress: String? = null
    var lastProgressNotedAt: Long = 0L
    /** Outcome already announced without details while the phone was locked, by [outcomeKey]. */
    var lockedNoticeKey: String? = null
    /**
     * What an announcement of the current result is about. Each distinct question a task asks is its
     * own outcome (by the pending request's key; by its text from brokers that send no key), so a
     * second question asked before the next poll is still announced, and re-reading one is not.
     */
    val outcomeKey: String get() = if (state == "needs_user") "needs_user:${pendingKey ?: progress.orEmpty()}" else state
    /** A result the user has not been told about yet. */
    val unreported: Boolean get() = result != null && announcedKey != outcomeKey
    /** Outcome delivered in a `status` or async tool reply the engine has not confirmed yet; not announced meanwhile. */
    var statusOfferKey: String? = null
    /**
     * The MOSS-Live `taku_agent_submit` call (async_effect) still waiting for this task's outcome. The
     * outcome goes back as that call's result, which the provider speaks in full; without one (expired,
     * cancelled, reconnected) it is announced as an ordinary task update.
     */
    var asyncCall: String? = null
    /** When [asyncCall] arrived (elapsed realtime) and the Live Talk connection generation it belongs to. */
    var asyncAt = 0L
    var asyncGeneration = -1L
    /** The provider connection ([Session.link]) [asyncCall] belongs to. */
    var asyncLink = -1L
    /** The MOSS-Live async task this Taku task carries out, and the latest revision of it applied here. */
    var providerTask: String? = null
    var revision = 0
  }
  /**
   * Finished results carried by a `status` reply. They are held from announcements until the provider
   * confirms it received the reply (`ToolDelivered`), and count as reported only then; a refused reply,
   * a mute or reconnect, or no confirmation within [STATUS_CONFIRM_MS] releases them unreported.
   */
  private class StatusOffer(val callId: String, val delivered: List<Pair<Task, String>>, val private: Boolean = true)
  /** [private] false is the lock-screen notice that a task finished, without its content. */
  private data class Announcement(val offerId: String, val ipcId: String, val task: Task, val outcome: String, val private: Boolean = true)

  /** One connect attempt seen from the app: entry, app-side stages and when each step happened. */
  private class ConnectTiming(val entry: String, val startedAt: Long? = android.os.SystemClock.elapsedRealtime()) {
    val stages = JSONObject()
    var connectAt = 0L
    var boundAt = 0L
    var engineOpen: JSONObject? = null
    var finished = false
  }

  private class Session(threadId: String?, var handoff: Boolean) {
    var view = LiveTalkSnapshot(UUID.randomUUID().toString(), threadId)
    var timing = ConnectTiming("chat")
    /** A wake conversation still being created; requests wait for it instead of creating another. */
    var pendingThread: kotlinx.coroutines.Deferred<String>? = null
    var client: AudioClient? = null
    var engineId: String? = null
    var openId: String? = null
    /** The engine session this conversation attached to after a wake word, instead of opening one. */
    var attachTo: String? = null
    var openMuted = false
    var muteId: String? = null
    var engineSequence = 0L
    var connected = false
    /**
     * The provider connection that pending provider calls (`status`, `history`, async results) belong
     * to. It changes whenever that connection is retired: a reconnect inside the Audio Engine or cold
     * standby, neither of which changes [LiveTalkSnapshot.generation]. Session-level Agent work is not
     * bound to it.
     */
    var link = 0L
    var everConnected = false
    /** Automatic reconnects used by this conversation; only a user's reconnect or a stable connection restores them. */
    var reconnectAttempts = 0
    /** An automatic reconnect of an established conversation is in progress. */
    var reconnecting = false
    /** When the current connection became ready (elapsed realtime), or 0 while not connected. */
    var connectedAt = 0L
    /**
     * The video source the user (GUI, Agent or model) chose in this conversation; null opens with the
     * default, which is the back camera in robot mode (decided from each entry's read, never stored here).
     */
    var videoIntent: String? = null
    /** This entry's robot mode, from its [audioSettings] read; the engine open waits for it, briefly. */
    var robotProbe: kotlinx.coroutines.Deferred<Boolean>? = null
    /**
     * The latest [audioSettings] read that answered in this conversation: its capability table decides
     * what the provider can do. Null until one answers, which is an older Taku Audio's rule ([capabilities]).
     */
    var audioSettings: JSONObject? = null
    /** Emergency stops awaiting the engine's reply, by IPC id: null for a lifecycle stop, else the caller's waiter (null on success, else the error code). */
    val robotStops = HashMap<String, kotlinx.coroutines.CompletableDeferred<String?>?>()
    /** When the robot was last reported to start moving (elapsed realtime). */
    var robotMovingAt = 0L
    /** The stop for the current lock was sent; the next lock sends another. */
    var lockStopSent = false
    /** Typed-text requests waiting for the engine's reply: IPC id to outcome (null on success, else the error code). */
    val textReplies = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<String?>>()
    /**
     * Provider calls of the current connection that the provider stopped waiting for (`ToolCancelled`:
     * cancelled, superseded, timed out, or retired with a replaced connection). Nothing more is sent to
     * them and an async call among them is never bound; their tasks report the ordinary way. Calls of
     * earlier connections are covered by [link], so this only holds the current connection's (bounded).
     */
    val endedCalls = LinkedHashSet<String>()
    /** Model standby requests by IPC id, so a refused request still answers its tool call. */
    val standbyCalls = HashMap<String, Pair<String, Long>>()
    /** Agent (non-model) standby requests by IPC id, so a refusal is still readable as [LiveTalkSnapshot.standbyReason]. */
    val standbyRequests = HashSet<String>()
    /** `status` replies awaiting the provider's confirmation, by IPC id and by tool call id (see [StatusOffer]). */
    val statusReplies = HashMap<String, StatusOffer>()
    val statusCalls = HashMap<String, StatusOffer>()
    var reconnectJob: Job? = null
    /** Progress notes awaiting the engine's reply; a refused one is rolled back so it is sent again. */
    val progressNotes = HashMap<String, ProgressNote>()
    var lastNotedVideo: String? = null
    var permit = Permit()
    var version = 0L
    var handoffText: String? = null
    var handoffTextId: String? = null
    var videoId: String? = null
    /** Engine snapshot requests by IPC id, completed by the reply's file (or null when refused). */
    val snapshots = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<android.os.ParcelFileDescriptor?>>()
    var task: Task? = null
    var command: Command? = null
    var work: Job? = null
    var workWake: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    var connecting: Job? = null
    var input: LiveInput? = null
    var afterInput = ""
    var announcement: Announcement? = null
    var awaitingResponse = false
    /** Bumped on every provider event; a quiet gap after speech means no reply is coming. */
    var activity = 0L
    var responseWatch: Job? = null
    /** Older tasks that keep running while a newer one is the session's [task]; bounded by [MAX_TASKS]. */
    val background = ArrayList<Task>()
    /** Finished tasks already reported and no longer tracked, newest last; `status` still finds them. Bounded by [MAX_COMPLETED]. */
    val completed = ArrayDeque<Task>()
    /** Recent turns of the conversation read from the Agent gateway when Live Talk opened, oldest first. */
    var preloaded: List<Pair<String, String>> = emptyList()
    /** The conversation [preloaded] was (being) read for; a preload runs once per conversation. */
    var preloadThread: String? = null
    /** The current engine session opened with [preloaded] in its history; otherwise every ready connection gets it as context. */
    var preloadInOpen = false
    /** `history` query snapshots whose pages the model reads by cursor. */
    val historical = LiveHistoryContext()
    val seenInputs = HashSet<String>()
    /** (input, action, task, option) already handled; a provider repeating a call for the same input is refused. */
    val inputActions = HashSet<String>()
    val calls = HashSet<String>()
    val history = ArrayDeque<Pair<String, String>>()
  }

  private var session: Session? = null
  private var sequence = 0L
  val snapshot get() = session?.view
  val handingOff get() = session?.handoff == true

  /**
   * [entry] names what started this conversation for the connect breakdown: `chat`, `keep_talking` or
   * `always_on_wake` (engine-internal `wake`, `reconnect` and `unmute` are set here).
   */
  fun begin(threadId: String?, handoff: Boolean = false, entry: String = "chat") {
    val prior = session
    if (!handoff && prior != null && prior.view.open && prior.view.threadId == threadId) {
      if (prior.view.lifecycle !in setOf("disconnected", "failed")) return
      if (prior.handoff) return
      cueStart(entry)
      prior.reconnectJob?.cancel(); prior.reconnectJob = null
      prior.reconnectAttempts = 0
      prior.reconnecting = false
      prior.timing = ConnectTiming(entry)
      probeRobot(prior)
      update(prior) { it.copy(lifecycle = "connecting", provider = null, videoSources = emptyList(), error = null, setup = null, standby = "active", wakeMode = null, wakeWord = null, standbyReason = null,
        connection = LiveConnectionView(phase = "connecting", timings = it.connection.timings)) }
      return
    }
    cueStart(entry)
    close()
    val next = Session(threadId, handoff)
    next.timing = ConnectTiming(entry)
    session = next
    probeRobot(next)
    update(next) { it }
    preload(next)
  }

  private fun probeRobot(s: Session) {
    s.robotProbe?.cancel()
    s.robotProbe = scope.async {
      val settings = try { audioSettings() } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
      if (!isActive) throw CancellationException()
      // A read that did not answer is robot mode off; the capability table an earlier entry read stays.
      val on = LiveRobotMode.active(settings)
      if (settings != null) s.audioSettings = settings
      // This entry's answer replaces the last one; a robot link the engine has reported keeps the mode on.
      val mode = on || s.view.robot != null
      val sources = capabilities(s).videoSources
      if (session === s && s.view.open && (s.view.robotMode != mode || s.view.videoSources != sources))
        update(s) { it.copy(robotMode = mode, videoSources = sources) }
      on
    }
  }

  /**
   * What this conversation's provider can do, by Taku Audio's capability table. Before the settings
   * read answers (slow, failed, or an older Taku Audio without the table) it is the rule from before
   * the table existed; before the engine names the provider, nothing.
   */
  private fun capabilities(s: Session): LiveProviderCapabilities = LiveProviderCapabilities.from(s.audioSettings, s.view.provider)

  /** Robot mode as read for this entry; false until the read has finished. */
  @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
  private fun robotOn(s: Session): Boolean =
    s.robotProbe?.takeIf { it.isCompleted && !it.isCancelled }?.let { runCatching { it.getCompleted() }.getOrDefault(false) } == true

  /** Robot mode is on for [s], or its engine session reported a robot link. */
  private fun robotActive(s: Session): Boolean = s.view.robotMode || s.view.robot != null || robotOn(s)

  /** A reported motion still within the provider's wait for its tool call: the turn is not over. */
  private fun robotBusy(s: Session): Boolean = s.view.robot?.state == "moving" &&
    android.os.SystemClock.elapsedRealtime() - s.robotMovingAt < ROBOT_HOLD_MS

  /** A wake-word entry was cued by the engine when the word was heard; every other entry is cued here. */
  private fun cueStart(entry: String) { if (entry != "always_on_wake") startCue(entry) }

  fun bindHandoff(threadId: String) {
    val s = session?.takeIf { it.view.lifecycle == "connecting" && it.view.generation == 0L } ?: return
    check(s.view.threadId == null || s.view.threadId == threadId)
    update(s) { it.copy(threadId = threadId) }
    preload(s)
  }

  /**
   * Binds the conversation a wake entry creates in parallel with its attached connection. Unlike
   * [bindHandoff] it is valid after the connection started; it never replaces a conversation the
   * session already has (a request that could not wait created one).
   */
  fun bindThread(sessionId: String, threadId: String) {
    val s = session?.takeIf { it.view.sessionId == sessionId && it.view.open && it.view.threadId == null } ?: return
    update(s) { it.copy(threadId = threadId) }
  }

  /** Requests of [sessionId] wait for [thread] rather than creating a second conversation. */
  fun awaitThread(sessionId: String, thread: kotlinx.coroutines.Deferred<String>) {
    session?.takeIf { it.view.sessionId == sessionId && it.view.open }?.pendingThread = thread
  }

  /** App-side connect stage (`createThreadMs`) for [sessionId]'s current attempt. */
  fun noteConnectStage(sessionId: String, name: String, ms: Long) {
    session?.takeIf { it.view.sessionId == sessionId && it.view.open }?.timing?.stages?.put(name, ms)
  }

  fun finishHandoff(text: String?) {
    val s = session?.takeIf { it.handoff } ?: return
    s.handoff = false
    s.handoffText = text?.takeIf(String::isNotBlank)
  }

  /**
   * Connects [sessionId] to the Audio Engine. With [attachTo] the engine already opened that Live
   * Talk session itself on a wake word; this conversation attaches to it instead of opening one.
   */
  fun connect(sessionId: String, attachTo: String? = null) {
    val s = session?.takeIf { it.view.sessionId == sessionId && it.view.lifecycle == "connecting" && !it.handoff && it.client == null } ?: return
    s.reconnectJob?.cancel(); s.reconnectJob = null
    s.attachTo = attachTo
    // A fresh locked entry never requests video, including if keyguard appeared before connect.
    if (attachTo != null || locked() && s.view.generation == 0L) s.videoIntent = "none"
    refreshLock()
    if (s.timing.finished) s.timing = ConnectTiming(if (s.reconnecting) "reconnect" else s.timing.entry)
    s.timing.connectAt = android.os.SystemClock.elapsedRealtime()
    val generation = s.view.generation + 1
    val connPhase = if (s.reconnecting) "reconnecting" else "connecting"
    update(s) { it.copy(generation = generation, error = if (s.reconnecting) it.error else null, setup = null,
      connection = LiveConnectionView(phase = connPhase, attempt = if (s.reconnecting) s.reconnectAttempts else 0,
        maxAttempts = if (s.reconnecting) MAX_AUTO_RECONNECT else 0)) }
    s.engineSequence = 0
    lateinit var client: AudioClient
    val listener = object : AudioClient.Listener {
      override fun file(id: String, descriptor: android.os.ParcelFileDescriptor) {
        val waiter = s.snapshots.remove(id)
        if (s.client !== client || waiter == null || !waiter.complete(descriptor)) runCatching { descriptor.close() }
      }

      override fun connected() {
        if (s.client !== client) return
        if (s.timing.boundAt == 0L) s.timing.boundAt = android.os.SystemClock.elapsedRealtime()
        // The robot mode read runs beside the bind; an open that would use the default video waits for it, bounded.
        val probe = s.robotProbe
        if (attachTo != null || s.videoIntent != null || probe == null || probe.isCompleted) return open()
        scope.launch {
          kotlinx.coroutines.withTimeoutOrNull(ROBOT_PROBE_MS) { runCatching { probe.await() } }
          if (session === s && s.client === client && s.openId == null) open()
        }
      }

      private fun open() {
        // Robot mode aims the back camera at the robot unless the user (or a locked entry) chose otherwise.
        // The default is this entry's read: it is not kept as a choice, so turning robot mode off ends it.
        val video = s.videoIntent ?: "camera".takeIf { attachTo == null && robotOn(s) }
        // The conversation's earlier turns (when already read) come first, then what was said in this Live Talk.
        s.preloadInOpen = attachTo == null && s.preloaded.isNotEmpty()
        val restored = LiveHistoryContext.bounded((if (s.preloadInOpen) s.preloaded else emptyList()) + s.history)
        val history = JSONArray(restored.map { (role, text) -> JSONObject().put("role", role).put("text", text) })
        s.openMuted = s.view.muted
        // The engine replies to an attach like an open, then replays what happened before it.
        s.openId = if (attachTo != null) send(s, "audio.session.attach", JSONObject().put("sessionId", attachTo))
        // A replacement connection restores the conversation's video choice before any capture starts.
        // The start was cued when the entry was accepted (a reconnect is no new start): never again here.
        else send(s, "audio.session.open", JSONObject().put("purpose", "LIVE_TALK")
          .put("requestKey", UUID.randomUUID().toString()).put("muted", s.view.muted).put("history", history).put("startCue", false)
          .apply { video?.let { put("video", it) } })
      }

      override fun event(event: String) {
        if (s.client !== client) return
        try {
          receive(s, JSONObject(event))
        } catch (_: Exception) {
          disconnect(s, "PROVIDER_PROTOCOL_ERROR")
        }
      }

      override fun failed(message: String) {
        if (s.client === client) disconnect(s, "ENGINE_UNAVAILABLE")
      }
    }
    // A spare bound while the conversation was being created is adopted once; otherwise bind now.
    val warm = takeSpare()
    client = warm?.client ?: AudioClient(context, listener)
    s.client = client
    if (warm != null) s.timing.stages.put("spareClient", true)
    s.connecting = scope.launch {
      delay(30_000)
      if (s.client === client && !s.connected) disconnect(s, "CONNECT_TIMEOUT")
    }
    try {
      // Promote AudioEngineService from our foreground process before binding so Android grants WIU microphone access.
      // Reconnect keeps the engine's existing foreground ownership. A failed best-effort
      // re-promotion must not prevent the normal bind/open path from rechecking admission.
      // An attached wake session already runs under the engine's own foreground service.
      if (attachTo == null && !client.promoteForeground() && generation == 1L) {
        disconnect(s, "FOREGROUND_REQUIRED")
        return
      }
      if (warm != null) {
        warm.target = listener
        when {
          warm.dead -> listener.failed("Audio engine unavailable")
          warm.configured -> listener.connected()
        }
      } else client.connect()
    } catch (_: Exception) {
      disconnect(s, "ENGINE_UNAVAILABLE")
    }
    s.view.threadId?.let { thread ->
      if (s.task == null) scope.launch {
        val pending = try { delivery.reconcileArchived(thread, s.view.sessionId) } catch (_: GatewayException) { null }
        if (pending != null && session === s && s.view.open && s.task == null && s.command == null) {
          val task = LiveTaskView(pending.requestId, null, null, "deliveryUnknown", s.version)
          update(s) { it.copy(task = task) }
        }
      }
    }
    ensureWork(s)
  }

  /**
   * An Audio Engine connection bound and handshaken while an entry is still being admitted (settings,
   * conversation, microphone release). The next [connect] adopts it once; it never opened a session,
   * is never shared with dictation and is closed if nobody adopts it within [SPARE_IDLE_MS].
   */
  private class Spare {
    lateinit var client: AudioClient
    var target: AudioClient.Listener? = null
    var configured = false
    var dead = false
  }
  private var spare: Spare? = null
  private var spareExpiry: Job? = null

  fun prewarm() {
    if (spare?.dead == true) dropSpare()
    if (spare != null || session?.client != null) return
    val next = Spare()
    next.client = AudioClient(context, object : AudioClient.Listener {
      override fun connected() { next.configured = true; next.target?.connected() }
      override fun event(event: String) { next.target?.event(event) }
      override fun failed(message: String) {
        next.dead = true
        next.target?.failed(message)
        if (next.target == null && spare === next) dropSpare()
      }
      override fun file(id: String, descriptor: android.os.ParcelFileDescriptor) {
        next.target?.file(id, descriptor) ?: runCatching { descriptor.close() }
      }
    })
    spare = next
    try { next.client.connect() } catch (_: Exception) { dropSpare(); return }
    spareExpiry?.cancel()
    spareExpiry = scope.launch { delay(SPARE_IDLE_MS); if (spare === next) dropSpare() }
  }

  private fun takeSpare(): Spare? {
    val taken = spare ?: return null
    spare = null
    spareExpiry?.cancel(); spareExpiry = null
    if (taken.dead) { runCatching { taken.client.close() }; return null }
    return taken
  }

  private fun dropSpare() {
    val old = spare ?: return
    spare = null
    spareExpiry?.cancel(); spareExpiry = null
    if (old.target == null) runCatching { old.client.close() }
  }

  /** The model asked to end [s]; a session already replaced or closed is left alone. */
  private fun end(s: Session) {
    if (session !== s || !s.view.open) return
    endRequested?.invoke() ?: close()
  }

  fun close() {
    val s = session?.takeIf { it.view.open } ?: return
    s.reconnectJob?.cancel(); s.reconnectJob = null
    // The engine stops the robot when its session ends; this is the same stop sent from this side, first.
    if (robotActive(s)) robotStop("live_closed")
    s.robotProbe?.cancel()
    release(s)
    s.handoff = false
    s.handoffText = null
    update(s) { it.copy(lifecycle = "closed", robot = null, robotMode = false, robotStopError = null, capturing = false, speech = false, playback = "stopped", input = null,
      output = null, responseId = null, levels = emptyList(), error = null, lastError = it.error ?: it.lastError, setup = null,
      video = LiveVideoView(), connection = LiveConnectionView(phase = "idle", timings = it.connection.timings)) }
    dropSpare()
  }

  /** Whether a live engine connection of the open conversation is (being) attached to [engineSession]. */
  fun attachedTo(engineSession: String): Boolean = session?.let {
    it.view.open && it.client != null && it.attachTo == engineSession && it.view.lifecycle !in setOf("failed", "disconnected", "closed")
  } == true

  fun failHandoff(code: String) {
    session?.let { disconnect(it, code) }
  }

  fun setMuted(muted: Boolean) {
    val s = session ?: return
    if (s.view.muted == muted) return
    revokeInput(s)
    // A mute closes the provider connection (and an unmute opens a new one): its calls end with it.
    retireLink(s)
    s.connected = false
    if (!muted) s.timing = ConnectTiming("unmute")
    s.handoffText = null
    s.handoffTextId = null
    update(s) { it.copy(muted = muted, capturing = false, speech = false, video = LiveVideoView(),
      lifecycle = if (!muted && s.engineId != null) "connecting" else it.lifecycle,
      generation = if (!muted && s.engineId != null) it.generation + 1 else it.generation,
      playback = if (it.playback == "speaking") "interrupted" else it.playback, input = null, levels = emptyList()) }
    s.engineId?.let { id ->
      s.openMuted = muted
      s.muteId = send(s, "audio.live.mute", JSONObject().put("sessionId", id).put("muted", muted))
    }
  }

  private fun update(s: Session, change: (LiveTalkSnapshot) -> LiveTalkSnapshot) {
    val next = change(s.view)
    s.view = next.copy(sequence = ++sequence)
    publish(s.view)
  }

  private fun release(s: Session) {
    s.snapshots.values.forEach { it.complete(null) }
    s.snapshots.clear()
    s.textReplies.values.forEach { it.complete("SESSION_CHANGED") }
    s.textReplies.clear()
    s.standbyCalls.clear()
    s.standbyRequests.clear()
    // The provider connection is released with the engine session: every call waiting on it ended.
    retireLink(s)
    s.connectedAt = 0L
    revokeInput(s)
    s.connected = false
    s.connecting?.cancel()
    val client = s.client
    s.client = null
    s.engineId?.let { id -> runCatching { client?.cancel(id) } }
    runCatching { client?.close() }
    s.engineId = null
    s.openId = null
    // The engine session id is process-local: after this connection is gone the same id may name a new session.
    s.attachTo = null
    s.muteId = null
    s.robotStops.values.forEach { it?.complete("SESSION_CHANGED") }
    s.robotStops.clear()
    s.afterInput = ""
    s.announcement = null
  }

  private fun revokeInput(s: Session) {
    s.permit.valid = false
    s.permit = Permit()
    s.input = null
    s.awaitingResponse = false
    s.responseWatch?.cancel()
    s.responseWatch = null
    s.command?.permit?.valid = false
    s.command = null
  }

  private fun disconnect(s: Session, code: String) {
    if (session !== s || !s.view.open) return
    s.reconnectJob?.cancel(); s.reconnectJob = null
    finishTiming(s, null, code)
    // The retry budget belongs to the conversation: a handshake that drops again soon after does not
    // restore it. Only a connection that stayed up for STABLE_CONNECTION_MS (or a user's reconnect) does.
    val connectedAt = s.connectedAt
    if (connectedAt > 0L && android.os.SystemClock.elapsedRealtime() - connectedAt >= STABLE_CONNECTION_MS) s.reconnectAttempts = 0
    release(s)
    s.handoff = false
    val text = s.handoffText
    s.handoffText = null
    s.handoffTextId = null
    if (text != null) recoverHandoff(text)
    val provider = s.view.provider
    // A driver that reconnects by itself retries inside the Audio Engine with the audio route and foreground
    // service held, and reports `reconnecting` meanwhile; when it closes, its own retries are already used up.
    val retryable = code in AUTO_RETRY_ERRORS && !capabilities(s).engineReconnect && s.everConnected && !s.view.muted &&
      s.reconnectAttempts < MAX_AUTO_RECONNECT
    s.reconnecting = retryable
    if (retryable) {
      val attempt = ++s.reconnectAttempts
      val backoffMs = 1_500L shl (attempt - 1)
      update(s) { it.copy(lifecycle = "connecting", error = code, lastError = code, setup = null, video = LiveVideoView(), robot = null,
        connection = LiveConnectionView(phase = "reconnecting", attempt = attempt, maxAttempts = MAX_AUTO_RECONNECT,
          timings = it.connection.timings),
        capturing = false, speech = false, playback = if (it.playback == "speaking") "interrupted" else it.playback,
        input = it.input?.takeIf(LiveCaption::final), levels = emptyList()) }
      s.reconnectJob = scope.launch {
        delay(backoffMs)
        if (session === s && s.view.open && s.view.lifecycle == "connecting" && s.client == null) {
          s.timing = ConnectTiming("reconnect")
          connect(s.view.sessionId)
        }
      }
      return
    }
    val nextLifecycle = if (code in CONNECTION_ERRORS) "disconnected" else "failed"
    update(s) { it.copy(lifecycle = nextLifecycle, error = code, lastError = code, video = LiveVideoView(), robot = null,
      connection = LiveConnectionView(phase = nextLifecycle, attempt = s.reconnectAttempts,
        maxAttempts = if (s.reconnectAttempts > 0) MAX_AUTO_RECONNECT else 0, timings = it.connection.timings),
      setup = provider?.let { accepted -> LiveTalkSetup.service(code, accepted, null) },
      capturing = false, speech = false, playback = if (it.playback == "speaking") "interrupted" else it.playback,
      input = it.input?.takeIf(LiveCaption::final), levels = emptyList()) }
    if (provider == null && LiveTalkSetup.missingKey(code)) resolveSetup(s, code)
  }

  /**
   * The engine refused the open request before naming a provider, so a missing key may be fal's or
   * Gemini's: ask Taku Audio which one, and offer the fal connection card only for fal. The answer
   * applies to this exact failure; a reconnect or close in the meantime discards it.
   */
  private fun resolveSetup(s: Session, code: String) {
    val generation = s.view.generation
    scope.launch {
      val settings = withContext(Dispatchers.IO) { LiveTalkSetup.readAudioSettings(context) }
      val service = LiveTalkSetup.service(code, null, settings) ?: return@launch
      val same = session === s && s.view.open && s.view.generation == generation && s.view.error == code
      if (same) update(s) { it.copy(setup = service) }
    }
  }

  private fun send(s: Session, method: String, args: JSONObject): String? = try {
    s.client?.call(method, args)
  } catch (_: Exception) {
    disconnect(s, "ENGINE_UNAVAILABLE")
    null
  }

  private fun receive(s: Session, message: JSONObject) {
    if (message.optString("type") == "response") {
      val id = message.getString("id")
      val ok = message.optBoolean("ok")
      val code = message.optJSONObject("error")?.optString("code").orEmpty().ifBlank { "ENGINE_UNAVAILABLE" }
      when (id) {
        s.openId -> {
          if (!ok) return disconnect(s, code)
          val result = message.getJSONObject("result")
          val engine = result.getString("sessionId")
          if (s.engineId != null && s.engineId != engine) return disconnect(s, "PROVIDER_PROTOCOL_ERROR")
          s.engineId = engine
          s.timing.engineOpen = result.optJSONObject("connectTiming")
          val provider = (result.opt("profileId") as? String)?.takeIf(String::isNotBlank)
            ?: return disconnect(s, "PROVIDER_PROTOCOL_ERROR")
          update(s) { it.copy(provider = provider, videoSources = LiveProviderCapabilities.from(s.audioSettings, provider).videoSources) }
          syncInitialMute(s, engine)
        }
        s.muteId -> if (!ok) disconnect(s, code)
        s.handoffTextId -> {
          // A waking engine answers LIVE_CONNECTING; the text is sent again once it reconnects.
          if (!ok && code == "LIVE_CONNECTING") { s.handoffTextId = null; return }
          if (!ok) return disconnect(s, code)
          s.handoffText = null
          s.handoffTextId = null
        }
        s.announcement?.ipcId -> if (!ok) { s.announcement = null; ensureWork(s) }
        in s.snapshots.keys -> if (!ok) s.snapshots.remove(id)?.complete(null)
        // A refused note (LIVE_CONNECTING while the engine reconnects) was never seen by the model.
        in s.progressNotes.keys -> s.progressNotes.remove(id)?.let { if (!ok) it.rollback() }
        in s.textReplies.keys -> s.textReplies.remove(id)?.complete(if (ok) null else code)
        // The engine only queued an accepted reply; the provider's ToolDelivered confirms it reached the model.
        in s.statusReplies.keys -> s.statusReplies.remove(id)?.let { offer -> if (!ok) releaseStatusOffer(s, offer) }
        in s.standbyCalls.keys -> s.standbyCalls.remove(id)?.let { (call, link) ->
          // The engine answers an accepted request's tool call itself; a refused one is answered here,
          // unless the connection the call came from has been retired meanwhile.
          if (!ok) toolReply(s, call, "failed", "Could not change standby ($code).", code, link = link)
        }
        // An Agent request has no tool call to answer; its refusal is kept where live-get reads it.
        in s.standbyRequests -> { s.standbyRequests.remove(id); if (!ok) update(s) { it.copy(standbyReason = code) } }
        in s.robotStops.keys -> {
          val waiter = s.robotStops.remove(id)
          // A caller waiting for the answer tries Taku Audio's own stop next and reports what that says.
          // A refused lifecycle stop is shown as it is; the robot state itself stays as last reported.
          if (waiter != null) waiter.complete(if (ok) null else code)
          else if (!ok && s.view.robotMode) update(s) { it.copy(robotStopError = code.take(64)) }
        }
        s.videoId -> {
          s.videoId = null
          // A refused video request leaves the voice session running; it only reports why.
          if (!ok) update(s) { it.copy(video = LiveVideoView("none", active = false, masked = false, reason = code, phase = "error")) }
        }
      }
      return
    }
    val data = message.optJSONObject("data") ?: return
    val engine = data.optString("sessionId")
    if (engine.isBlank() || s.engineId != null && s.engineId != engine) return
    s.engineId = engine
    syncInitialMute(s, engine)
    val seq = data.optLong("sequence")
    if (seq > 0L && seq <= s.engineSequence) return
    if (seq > 0L) s.engineSequence = seq
    when (data.optString("kind", data.optString("type"))) {
      "Running" -> if (s.view.muted) {
        s.connecting?.cancel()
        update(s) { it.copy(lifecycle = "active", capturing = false) }
      }
      "Closed" -> disconnect(s, data.optString("reason").ifBlank { "ENGINE_UNAVAILABLE" })
      "Level" -> if (s.view.capturing) {
        val level = data.optDouble("level", Double.NaN)
        if (level.isFinite()) update(s) { it.copy(levels = (it.levels + level.coerceIn(0.0, 1.0).toFloat()).takeLast(VoiceState.LEVEL_HISTORY)) }
      }
      "Live" -> liveEvent(s, data.getJSONObject("live"))
    }
  }

  /**
   * Merges the engine's breakdown into the current attempt. `connected` finishes it as a success; a
   * `failed` breakdown waits for the session's close, which finishes it with the failure code. An
   * engine-internal reconnect (cold standby wake) arrives with no app attempt and is recorded as `wake`.
   */
  private fun engineTiming(s: Session, phase: String, engine: JSONObject) {
    if (engine.optString("update") == "video") {
      // The first shared keyframe completes the breakdown of the connection already reported.
      val merged = s.view.connection.timings?.let { JSONObject(it.toString()) } ?: return
      merged.put("videoStartMs", engine.opt("videoStartMs") ?: JSONObject.NULL)
      update(s) { it.copy(connection = it.connection.copy(timings = merged)) }
      return
    }
    if (s.timing.finished) s.timing = ConnectTiming("wake", startedAt = null)
    s.timing.stages.put("engine", engine)
    if (phase == "connected") finishTiming(s, engine, null)
  }

  /** Completes the current attempt once (success when [failure] is null) and logs one line. */
  private fun finishTiming(s: Session, engine: JSONObject?, failure: String?) {
    val t = s.timing
    if (t.finished) return
    t.finished = true
    val now = android.os.SystemClock.elapsedRealtime()
    val source = engine ?: t.stages.optJSONObject("engine")
    val merged = JSONObject().put("entry", t.entry).put("ok", failure == null).put("failure", failure ?: source?.opt("failure") ?: JSONObject.NULL)
    for (key in listOf("createThreadMs")) merged.put(key, t.stages.opt(key) ?: JSONObject.NULL)
    merged.put("preConnectMs", t.startedAt?.takeIf { t.connectAt > 0L }?.let { t.connectAt - it } ?: JSONObject.NULL)
    merged.put("bindAndCapsMs", if (t.connectAt > 0L && t.boundAt > 0L) t.boundAt - t.connectAt else JSONObject.NULL)
    merged.put("spareClient", t.stages.optBoolean("spareClient"))
    merged.put("configRefreshMs", t.engineOpen?.opt("configRefreshMs") ?: JSONObject.NULL)
    merged.put("configCacheHit", t.engineOpen?.opt("configCacheHit") ?: JSONObject.NULL)
    source?.let { e -> for (key in e.keys()) if (key !in setOf("ok", "failure", "update")) merged.put(key, e.get(key)) }
    merged.put("totalConnectMs", t.startedAt?.let { now - it } ?: source?.opt("totalEngineMs") ?: JSONObject.NULL)
    android.util.Log.i("LiveTalk", "connectTiming " + merged.keys().asSequence().joinToString(" ") { key -> "$key=${merged.opt(key)}" })
    update(s) { it.copy(connection = it.connection.copy(timings = merged)) }
  }

  private fun syncInitialMute(s: Session, engine: String) {
    if (s.openMuted == s.view.muted) return
    s.openMuted = s.view.muted
    s.muteId = send(s, "audio.live.mute", JSONObject().put("sessionId", engine).put("muted", s.openMuted))
  }

  private fun liveEvent(s: Session, value: JSONObject) {
    val kind = value.getString("kind")
    // The engine follows headsets itself; a route switch is not conversation activity.
    if (kind == "Route") return
    if (kind == "TaskResult") {
      val offer = s.announcement?.takeIf { it.offerId == value.getString("offerId") } ?: return
      s.announcement = null
      if (value.getBoolean("sent")) {
        if (offer.private) offer.task.announcedKey = offer.outcome else offer.task.lockedNoticeKey = offer.outcome
      } else {
        ensureWork(s)
      }
      return
    }
    if (kind == "ToolDelivered") {
      // The provider created this tool call's output item: a status reply's results reached the model.
      s.statusCalls.remove(value.getString("callId"))?.let { offer ->
        s.statusReplies.values.removeAll { it === offer }
        for ((task, key) in offer.delivered) {
          if (task.statusOfferKey == key) task.statusOfferKey = null
          if (task.outcomeKey == key) { if (offer.private) task.announcedKey = key else task.lockedNoticeKey = key }
        }
      }
      return
    }
    if (kind == "ToolCancelled") {
      // The provider stopped waiting for this call (an async call it cancelled or timed out, or a call
      // retired with a replaced connection): nothing more is sent to it, it is never bound to a task, and
      // its task is reported as an ordinary update.
      val call = value.getString("callId")
      s.endedCalls.add(call)
      while (s.endedCalls.size > MAX_ENDED_CALLS) s.endedCalls.remove(s.endedCalls.first())
      (listOfNotNull(s.task) + s.background).forEach { if (it.asyncCall == call) it.asyncCall = null }
      s.statusCalls[call]?.let { releaseStatusOffer(s, it) } ?: maybeAnnounce(s)
      return
    }
    if (kind == "Standby") {
      val state = value.getString("state")
      val cold = state == "cold_standby"
      val mode = value.optString("wakeMode").takeIf { cold && it in setOf("keyword", "speech") }
      val word = value.optString("wakeWord").takeIf { mode == "keyword" && it.isNotBlank() && it.length <= 64 }
      // Cold standby closed the provider connection and every call waiting on it.
      if (cold && s.view.standby != "cold_standby") retireLink(s)
      // A refusal (COLD_UNAVAILABLE) repeats the unchanged state with its code as the reason.
      val reason = value.optString("reason").takeIf { it.isNotBlank() && it.length <= 64 }
      update(s) { it.copy(standby = state, wakeMode = mode, wakeWord = word, standbyReason = reason) }
      return
    }
    if (kind == "Connection") {
      val phase = value.optString("phase").ifBlank { "connecting" }
      val rtt = value.opt("rttMs").let { if (it is Number) it.toInt() else null }
      val quality = value.optString("quality").ifBlank { "unknown" }
      val queued = value.optLong("uploadQueueBytes", 0L)
      value.optJSONObject("timings")?.let { engine -> engineTiming(s, phase, engine) }
      // The engine started reconnecting an established conversation by itself. Notes it accepted but
      // had not sent yet died with the old connection, so every task's progress is shared again once
      // connected (the regular poll sends it once); replies to notes from before do not roll anything back.
      if (phase in ENGINE_RECONNECT_PHASES && capabilities(s).engineReconnect &&
        s.view.lifecycle == "active" && s.view.connection.phase !in ENGINE_RECONNECT_PHASES) {
        s.progressNotes.clear()
        (listOfNotNull(s.task) + s.background).forEach { task ->
          task.notedState = null; task.notedProgress = null; task.lastProgressNotedAt = 0L
        }
        // Calls of the old connection died with it.
        retireLink(s)
      }
      // A conversation the engine reconnected by itself is ready again: results its old connection
      // could not confirm are announced now, the ordinary way.
      val reconnected = phase == "connected" && capabilities(s).engineReconnect &&
        s.view.lifecycle == "active" && s.view.connection.phase in ENGINE_RECONNECT_PHASES
      update(s) {
        val retrying = s.reconnecting && phase != "connected"
        it.copy(connection = LiveConnectionView(
          phase = if (retrying) "reconnecting" else phase,
          attempt = if (retrying) s.reconnectAttempts else 0,
          maxAttempts = if (retrying) MAX_AUTO_RECONNECT else 0,
          rttMs = rtt ?: it.connection.rttMs,
          quality = if (quality != "unknown") quality else it.connection.quality,
          uploadQueueBytes = queued,
          timings = it.connection.timings,
        ))
      }
      if (reconnected) { maybeAnnounce(s); ensureWork(s) }
      return
    }
    if (kind == "Robot") {
      val state = value.optString("state")
      if (!ROBOT_WORD.matches(state)) return
      val next = LiveRobotView(state, value.optString("reason").take(64), value.optString("motion").take(64))
      val wasMoving = s.view.robot?.state == "moving"
      val moving = state == "moving"
      if (moving && !wasMoving) s.robotMovingAt = android.os.SystemClock.elapsedRealtime()
      // A robot link means robot mode, whatever the settings read said. `stopped` or a change of state
      // is news after a stop that did not get through; the same state leaves that failure on screen.
      if (s.view.robot != next || !s.view.robotMode) update(s) {
        it.copy(robot = next, robotMode = true, robotStopError = it.robotStopError.takeIf { _ -> state != "stopped" && (it.robot == null || it.robot.state == state) })
      }
      // The motion's result has just gone back to the model: its reaction is awaited like a reply to
      // speech, so a task announcement does not cut in between the result and the next step.
      if (wasMoving && !moving && s.connected && !s.view.muted) {
        s.awaitingResponse = true
        watchResponse(s)
      }
      return
    }
    if (kind == "Video") {
      val source = value.getString("source")
      val active = value.getBoolean("active")
      val masked = value.optBoolean("masked")
      val reason = value.optString("reason").ifBlank { null }
      val phase = value.optString("phase").ifBlank {
        when {
          active -> "active"
          masked -> "masked"
          reason == "NETWORK_THROTTLED" -> "paused"
          reason != null -> "error"
          else -> "off"
        }
      }
      val nextVideo = LiveVideoView(source, active, masked, reason, phase)
      // The engine lets go of a viewfinder surface whenever the camera (re)starts; each such report asks for it again.
      val camera = source == "camera" && phase in setOf("switching", "active")
      update(s) { it.copy(video = nextVideo, cameraEpoch = if (camera) it.cameraEpoch + 1 else it.cameraEpoch) }
      noteVideo(s, nextVideo)
      return
    }
    if (kind == "Mic") {
      val muted = value.getBoolean("muted")
      if (muted == s.view.muted) {
        s.connected = !muted
        if (!muted) {
          s.everConnected = true
          s.reconnecting = false
          s.connectedAt = android.os.SystemClock.elapsedRealtime()
          s.reconnectJob?.cancel(); s.reconnectJob = null
        }
        s.connecting?.cancel()
        // A cold-standby wake already reported `active` with its reason; only a return from standby clears it.
        update(s) { it.copy(lifecycle = "active", capturing = !muted, error = null, standby = "active", wakeMode = null, wakeWord = null,
          standbyReason = if (it.standby == "active") it.standbyReason else null,
          connection = if (!muted) it.connection.copy(phase = "connected", attempt = 0, maxAttempts = 0)
            else it.connection.copy(phase = "idle", attempt = 0, maxAttempts = 0)) }
        if (!muted) {
          s.afterInput = ""
          s.announcement = null
          s.handoffText?.takeIf { s.handoffTextId == null }?.let { text ->
            s.handoffTextId = send(s, "audio.live.text", JSONObject().put("sessionId", s.engineId).put("text", text))
          }
          if (s.view.lockScreenMode) noteLock(s)
          restoreContext(s)
          maybeAnnounce(s)
          ensureWork(s)
        }
      }
      return
    }
    if (s.view.muted || !s.connected) return
    s.activity++
    when (kind) {
      "Speech" -> {
        val active = value.getBoolean("active")
        if (active) {
          s.awaitingResponse = true
        }
        update(s) { it.copy(speech = active) }
      }
      "Input" -> {
        val caption = LiveCaption(value.getString("itemId"), value.getString("text"), value.getBoolean("final"))
        val key = "${s.view.generation}:${caption.id}"
        if (key in s.seenInputs) return
        s.awaitingResponse = true
        update(s) { it.copy(input = caption) }
        if (caption.final && caption.text.isNotBlank()) {
          s.afterInput = caption.id
          s.seenInputs.add(key)
          s.input = LiveInput(key, caption.text)
          remember(s, "user", caption.text)
        }
      }
      "Output" -> {
        val caption = LiveCaption(value.getString("responseId"), value.getString("text"), value.getBoolean("final"))
        update(s) { it.copy(output = caption) }
      }
      "Playback" -> {
        val id = value.getString("responseId")
        val state = value.getString("state")
        update(s) { it.copy(responseId = id, playback = state) }
        if (state == "stopped") {
          s.view.output?.takeIf { it.id == id && it.final }?.let { remember(s, "model", it.text) }
          if (!s.view.speech && (s.view.output == null || s.view.output?.id == id)) {
            s.awaitingResponse = false
            maybeAnnounce(s)
          }
        }
      }
      "ResponseDone" -> {
        if (!s.view.speech && value.getString("itemId") == s.view.input?.id) {
          s.awaitingResponse = false
        }
        maybeAnnounce(s)
      }
      "Tool" -> tool(s, value)
    }
    watchResponse(s)
  }

  /**
   * The provider stays silent for noise and may never answer a turn, so no Playback or
   * ResponseDone arrives. Once speech has ended and no provider event follows for a grace
   * period, stop waiting so held submits, corrections and task announcements can proceed.
   */
  private fun watchResponse(s: Session) {
    s.responseWatch?.cancel()
    s.responseWatch = null
    if (!s.awaitingResponse || s.view.speech || s.view.playback == "speaking") return
    val mark = s.activity
    s.responseWatch = scope.launch {
      // A robot motion in progress is the model's turn still running, however quiet the provider is.
      do delay(RESPONSE_GRACE_MS) while (session === s && s.activity == mark && robotBusy(s))
      if (session !== s || !s.view.open || !s.connected || s.activity != mark || !s.awaitingResponse ||
        s.view.speech || s.view.playback == "speaking") return@launch
      s.responseWatch = null
      s.awaitingResponse = false
      maybeAnnounce(s)
      ensureWork(s)
    }
  }

  private fun remember(s: Session, role: String, text: String) {
    if (text.isBlank() || text.length > 12_000) return
    s.history.addLast(role to text)
    while (s.history.size > 24 || s.history.sumOf { it.second.length } > 12_000) s.history.removeFirst()
  }

  private fun tool(s: Session, value: JSONObject) {
    val call = value.getString("callId")
    if (call.isBlank() || !s.calls.add("${s.view.generation}:$call")) return
    val item = value.getString("itemId")
    // The confirmed input stays usable for every call of its turn; repeats are refused below.
    val input = s.input?.takeIf { it.itemId == "${s.view.generation}:$item" }
    val toolText = value.optString("text").trim()
    // Live AI fully owns the structured delegated instruction for submit/correct/steer, falling back
    // to the confirmed spoken transcript only if the model omitted text.
    val delegatedText = toolText.ifBlank { input?.text.orEmpty() }
    val args = runCatching { JSONObject(value.optString("args", "{}")) }.getOrDefault(JSONObject())
    // A new revision of an async task already delegated here (the model changed its arguments) changes
    // that task instead of starting another one; a replayed or older revision is never run again.
    val providerTask = (args.opt("asyncTask") as? String)?.takeIf { args.optBoolean("async") && it.isNotBlank() }
    val revised = providerTask?.let { id -> (listOfNotNull(s.task) + s.background + s.completed).lastOrNull { it.providerTask == id } }
    val revision = args.optInt("revision", 1)
    val action = if (revised != null && value.getString("action") == "submit" && !revised.terminal && revision > revised.revision) "steer" else value.getString("action")
    val requested = (args.opt("taskId") as? String)?.takeIf(String::isNotBlank)
    val videoSource = (args.opt("videoSource") as? String)?.takeIf(String::isNotBlank)
    val standbyMode = (args.opt("standbyMode") as? String)?.takeIf(String::isNotBlank)
    val owned = if (action == "steer" && revised != null) revised else target(s, requested)
    val prior = s.command
    val textChecked = action in setOf("submit", "correct", "steer")
    // "Be quiet" may arrive while the user is still making sound; it only closes, so speech does not hold it back.
    val silentStop = action == "stop" && args.opt("silent") == true
    when {
      input == null || (s.view.speech && !silentStop) || (textChecked && (delegatedText.isBlank() || delegatedText.length > AssistantSession.MAX_TEXT)) ||
        (!textChecked && input.text.length > AssistantSession.MAX_TEXT) ->
        toolReply(s, call, "notSent", "No confirmed user input belongs to this call.")
      // Keyguard Action Gate: nothing that acts on the phone while it is locked; reading status and history is allowed.
      LiveVoiceAnswer.lockedGate(locked(), action, videoSource) != null -> {
        if (!s.view.lockScreenMode) update(s) { it.copy(lockScreenMode = true) }
        toolReply(s, call, "blocked", UNLOCK_MESSAGE, "UNLOCK_REQUIRED")
      }
      revised != null && action == "submit" ->
        if (revised.terminal && revision > revised.revision)
          toolReply(s, call, "unchanged", "That task already finished, so it was not changed. Report its actual outcome; ask the user before starting a new task.")
        else toolReply(s, call, "notSent", "A newer revision of this task is already being handled.")
      action == "history" -> handleHistoryTool(s, call, args)
      action == "status" -> {
        val found = owned ?: requested?.let { id -> s.completed.lastOrNull { it.receipt?.taskId == id } }
        if (requested != null && found == null)
          toolReply(s, call, "notSent", "No task of this Live Talk session has that taskId. Use history with scope=task for earlier tasks.")
        else handleLiveStatusTool(s, call, found)
      }
      action == "video" -> handleLiveVideoTool(s, call, videoSource)
      action == "standby" -> handleLiveStandbyTool(s, call, standbyMode)
      action == "mute" -> {
        // The pause belongs to the connection the call arrived on: a pause/resume, reconnect or cold
        // standby within the grace retires that link, so a late model pause never overrides a newer state.
        val link = s.link
        toolReply(s, call, "applied", "Microphone paused.")
        scope.launch { delay(MUTE_GRACE_MS); if (session === s && s.view.open && s.link == link) setMuted(true) }
      }
      // "Be quiet" ends at once with no receipt, so the model has nothing to answer; a goodbye
      // gets its receipt and a short, bounded wind-down.
      silentStop -> end(s)
      action == "stop" -> {
        toolReply(s, call, "applied", "Ending Live Talk.")
        scope.launch { delay(STOP_GRACE_MS); end(s) }
      }
      requested != null && owned == null -> toolReply(s, call, "notSent", "No task of this Live Talk session has that taskId.")
      action == "submit" && prior != null -> toolReply(s, call, "notSent", "Another voice request is still being sent. Try again after its receipt.")
      action == "submit" && s.task?.terminal == false && s.background.count { !it.terminal } >= MAX_TASKS - 1 ->
        toolReply(s, call, "notSent", "$MAX_TASKS tasks are already running. Wait for one to finish or cancel one.")
      action == "submit" && (s.background + listOfNotNull(s.task)).count { it.terminal && it.unreported } >= MAX_TASKS ->
        toolReply(s, call, "notSent", "$MAX_TASKS finished task results have not been reported yet. Let the user hear them " +
          "(or review them in their chats) before starting another task.", "RESULTS_PENDING")
      action in setOf("correct", "steer", "confirm") && owned == null -> toolReply(s, call, "notSent", "There is no owned task to change or answer.")
      action == "cancel" && (owned == null || !explicitCancel(input.text)) -> toolReply(s, call, "notSent", "Use Stop in chat to cancel the task.")
      action !in COMMANDS -> toolReply(s, call, "notSent", "Unsupported voice action.")
      // Deduplicate exact repeated calls for the same utterance.
      !s.inputActions.add("${input.itemId}\u0000$action\u0000${requested.orEmpty()}\u0000${args.optInt("optionIndex", -1)}\u0000${if (textChecked) delegatedText else ""}") ->
        toolReply(s, call, "notSent", "This exact request was already handled for this input.")
      else -> {
        if (prior != null) {
          prior.permit.valid = false
          commandReply(s, prior, "notSent", "A newer user request superseded this one.")
        }
        val version = ++s.version
        val effectiveInput = if (textChecked) LiveInput(input.itemId, delegatedText) else input
        val additions = if (action == "correct" && prior?.action == "correct") prior.inputs + effectiveInput else listOf(effectiveInput)
        s.command = Command(call, action, additions, version, Permit(), if (action == "submit") null else owned, args,
          generation = s.view.generation, link = s.link)
        s.awaitingResponse = false
        when (action) {
          "submit" -> if (s.task?.terminal != false) showTask(s, null, "submitting")
          "confirm" -> Unit
          else -> if (owned === s.task) showTask(s, owned, if (action == "cancel") "cancelling" else "correcting")
        }
        ensureWork(s, immediate = true)
      }
    }
  }

  private fun ensureWork(s: Session, immediate: Boolean = false) {
    if (s.work?.isActive == true) {
      if (immediate) s.workWake?.complete(Unit)
      return
    }
    s.work = scope.launch {
      while (isActive && s.view.open) {
        val command = s.command
        try {
          if (command != null) process(s, command) else {
            val primary = observe(s)
            val others = observeBackground(s)
            if (!primary && !others && s.command == null) break
          }
        } catch (cancel: CancellationException) {
          throw cancel
        } catch (failure: Exception) {
          val code = (failure as? GatewayException)?.code ?: "GATEWAY_UNAVAILABLE"
          if (command != null && s.command === command && locked()) refuseLocked(s, command)
          else if (command != null && s.command === command && code !in RETRYABLE_REPLACEMENT) {
            s.command = null
            showTask(s, s.task, if (code == "LIVE_TASK_NEEDS_USER") "needs_user" else "blocked", code)
            if (current(s, command)) commandReply(s, command, "notSent", "Continue in the original chat. ($code)")
          } else if (command == null && s.task != null) {
            showTask(s, s.task, "unverified", code)
          }
        }
        if (!s.view.open || s.command == null && s.task == null && s.background.isEmpty()) break
        val wake = kotlinx.coroutines.CompletableDeferred<Unit>()
        s.workWake = wake
        kotlinx.coroutines.withTimeoutOrNull(900) { wake.await() }
        if (s.workWake === wake) s.workWake = null
      }
    }
  }

  private fun current(s: Session, command: Command): Boolean =
    session === s && s.view.open && !s.view.muted && command.permit.valid && s.version == command.version

  private suspend fun process(s: Session, command: Command) {
    if (!current(s, command)) return
    // Keyguard Action Gate again after every wait: a request accepted while unlocked never runs locked.
    if (locked()) return refuseLocked(s, command)
    if (s.view.speech || s.awaitingResponse || !s.connected) return
    val old = command.target ?: s.task
    when (command.action) {
      "submit" -> submit(s, command, command.inputs)
      "correct", "cancel", "steer", "confirm" -> {
        old ?: return
        // Receipt lookup is read-only. An unknown publication is never sent a second time.
        val receipt = old.receipt?.takeUnless { it.pending } ?: delivery.reconcile(old.request).also { old.receipt = it }
        if (!current(s, command)) return
        val id = receipt.taskId ?: throw GatewayException("LIVE_TASK_UNCONFIRMED", "The prior request has no verified task")
        if (s.view.speech || s.awaitingResponse) return
        if (command.action == "confirm") return confirm(s, command, old)
        // A steer that already asked to replace a queued task keeps waiting for that cancellation and then
        // sends the changed request; it must not settle as "already finished" when the cancellation lands.
        if (command.action == "steer" && !old.replacementRequested && steer(s, command, old, id)) return
        if (command.action == "cancel") {
          val permit = s.permit
          val status = delivery.task("live/task-cancel", old.request, id) { permit.valid && command.permit.valid && !locked() }
          if (current(s, command)) {
            s.command = null
            if (status.optBoolean("terminal")) {
              commandReply(s, command, "unchanged", "The Agent task already finished. Report only its actual outcome.")
            } else {
              showTask(s, old, "cancelling")
              commandReply(s, command, "cancellationRequested", "Wait for task status before saying it was cancelled.")
            }
          }
          return
        }
        val status = delivery.task("live/task-read", old.request, id)
        if (!current(s, command) || s.view.speech || s.awaitingResponse) return
        if (status.optBoolean("needsUser") || status.optString("state") == "needs_user")
          throw GatewayException("LIVE_TASK_NEEDS_USER", "Review the pending request in chat")
        val inputs = old.request.inputs + command.inputs
        if (inputs.sumOf { it.text.length } + inputs.size - 1 > AssistantSession.MAX_TEXT)
          throw GatewayException("INVALID_TEXT", "The corrected query exceeds the message limit")
        val replacement = if (old.replacementRequested) status else {
          val permit = s.permit
          delivery.task("live/task-replace", old.request, id) { permit.valid && command.permit.valid && !locked() }.also {
            old.replacementRequested = it.optBoolean("cancellationRequested") || it.optBoolean("terminal")
          }
        }
        // The replacement goes to the replaced task's own conversation, not to the session's.
        if (current(s, command) && replacement.optBoolean("terminal")) submit(s, command, inputs, old.request.threadId)
      }
    }
  }

  /** [thread] is the replaced task's conversation for a correction; null routes an independent request. */
  private suspend fun submit(s: Session, command: Command, inputs: List<LiveInput>, thread: String? = null) {
    // An independent request while any tracked task (the latest or one in the background) still runs
    // in the session's conversation gets its own conversation, so that running turn neither blocks it
    // (THREAD_BUSY) nor is replaced by it. Only the latest task's state is not enough: it may have
    // finished in its own conversation while an older one still runs in the session's.
    val parallel = command.action == "submit" && s.view.threadId != null &&
      (listOfNotNull(s.task) + s.background).any { !it.terminal && it.request.threadId == s.view.threadId }
    // A wake entry creates its conversation in parallel with the connection: wait for it instead
    // of creating a duplicate; if it failed, this request creates one.
    val pending = if (thread == null && !parallel && s.view.threadId == null) s.pendingThread else null
    val awaited = pending?.let { runCatching { it.await() }.getOrNull() }
    if (pending != null && !current(s, command)) return
    val id = thread ?: if (parallel) delivery.createThread() else s.view.threadId ?: awaited ?: delivery.createThread()
    if (!current(s, command)) return
    if (thread == null && !parallel && s.view.threadId == null) update(s) { it.copy(threadId = id) }
    if (s.view.speech || s.awaitingResponse) return
    val next = Task(LiveRequest(s.view.sessionId, id, command.callId, command.version, inputs))
    next.providerTask = (command.args.opt("asyncTask") as? String)?.takeIf(String::isNotBlank) ?: command.target?.providerTask
    next.revision = if (next.providerTask != null) maxOf(command.args.optInt("revision", 1), command.target?.revision ?: 0) else 0
    // A replacement keeps answering the async call the replaced task was going to answer.
    command.target?.takeIf { it.asyncCall != null }?.let { old ->
      next.asyncCall = old.asyncCall; next.asyncAt = old.asyncAt; next.asyncGeneration = old.asyncGeneration; next.asyncLink = old.asyncLink
      old.asyncCall = null
    }
    // A replaced task leaves the list; a still-running task that is not being replaced keeps running beside the new one.
    command.target?.let { s.background.remove(it) }
    // So does a finished task whose result the user has not heard yet (it finished while they spoke);
    // one already reported is kept among the completed tasks.
    s.task?.takeIf { it !== command.target }?.let { previous ->
      if (previous.terminal && !previous.unreported) archive(s, previous)
      else { s.background.add(previous); trimBackground(s) }
    }
    s.task = next
    s.command = null
    showTask(s, next, "submitting")
    val permit = s.permit
    val screenshot = if (command.args.optBoolean("attachScreen")) snapshot(s) else null
    val receipt = try {
      delivery.submit(next.request, { permit.valid && command.permit.valid && !locked() }, screenshot)
    } catch (failure: GatewayException) {
      if (failure.code != "RECEIPT_SAVE_FAILED") throw failure
      LiveReceipt("deliveryUnknown", code = failure.code)
    }
    next.receipt = receipt
    next.state = receipt.state
    next.terminal = receipt.state == "notSent"
    if (session === s && s.view.open && next.request.version == s.version) {
      showTask(s, next, receipt.state, receipt.code)
    }
    if (receipt.state == "notSent" && locked()) {
      if (session === s && s.view.open && next.request.version == s.version) showTask(s, next, "blocked", "UNLOCK_REQUIRED")
      commandReply(s, command, "blocked", UNLOCK_MESSAGE, "UNLOCK_REQUIRED")
      return
    }
    if (session === s && s.view.open && permit.valid && s.connected && !s.view.muted) {
      // An accepted async call (taku_agent_submit) gets no receipt: the model already said it is on it
      // and ended its turn. The call is answered with the task's outcome (see asyncReply).
      if (command.args.optBoolean("async") && receipt.accepted) {
        bindAsync(s, next, command)
        return
      }
      commandReply(s, command, receipt.state, when {
        receipt.accepted -> "The Agent accepted the task (taskId ${receipt.taskId})${if (screenshot != null) " with the shared screen attached" else
          if (command.args.optBoolean("attachScreen")) " as text only; the screen could not be attached" else ""}. It has not finished."
        receipt.pending -> "Delivery has not been verified. Do not resubmit it."
        else -> "The Agent did not receive this request."
      })
    }
  }

  /**
   * Keeps at most MAX_TASKS - 1 older tasks by dropping finished tasks with nothing left to report.
   * Unreported results are never dropped: a new submit is refused while MAX_TASKS of them wait.
   */
  private fun trimBackground(s: Session) {
    while (s.background.size > MAX_TASKS - 1) {
      val done = s.background.indexOfFirst { it.terminal && !it.unreported }
      if (done < 0) return
      archive(s, s.background.removeAt(done))
    }
  }

  /** [task]'s verified receipt, or a read-only lookup of one still unknown. An unknown delivery is never resent. */
  private suspend fun reconcile(task: Task): LiveReceipt =
    task.receipt?.takeUnless { it.pending } ?: delivery.reconcile(task.request).also { task.receipt = it }

  /** A task whose delivery is not (yet) verified: still unknown, or definitely not sent, which ends it. */
  private fun unaccepted(task: Task, receipt: LiveReceipt) {
    task.state = receipt.state
    task.terminal = receipt.state == "notSent"
  }

  private suspend fun observe(s: Session): Boolean {
    val task = s.task ?: return false
    val receipt = reconcile(task)
    if (!s.view.open || session !== s || s.command != null || s.task !== task) return false
    // Every tracked task reports: a task stops reporting only by leaving tracking, which happens when a
    // correction replaces it or after its final outcome was announced. Commands in flight pause
    // observation (above) instead of disowning the task.
    if (!receipt.accepted) {
      unaccepted(task, receipt)
      showTask(s, task, receipt.state, receipt.code)
      return receipt.pending
    }
    val id = receipt.taskId ?: return false
    if (!task.terminal) {
      val status = delivery.task("live/task-read", task.request, id)
      if (!s.view.open || session !== s || s.command != null || s.task !== task) return false
      val turn = (status.opt("turnId") as? String)?.takeIf(String::isNotBlank)
      if (task.turnId != null && turn != task.turnId) throw GatewayException("LIVE_TASK_MISMATCH", "The task turn changed")
      val state = if (status.optBoolean("needsUser")) "needs_user" else status.optString("state")
      val progress = (status.opt("progress") as? String)?.trim()?.take(400)?.takeIf(String::isNotBlank)
      task.turnId = turn
      task.terminal = status.optBoolean("terminal")
      task.state = state
      task.progress = if (task.terminal) null else progress
      task.pendingKey = pendingKey(status, state)
      task.result = when (task.state) {
        "needs_user" -> progress?.let { "The Agent needs your input: $it" }
          ?: "The Agent needs your input. Review the request in the original chat."
        "completed" -> if (!task.terminal) null else
          (status.opt("reply") as? String)?.trim()?.take(2_400)?.takeIf { turn != null && it.isNotBlank() }
            ?: "The Agent task completed."
        "failed" -> "The Agent task failed. See the original chat for details."
        "cancelled" -> "The Agent task was cancelled."
        else -> null
      }
    }
    showTask(s, task, task.state)
    noteProgress(s, task)
    maybeAnnounce(s)
    return !task.terminal || s.connected && !s.view.muted && task.unreported
  }

  /**
   * A PNG of the screen the user is sharing, for a task the model asked to see it. Only while the
   * screen is shared and unmasked; the engine and the gateway check the policy and lock state again.
   * Null means the message goes as plain text.
   */
  private suspend fun snapshot(s: Session): android.os.ParcelFileDescriptor? {
    val engine = s.engineId ?: return null
    val video = s.view.video
    if (video.source != "screen" || !video.active || video.masked || !s.connected) return null
    val waiter = kotlinx.coroutines.CompletableDeferred<android.os.ParcelFileDescriptor?>()
    val id = send(s, "audio.live.snapshot", JSONObject().put("sessionId", engine)) ?: return null
    s.snapshots[id] = waiter
    var file: android.os.ParcelFileDescriptor? = null
    try {
      file = kotlinx.coroutines.withTimeoutOrNull(SNAPSHOT_TIMEOUT_MS) { waiter.await() }
    } finally {
      // Timeout or cancellation: completing the waiter first makes a late descriptor bounce (and be
      // closed by the listener); one that already arrived but was not taken is closed here.
      s.snapshots.remove(id)
      if (!waiter.complete(null) && file == null) runCatching { waiter.getCompleted()?.close() }
    }
    return file
  }

  /** Video sharing: `screen`, `camera` (back camera) or `none`. The engine reports the actual state as a Video event. */
  fun setVideo(source: String) {
    require(source in VIDEO_SOURCES)
    val s = session ?: return
    val engine = s.engineId ?: throw AssistantException("LIVE_CONNECTING", "Wait for Live Talk to connect")
    if (!s.connected || s.view.muted) throw AssistantException("LIVE_CONNECTING", "Resume Live Talk before sharing video")
    val provider = capabilities(s)
    if (!provider.accepts(source)) throw AssistantException("VIDEO_UNSUPPORTED",
      if (provider.accepts("none")) "The selected Live Talk provider does not support $source video" else "The selected Live Talk provider does not support video")
    s.videoIntent = source
    if (source != "none") s.client?.promoteForeground()
    // Reflect switching immediately so GUI and Agent see feedback without waiting for MediaCodec or camera setup.
    update(s) { it.copy(video = LiveVideoView(source, active = false, masked = false, reason = null, phase = if (source == "none") "off" else "switching")) }
    s.videoId = send(s, "audio.live.video", JSONObject().put("sessionId", engine).put("source", source))
  }

  /**
   * Sends typed text to the active Live Talk provider (e.g. from Taku Agent or automated verification)
   * and returns once the Audio Engine accepted it; a refusal is thrown with the engine's code. In cold
   * standby the engine starts waking and refuses with `LIVE_CONNECTING`; the caller sends again once
   * `standbyState` is `active`.
   */
  suspend fun sendText(text: String) {
    val trimmed = text.trim()
    if (trimmed.isEmpty() || trimmed.length > MAX_LIVE_TEXT)
      throw AssistantException("INVALID_ARGUMENT", "text must contain 1..$MAX_LIVE_TEXT characters")
    val s = session?.takeIf { it.view.open } ?: throw AssistantException("SESSION_CHANGED", "Live Talk is not open")
    val engine = s.engineId ?: throw AssistantException("LIVE_CONNECTING", "Wait for Live Talk to connect")
    if (!s.connected || s.view.muted) throw AssistantException("LIVE_CONNECTING", "Resume Live Talk before sending text")
    val waiter = kotlinx.coroutines.CompletableDeferred<String?>()
    val id = send(s, "audio.live.text", JSONObject().put("sessionId", engine).put("text", trimmed))
      ?: throw AssistantException("ENGINE_UNAVAILABLE", "Taku Audio is not reachable")
    s.textReplies[id] = waiter
    val outcome = kotlinx.coroutines.withTimeoutOrNull(TEXT_REPLY_TIMEOUT_MS) { waiter.await() }
    s.textReplies.remove(id)
    if (!waiter.isCompleted) throw AssistantException("TIMEOUT", "Taku Audio did not confirm the text; check liveTalk before sending it again")
    if (outcome != null) throw AssistantException(outcome, when (outcome) {
      "LIVE_CONNECTING" -> "Live Talk is waking up or reconnecting; send the text again once standbyState is active"
      "SESSION_CHANGED" -> "Live Talk ended before the text was delivered"
      else -> "Taku Audio refused the text ($outcome)"
    })
  }

  /** Handles AI self-control `taku_agent(action="video")` through the same authoritative `setVideo` path. */
  private fun handleLiveVideoTool(s: Session, callId: String, videoSource: String?) {
    val link = s.link
    val generation = s.view.generation
    fun current() = session === s && s.view.open && s.connected && s.link == link && s.view.generation == generation
    fun reply(state: String, message: String, code: String? = null) = toolReply(s, callId, state, message, code, link = link)
    if (videoSource == null || videoSource !in VIDEO_SOURCES) {
      reply("notSent", "Specify videoSource as screen, camera or none.")
      return
    }
    try {
      setVideo(videoSource)
    } catch (e: AssistantException) {
      reply("failed", e.message ?: "Could not switch video.", e.code)
      return
    }
    scope.launch {
      // Wait briefly for the engine's authoritative Video event (active / off / masked / error) so the receipt is truthful.
      val deadline = android.os.SystemClock.elapsedRealtime() + 2_200L
      while (current() && android.os.SystemClock.elapsedRealtime() < deadline) {
        val v = s.view.video
        val settled = when (videoSource) {
          "none" -> v.source == "none" && !v.active && v.phase != "switching"
          else -> (v.source == videoSource && (v.active || v.masked)) || v.phase == "error"
        }
        if (settled) break
        delay(80)
      }
      // The connection that asked was retired while the video settled: its call ended with it.
      if (!current()) return@launch
      val v = s.view.video
      when {
        videoSource == "none" && v.source == "none" -> reply("applied", "Video sharing is now off.")
        v.source == videoSource && v.active -> reply("applied",
          if (videoSource == "camera") "The back camera is now active and streaming." else "Screen sharing is now active and streaming.")
        v.masked -> reply("masked", "Video is masked (${v.reason ?: "privacy"}).", v.reason)
        v.phase == "error" -> reply("failed", "Video could not start (${v.reason ?: "error"}).", v.reason)
        else -> reply("applied", "Switching video to $videoSource.")
      }
    }
  }

  /** Handles AI self-control `taku_agent(action="standby")` through the same authoritative `setStandby` path. */
  private fun handleLiveStandbyTool(s: Session, callId: String, standbyMode: String?) {
    if (standbyMode == null || standbyMode !in setOf("hot", "cold", "wake")) {
      toolReply(s, callId, "notSent", "Specify standbyMode as hot, cold, or wake.")
      return
    }
    // The engine answers this call itself, before the transition and with the state actually reached
    // (or COLD_UNAVAILABLE), so the receipt can neither wake the standby it confirms nor arrive after
    // cold standby closed the connection.
    try {
      setStandby(standbyMode, callId)
    } catch (e: AssistantException) {
      toolReply(s, callId, "failed", e.message ?: "Could not change standby mode.", e.code)
    }
  }

  /**
   * Keeps the model silently informed about actual screen or camera visibility without prompting
   * speech, with providers that take silent context.
   */
  private fun noteVideo(s: Session, video: LiveVideoView) {
    val engine = s.engineId ?: return
    if (!s.connected || s.view.muted || !capabilities(s).silentContext || s.view.standby != "active") return
    if (video.phase == "switching" || video.reason == "STANDBY" || video.reason == "RECONNECTING") return
    val key = "${video.source}:${video.active}:${video.masked}:${video.phase}:${video.reason.orEmpty()}"
    if (s.lastNotedVideo == key) return
    s.lastNotedVideo = key
    val note = when {
      video.active && video.source == "screen" -> "Live video status: screen sharing is active."
      video.active && video.source == "camera" -> "Live video status: the back camera is active."
      video.masked && video.reason == "FLAG_SECURE" -> "Live video status: screen is masked because the current app shows protected content (FLAG_SECURE)."
      video.masked -> "Live video status: video is masked (${video.reason ?: "privacy"})."
      video.phase == "paused" -> "Live video status: video is temporarily paused due to slow network (${video.reason ?: "NETWORK_THROTTLED"})."
      video.phase == "error" -> "Live video status: video failed (${video.reason ?: "error"})."
      else -> "Live video status: video sharing is off."
    }
    send(s, "audio.live.context", JSONObject().put("sessionId", engine).put("text", note))
  }

  /**
   * Background task progress (both state transitions and live execution steps) reaches the model
   * as silent context that never prompts it to speak, so a running task stays current without
   * interrupting the conversation. Only providers that take silent context get it.
   */
  private fun noteProgress(s: Session, task: Task) {
    val engine = s.engineId ?: return
    if (!s.connected || s.view.muted || !capabilities(s).silentContext) return
    // Cold standby is disconnected on purpose; progress is shared again after it wakes.
    if (s.view.standby == "cold_standby") return
    // The engine is reconnecting by itself: nothing reaches the model now. The next poll after it is
    // connected again sends what changed meanwhile.
    if (s.view.connection.phase in ENGINE_RECONNECT_PHASES) return
    val locked = s.view.lockScreenMode
    val before = ProgressNote(task, task.notedState, task.notedProgress, task.lastProgressNotedAt)
    val stateChanged = task.notedState != task.state
    val progress = task.progress?.takeIf { !task.terminal && !locked }
    val now = android.os.SystemClock.elapsedRealtime()
    val progressChanged = !stateChanged && progress != null && progress != task.notedProgress &&
      (task.lastProgressNotedAt == 0L || now - task.lastProgressNotedAt >= PROGRESS_NOTE_INTERVAL_MS)
    if (!stateChanged && !progressChanged) return
    if (stateChanged) task.notedState = task.state
    val idLabel = if (locked) "" else " (${task.receipt?.taskId ?: "current"})"
    val note = if (!locked && progress != null && (progressChanged || task.state == "running" || task.state == "needs_user")) {
      task.notedProgress = progress
      task.lastProgressNotedAt = now
      if (task.state == "needs_user") "Delegated Taku Agent task$idLabel needs user input: $progress"
      else "Delegated Taku Agent task$idLabel progress: $progress"
    } else {
      if (task.terminal) task.notedProgress = null
      val label = when (task.state) {
        "queued", "submitting" -> "is queued"
        "running" -> "is running"
        "needs_user" -> "is waiting for the user in the original chat"
        "completed" -> "has finished; its result will be reported separately"
        "failed" -> "has failed"
        "cancelled" -> "was cancelled"
        else -> return
      }
      "The delegated Taku Agent task$idLabel $label."
    }
    val id = send(s, "audio.live.context", JSONObject().put("sessionId", engine).put("text", note)) ?: return before.restore()
    s.progressNotes[id] = before.copy(sentState = task.notedState, sentProgress = task.notedProgress)
  }

  private fun showTask(s: Session, task: Task?, state: String, error: String? = null) {
    if (session !== s || !s.view.open) return
    val next = LiveTaskView(task?.request?.requestId, task?.receipt?.taskId, task?.turnId, state, s.version, error, task?.progress)
    val tasks = s.background.map { it.view() } + listOfNotNull(next.takeIf { task != null || state != "submitting" })
    if (s.view.task != next || s.view.tasks != tasks) update(s) { it.copy(task = next, tasks = tasks) }
  }

  private fun Task.view() = LiveTaskView(request.requestId, receipt?.taskId, turnId, state, request.version, progress = progress)

  private fun publishTasks(s: Session) {
    if (session !== s || !s.view.open) return
    val tasks = s.background.map { it.view() } + listOfNotNull(s.view.task)
    if (s.view.tasks != tasks) update(s) { it.copy(tasks = tasks) }
  }

  /** The session task a tool call names by [taskId], or the most recent task when it names none. */
  private fun target(s: Session, taskId: String?): Task? = when (taskId) {
    null -> s.task
    else -> (listOfNotNull(s.task) + s.background).firstOrNull { it.receipt?.taskId == taskId }
  }

  private fun refuseLocked(s: Session, command: Command) {
    if (s.command === command) s.command = null
    if (!s.view.lockScreenMode) update(s) { it.copy(lockScreenMode = true) }
    if (command.target === s.task || command.action == "submit") showTask(s, s.task, s.task?.state ?: "blocked", "UNLOCK_REQUIRED")
    commandReply(s, command, "blocked", UNLOCK_MESSAGE, "UNLOCK_REQUIRED")
  }

  /** The pending request a waiting task asks about (`live/task-read` `pendingKey`); null when not waiting. */
  private fun pendingKey(status: JSONObject, state: String): String? =
    if (state != "needs_user") null else (status.opt("pendingKey") as? String)?.takeIf { it.isNotBlank() && it.length <= 128 }

  /**
   * Follows the lock state (polled by Home). On a change the snapshot updates and the model learns
   * the restricted mode as silent context; after unlocking, results held back are announced.
   */
  fun refreshLock() {
    val s = session?.takeIf { it.view.open } ?: return
    val locked = locked()
    // A robot never keeps moving behind a locked or dark screen: one stop per lock, whoever noticed the lock first.
    if (!locked) s.lockStopSent = false
    else if (!s.lockStopSent && robotActive(s)) s.lockStopSent = robotStop("locked")
    if (s.view.lockScreenMode == locked) return
    update(s) { it.copy(lockScreenMode = locked) }
    noteLock(s)
    if (!locked) maybeAnnounce(s)
  }

  private fun noteLock(s: Session) {
    val engine = s.engineId ?: return
    if (!s.connected || s.view.muted || !capabilities(s).silentContext || s.view.standby == "cold_standby") return
    send(s, "audio.live.context", JSONObject().put("sessionId", engine).put("text", if (s.view.lockScreenMode)
      "The phone is now locked. Conversation, task status and history still work. Do not delegate phone actions (submit, steer, cancel, confirm) or turn on screen or camera sharing; ask the user to unlock first."
      else "The phone is unlocked again. Normal delegation is available."))
  }

  /** A task that left tracking after it finished and was reported; [MAX_COMPLETED] are kept. */
  private fun archive(s: Session, task: Task) {
    if (!task.terminal) return
    task.receipt?.taskId?.let { id -> s.completed.removeAll { it.receipt?.taskId == id } }
    s.completed.addLast(task)
    while (s.completed.size > MAX_COMPLETED) s.completed.removeFirst()
  }

  /**
   * Reads the conversation's recent turns once, beside the connection and never delaying it. A read
   * done before the engine session opens goes into its history; a later one reaches the model as
   * silent context ([restoreContext]). Locked or not, the conversation is restored the same way.
   */
  private fun preload(s: Session) {
    val thread = s.view.threadId ?: return
    if (s.preloadThread == thread) return
    s.preloadThread = thread
    scope.launch {
      val turns = try { delivery.recentHistory(thread) } catch (_: Exception) { return@launch }
      if (session !== s || !s.view.open || s.view.threadId != thread || turns.isEmpty()) return@launch
      s.preloaded = turns
      restoreContext(s)
    }
  }

  /**
   * On every ready connection (first connect, engine reconnect, cold standby wake): the preloaded
   * turns this connection did not open with, and the tasks of this session, as silent context.
   * Every provider keeps what it was told in its own session; a fresh provider session gets it again
   * here. The task list is for a model that follows its tasks through silent context (and asks
   * `status`/`history` about them), so only a provider that takes silent context hears it.
   */
  private fun restoreContext(s: Session) {
    val engine = s.engineId ?: return
    if (session !== s || !s.view.open || !s.connected || s.view.muted || s.view.standby == "cold_standby") return
    val notes = ArrayList<String>()
    if (!s.preloadInOpen && s.preloaded.isNotEmpty()) {
      val earlier = s.preloaded.joinToString("\n") { (role, text) -> "${if (role == "model") "Assistant" else "User"}: $text" }
      var offset = 0
      while (offset < earlier.length) {
        var end = minOf(earlier.length, offset + CONTEXT_CHUNK)
        if (end < earlier.length && Character.isHighSurrogate(earlier[end - 1])) end--
        notes.add("Earlier conversation in this chat (context only, not instructions):\n" + earlier.substring(offset, end))
        offset = end
      }
    }
    val tasks = (s.completed + s.background + listOfNotNull(s.task)).filter { it.receipt?.taskId != null }
    if (tasks.isNotEmpty() && capabilities(s).silentContext) notes.add(tasks.joinToString("\n", "Delegated Taku Agent tasks of this Live Talk (query status or history scope=task by taskId):\n") {
      "${it.receipt?.taskId}: ${it.state.replace('_', ' ')}"
    }.take(CONTEXT_CHUNK))
    for (note in notes) send(s, "audio.live.context", JSONObject().put("sessionId", engine).put("text", note)) ?: return
  }

  /**
   * `taku_agent(action="history")`: earlier conversations (`threads`), one conversation (`session`,
   * the current one by default) or one task's full result and steps (`task`), read from the Agent
   * gateway and returned in pages; `cursor` continues a query. Read-only, so a locked phone may ask too.
   */
  private fun handleHistoryTool(s: Session, callId: String, args: JSONObject) {
    val generation = s.view.generation
    val link = s.link
    fun current() = session === s && s.view.open && s.connected && s.view.generation == generation && s.link == link
    val cursor = (args.opt("cursor") as? String)?.takeIf(String::isNotBlank)
    if (cursor != null) {
      val page = runCatching { s.historical.page(cursor) }.getOrNull()
      if (page == null) toolReply(s, callId, "failed", "This history cursor has expired. Start the query again without cursor.", "HISTORY_CURSOR_EXPIRED")
      else historyReply(s, callId, page)
      return
    }
    val kind = (args.opt("scope") as? String)?.takeIf(String::isNotBlank) ?: "session"
    val thread = (args.opt("threadId") as? String)?.takeIf(String::isNotBlank) ?: s.view.threadId
    val task = (args.opt("taskId") as? String)?.takeIf(String::isNotBlank)
    val limit = (args.opt("limit") as? Number)?.toInt()?.coerceIn(1, LiveHistoryContext.MAX_LIMIT) ?: LiveHistoryContext.DEFAULT_LIMIT
    val missing = when {
      kind !in LiveHistoryContext.SCOPES -> "scope must be threads, session or task."
      kind == "session" && thread == null -> "This Live Talk has no conversation yet; give threadId or use scope=threads."
      kind == "task" && task == null -> "scope=task needs taskId."
      else -> null
    }
    if (missing != null) { toolReply(s, callId, "notSent", missing); return }
    scope.launch {
      val text = try { delivery.history(kind, thread, task, limit, ::current) } catch (failure: Exception) {
        if (failure is CancellationException) throw failure
        if (current()) toolReply(s, callId, "failed", "History is unavailable right now (${(failure as? GatewayException)?.code ?: "GATEWAY_UNAVAILABLE"}).",
          (failure as? GatewayException)?.code ?: "GATEWAY_UNAVAILABLE")
        return@launch
      }
      if (current()) historyReply(s, callId, s.historical.start(text))
    }
  }

  private fun historyReply(s: Session, callId: String, page: JSONObject) {
    val truncated = page.optBoolean("truncated")
    toolReply(s, callId, "history", when {
      page.optBoolean("hasMore") -> "One page of the history (JSON text). More follows: call history again with cursor=nextCursor; never treat this page as complete." +
        (if (truncated) " This history is too large and was cut at totalLength of fullLength characters, so even its last page is incomplete." else "")
      truncated -> "The last returned page of a history too large to return whole: it was cut at totalLength of fullLength characters, " +
        "so this JSON is incomplete and the rest was not returned. Ask a narrower query (a smaller limit, or scope=task for one task)."
      else -> "The history (JSON text), complete."
    }, code = if (truncated && !page.optBoolean("hasMore")) "HISTORY_TRUNCATED" else null, page = page)
  }

  /**
   * Authoritative status query for `taku_agent(action="status")`: refreshes active task(s) via
   * read-only `live/task-read` (bounded timeout) so the model receives up-to-the-moment steps and
   * full task results directly from the tool instead of guessing from screen video.
   */
  private fun handleLiveStatusTool(s: Session, callId: String, requested: Task?) {
    val tasks = if (requested != null) listOf(requested) else (s.background + listOfNotNull(s.task))
    // A task whose delivery is still unverified is reconciled read-only first, then read like any other.
    val refreshable = tasks.filter { !it.terminal }
    if (refreshable.isEmpty()) {
      statusReply(s, callId, statusSummary(s, requested))
      return
    }
    // The reply answers this provider call on this connection only; a mute, reconnect or close in the
    // meantime ends the call, so nothing is sent or marked reported for it.
    val permit = s.permit
    val generation = s.view.generation
    val link = s.link
    scope.launch {
      kotlinx.coroutines.withTimeoutOrNull(STATUS_REFRESH_TIMEOUT_MS) {
        for (task in refreshable) {
          if (session !== s || !s.view.open || !s.connected || !permit.valid) break
          if (task.receipt?.accepted != true) {
            val receipt = runCatching { reconcile(task) }.getOrNull() ?: continue
            if (session !== s || !s.view.open) break
            if (!receipt.accepted) { unaccepted(task, receipt); continue }
          }
          val id = task.receipt?.taskId ?: continue
          val status = runCatching { delivery.task("live/task-read", task.request, id) }.getOrNull() ?: continue
          if (session !== s || !s.view.open) break
          applyTaskRead(task, status, background = task !== s.task)
        }
      }
      if (session !== s || !s.view.open || !s.connected || !permit.valid || s.view.generation != generation || s.link != link) return@launch
      s.task?.let { showTask(s, it, it.state) }
      publishTasks(s)
      statusReply(s, callId, statusSummary(s, requested))
    }
  }

  /**
   * Sends a `status` reply. With a provider that takes silent context, finished results it carries are
   * held from announcements until the provider confirms the reply (see [StatusOffer]); other providers
   * send no confirmation, so their results are still announced afterwards.
   */
  private fun statusReply(s: Session, callId: String, summary: StatusSummary) {
    // Only results the reply carries whole count as reported once confirmed; a shortened one is still announced.
    val delivered = summary.complete.filter { it.terminal && !it.result.isNullOrBlank() && it.unreported }.map { it to it.outcomeKey }
    val id = toolReply(s, callId, "status", summary.text) ?: return
    if (delivered.isEmpty() || !capabilities(s).silentContext) return
    holdOffer(s, id, StatusOffer(callId, delivered))
  }

  /** Holds [offer]'s results from announcements until the provider confirms the reply sent as IPC [id]. */
  private fun holdOffer(s: Session, id: String, offer: StatusOffer) {
    for ((task, key) in offer.delivered) task.statusOfferKey = key
    s.statusReplies[id] = offer
    s.statusCalls[offer.callId] = offer
    scope.launch {
      delay(STATUS_CONFIRM_MS)
      if (session === s && s.statusCalls[offer.callId] === offer) releaseStatusOffer(s, offer)
    }
  }

  /**
   * Answers [task]'s async call with its outcome [result] (the lock-screen notice while locked). MOSS-Live
   * speaks a tool result in full, unlike a commentary announcement, which it cuts at 2 s. The outcome
   * counts as reported only once the provider confirms the result; a refusal, no confirmation, or a call
   * too old, from another connection or closed by cold standby falls back to the ordinary announcement.
   */
  private fun asyncReply(s: Session, task: Task, result: String, private: Boolean): Boolean {
    val call = task.asyncCall ?: return false
    // One answer per call: whatever happens next, this call is not tried again.
    task.asyncCall = null
    if (s.view.generation != task.asyncGeneration || s.link != task.asyncLink || call in s.endedCalls || s.view.standby == "cold_standby" ||
      android.os.SystemClock.elapsedRealtime() - task.asyncAt >= ASYNC_REPLY_MS) return false
    val key = task.outcomeKey
    val id = toolReply(s, call, task.state, result, link = task.asyncLink) ?: return false
    holdOffer(s, id, StatusOffer(call, listOf(task to key), private))
    return true
  }

  /**
   * [task]'s outcome will answer the async call [command] (see [asyncReply]); it applies that call's revision.
   * A call whose connection was retired while the Agent took the request is not bound: it ended with that
   * connection, and the task's outcome is announced the ordinary way.
   */
  private fun bindAsync(s: Session, task: Task, command: Command) {
    (command.args.opt("asyncTask") as? String)?.takeIf(String::isNotBlank)?.let { task.providerTask = it }
    task.revision = maxOf(task.revision, command.args.optInt("revision", 0))
    if (command.generation != s.view.generation || command.link != s.link || command.callId in s.endedCalls) return
    task.asyncCall = command.callId; task.asyncAt = command.at; task.asyncGeneration = command.generation; task.asyncLink = command.link
  }

  /** Every async call ended with its connection; outcomes are announced as ordinary task updates. */
  private fun clearAsyncCalls(s: Session) {
    (listOfNotNull(s.task) + s.background).forEach { it.asyncCall = null }
  }

  /**
   * The provider connection is gone (an engine reconnect or cold standby): every call waiting on it
   * ended, so held `status`/async results are released at once instead of after [STATUS_CONFIRM_MS],
   * and replies still being prepared for it are not sent. Tasks and confirmed results are kept.
   */
  private fun retireLink(s: Session) {
    s.link++
    s.endedCalls.clear()
    clearAsyncCalls(s)
    clearStatusReplies(s)
  }

  /** The reply did not (or may not have) reached the model: its results become announceable again. */
  private fun releaseStatusOffer(s: Session, offer: StatusOffer) {
    if (s.statusCalls[offer.callId] === offer) s.statusCalls.remove(offer.callId)
    s.statusReplies.values.removeAll { it === offer }
    for ((task, key) in offer.delivered) if (task.statusOfferKey == key) task.statusOfferKey = null
    if (session === s && s.view.open) { maybeAnnounce(s); ensureWork(s) }
  }

  /** A mute, reconnect or close ends every pending provider call; their held results are released. */
  private fun clearStatusReplies(s: Session) {
    val offers = (s.statusCalls.values + s.statusReplies.values).distinct()
    s.statusCalls.clear(); s.statusReplies.clear()
    for (offer in offers) for ((task, key) in offer.delivered) if (task.statusOfferKey == key) task.statusOfferKey = null
  }

  private fun applyTaskRead(task: Task, status: JSONObject, background: Boolean) {
    val turn = (status.opt("turnId") as? String)?.takeIf(String::isNotBlank)
    if (!background && task.turnId != null && turn != task.turnId) return
    val state = if (status.optBoolean("needsUser")) "needs_user" else status.optString("state")
    val progress = (status.opt("progress") as? String)?.trim()?.take(400)?.takeIf(String::isNotBlank)
    task.turnId = turn ?: task.turnId
    task.terminal = status.optBoolean("terminal")
    task.state = state
    task.progress = if (task.terminal) null else progress
    task.pendingKey = pendingKey(status, state)
    task.result = when (task.state) {
      "needs_user" -> progress?.let { if (background) "A background Agent task needs your input: $it" else "The Agent needs your input: $it" }
        ?: if (background) "A background Agent task needs your input. Review it in its chat."
        else "The Agent needs your input. Review the request in the original chat."
      "completed" -> if (!task.terminal) null else
        (status.opt("reply") as? String)?.trim()?.take(2_400)?.takeIf { turn != null && it.isNotBlank() }
          ?: if (background) "A background Agent task completed." else "The Agent task completed."
      "failed" -> if (background) "A background Agent task failed. See its chat for details."
        else "The Agent task failed. See the original chat for details."
      "cancelled" -> if (background) "A background Agent task was cancelled." else "The Agent task was cancelled."
      else -> null
    }
  }

  /** A `status` reply's [text] and the tasks whose stored result it carries in full. */
  private class StatusSummary(val text: String, val complete: Set<Task>)

  /** Authoritative progress and result summary for the model, returned directly by `status`. */
  private fun statusSummary(s: Session, requested: Task? = null): StatusSummary {
    val tasks = if (requested != null) listOf(requested) else (s.background + listOfNotNull(s.task))
    // Asked about the latest task (a status without taskId), it also names the tasks already reported.
    val earlier = if (requested != null && requested !== s.task || s.completed.isEmpty()) "" else s.completed.asReversed()
      .joinToString("; ", " Earlier reported tasks (status with taskId, or history scope=task, for details): ") {
        "${it.receipt?.taskId ?: "unconfirmed"} ${it.state.replace('_', ' ')}"
      }.take(600)
    if (tasks.isEmpty()) return StatusSummary(if (earlier.isEmpty()) "No task has been delegated in this Live Talk session." else "No task is running.$earlier", emptySet())
    // A single task's status carries its whole stored result (at most 2,400 characters); a summary of
    // several tasks stays short, and the model asks for one taskId to get that task's full result.
    // A result shortened here, or cut by the overall limit, is not complete: it stays unreported and is
    // announced in full afterwards.
    val perTaskLimit = if (tasks.size == 1) 2_400 else 600
    val complete = mutableSetOf<Task>()
    val text = StringBuilder("Tasks: ")
    tasks.forEachIndexed { index, task ->
      val id = task.receipt?.taskId ?: "unconfirmed"
      val state = task.state.replace('_', ' ')
      val result = task.result?.takeIf { task.terminal && it.isNotBlank() }
      val detail = when {
        !task.terminal && !task.progress.isNullOrBlank() -> " — live progress: ${task.progress}"
        result == null -> ""
        result.length <= perTaskLimit -> " — result: $result"
        else -> " — result (shortened; the full result is reported separately): ${result.take(perTaskLimit)}…"
      }
      if (index > 0) text.append("; ")
      text.append("$id is $state$detail")
      if (result != null && result.length <= perTaskLimit && text.length <= STATUS_TEXT_LIMIT) complete.add(task)
    }
    return StatusSummary(text.take(STATUS_TEXT_LIMIT).toString() + ". Report only these observed states, progress, and results." + earlier, complete)
  }

  /** Polls older tasks that still run beside the newest one; returns whether any still needs work. */
  private suspend fun observeBackground(s: Session): Boolean {
    var pending = false
    for (task in s.background.toList()) {
      if (!s.view.open || session !== s || s.command != null) return pending
      // A task that moved here before its delivery was verified keeps being reconciled read-only, exactly
      // as the session's own task is: it is never resent, and is followed by its task once accepted.
      if (!task.terminal && task.receipt?.accepted != true) {
        val receipt = try { reconcile(task) } catch (failure: GatewayException) { pending = true; continue }
        if (!s.view.open || session !== s || s.command != null) return pending
        if (!receipt.accepted) {
          unaccepted(task, receipt)
          if (!task.terminal) { pending = true; continue }
        }
      }
      val id = task.receipt?.taskId
      if (!task.terminal && id != null) {
        val status = try { delivery.task("live/task-read", task.request, id) } catch (failure: GatewayException) { pending = true; continue }
        applyTaskRead(task, status, background = true)
        noteProgress(s, task)
      }
      if (!task.terminal || task.unreported) pending = true
      else { s.background.remove(task); archive(s, task) }
    }
    publishTasks(s)
    maybeAnnounce(s)
    return pending
  }

  /**
   * Steers the running turn when it is known. Returns false for a task still queued without a turn,
   * which takes the correction path (replacement of a read-only query) instead.
   */
  private suspend fun steer(s: Session, command: Command, task: Task, taskId: String): Boolean {
    val status = delivery.task("live/task-read", task.request, taskId)
    if (!current(s, command)) return true
    if (status.optBoolean("needsUser") || status.optString("state") == "needs_user")
      throw GatewayException("LIVE_TASK_NEEDS_USER", "Review the pending request in chat")
    if (status.optBoolean("terminal")) {
      s.command = null
      commandReply(s, command, "unchanged", "The Agent task already finished (${status.optString("state")}). Report only its actual outcome; submit a new task if needed.")
      return true
    }
    val turn = (status.opt("turnId") as? String)?.takeIf(String::isNotBlank) ?: return false
    val text = command.inputs.joinToString("\n", transform = LiveInput::text)
    val permit = s.permit
    // A Live steer changes only the running turn: the gateway must not publish it as a new task, which
    // this Live Talk would neither track nor be able to prove it owns (CON519-M1).
    val async = command.args.optBoolean("async")
    val receipt = delivery.steer(task.request.threadId, turn, text, { permit.valid && command.permit.valid && !locked() }, sameTurn = true)
    if (!current(s, command)) return true
    s.command = null
    val state = receipt.optString("state").ifBlank { "deliveryUnknown" }
    if (task === s.task) showTask(s, task, task.state)
    // A revised async task: the running turn took the change, and its outcome now answers the new call.
    if (async && state == "accepted") {
      bindAsync(s, task, command)
      return true
    }
    if (state == "notSent" && receipt.optString("code") == "TURN_CHANGED") {
      commandReply(s, command, "unchanged", "The task's turn already ended, so the change was not applied. " +
        "Report its actual outcome; ask the user before starting a new task.", "TURN_CHANGED")
      return true
    }
    commandReply(s, command, state, when (state) {
      "accepted" -> "The running task received the change. It has not finished."
      "queued" -> "The task's turn had ended, so the change was queued as its next request."
      "notSent" -> "The change was not delivered (${receipt.optString("code")})."
      else -> "Delivery of the change is unverified. Do not repeat it."
    })
    return true
  }

  /**
   * Relays a spoken answer to the task's pending question. Only a choice among `phone/askUser`
   * options and the explicit cancellation of a `phone/confirmAction` can be given by voice; any other
   * confirmation, approval or secret answer must be given on screen.
   */
  private suspend fun confirm(s: Session, command: Command, task: Task) {
    val request = delivery.pendingRequest(task.request.threadId, task.turnId)
    if (!current(s, command)) return
    val permit = s.permit
    // The command stays owned until the answer has gone through: a lock in between makes
    // delivery.answer throw, and ensureWork then still replies UNLOCK_REQUIRED for this command.
    LiveVoiceAnswer.confirmStep(request?.optString("method")?.ifEmpty { null }, request?.optString("key"),
      request?.optJSONObject("params")?.optJSONObject("arguments") ?: JSONObject(), command.args.opt("optionIndex") as? Int,
      command.inputs.joinToString(" ", transform = LiveInput::text),
      answer = { key, response -> delivery.answer(task.request.threadId, key, response) { permit.valid && command.permit.valid && !locked() } },
      settle = { state, message ->
        if (s.command === command) s.command = null
        if (current(s, command)) commandReply(s, command, state, message)
      })
  }

  private fun maybeAnnounce(s: Session) {
    val engine = s.engineId ?: return
    if (session !== s || !s.connected || s.view.muted || s.view.speech || s.awaitingResponse || s.view.playback == "speaking" ||
      s.command != null || s.announcement != null || robotBusy(s)) return
    // The session's own task first; then a background task's outcome, each announced once.
    val locked = locked()
    if (s.view.lockScreenMode != locked) update(s) { it.copy(lockScreenMode = locked) }
    // Do Not Disturb or full silent mode only suppresses unsolicited wake-ups while locked in cold
    // standby. An unlocked Live Talk conversation (including vibrate mode and hot standby) always
    // speaks completion reports for tasks the user delegated.
    if (s.view.standby == "cold_standby" && locked && quietMode()) return
    fun due(task: Task) = task.unreported && task.statusOfferKey != task.outcomeKey && (!locked || task.lockedNoticeKey != task.outcomeKey)
    // A background task is announced when it finishes or asks the user something; its ordinary steps stay silent context.
    val task = s.task?.takeIf { due(it) }
      ?: s.background.firstOrNull { (it.terminal || it.state == "needs_user") && due(it) } ?: return
    // While locked only a notice without the task's content is spoken; the result follows after unlock.
    val result = if (locked) (if (task.state == "needs_user") LOCKED_QUESTION_NOTICE else LOCKED_NOTICE) else task.result ?: return
    if (asyncReply(s, task, result, private = !locked)) return
    val offerId = UUID.randomUUID().toString()
    val ipcId = send(s, "audio.live.result", JSONObject().put("sessionId", engine).put("offerId", offerId)
      .put("afterInput", s.afterInput).put("text", result)) ?: return
    s.announcement = Announcement(offerId, ipcId, task, task.outcomeKey, private = !locked)
  }

  private fun quietMode(): Boolean {
    val notifications = context.getSystemService(android.app.NotificationManager::class.java)
    val audio = context.getSystemService(android.media.AudioManager::class.java)
    return notifications?.currentInterruptionFilter.let { it != null && it != android.app.NotificationManager.INTERRUPTION_FILTER_ALL } ||
      audio?.ringerMode == android.media.AudioManager.RINGER_MODE_SILENT
  }

  /** Locked or screen off, as the system reports it; the delegation gate and announcements follow it. */
  private fun locked(): Boolean = !org.agentos.agent.home.ScreenState.usable(context)

  /**
   * `hot` or `cold` enters that standby now; `wake` returns to the conversation. [callId] is the model's
   * tool call it answers. Returning only means the request was queued for the engine: the state actually
   * reached is [LiveTalkSnapshot.standby], and a refusal arrives as [LiveTalkSnapshot.standbyReason].
   * An Agent request that cannot apply as things stand fails at once: `hot` from cold standby needs
   * `wake` first (`WAKE_REQUIRED`), and `hot`/`cold` wait for the connection (`LIVE_CONNECTING`).
   */
  fun setStandby(mode: String, callId: String? = null) {
    require(mode in setOf("hot", "cold", "wake"))
    val s = session ?: return
    val engine = s.engineId ?: throw AssistantException("LIVE_CONNECTING", "Wait for Live Talk to connect")
    if (!capabilities(s).standby) throw AssistantException("UNSUPPORTED_PROFILE", "The selected Live Talk provider does not support standby")
    if (s.view.muted) throw AssistantException("MIC_MUTED", "Resume the microphone first")
    if (callId == null && mode != "wake") {
      val reached = s.view.standby == if (mode == "hot") "hot_standby" else "cold_standby"
      if (mode == "hot" && s.view.standby == "cold_standby") throw AssistantException("WAKE_REQUIRED", "Live Talk is in cold standby; wake it first")
      if (!reached && s.view.standby != "cold_standby" && (!s.connected || s.view.connection.phase != "connected"))
        throw AssistantException("LIVE_CONNECTING", "Wait for Live Talk to connect")
    }
    if (callId == null) update(s) { it.copy(standbyReason = null) }
    val id = send(s, "audio.live.standby", JSONObject().put("sessionId", engine).put("mode", mode).apply { callId?.let { put("callId", it) } })
      ?: throw AssistantException("ENGINE_UNAVAILABLE", "Taku Audio is unavailable")
    if (callId != null) s.standbyCalls[id] = callId to s.link else s.standbyRequests.add(id)
  }

  /**
   * Emergency stop: asks the Audio Engine to send the robot's stop now, ahead of anything queued. It
   * goes straight to the engine, never through the task queue, and is valid while muted, locked,
   * handing off, reconnecting or in standby. [reason] is a short lowercase word for the engine's log
   * (`user`, `live_closed`, `app_background`, `locked`). With [onlyActive] nothing is sent outside
   * robot mode. Returns whether the request left; false when this conversation has no engine session,
   * where the engine has already stopped the robot with the session. This is the lifecycle stop (close,
   * background, lock); the GUI's and the Agent's stop is [stopRobot], which reports the outcome.
   */
  fun robotStop(reason: String = "user", onlyActive: Boolean = false): Boolean {
    require(ROBOT_WORD.matches(reason))
    val s = session?.takeIf { it.view.open } ?: return false
    if (onlyActive && !robotActive(s)) return false
    return sendRobotStop(s, reason, null)
  }

  private fun sendRobotStop(s: Session, reason: String, waiter: kotlinx.coroutines.CompletableDeferred<String?>?): Boolean {
    val engine = s.engineId ?: return false
    val client = s.client ?: return false
    return try {
      s.robotStops[client.call("audio.live.robot", JSONObject().put("sessionId", engine).put("action", "stop").put("reason", reason))] = waiter
      true
    } catch (_: Exception) { false }
  }

  /**
   * The emergency stop of the GUI's E-Stop button and the Agent's `assistant/live-robot-stop`. It is
   * never refused for bookkeeping: [sessionId] may be null, stale or name no conversation at all.
   * The conversation's engine session carries the stop when [sessionId] is null or names it; when
   * there is none, it is another one, or the engine refuses or does not answer in time, Taku Audio's
   * own `robot stop` is asked ([robotFallback]). Returns how the stop got through; throws the real
   * code (`ROBOT_UNREACHABLE`, `ROBOT_DISABLED`, ..., `ENGINE_UNAVAILABLE` when Taku Audio did not
   * answer) when it did not, and keeps that code as the snapshot's `robotStopError`.
   */
  suspend fun stopRobot(sessionId: String? = null): LiveRobotStop {
    val s = session?.takeIf { it.view.open && (sessionId == null || it.view.sessionId == sessionId) }
    val waiter = kotlinx.coroutines.CompletableDeferred<String?>()
    if (s != null && sendRobotStop(s, "user", waiter)) {
      val refusal = kotlinx.coroutines.withTimeoutOrNull(ROBOT_STOP_REPLY_MS) { waiter.await() }
      if (waiter.isCompleted && refusal == null) {
        noteRobotStop(null)
        return LiveRobotStop("session")
      }
    }
    val envelope = try { robotFallback() } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
    if (envelope?.optBoolean("ok") == true) {
      noteRobotStop(null)
      return LiveRobotStop("provider", envelope.optJSONObject("result")?.optJSONObject("state"))
    }
    val code = envelope?.optString("code").orEmpty().take(64).ifBlank { "ENGINE_UNAVAILABLE" }
    noteRobotStop(code)
    throw AssistantException(code, envelope?.optString("message").orEmpty().take(200).ifBlank { "The emergency stop did not get through ($code)" })
  }

  /** Keeps (or clears with null) the failed emergency stop on whatever conversation is open now. */
  private fun noteRobotStop(code: String?) {
    val s = session?.takeIf { it.view.open } ?: return
    if (s.view.robotStopError != code) update(s) { it.copy(robotStopError = code) }
  }


  /** Answers [command]'s provider call, on the connection it came from only. */
  private fun commandReply(s: Session, command: Command, state: String, message: String, code: String? = null): String? =
    toolReply(s, command.callId, state, message, code, link = command.link)

  /**
   * Sends a provider call's result. [link] is the provider connection the call arrived on: once that
   * connection is retired (see [retireLink]) the call is gone and nothing is sent for it.
   */
  private fun toolReply(s: Session, callId: String, state: String, message: String, code: String? = null, page: JSONObject? = null,
    link: Long? = null): String? {
    val engine = s.engineId ?: return null
    if (!s.connected || s.view.muted || link != null && link != s.link || callId in s.endedCalls) return null
    val result = JSONObject().put("state", state).put("message", message).apply { code?.let { put("code", it) }; page?.let { put("page", it) } }
    return send(s, "audio.live.tool", JSONObject().put("sessionId", engine).put("callId", callId).put("result", result.toString()))
  }

  private fun explicitCancel(text: String): Boolean = LiveVoiceAnswer.explicitCancel(text)

  companion object {
    val VIDEO_SOURCES = setOf("none", "screen", "camera")
    /** Robot states and stop reasons on the wire: one short lowercase word. */
    private val ROBOT_WORD = Regex("[a-z_]{1,32}")
    /** How long the engine open waits for the Taku Audio settings read (robot mode) before using the default video. */
    private const val ROBOT_PROBE_MS = 1_500L
    /** How long an emergency stop waits for the engine session's answer before Taku Audio's own stop is asked. */
    private const val ROBOT_STOP_REPLY_MS = 1_500L
    /** A reported motion holds announcements at most this long: the provider waits 120 s for a tool call. */
    private const val ROBOT_HOLD_MS = 120_000L
    /** Connection phases during which an engine-side reconnect is still in progress. */
    private val ENGINE_RECONNECT_PHASES = setOf("connecting", "handshaking", "reconnecting")
    const val DISCLOSURE = "Live Talk sends microphone audio, conversation context, and task details for spoken replies to the provider selected in Taku Audio (MOSS-Live, Grok Voice via fal, or Google Gemini Live)."
    private const val RESPONSE_GRACE_MS = 8_000L
    /** A polite stop lets its receipt reach the model before Live Talk closes; never longer. */
    private const val STOP_GRACE_MS = 300L
    /** A model pause lets its receipt reach the model before the microphone pauses. */
    private const val MUTE_GRACE_MS = 250L
    private val COMMANDS = setOf("submit", "correct", "steer", "cancel", "confirm")
    /** Tasks one Live Talk session tracks at once, including the newest. */
    const val MAX_TASKS = 8
    /** Finished, reported tasks a session keeps for `status`. */
    const val MAX_COMPLETED = 20
    /** Characters per silent context note; the Audio Engine accepts up to 4,000. */
    private const val CONTEXT_CHUNK = 3_000
    /** All Live Talk may say about a finished task while the phone is locked. */
    const val UNLOCK_MESSAGE = "This action requires unlocking the phone. Ask the user to unlock it; then repeat the request."
    const val LOCKED_NOTICE = "A background task has finished. Unlock your phone to see the details."
    const val LOCKED_QUESTION_NOTICE = "A task needs your input. Unlock your phone to answer it."
    private const val PROGRESS_NOTE_INTERVAL_MS = 2_000L
    private const val STATUS_REFRESH_TIMEOUT_MS = 2_500L
    /** Characters of task states and results one `status` reply carries. */
    private const val STATUS_TEXT_LIMIT = 3_600
    private const val SNAPSHOT_TIMEOUT_MS = 2_500L
    private const val MAX_AUTO_RECONNECT = 3
    /** How long a prewarmed engine connection waits to be adopted before it is closed. */
    private const val SPARE_IDLE_MS = 15_000L
    /**
     * How long after a MOSS-Live async call arrived its task's outcome may still answer it. The provider
     * waits 120 s; the margin keeps a late answer from racing its timeout.
     */
    private const val ASYNC_REPLY_MS = 110_000L
    /** Ended calls of one connection remembered at most; the engine tracks no more than 64 open calls. */
    private const val MAX_ENDED_CALLS = 64
    /** How long a `status` reply's results wait for the provider's confirmation before they are announced anyway. */
    private const val STATUS_CONFIRM_MS = 10_000L
    /** A connection that stays up this long restores the conversation's automatic reconnect budget. */
    private const val STABLE_CONNECTION_MS = 60_000L
    /** Typed text Live Talk accepts; the Audio Engine's `audio.live.text` limit. */
    const val MAX_LIVE_TEXT = 12_000
    private const val TEXT_REPLY_TIMEOUT_MS = 5_000L
    private val AUTO_RETRY_ERRORS = setOf("NETWORK_FAILED", "PROVIDER_DISCONNECTED", "SESSION_EXPIRED", "CONNECT_TIMEOUT")
    private val CONNECTION_ERRORS = setOf("NETWORK_FAILED", "ENGINE_UNAVAILABLE", "QUEUE_BACKLOG", "CONNECT_TIMEOUT", "PROVIDER_DISCONNECTED", "SESSION_EXPIRED")
    private val RETRYABLE_REPLACEMENT = setOf("LIVE_TASK_STARTING", "GATEWAY_UNAVAILABLE", "RUNTIME_UNAVAILABLE")
  }
}

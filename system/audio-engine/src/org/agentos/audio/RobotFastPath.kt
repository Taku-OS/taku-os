// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/** Robot mode of one Live Talk session: the gateway, the camera frame rate and how its work is run. */
internal class RobotMode(val link: RobotLink, val fps: Int, val runner: RobotFastPath.Runner = RobotFastPath.Threads)

/**
 * Runs MOSS-Live's `robot_*` tool calls against the robot gateway, inside the engine process and off
 * the driver's worker thread, and keeps the robot safe around them: a heartbeat while the Live
 * connection is up (the robot's own 2.5 s watchdog covers a phone that goes away), an immediate stop
 * whenever the session can no longer see or hear, and a stop generation that keeps a command issued
 * before a stop from starting after it. Results and state changes return to the driver as [Signal]s
 * through [post]; the driver's worker sends them on.
 */
internal class RobotFastPath(private val mode: RobotMode, private val post: (Signal) -> Unit) : RobotRemote.Session {
    /** How the blocking gateway calls are run; host tests run them inline. */
    interface Runner {
        fun stop(block: () -> Unit)
        fun task(block: () -> Unit)
        /** Calls [beat] every [intervalMs] until it returns false. */
        fun heartbeat(intervalMs: Long, beat: () -> Boolean)
        fun pause(ms: Long)
    }
    object Threads : Runner {
        private fun daemon(name: String, block: () -> Unit) { Thread(block, name).apply { isDaemon = true }.start() }
        // One thread per stop: a stop never queues behind a heartbeat, a long-poll or another stop.
        override fun stop(block: () -> Unit) = daemon("audio-robot-stop", block)
        override fun task(block: () -> Unit) = daemon("audio-robot-task", block)
        override fun heartbeat(intervalMs: Long, beat: () -> Boolean) = daemon("audio-robot-heartbeat") {
            while(true) {
                val began = System.nanoTime()
                if(!beat()) break
                try { Thread.sleep((intervalMs - (System.nanoTime() - began) / 1_000_000).coerceAtLeast(1L)) } catch(_: InterruptedException) { break }
            }
        }
        override fun pause(ms: Long) { try { Thread.sleep(ms) } catch(_: InterruptedException) { } }
    }

    sealed interface Signal {
        class State(val event: LiveAudioEvent.Robot) : Signal
        /** The answer to [callId], owned by connection [generation]. [reply] asks the model to continue once the provider holds it. */
        class Output(val generation: Long, val callId: String, val result: MossRobotProtocol.Result, val reply: Boolean = true) : Signal
    }

    private class Call(val generation: Long, val id: String, val tool: String, val stopGeneration: Long) {
        /** The provider stopped waiting; its answer is not sent. */
        @Volatile var cancelled = false
        /** A newer task call replaced this one. */
        @Volatile var superseded = false
    }

    private val link = mode.link
    private val runner = mode.runner
    val fps: Int get() = mode.fps
    private val lock = Any()
    /** Bumped by every stop. A call accepted before a stop never starts a motion after it. */
    private val stopGeneration = AtomicLong()
    private val calls = LinkedHashMap<String, Call>()
    private var current: Call? = null
    /** `robot_stop` calls already acted on; `response.done` repeats them. */
    private val stopCalls = LinkedHashSet<String>()
    private var linked = false
    private var beat = 0L
    private var closed = false
    private var linkCode = ""
    private var lastState: JSONObject? = null
    private var epoch: Long? = null
    private var epochAt = 0L
    private var held = false
    private var graceUntil = 0L
    private var voiceStopAt = 0L
    private var published: LiveAudioEvent.Robot? = null
    /** Worker thread only. */
    private val guard = RobotStallGuard()

    // --- Lifecycle (driver worker, except where noted) ---

    /** The Live connection is ready: heartbeats start, so the robot's watchdog is armed from here on. */
    fun connected() {
        val id = synchronized(lock) {
            if(closed || linked) return
            linked = true
            ++beat
        }
        // Registered once the session really runs, so a session that never connected is never asked.
        RobotRemote.session = this
        publish()
        runner.heartbeat(HEARTBEAT_MS) { heartbeat(id) }
    }

    /** One heartbeat; false ends the loop. Also callable by host tests. */
    fun heartbeat(id: Long = synchronized(lock) { beat }): Boolean {
        if(!synchronized(lock) { linked && !closed && id == beat }) return false
        val reply = link.heartbeat()
        // A reply that lands after the link went down is stale: the stop that followed it decides the state.
        if(!synchronized(lock) { linked && !closed && id == beat }) return false
        absorb(reply)
        return true
    }

    /**
     * The session can no longer supervise the robot (connection lost, cold standby, mute, lock, close):
     * stop it now and end the heartbeat, leaving the robot's watchdog as the backstop. Any thread.
     */
    fun disconnected(reason: String) {
        synchronized(lock) { linked = false; drop() }
        stop(reason)
    }

    /** Ends robot mode for this session with a last stop. Any thread; idempotent. */
    fun shutdown(reason: String) {
        // Closed before the stop is sent, so no call accepted from here on can start a motion after it.
        synchronized(lock) {
            if(closed) return
            closed = true; linked = false; drop()
        }
        stopGeneration.incrementAndGet()
        runner.stop {
            val reply = runCatching { link.stop() }.getOrElse { RobotReply(RobotCodes.UNREACHABLE, error = it.javaClass.simpleName) }
            Log.i("AudioLive", "robot stop reason=$reason code=${reply.code.ifEmpty { "ok" }} final=true")
            if(RobotRemote.session === this) RobotRemote.session = null
            runCatching { link.close() }
        }
    }

    override fun revoke(reason: String) = shutdown(reason)

    /** Forgets the calls of a connection that is gone; their workers stop waiting and answer nobody. */
    private fun drop() {
        for(call in calls.values) call.cancelled = true
        calls.clear(); current = null
    }

    // --- Stop ---

    /** Sends the stop on its own thread and returns at once. Any thread. */
    fun stop(reason: String, done: ((RobotReply) -> Unit)? = null) {
        if(synchronized(lock) { closed }) { done?.invoke(RobotReply(RobotCodes.DISABLED)); return }
        stopGeneration.incrementAndGet()
        runner.stop { val reply = stopNow(reason, counted = true); done?.invoke(reply) }
    }

    /** Sends the stop on the calling thread and returns the gateway's real answer. */
    override fun stopNow(reason: String): RobotReply = stopNow(reason, counted = false)

    private fun stopNow(reason: String, counted: Boolean): RobotReply {
        if(!counted) stopGeneration.incrementAndGet()
        val reply = runCatching { link.stop() }.getOrElse { RobotReply(RobotCodes.UNREACHABLE, error = it.javaClass.simpleName) }
        Log.i("AudioLive", "robot stop reason=$reason code=${reply.code.ifEmpty { "ok" }}")
        absorb(reply, stopped = true)
        return reply
    }

    /**
     * Called on the socket thread with every provider text frame, before it is queued for the worker:
     * a `robot_stop` call stops the robot right here, ahead of whatever the worker still has to do.
     */
    fun peek(generation: Long, frame: String) {
        if(!frame.contains(MossRobotProtocol.STOP)) return
        val event = runCatching { MossWireProtocol.parse(frame) }.getOrNull() ?: return
        val found = when(event) {
            is MossWireProtocol.Event.ToolCall -> listOf(event)
            is MossWireProtocol.Event.ToolCalls -> event.calls
            else -> emptyList()
        }
        for(call in found) if(call.name == MossRobotProtocol.STOP && call.callId.isNotBlank() && call.callId.length <= 256) stopCall(generation, call.callId)
    }

    /** Acts on `robot_stop` call [callId] once, whoever sees it first, and answers it with the real outcome. */
    private fun stopCall(generation: Long, callId: String) {
        val fresh = synchronized(lock) {
            stopCalls.add(callId).also { if(stopCalls.size > STOP_CALLS_MAX) stopCalls.remove(stopCalls.first()) }
        }
        if(!fresh) return
        stop("tool") { reply ->
            val result = if(reply.ok) MossRobotProtocol.done(MossRobotProtocol.STOP, reply.state, JSONObject().put("action", "stop"))
                else MossRobotProtocol.failure(MossRobotProtocol.STOP, reply.code, reply.error)
            post(Signal.Output(generation, callId, result))
        }
    }

    // --- Tool calls (driver worker) ---

    /** A `robot_*` call from the model on connection [generation]. Never blocks: the work runs on [runner]. */
    fun toolCall(generation: Long, callId: String, name: String, arguments: String) {
        guard.toolCalled(stop = name == MossRobotProtocol.STOP)
        if(name == MossRobotProtocol.STOP) { stopCall(generation, callId); return }
        fun refuse(code: String, error: String) = post(Signal.Output(generation, callId, MossRobotProtocol.failure(name, code, error)))
        if(name !in MossRobotProtocol.TOOLS) { refuse(RobotCodes.REJECTED, "unknown_tool"); return }
        val args = runCatching { JSONObject(arguments.ifBlank { "{}" }) }.getOrNull() ?: run { refuse(RobotCodes.REJECTED, "invalid_json"); return }
        val call = Call(generation, callId, name, stopGeneration.get())
        if(synchronized(lock) { closed }) { refuse(RobotCodes.DISABLED, ""); return }
        val accepted = synchronized(lock) {
            if(closed || calls.size >= PENDING_MAX) false else {
                if(name in MossRobotProtocol.TASK_TOOLS) { current?.superseded = true; current = call; held = false }
                calls[callId] = call
                true
            }
        }
        if(!accepted) { refuse(RobotCodes.REJECTED, "too_many_pending_robot_calls"); return }
        publish()
        runner.task {
            val result = try { execute(call, args) } catch(error: Exception) { Answer(MossRobotProtocol.failure(name, RobotCodes.UNREACHABLE, error.javaClass.simpleName)) }
            finish(call, result)
        }
    }

    /** The provider stopped waiting for [callId]. True when it was a robot call; cancelling the running motion stops the robot. */
    fun cancel(callId: String): Boolean {
        val running = synchronized(lock) {
            val call = calls[callId] ?: return stopCalls.contains(callId)
            call.cancelled = true
            call === current
        }
        if(running) stop("provider_cancel")
        return true
    }

    private class Answer(val result: MossRobotProtocol.Result, val reply: Boolean = true)

    private fun execute(call: Call, args: JSONObject): Answer {
        val tool = call.tool
        fun failed(reply: RobotReply) = Answer(MossRobotProtocol.failure(tool, reply.code, reply.error, reply.state ?: synchronized(lock) { lastState }))
        if(tool == MossRobotProtocol.GESTURE) {
            val reply = link.gesture(pick(args, "gesture", "duration_s")).also(::absorb)
            return if(reply.ok) Answer(MossRobotProtocol.done(tool, reply.state, JSONObject().put("gesture", reply.body.optString("gesture")))) else failed(reply)
        }
        // Read the epoch first, then check for a stop: whichever way a stop interleaves, either this
        // check sees it or the gateway refuses the stale epoch.
        val expected = synchronized(lock) { epoch?.takeIf { SystemClock.elapsedRealtime() - epochAt <= EPOCH_FRESH_MS } } ?: run {
            val reply = link.state().also(::absorb)
            if(!reply.ok) return failed(reply)
            (reply.state?.opt("stop_epoch") as? Number)?.toLong() ?: return Answer(MossRobotProtocol.failure(tool, RobotCodes.UNREACHABLE, "invalid_response"))
        }
        if(call.stopGeneration != stopGeneration.get() || call.cancelled) return Answer(MossRobotProtocol.failure(tool, RobotCodes.STOPPED, "stopped_before_start"))
        val started = when(tool) {
            MossRobotProtocol.EXECUTE_MOTION -> link.executeMotion(pick(args, "intent", "instruction", "distance_cm", "angle_deg", "direction", "speed"), expected)
            MossRobotProtocol.RECOVER -> link.recover(expected)
            else -> link.playMotion(pick(args, "motion_name", "loop"), expected)
        }.also(::absorb)
        if(!started.ok) return failed(started)
        val taskId = started.body.optString("task_id")
        if(taskId.isEmpty()) return Answer(MossRobotProtocol.failure(tool, RobotCodes.UNREACHABLE, "invalid_response"))
        if(tool == MossRobotProtocol.PLAY_MOTION && args.opt("loop") == true) {
            // A looping routine never finishes by itself; the model is told so instead of waiting for it.
            val result = MossRobotProtocol.done(tool, synchronized(lock) { lastState }, JSONObject().put("started", true).put("looping", true))
            result.output.put("next", "MOZI keeps repeating this routine until you call ${MossRobotProtocol.STOP}.")
            return Answer(result)
        }
        val waited = link.awaitTask(taskId, TASK_BUDGET_MS) { call.cancelled || synchronized(lock) { closed } }.also(::absorb)
        if(!waited.ok) return failed(waited)
        val task = waited.body.optJSONObject("task")
        if(task == null || task.optString("status") != "done") {
            return Answer(MossRobotProtocol.Result(JSONObject().put("ok", false).put("tool", tool).put("status", "running").put("motion_finished", false)
                .put("next", "MOZI is still executing this command. Call ${MossRobotProtocol.STOP} if it should stop; otherwise wait and watch the camera.")))
        }
        if(task.optString("outcome") == "preempted") {
            // Replaced by a stop: that is a stop. Replaced by the model's own newer command: nothing to report.
            if(call.stopGeneration != stopGeneration.get()) return Answer(MossRobotProtocol.failure(tool, RobotCodes.STOPPED, "preempted", task.optJSONObject("state")))
            return Answer(MossRobotProtocol.Result(JSONObject().put("ok", false).put("tool", tool).put("outcome", "preempted")
                .put("next", "Replaced by your newer robot command; nothing more to do for this call.")), reply = false)
        }
        val result = MossRobotProtocol.taskResult(tool, task)
        // Let a few frames of the robot standing still reach the model before it decides the next step.
        if(result.follow != MossRobotProtocol.Follow.None) runner.pause(SETTLE_MS)
        return Answer(result)
    }

    private fun pick(args: JSONObject, vararg keys: String) = JSONObject().apply { for(key in keys) if(args.has(key) && !args.isNull(key)) put(key, args.get(key)) }

    private fun finish(call: Call, answer: Answer) {
        val owned = synchronized(lock) {
            graceUntil = SystemClock.elapsedRealtime() + GRACE_MS
            if(current === call) current = null
            calls.remove(call.id) === call
        }
        publish()
        // A call dropped with its connection, or one the provider gave up on, has nobody to answer.
        if(owned && !call.cancelled) post(Signal.Output(call.generation, call.id, answer.result, answer.reply && !call.superseded))
    }

    // --- What the driver's worker reports ---

    /** The provider holds the answer [output] and the model was asked to go on: watch that it does. */
    fun delivered(output: Signal.Output, now: Long) {
        synchronized(lock) { graceUntil = now + GRACE_MS }
        guard.arm(output.result.follow, stopGeneration.get(), now)
    }

    /**
     * The user's words so far in this turn. While the robot moves, a stop command stops it here, at
     * once, without waiting for the model. Any new input also ends the stall guard's episode.
     */
    fun heard(text: String, now: Long) {
        if(text.isBlank()) return
        guard.userInput()
        val moving = synchronized(lock) { current != null || lastState?.let { it.optBoolean("is_moving") || it.optJSONObject("active_task") != null } == true }
        if(!moving || !MossRobotProtocol.isActiveStopCommand(text)) return
        // Partial transcripts repeat the same words; one stop per utterance is enough.
        if(synchronized(lock) { (voiceStopAt != 0L && now - voiceStopAt < VOICE_STOP_REPEAT_MS).also { if(!it) voiceStopAt = now } }) return
        stop("voice")
    }

    fun replyStarted() = guard.replyStarted()
    fun replyEnded(text: String, now: Long) = guard.replyEnded(text, now)

    /** The reminder to send to the model now, or null (see [RobotStallGuard]). [speaking]: the user or a reply is audible. */
    fun nudge(now: Long, speaking: Boolean): String? {
        if(!guard.armed) return null
        val (moving, fallen) = synchronized(lock) {
            (calls.isNotEmpty() || lastState?.optBoolean("is_moving") == true) to MossRobotProtocol.fallen(lastState)
        }
        return guard.due(now, stopGeneration.get(), speaking, moving, fallen)
    }

    /** A robot command is running or just finished: Live Talk must not go to standby under it. */
    fun busy(now: Long): Boolean = synchronized(lock) { calls.isNotEmpty() || now < graceUntil }

    /** A motion is running right now. */
    fun moving(): Boolean = synchronized(lock) { current != null }

    override fun status(): LiveAudioEvent.Robot = synchronized(lock) { published } ?: LiveAudioEvent.Robot("connecting")

    // --- State ---

    private fun absorb(reply: RobotReply) = absorb(reply, stopped = false)

    private fun absorb(reply: RobotReply, stopped: Boolean) {
        synchronized(lock) {
            linkCode = reply.code.takeIf { it == RobotCodes.UNREACHABLE || it == RobotCodes.UNAUTHORIZED }.orEmpty()
            if(stopped && reply.ok) held = true
            // The gateway's counter restarts with the gateway: never trust an epoch across an outage.
            if(reply.code == RobotCodes.UNREACHABLE) epoch = null
            reply.state?.let { lastState = it }
            val seen = ((reply.state?.opt("stop_epoch") ?: reply.body.opt("stop_epoch")) as? Number)?.toLong()
            if(seen != null && (reply.code == RobotCodes.STOPPED || epoch.let { it == null || seen >= it })) { epoch = seen; epochAt = SystemClock.elapsedRealtime() }
        }
        publish()
    }

    /** Publishes the link state when it changed. */
    private fun publish() {
        val event = synchronized(lock) {
            if(closed) return
            val (state, reason) = RobotStatus.of(linkCode, lastState, current != null, held)
            LiveAudioEvent.Robot(state, reason, current?.tool.orEmpty()).takeIf { it != published }?.also { published = it }
        } ?: return
        Log.i("AudioLive", "robot state=${event.state} reason=${event.reason.ifEmpty { "none" }} motion=${event.motion.ifEmpty { "none" }}")
        post(Signal.State(event))
    }

    companion object {
        const val HEARTBEAT_MS = 800L
        /** A cached `stop_epoch` older than this is read again before a command (two missed heartbeats). */
        const val EPOCH_FRESH_MS = 1_600L
        /** After a result the model may chain the next step; standby waits this long. */
        const val GRACE_MS = 20_000L
        /** Shorter than the provider's 120 s wait for an async tool, so the call is always answered. */
        const val TASK_BUDGET_MS = 100_000L
        const val SETTLE_MS = 400L
        const val PENDING_MAX = 8
        const val STOP_CALLS_MAX = 64
        const val VOICE_STOP_REPEAT_MS = 1_500L

        /** The answer for a robot call while robot mode is off. */
        fun disabled(tool: String): JSONObject = MossRobotProtocol.failure(tool, RobotCodes.DISABLED).output
    }
}

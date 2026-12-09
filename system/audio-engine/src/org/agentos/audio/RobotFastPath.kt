// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/**
 * Robot mode of one Live Talk session: the gateway, the camera frame rate, how its work is run, and
 * [key], the address and token it was opened with ([AudioRobotSettings.sessionKey]).
 */
internal class RobotMode(val link: RobotLink, val fps: Int, val runner: RobotFastPath.Runner = RobotFastPath.Threads, val key: String = "")

/**
 * Runs MOSS-Live's `robot_*` tool calls against the robot gateway, inside the engine process and off
 * the driver's worker thread, and keeps the robot safe around them: a heartbeat while the Live
 * connection is up (the robot's own 2.5 s watchdog covers a phone that goes away), an immediate stop
 * whenever the session can no longer see or hear, and a stop generation that keeps a command issued
 * before a stop from starting after it. Results and state changes return to the driver as [Signal]s
 * through [post]; the driver's worker sends them on.
 *
 * Commands reach the gateway in the order the model issued them, one at a time ([submitOrder]): a
 * command replaced by a newer one before it was sent is never sent. Following a started task to its
 * end runs beside that, and a stop never waits for any of it.
 *
 * Only the task the gateway accepted last speaks for the robot ([running]). What comes back late for
 * a task a newer one has replaced there (its poll failing, its last state, its result) ends that call
 * and nothing else: it does not stop the robot, change the published link state or arm the reminder.
 * That task has the robot until the gateway accepts another one or a stop is confirmed, whatever
 * became of the calls made since: a newer command the gateway refused leaves it running. So a task
 * that can no longer be followed, or that the provider cancelled, is stopped by one rule ([release]),
 * and the robot counts as moving while that task is followed ([active]).
 *
 * A stop is repeated until the gateway acknowledges it ([RobotStop]); from the moment one is issued
 * no heartbeat is sent until then, so a stop that cannot get through ends in the robot's watchdog
 * instead of being outlived by heartbeats. A stop the user made (GUI, Agent, voice, locking the
 * phone) also latches: every robot command is refused until the user says or types something new.
 *
 * [supervised] tells whether the driver's worker is still running its loop; without it nobody
 * hears a stop word or sees a lost picture, so the heartbeat pauses and the watchdog takes over.
 */
internal class RobotFastPath(private val mode: RobotMode, private val supervised: () -> Boolean = { true },
    private val post: (Signal) -> Unit) : RobotRemote.Session {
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
        /**
         * The answer to [callId], owned by connection [generation]. [reply] asks the model to continue
         * once the provider holds it. [stopGeneration] is the stop generation the call ran under, or
         * null for an answer no stop can outdate; see [settle].
         */
        class Output(val generation: Long, val callId: String, val result: MossRobotProtocol.Result, val reply: Boolean = true,
            val stopGeneration: Long? = null) : Signal
        /** Silent context for the model (not a turn): sent on the current connection, or the next one. */
        class Note(val text: String) : Signal
    }

    private class Call(val generation: Long, val id: String, val tool: String, val stopGeneration: Long) {
        /** The provider stopped waiting; its answer is not sent. */
        @Volatile var cancelled = false
        /** A newer task call replaced this one. */
        @Volatile var superseded = false
        /** Sending it has ended: the gateway accepted or refused it, or it was never sent. Guarded by [lock]. */
        var submitted = false
    }

    private val link = mode.link
    private val runner = mode.runner
    val fps: Int get() = mode.fps
    override val key: String get() = mode.key
    private val lock = Any()
    /** Bumped by every stop. A call accepted before a stop never starts a motion after it. */
    private val stopGeneration = AtomicLong()
    private val calls = LinkedHashMap<String, Call>()
    private var current: Call? = null
    /**
     * The task call the gateway accepted last: its task is the one the robot runs, or ran last. A task
     * replaced at the gateway is no longer this, and its late poll answers are not the robot's any more.
     */
    private var running: Call? = null
    /**
     * [running] is to end (its poll failed, or the provider cancelled it) while a newer task command
     * was accepted here and not sent yet. That command replaces the task at the gateway; if it turns
     * out not to, [next] stops the robot.
     */
    private var unfollowed: Call? = null
    /**
     * Accepted calls still to be sent, oldest first, each with its arguments. Every [Runner.task] takes
     * the head while it holds [submitOrder], so whichever thread the runner starts first sends the
     * oldest call: the gateway sees them in the model's order however the threads are scheduled.
     */
    private val unsent = ArrayDeque<Pair<Call, JSONObject>>()
    /** Held from taking a call off [unsent] until the gateway accepted or refused it. Never held by a stop or a heartbeat. */
    private val submitOrder = Any()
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
    /** Stops issued and the newest one the gateway acknowledged; while they differ no heartbeat is sent. */
    private var stopIssued = 0L
    private var stopAcked = 0L
    private var stopsInFlight = 0
    /** Why the last try of an unacknowledged stop failed, or "". */
    private var stopCode = ""
    /** The user stopped the robot and has not said anything new since: robot commands are refused. */
    private var latched = false
    /** Counts the user's utterances; [inUtterance] while one has begun and its final text is still to come. */
    private var utterance = 0L
    private var inUtterance = false
    /** The utterance under way when the latch closed: it began before the stop, so its final text does not open the latch. */
    private var latchedIn = -1L
    /** The stop generation at the moment a call's frame arrived on the socket thread, by call id. */
    private val seen = LinkedHashMap<String, Long>()
    private var prepared = false
    private var unsupervised = false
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

    private fun beating(id: Long) = synchronized(lock) { linked && !closed && id == beat }

    /** One heartbeat; false ends the loop. Also callable by host tests. */
    fun heartbeat(id: Long = synchronized(lock) { beat }): Boolean {
        if(!beating(id)) return false
        val (pending, flying) = synchronized(lock) { (stopAcked < stopIssued) to (stopsInFlight > 0) }
        if(pending) {
            // A stop is out and unconfirmed: a heartbeat now would keep a robot alive that was told to stop.
            // Once the stop's own tries are spent, this tick repeats it instead, until the gateway confirms.
            if(!flying) send("retry", once = true)
            return beating(id)
        }
        val watched = supervised()
        if(synchronized(lock) { (unsupervised != !watched).also { unsupervised = !watched } })
            Log.w("AudioLive", "robot heartbeat ${if(watched) "resumed" else "paused: the Live Talk worker is not running"}")
        if(!watched) return true
        if(!synchronized(lock) { prepared.also { prepared = true } }) runCatching { link.prepare() }
        val reply = link.heartbeat()
        // A reply that lands after the link went down is stale: the stop that followed it decides the state.
        if(!beating(id)) return false
        absorb(reply)
        return true
    }

    /**
     * The session can no longer supervise the robot (connection lost, cold standby, mute, lock, close):
     * stop it now and end the heartbeat, leaving the robot's watchdog as the backstop. Any thread.
     * True when that cut off a robot command or a robot the gateway reported moving.
     */
    fun disconnected(reason: String): Boolean {
        val cut = synchronized(lock) { linked = false; (calls.isNotEmpty() || gatewayMoving()).also { drop() } }
        stop(reason, latch = false)
        return cut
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
            val reply = RobotStop.retry(runner::pause, ::attempt)
            Log.i("AudioLive", "robot stop reason=$reason code=${reply.code.ifEmpty { "ok" }} final=true")
            if(RobotRemote.session === this) RobotRemote.session = null
            runCatching { link.close() }
        }
    }

    override fun revoke(reason: String) = shutdown(reason)

    /** Forgets the calls of a connection that is gone; their workers stop waiting and answer nobody. */
    private fun drop() {
        for(call in calls.values) call.cancelled = true
        calls.clear(); current = null; unfollowed = null
    }

    // --- Stop ---

    /**
     * Sends the stop on its own thread and returns at once. Any thread. [latch]: the user asked for it
     * (GUI, Agent, voice, locking the phone), so robot commands wait for the user's next words.
     */
    fun stop(reason: String, latch: Boolean, done: ((RobotReply) -> Unit)? = null) {
        if(synchronized(lock) { closed }) { done?.invoke(RobotReply(RobotCodes.DISABLED)); return }
        issue(latch)
        runner.stop { val reply = send(reason); done?.invoke(reply) }
    }

    /** Sends the stop on the calling thread and returns the gateway's real answer. An outside caller's stop is the user's. */
    override fun stopNow(reason: String): RobotReply {
        issue(latch = true)
        return send(reason)
    }

    /** A stop exists from here on: commands accepted before it never start, and no heartbeat leaves until it is confirmed. */
    private fun issue(latch: Boolean) {
        val note = synchronized(lock) {
            issued()
            if(!latch) false else {
                if(inUtterance) latchedIn = utterance else if(!latched) latchedIn = -1L
                !latched.also { latched = true }
            }
        }
        if(note) post(Signal.Note(MossRobotProtocol.NOTE_USER_STOPPED))
    }

    /** Call with [lock] held: the bookkeeping of a stop that is about to be sent. */
    private fun issued() {
        stopGeneration.incrementAndGet()
        stopIssued++; stopCode = ""
        // The stop covers whatever task nobody could follow.
        unfollowed = null
    }

    /** One stop request. An answer confirms every stop issued before this request left. */
    private fun attempt(): RobotReply {
        val issued = synchronized(lock) { stopIssued }
        val reply = runCatching { link.stop() }.getOrElse { RobotReply(RobotCodes.UNREACHABLE, error = it.javaClass.simpleName) }
        synchronized(lock) {
            if(reply.ok) { if(issued > stopAcked) stopAcked = issued }
            else if(issued == stopIssued) stopCode = reply.code
        }
        return reply
    }

    /** Sends the stop until it is acknowledged or its tries are spent ([once]: a single try), and takes in the answer. */
    private fun send(reason: String, once: Boolean = false): RobotReply {
        synchronized(lock) { stopsInFlight++ }
        val reply = try { if(once) attempt() else RobotStop.retry(runner::pause, ::attempt) } finally { synchronized(lock) { stopsInFlight-- } }
        Log.i("AudioLive", "robot stop reason=$reason code=${reply.code.ifEmpty { "ok" }}")
        absorb(reply, stopped = true)
        return reply
    }

    /**
     * Called on the socket thread with every provider text frame, before it is queued for the worker:
     * a `robot_stop` call stops the robot right here, ahead of whatever the worker still has to do, and
     * every other robot call is stamped with the stop generation of this moment. A call that was on
     * its way when a stop was issued therefore never runs, however late the worker gets to it.
     */
    fun peek(generation: Long, frame: String) {
        if(!frame.contains("robot_")) return
        val event = runCatching { MossWireProtocol.parse(frame) }.getOrNull() ?: return
        val found = when(event) {
            is MossWireProtocol.Event.ToolCall -> listOf(event)
            is MossWireProtocol.Event.ToolCalls -> event.calls
            else -> emptyList()
        }
        for(call in found) {
            if(!MossRobotProtocol.isRobotTool(call.name) || call.callId.isBlank() || call.callId.length > 256) continue
            if(call.name == MossRobotProtocol.STOP) stopCall(generation, call.callId)
            else synchronized(lock) {
                // `response.done` repeats a call: the first sighting counts.
                if(call.callId !in seen) {
                    seen[call.callId] = stopGeneration.get()
                    if(seen.size > SEEN_MAX) seen.remove(seen.keys.first())
                }
            }
        }
    }

    /** Acts on `robot_stop` call [callId] once, whoever sees it first, and answers it with the real outcome. */
    private fun stopCall(generation: Long, callId: String) {
        val fresh = synchronized(lock) {
            stopCalls.add(callId).also { if(stopCalls.size > STOP_CALLS_MAX) stopCalls.remove(stopCalls.first()) }
        }
        if(!fresh) return
        // The model's own stop does not latch: it may well stop and then move again in one plan.
        stop("tool", latch = false) { reply ->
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
        fun refuse(code: String, error: String, detail: String = "") =
            post(Signal.Output(generation, callId, MossRobotProtocol.failure(name, code, error, detail = detail)))
        if(name !in MossRobotProtocol.TOOLS) { refuse(RobotCodes.REJECTED, "unknown_tool"); return }
        val given = runCatching { JSONObject(arguments.ifBlank { "{}" }) }.getOrNull() ?: run { refuse(RobotCodes.REJECTED, "invalid_json"); return }
        val (shut, user, stamped) = synchronized(lock) { Triple(closed, latched, seen[callId]) }
        if(shut) { refuse(RobotCodes.DISABLED, ""); return }
        // The user stopped the robot: nothing moves, a fallen robot included, until the user speaks again.
        if(user) { refuse(RobotCodes.STOPPED, MossRobotProtocol.STOPPED_BY_USER); return }
        val checked = MossRobotProtocol.checked(name, given)
        if(checked.error.isNotEmpty()) { refuse(RobotCodes.REJECTED, checked.error, checked.detail); return }
        val call = Call(generation, callId, name, stamped ?: stopGeneration.get())
        val accepted = synchronized(lock) {
            if(closed || calls.size >= PENDING_MAX) false else {
                if(name in MossRobotProtocol.TASK_TOOLS) { current?.superseded = true; current = call; held = false }
                calls[callId] = call
                unsent.addLast(call to checked.args)
                true
            }
        }
        if(!accepted) { refuse(RobotCodes.REJECTED, "too_many_pending_robot_calls"); return }
        publish()
        // One task per accepted call; which call a task carries is decided when it runs (see [unsent]).
        runner.task(::next)
    }

    /** Sends the oldest call not sent yet, then follows it to its end. Runs on [runner]. */
    private fun next() {
        var call: Call? = null
        val sent = synchronized(submitOrder) {
            val (head, args) = synchronized(lock) { unsent.removeFirstOrNull() } ?: return
            call = head
            try { submit(head, args) } catch(error: Exception) { Sent(Answer(MossRobotProtocol.failure(head.tool, RobotCodes.UNREACHABLE, error.javaClass.simpleName))) }
        }
        val owner = call ?: return
        // This command did not replace the task that was to end meanwhile, and no newer one is on its way to do so.
        val orphaned = synchronized(lock) {
            owner.submitted = true
            unfollowed?.takeIf { it === running && current.let { now -> now == null || now.submitted } }?.also { issued() }
        }
        if(orphaned != null) runner.stop { send(if(orphaned.cancelled) "provider_cancel" else "task_poll_failed") }
        val answer = sent.answer ?: try { follow(owner, sent.taskId) }
            catch(error: Exception) { Answer(MossRobotProtocol.failure(owner.tool, RobotCodes.UNREACHABLE, error.javaClass.simpleName)) }
        finish(owner, answer)
    }

    /**
     * The provider stopped waiting for [callId]. True when it was a robot call. Its answer is not sent,
     * and the robot stops when the call is the one that moves it: the task the gateway runs ([release]),
     * or a command still on its way there. A call a newer task replaced at the gateway just ends.
     */
    fun cancel(callId: String): Boolean {
        val stop = synchronized(lock) {
            val call = calls[callId] ?: return stopCalls.contains(callId)
            call.cancelled = true
            when {
                closed -> false
                running === call -> release(call)
                // Not sent yet, or on its way: the stop keeps it from starting, as it does for any command it overtakes.
                call === current && !call.submitted -> { issued(); true }
                else -> false
            }
        }
        if(stop) runner.stop { send("provider_cancel") }
        return true
    }

    /**
     * Call with [lock] held, the lock a newer command takes the robot over under ([submit]): [call] is
     * to end, because it can no longer be followed or the provider cancelled it. True when the stop is
     * to be sent now (it is issued here). False when the robot is not this call's any more, or when a
     * newer task command is on its way to the gateway: that one replaces the task there, and if it
     * turns out not to, [next] stops the robot.
     */
    private fun release(call: Call): Boolean {
        if(running !== call) return false
        if(current.let { it != null && it !== call && !it.submitted }) { unfollowed = call; return false }
        issued()
        return true
    }

    private class Answer(val result: MossRobotProtocol.Result, val reply: Boolean = true)

    /** What sending a call came to: its [answer], or the gateway task ([taskId]) that still has to be followed. */
    private class Sent(val answer: Answer?, val taskId: String = "")

    private fun failed(tool: String, reply: RobotReply) =
        Answer(MossRobotProtocol.failure(tool, reply.code, reply.error, reply.state ?: synchronized(lock) { lastState }))

    /** The answer for a call a newer command replaced: it is not the model's current wish, and says nothing aloud. */
    private fun replaced(tool: String) = Answer(MossRobotProtocol.Result(JSONObject().put("ok", false).put("tool", tool).put("outcome", "preempted")
        .put("next", "Replaced by your newer robot command; nothing more to do for this call.")), reply = false)

    /**
     * Sends [call] to the gateway. Called with [submitOrder] held, so nothing accepted later can reach
     * the gateway first; a call that a newer command replaced meanwhile is not sent at all.
     */
    private fun submit(call: Call, args: JSONObject): Sent {
        val tool = call.tool
        fun stopped() = Sent(Answer(MossRobotProtocol.failure(tool, RobotCodes.STOPPED, "stopped_before_start")))
        // A stop that did not get through yet: starting something new now would be undone by it, or worse, outrun it.
        if(synchronized(lock) { stopAcked < stopIssued && stopCode.isNotEmpty() }) return Sent(Answer(MossRobotProtocol.failure(tool, RobotCodes.UNREACHABLE, "stop_unconfirmed")))
        if(call.superseded) return Sent(replaced(tool))
        // Read the epoch first, then check for a stop: whichever way a stop interleaves, either this
        // check sees it or the gateway refuses the stale epoch. A gesture is fenced exactly like a task.
        val expected = synchronized(lock) { epoch?.takeIf { SystemClock.elapsedRealtime() - epochAt <= EPOCH_FRESH_MS } } ?: run {
            val reply = link.state().also(::absorb)
            if(!reply.ok) return Sent(failed(tool, reply))
            (reply.state?.opt("stop_epoch") as? Number)?.toLong() ?: return Sent(Answer(MossRobotProtocol.failure(tool, RobotCodes.UNREACHABLE, "invalid_response")))
        }
        if(call.stopGeneration != stopGeneration.get() || call.cancelled) return stopped()
        // A newer command may have been accepted while the state was read; it is still behind this one in line.
        if(call.superseded) return Sent(replaced(tool))
        if(tool == MossRobotProtocol.GESTURE) {
            val reply = link.gesture(args, expected).also(::absorb)
            return Sent(if(reply.ok) Answer(MossRobotProtocol.done(tool, reply.state, JSONObject().put("gesture", reply.body.optString("gesture")))) else failed(tool, reply))
        }
        val started = when(tool) {
            MossRobotProtocol.EXECUTE_MOTION -> link.executeMotion(args, expected)
            MossRobotProtocol.RECOVER -> link.recover(expected)
            else -> link.playMotion(args, expected)
        }.also(::absorb)
        if(!started.ok) return Sent(failed(tool, started))
        val taskId = started.body.optString("task_id")
        if(taskId.isEmpty()) return Sent(Answer(MossRobotProtocol.failure(tool, RobotCodes.UNREACHABLE, "invalid_response")))
        // The gateway runs this task now, in place of any earlier one.
        synchronized(lock) { running = call; unfollowed = null }
        if(tool == MossRobotProtocol.PLAY_MOTION && args.opt("loop") == true) {
            // A looping routine never finishes by itself; the model is told so instead of waiting for it.
            val result = MossRobotProtocol.done(tool, synchronized(lock) { lastState }, JSONObject().put("started", true).put("looping", true))
            result.output.put("next", "MOZI keeps repeating this routine until you call ${MossRobotProtocol.STOP}.")
            return Sent(Answer(result))
        }
        return Sent(null, taskId)
    }

    /** Follows the started task [taskId] of [call] to its end. Not serialised: a newer command is sent while this waits. */
    private fun follow(call: Call, taskId: String): Answer {
        val tool = call.tool
        val waited = link.awaitTask(taskId, TASK_BUDGET_MS) { call.cancelled || synchronized(lock) { closed } }
        // Decided in one step with a newer command taking the robot over ([running], [current]).
        var stop = false
        val owned = synchronized(lock) {
            if(running !== call) false else {
                take(waited, stopped = false)
                // The task was started and can no longer be followed: nobody would notice how it ends, so it ends
                // now, unless a newer command is about to replace it at the gateway (then [next] decides).
                // A cancelled call was decided by [cancel], under the same rule.
                if(!waited.ok && !call.cancelled && !closed) stop = release(call)
                true
            }
        }
        if(owned) publish()
        if(stop) runner.stop { send("task_poll_failed") }
        if(!waited.ok) return if(owned) failed(tool, waited) else replaced(tool)
        val task = waited.body.optJSONObject("task")
        if(task == null || task.optString("status") != "done") {
            return Answer(MossRobotProtocol.Result(JSONObject().put("ok", false).put("tool", tool).put("status", "running").put("motion_finished", false)
                .put("next", "MOZI is still executing this command. Call ${MossRobotProtocol.STOP} if it should stop; otherwise wait and watch the camera.")))
        }
        if(task.optString("outcome") == "preempted") {
            // Replaced by a stop: that is a stop. Replaced by the model's own newer command: nothing to report.
            if(call.stopGeneration != stopGeneration.get()) return Answer(MossRobotProtocol.failure(tool, RobotCodes.STOPPED, "preempted", task.optJSONObject("state")))
            return replaced(tool)
        }
        val result = MossRobotProtocol.taskResult(tool, task)
        // Let a few frames of the robot standing still reach the model before it decides the next step.
        if(result.follow != MossRobotProtocol.Follow.None) runner.pause(SETTLE_MS)
        return Answer(result)
    }

    private fun finish(call: Call, answer: Answer) {
        val owned = synchronized(lock) {
            graceUntil = SystemClock.elapsedRealtime() + GRACE_MS
            if(current === call) current = null
            calls.remove(call.id) === call
        }
        publish()
        // A call dropped with its connection, or one the provider gave up on, has nobody to answer.
        if(owned && !call.cancelled) post(settle(Signal.Output(call.generation, call.id, answer.result, answer.reply && !call.superseded, call.stopGeneration)))
    }

    /**
     * [output] as it may be sent now. A result that tells the model to go on ("call robot_execute_motion
     * now", "call robot_recover now") is only true while no stop came after the call: if one did, between
     * the task's end and this moment, the answer is `ROBOT_STOPPED` with the stop hint instead.
     */
    fun settle(output: Signal.Output): Signal.Output {
        val ran = output.stopGeneration ?: return output
        if(ran == stopGeneration.get() || output.result.follow == MossRobotProtocol.Follow.None) return output
        val (user, state) = synchronized(lock) { latched to lastState }
        val result = MossRobotProtocol.failure(output.result.output.optString("tool"), RobotCodes.STOPPED,
            if(user) MossRobotProtocol.STOPPED_BY_USER else "stopped_after_finish", state)
        return Signal.Output(output.generation, output.callId, result, output.reply, ran)
    }

    // --- What the driver's worker reports ---

    /** The provider holds the answer [output] and the model was asked to go on: watch that it does. */
    fun delivered(output: Signal.Output, now: Long) {
        synchronized(lock) { graceUntil = now + GRACE_MS }
        // The answer of a replaced call asks the model for nothing: the newer command's own answer decides what is watched.
        if(!output.reply) return
        // A stop since the call ran: whatever the result asked for is void, and nothing is watched.
        if(output.stopGeneration != null && output.stopGeneration != stopGeneration.get()) { guard.disarm(); return }
        guard.arm(output.result.follow, stopGeneration.get(), now)
    }

    /** The user started to speak (any thread's view of it is fine: it only marks an utterance as begun). */
    fun speechStarted() { synchronized(lock) { utterance++; inUtterance = true } }

    /**
     * The user's words so far in this turn ([final]: the turn's complete text; [typed]: typed, not
     * spoken). While the robot moves, a stop command stops it here, at once, without waiting for the
     * model. Any new input also ends the stall guard's episode. A complete new instruction that began
     * after the user's stop, and is not itself a stop, lets robot commands through again.
     */
    fun heard(text: String, now: Long, final: Boolean, typed: Boolean = false) {
        if(text.isBlank()) return
        guard.userInput()
        val stopWord = MossRobotProtocol.isActiveStopCommand(text)
        val moving = synchronized(lock) {
            if(!final) { if(!inUtterance) { utterance++; inUtterance = true } } else {
                if(latched && !stopWord && (typed || !(inUtterance && latchedIn == utterance))) latched = false
                if(!typed) inUtterance = false
            }
            active() != null || gatewayMoving()
        }
        if(!moving || !stopWord) return
        // Partial transcripts repeat the same words; one stop per utterance is enough.
        if(synchronized(lock) { (voiceStopAt != 0L && now - voiceStopAt < VOICE_STOP_REPEAT_MS).also { if(!it) voiceStopAt = now } }) return
        stop("voice", latch = true)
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

    /**
     * A robot command is running or just finished, or the gateway says the robot is still moving (a
     * looping routine, a walk that outlasted its call): Live Talk must not go to standby under it.
     */
    fun busy(now: Long): Boolean = synchronized(lock) { calls.isNotEmpty() || now < graceUntil || linked && linkCode.isEmpty() && gatewayMoving() }

    /**
     * The robot is moving right now: a call of ours runs, or the gateway's last state says so. The
     * second covers what no call tracks any more: a looping routine, a task past its wait, a task whose
     * polling failed.
     */
    fun moving(): Boolean = synchronized(lock) { active() != null || gatewayMoving() }

    /**
     * Call with [lock] held: the task call under way. That is the newest one accepted here, or, when
     * there is none (the gateway refused it, so it is over), the task the gateway still runs for a call
     * that is still being followed.
     */
    private fun active(): Call? = current ?: running?.takeIf { calls[it.id] === it }

    /** Call with [lock] held. */
    private fun gatewayMoving(): Boolean = lastState?.let { it.optBoolean("is_moving") || it.optJSONObject("active_task") != null } == true

    /** Robot commands are refused until the user says something new. */
    val stoppedByUser: Boolean get() = synchronized(lock) { latched }

    override fun status(): LiveAudioEvent.Robot = synchronized(lock) { published } ?: LiveAudioEvent.Robot("connecting")

    // --- State ---

    private fun absorb(reply: RobotReply) = absorb(reply, stopped = false)

    private fun absorb(reply: RobotReply, stopped: Boolean) {
        synchronized(lock) { take(reply, stopped) }
        publish()
    }

    /** Call with [lock] held: takes in what [reply] says about the link and the robot. */
    private fun take(reply: RobotReply, stopped: Boolean) {
        linkCode = reply.code.takeIf { it == RobotCodes.UNREACHABLE || it == RobotCodes.UNAUTHORIZED }.orEmpty()
        if(stopped && reply.ok) held = true
        // The gateway's counter restarts with the gateway: never trust an epoch across an outage.
        if(reply.code == RobotCodes.UNREACHABLE) epoch = null
        reply.state?.let { lastState = it }
        val seen = ((reply.state?.opt("stop_epoch") ?: reply.body.opt("stop_epoch")) as? Number)?.toLong()
        if(seen != null && (reply.code == RobotCodes.STOPPED || epoch.let { it == null || seen >= it })) { epoch = seen; epochAt = SystemClock.elapsedRealtime() }
    }

    /** Publishes the link state when it changed. */
    private fun publish() {
        val event = synchronized(lock) {
            if(closed) return
            // A stop the gateway never confirmed is the truth about the link, whatever answered since.
            val code = if(stopAcked < stopIssued && stopCode.isNotEmpty()) stopCode.takeIf { it == RobotCodes.UNAUTHORIZED } ?: RobotCodes.UNREACHABLE else linkCode
            val task = active()
            val (state, reason) = RobotStatus.of(code, lastState, task != null, held)
            LiveAudioEvent.Robot(state, reason, task?.tool.orEmpty()).takeIf { it != published }?.also { published = it }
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
        const val SEEN_MAX = 256
        const val VOICE_STOP_REPEAT_MS = 1_500L

        /** The answer for a robot call while robot mode is off. */
        fun disabled(tool: String): JSONObject = MossRobotProtocol.failure(tool, RobotCodes.DISABLED).output
    }
}

// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.os.SystemClock
import android.util.Log

/**
 * Robot mode inside one Live Talk driver, the same for every provider: what the driver's worker does
 * with a `robot_*` call, with what [RobotFastPath] hands back, and around the session's life, so that
 * the robot is stopped whenever this session cannot see or hear it. A driver gives it its provider's
 * [RobotWire] and a [Host] (how an answer, silent context and a turn for the model are sent on its
 * connection, and what it knows about the camera), and calls it where its own protocol reports the
 * matching event. Nothing here knows a provider.
 *
 * It exists also while robot mode is off ([on] false): the tools were then never declared, a model that
 * calls one anyway is told so, and everything else does nothing.
 *
 * Threads: [peek], [halt], [userStop] and [shutdown] may be called from any thread; everything else is
 * the driver's worker.
 */
internal class LiveRobotBridge(mode: RobotMode?, private val wire: RobotWire, private val provider: String,
    /** The driver's worker is alive and going round its loop ([RobotFastPath]'s heartbeat pauses without it). */
    supervised: () -> Boolean,
    /** Hands a signal to the driver's worker, which gives it to [signal]; false when its queue is full. */
    post: (RobotFastPath.Signal) -> Boolean,
    /** Ends the session with this code: a tool answer was lost, so the model would wait for it for ever. */
    fail: (String) -> Unit,
    private val host: Host) {
    interface Host {
        /** A separate model decides when to continue. Omit the legacy periodic movement reminder. */
        fun modelPlans(): Boolean = false
        /** The provider connection is ready, not paused, and the current one. */
        fun ready(): Boolean
        /** [generation] is the connection that is ready now: what belongs to another one is never sent. */
        fun owns(generation: Long): Boolean
        /** The session has ended. */
        fun closed(): Boolean
        /** Why the model cannot see the robot right now (a short reason word), or null while the camera's picture reaches the provider. */
        fun cameraBlocked(now: Long): String?
        fun deviceLocked(): Boolean
        /** The user or a reply is audible; null while there is no audio at all yet. */
        fun audible(): Boolean?
        /** Something happened the conversation should stay awake for (a call, an answer). */
        fun activity()
        fun publish(event: LiveAudioEvent.Robot)
        /**
         * Sends the answer of a robot call. True when the provider confirms that it holds the answer and the
         * driver then calls [confirmed]; false when sending it is all there is, and the model has it now.
         */
        fun answer(output: RobotFastPath.Signal.Output): Boolean
        /** Silent context for the model: no turn, nothing is said for it. */
        fun context(text: String)
        /** A turn for the model that the user did not speak; only called while nobody is audible. */
        fun turn(text: String)
    }

    private val fast: RobotFastPath? = mode?.let { RobotFastPath(it, supervised) { signal ->
        // A lost state update is replaced by the next one; a lost tool answer would leave the model waiting.
        if(!post(signal) && signal is RobotFastPath.Signal.Output) fail("QUEUE_BACKLOG")
    } }
    val on: Boolean get() = fast != null
    /** The camera frame rate robot mode asks for, or null. */
    val fps: Int? get() = fast?.fps
    fun telemetry() = fast?.telemetry()
    fun stopGeneration() = fast?.stopGeneration() ?: 0L
    fun stopLatched() = fast?.stoppedByUser == true
    fun holdForQuestion() { fast?.let { if (it.moving()) it.stop("clarification", latch = false) } }
    /** The tool declarations and the instruction block for the provider's session setup; none while robot mode is off. */
    fun tools() = if(on) wire.tools() else emptyList()
    val instructions: String get() = if(on) RobotProtocol.INSTRUCTIONS else ""

    /** Robot tool answers sent on this connection and not yet confirmed by the provider. */
    private val outputs = LinkedHashMap<String, RobotFastPath.Signal.Output>()
    /** Every robot call id this connection has seen: a provider may repeat a call. */
    private val seen = LinkedHashSet<String>()
    private var locked = false
    /** The camera's picture was reaching the provider at the last look ([sight]). */
    private var seeing = false
    /** A robot command was cut off by a lost connection; the next ready connection tells the model. */
    private var linkDropped = false
    /** A context note for the model that could not be sent yet (no ready connection). */
    private var note: String? = null
    private var checkedAt = 0L

    // --- Any thread ---

    /** The robot calls of a provider text frame, on the socket thread, before the worker gets to it ([RobotFastPath.peek]). */
    fun peek(generation: Long, frame: String) { fast?.let { it.peek(generation, wire.calls(frame)) } }

    /** The session cannot supervise the robot from here on: stops it and ends the heartbeat. True when that cut off a command or a moving robot. */
    fun halt(reason: String): Boolean = fast?.disconnected(reason) == true

    /** The user's emergency stop: sent at once on its own thread, ahead of the driver's queue and whatever state the connection is in. */
    fun userStop(reason: String) { (fast ?: throw AudioFailure(RobotCodes.DISABLED, "Robot control is off")).stop(reason, latch = true) }

    /** Ends robot mode for this session with a last stop; idempotent. */
    fun shutdown(reason: String) { fast?.shutdown(reason) }

    // --- The connection's life (worker) ---

    /** The connection is ready: the robot's watchdog is fed from here, and the model learns what it missed. */
    fun connected() {
        val robot = fast ?: return
        robot.connected()
        // A command cut off with the old connection, a stop the user made meanwhile.
        if(linkDropped) { linkDropped = false; context(RobotProtocol.NOTE_LINK_DROPPED) }
        note?.let { note = null; context(it) }
    }

    /**
     * The connection is gone or about to be closed (lost, retired by the provider, cold standby): the robot
     * stops before anything else and what belonged to that connection is forgotten. [tell]: the next ready
     * connection tells the model when this cut a command off.
     */
    fun disconnected(reason: String, tell: Boolean = false) {
        if(halt(reason) && tell) linkDropped = true
        reset()
    }

    /** Forgets the answers and call ids of a connection that is over. */
    fun reset() { outputs.clear(); seen.clear() }

    // --- Tool calls (worker) ---

    /**
     * A `robot_*` call from the model on connection [generation]; false for a repeat of one already seen.
     * It runs in this process ([RobotFastPath]) and is never held for an owning input or until the user
     * stops speaking: `robot_stop` in particular acts on receipt, before the repeat is even recognised.
     */
    fun toolCall(generation: Long, callId: String, name: String, arguments: String, fence: Long? = null): Boolean {
        // Stop first: nothing below may delay it. A repeat of the same call is recognised inside.
        if(name == RobotProtocol.STOP) fast?.toolCall(generation, callId, name, arguments)
        if(!seen.add(callId)) return false
        if(seen.size > SEEN_MAX) seen.remove(seen.first())
        host.activity()
        Log.i("AudioLive", "provider=$provider robotCall tool=${name.takeIf { it in RobotProtocol.TOOLS } ?: "unknown"} enabled=$on")
        val refusal = when {
            // Robot mode is off, so the tool was never declared: the model is told, the conversation goes on.
            fast == null -> RobotProtocol.failure(name, RobotCodes.DISABLED)
            name == RobotProtocol.STOP -> return true
            // MOZI is steered by sight alone: unless the camera's picture is really leaving the phone it must not walk.
            name in RobotProtocol.SIGHTED_TOOLS -> host.cameraBlocked(SystemClock.elapsedRealtime())?.let { RobotProtocol.failure(name, RobotProtocol.CAMERA_UNAVAILABLE, it) }
            else -> null
        }
        // A walk accepted now is watched from now: losing the picture a moment later stops it ([sight]).
        if(refusal == null && name in RobotProtocol.SIGHTED_TOOLS) seeing = true
        if(refusal == null) fast!!.toolCall(generation, callId, name, arguments, fence)
        else signal(RobotFastPath.Signal.Output(generation, callId, refusal))
        return true
    }

    /**
     * The provider stopped waiting for [callId]. True when it was a robot call: it is not answered, and if
     * its motion is still running the robot stops ([RobotFastPath.cancel]).
     */
    fun cancel(callId: String): Boolean {
        if(fast?.cancel(callId) != true) return false
        outputs.remove(callId)
        return true
    }

    /**
     * The provider holds the answer of robot call [callId] ([Host.answer] said it would tell): [then] runs
     * with it first (a provider that has to be asked for the model's next turn asks here), and the stall
     * guard watches that the model goes on. False when [callId] is not a robot answer waiting for this.
     */
    /** A fall result whose turn is a recover note of its own ([RobotFastPath.recoverTurn]). */
    fun recoverTurn(output: RobotFastPath.Signal.Output): Boolean = fast?.recoverTurn(output) == true

    fun confirmed(callId: String, then: (RobotFastPath.Signal.Output) -> Unit = {}): Boolean {
        val output = outputs.remove(callId) ?: return false
        then(output)
        delivered(output)
        return true
    }

    private fun delivered(output: RobotFastPath.Signal.Output) {
        host.activity()
        fast?.delivered(output, SystemClock.elapsedRealtime())
    }

    /** What [RobotFastPath] hands back to the worker: a link state for Live Talk, a tool answer for the provider, or context for the model. */
    fun signal(signal: RobotFastPath.Signal) {
        when(signal) {
            // Also while disconnected: "stopped" after a lost connection is exactly what Live Talk has to show.
            is RobotFastPath.Signal.State -> if(!host.closed()) host.publish(signal.event)
            // An answer belongs to the connection that asked; the next connection never hears of it.
            is RobotFastPath.Signal.Output -> if(host.owns(signal.generation)) {
                // A stop may have landed while this answer waited in the queue: it then says so, not "go on".
                val answer = fast?.settle(signal) ?: signal
                if(outputs.size >= OUTPUTS_MAX) outputs.remove(outputs.keys.first())
                outputs[answer.callId] = answer
                // A result is the cue for the model's next look: wake hot standby so video is flowing again.
                host.activity()
                if(!host.answer(answer)) { outputs.remove(answer.callId); delivered(answer) }
            }
            // The end of a motion whose call was answered long ago: no call is left to answer, so the result goes in as trusted
            // context and, when it needs acting on, a turn. Like an answer it belongs to its connection, and it is dropped when
            // a stop or a newer command came since ([RobotFastPath.late]); it is never kept for the next connection.
            is RobotFastPath.Signal.Late -> if(host.owns(signal.generation) && fast?.late(signal, SystemClock.elapsedRealtime()) == true) {
                Log.i("AudioLive", "provider=$provider robotLateResult aloud=${signal.aloud}")
                context(signal.text)
                if(signal.aloud) { host.activity(); nudge(SystemClock.elapsedRealtime()) }
            }
            // Kept for the next ready connection when there is none now; only the newest matters.
            is RobotFastPath.Signal.Note -> if(host.ready()) context(signal.text) else if(!host.closed()) note = signal.text
        }
    }

    // --- What the driver's worker reports ---

    /** Periodic robot safety, at most every [CHECK_MS]: a locked phone stops the robot; a stalled multi-step goal gets its bounded reminder. True when it ran. */
    fun turn(now: Long): Boolean {
        if(fast == null || now - checkedAt < CHECK_MS) return false
        checkedAt = now
        check(now)
        return true
    }

    /** One round of [turn]. */
    private fun check(now: Long) {
        val robot = fast ?: return
        val isLocked = host.deviceLocked()
        // The lock's own stop latches; the lost picture that comes with it needs no second one.
        if(isLocked && !locked) { robot.stop("device_locked", latch = true); seeing = false }
        locked = isLocked
        sight(now)
        if(!host.modelPlans()) nudge(now)
    }

    /**
     * Stops MOZI when the camera's picture stops reaching the provider while it moves, whatever the cause
     * ([Host.cameraBlocked]): once per loss, through the ordinary stop, so no heartbeat feeds the robot's
     * watchdog until the gateway confirmed it. Called where a loss is decided and on every [turn].
     */
    fun sight(now: Long = SystemClock.elapsedRealtime()) {
        val robot = fast ?: return
        val blocked = host.cameraBlocked(now)
        if(blocked != null && seeing && robot.moving()) {
            Log.i("AudioLive", "provider=$provider robotSightLost reason=$blocked")
            robot.stop("sight_lost_$blocked", latch = false)
        }
        seeing = blocked == null
    }

    /** The picture is gone for a reason the driver knows (the capture ended, video paused): whatever MOZI was doing by sight ends now. */
    fun blind(reason: String) {
        fast?.let { if(it.moving()) it.stop(reason, latch = false) }
        seeing = false
    }

    /**
     * Gives the model a turn about the robot when one is due and nobody is speaking: for a late result (a
     * motion that ended after its call was answered), or as the bounded reminder of a stalled goal.
     */
    private fun nudge(now: Long) {
        val robot = fast ?: return
        val audible = host.audible() ?: return
        robot.nudge(now, speaking = audible || !seeing)?.let {
            Log.i("AudioLive", "provider=$provider robotNudge")
            host.turn(it)
        }
    }

    private fun context(text: String) {
        Log.i("AudioLive", "provider=$provider robotNote len=${text.length}")
        host.context(text)
    }

    fun speechStarted() { fast?.speechStarted() }
    /** The user's words so far ([RobotFastPath.heard]): "stop" said to a moving robot stops it now, before the model answers. */
    fun heard(text: String, final: Boolean, typed: Boolean = false) { fast?.heard(text, SystemClock.elapsedRealtime(), final, typed) }
    fun replyStarted() { fast?.replyStarted() }
    fun replyEnded(text: String) { fast?.replyEnded(text, SystemClock.elapsedRealtime()) }
    /** A robot command is running or just finished: the conversation must not go quiet or change connection under it. */
    fun busy(now: Long): Boolean = fast?.busy(now) == true

    companion object {
        const val CHECK_MS = 100L
        private const val OUTPUTS_MAX = 64
        private const val SEEN_MAX = 256
    }
}

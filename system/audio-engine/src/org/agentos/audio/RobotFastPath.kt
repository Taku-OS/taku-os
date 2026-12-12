// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.os.SystemClock
import android.util.Log
import org.json.JSONObject

private typealias Call = RobotOwnership.Call

/**
 * Robot mode of one Live Talk session: the gateway, the camera frame rate, how its work is run, and
 * [key], the address and token it was opened with ([AudioRobotSettings.sessionKey]).
 */
internal class RobotMode(val link: RobotLink, val fps: Int, val runner: RobotFastPath.Runner = RobotFastPath.Threads, val key: String = "")

/**
 * Runs a Live provider's `robot_*` tool calls against the robot gateway, inside the engine process and off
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
 * Which call holds the robot, when a stop is owed for a task nobody follows any more, and which
 * answers ask the model to go on, is decided in one place, [RobotOwnership] ([own]); its header
 * holds the state model and the table of events. In short: the task the gateway accepted last holds
 * the robot until the gateway accepts another one, a stop is issued or the task ends, whatever
 * became of the calls made since, and also after its own call was answered (a looping routine, a
 * task that outlasted the wait for it). What comes back late for a task the gateway has replaced ends
 * that call quietly and nothing else. This class sends what [own] asks for ([decide]).
 *
 * A motion that outlived its call has no call left to answer when it ends. The heartbeat notices that
 * nothing runs any more and has the task's record read beside it ([ended], [read]: one short request
 * at a time on [Runner.record], never on the heartbeat), and what [own] lets through goes to the
 * driver as a [Signal.Late]: trusted context for the model and a turn when the user should hear of
 * it ([late], [nudge]). Only a result read from the record can ask for a next step and arm the
 * stall guard; when the record cannot be had, why the motion ended is not known and nothing follows
 * from the robot's posture.
 *
 * The heartbeat is the robot's life line while a task runs (800 ms against a 2.5 s watchdog), so
 * nothing waits on it: [Threads] sends every heartbeat on time whether or not the one before it was
 * answered, a stop that is repeated goes out on a stop thread, and the token and a task's record
 * are read elsewhere. The answers are taken in the order the heartbeats left ([heartbeat]).
 *
 * A stop is repeated until the gateway acknowledges it ([RobotStop]); from the moment one is issued
 * no heartbeat is sent until then, so a stop that cannot get through ends in the robot's watchdog
 * instead of being outlived by heartbeats. A stop the user made (GUI, Agent, voice, locking the
 * phone) also latches: every robot command is refused until the user says or types something new.
 *
 * The robot can also be stopped at the robot itself: its stop button or dashboard, its watchdog,
 * another client. The phone sees that in the gateway's stop counter. Every answer that carries the
 * counter (a heartbeat, a state, a task's record, a stop's answer, a command's answer) goes through
 * one intake ([take], [witness]), and [RobotOwnership.witness] alone decides, by comparing it with
 * the counter this phone caused or accepted. Such a stop is a stop like the phone's own: it moves
 * the stop generation, so every result being made or settled, every answer and late result waiting
 * in the driver's queue, the turn waiting for a late result and an armed reminder are void where
 * they are used ([settle], [delivered], [late], [nudge]), the holder and the queued calls end, and
 * the pending calls are answered `ROBOT_STOPPED`. It differs in what the phone does: no stop is
 * sent and heartbeats go on, because the robot is stopped already; the stop latch closes as for the
 * user's stop, because somebody stopped MOZI by hand or its watchdog did; and the model is told
 * once ([book]).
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
        /**
         * Starts [beat] every [intervalMs] until one returns false. A [beat] blocks for as long as the
         * gateway takes to answer; the next one must not wait for it.
         */
        fun heartbeat(intervalMs: Long, beat: () -> Boolean)
        /** Runs one read of an ended task's record ([read]); never on the heartbeat's thread, where it would hold heartbeats back. */
        fun record(block: () -> Unit) = Threads.record(block)
        fun pause(ms: Long)
    }
    object Threads : Runner {
        private fun daemon(name: String, block: () -> Unit) { Thread(block, name).apply { isDaemon = true }.start() }
        // One thread per stop: a stop never queues behind a heartbeat, a long-poll or another stop.
        override fun stop(block: () -> Unit) = daemon("audio-robot-stop", block)
        override fun task(block: () -> Unit) = daemon("audio-robot-task", block)
        override fun record(block: () -> Unit) = daemon("audio-robot-record", block)
        /**
         * The ticker only keeps time: every [intervalMs], measured from the first tick and not from
         * the last answer, it hands one [beat] to a worker. A heartbeat whose answer is slow or lost
         * (up to the request's 2 s limit) therefore never delays the next one, which leaves on its
         * own connection. At most [HEARTBEATS_MAX] wait for an answer at once; beyond that a tick is
         * skipped, which only happens when the gateway answers none of them.
         */
        override fun heartbeat(intervalMs: Long, beat: () -> Boolean) = daemon("audio-robot-heartbeat") {
            val names = java.util.concurrent.atomic.AtomicInteger()
            val workers = java.util.concurrent.ThreadPoolExecutor(0, HEARTBEATS_MAX, WORKER_IDLE_MS, java.util.concurrent.TimeUnit.MILLISECONDS,
                java.util.concurrent.SynchronousQueue()) { Thread(it, "audio-robot-beat-${names.incrementAndGet()}").apply { isDaemon = true } }
            val over = java.util.concurrent.atomic.AtomicBoolean()
            var due = System.nanoTime()
            try {
                while(!over.get()) {
                    // A heartbeat that fails in a way nobody planned for is one missed heartbeat, not the end of all of them.
                    try { workers.execute { if(!runCatching(beat).getOrElse { Log.w("AudioLive", "robot heartbeat failed: ${it.javaClass.simpleName}"); true }) over.set(true) } }
                    catch(_: java.util.concurrent.RejectedExecutionException) { /* every worker still waits for the gateway: this tick is skipped */ }
                    due += intervalMs * 1_000_000
                    // Behind by more than a tick (the process was frozen): go on from now instead of sending a burst.
                    val wait = (due - System.nanoTime()) / 1_000_000
                    if(wait < -intervalMs) due = System.nanoTime()
                    try { Thread.sleep(wait.coerceAtLeast(1L)) } catch(_: InterruptedException) { break }
                }
            } finally { workers.shutdown() }
        }
        override fun pause(ms: Long) { try { Thread.sleep(ms) } catch(_: InterruptedException) { } }
        /** Heartbeats that may wait for their answer at the same time: the request's 2 s limit spans three ticks. */
        const val HEARTBEATS_MAX = 3
        private const val WORKER_IDLE_MS = 5_000L
    }

    sealed interface Signal {
        class State(val event: LiveAudioEvent.Robot) : Signal
        /**
         * The answer to [callId], owned by connection [generation]. [reply] asks the model to continue
         * once the provider holds it. [stopGeneration] is the stop generation the call ran under, or
         * null for an answer no stop can outdate; see [settle].
         */
        class Output(val generation: Long, val callId: String, val result: RobotProtocol.Result, val reply: Boolean = true,
            val stopGeneration: Long? = null) : Signal
        /** Silent context for the model (not a turn): sent on the current connection, or the next one. */
        open class Note(val text: String) : Signal
        /**
         * How the motion of an answered call ended ([RobotOwnership.ended]): there is no call left to
         * answer, so it reaches the model as trusted context ([text]) and, when [aloud], a turn. It
         * belongs to connection [generation] and to stop generation [stopGeneration]: on another
         * connection or after a stop it is not sent at all ([late]). [halt]: it is the news that the motion
         * was stopped at the robot, so it belongs to the stop generation that stop began and is told while
         * the latch that stop closed is in force.
         */
        class Late(val generation: Long, val result: RobotProtocol.Result, val aloud: Boolean, val stopGeneration: Long, internal val call: Call,
            val halt: Boolean = false) : Note(RobotProtocol.lateNote(result))
    }

    private val link = mode.link
    private val runner = mode.runner
    val fps: Int get() = mode.fps
    override val key: String get() = mode.key
    private val lock = Any()
    /**
     * The pending calls, who holds the robot and the stop generation (bumped by every stop: a call
     * accepted before a stop never starts a motion after it). Guarded by [lock].
     */
    private val own = RobotOwnership<Answer> { call -> Answer(RobotProtocol.stoppedAtRobot(call.tool, lastState, ended = true)) }
    /** What transitions decided and nobody has carried out yet ([book], [deliver]). Guarded by [lock]. */
    private val backlog = ArrayDeque<Booked>()
    /**
     * Held from taking a call off the queue ([RobotOwnership.take]) until the gateway accepted or
     * refused it. Every [Runner.task] takes the head while it holds this, so whichever thread the
     * runner starts first sends the oldest call: the gateway sees them in the model's order however
     * the threads are scheduled. Never held by a stop or a heartbeat.
     */
    private val submitOrder = Any()
    /** `robot_stop` calls already acted on; the socket thread and the worker both see one, and a provider may repeat it. */
    private val stopCalls = LinkedHashSet<String>()
    private var linked = false
    private var beat = 0L
    private var closed = false
    private var linkCode = ""
    private var lastState: JSONObject? = null
    /** Reuse the heartbeat snapshot; no new poll or credential lookup on the live worker. */
    fun telemetry(): JSONObject? = RobotProtocol.telemetry(synchronized(lock) { lastState })
    fun stopGeneration(): Long = synchronized(lock) { own.generation }
    private var epoch: Long? = null
    private var epochAt = 0L
    private var held = false
    private var graceUntil = 0L
    private var voiceStopAt = 0L
    /** Stop requests on the wire. The stops issued and acknowledged are counted by [own]; while they differ no heartbeat is sent. */
    private var stopsInFlight = 0
    /** Why the last try of an unacknowledged stop failed, or "". */
    private var stopCode = ""
    /** The user stopped the robot, or it was stopped at the robot, and the user has not said anything new since: robot commands are refused. */
    private var latched = false
    /** The latch was closed by a stop made at the robot ([book]), not by the user through this phone. */
    private var latchedAtRobot = false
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
    /** Heartbeats sent, and the newest one whose answer was taken in: an answer that arrives after a later one's is dropped. */
    private var beatsSent = 0L
    private var beatTaken = 0L
    /** The answered call whose task record could not be read when its motion was seen over, and how often. */
    private var unread: Call? = null
    private var unreadTries = 0
    /** A read of a task's record is under way ([read]): one at a time, whatever the heartbeats find meanwhile. */
    private var reading = false
    /** The call whose own answer told the model of the stop at the robot that ended its motion ([settle]); that stop's late notice is then not sent on top of it ([late]). */
    private var stopSaid: String? = null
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

    /**
     * One heartbeat; false ends the loop. Also callable by host tests. Several may run at once
     * ([Threads.heartbeat]): each takes a number when it leaves, and an answer that comes back after
     * a later heartbeat's was taken in is dropped, so an old state or a request that timed out never
     * overwrites a newer answer. Nothing here waits for anything but this heartbeat's own answer.
     */
    fun heartbeat(id: Long = synchronized(lock) { beat }): Boolean {
        if(!beating(id)) return false
        // A stop is out and unconfirmed: a heartbeat now would keep a robot alive that was told to stop.
        // Once the stop's own tries are spent, this tick has it repeated, on a stop thread, until the gateway confirms.
        val (pending, retry) = synchronized(lock) {
            val pending = stopPending()
            pending to (pending && stopsInFlight == 0).also { if(it) stopsInFlight++ }
        }
        if(retry) runner.stop { send("retry", once = true, counted = true) }
        if(pending) return beating(id)
        val watched = supervised()
        if(synchronized(lock) { (unsupervised != !watched).also { unsupervised = !watched } })
            Log.w("AudioLive", "robot heartbeat ${if(watched) "resumed" else "paused: the Live Talk worker is not running"}")
        if(!watched) return true
        if(!synchronized(lock) { prepared.also { prepared = true } }) runCatching { link.prepare() }
        // Asked before the request leaves: only a report from after that moment says anything about this call's motion.
        val (answered, number) = synchronized(lock) { own.detached() to ++beatsSent }
        val reply = link.heartbeat()
        // A reply that lands after the link went down is stale: the stop that followed it decides the state.
        if(!beating(id)) return false
        // So is one that a later heartbeat's answer overtook.
        // (It cannot show a later stop counter than the newer answer did, so nothing it knows is lost.)
        if(!synchronized(lock) { (number > beatTaken).also { if(it) { beatTaken = number; take(reply, stopped = false) } } }) return true
        // A stop counter this phone did not advance: the robot was stopped at the robot, and everything that depended on its motion is void ([book]).
        deliver()
        // Nobody polls the motion of an answered call (a loop, a task past its wait): this is where its end is learned.
        val state = reply.state
        if(answered != null && reply.ok && state != null && !moves(state)) ended(id, answered, state)
        return beating(id)
    }

    /**
     * A heartbeat found nothing running any more under the answered call [call]: has its task's record
     * read, on [Runner.record] and never here, because the gateway's watchdog does not wait for a slow
     * read and a newer command may already be running. One read at a time; while one is under way the
     * heartbeats that follow change nothing.
     */
    private fun ended(id: Long, call: Call, state: JSONObject) {
        if(!synchronized(lock) { (own.detached() === call && !reading).also { if(it) reading = true } }) return
        var started = false
        try { runner.record { try { read(id, call, state) } finally { synchronized(lock) { reading = false } } }; started = true }
        finally { if(!started) synchronized(lock) { reading = false } }
    }

    /**
     * Reads how the task of [call] ended and hands that to [own], which decides whether the model
     * still hears of it. Runs on [Runner.record]. One short request ([RobotLink.task]: the limits of a
     * state read); a record that could not be fetched is asked for again when the next heartbeat still
     * finds nothing running, [RECORD_TRIES] times in all, so the whole takes a bounded time and ends by
     * itself once the call no longer holds the robot.
     *
     * The gateway keeps a finished task (the last 64), so its record is the real outcome. It is only
     * taken for this call's when it is done, of this tool's kind and from a gateway whose stop counter
     * has not fallen behind the one the motion was accepted under (a restarted gateway numbers its
     * tasks from one again). Without the record why the motion ended is not known, and the robot
     * [state] is all that is said ([RobotProtocol.late]): nothing then asks the model to move.
     * A stop made at the robot is not this read's to find: the stop counter of every answer, the
     * record's included, goes through [take], and the stop it shows ends the call before anything
     * is told for it ([book]).
     *
     * Everything is checked again with [lock] held when the read is back: the connection and this
     * session ([beating]), then in [RobotOwnership.ended] that the call still holds the robot, no
     * stop came since, it was not cancelled, and the user's stop is not in force.
     */
    private fun read(id: Long, call: Call, state: JSONObject) {
        val fetched = if(call.taskId.isEmpty()) RobotReply(RobotCodes.REJECTED, error = "unknown_task") else
            runCatching { link.task(call.taskId) }.getOrElse { RobotReply(RobotCodes.UNREACHABLE, error = it.javaClass.simpleName) }
        val seen = RobotProtocol.stopEpoch(state)
        val accepted = call.epoch
        val restarted = accepted >= 0L && seen != null && seen < accepted
        val task = fetched.takeIf { it.ok && !restarted }?.body?.optJSONObject("task")?.takeIf {
            it.optString("status") == "done" && it.optString("kind").let { kind -> kind.isEmpty() || kind == RobotProtocol.taskKind(call.tool) } }
        val told = synchronized(lock) {
            // The stop counter in the record counts whoever holds the robot by now: a later one than this phone caused is a stop at the robot.
            if(fetched.ok) witness(fetched)
            // The link went down, a stop was issued or seen, or a newer command took the robot while the record was read: nothing of it is told.
            if(!linked || closed || id != beat || own.detached() !== call) return@synchronized false
            // Not there yet; a gateway that says it has no such task will not have it later either.
            if(task == null && fetched.code != RobotCodes.REJECTED) {
                if(unread !== call) { unread = call; unreadTries = 0 }
                if(++unreadTries < RECORD_TRIES) return@synchronized false
            }
            unread = null
            // The record carries the robot's state as it is now; it is only the robot's while this call still speaks for it.
            if(task != null) take(fetched, stopped = false)
            // That state may be the first to show a stop at the robot: then the stop has just ended this call ([book]).
            own.detached() === call
        }
        deliver()
        if(!told) return
        // Replaced at the gateway (by a command whose answer is still on its way here, or by somebody else): nothing of it is the model's to act on.
        val late = if(task?.optString("outcome") == "preempted") null else RobotProtocol.late(call.tool, task, task?.optJSONObject("state") ?: state)
        Log.i("AudioLive", "robot motion ended tool=${call.tool} outcome=${late?.result?.output?.let { it.optString("outcome").ifEmpty { it.optString("code") } } ?: "preempted"} " +
            "record=${task != null} follow=${late?.result?.follow ?: "None"} aloud=${late?.aloud == true}")
        decide(ended = late?.aloud == true) {
            if(!linked || closed || id != beat) null
            else own.ended(call, late?.let { Answer(it.result, it.aloud) }, quiet = late?.aloud != true, barred = latched || !linked)
        }
    }

    /**
     * The session can no longer supervise the robot (connection lost, cold standby, mute, lock, close):
     * stop it now and end the heartbeat, leaving the robot's watchdog as the backstop. Any thread.
     * True when that cut off a robot command or a robot the gateway reported moving.
     */
    fun disconnected(reason: String): Boolean {
        // Forgets the calls of a connection that is gone; their workers stop waiting and answer nobody.
        val cut = synchronized(lock) { linked = false; (own.pending > 0 || own.detached() != null || gatewayMoving()).also { own.drop() } }
        stop(reason, latch = false)
        return cut
    }

    /** Ends robot mode for this session with a last stop. Any thread; idempotent. */
    fun shutdown(reason: String) {
        // Closed before the stop is sent, so no call accepted from here on can start a motion after it.
        synchronized(lock) {
            if(closed) return
            closed = true; linked = false; own.close()
        }
        runner.stop {
            val reply = RobotStop.retry(runner::pause, ::attempt)
            Log.i("AudioLive", "robot stop reason=$reason code=${reply.code.ifEmpty { "ok" }} final=true")
            if(RobotRemote.session === this) RobotRemote.session = null
            runCatching { link.close() }
        }
    }

    override fun revoke(reason: String) = shutdown(reason)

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
        var note = false
        decide {
            if(latch) {
                if(inUtterance) latchedIn = utterance else if(!latched) latchedIn = -1L
                note = !latched.also { latched = true }
                // From here on the stop in force is the user's, whatever closed the latch before.
                latchedAtRobot = false
            }
            stopCode = ""
            own.stop()
        }
        if(note) post(Signal.Note(RobotProtocol.NOTE_USER_STOPPED))
    }

    /** What one transition asks for, with the signals already built under [lock]. */
    private class Booked(val stop: String?, val signals: List<Signal>)

    /**
     * Call with [lock] held, for the effects of every [own] transition: does the bookkeeping that has to be true before
     * the lock is released, and queues what is carried out after it ([deliver]).
     *
     * A stop made at the robot ([RobotOwnership.Effects.halted]) is handled like the user's own stop, because somebody
     * stopped MOZI by hand or its watchdog did: the latch closes, so every robot command is refused until the user says
     * something new, and the model is told once, as silent context. The stop generation has moved, so every result,
     * queued answer, late result, waiting turn and armed reminder from before it is void where it is used ([settle],
     * [delivered], [late], [nudge]). No stop is sent for it and heartbeats go on: the robot is stopped already.
     */
    private fun book(effects: RobotOwnership.Effects<Answer>) {
        val signals = ArrayList<Signal>()
        if(effects.stop != null) stopCode = ""
        if(effects.halted) {
            if(inUtterance) latchedIn = utterance else if(!latched) latchedIn = -1L
            if(!latched) { latched = true; latchedAtRobot = true; signals.add(Signal.Note(RobotProtocol.NOTE_STOPPED_AT_ROBOT)) }
            held = true
            Log.i("AudioLive", "robot stopped at the robot epoch=${own.epoch} generation=${own.generation}")
        }
        for(release in effects.answers) signals.add(
            if(release.late) Signal.Late(release.call.generation, release.answer.result, release.aloud, if(release.halt) own.generation else release.call.stopGeneration, release.call, release.halt)
            else settle(Signal.Output(release.call.generation, release.call.id, release.answer.result, release.aloud && release.answer.reply, release.call.stopGeneration)))
        if(effects.stop != null || signals.isNotEmpty()) backlog.addLast(Booked(effects.stop, signals))
    }

    /** Carries out what [book] queued: an owed stop first, then the answers that are due. Never with [lock] held. */
    private fun deliver() {
        while(true) {
            val booked = synchronized(lock) { backlog.removeFirstOrNull() } ?: break
            booked.stop?.let { reason -> runner.stop { send(reason) } }
            booked.signals.forEach(post)
        }
        publish()
    }

    /**
     * Runs one ownership transition with [lock] held and carries out what it asks for: an owed stop
     * first, then the answers that are due. False when the transition had nothing to decide (null).
     * [ended]: a call just ended, so standby waits for what the model does next.
     */
    private fun decide(ended: Boolean = false, transition: () -> RobotOwnership.Effects<Answer>?): Boolean {
        val decided = synchronized(lock) {
            if(ended) graceUntil = SystemClock.elapsedRealtime() + GRACE_MS
            transition()?.also(::book) != null
        }
        deliver()
        return decided
    }

    /** One stop request. An answer confirms every stop issued before this request left. */
    private fun attempt(): RobotReply {
        val issued = synchronized(lock) { own.stopLeft(); own.stopsIssued }
        val reply = runCatching { link.stop() }.getOrElse { RobotReply(RobotCodes.UNREACHABLE, error = it.javaClass.simpleName) }
        synchronized(lock) {
            // The stop counter in the answer is this phone's own doing. It is taken in the same step that acknowledges the stop: a
            // heartbeat that shows it a moment later must find it known, or the phone's own stop would look like one made at the robot.
            if(reply.ok) book(own.confirmed(issued, RobotProtocol.stopEpoch(reply.state)))
            else { book(own.stopLost()); if(issued == own.stopsIssued) stopCode = reply.code }
        }
        return reply
    }

    /** Sends the stop until it is acknowledged or its tries are spent ([once]: a single try), and takes in the answer. [counted]: the caller already counted it as in flight. */
    private fun send(reason: String, once: Boolean = false, counted: Boolean = false): RobotReply {
        if(!counted) synchronized(lock) { stopsInFlight++ }
        val reply = try { if(once) attempt() else RobotStop.retry(runner::pause, ::attempt) } finally { synchronized(lock) { stopsInFlight-- } }
        Log.i("AudioLive", "robot stop reason=$reason code=${reply.code.ifEmpty { "ok" }}")
        absorb(reply, stopped = true)
        return reply
    }

    /**
     * Called on the socket thread with the robot calls of a provider text frame ([RobotWire.calls]), before
     * the frame is queued for the worker: a `robot_stop` call stops the robot right here, ahead of whatever
     * the worker still has to do, and every other robot call is stamped with the stop generation of this
     * moment. A call that was on its way when a stop was issued therefore never runs, however late the
     * worker gets to it.
     */
    fun peek(generation: Long, calls: List<RobotWire.Call>) {
        for(call in calls) {
            if(call.name == RobotProtocol.STOP) stopCall(generation, call.callId)
            else synchronized(lock) {
                // A provider may repeat a call (MOSS-Live's `response.done`): the first sighting counts.
                if(call.callId !in seen) {
                    seen[call.callId] = own.generation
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
            val result = if(reply.ok) RobotProtocol.done(RobotProtocol.STOP, reply.state, JSONObject().put("action", "stop"))
                else RobotProtocol.failure(RobotProtocol.STOP, reply.code, reply.error)
            post(Signal.Output(generation, callId, result))
        }
    }

    // --- Tool calls (driver worker) ---

    /** A `robot_*` call from the model on connection [generation]. Never blocks: the work runs on [runner]. */
    fun toolCall(generation: Long, callId: String, name: String, arguments: String, fence: Long? = null) {
        guard.toolCalled(stop = name == RobotProtocol.STOP)
        if(name == RobotProtocol.STOP) { stopCall(generation, callId); return }
        fun refuse(code: String, error: String, detail: String = "") =
            post(Signal.Output(generation, callId, RobotProtocol.failure(name, code, error, detail = detail)))
        if(name !in RobotProtocol.TOOLS) { refuse(RobotCodes.REJECTED, "unknown_tool"); return }
        val given = runCatching { JSONObject(arguments.ifBlank { "{}" }) }.getOrNull() ?: run { refuse(RobotCodes.REJECTED, "invalid_json"); return }
        val (shut, user, stamped) = synchronized(lock) { Triple(closed, if(!latched) null else if(latchedAtRobot) RobotProtocol.STOPPED_AT_ROBOT else RobotProtocol.STOPPED_BY_USER,
            seen[callId] ?: fence ?: own.generation) }
        if(shut) { refuse(RobotCodes.DISABLED, ""); return }
        // The user stopped the robot, or it was stopped at the robot: nothing moves, a fallen robot included, until the user speaks again.
        if(user != null) { refuse(RobotCodes.STOPPED, user); return }
        val checked = RobotProtocol.checked(name, given)
        if(checked.error.isNotEmpty()) { refuse(RobotCodes.REJECTED, checked.error, checked.detail); return }
        val call = Call(generation, callId, name, name in RobotProtocol.TASK_TOOLS, stamped, checked.args)
        val accepted = decide {
            if(closed || own.pending >= PENDING_MAX) null else {
                if(call.task) held = false
                own.accept(call)
            }
        }
        if(!accepted) { refuse(RobotCodes.REJECTED, "too_many_pending_robot_calls"); return }
        // One task per accepted call; which call a task carries is decided when it runs (see [submitOrder]).
        runner.task(::next)
    }

    /** Sends the oldest call not sent yet, then follows it to its end. Runs on [runner]. */
    private fun next() {
        var taken: Call? = null
        val taskId = synchronized(submitOrder) {
            val call = synchronized(lock) { own.take() } ?: return
            taken = call
            try { submit(call) } catch(error: Exception) { lost(call, error); null }
        } ?: return
        val call = taken ?: return
        try { follow(call, taskId) } catch(error: Exception) { lost(call, error) }
    }

    /** [call] failed in a way nobody planned for: it ends as what its phase makes of a lost answer. */
    private fun lost(call: Call, error: Exception) {
        val answer = Answer(RobotProtocol.failure(call.tool, RobotCodes.UNREACHABLE, error.javaClass.simpleName))
        decide(ended = true) {
            when(call.phase) {
                RobotOwnership.Phase.Queued -> own.dropped(call, answer, quiet = false)
                RobotOwnership.Phase.Submitting -> own.submitted(call, RobotOwnership.Sent.Lost, answer)
                else -> own.followed(call, RobotOwnership.End.Lost, answer, quiet = false)
            }
        }
    }

    /**
     * The provider stopped waiting for [callId]. True when it was a robot call. Its answer is not sent,
     * and the robot stops when the call holds the robot or may come to hold it and no newer command
     * takes it over ([RobotOwnership.cancel]). A call a newer task replaced at the gateway just ends,
     * and so does one that was never sent: neither stops what another call started. A call already
     * answered (a looping routine, a task past its wait) is not pending: false, and its motion goes on.
     */
    fun cancel(callId: String): Boolean = decide { own.cancel(callId) } || synchronized(lock) { stopCalls.contains(callId) }

    private class Answer(val result: RobotProtocol.Result, val reply: Boolean = true)

    private fun failed(tool: String, reply: RobotReply) =
        Answer(RobotProtocol.failure(tool, reply.code, reply.error, reply.state ?: synchronized(lock) { lastState }))

    /** The answer for a call a newer command replaced: it is not the model's current wish, and says nothing aloud. */
    private fun replaced(tool: String) = Answer(RobotProtocol.Result(JSONObject().put("ok", false).put("tool", tool).put("outcome", "preempted")
        .put("next", "Replaced by your newer robot command; nothing more to do for this call.")), reply = false)

    /** The answer for a call that is not sent. */
    private fun unsent(tool: String, drop: RobotOwnership.Drop) = when(drop) {
        // A stop that did not get through yet: starting something new now would be undone by it, or worse, outrun it.
        RobotOwnership.Drop.Unconfirmed -> Answer(RobotProtocol.failure(tool, RobotCodes.UNREACHABLE, "stop_unconfirmed"))
        RobotOwnership.Drop.Replaced -> replaced(tool)
        RobotOwnership.Drop.Stopped -> Answer(RobotProtocol.failure(tool, RobotCodes.STOPPED, "stopped_before_start"))
    }

    /** Call with [lock] held. */
    private fun stopUnconfirmed() = stopPending() && stopCode.isNotEmpty()

    /** Call with [lock] held: a stop of this phone is out that the gateway has not acknowledged. */
    private fun stopPending() = own.stopsAcked < own.stopsIssued

    /**
     * Sends [call] to the gateway and returns the id of the task to follow, or null when the call is
     * over. Called with [submitOrder] held, so nothing accepted later can reach the gateway first; a
     * call that a newer command replaced meanwhile is not sent at all. Every way out goes through one
     * [own] transition.
     */
    private fun submit(call: Call): String? {
        val tool = call.tool
        val args = call.args as JSONObject
        fun drop(answer: Answer): String? { decide(ended = true) { own.dropped(call, answer, quiet = !answer.reply) }; return null }
        fun end(sent: RobotOwnership.Sent, answer: Answer): String? { decide(ended = true) { own.submitted(call, sent, answer) }; return null }
        // A refusal is the gateway's answer; without one nobody knows whether the command runs.
        fun refused(reply: RobotReply) = end(if(reply.code == RobotCodes.UNREACHABLE) RobotOwnership.Sent.Lost else RobotOwnership.Sent.Refused, failed(tool, reply))
        synchronized(lock) { own.check(call, stopUnconfirmed()) }?.let { return drop(unsent(tool, it)) }
        // Read the epoch first, then check for a stop: whichever way a stop interleaves, either this
        // check sees it or the gateway refuses the stale epoch. A gesture is fenced exactly like a task.
        val expected = synchronized(lock) { epoch?.takeIf { SystemClock.elapsedRealtime() - epochAt <= EPOCH_FRESH_MS } } ?: run {
            val reply = link.state().also(::absorb)
            if(!reply.ok) return drop(failed(tool, reply))
            (reply.state?.opt("stop_epoch") as? Number)?.toLong() ?: return drop(Answer(RobotProtocol.failure(tool, RobotCodes.UNREACHABLE, "invalid_response")))
        }
        // A stop, a cancel or a newer command may have come while the state was read; that command is still behind this one in line.
        synchronized(lock) { own.launch(call, stopUnconfirmed()) }?.let { return drop(unsent(tool, it)) }
        if(tool == RobotProtocol.GESTURE) {
            val reply = link.gesture(args, expected).also(::absorb)
            return if(reply.ok) end(RobotOwnership.Sent.Accepted, Answer(RobotProtocol.done(tool, reply.state, JSONObject().put("gesture", reply.body.optString("gesture")))))
                else refused(reply)
        }
        val started = when(tool) {
            RobotProtocol.EXECUTE_MOTION -> link.executeMotion(args, expected)
            RobotProtocol.RECOVER -> link.recover(expected)
            else -> link.playMotion(args, expected)
        }.also(::absorb)
        if(!started.ok) return refused(started)
        val taskId = started.body.optString("task_id")
        // Accepted, with nothing to follow it by: the task may run, so it is handled like an answer that never came.
        if(taskId.isEmpty()) return end(RobotOwnership.Sent.Lost, Answer(RobotProtocol.failure(tool, RobotCodes.UNREACHABLE, "invalid_response")))
        // Kept with the call: should it be answered while the task runs on, this is how its end is read later.
        call.taskId = taskId
        call.epoch = (started.body.opt("stop_epoch") as? Number)?.toLong() ?: -1L
        // The gateway runs this task now, in place of any earlier one. The stop counter in its answer is the one this phone agreed to:
        // a recovery advances it by starting, and whatever a heartbeat showed while the answer was on its way is compared with it only now.
        decide { own.submitted(call, RobotOwnership.Sent.Accepted, null, call.epoch.takeIf { it >= 0L }) }
        if(tool == RobotProtocol.PLAY_MOTION && args.opt("loop") == true) {
            // A looping routine never finishes by itself; the model is told so instead of waiting for it. Unless the answer accepting
            // it showed a stop (the transition just above): then this is the answer of a stopped call, and [settle] says so.
            val result = RobotProtocol.looping(tool, synchronized(lock) { lastState })
            decide(ended = true) { own.followed(call, RobotOwnership.End.Detached, Answer(result), quiet = false) }
            return null
        }
        return taskId
    }

    /**
     * Follows the started task [taskId] of [call] to its end. Not serialised: a newer command is sent while this waits.
     * A stop made at the robot is not looked for here: the stop counter in the answer goes through [take] like every
     * other, and the stop it shows moves the stop fence, which turns a result that asks for a next step, and one that
     * says the task still runs, into `ROBOT_STOPPED` where it is sent ([settle]), also when the stop is seen after this
     * result was made.
     */
    private fun follow(call: Call, taskId: String) {
        val tool = call.tool
        val waited = link.awaitTask(taskId, TASK_BUDGET_MS) { call.cancelled || synchronized(lock) { closed } }
        val task = waited.body.optJSONObject("task")
        val (stale, stopped) = synchronized(lock) {
            // What a task the gateway has replaced reports late is not the robot's state any more; the stop counter in it still counts.
            // The same for an answer that says the task still runs when a stop has ended its call: it was made before that stop.
            val outdated = waited.ok && task?.optString("status") != "done" && call.stopGeneration != own.generation
            if(own.speaksFor(call) && !outdated) take(waited, stopped = false) else witness(waited)
            own.replaced(call) to (call.stopGeneration != own.generation)
        }
        deliver()
        val (end, answer) = when {
            // The task was started and can no longer be followed: [own] stops it unless a newer command takes it over.
            !waited.ok -> RobotOwnership.End.Lost to if(stale) replaced(tool) else failed(tool, waited)
            // Still running when the wait ended. For a task the gateway has replaced since, that answer was made before the newer
            // command took the robot and is not true any more: the call ends quietly, like everything else that comes back late for it.
            task == null || task.optString("status") != "done" -> RobotOwnership.End.Detached to if(stale) replaced(tool) else Answer(RobotProtocol.stillRunning(tool))
            // Replaced by a stop: that is a stop. Replaced by the model's own newer command: nothing to report.
            task.optString("outcome") == "preempted" -> RobotOwnership.End.Over to
                if(stopped) Answer(RobotProtocol.failure(tool, RobotCodes.STOPPED, "preempted", task.optJSONObject("state"))) else replaced(tool)
            else -> RobotOwnership.End.Over to Answer(RobotProtocol.taskResult(tool, task))
        }
        // Let a few frames of the robot standing still reach the model before it decides the next step.
        if(end == RobotOwnership.End.Over && answer.result.follow != RobotProtocol.Follow.None) runner.pause(SETTLE_MS)
        decide(ended = true) { own.followed(call, end, answer, quiet = !answer.reply) }
    }

    /**
     * [output] as it may be sent now. Two kinds of answer are only true while no stop came after the call: one that tells
     * the model to go on ("call robot_execute_motion now", "call robot_recover now"), and one that says the motion goes on
     * ("MOZI keeps repeating this routine", "MOZI is still executing this command": [RobotProtocol.Result.running]).
     * If a stop did come, of any kind, between the answer being made and this moment, the answer is `ROBOT_STOPPED` with
     * the stop hint instead. Which stop it was is said in `error`: `stopped_at_robot` for one made at the robot ([book]),
     * `stopped_by_user` for the user's, and for any other stop of this phone `stopped_after_finish` when the task had
     * ended, `stopped_while_running` when it was said to go on.
     *
     * Every answer passes here before the model gets it: when a transition releases it ([book]: the call's own result, and
     * one that was held back for a newer command and is released by the stop) and again when the driver's worker takes it
     * off its queue. An answer that says the motion goes on never comes true again once its call was stopped, and no late
     * result follows for a call that was stopped before it was answered, so this is where the model hears of the stop.
     * Where a late notice of a stop at the robot does follow (the answer was made, the call Detached, and the stop was seen
     * before the worker sent the answer on), the answer says it and the notice is dropped ([late]): told once.
     */
    fun settle(output: Signal.Output): Signal.Output {
        val ran = output.stopGeneration ?: return output
        val running = output.result.running
        if(output.result.follow == RobotProtocol.Follow.None && !running) return output
        val (why, state) = synchronized(lock) {
            if(own.unstopped(ran)) return output
            val why = if(!latched) (if(running) RobotProtocol.STOPPED_WHILE_RUNNING else "stopped_after_finish")
                else if(latchedAtRobot) RobotProtocol.STOPPED_AT_ROBOT else RobotProtocol.STOPPED_BY_USER
            // The answer was on its way to the model when the stop at the robot was seen: it tells of that stop now, in place of the late notice queued behind it.
            if(running && why == RobotProtocol.STOPPED_AT_ROBOT) stopSaid = output.callId
            why to lastState
        }
        val tool = output.result.output.optString("tool")
        val result = when {
            running -> RobotProtocol.stoppedWhileRunning(tool, why, state)
            why == RobotProtocol.STOPPED_AT_ROBOT -> RobotProtocol.stoppedAtRobot(tool, state, ended = output.result.output.optBoolean("motion_finished"))
            else -> RobotProtocol.failure(tool, RobotCodes.STOPPED, why, state)
        }
        return Signal.Output(output.generation, output.callId, result, output.reply, ran)
    }

    // --- What the driver's worker reports ---

    /**
     * The provider holds the fall result [output]: true when its turn should be a recover note of its own rather than the reply bound
     * to the output (see [MossLiveDriver]). Only while no stop came since its call ran, the rule [delivered] arms the guard by.
     */
    fun recoverTurn(output: Signal.Output): Boolean = output.reply && output.result.follow == RobotProtocol.Follow.Recover &&
        synchronized(lock) { output.stopGeneration.let { it == null || own.unstopped(it) } }

    /** The provider holds the answer [output] and the model was asked to go on: watch that it does. */
    fun delivered(output: Signal.Output, now: Long) {
        val (generation, void) = synchronized(lock) { graceUntil = now + GRACE_MS; own.generation to (output.stopGeneration != null && !own.unstopped(output.stopGeneration)) }
        // A quiet answer asks the model for nothing: the answer of the command that took the robot over decides what is watched.
        if(!output.reply) return
        // A stop since the call ran: whatever the result asked for is void, and nothing is watched.
        if(void) { guard.disarm(); return }
        guard.arm(output.result.follow, generation, now)
    }

    /**
     * The late result [late] is about to be sent on its connection. True when it may still be: no stop
     * of any kind since its motion was accepted (the phone's own or one seen made at the robot), no stop
     * latch in force, and the gateway has accepted no command since. The news of a stop at the robot
     * ([Signal.Late.halt]) is itself told under the latch that stop closed, only until the next stop, and not when the call's
     * own answer already told it ([settle]). The model then gets its turn for an [RobotFastPath.Signal.Late.aloud] one
     * through [nudge], as soon as nobody speaks, and the stall guard watches from there when the result
     * asks for a next step (only one read from the task's record does); a robot command the model has
     * issued by itself meanwhile makes the result silent context.
     */
    fun late(late: Signal.Late, now: Long): Boolean {
        val (valid, acting) = synchronized(lock) {
            val valid = !closed && linked && (!latched || late.halt && latchedAtRobot) && own.unstopped(late.stopGeneration) && own.speaksFor(late.call) && !late.call.cancelled &&
                !(late.halt && late.call.id == stopSaid)
            if(valid && late.aloud) graceUntil = now + GRACE_MS
            valid to (own.active() != null)
        }
        if(valid && late.aloud && !acting) guard.announce(RobotProtocol.lateCue(late.result), late.result.follow, late.stopGeneration)
        return valid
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
        val stopWord = RobotProtocol.isActiveStopCommand(text)
        val moving = synchronized(lock) {
            if(!final) { if(!inUtterance) { utterance++; inUtterance = true } } else {
                if(latched && !stopWord && (typed || !(inUtterance && latchedIn == utterance))) { latched = false; latchedAtRobot = false }
                if(!typed) inUtterance = false
            }
            inMotion()
        }
        if(!moving || !stopWord) return
        // Partial transcripts repeat the same words; one stop per utterance is enough.
        if(synchronized(lock) { (voiceStopAt != 0L && now - voiceStopAt < VOICE_STOP_REPEAT_MS).also { if(!it) voiceStopAt = now } }) return
        stop("voice", latch = true)
    }

    fun replyStarted() = guard.replyStarted()
    fun replyEnded(text: String, now: Long) = guard.replyEnded(text, now)

    /**
     * What to send to the model as commentary now, or null: the turn for a late result ([late]), else
     * the stall reminder (see [RobotStallGuard]). [speaking]: the user or a reply is audible.
     */
    fun nudge(now: Long, speaking: Boolean): String? {
        if(!guard.armed && !guard.waiting) return null
        val (moving, fallen, generation) = synchronized(lock) {
            // The user's stop voids whatever was to be said, like the stop generation it moved. After a stop made at the robot only the
            // news of that stop is still to be said ([late]); everything from before it fails the generation check below.
            if(latched && !latchedAtRobot) return@synchronized null
            Triple(own.pending > 0 || own.detached() != null || lastState?.optBoolean("is_moving") == true, RobotProtocol.fallen(lastState), own.generation)
        } ?: run { guard.disarm(); return null }
        return guard.due(now, generation, speaking, moving, fallen)
    }

    /**
     * A robot command is running or just finished, or the robot still moves under an answered call (a
     * looping routine, a walk that outlasted its call) or by the gateway's last state: Live Talk must
     * not go to standby under it. The last two only while the gateway answers, since only its
     * heartbeat can tell that such a motion ended.
     */
    fun busy(now: Long): Boolean = synchronized(lock) {
        own.pending > 0 || now < graceUntil || linked && linkCode.isEmpty() && (own.detached() != null || gatewayMoving())
    }

    /**
     * The robot is moving right now: a call of ours runs, an answered call's motion still holds the
     * robot (a looping routine, a task past its wait: [RobotOwnership.detached], from the moment it was
     * answered), or the gateway's last state says so (a task whose polling failed, a motion nobody here
     * started).
     */
    fun moving(): Boolean = synchronized(lock) { inMotion() }

    /** Call with [lock] held. */
    private fun inMotion(): Boolean = own.active() != null || own.detached() != null || gatewayMoving()

    /** Call with [lock] held. */
    private fun gatewayMoving(): Boolean = lastState?.let(::moves) == true

    private fun moves(state: JSONObject): Boolean = state.optBoolean("is_moving") || state.optJSONObject("active_task") != null

    /** Robot commands are refused until the user says something new: the user stopped the robot, or it was stopped at the robot. */
    val stoppedByUser: Boolean get() = synchronized(lock) { latched }

    override fun status(): LiveAudioEvent.Robot = synchronized(lock) { published } ?: LiveAudioEvent.Robot("connecting")

    // --- State ---

    private fun absorb(reply: RobotReply) = absorb(reply, stopped = false)

    private fun absorb(reply: RobotReply, stopped: Boolean) {
        synchronized(lock) { take(reply, stopped) }
        deliver()
    }

    /** Call with [lock] held: takes in what [reply] says about the link and the robot. */
    private fun take(reply: RobotReply, stopped: Boolean) {
        linkCode = reply.code.takeIf { it == RobotCodes.UNREACHABLE || it == RobotCodes.UNAUTHORIZED }.orEmpty()
        if(stopped && reply.ok) held = true
        // The gateway's counter restarts with the gateway: never trust an epoch across an outage.
        if(reply.code == RobotCodes.UNREACHABLE) epoch = null
        reply.state?.let { lastState = it }
        witness(reply)
    }

    /**
     * Call with [lock] held: takes in the gateway's stop counter from [reply], whatever the answer is to (a heartbeat, a
     * state, a task's record, a stop, a command). Every answer goes through here and nowhere else, so that a stop made at
     * the robot is found by one rule ([RobotOwnership.witness]) whichever answer shows it first. [epoch] is the newest
     * counter seen, sent with the next command; what [own] makes of it is queued by [book].
     */
    private fun witness(reply: RobotReply) {
        val seen = RobotProtocol.stopEpoch(reply.state) ?: (reply.body.opt("stop_epoch") as? Number)?.toLong() ?: return
        // A gateway that refuses a command names its current counter; after an outage none is trusted. Then a lower one counts too.
        val reset = reply.code == RobotCodes.STOPPED || epoch == null
        if(!reset && epoch.let { it != null && seen < it }) return
        epoch = seen; epochAt = SystemClock.elapsedRealtime()
        book(own.witness(seen, reset))
    }

    /** Publishes the link state when it changed. */
    private fun publish() {
        val event = synchronized(lock) {
            if(closed) return
            // A stop the gateway never confirmed is the truth about the link, whatever answered since.
            val code = if(stopPending() && stopCode.isNotEmpty()) stopCode.takeIf { it == RobotCodes.UNAUTHORIZED } ?: RobotCodes.UNREACHABLE else linkCode
            // An answered call whose motion goes on is shown like one still pending.
            val task = own.active() ?: own.detached()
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
        /** Shorter than MOSS-Live's 120 s wait for an async tool (the shortest any provider gives), so the call is always answered. */
        const val TASK_BUDGET_MS = 100_000L
        const val SETTLE_MS = 400L
        /** How many reads of an ended task's record may fail, one per heartbeat that still finds nothing running, before the robot state alone is reported. */
        const val RECORD_TRIES = 3
        const val PENDING_MAX = 8
        const val STOP_CALLS_MAX = 64
        const val SEEN_MAX = 256
        const val VOICE_STOP_REPEAT_MS = 1_500L

        /** The answer for a robot call while robot mode is off. */
        fun disabled(tool: String): JSONObject = RobotProtocol.failure(tool, RobotCodes.DISABLED).output
    }
}

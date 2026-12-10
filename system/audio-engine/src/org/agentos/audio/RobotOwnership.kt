// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * Which robot call holds the robot, when a stop is owed, and which answers the model is asked to act
 * on. Every such decision of [RobotFastPath] is taken here, in one transition per event, with the
 * fast path's lock held; the fast path only carries them out (sends the stop, posts the answers).
 * No I/O, no clock, no threads: `tests/robot/RobotOwnershipTest.kt` runs every ordering of the events
 * below against a small gateway and checks the invariants at the end of this comment.
 *
 * The one source of truth for "who holds the robot" is the order in which the gateway accepted task
 * commands ([last]). What the model asked for locally only decides whether a command that was not
 * sent yet is still worth sending ([Call.superseded]).
 *
 * Two lifetimes are kept apart. A call lives until the provider has its answer or gave up on it
 * ([pending]). The motion it started lives at the gateway until it ends there, is replaced or is
 * stopped. Usually the answer is the motion's end. Two answers come earlier: a looping routine is
 * answered when it starts, and a task still running when the wait for it ends is answered "still
 * executing". Such a call is Detached: answered, and holding the robot exactly as before.
 *
 * ## The life of a call ([Phase])
 *
 * ```
 * Queued ──launch──▶ Submitting ──accepted──▶ Owning ──a later task call accepted──▶ Replaced
 *   │                    │                      ├──────── a stop is issued ────────▶ Stopped
 *   │                    │                      ├── a stop at the robot is seen ───▶ Stopped
 *   │                    │                      ├──────── its task is over ────────▶ Done
 *   │                    │                      └─ answered while its task runs on ─▶ Detached
 *   │                    │                           (then Replaced, Stopped or Done like Owning)
 *   │                    ├──refused──▶ Refused        (whatever held the robot before still does)
 *   │                    ├──no answer─▶ Lost          (it may hold the robot: treated as unfollowed)
 *   │                    └──accepted after a stop──▶ Stopped
 *   └──never sent──▶ Dropped    (replaced while queued, cancelled, or a stop came first)
 * ```
 *
 * A Detached call holds the robot like an Owning one, at the user's request, and is healthy: nothing
 * that happens to another call stops it. It differs in two ways. Its call is over, so the end of its
 * motion has no tool call left to answer: once a heartbeat sent after it detached shows no task and
 * no movement, the fast path reads how the task ended and reports it here ([ended]), and the model
 * hears of it as a late result (a trusted note; see below). And once its answer is posted the
 * provider has nothing left to cancel: a cancel for its id is not a robot call's any more ([cancel]
 * returns null).
 *
 * A late result is told once, and only for the motion that still held the robot when it ended: not
 * after any stop, not once the gateway accepted another command, not for a cancelled call, not after
 * the user's stop or with the connection it was answered on gone. Like any result it is aloud (the
 * model gets a turn and the stall guard watches) unless it asks for nothing, and it waits for a
 * command on its way: when the gateway accepts that one, the old motion's end is not the model's
 * business any more and is not told at all.
 *
 * `robot_gesture` is not a task: it goes Queued, Submitting, Done or Refused, never holds the robot
 * and is always answered at once and aloud.
 *
 * Beside the phase: [Call.cancelled] (the provider stopped waiting; the call is never answered),
 * the stop fence ([generation]: a call stamped before a stop is never sent after it, and an answer
 * that asks for a next step or says its motion goes on turns into `ROBOT_STOPPED`), and the user's
 * stop latch (kept by the fast path: robot calls are refused before they get here until the user
 * says something new).
 *
 * ## Two kinds of stop
 *
 * A stop is the phone's own (the user's, the model's `robot_stop`, a lifecycle stop, one owed here:
 * [stop], [resolve]) or one made at the robot itself (its stop button or dashboard, a reset or mode
 * change there, its watchdog, another client). Both move the same fence. The phone learns of the
 * second kind from the gateway's stop counter, which every answer carries and which every such stop
 * advances. [epoch] is the counter this phone caused or accepted; every counter an answer shows goes
 * through [witness], and a counter other than [epoch] is a stop at the robot. The phone advances the
 * counter itself in two ways, by its stops and by starting a recovery, and the answer to each names
 * the advanced value ([confirmed], [submitted]); until that answer is in, a counter seen elsewhere
 * (a heartbeat that overtook it) is not judged. A stop at the robot sends no stop and counts among
 * no stops to acknowledge ([stopsIssued]); it is reported as [Effects.halted], for the fast path to
 * close the stop latch and tell the model.
 *
 * Two debts are carried between events:
 * - [orphan]: the robot is, or may be, moving under a task nobody answers for (its poll failed, its
 *   call was cancelled, or the answer to its submit was lost). It is paid by a stop or by
 *   the gateway accepting a later task command (that replaces the task there), by nothing else.
 * - [parked]: answers of task calls that are over while a later task command is still on its way.
 *
 * Both wait for a later task command that is queued and still to be sent, or on the wire. While
 * there is one, its outcome decides; the moment there is none ([resolve]), an owed stop is sent and
 * the parked answers are released aloud. The stop waits for a command somebody still wants
 * ([successor]: not cancelled); the answers wait for any command on the wire ([heir]), because a
 * cancelled one can still replace the task at the gateway.
 *
 * ## What each event does
 *
 * | Event | Who holds the robot afterwards | Stop | Answer |
 * |---|---|---|---|
 * | [accept] a newer task call | unchanged | none | older task calls still Queued will be Dropped; nothing held is touched |
 * | [launch] refuses to send (Dropped) | unchanged | none | replaced while queued: quiet `preempted`; stop came first: `ROBOT_STOPPED`; cancelled: none |
 * | [submitted] Accepted | this call; the previous holder is Replaced | owed stop cancelled (the task was replaced at the gateway); if this call was cancelled meanwhile it is an orphan at once | parked answers are released quietly; this call answers when its task ends |
 * | [submitted] Accepted, a stop was issued while it was on the wire | nobody (Stopped): the stop reached the gateway after it, or the gateway refused it | none | answers when its task ends |
 * | [submitted] Refused | unchanged | none of its own; debts fall due if nothing else is on its way | its refusal, aloud |
 * | [submitted] Lost (transport error, unusable answer) | unknown: it becomes the orphan | owed | its failure, aloud |
 * | [followed] Over (the gateway says the task is done) | nobody if it held the robot | none (a cancelled holder keeps its debt) | holder: its result, aloud; Replaced: quiet |
 * | [followed] Lost (the poll failed) | unchanged; if it held the robot it is the orphan | owed | holder: the failure, aloud; Replaced: quiet `preempted` |
 * | [followed] Detached (a loop was started, or the task still runs when the wait ended) | unchanged: a holder is Detached and holds on | none (a cancelled holder keeps its debt) | "looping" or "still executing", aloud; `ROBOT_STOPPED` when a stop ended the call first; Replaced: quiet `preempted` |
 * | [cancel] Owning | unchanged; it is the orphan | owed | none, ever |
 * | [cancel] Submitting | unchanged | sent as soon as nothing else is at stake (no healthy holder, no successor); otherwise decided when its submit resolves (Accepted or Lost: orphan; Refused: nothing) | none |
 * | [cancel] Queued | unchanged; the call will be Dropped | none of its own: it has done nothing at the gateway. A stop already owed that was waiting for this command is sent now | none |
 * | [cancel] Replaced, Stopped, over | unchanged | none | none (a parked answer is dropped) |
 * | [stop] (user, lifecycle, model, or one owed here) | nobody: the holder is Stopped | this is the stop; the debt is cleared | calls stamped before it are Dropped when taken; parked answers are released |
 * | [witness] of a counter other than [epoch], nothing of the phone's unanswered (a stop at the robot) | nobody: the holder is Stopped | none: the robot is stopped already. A debt for a task the gateway accepted is cleared, because every such stop ends it | as for [stop]; `halted` is reported |
 * | [witness] while a stop of the phone's is unanswered or a task command is on the wire | unchanged | none | nothing yet: judged when [confirmed], [stopLost] or [submitted] comes. Meanwhile, with a stop unanswered, no command is launched ([check]) and no result asks for a next step ([unstopped]) |
 * | [witness] of a counter other than [epoch] after a command got no usable answer | nobody | the stop owed for that command is sent | as for [stop]; not reported as a stop at the robot, because the lost command (a recovery) may have advanced the counter itself |
 * | [confirmed] (the phone's stop is acknowledged) or [submitted] Accepted with the counter in the gateway's answer | as the row of [submitted] says | none | [epoch] takes that counter; a later one seen meanwhile is a stop at the robot |
 * | [drop] (connection gone) | unchanged until the stop that follows | the caller stops | none: every call is cancelled |
 *
 * The same events while the holder is Detached:
 *
 * | Event | Who holds the robot afterwards | Stop | Answer |
 * |---|---|---|---|
 * | [cancel] of its id after its answer was posted | unchanged | none | none: the call is not pending, the cancel is not taken (null) |
 * | [cancel] of its id while its answer is parked behind a command on its way | unchanged; it is the orphan, like a cancelled Owning call | owed | none: the parked answer is dropped |
 * | [ended] (a heartbeat sent after it detached shows no task and no movement; the task's record says how it ended, and without the record nobody knows) | nobody: it is Done | none | its late result, once: aloud for a fall, a walk that ended or stopped short, a stop made at the robot and an end nobody can explain; quiet for a routine that just finished. Only a result read from the record asks for a next step |
 * | [ended] again, or for a call that is not the Detached holder (stopped, replaced, already told) | unchanged | none | none |
 * | [ended] with nothing to tell (the gateway replaced the task), for a cancelled call, after the user's stop or without its connection | nobody: it is Done | none | none |
 * | [ended] while a later command is on its way | nobody: it is Done | none | the late result waits for that command: accepted, it is dropped; refused or never sent, it is told aloud; lost, the owed stop drops it |
 * | [accept], [cancel] or [launch] drop of another call that was never sent | unchanged | none | none for the Detached call: it has its answer |
 * | [submitted] Accepted for a later command | that command; the Detached call is Replaced | none | none for the Detached call; a held-back answer of it is released quietly |
 * | [submitted] Refused for a later command | unchanged: it holds on | none | the refusal, aloud |
 * | [submitted] Lost for a later command | unknown | owed, as for any lost submit | the failure, aloud |
 * | [cancel] of a later command on the wire | unchanged | none now; that command's outcome decides (Accepted or Lost: orphan; Refused: nothing) | none |
 * | [stop] (user, model, lifecycle, picture lost, lock, standby) | nobody: it is Stopped | this is the stop | none of its own, and no late result: what the gateway reports for it afterwards is dropped. An answer of it that the model does not have yet (held back for a command on its way, or waiting to be sent) is `ROBOT_STOPPED` |
 * | a stop at the robot is seen ([witness]) | nobody: it is Stopped | none | its end is told once, as that stop (a late result with `halt`); what its record says is not told any more. With its answer still held back for a command on its way, that answer is the one that tells it (`ROBOT_STOPPED`) |
 * | [drop] (connection gone) | unchanged until the stop that follows | the caller stops | none, and no late result |
 *
 * "Owed" means: sent now when there is no [successor], else left to its outcome. "Aloud" means
 * `reply` (the driver sends `response.create` and arms the stall guard from the result's follow);
 * an aloud answer is parked while there is an [heir] and becomes quiet when the gateway accepts it.
 * After a stop an aloud answer that asked for a next step, or said the motion goes on ("looping",
 * "still executing"), is `ROBOT_STOPPED` and arms nothing: [unstopped] is the one test for both.
 * Parked answers are released newest first, so the answer of the task that held the robot is the
 * last one the model is asked about and the one the guard watches.
 *
 * ## Invariants (checked exhaustively)
 *
 * - I1 no orphan motion: a task the gateway runs is held by a healthy call (followed, or Detached
 *   and known here as such), or a stop was issued and is still to arrive, or a command on its way
 *   will decide.
 * - I2 no wrong stop: no stop is owed because of a call that does not hold the robot while a
 *   different, healthy call (followed or Detached) does; an owed stop never fences a command that
 *   was to replace the task.
 * - I3 cancel honoured: a cancelled call never keeps the robot.
 * - I4 order: the gateway sees commands in the order they were accepted here and never one that
 *   was dropped.
 * - I5 voice: the task that held the robot to its end is answered aloud, once; a task the gateway
 *   replaced is answered quietly; a cancelled call is not answered; every other call is answered.
 *   The same for a motion that outlived its call: when it ends by itself while it still holds the
 *   robot, its end is told exactly once, as a late result; never after a stop, a replacement, a
 *   cancel, the user's stop or the loss of its connection, and never twice however many reports of
 *   its end arrive (heartbeats, the task's record, in any order).
 * - I6 state: [active] names a pending call while one moves or is about to move the robot, and
 *   [detached] names the answered call whose motion holds the robot, until its end was reported.
 * - I7 stop at the robot: once an answer showed a stop made at the robot, no call from before it is
 *   sent, no result of such a call asks the model to go on or says its motion goes on, and no late
 *   result of such a motion is told except, once, the stop itself; this holds from the moment the answer is taken in, also
 *   while it cannot be judged yet. The phone sends no stop for it. Nothing but such a stop is read as
 *   one: not the phone's own stop, not a recovery's own advance, whichever answer shows them first.
 *   An answer that showed such a stop is acted on by the time nothing of the phone's is unanswered,
 *   unless a stop of the phone's own landed after it.
 */
internal class RobotOwnership<R>(private val notice: ((Call) -> R)? = null) {
    enum class Phase { Queued, Submitting, Owning, Detached, Replaced, Stopped, Refused, Lost, Dropped, Done }

    /** How the gateway took a submitted command. [Lost]: no usable answer came back, so it may or may not run. */
    enum class Sent { Accepted, Refused, Lost }

    /** How following a started task ended. [Over]: the gateway reports it done. [Lost]: the poll failed. [Detached]: it is answered while it runs on (a loop, or the wait ended first). */
    enum class End { Over, Lost, Detached }

    /** Why a queued call is not sent. */
    enum class Drop { Unconfirmed, Replaced, Stopped }

    class Call(val generation: Long, val id: String, val tool: String, val task: Boolean, val stopGeneration: Long, val args: Any? = null) {
        var phase = Phase.Queued
            internal set
        /** The provider stopped waiting. Read without the lock by the long-poll's cancel check. */
        @Volatile var cancelled = false
            internal set
        /** A newer task call was accepted here while this one was still Queued: it is not sent. */
        var superseded = false
            internal set
        /** The gateway's id of the task this call started, kept by the caller to read how the task ended. */
        @Volatile var taskId = ""
        /**
         * The gateway's `stop_epoch` in its answer accepting that task, or -1: a later one means the robot was stopped there since.
         * It is the value after the request took effect, so the advance a recovery makes by starting is already in it.
         */
        @Volatile var epoch = -1L
    }

    /**
     * An answer to post now. [aloud]: the model is asked to go on from it. [late]: the call was
     * answered long ago (Detached) and this is how its motion ended, so there is no call to answer.
     */
    class Release<R>(val call: Call, val answer: R, val aloud: Boolean, val late: Boolean = false, val halt: Boolean = false)

    /**
     * What a transition asks the fast path to do: send a stop ([stop] is its reason), then post [answers] in order.
     * [halted]: a stop made at the robot was observed in this transition ([witness]); the stop fence already moved.
     */
    class Effects<R>(val stop: String?, val answers: List<Release<R>>, val halted: Boolean = false)

    private class Parked<R>(val call: Call, val answer: R, val late: Boolean = false)

    /** Bumped by every stop, the phone's own and one made at the robot. A call stamped with an older value is never sent. */
    var generation = 0L
        private set
    /**
     * The gateway's stop counter as this phone caused or accepted it, or null before the first answer: the value in the
     * answer to its own stop, in the gateway's answer accepting a task (a recovery's own advance is in it), and whatever
     * an answer showed once it was judged ([witness]).
     */
    var epoch: Long? = null
        private set
    /** The newest stop counter any answer of the gateway showed. Other than [epoch] only while it cannot be judged yet. */
    var newest: Long? = null
        private set
    /** The phone's own stops, and the newest one the gateway acknowledged ([confirmed]). A stop made at the robot is not among them. */
    var stopsIssued = 0L
        private set
    var stopsAcked = 0L
        private set
    /** Stop requests of this phone that left and have neither been answered nor given up ([stopLeft]). */
    private var stopsOnWire = 0
    private var halted = false
    private val calls = LinkedHashMap<String, Call>()
    private val queue = ArrayDeque<Call>()
    /** The call taken off [queue] whose submit has not resolved: Queued until [launch], then Submitting. */
    private var sending: Call? = null
    /** The task call the gateway accepted last. It holds the robot while it is Owning or Detached; a Detached one is no longer in [calls]. */
    private var last: Call? = null
    /** Why a stop is owed for a task nobody follows (the reason it is sent with), or null. */
    private var orphan: String? = null
    /** A command got no usable answer since the last stop and no later one was accepted: it may run at the gateway, under a counter it advanced itself. */
    private var unsure = false
    private val parked = ArrayList<Parked<R>>()
    private var closed = false
    private var owed: String? = null
    private val out = ArrayList<Release<R>>()
    /** The answered motion a stop at the robot just ended, to be told with [notice]. */
    private var halt: Call? = null

    /** Calls not answered yet. */
    val pending: Int get() = calls.size
    fun known(id: String): Boolean = id in calls

    /** A call from the model was taken in: it waits its turn to be sent. */
    fun accept(call: Call): Effects<R> {
        calls[call.id] = call
        // Only a call that was not sent can be replaced here; one on the wire or running is the gateway's to replace.
        if(call.task) for(older in waiting()) if(older.task && older.phase == Phase.Queued) older.superseded = true
        queue.addLast(call)
        return effects()
    }

    /** The oldest call not sent yet, or null. One at a time: the caller holds the submit order until [dropped] or [submitted]. */
    fun take(): Call? = queue.removeFirstOrNull()?.also { sending = it }

    /** Why [call] must not be sent, or null. [unconfirmed]: a stop is out that the gateway has not acknowledged. */
    fun check(call: Call, unconfirmed: Boolean): Drop? = when {
        unconfirmed -> Drop.Unconfirmed
        call.task && call.superseded -> Drop.Replaced
        closed || call.cancelled || call.stopGeneration != generation -> Drop.Stopped
        // The gateway's counter moved while a stop of this phone is unacknowledged: whether that stop moved it or one made at the robot
        // did is known when the acknowledgement is in ([witness]). A command sent now would be planned under a counter nobody has judged.
        newest != epoch -> Drop.Unconfirmed
        else -> null
    }

    /** [call] goes on the wire now, unless [check] says otherwise. */
    fun launch(call: Call, unconfirmed: Boolean): Drop? = check(call, unconfirmed) ?: null.also { call.phase = Phase.Submitting }

    /** [call] was not sent ([launch] refused, or its preparation failed); [quiet]: its answer asks the model for nothing. */
    fun dropped(call: Call, answer: R, quiet: Boolean): Effects<R> {
        if(sending === call) sending = null
        call.phase = Phase.Dropped
        finish(call, answer, quiet)
        return effects()
    }

    /** The submit of [call] resolved. [answer] is its final answer when there is nothing to follow (refused, lost, a gesture). */
    fun submitted(call: Call, sent: Sent, answer: R?, accepted: Long? = null): Effects<R> {
        if(sending === call) sending = null
        // The counter in the gateway's answer accepting a task is this phone's doing: a recovery advances it by starting.
        if(sent == Sent.Accepted && accepted != null) agree(accepted)
        if(!call.task) {
            call.phase = if(sent == Sent.Accepted) Phase.Done else Phase.Refused
            if(answer != null) finish(call, answer, quiet = false)
            return effects()
        }
        when(sent) {
            // A stop was issued while it was on the wire: it reached the gateway after this command, or the gateway refused the command.
            Sent.Accepted -> if(closed || call.stopGeneration != generation) call.phase = Phase.Stopped else {
                last?.takeIf(::holds)?.phase = Phase.Replaced
                last = call; call.phase = Phase.Owning
                // The gateway replaced whatever ran: nothing is left to stop, and what ended before is not the model's business any more.
                orphan = null; unsure = false
                // A late result held back for this command is dropped: no call waits for it, and the model has moved on.
                for(old in parked) if(!old.late) emit(old.call, old.answer, aloud = false)
                parked.clear()
                // Cancelled while its answer was on the way: it holds the robot with nobody waiting for it.
                if(call.cancelled) orphan = "provider_cancel"
            }
            Sent.Refused -> call.phase = Phase.Refused
            Sent.Lost -> {
                call.phase = Phase.Lost
                if(call.stopGeneration == generation) { orphan = "submit_unconfirmed"; unsure = true }
            }
        }
        if(answer != null) finish(call, answer, quiet = false)
        return effects()
    }

    /** Following the started task of [call] ended as [end]; [quiet]: the answer asks the model for nothing. */
    fun followed(call: Call, end: End, answer: R, quiet: Boolean): Effects<R> {
        val holds = holds(call)
        when(end) {
            // A cancelled holder stays the orphan it became in [cancel] whatever its last poll said: that poll was cut short.
            End.Over -> if(holds) call.phase = Phase.Done
            End.Lost -> if(holds && !call.cancelled) orphan = "task_poll_failed"
            // Otherwise the model is told the task runs on, and it does: the call ends here, its hold on the robot does not.
            End.Detached -> if(holds && !call.cancelled) call.phase = Phase.Detached
        }
        finish(call, answer, quiet)
        return effects()
    }

    /**
     * A report that left after [call] was seen [detached] says its motion is over at the gateway (a
     * heartbeat with no task and no movement, the task's own record). A report asked for earlier says
     * nothing about it, which is why the caller names the call it asked about.
     *
     * [answer] is its late result, or null when there is nothing to tell (the gateway replaced the
     * task). [quiet]: it asks the model for nothing. [barred]: the caller may not speak for the call
     * now (the user's stop latch is set, or the connection it was answered on is gone).
     *
     * Only the motion that still holds the robot has an end to tell, and it is told once: a call that
     * was stopped, replaced or already reported is left alone, whatever arrives for it.
     */
    fun ended(call: Call, answer: R?, quiet: Boolean, barred: Boolean): Effects<R> {
        // While the gateway's counter is undecided nothing is made of the report: the next one comes when it is known what the counter showed.
        if(last === call && call.phase == Phase.Detached && !undecided()) {
            call.phase = Phase.Done
            if(answer != null && !closed && !barred && !call.cancelled && call.stopGeneration == generation) when {
                quiet -> out.add(Release(call, answer, aloud = false, late = true))
                // A command on its way decides, as for any result: accepted, the model has moved on.
                heir(call) != null -> parked.add(Parked(call, answer, late = true))
                else -> out.add(Release(call, answer, aloud = true, late = true))
            }
        }
        return effects()
    }

    /** The provider stopped waiting for [id]; null when no such call is pending (an answered one included, Detached or not). */
    fun cancel(id: String): Effects<R>? {
        val call = calls[id] ?: return null
        call.cancelled = true
        if(parked.removeAll { it.call === call }) calls.remove(id)
        when {
            closed || !call.task || call.stopGeneration != generation -> {}
            // Owning, or Detached with its answer still held back: the provider will never hear of it, so it may not keep the robot.
            holds(call) -> orphan = "provider_cancel"
            // Queued: it did nothing at the gateway, so dropping it ([check]) is all there is to do. Whatever runs there
            // is another call's and stays as it is; a stop that was owed before and waited for this command falls due in [resolve].
            // On the wire: it may come to hold the robot; [resolve] decides now and after every later event.
        }
        return effects()
    }

    /** A stop is being issued (by the caller): nobody holds the robot from here on, and nothing stamped before it starts. */
    fun stop(): Effects<R> {
        fence()
        return effects()
    }

    /**
     * An answer of the gateway (a heartbeat, a state, a task's record, the answer to a command) showed stop counter [seen].
     * This is the one place where "the robot was stopped at the robot" is decided, for every answer alike.
     *
     * Answers are compared by value, not by the order they arrive in: one older than the newest seen is stale and changes
     * nothing. [reset]: no counter is trusted from before (the gateway could not be reached, or it named its current counter
     * while refusing a command), so a lower one is taken too; it means the gateway restarted and whatever ran there is gone.
     *
     * A counter other than [epoch] is a stop made at the robot (its stop button or dashboard, a reset or mode change
     * there, the watchdog, another client), unless a command of this phone that advances the counter by itself is still
     * unanswered: a stop that is not acknowledged, or a task command on the wire (a recovery advances it by starting). Then
     * nothing is decided until that answer is in ([confirmed], [submitted]) and names the counter this phone caused; what
     * was seen is compared with that.
     *
     * A stop at the robot goes through the stop fence like the phone's own stops ([generation] moves, the holder is Stopped,
     * nothing stamped before it is sent, parked answers are released, no late result is told), with these differences: no
     * stop is sent, because the robot is stopped already and a stop would advance the counter again; [Effects.halted] tells
     * the caller, which closes the user's stop latch and tells the model; and an answered motion that still held the robot
     * (Detached) has its end told here, once, as [notice] says it (a [Release] with `halt`).
     *
     * One case is not called a stop at the robot: a command got no usable answer since the last stop. It may be what advanced
     * the counter (a recovery does by starting) and may run with nobody following it, so the stop owed for it is sent like
     * for any lost command, and that is all that is said.
     */
    fun witness(seen: Long, reset: Boolean = false): Effects<R> {
        if(reset || newest.let { it == null || seen >= it }) newest = seen
        return effects()
    }

    /** A stop request of this phone leaves for the gateway. Until it is answered ([confirmed]) or given up ([stopLost]) it may advance the counter at any moment. */
    fun stopLeft() { stopsOnWire++ }

    /** The gateway acknowledged this phone's stops up to number [stops] ([stopsIssued] when the request left); its answer showed counter [seen]. */
    fun confirmed(stops: Long, seen: Long?): Effects<R> {
        if(stopsOnWire > 0) stopsOnWire--
        if(stops > stopsAcked) stopsAcked = stops
        if(seen != null) agree(seen)
        return effects()
    }

    /**
     * A stop request got no answer. Whether it reached the gateway is not known. While a stop is unacknowledged it is sent again and
     * that answer will tell; once every stop is acknowledged, an advance this request made is taken for a stop at the robot, which
     * errs on the side of the robot staying stopped.
     */
    fun stopLost(): Effects<R> {
        if(stopsOnWire > 0) stopsOnWire--
        return effects()
    }

    /** The connection that asked is gone: nobody is answered, and a motion that outlived its call has nobody to report to. The caller stops the robot. */
    fun drop() {
        for(call in calls.values) call.cancelled = true
        last?.takeIf { it.phase == Phase.Detached }?.cancelled = true
        calls.clear(); parked.clear()
    }

    /** Robot mode is over for this session: nothing is decided here any more; the caller sends the last stop. */
    fun close() {
        drop(); closed = true; fence()
    }

    /**
     * A result of a call stamped [stopGeneration] may still ask the model to go on, or say that its motion goes on: no stop came since, the phone's own or one seen made
     * at the robot, and the gateway's counter is not waiting to be judged while a stop of this phone is unanswered. In that last case a
     * stop is out anyway, and the counter may show one made at the robot on top of it ([witness]).
     */
    fun unstopped(stopGeneration: Long): Boolean = stopGeneration == generation && !undecided()

    /** The gateway's counter moved and a stop of this phone is unanswered: which of the two moved it is known when that answer is in. */
    private fun undecided(): Boolean = newest != epoch && (stopsAcked < stopsIssued || stopsOnWire > 0)

    /** [call] is the task the gateway accepted last, no stop came since and its motion is not known to be over: it holds the robot. */
    fun holds(call: Call): Boolean = last === call && (call.phase == Phase.Owning || call.phase == Phase.Detached)

    /**
     * The answered call whose motion still holds the robot (a looping routine, a task past its wait), or
     * null. It counts as moving like [active], and is what a heartbeat's report is asked about ([ended]).
     */
    fun detached(): Call? = last?.takeIf { it.phase == Phase.Detached }

    /** What comes back for [call] is still the robot's: no later task was accepted by the gateway. */
    fun speaksFor(call: Call): Boolean = last === call

    fun replaced(call: Call): Boolean = call.phase == Phase.Replaced

    /**
     * The task call under way, for what is shown and for "is it moving": the newest pending one that
     * is still to be sent, on the wire, or was accepted by the gateway and not replaced there. A task
     * a stop was issued for counts until its call ends, so a second stop still finds something to stop.
     */
    fun active(): Call? = calls.values.lastOrNull {
        it.task && parked.none { held -> held.call === it } && when(it.phase) {
            Phase.Queued -> !it.superseded
            Phase.Submitting, Phase.Owning, Phase.Stopped -> true
            else -> false
        }
    }

    private fun waiting(): List<Call> = listOfNotNull(sending) + queue

    /**
     * The newest task command, other than [except], that is on the wire or queued and still to be sent.
     * While there is one, nobody knows yet whether the gateway replaces the task that runs.
     */
    private fun heir(except: Call?): Call? = if(closed) null else waiting().lastOrNull {
        it.task && it !== except && it.stopGeneration == generation &&
            (it.phase == Phase.Submitting || it.phase == Phase.Queued && !it.superseded && !it.cancelled)
    }

    /** The newest task command on its way that somebody still waits for: once the gateway accepts it, it has the robot and is followed. */
    private fun successor(): Call? = if(closed) null else waiting().lastOrNull {
        it.task && !it.cancelled && it.stopGeneration == generation && (it.phase == Phase.Submitting || it.phase == Phase.Queued && !it.superseded)
    }

    /** A task holds the robot and nothing is owed for it: its call follows it, or was answered while it runs on (Detached). */
    private fun healthy(): Boolean = last?.let(::holds) == true && orphan == null

    /** [own]: the phone sends this stop itself, so it counts among the stops the gateway has to acknowledge. */
    private fun fence(own: Boolean = true) {
        generation++
        if(own) stopsIssued++
        last?.takeIf(::holds)?.phase = Phase.Stopped
        orphan = null; unsure = false
    }

    /** The gateway's counter [seen] is this phone's own doing. */
    private fun agree(seen: Long) {
        if(epoch.let { it == null || seen > it }) epoch = seen
        if(newest.let { it == null || seen > it }) newest = seen
    }

    /** A command of this phone that advances the gateway's counter by itself is unanswered: what the counter shows cannot be judged yet. */
    private fun unanswered(): Boolean = stopsAcked < stopsIssued || stopsOnWire > 0 || sending?.let { it.task && it.phase == Phase.Submitting } == true

    /** Compares the newest counter seen with [epoch] once nothing of this phone's is unanswered; a difference is a stop made at the robot ([witness]). */
    private fun judge() {
        val seen = newest ?: return
        if(unanswered()) return
        val known = epoch
        epoch = seen
        if(known == null || known == seen || closed) return
        // A command whose answer was lost may be what advanced the counter (a recovery does by starting) and may run on, followed by nobody.
        // Nobody can tell that from a stop at the robot, so nothing is claimed: the stop owed for that command is sent, as for any lost one.
        if(unsure) { owed = owed ?: "submit_unconfirmed"; fence(); return }
        halted = true
        val told = last?.takeIf { it.phase == Phase.Detached && !it.cancelled && calls[it.id] !== it }
        fence(own = false)
        if(told != null && notice != null) halt = told
    }

    private fun emit(call: Call, answer: R, aloud: Boolean) {
        if(calls.remove(call.id) === call) out.add(Release(call, answer, aloud))
    }

    /** Routes the final [answer] of [call]. */
    private fun finish(call: Call, answer: R, quiet: Boolean) {
        // A call dropped with its connection, or one the provider gave up on, has nobody to answer.
        if(calls[call.id] !== call) return
        if(call.cancelled) { calls.remove(call.id); return }
        when {
            !call.task -> emit(call, answer, aloud = true)
            quiet || call.phase == Phase.Replaced -> emit(call, answer, aloud = false)
            heir(call) != null -> parked.add(Parked(call, answer))
            else -> emit(call, answer, aloud = true)
        }
    }

    /** Ends every transition: with no command on its way any more, what was left to it falls due. */
    private fun resolve() {
        if(closed) { orphan = null; parked.clear(); return }
        if(successor() == null) {
            // A cancelled command on the wire may come to hold the robot. Next to a healthy task its own outcome decides
            // ([submitted]); with nothing else at stake the stop goes out now and fences it.
            val cancelled = sending?.let { it.task && it.phase == Phase.Submitting && it.cancelled && it.stopGeneration == generation } == true
            val reason = orphan ?: "provider_cancel".takeIf { cancelled && !healthy() }
            if(reason != null) { owed = owed ?: reason; fence() }
        }
        if(heir(null) != null) return
        for(held in parked.asReversed()) if(!held.late) emit(held.call, held.answer, aloud = true)
        // A late result comes after its own call's answer, and is only true while no stop came since its motion was accepted.
        for(held in parked) if(held.late && held.call.stopGeneration == generation) out.add(Release(held.call, held.answer, aloud = true, late = true))
        parked.clear()
    }

    private fun effects(): Effects<R> {
        judge()
        resolve()
        // After the answers the stop released: the news of the stop is the last word on the motion.
        halt?.let { out.add(Release(it, notice!!(it), aloud = true, late = true, halt = true)) }
        return Effects(owed, out.toList(), halted).also { owed = null; out.clear(); halted = false; halt = null }
    }

    /** The whole state on one line, for logs and for the exhaustive test's state key. */
    override fun toString(): String {
        fun name(call: Call) = call.id + ":" + call.phase + (if(call.cancelled) "!c" else "") + (if(call.superseded) "!s" else "") + "@" + (generation - call.stopGeneration)
        return "calls=[" + calls.values.joinToString(",", transform = ::name) + "] queue=[" + queue.joinToString(",") { it.id } + "] sending=" + (sending?.let(::name) ?: "-") +
            " last=" + (last?.let(::name) ?: "-") + " orphan=" + (orphan ?: "-") + " parked=[" + parked.joinToString(",") { it.call.id } + "]" +
            (if(unsure) " unsure" else "") + " epoch=" + (epoch ?: "-") + (newest?.let { seen -> epoch?.let { "%+d".format(seen - it) } } ?: "") + " stops=" + (stopsIssued - stopsAcked) + "+" + stopsOnWire + (if(closed) " closed" else "")
    }

}

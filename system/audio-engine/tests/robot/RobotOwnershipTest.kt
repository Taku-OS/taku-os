// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import java.security.MessageDigest

/**
 * Every ordering of what can happen to two or three robot task calls, run against [RobotOwnership]
 * and a small gateway, with the invariants of [RobotOwnership] checked after every step and when
 * nothing is left to happen. No threads, no clock: one event at a time, in every causally possible
 * order. A state reached by different orders is explored once; the orderings are still all counted.
 *
 * The gateway here is the part of `uno-q-live-agent/sim_mcu/robot_gateway.py` that matters for
 * ownership: an accepted task command preempts the task that runs, a refused one leaves it running,
 * a stop ends it and advances the stop epoch, and a command planned under an older epoch is refused.
 * `play_motion` can also refuse after it preempted (the MCU rejects the routine): then nothing runs
 * and the old task reports `preempted` ("refuseAfterPreempt" below). A task runs there until it
 * ends, is replaced or is stopped, whether or not the phone still waits for it.
 *
 * The worker of a call is the one in `RobotFastPath.next`: take the head of the queue, check, launch,
 * send, hand the outcome to the model, follow the task, hand its end to the model. The request
 * reaching the gateway and its answer reaching the phone are two events, so everything else can
 * happen in between; either of them can be lost instead. Following ends in one of four ways: the
 * task's end is polled, the poll fails, the call is a looping routine and is answered as started
 * ("loopAnswer"), or the wait runs out while the task still runs ("budget"). After the last two the
 * call is answered and its motion goes on. The phone hears of its end from two reports, each asked
 * for while the gateway runs nothing and each arriving later, after any other event and in either
 * order: a heartbeat, from which only the robot's state is known ("beat", "beatArrive": fallen, or
 * just no longer running), and the task's own record ("read", "readArrive": how it really ended).
 * With [Bounds.stale] the wait's last "running" answer can also be one made before the task ended
 * (by itself, replaced or stopped) that arrives after ("budget(old)"); the call of a task the gateway
 * replaced meanwhile is then answered quietly as replaced, as `RobotFastPath.follow` does.
 * `RobotFastPath` asks for the record when the heartbeat came back, so what it does is one of these
 * orderings; the model [RobotOwnership.ended] is checked against all of them.
 *
 * The robot can also be stopped at the robot itself, which the phone never asked for ("remoteStop": its stop
 * button or dashboard; "watchdogStop": its watchdog, while a task runs). The gateway's stop counter advances
 * and the running task ends. The phone learns of it from the counter in an answer, and every answer carries
 * the counter of the moment it was made: a heartbeat, a task's record, a poll (also one made before the stop
 * that arrives after it, "poll(old)"), the state read before a command is sent, the answer accepting or
 * refusing a command, a stop's acknowledgement. They arrive in any order, stale ones included. A recovery
 * ("accept(recover)") advances the counter by being accepted, and so does each of the phone's own stops;
 * neither is a stop at the robot, whichever answer shows the advance first. This file keeps the truth (which
 * counters stops at the robot left, [World.unseen]) apart from what [RobotOwnership.witness] decides, and I7
 * compares them.
 *
 * What says a task is rightfully running is kept by this file from the events themselves, not read
 * from the model: a task the gateway runs is healthy when its call was not cancelled, no stop was
 * issued since it was sent, and it is being followed or was answered while running.
 *
 * With [Bounds.stopFlight] a stop is not applied the moment the phone issues it: its request reaches
 * the gateway later ("stopArrive"), its acknowledgement later still ("stopAck"), and either can be
 * lost. As in `RobotFastPath`, while a stop is unacknowledged no heartbeat is taken in, a stop whose
 * try failed keeps new commands from being sent, and it is sent again once nothing of it is on the
 * wire ("retryStop"; on the phone the stop's own retries, then every heartbeat tick). Without it a
 * stop is applied and acknowledged in the step that issues it.
 *
 * Each configuration bounds a run (see `main`): how many calls, which of them may be looping
 * routines, how many cancels, how many lost requests, answers, polls and stops together, how many
 * waits may run out, and the user's stop, the model's stop and a connection loss at most once each.
 * `--stats` also prints the size of each configuration, `--only=<name>` runs one of them.
 */
private typealias OwnedCall = RobotOwnership.Call

private enum class Stage { Waiting, Taken, Wire, Answered, Following, Ended }

/** The answers that say the motion goes on after them: a looping routine answered when it starts, a task past its wait. */
private val GOES_ON = setOf("looping", "running")

private class Violation(message: String) : Exception(message)

private data class Step(val kind: String, val call: String = "", val arg: String = "") {
    override fun toString() = kind + (if(call.isEmpty()) "" else "($call${if(arg.isEmpty()) "" else ",$arg"})")
}

/**
 * What a run may contain. [losses] bounds lost requests, lost answers, failed polls and lost stops
 * together. [loops]: the calls that may also be a looping routine. [budgets]: how many waits may run
 * out with the task still running. [stopFlight]: stops travel (see the file comment). [reads]: the
 * task's record is also read on its own, beside the heartbeat. [remote]: how many stops are made at
 * the robot. [recovers]: the calls that may also be a recovery, which advances the gateway's stop
 * counter by being accepted. [stale]: a wait can also run out on a "running" answer that the task's
 * end has overtaken.
 */
private class Bounds(val name: String, val calls: List<String>, val cancels: Int, val losses: Int, val loops: Set<String> = emptySet(),
    val budgets: Int = 0, val stopFlight: Boolean = false, val userStop: Boolean = true, val modelStop: Boolean = true,
    val disconnect: Boolean = true, val outcomes: List<String> = listOf("arrived", "fallen"),
    val reads: Boolean = true, val remote: Int = 0, val recovers: Set<String> = emptySet(), val stale: Boolean = false) {
    /** Heartbeats are also followed for the stop counter they show, not only for an answered motion that ended. */
    val counters: Boolean get() = remote > 0 || recovers.isNotEmpty()
}

/** An answer on its way to the phone: the call it was asked about (or null), how that call's task had ended, and the gateway's stop counter when it was made. */
private class Report(val asked: OwnedCall?, val saw: String, val epoch: Long)

private class World(val bounds: Bounds) {
    val own = RobotOwnership<String> { "halted" }
    val calls = LinkedHashMap<String, OwnedCall>()
    val stage = LinkedHashMap<String, Stage>()
    /** The stop epoch a request on the wire was planned under. */
    val carried = HashMap<String, Long>()
    /** What the gateway answered to a request whose answer is still on its way: accepted or not. */
    val response = HashMap<String, Boolean>()
    /** Calls whose request left the phone, in that order, and those the gateway accepted, in that order. */
    val sent = ArrayList<String>()
    val accepted = ArrayList<String>()
    // The gateway.
    var epoch = 0L
    var holder: String? = null
    /** Per accepted call: "running", or how its task ended. */
    val tasks = LinkedHashMap<String, String>()
    // What the model was told, per call: "aloud:<answer>" or "quiet:<answer>".
    val answers = LinkedHashMap<String, String>()
    var cancels = 0; var losses = 0
    var userStopped = false; var modelStopped = false; var disconnected = false
    var owedStops = 0
    /** Commands whose submit ended without an answer since the last stop: any of them may be what the gateway runs. */
    val unconfirmed = ArrayList<String>()
    /** Calls that are looping routines. */
    val loops = HashSet<String>()
    /** Calls answered while their task ran on at the gateway: a started loop, a wait that ran out. */
    val answeredRunning = LinkedHashSet<String>()
    /** Calls sent before a stop was issued: whatever they run is to be stopped. */
    val fenced = HashSet<String>()
    var budgets = 0
    /** A heartbeat on its way back: the call the phone asked about when the gateway ran nothing (else null), and the stop counter it shows. */
    var beat: Report? = null
    /** The same for a read of the task's record. */
    var read: Report? = null
    /** Calls that are a recovery. */
    val recovers = HashSet<String>()
    /** The stop counter in the gateway's answer to a command, while that answer is on its way. */
    val shown = HashMap<String, Long>()
    /** The gateway's stop counter when a task ended. */
    val doneAt = HashMap<String, Long>()
    var remotes = 0
    /** The truth: the counters that stops made at the robot left, which the phone has not acted on or outdated by a stop of its own. */
    val unseen = ArrayList<Long>()
    /** The newest stop counter any answer has shown the phone. */
    var witnessed = 0L
    /** How often [own] reported a stop at the robot, and the calls the phone knew each time. */
    var halts = 0
    val halted = HashSet<String>()
    /** Counters left by stops of the phone's own whose acknowledgement was lost. */
    val stray = ArrayList<Long>()
    /** What the model was told about the end of a motion that outlived its call, per call: "aloud:<how>" or "quiet:<how>". */
    val late = LinkedHashMap<String, String>()
    // The phone's stops: how many it issued, the newest the gateway acknowledged, and whether the last try of an unacknowledged one failed.
    var issued = 0; var acked = 0; var stopFailed = false
    /** Stop requests on their way to the gateway and acknowledgements on their way back, each with the count of stops issued when it left; an acknowledgement also with the counter it shows. */
    val stopRequests = ArrayList<Int>()
    val stopAcks = ArrayList<Pair<Int, Long>>()
    /** A stop of the phone's was issued or acknowledged in the step under way. */
    private var ackedNow = false
    /** What the transitions of the step under way asked for. */
    private val pendingEffects = ArrayList<RobotOwnership.Effects<String>>()

    // The first heartbeat of a session shows the counter the gateway starts with.
    init { own.witness(0L) }

    /** An answer showing stop counter [seen] is taken in by the phone. */
    private fun witness(seen: Long) { if(seen > witnessed) witnessed = seen; pendingEffects.add(own.witness(seen)) }

    /** The phone holds an answer that shows a stop made at the robot and has not acted on it yet. */
    private fun evidence() = unseen.any { it <= witnessed }
    /** How many stops had been issued when a call was sent. */
    val sentUnder = HashMap<String, Int>()
    /** Set when a travelling stop ended a task whose command was sent after that stop was issued (observed, not an invariant). */
    var lateStop: String? = null

    private fun index(name: String) = bounds.calls.indexOf(name)
    private fun call(name: String) = calls.getValue(name)
    private fun viable(call: OwnedCall) = call.task && !call.superseded && !call.cancelled && call.stopGeneration == own.generation

    /**
     * The task of [name], which the gateway runs, is rightfully running: its call was not cancelled, no stop was issued since
     * it was sent, and it is followed with the authority to stop it or was answered while it ran on.
     */
    private fun healthy(name: String) = !call(name).cancelled && name !in fenced && (stage[name] == Stage.Following || name in answeredRunning)

    /** A stop the phone issued has still to reach the gateway: one is on its way, or the newest is unacknowledged and will be sent again. */
    private fun stopToCome() = stopRequests.isNotEmpty() || acked < issued && stopAcks.none { it.first == issued }

    /** A stop's try failed and no stop was acknowledged since: `RobotFastPath.stopUnconfirmed`. */
    private fun stopUnconfirmed() = acked < issued && stopFailed

    fun enabled(): List<Step> {
        val out = ArrayList<Step>()
        bounds.calls.firstOrNull { it !in calls }?.let {
            if(!userStopped && !disconnected && halts == 0) {
                out.add(Step("accept", it)); if(it in bounds.loops) out.add(Step("accept", it, "loop")); if(it in bounds.recovers) out.add(Step("accept", it, "recover"))
            }
        }
        // One submit at a time, as under RobotFastPath.submitOrder.
        if(stage.values.none { it == Stage.Taken || it == Stage.Wire || it == Stage.Answered } && stage.values.any { it == Stage.Waiting }) out.add(Step("take"))
        for((name, at) in stage) when(at) {
            Stage.Taken -> out.add(Step("launch", name))
            Stage.Wire -> {
                out.add(Step("arrive", name, "accept"))
                if(carried[name] == epoch) out.add(Step("arrive", name, "refuse"))
                if(carried[name] == epoch && holder != null) out.add(Step("arrive", name, "refuseAfterPreempt"))
                if(losses < bounds.losses) out.add(Step("loseRequest", name))
            }
            Stage.Answered -> { out.add(Step("respond", name)); if(losses < bounds.losses) out.add(Step("loseResponse", name)) }
            // A looping routine is answered as soon as the gateway took it; nothing is polled.
            Stage.Following -> if(name in loops) out.add(Step("loopAnswer", name)) else {
                if(tasks[name] != "running" || call(name).cancelled) out.add(Step("poll", name))
                else if(budgets < bounds.budgets) out.add(Step("budget", name))
                // The wait's last "running" answer was made before the task ended (by itself, replaced or stopped) and arrives after.
                if(bounds.stale && tasks[name] != "running" && !call(name).cancelled && budgets < bounds.budgets) out.add(Step("budget", name, "old"))
                // The poll's answer was made when the task ended, before a stop at the robot the phone has not seen: it shows the older counter.
                if(tasks[name] != "running" && doneAt.getValue(name) < epoch && witnessed < epoch) out.add(Step("poll", name, "old"))
                if(losses < bounds.losses) out.add(Step("pollFail", name))
            }
            else -> {}
        }
        // A looping routine ends by itself only in a fall.
        holder?.let { for(outcome in if(it in loops) listOf("fallen") else bounds.outcomes) out.add(Step("finish", it, outcome)) }
        // A stop made at the robot, while anything of the phone's is at stake; the watchdog's only while a task runs.
        if(remotes < bounds.remote && (own.pending > 0 || holder != null || own.detached() != null)) {
            out.add(Step("remoteStop")); if(holder != null) out.add(Step("watchdogStop"))
        }
        // The heartbeat and the read of the task's record: one that finds nothing running matters for an answered call, and a heartbeat
        // also when it shows a stop counter the phone has not seen; none leaves while a stop is unacknowledged.
        // A report that arrives while the phone cannot yet say what the counter showed is left unused, and asked for again afterwards
        // (every heartbeat does); here it is only asked for once that is settled, so that a run ends.
        val reportable = holder == null && own.detached() != null && acked == issued && !disconnected && own.unstopped(own.generation)
        if(beat == null && (reportable || bounds.counters && epoch > witnessed && acked == issued && !disconnected)) out.add(Step("beat"))
        if(beat != null) out.add(Step("beatArrive"))
        if(bounds.reads && read == null && reportable) out.add(Step("read"))
        if(read != null) out.add(Step("readArrive"))
        for(left in stopRequests.distinct()) { out.add(Step("stopArrive", arg = "$left")); if(losses < bounds.losses) out.add(Step("loseStop", arg = "$left")) }
        for((left, shows) in stopAcks.distinct()) { out.add(Step("stopAck", arg = "$left@$shows")); if(losses < bounds.losses) out.add(Step("loseStopAck", arg = "$left@$shows")) }
        if(acked < issued && stopRequests.isEmpty() && stopAcks.isEmpty()) out.add(Step("retryStop"))
        if(cancels < bounds.cancels) for((name, call) in calls) if(!call.cancelled && own.known(name)) out.add(Step("cancel", name))
        // Also while the phone still believes an answered motion runs: a stop or a lost connection can come between its end and the report of it.
        val busy = own.pending > 0 || holder != null || own.detached() != null
        if(bounds.userStop && !userStopped && busy) out.add(Step("userStop"))
        if(bounds.modelStop && !modelStopped && busy) out.add(Step("modelStop"))
        if(bounds.disconnect && !disconnected && (own.pending > 0 || own.detached() != null)) out.add(Step("disconnect"))
        return out
    }

    private fun gatewayStop(how: String = "stopped") {
        epoch++
        holder?.let { tasks[it] = how; doneAt[it] = epoch }
        holder = null
    }

    /** The phone issued a stop (its own, or one [RobotOwnership] owed): everything sent so far is to be stopped by it. */
    private fun issueStop() {
        fenced.addAll(sent); unconfirmed.clear()
        issued++; stopFailed = false
        check(own.stopsIssued == issued.toLong()) { "the model counts ${own.stopsIssued} stops of its own, $issued were issued" }
        // The phone's own stop outdates what was stopped at the robot before it landed.
        own.stopLeft()
        ackedNow = true
        if(bounds.stopFlight) stopRequests.add(issued) else { gatewayStop(); acked = issued; if(epoch > witnessed) witnessed = epoch; pendingEffects.add(own.confirmed(issued.toLong(), epoch)) }
    }

    private fun stopLost(left: Int) { losses++; if(left == issued) stopFailed = true; pendingEffects.add(own.stopLost()) }

    private fun unsent(drop: RobotOwnership.Drop) = when(drop) {
        RobotOwnership.Drop.Replaced -> "replaced"
        RobotOwnership.Drop.Stopped -> "stopped"
        RobotOwnership.Drop.Unconfirmed -> "unconfirmed"
    }

    /** [replay]: the step was checked when it was first taken; only its effect is wanted now. */
    fun apply(step: Step, replay: Boolean = false) {
        val name = step.call
        val ran = holder
        val ranHealthy = ran != null && healthy(ran)
        // What the phone held before this step: an answer showing a stop at the robot it has not acted on, and the answered motion it believes runs.
        val knew = evidence()
        val agreed = own.epoch
        val answered = own.detached()?.takeIf { !it.cancelled && !own.known(it.id) }
        val effects: RobotOwnership.Effects<String>? = when(step.kind) {
            "accept" -> {
                val tool = when(step.arg) { "loop" -> "robot_play_motion"; "recover" -> "robot_recover"; else -> "robot_execute_motion" }
                val call = OwnedCall(1L, name, tool, true, own.generation)
                calls[name] = call; stage[name] = Stage.Waiting
                if(step.arg == "loop") loops.add(name)
                if(step.arg == "recover") recovers.add(name)
                own.accept(call)
            }
            "take" -> {
                val call = own.take() ?: throw Violation("the queue is empty although a call waits")
                check(stage[call.id] == Stage.Waiting) { "took ${call.id} twice" }
                val drop = own.check(call, stopUnconfirmed())
                if(drop == null) { stage[call.id] = Stage.Taken; null }
                else { stage[call.id] = Stage.Ended; own.dropped(call, unsent(drop), quiet = drop == RobotOwnership.Drop.Replaced) }
            }
            "launch" -> {
                val call = call(name)
                // The state read before a command is sent shows the gateway's counter as it is now.
                witness(epoch)
                val drop = own.launch(call, stopUnconfirmed())
                if(drop != null) { stage[name] = Stage.Ended; own.dropped(call, unsent(drop), quiet = drop == RobotOwnership.Drop.Replaced) } else {
                    // I4: never a call that was to be dropped, and never one older than a call already sent.
                    if(calls.values.any { index(it.id) > index(name) }) throw Violation("I4 order: $name was sent although a newer task call had replaced it")
                    if(call.cancelled) throw Violation("I4 order: the cancelled call $name was sent")
                    if(sent.any { index(it) > index(name) }) throw Violation("I4 order: $name was sent after the newer ${sent.last()}")
                    // I7: nothing is sent once an answer showed a stop at the robot: not before the phone acted on it, and not for a call from before it.
                    if(evidence()) throw Violation("I7 stop at the robot: $name was sent although an answer had shown the stop and the phone had not acted on it")
                    if(name in halted) throw Violation("I7 stop at the robot: $name, accepted before the stop was seen, was sent after it")
                    sent.add(name); stage[name] = Stage.Wire; carried[name] = epoch; sentUnder[name] = issued
                    null
                }
            }
            "arrive" -> {
                val take = step.arg == "accept" && carried[name] == epoch
                if(take) {
                    holder?.let { tasks[it] = "preempted"; doneAt[it] = epoch }
                    holder = name; tasks[name] = "running"; accepted.add(name)
                    // Starting a recovery advances the gateway's stop counter; its answer carries the advanced one.
                    if(name in recovers) epoch++
                }
                if(step.arg == "refuseAfterPreempt") { holder?.let { tasks[it] = "preempted"; doneAt[it] = epoch }; holder = null }
                // An accepted command's answer names the counter, and so does a refusal for a counter that moved on (`superseded_by_stop`).
                if(take || step.arg == "accept") shown[name] = epoch
                response[name] = take; stage[name] = Stage.Answered
                null
            }
            "loseRequest", "loseResponse" -> {
                losses++; stage[name] = Stage.Ended; response.remove(name); shown.remove(name); unconfirmed.add(name)
                own.submitted(call(name), RobotOwnership.Sent.Lost, "lost")
            }
            "respond" -> {
                val shows = shown.remove(name)
                if(response.remove(name) == true) { stage[name] = Stage.Following; if(shows!! > witnessed) witnessed = shows; own.submitted(call(name), RobotOwnership.Sent.Accepted, null, shows) }
                else { stage[name] = Stage.Ended; shows?.let(::witness); own.submitted(call(name), RobotOwnership.Sent.Refused, "refused") }
            }
            "finish" -> { tasks[name] = step.arg; doneAt[name] = epoch; holder = null; null }
            "remoteStop", "watchdogStop" -> { remotes++; gatewayStop("halted"); unseen.add(epoch); null }
            "poll" -> {
                val call = call(name); val task = tasks.getValue(name)
                stage[name] = Stage.Ended
                // The stop counter in the poll's answer is taken in before its result is made.
                witness(if(step.arg == "old") doneAt.getValue(name) else epoch)
                when {
                    task == "running" -> own.followed(call, RobotOwnership.End.Detached, "running", quiet = false)
                    task == "preempted" && call.stopGeneration != own.generation -> own.followed(call, RobotOwnership.End.Over, "stopped", quiet = false)
                    task == "preempted" -> own.followed(call, RobotOwnership.End.Over, "replaced", quiet = true)
                    else -> own.followed(call, RobotOwnership.End.Over, task, quiet = false)
                }
            }
            // The wait for the task ran out and it still runs: the call is answered, the motion goes on. With "old" the answer says so
            // and the task has ended since; the phone finds out from a heartbeat. A call the gateway replaced meanwhile ends quietly.
            "budget" -> {
                budgets++; stage[name] = Stage.Ended
                if(tasks[name] == "running") answeredRunning.add(name)
                if(own.replaced(call(name))) own.followed(call(name), RobotOwnership.End.Detached, "replaced", quiet = true)
                else own.followed(call(name), RobotOwnership.End.Detached, "running", quiet = false)
            }
            // A looping routine was started: answered at once. If the gateway is past it already, the phone finds out from a heartbeat.
            "loopAnswer" -> {
                stage[name] = Stage.Ended
                if(tasks[name] == "running") answeredRunning.add(name)
                own.followed(call(name), RobotOwnership.End.Detached, "looping", quiet = false)
            }
            "beat" -> { beat = (if(holder == null) own.detached() else null).let { Report(it, it?.let { asked -> tasks.getValue(asked.id) }.orEmpty(), epoch) }; null }
            // As in RobotFastPath.heartbeat: a report that lands after the connection went is not taken in. Its stop counter comes first.
            // Then the end told without the task's record: only what the robot's state shows, MOZI lying or standing, and never why the motion ended.
            "beatArrive" -> beat!!.let { report ->
                beat = null
                if(disconnected) null else {
                    witness(report.epoch)
                    report.asked?.let { own.ended(it, if(report.saw == "fallen") "norecord:lying" else "norecord:standing", quiet = false, barred = userStopped || halts > 0) }
                }
            }
            "read" -> { read = own.detached()!!.let { Report(it, tasks.getValue(it.id), epoch) }; null }
            // The record says how the task ended; one the gateway replaced has nothing to tell.
            "readArrive" -> read!!.let { report ->
                read = null
                if(disconnected) null else { witness(report.epoch); own.ended(report.asked!!, report.saw.takeIf { it != "preempted" }, quiet = false, barred = userStopped || halts > 0) }
            }
            "stopArrive" -> {
                val left = step.arg.toInt(); stopRequests.remove(left)
                holder?.let { if(sentUnder.getValue(it) >= left) lateStop = "the stop issued as number $left ended the task of $it, which was sent after it" }
                gatewayStop(); stopAcks.add(left to epoch)
                null
            }
            "stopAck" -> {
                val (left, shows) = step.arg.split("@").let { it[0].toInt() to it[1].toLong() }
                stopAcks.remove(left to shows); if(left > acked) acked = left
                ackedNow = true
                if(shows > witnessed) witnessed = shows
                own.confirmed(left.toLong(), shows)
            }
            "loseStop" -> { val left = step.arg.toInt(); stopRequests.remove(left); stopLost(left); null }
            // The stop landed and the phone never learns it: the counter it left is the phone's own doing, but nothing tells the phone so.
            "loseStopAck" -> { val (left, shows) = step.arg.split("@").let { it[0].toInt() to it[1].toLong() }; stopAcks.remove(left to shows); stray.add(shows); stopLost(left); null }
            "retryStop" -> { stopRequests.add(issued); own.stopLeft(); null }
            "pollFail" -> {
                val call = call(name)
                losses++; stage[name] = Stage.Ended
                if(own.replaced(call)) own.followed(call, RobotOwnership.End.Lost, "replaced", quiet = true) else own.followed(call, RobotOwnership.End.Lost, "lost", quiet = false)
            }
            "cancel" -> { cancels++; own.cancel(name) ?: throw Violation("cancel of the pending call $name was not taken") }
            "userStop" -> { userStopped = true; own.stop().also { issueStop() } }
            "modelStop" -> { modelStopped = true; own.stop().also { issueStop() } }
            "disconnect" -> { disconnected = true; own.drop(); own.stop().also { issueStop() } }
            else -> error("unknown step $step")
        }
        effects?.let(pendingEffects::add)
        // The transitions in the order they ran; a stop one of them owes is issued here and may add its own acknowledgement.
        var at = 0
        while(at < pendingEffects.size) {
            val done = pendingEffects[at++]
            if(done.halted) {
                halts++
                // I2: only a counter that a stop at the robot left may be read as one. The phone's own stops and recoveries advance it too.
                // The one advance of its own it cannot know of is a stop whose acknowledgement was lost: with every stop acknowledged by
                // another answer, the phone takes that advance for a stop at the robot.
                if(unseen.none { it <= witnessed } && !stray.removeAll { it <= witnessed })
                    throw Violation("I2 wrong stop: $step was read as a stop made at the robot, but the counter was advanced by the phone's own stop or recovery")
                if(done.stop != null) throw Violation("I7 stop at the robot: $step: the phone sent a stop of its own (${done.stop}) for a robot that was stopped already")
                unseen.removeAll { it <= witnessed }
                halted.addAll(calls.keys)
                // The answered motion that still held the robot is told of the stop, once.
                if(answered != null && answered.phase == RobotOwnership.Phase.Stopped && done.answers.none { it.halt && it.call === answered }) throw Violation("I5 voice: $step: the answered motion of ${answered.id} was stopped at the robot and the model was not told")
            }
            if(done.stop != null) {
                // I2: the only events that may cost a healthy task (followed, or answered while it runs on) its robot are its own
                // (its poll failing, its cancel) and a later command whose answer was lost, because that one may have replaced it.
                val itsOwn = step.call == ran && (step.kind == "pollFail" || step.kind == "cancel")
                if(ranHealthy && !itsOwn && unconfirmed.none { index(it) > index(ran!!) })
                    throw Violation("I2 wrong stop: $step stopped the robot (${done.stop}) while the healthy task of $ran held it")
                // The stop was issued, so the generation moved on by one: nothing viable may have been waiting under the old one. Except when the
                // gateway's counter moved with a command's answer lost: then nobody knows what runs there, and nothing planned before is sent.
                if(own.epoch == agreed) stage.entries.firstOrNull { (other, at) -> at != Stage.Ended && at != Stage.Following && call(other).let {
                    it.task && !it.superseded && !it.cancelled && it.stopGeneration == own.generation - 1 } }?.let {
                    throw Violation("I2 wrong stop: $step stopped the robot (${done.stop}) and fenced ${it.key}, which was to take it over") }
                owedStops++
                issueStop()
            }
            for(release in done.answers) told(release, knew)
        }
        pendingEffects.clear()
        // I7: a stop at the robot that a stop of the phone's own outdated (one acknowledged later, or one it sends now because a
        // lost command may run) needs no acting on; nothing else may make one disappear.
        own.epoch?.let { known -> if(unseen.removeAll { it <= known } && !ackedNow) throw Violation("I7 stop at the robot: after $step the phone took a counter that a stop at the robot left for its own doing") }
        ackedNow = false
        if(!replay) holds(step)
    }

    /** I5 for a motion that outlived its call, per late result. */
    private fun toldLate(release: RobotOwnership.Release<String>, knew: Boolean) {
        val name = release.call.id; val how = release.answer; val truth = tasks[name]
        fun broken(why: String): Nothing = throw Violation("I5 voice: the end of $name ($how) was told to the model $why")
        if(name in late) broken("twice")
        if(release.call.cancelled) broken("although its call was cancelled")
        if(name in fenced) broken("after a stop was issued")
        if(userStopped) broken("after the user's stop")
        if(disconnected) broken("after the connection was lost")
        if(name !in answers) broken("before its call was answered")
        if(truth == null || truth == "running") broken("while its task still runs")
        // The news of a stop at the robot: only that, only for the stop just seen, and never as how the motion itself came out.
        if(release.halt) {
            if(how != "halted" || !release.aloud) broken("as something else than the stop made at the robot")
            late[name] = "aloud:$how"
            return
        }
        // I7: once an answer showed a stop at the robot, how the old motion ended is not told any more, whether the phone has acted on it yet or not.
        if(knew || name in halted) throw Violation("I7 stop at the robot: the end of $name ($how) was told to the model after an answer had shown the stop")
        if(accepted.any { index(it) > index(name) }) broken("although the gateway had accepted a newer command")
        if(how != truth && how != "norecord:standing" && !(how == "norecord:lying" && truth == "fallen") && !(truth == "halted" && how.startsWith("norecord:"))) broken("although its task ended $truth")
        if(!release.aloud) broken("without a turn")
        late[name] = "aloud:$how"
    }

    /** I5, per answer. */
    private fun told(release: RobotOwnership.Release<String>, knew: Boolean) {
        if(release.late) return toldLate(release, knew)
        val name = release.call.id
        // I7: an answer that asks for a next step (arrived, fallen) is only sent as it is while its call's stop generation is the current one
        // (`RobotFastPath.settle` makes it ROBOT_STOPPED otherwise). Once an answer showed a stop at the robot, no call from before it may pass.
        if(release.aloud && release.answer in bounds.outcomes && own.unstopped(release.call.stopGeneration) && (knew || name in halted))
            throw Violation("I7 stop at the robot: $name asked the model to go on (${release.answer}) after an answer had shown the stop")
        // I7, for the two answers that say the motion goes on: such an answer is only sent as it is while its call's stop generation is the
        // current one (`RobotFastPath.settle` makes it ROBOT_STOPPED otherwise, by the same test). After a stop was taken in, the phone's own
        // or one an answer showed was made at the robot, also one it cannot judge yet, no call from before it may pass.
        if(release.answer in GOES_ON && own.unstopped(release.call.stopGeneration) && (knew || name in halted || name in fenced))
            throw Violation("I7 stop: $name was told its motion goes on (${release.answer}) after a stop was taken in")
        if(release.call.cancelled) throw Violation("I5 voice: the cancelled call $name was answered (${release.answer})")
        if(name in answers) throw Violation("I5 voice: $name was answered twice")
        val replacedAtGateway = accepted.any { index(it) > index(name) }
        if(release.aloud && replacedAtGateway && release.call.stopGeneration == own.generation)
            throw Violation("I5 voice: $name woke the model (${release.answer}) although the gateway had accepted a newer command")
        if(!release.aloud && !replacedAtGateway && tasks[name] != "preempted" && !(name !in sent && release.call.superseded))
            throw Violation("I5 voice: the answer of $name (${release.answer}) was silenced although nothing replaced it at the gateway")
        answers[name] = (if(release.aloud) "aloud:" else "quiet:") + release.answer
    }

    /** I1, I3 and I6, after every step. */
    private fun holds(step: Step) {
        val running = holder
        val active = own.active()
        if(active != null && !own.known(active.id)) throw Violation("I6 state: after $step the active call ${active.id} is not pending")
        if(running == null) return
        if(healthy(running)) {
            if(stage[running] == Stage.Following) {
                if(active == null || index(active.id) < index(running)) throw Violation("I6 state: after $step $running moves the robot but the active call is ${active?.id}")
            } else if(own.detached()?.id != running)
                throw Violation("I6 state: after $step the answered call $running still moves the robot but the model's detached holder is ${own.detached()?.id}: $own")
            return
        }
        // A stop the phone issued is still to land: it ends whatever runs.
        if(stopToCome()) return
        // Nobody follows it: either its own answer is still on the way, or a newer command that will decide is.
        val decides = stage[running] == Stage.Answered || stage.any { (other, at) -> other != running && call(other).let {
            it.stopGeneration == own.generation && (at == Stage.Wire || at == Stage.Answered || (at == Stage.Waiting || at == Stage.Taken) && viable(it)) } }
        if(decides) return
        if(call(running).cancelled) throw Violation("I3 cancel: after $step the cancelled call $running still moves the robot and no stop was sent")
        throw Violation("I1 orphan motion: after $step the task of $running moves the robot, nobody follows it and no stop was sent")
    }

    /** Nothing can happen any more. */
    fun settled() {
        if(own.pending != 0 || own.active() != null) throw Violation("I6 state: at rest calls are still pending: $own")
        if(own.detached() != null) throw Violation("I6 state: at rest nothing runs at the gateway but the model still has a detached holder: $own")
        if(acked != issued) throw Violation("at rest a stop is still unacknowledged")
        // I7: an answer that showed a stop at the robot is acted on, at the latest when the phone's own unanswered command is answered.
        if(evidence()) throw Violation("I7 stop at the robot: at rest an answer had shown the stop and the phone never acted on it: $own")
        for((name, call) in calls) {
            if(call.cancelled) continue
            if(name !in answers) throw Violation("I5 voice: $name was never answered")
        }
        for((name, how) in tasks) {
            // A task that ran to its own end under a call nobody cancelled, stopped or replaced is the one the model must hear about.
            if(how in bounds.outcomes && !calls.getValue(name).cancelled && answers[name] == "quiet:$how" && accepted.last() == name)
                throw Violation("I5 voice: the task of $name ended $how as the robot's last task and the model was not asked to go on")
        }
        // A motion that outlived its call and ended by itself while it was the robot's own: the model must have been told, once.
        for(name in answeredRunning) {
            val how = tasks.getValue(name)
            val entitled = how in bounds.outcomes && !calls.getValue(name).cancelled && name !in fenced && !userStopped && !disconnected && name !in halted &&
                accepted.none { index(it) > index(name) }
            if(entitled && name !in late) throw Violation("I5 voice: the motion of $name ended $how after its call was answered and the model was never told")
        }
    }

    /** The state, with every stop counter as its distance from the gateway's: only that distance decides what can still happen. */
    fun key(): String = own.toString().replace(Regex(" epoch=(\\d+)")) { " epoch=" + (epoch - it.groupValues[1].toLong()) } + " |" + stage.entries.joinToString(",") { (name, at) ->
        name + (if(name in loops) "~" else "") + ":" + at + (if(at == Stage.Wire) (if(carried[name] == epoch) "=" else "<") else "") + (response[name]?.let { if(it) "+" else "-" } ?: "") +
            (if(name in answeredRunning) "r" else "") + (if(name in fenced) "f" else "") } +
        " |gw " + (holder ?: "-") + " " + tasks + " " + accepted + " |sent " + sent + " |lost " + unconfirmed + " |told " + answers + " |" + cancels + losses + budgets + userStopped + modelStopped + disconnected +
        " |beat " + (beat?.let { (it.asked?.id ?: "-") + it.saw + (epoch - it.epoch) } ?: "-") + " |read " + (read?.let { it.asked!!.id + it.saw + (epoch - it.epoch) } ?: "-") + " |late " + late +
        " |stop " + (issued - acked) + stopFailed + stopRequests.map { issued - it }.sorted() + stopAcks.map { "${issued - it.first}@${epoch - it.second}" }.sorted() +
        " |at " + (epoch - witnessed) + unseen.map { epoch - it } + remotes + " " + halts + halted.sorted() + stray.map { epoch - it } + recovers.sorted() +
        shown.toSortedMap().mapValues { epoch - it.value } + doneAt.filterKeys { stage[it] == Stage.Following }.toSortedMap().mapValues { epoch - it.value }
}

/**
 * The states explored, each as 128 bits of its description (enough to tell millions apart without keeping their text) with
 * the number of orderings from it. Three longs a state in one open-addressed array: a `HashMap` of boxed keys and counts
 * takes about four times the heap for the same states. A state has at least one ordering, so a count of 0 marks a free slot.
 */
private class Paths {
    private var slots = LongArray(3 shl 12)
    private var mask = (1 shl 12) - 1
    var size = 0
        private set

    /** The slot of the state ([high], [low]), or the free slot it would take. The digest's bits are uniform, so its low bits are the hash. */
    private fun slot(table: LongArray, mask: Int, high: Long, low: Long): Int {
        var at = low.toInt() and mask
        while(table[3 * at + 2] != 0L && (table[3 * at] != high || table[3 * at + 1] != low)) at = (at + 1) and mask
        return 3 * at
    }

    /** The number of orderings from the state, or 0 when it was not explored yet. */
    fun get(high: Long, low: Long): Long = slots[slot(slots, mask, high, low) + 2]

    fun put(high: Long, low: Long, count: Long) {
        check(count > 0L) { "a state without an ordering" }
        // Three quarters full: twice the room.
        if(4 * (size + 1) > 3 * (mask + 1)) {
            val wider = LongArray(slots.size * 2); val wide = mask * 2 + 1
            for(at in slots.indices step 3) if(slots[at + 2] != 0L) slot(wider, wide, slots[at], slots[at + 1]).let { to -> wider[to] = slots[at]; wider[to + 1] = slots[at + 1]; wider[to + 2] = slots[at + 2] }
            slots = wider; mask = wide
        }
        val at = slot(slots, mask, high, low)
        if(slots[at + 2] == 0L) size++
        slots[at] = high; slots[at + 1] = low; slots[at + 2] = count
    }
}

private class Explorer(val bounds: Bounds) {
    val paths = Paths()
    private val digest = MessageDigest.getInstance("SHA-256")
    var transitions = 0L
    var deepest = 0
    var rests = 0L
    /** The first ordering in which a travelling stop ended a task sent after it, or null. */
    var lateStop: String? = null

    /** The world after [path]. Every step but the last was checked on the way down to it. */
    private fun build(path: List<Step>): World = World(bounds).also { world -> for((at, step) in path.withIndex()) world.apply(step, replay = at < path.size - 1) }

    /** The number of complete orderings from the state [path] leads to; throws [Violation] with the steps that led to it. */
    fun explore(path: ArrayList<Step> = ArrayList()): Long {
        val world = try { build(path) } catch(error: Violation) { throw Violation("${error.message}\n  steps: ${path.joinToString(", ")}") }
        if(lateStop == null) world.lateStop?.let { lateStop = "$it\n    steps: ${path.joinToString(", ")}" }
        val key = java.nio.ByteBuffer.wrap(digest.digest(world.key().toByteArray()))
        val high = key.long; val low = key.long
        paths.get(high, low).let { if(it != 0L) return it }
        deepest = maxOf(deepest, path.size)
        val next = world.enabled()
        var count = 0L
        if(next.isEmpty()) {
            try { world.settled() } catch(error: Violation) { throw Violation("${error.message}\n  steps: ${path.joinToString(", ")}") }
            rests++; count = 1L
        }
        for(step in next) {
            transitions++
            path.add(step)
            count = Math.addExact(count, explore(path))
            path.removeAt(path.size - 1)
        }
        paths.put(high, low, count)
        return count
    }
}

/** Hand-written orderings of the reported sequences, so a reader sees them pass by name and not only inside the sweep above. */
private fun reported() {
    fun run(vararg steps: Step, flight: Boolean = false): World = World(Bounds("named", listOf("A", "B"), 2, 2, loops = setOf("A", "B"), budgets = 1, stopFlight = flight,
        remote = 2, recovers = setOf("A", "B"))).also { world ->
        if(steps.first().kind != "accept") world.apply(Step("accept", "A"))
        for(step in steps) world.apply(step)
    }
    // R4-M1: A is at the gateway and its answer on the way; B is queued; the provider cancels A; B is refused.
    val m1 = run(Step("take"), Step("launch", "A"), Step("arrive", "A", "accept"), Step("accept", "B"), Step("cancel", "A"), Step("respond", "A"),
        Step("poll", "A"), Step("take"), Step("launch", "B"), Step("arrive", "B", "refuse"), Step("respond", "B"))
    check(m1.owedStops == 1 && m1.holder == null && m1.answers == mapOf("B" to "aloud:refused")) { "R4-M1 refused: ${m1.key()}" }
    val m1b = run(Step("take"), Step("launch", "A"), Step("arrive", "A", "accept"), Step("accept", "B"), Step("cancel", "A"), Step("respond", "A"),
        Step("poll", "A"), Step("take"), Step("launch", "B"), Step("arrive", "B", "accept"), Step("respond", "B"))
    check(m1b.owedStops == 0 && m1b.holder == "B") { "R4-M1 accepted: ${m1b.key()}" }
    // R4-M2: A runs; B is refused and answered; later A falls.
    val m2 = run(Step("take"), Step("launch", "A"), Step("arrive", "A", "accept"), Step("respond", "A"), Step("accept", "B"), Step("take"), Step("launch", "B"),
        Step("arrive", "B", "refuse"), Step("respond", "B"), Step("finish", "A", "fallen"), Step("poll", "A"))
    check(m2.answers == mapOf("B" to "aloud:refused", "A" to "aloud:fallen") && m2.owedStops == 0) { "R4-M2 refused: ${m2.key()}" }
    // The same with B still on its way when A falls: B decides, and A's answer is the last one asked about.
    val m2b = run(Step("take"), Step("launch", "A"), Step("arrive", "A", "accept"), Step("respond", "A"), Step("accept", "B"), Step("take"), Step("launch", "B"),
        Step("finish", "A", "fallen"), Step("poll", "A"), Step("arrive", "B", "refuse"), Step("respond", "B"))
    check(m2b.answers.toList() == listOf("B" to "aloud:refused", "A" to "aloud:fallen")) { "R4-M2 refused while on its way: ${m2b.key()}" }
    val m2c = run(Step("take"), Step("launch", "A"), Step("arrive", "A", "accept"), Step("respond", "A"), Step("accept", "B"), Step("take"), Step("launch", "B"),
        Step("finish", "A", "fallen"), Step("poll", "A"), Step("arrive", "B", "accept"), Step("respond", "B"))
    check(m2c.answers == mapOf("A" to "quiet:fallen") && m2c.holder == "B" && m2c.owedStops == 0) { "R4-M2 accepted: ${m2c.key()}" }
    // The gateway preempted A for B and then refused B: nothing runs, nothing is stopped, B's refusal is the turn the model gets.
    val gone = run(Step("take"), Step("launch", "A"), Step("arrive", "A", "accept"), Step("respond", "A"), Step("accept", "B"), Step("take"), Step("launch", "B"),
        Step("arrive", "B", "refuseAfterPreempt"), Step("respond", "B"), Step("poll", "A"))
    check(gone.answers == mapOf("B" to "aloud:refused", "A" to "quiet:replaced") && gone.owedStops == 0 && gone.holder == null) { "refused after preempting: ${gone.key()}" }
    println("PASS robot ownership: the two reported sequences (R4-M1, R4-M2) and their accepted counterparts, step by step")

    // R5-M1: A is a looping routine, answered when it started; B is queued and cancelled before it is sent. A runs on, nothing is stopped.
    val looping = arrayOf(Step("accept", "A", "loop"), Step("take"), Step("launch", "A"), Step("arrive", "A", "accept"), Step("respond", "A"), Step("loopAnswer", "A"))
    val loop = run(*looping, Step("accept", "B"), Step("cancel", "B"), Step("take"))
    check(loop.owedStops == 0 && loop.holder == "A" && loop.answers == mapOf("A" to "aloud:looping") && "B" !in loop.sent && loop.own.detached()?.id == "A") { "R5-M1 loop: ${loop.key()}" }
    // The same with a walk that outlasted the wait for it.
    val walking = arrayOf(Step("take"), Step("launch", "A"), Step("arrive", "A", "accept"), Step("respond", "A"), Step("budget", "A"))
    val late = run(*walking, Step("accept", "B"), Step("cancel", "B"), Step("take"))
    check(late.owedStops == 0 && late.holder == "A" && late.answers == mapOf("A" to "aloud:running") && "B" !in late.sent && late.own.detached()?.id == "A") { "R5-M1 wait ended: ${late.key()}" }
    // The other side: A is followed and cancelled with B queued behind it, so a stop is owed and waits for B; B is cancelled before it is sent. A is stopped.
    val orphan = run(Step("take"), Step("launch", "A"), Step("arrive", "A", "accept"), Step("respond", "A"), Step("accept", "B"), Step("cancel", "A"))
    check(orphan.owedStops == 0 && orphan.holder == "A") { "a cancelled holder waits for the command behind it: ${orphan.key()}" }
    orphan.apply(Step("cancel", "B"))
    check(orphan.owedStops == 1 && orphan.holder == null && "B" !in orphan.sent) { "the owed stop is sent when the queued command is cancelled: ${orphan.key()}" }
    // The answered loop and the commands after it: accepted replaces it, refused leaves it, a lost answer stops the robot.
    val taken = run(*looping, Step("accept", "B"), Step("take"), Step("launch", "B"), Step("arrive", "B", "accept"), Step("respond", "B"))
    check(taken.owedStops == 0 && taken.holder == "B" && taken.own.detached() == null) { "an accepted command replaces the loop: ${taken.key()}" }
    val kept = run(*looping, Step("accept", "B"), Step("take"), Step("launch", "B"), Step("arrive", "B", "refuse"), Step("respond", "B"))
    check(kept.owedStops == 0 && kept.holder == "A" && kept.own.detached()?.id == "A" && kept.answers["B"] == "aloud:refused") { "a refused command leaves the loop: ${kept.key()}" }
    val unsure = run(*looping, Step("accept", "B"), Step("take"), Step("launch", "B"), Step("loseRequest", "B"))
    check(unsure.owedStops == 1 && unsure.holder == null) { "a lost submit stops the robot under a loop too: ${unsure.key()}" }
    // The loop ends by itself (a fall): a heartbeat tells, nothing is stopped, and the model is told once (R6-M1, below).
    val fell = run(*looping, Step("finish", "A", "fallen"), Step("beat"), Step("beatArrive"))
    check(fell.owedStops == 0 && fell.own.detached() == null && fell.answers == mapOf("A" to "aloud:looping") && fell.holder == null &&
        fell.late == mapOf("A" to "aloud:norecord:lying")) { "the loop's own end: ${fell.key()}" }
    // A heartbeat report asked for under the old loop says nothing about the routine started since.
    val stale = run(*looping, Step("finish", "A", "fallen"), Step("beat"), Step("accept", "B", "loop"), Step("take"), Step("launch", "B"), Step("arrive", "B", "accept"),
        Step("respond", "B"), Step("loopAnswer", "B"), Step("beatArrive"))
    check(stale.holder == "B" && stale.own.detached()?.id == "B" && stale.owedStops == 0) { "a late heartbeat report and a newer loop: ${stale.key()}" }
    println("PASS robot ownership: R5-M1 step by step: a queued command cancelled behind an answered loop or a walk past its wait stops nothing, behind a cancelled holder it sends the owed stop; " +
        "accepted, refused and lost commands after a loop; the loop's own end and a heartbeat report older than a newer loop")

    // R6-M1: a motion that outlived its call ends by itself; the model is told how, once, whichever report comes first.
    val ending = arrayOf(Step("read"), Step("readArrive"))
    for(how in listOf("arrived", "fallen")) {
        val record = run(*walking, Step("finish", "A", how), Step("read"), Step("beat"), Step("readArrive"), Step("beatArrive"))
        check(record.late == mapOf("A" to "aloud:$how") && record.owedStops == 0 && record.own.detached() == null) { "a walk past its wait ends $how, record first: ${record.key()}" }
        val state = run(*walking, Step("finish", "A", how), Step("beat"), Step("read"), Step("beatArrive"), Step("readArrive"))
        check(state.late == mapOf("A" to if(how == "fallen") "aloud:norecord:lying" else "aloud:norecord:standing") && state.owedStops == 0) { "a walk past its wait ends $how, heartbeat first: ${state.key()}" }
    }
    val loopFell = run(*looping, Step("finish", "A", "fallen"), *ending)
    check(loopFell.late == mapOf("A" to "aloud:fallen") && loopFell.answers == mapOf("A" to "aloud:looping")) { "the loop falls: ${loopFell.key()}" }
    // Not after a stop of any kind, a lost connection or a replacement, also when the report was already on its way.
    for(cut in listOf("userStop", "modelStop", "disconnect")) {
        val stopped = run(*walking, Step("finish", "A", "fallen"), Step("read"), Step(cut), Step("readArrive"))
        check(stopped.late.isEmpty() && stopped.own.detached() == null) { "$cut between the end and its report: ${stopped.key()}" }
    }
    val replacedLate = run(*walking, Step("finish", "A", "arrived"), Step("read"), Step("accept", "B"), Step("take"), Step("launch", "B"), Step("arrive", "B", "accept"), Step("respond", "B"),
        Step("readArrive"))
    check(replacedLate.late.isEmpty() && replacedLate.holder == "B" && replacedLate.owedStops == 0) { "replaced between the end and its report: ${replacedLate.key()}" }
    // A newer command is on its way when the motion's end is reported: its outcome decides. Refused: told. Accepted: not told. Lost: the robot is stopped, not told.
    val onItsWay = arrayOf(*walking, Step("finish", "A", "fallen"), Step("accept", "B"), Step("take"), Step("launch", "B"), *ending)
    val heldBack = run(*onItsWay)
    check(heldBack.late.isEmpty() && heldBack.own.detached() == null) { "held back for the command on its way: ${heldBack.key()}" }
    val refusedThen = run(*onItsWay, Step("arrive", "B", "refuse"), Step("respond", "B"))
    check(refusedThen.late == mapOf("A" to "aloud:fallen") && refusedThen.answers["B"] == "aloud:refused") { "refused: the end is told: ${refusedThen.key()}" }
    val acceptedThen = run(*onItsWay, Step("arrive", "B", "accept"), Step("respond", "B"))
    check(acceptedThen.late.isEmpty() && acceptedThen.holder == "B") { "accepted: the old motion's end is not told: ${acceptedThen.key()}" }
    val lostThen = run(*onItsWay, Step("loseRequest", "B"))
    check(lostThen.late.isEmpty() && lostThen.owedStops == 1) { "lost: stopped, not told: ${lostThen.key()}" }
    // A task the gateway replaced for a command it then refused has nothing to tell by its record.
    val preempted = run(*walking, Step("accept", "B"), Step("take"), Step("launch", "B"), Step("arrive", "B", "refuseAfterPreempt"), Step("respond", "B"), *ending)
    check(preempted.late.isEmpty() && preempted.own.detached() == null && preempted.owedStops == 0) { "preempted, then the newer command refused: ${preempted.key()}" }
    println("PASS robot ownership: R6-M1 step by step: a walk past its wait that arrives or falls, and a loop that falls, are told to the model once, " +
        "by the task's record or by the heartbeat's state, whichever comes first; never after a stop, a lost connection or a replacement; a command on its way decides")

    // R9-M1 (the review's R8-M1): a stop made at the robot, seen in the stop counter of whichever answer shows it first.
    fun World.settles(name: String) = !own.unstopped(calls.getValue(name).stopGeneration)
    val followed = arrayOf(Step("take"), Step("launch", "A"), Step("arrive", "A", "accept"), Step("respond", "A"))
    // A motion that outlived its call is stopped at the robot: the heartbeat's counter ends it, and it is told once, as that stop.
    val seen = run(*walking, Step("remoteStop"), Step("beat"), Step("beatArrive"))
    check(seen.halts == 1 && seen.late == mapOf("A" to "aloud:halted") && seen.owedStops == 0 && seen.own.detached() == null && seen.unseen.isEmpty()) { "a stop at the robot under an answered walk: ${seen.key()}" }
    // It arrived, its record (made before the stop) is on its way, and a heartbeat shows the stop first: the record tells nothing any more.
    val recordLate = run(*walking, Step("finish", "A", "arrived"), Step("read"), Step("remoteStop"), Step("beat"), Step("beatArrive"), Step("readArrive"))
    check(recordLate.halts == 1 && recordLate.late == mapOf("A" to "aloud:halted") && recordLate.owedStops == 0) { "the record arrives after the stop was seen: ${recordLate.key()}" }
    // A followed walk arrived; the poll's answer was made before the stop and arrives after a heartbeat showed it: its result is void where it is sent.
    val pollLate = run(*followed, Step("finish", "A", "arrived"), Step("remoteStop"), Step("beat"), Step("beatArrive"), Step("poll", "A", "old"))
    check(pollLate.halts == 1 && pollLate.answers == mapOf("A" to "aloud:arrived") && pollLate.settles("A") && pollLate.owedStops == 0) { "the poll's answer arrives after the stop was seen: ${pollLate.key()}" }
    // B took the robot over from the answered walk A; then the stop: B is the one stopped, nothing is told for A.
    val taken2 = run(*walking, Step("accept", "B"), Step("take"), Step("launch", "B"), Step("arrive", "B", "accept"), Step("respond", "B"), Step("remoteStop"), Step("beat"), Step("beatArrive"), Step("poll", "B"))
    check(taken2.halts == 1 && taken2.late.isEmpty() && taken2.answers["B"] == "aloud:halted" && taken2.settles("B") && taken2.owedStops == 0) { "a stop at the robot under the command that replaced A: ${taken2.key()}" }
    // A recovery advances the counter by being accepted. A heartbeat shows that before the gateway's answer is in: nothing is decided until
    // then, and then it is the phone's own. Its result keeps its next step.
    val recovering = arrayOf(Step("accept", "A", "recover"), Step("take"), Step("launch", "A"), Step("arrive", "A", "accept"), Step("beat"), Step("beatArrive"))
    val ownAdvance = run(*recovering, Step("respond", "A"), Step("finish", "A", "arrived"), Step("poll", "A"))
    check(ownAdvance.halts == 0 && ownAdvance.epoch == 1L && ownAdvance.own.epoch == 1L && ownAdvance.answers == mapOf("A" to "aloud:arrived") && !ownAdvance.settles("A")) { "a recovery's own advance, seen early: ${ownAdvance.key()}" }
    // One advance more than its own (a stop at the robot after it started), also seen before its answer: judged against that answer, and a stop.
    val both = run(Step("accept", "A", "recover"), Step("take"), Step("launch", "A"), Step("arrive", "A", "accept"), Step("remoteStop"), Step("beat"), Step("beatArrive"))
    check(both.halts == 0) { "nothing is decided while the recovery's answer is on its way: ${both.key()}" }
    both.apply(Step("respond", "A")); both.apply(Step("poll", "A"))
    check(both.halts == 1 && both.settles("A") && both.owedStops == 0) { "a stop at the robot after the recovery started: ${both.key()}" }
    // The stop comes while a command is on the wire: the gateway refuses the command for the counter that moved on, and the stop is acted on then.
    val onWire = run(Step("take"), Step("launch", "A"), Step("remoteStop"), Step("beat"), Step("beatArrive"))
    check(onWire.halts == 0) { "nothing is decided while the command is on the wire: ${onWire.key()}" }
    onWire.apply(Step("arrive", "A", "accept")); onWire.apply(Step("respond", "A"))
    check(onWire.halts == 1 && onWire.answers == mapOf("A" to "aloud:refused") && onWire.holder == null && onWire.owedStops == 0) { "refused for the stop made at the robot: ${onWire.key()}" }
    // The phone's own stop advances the counter too. A heartbeat that left before it shows the advance before the stop's acknowledgement is in.
    val ownStop = run(*followed, Step("beat"), Step("userStop"), Step("stopArrive", arg = "1"), flight = true)
    ownStop.beat = Report(null, "", ownStop.epoch); ownStop.apply(Step("beatArrive"))
    check(ownStop.halts == 0) { "the phone's own stop, seen early: ${ownStop.key()}" }
    ownStop.apply(Step("stopAck", arg = "1@1")); ownStop.apply(Step("poll", "A"))
    check(ownStop.halts == 0 && ownStop.owedStops == 0 && ownStop.own.epoch == 1L) { "and acknowledged: ${ownStop.key()}" }
    // A stop at the robot before the phone's own stop landed is outdated by it; one after it is not.
    val after = run(*followed, Step("userStop"), Step("stopArrive", arg = "1"), Step("remoteStop"), Step("stopAck", arg = "1@1"), Step("beat"), Step("beatArrive"), flight = true)
    check(after.halts == 1 && after.owedStops == 0) { "a stop at the robot after the phone's own: ${after.key()}" }
    println("PASS robot ownership: R9-M1 step by step: a stop made at the robot is seen in a heartbeat's counter and ends the answered walk (told once, as that stop), the command that replaced it, " +
        "a result whose poll or record was made before it; a recovery's own advance and the phone's own stop, seen before their answers, are not such stops; " +
        "a stop that comes while a command is on the wire is acted on when that command's answer is in")

    // R10-m1 (the review's R9-m1): the answer that says the motion goes on, for a call a stop ended before the model had it. It is released
    // like any answer; what makes it ROBOT_STOPPED where it is sent is the call's stop generation, the same test as for a next step.
    // The gateway accepted the loop, its answer is on its way, and a heartbeat shows a stop made at the robot: judged when that answer is in.
    val loopStopped = run(Step("accept", "A", "loop"), Step("take"), Step("launch", "A"), Step("arrive", "A", "accept"), Step("remoteStop"), Step("beat"), Step("beatArrive"),
        Step("respond", "A"), Step("loopAnswer", "A"))
    check(loopStopped.halts == 1 && loopStopped.answers == mapOf("A" to "aloud:looping") && loopStopped.settles("A") && loopStopped.late.isEmpty() && loopStopped.own.detached() == null &&
        loopStopped.owedStops == 0) { "a loop stopped at the robot while its acceptance was on its way: ${loopStopped.key()}" }
    // The wait for a walk runs out; the gateway's last "running" answer was made before the stop and arrives after a heartbeat showed it.
    val waitStopped = run(*followed, Step("remoteStop"), Step("beat"), Step("beatArrive"), Step("budget", "A"))
    check(waitStopped.halts == 1 && waitStopped.answers == mapOf("A" to "aloud:running") && waitStopped.settles("A") && waitStopped.late.isEmpty() && waitStopped.own.detached() == null &&
        waitStopped.owedStops == 0) { "a walk stopped at the robot while its last running answer was on its way: ${waitStopped.key()}" }
    // The same two with the user's stop and the model's.
    for(cut in listOf("userStop", "modelStop")) {
        val loopCut = run(Step("accept", "A", "loop"), Step("take"), Step("launch", "A"), Step("arrive", "A", "accept"), Step(cut), Step("respond", "A"), Step("loopAnswer", "A"))
        check(loopCut.answers == mapOf("A" to "aloud:looping") && loopCut.settles("A") && loopCut.own.detached() == null && loopCut.holder == null) { "$cut while the loop's acceptance was on its way: ${loopCut.key()}" }
        val waitCut = run(*followed, Step(cut), Step("budget", "A"))
        check(waitCut.answers == mapOf("A" to "aloud:running") && waitCut.settles("A") && waitCut.own.detached() == null && waitCut.holder == null) { "$cut while the walk's last running answer was on its way: ${waitCut.key()}" }
    }
    // Held back for a newer command when the stop comes (the walk is Detached, its answer not posted): the stop releases it, as a stopped call's.
    val heldBack2 = run(*followed, Step("accept", "B"), Step("budget", "A"))
    check(heldBack2.answers.isEmpty() && heldBack2.own.detached()?.id == "A") { "fixture: the walk's answer waits for the newer command: ${heldBack2.key()}" }
    heldBack2.apply(Step("remoteStop")); heldBack2.apply(Step("beat")); heldBack2.apply(Step("beatArrive"))
    check(heldBack2.halts == 1 && heldBack2.answers == mapOf("A" to "aloud:running") && heldBack2.settles("A") && heldBack2.late.isEmpty() && heldBack2.own.detached() == null) {
        "a held-back answer released by a stop at the robot: ${heldBack2.key()}" }
    // With no stop both answers pass as they are, and the motion holds the robot.
    val loopOn = run(*looping); val walkOn = run(*walking)
    check(!loopOn.settles("A") && loopOn.own.detached()?.id == "A" && !walkOn.settles("A") && walkOn.own.detached()?.id == "A") { "no stop: the answers stand: ${loopOn.key()} ${walkOn.key()}" }
    println("PASS robot ownership: R10-m1 step by step: a loop whose acceptance, and a walk whose last running answer, was on its way when a stop was taken in (at the robot, the user's, the model's), " +
        "and an answer held back for a newer command that a stop at the robot releases, are answers of a stopped call (ROBOT_STOPPED where they are sent); with no stop they stand")
}

fun main(args: Array<String>) {
    val configurations = listOf(
        Bounds("two calls", listOf("A", "B"), cancels = 2, losses = 4, loops = setOf("A", "B"), budgets = 2),
        Bounds("three calls", listOf("A", "B", "C"), cancels = 3, losses = 3),
        Bounds("three calls, answered while running", listOf("A", "B", "C"), cancels = 2, losses = 1, loops = setOf("A"), budgets = 1, outcomes = listOf("fallen"), reads = false),
        Bounds("two calls, stops in flight", listOf("A", "B"), cancels = 2, losses = 1, loops = setOf("A"), budgets = 1, stopFlight = true, modelStop = false, disconnect = false),
        Bounds("two calls, stops in flight, connection loss", listOf("A", "B"), cancels = 2, losses = 2, loops = setOf("A"), budgets = 1, stopFlight = true, userStop = false, modelStop = false),
        // A stop made at the robot, and a recovery, whose acceptance advances the gateway's stop counter by itself.
        Bounds("two calls, a stop at the robot", listOf("A", "B"), cancels = 1, losses = 1, loops = setOf("A"), budgets = 1, remote = 1, recovers = setOf("A", "B"), disconnect = false),
        Bounds("two calls, a stop at the robot, stops in flight", listOf("A", "B"), cancels = 0, losses = 1, budgets = 1, stopFlight = true, remote = 1, recovers = setOf("B"), disconnect = false, reads = false),
        // The last two also with a wait's "running" answer that the task's end overtook (a stop at the robot, the user's or the model's included).
        Bounds("two calls, two stops at the robot", listOf("A", "B"), cancels = 0, losses = 1, budgets = 1, remote = 2, recovers = setOf("B"), disconnect = false, userStop = false, stale = true),
        Bounds("three calls, a stop at the robot", listOf("A", "B", "C"), cancels = 0, losses = 0, budgets = 1, remote = 1, recovers = setOf("B"), disconnect = false, modelStop = false, reads = false,
            stale = true))
    val began = System.nanoTime()
    class Run(val bounds: Bounds) { val explorer = Explorer(bounds); var count = 0L; var failure: String? = null; var ms = 0L }
    // Each configuration on a thread of its own: they share nothing.
    val only = args.firstOrNull { it.startsWith("--only=") }?.substringAfter('=')
    val runs = configurations.filter { only == null || it.name == only }.map(::Run)
    runs.map { run -> Thread(null, {
        val started = System.nanoTime()
        try { run.count = run.explorer.explore() } catch(error: Violation) { run.failure = error.message }
        run.ms = (System.nanoTime() - started) / 1_000_000
    }, "sweep", 64L * 1024 * 1024).apply { start() } }.forEach { it.join() }
    runs.firstOrNull { it.failure != null }?.let {
        println("FAIL robot ownership [${it.bounds.name}]: ${it.failure}")
        kotlin.system.exitProcess(1)
    }
    if("--stats" in args) for(run in runs) {
        println("  ${run.bounds.name}: ${run.count} orderings, ${run.explorer.paths.size} states, ${run.explorer.transitions} transitions, " +
            "${run.explorer.rests} resting states, longest ${run.explorer.deepest} steps, ${run.ms} ms")
        run.explorer.lateStop?.let { println("    observed: $it") }
    }
    println("PASS robot ownership: ${runs.sumOf { it.count }} orderings of accept, send, gateway answer (accepted, refused, lost), task end, poll (answer, failure), " +
        "a looping routine answered at its start, a wait that runs out, the heartbeat and the task record that report an answered motion over (arrived, fallen), " +
        "cancel, user stop, model stop, connection loss, stops that travel, get lost and are sent again, " +
        "and stops made at the robot (also by its watchdog) beside recoveries, with the stop counter of every answer arriving in any order, over two and three task calls keep I1-I7 " +
        "(${runs.sumOf { it.explorer.paths.size }} states, ${runs.sumOf { it.explorer.transitions }} transitions, ${(System.nanoTime() - began) / 1_000_000} ms)")
    reported()
}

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
 * `RobotFastPath` asks for the record when the heartbeat came back, so what it does is one of these
 * orderings; the model [RobotOwnership.ended] is checked against all of them. Such a motion can also
 * be stopped at the robot itself ("watchdog"), which the phone never asked for.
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

private class Violation(message: String) : Exception(message)

private data class Step(val kind: String, val call: String = "", val arg: String = "") {
    override fun toString() = kind + (if(call.isEmpty()) "" else "($call${if(arg.isEmpty()) "" else ",$arg"})")
}

/**
 * What a run may contain. [losses] bounds lost requests, lost answers, failed polls and lost stops
 * together. [loops]: the calls that may also be a looping routine. [budgets]: how many waits may run
 * out with the task still running. [stopFlight]: stops travel (see the file comment). [lateOutcomes]:
 * how a motion that outlived its call may end besides [outcomes]. [reads]: the task's record is also
 * read on its own, beside the heartbeat.
 */
private class Bounds(val name: String, val calls: List<String>, val cancels: Int, val losses: Int, val loops: Set<String> = emptySet(),
    val budgets: Int = 0, val stopFlight: Boolean = false, val userStop: Boolean = true, val modelStop: Boolean = true,
    val disconnect: Boolean = true, val outcomes: List<String> = listOf("arrived", "fallen"), val lateOutcomes: List<String> = listOf("watchdog"),
    val reads: Boolean = true)

private class World(val bounds: Bounds) {
    val own = RobotOwnership<String>()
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
    /** A heartbeat that found no task at the gateway and is on its way back, with the call the phone asked about and how that call's task had ended. */
    var beat: OwnedCall? = null
    var beatSaw = ""
    /** The same for a read of the task's record. */
    var read: OwnedCall? = null
    var readSaw = ""
    /** What the model was told about the end of a motion that outlived its call, per call: "aloud:<how>" or "quiet:<how>". */
    val late = LinkedHashMap<String, String>()
    // The phone's stops: how many it issued, the newest the gateway acknowledged, and whether the last try of an unacknowledged one failed.
    var issued = 0; var acked = 0; var stopFailed = false
    /** Stop requests on their way to the gateway and acknowledgements on their way back, each with the count of stops issued when it left. */
    val stopRequests = ArrayList<Int>()
    val stopAcks = ArrayList<Int>()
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
    private fun stopToCome() = stopRequests.isNotEmpty() || acked < issued && stopAcks.none { it == issued }

    /** A stop's try failed and no stop was acknowledged since: `RobotFastPath.stopUnconfirmed`. */
    private fun stopUnconfirmed() = acked < issued && stopFailed

    fun enabled(): List<Step> {
        val out = ArrayList<Step>()
        bounds.calls.firstOrNull { it !in calls }?.let {
            if(!userStopped && !disconnected) { out.add(Step("accept", it)); if(it in bounds.loops) out.add(Step("accept", it, "loop")) }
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
                if(losses < bounds.losses) out.add(Step("pollFail", name))
            }
            else -> {}
        }
        // A looping routine ends by itself only in a fall; a motion that outlived its call can also be stopped at the robot.
        holder?.let {
            for(outcome in if(it in loops) listOf("fallen") else bounds.outcomes) out.add(Step("finish", it, outcome))
            if(it in answeredRunning) for(outcome in bounds.lateOutcomes) out.add(Step("finish", it, outcome))
        }
        // The heartbeat and the read of the task's record: only one that finds nothing running matters, and only for an answered call;
        // none while a stop is unacknowledged.
        val reportable = holder == null && own.detached() != null && acked == issued && !disconnected
        if(beat == null && reportable) out.add(Step("beat"))
        if(beat != null) out.add(Step("beatArrive"))
        if(bounds.reads && read == null && reportable) out.add(Step("read"))
        if(read != null) out.add(Step("readArrive"))
        for(left in stopRequests.distinct()) { out.add(Step("stopArrive", arg = "$left")); if(losses < bounds.losses) out.add(Step("loseStop", arg = "$left")) }
        for(left in stopAcks.distinct()) { out.add(Step("stopAck", arg = "$left")); if(losses < bounds.losses) out.add(Step("loseStopAck", arg = "$left")) }
        if(acked < issued && stopRequests.isEmpty() && stopAcks.isEmpty()) out.add(Step("retryStop"))
        if(cancels < bounds.cancels) for((name, call) in calls) if(!call.cancelled && own.known(name)) out.add(Step("cancel", name))
        // Also while the phone still believes an answered motion runs: a stop or a lost connection can come between its end and the report of it.
        val busy = own.pending > 0 || holder != null || own.detached() != null
        if(bounds.userStop && !userStopped && busy) out.add(Step("userStop"))
        if(bounds.modelStop && !modelStopped && busy) out.add(Step("modelStop"))
        if(bounds.disconnect && !disconnected && (own.pending > 0 || own.detached() != null)) out.add(Step("disconnect"))
        return out
    }

    private fun gatewayStop() {
        epoch++
        holder?.let { tasks[it] = "stopped" }
        holder = null
    }

    /** The phone issued a stop (its own, or one [RobotOwnership] owed): everything sent so far is to be stopped by it. */
    private fun issueStop() {
        fenced.addAll(sent); unconfirmed.clear()
        issued++; stopFailed = false
        if(bounds.stopFlight) stopRequests.add(issued) else { gatewayStop(); acked = issued }
    }

    private fun stopLost(left: Int) { losses++; if(left == issued) stopFailed = true }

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
        val effects: RobotOwnership.Effects<String>? = when(step.kind) {
            "accept" -> {
                val call = OwnedCall(1L, name, if(step.arg == "loop") "robot_play_motion" else "robot_execute_motion", true, own.generation)
                calls[name] = call; stage[name] = Stage.Waiting
                if(step.arg == "loop") loops.add(name)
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
                val drop = own.launch(call, stopUnconfirmed())
                if(drop != null) { stage[name] = Stage.Ended; own.dropped(call, unsent(drop), quiet = drop == RobotOwnership.Drop.Replaced) } else {
                    // I4: never a call that was to be dropped, and never one older than a call already sent.
                    if(calls.values.any { index(it.id) > index(name) }) throw Violation("I4 order: $name was sent although a newer task call had replaced it")
                    if(call.cancelled) throw Violation("I4 order: the cancelled call $name was sent")
                    if(sent.any { index(it) > index(name) }) throw Violation("I4 order: $name was sent after the newer ${sent.last()}")
                    sent.add(name); stage[name] = Stage.Wire; carried[name] = epoch; sentUnder[name] = issued
                    null
                }
            }
            "arrive" -> {
                val take = step.arg == "accept" && carried[name] == epoch
                if(take) {
                    holder?.let { tasks[it] = "preempted" }
                    holder = name; tasks[name] = "running"; accepted.add(name)
                }
                if(step.arg == "refuseAfterPreempt") { holder?.let { tasks[it] = "preempted" }; holder = null }
                response[name] = take; stage[name] = Stage.Answered
                null
            }
            "loseRequest", "loseResponse" -> {
                losses++; stage[name] = Stage.Ended; response.remove(name); unconfirmed.add(name)
                own.submitted(call(name), RobotOwnership.Sent.Lost, "lost")
            }
            "respond" -> if(response.remove(name) == true) { stage[name] = Stage.Following; own.submitted(call(name), RobotOwnership.Sent.Accepted, null) }
                else { stage[name] = Stage.Ended; own.submitted(call(name), RobotOwnership.Sent.Refused, "refused") }
            "finish" -> { tasks[name] = step.arg; holder = null; null }
            "poll" -> {
                val call = call(name); val task = tasks.getValue(name)
                stage[name] = Stage.Ended
                when {
                    task == "running" -> own.followed(call, RobotOwnership.End.Detached, "running", quiet = false)
                    task == "preempted" && call.stopGeneration != own.generation -> own.followed(call, RobotOwnership.End.Over, "stopped", quiet = false)
                    task == "preempted" -> own.followed(call, RobotOwnership.End.Over, "replaced", quiet = true)
                    else -> own.followed(call, RobotOwnership.End.Over, task, quiet = false)
                }
            }
            // The wait for the task ran out and it still runs: the call is answered, the motion goes on.
            "budget" -> {
                budgets++; stage[name] = Stage.Ended; answeredRunning.add(name)
                own.followed(call(name), RobotOwnership.End.Detached, "running", quiet = false)
            }
            // A looping routine was started: answered at once. If the gateway is past it already, the phone finds out from a heartbeat.
            "loopAnswer" -> {
                stage[name] = Stage.Ended
                if(tasks[name] == "running") answeredRunning.add(name)
                own.followed(call(name), RobotOwnership.End.Detached, "looping", quiet = false)
            }
            "beat" -> { beat = own.detached(); beatSaw = tasks.getValue(beat!!.id); null }
            // As in RobotFastPath.heartbeat: a report that lands after the connection went is not taken in. This is the end told without
            // the task's record: only what the robot's state shows, MOZI lying or standing, and never why the motion ended.
            "beatArrive" -> beat!!.let { asked ->
                beat = null
                if(disconnected) null else own.ended(asked, if(beatSaw == "fallen") "norecord:lying" else "norecord:standing", quiet = false, barred = userStopped)
            }
            "read" -> { read = own.detached(); readSaw = tasks.getValue(read!!.id); null }
            // The record says how the task ended; one the gateway replaced has nothing to tell.
            "readArrive" -> read!!.let { asked ->
                read = null
                if(disconnected) null else own.ended(asked, readSaw.takeIf { it != "preempted" }, quiet = false, barred = userStopped)
            }
            "stopArrive" -> {
                val left = step.arg.toInt(); stopRequests.remove(left)
                holder?.let { if(sentUnder.getValue(it) >= left) lateStop = "the stop issued as number $left ended the task of $it, which was sent after it" }
                gatewayStop(); stopAcks.add(left)
                null
            }
            "stopAck" -> { val left = step.arg.toInt(); stopAcks.remove(left); if(left > acked) acked = left; null }
            "loseStop" -> { val left = step.arg.toInt(); stopRequests.remove(left); stopLost(left); null }
            "loseStopAck" -> { val left = step.arg.toInt(); stopAcks.remove(left); stopLost(left); null }
            "retryStop" -> { stopRequests.add(issued); null }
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
        if(effects != null) {
            if(effects.stop != null) {
                // I2: the only events that may cost a healthy task (followed, or answered while it runs on) its robot are its own
                // (its poll failing, its cancel) and a later command whose answer was lost, because that one may have replaced it.
                val itsOwn = step.call == ran && (step.kind == "pollFail" || step.kind == "cancel")
                if(ranHealthy && !itsOwn && unconfirmed.none { index(it) > index(ran!!) })
                    throw Violation("I2 wrong stop: $step stopped the robot (${effects.stop}) while the healthy task of $ran held it")
                // The stop was issued, so the generation moved on by one: nothing viable may have been waiting under the old one.
                stage.entries.firstOrNull { (other, at) -> at != Stage.Ended && at != Stage.Following && call(other).let {
                    it.task && !it.superseded && !it.cancelled && it.stopGeneration == own.generation - 1 } }?.let {
                    throw Violation("I2 wrong stop: $step stopped the robot (${effects.stop}) and fenced ${it.key}, which was to take it over") }
                owedStops++
                issueStop()
            }
            for(release in effects.answers) told(release)
        }
        if(!replay) holds(step)
    }

    /** I5 for a motion that outlived its call, per late result. */
    private fun toldLate(release: RobotOwnership.Release<String>) {
        val name = release.call.id; val how = release.answer; val truth = tasks[name]
        fun broken(why: String): Nothing = throw Violation("I5 voice: the end of $name ($how) was told to the model $why")
        if(name in late) broken("twice")
        if(release.call.cancelled) broken("although its call was cancelled")
        if(name in fenced) broken("after a stop was issued")
        if(userStopped) broken("after the user's stop")
        if(disconnected) broken("after the connection was lost")
        if(accepted.any { index(it) > index(name) }) broken("although the gateway had accepted a newer command")
        if(name !in answers) broken("before its call was answered")
        if(truth == null || truth == "running") broken("while its task still runs")
        if(how != truth && how != "norecord:standing" && !(how == "norecord:lying" && truth == "fallen")) broken("although its task ended $truth")
        if(!release.aloud) broken("without a turn")
        late[name] = "aloud:$how"
    }

    /** I5, per answer. */
    private fun told(release: RobotOwnership.Release<String>) {
        if(release.late) return toldLate(release)
        val name = release.call.id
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
            val entitled = (how in bounds.outcomes || how in bounds.lateOutcomes) && !calls.getValue(name).cancelled && name !in fenced && !userStopped && !disconnected &&
                accepted.none { index(it) > index(name) }
            if(entitled && name !in late) throw Violation("I5 voice: the motion of $name ended $how after its call was answered and the model was never told")
        }
    }

    fun key(): String = own.toString() + " |" + stage.entries.joinToString(",") { (name, at) ->
        name + (if(name in loops) "~" else "") + ":" + at + (if(at == Stage.Wire) (if(carried[name] == epoch) "=" else "<") else "") + (response[name]?.let { if(it) "+" else "-" } ?: "") +
            (if(name in answeredRunning) "r" else "") + (if(name in fenced) "f" else "") } +
        " |gw " + (holder ?: "-") + " " + tasks + " " + accepted + " |sent " + sent + " |lost " + unconfirmed + " |told " + answers + " |" + cancels + losses + budgets + userStopped + modelStopped + disconnected +
        " |beat " + (beat?.let { it.id + beatSaw } ?: "-") + " |read " + (read?.let { it.id + readSaw } ?: "-") + " |late " + late + " |stop " + (issued - acked) + stopFailed + stopRequests.map { issued - it }.sorted() + stopAcks.map { issued - it }.sorted()
}

/** A state, as 128 bits of its description: enough to tell millions apart without keeping their text. */
private data class Key(val high: Long, val low: Long)

private class Explorer(val bounds: Bounds) {
    val paths = HashMap<Key, Long>()
    private val digest = MessageDigest.getInstance("SHA-256")
    private fun key(world: World): Key = java.nio.ByteBuffer.wrap(digest.digest(world.key().toByteArray())).let { Key(it.long, it.long) }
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
        val key = key(world)
        paths[key]?.let { return it }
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
        paths[key] = count
        return count
    }
}

/** Hand-written orderings of the reported sequences, so a reader sees them pass by name and not only inside the sweep above. */
private fun reported() {
    fun run(vararg steps: Step): World = World(Bounds("named", listOf("A", "B"), 2, 2, loops = setOf("A", "B"), budgets = 1)).also { world ->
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
    for(how in listOf("arrived", "fallen", "watchdog")) {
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
    println("PASS robot ownership: R6-M1 step by step: a walk past its wait that arrives, falls or is stopped at the robot, and a loop that falls, are told to the model once, " +
        "by the task's record or by the heartbeat's state, whichever comes first; never after a stop, a lost connection or a replacement; a command on its way decides")
}

fun main(args: Array<String>) {
    val configurations = listOf(
        Bounds("two calls", listOf("A", "B"), cancels = 2, losses = 4, loops = setOf("A", "B"), budgets = 2),
        Bounds("three calls", listOf("A", "B", "C"), cancels = 3, losses = 3),
        Bounds("three calls, answered while running", listOf("A", "B", "C"), cancels = 2, losses = 1, loops = setOf("A"), budgets = 1, outcomes = listOf("fallen"), lateOutcomes = emptyList(), reads = false),
        Bounds("two calls, stops in flight", listOf("A", "B"), cancels = 2, losses = 1, loops = setOf("A"), budgets = 1, stopFlight = true, disconnect = false),
        Bounds("two calls, stops in flight, connection loss", listOf("A", "B"), cancels = 2, losses = 2, loops = setOf("A"), budgets = 1, stopFlight = true, userStop = false, modelStop = false))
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
        "a looping routine answered at its start, a wait that runs out, the heartbeat and the task record that report an answered motion over (arrived, fallen, stopped at the robot), " +
        "cancel, user stop, model stop, connection loss " +
        "and stops that travel, get lost and are sent again, over two and three task calls keep I1-I6 " +
        "(${runs.sumOf { it.explorer.paths.size }} states, ${runs.sumOf { it.explorer.transitions }} transitions, ${(System.nanoTime() - began) / 1_000_000} ms)")
    reported()
}

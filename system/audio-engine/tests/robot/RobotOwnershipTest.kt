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
 * and the old task reports `preempted` ("refuseAfterPreempt" below).
 *
 * The worker of a call is the one in `RobotFastPath.next`: take the head of the queue, check, launch,
 * send, hand the outcome to the model, follow the task, hand its end to the model. The request
 * reaching the gateway and its answer reaching the phone are two events, so everything else can
 * happen in between; either of them can be lost instead.
 *
 * Each configuration bounds a run: every call may be cancelled, up to four (two calls) or three
 * (three calls) requests, answers or polls may be lost, and the user's stop, the model's stop and a
 * connection loss happen at most once each. `--stats` also prints the size of each configuration.
 */
private typealias OwnedCall = RobotOwnership.Call

private enum class Stage { Waiting, Taken, Wire, Answered, Following, Ended }

private class Violation(message: String) : Exception(message)

private data class Step(val kind: String, val call: String = "", val arg: String = "") {
    override fun toString() = kind + (if(call.isEmpty()) "" else "($call${if(arg.isEmpty()) "" else ",$arg"})")
}

/** What a run may contain. [losses] bounds lost requests, lost answers and failed polls together. */
private class Bounds(val name: String, val calls: List<String>, val cancels: Int, val losses: Int, val userStop: Boolean = true,
    val modelStop: Boolean = true, val disconnect: Boolean = true, val outcomes: List<String> = listOf("arrived", "fallen"))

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

    private fun index(name: String) = bounds.calls.indexOf(name)
    private fun call(name: String) = calls.getValue(name)
    private fun viable(call: OwnedCall) = call.task && !call.superseded && !call.cancelled && call.stopGeneration == own.generation

    /** The task [name] runs at the gateway and its call follows it with the authority to stop it. */
    private fun healthy(name: String) = call(name).let { own.holds(it) && stage[name] == Stage.Following && !it.cancelled }

    fun enabled(): List<Step> {
        val out = ArrayList<Step>()
        bounds.calls.firstOrNull { it !in calls }?.let { if(!userStopped && !disconnected) out.add(Step("accept", it)) }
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
            Stage.Following -> {
                if(tasks[name] != "running" || call(name).cancelled) out.add(Step("poll", name))
                if(losses < bounds.losses) out.add(Step("pollFail", name))
            }
            else -> {}
        }
        holder?.let { for(outcome in bounds.outcomes) out.add(Step("finish", it, outcome)) }
        if(cancels < bounds.cancels) for((name, call) in calls) if(!call.cancelled && own.known(name)) out.add(Step("cancel", name))
        val busy = own.pending > 0 || holder != null
        if(bounds.userStop && !userStopped && busy) out.add(Step("userStop"))
        if(bounds.modelStop && !modelStopped && busy) out.add(Step("modelStop"))
        if(bounds.disconnect && !disconnected && own.pending > 0) out.add(Step("disconnect"))
        return out
    }

    private fun gatewayStop() {
        epoch++
        holder?.let { tasks[it] = "stopped" }
        holder = null
        unconfirmed.clear()
    }

    private fun unsent(drop: RobotOwnership.Drop) = when(drop) {
        RobotOwnership.Drop.Replaced -> "replaced"
        RobotOwnership.Drop.Stopped -> "stopped"
        RobotOwnership.Drop.Unconfirmed -> "unconfirmed"
    }

    fun apply(step: Step) {
        val name = step.call
        val ran = holder
        val ranHealthy = ran != null && healthy(ran)
        val effects: RobotOwnership.Effects<String>? = when(step.kind) {
            "accept" -> {
                val call = OwnedCall(1L, name, "robot_execute_motion", true, own.generation)
                calls[name] = call; stage[name] = Stage.Waiting
                own.accept(call)
            }
            "take" -> {
                val call = own.take() ?: throw Violation("the queue is empty although a call waits")
                check(stage[call.id] == Stage.Waiting) { "took ${call.id} twice" }
                val drop = own.check(call, false)
                if(drop == null) { stage[call.id] = Stage.Taken; null }
                else { stage[call.id] = Stage.Ended; own.dropped(call, unsent(drop), quiet = drop == RobotOwnership.Drop.Replaced) }
            }
            "launch" -> {
                val call = call(name)
                val drop = own.launch(call, false)
                if(drop != null) { stage[name] = Stage.Ended; own.dropped(call, unsent(drop), quiet = drop == RobotOwnership.Drop.Replaced) } else {
                    // I4: never a call that was to be dropped, and never one older than a call already sent.
                    if(calls.values.any { index(it.id) > index(name) }) throw Violation("I4 order: $name was sent although a newer task call had replaced it")
                    if(call.cancelled) throw Violation("I4 order: the cancelled call $name was sent")
                    if(sent.any { index(it) > index(name) }) throw Violation("I4 order: $name was sent after the newer ${sent.last()}")
                    sent.add(name); stage[name] = Stage.Wire; carried[name] = epoch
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
            "pollFail" -> {
                val call = call(name)
                losses++; stage[name] = Stage.Ended
                if(own.replaced(call)) own.followed(call, RobotOwnership.End.Lost, "replaced", quiet = true) else own.followed(call, RobotOwnership.End.Lost, "lost", quiet = false)
            }
            "cancel" -> { cancels++; own.cancel(name) ?: throw Violation("cancel of the pending call $name was not taken") }
            "userStop" -> { userStopped = true; own.stop().also { gatewayStop() } }
            "modelStop" -> { modelStopped = true; own.stop().also { gatewayStop() } }
            "disconnect" -> { disconnected = true; own.drop(); own.stop().also { gatewayStop() } }
            else -> error("unknown step $step")
        }
        if(effects != null) {
            if(effects.stop != null) {
                // I2: the only events that may cost a healthy task its robot are its own (its poll failing, its cancel)
                // and a later command whose answer was lost, because that one may have replaced it.
                val itsOwn = step.call == ran && (step.kind == "pollFail" || step.kind == "cancel")
                if(ranHealthy && !itsOwn && unconfirmed.none { index(it) > index(ran!!) })
                    throw Violation("I2 wrong stop: $step stopped the robot (${effects.stop}) while the healthy task of $ran held it")
                // The stop was issued, so the generation moved on by one: nothing viable may have been waiting under the old one.
                stage.entries.firstOrNull { (other, at) -> at != Stage.Ended && at != Stage.Following && call(other).let {
                    it.task && !it.superseded && !it.cancelled && it.stopGeneration == own.generation - 1 } }?.let {
                    throw Violation("I2 wrong stop: $step stopped the robot (${effects.stop}) and fenced ${it.key}, which was to take it over") }
                owedStops++
                gatewayStop()
            }
            for(release in effects.answers) told(release)
        }
        holds(step)
    }

    /** I5, per answer. */
    private fun told(release: RobotOwnership.Release<String>) {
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
            if(active == null || index(active.id) < index(running)) throw Violation("I6 state: after $step $running moves the robot but the active call is ${active?.id}")
            return
        }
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
        for((name, call) in calls) {
            if(call.cancelled) continue
            if(name !in answers) throw Violation("I5 voice: $name was never answered")
        }
        for((name, how) in tasks) {
            // A task that ran to its own end under a call nobody cancelled, stopped or replaced is the one the model must hear about.
            if(how in bounds.outcomes && !calls.getValue(name).cancelled && answers[name] == "quiet:$how" && accepted.last() == name)
                throw Violation("I5 voice: the task of $name ended $how as the robot's last task and the model was not asked to go on")
        }
    }

    fun key(): String = own.toString() + " |" + stage.entries.joinToString(",") { (name, at) ->
        name + ":" + at + (if(at == Stage.Wire) (if(carried[name] == epoch) "=" else "<") else "") + (response[name]?.let { if(it) "+" else "-" } ?: "") } +
        " |gw " + (holder ?: "-") + " " + tasks + " " + accepted + " |sent " + sent + " |lost " + unconfirmed + " |told " + answers + " |" + cancels + losses + userStopped + modelStopped + disconnected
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

    private fun build(path: List<Step>): World = World(bounds).also { world ->
        world.apply(Step("accept", bounds.calls.first()))
        for(step in path) world.apply(step)
    }

    /** The number of complete orderings from the state [path] leads to; throws [Violation] with the steps that led to it. */
    fun explore(path: ArrayList<Step> = ArrayList()): Long {
        val world = try { build(path) } catch(error: Violation) { throw Violation("${error.message}\n  steps: accept(${bounds.calls.first()}), ${path.joinToString(", ")}") }
        val key = key(world)
        paths[key]?.let { return it }
        deepest = maxOf(deepest, path.size + 1)
        val next = world.enabled()
        var count = 0L
        if(next.isEmpty()) {
            try { world.settled() } catch(error: Violation) { throw Violation("${error.message}\n  steps: accept(${bounds.calls.first()}), ${path.joinToString(", ")}") }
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

/** Hand-written orderings of the two reported sequences, so a reader sees them pass by name and not only inside the sweep above. */
private fun reported() {
    fun run(vararg steps: Step): World = World(Bounds("named", listOf("A", "B"), 2, 2)).also { world -> world.apply(Step("accept", "A")); for(step in steps) world.apply(step) }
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
}

fun main(args: Array<String>) {
    val configurations = listOf(
        Bounds("two calls", listOf("A", "B"), cancels = 2, losses = 4),
        Bounds("three calls", listOf("A", "B", "C"), cancels = 3, losses = 3))
    var total = 0L; var states = 0L; var transitions = 0L
    val began = System.nanoTime()
    for(bounds in configurations) {
        val explorer = Explorer(bounds)
        val started = System.nanoTime()
        val count = try { explorer.explore() } catch(error: Violation) {
            println("FAIL robot ownership [${bounds.name}]: ${error.message}")
            kotlin.system.exitProcess(1)
        }
        total += count; states += explorer.paths.size; transitions += explorer.transitions
        if("--stats" in args) println("  ${bounds.name}: $count orderings, ${explorer.paths.size} states, ${explorer.transitions} transitions, " +
            "${explorer.rests} resting states, longest ${explorer.deepest} steps, ${(System.nanoTime() - started) / 1_000_000} ms")
    }
    println("PASS robot ownership: $total orderings of accept, send, gateway answer (accepted, refused, lost), task end, poll (answer, failure), cancel, " +
        "user stop, model stop and connection loss over two and three task calls keep I1-I6 ($states states, $transitions transitions, ${(System.nanoTime() - began) / 1_000_000} ms)")
    reported()
}

package org.agentos.live.handoff

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Every edge uses a real TLS listener, certificate pin and one-use invitation.
 * Only the Android network interface and keystore are replaced for this JVM.
 * The waits of control v3 are shortened, their order is not changed. */
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneMeshTest {
    private class Device(val name: String, index: Int) {
        val platform = PhoneTestPlatform("192.168.10.${index + 10}")
        val id = "0000000$index-0000-4000-8000-000000000000"
        @Volatile var holdInvitation: CountDownLatch? = null
        @Volatile var hasLanAddress = true
        val node = HandoffNode(object : PhoneListener.Platform by platform {
            override fun address(): String {
                check(hasLanAddress)
                return platform.address()
            }

            override fun identity(): PhoneListener.Identity {
                check(holdInvitation?.await(10, TimeUnit.SECONDS) != false)
                return platform.identity()
            }
        }, id, timing = HandoffNode.Timing(confirmMs = 700, successionMs = 300, staggerMs = 400, graceMs = 900))
        val state get() = node.state.value
        val prepares = mutableListOf<Pair<String, String>>()
        val arrivals = mutableListOf<Pair<String, String>>()
        val receipts = mutableListOf<Boolean>()
        val declines = mutableListOf<String>()
        val losses = mutableListOf<String>()
        var releases = 0
        var confirmed = 0
        var stops = 0
        var allow = true
        var failRelease = false
        var barrier: CompletableDeferred<Unit>? = null
        /** What a real phone does once its session hears the user. Null: it says nothing at all. */
        var onArrival: String? = "listening"
        fun events() = node.journal.recent(300).let { all -> (0 until all.length()).map { all.getJSONObject(it) } }
        fun kinds() = events().map { it.getString("kind") }
    }

    private class Scenario(scope: CoroutineScope, reverse: Boolean) {
        val phones = List(4) { Device(('A' + it).toString(), if (reverse) 4 - it else it + 1) }
        private val violations = mutableListOf<String>()
        /** While a group is cut in two on purpose, each half may have its own listener. */
        var split = false
        private val observations = phones.map { device ->
            scope.launch { device.node.state.collect { observe() } }
        }

        init {
            for (device in phones) with(device) {
                node.onPrepare = { app, context ->
                    observe()
                    prepares += app to context
                    "screen_locked".takeUnless { allow }
                }
                node.onRevoke = {
                    observe()
                    releases++
                    barrier?.await()
                    check(!failRelease)
                }
                node.onHost = { app, context ->
                    observe()
                    if (!node.canAct || state.ownerId != id) violations += "Unexpected activation on $name"
                    arrivals += app to context
                    if (app.isNotEmpty()) {
                        node.result(true)
                        node.result(false) // a stale second receipt must never escape
                    }
                    when (val what = onArrival) {
                        null -> Unit
                        "listening" -> node.listening()
                        else -> node.unready(what)
                    }
                }
                node.onResult = { receipts += it }
                node.onRejected = { declines += it }
                node.onReleased = { confirmed++ }
                node.onReverted = { losses += it }
                node.onStop = { stops++ }
            }
        }

        /** Members that may act. A phone with no group yet is on its own and is nobody's rival. */
        fun owners() = phones.filter { it.state.enabled && it.state.role != "waiting" && it.node.canAct }
        private fun observe() {
            val owners = owners()
            if (owners.size > 1 && !split) violations += "Multiple hosts: " + owners.map { it.name }
        }

        fun summary() = phones.joinToString { d ->
            "${d.name}=${d.state.role}/${d.state.peers.size}/${d.state.selfSlot}/${d.state.error}"
        }

        suspend fun until(what: String, ms: Long = 7000, condition: () -> Boolean) {
            val end = System.nanoTime() + ms * 1_000_000
            do {
                observe()
                assertTrue(violations.joinToString(), violations.isEmpty())
                if (condition()) return
                delay(10)
            } while (System.nanoTime() < end)
            fail("Timed out waiting for $what. " + summary())
        }

        fun meshed(joined: List<Device>) = joined.all { d ->
            d.state.connected && d.node.ready && d.state.meshReady &&
                d.state.inviteCode.isEmpty() && !d.state.connecting && !d.state.inviting &&
                d.state.peers.map { it.id }.toSet() == joined.map { it.id }.toSet() - d.id
        }

        suspend fun scan(display: Device, scanner: Device) {
            display.node.listen(null, display.name)
            until("invitation", 20000) { display.state.inviteCode.isNotEmpty() }
            scanner.node.join(null, display.state.inviteCode, scanner.name)
            val joined = phones.filter { it.state.enabled }
            // Complete on the first introduction, before the 17-second repair retry.
            until("full mesh after ${scanner.name} scanned ${display.name}", 14000) { meshed(joined) }
            // A new group starts stopped. Live begins where the user starts it.
            if (joined.size == 2) {
                until("a new group is stopped") { joined.all { it.state.role == "paused" } && owners().isEmpty() }
                phones[1].node.reclaim()
            }
            awaitOwner(phones[1])
        }

        /** Everyone still enabled agrees on one holder, and only it may act. */
        suspend fun awaitOwner(target: Device, among: List<Device> = phones.filter { it.state.enabled }) {
            until("sole host ${target.name}") {
                owners().filter { it in among } == listOf(target) && among.all {
                    it.state.ownerId == target.id && it.state.role == if (it == target) "host" else "standby"
                } && !target.state.takingOver
            }
        }

        suspend fun move(from: Device, to: Device, tag: String) {
            val arrivals = phones.map { it.arrivals.size }
            val prepares = phones.map { it.prepares.size }
            val before = from.receipts.size
            val releases = from.releases
            val heard = from.confirmed
            val action = "Camera" to tag
            assertTrue(from.node.transfer(action.first, action.second, to.id))
            assertFalse(from.node.transfer("Camera", "duplicate", to.id))
            awaitOwner(to)
            until("single receipt") { from.receipts.size > before }
            // The device that let go is told that the next one hears the user. Only then is it free.
            until("listening confirmed") { from.confirmed == heard + 1 }
            assertEquals(listOf(true), from.receipts.drop(before))
            assertEquals(releases + 1, from.releases)
            phones.forEachIndexed { index, d ->
                val desired = if (to == d) listOf(action) else emptyList()
                assertEquals(desired, d.prepares.drop(prepares[index]))
                assertEquals(desired, d.arrivals.drop(arrivals[index]))
            }
        }

        suspend fun paused(among: List<Device> = phones.filter { it.state.enabled }) = until("global stop") {
            owners().none { it in among } && among.all { it.state.role == "paused" }
        }

        fun slots() = phones.filter { it.state.enabled }.map { it.state.selfSlot }

        suspend fun dispose() {
            phones.forEach { it.barrier?.complete(Unit); it.node.disable() }
            observations.forEach { it.cancel() }
            // onClosed is dispatched from a reader thread after it removes the key.
            withTimeout(20000) { while (phones.any { it.platform.activeKeys.get() > 0 }) delay(10) }
            delay(100)
            assertTrue(violations.joinToString(), violations.isEmpty())
        }
    }

    private fun runScenario(reverse: Boolean, body: suspend Scenario.() -> Unit) {
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(dispatcher)
        try {
            runBlocking {
                withContext(dispatcher) {
                    val scenario = Scenario(this, reverse)
                    try {
                        withTimeout(100_000) { scenario.body() }
                    } finally {
                        scenario.dispose()
                    }
                }
            }
        } finally {
            Dispatchers.resetMain()
            dispatcher.close()
        }
    }

    @Test fun threeScansConnectAllFourAndRoutePrivateWorkToOneTarget() = runScenario(false) {
        val (a, b, c, d) = phones
        scan(a, b)
        // The one that showed the code is 0, the one that scanned it is 1.
        assertEquals(listOf(0, 1), listOf(a.state.selfSlot, b.state.selfSlot))
        scan(a, c) // C scans the standby phone, not the token holder.
        // Finish A-D first so the lowest common neighbor of B-D changes from C
        // to A while C is still waiting for B's offer. D scans only C.
        coroutineScope {
            val gate = CountDownLatch(1)
            b.holdInvitation = gate
            launch {
                until("A-D direct connection") { a.state.peers.any { it.id == d.id } }
                gate.countDown()
            }
            scan(c, d)
        }
        assertEquals(6, phones.sumOf { it.platform.activeKeys.get() })
        // Whichever member a newcomer scanned, everyone ends with its own number and knows the others'.
        until("numbers settled") {
            slots().sorted() == listOf(0, 1, 2, 3) && phones.all { d0 ->
                d0.state.peers.all { p -> p.slot == phones.single { it.id == p.id }.state.selfSlot }
            }
        }
        assertEquals(listOf(0, 1, 2), listOf(a, b, c).map { it.state.selfSlot })
        assertFalse(b.node.transfer("Camera", "ambiguous"))
        assertFalse(a.node.transfer("Camera", "not the host", d.id))
        assertFalse(b.node.transfer("Camera", "self", b.id))
        assertFalse(b.node.transfer("Camera", "unknown", uuid()))
        // Every directed pair, including pairs that never scanned each other.
        var host = b
        listOf(a, c, d, b, c, a, d, c, b, d, a, b).forEachIndexed { n, next ->
            move(host, next, "only ${next.name} should receive $n")
            host = next
        }
        val released = b.releases
        d.allow = false
        assertTrue(b.node.transfer("Camera", "denied", d.id))
        until("decline") { b.declines.isNotEmpty() }
        // The holder learns why, in the refusing device's words, and both journals keep it.
        assertEquals("denied:screen_locked", b.declines.single())
        assertEquals("denied" to "screen_locked", b.state.error to b.state.refusal)
        // Both screens identify D. On D itself, "the other device" would mean the wrong phone.
        assertEquals(d.id, b.state.refusalDeviceId)
        assertEquals(d.id, d.state.refusalDeviceId)
        assertEquals(d.id, HandoffPairing.describe(d.state, false, false).optString("refusalDeviceId"))
        val rejected = b.events().last { it.getString("kind") == "transfer_rejected" }
        assertEquals("screen_locked", rejected.getString("detail"))
        assertEquals(d.id.take(4), rejected.getString("by"))
        val refused = d.events().last { it.getString("kind") == "prepare_received" }
        assertFalse(refused.getBoolean("ok"))
        assertEquals("screen_locked", refused.getString("why"))
        assertEquals("Camera", refused.getString("app"))
        // The task's words never reach a journal, only their length.
        assertTrue(phones.none { it.events().toString().contains("only ") || it.events().toString().contains("\"denied\",\"context") })
        assertEquals(6, refused.getInt("context_chars"))
        // A refusal costs nothing: the holder never let go, and it is still the one listening.
        assertEquals(released, b.releases)
        awaitOwner(b)
        d.allow = true
        move(b, d, "retry after denial")
        assertEquals("a success clears the old refusal", "" to "", d.state.error to d.state.refusal)
        assertEquals("", d.state.refusalDeviceId)
        assertEquals("", b.state.refusalDeviceId)
        assertTrue("commit" in b.kinds() && "accept" in d.kinds() && "listening" in d.kinds() && "listening_confirmed" in b.kinds())
        // A stop ends Live for everyone and changes nothing else: links and numbers stay.
        val numbers = slots()
        a.node.stop()
        paused()
        assertTrue(phones.all { it.stops > 0 })
        assertEquals(numbers, slots())
        assertTrue(meshed(phones))
        assertFalse(d.node.transfer("Camera", "stopped", c.id))
        // Starting on any member while Live is off makes that member the one that listens.
        val arrived = c.arrivals.size
        c.node.reclaim()
        awaitOwner(c)
        assertEquals(listOf("" to ""), c.arrivals.drop(arrived))
        assertTrue("takeover" in c.kinds())
        // A member that is not allowed to start does not take control by asking for it.
        a.node.stop()
        paused()
        d.allow = false
        d.node.reclaim()
        delay(150)
        assertTrue(owners().isEmpty())
        assertEquals("denied" to "screen_locked", d.state.error to d.state.refusal)
        d.allow = true
        // Leaving does not renumber anyone, and the number that was left is the next one given out.
        val left = c.state.selfSlot
        val kept = listOf(a, b, d).map { it.state.selfSlot }
        c.node.disable()
        until("three members") { listOf(a, b, d).all { it.state.peers.size == 2 } }
        assertEquals(kept, listOf(a, b, d).map { it.state.selfSlot })
        a.node.listen(null, a.name)
        until("invitation", 20000) { a.state.inviteCode.isNotEmpty() }
        c.node.join(null, a.state.inviteCode, c.name)
        until("C is back", 14000) { meshed(phones) }
        assertEquals(left, c.state.selfSlot)
        assertEquals(kept, listOf(a, b, d).map { it.state.selfSlot })
    }

    @Test fun simultaneousReclaimsAndFailedOrInterruptedReleaseDoNotDuplicateAuthority() = runScenario(true) {
        val (a, b, c, d) = phones
        scan(a, b)
        scan(b, c)
        scan(c, d)
        b.barrier = CompletableDeferred()
        a.node.reclaim()
        c.node.reclaim()
        until("revocation barrier") { b.state.role == "transferring" && b.releases == 1 }
        assertTrue(owners().isEmpty())
        assertFalse(b.node.transfer("Camera", "during revoke", d.id))
        b.barrier!!.complete(Unit)
        until("one reclaim wins") { owners().singleOrNull() in listOf(a, c) }
        val winner = owners().single()
        awaitOwner(winner)
        assertEquals(1, a.arrivals.size + c.arrivals.size)
        // A device that cannot let go safely ends Live rather than leave two devices acting.
        winner.failRelease = true
        assertTrue(winner.node.transfer("Camera", "fail closed", d.id))
        paused()
        assertTrue(d.arrivals.isEmpty())
        winner.failRelease = false
        winner.node.reclaim()
        awaitOwner(winner)
        // A stop that lands while the holder is letting go wins over the transfer.
        winner.barrier = CompletableDeferred()
        assertTrue(winner.node.transfer("Camera", "stop while releasing", d.id))
        until("second revocation") { winner.state.role == "transferring" }
        b.node.stop()
        paused()
        winner.barrier!!.complete(Unit)
        delay(150)
        assertTrue(owners().isEmpty() && d.arrivals.isEmpty())
    }

    @Test fun aNewHolderThatCannotListenGivesControlBackToThePreviousOne() = runScenario(false) {
        val (a, b, c) = phones
        scan(a, b)
        scan(b, c)
        // It says at once that it cannot: the previous holder is listening again well inside the wait.
        c.onArrival = "microphone_off"
        var before = b.arrivals.size
        assertTrue(b.node.transfer("", "", c.id))
        until("revert after unready", 500) { b.arrivals.size == before + 1 && b.state.role == "host" && !b.state.takingOver }
        awaitOwner(b)
        assertEquals("" to "", b.arrivals.last())
        assertEquals(listOf("microphone_off"), c.losses)
        assertEquals("reverted" to "microphone_off", b.state.error to b.state.refusal)
        assertEquals("report the failed destination after a revert", c.id, b.state.refusalDeviceId)
        assertEquals(0, b.confirmed)
        assertTrue("unready" in c.kinds() && "revert" in b.kinds() && "reverted" in a.kinds())
        assertTrue(phones.take(3).all { it.stops == 0 })

        // It says nothing at all: the previous holder waits, then takes control back.
        c.onArrival = null
        before = b.arrivals.size
        val started = System.nanoTime()
        assertTrue(b.node.transfer("", "", c.id))
        until("silent holder") { c.state.role == "host" && c.state.takingOver }
        assertFalse(b.node.canAct)
        // For the instant between B taking control back and C hearing of it, both hold it. C was never listening.
        split = true
        until("revert after silence", 3000) { b.arrivals.size == before + 1 }
        assertTrue("waited for the new holder", System.nanoTime() - started >= 650_000_000L)
        until("C heard of it") { !c.node.canAct }
        split = false
        awaitOwner(b)
        assertEquals("timeout", c.losses.last())

        // Its link drops before it was heard: the previous holder does not wait for the clock.
        before = b.arrivals.size
        assertTrue(b.node.transfer("", "", c.id))
        until("silent holder") { c.state.role == "host" }
        split = true // C cannot be told. Until it gives up, it still believes it holds control.
        b.node.cut(c.id)
        until("revert after link loss", 600) { b.arrivals.size == before + 1 }
        awaitOwner(b, listOf(a, b))
        assertEquals("link_lost", b.events().last { it.getString("kind") == "revert" }.getString("why"))
        // C never listened. Its giving up is about a term that is over, and must not end Live for the others.
        until("C gives way", 25000) { !c.node.canAct }
        split = false
        delay(200)
        awaitOwner(b, listOf(a, b))
        assertTrue(listOf(a, b).all { it.stops == 0 })
    }

    @Test fun aLostHolderIsReplacedByThePreviousHolderThenByTheNextInLine() = runScenario(false) {
        val (a, b, c, d) = phones
        scan(a, b)
        scan(b, c)
        scan(c, d)
        move(b, d, "d listens")
        // D drops out of sight while Live is on. B held control before it, so B listens again.
        val before = listOf(a, b, c).map { it.arrivals.size }
        split = true // D is alone now and does not know it.
        for (peer in listOf(a, b, c)) d.node.cut(peer.id)
        until("holder lost is visible") { listOf(a, b, c).all { it.state.holderLost || it.state.ownerId == b.id } }
        awaitOwner(b, listOf(a, b, c))
        d.node.disable()
        split = false
        assertEquals(before.map { it } .let { listOf(it[0], it[1] + 1, it[2]) }, listOf(a, b, c).map { it.arrivals.size })
        assertTrue(listOf(a, b, c).all { it.stops == 0 })
        assertTrue("holder_lost" in a.kinds() && "takeover" in b.kinds() && "takeover_accepted" in a.kinds() && "takeover_accepted" in c.kinds())
        // B leaves while it listens, and says so. Nobody before it is left to ask: the first in id order takes over at once.
        val firstInLine = listOf(a, c).minBy { it.id }
        val other = listOf(a, c).single { it != firstInLine }
        val idle = other.arrivals.size
        b.node.disable()
        awaitOwner(firstInLine, listOf(a, c))
        assertEquals(idle, other.arrivals.size)
        // With Live off nobody takes over: there is nothing to listen for.
        firstInLine.node.stop()
        paused(listOf(a, c))
        firstInLine.node.disable()
        delay(900)
        assertFalse(other.node.canAct)
        assertEquals("paused", other.state.role)
        // Alone and asked to start, it simply does.
        other.node.reclaim()
        until("alone and listening") { other.node.canAct && other.state.role == "host" }
    }

    @Test fun aHolderThatComesBackBehindANewerTermYields() = runScenario(false) {
        val (a, b, c) = phones
        scan(a, b)
        scan(b, c)
        awaitOwner(b)
        // Only the link between A and B breaks. A cannot see the holder, B cannot see A, C sees both.
        split = true
        // Keep them apart until A has acted: the re-introduction needs A to open a listener.
        val apart = CountDownLatch(1)
        a.holdInvitation = apart
        a.node.cut(b.id)
        until("A takes over on its side") { a.node.canAct && a.state.role == "host" }
        apart.countDown()
        assertTrue("C still sees the holder and keeps to it", c.state.ownerId == b.id || c.state.ownerId == a.id)
        // C introduces them again. B sees the newer term, stops, and tells the members that missed it.
        until("everyone follows A", 25000) {
            listOf(a, b, c).all { it.state.ownerId == a.id } && owners() == listOf(a) && meshed(listOf(a, b, c))
        }
        split = false
        assertEquals(listOf("superseded"), b.losses)
        assertEquals(0, phones.sumOf { it.stops })
        assertTrue("reconciled" in b.kinds())
        assertTrue("holder_yielded" in c.kinds() || "takeover_accepted" in c.kinds() || "reconciled" in c.kinds())
    }

    @Test fun twoNewcomersThroughDifferentMembersStillGetDifferentNumbers() = runScenario(false) {
        val (a, b, c, d) = phones
        scan(a, b)
        a.node.listen(null, a.name)
        b.node.listen(null, b.name)
        until("two invitations", 20000) { a.state.inviteCode.isNotEmpty() && b.state.inviteCode.isNotEmpty() }
        c.node.join(null, a.state.inviteCode, c.name)
        d.node.join(null, b.state.inviteCode, d.name)
        until("full mesh", 40000) { meshed(phones) }
        until("numbers settled") {
            slots().sorted() == listOf(0, 1, 2, 3) && phones.all { d0 ->
                d0.state.peers.all { p -> p.slot == phones.single { it.id == p.id }.state.selfSlot }
            }
        }
        assertEquals(listOf(0, 1), listOf(a.state.selfSlot, b.state.selfSlot))
        // If both were given the same number, the one with the larger id is the one that moved.
        if (phones.any { "collision" in it.events().filter { e -> e.getString("kind") == "slot" }.map { e -> e.optString("why") } }) {
            assertEquals(listOf(2, 3), listOf(c.state.selfSlot, d.state.selfSlot))
        }
    }

    @Test fun anOlderBuildIsToldToUpdateAndNoSoundCanTravel() = runScenario(false) {
        val (a) = phones
        a.node.listen(null, a.name)
        until("invitation", 20000) { a.state.inviteCode.isNotEmpty() }
        val closed = CompletableDeferred<String>()
        lateinit var old: PhoneListener
        old = PhoneListener(object : PhoneListener.Events {
            override fun onInvitation(code: String) = Unit
            override fun onOpen() {
                // What a build before control v3 says first.
                old.send(JSONObject().put("type", "hello").put("mesh", 2).put("deviceId", "00000009-0000-4000-8000-000000000000")
                    .put("name", "Old phone").put("mic", false).put("peers", org.json.JSONArray()).put("epoch", 0).toString())
            }
            override fun onText(text: String) = Unit
            override fun onClosed(reason: String) { closed.complete(reason) }
        }, PhoneTestPlatform("192.168.10.99"))
        old.connect(a.state.inviteCode)
        withTimeout(10_000) { closed.await() }
        until("refused with a reason") { a.state.error == "upgrade" && a.state.peers.isEmpty() }
        assertTrue("peer_needs_update" in a.kinds())
        assertTrue(handoffError("upgrade")!!.contains("更新"))
        // Whoever holds control listens with its own microphone. There is nothing left that could carry sound.
        assertTrue(HandoffNode::class.java.declaredMethods.none { it.name.contains("audio", true) || it.name.contains("speech", true) })
        assertTrue(runCatching { Class.forName("org.agentos.live.handoff.PhoneAudio") }.isFailure)
        assertTrue(HandoffState::class.java.declaredFields.none { it.name == "mic" })
    }

    @Test fun cancelledDeniedAndUnreadyMovesNeverChangeTheRememberedChoice() = runScenario(false) {
        val (a, b) = phones
        val saved = mutableListOf<Boolean>()
        a.node.bindMute({ false }) { saved += it }
        b.node.setMuted(true)
        scan(a, b)
        until("both see mute and a live holder") {
            listOf(a, b).all { it.state.ownerMuted == true && it.state.listening }
        }
        val released = b.releases
        fun ask(): String {
            assertTrue(b.node.transfer(targetId = a.id))
            assertEquals(a.id, b.state.confirmationTargetId)
            assertTrue(b.state.canCancel)
            assertFalse(a.state.selfMuted)
            return b.state.confirmationId.also { assertTrue(validUuid(it)) }
        }
        val first = ask()
        assertFalse(b.node.confirm(false, uuid()))
        assertTrue(b.node.cancel())
        assertFalse(b.node.confirm(false, first))
        assertTrue(a.prepares.isEmpty())
        assertEquals(released, b.releases)
        assertTrue(saved.isEmpty())

        a.allow = false
        val second = ask()
        assertFalse(b.node.confirm(false, first))
        assertTrue(b.node.confirm(true, second))
        until("denial before releasing") { b.state.error == "denied" }
        assertEquals(released, b.releases)
        assertTrue(saved.isEmpty())
        assertFalse(a.node.sessionMuted)

        a.allow = true
        a.onArrival = "background_start_refused"
        assertTrue(b.node.confirm(true, ask()))
        until("failed launch returns control") { b.state.error == "reverted" && b.state.listening }
        awaitOwner(b)
        assertFalse(a.node.sessionMuted)
        assertTrue(saved.isEmpty())
        assertTrue(b.state.selfMuted)

        a.onArrival = "listening"
        assertTrue(b.node.confirm(false, ask()))
        awaitOwner(a)
        until("A really listens") { b.state.ownerMuted == false && b.state.listening && b.state.pendingTargetId.isEmpty() }
        assertTrue(saved.isEmpty())
        // Normal to muted does not need another card. B remembers its own choice.
        assertTrue(a.node.transfer(targetId = b.id))
        assertTrue(a.state.confirmationId.isEmpty())
        awaitOwner(b)
        until("B remains muted") { a.state.ownerMuted == true && a.state.pendingTargetId.isEmpty() }
        assertTrue(b.node.confirm(true, ask()))
        awaitOwner(a)
        until("the successful stay-muted choice alone is saved") {
            a.state.selfMuted && b.state.ownerMuted == true && saved == listOf(true)
        }
        a.node.stop()
        paused()
        a.node.reclaim()
        awaitOwner(a)
        assertTrue(a.state.selfMuted)
        assertEquals(listOf(true), saved)
    }

    @Test fun anExplicitReclaimOwnsItsPromptAndRejectsAStaleOrMismatchedReply() = runScenario(false) {
        val (a, b) = phones
        scan(a, b)
        b.node.setMuted(true)
        until("source mute propagated") { a.state.ownerMuted == true }
        assertFalse(a.node.requestClaim())
        val stale = a.state.confirmationId
        assertEquals(a.id, a.state.confirmationTargetId)
        b.node.setMuted(false)
        until("state change invalidates consent") { a.state.confirmationId.isEmpty() }
        assertFalse(a.node.confirm(false, stale))
        assertTrue(a.arrivals.isEmpty())

        b.node.setMuted(true)
        until("new mute") { a.state.ownerMuted == true }
        a.node.reclaim()
        assertTrue(a.node.confirm(false, a.state.confirmationId))
        // The previous owner may already have started preparing. No late offer can use an old id.
        assertTrue(a.node.cancel())
        until("cancelled claim fully settled") { b.kinds().contains("transfer_rejected") && !b.state.canCancel }
        awaitOwner(b)
        assertTrue(a.arrivals.isEmpty())
        assertTrue(b.node.send(a.id, b.node.stamped(frame("prepare", "id" to uuid(), "target" to a.id,
            "requestId" to uuid(), "muted" to false, "fromMuted" to true, "app" to "", "context" to ""))))
        until("late prepare refused") { a.events().count { it.optString("why") == "cancelled" } >= 2 }
        assertTrue(a.prepares.isEmpty())
        a.node.reclaim()
        assertTrue(a.node.confirm(true, a.state.confirmationId))
        awaitOwner(a)
        assertTrue(a.state.selfMuted)
    }

    @Test fun cancelWhileDrainingWaitsForTheBarrierAndReturnsOnlyTheOldHolder() = runScenario(false) {
        val (a, b) = phones
        scan(a, b)
        b.barrier = CompletableDeferred()
        b.node.setMuted(true)
        assertTrue(b.node.transfer(targetId = a.id))
        assertTrue(b.node.confirm(false, b.state.confirmationId))
        until("the old session is draining") { b.state.role == "transferring" }
        assertTrue(b.node.cancel())
        assertFalse(b.state.canCancel)
        assertTrue(owners().isEmpty())
        b.barrier!!.complete(Unit)
        until("only the old muted session has returned") {
            b.state.role == "host" && b.state.selfMuted && b.state.listening && !a.state.canCancel
        }
        awaitOwner(b)
        assertTrue(a.arrivals.isEmpty())
        assertFalse(a.state.selfMuted)
    }

    @Test fun firstInvitationOrDialFailureRestoresStandaloneAndLeavesAReason() = runScenario(false) {
        val (a, b) = phones
        a.hasLanAddress = false
        a.node.listen(null, a.name)
        until("unavailable LAN releases invitation mode") { !a.state.enabled && a.state.error.isNotBlank() }
        assertFalse(a.state.connectionOngoing)
        assertTrue(a.node.canAct)
        a.hasLanAddress = true
        a.node.listen(null, a.name)
        until("invitation") { a.state.inviteCode.isNotEmpty() }
        val expired = a.state.inviteCode
        a.node.cancelInvite()
        assertFalse(a.state.enabled)
        b.node.join(null, expired, b.name)
        until("expired code releases handoff mode", 15_000) { !b.state.enabled && b.state.error.isNotBlank() }
        assertTrue(b.node.canAct)
        assertFalse(b.state.connecting || b.state.inviting || b.state.reconnecting)
        // Retrying after a failure starts a completely fresh group.
        scan(a, b)
        assertTrue(a.state.error.isEmpty() && b.state.error.isEmpty())
    }

    @Test fun aMutedHolderThatExplicitlyDeclinesNeverReassertsOverItsSuccessor() = runScenario(false) {
        val (a, b, c) = phones
        scan(a, b)
        scan(a, c)
        move(b, a, "A has the first id; B is its successor")
        a.node.setMuted(true)
        until("muted state reaches witnesses") { listOf(b, c).all { it.state.ownerMuted == true } }
        a.node.unready("screen_locked")
        awaitOwner(b)
        until("successor stays muted") { listOf(a, b, c).all { it.state.ownerMuted == true } }
        assertFalse("takeover_reasserted" in a.kinds())
    }

    @Test fun aDisconnectedSourceCannotReuseAnExistingMicrophoneDecision() = runScenario(false) {
        val (a, b) = phones
        scan(a, b)
        b.node.setMuted(true)
        until("source mute") { a.state.ownerMuted == true }
        a.node.reclaim()
        val id = a.state.confirmationId
        assertTrue(id.isNotBlank())
        a.node.cut(b.id)
        assertTrue(a.state.confirmationId.isEmpty())
        assertFalse(a.node.confirm(false, id))
        assertTrue(a.arrivals.isEmpty())
    }

    @Test fun aLegacyPrepareCannotOpenTheMicrophoneOrChangePreferences() = runScenario(false) {
        val (a, b) = phones
        scan(a, b)
        val choices = mutableListOf<Boolean>()
        a.node.onPrepare = { _, _ -> choices += a.node.sessionMuted; null }
        val id = uuid()
        assertTrue(b.node.send(a.id, b.node.stamped(frame("prepare", "id" to id, "target" to a.id,
            "app" to "", "context" to ""))))
        until("older offer checked as muted") { choices.isNotEmpty() }
        assertEquals(listOf(true), choices)
        assertTrue(b.node.send(a.id, b.node.stamped(frame("abort", "id" to id, "error" to "cancelled"))))
        until("offer discarded") { !a.state.canCancel }
        assertFalse(a.state.selfMuted || a.node.sessionMuted)
        assertTrue(a.arrivals.isEmpty())
    }

    @Test fun anAutomaticReconnectRetainsTheConnectionServiceBetweenSockets() {
        val betweenDials = HandoffState(enabled = true, error = "", reconnecting = true)
        assertTrue(betweenDials.connectionOngoing)
        assertTrue(betweenDials.copy(error = "disconnected").connectionOngoing)
        assertFalse(betweenDials.copy(reconnecting = false).connectionOngoing)
    }
}

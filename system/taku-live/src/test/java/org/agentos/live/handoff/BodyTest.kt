package org.agentos.live.handoff

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * One connection to the model for a group of phones. Every link and every stream is a real TLS connection with a
 * one-use invitation. The service is a stand-in that records what it is sent and shown, and it is created once.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BodyTest {
    /** The holder's connection to the model. There is to be exactly one for a whole scenario. */
    internal class Service : AnchorLink {
        val sent = CopyOnWriteArrayList<String>()
        val shown = CopyOnWriteArrayList<Long>()
        val own = CopyOnWriteArrayList<String>()
        @Volatile var sink: ((String) -> Unit)? = null
        @Volatile var mineSince = 0L
        @Volatile var lends = 0
        private val clock = AtomicLong(5_000_000)
        override fun send(event: String): Boolean = sent.add(event)
        override fun phoneTime(captured: Long): Long = captured
        override fun picture(jpeg: ByteArray, closeUp: Boolean): Long = clock.addAndGet(400).also { shown += it }
        override val view = 560 to 1264
        override fun lend(sink: (String) -> Unit) {
            lends++
            this.sink = sink
        }
        override fun reclaim(at: Long) {
            mineSince = at
            sink = null
        }
        /** What the service says. It reaches whichever phone is in use. */
        fun says(event: String) {
            sink?.invoke(event) ?: own.add(event)
        }
        fun notices() = sent.map { JSONObject(it) }.filter { it.optString("type") == "input.text.append" }.map { it.getString("text") }
    }

    private class Device(val name: String, index: Int, scope: CoroutineScope) {
        val platform = PhoneTestPlatform("192.168.10.${index + 10}")
        val id = "0000000$index-0000-4000-8000-000000000000"
        val node = HandoffNode(platform, id, timing = HandoffNode.Timing(confirmMs = 700, successionMs = 300, staggerMs = 400, graceMs = 900))
        val state get() = node.state.value
        var refuse: String? = null
        var width = 560
        val clients = CopyOnWriteArrayList<BodyClient>()
        val joined = CopyOnWriteArrayList<String>()
        val ends = CopyOnWriteArrayList<String>()
        val changes = CopyOnWriteArrayList<String>()
        val refusals = CopyOnWriteArrayList<String>()
        val spoken = CopyOnWriteArrayList<String>()
        var hosted = 0
        val client get() = clients.last()

        init {
            node.onPrepare = { _, _ -> null }
            node.onRevoke = {}
            node.onHost = { _, _ ->
                hosted++
                node.listening()
            }
            node.body.onPrepare = { refuse }
            node.body.onStart = { client ->
                clients += client
                // What the session on a real phone does first: it tells the holder the size of its pictures.
                scope.launch { joined += client.connect(width, 1264) ?: "ok" }
                true
            }
            node.body.onEnd = { ends += it }
            node.body.onChanged = { changes += it ?: "moved" }
            node.body.onRefused = { _, why -> refusals += why }
            node.body.speak = { text ->
                spoken += text
                null
            }
        }
    }

    private class Scenario(scope: CoroutineScope) {
        val phones = List(3) { Device(('A' + it).toString(), it + 1, scope) }
        val service = Service()
        private val violations = mutableListOf<String>()
        private val observations = phones.map { device -> scope.launch { device.node.state.collect { observe() } } }

        /**
         * Phones that can be told to touch their own screen: the holder while its own screen is the one in use, or the
         * phone the holder has lent its connection to. A phone that is still getting ready to be shown is told nothing.
         */
        fun actors() = phones.filter { d ->
            d.state.enabled && d.state.role != "waiting" && d.node.canAct &&
                (d.state.role == "host" || phones.any { it.state.role == "host" && it.state.bodyId == d.id })
        }
        private fun observe() {
            val actors = actors()
            if (actors.size > 1) violations += "Two phones may act: " + actors.map { it.name }
        }

        suspend fun until(what: String, ms: Long = 8000, condition: () -> Boolean) {
            val end = System.nanoTime() + ms * 1_000_000
            do {
                observe()
                assertTrue(violations.joinToString(), violations.isEmpty())
                if (condition()) return
                delay(10)
            } while (System.nanoTime() < end)
            fail("Timed out waiting for $what. " + phones.joinToString { "${it.name}=${it.state.role}/${it.state.bodyId.take(8)}/${it.node.canAct}" })
        }

        private fun meshed(joined: List<Device>) = joined.all { d ->
            d.state.connected && d.state.meshReady && d.state.inviteCode.isEmpty() && !d.state.connecting && !d.state.inviting &&
                d.state.peers.map { it.id }.toSet() == joined.map { it.id }.toSet() - d.id
        }

        suspend fun scan(display: Device, scanner: Device) {
            display.node.listen(null, display.name)
            until("invitation", 20000) { display.state.inviteCode.isNotEmpty() }
            scanner.node.join(null, display.state.inviteCode, scanner.name)
            val joined = phones.filter { it.state.enabled }
            until("full mesh", 14000) { meshed(joined) }
        }

        /** [anchor] holds control, listens, and has the group's one connection. */
        suspend fun live(anchor: Device) {
            anchor.node.reclaim()
            until("${anchor.name} holds control") {
                phones.filter { it.state.enabled }.all { it.state.ownerId == anchor.id } && anchor.state.role == "host" && !anchor.state.takingOver
            }
            anchor.node.body.attach(service)
            until("all phones can preview a screen-only switch") {
                phones.filter { it.state.enabled }.all { it.state.keepsMic(it.id) }
            }
        }

        suspend fun bodyIs(anchor: Device, body: Device) = until("${body.name} is the body of ${anchor.name}") {
            anchor.state.bodyId == body.id && body.state.bodyId == body.id && body.joined.lastOrNull() == "ok" &&
                actors() == listOf(body) && anchor.state.role == "host" && body.state.role == "standby"
        }

        suspend fun home(anchor: Device) = until("${anchor.name} is its own body again") {
            anchor.state.bodyId.isEmpty() && actors() == listOf(anchor) && service.sink == null &&
                phones.none { it != anchor && it.state.bodyId.isNotEmpty() }
        }

        suspend fun dispose() {
            phones.forEach { it.node.disable() }
            observations.forEach { it.cancel() }
            withTimeout(20000) { while (phones.any { it.platform.activeKeys.get() > 0 }) delay(10) }
            delay(100)
            assertTrue(violations.joinToString(), violations.isEmpty())
        }
    }

    private fun runScenario(body: suspend Scenario.() -> Unit) {
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(dispatcher)
        try {
            runBlocking {
                withContext(dispatcher) {
                    val scenario = Scenario(this)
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

    private fun commands(vararg sentAt: Long) = JSONObject().put("type", "computer.commands").put(
        "updates",
        JSONArray().apply {
            for (at in sentAt) put(JSONObject().put("op", "ready").put("command_id", "c$at").put("input_video_capture_ntp_ms", at + BodyWire.NTP_EPOCH_MILLIS))
        },
    ).toString()

    private suspend fun next(client: BodyClient) = withTimeoutOrNull(5000) { client.events.receiveCatching().getOrNull() }

    @Test fun theBodyMovesBetweenPhonesAndTheConnectionStays() = runScenario {
        val (a, b, c) = phones
        scan(a, b)
        scan(a, c)
        live(a)
        assertEquals(listOf(a), actors())

        // A to B: control does not move, and nothing is asked of the group's control.
        assertEquals(true, a.node.transfer("", "", b.id))
        bodyIs(a, b)
        assertEquals(0, b.hosted)
        assertTrue(phones.all { it.state.ownerId == a.id })
        assertEquals(1, service.lends)
        val told = service.notices().single()
        assertTrue(told, told.contains("device ${b.state.selfSlot}") && told.contains("560 by 1264") && told.contains("device ${a.state.selfSlot}"))

        // What the service says goes to B, and what B answers goes to the service.
        service.says("""{"type":"computer.label.updated","text":"one"}""")
        assertEquals("""{"type":"computer.label.updated","text":"one"}""", next(b.client))
        assertTrue(service.own.isEmpty())
        assertTrue(b.client.send("""{"type":"computer.command.results","results":[]}"""))
        until("the result reaches the service") { service.sent.any { it.contains("computer.command.results") } }

        // B's pictures are the ones the model sees.
        assertTrue(b.client.picture(ByteArray(40_000) { 7 }, takenAt = 111, closeUp = false))
        until("a picture of B is shown") { service.shown.size == 1 }

        // B to C, asked on the anchor. B stops being operated before C is shown.
        c.width = 720
        assertEquals(true, a.node.transfer("", "", c.id))
        bodyIs(a, c)
        until("B was let go and learns that C is operated") { b.ends.size == 1 && b.state.bodyId == c.id && !b.client.open }
        assertTrue(service.notices().last().contains("720 by 1264"))
        service.says("""{"type":"computer.label.updated","text":"two"}""")
        assertEquals("""{"type":"computer.label.updated","text":"two"}""", next(c.client))

        // Back to A: its own agent hears the service again, and the model is told which view counts.
        a.node.reclaim()
        home(a)
        until("C was let go") { c.ends.size == 1 }
        assertTrue(service.notices().last().contains("device ${a.state.selfSlot} again"))
        assertTrue(service.mineSince > 0)
        service.says("""{"type":"computer.label.updated","text":"three"}""")
        assertEquals(1, service.own.size)

        // One connection throughout, one holder, and nobody was ever handed control.
        assertEquals(listOf(0, 0, 0), phones.map { it.hosted }.let { listOf(it[0] - 1, it[1], it[2]) })
        assertTrue(phones.all { it.state.ownerId == a.id })
        assertFalse(a.node.journal.recent(300).toString().contains("\"transfer_begin\""))
    }

    @Test fun aDecisionIsDatedByTheBodysOwnClock() = runScenario {
        val (a, b) = phones
        scan(a, b)
        live(a)
        assertEquals(true, a.node.transfer("", "", b.id))
        bodyIs(a, b)
        // B took its pictures at 70_000 and 70_420 by its own clock. The anchor showed them at its own times.
        assertTrue(b.client.picture(ByteArray(1000) { 1 }, takenAt = 70_000, closeUp = false))
        until("first picture") { service.shown.size == 1 }
        assertTrue(b.client.picture(ByteArray(1000) { 2 }, takenAt = 70_420, closeUp = false))
        until("second picture") { service.shown.size == 2 }
        val (first, second) = service.shown
        // The service decides on the second picture, on one from before the switch, and on one in between.
        service.says(commands(second, first - 10_000, first + 100))
        assertNotNull(next(b.client))
        assertEquals(70_420, b.client.phoneTime(second))
        assertEquals(70_000, b.client.phoneTime(first + 100))
        // A picture that B never took has no time here, so nothing aimed at it is carried out on B.
        assertEquals(0, b.client.phoneTime(first - 10_000))
        assertEquals(0, b.client.phoneTime(123))
    }

    @Test fun aBodyThatIsLostFallsBackToTheAnchor() = runScenario {
        val (a, b) = phones
        scan(a, b)
        live(a)
        assertEquals(true, a.node.transfer("", "", b.id))
        bodyIs(a, b)
        val before = service.notices().size
        // The two lose sight of each other while B is being operated.
        b.node.cut(a.id)
        home(a)
        assertEquals(listOf("link_lost"), a.changes.drop(1))
        assertTrue(service.notices().drop(before).single().contains("no longer being operated"))
        until("B stopped") { !b.client.open && b.state.bodyId.isEmpty() }
        assertNull(next(b.client))
    }

    @Test fun aBodyCanStopBeingOperatedAndSayWhy() = runScenario {
        val (a, b) = phones
        scan(a, b)
        live(a)
        assertEquals(true, a.node.transfer("", "", b.id))
        bodyIs(a, b)
        // The user ends it on B: its session closes its link, then says it has ended.
        b.client.close("session_ended")
        b.node.body.leave("session_ended")
        home(a)
        assertTrue(b.ends.isEmpty())
        assertTrue(service.notices().last().contains("session_ended"))
        // And it can be asked again.
        assertEquals(true, a.node.transfer("", "", b.id))
        bodyIs(a, b)
        assertEquals(2, b.clients.size)
    }

    @Test fun aPhoneThatCannotBeOperatedSaysWhyAndNothingMoves() = runScenario {
        val (a, b) = phones
        scan(a, b)
        live(a)
        b.refuse = "screen_locked"
        assertEquals(true, a.node.transfer("", "", b.id))
        until("refused with the reason") { a.refusals == listOf("screen_locked") }
        assertEquals(listOf(a), actors())
        assertTrue(b.clients.isEmpty() && a.state.bodyId.isEmpty() && service.lends == 0 && service.notices().isEmpty())
    }

    @Test fun onlyTheHolderCanMakeAPhoneItsBody() = runScenario {
        val (a, b, c) = phones
        scan(a, b)
        scan(a, c)
        live(a)
        // B does not hold control. Its word is not the holder's.
        assertNull(b.node.body.switchTo(c.id, "", ""))
        assertTrue(b.node.send(c.id, b.node.stamped(frame("embody", "id" to uuid()))))
        // Nor does a frame from another term count.
        assertTrue(a.node.send(c.id, a.node.stamped(frame("embody", "id" to uuid())).put("epoch", 99)))
        delay(400)
        assertTrue(c.clients.isEmpty() && c.state.bodyId.isEmpty())
        assertFalse(c.node.journal.recent(300).toString().contains("embody_received"))
        // The Mac is never a body: that is a transfer of control, which this hub leaves alone.
        assertNull(a.node.body.switchTo(MAC_ID, "", ""))
        assertEquals(listOf(a), actors())
    }

    @Test fun askingForThisPhoneMakesItTheBodyNotTheHolder() = runScenario {
        val (a, b) = phones
        scan(a, b)
        live(a)
        // "切到本机" on B, as the user taps it there.
        b.node.reclaim()
        bodyIs(a, b)
        assertEquals(0, b.hosted)
        delay(300)
        assertEquals("", b.state.error)
        assertTrue(b.node.journal.recent(300).toString().contains("reclaim_answered"))
    }

    @Test fun aCancelledOrRejectedBodyReclaimDoesNotStrandTheLocalWaiter() = runScenario {
        val (a, b) = phones
        scan(a, b)
        live(a)
        b.node.reclaim()
        assertTrue(b.node.cancel())
        delay(300)
        assertTrue(b.clients.isEmpty() && b.state.pendingTargetId.isEmpty())
        b.refuse = "screen_locked"
        b.node.reclaim()
        until("the requesting screen hears its own refusal") {
            !a.state.bodyAsked && b.state.error == "denied" && b.state.refusal == "screen_locked"
        }
        assertFalse(b.state.canCancel)
        assertTrue(b.state.pendingTargetId.isEmpty() && b.clients.isEmpty())
        b.refuse = null
        b.node.reclaim()
        bodyIs(a, b)
        // A late disembody from the rejected attempt cannot close a later connection.
        assertTrue(a.node.send(b.id, a.node.stamped(frame("disembody", "id" to uuid(), "why" to "cancelled"))))
        delay(120)
        assertTrue(b.client.open && b.node.body.here)
    }

    @Test fun theOperatedPhoneSwitchesBackOrOnwardWithoutOpeningAnyMicrophone() = runScenario {
        val (a, b, c) = phones
        scan(a, b)
        scan(b, c)
        live(a)
        a.node.setMuted(true)
        until("everyone knows A is muted") { phones.all { it.state.ownerMuted == true } }
        assertTrue(a.node.transfer(targetId = b.id))
        bodyIs(a, b)
        until("the witness knows B is operated") { c.state.bodyId == b.id }
        assertFalse(c.node.transfer(targetId = a.id))
        assertTrue(b.state.keepsMic(c.id))
        assertTrue(b.node.transfer(targetId = c.id))
        bodyIs(a, c)
        until("the witness now knows C is operated") { b.state.bodyId == c.id }
        assertTrue(c.node.transfer(targetId = a.id))
        home(a)
        assertTrue(phones.all { it.state.ownerMuted == true && it.state.confirmationTargetId.isEmpty() })
        assertTrue(a.state.selfMuted)
        assertFalse(b.state.selfMuted || c.state.selfMuted)
        assertEquals(listOf(1, 0, 0), phones.map { it.hosted })
    }

    @Test fun stoppingAnUnansweredScreenSwitchDoesNotReleaseTheOldScreen() = runScenario {
        val (a, b, c) = phones
        scan(a, b)
        scan(a, c)
        live(a)
        assertTrue(a.node.transfer(targetId = b.id))
        bodyIs(a, b)
        assertTrue(a.node.transfer(targetId = c.id))
        assertEquals(c.id, a.state.pendingTargetId)
        assertTrue(a.state.canCancel)
        assertTrue(a.node.cancel())
        delay(250)
        bodyIs(a, b)
        assertFalse(a.state.canCancel)
        assertTrue(c.clients.isEmpty())
        assertEquals(1, service.lends)
    }

    @Test fun theModelNamesTheNextDeviceThroughTheBody() = runScenario {
        val (a, b, c) = phones
        scan(a, b)
        scan(a, c)
        live(a)
        assertEquals(true, a.node.transfer("", "", b.id))
        bodyIs(a, b)
        // Spoken words come out of the phone that listens.
        assertNull(b.client.speak("你好"))
        assertEquals(listOf("你好"), a.spoken)
        assertNotNull(b.client.switch("${b.state.selfSlot}", "", ""))
        assertNotNull(b.client.switch("9", "", ""))
        // "切到 C".
        assertNull(b.client.switch("${c.state.selfSlot}", "", ""))
        bodyIs(a, c)
        // "切到 A", the one that listens.
        assertNull(c.client.switch("${a.state.selfSlot}", "", ""))
        home(a)
        assertTrue(phones.all { it.state.ownerId == a.id })
    }

    @Test fun aBodyEndsWithTheHoldersLive() = runScenario {
        val (a, b) = phones
        scan(a, b)
        live(a)
        assertEquals(true, a.node.transfer("", "", b.id))
        bodyIs(a, b)
        // Live ends for the group. Nobody is operated, and nobody may act.
        a.node.stop()
        until("B is no longer operated") { b.ends.size == 1 && b.state.bodyId.isEmpty() && a.state.bodyId.isEmpty() && actors().isEmpty() }
        assertNull(service.sink)
    }

    @Test fun failedFullSwitchRestoresTheScreenOnlyIfItStillAllowsIt() = runScenario {
        val (a, b, c) = phones
        scan(a, b)
        scan(a, c)
        live(a)
        a.node.setMuted(true)
        c.node.body.single = { false }
        c.node.optionsChanged()
        until("preview a full transfer to C") { !a.state.keepsMic(c.id) }
        assertTrue(a.node.transfer("", "", b.id))
        bodyIs(a, b)

        // A still owns the microphone. C receives a muted turn but cannot start, so both
        // the old microphone choice and the B screen must come back, without the command.
        c.node.onHost = { _, _ -> c.node.unready("screen_locked") }
        assertTrue(a.node.transfer("", "never replay", c.id))
        assertTrue(a.node.confirm(true, a.state.confirmationId))
        until("A goes back to its old screen") { a.hosted == 2 && b.clients.size == 2 }
        bodyIs(a, b)
        assertTrue(a.state.selfMuted)
        assertFalse(c.state.selfMuted)
        assertFalse(service.notices().last().contains("never replay"))

        // Cancellation after release must also wait for the barrier and re-check B's permission.
        val barrier = CompletableDeferred<Unit>()
        a.node.onRevoke = { barrier.await() }
        try {
            assertTrue(a.node.transfer("", "", c.id))
            assertTrue(a.node.confirm(true, a.state.confirmationId))
            until("A drains input") { a.state.role == "transferring" }
            b.refuse = "screen_locked"
            assertTrue(a.node.cancel())
            assertEquals(2, a.hosted)
        } finally {
            barrier.complete(Unit)
        }
        until("B declines the fresh request") { a.hosted == 3 && a.refusals.lastOrNull() == "screen_locked" }
        home(a)
        assertEquals(2, b.clients.size)
        assertTrue(a.state.selfMuted)
    }

    @Test fun withTheValveOffControlItselfMoves() = runScenario {
        val (a, b) = phones
        scan(a, b)
        live(a)
        a.node.body.single = { false }
        assertEquals(true, a.node.transfer("", "", b.id))
        until("B holds control") { phones.take(2).all { it.state.ownerId == b.id } && b.state.role == "host" && !b.state.takingOver }
        assertEquals(1, b.hosted)
        assertTrue(b.clients.isEmpty() && service.lends == 0)
    }

    @Test fun picturesArriveQuicklyAndOnlyTheNewestWaits() = runScenario {
        val (a, b) = phones
        scan(a, b)
        live(a)
        assertEquals(true, a.node.transfer("", "", b.id))
        bodyIs(a, b)
        val picture = ByteArray(150_000) { (it * 31).toByte() }
        var worst = 0L
        repeat(10) { round ->
            val before = service.shown.size
            val began = System.nanoTime()
            assertTrue(b.client.picture(picture, takenAt = 1000L + round, closeUp = false))
            until("picture $round") { service.shown.size > before }
            worst = maxOf(worst, (System.nanoTime() - began) / 1_000_000)
        }
        println("BodyTest: slowest of 10 pictures of 150 kB took $worst ms from one phone to the model's link")
        assertTrue("a picture took $worst ms", worst < 400)
        // A burst never queues: what was not sent yet is replaced.
        val before = service.shown.size
        repeat(200) { b.client.picture(picture, takenAt = 5000L + it, closeUp = false) }
        delay(600)
        assertTrue(service.shown.size - before in 1..199)
        assertTrue(b.client.open && a.state.bodyId == b.id)
    }
}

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
import org.junit.Assert.*
import org.junit.Test

/** Every edge uses a real TLS listener, certificate pin and one-use invitation.
 * Only the Android network interface and keystore are replaced for this JVM. */
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneMeshTest {
    private class Device(val name: String, index: Int) {
        val platform = PhoneTestPlatform("192.168.10.${index + 10}")
        val id = "0000000$index-0000-4000-8000-000000000000"
        @Volatile var holdInvitation: CountDownLatch? = null
        val node = HandoffNode(object : PhoneListener.Platform by platform {
            override fun identity(): PhoneListener.Identity {
                check(holdInvitation?.await(10, TimeUnit.SECONDS) != false)
                return platform.identity()
            }
        }, id)
        val state get() = node.state.value
        val prepares = mutableListOf<Pair<String, String>>()
        val arrivals = mutableListOf<Pair<String, String>>()
        val receipts = mutableListOf<Boolean>()
        val declines = mutableListOf<String>()
        var releases = 0
        var stops = 0
        var allow = true
        var failRelease = false
        var barrier: CompletableDeferred<Unit>? = null
    }

    private class Scenario(scope: CoroutineScope, reverse: Boolean) {
        val phones = List(4) { Device(('A' + it).toString(), if (reverse) 4 - it else it + 1) }
        private val violations = mutableListOf<String>()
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
                }
                node.onResult = { receipts += it }
                node.onRejected = { declines += it }
                node.onStop = { stops++ }
            }
        }

        fun owners() = phones.filter { it.state.enabled && it.node.canAct }
        private fun observe() {
            val owners = owners()
            if (owners.size > 1) violations += "Multiple hosts: " + owners.map { it.name }
        }

        private fun summary() = phones.joinToString { d ->
            "${d.name}=${d.state.role}/${d.state.peers.size}/${d.state.meshReady}/${d.state.error}"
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

        suspend fun scan(display: Device, scanner: Device) {
            display.node.listen(null, false, display.name)
            until("invitation", 20000) { display.state.inviteCode.isNotEmpty() }
            scanner.node.join(null, display.state.inviteCode, false, scanner.name)
            val joined = phones.filter { it.state.enabled }
            // Complete on the first introduction, before the 17-second repair retry.
            until("full mesh after ${scanner.name} scanned ${display.name}", 14000) {
                joined.all { d -> d.state.connected && d.node.ready && d.state.meshReady &&
                    d.state.inviteCode.isEmpty() && !d.state.connecting && !d.state.inviting &&
                    d.state.peers.map { it.id }.toSet() == joined.map { it.id }.toSet() - d.id }
            }
            awaitOwner(phones[1])
        }

        suspend fun awaitOwner(target: Device) {
            until("sole host ${target.name}") {
                owners() == listOf(target) && phones.filter { it.state.enabled }.all {
                    it.state.ownerId == target.id && it.state.role == if (it == target) "host" else "standby"
                }
            }
        }

        suspend fun move(from: Device, to: Device, tag: String) {
            val arrivals = phones.map { it.arrivals.size }
            val prepares = phones.map { it.prepares.size }
            val before = from.receipts.size
            val releases = from.releases
            val action = "Camera" to tag
            assertTrue(from.node.transfer(action.first, action.second, to.id))
            assertFalse(from.node.transfer("Camera", "duplicate", to.id))
            awaitOwner(to)
            until("single receipt") { from.receipts.size > before }
            assertEquals(listOf(true), from.receipts.drop(before))
            assertEquals(releases + 1, from.releases)
            phones.forEachIndexed { index, d ->
                val desired = if (to == d) listOf(action) else emptyList()
                assertEquals(desired, d.prepares.drop(prepares[index]))
                assertEquals(desired, d.arrivals.drop(arrivals[index]))
            }
        }

        suspend fun paused() = until("global stop") {
            owners().isEmpty() && phones.filter { it.state.enabled }.all { it.state.role == "paused" }
        }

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
        fun kinds(device: Device) = device.node.journal.recent(300).let { all ->
            (0 until all.length()).map { all.getJSONObject(it) }
        }
        val rejected = kinds(b).last { it.getString("kind") == "transfer_rejected" }
        assertEquals("screen_locked", rejected.getString("detail"))
        assertEquals(d.id.take(4), rejected.getString("by"))
        val refused = kinds(d).last { it.getString("kind") == "prepare_received" }
        assertFalse(refused.getBoolean("ok"))
        assertEquals("screen_locked", refused.getString("why"))
        assertEquals("Camera", refused.getString("app"))
        // The task's words never reach a journal, only their length.
        assertTrue(phones.none { kinds(it).toString().contains("only ") || kinds(it).toString().contains("\"denied\",\"context") })
        assertEquals(6, refused.getInt("context_chars"))
        assertEquals(released, b.releases)
        awaitOwner(b)
        d.allow = true
        move(b, d, "retry after denial")
        assertEquals("a success clears the old refusal", "" to "", d.state.error to d.state.refusal)
        assertTrue(kinds(b).any { it.getString("kind") == "commit" } && kinds(d).any { it.getString("kind") == "accept" })
        // A witness can stop the entire group.
        a.node.stop()
        paused()
        assertTrue(phones.all { it.stops > 0 })
        assertFalse(d.node.transfer("Camera", "stopped", c.id))
        c.node.reclaim()
        awaitOwner(c)
        // The last token holder leaves. Remaining members cannot elect themselves.
        c.node.disable()
        until("three survivors without a token") {
            listOf(a, b, d).all { it.state.peers.size == 2 && it.state.role == "paused" && !it.node.canAct }
        }
        listOf(a, b, d).forEach { it.node.reclaim() }
        delay(150)
        assertTrue(owners().isEmpty())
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
        winner.failRelease = true
        assertTrue(winner.node.transfer("Camera", "fail closed", d.id))
        paused()
        assertTrue(d.arrivals.isEmpty())
        winner.failRelease = false
        winner.node.reclaim()
        awaitOwner(winner)

        winner.barrier = CompletableDeferred()
        assertTrue(winner.node.transfer("Camera", "stop while releasing", d.id))
        until("second revocation") { winner.state.role == "transferring" }
        b.node.stop()
        paused()
        winner.barrier!!.complete(Unit)
        delay(100)
        assertTrue(d.arrivals.isEmpty() && owners().isEmpty())
        d.node.reclaim()
        awaitOwner(d)
    }
}

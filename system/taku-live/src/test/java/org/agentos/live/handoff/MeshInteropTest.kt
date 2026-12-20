package org.agentos.live.handoff

import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Optional companion to scripts/macos/handoffMeshInteropV3.mts in the desktop repo: the real Kotlin nodes against the
 * real DesktopMesh, control v3. Both sides shorten the same waits, their order is unchanged.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MeshInteropTest {
    @Test fun phonesAndMac() {
        val dir = System.getenv("TAKU_MESH_FIXTURE_DIR")
        assumeTrue(!dir.isNullOrBlank())
        val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(main)
        try {
            runBlocking {
                withContext(main) {
                    for (trial in listOf("phones", "mac")) withTimeout(150_000) { exercise(File(dir!!), trial) }
                }
            }
        } finally {
            Dispatchers.resetMain()
            main.close()
        }
    }

    private class Phone(index: Int, val name: String) {
        val platform = PhoneTestPlatform("192.168.12.${index + 10}")
        val node = HandoffNode(
            platform,
            timing = HandoffNode.Timing(confirmMs = 700, successionMs = 300, staggerMs = 400, graceMs = 900),
        )
        val state get() = node.state.value
        val id get() = state.selfId
        val arrivals = mutableListOf<String>()
        val reverts = mutableListOf<String>()
        var receipts = 0
        var released = 0
        var stops = 0
    }

    private suspend fun exercise(folder: File, trial: String) {
        val a = Phone(0, "WP500 Ultra")
        val b = Phone(1, "Pixel 9")
        val c = Phone(2, "Pixel 9")
        val phones = mutableListOf(a, b)
        var split = false
        fun file(key: String) = File(folder, "$trial.$key")
        fun mac() = runCatching { JSONObject(file("json").readText()) }.getOrDefault(JSONObject())
        fun describe() = "$trial ${phones.map { "${it.name}=${it.state}/${it.state.ownerId.take(4)}/${it.state.selfSlot}" }} mac=${mac()}"
        suspend fun waitFor(label: String, ms: Int = 20_000, ready: () -> Boolean) {
            repeat(ms / 10) {
                // A new body can prepare its view, but receives no model actions until the holder lends it the link.
                val acting = phones.count { p ->
                    p.state.enabled && p.state.role != "waiting" && p.node.canAct &&
                        (p.state.role == "host" || phones.any { it.state.role == "host" && it.state.bodyId == p.id })
                } +
                    (if (mac().optString("role") == "host") 1 else 0)
                if (!split) check(acting <= 1) { "two holders at $label: ${describe()}" }
                if (ready()) return
                delay(10)
            }
            fail("$label: ${describe()}")
        }
        suspend fun command(value: String) {
            file("ack").delete()
            file("stage").writeText(value)
            check(file("stage").renameTo(file("command")))
            // The fixture leaves at once on "done" and removes its files.
            if (value != "done") waitFor("ack $value") { file("ack").exists() && file("ack").readText() == value }
        }
        /** Everybody names [owner] as the one that listens, and only it acts. */
        suspend fun held(owner: String, among: List<Phone> = phones, label: String = "holder") = waitFor("$label ${owner.take(4)}") {
            val m = mac()
            among.all { it.state.ownerId == owner && it.state.role == (if (it.id == owner) "host" else "standby") && !it.state.takingOver } &&
                m.optString("ownerId") == owner && m.optString("role") == (if (owner == MAC_ID) "host" else "standby") &&
                m.optBoolean("listening")
        }
        suspend fun stopped(label: String) = waitFor(label) {
            phones.all { it.state.role == "paused" } && mac().optString("role") == "paused"
        }
        suspend fun scan(listener: Phone, scanner: Phone) {
            listener.node.listen(null, listener.name)
            waitFor("show invitation") { listener.state.inviteCode.isNotBlank() }
            scanner.node.join(null, listener.state.inviteCode, scanner.name)
        }
        suspend fun meshed(count: Int, among: List<Phone> = phones) = waitFor("mesh of ${count + 1}", 30_000) {
            among.all { it.state.peers.size == count && it.state.meshReady && !it.state.inviting && !it.state.connecting } &&
                mac().optInt("count") == among.size && mac().optBoolean("meshReady")
        }
        fun slots(among: List<Phone> = phones) = among.map { it.state.selfSlot } + mac().optInt("selfSlot", -1)
        try {
            for (phone in phones + c) with(phone) {
                node.onRevoke = { check(!node.canAct) }
                node.onPrepare = { app, _ -> "app_not_found".takeUnless { app == "Camera" || app.isEmpty() } }
                node.onHost = { app, context ->
                    arrivals += "$app/$context"
                    if (app.isNotBlank()) node.result(true)
                    node.listening()
                }
                node.onResult = { if (it) receipts++ }
                node.onReleased = { released++ }
                node.onReverted = { reverts += it }
                node.onStop = { stops++ }
            }
            waitFor("desktop") { file("pair").exists() }

            // 1 and 2. Genesis with the Mac, or two phones first and the Mac through a member.
            if (trial == "mac") {
                a.node.join(null, file("pair").readText(), a.name)
                waitFor("genesis with the Mac") { a.state.connected && a.state.role == "paused" && mac().optString("role") == "paused" && mac().optInt("count") == 1 }
                assertEquals("the inviting Mac is 0, the joiner is 1", listOf(1, 0), listOf(a.state.selfSlot, mac().optInt("selfSlot", -1)))
                assertFalse(a.node.canAct && mac().optBoolean("canAct") && mac().optString("role") == "host")
                scan(a, b)
            } else {
                scan(a, b)
                waitFor("two phones") { phones.all { it.state.peers.size == 1 && it.state.meshReady && it.state.role == "paused" } }
                assertEquals(listOf(0, 1), phones.map { it.state.selfSlot })
                b.node.join(null, file("pair").readText(), b.name)
            }
            meshed(2)
            assertEquals("every member has its own number: ${describe()}", 3, slots().toSet().size)
            assertTrue(slots().all { it in 0..3 })
            val numbers = slots()
            stopped("a new group is stopped")

            // 3. Starting Live on a phone of a stopped group claims the turn.
            a.node.reclaim()
            held(a.id)
            assertEquals(listOf("/"), a.arrivals)

            // 4. Phone to Mac. The phone is only released once the Mac says it listens.
            var released = a.released
            var receipts = a.receipts
            assertTrue(a.node.transfer("Calculator", "handoff to desktop", MAC_ID))
            held(MAC_ID)
            waitFor("released and receipt") { a.released == released + 1 && a.receipts == receipts + 1 }

            // 5. Mac to the other phone.
            command("transfer:${b.id}")
            held(b.id)
            assertEquals(listOf("Camera/handoff to phone"), b.arrivals)
            waitFor("Mac receipt") { mac().optInt("results") == 1 }

            // 6. The Mac is given the turn and cannot listen: the phone takes it back, and every term still agrees.
            command("mode:no_microphone_permission")
            var term = mac().optInt("term")
            assertTrue(b.node.transfer("", "", MAC_ID))
            waitFor("revert after unready") { mac().optInt("term") == term + 2 } // commit and revert are one term each
            held(b.id, label = "reverted")
            assertTrue(b.node.transfer("Camera", "after unready", a.id))
            held(a.id, label = "terms agree after unready")

            // 7. The Mac says nothing at all: the phone takes the turn back when the wait is over.
            command("mode:silent")
            term = mac().optInt("term")
            assertTrue(a.node.transfer("", "", MAC_ID))
            // Until the revert reaches it, the silent Mac still believes it holds the turn. It is not listening.
            split = true
            waitFor("revert after silence") { mac().optInt("term") == term + 2 }
            split = false
            held(a.id, label = "reverted after silence")
            assertFalse(mac().optBoolean("canAct"))
            command("mode:listening")
            // The same the other way round: a phone that never says it listens loses the turn to the Mac again.
            assertTrue(a.node.transfer("Calculator", "handoff to desktop", MAC_ID))
            held(MAC_ID)
            b.node.onHost = { _, _ -> }
            val hosts = mac().optInt("hosts")
            split = true // the same window, the other way round
            command("transfer:${b.id}")
            waitFor("Mac took the turn back from a silent phone") { mac().optInt("hosts") == hosts + 1 && mac().optString("role") == "host" }
            waitFor("the silent phone heard the revert") { b.state.role == "standby" }
            split = false
            b.node.onHost = { app, context ->
                b.arrivals += "$app/$context"
                if (app.isNotBlank()) b.node.result(true)
                b.node.listening()
            }
            held(MAC_ID, label = "Mac reverted")
            assertEquals("revert", mac().getJSONArray("causes").let { it.getString(it.length() - 1) })

            // 8. The listening phone disappears. The one that held the turn before it listens again: here the Mac.
            command("transfer:${b.id}")
            held(b.id)
            split = true // B is alone and does not know it.
            b.node.cut(a.id)
            b.node.cut(MAC_ID)
            if (trial == "phones") {
                // B has no links left, but its manually paired desktop is still eligible for retries.
                assertTrue(b.state.reconnecting && b.state.connectionOngoing)
                assertFalse(b.state.connected || b.state.connecting)
            }
            held(MAC_ID, among = listOf(a), label = "Mac succeeds the lost phone")
            assertEquals("takeover", mac().getJSONArray("causes").let { it.getString(it.length() - 1) })
            b.node.disable()
            split = false
            waitFor("B left") { a.state.peers.size == 1 && mac().optInt("count") == 1 }
            assertEquals("numbers do not move when somebody leaves", listOf(numbers[0], numbers[2]), slots(listOf(a)))
            // And a phone succeeds a lost phone: A before B, B drops, A listens again.
            scan(a, b)
            meshed(2)
            assertEquals(3, slots().toSet().size)
            command("transfer:${a.id}")
            held(a.id)
            assertTrue(a.node.transfer("Camera", "peer", b.id))
            held(b.id)
            split = true
            b.node.cut(a.id)
            b.node.cut(MAC_ID)
            held(a.id, among = listOf(a), label = "the previous phone succeeds")
            b.node.disable()
            split = false
            waitFor("B left again") { a.state.peers.size == 1 && mac().optInt("count") == 1 }
            scan(a, b)
            meshed(2)
            held(a.id, label = "a newcomer learns who listens")

            // 9. Stop from either side ends Live for all and changes nothing else.
            var stops = phones.map { it.stops }
            command("stop")
            stopped("stopped by the Mac")
            assertEquals(stops.map { it + 1 }, phones.map { it.stops })
            meshed(2)
            assertEquals(3, slots().toSet().size)
            b.node.reclaim()
            held(b.id, label = "claimed after a stop")
            val macStops = mac().optInt("stops")
            b.node.stop()
            stopped("stopped by a phone")
            waitFor("Mac told its session") { mac().optInt("stops") == macStops + 1 }
            meshed(2)
            command("claim")
            held(MAC_ID, label = "the Mac claims a stopped group")
            assertEquals("claim", mac().getJSONArray("causes").let { it.getString(it.length() - 1) })
            // A phone asks the listening Mac for the turn.
            a.node.reclaim()
            held(a.id, label = "reclaimed from the Mac")

            // 10. The native UI can preview a destination on either side of the protocol.
            // A cancelled decision is local only, and must not start a desktop session.
            command("mute:off")
            a.node.setMuted(true)
            waitFor("desktop sees muted A and advertises its choice") {
                mac().opt("ownerMuted") == true && a.state.mutedAt(MAC_ID) == false
            }
            assertTrue(a.node.transfer(targetId = MAC_ID))
            assertEquals(MAC_ID, a.state.confirmationTargetId)
            val discarded = a.state.confirmationId
            assertTrue(a.node.cancel())
            assertFalse(a.node.confirm(false, discarded))
            held(a.id, label = "cancelling preserves A")

            // The desktop chooses to stay muted. A phone can then explicitly take the microphone.
            command("claim:muted")
            held(MAC_ID, label = "desktop takes over muted")
            waitFor("muted desktop reported to both phones") {
                mac().opt("selfMuted") == true && phones.all { it.state.ownerMuted == true }
            }
            b.node.reclaim()
            assertEquals(b.id, b.state.confirmationTargetId)
            assertTrue(b.node.confirm(false, b.state.confirmationId))
            held(b.id, label = "B confirms listening")
            waitFor("desktop observes B listening") { mac().opt("ownerMuted") == false }
            assertFalse(b.state.selfMuted)

            // And the same confirmations in the other direction.
            command("mute:off")
            b.node.setMuted(true)
            waitFor("B mute reaches the desktop") {
                mac().opt("ownerMuted") == true && b.state.mutedAt(MAC_ID) == false
            }
            command("claim:listen")
            held(MAC_ID, label = "desktop explicitly listens")
            waitFor("desktop microphone on") { phones.all { it.state.ownerMuted == false } }
            a.node.setMuted(false)
            command("mute:on")
            waitFor("A sees the desktop mute") { a.state.ownerMuted == true }
            assertFalse(a.node.requestClaim())
            assertTrue(a.node.confirm(true, a.state.confirmationId))
            held(a.id, label = "A takes control silently")
            waitFor("A's confirmed mute reaches everyone") {
                a.state.selfMuted && b.state.ownerMuted == true && mac().opt("ownerMuted") == true
            }

            // 11. C scans a standby phone. It learns the existing holder's ready and mute state
            // from the live mesh, without needing a replay of the original acknowledgement.
            phones += c
            scan(b, c)
            meshed(3)
            held(a.id, label = "third phone joins while A holds control")
            waitFor("four stable device numbers and ready state") {
                slots().sorted() == listOf(0, 1, 2, 3) &&
                    phones.all { it.state.listening && it.state.ownerMuted == true }
            }
            val agreed = slots()
            // No microphone, GPU or model is used. Only the model connection is a stand-in.
            val service = BodyTest.Service()
            val scope = CoroutineScope(currentCoroutineContext())
            for (phone in listOf(b, c)) {
                phone.node.body.onPrepare = { null }
                phone.node.body.onStart = { client ->
                    scope.launch { check(client.connect(560, 1264) == null) }
                    true
                }
            }
            a.node.body.attach(service)
            waitFor("shared connection available") { phones.all { it.state.keepsMic(it.id) } }
            fun seesBody(id: String) = phones.all { it.state.ownerId == a.id && it.state.bodyId == id } &&
                mac().optString("ownerId") == a.id && mac().optString("bodyId") == id
            assertTrue(a.node.transfer(targetId = b.id))
            waitFor("desktop sees B operated with A still muted") { seesBody(b.id) }
            assertTrue(b.node.transfer(targetId = c.id))
            waitFor("desktop sees C operated with A still muted") { seesBody(c.id) }
            assertTrue(c.node.transfer(targetId = a.id))
            waitFor("operation returns to A") { seesBody("") }
            a.node.body.detach(service)
            waitFor("next handoff will move the microphone") { !c.state.keepsMic(c.id) }

            // Full handoff through all four endpoints, with the identical phone names still distinct.
            c.node.reclaim()
            assertTrue(c.node.confirm(true, c.state.confirmationId))
            held(c.id, label = "third phone takes the muted turn")
            command("claim:muted")
            held(MAC_ID, label = "desktop reclaims from the third phone")
            command("transfer:${b.id}")
            held(b.id, label = "desktop chooses the other identically named phone")
            assertTrue(b.node.transfer(targetId = a.id))
            held(a.id, label = "turn returns to A")
            assertEquals(agreed, slots())
            assertTrue(phones.all { it.state.selfMuted })

            command("done")
            waitFor("Mac departure") { phones.all { it.state.peers.size == 2 && it.state.meshReady } }
            // B explicitly left twice and returned on one-use introductions, which must not be saved.
            if (trial == "mac") assertTrue("a saved desktop keeps reconnecting", a.state.reconnecting)
            assertFalse("an introduction is not a saved credential", b.state.reconnecting || c.state.reconnecting)
            assertTrue("An idle Mac leaving must not stop the phones", phones.all { it.state.ownerId == a.id })
        } finally {
            phones.forEach { it.node.disable() }
            // The TLS read thread dispatches onClosed after releasing its key. Drain it before resetMain.
            withTimeout(20_000) { while (phones.any { it.platform.activeKeys.get() > 0 }) delay(10) }
            delay(100)
        }
    }
}

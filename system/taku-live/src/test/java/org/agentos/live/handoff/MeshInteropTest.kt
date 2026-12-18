package org.agentos.live.handoff

import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Optional companion to scripts/macos/handoffMeshInterop.mts in the desktop repo. */
@OptIn(ExperimentalCoroutinesApi::class)
class MeshInteropTest {
    @Test fun threePhonesAndMac() {
        val dir = System.getenv("TAKU_MESH_FIXTURE_DIR")
        assumeTrue(!dir.isNullOrBlank())
        val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(main)
        try {
            runBlocking {
                withContext(main) {
                    for (trial in listOf("phones", "mac")) withTimeout(120_000) { exercise(File(dir!!), trial) }
                }
            }
        } finally {
            Dispatchers.resetMain()
            main.close()
        }
    }

    private suspend fun exercise(folder: File, trial: String) {
        val phones = List(3) { HandoffNode(PhoneTestPlatform("192.168.12.${it + 10}")) }
        val names = listOf("WP500 Ultra", "Pixel 9", "Pixel 9")
        val messages = List(3) { mutableListOf<String>() }
        val receipts = IntArray(3)
        val events = mutableListOf<String>()
        fun state(index: Int) = phones[index].state.value
        fun file(key: String) = File(folder, "$trial.$key")
        fun command(value: String) {
            file("stage").writeText(value)
            check(file("stage").renameTo(file("command")))
        }
        fun desktop() = if (file("json").exists()) JSONObject(file("json").readText()) else JSONObject()
        suspend fun waitFor(label: String, ready: () -> Boolean) {
            repeat(2800) {
                check(phones.count { it.state.value.enabled && it.canAct } <= 1)
                if (ready()) return
                delay(10)
            }
            fail("$trial $label: ${phones.map { it.state.value }} desktop=${desktop()}")
        }
        suspend fun scan(listener: Int, scanner: Int) {
            phones[listener].listen(null, true, names[listener])
            waitFor("show invitation") { state(listener).inviteCode.isNotBlank() }
            phones[scanner].join(null, state(listener).inviteCode, true, names[scanner])
            // The listener may publish the peer before the scanner has finished joining.
            // The next scan can use that scanner as its listener only after both sides settle.
            waitFor("direct phone link") {
                val a = state(listener)
                val b = state(scanner)
                !a.inviting && !b.connecting && a.meshReady && b.meshReady &&
                    a.peers.any { it.id == b.selfId } && b.peers.any { it.id == a.selfId }
            }
        }
        fun owner(index: Int) = if (index == 3) MAC_ID else state(index).selfId
        suspend fun synced(index: Int) = waitFor("host $index") {
            val mac = desktop()
            phones.all { it.state.value.let { s -> s.peers.size == 3 && s.meshReady && s.ownerId == owner(index) } } &&
                mac.optInt("count") == 3 && mac.optBoolean("meshReady") && mac.optString("ownerId") == owner(index)
        }
        try {
            phones.forEachIndexed { i, node ->
                node.onRevoke = { check(!node.canAct) }
                node.onPrepare = { app, _ -> "app_not_found".takeUnless { app == "Camera" || app.isEmpty() } }
                node.onHost = { app, context ->
                    if (app.isNotBlank()) {
                        events += "$i/$app/$context"
                        node.result(true)
                    }
                }
                node.onResult = { if (it) receipts[i]++ }
                node.onSpeech = { messages[i] += it }
            }
            waitFor("desktop") { file("pair").exists() }
            if (trial == "phones") {
                scan(1, 0)
                scan(0, 2)
                waitFor("three direct links without desktop") { phones.all { it.state.value.peers.size == 2 && it.state.value.meshReady } }
                // The Mac joins through a standby device that already belongs to a network.
                phones[1].join(null, file("pair").readText(), true, names[1])
            } else {
                phones[0].join(null, file("pair").readText(), true, names[0])
                waitFor("desktop pair") { state(0).role == "host" }
                command("invite")
                waitFor("second desktop QR") { file("invite").exists() }
                phones[1].join(null, file("invite").readText(), true, names[1])
                waitFor("automatic phone link") { (0..1).all { state(it).peers.size == 2 && state(it).meshReady } }
                scan(1, 2)
            }
            synced(0)
            assertEquals("8300", state(0).selfName)
            assertNotEquals(state(1).selfName, state(2).selfName)
            assertFalse(phones[0].transfer()) // a vague destination cannot pick a random phone
            val route = listOf(0, 1, 0, 2, 0, 3, 1, 2, 1, 3, 2, 3, 0)
            assertEquals(12, route.zipWithNext().toSet().size)
            for ((from, to) in route.zipWithNext()) {
                val before = if (from == 3) 0 else receipts[from]
                val count = events.size
                if (from == 3) command(owner(to))
                else {
                    val app = if (to == 3) "Calculator" else "Camera"
                    val task = if (to == 3) "handoff to desktop" else "peer"
                    assertTrue(phones[from].transfer(app, task, owner(to)))
                }
                synced(to)
                if (from != 3) waitFor("receipt") { receipts[from] == before + 1 }
                if (to == 3) {
                    waitFor("speech") { messages[from] == listOf("received") }
                    assertEquals(listOf(from), phones.indices.filter { state(it).mic })
                    phones.forEach { it.sendAudio(byteArrayOf(10, 11)) }
                    waitFor("audio reply") { messages[from] == listOf("received", "ok") }
                    messages[from].clear()
                    assertTrue(messages.all { it.isEmpty() })
                    assertEquals(count, events.size)
                } else {
                    val request = if (from == 3) "handoff to phone" else "peer"
                    assertEquals(listOf("$to/Camera/$request"), events.drop(count))
                }
            }
            delay(150)
            command("done")
            waitFor("Mac departure") { phones.all { it.state.value.peers.size == 2 && it.state.value.meshReady } }
            assertTrue("An idle Mac leaving must not stop the phones", phones.all { it.state.value.ownerId == owner(0) })
            assertTrue(phones[0].transfer(targetId = owner(2)))
            waitFor("no Mac required") { phones.all { it.state.value.ownerId == owner(2) } }
        } finally {
            phones.forEach { it.disable() }
        }
    }
}

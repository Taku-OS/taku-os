package org.agentos.lab

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.ArrayDeque
import java.util.Base64
import java.util.concurrent.Executor
import org.json.JSONArray
import org.json.JSONObject
import org.taku.acphost.*

/** Real signatures, hashes and atomic files. Clock, network and launcher are controlled. */
internal object RuntimeUpdatesTest {
    private class Jobs : Executor {
        val queue = ArrayDeque<Runnable>()
        override fun execute(job: Runnable) { queue.add(job) }
        fun drain() { while (queue.isNotEmpty()) queue.remove().run() }
    }

    fun run() {
        val root = Files.createTempDirectory("runtime-store").toFile()
        try { test(root) } finally { root.deleteRecursively() }
    }

    private fun test(root: File) {
        check(runtimeLayouts.getValue("agy").cliVersion("1.6.5") == "1.6.5")
        check(runtimeLayouts.getValue("opencode").cliVersion("opencode v2.6.7") == "2.6.7")
        check(runtimeLayouts.getValue("opencode").cliVersion("opencode v2.6.70") != "2.6.7")
        check(runtimeLayouts.getValue("codex").cliVersion("codex-cli 0.180.0") == "0.180.0")
        check(runtimeLayouts.getValue("claude").cliVersion("2.1.358 (Claude Code)") == "2.1.358")
        check(runtimeLayouts.getValue("dsh").cliVersion("0.3.0-rc.4") == "0.3.0-rc.4")
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val encoder = Base64.getEncoder()
        var now = 1800000000000L
        val versions = JSONObject().put("codex", "0.161.0").put("claude", "2.1.345").put("dsh", "0.3.0-rc.2").put("opencode", "2.6.6")
            .put("agy", "1.0.0")
        val config = JSONObject().put("publicKey", encoder.encodeToString(keys.public.encoded)).put("versions", versions)
        val channel = RuntimeChannel(config) { now / 1000 }
        val system = File(root, "system")
        val common = listOf("bin/ld-musl", "etc/taku-acp/lib/libgcc_s.so.1", "etc/taku-acp/lib/libstdc++.so.6")
        for (lib in common) File(system, lib).apply { parentFile!!.mkdirs(); writeText(lib) }
        val content = mutableMapOf<String, ByteArray>()
        fun feed(serial: Int, api: Int = 1, schema: Int = 1, rev: Int = serial, seconds: Long = 864000, format: Int = 2): String {
            val releases = JSONArray()
            var agy: JSONObject? = null
            for (id in runtimeIds) {
                val v = when (id) {
                    "codex" -> "0.${161 + rev}.0"
                    "agy" -> "1.0.$rev"
                    "opencode" -> "2.6.${6 + rev}"
                    "claude" -> "2.1.${345 + rev}"
                    else -> "0.3.0-rc.${2 + rev}"
                }
                val names = when (id) {
                    "codex" -> listOf(CODEX, "codex-code-mode-host")
                    "agy" -> listOf("agy.tar.gz")
                    "opencode" -> listOf("opencode")
                    "dsh" -> listOf("node", "modules.tar.gz")
                    else -> listOf("node", "modules.tar.gz", "claude")
                }
                val files = JSONArray()
                for (name in names) {
                    val bytes = if (id == "agy") AgyArchiveFixture.archive() else "$v:$name".toByteArray()
                    val hash = MessageDigest.getInstance("SHA-256").digest(bytes).hex()
                    val url = when (name) {
                        "agy.tar.gz" -> "https://storage.googleapis.com/antigravity-public/antigravity-cli/$v-123/android-arm/cli_android_arm64.tar.gz"
                        "claude" -> "https://downloads.claude.ai/claude-code-releases/$v/linux-arm64-musl/claude"
                        else -> "https://nightly.taku.ai/runtimes/sha256/$hash/$name"
                    }
                    content[url] = bytes
                    files.put(JSONObject().put("name", name).put("bytes", bytes.size).put("sha256", hash).put("url", url))
                }
                val links = JSONObject()
                if (id != "agy") for (name in common) links.put(name, File(system, name).sha256())
                val tree = when (id) {
                    "agy" -> AgyArchiveFixture.executableHash
                    "opencode" -> null
                    else -> "a".repeat(64)
                }
                val row = JSONObject().put("id", id).put("version", v).put("revision", rev)
                    .put("minApi", api).put("abi", "arm64-v8a").put("dataSchema", schema)
                    .put("romFiles", links).put("tree", tree).put("files", files).put("requiredRom", "Taku OS 2")
                if (id == "agy") agy = row else releases.put(row)
            }
            val payload = JSONObject().put("serial", serial).put("schema", format).put("expires", now / 1000 + seconds)
                .put("releases", releases).put("agy", agy).toString().toByteArray()
            val signature = Signature.getInstance("SHA256withRSA").run {
                initSign(keys.private)
                update(payload)
                sign()
            }
            return JSONObject().put("payload", encoder.encodeToString(payload))
                .put("signature", encoder.encodeToString(signature)).toString()
        }

        check(CHANNEL_URL.endsWith("/stable-v2.json"))
        check(runCatching { channel.read(feed(1, format = 1)) }.isFailure)
        var raw = feed(1)
        testCheckParticipants(root, channel, raw, now)
        testAutomaticSchedule(root, channel, raw, now)
        val present = mutableSetOf("codex", "dsh")
        val jobs = Jobs()
        val installs = mutableListOf<String>()
        var mode = "ok"
        var probes = 0
        var checks = 0
        val transport = Transport { url, offset ->
            check(offset == 0L)
            val bytes = content.getValue(url.toString()).clone()
            if (mode == "corrupt") bytes[0]++
            if (mode == "timeout") throw java.net.SocketTimeoutException()
            Response(200, mapOf("content-length" to bytes.size.toString()), ByteArrayInputStream(bytes)) {}
        }
        val slots = RuntimeSlots(File(root, "binaries"), transport, system = system, probe = { _, _ ->
            probes++
            if (mode == "handshake") updateError("UPDATE_HEALTH")
        }, free = { if (mode == "full") 0L else Long.MAX_VALUE })
        val account = File(root, "home/config").apply { parentFile!!.mkdirs(); writeText("existing history") }
        fun open(dir: File = File(root, "state")) = RuntimeUpdates(dir, channel, present::contains, stage = { release, keep, progress ->
            installs.add(release.id)
            if (release.id in setOf("codex", "opencode", "agy")) {
                slots.prune(release.id, keep, release)
                slots.prepare(release, progress)
            }
        }, fetch = { checks++; if (mode == "offline") throw IOException(); raw }, now = { now }, worker = jobs)
        var store = open()
        fun state(id: String = "codex") = store.status(id).getString("state")
        fun checkAll() { store.check(); jobs.drain() }
        fun request(id: String = "codex") { store.request(id); jobs.drain() }
        fun activate(id: String = "codex") { store.activate(id, { true }, {}) }
        fun failure(code: String) { check(store.status("codex").optString("error") == code) { store.status("codex") } }

        store.schedule()
        check(!store.auto() && jobs.queue.isEmpty())
        store.check()
        check(state() == "checking")
        store.check()
        jobs.drain()
        check(checks == 1 && state() == "available" && state("claude") == "idle")
        check(runCatching { store.request("claude") }.exceptionOrNull()?.message == "RUNTIME_NOT_INSTALLED")
        val quote = store.status("codex").getString("quote")
        check(runCatching { store.request("codex", "0".repeat(64)) }.exceptionOrNull()?.message == "RUNTIME_UPDATE_CHANGED")
        check(jobs.queue.isEmpty())
        store.request("codex", quote)
        store.request("codex", quote)
        check(state() == "queued")
        jobs.drain()
        check(installs == listOf("codex") && probes == 1 && state() == "pending")
        repeat(3) { store.activate("codex", { false }, { error("closed a running task") }) }
        store = open()
        check(state() == "pending" && store.version("codex") == "0.161.0")
        // Simulate a journal write failure immediately before the idle commit. No close.
        val conflict = File(root, "state/.next")
        check(conflict.mkdir())
        val attempt = runCatching { store.activate("codex", { true }, { error("closed before commit") }) }
        check(attempt.exceptionOrNull()?.message == "RUNTIME_STORAGE_ERROR")
        check(store.active("codex") == null)
        conflict.delete()
        activate()
        val first = store.active("codex")!!
        check(store.version("codex") == "0.162.0" && store.version("dsh") == "0.3.0-rc.2")
        checkAll()
        check(state() == "current")
        store.enable(true)
        store.schedule()
        jobs.queue.remove().run()
        store.request("dsh")
        jobs.drain()
        check(installs.count { it == "dsh" } == 1 && state("dsh") == "pending")
        activate("dsh")
        check(store.version("dsh") == "0.3.0-rc.3" && "claude" !in installs)
        store = open()
        store.schedule()
        check(store.auto() && jobs.queue.isEmpty())
        present.add("claude")
        now += 86400000
        store.schedule()
        jobs.drain()
        activate("claude")
        check(store.version("claude") == "2.1.346")
        store.enable(false)
        raw = feed(2, api = 2)
        checkAll()
        check(state() == "incompatible")
        raw = feed(3, schema = 2)
        checkAll()
        check(state() == "incompatible")
        raw = feed(2)
        checkAll()
        failure("RUNTIME_UPDATE_SIGNATURE")
        raw = feed(4, seconds = -1)
        checkAll()
        failure("RUNTIME_UPDATE_SIGNATURE")
        raw = JSONObject(feed(4)).put("signature", "AAAA").toString()
        checkAll()
        failure("RUNTIME_UPDATE_SIGNATURE")
        mode = "offline"
        checkAll()
        failure("RUNTIME_DOWNLOAD_FAILED")
        raw = feed(4)
        mode = "ok"
        checkAll()
        for ((fault, expected) in mapOf("timeout" to "DOWNLOAD_FAILED", "full" to "STORAGE_ERROR", "corrupt" to "INTEGRITY_FAILED")) {
            mode = fault
            request()
            failure("RUNTIME_$expected")
            check(probes == 1 && store.active("codex")?.slot == first.slot)
        }
        mode = "handshake"
        request()
        failure("RUNTIME_UPDATE_HEALTH")
        check(state() == "failed" && store.active("codex")?.slot == first.slot)
        val rejectedProbes = probes
        store = open()
        repeat(2) { attempt ->
            if (attempt > 0) checkAll()
            check(state() == "failed") { "preflight never activated: ${store.status("codex")}" }
            failure("RUNTIME_UPDATE_HEALTH")
            check(store.active("codex")?.slot == first.slot && store.version("codex") == first.version)
            check(runCatching { store.request("codex") }.exceptionOrNull()?.message == "RUNTIME_UPDATE_CHANGED")
            check(probes == rejectedProbes && jobs.queue.isEmpty())
        }
        // The older active version may itself fail after the newer candidate
        // was rejected. Restore the last event, but retain both quarantines.
        val fork = File(root, "crash-after-rejection")
        File(root, "state/state.json").copyTo(File(fork, "state.json"))
        check(open(fork).unhealthy("codex", first.slot))
        val restarted = open(fork)
        check(restarted.status("codex").getString("error") == "RUNTIME_UPDATE_ROLLED_BACK")
        restarted.check()
        jobs.drain()
        check(restarted.status("codex").getString("error") == "RUNTIME_UPDATE_HEALTH")
        val legacy = File(root, "legacy").apply { mkdirs() }
        File(legacy, "state.json").writeText("""{"codex":{"bad":4}}""")
        val previousJournal = open(legacy)
        check(previousJournal.status("codex").getString("state") == "rolled_back")
        previousJournal.check()
        jobs.drain()
        check(previousJournal.status("codex").getString("error") == "RUNTIME_UPDATE_ROLLED_BACK")
        raw = feed(5)
        mode = "ok"
        checkAll()
        request()
        activate()
        val bad = store.active("codex")!!
        check(!store.unhealthy("codex", first.slot))
        check(!store.unhealthy("codex", bad.slot, crash = true))
        store.stable("codex", bad.slot)
        check(!store.unhealthy("codex", bad.slot, crash = true))
        store = open()
        check(store.unhealthy("codex", bad.slot, crash = true))
        check(store.version("codex") == first.version)
        slots.verify(first)
        store = open()
        check(state() == "rolled_back")
        failure("RUNTIME_UPDATE_ROLLED_BACK")
        checkAll()
        check(state() == "rolled_back")
        failure("RUNTIME_UPDATE_ROLLED_BACK")
        check(runCatching { store.request("codex") }.exceptionOrNull()?.message == "RUNTIME_UPDATE_CHANGED")
        // Pixel: a second pair of crashes rolls back the restored, older slot.
        // Keep the high-water mark and both actual rollback revisions. Revision 4
        // was rejected before activation, and revision 3 has never been tried.
        val twice = File(root, "two-rollbacks")
        File(root, "state/state.json").copyTo(File(twice, "state.json"))
        val fallback = open(twice)
        check(!fallback.unhealthy("codex", first.slot, crash = true))
        check(open(twice).unhealthy("codex", first.slot, crash = true))
        val rollback = "RUNTIME_UPDATE_ROLLED_BACK"
        val results = listOf(1 to rollback, 5 to rollback, 4 to "RUNTIME_UPDATE_HEALTH", 3 to "RUNTIME_UPDATE_CHANGED")
        results.forEachIndexed { index, (revision, expected) ->
            val recovered = open(twice)
            check(recovered.active("codex") == null && recovered.status("codex").getString("error") == rollback)
            raw = feed(6 + index, rev = revision)
            recovered.check()
            jobs.drain()
            val result = recovered.status("codex")
            check(result.optString("error") == expected) { result }
            check(result.getString("state") == if (expected == rollback) "rolled_back" else "failed")
            check(runCatching { recovered.request("codex") }.isFailure && jobs.queue.isEmpty())
        }
        raw = feed(6)
        checkAll()
        request()
        activate()
        check(store.unhealthy("codex", store.active("codex")!!.slot))
        check(store.version("codex") == first.version && account.readText() == "existing history")
        check(compareVersion("0.3.0-rc.10", "0.3.0-rc.9") > 0 && compareVersion("1.0.0", "1.0.0-rc.1") > 0)
        // Hosted OpenCode is a single verified musl ELF. Do not extract a Node tree or
        // update a user's custom TCP/stdio bridge. A missing installation is never enrolled.
        check("opencode" !in installs && state("opencode") == "idle")
        present.add("opencode")
        checkAll()
        val original = store.version("claude")
        request("opencode")
        check(state("opencode") == "pending")
        activate("opencode")
        store = open()
        val oc = store.active("opencode")!!
        check(!oc.layout.modules && oc.layout.acp && oc.version == "2.6.12")
        val slot = slots.verify(oc)
        val env = ProcessBuilder().apply { useSlot(oc, slot) }.environment()
        check(env["TAKU_OPENCODE_SHA256"] == oc.files.single().digest && env["TAKU_RUNTIME_ID"] == "opencode")
        check(store.version("claude") == original)
        File(system, common.first()).writeText("new ABI")
        check(runCatching { slots.verify(oc) }.exceptionOrNull()?.message == "RUNTIME_UPDATE_COMPATIBILITY")
        File(system, common.first()).writeText(common.first())
        check(store.unhealthy("opencode", oc.slot))
        store = open()
        checkAll()
        check(store.version("opencode") == "2.6.6" && state("opencode") == "rolled_back")
        // The optional vendor extension must not enroll agy during a scheduled
        // check until the user has installed the ROM-pinned base.
        check("agy" !in installs && state("agy") == "idle")
        check(runCatching { store.request("agy") }.exceptionOrNull()?.message == "RUNTIME_NOT_INSTALLED")
        present.add("agy")
        checkAll()
        check(state("agy") == "available")
        request("agy")
        check(state("agy") == "pending")
        activate("agy")
        store = open()
        val agy = store.active("agy")!!
        check(agy.version == "1.0.6" && agy.romFiles.isEmpty() && agy.layout.hostOnly && !agy.layout.modules)
        check(File(slots.verify(agy), "agy").sha256() == AgyArchiveFixture.executableHash)
        check(store.unhealthy("agy", agy.slot))
        store = open()
        checkAll()
        check(store.version("agy") == "1.0.0" && state("agy") == "rolled_back")
        check(store.version("opencode") == "2.6.6" && store.version("codex") == first.version)
        check(runCatching { store.request("agy") }.exceptionOrNull()?.message == "RUNTIME_UPDATE_CHANGED")
        versions.put("codex", "0.190.0")
        store = open()
        checkAll()
        check(store.active("codex") == null && state() == "current")
        println("Runtime updates passed: trust, expiry, anti-downgrade, five profiles, serial queue, automatic/manual, idle, offline, ENOSPC, corrupt, preflight rejection, restart, crash rollback, quarantine and install races")
    }

    private fun testAutomaticSchedule(root: File, channel: RuntimeChannel, raw: String, start: Long) {
        val hour = 3_600_000L
        val day = 24 * hour
        val jobs = Jobs()
        val dir = File(root, "schedule")
        val interrupted = File(root, "transfer-interrupted")
        var now = start
        var offline = false
        var timeout = false
        var checks = 0
        var lateProgress: ((Long) -> Unit)? = null
        val installs = mutableListOf<String>()
        fun open(folder: File = dir, source: RuntimeChannel = channel) = RuntimeUpdates(folder, source,
            installed = { it == "codex" || it == "opencode" },
            stage = { release, _, progress ->
                lateProgress = progress
                installs.add(release.id)
                if (timeout && release.id == "codex") {
                    if (!interrupted.exists()) File(folder, "state.json").copyTo(File(interrupted, "state.json"))
                    throw java.net.SocketTimeoutException()
                }
            },
            fetch = { checks++; if (offline) throw IOException(); raw }, now = { now }, worker = jobs)
        var store = open()
        fun expect(last: Long, next: Long) {
            val status = store.scheduleStatus()
            check(status.getBoolean("autoUpdate") == (next != 0L)) { status }
            check(status.getLong("lastUpdateCheckAt") == last) { status }
            check(status.getLong("nextAutoUpdateCheckAt") == next) { status }
        }
        fun tick() { repeat(4) { store.schedule() } }

        expect(0, 0)
        tick()
        check(jobs.queue.isEmpty())
        store.check()
        jobs.drain()
        expect(start, 0)
        check(installs.isEmpty())

        // The first automatic check is immediate even after a manual check.
        // A later successful sibling must not mask a failed transfer.
        now += hour
        timeout = true
        store.enable(true)
        check(jobs.queue.size == 1)
        store.enable(true)
        tick()
        store.check()
        check(jobs.queue.size == 1)
        jobs.queue.remove().run()
        check(jobs.queue.size == 2)
        tick()
        val duplicate = jobs.queue.last()
        jobs.drain()
        duplicate.run()
        lateProgress!!(1L)
        check(checks == 2 && installs == listOf("codex", "opencode"))
        check(store.pending() == listOf("opencode"))
        check(store.status("opencode").getString("state") == "pending")
        expect(now, now + hour)
        store = open(interrupted)
        expect(now, now + hour)
        check(store.status("codex").getString("error") == "RUNTIME_DOWNLOAD_FAILED")
        tick()
        check(jobs.queue.isEmpty())

        // A restart and a manual refresh cannot erase the retry or escalate
        // its frequency. Catalog and transfer failures share one budget.
        var last = now
        for ((index, delay) in listOf(1, 2, 4, 8, 24, 24).withIndex()) {
            val deadline = now + delay * hour
            store = open()
            expect(last, deadline)
            now = deadline - 1
            tick()
            check(jobs.queue.isEmpty())
            if (index == 0) {
                store.check()
                jobs.drain()
                expect(now, deadline)
                check(installs.size == 2)
                last = now
            }
            now = deadline
            offline = index == 0
            timeout = index != 5
            tick()
            check(jobs.queue.size == 1)
            jobs.drain()
            if (!offline) last = now
        }
        check(installs.count { it == "opencode" } == 1)
        check(store.pending().toSet() == setOf("codex", "opencode"))
        val daily = now + day
        store = open()
        expect(now, daily)
        now += hour
        store.check()
        jobs.drain()
        expect(now, daily)
        store = open()
        tick()
        check(jobs.queue.isEmpty())
        last = now
        now = daily
        offline = true
        tick()
        jobs.drain()
        expect(last, now + hour) // successful batch reset the retry budget
        store.enable(false)
        now += 2 * day
        store = open()
        tick()
        expect(last, 0)
        check(jobs.queue.isEmpty())

        // Old callbacks cannot start transfers or schedule the next day
        // after disabling, including when the switch has since been re-enabled.
        offline = false
        store = open(File(root, "switches"))
        val before = installs.size
        store.enable(true)
        val stale = jobs.queue.remove()
        store.enable(false)
        store.enable(true)
        stale.run()
        tick()
        stale.run()
        check(jobs.queue.size == 1)
        jobs.queue.remove().run()
        check(jobs.queue.size == 2)
        store.enable(false)
        jobs.drain()
        expect(now, 0)
        check(installs.size == before)

        val legacy = File(root, "old-schedule").apply { mkdirs() }
        File(legacy, "state.json").writeText("""{"auto":true,"checkedAt":$now}""")
        store = open(legacy)
        expect(now, now + day)
        store = open(legacy, RuntimeChannel(JSONObject()))
        expect(now, 0)
        check(runCatching { store.enable(true) }.exceptionOrNull()?.message == "RUNTIME_UPDATE_UNAVAILABLE")
        tick()
        check(jobs.queue.isEmpty())

        // A full disk must leave the recovery deadline in place and must not
        // let an exception escape the worker's transfer completion callback.
        val full = File(root, "schedule-full")
        store = RuntimeUpdates(full, channel, installed = { it == "opencode" },
            stage = { _, _, _ -> File(full, ".next").apply { mkdir(); File(this, "occupied").createNewFile() } },
            fetch = { raw }, now = { now }, worker = jobs)
        store.enable(true)
        jobs.drain()
        check(store.status("opencode").getString("error") == "RUNTIME_STORAGE_ERROR")
        store = open(full)
        expect(now, now + hour)
        println("Automatic schedule passed: enrollment, manual checks, deadlines, restarts, interrupted transfer, retry budget, stale callbacks and disabled channel")
    }

    private fun testCheckParticipants(root: File, channel: RuntimeChannel, raw: String, now: Long) {
        val jobs = Jobs()
        val present = mutableSetOf("codex")
        var offline = true
        val staged = mutableListOf<String>()
        lateinit var updates: RuntimeUpdates
        updates = RuntimeUpdates(File(root, "participants"), channel, installed = {
            check(!Thread.holdsLock(updates)) { "installation query under the update monitor" }
            if (offline && it == "opencode") throw IOException("host unavailable")
            it in present
        }, stage = { release, _, _ -> staged.add(release.id) }, fetch = {
            check(!Thread.holdsLock(updates))
            if (offline) throw IOException()
            raw
        }, now = { now }, worker = jobs)
        fun state(id: String) = updates.status(id).getString("state")
        fun expectIdle(id: String) {
            check(state(id) == "idle" && !updates.status(id).has("error")) { "$id: ${updates.status(id)}" }
        }

        updates.check()
        check(state("codex") == "checking")
        for (id in listOf("claude", "dsh", "opencode", "agy")) expectIdle(id)
        present.add("dsh") // First install during a check must not join that round.
        expectIdle("dsh")
        jobs.drain()
        check(state("codex") == "failed" && updates.status("codex").getString("error") == "RUNTIME_DOWNLOAD_FAILED")
        present.add("claude") // First install after a failure must not inherit it either.
        for (id in listOf("claude", "dsh", "opencode", "agy")) expectIdle(id)

        updates.check()
        check(state("dsh") == "checking")
        present.remove("dsh")
        updates.removed("dsh")
        present.add("dsh")
        expectIdle("dsh")
        jobs.drain()
        expectIdle("dsh")
        check(state("claude") == "failed")
        present.remove("claude")
        updates.removed("claude")
        present.add("claude")
        expectIdle("claude")

        // A successful automatic round must not install offers on a new installation.
        offline = false
        updates.enable(true)
        updates.schedule()
        check(state("codex") == "checking")
        for (id in present.toList()) {
            present.remove(id)
            updates.removed(id)
            present.add(id)
        }
        present.add("opencode")
        jobs.drain()
        check(staged.isEmpty())
        for (id in present) expectIdle(id)
        updates.enable(false)
        updates.check()
        jobs.drain()
        for (id in present) check(state(id) == "available")
    }
}

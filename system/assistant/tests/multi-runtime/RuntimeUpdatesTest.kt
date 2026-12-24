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
        check(runtimeLayouts.getValue("opencode").cliVersion("opencode v2.6.7") == "2.6.7")
        check(runtimeLayouts.getValue("opencode").cliVersion("opencode v2.6.70") != "2.6.7")
        check(runtimeLayouts.getValue("codex").cliVersion("codex-cli 0.180.0") == "0.180.0")
        check(runtimeLayouts.getValue("claude").cliVersion("2.1.358 (Claude Code)") == "2.1.358")
        check(runtimeLayouts.getValue("dsh").cliVersion("0.3.0-rc.4") == "0.3.0-rc.4")
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val encoder = Base64.getEncoder()
        var now = 1800000000000L
        val versions = JSONObject().put("codex", "0.161.0").put("claude", "2.1.345").put("dsh", "0.3.0-rc.2").put("opencode", "2.6.6")
        val config = JSONObject().put("publicKey", encoder.encodeToString(keys.public.encoded)).put("versions", versions)
        val channel = RuntimeChannel(config) { now / 1000 }
        val system = File(root, "system")
        val common = listOf("bin/ld-musl", "etc/taku-acp/lib/libgcc_s.so.1", "etc/taku-acp/lib/libstdc++.so.6")
        for (lib in common) File(system, lib).apply { parentFile!!.mkdirs(); writeText(lib) }
        val content = mutableMapOf<String, ByteArray>()
        fun feed(serial: Int, api: Int = 1, schema: Int = 1, rev: Int = serial, seconds: Long = 864000, format: Int = 2): String {
            val releases = JSONArray()
            for (id in runtimeIds) {
                val v = when (id) {
                    "codex" -> "0.${161 + rev}.0"
                    "opencode" -> "2.6.${6 + rev}"
                    "claude" -> "2.1.${345 + rev}"
                    else -> "0.3.0-rc.${2 + rev}"
                }
                val names = when (id) {
                    "codex" -> listOf(CODEX, "codex-code-mode-host")
                    "opencode" -> listOf("opencode")
                    "dsh" -> listOf("node", "modules.tar.gz")
                    else -> listOf("node", "modules.tar.gz", "claude")
                }
                val files = JSONArray()
                for (name in names) {
                    val bytes = "$v:$name".toByteArray()
                    val hash = MessageDigest.getInstance("SHA-256").digest(bytes).hex()
                    val url = if (name == "claude") "https://downloads.claude.ai/claude-code-releases/$v/linux-arm64-musl/claude"
                        else "https://nightly.taku.ai/runtimes/sha256/$hash/$name"
                    content[url] = bytes
                    files.put(JSONObject().put("name", name).put("bytes", bytes.size).put("sha256", hash).put("url", url))
                }
                val links = JSONObject()
                for (name in common) links.put(name, File(system, name).sha256())
                releases.put(JSONObject().put("id", id).put("version", v).put("revision", rev)
                    .put("minApi", api).put("abi", "arm64-v8a").put("dataSchema", schema)
                    .put("romFiles", links).put("tree", if (id == "opencode") null else "a".repeat(64)).put("files", files).put("requiredRom", "Taku OS 2"))
            }
            val payload = JSONObject().put("serial", serial).put("schema", format).put("expires", now / 1000 + seconds)
                .put("releases", releases).toString().toByteArray()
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
        check(RuntimeManager.updatable(RuntimeRegistry.builtInProfiles().first { it.id == "codex" }))
        var raw = feed(1)
        val present = mutableSetOf("codex", "dsh")
        val builtIn = RuntimeProfile("dsh", "DSH", RuntimeProfile.TRANSPORT_ACP_STDIO, "/system_ext/bin/dsh-acp", builtIn = true)
        check(RuntimeManager.updatable(builtIn))
        check(!RuntimeManager.updatable(builtIn.copy(transport = RuntimeProfile.TRANSPORT_ACP_TCP)))
        check(!RuntimeManager.updatable(builtIn.copy(command = "/custom")))
        check(!RuntimeManager.updatable(builtIn.copy(args = listOf("--flag"))))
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
        fun open() = RuntimeUpdates(File(root, "state"), channel, present::contains, stage = { release, keep, progress ->
            installs.add(release.id)
            if (release.id in setOf("codex", "opencode")) {
                slots.prune(release.id, keep)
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
        store = open()
        checkAll()
        check(state() == "rolled_back" && store.version("codex") == first.version)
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
        checkAll()
        check(state() == "rolled_back")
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
        check(!RuntimeManager.updatable(builtIn.copy(id = "acp:opencode", builtIn = false)))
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
        versions.put("codex", "0.190.0")
        store = open()
        checkAll()
        check(store.active("codex") == null && state() == "current")
        println("Runtime updates passed: trust, expiry, anti-downgrade, four profiles, serial queue, automatic/manual, idle, offline, ENOSPC, corrupt, handshake, restart, crash rollback and quarantine")
    }
}

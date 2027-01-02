package org.agentos.lab

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Host JVM end-to-end verification of [RuntimeRegistry], [TakuMcpBridge], and [AcpAgentRuntime]
 * against a live loopback mock ACP JSON-RPC 2.0 server.
 */
object MultiRuntimeHostTest {
    @JvmStatic
    fun main(args: Array<String>) {
        if ("--stdio-peer" in args) return stdioPeer()
        if ("--mock-only" !in args) testRuntimeRegistry()
        testSelectionSurvivesMissingDownload()
        testMissingRuntimeEndsTaskWithItsCode()
        testHostedOpenCode()
        testOpenCodeAccounts()
        testHostedModelRoutes()
        testAcpTaskOwnership()
        testRuntimeDownloads()
        testUpdateManager()
        RuntimeUpdatesTest.run()
        testPromptAndRegistry()
        testMcpBridgeAuthAndTools()
        testMcpBridgeAndMagpieRelayShareBroker()
        testAcpRuntimeWithMcpCallback("acp:mock")
        testAcpRuntimeWithMcpCallback("acp:opencode")
        testAcpRuntimeWithMcpCallback("opencode")
        testDecisionStartup()
        testHandshakeCleanup()
        testOpenCodeThreadSwitch()
        testFirstProgress("opencode", true)
        testFirstProgress("acp:opencode", true)
        testFirstProgress("acp:opencode", false)
        testFirstProgress("acp:other", true)
        println("MultiRuntimeHostTest passed: prompt, history, permissions, control, outcomes, MCP / ACP loopback")
    }

    // Pixel regression: a Settings poll held RuntimeManager.INSTANCE, while the dispatcher
    // held RuntimeUpdates and waited for the manager in closeInstance. Check the lock order
    // directly, without deliberately deadlocking a pair of non-daemon JVM threads.
    private fun tickUsesReservationMonitor() {
        val worker = Thread { RuntimeManager.tickUpdates() }.apply { isDaemon = true }
        synchronized(RuntimeManager) {
            worker.start()
            val deadline = System.nanoTime() + 5_000_000_000L
            while (worker.isAlive && worker.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                Thread.sleep(1)
            }
            check(worker.state == Thread.State.BLOCKED) { "Update tick bypassed task reservations" }
        }
        worker.join(5000)
        check(!worker.isAlive)
    }

    // Keep live manager operations out of the isolated on-device journal tests.
    private fun testUpdateManager() {
        tickUsesReservationMonitor()
        check(RuntimeManager.updatable(RuntimeRegistry.builtInProfiles().first { it.id == "codex" }))
        val builtIn = RuntimeProfile("dsh", "DSH", RuntimeProfile.TRANSPORT_ACP_STDIO, "/system_ext/bin/dsh-acp", builtIn = true)
        check(RuntimeManager.updatable(builtIn))
        check(!RuntimeManager.updatable(builtIn.copy(transport = RuntimeProfile.TRANSPORT_ACP_TCP)))
        check(!RuntimeManager.updatable(builtIn.copy(command = "/custom")))
        check(!RuntimeManager.updatable(builtIn.copy(args = listOf("--flag"))))
        check(!RuntimeManager.updatable(builtIn.copy(id = "acp:opencode", builtIn = false)))
        val list = RuntimeManager.control(JSONObject().put("action", "list"))
        check(!list.getBoolean("autoUpdate") && list.getLong("lastUpdateCheckAt") == 0L)
        check(list.getLong("nextAutoUpdateCheckAt") == 0L && list.getJSONArray("runtimes").length() > 0)
    }

    /**
     * A selected on-demand runtime whose host does not answer, or whose files an update's new pins
     * invalidated, stays selected: new tasks go to its ACP path (and fail there with a runtime
     * error), never to Codex. The selection is not rewritten, so it does not come back later either.
     */
    private fun testSelectionSurvivesMissingDownload() {
        val root = Files.createTempDirectory("taku-rt-selection").toFile()
        try {
            File(root, "agent-runtime.json").writeText(JSONObject().put("active", "dsh").toString())
            var hostState = "unavailable"
            val registry = RuntimeRegistry(root, File(root, "secrets"), hosted = true,
                managed = { it.id == "dsh" || it.id == "claude" }, hostInstalled = { hostState == "installed" })
            for (state in listOf("unavailable", "available", "paused", "failed")) {
                hostState = state
                check(registry.activeRuntimeId() == "dsh") { "selection kept while the host reports $state" }
                check(!registry.isInstalled(registry.profile("dsh")!!)) { "not runnable while $state" }
                // TaskExecution and NativeBridge send a request without a conversation to Codex only when Codex is active.
                check(registry.activeRuntimeId() != RuntimeRegistry.CODEX_ID) { "no Codex dispatch while $state" }
            }
            check(JSONObject(File(root, "agent-runtime.json").readText()).getString("active") == "dsh") { "selection never rewritten" }
            println("Runtime selection passed: an unavailable or invalidated download keeps DSH selected")
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * A message to a saved chat whose runtime is not on this host ends its task with the runtime's own
     * code, for every runtime, instead of escaping to the queue's generic background failure.
     */
    private fun testMissingRuntimeEndsTaskWithItsCode() {
        val thread = java.util.UUID.randomUUID().toString()
        for ((runtimeId, code) in listOf("dsh" to "RUNTIME_NOT_INSTALLED", "claude" to "RUNTIME_NOT_INSTALLED",
            "acp:removed" to "RUNTIME_NOT_FOUND")) {
            val directory = Files.createTempDirectory("taku-missing-runtime").toFile()
            try {
                val request = JSONObject().put("id", "1").put("prompt", "hello").put("conversationId", thread)
                RuntimeManager.runReserved(directory, request, thread, runtimeId)
                val state = JSONObject(File(directory, "state.json").readText())
                check(state.getString("state") == "failed" && state.getString("messageCode") == code) { "$runtimeId: $state" }
                check(state.getString("message") == RuntimeStartFailure.valueOf(code).message) { state }
                check(File(directory, "done").readText() == "failed" && !File(directory, "runtime-info.json").exists()) { "$runtimeId never started a turn" }
            } finally {
                directory.deleteRecursively()
            }
        }
        for (other in listOf(null, "Connection refused", "RUNTIME_CLOSED", "THREAD_BUSY")) {
            check(RuntimeStartFailure.fromCode(other) == null) { "$other stays a background failure" }
        }
        println("Missing runtime passed: the task keeps the runtime's code and other failures stay generic")
    }

    private fun sha(s: String) = java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
        .joinToString("") { "%02x".format(it) }

    /** Pins for [contents] (name to bytes); every URL names its hash so a fake server can answer by it. */
    private fun writePins(pins: File, contents: Map<String, String>) {
        pins.writeText(listOf("node", "modules.tar.gz", "claude", "opencode").filter { it in contents }.joinToString("\n") {
            val body = contents.getValue(it)
            val url = if (it == "claude") "https://downloads.claude.ai/fixture/${sha(body)}/claude"
                else "https://nightly.taku.ai/runtimes/sha256/${sha(body)}/$it"
            "$it ${sha(body)} ${body.length} $url"
        })
    }

    /** A pinned-object server: answers by the hash in the URL, as [mode] says. */
    private class FakeServer(contents: Collection<String>) : org.taku.acphost.Transport {
        val bodies = contents.associateBy { java.security.MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { b -> "%02x".format(b) } }
        val requests = CopyOnWriteArrayList<String>()
        val started = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        @Volatile var mode = "normal"
        override fun get(url: URL, offset: Long): org.taku.acphost.Response {
            val name = url.path.substringAfterLast('/')
            val body = bodies.getValue(url.path.split('/').dropLast(1).last())
            val start = offset.toInt()
            requests += "$name:$start"
            if (mode == "pause") {
                started.countDown()
                check(resume.await(3, java.util.concurrent.TimeUnit.SECONDS))
            }
            val code = when (mode) {
                "redirect" -> 302
                "full" -> 200
                else -> if (start == 0) 200 else 206
            }
            val whole = code == 200
            val headers = mutableMapOf<String, String>()
            if (code != 302) headers["content-length"] = (if (whole) body.length else body.length - start).toString()
            if (code == 206) headers["content-range"] = if (mode == "badRange") "bytes 0-1/3" else "bytes $start-${body.length - 1}/${body.length}"
            val sent = when {
                code == 302 -> ""
                mode == "corrupt" -> "X".repeat(body.length)
                mode == "short" -> body.take(2)
                whole -> body
                else -> body.drop(start)
            }
            return org.taku.acphost.Response(code, headers, sent.byteInputStream()) {}
        }
    }

    private fun testHostedOpenCode() {
        val root = Files.createTempDirectory("hosted-oc").toFile()
        try {
            val secrets = File(root, "keys")
            check(RuntimeRegistry(root, secrets, hosted = false, hasOpenCodeLauncher = true).profile("opencode") == null)
            check(RuntimeRegistry(root, secrets, hosted = true, hasOpenCodeLauncher = false).profile("opencode") == null)
            val emulator = RuntimeRegistry(root, secrets, hosted = false, openCodeHosted = true,
                hasOpenCodeLauncher = true, managed = { it.id == "opencode" }, hostInstalled = { false })
            check(emulator.profiles().map { it.id }.containsAll(listOf("codex", "claude", "dsh", "opencode")))
            check(!emulator.isInstalled(emulator.profile("opencode")!!))
            check(emulator.activeRuntimeId() == "codex")
            File(root, "agent-runtime.json").writeText(JSONObject().put("active", "opencode").toString())
            val stranded = RuntimeRegistry(root, secrets, hosted = true, hasOpenCodeLauncher = false)
            check(stranded.activeRuntimeId() == "opencode")
            // The kept choice is listed (not installed) so Settings can show it and offer a switch.
            check(stranded.profiles().any { it.id == "opencode" } && !stranded.isInstalled(stranded.profile("opencode")!!))
            val registry = RuntimeRegistry(root, secrets, hosted = true, hasOpenCodeLauncher = true,
                managed = { it.id == "opencode" }, hostInstalled = { false })
            val profile = registry.profile("opencode")!!
            check(profile.builtIn && profile.command == "/system_ext/bin/opencode-acp" && profile.args.isEmpty())
            check(profile.useMagpie && registry.accountStatus("opencode").getBoolean("supportsSubscription"))
            check(runCatching { registry.setActive("opencode") }.exceptionOrNull()?.message == "RUNTIME_NOT_INSTALLED")
            check(runCatching { registry.remove("opencode") }.isFailure)
            val tcp = JSONObject().put("id", "acp:opencode").put("transport", "acp_tcp").put("endpoint", "127.0.0.1:3435")
            registry.configure(tcp, null)
            check(registry.profile("acp:opencode")!!.endpoint == "127.0.0.1:3435")
            check(registry.profile("opencode")!!.command == profile.command)
            check(runCatching { registry.configure(JSONObject().put("id", "acp:alias")
                .put("transport", "acp_stdio").put("command", profile.command), null) }.isFailure)
        } finally { root.deleteRecursively() }
    }

    private fun testHostedModelRoutes() {
        val root = Files.createTempDirectory("hosted-routes").toFile()
        val relay = MagpieWorkerRelay(0, 0, { error("no upstream") }, true)
        try {
            val registry = RuntimeRegistry(root, File(root, "secrets"), hosted = true,
                managed = { true }, hostInstalled = { true }, hasOpenCodeLauncher = true)
            for ((id, vendor) in mapOf("claude" to "ANTHROPIC", "dsh" to "DEEPSEEK")) {
                val profile = registry.profile(id)!!
                registry.saveAccount(id, "direct", "api_key", "", "https://example.org", "fixture-key")
                val direct = RuntimeManager.buildAccountEnv(profile, registry)
                check(direct[vendor + "_API_KEY"] == "fixture-key" && direct[vendor + "_BASE_URL"] == "https://example.org")
                check(AcpAgentRuntime.MESSAGES_MODEL !in direct)
                registry.saveAccount(id, "magpie", "none", "", "", null)
                check(RuntimeManager.buildAccountEnv(profile, registry) ==
                    mapOf(AcpAgentRuntime.MESSAGES_MODEL to "group/route-assistant"))
                registry.saveAccount(id, "magpie", "none", "fixture/model", "", null)
                val route = RuntimeManager.buildAccountEnv(profile, registry)
                check(route == mapOf(AcpAgentRuntime.MESSAGES_MODEL to "fixture/model"))
                val env = AcpAgentRuntime.relayEnvironment(id, relay, id, route[AcpAgentRuntime.MESSAGES_MODEL])
                check(env.keys == setOf(vendor + "_BASE_URL", vendor + "_API_KEY"))
                check(env[vendor + "_BASE_URL"] == "http://127.0.0.1:3431")
                check(env.getValue(vendor + "_API_KEY").startsWith("taku-worker-"))
            }
            registry.updateSubscriptionState("claude", "connected")
            check(RuntimeManager.buildAccountEnv(registry.profile("claude")!!, registry).isEmpty())
            val oc = AcpAgentRuntime.relayEnvironment("opencode", relay, "oc", null)
            check(oc["OPENAI_BASE_URL"] == "http://127.0.0.1:3431/v1")
            check(runCatching { AcpAgentRuntime.relayEnvironment("acp:other", relay, "test", null) }.isFailure)
        } finally { relay.stopServer(); root.deleteRecursively() }
    }

    private fun testOpenCodeAccounts() {
        val root = Files.createTempDirectory("oc-accounts").toFile()
        try {
            val registry = RuntimeRegistry(root, File(root, "keys"), hosted = true, hasOpenCodeLauncher = true)
            val oc = "opencode"
            val profile = registry.profile(oc)!!
            check(registry.accountStatus(oc).getJSONObject("subscription").getString("phase") == "idle")
            val base = "https://example.org/v1"
            val direct = JSONObject().put("connectionMode", "direct").put("authKind", "api_key")
                .put("directModel", "my/model").put("baseUrl", base)
            val saved = registry.saveAccount(oc, JSONObject(direct.toString()).put("apiKey", "fixture"))
            check(saved.getString("directModel") == "my/model" && !saved.toString().contains("fixture"))
            check(runCatching { registry.saveAccount(oc, "direct", "api_key", "", "https://other.org", null) }.isFailure)
            val pending = OpenCodeAccount(registry) { _, _, _ -> ProcessBuilder("sleep", "5").start() }
            pending.login(profile)
            check(pending.busy(oc))
            pending.cancel(oc)
            check(!pending.busy(oc) && pending.status(oc).getString("authKind") == "api_key")
            val challenge = OpenCodeAccount.Challenge()
            check(!challenge.accept("● Enter code: ABCD-1234"))
            check(!challenge.accept("https://opencode.ai.evil.test/"))
            check(challenge.accept("● https://opencode.ai/device?user_code=ABCD-1234"))
            val auth = OpenCodeAccount(registry) { _, method, _ ->
                val text = when (method) {
                    "login" -> "● Enter code: ABCD-1234\n● https://opencode.ai/device?user_code=ABCD-1234\n"
                    "models" -> "other/free\nopencode-go/other\nopencode-go/kimi-k3\n"
                    else -> error(method)
                }
                ProcessBuilder("printf", "%s", text).start()
            }
            auth.login(profile)
            val deadline = System.nanoTime() + 5_000_000_000L
            while (auth.busy(oc) && System.nanoTime() < deadline) Thread.sleep(10)
            val go = auth.status(oc)
            check(go.getJSONArray("goModels").length() == 2 && !go.toString().contains("ABCD-1234"))
            check(go.getString("goModel") == "kimi-k3" && go.getString("authKind") == "subscription")
            // Signing in again while connected refreshes the Go catalog and keeps the selected route.
            check(registry.saveAccount(oc, JSONObject(direct.toString()).put("apiKey", "fixture"))
                .getString("authKind") == "api_key")
            val refresh = OpenCodeAccount(registry) { _, method, _ ->
                check(method == "models")
                ProcessBuilder("printf", "%s", "opencode-go/other\nopencode-go/kimi-k3\nopencode-go/new-model\n").start()
            }
            refresh.login(profile)
            val refreshDeadline = System.nanoTime() + 5_000_000_000L
            while (refresh.busy(oc) && System.nanoTime() < refreshDeadline) Thread.sleep(10)
            val refreshed = registry.accountStatus(oc)
            check(refreshed.getJSONArray("goModels").toString().contains("new-model"))
            check(refreshed.getString("authKind") == "api_key" && refreshed.getString("goModel") == "kimi-k3")
            val magpie = registry.saveAccount(oc, "magpie", "none", "group/route-assistant", "", null)
            check(magpie.getString("connectionMode") == "magpie" && magpie.getJSONObject("subscription").getBoolean("connected"))
            check(magpie.getString("baseUrl") == base && magpie.getString("keyMasked").isNotEmpty())
            check(registry.saveAccount(oc, direct).getString("authKind") == "api_key")
            val selectGo = JSONObject().put("connectionMode", "direct").put("authKind", "subscription")
            check(runCatching { registry.saveAccount(oc, selectGo.put("goModel", "unknown")) }.isFailure)
            check(registry.saveAccount(oc, selectGo.put("goModel", "other")).getString("goModel") == "other")
            check(registry.readApiKey(oc) == "fixture")
            val actions = mutableListOf<String>()
            val login = OpenCodeAccount(registry) { _, method, credential ->
                actions.add(method)
                if (method == "logout") check(credential == "cred_one")
                val text = if (method == "status") """[{"id":"opencode","connections":[{"method":"oauth","id":"cred_one"}]}]""" else ""
                ProcessBuilder("printf", "%s", text).start()
            }
            login.logout(profile)
            // The CLI sign-out runs in the background and blocks a new sign-in until it ends.
            val logoutDeadline = System.nanoTime() + 5_000_000_000L
            while (login.busy(oc) && System.nanoTime() < logoutDeadline) Thread.sleep(10)
            check(actions == listOf("status", "logout"))
            registry.clearAccount(oc)
            check(registry.readApiKey(oc).isEmpty() && runCatching { registry.saveAccount(oc, selectGo) }.isFailure)
            // Reset must clear the stored key even when the CLI can't start or prints garbage.
            registry.saveAccount(oc, JSONObject(direct.toString()).put("apiKey", "fixture2"))
            val broken = OpenCodeAccount(registry) { _, _, _ -> throw java.io.IOException("RUNTIME_NOT_INSTALLED") }
            broken.logout(profile)
            registry.clearAccount(oc)
            check(registry.readApiKey(oc).isEmpty())
            val garbage = OpenCodeAccount(registry) { _, _, _ -> ProcessBuilder("printf", "%s", "not json").start() }
            garbage.logout(profile)
            val garbageDeadline = System.nanoTime() + 5_000_000_000L
            while (garbage.busy(oc) && System.nanoTime() < garbageDeadline) Thread.sleep(10)
            check(!garbage.busy(oc))
            // Local listeners are refused in every form a URL parser accepts.
            for (host in listOf("127.0.0.1", "0.0.0.0", "0.1", "0x7f.1", "017700000001", "169.254.1.1",
                    "a.localhost", "localhost.")) {
                check(RuntimeRegistry.localHost(host)) { host }
            }
            check(RuntimeRegistry.localHost("2130706433") && RuntimeRegistry.looseIpv4("0x7f.1") == 0x7f000001L)
            for (host in listOf("example.org", "10.0.0.2", "192.168.1.5", "api.openai.com", "1.2.3.4")) {
                check(!RuntimeRegistry.localHost(host)) { host }
            }
            check(!RuntimeRegistry.validDirectUrl("https://0.0.0.0:3425/v1"))
            check(!RuntimeRegistry.validDirectUrl("https://0x7f.0.0.1/v1"))
            check(RuntimeRegistry.validDirectUrl("https://example.org/v1"))
        } finally { root.deleteRecursively() }
    }

    private fun testAcpTaskOwnership() {
        val root = Files.createTempDirectory("acp-task").toFile()
        try {
            for (id in listOf("claude", "dsh", "opencode", "acp:opencode")) {
                val first = File(root, "$id/1001").apply { mkdirs() }
                val next = File(first.parentFile, "1002").apply { mkdirs() }
                fun turn(dir: File) = RuntimeManager.ActiveAcpTurn(dir, id, "thread", "remote", "turn-" + dir.name)
                fun request(dir: File) = JSONObject().put("id", dir.name).put("conversationId", "thread")
                val old = turn(first)
                check(runCatching { old.bind(request(next), "1") }.isFailure)
                check(runCatching { old.bind(request(first).put("conversationId", "other"), "1") }.isFailure)
                old.bind(request(first), "1")
                check(runCatching { turn(first).bind(request(first), "2") }.isFailure)
                val current = turn(next)
                current.bind(request(next), "1")
                for (dir in listOf(first, next)) {
                    val info = JSONObject(File(dir, "runtime-info.json").readText())
                    check(info.getString("runtimeId") == id && info.getString("taskId") == dir.name)
                    check(info.getString("threadId") == "thread" && info.getString("turnId") == "turn-" + dir.name)
                    check(!info.toString().contains("remote"))
                }
                File(first, "cancel").createNewFile()
                current.pollCancellation { _, _ -> error("stale stop") }
                var calls = 0
                repeat(2) { old.pollCancellation { thread, value ->
                    check(thread == "thread" && value == "turn-1001")
                    calls++
                } }
                check(calls == 1)
            }
        } finally { root.deleteRecursively() }
    }

    private fun testRuntimeDownloads() {
        val root = Files.createTempDirectory("runtime-downloads").toFile()
        try {
            val pins = File(root, "pins")
            val cache = File(root, "cache")
            val names = listOf("node", "modules.tar.gz", "claude", "opencode")
            writePins(pins, names.dropLast(1).associateWith { it })
            val server = FakeServer(names)
            val requests = server.requests
            fun downloads() = org.taku.acphost.RuntimeDownloads(pins, cache, transport = server)
            var manager = downloads()
            fun settled(id: String): JSONObject {
                val deadline = System.nanoTime() + 5_000_000_000
                while (System.nanoTime() < deadline) {
                    val status = manager.status(id)
                    if (!status.getBoolean("busy") && status.getBoolean("costConfirmed")) return status
                    Thread.sleep(10)
                }
                return manager.status(id)
            }
            fun expect(state: String, id: String = "dsh") {
                val status = settled(id)
                check(status.getString("state") == state) { status }
            }
            fun install(test: String, state: String, id: String = "dsh") {
                server.mode = test
                manager.change(id, "install")
                expect(state, id)
            }
            expect("available")
            expect("unavailable", "opencode")
            check(runCatching { manager.change("opencode", "install") }.isFailure)
            val standalone = File(root, "opencode.txt")
            writePins(standalone, mapOf("opencode" to "opencode"))
            manager = org.taku.acphost.RuntimeDownloads(standalone, File(root, "mixed"), transport = server)
            expect("unavailable", "dsh")
            expect("unavailable", "claude")
            expect("available", "opencode")
            check(runCatching { manager.change("dsh", "install") }.isFailure)
            install("normal", "installed", "opencode")
            check(requests.toList() == listOf("opencode:0"))
            requests.clear()
            writePins(pins, names.associateWith { it })
            manager = downloads()
            check(settled("opencode").getLong("remainingBytes") == 8L && requests.isEmpty())
            install("corrupt", "failed", "opencode")
            check(manager.status("opencode").getString("error") == "RUNTIME_INTEGRITY_FAILED")
            install("short", "failed", "opencode")
            manager = downloads()
            expect("paused", "opencode")
            install("normal", "installed", "opencode")
            check(requests.last() == "opencode:2" && requests.all { it.startsWith("opencode:") })
            check(runCatching { manager.change("codex", "install") }.isFailure)
            server.mode = "pause"
            manager.change("dsh", "install")
            check(server.started.await(3, java.util.concurrent.TimeUnit.SECONDS))
            check(runCatching { manager.change("claude", "install") }.exceptionOrNull()?.message == "RUNTIME_DOWNLOAD_BUSY")
            manager.change("dsh", "cancelInstall")
            server.resume.countDown()
            expect("paused")
            install("redirect", "failed")
            install("corrupt", "failed")
            check(manager.status("dsh").getString("error") == "RUNTIME_INTEGRITY_FAILED")
            install("short", "failed")
            manager = downloads()
            expect("paused")
            install("badRange", "failed")
            install("short", "failed")
            install("normal", "installed")
            check(requests.takeLast(2) == listOf("node:2", "modules.tar.gz:0"))
            check(manager.status("claude").getLong("remainingBytes") == 6L)
            val count = requests.size
            install("normal", "installed", "claude")
            check(requests.size == count + 1 && requests.last() == "claude:0")
            manager.change("dsh", "uninstall")
            check(manager.installed("claude") && !manager.installed("dsh"))
            val outside = File(root, "outside").apply { mkdir() }
            val marker = File(outside, "keep").apply { writeText("untouched") }
            Files.createSymbolicLink(File(cache, "modules").toPath(), outside.toPath())
            manager.change("claude", "uninstall")
            expect("available", "claude")
            check(marker.isFile && manager.installed("opencode"))
            manager.change("opencode", "uninstall")
            check(cache.listFiles()!!.isEmpty())
            install("short", "failed")
            // The server ignores Range: the whole file is more than the quoted rest, so the install pauses first.
            install("full", "paused")
            check(manager.status("dsh").getString("error") == "RUNTIME_COST_CHANGED" && requests.last() == "node:2")
            install("full", "installed")
            check(requests.takeLast(2) == listOf("node:0", "modules.tar.gz:0"))
            pins.writeText(pins.readText().replace("nightly.taku.ai", "bad.invalid"))
            manager = downloads()
            expect("unavailable")
            check(!manager.installed("dsh"))
            println("RuntimeDownloads passed: pause, resume, retry, pins, shared assets, uninstall")
        } finally {
            root.deleteRecursively()
        }
        testDownloadCost()
        testPinRotation()
        testCheckedTransport()
        RuntimeDnsTest.run()
        testHostAccess()
    }

    /** The internal host answers the system server only: root, ADB shell, apps and a host running as a system UID are refused. */
    private fun testHostAccess() {
        val access = org.taku.acphost.RuntimeHostAccess
        check(access.allowed(1000, 10123))
        for (caller in listOf(0, 1001, 2000, 10123, 10456, 99000)) check(!access.allowed(caller, 10123)) { "caller $caller refused" }
        for (host in listOf(0, 1000, 2000, 9999, 20000)) check(!access.allowed(1000, host)) { "host uid $host refused" }
        println("Runtime host access passed: system server only")
    }

    /**
     * A quote counts a complete local file only after its digest was checked, and an install never
     * transfers more than the quote it started with: a same-length invalid file, or a server that
     * answers a resume with the whole object, pauses it with RUNTIME_COST_CHANGED and a new quote.
     */
    private fun testDownloadCost() {
        val root = Files.createTempDirectory("runtime-cost").toFile()
        try {
            val pins = File(root, "pins")
            val cache = File(root, "cache").apply { mkdirs() }
            val names = listOf("node", "modules.tar.gz", "claude", "opencode")
            writePins(pins, names.dropLast(1).associateWith { it })
            val server = FakeServer(names)
            val manager = org.taku.acphost.RuntimeDownloads(pins, cache, transport = server)
            fun settled(): JSONObject {
                val deadline = System.nanoTime() + 5_000_000_000
                while (System.nanoTime() < deadline) {
                    val status = manager.status("dsh")
                    if (!status.getBoolean("busy") && status.getBoolean("costConfirmed")) return status
                    Thread.sleep(10)
                }
                error("download status did not settle")
            }
            val node = File(cache, sha("node"))
            val modules = File(cache, sha("modules.tar.gz"))
            // A same-length file that fails verification is quoted as a full transfer, never as local reuse.
            node.writeText("XXXX")
            modules.writeText("modules.tar.gz")
            val first = manager.status("dsh")
            check(!first.getBoolean("costConfirmed") && first.getString("state") == "checking") { first }
            check(first.getLong("remainingBytes") == 18L) { "unchecked files are quoted as needed: $first" }
            var status = settled()
            check(status.getString("state") == "available" && status.getLong("remainingBytes") == 4L) { status }
            server.mode = "normal"
            manager.change("dsh", "install")
            status = settled()
            check(status.getString("state") == "installed" && server.requests == listOf("node:0")) { "$status ${server.requests}" }
            // A file that changes after its check: the install finds it invalid and pauses rather than spend unquoted data.
            manager.change("dsh", "uninstall")
            settled()
            node.writeText("node")
            modules.writeText("modules.tar.gz")
            status = settled()
            check(status.getLong("remainingBytes") == 0L) { status }
            val stamp = node.lastModified()
            node.writeText("NODE")
            node.setLastModified(stamp)
            manager.change("dsh", "install")
            status = settled()
            check(status.getString("state") == "paused" && status.getString("error") == "RUNTIME_COST_CHANGED") { status }
            check(status.getLong("remainingBytes") == 4L && server.requests.size == 1) { "$status ${server.requests}" }
            manager.change("dsh", "install")
            check(settled().getString("state") == "installed" && server.requests.last() == "node:0")
            // A resume answered with the whole object needs more than the quoted rest of the file.
            manager.change("dsh", "uninstall")
            settled()
            File(cache, "${sha("node")}.part").writeText("no")
            modules.writeText("modules.tar.gz")
            status = settled()
            check(status.getLong("remainingBytes") == 2L) { status }
            server.mode = "full"
            manager.change("dsh", "install")
            status = settled()
            check(status.getString("error") == "RUNTIME_COST_CHANGED" && status.getLong("remainingBytes") == 4L) { status }
            check(server.requests.last() == "node:2")
            manager.change("dsh", "install")
            check(settled().getString("state") == "installed" && server.requests.last() == "node:0")
            println("Runtime download cost passed: checked reuse, invalid same-length file, resume answered in full")
        } finally {
            root.deleteRecursively()
        }
    }

    /** After an update changes the pins, everything only the old pins named is reclaimed; shared files and accounts stay. */
    private fun testPinRotation() {
        val root = Files.createTempDirectory("runtime-pins").toFile()
        try {
            val pins = File(root, "pins")
            val cache = File(root, "acp").apply { mkdirs() }
            val account = File(root, "dsh/config/keep").apply { parentFile.mkdirs(); writeText("account") }
            val old = mapOf("node" to "node", "modules.tar.gz" to "modules.tar.gz", "claude" to "claude")
            val new = mapOf("node" to "node22", "modules.tar.gz" to "modules2.tar.gz", "claude" to "claude")
            val server = FakeServer(old.values + new.values)
            writePins(pins, old)
            var manager = org.taku.acphost.RuntimeDownloads(pins, cache, transport = server)
            fun settled(id: String): JSONObject {
                val deadline = System.nanoTime() + 5_000_000_000
                while (System.nanoTime() < deadline) {
                    val status = manager.status(id)
                    if (!status.getBoolean("busy") && status.getBoolean("costConfirmed")) return status
                    Thread.sleep(10)
                }
                error("download status did not settle")
            }
            manager.change("dsh", "install")
            check(settled("dsh").getString("state") == "installed")
            manager.change("claude", "install")
            check(settled("claude").getString("state") == "installed")
            val modules = File(cache, "modules")
            File(modules, "${sha("modules.tar.gz")}/node_modules").mkdirs()
            File(modules, "${sha("modules.tar.gz")}/node_modules/a.js").writeText("old")
            val abandoned = File(modules, ".install.abandoned").apply { mkdirs(); setLastModified(System.currentTimeMillis() - 2 * 3600_000L) }
            val extracting = File(modules, ".install.running").apply { mkdirs() }
            File(cache, "${"0".repeat(64)}.part").writeText("stale")
            val outside = File(root, "outside").apply { mkdir() }
            File(outside, "keep").writeText("untouched")
            Files.createSymbolicLink(File(modules, "linked").toPath(), outside.toPath())

            writePins(pins, new)
            manager = org.taku.acphost.RuntimeDownloads(pins, cache, transport = server)
            val status = settled("dsh")
            check(status.getString("state") == "available" && status.getLong("downloadedBytes") == 0L) { status }
            check(cache.list()!!.toSet() == setOf(sha("claude"), "modules")) { cache.list()!!.toList() }
            check(modules.list()!!.toSet() == setOf(".install.running")) { modules.list()!!.toList() }
            check(!abandoned.exists() && extracting.isDirectory && File(outside, "keep").isFile)
            check(!manager.installed("claude") && settled("claude").getLong("remainingBytes") == (new.getValue("node").length + new.getValue("modules.tar.gz").length).toLong())

            manager.change("dsh", "install")
            check(settled("dsh").getString("state") == "installed")
            manager.change("dsh", "uninstall")
            check(settled("dsh").getString("state") == "available")
            check(cache.list()!!.toSet() == setOf(sha("claude"))) { cache.list()!!.toList() }
            check(account.readText() == "account")
            println("Runtime pin rotation passed: old files, partial files, receipts and trees reclaimed; shared files and accounts kept")
        } finally {
            root.deleteRecursively()
        }
    }

    /** Downloads connect only to a checked public address, keep the host name for TLS and never follow redirects. */
    private fun testCheckedTransport() {
        val policy = org.taku.acphost.AddressPolicy
        for (address in listOf("1.1.1.1", "8.8.8.8", "2606:4700:4700::1111", "64:ff9b::101:101")) {
            check(policy.isPublic(InetAddress.getByName(address))) { "$address is public" }
        }
        for (address in listOf("0.0.0.0", "10.1.2.3", "127.0.0.1", "100.64.0.1", "169.254.169.254", "172.16.0.1", "192.168.1.1",
            "192.0.2.1", "198.18.0.1", "203.0.113.5", "224.0.0.1", "255.255.255.255", "::", "::1", "fe80::1", "fc00::1",
            "2001:db8::1", "ff02::1", "64:ff9b::a00:1", "::ffff:10.0.0.1")) {
            check(!policy.isPublic(InetAddress.getByName(address))) { "$address is refused" }
        }
        val url = URL("https://nightly.taku.ai/runtimes/sha256/${"a".repeat(64)}/node")
        val connected = CopyOnWriteArrayList<String>()
        fun transport(answer: List<String>, server: ServerSocket? = null, failFirst: Boolean = false) = org.taku.acphost.CheckedTransport(
            resolve = { host -> check(host == "nightly.taku.ai"); answer.map { InetAddress.getByName(it) } },
            connect = { address, port ->
                connected += "${address.hostAddress}:$port"
                if (failFirst && connected.size == 1) throw java.io.IOException("unreachable")
                java.net.Socket(InetAddress.getLoopbackAddress(), requireNotNull(server).localPort)
            },
            secure = { socket, host, port -> check(host == "nightly.taku.ai" && port == 443); socket },
        )
        // Any private answer refuses the request before a connection is made (DNS rebinding).
        for (answer in listOf(listOf("10.0.0.7"), listOf("1.1.1.1", "127.0.0.1"), listOf("::ffff:192.168.0.1"), emptyList())) {
            val error = runCatching { transport(answer).get(url, 0) }.exceptionOrNull()
            check(error?.message == "RUNTIME_ADDRESS_REFUSED") { "$answer: $error" }
        }
        check(connected.isEmpty()) { connected }
        check(runCatching { transport(listOf("1.1.1.1")).get(URL("http://nightly.taku.ai/x"), 0) }.isFailure)
        check(connected.isEmpty())
        ServerSocket(0, 4, InetAddress.getLoopbackAddress()).use { server ->
            val seen = CopyOnWriteArrayList<String>()
            fun answer(reply: String) = kotlin.concurrent.thread(isDaemon = true) {
                server.accept().use { socket ->
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII))
                    val head = generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }.toList()
                    seen += head.joinToString("|")
                    socket.getOutputStream().write(reply.toByteArray(StandardCharsets.US_ASCII))
                    socket.getOutputStream().flush()
                }
            }
            var thread = answer("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 2-3/4\r\nContent-Length: 2\r\n\r\ndeEXTRA")
            transport(listOf("1.1.1.1", "8.8.4.4"), server, failFirst = true).get(url, 2).use { response ->
                check(response.code == 206 && response.header("Content-Range") == "bytes 2-3/4")
                check(response.body.readBytes().toString(Charsets.US_ASCII) == "de") { "body bounded by Content-Length" }
            }
            thread.join(3000)
            check(connected == listOf("1.1.1.1:443", "8.8.4.4:443")) { "connects only to checked addresses: $connected" }
            check(seen.single().startsWith("GET /runtimes/sha256/${"a".repeat(64)}/node HTTP/1.1|Host: nightly.taku.ai|") &&
                "Range: bytes=2-" in seen.single()) { seen }
            thread = answer("HTTP/1.1 302 Found\r\nLocation: https://127.0.0.1/\r\nContent-Length: 0\r\n\r\n")
            transport(listOf("1.1.1.1"), server).get(url, 0).use { response -> check(response.code == 302) { "redirects are not followed" } }
            thread.join(3000)
            thread = answer("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n4\r\nnode\r\n0\r\n\r\n")
            check(runCatching { transport(listOf("1.1.1.1"), server).get(url, 0) }.exceptionOrNull()?.message == "RUNTIME_DOWNLOAD_FAILED")
            thread.join(3000)
        }
        println("Runtime download transport passed: address policy, checked connection, bounded body, no redirects")
    }

    private fun testPromptAndRegistry() {
        val base = Files.createTempDirectory("acp-prompts").toFile()
        try {
            val registry = RuntimeRegistry(base, File(base, "empty"))
            val id = java.util.UUID.randomUUID().toString()
            registry.saveThreadMeta(id, "acp:mock", "remote")
            val restarted = RuntimeRegistry(base, File(base, "empty"))
            check(restarted.savedAcpThreads() == listOf(id) && restarted.savedAcpThreads(archived = true).isEmpty())
            check(restarted.threadRemoteSessionId(id) == "remote")
            File(base, "thread-availability").mkdirs()
            fun mark(state: String) = File(base, "thread-availability/$id.json").writeText(JSONObject().put("threadId", id).put("state", state).toString())
            mark("archived")
            check(restarted.savedAcpThreads().isEmpty() && restarted.savedAcpThreads(archived = true) == listOf(id))
            check(restarted.removalState(id) == SessionRemovals.State.ARCHIVED)
            mark("deleted")
            check(restarted.savedAcpThreads().isEmpty() && restarted.savedAcpThreads(archived = true).isEmpty())
            check(restarted.removalState(id) == SessionRemovals.State.ABSENT)
            mark("current")
            check(restarted.savedAcpThreads() == listOf(id) && restarted.removalState(id) == SessionRemovals.State.ACTIVE)
            mark("archived")
            val dir = File(base, "composer-attachments").apply { mkdirs() }
            val png = File(dir, "photo").apply {
                writeBytes(java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="))
            }
            val attachment = JSONObject().put("path", png.path).put("mime", "image/png").put("name", "test")
            val request = JSONObject().put("prompt","").put("attachments",JSONArray().put(attachment))
            fun prompt(images: Boolean) = AcpPrompt.compose(base, base, id, request, images)
            check(runCatching { prompt(false) }.exceptionOrNull()?.message == AcpPrompt.IMAGE_ERROR)
            val only = prompt(true)
            check(only.blocks.length() == 1 && only.blocks.getJSONObject(0).getString("mimeType") == "image/png")
            check(!only.input.toString().contains("iVBOR") && !only.blocks.toString().contains(png.path))
            request.put("prompt","describe").put("quote", JSONObject().put("kind","message").put("id","q").put("text","reference"))
                .put("plugins", JSONArray().put(JSONObject().put("id","p").put("name","TestPlugin")))
            png.copyTo(File(base, "context.png"))
            request.put("screenshot", File(base, "context.png").path)
            val blocks = prompt(true).blocks
            check(blocks.length()==5 && blocks.toString().contains("reference") && blocks.toString().contains("TestPlugin"))
            attachment.put("mime","application/pdf")
            check(runCatching { prompt(true) }.exceptionOrNull()?.message == AcpPrompt.FILE_ERROR)
            for (mode in listOf("full","ask","readOnly")) {
                check(ProactiveEventJobs.turnPermission(request.put("permissionMode",mode).put("permission","auto")) == mode)
            }
            check(runCatching { ProactiveEventJobs.turnPermission(request.put("permissionMode","bad")) }.isFailure)
        } finally { base.deleteRecursively() }
    }

    private fun testRuntimeRegistry() {
        val root = Files.createTempDirectory("taku-rt-root").toFile()
        val secrets = Files.createTempDirectory("taku-rt-secrets").toFile()
        try {
            val registry = RuntimeRegistry(root, secrets)
            check(registry.activeRuntimeId() == RuntimeRegistry.CODEX_ID) { "default must be codex" }
            val args = listOf("--serve", "", "two words")
            val override = JSONObject().put("id", "dsh").put("transport", "acp_tcp")
                .put("endpoint", "127.0.0.1:31992").put("args", JSONArray(args))
            check(registry.configure(override, null).args == args)
            check(RuntimeRegistry(root, secrets).profile("dsh")?.args == args)
            check(runCatching { registry.configure(override.put("args", JSONArray().put(42)), null) }.isFailure)
            val names = registry.profiles().map { it.id }
            check(names.containsAll(listOf("codex", "claude", "dsh"))) { "built-in runtimes missing: $names" }

            // Reject non-loopback plaintext TCP
            var rejected = false
            try {
                registry.configure(
                    JSONObject()
                        .put("id", "acp:bad")
                        .put("name", "Bad")
                        .put("transport", "acp_tcp")
                        .put("endpoint", "192.168.1.50:3435"),
                    null,
                )
            } catch (e: Exception) {
                rejected = e.message == "INVALID_RUNTIME_CONFIG"
            }
            check(rejected) { "must reject plaintext non-loopback endpoint" }

            // Accept loopback ACP bridge + secret token isolation
            val configured = registry.configure(
                JSONObject()
                    .put("id", "acp:host-claude")
                    .put("name", "Claude Bridge")
                    .put("transport", "acp_tcp")
                    .put("endpoint", "127.0.0.1:3435"),
                "super-secret-token-123",
            )
            check(configured.id == "acp:host-claude")
            check(!configured.toJson().toString().contains("super-secret-token-123")) { "token must never appear in profile json" }
            check(registry.hasToken("acp:host-claude"))
            check(registry.readToken("acp:host-claude") == "super-secret-token-123")

            // Select active runtime & verify thread affinity
            registry.setActive("acp:host-claude")
            check(registry.activeRuntimeId() == "acp:host-claude")
            val approved = registry.decisionRevision()
            registry.configure(configured.toJson().put("endpoint", "127.0.0.1:3436"), null)
            check(registry.activeRuntimeId() == configured.id && registry.decisionRevision() > approved)
            val tid = "01a24fcd-669d-7fb2-b8f0-7520dea8e7c7"
            check(registry.threadRuntimeId(tid) == RuntimeRegistry.CODEX_ID) { "missing meta defaults to codex" }
            registry.saveThreadMeta(tid, "acp:host-claude", "sess-42")
            check(registry.threadRuntimeId(tid) == "acp:host-claude")
            check(registry.threadRemoteSessionId(tid) == "sess-42")

            // Cannot remove active runtime
            var removeBlocked = false
            try { registry.remove("acp:host-claude") } catch (_: Exception) { removeBlocked = true }
            check(removeBlocked) { "must refuse removing active runtime" }

            // Per-runtime unified connection & account model: Direct (Subscription / API key) vs Via Magpie (model picker)
            val savedClaude = registry.saveAccount(
                id = "claude",
                connectionMode = "direct",
                authKind = "api_key",
                magpieModel = "",
                baseUrl = "https://api.anthropic.com",
                apiKey = "sk-ant-api03-supersecret9876",
            )
            check(savedClaude.getBoolean("configured"))
            check(savedClaude.getString("connectionMode") == "direct")
            check(savedClaude.getString("authKind") == "api_key")
            check(savedClaude.getBoolean("supportsSubscription"))
            check(savedClaude.getString("subscriptionLabel").contains("Claude"))
            check(!savedClaude.toString().contains("supersecret9876")) { "raw api key must never leak into status json" }
            check(savedClaude.getString("keyMasked").contains("9876"))
            check(registry.readApiKey("claude") == "sk-ant-api03-supersecret9876")

            val migrated = RuntimeRegistry(root, secrets, hosted = true)
            check(migrated.accountStatus("claude").getBoolean("configured"))
            // Switch Claude to Via Magpie with explicit model selection
            val claudeMagpie = registry.saveAccount(
                id = "claude",
                connectionMode = "magpie",
                authKind = "none",
                magpieModel = "anthropic/claude-sonnet-4",
                baseUrl = "",
                apiKey = null,
            )
            check(claudeMagpie.getBoolean("configured"))
            check(claudeMagpie.getString("connectionMode") == "magpie")
            check(claudeMagpie.getString("magpieModel") == "anthropic/claude-sonnet-4")

            check(migrated.accountStatus("claude").getString("magpieModel") == "anthropic/claude-sonnet-4")
            // Subscription pending -> connected lifecycle for Claude
            val claudePending = registry.updateSubscriptionState("claude", "pending", "", "ABCD-1234", "https://claude.ai/device")
            val claudePendingSub = claudePending.getJSONObject("subscription")
            check(claudePendingSub.getString("phase") == "pending")
            check(claudePendingSub.getString("code") == "ABCD-1234")
            val claudeConnected = registry.updateSubscriptionState("claude", "connected", "Max")
            check(claudeConnected.getString("connectionMode") == "direct")
            check(claudeConnected.getString("authKind") == "subscription")
            check(claudeConnected.getJSONObject("subscription").getBoolean("connected"))
            check(claudeConnected.getJSONObject("subscription").getString("plan") == "Max")

            val stale = migrated.accountStatus("claude")
            check(!stale.getBoolean("configured"))
            check(stale.getJSONObject("subscription").getString("phase") == "reauth_required")
            check(migrated.updateSubscriptionState("claude", "connected", "Max").getBoolean("configured"))
            check(!registry.accountStatus("claude").getBoolean("configured"))
            // DSH does not offer subscription login -> must reject with UNSUPPORTED_RUNTIME_CAPABILITY
            var dshSubRejected = false
            try {
                registry.saveAccount("dsh", "direct", "subscription", "", "", null)
            } catch (e: Exception) {
                dshSubRejected = e.message == "UNSUPPORTED_RUNTIME_CAPABILITY"
            }
            check(dshSubRejected) { "DSH must reject subscription authKind with UNSUPPORTED_RUNTIME_CAPABILITY" }

            // DSH Via Magpie with model selection
            val savedDsh = registry.saveAccount("dsh", "magpie", "none", "deepseek/deepseek-reasoner", "", null)
            check(savedDsh.getBoolean("configured"))
            check(savedDsh.getString("connectionMode") == "magpie")
            check(savedDsh.getString("magpieModel") == "deepseek/deepseek-reasoner")
            check(!savedDsh.getBoolean("supportsSubscription"))

            val oc = "acp:opencode"
            val local = JSONObject().put("id", oc).put("transport", "acp_stdio")
                .put("command", "/data/local/agentos/bin/opencode").put("args", JSONArray().put("acp"))
                .put("useMagpie", true)
            for (path in listOf("bin/opencode", "bin//opencode", "bin/./opencode")) {
                val alias = JSONObject(local.toString()).put("id", "acp:different")
                    .put("command", "/data/local/agentos/$path")
                check(runCatching { registry.configure(alias, null) }.exceptionOrNull()?.message == "INVALID_RUNTIME_CONFIG")
                check(registry.profile("acp:different") == null)
            }
            registry.configure(local, null)
            // Registration leaves the account untouched. The launcher supplies the default model.
            val metadata = File(secrets, "acp_opencode.account.json")
            val initial = registry.accountStatus(oc)
            check(initial.getBoolean("configured") && initial.getBoolean("openCode"))
            check(initial.getString("magpieModel").isEmpty() && !metadata.exists())
            val route = "group/route-assistant"
            val saved = registry.saveAccount(oc, "magpie", "none", route, "", null)
            val before = metadata.readText()
            fun reject(code: String, attempt: () -> Unit) {
                check(runCatching(attempt).exceptionOrNull()?.message == code)
                check(metadata.readText() == before && registry.readApiKey(oc).isEmpty())
            }
            reject("INVALID_CREDENTIAL") { registry.saveAccount(oc, "direct", "subscription", "", "", null) }
            for (bad in listOf("http://127.0.0.1:3425/v1", "https://user@host.example", "https://host.example/a?key=x")) {
                reject("INVALID_ARGUMENT") { registry.saveAccount(oc, "direct", "api_key", "", bad, "fixture") }
            }
            reject("INVALID_ARGUMENT") { registry.saveAccount(oc, "direct", "api_key", "", "", "fixture", "bad model") }
            reject("UNSUPPORTED_RUNTIME_CAPABILITY") { registry.saveAccount(oc, "magpie", "", "fixture") }
            fun legacyMagpie() = JSONObject().put("authMode", "magpie")
            reject("UNSUPPORTED_RUNTIME_CAPABILITY") {
                registry.saveAccount(oc, legacyMagpie().put("apiKey", "fixture"))
            }
            reject("UNSUPPORTED_RUNTIME_CAPABILITY") {
                registry.saveAccount(oc, legacyMagpie().put("authKind", "subscription"))
            }
            reject("UNSUPPORTED_RUNTIME_CAPABILITY") {
                registry.saveAccount(oc, JSONObject().put("connectionMode", "magpie").put("authMode", "api_key"))
            }
            reject("INVALID_ARGUMENT") {
                registry.saveAccount(oc, legacyMagpie().put("magpieModel", "bad:model"))
            }
            reject("UNSUPPORTED_RUNTIME_CAPABILITY") { registry.saveAccount(oc, "magpie", "none", "", "", "fixture") }
            reject("UNSUPPORTED_RUNTIME_CAPABILITY") {
                registry.saveAccount(oc, "magpie", "none", "", "https://example.org", null)
            }
            for (invalid in listOf("bad:model", "bad model", "bad\"model", "x".repeat(161))) {
                reject("INVALID_ARGUMENT") { registry.saveAccount(oc, "magpie", "none", invalid, "", null) }
            }
            check(saved.getBoolean("openCode") && saved.getString("magpieModel") == route)
            val tcp = JSONObject().put("id", oc).put("transport", "acp_tcp").put("endpoint", "127.0.0.1:31992")
            reject("INVALID_RUNTIME_CONFIG") { registry.configure(tcp, null) }
            check(registry.profile(oc)?.transport == RuntimeProfile.TRANSPORT_ACP_STDIO)
            check(registry.saveAccount(oc, legacyMagpie()).getString("magpieModel").isEmpty())
            check(registry.saveAccount(oc, legacyMagpie().put("magpieModel", route)).getString("magpieModel") == route)
            check(registry.saveAccount(oc, JSONObject().put("connectionMode", "magpie")
                .put("magpieModel", route)).getString("magpieModel") == route)
            // Do not silently reroute legacy Direct requests or launch a broken model.
            File(secrets, "acp_opencode.apikey").writeText("fixture")
            for (legacy in listOf(
                JSONObject(before).put("connectionMode", "direct").put("authKind", "api_key"),
                JSONObject(before).put("magpieModel", "bad:model"),
            )) {
                metadata.writeText(legacy.toString())
                check(!registry.accountStatus(oc).getBoolean("configured"))
                check(registry.readApiKey(oc) == "fixture" && metadata.readText() == legacy.toString())
                check(registry.saveAccount(oc, "magpie", "none", "", "", null).getBoolean("configured"))
            }
            check(registry.clearAccount(oc).getString("connectionMode") == "magpie")
            check(registry.readApiKey(oc).isEmpty())
            registry.remove(oc)
            registry.configure(tcp, null)
            val custom = registry.saveAccount(oc, "api_key", "", "fixture")
            check(custom.getBoolean("configured"))
            check(registry.saveAccount(oc, legacyMagpie().put("magpieModel", "ignored")).getString("magpieModel").isEmpty())

            val clearedClaude = registry.clearAccount("claude")
            check(!clearedClaude.getBoolean("configured"))
            check(clearedClaude.getString("authMode") == "none")
            check(registry.readApiKey("claude").isEmpty())
        } finally {
            root.deleteRecursively()
            secrets.deleteRecursively()
        }
    }

    private fun testMcpBridgeAuthAndTools() {
        val toolCalls = CopyOnWriteArrayList<JSONObject>()
        val bridge = TakuMcpBridge(
            toolDefinitionsProvider = {
                val phone = JSONArray().put(
                    JSONObject().put("name", "device_info").put("description", "Read device model")
                        .put("inputSchema", JSONObject().put("type", "object").put("properties", JSONObject())),
                ).put(
                    JSONObject().put("name", "apps")
                        .put("parameters", JSONObject().put("type", "object")
                            .put("properties", JSONObject().put("query", JSONObject().put("type", "string")))),
                ).put(
                    JSONObject().put("name", "feed").put("description", "Automatic reminders")
                        .put("inputSchema", JSONObject().put("type", "object")
                            .put("properties", JSONObject().put("action", JSONObject().put("type", "string")))),
                )
                JSONArray().put(
                    JSONObject().put("type", "namespace").put("name", "taku_phone").put("tools", phone),
                ).put(JSONObject().put("name", "flat_tool"))
            },
            toolExecutor = { call ->
                toolCalls.add(call)
                JSONObject()
                    .put("success", true)
                    .put(
                        "contentItems",
                        JSONArray().put(JSONObject().put("type", "inputText").put("text", """{"model":"TakuPhone"}""")),
                    )
            },
        )
        bridge.ensureStarted()
        try {
            TakuMcpBridge(listenPort = 0).use { other ->
                other.ensureStarted()
                check(bridge.port > 0 && other.port > 0 && other.port != bridge.port)
            }
            val token = bridge.mintToken("thread-1", "turn-1", "acp:test")
            val descriptor = bridge.serverDescriptor(token)
            check(descriptor.getString("type") == "http")
            val url = URL(descriptor.getString("url"))
            check(url.host == "127.0.0.1" && url.port == bridge.port && url.path == "/mcp")
            val header = descriptor.getJSONArray("headers").getJSONObject(0)
            check(header.getString("name") == "Authorization" && header.getString("value") == "Bearer $token")

            // 1. Missing token -> 401
            val unauth = postJson(url, null, JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/list"))
            check(unauth.first == 401) { "expected 401 without token, got ${unauth.first}" }

            // 2. Wrong token -> 401
            val wrong = postJson(url, "Bearer wrong", JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/list"))
            check(wrong.first == 401) { "expected 401 with wrong token, got ${wrong.first}" }

            val init = postJson(url, "Bearer $token", JSONObject().put("jsonrpc", "2.0").put("id", "init")
                .put("method", "initialize").put("params", JSONObject().put("protocolVersion", "2025-06-18")))
            check(init.first == 200)
            val handshake = JSONObject(init.second)
            check(handshake.getString("id") == "init")
            check(handshake.getJSONObject("result").getString("protocolVersion") == "2025-06-18")
            check(handshake.getJSONObject("result").getJSONObject("capabilities").has("tools"))
            val initialized = postJson(url, "Bearer $token",
                JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"))
            check(initialized.first == 202 && initialized.second.isEmpty())

            // 3. Valid token -> tools/list
            val listed = postJson(url, "Bearer $token", JSONObject().put("jsonrpc", "2.0").put("id", 2).put("method", "tools/list"))
            check(listed.first == 200) { "expected 200, got ${listed.first}" }
            val tools = JSONObject(listed.second).getJSONObject("result").getJSONArray("tools")
            check((0 until tools.length()).map { tools.getJSONObject(it).getString("name") } ==
                listOf("device_info", "apps", "feed", "flat_tool"))
            check(tools.getJSONObject(2).getJSONObject("inputSchema").getJSONObject("properties").has("action"))
            check(tools.getJSONObject(0).getString("description") == "Read device model")
            check(tools.getJSONObject(1).getJSONObject("inputSchema").getJSONObject("properties")
                .getJSONObject("query").getString("type") == "string")
            check(toolCalls.isEmpty())

            val openCode = bridge.mintToken("thread-oc", "turn-oc", "acp:opencode")
            val ocList = postJson(url, "Bearer $openCode", JSONObject().put("jsonrpc", "2.0")
                .put("id", 10).put("method", "tools/list"))
            val ocTools = JSONObject(ocList.second).getJSONObject("result").getJSONArray("tools")
            check((0 until ocTools.length()).map { ocTools.getJSONObject(it).getString("name") } ==
                listOf("device_info", "apps"))
            for ((binding, tool) in listOf(openCode to "flat_tool", openCode to "feed", token to "unknown_tool")) {
                val denied = postJson(url, "Bearer $binding", JSONObject().put("jsonrpc", "2.0")
                    .put("id", 11).put("method", "tools/call")
                    .put("params", JSONObject().put("name", tool).put("arguments", JSONObject())))
                check(JSONObject(denied.second).getJSONObject("error").getString("message") == "INVALID_TOOL_NAME")
            }
            check(toolCalls.isEmpty())
            bridge.revokeToken(openCode)

            // 4. Valid token -> tools/call binds threadId & turnId
            val called = postJson(
                url,
                "Bearer $token",
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", 3)
                    .put("method", "tools/call")
                    .put("params", JSONObject().put("name", "device_info").put("arguments", JSONObject())),
            )
            check(called.first == 200)
            check(toolCalls.size == 1)
            check(toolCalls[0].getString("tool") == "device_info")
            check(toolCalls[0].getString("threadId") == "thread-1")
            check(toolCalls[0].getString("turnId") == "turn-1")
            val text = JSONObject(called.second).getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text")
            check(text.contains("TakuPhone"))

            // 5. Revoked token -> 401 immediately
            bridge.revokeToken(token)
            val afterRevoke = postJson(url, "Bearer $token", JSONObject().put("jsonrpc", "2.0").put("id", 4).put("method", "tools/list"))
            check(afterRevoke.first == 401) { "expected 401 after revoke, got ${afterRevoke.first}" }
        } finally {
            bridge.close()
        }
        testOpenCodeMcpTurnBoundary()
    }

    private fun testOpenCodeMcpTurnBoundary() {
        val allowed = listOf("apps", "request_apps", "device_info", "release_apps")
        val blocked = listOf("open_app", "tap", "run_shortcut", "shell")
        val calls = CopyOnWriteArrayList<JSONObject>()
        val started = CompletableFuture<Unit>()
        val finish = CompletableFuture<Unit>()
        val bridge = TakuMcpBridge(
            toolDefinitionsProvider = {
                val tools = JSONArray()
                for (name in allowed + blocked) {
                    val properties = JSONObject()
                    if (name == "apps") properties.put("query", JSONObject().put("type", "string"))
                    tools.put(JSONObject().put("name", name).put("inputSchema", JSONObject()
                        .put("type", "object").put("properties", properties).put("additionalProperties", false)))
                }
                tools
            },
            toolExecutor = { call ->
                calls.add(call)
                if (call.getString("turnId") == "old") {
                    started.complete(Unit)
                    finish.get(5, TimeUnit.SECONDS)
                }
                JSONObject().put("success", true).put("value", "private-result")
            },
        )
        bridge.use {
            bridge.ensureStarted()
            val old = bridge.mintToken("chat", "old", "acp:opencode")
            val url = URL(bridge.serverDescriptor(old).getString("url"))
            fun call(token: String, tool: String, args: Any = JSONObject()) = postJson(
                url, "Bearer $token", JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/call")
                    .put("params", JSONObject().put("name", tool).put("arguments", args)
                        .put("threadId", "other").put("turnId", "spoofed").put("approved", true)),
            )
            val listed = postJson(url, "Bearer $old", JSONObject().put("jsonrpc", "2.0").put("id", 0).put("method", "tools/list"))
            val tools = JSONObject(listed.second).getJSONObject("result").getJSONArray("tools")
            check((0 until tools.length()).map { tools.getJSONObject(it).getString("name") } == allowed)
            for (tool in blocked) check(JSONObject(call(old, tool).second).getJSONObject("error")
                .getString("message") == "INVALID_TOOL_NAME")
            check(calls.isEmpty())

            // An already dispatched call can finish after Stop or a new prompt in the same chat.
            val late = CompletableFuture.supplyAsync { call(old, "apps", JSONObject().put("query", "calculator")) }
            started.get(3, TimeUnit.SECONDS)
            bridge.revokeToken(old)
            val current = bridge.mintToken("chat", "new", "acp:opencode")
            finish.complete(Unit)
            val response = late.get(3, TimeUnit.SECONDS)
            check(!response.second.contains("private-result") &&
                JSONObject(response.second).getJSONObject("error").getString("message") == "TURN_CHANGED") {
                "An old OpenCode request returned phone data after revocation"
            }
            check(call(old, "request_apps").first == 401)
            for (bad in listOf(JSONObject.NULL, "calculator", JSONArray(), JSONObject().put("q", "calculator"))) {
                check(JSONObject(call(current, "apps", bad).second).getJSONObject("error")
                    .getString("message") == "INVALID_TOOL_ARGUMENTS") {
                    "Malformed arguments must not become an unfiltered app query"
                }
            }
            check(call(current, "device_info").second.contains("private-result"))
            check(calls.map { it.getString("turnId") } == listOf("old", "new"))
            check(calls.first().getJSONObject("arguments").getString("query") == "calculator")
            check(calls.all { it.getString("threadId") == "chat" && !it.has("approved") })
        }
    }

    /**
     * One broker process keeps both listeners for its whole life once a user has switched between
     * Codex via Magpie and an ACP runtime, so both must serve on their real ports in either order.
     */
    private fun testMcpBridgeAndMagpieRelayShareBroker() {
        check(TakuMcpBridge.DEFAULT_PORT != MagpieWorkerRelay.DEFAULT_PORT)
        for (relayFirst in listOf(true, false)) {
            val bridge = TakuMcpBridge()
            var relay: MagpieWorkerRelay? = null
            try {
                if (relayFirst) {
                    relay = MagpieWorkerRelay.shared()
                    bridge.ensureStarted()
                } else {
                    bridge.ensureStarted()
                    relay = MagpieWorkerRelay.shared()
                }
                val worker = relay!!.issueWorkerToken("worker")
                // 403 is the relay's answer to a known worker on a closed route; no gateway needed.
                val refused = postJson(URL("${MagpieWorkerRelay.BASE_URL}/providers"), "Bearer $worker", JSONObject())
                check(refused.first == 403) { "relayFirst=$relayFirst: relay answered ${refused.first}" }

                val token = bridge.mintToken("thread-1", "turn-1", "dsh")
                val url = URL(bridge.serverDescriptor(token).getString("url"))
                check(url.port == TakuMcpBridge.DEFAULT_PORT)
                val pong = postJson(url, "Bearer $token",
                    JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "ping"))
                check(pong.first == 200) { "relayFirst=$relayFirst: bridge answered ${pong.first}" }
            } finally {
                relay?.stopServer()
                bridge.close()
            }
        }
    }

    private fun testAcpRuntimeWithMcpCallback(runtimeId: String) {
        val personalInputs = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val sessionNumber = java.util.concurrent.atomic.AtomicInteger()
        val isolated = java.util.concurrent.atomic.AtomicBoolean(true)
        val callbackTurns = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val queued = java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>()
        val bridge = TakuMcpBridge(
            listenPort = 0,
            toolDefinitionsProvider = { JSONArray().put(JSONObject().put("name", "device_info")) },
            toolExecutor = { call ->
                callbackTurns.add(call.getString("turnId"))
                JSONObject()
                    .put("success", true)
                    .put("contentItems", JSONArray().put(JSONObject().put("type", "inputText").put("text", "android-17-ok")))
            },
        )
        bridge.ensureStarted()

        val mockServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val inFlight = java.util.concurrent.CountDownLatch(1)
        val serverThread = Thread {
            mockServer.accept().use { client ->
                val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))
                val writer = BufferedWriter(OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8))
                var delayedId: Any? = null
                var checks = 0
                var mcpUrl = ""
                var mcpAuth = ""
                fun send(obj: JSONObject) {
                    writer.write(obj.toString())
                    writer.write("\n")
                    writer.flush()
                }
                var turnNumber = 0
                fun textUpdate(sid: String, text: String) {
                    send(JSONObject().put("jsonrpc", "2.0").put("method", "session/update")
                        .put("params", JSONObject().put("sessionId", sid).put("update", JSONObject()
                            .put("sessionUpdate", "agent_message_chunk")
                            .put("content", JSONObject().put("type", "text").put("text", text)))))
                }
                while (true) {
                    val line = reader.readLine() ?: break
                    val msg = JSONObject(line)
                    val id = msg.opt("id")
                    when (msg.optString("method")) {
                        "initialize" -> send(
                            JSONObject()
                                .put("jsonrpc", "2.0")
                                .put("id", id)
                                .put(
                                    "result",
                                    JSONObject()
                                        .put("protocolVersion", 1)
                                        .put("agentInfo", JSONObject().put("name", "mock-acp").put("version", "0.9.0"))
                                        .put("authMethods", JSONArray().put(JSONObject().put("id", "oauth").put("name", "OAuth")))
                                        .put("_meta", JSONObject().put("steer", true).put("compact", true).put("takuIsolatedDecisions", true)),
                                ),
                        )
                        "session/new" -> {
                            val servers = msg.getJSONObject("params").getJSONArray("mcpServers")
                            if (servers.length() == 0) {
                                val meta = msg.getJSONObject("params").getJSONObject("_meta")
                                check(meta.getBoolean("ephemeral") && !meta.getBoolean("tools") && meta.getString("permissionMode") == "readOnly")
                                val number = sessionNumber.incrementAndGet()
                                val replaying = !isolated.get() && runtimeId == "acp:mock"
                                val session = if (replaying) "decision-2" else "decision-$number"
                                send(JSONObject().put("jsonrpc", "2.0").put("id", id)
                                    .put("result", JSONObject().put("sessionId", session)
                                        .put("_meta", if (isolated.get() || replaying) meta else null)))
                                continue
                            }
                            val srv = servers.getJSONObject(0)
                            mcpUrl = srv.getString("url")
                            mcpAuth = srv.getJSONArray("headers").getJSONObject(0).getString("value")
                            send(JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", JSONObject().put("sessionId", "acp-sess-1")))
                        }
                        "session/prompt" -> {
                            val sid = msg.getJSONObject("params").getString("sessionId")
                            val text = msg.getJSONObject("params").getJSONArray("prompt").getJSONObject(0).getString("text")
                            if (sid.startsWith("decision-")) {
                                check(msg.getJSONObject("params").getJSONArray("prompt").length() == 1)
                                personalInputs.add(text)
                                val value = JSONObject().put("intent","invite_self").put("start","2027-01-02T19:30")
                                    .put("end","2027-01-02T20:30").put("zone","UTC")
                                send(JSONObject().put("jsonrpc","2.0").put("method","session/update")
                                    .put("params", JSONObject().put("sessionId",sid).put("update",JSONObject()
                                        .put("sessionUpdate","agent_message_chunk").put("content", JSONObject()
                                            .put("type","text").put("text",value.toString())))))
                                send(JSONObject().put("id",id).put("result",JSONObject().put("stopReason","end_turn")))
                                continue
                            }
                            if (text == "Dinner on January 2" || text == "Write a sorting algorithm") {
                                send(JSONObject().put("id",id).put("result",JSONObject().put("stopReason","end_turn")
                                    .put("text","ordinary chat response")))
                                continue
                            }
                            if (text == "wait") {
                                delayedId = id
                                inFlight.countDown()
                                continue
                            }
                            if (text in setOf("failed","cancelled","error","max_tokens")) {
                                send(JSONObject().put("id",id).put("result",JSONObject().put("stopReason",text)))
                                continue
                            }
                            fun update(body: JSONObject) = send(JSONObject().put("jsonrpc", "2.0").put("method", "session/update")
                                .put("params", JSONObject().put("sessionId", sid).put("update", body)))
                            fun tool(kind: String, toolCallId: String, status: String) =
                                update(JSONObject().put("sessionUpdate", kind).put("toolCallId", toolCallId).put("title", "device_info").put("status", status))
                            if (text == "late-a") {
                                // Task A starts a tool and settles (cancelled) before the tool reports back.
                                tool("tool_call", "tc-late", "in_progress")
                                send(JSONObject().put("id", id).put("result", JSONObject().put("stopReason", "cancelled")))
                                continue
                            }
                            if (text.startsWith("flood:")) {
                                // Many later tool calls, each with its own id, started and finished in their own turn.
                                val (_, tag, count) = text.split(":")
                                for (i in 0 until count.toInt()) {
                                    tool("tool_call", "fl-$tag-$i", "in_progress")
                                    tool("tool_call_update", "fl-$tag-$i", "completed")
                                }
                                send(JSONObject().put("id", id).put("result", JSONObject().put("stopReason", "end_turn")))
                                continue
                            }
                            if (text.startsWith("receipts:")) {
                                // One JSON array per call: its kind, its input and its answer; every call itself ends well.
                                val calls = JSONArray(text.removePrefix("receipts:"))
                                for (i in 0 until calls.length()) {
                                    val (kind, input, answer) = (0..2).map { calls.getJSONArray(i).getString(it) }
                                    update(JSONObject().put("sessionUpdate", "tool_call").put("toolCallId", "rc-$turnNumber-$i").put("title", "lookup").put("kind", kind)
                                        .put("rawInput", JSONObject().put("query", input)).put("status", "in_progress"))
                                    update(JSONObject().put("sessionUpdate", "tool_call_update").put("toolCallId", "rc-$turnNumber-$i").put("status", "completed")
                                        .put("content", JSONArray().put(JSONObject().put("type", "content").put("content", JSONObject().put("type", "text").put("text", answer)))))
                                }
                                turnNumber++
                                send(JSONObject().put("id", id).put("result", JSONObject().put("stopReason", "end_turn")))
                                continue
                            }
                            if (text == "late-b") {
                                // Task B, same session: A's tool update and permission request arrive first, with no turn id.
                                tool("tool_call_update", "tc-late", "completed")
                                val opts = JSONArray().put(JSONObject().put("kind", "allow_once").put("optionId", "once"))
                                send(JSONObject().put("method", "session/request_permission").put("id", 901).put("params", JSONObject()
                                    .put("sessionId", sid).put("toolCall", JSONObject().put("toolCallId", "tc-late")).put("options", opts)))
                                val late = JSONObject(reader.readLine()).getJSONObject("result").getJSONObject("outcome")
                                tool("tool_call", "tc-b", "in_progress")
                                send(JSONObject().put("method", "session/request_permission").put("id", 902).put("params", JSONObject()
                                    .put("sessionId", sid).put("toolCall", JSONObject().put("toolCallId", "tc-b")).put("options", opts)))
                                val own = JSONObject(reader.readLine()).getJSONObject("result").getJSONObject("outcome")
                                tool("tool_call_update", "tc-b", "completed")
                                send(JSONObject().put("id", id).put("result", JSONObject().put("stopReason", "end_turn")
                                    .put("text", late.getString("outcome") + "/" + own.optString("optionId", own.getString("outcome")))))
                                continue
                            }
                            if (text.startsWith("mode-")) {
                                val opts = JSONArray().put(JSONObject().put("kind","allow_always").put("optionId","persist"))
                                    .put(JSONObject().put("kind","allow_once").put("optionId","once"))
                                send(JSONObject().put("method","session/request_permission").put("id",900)
                                    .put("params",JSONObject().put("sessionId",sid).put("options",opts)))
                                val outcome = JSONObject(reader.readLine()).getJSONObject("result").getJSONObject("outcome")
                                send(JSONObject().put("id",id).put("result",JSONObject().put("stopReason","end_turn")
                                    .put("text",outcome.optString("optionId","denied"))))
                                continue
                            }
                            // Emit reasoning chunk
                            send(
                                JSONObject().put("jsonrpc", "2.0").put("method", "session/update").put(
                                    "params",
                                    JSONObject().put("sessionId", sid).put(
                                        "update",
                                        JSONObject().put("sessionUpdate", "agent_thought_chunk").put("content", JSONObject().put("type", "text").put("text", "Checking phone...")),
                                    ),
                                ),
                            )
                            textUpdate(sid, "Checking.")
                            // Emit tool call & invoke TakuMcpBridge over HTTP. Tool call ids are unique within the session.
                            val callId = "tc-check-${++checks}"
                            send(
                                JSONObject().put("jsonrpc", "2.0").put("method", "session/update").put(
                                    "params",
                                    JSONObject().put("sessionId", sid).put(
                                        "update",
                                        JSONObject().put("sessionUpdate", "tool_call").put("toolCallId", callId).put("title", "device_info").put("status", "in_progress"),
                                    ),
                                ),
                            )
                            val mcpResp = postJson(
                                URL(mcpUrl),
                                mcpAuth,
                                JSONObject().put("jsonrpc", "2.0").put("id", 77).put("method", "tools/call")
                                    .put("params", JSONObject().put("name", "device_info").put("arguments", JSONObject())),
                            )
                            val toolText = JSONObject(mcpResp.second).getJSONObject("result").getJSONArray("content").getJSONObject(0).getString("text")
                            send(
                                JSONObject().put("jsonrpc", "2.0").put("method", "session/update").put(
                                    "params",
                                    JSONObject().put("sessionId", sid).put(
                                        "update",
                                        JSONObject().put("sessionUpdate", "tool_call_update").put("toolCallId", callId).put("status", "completed"),
                                    ),
                                ),
                            )
                            // Stream two answer chunks
                            send(
                                JSONObject().put("jsonrpc", "2.0").put("method", "session/update").put(
                                    "params",
                                    JSONObject().put("sessionId", sid).put(
                                        "update",
                                        JSONObject().put("sessionUpdate", "agent_message_chunk").put("content", JSONObject().put("type", "text").put("text", "Phone says: ")),
                                    ),
                                ),
                            )
                            send(
                                JSONObject().put("jsonrpc", "2.0").put("method", "session/update").put(
                                    "params",
                                    JSONObject().put("sessionId", sid).put(
                                        "update",
                                        JSONObject().put("sessionUpdate", "agent_message_chunk").put("content", JSONObject().put("type", "text").put("text", toolText)),
                                    ),
                                ),
                            )
                            send(JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", JSONObject().put("stopReason", "end_turn")))
                        }
                        "session/cancel" -> {
                            textUpdate("acp-sess-1", "late text")
                            send(JSONObject().put("id", delayedId).put("result", JSONObject()
                                .put("stopReason", "end_turn").put("text", "late reply")))
                        }
                        "session/steer" -> send(JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", JSONObject().put("accepted", true)))
                        "authenticate" -> send(JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", JSONObject().put("authenticated", true)))
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val events = Collections.synchronizedList(ArrayList<JSONObject>())
        val profile = RuntimeProfile(
            id = runtimeId,
            name = "Mock ACP",
            transport = RuntimeProfile.TRANSPORT_ACP_TCP,
            endpoint = "127.0.0.1:${mockServer.localPort}",
        )
        var approvals = 0
        val runtime = AcpAgentRuntime(profile, "bridge-tok", RuntimeEvents { events.add(it) },
            serviceControls = { queued.poll()?.invoke() },
            permissionHandler = { _, _, _, _ -> java.util.concurrent.CompletableFuture.completedFuture(++approvals == 1) })
        try {
            runtime.initialize()
            check(runtime.isReady)
            check(runtime.runtimeVersion == "0.9.0")
            check(runtime.capabilities.steerInFlight)
            check(runtime.capabilities.compaction)

            val event = JSONObject().put("observedAt","2027-01-02T10:00:00Z").put("zone","UTC")
                .put("message","Dinner today from 19:30 to 20:30?").toString()
            val schema = MemoryGen.spec("invitation")
            val start = MemoryGen.threadRequest(schema)
            check(start.getBoolean("ephemeral") && start.getString("sandbox") == "read-only"
                && start.getJSONArray("dynamicTools").length()==0)
            check("invite_start" in schema.getJSONObject("schema").toString())
            val point = JSONObject().put("intent","invite_start").put("start","2027-01-02T19:30")
                .put("zone","UTC").put("end","")
            check(InvitationDecision.selection(point.toString()).getString("end") == "")
            check(runCatching { InvitationDecision.selection(point.put("end","2027-01-02T20:00").toString()) }.isFailure)
            check(!runtime.decisionSessionVerified)
            repeat(2) { runtime.verifyDecisionIsolation("/tmp") }
            check(runtime.decisionSessionVerified && sessionNumber.get() == 1 && personalInputs.isEmpty())
            println("PASS ACP setup verified a disposable empty session without prompt or quota claim")
            val seen = mutableSetOf<String>()
            fun decide() {
                val before = events.size
                val answer = runtime.invitation("/tmp") { event }
                val result = InvitationDecision.selection(answer.getString("final"))
                check(result.getString("intent")=="invite_self" && result.getString("start")=="2027-01-02T19:30")
                val wire = personalInputs.remove()
                val codex = MemoryGen.turnRequest("temporary",schema,event)
                check(codex.getJSONObject("sandboxPolicy").getString("type")=="readOnly")
                check(codex.getJSONArray("input").length()==1)
                val data = codex.getJSONArray("input").getJSONObject(0).getString("text")
                check(wire.substringAfter("Notification data follows.\n")==data && data==event)
                check(wire.startsWith(start.getString("baseInstructions")))
                check(events.size==before && callbackTurns.isEmpty() && approvals==0)
                seen.add(wire)
            }
            decide()
            var saved = ""
            val first = RuntimeManager.attach(runtime, bridge, "thread-acp", "first", saved) { saved = it }
            val sessionId = first.session
            val text = ComposerInput.text("Check device")
            check(runtime.runPrompt("thread-acp", sessionId, "first", AcpPrompt(text, text, emptyList()), "full").outcome == TurnOutcome.DONE)
            // This TCP peer cannot restore a session. Each prompt must retire its
            // tool lease without closing the only connection that holds the chat.
            check(!runtime.canLoad)
            RuntimeManager.releaseAttachment(runtime, bridge, first.binding)
            check(runtime.isReady)
            check(callbackTurns.remove() == "first")
            decide()
            check(seen.size==1 && sessionNumber.get()==3)
            println("Personal decisions: separate ACP sessions, same wire evidence before/after a chat, no MCP or chat events, Codex read-only request parity")
            check(runCatching {
                RuntimeManager.attach(runtime, bridge, "cold", "turn", saved) { error("must not replace history") }
            }.exceptionOrNull()?.message == "SESSION_LOAD_UNSUPPORTED")
            val next = RuntimeManager.attach(runtime, bridge, "thread-acp", "turn-acp", saved) { error("duplicate session") }
            check(next === first)
            val turnToken = next.binding
            check(sessionId == "acp-sess-1")

            fun run(text: String, mode: String = "full"): RuntimeReply {
                val input = ComposerInput.text(text)
                return runtime.runPrompt("thread-acp", sessionId, "turn-acp", AcpPrompt(input, input, emptyList()), mode)
            }
            for (history in listOf("Dinner on January 2","Write a sorting algorithm")) {
                check(run(history).outcome == TurnOutcome.DONE)
                decide()
            }
            check(seen.size == 1 && sessionNumber.get() == 5)
            check(RuntimeManager.decisionDirectory("claude", true).path ==
                "/data/user/0/org.taku.acphost/no_backup/claude/work/personal-decisions")
            val withdrawn = runCatching {
                runtime.invitation("/tmp") { throw java.util.concurrent.CancellationException("withdrawn") }
            }
            check(withdrawn.exceptionOrNull() is java.util.concurrent.CancellationException && personalInputs.isEmpty())
            isolated.set(false)
            var claims = 0
            repeat(2) {
                val denied = runCatching { runtime.invitation("/tmp") { claims++; event } }
                check(denied.exceptionOrNull()?.message == "DECISION_ISOLATION_UNSUPPORTED")
            }
            check(!runtime.decisionSessionVerified && claims == 0 && sessionNumber.get() == 7 && personalInputs.isEmpty())
            val refusal = if (runtimeId == "acp:mock") "reused session" else "missing isolation confirmation"
            println("PASS ACP withdrawal before write, rejected $refusal before claim, hosted decision path")
            println("Same decision with no history, related history, and unrelated history")
            val reply = run("Check device")
            check(reply.outcome == TurnOutcome.DONE && reply.text == "Checking.\n\nPhone says: android-17-ok") { "unexpected reply: $reply" }

            check(callbackTurns.remove() == "turn-acp")
            // Each tool event, as (method, turnId).
            fun toolEvents(toolCallId: String) = events.filter { it.getJSONObject("params").optJSONObject("item")?.optString("id") == toolCallId }
                .map { it.getString("method") to it.getJSONObject("params").getString("turnId") }
            fun lifecycle(turnId: String) = listOf("item/started" to turnId, "item/completed" to turnId)
            // Both normal prompts keep their own tool call: started and completed under their own turn.
            check(toolEvents("tc-check-1") == lifecycle("first")) { "first prompt's tool: ${toolEvents("tc-check-1")}" }
            check(toolEvents("tc-check-2") == lifecycle("turn-acp")) { "second prompt's tool: ${toolEvents("tc-check-2")}" }
            val methods = events.map { it.getString("method") }
            check("turn/started" in methods)
            check("item/reasoning/summaryTextDelta" in methods)
            check("item/agentMessage/delta" in methods)
            check("item/completed" in methods)
            check("turn/completed" in methods)
            val toolIds = mutableSetOf<String>()
            for (turn in listOf("first", "turn-acp")) {
                val tools = events.filter {
                    val params = it.getJSONObject("params")
                    params.optString("turnId") == turn && params.optJSONObject("item")?.optString("type") == "dynamicToolCall"
                }
                check(tools.map { it.getString("method") } == listOf("item/started", "item/completed"))
                val items = tools.map { it.getJSONObject("params").getJSONObject("item") }
                check(items.map { it.getString("status") } == listOf("inProgress", "completed"))
                check(items.all { it.getString("tool") == "device_info" })
                check(toolIds.add(items.map { it.getString("id") }.distinct().single()))
            }

            for (reason in listOf("cancelled","failed","error","max_tokens")) {
                val result = run(reason)
                check(result.outcome.task == if (reason == "cancelled") "cancelled" else "failed")
                check(events.last().getJSONObject("params").getJSONObject("turn").getString("status") == result.outcome.event)
            }
            // Cancel task A, start task B in the same session: A's late tool update and permission request stay out of B.
            val lateA = ComposerInput.text("late-a")
            check(runtime.runPrompt("thread-acp", sessionId, "turn-a", AcpPrompt(lateA, lateA, emptyList()), "full").outcome == TurnOutcome.STOPPED)
            // Well over 1,024 later tool calls settle in between: A's ownership of its tool call does not age out.
            for (tag in 1..3) {
                val flood = ComposerInput.text("flood:$tag:400")
                check(runtime.runPrompt("thread-acp", sessionId, "turn-flood-$tag", AcpPrompt(flood, flood, emptyList()), "full").outcome == TurnOutcome.DONE)
            }
            for (tag in 1..3) for (i in listOf(0, 399)) {
                check(toolEvents("fl-$tag-$i") == lifecycle("turn-flood-$tag")) { "flood tool: ${toolEvents("fl-$tag-$i")}" }
            }
            // An event turn reads the runtime's own tools as it reads the phone's: by what they answer, per target.
            val down = """{"status":"unavailable"}"""
            for ((calls, end) in listOf(
                listOf(listOf("other", "a", down)) to "failed",
                listOf(listOf("other", "a", down), listOf("other", "b", "{}")) to "failed",
                listOf(listOf("other", "a", down), listOf("other", "a", "{}")) to "completed",
                listOf(listOf("other", "a", """{"successful":false,"error":"Please sign in again"}""")) to "needs_user",
                // What a file says is not how reading it went.
                listOf(listOf("read", "a", down)) to "completed",
            )) {
                val request = JSONObject().put("id", "86").put("eventWake", JSONObject())
                val receipts = ComposerInput.text("receipts:" + JSONArray(calls.map { JSONArray(it) }))
                EventTurn.bind(request, "thread-acp", "turn-receipts")
                check(runtime.runPrompt("thread-acp", sessionId, "turn-receipts", AcpPrompt(receipts, receipts, emptyList()), "readOnly").outcome == TurnOutcome.DONE)
                val verdict = EventTurn.settle(request, "completed", "")
                EventTurn.end()
                check(verdict.state() == end) { "$calls ends ${verdict.state()}, not $end" }
            }
            val lateB = ComposerInput.text("late-b")
            val replyB = runtime.runPrompt("thread-acp", sessionId, "turn-b", AcpPrompt(lateB, lateB, emptyList()), "full")
            check(replyB.text == "cancelled/once") { "A's permission request is refused, B's own is answered: ${replyB.text}" }
            // Every runtime closes A's open tool with a terminal interruption at cancellation; the late
            // update itself is never attributed to A or B.
            val expectedA = lifecycle("turn-a")
            check(toolEvents("tc-late") == expectedA) { "late update attributed: ${toolEvents("tc-late")}" }
            check(toolEvents("tc-b") == lifecycle("turn-b")) { "B's tool: ${toolEvents("tc-b")}" }
            check(run("mode-full").text == "once")
            check(run("mode-read","readOnly").text == "denied")
            check(run("mode-ask","ask").text == "once")
            check(run("mode-ask","ask").text == "denied" && approvals == 2)
            val waiting = java.util.concurrent.CompletableFuture.supplyAsync {
                RuntimeManager.usingRuntime(profile.id) { run("wait") }
            }
            check(inFlight.await(3, java.util.concurrent.TimeUnit.SECONDS))
            val serviced = java.util.concurrent.CountDownLatch(2)
            val base = Files.createTempDirectory("acp-controls").toFile()
            try {
                val registry = RuntimeRegistry(base, File(base, "empty"))
                val id = java.util.UUID.randomUUID().toString()
                registry.saveThreadMeta(id, profile.id, sessionId)
                queued.add { check(registry.savedAcpThreads() == listOf(id)); serviced.countDown() }
                queued.add { check(registry.threadRemoteSessionId(id) == sessionId); serviced.countDown() }
                check(serviced.await(3, java.util.concurrent.TimeUnit.SECONDS) && !waiting.isDone)
                for (action in listOf("remove", "configure", "accountClear")) {
                    val input = JSONObject().put("action", action).put("id", profile.id)
                    check(runCatching { RuntimeManager.control(input) }.exceptionOrNull()?.message == "TASKS_RUNNING")
                }
            } finally { base.deleteRecursively() }
            check(runCatching { runtime.cancel("thread-acp", sessionId, "old-turn") }.isFailure)
            val extra = ComposerInput.text("extra instruction")
            check(runCatching { runtime.steer("thread-acp", sessionId, "old-turn", extra) }.isFailure)
            check(runtime.steer("thread-acp", sessionId, "turn-acp", extra).optBoolean("accepted"))
            if (runtimeId == "opencode") {
                val directory = Files.createTempDirectory("acp-late-cancel").toFile()
                try {
                    val active = RuntimeManager.ActiveAcpTurn(directory, runtimeId, "thread-acp", sessionId, "turn-acp")
                    active.bind(JSONObject().put("id", directory.name), "1")
                    File(directory, "cancel").createNewFile()
                    queued.add { active.pollCancellation { thread, turn -> runtime.cancel(thread, sessionId, turn) } }
                    waiting.get(3, java.util.concurrent.TimeUnit.SECONDS)
                } finally { directory.deleteRecursively() }
            } else runtime.cancel("thread-acp", sessionId, "turn-acp")
            val stopped = waiting.get(3, java.util.concurrent.TimeUnit.SECONDS)
            check(stopped.outcome == TurnOutcome.STOPPED && stopped.text.isEmpty())
            check(events.none { "late text" in it.toString() })
            check(runtime.authMethods().length() == 1)
            val authRes = runtime.authenticate("oauth")
            check(authRes.optBoolean("authenticated"))
            bridge.revokeToken(turnToken)
        } finally {
            runtime.close()
            mockServer.close()
            bridge.close()
            serverThread.join(1000)
        }
    }

    // Reject the first handshake but stay alive until the broker closes the transport.
    private fun stdioPeer() {
        val pid = File(System.getenv("HOME"), "peer.pid")
        val reject = !pid.exists()
        pid.writeText(ProcessHandle.current().pid().toString())
        var promptId = 0
        var action = ""
        for (line in System.`in`.bufferedReader().lineSequence()) {
            val msg = JSONObject(line)
            when (msg.optString("method")) {
                "initialize" -> {
                    check(!msg.getJSONObject("params").has("_meta"))
                    val reply = JSONObject().put("id", msg.getInt("id"))
                    if (reject) reply.put("error", JSONObject().put("message", "INIT_REJECTED"))
                    else reply.put("result", JSONObject())
                    println(reply)
                }
                "session/prompt" -> {
                    promptId = msg.getInt("id")
                    action = msg.getJSONObject("params").getJSONArray("prompt").getJSONObject(0).getString("text")
                    if (action == "permission") {
                        val params = JSONObject().put("sessionId", "sid")
                            .put("toolCall", JSONObject().put("toolCallId", "tc-$promptId").put("title", "Local action"))
                            .put("options", JSONArray().put(JSONObject().put("kind", "allow_once").put("optionId", "once")))
                        println(JSONObject().put("id", 900).put("method", "session/request_permission").put("params", params))
                    }
                    if (action == "disconnect") return
                }
                "" -> {
                    val outcome = msg.getJSONObject("result").getJSONObject("outcome").getString("outcome")
                    println(JSONObject().put("id", promptId).put("result", JSONObject()
                        .put("stopReason", "end_turn").put("text", outcome)))
                }
                "session/cancel" -> when (action) {
                    "drop-stop" -> return
                    "ignore-stop" -> Unit
                    else -> println(JSONObject().put("id", promptId).put("result", JSONObject().put("stopReason", "cancelled")))
                }
            }
        }
    }

    private fun testDecisionStartup() {
        val root = Files.createTempDirectory("acp-cold-probe").toFile()
        val registry = RuntimeRegistry(root, File(root, "secrets"))
        val starts = java.util.concurrent.atomic.AtomicInteger()
        val connections = AcpConnections(registry, { profile ->
            starts.incrementAndGet()
            AcpAgentRuntime(profile, "", RuntimeEvents { error("Unexpected chat event") })
        }) { it.verifyDecisionIsolation(root.absolutePath) }
        val id = "acp:cold"
        try {
            ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 3000
                val config = RuntimeProfile(id, "Cold", RuntimeProfile.TRANSPORT_ACP_TCP,
                    endpoint = "127.0.0.1:" + server.localPort).toJson()
                val profile = registry.configure(config, null)
                registry.setActive(id)
                for (stale in listOf(true, false)) {
                    val revision = registry.decisionRevision()
                    fun route(probe: Boolean) = connections.decisionState(profile, revision, probe)
                    check(route(false) == "model_unavailable")
                    check(CompletableFuture.supplyAsync { route(true) }.get(2, TimeUnit.SECONDS) == "pending")
                    server.accept().use { peer ->
                        peer.soTimeout = 3000
                        val reader = peer.getInputStream().bufferedReader()
                        val writer = peer.getOutputStream().bufferedWriter()
                        fun reply(request: JSONObject, result: JSONObject) {
                            writer.write(JSONObject().put("jsonrpc", "2.0").put("id", request.get("id"))
                                .put("result", result).toString())
                            writer.newLine()
                            writer.flush()
                        }
                        val init = JSONObject(reader.readLine())
                        check(init.getString("method") == "initialize")
                        // Withhold the handshake. A second probe must reuse this connection and
                        // another runtime must still be able to take the real manager monitor.
                        CompletableFuture.runAsync {
                            check(route(true) == "pending" && route(false) == "pending")
                            RuntimeManager.usingRuntime("acp:other") { check(RuntimeManager.isBusy()) }
                            if (stale) registry.configure(config, null) // same id and profile, new revision
                        }.get(2, TimeUnit.SECONDS)
                        reply(init, JSONObject().put("protocolVersion", 1)
                            .put("_meta", JSONObject().put("takuIsolatedDecisions", true)))
                        if (stale) {
                            check(reader.readLine() == null && connections[id] == null)
                            check(route(false) == "runtime_changed")
                        } else {
                            val empty = JSONObject(reader.readLine())
                            check(empty.getString("method") == "session/new" && route(false) == "pending")
                            val params = empty.getJSONObject("params")
                            check(params.getJSONArray("mcpServers").length() == 0)
                            val worker = CompletableFuture.supplyAsync {
                                connections.decisionState(profile, revision, probe = true, wait = true)
                            }
                            reply(empty, JSONObject().put("sessionId", "probe").put("_meta", params.getJSONObject("_meta")))
                            check(worker.get(2, TimeUnit.SECONDS) == "ready" && route(false) == "ready")
                            check(connections.acquire(profile) === connections[id])
                        }
                    }
                }
                check(starts.get() == 2)
            }
            println("PASS cold ACP probe returns pending, shares startup, allows controls and discards stale handshake")
        } finally {
            connections.remove(id)
            root.deleteRecursively()
        }
    }

    private fun testHandshakeCleanup() {
        val home = Files.createTempDirectory("acp-handshake").toFile()
        val profile = RuntimeProfile("acp:opencode", "OpenCode", RuntimeProfile.TRANSPORT_ACP_STDIO,
            command = File(System.getProperty("java.home"), "bin/java").path,
            args = listOf("-cp", System.getProperty("java.class.path"), MultiRuntimeHostTest::class.java.name, "--stdio-peer"))
        val controls = ConcurrentLinkedQueue<() -> Unit>()
        val events = CopyOnWriteArrayList<JSONObject>()
        var cards = 0
        val runtime = AcpAgentRuntime(profile, "legacy-bridge-fixture", RuntimeEvents { events.add(it) }, runtimeHome = home,
            serviceControls = { controls.poll()?.invoke() },
            permissionHandler = { _, _, _, _ -> cards++; CompletableFuture.completedFuture(true) })
        fun childAlive() = ProcessHandle.of(File(home, "peer.pid").readText().toLong()).orElse(null)?.isAlive == true
        try {
            val failure = runCatching { runtime.initialize() }.exceptionOrNull()
            check(failure?.message == "INIT_REJECTED" && !runtime.isReady)
            check(!childAlive()) { "ACP child survived failed handshake" }
            runtime.initialize()
            check(runtime.isReady && childAlive())
            fun prompt(action: String, mode: String = "ask"): CompletableFuture<RuntimeReply> {
                val input = ComposerInput.text(action)
                return CompletableFuture.supplyAsync {
                    runtime.runPrompt("thread", "sid", action, AcpPrompt(input, input, emptyList()), mode)
                }
            }
            // The local launcher has no native actions. Only the phone bridge can authorize tools.
            for (mode in listOf("readOnly", "ask", "full")) {
                check(prompt("permission", mode).get(3, TimeUnit.SECONDS).text == "cancelled") { "unexpected grant in $mode" }
            }
            check(cards == 0)
            for (action in listOf("wait", "drop-stop", "ignore-stop")) {
                if (!runtime.isReady) runtime.initialize()
                events.clear()
                controls.add { runtime.cancel("thread", "sid", action) }
                val result = prompt(action).get(9, TimeUnit.SECONDS)
                check(result.outcome == TurnOutcome.STOPPED)
                val end = events.single { it.getString("method") == "turn/completed" }
                check(end.getJSONObject("params").getJSONObject("turn").getString("status") == "interrupted")
                if (action != "wait") check(!runtime.isReady && !childAlive())
            }
            runtime.initialize()
            check(runCatching { prompt("disconnect").get(3, TimeUnit.SECONDS) }.exceptionOrNull()?.cause is java.io.IOException)
            check(events.last().getJSONObject("params").getJSONObject("turn").getString("status") == "failed")
            runtime.close()
            check(!childAlive()) { "ACP child survived close after retry" }
        } finally {
            runtime.close()
            home.deleteRecursively()
        }
    }

    private fun testOpenCodeThreadSwitch() {
        // A bundled launch retires the entire attachment, even on the same thread.
        val local = RuntimeProfile("acp:opencode", "OpenCode", RuntimeProfile.TRANSPORT_ACP_STDIO,
            command = "/data/local/agentos/bin/opencode", args = listOf("acp"), useMagpie = true)
        val bundled = AcpAgentRuntime(local, "", RuntimeEvents { })
        TakuMcpBridge(listenPort = 0).use { bridge ->
            val binding = bridge.mintToken("a", "turn", local.id)
            bundled.attached["a"] = AcpAgentRuntime.Attachment("session-a", binding)
            RuntimeManager.releaseAttachment(bundled, bridge, binding)
            check(bundled.attached.isEmpty())
        }

        // Exercise the new transport and session/load protocol with a loopback peer.
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 3000
            val profile = RuntimeProfile("acp:opencode", "OpenCode", RuntimeProfile.TRANSPORT_ACP_TCP,
                endpoint = "127.0.0.1:${server.localPort}", useMagpie = true)
            val bridge = TakuMcpBridge()
            try {
                bridge.ensureStarted()
                val saved = mutableMapOf<String, String>()
                val retired = mutableSetOf<String>()
                val ping = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "ping")
                for ((index, thread) in listOf("a", "b", "a", "a").withIndex()) {
                    val runtime = AcpAgentRuntime(profile, "", RuntimeEvents { })
                    try {
                        val init = CompletableFuture.runAsync { runtime.initialize() }
                        server.accept().use { socket ->
                            socket.soTimeout = 3000
                            val reader = socket.getInputStream().bufferedReader()
                            val writer = socket.getOutputStream().bufferedWriter()
                            fun reply(request: JSONObject, result: JSONObject) {
                                writer.write(JSONObject().put("id", request.getInt("id")).put("result", result).toString())
                                writer.newLine()
                                writer.flush()
                            }
                            val handshake = JSONObject(reader.readLine())
                            check(handshake.getString("method") == "initialize")
                            reply(handshake, JSONObject().put("agentCapabilities", JSONObject().put("loadSession", true)))
                            init.get(3, TimeUnit.SECONDS)
                            val existing = saved[thread].orEmpty()
                            val attached = CompletableFuture.supplyAsync {
                                RuntimeManager.attach(runtime, bridge, thread, "turn-$index", existing) {
                                    check(existing.isEmpty())
                                    saved[thread] = it
                                }
                            }
                            val request = JSONObject(reader.readLine())
                            val params = request.getJSONObject("params")
                            if (index < 2) {
                                check(request.getString("method") == "session/new")
                                reply(request, JSONObject().put("sessionId", "session-$thread"))
                            } else {
                                check(request.getString("method") == "session/load")
                                check(params.getString("sessionId") == saved.getValue("a"))
                                reply(request, JSONObject())
                            }
                            val session = attached.get(3, TimeUnit.SECONDS)
                            val serverInfo = params.getJSONArray("mcpServers").getJSONObject(0)
                            val auth = serverInfo.getJSONArray("headers").getJSONObject(0).getString("value")
                            check(auth == "Bearer ${session.binding}" && session.session == "session-$thread")
                            val url = URL(serverInfo.getString("url"))
                            for (old in retired) check(postJson(url, old, ping).first == 401)
                            check(postJson(url, auth, ping).first == 200)
                            RuntimeManager.releaseAttachment(runtime, bridge, session.binding)
                            runtime.close() // simulate a disconnected transport before the next turn
                            check(!runtime.isReady && reader.readLine() == null)
                            check(retired.add(auth))
                            for (old in retired) check(postJson(url, old, ping).first == 401)
                        }
                    } finally {
                        runtime.close()
                    }
                }
                check(saved == mapOf("a" to "session-a", "b" to "session-b"))
            } finally {
                bridge.close()
            }
        }
    }

    // Advance the broker's clock between control polls. No real network outage or minute-long wait.
    private fun testFirstProgress(id: String, magpie: Boolean) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 3000
            val profile = RuntimeProfile(id, "Mock ACP", RuntimeProfile.TRANSPORT_ACP_TCP,
                endpoint = "127.0.0.1:${server.localPort}", useMagpie = magpie)
            val controls = ConcurrentLinkedQueue<() -> Unit>()
            val approval = CompletableFuture<Boolean>()
            val events = CopyOnWriteArrayList<JSONObject>()
            var clock = 0L // Only accessed on the prompt thread.
            val runtime = AcpAgentRuntime(profile, "", RuntimeEvents { events.add(it) },
                serviceControls = { controls.poll()?.invoke() }, promptClockNanos = { clock },
                permissionHandler = { _, _, _, _ -> approval })
            try {
                val init = CompletableFuture.runAsync { runtime.initialize() }
                server.accept().use { socket ->
                    socket.soTimeout = 3000
                    val reader = socket.getInputStream().bufferedReader()
                    val writer = socket.getOutputStream().bufferedWriter()
                    fun read() = JSONObject(reader.readLine())
                    fun send(msg: JSONObject) {
                        writer.write(msg.toString() + "\n")
                        writer.flush()
                    }
                    fun reply(request: JSONObject) = send(JSONObject().put("id", request.getInt("id"))
                        .put("result", JSONObject().put("stopReason", "end_turn")))
                    reply(read())
                    init.get(3, TimeUnit.SECONDS)
                    val guarded = RuntimeRegistry.isOpenCode(id) && magpie
                    // Stop must close an open tool for every runtime, not only OpenCode.
                    val cases = if (guarded) listOf("text", "thought", "tool", "approve", "cancel", "silent") else listOf("cancel", "silent")
                    for (case in cases) {
                        val input = ComposerInput.text(case)
                        val result = CompletableFuture.supplyAsync {
                            runtime.runPrompt("thread", "sid", case, AcpPrompt(input, input, emptyList()), "ask")
                        }
                        val request = read()
                        val params = JSONObject().put("sessionId", "sid")
                        when (case) {
                            "approve" -> send(JSONObject().put("id", 80).put("method", "session/request_permission")
                                .put("params", params.put("options", JSONArray().put(JSONObject()
                                    .put("kind", "allow_once").put("optionId", "once")))))
                            "cancel" -> {
                                val pending = JSONObject().put("sessionUpdate", "tool_call").put("toolCallId", "waiting")
                                    .put("title", "request_apps")
                                send(JSONObject().put("method", "session/update").put("params", params.put("update", pending)))
                                send(JSONObject().put("id", 78).put("method", "test/barrier"))
                                check(read().getInt("id") == 78)
                                runtime.cancel("thread", "sid", case)
                                check(read().getString("method") == "session/cancel")
                            }
                            else -> {
                                val update = when (case) {
                                    "text" -> JSONObject().put("sessionUpdate", "agent_message_chunk").put("text", "Hello")
                                    "thought" -> JSONObject().put("sessionUpdate", "agent_thought_chunk").put("text", "Thinking")
                                    "tool" -> JSONObject().put("sessionUpdate", "tool_call").put("toolCallId", "tool1")
                                    else -> JSONObject().put("sessionUpdate", "agent_message_chunk").put("text", "")
                                }
                                send(JSONObject().put("method", "session/update").put("params", params.put("update", update)))
                            }
                        }
                        if (case == "tool") {
                            val tool = JSONObject().put("sessionUpdate", "tool_call_update")
                                .put("toolCallId", "tool1").put("status", "completed")
                            repeat(2) {
                                send(JSONObject().put("method", "session/update").put("params", params.put("update", tool)))
                            }
                            val late = JSONObject().put("sessionId", "sid").put("toolCall", tool)
                                .put("options", JSONArray().put(JSONObject().put("kind", "allow_once").put("optionId", "once")))
                            send(JSONObject().put("id", 79).put("method", "session/request_permission").put("params", late))
                            check(read().getJSONObject("result").getJSONObject("outcome").getString("outcome") == "cancelled")
                            check(events.count { it.getString("method") == "item/completed" &&
                                it.getJSONObject("params").getJSONObject("item").getString("id") == "tool1" } == 1)
                        }
                        // A reply to this unsupported request proves the reader processed all preceding frames.
                        send(JSONObject().put("id", 81).put("method", "test/barrier"))
                        check(read().getInt("id") == 81)
                        val polled = CompletableFuture<Unit>()
                        controls.add { clock += TimeUnit.SECONDS.toNanos(60) }
                        controls.add { polled.complete(Unit) }
                        if (guarded && case == "silent") {
                            val error = runCatching { result.get(3, TimeUnit.SECONDS) }.exceptionOrNull()
                            check(error?.cause?.cause is TimeoutException && !runtime.isReady)
                            check(events.last().getJSONObject("params").getJSONObject("turn").getString("status") == "failed")
                            break
                        }
                        polled.get(3, TimeUnit.SECONDS)
                        check(!result.isDone)
                        if (case == "approve") {
                            approval.complete(true)
                            check(read().getJSONObject("result").getJSONObject("outcome").getString("optionId") == "once")
                        }
                        reply(request)
                        val outcome = result.get(3, TimeUnit.SECONDS).outcome
                        check(outcome == if (case == "cancel") TurnOutcome.STOPPED else TurnOutcome.DONE)
                        if (case == "cancel") {
                            val stopped = events.filter { it.getString("method") == "item/completed" }
                                .map { it.getJSONObject("params").getJSONObject("item") }.single { it.getString("id") == "waiting" }
                            check(stopped.getString("tool") == "request_apps" && stopped.getString("status") == "interrupted")
                            check(events.last().getString("method") == "turn/completed")
                        }
                    }
                }
            } finally {
                runtime.close()
            }
        }
    }

    private fun postJson(url: URL, auth: String?, body: JSONObject): Pair<Int, String> {
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Accept", "application/json, text/event-stream")
        if (auth != null) conn.setRequestProperty("Authorization", auth)
        conn.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
        conn.disconnect()
        return code to text
    }
}

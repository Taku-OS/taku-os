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
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONArray
import org.json.JSONObject

/**
 * Host JVM end-to-end verification of [RuntimeRegistry], [TakuMcpBridge], and [AcpAgentRuntime]
 * against a live loopback mock ACP JSON-RPC 2.0 server.
 */
object MultiRuntimeHostTest {
    @JvmStatic
    fun main(args: Array<String>) {
        if ("--mock-only" !in args) testRuntimeRegistry()
        testSelectionSurvivesMissingDownload()
        testMissingRuntimeEndsTaskWithItsCode()
        testRuntimeDownloads()
        testPromptAndRegistry()
        testMcpBridgeAuthAndTools()
        testMcpBridgeAndMagpieRelayShareBroker()
        testAcpRuntimeWithMcpCallback()
        println("MultiRuntimeHostTest passed: prompt, history, permissions, control, outcomes, MCP / ACP loopback")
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
        pins.writeText(listOf("node", "modules.tar.gz", "claude").joinToString("\n") {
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

    private fun testRuntimeDownloads() {
        val root = Files.createTempDirectory("runtime-downloads").toFile()
        try {
            val pins = File(root, "pins")
            val cache = File(root, "cache")
            val names = listOf("node", "modules.tar.gz", "claude")
            writePins(pins, names.associateWith { it })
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
            check(marker.isFile && cache.listFiles()!!.isEmpty())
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
            val names = listOf("node", "modules.tar.gz", "claude")
            writePins(pins, names.associateWith { it })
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
            check(restarted.savedAcpThreads() == listOf(id))
            check(restarted.threadRemoteSessionId(id) == "remote")
            File(base, "thread-availability").mkdirs()
            File(base, "thread-availability/$id.json").writeText(JSONObject().put("threadId", id).put("state", "archived").toString())
            check(restarted.savedAcpThreads().isEmpty())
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
                check(AcpPrompt.permissionMode(request.put("permissionMode",mode).put("permission","auto")) == mode)
            }
            check(runCatching { AcpPrompt.permissionMode(request.put("permissionMode","bad")) }.isFailure)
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
            listenPort = 0,
            toolDefinitionsProvider = {
                JSONArray().put(
                    JSONObject()
                        .put("name", "device_info")
                        .put("description", "Read device model")
                        .put("inputSchema", JSONObject().put("type", "object").put("properties", JSONObject())),
                )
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
            val url = URL("http://127.0.0.1:${bridge.port}/mcp")
            val token = bridge.mintToken("thread-1", "turn-1", "acp:test")

            // 1. Missing token -> 401
            val unauth = postJson(url, null, JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/list"))
            check(unauth.first == 401) { "expected 401 without token, got ${unauth.first}" }

            // 2. Wrong token -> 401
            val wrong = postJson(url, "Bearer wrong", JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "tools/list"))
            check(wrong.first == 401) { "expected 401 with wrong token, got ${wrong.first}" }

            // 3. Valid token -> tools/list
            val listed = postJson(url, "Bearer $token", JSONObject().put("jsonrpc", "2.0").put("id", 2).put("method", "tools/list"))
            check(listed.first == 200) { "expected 200, got ${listed.first}" }
            val tools = JSONObject(listed.second).getJSONObject("result").getJSONArray("tools")
            check(tools.length() == 1 && tools.getJSONObject(0).getString("name") == "device_info")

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

    private fun testAcpRuntimeWithMcpCallback() {
        val callbackTurns = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val queued = java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>()
        val bridge = TakuMcpBridge(
            listenPort = 0,
            toolDefinitionsProvider = { JSONArray() },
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
                                        .put("_meta", JSONObject().put("steer", true).put("compact", true)),
                                ),
                        )
                        "session/new" -> {
                            val servers = msg.getJSONObject("params").getJSONArray("mcpServers")
                            val srv = servers.getJSONObject(0)
                            mcpUrl = srv.getString("url")
                            mcpAuth = srv.getJSONArray("headers").getJSONObject(0).getString("value")
                            send(JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", JSONObject().put("sessionId", "acp-sess-1")))
                        }
                        "session/prompt" -> {
                            val sid = msg.getJSONObject("params").getString("sessionId")
                            val text = msg.getJSONObject("params").getJSONArray("prompt").getJSONObject(0).getString("text")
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
                                        JSONObject().put("sessionUpdate", "tool_call_update").put("toolCallId", callId).put("title", "device_info").put("status", "completed"),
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
                        "session/cancel" -> send(JSONObject().put("id",delayedId)
                            .put("result",JSONObject().put("stopReason","cancelled")))
                        "session/steer" -> send(JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", JSONObject().put("accepted", true)))
                        "authenticate" -> send(JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", JSONObject().put("authenticated", true)))
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val events = Collections.synchronizedList(ArrayList<JSONObject>())
        val profile = RuntimeProfile(
            id = "acp:mock",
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

            var saved = ""
            val first = RuntimeManager.attach(runtime, bridge, "thread-acp", "first", saved) { saved = it }
            val sessionId = first.session
            val text = ComposerInput.text("Check device")
            check(runtime.runPrompt("thread-acp", sessionId, "first", AcpPrompt(text, text, emptyList()), "full").outcome == TurnOutcome.DONE)
            bridge.revokeToken(first.binding)
            check(callbackTurns.remove() == "first")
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
            val reply = run("Check device")
            check(reply.outcome == TurnOutcome.DONE && reply.text == "Phone says: android-17-ok") { "unexpected reply: $reply" }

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
            val lateB = ComposerInput.text("late-b")
            val replyB = runtime.runPrompt("thread-acp", sessionId, "turn-b", AcpPrompt(lateB, lateB, emptyList()), "full")
            check(replyB.text == "cancelled/once") { "A's permission request is refused, B's own is answered: ${replyB.text}" }
            check(toolEvents("tc-late") == listOf("item/started" to "turn-a")) { "late update attributed: ${toolEvents("tc-late")}" }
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
            runtime.cancel("thread-acp",sessionId,"turn-acp")
            check(waiting.get(3, java.util.concurrent.TimeUnit.SECONDS).outcome == TurnOutcome.STOPPED)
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

    private fun postJson(url: URL, auth: String?, body: JSONObject): Pair<Int, String> {
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        if (auth != null) conn.setRequestProperty("Authorization", auth)
        conn.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
        conn.disconnect()
        return code to text
    }
}

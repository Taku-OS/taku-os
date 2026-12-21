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
        testRuntimeDownloads()
        testPromptAndRegistry()
        testMcpBridgeAuthAndTools()
        testAcpRuntimeWithMcpCallback()
        println("MultiRuntimeHostTest passed: prompt, history, permissions, control, outcomes, MCP / ACP loopback")
    }

    private fun testRuntimeDownloads() {
        val root = Files.createTempDirectory("runtime-downloads").toFile()
        try {
            val pins = File(root, "pins")
            val cache = File(root, "cache")
            val names = listOf("node", "modules.tar.gz", "claude")
            fun hash(s: String) = java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
                .joinToString("") { "%02x".format(it) }
            pins.writeText(names.joinToString("\n") {
                val url = if (it == "claude") "https://downloads.claude.ai/fixture/claude"
                    else "https://nightly.taku.ai/runtimes/sha256/${hash(it)}/$it"
                "$it ${hash(it)} ${it.length} $url"
            })
            val requests = CopyOnWriteArrayList<String>()
            val started = java.util.concurrent.CountDownLatch(1)
            val resume = java.util.concurrent.CountDownLatch(1)
            var mode = "pause"
            fun downloads() = org.taku.acphost.RuntimeDownloads(pins, cache) { url ->
                val name = url.path.substringAfterLast('/')
                object : HttpURLConnection(url) {
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                    private fun start() = getRequestProperty("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
                    override fun getResponseCode(): Int {
                        check(!instanceFollowRedirects)
                        requests += "$name:${start()}"
                        return when (mode) {
                            "redirect" -> 302
                            "full" -> 200
                            else -> if (start() == 0) 200 else 206
                        }
                    }
                    override fun getHeaderField(key: String) = if (mode == "badRange") "bytes 0-1/3"
                        else "bytes ${start()}-${name.length - 1}/${name.length}"
                    override fun getInputStream(): java.io.InputStream {
                        if (mode == "pause") {
                            started.countDown()
                            check(resume.await(3, java.util.concurrent.TimeUnit.SECONDS))
                        }
                        return when (mode) {
                            "corrupt" -> "X".repeat(name.length)
                            "short" -> name.take(2)
                            "full" -> name
                            else -> name.drop(start())
                        }.byteInputStream()
                    }
                }
            }
            var manager = downloads()
            fun expect(state: String, id: String = "dsh") {
                val deadline = System.nanoTime() + 5_000_000_000
                while (manager.status(id).getBoolean("busy") && System.nanoTime() < deadline) Thread.sleep(10)
                val status = manager.status(id)
                check(status.getString("state") == state) { status }
            }
            fun install(test: String, state: String, id: String = "dsh") {
                mode = test
                manager.change(id, "install")
                expect(state, id)
            }
            expect("available")
            check(runCatching { manager.change("codex", "install") }.isFailure)
            manager.change("dsh", "install")
            check(started.await(3, java.util.concurrent.TimeUnit.SECONDS))
            check(runCatching { manager.change("claude", "install") }.exceptionOrNull()?.message == "RUNTIME_DOWNLOAD_BUSY")
            manager.change("dsh", "cancelInstall")
            resume.countDown()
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
            install("full", "installed")
            check(requests.takeLast(2).first() == "node:2")
            pins.writeText(pins.readText().replace("nightly.taku.ai", "bad.invalid"))
            manager = downloads()
            expect("unavailable")
            check(!manager.installed("dsh"))
            println("RuntimeDownloads passed: pause, resume, retry, pins, shared assets, uninstall")
        } finally {
            root.deleteRecursively()
        }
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
                            // Emit tool call & invoke TakuMcpBridge over HTTP
                            send(
                                JSONObject().put("jsonrpc", "2.0").put("method", "session/update").put(
                                    "params",
                                    JSONObject().put("sessionId", sid).put(
                                        "update",
                                        JSONObject().put("sessionUpdate", "tool_call").put("toolCallId", "tc-1").put("title", "device_info").put("status", "in_progress"),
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
                                        JSONObject().put("sessionUpdate", "tool_call_update").put("toolCallId", "tc-1").put("title", "device_info").put("status", "completed"),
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

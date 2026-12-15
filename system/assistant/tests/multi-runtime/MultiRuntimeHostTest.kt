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
        testRuntimeRegistry()
        testMcpBridgeAuthAndTools()
        testAcpRuntimeWithMcpCallback()
        println("MultiRuntimeHostTest: ALL 3 SUITES PASSED")
    }

    private fun testRuntimeRegistry() {
        val root = Files.createTempDirectory("taku-rt-root").toFile()
        val secrets = Files.createTempDirectory("taku-rt-secrets").toFile()
        try {
            val registry = RuntimeRegistry(root, secrets)
            check(registry.activeRuntimeId() == RuntimeRegistry.CODEX_ID) { "default must be codex" }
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
        val bridge = TakuMcpBridge(
            listenPort = 0,
            toolDefinitionsProvider = { JSONArray() },
            toolExecutor = { call ->
                JSONObject()
                    .put("success", true)
                    .put("contentItems", JSONArray().put(JSONObject().put("type", "inputText").put("text", "android-17-ok")))
            },
        )
        bridge.ensureStarted()

        val mockServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            mockServer.accept().use { client ->
                val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))
                val writer = BufferedWriter(OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8))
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
        val runtime = AcpAgentRuntime(profile, "bridge-tok", RuntimeEvents { events.add(it) })
        try {
            runtime.initialize()
            check(runtime.isReady)
            check(runtime.runtimeVersion == "0.9.0")
            check(runtime.capabilities.steerInFlight)
            check(runtime.capabilities.compaction)

            val turnToken = bridge.mintToken("thread-acp", "turn-acp", "acp:mock")
            val sessionId = runtime.createSession("thread-acp", "/tmp", bridge.serverDescriptor(turnToken))
            check(sessionId == "acp-sess-1")

            val reply = runtime.runPrompt("thread-acp", sessionId, "turn-acp", "Check device", "never")
            check(reply == "Phone says: android-17-ok") { "unexpected reply: $reply" }

            val methods = events.map { it.getString("method") }
            check("turn/started" in methods)
            check("item/reasoning/summaryTextDelta" in methods)
            check("item/agentMessage/delta" in methods)
            check("item/completed" in methods)
            check("turn/completed" in methods)

            val steerRes = runtime.steer("thread-acp", sessionId, "extra instruction")
            check(steerRes.optBoolean("accepted"))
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

package org.agentos.lab

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Per-turn authenticated loopback MCP server exposing Taku's [PhoneNativeTools] to any
 * ACP-compatible runtime (`claude`, `dsh`, custom ACP bridges).
 *
 * Each live session gets an independent random binding. Only a running turn has a
 * lease, scoped to its thread, turn and runtime. No binding is saved to disk.
 *
 * The broker keeps this listener and [MagpieWorkerRelay] open at the same time, so each
 * needs its own port. `taku-netguard` opens this one to the on-demand TakuAcpHost UID.
 */
internal class TakuMcpBridge(
    private val listenPort: Int = DEFAULT_PORT,
    private val toolDefinitionsProvider: () -> JSONArray = { PhoneNativeTools.definitions() },
    private val toolExecutor: (JSONObject) -> JSONObject = { call -> NativeBridge.acpTool(call) },
) : AutoCloseable {

    data class TurnLease(
        val threadId: String,
        val turnId: String,
        val runtimeId: String,
        val createdAt: Long = System.currentTimeMillis(),
    ) {
        val toolsListed = CountDownLatch(1)
        val isOpenCode get() = RuntimeRegistry.isOpenCode(runtimeId)
        // The catalog this turn discovered, built once per lease (outside equals/hashCode).
        @Volatile internal var catalog: List<JSONObject>? = null
        @Volatile internal var byName: Map<String, JSONObject>? = null
    }

    private val random = SecureRandom()
    private val leases = ConcurrentHashMap<String, TurnLease>()
    private val workers: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "taku-mcp-worker").apply { isDaemon = true }
    }
    @Volatile private var socket: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var closed = false

    val port: Int
        get() = socket?.localPort ?: listenPort

    @Synchronized
    @Throws(IOException::class)
    fun ensureStarted() {
        if (closed) throw IOException("MCP_BRIDGE_CLOSED")
        if (socket != null && socket?.isClosed == false) return
        val server = ServerSocket(listenPort, 32, InetAddress.getByName("127.0.0.1"))
        socket = server
        acceptThread = Thread({ acceptLoop(server) }, "taku-mcp-accept").apply {
            isDaemon = true
            start()
        }
    }

    fun mintToken(threadId: String, turnId: String, runtimeId: String): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        val token = bytes.joinToString("") { "%02x".format(it) }
        leases[token] = TurnLease(threadId, turnId, runtimeId)
        return token
    }

    // ACP fixes the HTTP descriptor at session creation. Between prompts it
    // authorizes nothing. Each activation installs a fresh, immutable turn lease.
    fun activate(binding: String, threadId: String, turnId: String, runtimeId: String) {
        if (leases.putIfAbsent(binding, TurnLease(threadId, turnId, runtimeId)) != null)
            throw IOException("THREAD_BUSY")
    }

    fun revokeToken(token: String?) {
        if (!token.isNullOrEmpty()) leases.remove(token)?.toolsListed?.countDown()
    }

    // agy can acknowledge session/new before it has initialized its HTTP tools.
    // Never send a prompt based solely on the capability advertised at handshake.
    fun awaitTools(token: String, timeoutMs: Long = 12_000): Boolean {
        val lease = leases[token] ?: return false
        return lease.toolsListed.await(timeoutMs, TimeUnit.MILLISECONDS) &&
            leases[token] === lease && !lease.byName.isNullOrEmpty()
    }

    private fun isActive(lease: TurnLease) = leases.values.any { it === lease }

    /** ACP `mcpServers` entry for `session/new` / `session/load`. */
    fun serverDescriptor(token: String): JSONObject = JSONObject()
        .put("name", "taku-phone")
        .put("type", "http")
        .put("url", "http://127.0.0.1:$port/mcp")
        .put(
            "headers",
            JSONArray().put(
                JSONObject()
                    .put("name", "Authorization")
                    .put("value", "Bearer $token"),
            ),
        )

    private fun authenticate(authHeader: String?): TurnLease? {
        if (authHeader == null || !authHeader.startsWith("Bearer ")) return null
        val supplied = authHeader.substring(7).trim().toByteArray(StandardCharsets.UTF_8)
        if (supplied.isEmpty()) return null
        for ((token, lease) in leases.entries) {
            if (MessageDigest.isEqual(supplied, token.toByteArray(StandardCharsets.UTF_8))) {
                return lease
            }
        }
        return null
    }

    private fun acceptLoop(server: ServerSocket) {
        while (!closed && !server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: IOException) {
                break
            }
            try {
                workers.execute {
                    try {
                        handleClient(client)
                    } catch (_: IOException) {
                        // A client may reset an SSE probe or cancel during a write.
                        // On Android an uncaught worker exception kills the whole broker.
                    }
                }
            } catch (_: RejectedExecutionException) {
                // close() raced with accept().
                runCatching { client.close() }
                break
            }
        }
    }

    private fun handleClient(client: Socket) {
        client.use { s ->
            s.soTimeout = 30_000
            val input = BufferedInputStream(s.getInputStream())
            val output = s.getOutputStream()
            val req = readHttpRequest(input) ?: return
            val lease = authenticate(req.headers["authorization"])
            if (lease == null) {
                writeHttp(output, 401, "Unauthorized", JSONObject().put("error", "UNAUTHORIZED").toString())
                return
            }
            if (req.method != "POST") {
                writeHttp(output, 405, "Method Not Allowed", JSONObject().put("error", "METHOD_NOT_ALLOWED").toString())
                return
            }
            val payload = try {
                JSONObject(req.body)
            } catch (_: Exception) {
                writeHttp(output, 400, "Bad Request", jsonRpcError(JSONObject.NULL, -32700, "Parse error").toString())
                return
            }
            val id = payload.opt("id")
            val method = payload.optString("method")
            val params = payload.optJSONObject("params") ?: JSONObject()

            if (method == "notifications/initialized" || id == null || id == JSONObject.NULL) {
                writeHttp(output, 202, "Accepted", "")
                return
            }
            val response = try {
                when (method) {
                    "initialize" -> jsonRpcResult(
                        id,
                        JSONObject()
                            .put("protocolVersion", negotiatedVersion(params.optString("protocolVersion")))
                            .put("capabilities", JSONObject().put("tools", JSONObject()))
                            .put(
                                "serverInfo",
                                JSONObject().put("name", "taku-phone-mcp").put("version", "1.0.0"),
                            ),
                    )
                    "ping" -> jsonRpcResult(id, JSONObject())
                    "tools/list" -> jsonRpcResult(id, JSONObject().put("tools", mcpTools(lease)))
                    "tools/call" -> jsonRpcResult(id, invokeTool(lease, params))
                    else -> jsonRpcError(id, -32601, "Method not found: $method")
                }
            } catch (failure: Exception) {
                jsonRpcError(id, -32000, failure.message ?: "Tool execution failed")
            }
            // A native operation can outlive its OpenCode turn, e.g. while awaiting approval.
            // Do not return a late result (or its error details) on the retired connection.
            val reply = if ((lease.isOpenCode || lease.runtimeId == "agy") && !isActive(lease))
                jsonRpcError(id, -32000, "TURN_CHANGED") else response
            writeHttp(output, 200, "OK", reply.toString())
            if (method == "tools/list" && reply.has("result")) lease.toolsListed.countDown()
        }
    }

    /** Built once per turn lease: tools/list and every tools/call check against the same catalog. */
    private fun catalog(lease: TurnLease): Map<String, JSONObject> {
        lease.byName?.let { return it }
        val tools = buildTools(lease)
        val list = (0 until tools.length()).map { tools.getJSONObject(it) }
        lease.catalog = list
        // Like the old linear lookup, the first definition of a name wins.
        return list.asReversed().associateBy { it.getString("name") }.also { lease.byName = it }
    }

    private fun mcpTools(lease: TurnLease): JSONArray {
        catalog(lease)
        return JSONArray(lease.catalog)
    }

    private fun buildTools(lease: TurnLease): JSONArray {
        val out = JSONArray()
        // Codex groups definitions by namespace. MCP expects the individual names;
        // NativeBridge.acpTool supplies the taku_phone namespace at dispatch.
        fun append(definitions: JSONArray) {
            for (i in 0 until definitions.length()) {
                val tool = definitions.optJSONObject(i) ?: continue
                if (tool.optString("type") == "namespace") {
                    if (tool.optString("name") == "taku_phone") tool.optJSONArray("tools")?.let { append(it) }
                    continue
                }
                val name = tool.optString("name")
                if (name.isBlank() || (lease.isOpenCode && name !in OPENCODE_TOOLS)) continue
                val schema = tool.optJSONObject("inputSchema")
                    ?: tool.optJSONObject("parameters")
                    ?: JSONObject().put("type", "object").put("properties", JSONObject())
                out.put(
                    JSONObject()
                        .put("name", name)
                        .put("description", tool.optString("description"))
                        .put("inputSchema", schema),
                )
            }
        }
        append(toolDefinitionsProvider())
        return out
    }

    private fun invokeTool(lease: TurnLease, params: JSONObject): JSONObject {
        val name = params.optString("name")
        // Enforce discovery on dispatch too. A client can send calls directly.
        val tool = catalog(lease)[name] ?: throw IOException("INVALID_TOOL_NAME")
        val arguments = params.optJSONObject("arguments") ?: JSONObject()
        if (lease.isOpenCode) {
            // A malformed or misspelled filter must not turn into an unfiltered apps query.
            if (params.has("arguments") && params.opt("arguments") !is JSONObject)
                throw IOException("INVALID_TOOL_ARGUMENTS")
            val schema = tool.getJSONObject("inputSchema")
            val properties = schema.optJSONObject("properties")
            if (!schema.optBoolean("additionalProperties", true) &&
                arguments.keys().asSequence().any { properties?.has(it) != true })
                throw IOException("INVALID_TOOL_ARGUMENTS")
        }
        val call = JSONObject()
            .put("threadId", lease.threadId)
            .put("turnId", lease.turnId)
            .put("tool", name)
            .put("arguments", arguments)
        if (!isActive(lease)) throw IOException("TURN_CHANGED")
        val raw = toolExecutor(call)
        val content = JSONArray()
        val items = raw.optJSONArray("contentItems")
        if (items != null) {
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                when (item.optString("type")) {
                    "inputText" -> content.put(JSONObject().put("type", "text").put("text", item.optString("text")))
                    "inputImage" -> {
                        val imageUrl = item.optString("imageUrl")
                        val prefix = "data:"
                        val sep = imageUrl.indexOf(";base64,")
                        if (imageUrl.startsWith(prefix) && sep > prefix.length) {
                            content.put(
                                JSONObject()
                                    .put("type", "image")
                                    .put("mimeType", imageUrl.substring(prefix.length, sep))
                                    .put("data", imageUrl.substring(sep + 8)),
                            )
                        }
                    }
                }
            }
        }
        if (content.length() == 0) {
            content.put(JSONObject().put("type", "text").put("text", raw.toString()))
        }
        val isError = !raw.optBoolean("success", true)
        return JSONObject().put("content", content).put("isError", isError)
    }

    private data class HttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private fun readHttpRequest(input: BufferedInputStream): HttpRequest? {
        val headerBuf = ByteArrayOutputStream()
        var state = 0
        while (headerBuf.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b == -1) return null
            headerBuf.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> 4
                else -> 0
            }
            if (state == 4) break
        }
        if (state != 4) return null
        val lines = headerBuf.toString("UTF-8").split("\r\n")
        if (lines.isEmpty()) return null
        val requestLine = lines[0].split(" ")
        if (requestLine.size < 2) return null
        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
        }
        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        if (contentLength < 0 || contentLength > MAX_BODY_BYTES) return null
        val bodyBytes = ByteArray(contentLength)
        var offset = 0
        while (offset < contentLength) {
            val count = input.read(bodyBytes, offset, contentLength - offset)
            if (count == -1) return null
            offset += count
        }
        return HttpRequest(requestLine[0], requestLine[1], headers, String(bodyBytes, StandardCharsets.UTF_8))
    }

    private fun writeHttp(output: OutputStream, status: Int, reason: String, body: String) {
        val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(head.toByteArray(StandardCharsets.UTF_8))
        if (bodyBytes.isNotEmpty()) output.write(bodyBytes)
        output.flush()
    }

    private fun jsonRpcResult(id: Any, result: JSONObject): JSONObject =
        JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result)

    private fun jsonRpcError(id: Any, code: Int, message: String): JSONObject =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("error", JSONObject().put("code", code).put("message", message))

    @Synchronized
    override fun close() {
        closed = true
        val remaining = leases.values.toList()
        leases.clear()
        remaining.forEach { it.toolsListed.countDown() }
        runCatching { socket?.close() }
        socket = null
        workers.shutdownNow()
    }

    companion object {
        const val DEFAULT_PORT = 3429

        private fun negotiatedVersion(requested: String): String = when (requested) {
            "2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25" -> requested
            else -> "2025-11-25"
        }

        // Mirror the phone-local OpenCode launcher. No gestures, shell, or outbound actions.
        private val OPENCODE_TOOLS = setOf("apps", "request_apps", "device_info", "release_apps")
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_BODY_BYTES = 4 * 1024 * 1024
    }
}

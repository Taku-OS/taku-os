// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

/** A chat server on loopback that answers every request with [reply] and keeps what it was sent. */
private class ChatServer(val reply: (String) -> String) : AutoCloseable {
  val socket = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
  val heads = CopyOnWriteArrayList<String>()
  val address get() = "http://127.0.0.1:${socket.localPort}/v1"
  init { Thread { runCatching { while(true) socket.accept().use { client ->
    val input = client.getInputStream().bufferedReader()
    val head = generateSequence(input::readLine).takeWhile(String::isNotEmpty).joinToString("\n")
    val length = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
    repeat(length) { input.read() }
    heads += head
    client.getOutputStream().write(reply(head).toByteArray()); client.getOutputStream().flush()
  } } }.apply { isDaemon = true }.start() }
  override fun close() = socket.close()
}
private fun http(code: Int, body: String, extra: String = "") = "HTTP/1.1 $code X\r\n${extra}Content-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body"
private fun code(action: () -> Unit): String? = runCatching(action).exceptionOrNull()?.let { (it as? AudioFailure)?.code ?: if(it is IOException) "IO" else it.toString() }
private val QUESTION get() = JSONObject().put("model", "m").put("messages", JSONArray())
private fun read(server: ChatServer, request: JSONObject = QUESTION): String = StringBuilder().also { text ->
  LocalEndpoint(server.address, "m").model().ask(request).use { it.read { part -> text.append(part.optString("content")) } } }.toString()

fun main() {
  val models = http(200, """{"data":[{"id":"m"}]}""")
  ChatServer { if("GET /v1/models " in it) models else http(200, "data: {\"choices\":[{\"delta\":{\"content\":\"Hel\"}}]}\n\n: ping\ndata: {\"choices\":[{\"delta\":{\"content\":\"lo\"}}]}\n\ndata: [DONE]\n\n") }.use { server ->
    LocalEndpoint(server.address, "m").model().check()
    check(code { LocalEndpoint(server.address, "other").model().check() } == "PROVIDER_REJECTED") { "a model the server does not have" }
    check(read(server) == "Hello")
    check(server.heads.last().startsWith("POST /v1/chat/completions "))
    check(server.heads.none { Regex("(?i)authorization|cookie|api-key|chatgpt|bearer").containsMatchIn(it) }) { "no login of anybody goes there" }
    LocalEndpoint(server.address + "/chat/completions", "m").model().check()
    // The name is near when it is typed and leads elsewhere when it is resolved.
    check(code { LocalEndpoint("http://localhost:${server.socket.localPort}/v1", "m") { listOf(InetAddress.getByName("93.184.216.34")) }.model().check() } == "IO")
    val before = server.heads.size
    LocalEndpoint("http://localhost:${server.socket.localPort}/v1", "m") { listOf(InetAddress.getByName("93.184.216.34"), InetAddress.getLoopbackAddress()) }.model().check()
    check(server.heads.size == before + 1) { "only the near address is used" }
    for(metadata in listOf("100.100.100.200", "fd00:ec2::254")) check(runCatching { LocalEndpoint("https://box.lan/v1", "m") { listOf(InetAddress.getByName(metadata)) }.model().check() }.exceptionOrNull() is java.net.UnknownHostException) { "a name that leads to $metadata" }
    check(code { LocalEndpoint("http://localhost:${server.socket.localPort}/v1", "m") { listOf(InetAddress.getByName("192.168.1.9")) }.model().check() } == "IO") { "plain HTTP never leaves the phone" }
  }
  ChatServer { models }.use { target ->
    ChatServer { http(302, "", "Location: ${target.address}/models\r\n") }.use { server ->
      check(code { LocalEndpoint(server.address, "m").model().check() } == "PROVIDER_REJECTED" && target.heads.isEmpty()) { "a redirect is refused, not followed" }
    }
  }
  ChatServer { if("GET /v1/models " in it) models else http(200, "data: [DONE]\n\n") }.use { server ->
    var reads = 0
    val model = LocalEndpoint(server.address, "m", { reads++; "server-key" }).model()
    model.check(); model.ask(QUESTION).use { it.read { } }
    check(server.heads.size == 2 && server.heads.all { Regex("(?im)^authorization: Bearer server-key$").containsMatchIn(it) } && reads == 1) { "the saved key, read once for the connection" }
    check(code { LocalEndpoint(server.address, "m", { throw AudioFailure("PROVIDER_NOT_CONFIGURED", "unreadable") }).model().check() } == "PROVIDER_NOT_CONFIGURED")
  }
  // Its key was replaced or its address changed: what is under way is cancelled, and nothing is asked any more.
  val silent = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
  LocalEndpoint("http://127.0.0.1:${silent.localPort}/v1", "m", { "old-key" }).model().let { model ->
    val ended = java.util.concurrent.LinkedBlockingQueue<String>()
    Thread { ended += code { model.ask(QUESTION).use { it.read { } } } ?: "answered" }.start()
    val asked = silent.accept()
    check(asked.getInputStream().bufferedReader().readLine().startsWith("POST ")) { "a request under way" }
    model.close()
    check(ended.poll(5, java.util.concurrent.TimeUnit.SECONDS) == "IO") { "cancelled at once" }
    silent.soTimeout = 300
    check(code { model.check() } == "IO" && code { model.ask(QUESTION).use { it.read { } } } == "IO")
    check(runCatching { silent.accept() }.exceptionOrNull() is java.net.SocketTimeoutException) { "asked again with a key that was withdrawn" }
  }
  silent.close()
  for((status, expected) in listOf(401 to "PROVIDER_AUTH_FAILED", 429 to "PROVIDER_RATE_LIMITED", 404 to "PROVIDER_REJECTED", 503 to "IO"))
    ChatServer { http(status, "no") }.use { check(code { read(it) } == expected) { "$status" } }
  ChatServer { http(500, """{"error":{"message":"tools param requires --jinja flag"}}""") }.use { server ->
    check(runCatching { read(server, QUESTION.put("tools", JSONArray())) }.exceptionOrNull() is LocalToolsRefused)
    check(code { read(server) } == "IO")
  }
  ChatServer { http(200, "data: {\"choices\":[]}\n") }.use { check(code { read(it) } == "IO") { "an answer that breaks off is not an answer" } }
  ChatServer { http(200, "data: " + "x".repeat(300_000)) }.use { check(code { read(it) } == "IO") { "a line without an end is not kept" } }
  val gone = ChatServer { "" }.also { it.close() }
  check(code { LocalEndpoint(gone.address, "m").model().check() } == "IO")

  for((address, near) in listOf("10.1.2.3" to true, "192.168.1.9" to true, "172.16.0.1" to true, "127.0.0.1" to true, "fd00::1" to true, "fd12:ec2::254" to true, "::1" to true,
    "100.64.0.1" to false, "100.100.100.200" to false, "100.127.255.254" to false, "::ffff:100.100.100.200" to false,
    "fd00:ec2::254" to false, "fd00:ec2:0:0::0254" to false, "fd00:ec2::23" to false, "fd20:ce::254" to false, "fd00:c1::a9fe:a9fe" to false, "fd00:42::42" to false,
    "8.8.8.8" to false, "172.32.0.1" to false, "100.128.0.1" to false, "2001:4860:4860::8888" to false,
    "169.254.1.1" to false, "169.254.169.254" to false, "fe80::1" to false, "224.0.0.251" to false, "ff02::fb" to false, "0.0.0.0" to false, "::" to false)) check(LocalEndpoint.near(InetAddress.getByName(address)) == near) { address }
  for(bad in listOf("", "box", "ftp://10.0.0.1/", "http://user:pw@10.0.0.1/", "http://10.0.0.1/?key=x",
    "https://user:pw@10.0.0.1/", "http://10.0.0.1/v1", "http://box.lan/v1", "http://[::1]/v1",
    "https://100.100.100.200/v1", "https://100.64.0.1/v1", "https://169.254.169.254/v1", "https://8.8.8.8/v1", "wss://[fd00:ec2::254]/v1", "https://[fd00:0ec2:0::0254]/v1")) check(code { LocalEndpoint(bad, "m") } == "PROVIDER_NOT_CONFIGURED") { bad }
  check(code { LocalEndpoint("https://10.0.0.1/v1", "") } == "PROVIDER_NOT_CONFIGURED")
  LocalEndpoint("wss://box.lan/v1/realtime", "my model").let { endpoint ->
    val request = endpoint.realtimeRequest().request()
    check(endpoint.isRealtime && request.url.isHttps && request.url.queryParameter("model") == "my model" && request.headers.size == 0) { "TLS, the model and nothing else" }
  }
  check(LocalEndpoint("wss://box.lan/v1/realtime", "m", { "server-key" }).realtimeRequest().request().header("Authorization") == "Bearer server-key")
  check(!LocalEndpoint("https://10.0.0.1/v1", "m").isRealtime && !LocalEndpoint("http://localhost/v1", "m").isRealtime)
  println("PASS LocalEndpointTest: own-network addresses only and no cloud metadata, over TLS unless on the phone itself, checked again when resolved, no redirect, a key only when one is saved, bounded answers, nothing after its end, error classes")
  kotlin.system.exitProcess(0)
}

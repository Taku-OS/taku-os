// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Answers one WebSocket upgrade on localhost, after [delayMs], with the RFC 6455 accept key. */
private fun server(delayMs: Long = 30L): ServerSocket = ServerSocket(0).also { server ->
  Thread {
    runCatching {
      while(true) {
        val socket = server.accept()
        Thread {
          runCatching {
            val reader = socket.getInputStream().bufferedReader()
            var key = ""
            while(true) { val line = reader.readLine() ?: break; if(line.isEmpty()) break
              if(line.lowercase().startsWith("sec-websocket-key:")) key = line.substringAfter(':').trim() }
            Thread.sleep(delayMs)
            val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
              .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
            socket.getOutputStream().write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
              "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray())
            socket.getOutputStream().flush()
            Thread.sleep(2000); socket.close()
          }
        }.apply { isDaemon = true }.start()
      }
    }
  }.apply { isDaemon = true }.start()
}

private fun open(client: okhttp3.OkHttpClient, url: String, tracker: ConnectTimingTracker?): Boolean {
  val done = CountDownLatch(1); var ok = false
  val request = Request.Builder().url(url).apply { if(tracker != null) tag(ConnectTimingTracker::class.java, tracker) }.build()
  client.newWebSocket(request, object : WebSocketListener() {
    override fun onOpen(webSocket: WebSocket, response: Response) { ok = true; webSocket.cancel(); done.countDown() }
    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { done.countDown() }
  })
  check(done.await(10, TimeUnit.SECONDS)) { "websocket did not finish" }
  return ok
}

/**
 * Regression against the real OkHttp 4.12 jar: a WebSocket call drops the client's EventListener, so
 * the connect stages must come from the interceptor / Dns / SocketFactory hooks in LiveConnectHttp.
 */
fun main() {
  val server = server(delayMs = 40)
  val client = LiveConnectHttp.sharedClient()
  val url = "ws://localhost:${server.localPort}/live"
  val first = ConnectTimingTracker().apply { mark("start") }
  check(open(client, url, first)) { "upgrade failed" }
  val fresh = first.snapshot()
  check(fresh["dnsMs"] != null && fresh["tcpMs"] != null && fresh["connectionReused"] == false) { "new connection stages: $fresh" }
  check((fresh["wsUpgradeMs"] as Long) >= 40L) { "upgrade includes the server's response time: $fresh" }
  check(fresh["tlsMs"] == null) { "plain ws has no TLS stage: $fresh" }
  println("PASS real OkHttp 4.12 WebSocket: DNS, TCP and upgrade timed through LiveConnectHttp hooks (EventListener is NONE there)")

  // Another call with its own tracker never writes into the first one; an untagged call marks nothing.
  val second = ConnectTimingTracker().apply { mark("start") }
  check(open(client, url, second) && open(client, url, null))
  check(first.snapshot() == fresh) { "an earlier tracker changed: ${first.snapshot()}" }
  check(second.snapshot()["wsUpgradeMs"] != null)
  println("PASS per-call isolation: each request tag owns its marks; untagged calls are untouched")

  // A refused connection records the failure point; stages not reached stay null.
  val closed = ServerSocket(0).also { it.close() }
  val failed = ConnectTimingTracker().apply { mark("start") }
  check(!open(client, "ws://localhost:${closed.localPort}/live", failed))
  val f = failed.snapshot()
  check(f["tcpMs"] != null && f["wsUpgradeMs"] == null && f["totalEngineMs"] != null) { "failed: $f" }
  println("PASS LiveConnectHttpTest: refused connect keeps the TCP attempt and leaves later stages null")

  // A redirected upgrade is never followed (the credential header stays with the named endpoint), and a
  // failure reads at most 4 KB of the response body.
  check(!client.followRedirects && !client.followSslRedirects) { "redirects must be off" }
  val target = ServerSocket(0)
  val hits = java.util.concurrent.atomic.AtomicInteger()
  Thread { runCatching { while(true) { target.accept().close(); hits.incrementAndGet() } } }.apply { isDaemon = true }.start()
  val body = "x".repeat(64 * 1024)
  val redirect = ServerSocket(0)
  Thread {
    runCatching {
      while(true) {
        val socket = redirect.accept()
        val reader = socket.getInputStream().bufferedReader()
        while(true) { val line = reader.readLine() ?: break; if(line.isEmpty()) break }
        socket.getOutputStream().write(("HTTP/1.1 302 Found\r\nLocation: http://localhost:${target.localPort}/live\r\n" +
          "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body").toByteArray())
        socket.getOutputStream().flush(); socket.close()
      }
    }
  }.apply { isDaemon = true }.start()
  val done = CountDownLatch(1); var status = 0; var peeked: String? = null
  client.newWebSocket(Request.Builder().url("ws://localhost:${redirect.localPort}/live").header("Authorization", "Bearer secret").build(),
    object : WebSocketListener() {
      override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.cancel(); done.countDown() }
      override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        status = response?.code ?: 0; peeked = LiveConnectHttp.failureBody(response); done.countDown()
      }
    })
  check(done.await(10, TimeUnit.SECONDS))
  Thread.sleep(200)
  check(status == 302 && hits.get() == 0) { "redirect followed: status=$status hits=${hits.get()}" }
  check(peeked != null && peeked!!.length.toLong() == LiveConnectHttp.FAILURE_BODY_BYTES) { "body read is bounded: ${peeked?.length}" }
  check(LiveConnectHttp.failureBody(null) == null)
  println("PASS LiveConnectHttpTest: redirects are not followed and a failed upgrade reads at most 4 KB of its body")
  client.dispatcher.executorService.shutdown()
}

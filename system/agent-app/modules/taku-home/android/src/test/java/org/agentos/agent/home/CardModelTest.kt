package org.agentos.agent.home

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.agentos.agent.home.cards.OpenRouterCardModel
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A real client against raw HTTP on this machine: what a failed call leaves in modelCalls. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CardModelTest {
  private fun failed(status: String, type: String, body: String, streamed: Boolean): JSONObject = ServerSocket(0,1,InetAddress.getLoopbackAddress()).use { socket ->
    thread(isDaemon = true) {
      runCatching {
        socket.accept().use { client ->
          val input = client.getInputStream().buffered()
          val head = StringBuilder()
          while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
          input.readNBytes(head.lines().first { it.startsWith("content-length",true) }.substringAfter(':').trim().toInt())
          client.getOutputStream().write("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body".toByteArray())
        }
      }
    }
    val stats = JSONObject()
    val model = OpenRouterCardModel("k",OkHttpClient.Builder().callTimeout(5,TimeUnit.SECONDS).build(),"http://127.0.0.1:${socket.localPort}")
    val error = runCatching { runBlocking { if (streamed) model.stream("a","b",stats) {} else model.writeJson("a","b",stats) } }.exceptionOrNull()
    assertTrue(error.toString(),error is IOException)
    stats
  }

  @Test fun aRefusedCallKeepsItsHttpStatus() {
    for (streamed in listOf(true,false)) for (code in listOf(401,402,429,503))
      assertEquals(code,failed("$code No","application/json","{\"error\":{\"code\":$code,\"message\":\"no\"}}",streamed).getInt("httpStatus"))
    // OpenRouter can answer 200 and tell of the provider's refusal in the body.
    assertEquals(429,failed("200 OK","application/json","{\"error\":{\"code\":429,\"message\":\"busy\"}}",false).getInt("httpStatus"))
    assertEquals(502,failed("200 OK","text/event-stream","data: {\"error\":{\"code\":502,\"message\":\"gone\"}}\n\n",true).getInt("httpStatus"))
  }

  @Test fun aCallNobodyAnsweredHasNoStatus() {
    val port = ServerSocket(0,1,InetAddress.getLoopbackAddress()).use { it.localPort }
    val stats = JSONObject()
    assertTrue(runCatching { runBlocking { OpenRouterCardModel("k",url = "http://127.0.0.1:$port").stream("a","b",stats) {} } }.exceptionOrNull() is IOException)
    assertFalse(stats.has("httpStatus"))
  }
}

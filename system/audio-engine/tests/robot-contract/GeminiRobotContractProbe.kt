// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio
import android.content.Context
import android.os.SystemClock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue

/** The provider's end of the socket: keeps what the driver sends, sends nothing anywhere. */
private class ProviderSocket : WebSocket {
  val messages = java.util.Collections.synchronizedList(ArrayList<String>())
  override fun request(): Request = Request.Builder().url("http://localhost/").build()
  override fun queueSize(): Long = 0L
  override fun send(text: String): Boolean { messages.add(text); return true }
  override fun send(bytes: ByteString): Boolean = true
  override fun close(code: Int, reason: String?): Boolean = true
  override fun cancel() {}
}

/**
 * Cross-repository contract probe for Gemini Live robot mode: the real GeminiLiveDriver with its real
 * robot bridge, fast path (production threads and heartbeat) and gateway client (real OkHttp) against a
 * running robot gateway (the simulator's `/api/robot/` routes). Only the provider and Android are
 * stand-ins: Gemini's frames are fed in as the provider would send them and the driver's answers are
 * read back from the socket. Not part of test.sh; it needs a live gateway and it makes the robot walk.
 *
 *   ROBOT_API_TOKEN=<token> java -cp <probe.jar>:<okhttp>:<okio>:<json> org.agentos.audio.GeminiRobotContractProbeKt http://127.0.0.1:8785
 *
 * The token is never printed. Exit code 0 when every step answered as the contract says, 1 otherwise.
 */
fun main(args: Array<String>) {
  val endpoint = args.getOrNull(0) ?: "http://127.0.0.1:8785"
  val token = args.getOrNull(1) ?: System.getenv("ROBOT_API_TOKEN").orEmpty()
  if(token.isEmpty()) { System.err.println("usage: GeminiRobotContractProbe <endpoint> <token>   (or set ROBOT_API_TOKEN)"); System.exit(2) }
  val started = System.nanoTime()
  fun clock() { SystemClock.now = 100_000L + (System.nanoTime() - started) / 1_000_000 }
  val http = OkHttpClient.Builder().build()
  val gateway = RobotControlBridge(http, endpoint, { token })
  val events = java.util.Collections.synchronizedList(ArrayList<LiveAudioEvent>())
  val driver = GeminiLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", profileId = "gemini-live"), RobotMode(gateway, 4))
  fun field(name: String) = GeminiLiveDriver::class.java.getDeclaredField(name).apply { isAccessible = true }
  fun method(name: String) = GeminiLiveDriver::class.java.declaredMethods.single { it.name == name }.apply { isAccessible = true }
  val socket = ProviderSocket()
  field("sink").set(driver, object : AudioDriver.Sink {
    override fun ready() {}; override fun text(text: String, final: Boolean) {}
    override fun completed() {}; override fun failed(code: String) { println("FAIL session failed: $code") }; override fun released(restored: Boolean) {}
    override fun live(event: LiveAudioEvent) { events.add(event) }
  })
  field("socket").set(driver, socket)
  @Suppress("UNCHECKED_CAST") val work = field("work").get(driver) as ArrayBlockingQueue<Any>
  val bridge = field("robot").get(driver) as LiveRobotBridge
  var failed = 0
  fun show(step: String, ok: Boolean, detail: String = "") { println("${if(ok) "PASS" else "FAIL"} $step${if(detail.isEmpty()) "" else " -> ${detail.replace(token, "[redacted]")}"}"); if(!ok) failed++ }
  /** One turn of the driver's worker: its queue, a camera picture every second, the periodic robot check. */
  var pictureAt = 0L
  fun turn() {
    clock()
    field("workerBeatAt").set(driver, SystemClock.now)
    while(true) method("handle").invoke(driver, work.poll() ?: break)
    val capture = LiveVideoIo.last
    if(capture != null && capture.source == "camera" && SystemClock.now - pictureAt >= 1_000) {
      pictureAt = SystemClock.now
      capture.listener.frame(capture.captures.last(), "camera", SystemClock.now * 1000, true, ByteArray(2_000) { 1 })
    }
    bridge.turn(SystemClock.now)
  }
  fun pump(limitMs: Long, until: () -> Boolean): Boolean {
    val end = System.nanoTime() + limitMs * 1_000_000
    while(System.nanoTime() < end) { turn(); if(until()) return true; Thread.sleep(20) }
    return until()
  }
  fun provider(json: String) { clock(); bridge.peek(field("connectionGeneration").get(driver) as Long, json); method("handleMessage").invoke(driver, JSONObject(json)) }
  fun call(id: String, name: String, arguments: String = "{}") = provider("""{"toolCall":{"functionCalls":[{"id":"$id","name":"$name","args":$arguments}]}}""")
  fun said(text: String, final: Boolean) = provider(JSONObject().put("serverContent", JSONObject().put(if(final) "inputTranscription" else "interimInputTranscription", JSONObject().put("text", text))).toString())
  fun response(id: String): JSONObject? = synchronized(socket.messages) { socket.messages.toList() }.mapNotNull { JSONObject(it).optJSONObject("toolResponse") }
    .flatMap { r -> r.getJSONArray("functionResponses").let { all -> List(all.length()) { all.getJSONObject(it) } } }.lastOrNull { it.getString("id") == id }
  fun result(id: String) = response(id)?.getJSONObject("response")?.getJSONObject("result")
  fun robotState() = synchronized(events) { events.filterIsInstance<LiveAudioEvent.Robot>().lastOrNull() }
  fun epoch() = (gateway.state().state?.opt("stop_epoch") as? Number)?.toLong()

  println("probe endpoint=$gateway token=[redacted, ${token.length} chars] model=${GeminiLiveDriver.MODEL}")
  val setup = method("setup").invoke(driver) as JSONObject
  val tools = setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations").let { all -> List(all.length()) { all.getJSONObject(it).getString("name") } }
  show("setup declares taku_agent and the five robot tools", tools == listOf("taku_agent") + RobotProtocol.TOOLS, tools.toString())
  provider("""{"setupComplete":{}}""")
  show("ready connection: the camera opens as JPEG at 1 picture per second", pump(2_000) { LiveVideoIo.last?.let { it.source == "camera" && it.output == LiveVideoIo.Output.JPEG && it.fps == 1 } == true })
  show("heartbeat: the gateway answers and the link is ready", pump(5_000) { robotState()?.state == "ready" }, robotState().toString())
  pump(1_200) { false }
  show("a picture left for the provider", synchronized(socket.messages) { socket.messages.any { "\"video\"" in it && "image/jpeg" in it } })

  call("g-1", RobotProtocol.GESTURE, """{"gesture":"wave","duration_s":1}""")
  show("robot_gesture wave", pump(10_000) { response("g-1") != null } && result("g-1")?.optBoolean("ok") == true, result("g-1").toString())

  val before = epoch()
  call("w-1", RobotProtocol.EXECUTE_MOTION, """{"intent":"drive","distance_cm":30,"speed":70}""")
  show("robot_execute_motion is running: Live Talk shows moving", pump(5_000) { robotState()?.state == "moving" }, robotState().toString())
  val walked = pump(60_000) { response("w-1") != null }
  val walk = result("w-1")
  show("robot_execute_motion drive 30 cm answers when MOZI has stopped", walked && walk != null && walk.optBoolean("motion_finished") && walk.optJSONObject("state") != null &&
    response("w-1")!!.getJSONObject("response").optString("scheduling") == "WHEN_IDLE", walk.toString())
  println("     outcome=${walk?.optString("outcome")} ok=${walk?.optBoolean("ok")} next=${walk?.optString("next")?.take(80)}")
  // Some outcomes end the goal (blocked, fallen); a new instruction from the user starts the next one either way.
  said("往前走一米", final = true)

  call("w-2", RobotProtocol.EXECUTE_MOTION, """{"intent":"drive","distance_cm":100,"speed":50}""")
  val moving = pump(5_000) { robotState()?.state == "moving" && gateway.state().state?.optBoolean("is_moving") == true }
  said("停", final = false)
  val stopped = pump(5_000) { gateway.state().state?.let { !it.optBoolean("is_moving") && it.optJSONObject("active_task") == null } == true }
  show("\"停\" said while MOZI walks stops it at the gateway before the model answers", moving && stopped && (epoch() ?: 0) > (before ?: Long.MAX_VALUE), "stop_epoch ${before} -> ${epoch()}")
  said("停", final = true)
  show("the stopped walk is answered ROBOT_STOPPED", pump(15_000) { response("w-2") != null } && result("w-2")?.optString("code") == RobotCodes.STOPPED, result("w-2").toString())
  call("w-3", RobotProtocol.EXECUTE_MOTION, """{"intent":"drive","distance_cm":20}""")
  show("after the user's stop a robot command is refused on the phone", pump(3_000) { response("w-3") != null } && result("w-3")?.optString("error") == RobotProtocol.STOPPED_BY_USER, result("w-3").toString())
  said("好，向左转九十度", final = true)
  call("t-1", RobotProtocol.EXECUTE_MOTION, """{"intent":"turn","angle_deg":-90}""")
  show("a new instruction opens the latch: robot_execute_motion turn", pump(60_000) { response("t-1") != null } && result("t-1")?.optBoolean("motion_finished") == true, result("t-1").toString())

  call("p-1", RobotProtocol.PLAY_MOTION, """{"motion_name":"yaotouhuangnao"}""")
  show("robot_play_motion is accepted and answered", pump(90_000) { response("p-1") != null } && result("p-1")?.has("ok") == true, result("p-1").toString())
  call("r-1", RobotProtocol.RECOVER)
  show("robot_recover is answered with the gateway's outcome", pump(60_000) { response("r-1") != null } && result("r-1")?.has("ok") == true, result("r-1").toString())
  call("s-1", RobotProtocol.STOP)
  show("robot_stop", pump(5_000) { response("s-1") != null } && result("s-1")?.optBoolean("ok") == true && !response("s-1")!!.getJSONObject("response").has("scheduling"), result("s-1").toString())

  said("再往前走一米", final = true)
  val atClose = epoch()
  call("w-4", RobotProtocol.EXECUTE_MOTION, """{"intent":"drive","distance_cm":100,"speed":50}""")
  val walking = pump(5_000) { gateway.state().state?.optBoolean("is_moving") == true }
  driver.close()
  Thread.sleep(1_500)
  val probe = RobotControlBridge(http, endpoint, { token })
  val after = probe.state()
  show("closing the session while MOZI walks leaves it stopped", walking && after.state?.let { !it.optBoolean("is_moving") && it.optJSONObject("active_task") == null } == true &&
    ((after.state?.opt("stop_epoch") as? Number)?.toLong() ?: 0) > (atClose ?: Long.MAX_VALUE), "stop_epoch $atClose -> ${after.state?.opt("stop_epoch")}")
  show("the token never appears in what was sent to the provider", synchronized(socket.messages) { socket.messages.none { token in it } })
  probe.close()
  http.dispatcher.executorService.shutdown(); http.connectionPool.evictAll()
  println(if(failed == 0) "PROBE OK: Gemini Live tool dispatch closes the loop with the gateway" else "PROBE FAILED: $failed step(s)")
  System.exit(if(failed == 0) 0 else 1)
}

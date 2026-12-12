// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** The real planner and Responses envelope over a terminating interceptor. No network, media or live keys. */
fun main() {
    val requests = LinkedBlockingQueue<JSONObject>()
    val proposals = LinkedBlockingQueue<SharedRobotBrain.Proposal>()
    val stub = LinkedBlockingQueue<JSONObject>()
    val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        check(request.url.toString() == "https://api.openai.com/v1/responses")
        check(request.header("Authorization") == "Bearer test-only")
        val bytes = Buffer()
        request.body!!.writeTo(bytes)
        requests.offer(JSONObject(bytes.readUtf8()))
        val result = checkNotNull(stub.poll(4, TimeUnit.SECONDS))
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(result.toString().toResponseBody()).build()
    }.build()
    fun next() = checkNotNull(proposals.poll(4, TimeUnit.SECONDS)) { "missing planner response" }
    fun received() = checkNotNull(requests.poll(4, TimeUnit.SECONDS)) { "missing API request" }
    fun call(name: String, args: String) = JSONObject().put("type", "function_call")
        .put("name", name).put("arguments", args)
    fun reply(vararg calls: JSONObject) {
        stub.put(JSONObject().put("status", "completed").put("output", JSONArray(calls.toList())))
    }
    val move = call("robot_execute_motion", """{"intent":"turn","angle_deg":30}""")
    val setup = JSONObject("""{"systemInstruction":{"parts":[{"text":"Example shared rules"}]}}""")
        .put("tools", JSONArray().put(JSONObject().put("functionDeclarations",
            JSONArray(GeminiRobotWire.tools()).put(JSONObject().put("name", "taku_agent")))))
    val before = setup.toString()
    val brain = SharedRobotBrain(client, { "test-only" }) { proposals.put(it) }
    try {
        brain.setup(setup)
        brain.event("history_user", "Earlier goal")
        brain.event("user", "Current goal")
        val frame = byteArrayOf(1, 2, 3)
        brain.frame(frame)
        frame.fill(0)
        brain.event("call", """{"id":"g1","name":"robot_execute_motion"}""")
        brain.event("result", """{"id":"g1","result":{"ok":true}}""")
        brain.plan(deferUntilFrame = true)
        check(requests.poll(80, TimeUnit.MILLISECONDS) == null)
        brain.frame(byteArrayOf(4, 5, 6))
        val body = received()
        check(body.getString("model") == "gpt-6.3-astra" && !body.getBoolean("store"))
        check(body.getString("instructions").startsWith("Example shared rules"))
        check(!body.toString().contains("test-only"))
        val input = body.getJSONArray("input").getJSONObject(0).getJSONArray("content")
        fun text(i: Int) = JSONObject(input.getJSONObject(i).getString("text"))
        check(text(0).getString("value") == "Earlier goal" && text(1).getString("value") == "Current goal")
        check(input.getJSONObject(2).getString("image_url").endsWith("AQID"))
        check(text(3).getString("event") == "call" && text(4).getString("event") == "result")
        check(input.getJSONObject(5).getString("image_url").endsWith("BAUG"))
        val tools = body.getJSONArray("tools")
        check((0 until tools.length()).map { tools.getJSONObject(it).getString("name") } == RobotProtocol.TOOLS)
        check(tools.getJSONObject(0).getJSONObject("parameters").getJSONObject("properties")
            .getJSONObject("distance_cm").getString("type") == "number")
        check(setup.toString() == before)
        brain.event("user", "Change direction")
        reply(move)
        brain.plan()
        received()
        reply(move)
        val after = next()
        check(after.name == "robot_execute_motion" && after.callId.startsWith("astra-"))
        check(brain.accept(after) && !brain.accept(after))
        check(proposals.isEmpty())
        brain.plan()
        received()
        reply(move)
        val stale = next()
        brain.interrupt()
        check(!brain.accept(stale))
        for (bad in listOf(call("taku_agent", "{}"),
            call("robot_execute_motion", """{"intent":"custom","instruction":"go"}"""),
            call("robot_execute_motion", """{"intent":"turn","angle_deg":999}"""))) {
            brain.plan()
            received()
            reply(bad)
            check(next().name.isEmpty())
        }
        repeat(90) { brain.frame(ByteArray(54_000)) }
        brain.plan()
        val journal = received().getJSONArray("input").getJSONObject(0).getJSONArray("content")
        check(journal.length() == 97 && JSONObject(journal.getJSONObject(0).getString("text")).getString("value") == "Earlier goal")
        check(journal.getJSONObject(2).getString("image_url").endsWith("AQID"))
        check(journal.getJSONObject(96).getString("type") == "input_image")
        reply(move, move)
        check(next().name.isEmpty())
        brain.frame(ByteArray(12 * 1024 * 1024))
        check(next().note.contains("context limit"))
        brain.setup(setup)
        brain.event("user", "New conversation")
        brain.frame(byteArrayOf(0))
        brain.plan()
        check(received().getJSONArray("input").getJSONObject(0).getJSONArray("content").length() == 2)
        reply(move)
        check(brain.accept(next()))
        brain.event("context", "x".repeat(128_001))
        check(next().note.contains("context limit"))
        brain.plan()
        check(requests.poll(80, TimeUnit.MILLISECONDS) == null)
    } finally {
        brain.close()
    }
    println("PASS: shared robot context, frame order, tool parity, cancellation, stale results and context bounds")
}

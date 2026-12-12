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
        check((0 until tools.length()).map { tools.getJSONObject(it).getString("name") } == RobotProtocol.TOOLS + RobotProtocol.REPORT)
        check(tools.getJSONObject(0).getJSONObject("parameters").getJSONObject("properties")
            .getJSONObject("distance_cm").getString("type") == "number")
        check(setup.toString() == before)
        // User speech, tool calls and observations join the next snapshot. No in-flight abort or parallel HTTP.
        brain.event("user", "Change direction")
        brain.plan()
        brain.event("call", "foreground")
        brain.event("result", "accepted")
        brain.plan()
        check(requests.poll(80, TimeUnit.MILLISECONDS) == null)
        reply(move)
        val privateNotes = mutableListOf<String>()
        check(!brain.accept(next()) { privateNotes.add(it) })
        check(!JSONObject(privateNotes.single()).getBoolean("executed"))
        val updated = received().toString()
        check("unexecuted_proposal" in updated && "angle_deg" in updated)
        check("Change direction" in updated && "foreground" in updated && "accepted" in updated)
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
        brain.plan()
        received()
        reply(call("report_progress", """{"message":"I found the entrance.","continue_goal":true}"""))
        val update = next()
        check(update.name == RobotProtocol.REPORT && brain.accept(update))
        // New telemetry while the user is waiting for a status answer must not suppress the report.
        brain.event("user", "Have you turned around?")
        brain.plan()
        received()
        brain.event("result", "blocked")
        brain.plan()
        reply(call("report_progress", """{"message":"Turn incomplete","continue_goal":false}"""))
        val progress = next()
        check(brain.accept(progress) && progress.name == RobotProtocol.REPORT)
        val refreshed = received().toString()
        check("blocked" in refreshed && "Turn incomplete" in refreshed)
        brain.plan()
        reply(call("robot_stop", """{"continue_goal":true}"""))
        check(brain.accept(next()))
        brain.interrupt()
        for (bad in listOf(call("taku_agent", "{}"), call("report_progress", """{"message":""}"""),
            call("robot_execute_motion", """{"intent":"custom","instruction":"go"}"""),
            call("robot_execute_motion", """{"intent":"turn","angle_deg":999}"""),
            call("robot_execute_motion", """{"intent":"turn","angle_deg":20,"operation":"junk"}"""))) {
            brain.plan()
            received()
            reply(bad)
            val refused = next()
            check(refused.name.isEmpty() && brain.accept(refused))
        }
        repeat(300) { brain.frame(ByteArray(54_000)) }
        brain.plan()
        val journal = received().getJSONArray("input").getJSONObject(0).getJSONArray("content")
        check(JSONObject(journal.getJSONObject(0).getString("text")).getString("value") == "Earlier goal")
        check((0 until journal.length()).count { journal.getJSONObject(it).getString("type") == "input_image" } == 12)
        reply(move, move)
        val multiple = next()
        check(multiple.name.isEmpty() && brain.accept(multiple))
        brain.frame(byteArrayOf(7), watch = true)
        received()
        brain.frame(byteArrayOf(8), watch = true)
        check(requests.poll(80, TimeUnit.MILLISECONDS) == null)
        reply(call("robot_execute_motion", """{"intent":"turn","angle_deg":20,"operation":"replace"}"""))
        val revision = next()
        check(brain.accept(revision) && JSONObject(revision.arguments).getString("operation") == "replace")
        brain.frame(byteArrayOf(9), watch = true)
        received()
        reply()
        val wait = next()
        check(wait.name.isEmpty() && wait.note.isEmpty() && brain.accept(wait))
        brain.setup(setup)
        brain.event("user", "New conversation")
        brain.plan()
        check(received().getJSONArray("input").getJSONObject(0).getJSONArray("content").length() == 1)
        reply(call("robot_stop", """{"continue_goal":true}"""))
        val stop = next()
        check(brain.accept(stop) && JSONObject(stop.arguments).getBoolean("continue_goal"))
        // An answer based on text alone cannot move, even if video became available in flight.
        for (earlyFrame in listOf(true, false)) {
            brain.setup(setup)
            brain.event("user", "Turn")
            brain.plan()
            received()
            if (earlyFrame) brain.frame(byteArrayOf(1))
            reply(move)
            check(!brain.accept(next()))
            if (!earlyFrame) {
                check(requests.poll(80, TimeUnit.MILLISECONDS) == null)
                brain.frame(byteArrayOf(1))
            }
            check("input_image" in received().toString())
            reply(move)
            check(brain.accept(next()))
        }
        brain.event("context", "x".repeat(128_001))
        brain.event("user", "Latest goal")
        brain.plan()
        val compact = received().getJSONArray("input").getJSONObject(0).getJSONArray("content")
        check(compact.length() == 1 && "Latest goal" in compact.toString())
        reply()
        check(brain.accept(next()))
    } finally {
        brain.close()
    }
    println("PASS: shared context, bounded frame replay, coalesced requests, active observation, stale results and tool validation")
}

// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * One session, fed only from the Live driver's actual setup, events and sent camera frames.
 * Gemini keeps its socket context. Astra gets a chronological snapshot of the same observations
 * on each request. Neither provider's private reasoning is available to the other.
 *
 * Only the driver may execute a proposal, through the same LiveRobotBridge as a Gemini call.
 * No network, credential lookup or image encoding runs on the Live worker. Interrupted jobs,
 * including jobs whose HTTP completion was already posted, cannot acquire motion ownership.
 */
internal class SharedRobotBrain(
    client: OkHttpClient,
    private val credential: () -> String,
    private val post: (Proposal) -> Unit
) : AutoCloseable {
    data class Proposal(val revision: Long, val callId: String, val name: String, val arguments: String, val note: String)
    private class Observation(val kind: String, val text: String = "", val jpeg: ByteArray? = null)
    private class Snapshot(val config: String, val observations: List<Observation>)
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(45, TimeUnit.SECONDS).readTimeout(40, TimeUnit.SECONDS).build()
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "audio-astra-planner").apply { isDaemon = true }
    }
    private val events = ArrayDeque<Observation>()
    private var setupText = ""
    private var chars = 0
    private var frames = 0
    private var closed = false
    private var revision = 0L
    private var active: Call? = null
    private var inFlight = false
    private var snapshotHasView = false
    private var pending = false
    private var waitingForFrame = false

    @Synchronized fun setup(setup: JSONObject) {
        if (closed) return
        interrupt()
        events.clear()
        chars = 0
        frames = 0
        setupText = setup.toString()
    }

    @Synchronized fun event(kind: String, text: String) {
        if (closed || text.isBlank()) return
        RobotTrace.log(kind, text)
        val observation = Observation(kind, text.takeLast(MAX_CHARS))
        chars += observation.text.length
        events.addLast(observation)
        trim()
    }

    /** Frames are observations, not cancellations. While moving, sample again as soon as the planner is free. */
    @Synchronized fun frame(jpeg: ByteArray, watch: Boolean = false) {
        if (closed || jpeg.isEmpty() || jpeg.size > 128 * 1024) return
        events.addLast(Observation("camera", jpeg = jpeg.copyOf()))
        frames++
        trim()
        waitingForFrame = false
        if (watch && !inFlight) pending = true
        dispatch()
    }

    // A bounded replay window keeps the most recent views without displacing the goal on each camera tick.
    private fun trim() {
        if (frames > MAX_FRAMES) {
            events.remove(events.first { it.jpeg != null })
            frames--
        }
        while (chars > MAX_CHARS || events.size > 2048) {
            // Keep user goals, decisions and receipts longer than high-rate telemetry.
            val telemetry = events.firstOrNull { it.kind == "state" && it !== events.last() }
            val dropped = if (telemetry != null) telemetry.also { events.remove(it) } else events.removeFirst()
            if (dropped.jpeg != null) frames-- else chars -= dropped.text.length
        }
    }

    @Synchronized fun interrupt() {
        revision++
        pending = false
        inFlight = false
        waitingForFrame = false
        if (active != null) RobotTrace.log("Astra", "cancel revision=${revision-1}")
        active?.cancel()
        active = null
    }

    /** One in-flight decision and at most one refresh. Changes coalesce without aborting network work. */
    @Synchronized fun plan(deferUntilFrame: Boolean = false) {
        if (closed || setupText.isEmpty()) return
        pending = true
        if (deferUntilFrame) waitingForFrame = true
        if (inFlight) RobotTrace.log("Astra", "refresh queued revision=$revision")
        dispatch()
    }

    private fun dispatch() {
        if (!pending || inFlight || waitingForFrame || closed || setupText.isEmpty()) return
        pending = false
        inFlight = true
        snapshotHasView = frames > 0
        val id = ++revision
        RobotTrace.log("Astra", "request revision=$id events=${events.size} frames=$frames")
        val started = System.nanoTime()
        val snapshot = Snapshot(setupText, events.toList())
        worker.execute {
            if (!current(id)) return@execute
            val proposal = try {
                request(id, snapshot)
            } catch (_: Exception) {
                // Exceptions and remote error bodies may contain credentials, speech, or scene data.
                note(id, "Astra unavailable: request failed. No action was taken.")
            }
            RobotTrace.log("Astra", "revision=$id ${(System.nanoTime()-started)/1_000_000}ms " +
                when { !current(id) -> "superseded"; proposal == null -> "WAIT"
                    else -> "${proposal.name} ${proposal.arguments} ${proposal.note}" })
            synchronized(this) {
                if (current(id)) {
                    active = null
                    // Even a WAIT closes the in-flight slot on the Live worker.
                    post(proposal ?: note(id, ""))
                }
            }
        }
    }

    @Synchronized private fun current(id: Long) = !closed && inFlight && revision == id

    /** A refresh is not a veto on communication. Keep unexecuted actions as evidence for both models. */
    @Synchronized fun accept(p: Proposal, share: (String) -> Unit = {}): Boolean {
        if (!current(p.revision)) return false
        inFlight = false
        val needsView = !snapshotHasView && p.name in RobotProtocol.SIGHTED_TOOLS
        if (needsView) {
            pending = true
            if (frames == 0) waitingForFrame = true
        }
        val pause = p.name == RobotProtocol.STOP || p.name == RobotProtocol.ASK_USER
        val reconsider = pending && p.name.isNotEmpty() && !pause && p.name != RobotProtocol.REPORT
        if (reconsider) {
            val record = JSONObject().put("revision", p.revision).put("id", p.callId)
                .put("proposed", p.name).put("arguments", JSONObject(p.arguments))
                .put("executed", false).put("reason", if (needsView) "awaiting camera evidence" else "new context")
                .toString()
            event("unexecuted_proposal", record)
            share(record)
        } else if (p.name == RobotProtocol.REPORT) {
            event("proposed_report", p.arguments)
        } else if (p.note.isNotBlank() && p.note != "WATCH") {
            event("observation", p.note)
        }
        // Pause and clarification are handled synchronously by the session, which resets planning.
        if (!pause) dispatch()
        return !reconsider
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        interrupt()
        events.clear()
        setupText = ""
        worker.shutdownNow()
    }

    private fun note(id: Long, text: String) = Proposal(id, "", "", "{}", text)

    private fun request(id: Long, snapshot: Snapshot): Proposal? {
        val key = credential().trim()
        if (key.isBlank()) return note(id, "Astra unavailable: missing credential. No action was taken.")
        val setup = JSONObject(snapshot.config)
        val tools = declarations(setup)
        if (tools.length() == 0) return note(id, "Astra unavailable: no shared robot tools.")
        val parts = setup.getJSONObject("systemInstruction").getJSONArray("parts")
        val instructions = (0 until parts.length()).joinToString("\n") { parts.getJSONObject(it).getString("text") }
        val body = JSONObject().put("model", "gpt-6.3-astra").put("store", false)
            .put("reasoning", JSONObject().put("effort", "medium"))
            .put("instructions", instructions + "\n\n" + PLANNER_ROLE)
            .put("tools", tools).put("parallel_tool_calls", false)
            .put("max_output_tokens", 2048)
        val req = Request.Builder().url("https://api.openai.com/v1/responses")
            .header("Authorization", "Bearer $key")
            .post(ReplayBody(body, snapshot)).build()
        val call = http.newCall(req)
        synchronized(this) {
            if (!current(id)) return null
            active = call
        }
        val response = call.execute().use {
            RobotTrace.log("Astra", "revision=$id HTTP ${it.code}")
            if (!it.isSuccessful) return note(id, "Astra unavailable: HTTP ${it.code}. No action was taken.")
            JSONObject(it.peekBody(512 * 1024L).string())
        }
        if (response.optString("status") != "completed") return note(id, "Astra returned no complete decision.")
        val output = response.getJSONArray("output")
        val calls = (0 until output.length()).map { output.getJSONObject(it) }.filter { it.optString("type") == "function_call" }
        if (calls.isEmpty()) {
            val text = (0 until output.length()).map { output.getJSONObject(it) }
                .filter { it.optString("type") == "message" }.flatMap { message ->
                    val content = message.getJSONArray("content")
                    (0 until content.length()).map { content.getJSONObject(it) }
                }.filter { it.optString("type") == "output_text" }.joinToString(" ") { it.optString("text") }.trim()
            if (text.isEmpty() || text == "WAIT") return null
            return note(id, text.take(512))
        }
        if (calls.size != 1) return note(id, "Astra returned multiple actions. None executed.")
        val action = calls.single()
        val name = action.getString("name")
        val args = JSONObject(action.getString("arguments"))
        if (name == RobotProtocol.REPORT && tools.length() > 0) {
            val message = (args.opt("message") as? String)?.trim().orEmpty()
            if (message.length !in 1..512 || args.opt("continue_goal") !is Boolean)
                return note(id, "Invalid progress report")
            return Proposal(id, "", name, args.toString(), "")
        }
        if ((0 until tools.length()).none { tools.getJSONObject(it).getString("name") == name } ||
            RobotProtocol.sharedError(name, args) != null)
            return note(id, "Astra proposed an unavailable or invalid action. None executed.")
        return Proposal(id, "astra-" + UUID.randomUUID(), name, args.toString(), "")
    }

    /** Stream a JPEG at a time, keeping the request's transient allocations independent of session length. */
    private class ReplayBody(val fields: JSONObject, val snapshot: Snapshot) : RequestBody() {
        override fun contentType() = "application/json".toMediaType()
        override fun writeTo(sink: BufferedSink) {
            sink.writeUtf8(fields.toString().dropLast(1))
            sink.writeUtf8(""","input":[{"role":"user","content":[""")
            for ((index, event) in snapshot.observations.withIndex()) {
                if (index > 0) sink.writeUtf8(",")
                val bytes = event.jpeg
                if (bytes == null) {
                    val text = JSONObject().put("event", event.kind).put("value", event.text).toString()
                    sink.writeUtf8(JSONObject().put("type", "input_text").put("text", text).toString())
                } else {
                    sink.writeUtf8("""{"type":"input_image","detail":"high","image_url":"data:image/jpeg;base64,""")
                    sink.write(Base64.getEncoder().encode(bytes))
                    sink.writeUtf8("\"}")
                }
            }
            sink.writeUtf8("]}]}")
        }
    }

    /** Share only the actual robot declarations. Phone-side agent tools keep their permission path. */
    private fun declarations(setup: JSONObject): JSONArray {
        val tools = JSONArray()
        val groups = setup.optJSONArray("tools") ?: return tools
        for (i in 0 until groups.length()) {
            val group = groups.getJSONObject(i).optJSONArray("functionDeclarations") ?: continue
            for (j in 0 until group.length()) {
                val declaration = group.getJSONObject(j)
                val name = declaration.getString("name")
                if (name !in RobotProtocol.SHARED_TOOLS) continue
                val params = declaration.optJSONObject("parameters") ?: JSONObject()
                val props = params.optJSONObject("properties") ?: JSONObject()
                for (key in props.keys()) {
                    val p = props.getJSONObject(key)
                    p.put("type", p.getString("type").lowercase())
                }
                params.put("type", "object").put("properties", props).put("additionalProperties", false)
                tools.put(JSONObject().put("type", "function").put("name", name)
                    .put("description", declaration.optString("description")).put("parameters", params).put("strict", false))
            }
        }
        if (tools.length() > 0) tools.put(JSONObject().put("type", "function").put("name", RobotProtocol.REPORT)
            .put("description", "Privately request a brief user update about a verified milestone, blocker or final outcome.")
            .put("parameters", JSONObject("""{"type":"object","properties":{"message":{"type":"string","description":"Short factual update in the user's language. No internal details."},"continue_goal":{"type":"boolean","description":"True when another look is needed to keep working after the update."}},"required":["message","continue_goal"],"additionalProperties":false}""")))
        return tools
    }

    private companion object {
        const val MAX_FRAMES = 12
        const val MAX_CHARS = 128_000
        const val PLANNER_ROLE = """You are GPT-6.3 Astra, the background planner. Gemini alone speaks to the user.
Read the chronological observations, track the current goal across turns and break it into executable steps.
Use the latest view and receipts to assess progress even during ongoing movement. You can append a safe next
step, replace the ongoing plan, stop to reassess, or return a question to Gemini via robot_ask_user.
An unexecuted_proposal is a previous idea, never evidence of motion. Reconcile it with newer user instructions,
receipts and views. If still useful, issue the action again explicitly. A proposed_report is not proof of speech.
Act only for an unfinished user goal. A request is not a receipt. Account for actions by both partners.
Use report_progress for meaningful changes and the confirmed final outcome, unless already conveyed.
Set continue_goal=true for interim updates while more work remains. Never report every step or repeat an update.
For essential user input use robot_ask_user instead. Keep ordinary observations and implementation details private.
Output one tool call, WAIT for ordinary conversation or already reported work, or WATCH to inspect another frame.
For an observation to share with Gemini return a short factual message. Never speak for the user."""
    }
}

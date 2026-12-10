// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * HTTP client of the robot gateway (`taku-robot/1`, see the simulator's `/api/robot/` routes). Free of Android
 * types so host tests run it against a local server. Failures come back as [RobotReply] codes, never
 * as exceptions. The pairing token is read through [token], attached in [authorized] only, and never
 * put into a reply, a log line, an exception or [toString].
 *
 * [base] lends its connection settings; the derived clients differ only in their timeouts: 2 s for a
 * stop, a heartbeat, a state read and one read of a task's record ([task]), 8 s to start a task, and
 * the long-poll of [awaitTask]. Stop has its own dispatcher and connection pool, so it never waits for
 * a long-poll or a heartbeat. One [stop] is one request; the callers repeat it ([RobotStop.retry]) and
 * hold heartbeats back meanwhile.
 */
internal class RobotControlBridge(base: OkHttpClient, endpoint: String, private val token: () -> String,
    /** A client made for this bridge alone is shut down with it. */
    private val ownsClient: Boolean = false) : RobotLink {
    /** Checked again here: cleartext leaves the phone only for the hosts the settings rule allows. */
    private val root: String? = RobotEndpoint.normalize(endpoint)?.takeIf { it.isNotEmpty() }
    // The link is direct: no system proxy and no redirect may carry the token somewhere else.
    private val plain = base.newBuilder().proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).connectTimeout(CONNECT_MS, TimeUnit.MILLISECONDS)
    private val quick = plain.readTimeout(QUICK_MS, TimeUnit.MILLISECONDS).writeTimeout(QUICK_MS, TimeUnit.MILLISECONDS)
        .callTimeout(QUICK_MS, TimeUnit.MILLISECONDS).build()
    private val submit = quick.newBuilder().readTimeout(SUBMIT_MS, TimeUnit.MILLISECONDS).callTimeout(SUBMIT_MS, TimeUnit.MILLISECONDS).build()
    private val poll = quick.newBuilder().readTimeout(WAIT_MS + POLL_SLACK_MS, TimeUnit.MILLISECONDS)
        .callTimeout(WAIT_MS + POLL_SLACK_MS, TimeUnit.MILLISECONDS).build()
    private val stopper = quick.newBuilder().dispatcher(Dispatcher()).connectionPool(ConnectionPool(1, 30, TimeUnit.SECONDS)).build()
    private val active = ConcurrentHashMap.newKeySet<Call>()
    @Volatile private var closed = false
    @Volatile private var bearer: String? = null

    override fun prepare() {
        if(bearer == null) root?.let { base -> runCatching { authorized(Request.Builder().url(base)) } }
    }

    override fun health() = call(quick, "GET", "/api/robot/health", null, auth = false)
    override fun state() = call(quick, "GET", "/api/robot/state", null)
    override fun heartbeat() = call(quick, "POST", "/api/robot/heartbeat", JSONObject())
    override fun stop() = call(stopper, "POST", "/api/robot/stop", JSONObject(), stop = true)
    override fun executeMotion(args: JSONObject, expectedStopEpoch: Long) = call(submit, "POST", "/api/robot/execute_motion", task(args, expectedStopEpoch))
    override fun recover(expectedStopEpoch: Long) = call(submit, "POST", "/api/robot/recover", task(JSONObject(), expectedStopEpoch))
    override fun playMotion(args: JSONObject, expectedStopEpoch: Long) = call(submit, "POST", "/api/robot/play_motion", task(args, expectedStopEpoch))
    override fun gesture(args: JSONObject, expectedStopEpoch: Long) = call(submit, "POST", "/api/robot/gesture", task(args, expectedStopEpoch))

    override fun awaitTask(taskId: String, budgetMs: Long, cancelled: () -> Boolean): RobotReply {
        if(!TASK_ID.matches(taskId)) return RobotReply(RobotCodes.OUTCOME_UNKNOWN, error = UNKNOWN_TASK)
        val deadline = System.nanoTime() + budgetMs * 1_000_000
        var last: RobotReply? = null
        while(true) {
            // Looked at before every request: with nothing left to wait for, or nobody waiting, none is sent.
            // That says nothing about the link, so it is not `ROBOT_UNREACHABLE`.
            if(cancelled()) return last ?: RobotReply(RobotCodes.REJECTED, error = "cancelled")
            val left = (deadline - System.nanoTime()) / 1_000_000
            if(left <= 0L) return last ?: RobotReply(RobotCodes.REJECTED, error = "no_budget")
            val reply = call(poll, "GET", "/api/robot/tasks/$taskId?wait_ms=${left.coerceAtMost(WAIT_MS)}", null)
            if(!reply.ok || reply.body.optJSONObject("task")?.optString("status") == "done") return reply
            last = reply
        }
    }

    // Not a long-poll: the gateway answers `wait_ms=0` at once, so it gets the short timeouts of a state read.
    override fun task(taskId: String): RobotReply =
        if(!TASK_ID.matches(taskId)) RobotReply(RobotCodes.OUTCOME_UNKNOWN, error = UNKNOWN_TASK) else call(quick, "GET", "/api/robot/tasks/$taskId?wait_ms=0", null)

    override fun close() {
        closed = true
        // The stop client is left alone: a stop already on the wire must reach the robot.
        for(call in active) call.cancel()
        if(ownsClient) for(client in listOf(quick, stopper)) {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    /** The body of a task or gesture route: only the caller's fields plus the epoch this command was planned under. */
    private fun task(args: JSONObject, expectedStopEpoch: Long) = JSONObject(args.toString()).put("expected_stop_epoch", expectedStopEpoch)

    private class TokenUnavailable(val error: String) : Exception()

    /** The one place the token is read and attached. */
    private fun authorized(request: Request.Builder): Request.Builder {
        val value = bearer ?: try { token() } catch(error: Exception) { throw TokenUnavailable((error as? AudioFailure)?.code ?: "CONFIG_UNAVAILABLE") }
        if(!RobotEndpoint.tokenValid(value)) throw TokenUnavailable("INVALID_TOKEN")
        bearer = value
        return request.header("Authorization", "Bearer $value")
    }

    private fun call(client: OkHttpClient, method: String, path: String, body: JSONObject?, auth: Boolean = true, stop: Boolean = false): RobotReply {
        val base = root ?: return RobotReply(RobotCodes.NOT_CONFIGURED, error = "invalid_endpoint")
        if(closed && !stop) return RobotReply(RobotCodes.UNREACHABLE, error = "closed")
        val call = try {
            val request = Request.Builder().url(base + path).method(method, body?.toString()?.toRequestBody(JSON))
            client.newCall((if(auth) authorized(request) else request).build())
        } catch(error: TokenUnavailable) { return RobotReply(RobotCodes.NOT_CONFIGURED, error = error.error) }
        catch(_: IllegalArgumentException) { return RobotReply(RobotCodes.REJECTED, error = "invalid_request") }
        if(!stop) active.add(call)
        try {
            call.execute().use { response ->
                val text = runCatching { response.peekBody(BODY_MAX).string() }.getOrDefault("")
                val json = runCatching { JSONObject(text) }.getOrNull()
                val reply = classify(response.code, json)
                // A refused token is read again next time, so a token replaced in settings takes effect.
                if(response.code == 401) bearer = null
                return reply
            }
        } catch(error: IOException) {
            // Only the kind of failure: the message may quote the address, and nothing else is needed.
            return RobotReply(RobotCodes.UNREACHABLE, error = error.javaClass.simpleName)
        } finally { active.remove(call) }
    }

    /** Maps the gateway's status and error code onto the phone's codes; an answer that is not the gateway's counts as unreachable. */
    private fun classify(status: Int, json: JSONObject?): RobotReply {
        val body = json ?: JSONObject()
        if(status in 200..299) return if(json?.opt("ok") == true) RobotReply("", body) else RobotReply(RobotCodes.UNREACHABLE, body, "invalid_response")
        val error = scrub(body.optString("error").ifEmpty { "http_$status" })
        val code = when {
            error.startsWith("robot_not_ready") -> RobotCodes.NOT_READY
            error == "superseded_by_stop" -> RobotCodes.STOPPED
            // The gateway no longer has the task's record: how it ended is unknown, and nothing was refused.
            status == 404 && error == UNKNOWN_TASK -> RobotCodes.OUTCOME_UNKNOWN
            status == 401 || status == 403 -> RobotCodes.UNAUTHORIZED
            status in 400..499 -> RobotCodes.REJECTED
            else -> RobotCodes.UNREACHABLE
        }
        return RobotReply(code, body, error)
    }

    /** The gateway never echoes the token; if anything ever did, it would not travel further. */
    private fun scrub(text: String): String = (bearer?.let { text.replace(it, "[redacted]") } ?: text).take(120)

    override fun toString() = "RobotControlBridge(${root ?: "unconfigured"})"

    companion object {
        const val CONNECT_MS = 1_500L
        /** Stop, heartbeat, state, health and one read of a task's record ([task]). */
        const val QUICK_MS = 2_000L
        /** Starting a task or a gesture: the gateway plans the motion before it answers. */
        const val SUBMIT_MS = 8_000L
        /** One long-poll of a task; the call is given [POLL_SLACK_MS] more. */
        const val WAIT_MS = 10_000L
        const val POLL_SLACK_MS = 3_000L
        private const val BODY_MAX = 262_144L
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val TASK_ID = Regex("[A-Za-z0-9._-]{1,64}")
        /** The gateway's error for a task id it has no record of (`GET /api/robot/tasks/{id}`, 404). */
        const val UNKNOWN_TASK = "unknown_task"

        /** A bridge for one request outside a Live session (the open-access `robot` method); close it afterwards. */
        fun oneShot(endpoint: String, token: () -> String): RobotControlBridge =
            RobotControlBridge(OkHttpClient.Builder().build(), endpoint, token, ownsClient = true)
    }
}

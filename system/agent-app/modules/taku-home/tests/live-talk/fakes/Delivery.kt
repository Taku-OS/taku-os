// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members LiveTalk touches.
package org.agentos.agent.home.assistant
import android.content.Context
import android.os.ParcelFileDescriptor
import org.json.JSONObject
internal data class LiveInput(val itemId: String, val text: String)
internal data class LiveRequest(val sessionId: String, val threadId: String, val callId: String, val version: Long, val inputs: List<LiveInput>, val requestId: String = "test-request") {
  val text = inputs.joinToString("\n", transform = LiveInput::text)
}
internal data class LiveReceipt(val state: String, val taskId: String? = null, val code: String? = null) {
  val pending get() = state == "deliveryUnknown"
  val accepted get() = state == "accepted" || state == "queued"
}
internal class LiveTalkDelivery {
  val submitted = mutableListOf<LiveRequest>()
  val steered = mutableListOf<Triple<String, String, String>>()
  val answered = mutableListOf<Pair<String, JSONObject>>()
  var onSubmit: (LiveRequest) -> LiveReceipt = { LiveReceipt("notSent") }
  var onTask: suspend (String, LiveRequest, String) -> JSONObject = { _, _, _ -> JSONObject() }
  var onSteer: suspend (String, String, String) -> JSONObject = { _, _, _ -> JSONObject().put("state", "accepted") }
  var onPendingRequest: (String, String?) -> JSONObject? = { _, _ -> null }
  /** Gateway reads by method, for history tests; the default answers like an empty gateway. */
  var onGateway: (String, JSONObject) -> JSONObject = { _, _ -> JSONObject() }
  val gatewayReads = mutableListOf<Pair<String, JSONObject>>()
  /** Suspends preloads until completed, to model a gateway slower than the connection. */
  var preloadGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
  suspend fun history(scope: String, threadId: String?, taskId: String?, limit: Int, threads: Set<String>, allowed: () -> Boolean): String =
    LiveHistoryContext.query(scope, threadId, taskId, limit, threads) { method, args ->
      if (!allowed()) throw GatewayException("INPUT_REVOKED", "History request expired")
      gatewayReads.add(method to args); onGateway(method, args)
    }
  suspend fun recentHistory(threadId: String): List<Pair<String, String>> {
    preloadGate?.await()
    val args = JSONObject().put("threadId", threadId).put("refresh", true)
    gatewayReads.add("readSession" to args)
    return LiveHistoryContext.recent(onGateway("readSession", args))
  }
  val savedCalls = mutableListOf<JSONObject>()
  var onSaveCall: (JSONObject) -> JSONObject? = { it }
  private val recorded = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.UNLIMITED)
  suspend fun recoverCalls() = Unit
  suspend fun saveCall(record: JSONObject): JSONObject {
    val result = onSaveCall(record) ?: throw GatewayException("BUSY", "Busy")
    savedCalls.add(JSONObject(record.toString()))
    recorded.send(Unit)
    return result
  }
  suspend fun awaitSave() {
    kotlinx.coroutines.withTimeout(2_000L) { recorded.receive() }
    kotlinx.coroutines.yield()
    check(recorded.tryReceive().isFailure)
  }
  suspend fun reconcileArchived(thread: String, session: String): LiveRequest? = null
  /** Read-only receipt lookups (never a resend); the default finds nothing was sent. */
  val reconciled = mutableListOf<LiveRequest>()
  var onReconcile: (LiveRequest) -> LiveReceipt = { LiveReceipt("notSent") }
  suspend fun reconcile(request: LiveRequest): LiveReceipt { reconciled.add(request); return onReconcile(request) }
  /** Taku Audio's `live.allowLockedReads` as the gateway reads it; off unless a test turns it on. */
  var lockedReads: () -> Boolean = { false }
  suspend fun task(method: String, request: LiveRequest, taskId: String, allowed: () -> Boolean = { true }): JSONObject {
    if (!allowed()) throw GatewayException("INPUT_REVOKED", "request revoked before dispatch")
    // Like the gateway: locked with locked reads off, the task's state only, its content left out. Decided
    // when the read starts, so a test can unlock during the read.
    val withheld = !org.agentos.agent.home.ScreenState.isUsable && !lockedReads()
    val status = onTask(method, request, taskId)
    if (!withheld) return status
    return JSONObject(status.toString()).apply { remove("progress"); remove("reply"); remove("replyTruncated"); put("unlockRequired", true) }
  }
  private var threadCount = 0
  /** Conversations created so far. */
  val threadsCreated get() = threadCount
  /** Holds a conversation creation until completed (an exception fails it), to model a slow gateway. */
  var threadGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
  suspend fun createThread(): String { threadGate?.await(); return "thread-${++threadCount}" }
  /** Holds a submit (or an answer) inside the gateway until completed, to model a slow gateway. */
  var submitGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
  var answerGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
  suspend fun submit(request: LiveRequest, allowed: () -> Boolean, screenshot: ParcelFileDescriptor?): LiveReceipt {
    if (!allowed()) return LiveReceipt("notSent", code = "INPUT_REVOKED")
    submitGate?.await()
    submitted.add(request)
    return onSubmit(request)
  }
  val sameTurnSteers = mutableListOf<Boolean>()
  suspend fun steer(thread: String, turn: String, text: String, allowed: () -> Boolean, sameTurn: Boolean = false): JSONObject {
    if (!allowed()) throw GatewayException("INPUT_REVOKED", "request revoked before dispatch")
    steered.add(Triple(thread, turn, text)); sameTurnSteers.add(sameTurn)
    return onSteer(thread, turn, text)
  }
  suspend fun pendingRequest(thread: String, turn: String?): JSONObject? = onPendingRequest(thread, turn)
  suspend fun answer(thread: String, key: String, response: JSONObject, allowed: () -> Boolean) {
    if (!allowed()) throw GatewayException("INPUT_REVOKED", "request revoked before dispatch")
    answerGate?.await()
    answered.add(key to response)
  }
}
internal class AssistantException(val code: String, message: String): RuntimeException(message)
internal class GatewayException(val code: String, message: String): RuntimeException(message)
internal object AssistantSession { const val MAX_TEXT = 16_000 }
internal object VoiceState { const val LEVEL_HISTORY = 32 }
internal object LiveTalkSetup {
  fun service(code: String, provider: String?, settings: JSONObject?): String? = null
  fun missingKey(code: String) = false
  fun readAudioSettings(context: Context) = JSONObject()
}

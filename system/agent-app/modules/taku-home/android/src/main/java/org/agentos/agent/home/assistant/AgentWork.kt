package org.agentos.agent.home.assistant

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.InputStream
import java.nio.charset.StandardCharsets

/** The newest turn of the agent's own conversation, as that conversation's event stream reports it. */
internal data class AgentTurn(val threadId: String, val turnId: String, val active: Boolean)

/** The conversation the agent works in. [created]: made while Home was running, so nothing in it is history. */
internal data class AgentThread(val id: String, val created: Boolean = false)

/**
 * The conversation's turns as its event stream last had them. [answered]: the newest one ended with an answer or a
 * failure, not stopped. [at]: when that was read, in Unix milliseconds.
 */
internal class SeenTurns(val ids: List<String>, val active: Boolean, val answered: Boolean, val at: Long)

/**
 * Which turns of a conversation were already there, the same way the chat's handoff tells them apart
 * ([Handoff.knownTurnIds]): a turn that is not among them is news even when it is first seen finished.
 * Main thread only.
 */
internal class KnownTurns {
  private val known = HashMap<String, Set<String>>()

  /** These turns were on show, or followed, elsewhere in Home. */
  fun saw(threadId: String, turnIds: Collection<String>) {
    known[threadId] = known[threadId].orEmpty() + turnIds
  }

  /** Whether any turns of the conversation were seen. Until then [news] cannot tell a finished one from history. */
  fun knows(threadId: String) = threadId in known

  /** The conversation's newest turn when it is running, or finished without having been seen before. */
  fun news(thread: AgentThread, turnIds: List<String>, active: Boolean): AgentTurn? {
    val before = known[thread.id]
    saw(thread.id, turnIds)
    val latest = turnIds.lastOrNull() ?: return null
    val fresh = if (before == null) thread.created else latest !in before
    return if (active || fresh) AgentTurn(thread.id, latest, active) else null
  }
}

/** A finished Live Talk call that the gateway lists among the turns; the agent did not run it. */
internal fun isCallRecord(turnId: String) = turnId.startsWith("live-call:")

/**
 * Whether the conversation's last answer came in [period] (Unix milliseconds) and nobody has read it. The turns
 * themselves carry no time; the gateway's activity record does, whatever runtime ran them. Throws when it cannot be read.
 */
internal fun answeredUnread(gateway: AgentGateway, threadId: String, period: LongRange): Boolean {
  val rows = gateway.call("listThreads").optJSONArray("data") ?: return false
  val row = (0 until rows.length()).mapNotNull(rows::optJSONObject).firstOrNull { it.optString("id") == threadId } ?: return false
  return row.optBoolean("unread") && row.optLong("lastReplyAt") in period
}

/**
 * Closes [input] as soon as this scope is cancelled. A blocked read of an event stream does not notice cancellation, so
 * it would keep one of the gateway's few streams until the next event. Cancel the returned job when done reading.
 */
internal fun CoroutineScope.closeWhenCancelled(input: InputStream): Job =
  launch(Dispatchers.IO, CoroutineStart.UNDISPATCHED) {
    try { awaitCancellation() } finally { runCatching { input.close() } }
  }

/**
 * Reads [thread]'s events (`subscribeSession`) until cancelled, reconnecting from the last one applied, and
 * reports on the main thread each time its newest turn changes or changes state.
 */
internal suspend fun followTurns(gateway: AgentGateway, thread: AgentThread, onTurns: (SeenTurns) -> Unit) =
  withContext(Dispatchers.IO) {
    val state = SessionStreamState(thread.id)
    var reported: Pair<String?, Boolean>? = null
    var backoff = 400L
    while (currentCoroutineContext().isActive) {
      var subscription = ""
      var input: InputStream? = null
      var closer: Job? = null
      try {
        val params = JSONObject().put("threadId", thread.id)
        state.cursor()?.let { (epoch, seq) -> params.put("brokerEpoch", epoch).put("afterSeq", seq) }
        val lease = gateway.call("subscribeSession", params)
        subscription = lease.optString("subscriptionId")
        input = gateway.openStream(lease.getString("streamUri"))
        closer = closeWhenCancelled(input)
        input.bufferedReader(StandardCharsets.UTF_8).use { reader ->
          while (true) {
            val line = runInterruptible { reader.readLine() } ?: break
            if (line.isEmpty()) continue
            backoff = 400L
            if (state.apply(JSONObject(line))) {
              val turns = state.turns.values.filterNot { isCallRecord(it.id) }
              val now = turns.lastOrNull()?.id to (turns.lastOrNull()?.let(ThreadProjection::active) == true)
              if (now != reported) {
                val answered = turns.lastOrNull()?.data?.optString("status") in setOf("completed", "failed", "errored")
                val seen = SeenTurns(turns.map { it.id }, now.second, answered, System.currentTimeMillis())
                withContext(Dispatchers.Main.immediate) { onTurns(seen) }
                reported = now
              }
            }
            if (state.needsResync) break
          }
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        // Asked again below, from the last event applied.
      } finally {
        closer?.cancel()
        runCatching { input?.close() }
        if (subscription.isNotEmpty()) runCatching { gateway.call("unsubscribeSession", JSONObject().put("subscriptionId", subscription)) }
      }
      delay(backoff)
      backoff = (backoff * 2).coerceAtMost(30_000L)
    }
  }

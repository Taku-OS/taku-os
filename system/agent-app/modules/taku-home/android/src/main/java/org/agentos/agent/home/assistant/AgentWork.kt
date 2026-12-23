package org.agentos.agent.home.assistant

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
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
 * Reads [thread]'s events (`subscribeSession`) until cancelled, reconnecting from the last one applied, and
 * reports on the main thread each time its newest turn changes or changes state.
 */
internal suspend fun followTurns(gateway: AgentGateway, thread: AgentThread, onTurns: (ids: List<String>, active: Boolean) -> Unit) =
  withContext(Dispatchers.IO) {
    val state = SessionStreamState(thread.id)
    var reported: Pair<String?, Boolean>? = null
    var backoff = 400L
    while (currentCoroutineContext().isActive) {
      var subscription = ""
      var input: InputStream? = null
      try {
        val params = JSONObject().put("threadId", thread.id)
        state.cursor()?.let { (epoch, seq) -> params.put("brokerEpoch", epoch).put("afterSeq", seq) }
        val lease = gateway.call("subscribeSession", params)
        subscription = lease.optString("subscriptionId")
        input = gateway.openStream(lease.getString("streamUri"))
        input.bufferedReader(StandardCharsets.UTF_8).use { reader ->
          while (true) {
            val line = runInterruptible { reader.readLine() } ?: break
            if (line.isEmpty()) continue
            backoff = 400L
            if (state.apply(JSONObject(line))) {
              val turns = state.turns.values.filterNot { isCallRecord(it.id) }
              val now = turns.lastOrNull()?.id to (turns.lastOrNull()?.let(ThreadProjection::active) == true)
              if (now != reported) {
                val ids = turns.map { it.id }
                withContext(Dispatchers.Main.immediate) { onTurns(ids, now.second) }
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
        runCatching { input?.close() }
        if (subscription.isNotEmpty()) runCatching { gateway.call("unsubscribeSession", JSONObject().put("subscriptionId", subscription)) }
      }
      delay(backoff)
      backoff = (backoff * 2).coerceAtMost(30_000L)
    }
  }

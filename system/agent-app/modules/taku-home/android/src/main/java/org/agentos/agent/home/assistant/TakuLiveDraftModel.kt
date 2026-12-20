package org.agentos.agent.home.assistant

import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.agentos.live.panel.DraftPanel
import org.agentos.live.panel.DraftWriter
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

/**
 * Writes panel drafts with the phone's own text model: the one bound to interface generation in Taku AI, which a Taku
 * account, a subscription or the user's own key provides (`generateUi` in system/assistant/agent-gateway.md). Taku Live
 * holds no key for it.
 *
 * The phone writes one interface at a time and a request cannot be withdrawn, so a rewrite that replaces another waits
 * for it. The answer comes whole.
 */
internal class TakuLiveDraftModel(
  private val call: (String, JSONObject) -> JSONObject,
  private val worker: CoroutineDispatcher = Dispatchers.IO,
) : DraftPanel.Writer {
  constructor(context: Context) : this({ action, params -> AgentGateway(context.applicationContext.contentResolver).call(action, params) })

  override suspend fun write(ask: DraftPanel.Ask, heard: (String) -> Unit): String = ask(DraftWriter.RULES, DraftWriter.words(ask))

  override suspend fun build(revision: DraftPanel.Revision): String = ask(DraftWriter.BUILD, DraftWriter.built(revision))

  private suspend fun ask(instructions: String, prompt: String): String = turn.withLock {
    var waited = 0L
    while (true) {
      try {
        return@withLock withContext(worker) {
          call("generateUi", JSONObject().put("requestId", UUID.randomUUID().toString()).put("instructions", instructions)
            .put("prompt", prompt).put("catalogVersion", CATALOG))
        }.optString("text")
      } catch (refused: GatewayException) {
        // Something else on the phone is having an interface written.
        if (!busy(refused) || waited >= BUSY_LIMIT_MS) throw IOException(reason(refused))
        delay(BUSY_RETRY_MS)
        waited += BUSY_RETRY_MS
      }
    }
    @Suppress("UNREACHABLE_CODE")
    ""
  }

  internal companion object {
    /** Names what is asked for in the phone's record of calls. Not one of the card catalogs. */
    const val CATALOG = "taku-live-draft-1"
    const val BUSY_RETRY_MS = 300L
    const val BUSY_LIMIT_MS = 6_000L
    private val turn = Mutex()

    private fun busy(refused: GatewayException) = refused.code.equals("rate_limited", ignoreCase = true) || refused.message.orEmpty().contains("in progress")

    fun reason(refused: GatewayException): String {
      val said = refused.message.orEmpty()
      return when {
        busy(refused) -> "the phone's model is busy writing something else"
        said.contains("Bind a Magpie routing group") ->
          "no model is chosen for writing interfaces. The user picks one in Taku AI settings, after signing in to a Taku account or adding a model service"
        refused.code == "GATEWAY_UNAVAILABLE" -> "the phone's model service is not answering"
        else -> "the phone's model did not write it (${refused.code}: ${said.take(100)})"
      }
    }
  }
}

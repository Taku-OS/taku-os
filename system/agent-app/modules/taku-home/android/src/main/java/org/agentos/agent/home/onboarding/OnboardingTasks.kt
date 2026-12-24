package org.agentos.agent.home.onboarding

import android.content.Context
import org.agentos.agent.home.MainThread
import org.agentos.agent.home.assistant.AgentGateway
import org.agentos.agent.home.assistant.AssistantSession
import org.agentos.agent.home.assistant.HomeComposer
import org.json.JSONObject

private fun Context.deliveryStore() = getSharedPreferences("onboarding-suggestion", Context.MODE_PRIVATE)

internal fun clearOnboardingSuggestion(context: Context) {
  context.deliveryStore().edit().clear().commit()
}

/** Submit now. The returned action only presents the accepted conversation, never resends it. */
internal fun submitOnboardingSuggestion(context: Context, suggestion: OnboardingSuggestion): () -> Unit {
  val store = context.deliveryStore()
  val previous = store.getString("id", null)?.let {
    SuggestionRequest(OnboardingSuggestion.parse(it), store.getString("thread", null).orEmpty(),
      store.getString("request", null).orEmpty())
  }
  val gateway = AgentGateway(context.contentResolver)
  val session = MainThread.mutate { AssistantSession.get(context) }
  val owner = session.state.value
  fun checkIdle() {
    val code = MainThread.mutate { session.suggestionBlocker(owner) }
    if (code != null) throw OnboardingException(code, "The current assistant session is in use")
  }

  // The gateway's sendMessage contract is text-only. It does not use composer/move, handoff,
  // draft receipts or the current system invocation. Lookups must include the identical text.
  fun call(method: String, request: SuggestionRequest): SuggestionReceipt? = try {
    val args = JSONObject().put("threadId", request.threadId).put("requestId", request.requestId)
      .put("text", request.text)
    if (method == "composer/receipt") args.put("action", "sendMessage")
    val reply = gateway.call(method, args)
    SuggestionReceipt(reply.opt("threadId") as? String, reply.opt("requestId") as? String,
      reply.opt("state") as? String, reply.opt("taskId") as? String)
  } catch (_: Exception) {
    null // A missing IPC response is not proof that nothing was submitted.
  }

  val accepted = OnboardingDelivery(
    createThread = {
      checkIdle()
      try { HomeComposer.createThread(gateway) } catch (_: Exception) {
        throw OnboardingException("SUGGESTION_UNAVAILABLE", "Could not start a separate conversation")
      }
    },
    persist = { request ->
      if (request == null) clearOnboardingSuggestion(context)
      else if (!store.edit().putString("id", request.suggestion.id).putString("thread", request.threadId)
          .putString("request", request.requestId).commit())
        throw OnboardingException("SUGGESTION_UNAVAILABLE", "Could not save the request ID")
    },
    send = { checkIdle(); call("sendMessage", it) },
    lookup = { call("composer/receipt", it) },
  ).submit(suggestion, previous)
  return {
    MainThread.mutate {
      session.showSuggestion(owner, accepted.request.threadId, accepted.taskId, accepted.request.text)
    }
  }
}

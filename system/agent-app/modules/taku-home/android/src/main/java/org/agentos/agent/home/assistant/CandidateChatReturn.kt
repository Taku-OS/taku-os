package org.agentos.agent.home.assistant

import org.json.JSONObject

internal fun isWhatsAppForeground(component: String): Boolean =
  component.substringBefore('/') in setOf("com.whatsapp", "com.whatsapp.w4b")

/**
 * The exact thread opened by a WhatsApp bottom invocation. If Home already submitted this
 * invocation's turn, that task may finish in chat. Otherwise the next task must be newer than
 * the task that was already in the conversation when the full chat opened.
 */
internal data class CandidateChatReturn(
  val threadId: String,
  val requestGeneration: Long,
  val previousTaskId: String?,
  val ownsPreviousTask: Boolean,
) {
  fun returnedTask(status: JSONObject): JSONObject? =
    status.optJSONObject("task")?.takeIf {
      status.optJSONObject("thread")?.optString("id") == threadId &&
        it.optString("id").isNotEmpty() &&
        (ownsPreviousTask || it.optString("id") != previousTaskId)
    }

  fun returnedTurn(status: JSONObject): String? {
    val task = returnedTask(status)?.takeIf { it.optString("state") == "completed" } ?: return null
    return status.optJSONObject("runtime")?.takeIf {
      it.optString("threadId").ifBlank { it.optString("conversationId") } == threadId &&
        task.optBoolean("turnStarted")
    }?.optString("turnId")?.takeIf(IslandHandoff::validThread)
  }
}

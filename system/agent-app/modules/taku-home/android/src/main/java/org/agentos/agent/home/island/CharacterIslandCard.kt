package org.agentos.agent.home.island

import org.agentos.agent.home.assistant.CharacterTryOnPhase
import org.agentos.agent.home.assistant.CharacterTryOnState
import org.json.JSONArray
import org.json.JSONObject

internal const val CHARACTER_ISLAND_ACTION = "org.agentos.agent.island.CHARACTER_ACTION"

internal fun characterIslandToken(requestId: String) = "entry:character:$requestId"

/** A character request uses the same body and suggestion chips as ordinary SystemUI cards. */
internal class CharacterIslandCard(state: CharacterTryOnState) {
  val requestId = state.requestId
  val token = characterIslandToken(requestId)
  val body = when (state.phase) {
    CharacterTryOnPhase.Checking -> "Checking character preview…"
    CharacterTryOnPhase.Confirming -> state.label?.let { "Try $it?" } ?: "Try this look?"
    CharacterTryOnPhase.Starting -> "Opening preview…"
    CharacterTryOnPhase.Failed -> state.message?.takeIf { it.isNotBlank() } ?: "Character preview could not open."
  }
  private val buttons = when (state.phase) {
    CharacterTryOnPhase.Confirming -> listOf("cancel" to "Not now", "confirm" to "Try on")
    CharacterTryOnPhase.Failed -> listOf("cancel" to "Close")
    else -> listOf("cancel" to "Not now")
  }
  val actions = listOf("open" to "Expand") + buttons

  fun actionIdentity(action: String) = "taku-island-entry://character/$requestId/$action"

  fun payload(): JSONObject = JSONObject().put("version", 2).put("timeoutS", 120)
    .put("expanded", JSONObject().put("template", "assistant").put("title", "Taku").put("body", body)
      .put("steps", JSONArray()).put("actions", JSONArray(actions.map { it.first }))
      .put("primaryAction", "open").put("tapAction", "open")
      .put("assistant", JSONObject().put("token", token).put("phase", "message").put("heightDp", 160)
        .put("suggestions", JSONArray(buttons.map { it.first }))))
}

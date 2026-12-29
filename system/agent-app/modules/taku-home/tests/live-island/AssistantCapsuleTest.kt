package org.agentos.agent.home

import com.android.systemui.taku.island.IslandPayload
import org.agentos.agent.home.assistant.CharacterTryOnPhase
import org.agentos.agent.home.assistant.CharacterTryOnState
import org.agentos.agent.home.assistant.OutfitSelection
import org.agentos.agent.home.island.AssistantCapsule
import org.agentos.agent.home.island.CharacterIslandCard
import org.agentos.agent.home.island.OutfitPreparingCard
import org.json.JSONArray
import org.json.JSONObject

private fun expect(condition: Boolean, label: String) { if (!condition) throw AssertionError(label) }

/**
 * TAKU-587: a task that is running or waiting for the user keeps a capsule once its card folds, so
 * it never vanishes from the top of the screen; every capsule passes SystemUI's validator.
 */
fun main() {
  val taku = IslandPayload.Publisher("org.agentos.agent", true)
  fun card(compact: JSONObject?) = JSONObject().put("version", 2).put("timeoutS", 28800)
    .put("expanded", JSONObject().put("template", "assistant").put("title", "Taku is working").put("body", "")
      .put("actions", JSONArray().put("stop").put("open")).put("primaryAction", "open").put("tapAction", "open")
      .put("assistant", JSONObject().put("token", "t").put("phase", "working").put("suggestions", JSONArray()).put("heightDp", 300)))
    .apply { if (compact != null) put("compact", compact) }
  var checks = 0
  for (zh in listOf(false, true)) for (building in listOf(false, true)) for (working in listOf(false, true))
    for (needsUser in listOf(false, true)) for (listening in listOf(false, true)) {
      val compact = AssistantCapsule.payload(building, working, needsUser, listening, zh)
      val label = "zh=$zh building=$building working=$working needsUser=$needsUser listening=$listening"
      expect((compact != null) == (building || working || needsUser), "capsule exactly while there is a task: $label")
      val parsed = IslandPayload.parse(card(compact).toString(), taku)
      expect(parsed.isValid, "valid payload ($label): ${parsed.error}")
      if (compact != null) {
        val a = compact.getJSONObject("a")
        expect(!working || a.getString("name") == "ai-working", "working animates: $label")
        expect(compact.getJSONObject("b").getString("text").length in 1..16, "short text: $label")
      }
      checks++
    }
  expect(AssistantCapsule.payload(false, true, false, false, zh = false)!!.getJSONObject("b").getString("text") == "Working", "ordinary task")
  expect(AssistantCapsule.payload(true, true, false, false, zh = true)!!.getJSONObject("b").getString("text") == "Building...", "app build")
  val outfit = CharacterTryOnState("test", CharacterTryOnPhase.Confirming, outfit = true)
  for (phase in listOf(CharacterTryOnPhase.Checking, CharacterTryOnPhase.Confirming, CharacterTryOnPhase.Starting)) {
    val pending = CharacterIslandCard(outfit.copy(phase = phase))
    expect(pending.compact && pending.actions.none { it.first == "confirm" }, "no system approval while waiting")
    val payload = pending.payload()
    val parsed = IslandPayload.parse(payload.toString(), taku)
    expect(parsed.isValid, "outfit capsule $phase: ${parsed.error}")
    val expected = if (phase == CharacterTryOnPhase.Starting) "Preparing…" else "Working"
    expect(payload.getJSONObject("compact").getJSONObject("b").getString("text") == expected, "outfit status $phase")
    checks++
  }
  val wait = OutfitPreparingCard.payload("outfit:test")
  val beforeHandoff = CharacterIslandCard(outfit.copy(phase = CharacterTryOnPhase.Starting))
  val waiting = wait.getJSONObject("compact")
  expect(waiting.toString() == beforeHandoff.payload().getJSONObject("compact").toString(), "no glyph change on handoff")
  expect(waiting.getJSONObject("a").getString("type") == "animation" &&
    waiting.getJSONObject("a").getString("name") == "ai-working", "use the native dot matrix")
  expect(wait.getString("tap") == "expand", "tap expands controls")
  val actions = wait.getJSONObject("expanded").getJSONArray("actions")
  expect(actions.length() == 2 && actions.getString(0) == "stop" && actions.getString(1) == "fold", "only Stop and Minimize")
  val accepted = IslandPayload.parse(wait.toString(), taku)
  expect(accepted.isValid, "native preparing payload: ${accepted.error}")
  for (platform in listOf(false, true)) {
    val tryOn = IslandPayload.Publisher("org.taku.tryon", platform)
    expect(!IslandPayload.parse(wait.toString(), tryOn).isValid, "only Home can publish ai-working")
  }
  checks++
  val review = CharacterIslandCard(outfit.copy(selection = OutfitSelection(240, 300, 0, 0, 240, 300)))
  expect(!review.compact && review.actions.none { it.first == "confirm" }, "only the local crop can approve")
  val cosplay = CharacterIslandCard(outfit.copy(outfit = false, useSystemIsland = true))
  expect(!cosplay.compact && cosplay.actions.any { it.first == "confirm" }, "character flow remains distinct")
  println("AssistantCapsuleTest: $checks payloads passed")
}

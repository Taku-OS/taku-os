package org.agentos.agent.home

import com.android.systemui.taku.island.IslandPayload
import org.agentos.agent.home.island.AssistantCapsule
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
  println("AssistantCapsuleTest: $checks payloads passed")
}

package org.agentos.agent.home.island

import org.json.JSONArray
import org.json.JSONObject

/** One SystemUI-owned working capsule for the interval between confirmation and the first frame. */
internal object OutfitPreparingCard {
  const val TITLE = "Preparing your preview…"
  const val BODY = "You can keep using your phone. Your preview will open in a floating window."
  const val STOP = "stop"
  const val FOLD = "fold"
  const val TIMEOUT_S = 120
  const val HANDOFF_TAG = "taku-island:outfit-start"

  fun compact() = AssistantCapsule.working("Preparing…")

  fun payload(token: String): JSONObject {
    val controls = JSONArray().put(STOP).put(FOLD)
    return JSONObject().put("version", 2).put("timeoutS", TIMEOUT_S).put("tap", "expand")
      .put("compact", compact())
      .put("expanded", JSONObject().put("template", "assistant").put("title", "Taku")
        .put("body", "$TITLE\n$BODY").put("actions", controls).put("primaryAction", FOLD).put("tapAction", FOLD)
        .put("assistant", JSONObject().put("token", token).put("phase", "working")
          .put("suggestions", controls).put("heightDp", 240)))
  }
}

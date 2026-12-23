package org.agentos.agent.home.island

import org.json.JSONObject

/**
 * The capsule (camera pill) of Taku's own island card: what stays at the top of the screen once the
 * card folds (Home, the lock screen, a swipe up) for as long as there is something to come back to.
 * A task that is running or waiting for the user keeps it, so the task is never left without an
 * entry; tapping it expands the card again. Without a capsule SystemUI shows nothing for a folded
 * card, so a task without one would vanish from the screen while it runs (TAKU-587).
 */
object AssistantCapsule {
  /** SystemUI draws the native dot matrix for every working state, including try-on. */
  internal fun working(text: String) = JSONObject()
    .put("a", JSONObject().put("type", "animation").put("name", "ai-working"))
    .put("b", JSONObject().put("type", "text").put("text", text))

  /** `compact` of `taku.island.v2`, or null when nothing is left to show (the card then just goes). */
  fun payload(buildingApp: Boolean, working: Boolean, needsUser: Boolean, listening: Boolean, zh: Boolean): JSONObject? {
    if (!buildingApp && !working && !needsUser) return null
    // At most 16 characters (IslandPayload); the card itself carries the detail.
    val text = when {
      buildingApp -> "Building..."
      needsUser -> if (zh) "等你确认" else "Needs you"
      else -> if (zh) "处理中" else "Working"
    }
    if (working) return this.working(text)
    val a = if (listening) JSONObject().put("type", "animation").put("name", "ai-listening")
      else JSONObject().put("type", "icon").put("pic", "taku")
    return JSONObject().put("a", a).put("b", JSONObject().put("type", "text").put("text", text))
  }
}

package org.agentos.agent.home.assistant

import org.json.JSONObject

/** Only semantic arguments from the built-in tool. Turn identity is supplied by the broker. */
internal data class TryOnTool(
  val mode: TryOnMode,
  val target: OutfitTarget = OutfitTarget.Top,
  val screen: Boolean = mode == TryOnMode.Outfit || mode == TryOnMode.Character,
  val brief: String? = null,
) {
  companion object {
    fun parse(args: JSONObject): TryOnTool? {
      if (args.keys().asSequence().any { it !in setOf("mode", "target", "screen", "brief") }) return null
      val mode = TryOnMode.entries.firstOrNull { it.name.lowercase() == args.opt("mode") } ?: return null
      val target = if (!args.has("target")) OutfitTarget.Top else
        OutfitTarget.entries.firstOrNull { it.name.lowercase() == args.opt("target") } ?: return null
      val screen = if (args.has("screen")) args.opt("screen") as? Boolean ?: return null
        else mode == TryOnMode.Outfit || mode == TryOnMode.Character
      if (mode != TryOnMode.Meeting && (args.has("brief") || screen != (mode != TryOnMode.Choose))) return null
      if (args.has("target") && (!screen || mode == TryOnMode.Character)) return null
      val brief = if (args.has("brief")) (args.opt("brief") as? String)?.trim()
        ?.takeIf { it.length in 1..360 && it.none(Char::isISOControl) } ?: return null else null
      return TryOnTool(mode, target, screen, brief)
    }
  }
}

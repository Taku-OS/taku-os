package org.agentos.agent.home.assistant

import org.json.JSONObject

/**
 * Whether Live Talk runs in robot mode, from Taku Audio's settings read (`live.robot` beside the
 * selected Live provider). Taku Audio owns the setting and the token; this only reads whether a
 * token is set, never the token or its masked form.
 */
internal object LiveRobotMode {
  private const val MOSS = "moss-live"

  /** Robot mode is on: MOSS-Live is selected and the robot is enabled with an endpoint and a token. */
  fun active(settings: JSONObject?): Boolean {
    val live = settings?.optJSONObject("live") ?: return false
    val robot = live.optJSONObject("robot") ?: return false
    return live.optString("profileId") == MOSS && robot.opt("enabled") == true &&
      (robot.opt("endpoint") as? String).orEmpty().isNotBlank() && robot.opt("tokenConfigured") == true
  }
}

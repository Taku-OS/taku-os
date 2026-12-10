package org.agentos.agent.home.assistant

import org.json.JSONObject

/**
 * What one Live provider's Audio Engine driver can do, from Taku Audio's settings read
 * (`live.providers`, keyed by Live profile id). The engine owns the table; nothing else in this app
 * compares profile ids to find out what a provider supports.
 *
 * [camera], [screen]: the driver accepts that video source. [robot]: robot mode can run with this
 * provider. [standby]: hot and cold standby. [engineReconnect]: the driver replaces a lost connection
 * by itself and Live Talk only shows its state. [silentContext]: a context note reaches the model
 * during the conversation, without a turn.
 */
internal data class LiveProviderCapabilities(
  val camera: Boolean = false, val screen: Boolean = false, val robot: Boolean = false,
  val standby: Boolean = false, val engineReconnect: Boolean = false, val silentContext: Boolean = false,
) {
  /** The video sources the driver accepts, in the order Live Talk offers them. */
  val videoSources: List<String> get() = listOfNotNull("screen".takeIf { screen }, "camera".takeIf { camera })

  /** Whether a video request for [source] can be sent; `none` (off) whenever the provider has video at all. */
  fun accepts(source: String): Boolean = when (source) {
    "camera" -> camera
    "screen" -> screen
    "none" -> camera || screen
    else -> false
  }

  companion object {
    val NONE = LiveProviderCapabilities()
    private val ALL = LiveProviderCapabilities(camera = true, screen = true, robot = true, standby = true, engineReconnect = true, silentContext = true)
    /** The one provider that had every capability before Taku Audio reported the table. */
    private const val LEGACY = "moss-live"

    /** What [profileId] could do before `live.providers` existed: an older Taku Audio is installed. */
    fun legacy(profileId: String?): LiveProviderCapabilities = if (profileId == LEGACY) ALL else NONE

    /**
     * [profileId]'s row of [settings]. Without the table or without a row for it the answer is
     * [legacy]; inside a row only a JSON `true` counts, so an unknown or malformed value is false.
     */
    fun from(settings: JSONObject?, profileId: String?): LiveProviderCapabilities {
      val row = profileId?.let { settings?.optJSONObject("live")?.optJSONObject("providers")?.optJSONObject(it) } ?: return legacy(profileId)
      fun on(name: String) = row.opt(name) == true
      return LiveProviderCapabilities(on("camera"), on("screen"), on("robot"), on("standby"), on("engineReconnect"), on("silentContext"))
    }
  }
}

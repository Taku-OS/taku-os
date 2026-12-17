package org.agentos.agent.home.assistant

import org.json.JSONObject

/**
 * "Hey Taku": Taku Audio heard the wake word and asks Taku Agent to start a Live call
 * (`content://org.agentos.agent.home-assistant`, method [METHOD], `{"wakeId":"<uuid>","locked":<bool>}`).
 * Pure rules, so host tests check them without Android.
 */
internal object LiveWake {
  const val METHOD = "assistant/live-wake"
  /** The only caller: Taku Audio, and only while it is platform-signed. */
  const val ENGINE_PACKAGE = "org.agentos.audio"
  /** Sent to `org.agentos.audio/.AudioEngineService` whenever Home resumes; see `docs/audio-live-promotion-security.md`. */
  const val ACTION_ENSURE_WAKE = "org.agentos.audio.action.ENSURE_WAKE"
  const val ENGINE_SERVICE = "org.agentos.audio.AudioEngineService"
  private val UUID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
  private val FIELDS = setOf("wakeId", "locked")

  data class Request(val wakeId: String, val locked: Boolean)

  /**
   * The gate of the removed `assistant/live-attach`: the caller names [ENGINE_PACKAGE], that package
   * belongs to the calling UID, and it carries the platform signature. No grant, trusted UID or
   * shell reaches this method.
   */
  fun callerAllowed(callingPackage: String?, uidPackages: Array<String>?, platformSigned: () -> Boolean): Boolean =
    callingPackage == ENGINE_PACKAGE && uidPackages?.contains(ENGINE_PACKAGE) == true && platformSigned()

  /** Exactly `{wakeId: UUID string, locked: boolean}`; anything else is `INVALID_ARGUMENT`. */
  fun parse(params: JSONObject?, extrasEmpty: Boolean = true): Request {
    if (params == null || !extrasEmpty || params.keys().asSequence().toSet() != FIELDS)
      throw AssistantException("INVALID_ARGUMENT", "Expected exactly {\"wakeId\":UUID,\"locked\":boolean}")
    val wakeId = params.opt("wakeId") as? String
    if (wakeId == null || !UUID.matches(wakeId)) throw AssistantException("INVALID_ARGUMENT", "wakeId must be a UUID string")
    val locked = params.opt("locked") as? Boolean ?: throw AssistantException("INVALID_ARGUMENT", "locked must be a boolean")
    return Request(wakeId, locked)
  }

  /**
   * Why a wake may not start a call now, else null. A Live call that is connecting or running keeps
   * the microphone (the engine does not listen then, but a late hit is ignored all the same), as does
   * any other voice input; a Live call that already failed or disconnected is replaced.
   */
  fun refusal(liveOpen: Boolean, liveLifecycle: String?, voiceBusy: Boolean): String? = when {
    liveOpen && liveLifecycle != "failed" && liveLifecycle != "disconnected" -> "VOICE_BUSY"
    voiceBusy -> "VOICE_BUSY"
    else -> null
  }

  /**
   * How the call shows. Never a chat: over the current app it is the edge glow, the bottom light field
   * and the expanded Live card ([overApp]); on the lock screen only the locked Live card.
   */
  fun overApp(locked: Boolean, screenUsable: Boolean): Boolean = !locked && screenUsable

  /**
   * Whether Home sends [ACTION_ENSURE_WAKE], from Taku Audio's settings read: only when listening is
   * on (`wake.enabled`) and not armed in this boot yet (`wake.state` `off`). Paused, stopped, blocked
   * and listening need no start; with Hey Taku off nothing is started. An unreadable settings read
   * still sends it, so a slow engine after boot cannot leave listening off.
   */
  fun ensureNeeded(settings: JSONObject?): Boolean {
    val wake = settings?.optJSONObject("wake") ?: return settings == null
    return wake.opt("enabled") == true && wake.opt("state") == "off"
  }
}

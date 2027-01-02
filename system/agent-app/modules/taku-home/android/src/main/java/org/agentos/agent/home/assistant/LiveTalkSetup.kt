package org.agentos.agent.home.assistant

import android.content.Context
import android.net.Uri
import org.agentos.audio.AudioProfiles
import org.json.JSONObject

/**
 * Where the user can fix a Live Talk failure. [kind] is `account` (sign in), `voice-key` (add or replace a key),
 * `local-endpoint` (the user's own model server), `provider` (choose another model), `permission`,
 * `screen-consent` (Android's switch for assistant screenshots) or `retry`. [target] says which one.
 */
internal data class LiveRemediation(val kind: String, val target: String? = null) {
  fun json() = JSONObject().put("kind", kind).put("target", target ?: JSONObject.NULL)
}

/**
 * Which Taku Home setup page (the `ai-setup` services) fixes a Live Talk failure. The Audio Engine
 * reports the same `PROVIDER_NOT_CONFIGURED` for a missing fal key (Grok Voice) and a missing Gemini
 * Live key, so the engine code alone cannot say whether the fal connection card helps.
 */
internal object LiveTalkSetup {
  const val FAL = "fal"
  private val MISSING_KEY = setOf("PROVIDER_NOT_CONFIGURED", "PROVIDER_REMOVED")
  private const val AUDIO = "content://org.agentos.audio.open-access"

  /** Only a missing key can be fixed by a setup page; other failures never need a settings read. */
  fun missingKey(code: String) = code in MISSING_KEY

  /**
   * [FAL] when the failure is a missing fal key, else null. [provider] is the profile the engine
   * accepted for this connection; when the open request itself was refused it is null, and the
   * answer comes from Taku Audio's [settings] read: the selected Live provider is Grok via fal and
   * Taku Audio reports no fal key.
   */
  fun service(code: String, provider: String?, settings: JSONObject?): String? {
    if (!missingKey(code)) return null
    if (provider != null) return FAL.takeIf { provider == AudioProfiles.LIVE_GROK }
    val selected = settings?.optJSONObject("live")?.optString("profileId")
    val falConfigured = settings?.optJSONObject("fal")?.opt("configured") as? Boolean ?: return null
    return FAL.takeIf { selected == AudioProfiles.LIVE_GROK && !falConfigured }
  }

  /** What fixes a call with [provider] that ended with [code]; null when only waiting or unlocking helps. */
  fun remediation(code: String, provider: String?): LiveRemediation? = when (code) {
    "PROVIDER_NOT_CONFIGURED", "PROVIDER_REMOVED", "PROVIDER_AUTH_FAILED" -> when (val account = AudioProfiles.live(provider)?.account) {
      null -> LiveRemediation("provider")
      "chatgpt" -> LiveRemediation("account", account)
      "local" -> LiveRemediation("local-endpoint", account)
      else -> LiveRemediation("voice-key", account)
    }
    "PROVIDER_QUOTA_EXHAUSTED", "PROVIDER_BILLING", "PROVIDER_REJECTED", "UNSUPPORTED_PROFILE" -> LiveRemediation("provider")
    "PERMISSION_DENIED", "MIC_PERMISSION_DENIED" -> LiveRemediation("permission", "microphone")
    "DEVICE_LOCKED", "FOREGROUND_REQUIRED", "POLICY_REVOKED", "POLICY_DISABLED", "MODEL_MISSING" -> null
    else -> LiveRemediation("retry", "call")
  }

  /** The same for a screen share that failed with [reason] while the call goes on. */
  fun videoRemediation(reason: String): LiveRemediation? = when (reason) {
    "SCREENSHOTS_OFF" -> LiveRemediation("screen-consent", "assist-screenshot")
    "VIDEO_UNSUPPORTED", "PERMISSION_DENIED", "DEVICE_LOCKED" -> null
    else -> LiveRemediation("retry", "screen")
  }

  /**
   * Taku Audio's `live.allowLockedReads`: whether Live Talk may read task status, questions and
   * conversation history while the phone is locked. Taku Audio always publishes a boolean (on unless the
   * user turned it off); only `true` allows, so an unreadable setting refuses, the same rule as Taku
   * Audio's engine and the Agent gateway. Blocking.
   */
  fun allowLockedReads(context: Context): Boolean = allowLockedReads(readAudioSettings(context))

  fun allowLockedReads(settings: JSONObject?): Boolean = settings?.optJSONObject("live")?.opt("allowLockedReads") == true

  /** Taku Audio's settings read (the same one onboarding uses); null when unavailable. Blocking. */
  fun readAudioSettings(context: Context): JSONObject? = try {
    val bundle = context.contentResolver.call(Uri.parse(AUDIO), "settings", JSONObject().put("action", "read").toString(), null)
    val envelope = JSONObject(bundle?.getString("result") ?: "{}")
    if (envelope.optBoolean("ok")) envelope.optJSONObject("result") else null
  } catch (_: Exception) { null }
}

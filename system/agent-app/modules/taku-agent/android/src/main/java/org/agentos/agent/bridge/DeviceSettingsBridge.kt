package org.agentos.agent.bridge

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import org.json.JSONObject
import java.io.IOException

/**
 * Settings › Voice and Settings › Keyboard (TAKU-581) read and write the same settings owners as
 * Agents: Taku Audio's `content://org.agentos.audio.open-access` `settings` and the Taku
 * keyboard's `content://org.agentos.inputmethod.ai-replies` `settings`. Both trust this app as a
 * platform-signed caller. React passes a JSON request and gets the provider's `{ok, result}` or
 * `{ok:false, code, message}` back; keys go from a [SecretFieldView] to the provider natively.
 */
internal object DeviceSettingsBridge {
  const val AUDIO_PACKAGE = "org.agentos.audio"
  const val KEYBOARD_PACKAGE = "org.agentos.inputmethod"
  private val providers = mapOf(
    "audio" to "content://org.agentos.audio.open-access",
    "keyboard" to "content://org.agentos.inputmethod.ai-replies",
  )
  private const val MEMORY = "content://org.agentos.memory.open-access"
  /** Audio actions whose `key` is a provider credential. */
  val SECRET_ACTIONS = setOf("saveFalKey", "saveLiveKey", "saveMossKey", "saveQwenKey", "saveLocalKey")

  fun call(context: Context, target: String, arg: String): String {
    // The request must be one JSON object; the provider validates its fields.
    val request = JSONObject(arg)
    // Memory is reached only for the name it shares with Account (What to call you).
    val (uri, method) = when (target) {
      "memoryName" -> MEMORY to if (request.has("userName")) {
        if (request.length() != 1) throw IOException("INVALID_ARGUMENT")
        "configure"
      } else {
        if (request.length() != 0) throw IOException("INVALID_ARGUMENT")
        "status"
      }
      else -> (providers[target] ?: throw IOException("INVALID_ARGUMENT")) to "settings"
    }
    val response = try {
      context.contentResolver.call(Uri.parse(uri), method, arg, null)
    } catch (_: IllegalArgumentException) {
      null
    } ?: return JSONObject().put("ok", false).put("code", "FEATURE_UNAVAILABLE").put("message", "Settings are unavailable").toString()
    return response.getString("result") ?: throw IOException("CONFIG_UNAVAILABLE")
  }

  /**
   * `{action, key}` for Taku Audio with the key read from the field; the bytes are wiped afterwards. [workspace]
   * goes with a key that belongs to one; Taku Audio refuses it for any other action.
   */
  fun callWithKey(context: Context, action: String, key: ByteArray, workspace: String?): String {
    if (action !in SECRET_ACTIONS) throw IOException("INVALID_ARGUMENT")
    try {
      if (key.isEmpty()) throw IOException("SECRET_EMPTY")
      val request = JSONObject().put("action", action).put("key", String(key, Charsets.UTF_8))
      if (workspace != null) request.put("workspace", workspace)
      val response = context.contentResolver.call(Uri.parse(providers.getValue("audio")), "settings", request.toString(), null)
        ?: throw IOException("FEATURE_UNAVAILABLE")
      return response.getString("result") ?: throw IOException("CONFIG_UNAVAILABLE")
    } finally {
      key.fill(0)
    }
  }

  /** Whether Taku Audio may record and post its "Hey Taku" notification. */
  fun voicePermissions(context: Context): Map<String, Boolean> {
    val pm = context.packageManager
    fun granted(permission: String) = pm.checkPermission(permission, AUDIO_PACKAGE) == PackageManager.PERMISSION_GRANTED
    return mapOf("microphone" to granted(Manifest.permission.RECORD_AUDIO), "notifications" to granted(Manifest.permission.POST_NOTIFICATIONS))
  }

  /** Taku Audio asks for the permissions over this app (its transparent AudioPermissionActivity). */
  fun requestVoicePermissions(activity: Activity, wake: Boolean) {
    val permissions = if (wake) arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
      else arrayOf(Manifest.permission.RECORD_AUDIO)
    activity.startActivity(Intent().setClassName(AUDIO_PACKAGE, "$AUDIO_PACKAGE.AudioPermissionActivity").putExtra("permissions", permissions))
  }

  /** Starts "Hey Taku" listening now, as Taku Home does when it shows: Android lets a visible app start it. */
  fun ensureWake(context: Context) {
    context.startForegroundService(Intent("org.agentos.audio.action.ENSURE_WAKE").setClassName(AUDIO_PACKAGE, "$AUDIO_PACKAGE.AudioEngineService"))
  }

  /** Android pages Settings links to with ↗. */
  fun openPage(activity: Activity, page: String) {
    val intent = when (page) {
      "audioApp" -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$AUDIO_PACKAGE"))
      "audioOverlay" -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$AUDIO_PACKAGE"))
      "sound" -> Intent(Settings.ACTION_SOUND_SETTINGS)
      "inputMethods" -> Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)
      // The keyboard's own languages, layouts and themes; App info when it has no settings screen.
      "keyboardApp" -> activity.packageManager.getLaunchIntentForPackage(KEYBOARD_PACKAGE)
        ?: Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$KEYBOARD_PACKAGE"))
      else -> throw IOException("INVALID_ARGUMENT")
    }
    activity.startActivity(intent)
  }
}

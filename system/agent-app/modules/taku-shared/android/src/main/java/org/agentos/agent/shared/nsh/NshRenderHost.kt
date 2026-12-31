package org.agentos.agent.shared.nsh

import android.content.ContentResolver
import android.net.Uri
import android.os.Bundle
import android.util.Log
import org.json.JSONObject

/** The render host's control provider, which answers also while its main thread does not. Call off the main thread. */
internal class NshRenderHost(private val resolver: ContentResolver) {
  /** How the render host is, as far as mounts are concerned. */
  enum class Health {
    WELL,
    /** This process makes way for a new one; the connection to it ends. */
    ENDING,
    /** It does not answer mounts, and cannot be ended for that now. */
    UNRESPONSIVE,
  }

  /** Names the process that renders now; another one has another name. Null when it does not say. */
  fun instance(): String? = ask("host/instance", JSONObject())?.optJSONObject("result")?.optString("instanceId")?.ifEmpty { null }

  /**
   * Asks the process [instanceId], which has not answered the mount [mountId], to end so that a new one can
   * take over, unless it is well. It ends for that once in a while only.
   */
  fun restart(instanceId: String, mountId: String): Health {
    val envelope = ask("host/restart", JSONObject().put("instanceId", instanceId).put("mountId", mountId))
    if (envelope?.optJSONObject("result")?.optBoolean("restarting", false) == true) return Health.ENDING
    return when (envelope?.optString("code")) {
      "HOST_RESPONSIVE", "MOUNT_ANSWERED" -> Health.WELL
      "HOST_REPLACED" -> Health.ENDING
      else -> Health.UNRESPONSIVE
    }
  }

  private fun ask(method: String, input: JSONObject): JSONObject? = try {
    // Unstable, because the process this talks to is one that may end, on request even.
    val reply: Bundle? = resolver.acquireUnstableContentProviderClient(HOST)?.use { it.call(method, input.toString(), null) }
    JSONObject(reply?.getString("result") ?: "{}").also { if (!it.optBoolean("ok", false)) Log.w(TAG, "$method: ${it.optString("code", "UNAVAILABLE")}") }
  } catch (failure: Exception) {
    Log.w(TAG, "$method was not answered", failure)
    null
  }

  private companion object {
    const val TAG = "NshRenderHost"
    val HOST: Uri = Uri.parse("content://org.agentos.nshgenui.host")
  }
}

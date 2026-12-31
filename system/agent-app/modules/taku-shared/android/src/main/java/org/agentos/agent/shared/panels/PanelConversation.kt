package org.agentos.agent.shared.panels

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import org.json.JSONObject

/** The Panel a conversation was opened for; navigation context only, never content or authority. */
data class PanelTarget(val panelId: String, val sourceVersion: Long, val originThreadId: String, val launchId: String)

/** Why a Panel's conversation cannot be opened; [code] is the native reason. */
class PanelTargetException(val code: String) : Exception(code)

/**
 * Opens the conversation a Panel came from. It is an ordinary start of the exported conversation
 * Activity with standard extras, so Home, the chat and `am start` all take the same route. No task is
 * sent and no content is transferred; `panels/continue` revalidates the target at the actual send.
 */
object PanelConversation {
  const val EXTRA_THREAD_ID = "threadId"
  const val EXTRA_PANEL_ID = "panelId"
  const val EXTRA_SOURCE_VERSION = "sourceVersion"
  const val EXTRA_ORIGIN_THREAD_ID = "originThreadId"
  const val EXTRA_LAUNCH_ID = "panelLaunchId"
  const val SOURCE_THREAD_NOT_FOUND = "SOURCE_THREAD_NOT_FOUND"
  private const val PANEL_NOT_FOUND = "PANEL_NOT_FOUND"
  private const val ACTIVITY = "org.agentos.agent.MainActivity"
  private val OPEN_ACCESS: Uri = Uri.parse("content://org.agentos.assistant.open-access")

  /**
   * Reads one Panel through the public Interface and accepts it as a target only when the native
   * record says the original thread can be continued. Call off the main thread.
   */
  @Throws(PanelTargetException::class)
  fun resolve(resolver: ContentResolver, panelId: String, launchId: String): PanelTarget {
    val response = resolver.call(OPEN_ACCESS, "panels/get", JSONObject().put("panelId", panelId).toString(), null)
    val envelope = runCatching { JSONObject(response?.getString("result") ?: "") }.getOrNull() ?: throw PanelTargetException(PANEL_NOT_FOUND)
    if (!envelope.optBoolean("ok")) throw PanelTargetException(envelope.optString("code").ifBlank { PANEL_NOT_FOUND })
    val detail = envelope.optJSONObject("result") ?: throw PanelTargetException(PANEL_NOT_FOUND)
    val panel = detail.optJSONObject("panel") ?: throw PanelTargetException(PANEL_NOT_FOUND)
    if (detail.optJSONObject("capabilities")?.optBoolean("canContinue") != true) {
      throw PanelTargetException(detail.optJSONObject("sourceState")?.optString("code").orEmpty().ifBlank { SOURCE_THREAD_NOT_FOUND })
    }
    val originThreadId = panel.optString("originThreadId").ifBlank { throw PanelTargetException(SOURCE_THREAD_NOT_FOUND) }
    val sourceVersion = panel.optLong("sourceVersion", -1L)
    if (sourceVersion < 0) throw PanelTargetException(PANEL_NOT_FOUND)
    return PanelTarget(panel.optString("panelId", panelId), sourceVersion, originThreadId, launchId)
  }

  fun intent(packageName: String, target: PanelTarget): Intent = Intent().setClassName(packageName, ACTIVITY)
    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    .putExtra(EXTRA_THREAD_ID, target.originThreadId)
    .putExtra(EXTRA_PANEL_ID, target.panelId)
    .putExtra(EXTRA_SOURCE_VERSION, target.sourceVersion.toString())
    .putExtra(EXTRA_ORIGIN_THREAD_ID, target.originThreadId)
    .putExtra(EXTRA_LAUNCH_ID, target.launchId)
}

package org.agentos.agent.bridge

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast

/**
 * The Settings tile and `org.agentos.action.AI_SETTINGS`. A caller may name one page of the
 * Taku Agent settings in the `section` extra.
 */
class SystemAiEntryActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val section = intent?.getStringExtra("section")?.takeIf { it in SECTIONS }
    try {
      // Audio and the launcher target this activity directly, bypassing Assistant's launcher.
      val uri = Uri.parse("taku-agent:///system-ai").buildUpon()
      section?.let { uri.appendQueryParameter("section", it) }
      uri.appendQueryParameter("open", android.os.SystemClock.elapsedRealtime().toString())
      startActivity(Intent(Intent.ACTION_VIEW, uri.build())
        .setClassName(packageName, "$packageName.MainActivity")
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    } catch (_: android.content.ActivityNotFoundException) {
      Toast.makeText(this, R.string.taku_ai_unavailable, Toast.LENGTH_LONG).show()
    }
    finish()
  }

  private companion object {
    val SECTIONS = setOf("taku", "connection", "account", "usage", "jev", "routing", "voice", "voice-input", "video-translation", "call-translation", "reading", "audio-status", "keyboard", "app-access", "workspaces")
  }
}

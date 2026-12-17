package org.agentos.agent.bridge

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.widget.Toast

/**
 * The Settings tile and `org.agentos.action.AI_SETTINGS`. A caller may name one page of the
 * settings in the `section` extra: `connection`, `account`, `usage`, `jev` or `routing`.
 * Forwards to the standalone platform-signed `org.taku.ai` app when installed.
 */
class SystemAiEntryActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val section = intent?.getStringExtra("section")?.takeIf { it in SECTIONS }
    if (openStandalone(section)) {
      finish()
      return
    }
    try {
      startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("taku-agent:///system-ai" + (section?.let { "?section=$it" } ?: "")))
        .setClassName(packageName, "$packageName.MainActivity")
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    } catch (_: android.content.ActivityNotFoundException) {
      Toast.makeText(this, R.string.taku_ai_unavailable, Toast.LENGTH_LONG).show()
    }
    finish()
  }

  private fun openStandalone(section: String?): Boolean = try {
    if (packageManager.checkSignatures(packageName, TAKU_AI_PACKAGE) != PackageManager.SIGNATURE_MATCH) false
    else {
      val launch = Intent("org.agentos.action.AI_SETTINGS")
        .setClassName(TAKU_AI_PACKAGE, TAKU_AI_ACTIVITY)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
      if (section != null) launch.putExtra("section", section)
      startActivity(launch)
      true
    }
  } catch (_: RuntimeException) {
    false
  }

  private companion object {
    const val TAKU_AI_PACKAGE = "org.taku.ai"
    const val TAKU_AI_ACTIVITY = "org.taku.ai.TakuAiActivity"
    val SECTIONS = setOf("connection", "account", "usage", "jev", "routing")
  }
}

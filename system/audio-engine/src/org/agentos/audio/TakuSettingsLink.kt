// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast

/**
 * Taku Audio's settings are pages of Settings in Taku Agent (TAKU-581): Settings › Voice. These
 * activities keep the names other apps, notifications and the floating entry open, and forward to
 * the matching page (`org.agentos.action.AI_SETTINGS` with a `section`).
 */
internal object TakuSettingsLink {
    fun open(activity: Activity, section: String) {
        val intent = Intent("org.agentos.action.AI_SETTINGS").setPackage("org.agentos.agent").putExtra("section", section)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { activity.startActivity(intent) }
        catch (_: android.content.ActivityNotFoundException) { Toast.makeText(activity, "Taku Agent is unavailable", Toast.LENGTH_SHORT).show() }
    }

    fun section(page: String?): String = when (page) {
        "dictation" -> "voice-input"
        "media" -> "video-translation"
        "call" -> "call-translation"
        "reading" -> "reading"
        "status" -> "audio-status"
        else -> "voice"
    }
}

/** Forwards to Settings and closes; no window of its own. */
abstract class SettingsRedirectActivity : Activity() {
    abstract fun section(): String
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TakuSettingsLink.open(this, section())
        finish()
    }
}

class AudioHomeActivity : SettingsRedirectActivity() {
    override fun section() = TakuSettingsLink.section(intent?.getStringExtra("page"))
}

class DictationSettingsActivity : SettingsRedirectActivity() {
    override fun section() = "voice-input"
}

class AudioSettingsActivity : SettingsRedirectActivity() {
    override fun section() = "reading"
}

class AudioStatusActivity : SettingsRedirectActivity() {
    override fun section() = "audio-status"
}

class MediaTranslationActivity : SettingsRedirectActivity() {
    override fun section() = if (intent?.getStringExtra("page") == "call" || MediaTranslationController.activeRequest()?.call == true)
        "call-translation" else "video-translation"
}

/**
 * Asks for Taku Audio's microphone (and, for "Hey Taku", notification) permission on behalf of
 * Settings › Voice, which has no window in this app. Android's dialog shows over a transparent
 * window; when Android will not ask again it opens Taku Audio's App info instead. Signature only.
 */
class AudioPermissionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val wanted = (intent?.getStringArrayExtra("permissions") ?: arrayOf(android.Manifest.permission.RECORD_AUDIO))
            .filter { it in ALLOWED && checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (wanted.isEmpty()) { finish(); return }
        val asked = getSharedPreferences("permissions", MODE_PRIVATE)
        if (wanted.all { asked.getBoolean(it, false) && !shouldShowRequestPermissionRationale(it) }) {
            runCatching { startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.parse("package:$packageName")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            finish()
            return
        }
        if (savedInstanceState == null) requestPermissions(wanted.toTypedArray(), REQUEST)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val edit = getSharedPreferences("permissions", MODE_PRIVATE).edit()
        for (permission in permissions) edit.putBoolean(permission, true)
        edit.apply()
        finish()
    }

    private companion object {
        const val REQUEST = 10
        val ALLOWED = setOf(android.Manifest.permission.RECORD_AUDIO, android.Manifest.permission.POST_NOTIFICATIONS)
    }
}

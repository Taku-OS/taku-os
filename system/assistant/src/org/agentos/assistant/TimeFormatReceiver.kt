package org.agentos.assistant

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings

/**
 * Announces the current 12/24-hour preference the way Settings does after changing it.
 *
 * ACTION_TIME_CHANGED is a protected broadcast that only the system UID may send, and it carries
 * EXTRA_TIME_PREF_24_HOUR_FORMAT so ActivityManager updates the time format of every running
 * process. Taku Setup changes Settings.System.time_12_24 but runs as a platform app, so it asks
 * this system-UID receiver to send the announcement. The receiver never trusts the caller's
 * extras: it reads the stored setting and only re-announces it. Callers need
 * WRITE_SECURE_SETTINGS (manifest permission).
 */
class TimeFormatReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val stored = Settings.System.getString(context.contentResolver, Settings.System.TIME_12_24)
        context.sendBroadcast(Intent(Intent.ACTION_TIME_CHANGED)
            .addFlags(FLAG_RECEIVER_INCLUDE_BACKGROUND)
            .putExtra(EXTRA_TIME_PREF_24_HOUR_FORMAT, preference(stored)))
    }

    companion object {
        const val ACTION = "org.agentos.assistant.action.ANNOUNCE_TIME_FORMAT"
        // Intent.FLAG_RECEIVER_INCLUDE_BACKGROUND and Intent.EXTRA_TIME_PREF_24_HOUR_FORMAT are hidden:
        // build.sh compiles against the public SDK, which has neither.
        private const val FLAG_RECEIVER_INCLUDE_BACKGROUND = 0x01000000
        private const val EXTRA_TIME_PREF_24_HOUR_FORMAT = "android.intent.extra.TIME_PREF_24_HOUR_FORMAT"
        // Intent.EXTRA_TIME_PREF_VALUE_USE_12_HOUR, _24_HOUR and _LOCALE_DEFAULT (hidden constants).
        internal fun preference(stored: String?): Int = when (stored) {
            "12" -> 0
            "24" -> 1
            else -> 2
        }
    }
}

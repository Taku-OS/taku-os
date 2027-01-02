// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import org.json.JSONObject

/** The Android side of [LiveScreenPolicy]: the top task on the default display, and the assistant's policy read. */
internal object LiveScreenPolicySource {
    fun of(context: Context, foregroundMs: Long = LiveScreenPolicy.FOREGROUND_MS) =
        LiveScreenPolicy({ topPackage(context) }, { readBlocked(context) }, { SystemClock.elapsedRealtime() }, foregroundMs = foregroundMs)

    /** The package of the top task on the default display; null when it cannot be known. */
    private fun topPackage(context: Context): String? {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return null
        @Suppress("DEPRECATION")
        for (task in manager.getRunningTasks(20)) {
            val activity = task.topActivity ?: continue
            if (task.javaClass.getField("displayId").getInt(task) == 0) return activity.packageName
        }
        return null
    }

    private fun readBlocked(context: Context): Set<String>? {
        val bundle = context.contentResolver.call(Uri.parse("content://${LiveScreenPolicy.POLICY_AUTHORITY}"),
            LiveScreenPolicy.POLICY_METHOD, "{}", null) ?: return null
        val envelope = JSONObject(bundle.getString("result") ?: return null)
        if (!envelope.optBoolean("ok")) return null
        val list = envelope.getJSONObject("result").getJSONArray("blockedPackages")
        return (0 until list.length()).mapTo(HashSet()) { list.getString(it) }
    }
}

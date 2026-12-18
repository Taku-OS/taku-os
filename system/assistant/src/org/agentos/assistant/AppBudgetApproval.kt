package org.agentos.assistant

import android.content.Context
import android.content.pm.PackageManager
import android.os.UserManager
import java.util.Locale
import org.agentos.lab.ContentSignals
import org.json.JSONObject

/** Localize only the display copy returned by the broker. Older ROMs send the actual
 * tool arguments alongside a generic reason describing unrelated suspension actions. */
internal object AppBudgetApproval {
    fun forDisplay(context: Context, thread: String, state: JSONObject): JSONObject {
        val pending = state.optJSONArray("requests") ?: return state
        for (i in 0 until pending.length()) {
            val request = pending.optJSONObject(i) ?: continue
            val params = request.optJSONObject("params") ?: continue
            if (thread.isNotEmpty() && params.opt("threadId") == thread)
                localize(context, request.optString("method"), params)
        }
        return state
    }

    fun localize(context: Context, method: String, params: JSONObject) {
        if (method != "phone/action/requestApproval") return
        val locales = context.resources.configuration.locales
        val locale = if (locales.isEmpty) Locale.getDefault() else locales[0]
        val reason = reason(method, params, locale) { pkg ->
            // Never look up a different Android user's installed apps.
            val owner = context.applicationInfo.uid / 100000
            if (params.has("_budgetUser") && params.optInt("_budgetUser", -1) != owner ||
                context.getSystemService(UserManager::class.java)?.isUserForeground != true) return@reason null
            val pm = context.packageManager
            try {
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            } catch (_: PackageManager.NameNotFoundException) { null }
              catch (_: SecurityException) { null }
        }
        if (reason != null) params.put("reason", reason)
    }

    private val unsafe = Regex("[\\p{C}\\p{Zl}\\p{Zp}]")

    fun reason(method: String, params: JSONObject, locale: Locale, appLabel: (String) -> String?): String? {
        if (method != "phone/action/requestApproval") return null
        val namespace = params.optString("namespace")
        if (namespace.isNotEmpty() && namespace != "taku_phone") return null
        when (params.opt("tool")) {
            "content_wellbeing" -> if (namespace != "taku_phone") return null
            "taku_phone.content_wellbeing", "taku_phone/content_wellbeing", "taku_phone__content_wellbeing" -> Unit
            else -> return null
        }
        val args = params.optJSONObject("arguments") ?: return null
        val action = args.opt("action")
        if (action != "set_budget" && action != "clear_budget") return null
        val pkg = try { ContentSignals.usagePackage(args) } catch (_: IllegalArgumentException) { return null }
        val zh = locale.language == "zh"
        val name = appLabel(pkg)?.trim()?.takeIf { it.length in 1..48 && !unsafe.containsMatchIn(it) } ?: pkg
        if (action == "clear_budget") return if (zh) "取消 $name 的每日使用时长提醒？" else
            "Cancel the daily usage reminder for $name?"
        val raw = args.opt("dailyLimitMinutes") as? Number
        if (raw == null || raw.toInt() !in 1..1440 || raw.toDouble() != raw.toInt().toDouble())
            return if (zh) "无法核实 $name 的提醒时长，请拒绝后重试。" else
                "The reminder time for $name could not be verified. Decline and try again."
        val minutes = raw.toInt()
        if (zh) return "每天使用 $name 累计满 $minutes 分钟时提醒一次？只提醒，不会暂停或限制使用。"
        val duration = if (minutes == 1) "1 minute" else "$minutes minutes"
        return "Remind you once each day when your total time in $name reaches $duration? This won't pause or restrict the app."
    }
}

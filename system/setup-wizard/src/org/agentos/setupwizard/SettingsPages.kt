// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.app.AlarmManager
import android.app.DatePickerDialog
import android.app.LocaleManager
import android.app.TimePickerDialog
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.LocaleList
import android.os.Process
import android.os.UserHandle
import android.provider.Settings
import android.text.format.DateFormat
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.TextView
import org.agentos.design.TakuBottomSheet
import org.agentos.design.TakuListRow
import org.agentos.design.TakuText
import org.agentos.design.TakuTheme
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

internal fun WizardUi.saveSetting(writeAndCheck: () -> Boolean) {
    val saved = try {
        writeAndCheck()
    } catch (failure: Exception) {
        Log.w("TakuSetupWizard", "System rejected a preference", failure)
        false
    }
    if (!saved) message(text(R.string.setup_save_failed))
    refresh()
}

private fun WizardUi.choose(title: Int, values: List<String>, choose: (Int) -> Unit) {
    val sheet = TakuBottomSheet(dialogContext)
    val list = ListView(dialogContext).apply {
        val ink = TakuTheme.colors(context).labelsPrimary
        adapter = object : ArrayAdapter<String>(context, android.R.layout.simple_list_item_1, values) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val item = super.getView(position, convertView, parent) as TextView
                TakuTheme.text(item, TakuText.BODY_16_24, ink)
                return item
            }
        }
        setOnItemClickListener { _, _, position, _ ->
            sheet.dismiss()
            choose(position)
        }
    }
    sheet.setContent(text(title), list, text(R.string.setup_cancel))
    list.layoutParams.height = dp((context.resources.configuration.screenHeightDp / 2).coerceAtMost(460))
    dialog(sheet)
}

private fun Locale.nativeName() = getDisplayName(this).replaceFirstChar { it.titlecase(this) }

internal fun WizardUi.languagePage() {
    val manager = context.getSystemService(LocaleManager::class.java)!!
    val current = manager.systemLocales[0] ?: Locale.getDefault()
    val common = listOf("en-US", "zh-CN", "en-GB", "es-US", "fr-FR", "de-DE", "it-IT", "pt-BR")
        .map(Locale::forLanguageTag)
    fun applyLanguage(locale: Locale) {
        if (current == locale) return
        saveSetting {
            // LocalePicker updates the system configuration (including userSetLocale) and backup,
            // not just the wizard resources. It is hidden from the standalone development SDK.
            Class.forName("com.android.internal.app.LocalePicker")
                .getMethod("updateLocales", LocaleList::class.java).invoke(null, LocaleList(locale))
            manager.systemLocales[0] == locale
        }
    }

    header(text(R.string.setup_lang), text(R.string.setup_lang_note))
    group {
        (if (current in common) common else listOf(current) + common).forEach { locale ->
            row(locale.nativeName(), selected = locale == current) { applyLanguage(locale) }
        }
        row(text(R.string.setup_other_lang)) {
            val languages = context.assets.locales.map { Locale.forLanguageTag(it.replace('_', '-')) }
                .filter { it.language.isNotBlank() && it.country !in setOf("XA", "XB") }
                .distinct().sortedBy { it.nativeName() }
            choose(R.string.setup_other_lang, languages.map { it.nativeName() }) { applyLanguage(languages[it]) }
        }
    }
    action(text(R.string.setup_continue)) { next() }
}

private fun WizardUi.global(key: String, fallback: Int = 0) =
    Settings.Global.getInt(context.contentResolver, key, fallback) != 0

private fun WizardUi.setGlobal(key: String, enabled: Boolean) =
    Settings.Global.putInt(context.contentResolver, key, if (enabled) 1 else 0) && global(key) == enabled

private fun WizardUi.pickZone() {
    val favorites = listOf("Asia/Tokyo", "Asia/Seoul", "Asia/Shanghai", "Asia/Singapore", "Europe/London",
        "America/Los_Angeles", "America/New_York")
    val zones = (favorites + TimeZone.getAvailableIDs().filter { '/' in it }.sorted()).distinct()
    val now = System.currentTimeMillis()
    val names = android.icu.text.TimeZoneNames.getInstance(Locale.getDefault())
    val labels = zones.map { id ->
        val offset = TimeZone.getTimeZone(id).getOffset(now) / 60000
        val city = names.getExemplarLocationName(id) ?: id.replace('_', ' ')
        val sign = if (offset < 0) "−" else "+"
        String.format(Locale.ROOT, "%s   GMT%s%02d:%02d", city, sign, abs(offset) / 60, abs(offset) % 60)
    }
    choose(R.string.setup_zone, labels) {
        saveSetting {
            if (global(Settings.Global.AUTO_TIME_ZONE, 1)) return@saveSetting false
            context.getSystemService(AlarmManager::class.java)!!.setTimeZone(zones[it])
            TimeZone.setDefault(null)
            TimeZone.getDefault().id == zones[it]
        }
    }
}

private fun WizardUi.pickTime(date: Boolean) {
    val now = Calendar.getInstance()
    fun save(edit: Calendar.() -> Unit) = saveSetting {
        // The picker may stay open across a minute or even midnight.
        val target = manualTimeTarget(global(Settings.Global.AUTO_TIME, 1), Calendar.getInstance(), edit)
            ?: return@saveSetting false
        context.getSystemService(AlarmManager::class.java)!!.setTime(target)
        abs(target - System.currentTimeMillis()) < 5000
    }
    if (date) {
        dialog(DatePickerDialog(dialogContext, R.style.SetupPicker, { _, year, month, day ->
            save { set(year, month, day) }
        }, now[Calendar.YEAR], now[Calendar.MONTH], now[Calendar.DAY_OF_MONTH]))
    } else {
        dialog(TimePickerDialog(dialogContext, R.style.SetupPicker, { _, hour, minute ->
            save {
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
        }, now[Calendar.HOUR_OF_DAY], now[Calendar.MINUTE], DateFormat.is24HourFormat(context)))
    }
}

internal fun WizardUi.timePage() {
    header(text(R.string.setup_time), text(R.string.setup_time_note))
    val autoZone = global(Settings.Global.AUTO_TIME_ZONE, 1)
    val autoTime = global(Settings.Global.AUTO_TIME, 1)
    val now = Date()
    val zone = TimeZone.getDefault()
    lateinit var zoneRow: TakuListRow
    lateinit var dateRow: TakuListRow
    lateinit var timeRow: TakuListRow
    group {
        toggle(text(R.string.setup_auto_zone), autoZone) {
            saveSetting { setGlobal(Settings.Global.AUTO_TIME_ZONE, it) }
        }
        zoneRow = row(text(R.string.setup_zone), zone.id.replace('_', ' '), enabled = !autoZone) { pickZone() }
    }
    group {
        toggle(text(R.string.setup_auto_clock), autoTime) {
            saveSetting { setGlobal(Settings.Global.AUTO_TIME, it) }
        }
        dateRow = row(text(R.string.setup_date), DateFormat.getLongDateFormat(context).format(now), enabled = !autoTime) {
            pickTime(true)
        }
        timeRow = row(text(R.string.setup_clock), DateFormat.getTimeFormat(context).format(now), enabled = !autoTime) {
            pickTime(false)
        }
        toggle(text(R.string.setup_24), DateFormat.is24HourFormat(context)) {
            saveSetting {
                Settings.System.putString(context.contentResolver, Settings.System.TIME_12_24, if (it) "24" else "12") &&
                    DateFormat.is24HourFormat(context) == it
            }
        }
    }
    // Update just the displayed values. Rebuilding the page on a minute boundary
    // would dismiss an open picker, move accessibility focus and lose scroll position.
    val tick = object : Runnable {
        override fun run() {
            if (!active) return
            val date = Date()
            zoneRow.setNote(TimeZone.getDefault().id.replace('_', ' '))
            dateRow.setNote(DateFormat.getLongDateFormat(context).format(date))
            timeRow.setNote(DateFormat.getTimeFormat(context).format(date))
            body.postDelayed(this, 60000L - date.time % 60000L)
        }
    }
    body.postDelayed(tick, 60000L - now.time % 60000L)
    onDispose { body.removeCallbacks(tick) }
    action(text(R.string.setup_continue)) { next() }
}

internal fun WizardUi.locationPage() {
    header(text(R.string.setup_location), text(R.string.setup_location_note))
    val manager = context.getSystemService(LocationManager::class.java)
    if (manager != null) {
        val enabled = manager.isLocationEnabled
        group {
            toggle(text(R.string.setup_gps), enabled, text(R.string.setup_gps_note)) { value ->
                saveSetting {
                    LocationManager::class.java.getMethod("setLocationEnabledForUser",
                        Boolean::class.javaPrimitiveType, UserHandle::class.java)
                        .invoke(manager, value, Process.myUserHandle())
                    manager.isLocationEnabled == value
                }
            }
        }
        if (enabled && context.packageManager.hasSystemFeature(PackageManager.FEATURE_LOCATION_GPS)) {
            group {
                toggle(text(R.string.setup_agps), global("assisted_gps_enabled"), text(R.string.setup_agps_note)) {
                    saveSetting { setGlobal("assisted_gps_enabled", it) }
                }
            }
        }
    } else note(text(R.string.setup_unavailable_action))
    action(text(R.string.setup_continue)) { next() }
}

internal fun WizardUi.diagnosticsPage() {
    header(text(R.string.setup_privacy), text(R.string.setup_privacy_note))
    val key = "taku_share_diagnostics"
    val resolver = context.contentResolver
    group {
        toggle(text(R.string.setup_share), Settings.Secure.getInt(resolver, key, 0) == 1,
            text(R.string.setup_share_note)) { enabled ->
            val value = if (enabled) 1 else 0
            saveSetting { Settings.Secure.putInt(resolver, key, value) && Settings.Secure.getInt(resolver, key) == value }
        }
    }
    note(text(R.string.setup_policy_note))
    action(text(R.string.setup_continue)) { next() }
}

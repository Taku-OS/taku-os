// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.app.AlarmManager
import android.content.Intent
import android.app.LocaleManager
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.location.LocationManager
import android.os.Build
import android.os.LocaleList
import android.os.Process
import android.os.UserHandle
import android.provider.Settings
import android.text.format.DateFormat
import android.util.Log
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.ScrollView
import android.widget.TimePicker
import org.agentos.design.TakuBottomSheet
import org.agentos.design.TakuButton
import org.agentos.design.TakuButtonSize
import org.agentos.design.TakuDivider
import org.agentos.design.TakuShapes
import org.agentos.design.TakuListRow
import org.agentos.design.TakuText
import org.agentos.design.TakuTheme
import java.time.LocalDate
import java.time.format.DateTimeFormatter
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

private fun Locale.nativeName() = getDisplayName(this).replaceFirstChar { it.titlecase(this) }

internal fun WizardUi.languagePage() {
    val manager = context.getSystemService(LocaleManager::class.java)!!
    val current = manager.systemLocales[0] ?: Locale.getDefault()
    // The synchronous refresh can precede Android's locale-change activity recreation.
    // Render the selection and its labels from the same committed system locale.
    val localized = if (context.resources.configuration.locales[0] == current) context
        else context.createConfigurationContext(Configuration().apply { setLocale(current) })
    // Only languages Taku OS supports end to end (Home, onboarding, Agent, Memory, Surf, Settings).
    // Add a language here once all of them are translated.
    val languages = listOf("en-US", "en-GB", "zh-CN")
        .map(Locale::forLanguageTag)
    fun applyLanguage(locale: Locale) {
        if (!active || current == locale) return
        saveSetting {
            // LocalePicker updates the system configuration (including userSetLocale) and backup,
            // not just the wizard resources. It is hidden from the standalone development SDK.
            Class.forName("com.android.internal.app.LocalePicker")
                .getMethod("updateLocales", LocaleList::class.java).invoke(null, LocaleList(locale))
            manager.systemLocales[0] == locale
        }
    }

    header(localized.getString(R.string.setup_lang), localized.getString(R.string.setup_lang_note))
    // Keep these choices even when the active system locale is outside this list.
    // Only an explicit selection changes that locale.
    group(bottomGap = 0) {
        languages.forEach { locale ->
            row(locale.nativeName(), selected = locale == current) { applyLanguage(locale) }
        }
    }
    action(localized.getString(R.string.setup_continue)) { next() }
}

private fun WizardUi.global(key: String, fallback: Int = 0) =
    Settings.Global.getInt(context.contentResolver, key, fallback) != 0

private fun WizardUi.setGlobal(key: String, enabled: Boolean) =
    Settings.Global.putInt(context.contentResolver, key, if (enabled) 1 else 0) && global(key) == enabled

private fun WizardUi.pickZone() {
    showZoneSheet { id ->
        saveSetting {
            // Choosing a zone by hand is a manual setting, as in Settings: automatic goes off first.
            if (global(Settings.Global.AUTO_TIME_ZONE, 1) && !setGlobal(Settings.Global.AUTO_TIME_ZONE, false)) {
                return@saveSetting false
            }
            context.getSystemService(AlarmManager::class.java)!!.setTimeZone(id)
            TimeZone.setDefault(null)
            TimeZone.getDefault().id == id
        }
    }
}

// Match Settings' DatePreferenceController. TimeDetectorHelper is a platform API
// absent from the public SDK used for the standalone development APK.
private fun manualDateYears(): IntRange = try {
    val type = Class.forName("android.app.timedetector.TimeDetectorHelper")
    val helper = type.getField("INSTANCE").get(null)
    val first = type.getMethod("getManualDateSelectionYearMin").invoke(helper) as Int
    val last = type.getMethod("getManualDateSelectionYearMax").invoke(helper) as Int
    first..last
} catch (_: ReflectiveOperationException) {
    // Pinned Lineage 24 policy when running without platform API access.
    2015..(if (Build.SUPPORTED_32_BIT_ABIS.isEmpty()) 2100 else 2037)
}

private fun WizardUi.dateWarning(years: IntRange) {
    val format = DateFormat.getLongDateFormat(context)
    fun day(year: Int, month: Int, day: Int) = format.format(Calendar.getInstance().apply {
        clear()
        set(year, month, day)
    }.time)
    confirm(text(R.string.setup_check_date), text(R.string.setup_date_error,
        day(years.first, Calendar.JANUARY, 1), day(years.last, Calendar.DECEMBER, 31)),
        text(R.string.setup_edit_date)) { pickTime(true) }
}

// Use only the public NumberPicker API. Keep OEM controls intact when there are no wheels.
private fun WizardUi.styleTimeWheels(view: View): Boolean {
    if (view is NumberPicker) {
        val sp = if (view.maxValue == 1) 20f else 28f
        view.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, view.resources.displayMetrics)
        view.setTextColor(colors.labelsPrimary)
        view.selectionDividerHeight = 0
        return true
    }
    var found = false
    if (view is ViewGroup) for (i in 0 until view.childCount) {
        if (styleTimeWheels(view.getChildAt(i))) found = true
    }
    return found
}

private fun WizardUi.pickTime(date: Boolean) {
    val theme = ContextThemeWrapper(dialogContext, R.style.SetupPicker)
    val summary = label("", TakuText.BODY_16_24, context.getColor(R.color.setup_picker_secondary)).apply {
        gravity = Gravity.CENTER_VERTICAL or Gravity.END
        minimumHeight = dp(48)
    }
    val viewportContent = FrameLayout(theme).apply {
        minimumHeight = dp(if (date) 378 else 278)
    }
    fun center(view: View, width: Int = WRAP_CONTENT) {
        viewportContent.addView(view, FrameLayout.LayoutParams(width, WRAP_CONTENT, Gravity.CENTER))
    }
    fun scrollWheels(view: View) = HorizontalScrollView(dialogContext).apply {
        isFillViewport = true
        isHorizontalScrollBarEnabled = false
        addView(view, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER_VERTICAL))
    }
    val picker = if (date) {
        val locale = context.resources.configuration.locales[0]
        val format = DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, "MMMEd"), locale)
        // Preserve the platform calendar's browsing range. Done checks the device's manual date policy.
        SetupMonthView(this, LocalDate.now(), LocalDate.of(1900, 1, 1), LocalDate.of(2100, 12, 31)) { day ->
            summary.text = format.format(day)
        }.also { calendar ->
            summary.text = format.format(calendar.selectedDate)
            center(calendar, MATCH_PARENT)
        }
    } else TimePicker(theme).apply {
        val now = Calendar.getInstance()
        val format = DateFormat.getTimeFormat(context)
        setIs24HourView(DateFormat.is24HourFormat(context))
        hour = now[Calendar.HOUR_OF_DAY]
        minute = now[Calendar.MINUTE]
        summary.text = format.format(now.time)
        setOnTimeChangedListener { _, h, m ->
            val changed = (now.clone() as Calendar).apply { set(Calendar.HOUR_OF_DAY, h); set(Calendar.MINUTE, m) }
            summary.text = format.format(changed.time)
        }
        if (resources.configuration.fontScale <= 1.15f && styleTimeWheels(this)) {
            viewportContent.addView(View(theme).apply {
                background = TakuShapes.fill(theme, theme.getColor(R.color.setup_picker_selection), 21f)
            }, FrameLayout.LayoutParams(MATCH_PARENT, dp(60), Gravity.CENTER))
        }
        center(this)
    }
    val sheet = TakuBottomSheet(dialogContext)
    val content = LinearLayout(dialogContext).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(14), dp(20), dp(24))
        addView(View(context).apply {
            background = TakuShapes.fill(context, context.getColor(R.color.setup_picker_handle), 2f)
        }, LinearLayout.LayoutParams(dp(40), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        val title = label(text(if (date) R.string.setup_select_date else R.string.setup_select_time), TakuText.TITLE_24).apply {
            transformationMethod = null
            isAccessibilityHeading = true
        }
        val heading = LinearLayout(context).apply {
            isBaselineAligned = false
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 192f).apply { marginEnd = dp(8) })
            addView(summary, LinearLayout.LayoutParams(0, WRAP_CONTENT, 148f))
        }
        addView(heading, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(12)
            bottomMargin = dp(13)
        })
        addView(TakuDivider(context), MATCH_PARENT, dp(1))
    }
    // Only the platform wheels may scroll horizontally. The month always fills
    // the width from the first to the seventh column, including on narrow screens.
    val viewport = ScrollView(dialogContext).apply {
        addView(if (date) viewportContent else scrollWheels(viewportContent), MATCH_PARENT, WRAP_CONTENT)
    }
    content.addView(viewport, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1f).apply {
        if (date) {
            // 350dp month grid, 348dp header and footer on a 412dp artboard.
            marginStart = -dp(1)
            marginEnd = -dp(1)
            topMargin = dp(4)
        } else {
            topMargin = dp(12)
            bottomMargin = dp(16)
        }
    })
    val cancel = sheet.cancelButton.apply {
        text = getContext().getString(R.string.setup_cancel)
        size = TakuButtonSize.COMFORTABLE
    }
    val done = TakuButton(dialogContext).apply {
        size = TakuButtonSize.COMFORTABLE
        text = getContext().getString(R.string.setup_done)
        setOnClickListener {
            if (!active || !sheet.isShowing) return@setOnClickListener
            if (picker is TimePicker && !picker.validateInput()) return@setOnClickListener
            picker.clearFocus()
            // Capture the other part at confirmation, even after a minute tick or midnight.
            // A date or time chosen here is manual even if automatic time was on.
            val automatic = false
            val years = manualDateYears()
            val target = manualTimeTarget(automatic, Calendar.getInstance(), years) {
                if (picker is SetupMonthView) {
                    val day = picker.selectedDate
                    set(day.year, day.monthValue - 1, day.dayOfMonth)
                } else if (picker is TimePicker) {
                    set(Calendar.HOUR_OF_DAY, picker.hour)
                    set(Calendar.MINUTE, picker.minute)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
            }
            if (target == null && !automatic) {
                if (date) {
                    sheet.dismiss()
                    dateWarning(years)
                } else message(this@pickTime.text(R.string.setup_save_failed))
                return@setOnClickListener
            }
            sheet.dismiss()
            saveSetting {
                if (target == null) return@saveSetting false
                if (global(Settings.Global.AUTO_TIME, 1) && !setGlobal(Settings.Global.AUTO_TIME, false)) {
                    return@saveSetting false
                }
                context.getSystemService(AlarmManager::class.java)!!.setTime(target)
                abs(target - System.currentTimeMillis()) < 5000
            }
        }
    }
    // Keep the calendar viewport tall on short screens. Stack only when the
    // actual localized labels (including button padding) need the extra width.
    val actions = LinearLayout(dialogContext)
    val sheetWidth = minOf(dp(388), context.resources.displayMetrics.widthPixels - 2 * dp(12))
    val actionWidth = (sheetWidth - content.paddingLeft - content.paddingRight - dp(8)) / 2
    val stack = listOf(cancel, done).any { button ->
        button.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        button.measuredWidth > actionWidth
    }
    if (stack) actions.orientation = LinearLayout.VERTICAL
    fun actionParams() = if (stack) LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        else LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
    actions.addView(cancel, actionParams().apply { if (stack) bottomMargin = dp(8) else marginEnd = dp(8) })
    actions.addView(done, actionParams())
    content.addView(actions, MATCH_PARENT, WRAP_CONTENT)
    sheet.setPickerContent(content, context.getColor(R.color.setup_picker_surface),
        widthDp = 388f, sideInsetDp = 12f, radiusDp = 36f)
    dialog(sheet)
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
        // 05: the rows are always editable. A manual choice turns the matching automatic setting off.
        zoneRow = valueRow(text(R.string.setup_zone), zoneCity(zone.id), true) { pickZone() }
        dateRow = valueRow(text(R.string.setup_date), DateFormat.getLongDateFormat(context).format(now), true) {
            pickTime(true)
        }
        timeRow = valueRow(text(R.string.setup_clock), DateFormat.getTimeFormat(context).format(now), true) {
            pickTime(false)
        }
    }
    group {
        toggle(text(R.string.setup_24), DateFormat.is24HourFormat(context)) {
            saveSetting {
                val saved = Settings.System.putString(context.contentResolver, Settings.System.TIME_12_24,
                    if (it) "24" else "12") && DateFormat.is24HourFormat(context) == it
                if (saved) announceTimeFormat()
                saved
            }
        }
    }
    // Android owns these two settings. Keep both controls below the design groups to switch back.
    group {
        toggle(text(R.string.setup_auto_zone), autoZone) {
            saveSetting { setGlobal(Settings.Global.AUTO_TIME_ZONE, it) }
        }
        toggle(text(R.string.setup_auto_clock), autoTime) {
            saveSetting { setGlobal(Settings.Global.AUTO_TIME, it) }
        }
    }
    // Update just the displayed values. Rebuilding the page on a minute boundary
    // would dismiss an open picker, move accessibility focus and lose scroll position.
    val tick = object : Runnable {
        override fun run() {
            if (!active) return
            val date = Date()
            zoneRow.setDisplayedValue(zoneCity(TimeZone.getDefault().id))
            dateRow.setDisplayedValue(DateFormat.getLongDateFormat(context).format(date))
            timeRow.setDisplayedValue(DateFormat.getTimeFormat(context).format(date))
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
    group(bottomGap = 20) {
        toggle(text(R.string.setup_share), Settings.Secure.getInt(resolver, key, 0) == 1,
            text(R.string.setup_share_note)) { enabled ->
            val value = if (enabled) 1 else 0
            saveSetting { Settings.Secure.putInt(resolver, key, value) && Settings.Secure.getInt(resolver, key) == value }
        }
    }
    caption(text(R.string.setup_policy_local), after = 40)
    group {
        row(text(R.string.setup_policy), text(R.string.setup_policy_detail)) {
            val policy = newDialog()
            policy.setContent(text(R.string.setup_policy), text(R.string.setup_policy_note),
                "", text(R.string.setup_done), Runnable { policy.dismiss() })
            policy.cancelButton.visibility = View.GONE
            dialog(policy)
        }
    }
    action(text(R.string.setup_continue)) { next() }
}

/**
 * Settings follows a 12/24-hour change with ACTION_TIME_CHANGED and EXTRA_TIME_PREF_24_HOUR_FORMAT,
 * which updates the time format of running apps. Only the system UID may send it, so TakuAssistant
 * (system UID) re-announces the stored value. Without it, clocks still update at the next minute.
 */
private fun WizardUi.announceTimeFormat() {
    val intent = Intent("org.agentos.assistant.action.ANNOUNCE_TIME_FORMAT")
        .setClassName("org.agentos.assistant", "org.agentos.assistant.TimeFormatReceiver")
    runCatching { context.sendBroadcast(intent) }
        .onFailure { Log.w("TakuSetupWizard", "Time format announcement unavailable", it) }
}


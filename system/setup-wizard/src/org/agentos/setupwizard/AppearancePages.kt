// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.UiModeManager
import android.content.Context
import android.content.om.OverlayManager
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.icu.text.TimeZoneNames
import android.os.Bundle
import android.os.Process
import android.os.UserHandle
import android.provider.Settings
import android.text.TextUtils
import android.text.format.DateFormat
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import org.agentos.design.TakuButton
import org.agentos.design.TakuButtonHierarchy
import org.agentos.design.TakuButtonSize
import org.agentos.design.TakuColors
import org.agentos.design.TakuIcon
import org.agentos.design.TakuIcons
import org.agentos.design.TakuListRow
import org.agentos.design.TakuListRowType
import org.agentos.design.TakuPalette
import org.agentos.design.TakuRadius
import org.agentos.design.TakuShapes
import org.agentos.design.TakuText
import org.agentos.design.TakuTheme
import java.util.TimeZone
import kotlin.math.roundToInt

// Use the same per-user provider and keys as LineageSettings. A stock AVD lacks
// this provider, so do not offer a switch backed by a local preference there.
private enum class LineageFlag(val table: String, val key: String, val default: Boolean) {
    BLACK("secure", "berry_black_theme", false),
    HINT("system", "navigation_bar_hint", true);

    fun read(context: Context): Boolean? {
        return try {
            val provider = context.packageManager.resolveContentProvider(
                "lineagesettings", PackageManager.MATCH_SYSTEM_ONLY)
            if (provider?.packageName != "org.lineageos.lineagesettings") return null
            val result = context.contentResolver.call("lineagesettings", "GET_$table", key, null)
                ?: return null
            result.getString("value")?.let { it == "1" } ?: default
        } catch (error: RuntimeException) {
            Log.w("TakuSetupWizard", "Cannot read $key", error)
            null
        }
    }

    fun editableValue(context: Context): Boolean? {
        val permission = if (this == BLACK) "lineageos.permission.WRITE_SECURE_SETTINGS"
            else "lineageos.permission.WRITE_SETTINGS"
        return if (context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) read(context) else null
    }

    fun save(context: Context, enabled: Boolean) {
        if (checkNotNull(editableValue(context)) == enabled) return
        val extras = Bundle().apply { putString("value", if (enabled) "1" else "0") }
        context.contentResolver.call("lineagesettings", "PUT_$table", key, extras)
        check(read(context) == enabled) { "Could not apply $key" }
    }
}

private const val GESTURES = "com.android.internal.systemui.navbar.gestural"
private const val BUTTONS = "com.android.internal.systemui.navbar.threebutton"

// These methods are platform APIs on the image but absent from the host SDK.
// Never write Secure.navigation_mode directly: SystemUI derives it from the overlay.
private fun Context.navigationOverlay(name: String): Boolean? {
    val manager = getSystemService(OverlayManager::class.java) ?: return null
    return try {
        val info = manager.javaClass.getMethod("getOverlayInfo", String::class.java, UserHandle::class.java)
            .invoke(manager, name, Process.myUserHandle()) ?: return null
        if (!info.javaClass.getField("isMutable").getBoolean(info)) return null
        info.javaClass.getMethod("isEnabled").invoke(info) as Boolean
    } catch (error: Exception) {
        Log.w("TakuSetupWizard", "Cannot inspect $name", error)
        null
    }
}

internal fun usesGestureNavigation(context: Context): Boolean {
    // An overlay transaction is synchronous. SystemUI's settings update can trail it.
    if (context.navigationOverlay(GESTURES) == true) return true
    if (context.navigationOverlay(BUTTONS) == true) return false
    return Settings.Secure.getInt(context.contentResolver, "navigation_mode", 0) == 2
}

private fun Context.setNavigation(gestures: Boolean) {
    val manager = checkNotNull(getSystemService(OverlayManager::class.java))
    val name = if (gestures) GESTURES else BUTTONS
    manager.javaClass.getMethod("setEnabledExclusiveInCategory", String::class.java, UserHandle::class.java)
        .invoke(manager, name, Process.myUserHandle())
    check(navigationOverlay(name) == true) { "Could not enable $name" }
}

// Keep previews local until the action button. A mode change recreates resources,
// so never apply a mode on a preview tap or when simply navigating back.
private fun WizardUi.applyAppearance(label: String, save: () -> Unit) {
    action(label) {
        try {
            save()
        } catch (error: Exception) {
            Log.w("TakuSetupWizard", "Appearance settings unavailable", error)
            confirm(text(R.string.appearance_error), text(R.string.appearance_error_detail),
                text(R.string.setup_skip)) { next() }
            return@action
        }
        next()
    }
}

// Animate the whole row for page entry and the preview itself for N03. Their alpha
// tracks can overlap when a selection changes during entry.
private fun WizardUi.addPreview(preview: View, previewWidth: Int = WRAP_CONTENT, previewHeight: Int = WRAP_CONTENT) {
    body.addView(FrameLayout(context).apply {
        addView(preview, previewWidth, previewHeight)
    }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { gravity = Gravity.CENTER_HORIZONTAL })
}

internal fun WizardUi.themePage() {
    header(text(R.string.appearance_theme_title), text(R.string.appearance_theme_subtitle), firstContentY = 276)
    val manager = context.getSystemService(UiModeManager::class.java)
    val dark = TakuTheme.isDark(context)
    val pureBlack = LineageFlag.BLACK.editableValue(context)
    val preview = ThemeCard(this)
    addPreview(preview)
    gap(36)
    val selection = AppearanceSelection(dark, dark && pureBlack == true)
    appearanceControls(preview, selection, R.string.appearance_dark, R.string.appearance_light,
        R.string.appearance_black.takeIf { pureBlack != null }, manager != null) {
        preview.render(selection.first, selection.option)
    }
    applyAppearance(text(R.string.setup_continue)) {
        // A previous attempt may have set the mode before saving pure black failed.
        val currentDark = when (manager?.nightMode) {
            UiModeManager.MODE_NIGHT_YES -> true
            UiModeManager.MODE_NIGHT_NO -> false
            else -> TakuTheme.isDark(context)
        }
        // An explicit choice replaces an automatic or scheduled mode even when it matches the
        // current appearance: Light chosen in daylight must not turn dark at night.
        val mode = if (selection.first) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
        if (manager != null && manager.nightMode != mode) {
            manager.nightMode = mode
            check(manager.nightMode == mode)
        }
        if (pureBlack != null && (currentDark || selection.first)) LineageFlag.BLACK.save(context, selection.option)
    }
}

internal fun WizardUi.navigationPage() {
    val initialGestures = usesGestureNavigation(context)
    fun instructions(gestures: Boolean) = text(if (gestures) R.string.appearance_swipe else R.string.appearance_tap)
    val subtitle = checkNotNull(header(text(R.string.appearance_nav_title), instructions(initialGestures),
        firstContentY = 284))
    subtitle.minLines = 2
    val hint = LineageFlag.HINT.editableValue(context)
    val selection = AppearanceSelection(initialGestures, initialGestures && hint == false)
    val canSwitch = context.navigationOverlay(GESTURES) != null && context.navigationOverlay(BUTTONS) != null &&
        context.checkSelfPermission("android.permission.CHANGE_OVERLAY_PACKAGES") == PackageManager.PERMISSION_GRANTED
    val preview = NavigationPhone(this)
    addPreview(preview, dp(146), dp(258))
    gap(32)
    appearanceControls(preview, selection, R.string.appearance_gestures, R.string.appearance_buttons,
        R.string.appearance_hide_hint.takeIf { hint != null }, canSwitch) {
        subtitle.text = instructions(selection.first)
        preview.render(selection.first, selection.option)
    }
    applyAppearance(text(R.string.finish_setup)) {
        if (canSwitch && selection.first != usesGestureNavigation(context)) context.setNavigation(selection.first)
        if (hint != null && (initialGestures || selection.first)) LineageFlag.HINT.save(context, !selection.option)
    }
}

private val colorEase = PathInterpolator(.25f, .1f, .25f, 1f)

private class ThemeCard(private val ui: WizardUi) : LinearLayout(ui.context) {
    private fun dp(value: Int) = TakuTheme.dpInt(context, value.toFloat())

    private val surface = TakuShapes.fill(context, Color.TRANSPARENT, 32f)
    private val weather = LinearLayout(context)
    private val clock = TextClock(context)
    private val date = TextClock(context)
    private val sun = ImageView(context)
    private val temperature = TextView(context)
    private val forecast = TextView(context)
    private var transition: ValueAnimator? = null

    init {
        orientation = VERTICAL
        background = surface
        // The 08H preview is 318 × 238 with the weather card at (16, 123).
        // Let either card grow when the user requests larger type.
        minimumWidth = dp(318)
        minimumHeight = dp(238)
        setPadding(dp(16), dp(22), dp(16), dp(16))
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        val locale = resources.configuration.locales[0]
        clock.format12Hour = "h:mm"
        clock.format24Hour = "HH:mm"
        val pattern = DateFormat.getBestDateTimePattern(locale, "EEEEMMMd")
        date.format12Hour = pattern
        date.format24Hour = pattern
        TakuTheme.text(clock, TakuText.EMPHASIS_40)
        TakuTheme.text(date, TakuText.BODY_14)
        // Derive the gaps from adjacent 08H edges so dp rounding does not stack up.
        var previousBottom = paddingTop
        fun line(view: TextView, width: Int, height: Int, top: Int) {
            view.gravity = Gravity.CENTER_VERTICAL
            view.minimumHeight = dp(height)
            view.maxWidth = dp(width)
            view.maxLines = 1
            view.ellipsize = TextUtils.TruncateAt.END
            // TextView's single line can exceed the requested line height. Center
            // that extra leading around the design line, without clipping the glyphs.
            val leading = (view.paint.getFontMetricsInt(null) - view.lineHeight).coerceAtLeast(0)
            addView(view, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                topMargin = dp(top) - previousBottom - leading / 2
                bottomMargin = -(leading - leading / 2)
                marginStart = dp(8)
            })
            previousBottom = dp(top) + dp(height)
        }
        line(clock, 200, 48, 22)
        line(date, 240, 20, 76)

        weather.orientation = VERTICAL
        weather.minimumHeight = dp(99)
        weather.setPadding(dp(18), dp(16), dp(18), dp(16))
        val conditions = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(30)
            isBaselineAligned = false
        }
        sun.setImageResource(R.drawable.appearance_sun)
        conditions.addView(sun, LayoutParams(dp(24), dp(24)))
        // Illustrative conditions only. Use the selected time zone, never location or a network request.
        temperature.text = "23°"
        TakuTheme.text(temperature, TakuText.TITLE_24_COMPACT)
        conditions.addView(temperature, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(12) })
        weather.addView(conditions, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val zone = TimeZone.getDefault()
        val city = TimeZoneNames.getInstance(locale).getExemplarLocationName(zone.id)
            ?: zone.getDisplayName(false, TimeZone.SHORT, locale)
        forecast.text = context.getString(R.string.appearance_sunny, city)
        forecast.maxWidth = dp(240)
        forecast.maxLines = 1
        forecast.ellipsize = TextUtils.TruncateAt.END
        forecast.minimumHeight = dp(22)
        forecast.gravity = Gravity.CENTER_VERTICAL
        TakuTheme.text(forecast, TakuText.BODY_16)
        weather.addView(forecast, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        addView(weather, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(123) - previousBottom })
    }

    fun render(dark: Boolean, black: Boolean) {
        val colors = if (dark) TakuColors.DARK else TakuColors.LIGHT
        val target = if (black) TakuPalette.BLACK_A100 else colors.backgroundsPrimary
        transition?.cancel()
        // Only animate the dark ↔ pure-black surface. A light/dark change
        // replaces foreground and background together to keep the text legible.
        if (!dark || surface.color == Color.TRANSPARENT || surface.color == TakuColors.LIGHT.backgroundsPrimary ||
            !ui.motionEnabled) {
            surface.color = target
        } else {
            transition = ValueAnimator.ofArgb(surface.color, target).apply {
                duration = 400
                interpolator = colorEase
                addUpdateListener { surface.color = it.animatedValue as Int }
                start()
            }
        }
        weather.background = TakuShapes.fill(context, colors.fillsControlBackground, TakuRadius.CARDS_AND_MENUS)
        clock.setTextColor(colors.labelsPrimary)
        date.setTextColor(colors.labelsSecondary)
        temperature.setTextColor(colors.labelsPrimary)
        sun.setColorFilter(colors.iconsPrimary)
        forecast.setTextColor(colors.labelsSecondary)
    }

    override fun onDetachedFromWindow() {
        transition?.cancel()
        super.onDetachedFromWindow()
    }
}

// N06–08. Paint both hints on one decorative layer so the looping demo never
// moves an accessibility node or keeps running behind another screen.
private class NavigationHints(private val ui: WizardUi) : View(ui.context) {
    private val ease = Curve(.42f, 0f, .58f, 1f)
    private val density = resources.displayMetrics.density
    private val arrow = TakuIcons.drawable(context, TakuIcon.ARROW_UP, ui.colors.labelsPrimary, 28f)
    private val finger = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ui.colors.accentsBrand }
    private var start = 0L
    var gestures = true
        set(value) {
            if (value == field) return
            field = value
            start = ui.motion.time
            invalidate()
        }

    init {
        ui.motion.loop({ invalidate() }, { invalidate() })
    }

    override fun onDraw(canvas: Canvas) {
        val x = width / 2f
        val t = cycle(ui.motion.time - start, 0, if (gestures) 2400 else 1900)
        fun step(from: Float, to: Float) = ease((t - from) / (to - from))
        if (gestures && arrow != null) {
            val rise = if (ui.motionEnabled) step(0f, .25f) else 1f
            val exit = if (ui.motionEnabled) step(.5f, .7f) else 0f
            val dy = if (ui.motionEnabled) -6f * rise - 20f * exit else 0f
            arrow.alpha = ((rise - exit) * 255).roundToInt()
            canvas.save()
            canvas.translate(x - arrow.bounds.width() / 2f, (162f + dy) * density)
            arrow.draw(canvas)
            canvas.restore()
        }
        if (!ui.motionEnabled) return
        val scale: Float
        val y: Float
        if (gestures) {
            val appear = step(0f, .18f)
            val move = step(.18f, .69f)
            val fade = step(.69f, .85f)
            finger.alpha = ((appear - .1f * move - .9f * fade) * 255).roundToInt()
            scale = mix(.4f, 1f, appear)
            y = 228f + 3f * (1f - appear) - 65f * move - 4f * fade
        } else {
            val tap = step(0f, .4f) - step(.6f, 1f)
            finger.alpha = (.85f * tap * 255).roundToInt()
            scale = mix(2f, 1.3f, tap)
            y = 230f
        }
        canvas.drawCircle(x, y * density, 8f * scale * density, finger)
    }
}

private class NavigationPhone(private val ui: WizardUi) : FrameLayout(ui.context) {
    private val ink = TakuColors.LIGHT.labelsPrimary
    private val keys = FrameLayout(context)
    private val hints = NavigationHints(ui)
    private val handle = View(context)
    private val home = View(context)
    private val brand = TakuColors.LIGHT.accentsBrand
    private val reduced = { !ui.motionEnabled }
    private var pressedUntil = 0L

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        // 13.3: tapping the 3-button preview presses its Home key, then returns to 13.1 after 400 ms.
        setOnClickListener { press() }
        background = TakuShapes.fill(context, ink, 25f)
        val display = FrameLayout(context).apply {
            background = TakuShapes.fill(context, ink, 21f)
            clipToOutline = true
            addView(ImageView(context).apply {
                setImageResource(R.drawable.setup_sky)
                scaleType = ImageView.ScaleType.CENTER_CROP
            }, MATCH_PARENT, MATCH_PARENT)
        }
        addView(display, LayoutParams(ui.dp(138), ui.dp(250), Gravity.CENTER))
        fun at(width: Int, height: Int, top: Int, x: Int = 0) =
            LayoutParams(ui.dp(width), ui.dp(height), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = ui.dp(top)
                leftMargin = ui.dp(x)
            }
        fun pill(fill: Int, radius: Float = TakuRadius.FULL) =
            View(context).apply { background = TakuShapes.fill(context, fill, radius) }

        display.addView(pill(ink), at(32, 9, 6))
        display.addView(ui.dots("star", 42), at(42, 42, 86))
        handle.background = TakuShapes.fill(context, ink, TakuRadius.FULL)
        display.addView(handle, at(54, 4, 238))
        keys.addView(ImageView(context).apply {
            TakuIcons.apply(this, TakuIcon.CHEVRON_LEFT, ink, 24f)
            scaleType = ImageView.ScaleType.FIT_XY
        }, at(18, 24, 219, -44))
        home.background = TakuShapes.fill(context, ink, TakuRadius.FULL)
        keys.addView(home, at(12, 12, 224))
        keys.addView(pill(ink, 4f), at(12, 12, 224, 38))
        display.addView(keys, MATCH_PARENT, MATCH_PARENT)
        display.addView(hints, MATCH_PARENT, MATCH_PARENT)
    }

    fun render(gestures: Boolean, hideHint: Boolean) {
        handle.visibility = if (gestures && !hideHint) VISIBLE else GONE
        keys.visibility = if (gestures) GONE else VISIBLE
        isClickable = !gestures
        hints.gestures = gestures
    }

    private fun press() {
        if (keys.visibility != VISIBLE) return
        val now = android.os.SystemClock.uptimeMillis()
        if (now < pressedUntil) return
        pressedUntil = now + PRESS_MS
        home.background = TakuShapes.fill(context, brand, TakuRadius.FULL)
        if (!reduced()) home.animate().scaleX(1.35f).scaleY(1.35f).setDuration(PRESS_MS / 4).start()
        postDelayed({
            home.background = TakuShapes.fill(context, ink, TakuRadius.FULL)
            home.animate().cancel()
            if (reduced()) { home.scaleX = 1f; home.scaleY = 1f }
            else home.animate().scaleX(1f).scaleY(1f).setDuration(PRESS_MS / 4).start()
        }, PRESS_MS)
    }

    private companion object {
        const val PRESS_MS = 400L
    }
}

private class AppearanceSelection(var first: Boolean, var option: Boolean)

/** The two pages share a moving selection and a switch belonging only to the first choice. */
private fun WizardUi.appearanceControls(
    preview: View,
    selection: AppearanceSelection,
    firstLabel: Int,
    secondLabel: Int,
    optionLabel: Int?,
    canSwitch: Boolean,
    render: () -> Unit,
) {
    val segment = FrameLayout(context).apply {
        background = TakuShapes.fill(context, colors.backgroundsTranslucentPrimary, TakuRadius.FULL)
        setPadding(dp(4), dp(4), dp(4), dp(4))
    }
    val indicator = View(context).apply {
        background = TakuShapes.fill(context, colors.actionsPrimaryBackground, TakuRadius.FULL)
    }
    segment.addView(indicator, FrameLayout.LayoutParams(0, MATCH_PARENT, Gravity.LEFT))
    val buttons = LinearLayout(context)
    segment.addView(buttons, MATCH_PARENT, MATCH_PARENT)
    body.addView(segment, MATCH_PARENT, dp(56))

    val optionBox = FrameLayout(context).apply {
        background = TakuShapes.fill(context, colors.backgroundsTranslucentPrimary, TakuRadius.CARDS_AND_MENUS)
        setPadding(dp(12), 0, dp(12), 0)
        visibility = if (selection.first) View.VISIBLE else View.GONE
    }
    val option = optionLabel?.let { label ->
        val row = TakuListRow(context).apply {
            type = TakuListRowType.TOGGLE
            toggle.motion = setupToggleMotion
            setLabel(text(label))
            checked = selection.option
            filterTouchesWhenObscured = true
            setOnClickListener {
                selection.option = checked
                render()
            }
        }
        optionBox.addView(row, MATCH_PARENT, WRAP_CONTENT)
        body.addView(optionBox, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(24)
            marginStart = -dp(8)
            marginEnd = -dp(8)
        })
        row
    }

    val ease = PathInterpolator(.2f, .78f, .15f, 1f)
    var labelTransitions = listOf<ObjectAnimator>()
    val choices = listOf(firstLabel, secondLabel).mapIndexed { index, label ->
        TakuButton(context).apply {
            setText(label)
            hierarchy = TakuButtonHierarchy.TERTIARY
            size = TakuButtonSize.COMFORTABLE
            isSelected = selection.first == (index == 0)
            filterTouchesWhenObscured = true
            isEnabled = canSwitch || isSelected
            buttons.addView(this, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply {
                if (index == 1) marginStart = dp(4)
            })
        }
    }
    fun TakuButton.labelColor() = when {
        isSelected -> colors.actionsPrimaryForeground
        isEnabled -> colors.labelsPrimary
        else -> colors.labelsPlaceholder
    }
    buttons.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        val selected = choices.first { it.isSelected }
        if (indicator.layoutParams.width != selected.width) {
            indicator.layoutParams = indicator.layoutParams.apply { width = selected.width }
        }
        indicator.translationX = selected.left.toFloat()
        choices.forEach { it.setTextColor(it.labelColor()) }
    }
    choices.forEachIndexed { index, button ->
        button.setOnClickListener {
            if (!active || button.isSelected || !canSwitch) return@setOnClickListener
            selection.first = index == 0
            selection.option = false
            option?.checked = false
            optionBox.visibility = if (selection.first) View.VISIBLE else View.GONE
            labelTransitions.forEach { it.cancel() }
            indicator.animate().cancel()
            preview.animate().cancel()
            choices.forEach { it.isSelected = it === button }
            render()
            if (!motionEnabled) {
                indicator.translationX = button.left.toFloat()
                choices.forEach { it.setTextColor(it.labelColor()) }
                preview.alpha = 1f
                preview.scaleX = 1f
                preview.scaleY = 1f
                return@setOnClickListener
            }
            labelTransitions = choices.map { choice ->
                ObjectAnimator.ofArgb(choice, "textColor", choice.currentTextColor, choice.labelColor())
                    .apply {
                        duration = 340
                        interpolator = colorEase
                        start()
                    }
            }
            indicator.animate().translationX(button.left.toFloat()).setDuration(400).setInterpolator(ease).start()
            if (preview.alpha == 1f) {
                preview.alpha = .5f
                preview.scaleX = .97f
                preview.scaleY = .97f
            }
            preview.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(360).setInterpolator(ease).start()
        }
    }
    onDispose {
        indicator.animate().cancel()
        labelTransitions.forEach { it.cancel() }
        preview.animate().cancel()
    }
    render()
}

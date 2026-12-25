// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.InsetDrawable
import android.os.Build
import android.provider.Settings
import android.content.pm.PackageManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import org.agentos.design.*

private fun WizardUi.hero(image: View, heading: Int, subheading: Int): Pair<Orbit, View> {
    body.gravity = Gravity.CENTER_HORIZONTAL
    val fullWelcome = page == Page.WELCOME && context.resources.configuration.screenHeightDp >= 900
    if (fullWelcome) gap(100) else body.addView(Space(context), LinearLayout.LayoutParams(1, 0, .8f))
    val orbit = orbit(image, true)
    body.addView(orbit)
    gap(if (fullWelcome) 41 else 36)
    val title = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        // Two separate text lines: fade each one directly instead of through an offscreen layer.
        forceHasOverlappingRendering(false)
        addView(label(text(heading), TakuText.EMPHASIS_48).apply {
            gravity = Gravity.CENTER
            isAccessibilityHeading = true
        }, MATCH_PARENT, WRAP_CONTENT)
        addView(label(text(subheading), TakuText.BODY_18_TALL, colors.labelsSecondary).apply {
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(if (fullWelcome) 18 else 16) })
    }
    body.addView(title, MATCH_PARENT, WRAP_CONTENT)
    body.addView(Space(context), LinearLayout.LayoutParams(1, 0, 1f))
    return orbit to title
}

internal fun WizardUi.welcomePage() {
    // 44dp visual within a 48dp touch target, 16dp from the trailing edge.
    val inset = dp(2)
    top.addView(ImageButton(context, null, 0).apply {
        val fill = TakuShapes.fill(context, TakuPalette.NEUTRAL_0, TakuRadius.FULL)
        background = InsetDrawable(fill, inset)
        scaleType = ImageView.ScaleType.CENTER
        setImageResource(R.drawable.setup_info)
        setColorFilter(colors.labelsPrimary)
        contentDescription = text(R.string.setup_info)
        isFocusable = true
        setOnClickListener { activity.show(Page.INFO) }
    }, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END or Gravity.CENTER_VERTICAL)
        .apply { marginEnd = dp(16) - inset })
    val eyes = EyeMark(context).apply { layoutParams = LinearLayout.LayoutParams(dp(114), dp(114)) }
    val (orbit, title) = hero(eyes, R.string.setup_welcome, R.string.setup_intro)
    // Use only the free space above the orbit. Keep the top bar above the scroll
    // view for hit testing, without pushing the welcome artwork down.
    top.translationZ = 1f
    val positionInfo = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        top.translationY = (dp(60) - top.top - inset).coerceIn(0, orbit.top.coerceAtLeast(0)).toFloat()
    }
    content.addOnLayoutChangeListener(positionInfo)
    onDispose { content.removeOnLayoutChangeListener(positionInfo) }
    action(text(R.string.setup_start)) { next() }
    val utilities = LinearLayout(context).apply {
        gravity = Gravity.CENTER
        isBaselineAligned = false
        val side = if (resources.configuration.screenWidthDp >= 400 && resources.configuration.fontScale <= 1f) dp(20) else 0
        setPadding(side, 0, side, 0)
    }
    fun utility(id: Int, icon: Int, click: () -> Unit) {
        utilities.addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            isFocusable = true
            contentDescription = text(id)
            setOnClickListener { click() }
            addView(ImageView(context).apply {
                setImageResource(icon)
                setColorFilter(colors.labelsSolid)
            }, dp(18), dp(18))
            addView(label(text(id), TakuText.BODY_14).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8) })
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
            if (utilities.childCount != 0) marginStart = dp(16)
        })
    }
    utility(R.string.setup_access, R.drawable.setup_accessibility) { activity.show(Page.ACCESS) }
    val emergency = Intent("com.android.phone.EmergencyDialer.DIAL")
    if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_CALLING)) {
        utility(R.string.setup_emergency, R.drawable.setup_emergency) {
            // 01.5: the dialog keeps the user on Welcome, where the emergency call stays one tap away.
            if (!launch(emergency)) {
                confirm(text(R.string.setup_call_failed), text(R.string.setup_call_failed_hint),
                    text(R.string.setup_go_back), negative = text(R.string.setup_close)) { }
            }
        }
    }
    footer.addView(utilities, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        topMargin = dp(if (tallScreen) 20 else 4)
    })
    welcome = WelcomeMotion(this, eyes, orbit, title)
}

internal fun WizardUi.infoPage() {
    header(text(R.string.setup_info), text(R.string.setup_info_hint))
    group {
        // Development emulator builds put a distribution name in MODEL.
        val model = if (Build.MODEL.contains("lineage", ignoreCase = true)) Build.DEVICE else Build.MODEL
        valueRow(text(R.string.setup_model), model)
        valueRow(text(R.string.setup_os), "Taku OS")
        // 01.1: Device / System / Serial number. The serial needs READ_PRIVILEGED_PHONE_STATE.
        val serial = runCatching { Build.getSerial() }.getOrNull()
            ?.takeIf { it.isNotBlank() && it != Build.UNKNOWN } ?: text(R.string.setup_serial_unavailable)
        valueRow(text(R.string.setup_serial), serial)
    }
    action(text(R.string.setup_done)) { back() }
}

internal fun WizardUi.accessPage() {
    header(text(R.string.setup_access), text(R.string.setup_access_note))
    group {
        toggle(text(R.string.setup_large), context.resources.configuration.fontScale > 1f) { large ->
            saveSetting {
                val scale = if (large) 1.3f else 1f
                val resolver = context.contentResolver
                Settings.System.putFloat(resolver, Settings.System.FONT_SCALE, scale) &&
                    Settings.System.getFloat(resolver, Settings.System.FONT_SCALE) == scale
            }
        }
    }
    // Figma 01.2 offers Larger text only. Instead of opening Android's accessibility settings,
    // the options a user may need to get through setup are here, as the same system settings
    // Android's accessibility page writes. Lineage ships no screen reader.
    group {
        for (option in AccessOption.entries) {
            toggle(text(option.label), option.read(context)) { enabled ->
                saveSetting { option.write(context, enabled) && option.read(context) == enabled }
            }
        }
    }
    action(text(R.string.setup_done)) { back() }
}

/** Accessibility settings exactly as Android's accessibility page stores them. */
internal enum class AccessOption(val label: Int) {
    MAGNIFICATION(R.string.setup_access_magnify),
    BOLD(R.string.setup_access_bold),
    CONTRAST(R.string.setup_access_contrast),
    INVERSION(R.string.setup_access_invert),
    NO_ANIMATIONS(R.string.setup_access_animations);

    fun read(context: android.content.Context): Boolean {
        val resolver = context.contentResolver
        return when (this) {
            MAGNIFICATION -> Settings.Secure.getInt(resolver, "accessibility_display_magnification_enabled", 0) == 1
            BOLD -> Settings.Secure.getInt(resolver, "font_weight_adjustment", 0) >= BOLD_ADJUSTMENT
            CONTRAST -> Settings.Secure.getInt(resolver, "high_text_contrast_enabled", 0) == 1
            INVERSION -> Settings.Secure.getInt(resolver, "accessibility_display_inversion_enabled", 0) == 1
            NO_ANIMATIONS -> ANIMATION_SCALES.all { Settings.Global.getFloat(resolver, it, 1f) == 0f }
        }
    }

    fun write(context: android.content.Context, enabled: Boolean): Boolean {
        val resolver = context.contentResolver
        val on = if (enabled) 1 else 0
        return when (this) {
            MAGNIFICATION -> Settings.Secure.putInt(resolver, "accessibility_display_magnification_enabled", on)
            BOLD -> Settings.Secure.putInt(resolver, "font_weight_adjustment", if (enabled) BOLD_ADJUSTMENT else 0)
            CONTRAST -> Settings.Secure.putInt(resolver, "high_text_contrast_enabled", on)
            INVERSION -> Settings.Secure.putInt(resolver, "accessibility_display_inversion_enabled", on)
            NO_ANIMATIONS -> ANIMATION_SCALES.all { Settings.Global.putFloat(resolver, it, if (enabled) 0f else 1f) }
        }
    }

    private companion object {
        // Settings' bold text: FontStyle.FONT_WEIGHT_BOLD - FONT_WEIGHT_NORMAL.
        const val BOLD_ADJUSTMENT = 300
        val ANIMATION_SCALES = listOf(Settings.Global.WINDOW_ANIMATION_SCALE,
            Settings.Global.TRANSITION_ANIMATION_SCALE, Settings.Global.ANIMATOR_DURATION_SCALE)
    }
}

internal fun WizardUi.readyPage() {
    val gestures = usesGestureNavigation(context)
    val star = breathe(dots("star", 116), 4100)
    val (orbit, title) = hero(star, R.string.setup_ready, R.string.setup_ready_note)
    val hint = if (gestures) R.string.setup_swipe else R.string.setup_home
    action(text(hint)) { activity.complete() }
    val icon = ImageView(context).apply {
        if (gestures) TakuIcons.apply(this, TakuIcon.ARROW_UP, colors.labelsPrimary, 30f)
        else background = TakuShapes.fill(context, Color.TRANSPARENT, TakuRadius.FULL, colors.labelsPrimary, 2f)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        filterTouchesWhenObscured = true
        setOnClickListener { if (active) activity.complete() }
    }
    icon.layoutParams = LinearLayout.LayoutParams(dp(30), dp(30)).apply { gravity = Gravity.CENTER_HORIZONTAL }
    footer.addView(breathe(icon, 1550), 0)
    animateFrames(840) {
        title.alpha = phase(it, 0, 840)
        title.translationY = dp(30) * (1 - title.alpha)
    }
    animateFrames(1000) {
        orbit.alpha = phase(it, 0, 1000)
        orbit.scaleX = mix(.6f, 1f, orbit.alpha)
        orbit.scaleY = orbit.scaleX
        orbit.rotation = -30 * (1 - orbit.alpha)
    }
    animateFrames(880) {
        footer.alpha = phase(it, 0, 880)
        footer.translationY = dp(28) * (1 - footer.alpha)
    }
    finishGesture = FinishGesture(this, gestures)
}

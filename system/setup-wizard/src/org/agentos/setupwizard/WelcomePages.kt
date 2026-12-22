// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.provider.Settings
import android.content.pm.PackageManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import org.agentos.design.*

private fun WizardUi.hero(image: View, heading: Int, subheading: Int): Pair<Orbit, View> {
    body.gravity = Gravity.CENTER_HORIZONTAL
    body.addView(Space(context), LinearLayout.LayoutParams(1, 0, .8f))
    val orbit = orbit(image, true)
    body.addView(orbit)
    gap(36)
    val title = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(label(text(heading), TakuText.EMPHASIS_48).apply {
            gravity = Gravity.CENTER
            isAccessibilityHeading = true
        }, MATCH_PARENT, WRAP_CONTENT)
        addView(label(text(subheading), TakuText.BODY_18_TALL, colors.labelsSecondary).apply {
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) })
    }
    body.addView(title, MATCH_PARENT, WRAP_CONTENT)
    body.addView(Space(context), LinearLayout.LayoutParams(1, 0, 1f))
    return orbit to title
}

internal fun WizardUi.welcomePage() {
    top.addView(label("ⓘ", TakuText.BODY_24).apply {
        gravity = Gravity.CENTER
        background = TakuShapes.fill(context, colors.fillsControlBackground, TakuRadius.FULL)
        contentDescription = text(R.string.setup_info)
        isFocusable = true
        setOnClickListener { activity.show(Page.INFO) }
    }, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.END or Gravity.CENTER_VERTICAL)
        .apply { marginEnd = dp(16) })
    val eyes = EyeMark(context).apply { layoutParams = LinearLayout.LayoutParams(dp(114), dp(114)) }
    val (orbit, title) = hero(eyes, R.string.setup_welcome, R.string.setup_intro)
    action(text(R.string.setup_start)) { next() }
    val utilities = LinearLayout(context)
    fun utility(id: Int, click: () -> Unit) {
        utilities.addView(label(text(id), TakuText.LABEL_16).apply {
            gravity = Gravity.CENTER
            minHeight = dp(52)
            isFocusable = true
            setOnClickListener { click() }
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    }
    utility(R.string.setup_access) { activity.show(Page.ACCESS) }
    val emergency = Intent("com.android.phone.EmergencyDialer.DIAL")
    if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_CALLING)) utility(R.string.setup_emergency) {
        if (!launch(emergency)) message(text(R.string.setup_unavailable_action))
    }
    footer.addView(utilities, MATCH_PARENT, WRAP_CONTENT)
    welcome = WelcomeMotion(this, eyes, orbit, title)
}

internal fun WizardUi.infoPage() {
    header(text(R.string.setup_info))
    group {
        // Development emulator builds put a distribution name in MODEL.
        val model = if (Build.MODEL.contains("lineage", ignoreCase = true)) Build.DEVICE else Build.MODEL
        row(text(R.string.setup_model), model)
        row(text(R.string.setup_os), "Taku OS")
        row(text(R.string.setup_version), Build.VERSION.RELEASE)
    }
    action(text(R.string.finish_setup)) { back() }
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
        row(text(R.string.setup_access_more)) {
            if (!launch(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).setPackage("com.android.settings"))) {
                message(text(R.string.setup_unavailable_action))
            }
        }
    }
    action(text(R.string.finish_setup)) { back() }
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

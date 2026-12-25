// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import org.agentos.design.*

/** The access point row in 03 is distinct from a two-line Settings Row. */
internal class WifiRow(
    ui: WizardUi, ssid: String, status: Int, glyph: TakuIcon,
    selected: Boolean = false, enabled: Boolean = true, click: () -> Unit,
) : LinearLayout(ui.context) {
    val icon = ImageView(context)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = ui.dp(64)
        setPadding(0, ui.dp(8), 0, ui.dp(8))
        val detail = ui.text(status)
        contentDescription = "$ssid, $detail"
        isSelected = selected
        isEnabled = enabled
        isFocusable = true
        if (enabled) setOnClickListener { click() }
        fun addGlyph(view: ImageView, id: TakuIcon) {
            TakuIcons.apply(view, id, ui.colors.iconsPrimary, 24f)
            view.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(view, LayoutParams(ui.dp(24), ui.dp(24)))
        }
        addGlyph(ImageView(context), TakuIcon.WIFI)
        val name = ui.label(ssid, TakuText.BODY_16)
        // The lock already conveys security visually. Keep the text for TalkBack.
        val value = if (status == R.string.network_secure) null
            else ui.label(detail, TakuText.BODY_14, ui.colors.labelsSecondary)
        val labels = object : LinearLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                // Only stack when both strings genuinely cannot fit. This accounts for
                // large text, split windows, insets, and languages with longer statuses.
                if (value != null) {
                    val needed = name.paint.measureText(ssid) + ui.dp(12) + value.paint.measureText(detail)
                    val stack = needed > MeasureSpec.getSize(widthMeasureSpec)
                    val next = if (stack) VERTICAL else HORIZONTAL
                    if (orientation != next) {
                        orientation = next
                        val titleParams = name.layoutParams as LayoutParams
                        titleParams.width = if (stack) MATCH_PARENT else 0
                        titleParams.weight = if (stack) 0f else 1f
                        titleParams.marginEnd = if (stack) 0 else ui.dp(12)
                    }
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            isBaselineAligned = false
            gravity = Gravity.CENTER_VERTICAL
            addView(name, LayoutParams(0, WRAP_CONTENT, 1f).apply {
                if (value != null) marginEnd = ui.dp(12)
            })
            if (value != null) addView(value, WRAP_CONTENT, WRAP_CONTENT)
        }
        addView(labels, LayoutParams(0, WRAP_CONTENT, 1f).apply {
            marginStart = ui.dp(12)
            marginEnd = ui.dp(12)
        })
        addGlyph(icon, glyph)
    }

    override fun getAccessibilityClassName(): CharSequence = android.widget.Button::class.java.name
}

internal fun WizardUi.wifiEmptyState(title: Int, hint: Int, scan: (() -> Unit)? = null) {
    val style = if (scan == null) TakuText.EMPHASIS_24 else TakuText.TITLE_20
    body.addView(label(text(title), style).apply {
        transformationMethod = null
        gravity = Gravity.CENTER
        isAccessibilityHeading = true
    }, MATCH_PARENT, WRAP_CONTENT)
    gap(if (scan == null) 16 else 18)
    body.addView(label(text(hint), if (scan == null) TakuText.BODY_16 else TakuText.BODY_16_24,
        colors.labelsSecondary).apply { gravity = Gravity.CENTER }, MATCH_PARENT, WRAP_CONTENT)
    if (scan != null) {
        gap(if (tallScreen) 40 else 16)
        body.addView(TakuButton(context).apply {
            hierarchy = TakuButtonHierarchy.SECONDARY
            size = TakuButtonSize.COMFORTABLE
            text = this@wifiEmptyState.text(R.string.network_scan)
            setOnClickListener { scan() }
        }, LinearLayout.LayoutParams(dp(176), WRAP_CONTENT).apply { gravity = Gravity.CENTER_HORIZONTAL })
        gap(8)
    }
}

/**
 * An in-wizard explanation for a Wi-Fi problem (O01/O02 dialog). With [onConfirm] it offers that
 * action (Try again by default, as in 03.13) next to Close; without it, Close alone. Never a Settings jump.
 */
internal fun WizardUi.wifiNotice(title: String, hint: String?, confirm: String? = null, onConfirm: (() -> Unit)? = null) {
    if (!active) return
    val prompt = newDialog()
    prompt.setAdaptiveActions(true)
    val close = text(R.string.setup_close)
    prompt.setContent(title, hint, close, if (onConfirm == null) close else confirm ?: text(R.string.network_try_again),
        Runnable {
            prompt.dismiss()
            if (active) onConfirm?.invoke()
        })
    if (onConfirm == null) prompt.cancelButton.visibility = android.view.View.GONE
    dialog(prompt)
}

// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.StateListDrawable
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import org.agentos.design.*

/** A page owns its observers and dialogs until navigation, recreation or a refresh. */
internal class WizardUi(
    val activity: SetupWizardActivity,
    val page: Page,
    val previous: Page?,
    val openingTime: Long?
) {
    val context: Context get() = activity
    // Dialog windows do not inherit the appearance pinned to the page root.
    val dialogContext by lazy {
        ContextThemeWrapper(activity, R.style.SetupTheme).apply {
            applyOverrideConfiguration(Configuration().apply { uiMode = Configuration.UI_MODE_NIGHT_NO })
        }
    }
    val colors = TakuColors.LIGHT
    val root = FrameLayout(context)
    val content = column()
    // The D.3 dialog takes focus immediately. Render its lock backdrop in the resting pose.
    val motion = PageMotion(root, previous != page && page != Page.NO_BIOMETRIC)
    val motionEnabled get() = motion.enabled
    val sky = ImageView(context)
    val mist = View(context)
    var finishGesture: FinishGesture? = null
    var welcome: WelcomeMotion? = null
    val body = column()
    val footer = column()
    val top = FrameLayout(context)
    // Only v0.6 screens with a settings list directly below the heading use .where.
    private val listPage = when (page) {
        Page.INFO, Page.ACCESS, Page.LANGUAGE, Page.WIFI, Page.TIME,
        Page.LOCATION, Page.DIAGNOSTICS, Page.RECOVERY_UPDATES,
        Page.LOCK, Page.NO_BIOMETRIC -> true
        else -> false
    }
    val tallScreen = context.resources.configuration.screenHeightDp >= 800
    private val standardPage = page != Page.WELCOME && page != Page.READY
    private val listBarTop = dp(58)
    private val cleanups = mutableListOf<() -> Unit>()
    var active = true
        private set

    private fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    fun dp(value: Int) = TakuTheme.dpInt(context, value.toFloat())
    fun text(id: Int, vararg args: Any) = context.getString(id, *args)
    fun message(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()
    fun onDispose(block: () -> Unit) { cleanups += block }
    fun animateFrames(durationMs: Long, update: (Long) -> Unit) = motion.animate(durationMs, update)

    fun visible(visible: Boolean) {
        if (!active) return
        if (!visible && !activity.isFinishing) finishGesture?.settle()
        welcome?.focus(visible) ?: motion.runWhileVisible(visible)
    }

    fun setMotionEnabled(enabled: Boolean) {
        if (!enabled) finishGesture?.settle()
        motion.setEnabled(enabled)
        welcome?.enableReplay(enabled)
    }

    fun dispose() {
        motion.runWhileVisible(false)
        active = false
        cleanups.forEach { it() }
        cleanups.clear()
    }

    /** A page with an in-page detail (e.g. 08.2) handles Back itself first. */
    var onBack: (() -> Boolean)? = null

    fun back() { if (active && welcome?.skip() != true && onBack?.invoke() != true) activity.move(false) }
    fun next() { if (active) activity.move(true) }
    fun refresh() { if (active) activity.show(page) }
    fun launch(intent: Intent, onResult: (Int) -> Unit = { refresh() }): Boolean =
        active && activity.openSystem(intent) { if (active) onResult(it) }

    init {
        TakuTheme.setAppearance(root, TakuTheme.Appearance.LIGHT)
        root.addView(sky.apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageResource(R.drawable.setup_sky)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, MATCH_PARENT, MATCH_PARENT)
        mist.setBackgroundColor(colors.labelsOnPrimary)
        // A single fill: apply the 43% haze to it, not to a full-window offscreen layer.
        mist.forceHasOverlappingRendering(false)
        root.addView(mist, MATCH_PARENT, MATCH_PARENT)
        root.addView(content, MATCH_PARENT, MATCH_PARENT)
        content.setOnApplyWindowInsetsListener { view, insets ->
            // Reserve the same space when bars are temporarily hidden during the opening.
            val bars = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            val safeTop = bars.top + dp(8)
            // Center the 48dp touch targets at y=82, respecting larger cutouts.
            val topInset = if (standardPage && tallScreen) maxOf(safeTop, listBarTop) else safeTop
            // Figma leaves 46dp below actions (54dp below quick access). Keep system controls clear.
            val bottom = when {
                page == Page.READY || !tallScreen -> maxOf(bars.bottom, ime.bottom) + dp(16)
                else -> maxOf(dp(if (page == Page.WELCOME) 54 else 46), bars.bottom + dp(8), ime.bottom + dp(16))
            }
            view.setPadding(bars.left, topInset, bars.right, bottom)
            insets
        }
        content.addView(top, MATCH_PARENT, dp(48))
        if (page != Page.WELCOME) {
            val inset = if (standardPage) dp(2) else 0
            val back = if (standardPage) ImageButton(context, null, 0).apply {
                // The US English language frame uses solid white. Localized variants use 92%.
                val solid = page == Page.LANGUAGE && context.resources.configuration.locales[0] == java.util.Locale.US
                val color = if (solid) TakuPalette.NEUTRAL_0 else TakuPalette.WHITE_A92
                background = InsetDrawable(TakuShapes.fill(context, color, TakuRadius.FULL), inset)
                TakuIcons.apply(this, TakuIcon.CHEVRON_LEFT, colors.labelsPrimary, 24f)
            } else TakuIconButton(context).apply {
                icon = TakuIcon.CHEVRON_LEFT
                size = TakuButtonSize.COMFORTABLE
            }
            top.addView(back.apply {
                id = R.id.setup_back
                contentDescription = text(R.string.setup_back)
                setOnClickListener { back() }
            }, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.START or Gravity.CENTER_VERTICAL)
                .apply { marginStart = dp(16) - inset })
        }
        val section = if (page == Page.INFO || page == Page.ACCESS) 0 else page.section
        if (section >= 0) {
            top.addView(LinearLayout(context).apply {
                if (previous == Page.WELCOME && page == Page.LANGUAGE) {
                    animateFrames(540) {
                        val p = phase(it, 0, 540)
                        alpha = mix(.2f, 1f, p)
                        translationY = dp(80) * (1 - p)
                        scaleX = mix(1.2f, 1f, p)
                        scaleY = scaleX
                    }
                }
                gravity = Gravity.CENTER
                contentDescription = text(R.string.setup_progress, section + 1)
                repeat(5) { stage ->
                    addView(View(context).apply {
                        background = TakuShapes.fill(context, colors.labelsPrimary, TakuRadius.FULL)
                        if (stage == section && previous != null) {
                            animateFrames(550) { scaleX = mix(.25f, 1f, phase(it, 0, 550)) }
                        }
                        alpha = when {
                            stage == section -> 1f
                            stage < section -> .62f
                            else -> .18f
                        }
                    }, LinearLayout.LayoutParams(dp(if (stage == section) 24 else 6), dp(6))
                        .apply { if (stage > 0) marginStart = dp(6) })
                }
            }, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        }
        val side = dp(24)
        body.setPadding(side, 0, side, dp(12))
        body.clipToPadding = false
        val scroll = ScrollView(context).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(body, MATCH_PARENT, WRAP_CONTENT)
        }
        content.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        footer.setPadding(side, dp(8), side, 0)
        content.addView(footer, MATCH_PARENT, WRAP_CONTENT)
    }

    fun gap(height: Int = 16) = body.addView(Space(context), MATCH_PARENT, dp(height))
    fun label(value: String, style: TakuTextStyle, color: Int = colors.labelsPrimary) =
        TextView(context).apply {
            text = value
            TakuTheme.text(this, style, color)
        }

    /** Keep the first component at the frame's design Y unless the text needs more room. */
    fun header(title: String, subtitle: String? = null,
               firstContentY: Int? = if (listPage) 288 else null): TextView? {
        val heading = label(title, TakuText.EMPHASIS_32).apply { isAccessibilityHeading = true }
        val description = subtitle?.let { label(it, TakuText.BODY_16_24, colors.labelsSecondary) }
        // Center the font box on the 38.4sp first line in the Figma heading.
        val leading = ((heading.paint.getFontMetricsInt(null) - heading.lineHeight) / 2).coerceIn(0, dp(12))
        val barBottom = listBarTop + dp(48)
        body.addView(column().apply {
            if (tallScreen && firstContentY != null) minimumHeight = dp(firstContentY) - barBottom
            val start = if (tallScreen) dp(150) - barBottom - leading else dp(22)
            setPadding(0, start, 0, dp(if (tallScreen) 24 else 28))
            addView(heading, MATCH_PARENT, WRAP_CONTENT)
            if (description != null) addView(description, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                .apply { topMargin = dp(12) - leading })
        }, MATCH_PARENT, WRAP_CONTENT)
        return description
    }

    fun caption(value: String, after: Int) {
        body.addView(label(value, TakuText.BODY_14, colors.labelsSecondary).apply {
            setPaddingRelative(dp(4), 0, dp(4), 0)
            minimumHeight = dp(20)
            gravity = Gravity.CENTER_VERTICAL
        })
        gap(after)
    }

    fun note(text: String) {
        body.addView(label(text, TakuText.BODY_14, colors.labelsSecondary))
        gap(12)
    }

    fun group(bottomGap: Int = if (listPage) 24 else 20, block: WizardGroup.() -> Unit) {
        val list = TakuListGroup(context).apply {
            cardFillColor = TakuPalette.WHITE_A92
        }
        WizardGroup(list, page == Page.LANGUAGE).block()
        body.addView(list, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            marginStart = -dp(8)
            marginEnd = -dp(8)
            bottomMargin = dp(bottomGap)
        })
    }

    fun action(label: String, enabled: Boolean = true, onClick: () -> Unit) {
        footer.addView(TakuButton(context).apply {
            id = if (page == Page.READY) R.id.finish_setup else R.id.setup_primary
            hierarchy = when (page) {
                Page.WELCOME -> TakuButtonHierarchy.ATTENTION
                Page.READY -> TakuButtonHierarchy.TERTIARY
                else -> TakuButtonHierarchy.PRIMARY
            }
            size = TakuButtonSize.COMFORTABLE
            text = label
            isEnabled = enabled
            filterTouchesWhenObscured = true
            setOnClickListener { if (active) onClick() }
        }, 0, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    /** Figma uses a gray SECONDARY button on D.2, D.4 and D.8, and TERTIARY text elsewhere. */
    fun secondary(label: String, hierarchy: TakuButtonHierarchy = TakuButtonHierarchy.TERTIARY, onClick: () -> Unit) {
        val style = hierarchy
        footer.addView(TakuButton(context).apply {
            id = R.id.setup_secondary
            this.hierarchy = style
            size = TakuButtonSize.COMFORTABLE
            text = label
            setOnClickListener { if (active) onClick() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
    }

    fun newDialog() = TakuDialog(dialogContext, flatSurface = TakuPalette.WHITE_A92).apply {
        // Match the prototype's :focus-visible ring without a rectangular platform highlight.
        for (button in listOf(cancelButton, confirmButton)) {
            button.defaultFocusHighlightEnabled = false
            button.foreground = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused),
                    TakuShapes.fill(button.context, 0, TakuRadius.FULL, button.context.getColor(R.color.setup_focus_ring), 3f))
            }
        }
    }

    fun dialog(dialog: Dialog) {
        if (dialog is TakuBottomSheet && dialog.cardFillColor == null) dialog.cardFillColor = TakuPalette.WHITE_A92
        val dismiss = { dialog.dismiss() }
        onDispose(dismiss)
        dialog.setOnDismissListener { cleanups.remove(dismiss) }
        showDialog(dialog)
    }

    fun confirm(title: String, message: String, positive: String,
                negative: String = text(R.string.setup_cancel), adaptiveActions: Boolean = false, onConfirm: () -> Unit) {
        val prompt = newDialog()
        prompt.setAdaptiveActions(adaptiveActions)
        prompt.setContent(title, message, negative, positive, Runnable {
            prompt.dismiss()
            if (active) onConfirm()
        })
        dialog(prompt)
    }
}

internal val setupToggleMotion = TakuToggle.Motion(
    TOGGLE_DURATION.toLong(), TakuPalette.BLACK_A12, ::toggleTrack, ::toggleThumb,
)

/** Compact layouts wrap long values underneath instead of squeezing the label to zero. */
internal fun TakuListRow.setDisplayedValue(value: String) {
    val config = resources.configuration
    val wrap = config.fontScale > 1.15f || config.screenWidthDp < 380 ||
        android.text.TextPaint().run {
            textSize = resources.displayMetrics.density * 16 * config.fontScale
            measureText(value) > config.screenWidthDp * resources.displayMetrics.density * .54f
        }
    setValue(if (wrap) null else value)
    setNote(if (wrap) value else null)
}

internal class WizardGroup(private val list: TakuListGroup, private val choices: Boolean) {
    fun row(title: String, detail: String? = null, selected: Boolean = false,
            enabled: Boolean = true, chevron: Boolean = true, onClick: (() -> Unit)? = null): TakuListRow {
        return TakuListRow(list.context).apply {
            type = when {
                selected || choices -> TakuListRowType.SELECT
                onClick == null || !chevron -> TakuListRowType.INFO
                else -> TakuListRowType.NAV
            }
            setLabel(title)
            detailedMinimumHeightDp = 76f
            setNote(detail)
            checked = selected
            isSelected = selected
            isEnabled = enabled
            if (!enabled) alpha = .48f
            if (onClick != null) setOnClickListener { onClick() }
            else { isClickable = false; isFocusable = false }
        }.also(list::addRow)
    }

    fun valueRow(title: String, value: String, enabled: Boolean = true, chevron: Boolean = true,
                 onClick: (() -> Unit)? = null) =
        row(title, enabled = enabled, chevron = chevron, onClick = onClick).apply { setDisplayedValue(value) }

    fun custom(view: View) = list.addRow(view)

    fun toggle(title: String, checked: Boolean, detail: String? = null, enabled: Boolean = true,
               onChange: (Boolean) -> Unit) {
        list.addRow(TakuListRow(list.context).apply {
            type = TakuListRowType.TOGGLE
            toggle.motion = setupToggleMotion
            setLabel(title)
            detailedMinimumHeightDp = 76f
            setNote(detail)
            this.checked = checked
            isEnabled = enabled
            if (!enabled) alpha = .48f
            setOnClickListener { onChange(this.checked) }
        })
    }
}

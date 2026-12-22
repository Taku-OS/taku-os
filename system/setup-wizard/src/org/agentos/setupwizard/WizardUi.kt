// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.FrameLayout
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
    val motion = PageMotion(root, previous != page)
    val motionEnabled get() = motion.enabled
    val sky = ImageView(context)
    val mist = View(context)
    var finishGesture: FinishGesture? = null
    var welcome: WelcomeMotion? = null
    val body = column()
    val footer = column()
    val top = FrameLayout(context)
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

    fun back() { if (active && welcome?.skip() != true) activity.move(false) }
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
        root.addView(mist, MATCH_PARENT, MATCH_PARENT)
        root.addView(content, MATCH_PARENT, MATCH_PARENT)
        content.setOnApplyWindowInsetsListener { view, insets ->
            // Reserve the same space when bars are temporarily hidden during the opening.
            val bars = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            view.setPadding(bars.left, bars.top + dp(8), bars.right, maxOf(bars.bottom, ime.bottom) + dp(16))
            insets
        }
        content.addView(top, MATCH_PARENT, dp(48))
        if (page != Page.WELCOME) {
            top.addView(TakuIconButton(context).apply {
                id = R.id.setup_back
                icon = TakuIcon.CHEVRON_LEFT
                size = TakuButtonSize.COMFORTABLE
                contentDescription = text(R.string.setup_back)
                setOnClickListener { back() }
            }, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.START or Gravity.CENTER_VERTICAL)
                .apply { marginStart = dp(16) })
        }
        if (page.section >= 0) {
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
                contentDescription = text(R.string.setup_progress, page.section + 1)
                repeat(5) { stage ->
                    addView(View(context).apply {
                        background = TakuShapes.fill(context, colors.labelsSolid, TakuRadius.FULL)
                        if (stage == page.section && previous != null) {
                            animateFrames(550) { scaleX = mix(.25f, 1f, phase(it, 0, 550)) }
                        }
                        alpha = when {
                            stage == page.section -> 1f
                            stage < page.section -> .5f
                            else -> .16f
                        }
                    }, LinearLayout.LayoutParams(dp(if (stage == page.section) 24 else 6), dp(6))
                        .apply { marginStart = dp(5) })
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

    fun header(title: String, subtitle: String? = null) {
        gap(if (context.resources.configuration.screenHeightDp >= 800) 54 else 22)
        body.addView(label(title, TakuText.EMPHASIS_32).apply { isAccessibilityHeading = true })
        if (subtitle != null) {
            gap(12)
            body.addView(label(subtitle, TakuText.BODY_16_24, colors.labelsSecondary))
            gap(12)
        }
        gap()
    }

    fun note(text: String) {
        body.addView(label(text, TakuText.BODY_14, colors.labelsSecondary))
        gap(12)
    }

    fun group(block: WizardGroup.() -> Unit) {
        val list = TakuListGroup(context).apply {
            background = TakuShapes.fill(context, TakuPalette.WHITE_A92, TakuRadius.CARDS_AND_MENUS)
        }
        WizardGroup(list, page == Page.LANGUAGE).block()
        body.addView(list, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            marginStart = -dp(8)
            marginEnd = -dp(8)
            bottomMargin = dp(20)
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

    fun secondary(label: String, onClick: () -> Unit) {
        footer.addView(TakuButton(context).apply {
            id = R.id.setup_secondary
            hierarchy = TakuButtonHierarchy.TERTIARY
            size = TakuButtonSize.COMFORTABLE
            text = label
            setOnClickListener { if (active) onClick() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
    }

    fun dialog(dialog: Dialog) {
        val dismiss = { dialog.dismiss() }
        onDispose(dismiss)
        dialog.setOnDismissListener { cleanups.remove(dismiss) }
        showDialog(dialog)
    }

    fun confirm(title: String, message: String, positive: String, onConfirm: () -> Unit) {
        val prompt = TakuDialog(dialogContext)
        prompt.setContent(title, message, text(R.string.setup_cancel), positive, Runnable {
            prompt.dismiss()
            if (active) onConfirm()
        })
        dialog(prompt)
    }
}

internal class WizardGroup(private val list: TakuListGroup, private val choices: Boolean) {
    fun row(title: String, detail: String? = null, selected: Boolean = false,
            enabled: Boolean = true, onClick: (() -> Unit)? = null): TakuListRow {
        return TakuListRow(list.context).apply {
            type = when {
                selected || choices -> TakuListRowType.SELECT
                onClick == null -> TakuListRowType.INFO
                else -> TakuListRowType.NAV
            }
            setLabel(title)
            setNote(detail)
            checked = selected
            isSelected = selected
            isEnabled = enabled
            if (!enabled) alpha = .48f
            if (onClick != null) setOnClickListener { onClick() }
            else { isClickable = false; isFocusable = false }
        }.also(list::addRow)
    }

    fun toggle(title: String, checked: Boolean, detail: String? = null, enabled: Boolean = true,
               onChange: (Boolean) -> Unit) {
        list.addRow(TakuListRow(list.context).apply {
            type = TakuListRowType.TOGGLE
            setLabel(title)
            setNote(detail)
            this.checked = checked
            isEnabled = enabled
            if (!enabled) alpha = .48f
            setOnClickListener { onChange(this.checked) }
        })
    }
}

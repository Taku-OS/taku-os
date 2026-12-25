// SPDX-License-Identifier: Apache-2.0
package com.stevesoltys.seedvault.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.InsetDrawable
import android.util.TypedValue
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
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import com.stevesoltys.seedvault.R
import com.stevesoltys.seedvault.ui.storage.StorageOption
import com.stevesoltys.seedvault.ui.storage.StorageOption.SafOption
import com.stevesoltys.seedvault.ui.storage.WebDavOption
import org.agentos.design.*
import java.text.NumberFormat

internal fun Context.setupContext() =
    ContextThemeWrapper(this, android.R.style.Theme_Material_Light_NoActionBar).apply {
        applyOverrideConfiguration(Configuration().apply { uiMode = Configuration.UI_MODE_NIGHT_NO })
    }

/** Full-bleed setup surface. Restore the host's normal inset handling for native forms. */
internal class RestorePage(
    private val host: AppCompatActivity,
    private val running: Boolean = false,
    title: Int = if (running) R.string.taku_restore_running else R.string.taku_restore_title,
    intro: CharSequence? = null,
    list: Boolean = !running,
    back: () -> Unit,
) : FrameLayout(host.setupContext()) {
    private val colors = TakuColors.LIGHT
    private val tall = resources.configuration.screenHeightDp >= 800
    private val body = column()
    val group = TakuListGroup(context).apply { cardFillColor = TakuPalette.WHITE_A92 }
    val action = TakuButton(context).apply {
        size = TakuButtonSize.COMFORTABLE
        hierarchy = TakuButtonHierarchy.PRIMARY
        filterTouchesWhenObscured = true
        setText(R.string.taku_restore_new)
    }

    fun dp(v: Int) = TakuTheme.dpInt(context, v.toFloat())
    private fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private fun label(id: Int, style: TakuTextStyle, color: Int) = TextView(context).apply {
        setText(id)
        TakuTheme.text(this, style, color)
    }

    init {
        TakuTheme.setAppearance(this, TakuTheme.Appearance.LIGHT)
        addView(ImageView(context).apply {
            setImageResource(R.drawable.taku_setup_sky)
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, MATCH_PARENT, MATCH_PARENT)
        addView(View(context).apply { setBackgroundColor(colors.backgroundsPrimary); alpha = .43f }, MATCH_PARENT, MATCH_PARENT)
        val content = column()
        addView(content, MATCH_PARENT, MATCH_PARENT)
        content.setOnApplyWindowInsetsListener { v, insets ->
            val safe = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            // Forms (WebDAV, recovery code) keep the focused field and the action above the keyboard.
            val ime = insets.getInsets(WindowInsets.Type.ime()).bottom
            val bottom = if (tall) maxOf(dp(46), safe.bottom + dp(8)) else safe.bottom + dp(16)
            v.setPadding(safe.left, maxOf(safe.top + dp(8), if (tall) dp(58) else 0), safe.right,
                if (ime > 0) maxOf(bottom, ime + dp(8)) else bottom)
            insets
        }
        val bar = FrameLayout(context)
        content.addView(bar, MATCH_PARENT, dp(48))
        bar.addView(ImageButton(context, null, 0).apply {
            contentDescription = context.getString(R.string.taku_restore_back)
            background = InsetDrawable(TakuShapes.fill(context, TakuPalette.WHITE_A92, TakuRadius.FULL), dp(2))
            TakuIcons.apply(this, TakuIcon.CHEVRON_LEFT, colors.labelsPrimary, 24f)
            setOnClickListener { back() }
        }, LayoutParams(dp(48), dp(48), Gravity.START).apply { marginStart = dp(14) })
        bar.addView(LinearLayout(context).apply {
            contentDescription = context.getString(R.string.taku_restore_stage)
            gravity = Gravity.CENTER
            repeat(5) { n ->
                addView(View(context).apply {
                    background = TakuShapes.fill(context, colors.labelsPrimary, TakuRadius.FULL)
                    alpha = when { n < 2 -> .62f; n == 2 -> 1f; else -> .18f }
                }, LinearLayout.LayoutParams(dp(if (n == 2) 24 else 6), dp(6)).apply {
                    if (n > 0) marginStart = dp(6)
                })
            }
        }, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        content.addView(ScrollView(context).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(body, MATCH_PARENT, WRAP_CONTENT)
        }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        val heading = label(title, TakuText.EMPHASIS_32, colors.labelsPrimary).apply { isAccessibilityHeading = true }
        val sub = label(if (running) R.string.taku_restore_stay else R.string.taku_restore_intro,
            TakuText.BODY_16_24, colors.labelsSecondary)
        if (intro != null) sub.text = intro
        val lead = ((heading.paint.getFontMetricsInt(null) - heading.lineHeight) / 2).coerceIn(0, dp(12))
        body.addView(column().apply {
            if (tall) minimumHeight = dp(if (running) 396 else 288) - dp(58) - dp(48)
            setPadding(dp(24), if (tall) dp(44) - lead else dp(22), dp(24), dp(24))
            addView(heading, MATCH_PARENT, WRAP_CONTENT)
            addView(sub, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(12) - lead
            })
        }, MATCH_PARENT, WRAP_CONTENT)
        if (running) {
            // A restore that never finishes must not trap the user (06.6 has no other action).
            action.hierarchy = TakuButtonHierarchy.SECONDARY
            action.setText(R.string.taku_restore_cancel)
        }
        if (list) addBody(group, 16)
        content.addView(action, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            setMargins(dp(24), dp(8), dp(24), 0)
        })
    }

    /** Busy footer: the action shows [text] and ignores taps until [busy] is cleared. */
    fun busy(busy: Boolean, text: Int, idle: Int) {
        action.isEnabled = !busy
        action.setText(if (busy) text else idle)
    }

    /** 06.6 progress: a 32/46 percentage over the brand-filled track (Figma 2:4003). */
    fun addProgress(): (Int) -> Unit {
        val inset = 36
        val percent = TextView(context).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            TakuTheme.text(this, TakuText.BODY_32, colors.labelsSolid)
            typeface = TakuTheme.typeface(context, TakuText.LABEL_16)
            setLineHeight(TypedValue.COMPLEX_UNIT_SP, 46f)
            minimumHeight = lineHeight
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        addBody(percent, inset)
        val fill = View(context).apply { background = TakuShapes.fill(context, colors.accentsBrand, 4f) }
        val track = FrameLayout(context).apply {
            background = TakuShapes.fill(context, colors.backgroundsTaskProgressInset, 4f)
            clipToOutline = true
            addView(fill, 0, dp(8))
        }
        addBody(track, inset)
        (track.layoutParams as MarginLayoutParams).topMargin = dp(14)
        var value = 0
        fun show(next: Int) {
            value = next.coerceIn(0, 100)
            percent.text = NumberFormat.getPercentInstance().format(value / 100.0)
            fill.layoutParams = fill.layoutParams.apply { width = track.width * value / 100 }
        }
        track.addOnLayoutChangeListener { _, l, _, r, _, oldL, _, oldR, _ ->
            if (r - l != oldR - oldL) show(value)
        }
        show(0)
        return ::show
    }

    /** A white form card holding [fields], 12dp apart, like the source list card. */
    fun addFields(vararg fields: View): LinearLayout = column().apply {
        background = TakuShapes.fill(context, TakuPalette.WHITE_A92, TakuRadius.CARDS_AND_MENUS)
        val gap = dp(12)
        setPadding(gap, gap, gap, gap)
        fields.forEachIndexed { i, field ->
            addView(field, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                if (i > 0) topMargin = gap
            })
        }
        addBody(this, 16)
    }

    /** A labelled setup field. Never enable state saving for a secret; the caller decides. */
    fun field(label: CharSequence): TakuTextField = TakuTextField(context).apply {
        setLabel(label)
        editText.filterTouchesWhenObscured = true
        editText.defaultFocusHighlightEnabled = false
        editText.importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO
    }

    /** A plain body paragraph, for example a list caption or an inline error. */
    fun addText(text: CharSequence, color: Int = colors.labelsSecondary): TextView = TextView(context).apply {
        this.text = text
        TakuTheme.text(this, TakuText.BODY_14, color)
        addBody(this, 24)
    }

    /** A setup list row. [note] wraps under the label; [value] trails it. */
    fun row(label: CharSequence, note: CharSequence? = null, value: CharSequence? = null,
        type: TakuListRowType = TakuListRowType.INFO): TakuListRow = TakuListRow(context).apply {
        this.type = type
        detailedMinimumHeightDp = 76f
        setLabel(label)
        setNote(note)
        setValue(value)
        if (type == TakuListRowType.INFO) {
            isClickable = false
            isFocusable = false
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val decor = host.window.decorView
        ViewCompat.setOnApplyWindowInsetsListener(decor, null)
        decor.setPadding(0, 0, 0, 0)
        decor.requestApplyInsets()
    }

    override fun onDetachedFromWindow() {
        host.setupEdgeToEdge()
        host.window.decorView.requestApplyInsets()
        super.onDetachedFromWindow()
    }

    fun addBody(view: View, inset: Int) {
        body.addView(view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            setMargins(dp(inset), 0, dp(inset), 0)
        })
    }

    fun sources(options: List<StorageOption>, choose: (StorageOption) -> Unit) {
        group.removeAllRows()
        val drives = options.count { it is SafOption && it.isUsb && it.enabled }
        for (item in options.sortedBy { when { it is WebDavOption -> 0; it is SafOption && it.isInternal() -> 1; else -> 2 } }) {
            val row = TakuListRow(context)
            row.detailedMinimumHeightDp = 76f
            when {
                item is WebDavOption -> {
                    row.setLabel("WebDAV")
                    row.setNote(context.getString(R.string.taku_restore_cloud))
                }
                item is SafOption && item.isUsb -> {
                    row.setLabel(if (drives > 1) item.title else context.getString(R.string.taku_restore_usb))
                    if (item.enabled) row.setNote(context.getString(R.string.taku_restore_connected))
                    else {
                        row.type = TakuListRowType.INFO
                        row.setValue(context.getString(R.string.taku_restore_disconnected))
                    }
                }
                item is SafOption && item.isInternal() && item.rootId == "primary" -> {
                    row.setLabel(context.getString(R.string.taku_restore_device))
                    row.setNote(context.getString(R.string.taku_restore_local))
                }
                else -> {
                    row.setLabel(item.title)
                    row.setNote(item.summary)
                }
            }
            row.isEnabled = item.enabled || row.type == TakuListRowType.INFO
            row.isClickable = item.enabled
            row.isFocusable = item.enabled
            if (item.enabled) row.setOnClickListener { item.nonDefaultAction?.invoke() ?: choose(item) }
            group.addRow(row)
        }
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.stevesoltys.seedvault.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.InsetDrawable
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

internal fun Context.setupContext() =
    ContextThemeWrapper(this, android.R.style.Theme_Material_Light_NoActionBar).apply {
        applyOverrideConfiguration(Configuration().apply { uiMode = Configuration.UI_MODE_NIGHT_NO })
    }

/** Full-bleed setup surface. Restore the host's normal inset handling for native forms. */
internal class RestorePage(
    private val host: AppCompatActivity,
    private val running: Boolean = false,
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
            v.setPadding(safe.left, maxOf(safe.top + dp(8), if (tall) dp(58) else 0), safe.right,
                if (tall) maxOf(dp(46), safe.bottom + dp(8)) else safe.bottom + dp(16))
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
        val title = label(if (running) R.string.taku_restore_running else R.string.taku_restore_title,
            TakuText.EMPHASIS_32, colors.labelsPrimary).apply { isAccessibilityHeading = true }
        val sub = label(if (running) R.string.taku_restore_stay else R.string.taku_restore_intro,
            TakuText.BODY_16_24, colors.labelsSecondary)
        val lead = ((title.paint.getFontMetricsInt(null) - title.lineHeight) / 2).coerceIn(0, dp(12))
        body.addView(column().apply {
            if (tall) minimumHeight = dp(if (running) 396 else 288) - dp(58) - dp(48)
            setPadding(dp(24), if (tall) dp(44) - lead else dp(22), dp(24), dp(24))
            addView(title, MATCH_PARENT, WRAP_CONTENT)
            addView(sub, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(12) - lead
            })
        }, MATCH_PARENT, WRAP_CONTENT)
        if (running) {
            // A restore that never finishes must not trap the user (06.6 has no other action).
            action.hierarchy = TakuButtonHierarchy.SECONDARY
            action.setText(R.string.taku_restore_cancel)
        } else {
            addBody(group, 16)
        }
        content.addView(action, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            setMargins(dp(24), dp(8), dp(24), 0)
        })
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

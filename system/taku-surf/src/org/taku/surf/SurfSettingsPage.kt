package org.taku.surf

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject

internal class SurfSettingsPage(
    context: Context,
    private val style: SurfStyle,
    ownerData: Boolean,
    back: () -> Unit,
    private val updateSettings: (JSONObject, SurfReply) -> Unit,
    private val clearHistory: (() -> Unit) -> Unit,
    private val clearCacheCookies: () -> Unit,
) : LinearLayout(context) {
    private val defaultUa = style.text("", 13f, style.muted)
    private val effectiveUa = style.text("", 13f, style.ink)
    private val appliedUa = style.text("", 13f, style.muted)
    private var savedText: String? = null
    private var hasOverride = false
    private var saving = false
    private var currentEngine = SurfSearchEngine.GOOGLE.id
    private var currentDesktop = false
    private var currentZoom = 100

    private val engineRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val desktopPill = style.pill("OFF") {
        submitPatch(JSONObject().put("desktopMode", !currentDesktop))
    }
    private val zoomValue = style.text("100%", 14f, style.ink, style.medium).apply {
        gravity = Gravity.CENTER
        minWidth = style.dp(50)
    }
    private val zoomPreview = style.text("", 14f, style.muted)
    private val historyCountBadge = style.text("", 12.5f, style.muted)

    private val editor = EditText(context).apply {
        hint = context.getText(R.string.surf_custom_ua)
        typeface = style.body
        textSize = 14f
        setTextColor(style.ink)
        setHintTextColor(style.muted)
        textDirection = TEXT_DIRECTION_LTR
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_MULTI_LINE
        minLines = 2
        maxLines = 4
        background = style.shape(style.wall, 12, style.border)
        setPaddingRelative(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
    }
    private val save = style.action(context.getText(R.string.surf_ua_save), primary = true) {
        submitUa(editor.text.toString())
    }
    private val restore = style.action(context.getText(R.string.surf_ua_restore), primary = false) {
        submitUa(null)
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(style.wall)
        isFocusableInTouchMode = true

        // Top App Bar
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(style.surface)
            setPaddingRelative(style.dp(4), style.dp(4), style.dp(12), style.dp(4))
            addView(style.icon(SurfGlyph.BACK, context.getText(R.string.surf_chrome_back), onClick = back),
                LayoutParams(style.dp(48), style.dp(48)))
            addView(style.text(context.getText(R.string.surf_settings), 20f, face = style.heading).apply {
                isAccessibilityHeading = true
            }, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = style.dp(4) })
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(View(context).apply { setBackgroundColor(style.border) }, LayoutParams(MATCH_PARENT, style.dp(1)))

        val body = LinearLayout(context).apply {
            orientation = VERTICAL
            setPaddingRelative(style.dp(16), style.dp(16), style.dp(16), style.dp(28))

            // Section 1: Browsing & Display
            addView(style.sectionLabel(context.getText(R.string.surf_search_and_display)), sectionLp(0))
            val browsingCard = LinearLayout(context).apply {
                orientation = VERTICAL
                background = style.card(16)
                setPaddingRelative(style.dp(16), style.dp(14), style.dp(16), style.dp(14))

                addView(style.text(context.getText(R.string.surf_search_engine), 15f, style.ink, style.medium))
                addView(HorizontalScrollView(context).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(engineRow, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(10) })

                addDivider()

                val desktopRow = LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    val labels = LinearLayout(context).apply {
                        orientation = VERTICAL
                        addView(style.text(context.getText(R.string.surf_desktop_default), 15f, style.ink, style.medium))
                        addView(style.text(context.getText(R.string.surf_desktop_default_hint), 12.5f, style.muted),
                            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(2) })
                    }
                    addView(labels, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = style.dp(12) })
                    addView(desktopPill, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                }
                addView(desktopRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT))

                addDivider()

                val zoomRow = LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(style.text(context.getText(R.string.surf_text_size), 15f, style.ink, style.medium),
                        LayoutParams(0, WRAP_CONTENT, 1f))
                    addView(style.pill("A−") {
                        val next = (currentZoom - 10).coerceAtLeast(75)
                        if (next != currentZoom) submitPatch(JSONObject().put("textZoom", next))
                    })
                    addView(zoomValue, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                        marginStart = style.dp(6)
                        marginEnd = style.dp(6)
                    })
                    addView(style.pill("A+") {
                        val next = (currentZoom + 10).coerceAtMost(175)
                        if (next != currentZoom) submitPatch(JSONObject().put("textZoom", next))
                    })
                }
                addView(zoomRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                addView(zoomPreview, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(8) })
            }
            addView(browsingCard, LayoutParams(MATCH_PARENT, WRAP_CONTENT))

            // Section 2: Privacy & Data. Clearing the owner's history and site data is not offered
            // on a window off the phone's own display, such as an Agent's BScreen.
            if (ownerData) {
                addView(style.sectionLabel(context.getText(R.string.surf_privacy_data)), sectionLp(20))
                val privacyCard = LinearLayout(context).apply {
                    orientation = VERTICAL
                    background = style.card(16)
                    clipToOutline = true

                    val clearHistRow = LinearLayout(context).apply {
                        orientation = HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = style.ripple(Color.TRANSPARENT, 0)
                        setPaddingRelative(style.dp(16), style.dp(13), style.dp(14), style.dp(13))
                        val labels = LinearLayout(context).apply {
                            orientation = VERTICAL
                            addView(style.text(context.getText(R.string.surf_clear_history), 15f, style.ink, style.medium))
                            addView(historyCountBadge, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = style.dp(2) })
                        }
                        addView(labels, LayoutParams(0, WRAP_CONTENT, 1f))
                        addView(style.pill(context.getText(R.string.surf_clear_history)) {
                            AlertDialog.Builder(context, R.style.SurfPanelDialogTheme)
                                .setTitle(R.string.surf_clear_history_confirm)
                                .setNegativeButton(android.R.string.cancel, null)
                                .setPositiveButton(R.string.surf_clear_history) { _, _ ->
                                    clearHistory { updateHistoryCount(0) }
                                }.show()
                        })
                    }
                    addView(clearHistRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                    addView(View(context).apply { setBackgroundColor(style.border) },
                        LayoutParams(MATCH_PARENT, style.dp(1)).apply { marginStart = style.dp(16) })

                    val clearCacheRow = LinearLayout(context).apply {
                        orientation = HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = style.ripple(Color.TRANSPARENT, 0)
                        setPaddingRelative(style.dp(16), style.dp(13), style.dp(14), style.dp(13))
                        addView(style.text(context.getText(R.string.surf_clear_cache_cookies), 15f, style.ink, style.medium),
                            LayoutParams(0, WRAP_CONTENT, 1f))
                        addView(style.pill(context.getText(R.string.surf_chrome_clear)) {
                            AlertDialog.Builder(context, R.style.SurfPanelDialogTheme)
                                .setTitle(R.string.surf_clear_cache_cookies_confirm)
                                .setNegativeButton(android.R.string.cancel, null)
                                .setPositiveButton(R.string.surf_chrome_clear) { _, _ -> clearCacheCookies() }
                                .show()
                        })
                    }
                    addView(clearCacheRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                }
                addView(privacyCard, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }

            // Section 3: User-Agent
            addView(style.sectionLabel(context.getText(R.string.surf_user_agent)), sectionLp(20))
            val uaCard = LinearLayout(context).apply {
                orientation = VERTICAL
                background = style.card(16)
                setPaddingRelative(style.dp(16), style.dp(14), style.dp(16), style.dp(16))

                uaRow(R.string.surf_ua_default, defaultUa)
                uaRow(R.string.surf_ua_effective, effectiveUa)
                uaRow(R.string.surf_ua_applied, appliedUa)
                addView(style.text(context.getText(R.string.surf_ua_reload_hint), 12.5f, style.muted),
                    LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(10) })
                addView(editor, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(12) })
                val btnRow = LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    addView(save, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = style.dp(8) })
                    addView(restore, LayoutParams(0, WRAP_CONTENT, 1f))
                }
                addView(btnRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(12) })
            }
            addView(uaCard, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        addView(ScrollView(context).apply {
            addView(body, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }, LayoutParams(MATCH_PARENT, 0, 1f))

        showApplied(null)
        renderEnginePills()
        renderZoomPreview()
        updateActions()
    }

    fun render(result: JSONObject) {
        val override = result.opt("userAgentOverride") as? String
        val current = result.getString("effectiveUserAgent")
        val previous = savedText
        defaultUa.text = result.getString("defaultUserAgent")
        effectiveUa.text = current
        savedText = override ?: current
        hasOverride = override != null
        if (previous == null || editor.text.toString() == previous) {
            if (editor.text.toString() != savedText) editor.setText(savedText)
        }
        currentEngine = result.optString("searchEngine", SurfSearchEngine.GOOGLE.id)
        currentDesktop = result.optBoolean("desktopMode", false)
        currentZoom = result.optInt("textZoom", 100).coerceIn(75, 175)
        renderEnginePills()
        renderDesktopToggle()
        renderZoomPreview()
        updateActions()
    }

    fun showApplied(value: String?) {
        val agent = value ?: context.getText(R.string.surf_ua_no_tab)
        if (appliedUa.text != agent) appliedUa.text = agent
    }

    fun updateHistoryCount(count: Int) {
        historyCountBadge.text = if (count == 0) context.getString(R.string.surf_no_history)
            else context.resources.getQuantityString(R.plurals.surf_history_count, count, count)
    }

    private fun renderEnginePills() {
        engineRow.removeAllViews()
        SurfSearchEngine.entries.forEachIndexed { idx, engine ->
            val selected = engine.id == currentEngine
            engineRow.addView(style.pill(engine.label, active = selected, accent = selected) {
                if (!selected) submitPatch(JSONObject().put("searchEngine", engine.id))
            }, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                if (idx > 0) marginStart = style.dp(8)
            })
        }
    }

    private fun renderDesktopToggle() {
        desktopPill.text = if (currentDesktop) "ON" else "OFF"
        desktopPill.setTextColor(if (currentDesktop) style.surface else style.ink)
        desktopPill.background = style.ripple(
            if (currentDesktop) style.orange else style.controlSoft,
            18,
            if (currentDesktop) null else style.border,
        )
    }

    private fun renderZoomPreview() {
        zoomValue.text = "$currentZoom%"
        zoomPreview.text = context.getString(R.string.surf_text_size_preview, currentZoom)
        zoomPreview.textSize = (14f * currentZoom / 100f).coerceIn(11f, 22f)
    }

    private fun submitPatch(patch: JSONObject) {
        updateSettings(patch) { result ->
            if (isAttachedToWindow) {
                result.onSuccess { render(it) }
            }
        }
    }

    private fun submitUa(override: String?) {
        saving = true
        editor.error = null
        updateActions()
        updateSettings(JSONObject().put("userAgentOverride", override ?: JSONObject.NULL)) { result ->
            saving = false
            if (isAttachedToWindow) {
                result.onSuccess {
                    render(it)
                    editor.setText(savedText)
                }.onFailure { error ->
                    editor.error = (error as? SurfError)?.message ?: context.getString(R.string.surf_operation_failed)
                }
                updateActions()
            }
        }
    }

    private fun updateActions() {
        val ready = !saving && savedText != null
        editor.isEnabled = ready
        save.isEnabled = ready
        restore.isEnabled = ready && hasOverride
        save.alpha = if (save.isEnabled) 1f else 0.45f
        restore.alpha = if (restore.isEnabled) 1f else 0.45f
    }

    private fun LinearLayout.addDivider() {
        addView(View(context).apply { setBackgroundColor(style.border) },
            LayoutParams(MATCH_PARENT, style.dp(1)).apply {
                topMargin = style.dp(14)
                bottomMargin = style.dp(14)
            })
    }

    private fun LinearLayout.uaRow(label: Int, value: TextView) {
        addView(style.text(context.getText(label), 12.5f, style.muted, style.medium),
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(8) })
        value.textDirection = TEXT_DIRECTION_LTR
        addView(value, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(2) })
    }

    private fun sectionLp(top: Int) = LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        topMargin = style.dp(top)
        bottomMargin = style.dp(8)
        marginStart = style.dp(4)
    }
}

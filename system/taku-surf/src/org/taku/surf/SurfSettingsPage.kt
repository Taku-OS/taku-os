package org.taku.surf

import android.content.Context
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.agentos.design.TakuButtonHierarchy
import org.agentos.design.TakuButtonSize
import org.agentos.design.TakuColors
import org.agentos.design.TakuHeader
import org.agentos.design.TakuIcon
import org.agentos.design.TakuListGroup
import org.agentos.design.TakuListRow
import org.agentos.design.TakuListRowType
import org.agentos.design.TakuSize
import org.agentos.design.TakuSpace
import org.agentos.design.TakuText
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
    private val defaultUa = style.text("", TakuText.BODY_14, TakuColors::labelsSecondary)
    private val effectiveUa = style.text("", TakuText.BODY_14)
    private val appliedUa = style.text("", TakuText.BODY_14, TakuColors::labelsSecondary)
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
    private val desktopRow = TakuListRow(context).apply {
        type = TakuListRowType.TOGGLE
        setLabel(context.getText(R.string.surf_desktop_default))
        setNote(context.getText(R.string.surf_desktop_default_hint))
        setOnClickListener {
            // The row flips its switch on tap; the saved setting decides what it shows (render).
            checked = currentDesktop
            submitPatch(JSONObject().put("desktopMode", !currentDesktop))
        }
    }
    private val zoomValue = style.text("100%", TakuText.LABEL_16).apply {
        gravity = Gravity.CENTER
        minWidth = style.dp(TakuSize.TOUCH_TARGET)
    }
    private val zoomPreview = style.text("", TakuText.BODY_14, TakuColors::labelsSecondary)
    private val clearHistoryRow = TakuListRow(context).apply {
        type = TakuListRowType.DESTRUCTIVE
        setLabel(context.getText(R.string.surf_clear_history))
        setOnClickListener {
            style.confirm(context.getText(R.string.surf_clear_history_confirm), context.getText(R.string.surf_clear_history)) {
                clearHistory { updateHistoryCount(0) }
            }
        }
    }

    // TakuTextField is one 48dp line; a User-Agent needs several.
    private val editor = style.multilineField(context.getText(R.string.surf_custom_ua), code = false).apply {
        textDirection = TEXT_DIRECTION_LTR
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_MULTI_LINE
        minLines = 2
        maxLines = 4
    }
    /** Error text under the field in the destructive color, as TakuTextField shows it. */
    private val editorError = style.text("", TakuText.CAPTION_12_COMPACT, TakuColors::labelsDestructive).apply {
        visibility = GONE
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val save = style.button(context.getText(R.string.surf_ua_save), TakuButtonHierarchy.PRIMARY) {
        submitUa(editor.text.toString())
    }
    private val restore = style.button(context.getText(R.string.surf_ua_restore), TakuButtonHierarchy.SECONDARY) {
        submitUa(null)
    }

    init {
        orientation = VERTICAL
        style.themed(this) { setBackgroundColor(it.backgroundsPrimary) }
        isFocusableInTouchMode = true

        // Top App Bar
        addView(TakuHeader(context).apply {
            setTitle(context.getText(R.string.surf_settings))
            setAction(false, TakuIcon.ARROW_LEFT, context.getText(R.string.surf_chrome_back)) { back() }
            leading.tooltipText = context.getText(R.string.surf_chrome_back)
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val body = LinearLayout(context).apply {
            orientation = VERTICAL
            setPaddingRelative(style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.SMALL), style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.LARGE))

            // Section 1: Browsing & Display
            val browsing = TakuListGroup(context).apply {
                setTitle(context.getText(R.string.surf_search_and_display))
                // The engine choice: the library's buttons in a row (it has no segmented control).
                addRow(LinearLayout(context).apply {
                    orientation = VERTICAL
                    val vertical = style.dp(TakuSpace.STANDARD)
                    setPadding(0, vertical, 0, vertical)
                    addView(style.text(context.getText(R.string.surf_search_engine), TakuText.BODY_16_24))
                    addView(HorizontalScrollView(context).apply {
                        isHorizontalScrollBarEnabled = false
                        addView(engineRow, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                    }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.REGULAR) })
                })
                addRow(desktopRow)
                addRow(LinearLayout(context).apply {
                    orientation = VERTICAL
                    val vertical = style.dp(TakuSpace.STANDARD)
                    setPadding(0, vertical, 0, vertical)
                    addView(LinearLayout(context).apply {
                        orientation = HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        addView(style.text(context.getText(R.string.surf_text_size), TakuText.BODY_16_24),
                            LayoutParams(0, WRAP_CONTENT, 1f))
                        addView(style.button("A−", TakuButtonHierarchy.SECONDARY, TakuButtonSize.COMPACT) {
                            val next = (currentZoom - 10).coerceAtLeast(75)
                            if (next != currentZoom) submitPatch(JSONObject().put("textZoom", next))
                        })
                        addView(zoomValue, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            marginStart = style.dp(TakuSpace.COMPACT)
                            marginEnd = style.dp(TakuSpace.COMPACT)
                        })
                        addView(style.button("A+", TakuButtonHierarchy.SECONDARY, TakuButtonSize.COMPACT) {
                            val next = (currentZoom + 10).coerceAtMost(175)
                            if (next != currentZoom) submitPatch(JSONObject().put("textZoom", next))
                        })
                    }, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                    addView(zoomPreview, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.SMALL) })
                })
            }
            addView(browsing, LayoutParams(MATCH_PARENT, WRAP_CONTENT))

            // Section 2: Privacy & Data. Clearing the owner's history and site data is not offered
            // on a window off the phone's own display, such as an Agent's BScreen.
            if (ownerData) {
                val privacy = TakuListGroup(context).apply {
                    setTitle(context.getText(R.string.surf_privacy_data))
                    addRow(clearHistoryRow)
                    addRow(TakuListRow(context).apply {
                        type = TakuListRowType.DESTRUCTIVE
                        setLabel(context.getText(R.string.surf_clear_cache_cookies))
                        setOnClickListener {
                            style.confirm(context.getText(R.string.surf_clear_cache_cookies_confirm), context.getText(R.string.surf_chrome_clear)) {
                                clearCacheCookies()
                            }
                        }
                    })
                }
                addView(privacy, sectionLp())
            }

            // Section 3: User-Agent
            val ua = TakuListGroup(context).apply {
                setTitle(context.getText(R.string.surf_user_agent))
                addRow(LinearLayout(context).apply {
                    orientation = VERTICAL
                    val vertical = style.dp(TakuSpace.STANDARD)
                    setPadding(0, style.dp(TakuSpace.SMALL), 0, vertical)
                    uaRow(R.string.surf_ua_default, defaultUa)
                    uaRow(R.string.surf_ua_effective, effectiveUa)
                    uaRow(R.string.surf_ua_applied, appliedUa)
                    addView(style.text(context.getText(R.string.surf_ua_reload_hint), TakuText.CAPTION_12_COMPACT, TakuColors::labelsSecondary),
                        LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.REGULAR) })
                    addView(editor, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.REGULAR) })
                    addView(editorError, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.SMALL) })
                    val btnRow = LinearLayout(context).apply {
                        orientation = HORIZONTAL
                        addView(save, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = style.dp(TakuSpace.SMALL) })
                        addView(restore, LayoutParams(0, WRAP_CONTENT, 1f))
                    }
                    addView(btnRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.REGULAR) })
                })
            }
            addView(ua, sectionLp())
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
        clearHistoryRow.setNote(if (count == 0) context.getString(R.string.surf_no_history)
            else context.resources.getQuantityString(R.plurals.surf_history_count, count, count))
    }

    private fun renderEnginePills() {
        engineRow.removeAllViews()
        SurfSearchEngine.entries.forEachIndexed { idx, engine ->
            val selected = engine.id == currentEngine
            val hierarchy = if (selected) TakuButtonHierarchy.PRIMARY else TakuButtonHierarchy.SECONDARY
            engineRow.addView(style.button(engine.label, hierarchy, TakuButtonSize.COMPACT) {
                if (!selected) submitPatch(JSONObject().put("searchEngine", engine.id))
            }.apply { isSelected = selected }, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                if (idx > 0) marginStart = style.dp(TakuSpace.SMALL)
            })
        }
    }

    private fun renderDesktopToggle() {
        desktopRow.checked = currentDesktop
    }

    private fun renderZoomPreview() {
        zoomValue.text = "$currentZoom%"
        zoomPreview.text = context.getString(R.string.surf_text_size_preview, currentZoom)
        // A sample of the chosen zoom, so it scales Body/14 rather than using a fixed style.
        val sizeSp = (TakuText.BODY_14.sizeSp * currentZoom / 100f).coerceIn(11f, 22f)
        zoomPreview.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        zoomPreview.setLineHeight(TypedValue.COMPLEX_UNIT_SP, sizeSp * TakuText.BODY_14.lineHeightSp / TakuText.BODY_14.sizeSp)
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
        showError(null)
        updateActions()
        updateSettings(JSONObject().put("userAgentOverride", override ?: JSONObject.NULL)) { result ->
            saving = false
            if (isAttachedToWindow) {
                result.onSuccess {
                    render(it)
                    editor.setText(savedText)
                }.onFailure { error ->
                    showError((error as? SurfError)?.message ?: context.getString(R.string.surf_operation_failed))
                }
                updateActions()
            }
        }
    }

    private fun showError(message: String?) {
        editorError.text = message
        editorError.visibility = if (message.isNullOrEmpty()) GONE else VISIBLE
    }

    private fun updateActions() {
        val ready = !saving && savedText != null
        editor.isEnabled = ready
        save.isEnabled = ready
        restore.isEnabled = ready && hasOverride
    }

    private fun LinearLayout.uaRow(label: Int, value: TextView) {
        addView(style.text(context.getText(label), TakuText.LABEL_12, TakuColors::labelsSecondary),
            LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.SMALL) })
        value.textDirection = TEXT_DIRECTION_LTR
        addView(value, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.EXTRA_TIGHT) })
    }

    private fun sectionLp() = LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
        topMargin = style.dp(TakuSpace.SECTION)
    }
}

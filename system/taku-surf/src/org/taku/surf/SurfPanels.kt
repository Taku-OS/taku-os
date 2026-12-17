package org.taku.surf

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.agentos.design.TakuButtonHierarchy
import org.agentos.design.TakuButtonSize
import org.agentos.design.TakuColors
import org.agentos.design.TakuIcon
import org.agentos.design.TakuListGroup
import org.agentos.design.TakuListRow
import org.agentos.design.TakuListRowType
import org.agentos.design.TakuPopupMenu
import org.agentos.design.TakuRadius
import org.agentos.design.TakuSearchField
import org.agentos.design.TakuSize
import org.agentos.design.TakuSpace
import org.agentos.design.TakuText
import org.agentos.design.TakuToastTone
import java.util.Locale

internal class SurfPanels(
    private val activity: Activity,
    private val style: SurfStyle,
    private val root: FrameLayout,
    private val chrome: ViewGroup,
) {
    data class Tab(val id: String, val title: String?, val url: String?, val preview: Bitmap? = null)
    /** A menu row (TakuListRow): [opens] rows lead to another sheet or page (Nav, with [badge] as the value); others act at once. */
    data class Item(val label: Int, val enabled: Boolean = true, val badge: String? = null, val opens: Boolean = true, val action: () -> Unit)
    data class QuickToggle(val label: CharSequence, val glyph: SurfGlyph, val active: Boolean = false, val enabled: Boolean = true, val action: () -> Unit)
    data class WebAppRow(val id: String, val kind: String, val name: String, val origin: String, val iconBase64: String?)
    data class ScriptRow(val identifier: String, val origin: String, val source: String)

    private var sheet: Sheet? = null
    val showingTabs get() = tabSheet != null
    private var tabSheet: TabSheet? = null

    fun dismiss(): Boolean {
        val current = sheet ?: return false
        root.removeView(current.overlay)
        chrome.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        chrome.descendantFocusability = current.previousFocusPolicy
        chrome.isFocusableInTouchMode = true
        current.previousFocus?.requestFocus()
        sheet = null
        tabSheet = null
        return true
    }

    fun selectTab(id: String?) {
        tabSheet?.select(id)
    }

    fun refreshTabs(entries: List<Tab>) {
        tabSheet?.render(entries)
    }

    fun tabs(
        entries: List<Tab>,
        selectedId: String?,
        open: (String) -> Unit,
        create: () -> Unit,
        close: (String, (List<Tab>) -> Unit) -> Unit,
        closeAll: (() -> Unit) -> Unit,
    ) {
        dismiss()
        val tabs = TabSheet(selectedId, open, create, close, closeAll)
        tabSheet = tabs
        tabs.show(entries)
    }

    fun quickMenu(
        pageTitle: String?,
        pageUrl: String?,
        toggles: List<QuickToggle>,
        textZoom: Int,
        onZoomChange: (Int) -> Unit,
        onCopyUrl: (() -> Unit)?,
        onShareUrl: (() -> Unit)?,
        groups: List<List<Item>>,
    ) {
        dismiss()
        val sheet = Sheet(R.string.surf_chrome_more)

        // Current page card
        if (!pageUrl.isNullOrBlank()) {
            val host = style.displayHost(pageUrl)
            val title = pageTitle?.trim()?.takeIf { it.isNotEmpty() } ?: host.ifEmpty { pageUrl }
            val pageCard = style.card(LinearLayout(activity)).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPaddingRelative(style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.INTERMEDIATE), style.dp(TakuSpace.SMALL), style.dp(TakuSpace.INTERMEDIATE))
                addView(style.siteIconBadge(title, pageUrl, TakuSize.BUTTON_DEFAULT),
                    LinearLayout.LayoutParams(style.dp(TakuSize.BUTTON_DEFAULT), style.dp(TakuSize.BUTTON_DEFAULT)).apply { marginEnd = style.dp(TakuSpace.REGULAR) })
                val info = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(style.singleLine(style.text(title, TakuText.LABEL_16)))
                    addView(style.singleLine(style.text(pageUrl, TakuText.CAPTION_12_COMPACT, TakuColors::labelsSecondary), TextUtils.TruncateAt.MIDDLE).apply {
                        textDirection = View.TEXT_DIRECTION_LTR
                    }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.EXTRA_TIGHT) })
                }
                addView(info, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                if (onCopyUrl != null) {
                    addView(cell(style.iconButton(TakuIcon.COPY, activity.getText(R.string.surf_chrome_copy_url)) {
                        dismiss()
                        onCopyUrl()
                    }))
                }
                if (onShareUrl != null) {
                    addView(cell(style.iconButton(TakuIcon.SHARE, activity.getText(R.string.surf_share)) {
                        dismiss()
                        onShareUrl()
                    }))
                }
            }
            sheet.rows.addView(pageCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = style.dp(TakuSpace.REGULAR) })
        }

        // 4-Column Quick Toggle Grid
        if (toggles.isNotEmpty()) {
            val grid = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                weightSum = toggles.size.toFloat()
            }
            toggles.forEachIndexed { idx, toggle ->
                // A tile with a glyph over its label; the library has no tile control. Active tiles take the Primary action colors.
                val fill: SurfInk = if (toggle.active) TakuColors::actionsPrimaryBackground else TakuColors::fillsTagBackground
                val ink: SurfInk = if (toggle.active) TakuColors::actionsPrimaryForeground else TakuColors::labelsPrimary
                val tile = style.fill(style.pressable(), fill, TakuRadius.COMPACT_CARDS).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(style.dp(TakuSpace.COMPACT), style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.COMPACT), style.dp(TakuSpace.INTERMEDIATE))
                    isEnabled = toggle.enabled
                    isClickable = toggle.enabled
                    isFocusable = toggle.enabled
                    setOnClickListener {
                        dismiss()
                        toggle.action()
                    }
                    addView(style.glyph(toggle.glyph, TakuSize.ICON_BUTTON_ICON_COMFORTABLE, ink),
                        LinearLayout.LayoutParams(style.dp(TakuSize.ICON_BUTTON_ICON_COMFORTABLE), style.dp(TakuSize.ICON_BUTTON_ICON_COMFORTABLE)))
                    addView(style.singleLine(style.text(toggle.label, TakuText.LABEL_12, ink)).apply {
                        gravity = Gravity.CENTER
                    }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.COMPACT) })
                }
                grid.addView(tile, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = style.dp(TakuSpace.SMALL)
                })
            }
            sheet.rows.addView(grid, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = style.dp(TakuSpace.REGULAR) })
        }

        // Inline Text Size Stepper Card
        var liveZoom = textZoom
        val zoomLabel = style.text("$liveZoom%", TakuText.LABEL_16).apply {
            gravity = Gravity.CENTER
            minWidth = style.dp(TakuSize.TOUCH_TARGET)
        }
        val zoomCard = style.card(LinearLayout(activity)).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.SMALL), style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.SMALL))
            minimumHeight = style.dp(TakuSize.LIST_ROW_MIN_HEIGHT)
            addView(style.text(activity.getText(R.string.surf_text_size), TakuText.BODY_16_24),
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(style.button("A−", TakuButtonHierarchy.SECONDARY, TakuButtonSize.COMPACT) {
                liveZoom = (liveZoom - 10).coerceAtLeast(75)
                zoomLabel.text = "$liveZoom%"
                onZoomChange(liveZoom)
            })
            addView(zoomLabel, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginStart = style.dp(TakuSpace.COMPACT)
                marginEnd = style.dp(TakuSpace.COMPACT)
            })
            addView(style.button("A+", TakuButtonHierarchy.SECONDARY, TakuButtonSize.COMPACT) {
                liveZoom = (liveZoom + 10).coerceAtMost(175)
                zoomLabel.text = "$liveZoom%"
                onZoomChange(liveZoom)
            })
        }
        sheet.rows.addView(zoomCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = style.dp(TakuSpace.REGULAR) })

        // Grouped Action Cards
        addMenuGroups(sheet, groups)
        sheet.show()
    }

    fun menu(title: Int, groups: List<List<Item>>) {
        dismiss()
        val sheet = Sheet(title)
        addMenuGroups(sheet, groups)
        sheet.show()
    }

    private fun addMenuGroups(sheet: Sheet, groups: List<List<Item>>) {
        groups.forEachIndexed { gIdx, group ->
            val card = TakuListGroup(activity)
            group.forEach { item -> card.addRow(createMenuRow(item)) }
            sheet.rows.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                if (gIdx > 0) topMargin = style.dp(TakuSpace.REGULAR)
            })
        }
    }

    private fun createMenuRow(item: Item) = TakuListRow(activity).apply {
        type = if (item.opens) TakuListRowType.NAV else TakuListRowType.ACTION
        setLabel(activity.getText(item.label))
        setValue(item.badge?.takeIf { it.isNotBlank() })
        isEnabled = item.enabled
        isClickable = item.enabled
        isFocusable = item.enabled
        setOnClickListener {
            dismiss()
            item.action()
        }
    }

    fun bookmarksSheet(
        bookmarks: List<SurfBookmark>,
        onOpen: (String) -> Unit,
        onRemove: (SurfBookmark, (List<SurfBookmark>) -> Unit) -> Unit,
    ) {
        dismiss()
        var currentList = bookmarks
        val countView = style.text("${bookmarks.size}", TakuText.CAPTION_12_COMPACT, TakuColors::labelsSecondary)
        val sheet = Sheet(R.string.surf_bookmarks, subtitle = countView)
        val listHost = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val filterInput = createSearchBox(sheet, R.string.surf_filter_bookmarks)
        sheet.rows.addView(listHost, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        fun renderList(query: String) {
            countView.text = "${currentList.size}"
            listHost.removeAllViews()
            val q = query.trim().lowercase(Locale.ROOT)
            val filtered = currentList.filter {
                q.isEmpty() || it.title.lowercase(Locale.ROOT).contains(q) || it.url.lowercase(Locale.ROOT).contains(q)
            }
            if (filtered.isEmpty()) {
                listHost.addView(style.emptyCard(activity.getText(R.string.surf_no_bookmarks)))
                return
            }
            val card = TakuListGroup(activity)
            filtered.forEach { bm ->
                val host = style.displayHost(bm.url)
                val title = bm.title.ifBlank { host }
                val remove = style.iconButton(TakuIcon.CLOSE, activity.getText(R.string.surf_remove), size = TakuButtonSize.COMPACT) {
                    onRemove(bm) { updated ->
                        currentList = updated
                        renderList(filterInput.text.toString())
                    }
                }
                card.addRow(style.leadingRow(style.siteIconBadge(title, bm.url, SITE_ICON_DP), SITE_ICON_DP,
                    title, host.ifEmpty { bm.url }, cell(remove)) {
                    dismiss()
                    onOpen(bm.url)
                })
            }
            listHost.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        filterInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = renderList(s?.toString().orEmpty())
        })
        renderList("")
        sheet.show()
    }

    fun historySheet(
        entries: List<SurfHistoryEntry>,
        onOpen: (String) -> Unit,
        onClearAll: ((List<SurfHistoryEntry>) -> Unit) -> Unit,
    ) {
        dismiss()
        var currentList = entries
        val countView = style.text("${entries.size}", TakuText.CAPTION_12_COMPACT, TakuColors::labelsSecondary)
        val sheet = Sheet(R.string.surf_history, subtitle = countView)
        val listHost = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val filterInput = createSearchBox(sheet, R.string.surf_filter_history)

        val clearPill = style.button(activity.getText(R.string.surf_clear_history), TakuButtonHierarchy.SECONDARY, TakuButtonSize.COMPACT) {
            style.confirm(activity.getText(R.string.surf_clear_history_confirm), activity.getText(R.string.surf_clear_history)) {
                onClearAll { updated ->
                    currentList = updated
                    renderHistory(filterInput.text.toString(), currentList, countView, listHost, onOpen)
                }
            }
        }
        if (entries.isNotEmpty()) {
            sheet.header.addView(clearPill, 1, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(TakuSpace.SMALL) })
        }

        sheet.rows.addView(listHost, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        filterInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) =
                renderHistory(s?.toString().orEmpty(), currentList, countView, listHost, onOpen)
        })
        renderHistory("", currentList, countView, listHost, onOpen)
        sheet.show()
    }

    private fun renderHistory(
        query: String,
        currentList: List<SurfHistoryEntry>,
        countView: TextView,
        listHost: LinearLayout,
        onOpen: (String) -> Unit,
    ) {
        countView.text = "${currentList.size}"
        listHost.removeAllViews()
        val q = query.trim().lowercase(Locale.ROOT)
        val filtered = currentList.filter {
            q.isEmpty() || it.title.lowercase(Locale.ROOT).contains(q) || it.url.lowercase(Locale.ROOT).contains(q)
        }
        if (filtered.isEmpty()) {
            listHost.addView(style.emptyCard(activity.getText(R.string.surf_no_history)))
            return
        }
        val card = TakuListGroup(activity)
        filtered.forEach { entry ->
            val host = style.displayHost(entry.url)
            val title = entry.title.ifBlank { host }
            card.addRow(style.leadingRow(style.siteIconBadge(title, entry.url, SITE_ICON_DP), SITE_ICON_DP,
                title, host.ifEmpty { entry.url },
                style.text(style.relativeTime(entry.visitedAt), TakuText.CAPTION_12_COMPACT, TakuColors::labelsTertiary)) {
                dismiss()
                onOpen(entry.url)
            })
        }
        listHost.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    fun webAppsSheet(
        apps: List<WebAppRow>,
        onOpen: (String) -> Unit,
        onRemove: (String) -> Unit,
    ) {
        dismiss()
        val sheet = Sheet(R.string.surf_installed_websites)
        if (apps.isEmpty()) {
            sheet.rows.addView(style.emptyCard(activity.getText(R.string.surf_no_installed_websites)))
        } else {
            val card = TakuListGroup(activity)
            apps.forEach { app ->
                val actions = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(style.button(activity.getText(R.string.surf_open), TakuButtonHierarchy.PRIMARY, TakuButtonSize.COMPACT) {
                        dismiss()
                        onOpen(app.id)
                    }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(TakuSpace.SMALL) })
                    addView(cell(style.iconButton(TakuIcon.TRASH, activity.getText(R.string.surf_remove_from_home),
                        TakuButtonHierarchy.DESTRUCTIVE, TakuButtonSize.COMPACT) {
                        dismiss()
                        onRemove(app.id)
                    }))
                }
                card.addRow(style.leadingRow(appIcon(app.iconBase64, app.name, APP_ICON_DP), APP_ICON_DP,
                    app.name, app.origin, actions, null))
            }
            sheet.rows.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        sheet.show()
    }

    fun installPreviewSheet(
        titleRes: Int,
        name: String,
        origin: String,
        kind: String,
        notes: List<String>,
        iconBase64: String?,
        onConfirm: () -> Unit,
    ) {
        dismiss()
        val sheet = Sheet(titleRes)
        val iconSize = TakuSize.BUTTON_COMFORTABLE
        val previewCard = style.card(LinearLayout(activity)).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.STANDARD))
            addView(appIcon(iconBase64, name, iconSize),
                LinearLayout.LayoutParams(style.dp(iconSize), style.dp(iconSize)).apply { marginEnd = style.dp(TakuSpace.STANDARD) })
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(style.text(name, TakuText.LABEL_16))
                addView(style.text(origin, TakuText.BODY_14, TakuColors::labelsSecondary),
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.EXTRA_TIGHT) })
                addView(style.tag(kind.uppercase(Locale.ROOT), TakuColors::accentsBrand),
                    LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.COMPACT) })
            }
            addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        sheet.rows.addView(previewCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        if (notes.isNotEmpty()) {
            sheet.rows.addView(style.text(notes.joinToString("\n"), TakuText.BODY_14, TakuColors::labelsSecondary),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.REGULAR) })
        }
        sheet.rows.addView(style.button(activity.getText(R.string.surf_add_to_home), TakuButtonHierarchy.PRIMARY) {
            dismiss()
            onConfirm()
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.STANDARD) })
        sheet.show()
    }

    fun scriptsSheet(scripts: List<ScriptRow>, onRemove: (String) -> Unit) {
        dismiss()
        val sheet = Sheet(R.string.surf_registered_scripts)
        if (scripts.isEmpty()) {
            sheet.rows.addView(style.emptyCard(activity.getText(R.string.surf_no_scripts)))
        } else {
            scripts.forEachIndexed { idx, row ->
                val card = style.card(LinearLayout(activity)).apply {
                    orientation = LinearLayout.VERTICAL
                    setPaddingRelative(style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.STANDARD))
                    val head = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        addView(style.text(row.origin, TakuText.LABEL_14),
                            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                        addView(style.button(activity.getText(R.string.surf_remove), TakuButtonHierarchy.SECONDARY, TakuButtonSize.COMPACT) {
                            dismiss()
                            onRemove(row.identifier)
                        })
                    }
                    addView(head, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                    addView(codeText(row.source.take(240), TakuColors::labelsSecondary).apply {
                        setPaddingRelative(style.dp(TakuSpace.INTERMEDIATE), style.dp(TakuSpace.SMALL), style.dp(TakuSpace.INTERMEDIATE), style.dp(TakuSpace.SMALL))
                        style.fill(this, TakuColors::fillsControlBackground, TakuRadius.MEDIUM_ELEMENTS)
                    }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.SMALL) })
                }
                sheet.rows.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    if (idx > 0) topMargin = style.dp(TakuSpace.SMALL)
                })
            }
        }
        sheet.show()
    }

    fun codeInputSheet(title: CharSequence, onSubmit: (String) -> Unit) {
        dismiss()
        val sheet = Sheet(R.string.surf_page_tools, customTitle = title)
        val input = style.multilineField("document.title", code = true).apply {
            minLines = 4
            maxLines = 8
        }
        sheet.rows.addView(input, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        sheet.rows.addView(style.button(activity.getText(R.string.surf_submit), TakuButtonHierarchy.PRIMARY) {
            val code = input.text.toString()
            dismiss()
            onSubmit(code)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.REGULAR) })
        sheet.show()
        input.requestFocus()
    }

    fun codeOutputSheet(title: CharSequence, content: String) {
        dismiss()
        val sheet = Sheet(R.string.surf_diagnostics, customTitle = title)
        val copyPill = style.button(activity.getText(R.string.surf_copy), TakuButtonHierarchy.SECONDARY, TakuButtonSize.COMPACT) {
            val cm = activity.getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText(title, content))
            style.toast(root, TakuToastTone.SUCCESS, R.string.surf_copied_text)
        }
        sheet.header.addView(copyPill, 1, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(TakuSpace.SMALL) })
        val codeBox = style.card(codeText(content, TakuColors::labelsPrimary), TakuRadius.COMPACT_CARDS).apply {
            setPaddingRelative(style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.REGULAR))
            setTextIsSelectable(true)
        }
        sheet.rows.addView(codeBox, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        sheet.show()
    }

    /** Code in the design system's JetBrains Mono at Body/14. */
    private fun codeText(content: String, ink: SurfInk) = style.text(content, TakuText.BODY_14, ink).apply {
        typeface = style.mono
    }

    /** The list filter: the library's search field, above the list. */
    private fun createSearchBox(sheet: Sheet, hintRes: Int): EditText {
        val field = TakuSearchField(activity)
        field.editText.hint = activity.getText(hintRes)
        sheet.rows.addView(field, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = style.dp(TakuSpace.REGULAR) })
        return field.editText
    }

    private fun appIcon(iconBase64: String?, name: String, sizeDp: Float): View {
        val bmp = iconBase64?.let { raw ->
            runCatching {
                val bytes = Base64.decode(raw, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
        }
        return if (bmp != null) style.bitmapBadge(bmp, sizeDp) else style.monogramBadge(name, sizeDp)
    }

    /** Centers a library button in its own frame, so it keeps its size and extends its own touch target. */
    private fun cell(control: View) = FrameLayout(activity).apply {
        val extent = style.dp(TakuSize.TOUCH_TARGET)
        minimumWidth = extent
        minimumHeight = extent
        addView(control, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
    }

    /**
     * A sheet over the browser in its own window, so the browser's back handling, focus and
     * accessibility stay as they are. Styled as the library's bottom sheet (TakuBottomSheet is a
     * separate dialog window): a floating card with 40dp corners over the scrim, Label/16 Tall title.
     * Glass cannot frost here (the page behind can be a WebView), so the surface is the popup menu's
     * opaque one (TakuPopupMenu.opaqueSurface).
     */
    private inner class Sheet(
        title: Int,
        subtitle: TextView? = null,
        widthCapDp: Float = TakuSize.SHEET_WIDTH,
        customTitle: CharSequence? = null,
    ) {
        val column = style.themed(LinearLayout(activity)) {
            background = org.agentos.design.TakuShapes.fill(context, TakuPopupMenu.opaqueSurface(it), TakuRadius.SHEETS)
        }.apply {
            orientation = LinearLayout.VERTICAL
            clipToOutline = true
            val padding = style.dp(TakuSpace.STANDARD)
            setPadding(padding, padding, padding, padding)
            isClickable = true
        }
        val header = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply {
            addView(rows, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val previousFocus = chrome.findFocus()
        val previousFocusPolicy = chrome.descendantFocusability
        val overlay = object : FrameLayout(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val maxW = View.MeasureSpec.getSize(widthMeasureSpec)
                val maxH = View.MeasureSpec.getSize(heightMeasureSpec)
                val margin = style.dp(TakuSpace.STANDARD)
                column.layoutParams.width = minOf(maxW - 2 * margin, style.dp(widthCapDp)).coerceAtLeast(0)
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                val capH = (maxH * 0.86f).toInt()
                if (column.measuredHeight > capH && capH > 0) {
                    val wSpec = View.MeasureSpec.makeMeasureSpec(column.measuredWidth, View.MeasureSpec.EXACTLY)
                    val hSpec = View.MeasureSpec.makeMeasureSpec(capH, View.MeasureSpec.AT_MOST)
                    column.measure(wSpec, hSpec)
                }
            }
        }.apply {
            style.themed(this) { setBackgroundColor(it.overlaysScrim) }
            setOnClickListener { dismiss() }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            accessibilityPaneTitle = customTitle ?: activity.getText(title)
            isFocusableInTouchMode = true
            addView(column, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = style.dp(TakuSpace.STANDARD)
            })
        }

        init {
            val heading = style.text(customTitle ?: activity.getText(title), TakuText.LABEL_16_TALL).apply {
                isAccessibilityHeading = true
            }
            val labels = if (subtitle == null) heading else LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(heading)
                addView(subtitle)
            }
            labels.setPaddingRelative(style.dp(TakuSpace.TIGHT), 0, style.dp(TakuSpace.SMALL), 0)
            header.addView(labels, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            header.addView(cell(style.iconButton(TakuIcon.CLOSE, activity.getText(R.string.surf_done),
                TakuButtonHierarchy.SECONDARY, TakuButtonSize.COMPACT) { dismiss() }))
            column.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = style.dp(TakuSpace.REGULAR) })
            column.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }

        fun show() {
            sheet = this
            chrome.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            chrome.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            chrome.isFocusableInTouchMode = false
            chrome.isFocusable = false
            root.addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            overlay.alpha = 0f
            column.translationY = style.dp(TakuSpace.SPACIOUS).toFloat()
            overlay.animate().alpha(1f).setDuration(160L).start()
            column.animate().translationY(0f).setDuration(200L).setInterpolator(DecelerateInterpolator()).start()
            overlay.requestFocus()
        }
    }

    private inner class TabSheet(
        private var selectedId: String?,
        private val open: (String) -> Unit,
        create: () -> Unit,
        private val close: (String, (List<Tab>) -> Unit) -> Unit,
        closeAll: (() -> Unit) -> Unit,
    ) {
        private val count = style.text("", TakuText.CAPTION_12_COMPACT, TakuColors::labelsSecondary)
        private val sheet = Sheet(R.string.surf_chrome_tabs, count, widthCapDp = TAB_SHEET_WIDTH_DP)
        private val cards = mutableMapOf<String, TabCard>()
        private var currentTabs: List<Tab> = emptyList()
        private var nextOrdinal = 1
        private val ordinals = mutableMapOf<String, Int>()
        private val closeAllBtn = style.button(activity.getText(R.string.surf_close_all_tabs), TakuButtonHierarchy.SECONDARY, TakuButtonSize.COMPACT) {
            style.confirm(activity.getText(R.string.surf_close_all_tabs_confirm), activity.getText(R.string.surf_close_all_tabs)) {
                closeAll { if (tabSheet === this@TabSheet) this@SurfPanels.dismiss() }
            }
        }
        private val newTab = style.button(activity.getText(R.string.surf_new_tab), TakuButtonHierarchy.PRIMARY, icon = TakuIcon.PLUS) {
            dismiss()
            create()
        }.apply {
            contentDescription = activity.getText(R.string.surf_new_tab)
        }

        init {
            sheet.header.addView(closeAllBtn, 1, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(TakuSpace.SMALL) })
            sheet.column.addView(newTab, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.REGULAR) })
        }

        fun show(tabs: List<Tab>) {
            render(tabs)
            sheet.show()
        }

        fun select(id: String?) {
            if (id == selectedId) return
            selectedId?.let(cards::get)?.setCurrent(false)
            selectedId = id
            id?.let(cards::get)?.setCurrent(true)
        }

        fun render(tabs: List<Tab>) {
            currentTabs = tabs
            count.text = activity.resources.getQuantityString(R.plurals.surf_tab_count, tabs.size, tabs.size)
            closeAllBtn.visibility = if (tabs.isEmpty()) View.GONE else View.VISIBLE
            sheet.rows.removeAllViews()
            cards.clear()

            if (tabs.isEmpty()) {
                sheet.rows.addView(style.emptyCard(activity.getText(R.string.surf_no_tabs)))
                return
            }

            val baseLabels = tabs.map { tab ->
                val cleanTitle = tab.title?.replace(titleSeparators, " ")?.trim()?.takeIf(String::isNotEmpty)
                cleanTitle ?: tab.url?.let(style::displayHost)?.takeIf(String::isNotEmpty) ?: activity.getString(R.string.surf_blank_page)
            }
            val labelCounts = baseLabels.groupingBy { it }.eachCount()

            tabs.chunked(2).forEachIndexed { rowIdx, pair ->
                val rowLayout = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    weightSum = 2f
                }
                pair.forEachIndexed { colIdx, tab ->
                    val globalIdx = rowIdx * 2 + colIdx
                    val base = baseLabels[globalIdx]
                    val ord = ordinals.getOrPut(tab.id) { nextOrdinal++ }
                    val displayLabel = if (labelCounts.getValue(base) > 1) {
                        activity.getString(R.string.surf_duplicate_tab, base, ord)
                    } else base
                    val card = TabCard(tab, displayLabel, tab.id == selectedId)
                    cards[tab.id] = card
                    rowLayout.addView(card.container, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                        if (colIdx == 0) marginEnd = style.dp(TakuSpace.COMPACT) else marginStart = style.dp(TakuSpace.COMPACT)
                    })
                }
                if (pair.size == 1) {
                    rowLayout.addView(View(activity), LinearLayout.LayoutParams(0, 0, 1f).apply { marginStart = style.dp(TakuSpace.COMPACT) })
                }
                sheet.rows.addView(rowLayout, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    if (rowIdx > 0) topMargin = style.dp(TakuSpace.REGULAR)
                })
            }
        }

        /** A tab's page preview card; the library has no preview card. */
        private inner class TabCard(val tab: Tab, val displayLabel: String, current: Boolean) {
            private val currentLabel = activity.getText(R.string.surf_current_tab)
            private val host = style.displayHost(tab.url)
            private val activeDot = style.fill(View(activity), TakuColors::accentsBrand, TakuRadius.FULL).apply {
                visibility = if (current) View.VISIBLE else View.GONE
            }
            private val closeButton = style.iconButton(TakuIcon.CLOSE, activity.getString(R.string.surf_close_tab, displayLabel),
                size = TakuButtonSize.COMPACT) {
                close(tab.id) { updated ->
                    if (tabSheet === this@TabSheet) render(updated)
                }
            }
            val container = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                clipToOutline = true
                isClickable = true
                isFocusable = true
                isScreenReaderFocusable = true
                setOnClickListener {
                    dismiss()
                    open(tab.id)
                }

                // Mini Header
                val topBar = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPaddingRelative(style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.TIGHT), style.dp(TakuSpace.TIGHT), style.dp(TakuSpace.TIGHT))
                    addView(activeDot, LinearLayout.LayoutParams(style.dp(TakuSize.STATUS_DOT), style.dp(TakuSize.STATUS_DOT)).apply {
                        marginEnd = style.dp(TakuSpace.COMPACT)
                    })
                    addView(style.singleLine(style.text(displayLabel, TakuText.LABEL_14)), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    addView(cell(closeButton))
                }
                addView(topBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                addView(org.agentos.design.TakuDivider(activity), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

                // Visual Preview Body
                val previewFrame = style.themed(FrameLayout(activity)) { setBackgroundColor(it.backgroundsSecondary) }.apply {
                    if (tab.preview != null && !tab.preview.isRecycled) {
                        val bmp = tab.preview
                        val iv = object : ImageView(activity) {
                            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                                super.onSizeChanged(w, h, oldw, oldh)
                                if (w > 0 && bmp.width > 0) {
                                    val s = w.toFloat() / bmp.width.toFloat()
                                    imageMatrix = android.graphics.Matrix().apply { setScale(s, s) }
                                }
                            }
                        }.apply {
                            setImageBitmap(bmp)
                            scaleType = ImageView.ScaleType.MATRIX
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        }
                        addView(iv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                    } else {
                        val placeholder = LinearLayout(activity).apply {
                            orientation = LinearLayout.VERTICAL
                            gravity = Gravity.CENTER
                            val padding = style.dp(TakuSpace.INTERMEDIATE)
                            setPadding(padding, padding, padding, padding)
                            addView(style.siteIconBadge(displayLabel, tab.url, TakuSize.BUTTON_COMFORTABLE),
                                LinearLayout.LayoutParams(style.dp(TakuSize.BUTTON_COMFORTABLE), style.dp(TakuSize.BUTTON_COMFORTABLE)))
                            if (host.isNotEmpty()) {
                                addView(style.singleLine(style.text(host, TakuText.CAPTION_12_COMPACT, TakuColors::labelsSecondary)).apply {
                                    gravity = Gravity.CENTER
                                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.SMALL) })
                            }
                        }
                        addView(placeholder, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                    }
                }
                addView(previewFrame, LinearLayout.LayoutParams(MATCH_PARENT, style.dp(TAB_PREVIEW_DP)))

                // Footer Domain Strip
                if (host.isNotEmpty()) {
                    addView(org.agentos.design.TakuDivider(activity), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                    addView(style.singleLine(style.text(host, TakuText.CAPTION_12_COMPACT, TakuColors::labelsSecondary)).apply {
                        textDirection = View.TEXT_DIRECTION_LTR
                        setPaddingRelative(style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.SMALL), style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.SMALL))
                    }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                }
            }

            init {
                setCurrent(current)
            }

            fun setCurrent(current: Boolean) {
                // The current tab's outline is the brand accent; the others a separator line.
                style.themed(container) {
                    background = org.agentos.design.TakuShapes.fill(context, it.backgroundsPrimary, TakuRadius.COMPACT_CARDS)
                    foreground = if (current) {
                        org.agentos.design.TakuShapes.fill(context, 0, TakuRadius.COMPACT_CARDS, it.accentsBrand, TakuSpace.EXTRA_TIGHT)
                    } else {
                        org.agentos.design.TakuShapes.fill(context, 0, TakuRadius.COMPACT_CARDS, it.separatorsDefault, TakuSize.DIVIDER)
                    }
                }
                container.stateDescription = if (current) currentLabel else null
                activeDot.visibility = if (current) View.VISIBLE else View.GONE
            }
        }
    }

    private companion object {
        val titleSeparators = Regex("[\\p{Cc}\\p{Z}\\u061C\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069\\uFEFF]+")
        /** Site and app icons in list rows. */
        const val SITE_ICON_DP = TakuSize.BUTTON_COMPACT + TakuSpace.TIGHT
        const val APP_ICON_DP = TakuSize.BUTTON_DEFAULT
        /** The tab grid is wider than a bottom sheet (TakuSize.SHEET_WIDTH) so two previews fit side by side on large screens. */
        const val TAB_SHEET_WIDTH_DP = 560f
        const val TAB_PREVIEW_DP = 144f
    }
}

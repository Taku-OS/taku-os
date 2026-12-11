package org.taku.surf

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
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
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

internal class SurfPanels(
    private val activity: Activity,
    private val style: SurfStyle,
    private val root: FrameLayout,
    private val chrome: ViewGroup,
) {
    data class Tab(val id: String, val title: String?, val url: String?, val preview: Bitmap? = null)
    data class Item(val label: Int, val glyph: SurfGlyph, val enabled: Boolean = true, val badge: String? = null, val action: () -> Unit)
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
        val sheet = Sheet(R.string.surf_chrome_more, sheetBg = style.wall)

        // Current page card
        if (!pageUrl.isNullOrBlank()) {
            val host = style.displayHost(pageUrl)
            val title = pageTitle?.trim()?.takeIf { it.isNotEmpty() } ?: host.ifEmpty { pageUrl }
            val pageCard = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = style.card(16)
                setPaddingRelative(style.dp(12), style.dp(10), style.dp(8), style.dp(10))
                addView(style.siteIconBadge(title, pageUrl, sizeDp = 38, radiusDp = 11),
                    LinearLayout.LayoutParams(style.dp(38), style.dp(38)).apply { marginEnd = style.dp(10) })
                val info = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(style.text(title, 14.5f, style.ink, style.medium).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    addView(style.text(pageUrl, 12f, style.muted).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.MIDDLE
                        textDirection = View.TEXT_DIRECTION_LTR
                    }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(1) })
                }
                addView(info, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                if (onCopyUrl != null) {
                    addView(style.icon(SurfGlyph.TABS, activity.getText(R.string.surf_chrome_copy_url), sizeDp = 18) {
                        dismiss()
                        onCopyUrl()
                    }, LinearLayout.LayoutParams(style.dp(40), style.dp(40)))
                }
                if (onShareUrl != null) {
                    addView(style.icon(SurfGlyph.SHARE, activity.getText(R.string.surf_share), sizeDp = 18) {
                        dismiss()
                        onShareUrl()
                    }, LinearLayout.LayoutParams(style.dp(40), style.dp(40)))
                }
            }
            sheet.rows.addView(pageCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = style.dp(12) })
        }

        // 4-Column Quick Toggle Grid
        if (toggles.isNotEmpty()) {
            val grid = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                weightSum = toggles.size.toFloat()
            }
            toggles.forEachIndexed { idx, toggle ->
                val tileBg = if (toggle.active) style.orangeSoft else style.surface
                val stroke = if (toggle.active) style.orange else style.border
                val iconTint = if (toggle.active) style.orange else style.ink
                val tile = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    background = style.ripple(tileBg, 14, stroke)
                    setPadding(style.dp(6), style.dp(11), style.dp(6), style.dp(10))
                    isEnabled = toggle.enabled
                    isClickable = toggle.enabled
                    isFocusable = toggle.enabled
                    alpha = if (toggle.enabled) 1f else 0.42f
                    setOnClickListener {
                        dismiss()
                        toggle.action()
                    }
                    val iv = ImageView(activity).apply {
                        setImageResource(toggle.glyph.resource)
                        imageTintList = ColorStateList.valueOf(iconTint)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    addView(iv, LinearLayout.LayoutParams(style.dp(20), style.dp(20)))
                    addView(style.text(toggle.label, 11.5f, if (toggle.active) style.orange else style.ink, style.medium).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        gravity = Gravity.CENTER
                    }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(6) })
                }
                grid.addView(tile, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = style.dp(8)
                })
            }
            sheet.rows.addView(grid, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = style.dp(10) })
        }

        // Inline Text Size Stepper Card
        var liveZoom = textZoom
        val zoomLabel = style.text("$liveZoom%", 14f, style.ink, style.medium).apply {
            gravity = Gravity.CENTER
            minWidth = style.dp(48)
        }
        val zoomCard = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = style.card(14)
            setPaddingRelative(style.dp(14), style.dp(8), style.dp(10), style.dp(8))
            addView(style.text(activity.getText(R.string.surf_text_size), 14f, style.ink, style.medium),
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(style.pill("A−") {
                liveZoom = (liveZoom - 10).coerceAtLeast(75)
                zoomLabel.text = "$liveZoom%"
                onZoomChange(liveZoom)
            })
            addView(zoomLabel, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginStart = style.dp(6)
                marginEnd = style.dp(6)
            })
            addView(style.pill("A+") {
                liveZoom = (liveZoom + 10).coerceAtMost(175)
                zoomLabel.text = "$liveZoom%"
                onZoomChange(liveZoom)
            })
        }
        sheet.rows.addView(zoomCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = style.dp(12) })

        // Grouped Action Cards
        groups.forEachIndexed { gIdx, group ->
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = style.card(16)
                clipToOutline = true
            }
            group.forEachIndexed { idx, item ->
                if (idx > 0) {
                    card.addView(View(activity).apply { setBackgroundColor(style.border) },
                        LinearLayout.LayoutParams(MATCH_PARENT, style.dp(1)).apply { marginStart = style.dp(48) })
                }
                card.addView(createMenuRow(item), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
            sheet.rows.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                if (gIdx > 0) topMargin = style.dp(10)
            })
        }
        sheet.show()
    }

    fun menu(title: Int, groups: List<List<Item>>) {
        dismiss()
        val sheet = Sheet(title, sheetBg = style.wall)
        groups.forEachIndexed { gIdx, group ->
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = style.card(16)
                clipToOutline = true
            }
            group.forEachIndexed { idx, item ->
                if (idx > 0) {
                    card.addView(View(activity).apply { setBackgroundColor(style.border) },
                        LinearLayout.LayoutParams(MATCH_PARENT, style.dp(1)).apply { marginStart = style.dp(48) })
                }
                card.addView(createMenuRow(item), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
            sheet.rows.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                if (gIdx > 0) topMargin = style.dp(10)
            })
        }
        sheet.show()
    }

    private fun createMenuRow(item: Item) = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = style.ripple(Color.TRANSPARENT, 0)
        setPaddingRelative(style.dp(14), style.dp(12), style.dp(14), style.dp(12))
        minimumHeight = style.dp(48)
        isEnabled = item.enabled
        isClickable = item.enabled
        isFocusable = item.enabled
        alpha = if (item.enabled) 1f else 0.42f
        setOnClickListener {
            dismiss()
            item.action()
        }
        val iv = ImageView(activity).apply {
            setImageResource(item.glyph.resource)
            imageTintList = ColorStateList.valueOf(style.ink)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(iv, LinearLayout.LayoutParams(style.dp(20), style.dp(20)).apply { marginEnd = style.dp(14) })
        addView(style.text(activity.getText(item.label), 15f, style.ink, style.medium),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (!item.badge.isNullOrBlank()) {
            addView(style.text(item.badge, 12f, style.muted, style.medium).apply {
                background = style.shape(style.wall, 10)
                setPaddingRelative(style.dp(8), style.dp(3), style.dp(8), style.dp(3))
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = style.dp(8) })
        }
    }

    fun bookmarksSheet(
        bookmarks: List<SurfBookmark>,
        onOpen: (String) -> Unit,
        onRemove: (SurfBookmark, (List<SurfBookmark>) -> Unit) -> Unit,
    ) {
        dismiss()
        var currentList = bookmarks
        val countView = style.text("${bookmarks.size}", 13f, style.muted)
        val sheet = Sheet(R.string.surf_bookmarks, subtitle = countView, sheetBg = style.wall)
        val listHost = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val filterInput = createSearchBox(R.string.surf_filter_bookmarks)
        sheet.rows.addView(filterInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = style.dp(10) })
        sheet.rows.addView(listHost, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        fun renderList(query: String) {
            countView.text = "${currentList.size}"
            listHost.removeAllViews()
            val q = query.trim().lowercase(Locale.ROOT)
            val filtered = currentList.filter {
                q.isEmpty() || it.title.lowercase(Locale.ROOT).contains(q) || it.url.lowercase(Locale.ROOT).contains(q)
            }
            if (filtered.isEmpty()) {
                listHost.addView(emptyCard(R.string.surf_no_bookmarks))
                return
            }
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = style.card(16)
                clipToOutline = true
            }
            filtered.forEachIndexed { idx, bm ->
                if (idx > 0) {
                    card.addView(View(activity).apply { setBackgroundColor(style.border) },
                        LinearLayout.LayoutParams(MATCH_PARENT, style.dp(1)).apply { marginStart = style.dp(56) })
                }
                val host = style.displayHost(bm.url)
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = style.ripple(Color.TRANSPARENT, 0)
                    setPaddingRelative(style.dp(12), style.dp(10), style.dp(6), style.dp(10))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        dismiss()
                        onOpen(bm.url)
                    }
                    addView(style.siteIconBadge(bm.title.ifBlank { host }, bm.url, sizeDp = 36, radiusDp = 10),
                        LinearLayout.LayoutParams(style.dp(36), style.dp(36)).apply { marginEnd = style.dp(12) })
                    val col = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(style.text(bm.title.ifBlank { host }, 14.5f, style.ink, style.medium).apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        })
                        addView(style.text(host.ifEmpty { bm.url }, 12f, style.muted).apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            textDirection = View.TEXT_DIRECTION_LTR
                        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(1) })
                    }
                    addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    addView(style.icon(SurfGlyph.CLOSE, activity.getText(R.string.surf_remove), tint = style.muted, sizeDp = 16) {
                        onRemove(bm) { updated ->
                            currentList = updated
                            renderList(filterInput.text.toString())
                        }
                    }, LinearLayout.LayoutParams(style.dp(40), style.dp(40)))
                }
                card.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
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
        val countView = style.text("${entries.size}", 13f, style.muted)
        val sheet = Sheet(R.string.surf_history, subtitle = countView, sheetBg = style.wall)
        val listHost = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val filterInput = createSearchBox(R.string.surf_filter_history)

        val clearPill = style.pill(activity.getText(R.string.surf_clear_history)) {
            AlertDialog.Builder(activity, R.style.SurfPanelDialogTheme)
                .setTitle(R.string.surf_clear_history_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.surf_clear_history) { _, _ ->
                    onClearAll { updated ->
                        currentList = updated
                        renderHistory(filterInput.text.toString(), currentList, countView, listHost, onOpen)
                    }
                }.show()
        }
        if (entries.isNotEmpty()) {
            sheet.header.addView(clearPill, 1, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(6) })
        }

        sheet.rows.addView(filterInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = style.dp(10) })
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
            listHost.addView(emptyCard(R.string.surf_no_history))
            return
        }
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = style.card(16)
            clipToOutline = true
        }
        filtered.forEachIndexed { idx, entry ->
            if (idx > 0) {
                card.addView(View(activity).apply { setBackgroundColor(style.border) },
                    LinearLayout.LayoutParams(MATCH_PARENT, style.dp(1)).apply { marginStart = style.dp(56) })
            }
            val host = style.displayHost(entry.url)
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = style.ripple(Color.TRANSPARENT, 0)
                setPaddingRelative(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dismiss()
                    onOpen(entry.url)
                }
                addView(style.siteIconBadge(entry.title.ifBlank { host }, entry.url, sizeDp = 36, radiusDp = 10),
                    LinearLayout.LayoutParams(style.dp(36), style.dp(36)).apply { marginEnd = style.dp(12) })
                val col = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(style.text(entry.title.ifBlank { host }, 14.5f, style.ink, style.medium).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    addView(style.text(host.ifEmpty { entry.url }, 12f, style.muted).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        textDirection = View.TEXT_DIRECTION_LTR
                    }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(1) })
                }
                addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(style.text(style.relativeTime(entry.visitedAt), 11.5f, style.subtle),
                    LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = style.dp(8) })
            }
            card.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        listHost.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    fun webAppsSheet(
        apps: List<WebAppRow>,
        onOpen: (String) -> Unit,
        onRemove: (String) -> Unit,
    ) {
        dismiss()
        val sheet = Sheet(R.string.surf_installed_websites, sheetBg = style.wall)
        if (apps.isEmpty()) {
            sheet.rows.addView(emptyCard(R.string.surf_no_installed_websites))
        } else {
            apps.forEachIndexed { idx, app ->
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = style.card(16)
                    setPaddingRelative(style.dp(12), style.dp(12), style.dp(12), style.dp(12))
                    val bmp = app.iconBase64?.let { raw ->
                        runCatching {
                            val bytes = Base64.decode(raw, Base64.DEFAULT)
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        }.getOrNull()
                    }
                    if (bmp != null) {
                        addView(ImageView(activity).apply {
                            setImageBitmap(bmp)
                            scaleType = ImageView.ScaleType.CENTER_CROP
                            background = style.shape(style.wall, 12)
                            clipToOutline = true
                        }, LinearLayout.LayoutParams(style.dp(40), style.dp(40)).apply { marginEnd = style.dp(12) })
                    } else {
                        addView(style.monogramBadge(app.name, app.origin, sizeDp = 40, radiusDp = 12),
                            LinearLayout.LayoutParams(style.dp(40), style.dp(40)).apply { marginEnd = style.dp(12) })
                    }
                    val info = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(style.text(app.name, 15f, style.ink, style.medium).apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        })
                        addView(style.text(app.origin, 12f, style.muted).apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(2) })
                    }
                    addView(info, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    addView(style.pill(activity.getText(R.string.surf_open), active = true) {
                        dismiss()
                        onOpen(app.id)
                    }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(6) })
                    addView(style.icon(SurfGlyph.TRASH, activity.getText(R.string.surf_remove_from_home), tint = style.error, sizeDp = 18) {
                        dismiss()
                        onRemove(app.id)
                    }, LinearLayout.LayoutParams(style.dp(40), style.dp(40)))
                }
                sheet.rows.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    if (idx > 0) topMargin = style.dp(8)
                })
            }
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
        val sheet = Sheet(titleRes, sheetBg = style.wall)
        val previewCard = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = style.card(16)
            setPaddingRelative(style.dp(14), style.dp(14), style.dp(14), style.dp(14))
            val bmp = iconBase64?.let { raw ->
                runCatching {
                    val bytes = Base64.decode(raw, Base64.DEFAULT)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }.getOrNull()
            }
            if (bmp != null) {
                addView(ImageView(activity).apply {
                    setImageBitmap(bmp)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = style.shape(style.wall, 14)
                    clipToOutline = true
                }, LinearLayout.LayoutParams(style.dp(48), style.dp(48)).apply { marginEnd = style.dp(14) })
            } else {
                addView(style.monogramBadge(name, origin, sizeDp = 48, radiusDp = 14),
                    LinearLayout.LayoutParams(style.dp(48), style.dp(48)).apply { marginEnd = style.dp(14) })
            }
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(style.text(name, 16f, style.ink, style.medium))
                addView(style.text(origin, 13f, style.muted), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(2) })
                addView(style.text(kind.uppercase(Locale.ROOT), 10.5f, style.orange, style.medium).apply {
                    background = style.shape(style.orangeSoft, 8)
                    setPaddingRelative(style.dp(7), style.dp(2), style.dp(7), style.dp(2))
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = style.dp(6) })
            }
            addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        sheet.rows.addView(previewCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        if (notes.isNotEmpty()) {
            sheet.rows.addView(style.text(notes.joinToString("\n"), 12.5f, style.muted),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(10) })
        }
        sheet.rows.addView(style.action(activity.getText(R.string.surf_add_to_home), primary = true) {
            dismiss()
            onConfirm()
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(14) })
        sheet.show()
    }

    fun scriptsSheet(scripts: List<ScriptRow>, onRemove: (String) -> Unit) {
        dismiss()
        val sheet = Sheet(R.string.surf_registered_scripts, sheetBg = style.wall)
        if (scripts.isEmpty()) {
            sheet.rows.addView(emptyCard(R.string.surf_no_scripts))
        } else {
            scripts.forEachIndexed { idx, row ->
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = style.card(14)
                    setPaddingRelative(style.dp(14), style.dp(12), style.dp(14), style.dp(12))
                    val head = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        addView(style.text(row.origin, 13.5f, style.ink, style.medium),
                            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                        addView(style.pill(activity.getText(R.string.surf_remove)) {
                            dismiss()
                            onRemove(row.identifier)
                        })
                    }
                    addView(head, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                    addView(style.text(row.source.take(240), 12.5f, style.muted, Typeface.MONOSPACE).apply {
                        setPaddingRelative(style.dp(10), style.dp(8), style.dp(10), style.dp(8))
                        background = style.shape(style.wall, 10)
                    }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(8) })
                }
                sheet.rows.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    if (idx > 0) topMargin = style.dp(8)
                })
            }
        }
        sheet.show()
    }

    fun codeInputSheet(title: CharSequence, onSubmit: (String) -> Unit) {
        dismiss()
        val sheet = Sheet(R.string.surf_page_tools, customTitle = title, sheetBg = style.wall)
        val input = EditText(activity).apply {
            typeface = Typeface.MONOSPACE
            textSize = 13.5f
            setTextColor(style.ink)
            setHintTextColor(style.muted)
            hint = "document.title"
            minLines = 4
            maxLines = 8
            gravity = Gravity.TOP or Gravity.START
            background = style.card(14)
            setPaddingRelative(style.dp(12), style.dp(12), style.dp(12), style.dp(12))
        }
        sheet.rows.addView(input, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        sheet.rows.addView(style.action(activity.getText(R.string.surf_submit), primary = true) {
            val code = input.text.toString()
            dismiss()
            onSubmit(code)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(12) })
        sheet.show()
        input.requestFocus()
    }

    fun codeOutputSheet(title: CharSequence, content: String) {
        dismiss()
        val sheet = Sheet(R.string.surf_diagnostics, customTitle = title, sheetBg = style.wall)
        val copyPill = style.pill(activity.getText(R.string.surf_copy)) {
            val cm = activity.getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText(title, content))
            Toast.makeText(activity, R.string.surf_copied_text, Toast.LENGTH_SHORT).show()
        }
        sheet.header.addView(copyPill, 1, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(6) })
        val codeBox = style.text(content, 12.5f, style.ink, Typeface.MONOSPACE).apply {
            background = style.card(14)
            setPaddingRelative(style.dp(14), style.dp(12), style.dp(14), style.dp(12))
            setTextIsSelectable(true)
        }
        sheet.rows.addView(codeBox, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        sheet.show()
    }

    private fun createSearchBox(hintRes: Int) = EditText(activity).apply {
        hint = activity.getText(hintRes)
        textSize = 14.5f
        typeface = style.body
        setTextColor(style.ink)
        setHintTextColor(style.muted)
        setSingleLine(true)
        background = style.card(14)
        setPaddingRelative(style.dp(14), style.dp(10), style.dp(14), style.dp(10))
    }

    private fun emptyCard(messageRes: Int) = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        background = style.card(16)
        setPadding(style.dp(20), style.dp(28), style.dp(20), style.dp(28))
        addView(style.text(activity.getText(messageRes), 14.5f, style.muted, style.medium))
    }

    private inner class Sheet(
        title: Int,
        subtitle: TextView? = null,
        widthCapDp: Int? = null,
        customTitle: CharSequence? = null,
        sheetBg: Int = style.surface,
    ) {
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = style.topSheetShape(sheetBg, 24)
            clipToOutline = true
            setPaddingRelative(style.dp(16), style.dp(10), style.dp(16), style.dp(18))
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
                if (widthCapDp != null) {
                    column.layoutParams.width = minOf(maxW, style.dp(widthCapDp))
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                val capH = (maxH * 0.86f).toInt()
                if (column.measuredHeight > capH && capH > 0) {
                    val wSpec = View.MeasureSpec.makeMeasureSpec(column.measuredWidth, View.MeasureSpec.EXACTLY)
                    val hSpec = View.MeasureSpec.makeMeasureSpec(capH, View.MeasureSpec.AT_MOST)
                    column.measure(wSpec, hSpec)
                }
            }
        }.apply {
            setBackgroundColor(0x66000000)
            setOnClickListener { dismiss() }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            accessibilityPaneTitle = customTitle ?: activity.getText(title)
            isFocusableInTouchMode = true
            addView(column, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        }

        init {
            val handle = style.sheetHandle()
            column.addView(handle, LinearLayout.LayoutParams(style.dp(36), style.dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = style.dp(10)
            })
            val heading = style.text(customTitle ?: activity.getText(title), 20f, face = style.heading).apply {
                isAccessibilityHeading = true
            }
            val labels = if (subtitle == null) heading else LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                addView(heading)
                addView(subtitle)
            }
            labels.setPaddingRelative(style.dp(4), 0, style.dp(8), 0)
            header.addView(labels, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            header.addView(style.icon(SurfGlyph.CLOSE, activity.getText(R.string.surf_done), sizeDp = 18) { dismiss() },
                LinearLayout.LayoutParams(style.dp(42), style.dp(42)))
            column.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = style.dp(12) })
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
            column.translationY = style.dp(48).toFloat()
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
        private val count = style.text("", 13f, style.muted)
        private val sheet = Sheet(R.string.surf_chrome_tabs, count, widthCapDp = 560, sheetBg = style.wall)
        private val cards = mutableMapOf<String, TabCard>()
        private var currentTabs: List<Tab> = emptyList()
        private var nextOrdinal = 1
        private val ordinals = mutableMapOf<String, Int>()
        private val closeAllBtn = style.pill(activity.getText(R.string.surf_close_all_tabs)) {
            AlertDialog.Builder(activity, R.style.SurfPanelDialogTheme)
                .setTitle(R.string.surf_close_all_tabs_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.surf_close_all_tabs) { _, _ ->
                    closeAll { if (tabSheet === this@TabSheet) this@SurfPanels.dismiss() }
                }.show()
        }
        private val newTab = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = style.ripple(style.ink, 14)
            isClickable = true
            isFocusable = true
            contentDescription = activity.getText(R.string.surf_new_tab)
            setOnClickListener {
                dismiss()
                create()
            }
            val plus = ImageView(activity).apply {
                setImageResource(SurfGlyph.ADD.resource)
                imageTintList = ColorStateList.valueOf(style.surface)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(plus, LinearLayout.LayoutParams(style.dp(18), style.dp(18)).apply { marginEnd = style.dp(8) })
            addView(style.text(activity.getText(R.string.surf_new_tab), 15f, style.surface, style.medium))
        }

        init {
            sheet.header.addView(closeAllBtn, 1, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(6) })
            sheet.column.addView(newTab, LinearLayout.LayoutParams(MATCH_PARENT, style.dp(46)).apply { topMargin = style.dp(12) })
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
                sheet.rows.addView(emptyCard(R.string.surf_no_tabs))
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
                        if (colIdx == 0) marginEnd = style.dp(5) else marginStart = style.dp(5)
                    })
                }
                if (pair.size == 1) {
                    rowLayout.addView(View(activity), LinearLayout.LayoutParams(0, 0, 1f).apply { marginStart = style.dp(5) })
                }
                sheet.rows.addView(rowLayout, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    if (rowIdx > 0) topMargin = style.dp(10)
                })
            }
        }

        private inner class TabCard(val tab: Tab, val displayLabel: String, current: Boolean) {
            private val currentLabel = activity.getText(R.string.surf_current_tab)
            private val host = style.displayHost(tab.url)
            private val activeDot = View(activity).apply {
                background = style.shape(style.orange, 4)
                visibility = if (current) View.VISIBLE else View.GONE
            }
            private val closeButton = ImageButton(activity).apply {
                setImageResource(R.drawable.ic_taku_close)
                imageTintList = ColorStateList.valueOf(style.muted)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(style.dp(8), style.dp(8), style.dp(8), style.dp(8))
                background = style.ripple(Color.TRANSPARENT, 14)
                val closeLabel = activity.getString(R.string.surf_close_tab, displayLabel)
                contentDescription = closeLabel
                tooltipText = closeLabel
                setOnClickListener {
                    close(tab.id) { updated ->
                        if (tabSheet === this@TabSheet) render(updated)
                    }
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
                    setPaddingRelative(style.dp(10), style.dp(6), style.dp(4), style.dp(6))
                    addView(activeDot, LinearLayout.LayoutParams(style.dp(7), style.dp(7)).apply { marginEnd = style.dp(6) })
                    addView(style.text(displayLabel, 13f, style.ink, style.medium).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    addView(closeButton, LinearLayout.LayoutParams(style.dp(32), style.dp(32)))
                }
                addView(topBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                addView(View(activity).apply { setBackgroundColor(style.border) }, LinearLayout.LayoutParams(MATCH_PARENT, style.dp(1)))

                // Visual Preview Body
                val previewFrame = FrameLayout(activity).apply {
                    setBackgroundColor(style.wall)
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
                            setPadding(style.dp(10), style.dp(10), style.dp(10), style.dp(10))
                            addView(style.siteIconBadge(displayLabel, tab.url, sizeDp = 46, radiusDp = 14),
                                LinearLayout.LayoutParams(style.dp(46), style.dp(46)))
                            if (host.isNotEmpty()) {
                                addView(style.text(host, 11.5f, style.muted).apply {
                                    maxLines = 1
                                    ellipsize = TextUtils.TruncateAt.END
                                    gravity = Gravity.CENTER
                                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(8) })
                            }
                        }
                        addView(placeholder, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                    }
                }
                addView(previewFrame, LinearLayout.LayoutParams(MATCH_PARENT, style.dp(144)))

                // Footer Domain Strip
                if (host.isNotEmpty()) {
                    addView(View(activity).apply { setBackgroundColor(style.border) }, LinearLayout.LayoutParams(MATCH_PARENT, style.dp(1)))
                    addView(style.text(host, 11.5f, style.muted).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        textDirection = View.TEXT_DIRECTION_LTR
                        setPaddingRelative(style.dp(10), style.dp(7), style.dp(10), style.dp(8))
                    }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                }
            }

            init {
                setCurrent(current)
            }

            fun setCurrent(current: Boolean) {
                container.background = style.shape(style.surface, 16)
                container.foreground = if (current) {
                    style.shape(Color.TRANSPARENT, 16, stroke = style.orange, strokeWidthDp = 2)
                } else {
                    style.shape(Color.TRANSPARENT, 16, stroke = style.border, strokeWidthDp = 1)
                }
                container.stateDescription = if (current) currentLabel else null
                activeDot.visibility = if (current) View.VISIBLE else View.GONE
            }
        }
    }

    private companion object {
        val titleSeparators = Regex("[\\p{Cc}\\p{Z}\\u061C\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069\\uFEFF]+")
    }
}

package org.taku.surf

import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Base64
import android.util.StateSet
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.graphics.ColorUtils
import java.util.Locale
import kotlin.math.abs

internal class SurfChrome(context: Context, private val onAction: (Action) -> Unit) : LinearLayout(context) {
    data class QuickWebApp(val id: String, val name: String, val origin: String, val iconBase64: String?)
    data class OpenTabHint(val id: String, val title: String, val url: String)
    data class ReaderArticle(val title: String, val byline: String, val host: String, val paragraphs: List<String>)

    data class Page(
        val sessionId: String?,
        val url: String?,
        val title: String?,
        val standalone: Standalone?,
        val state: PageState,
        val progress: Int,
        val canBack: Boolean,
        val canForward: Boolean,
        val tabCount: Int,
        val isBookmarked: Boolean,
        val desktopMode: Boolean,
        val searchEngineId: String,
        val bookmarks: List<SurfBookmark>,
        val history: List<SurfHistoryEntry>,
        val openTabs: List<OpenTabHint>,
        val webApps: List<QuickWebApp>,
    )

    data class Standalone(val name: String, val origin: String)

    sealed interface PageState {
        data object Empty : PageState
        data object Ready : PageState
        data object Loading : PageState
        data class Failed(val message: String) : PageState
    }

    sealed interface Action {
        data class Navigate(val input: String) : Action
        data class SwitchTab(val sessionId: String) : Action
        data class SwipeTab(val delta: Int) : Action
        data class OpenWebApp(val webAppId: String) : Action
        data object Back : Action
        data object Forward : Action
        data object Reload : Action
        data object Stop : Action
        data object NewTab : Action
        data object Tabs : Action
        data object Menu : Action
        data object ToggleBookmark : Action
        data object OpenBookmarks : Action
        data object OpenHistory : Action
        data object OpenSettings : Action
        data class FindQuery(val query: String) : Action
        data object FindNext : Action
        data object FindPrev : Action
        data object FindClose : Action
        data object ExitReader : Action
    }

    private val style = SurfStyle(context)
    private var page: Page? = null
    private var editingAddress = false
    private var findingInPage = false
    private var readerFontSp = 17f
    private var currentReader: ReaderArticle? = null
    private var lastStartSignature: Int = 0
    private val decodedIcons = mutableMapOf<String, Bitmap?>()

    // --- Top Omnibox Bar ---
    private val securityIcon = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val desktopBadge = style.text("PC", 10f, style.surface, style.medium).apply {
        background = style.shape(style.ink, 6)
        setPaddingRelative(style.dp(5), style.dp(2), style.dp(5), style.dp(2))
        visibility = GONE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val address = Button(context).apply {
        id = R.id.surf_address_bar
        isAllCaps = false
        letterSpacing = 0f
        textSize = 15f
        typeface = style.medium
        setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        textDirection = TEXT_DIRECTION_LTR
        minHeight = style.dp(42)
        stateListAnimator = null
        background = null
        setPaddingRelative(style.dp(4), style.dp(6), style.dp(4), style.dp(6))
        setOnClickListener { beginAddressEdit() }
    }
    private val bookmarkBtn = ImageButton(context).apply {
        setImageResource(R.drawable.ic_taku_star)
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(style.dp(10), style.dp(10), style.dp(10), style.dp(10))
        background = style.ripple(Color.TRANSPARENT, 18)
        contentDescription = context.getText(R.string.surf_chrome_bookmark_add)
        tooltipText = contentDescription
        setOnClickListener { onAction(Action.ToggleBookmark) }
    }
    private val reloadStopBtn = ImageButton(context).apply {
        setImageResource(R.drawable.ic_taku_refresh)
        imageTintList = ColorStateList.valueOf(style.ink)
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(style.dp(10), style.dp(10), style.dp(10), style.dp(10))
        background = style.ripple(Color.TRANSPARENT, 18)
        contentDescription = context.getText(R.string.surf_chrome_reload)
        tooltipText = contentDescription
        setOnClickListener {
            if (page?.state == PageState.Loading) onAction(Action.Stop) else onAction(Action.Reload)
        }
    }
    private val addressBarRow = createAddressBarRow()

    // --- Omnibox Edit Row + Suggestions ---
    private val clearEditorBtn: ImageButton = ImageButton(context).apply {
        setImageResource(R.drawable.ic_taku_close)
        imageTintList = ColorStateList.valueOf(style.muted)
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(style.dp(8), style.dp(8), style.dp(8), style.dp(8))
        background = style.ripple(Color.TRANSPARENT, 16)
        contentDescription = context.getText(R.string.surf_chrome_clear)
        visibility = GONE
        setOnClickListener {
            addressEditor.text.clear()
            addressEditor.requestFocus()
        }
    }
    private val addressEditor: EditText = EditText(context).apply {
        id = R.id.surf_address_editor
        hint = context.getText(R.string.surf_chrome_address)
        textSize = 15f
        typeface = style.body
        setTextColor(style.ink)
        setHintTextColor(style.muted)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        setSingleLine(true)
        textDirection = TEXT_DIRECTION_LTR
        imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        minHeight = style.dp(42)
        background = null
        setPaddingRelative(style.dp(6), style.dp(6), style.dp(6), style.dp(6))
        setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_GO && action != EditorInfo.IME_ACTION_SEARCH) return@setOnEditorActionListener false
            submitAddress()
            true
        }
        setOnKeyListener { _, keyCode, event ->
            if (keyCode != KeyEvent.KEYCODE_ENTER && keyCode != KeyEvent.KEYCODE_NUMPAD_ENTER) return@setOnKeyListener false
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) submitAddress()
            true
        }
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val query = s?.toString().orEmpty()
                clearEditorBtn.visibility = if (query.isNotEmpty()) VISIBLE else GONE
                if (editingAddress) renderSuggestions(query)
            }
        })
    }
    private val editChipStrip = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPaddingRelative(style.dp(12), style.dp(4), style.dp(12), style.dp(8))
    }
    private val addressEditSection = createAddressEditSection()
    private val suggestionsRows = LinearLayout(context).apply {
        orientation = VERTICAL
        setPaddingRelative(style.dp(14), style.dp(10), style.dp(14), style.dp(20))
    }
    private val suggestionsOverlay = ScrollView(context).apply {
        setBackgroundColor(style.wall)
        visibility = GONE
        isClickable = true
        addView(suggestionsRows, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    // --- Standalone Web App Header ---
    private val appBack = icon(SurfGlyph.BACK, R.string.surf_chrome_back, Action.Back)
    private val appName = style.text("", 16f, face = style.medium).apply {
        isAccessibilityHeading = true
        setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.END
    }
    private val appOrigin = style.text("", 12.5f, style.muted).apply {
        setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.END
        textDirection = TEXT_DIRECTION_LTR
    }
    private val appHeader = createAppHeader()

    // --- Real Determinate Progress Bar ---
    private val loading = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 100
        progress = 0
        isIndeterminate = false
        progressTintList = ColorStateList.valueOf(style.orange)
        progressBackgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
        contentDescription = context.getText(R.string.surf_chrome_loading)
    }

    // --- Find-in-Page Bar ---
    private val findInput = EditText(context).apply {
        hint = context.getText(R.string.surf_chrome_find_hint)
        textSize = 14.5f
        typeface = style.body
        setTextColor(style.ink)
        setHintTextColor(style.muted)
        setSingleLine(true)
        imeOptions = EditorInfo.IME_ACTION_SEARCH
        background = null
        setPaddingRelative(style.dp(8), style.dp(6), style.dp(8), style.dp(6))
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (findingInPage) onAction(Action.FindQuery(s?.toString().orEmpty()))
            }
        })
        setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH) {
                onAction(Action.FindNext)
                true
            } else false
        }
    }
    private val findCount = style.text("0 / 0", 12.5f, style.muted, style.medium).apply {
        setPaddingRelative(style.dp(6), 0, style.dp(6), 0)
    }
    private val findBar = createFindBar()

    // --- Bottom Dock ---
    private val back = icon(SurfGlyph.BACK, R.string.surf_chrome_back, Action.Back)
    private val forward = icon(SurfGlyph.FORWARD, R.string.surf_chrome_forward, Action.Forward)
    private val tabCountPair = style.createTabCountButton(context.getText(R.string.surf_chrome_tabs)) {
        onAction(Action.Tabs)
    }
    private val tabsButton = tabCountPair.first
    private val tabsBadge = tabCountPair.second
    private val dock = createDock()

    // --- Start Page, Error Card & Reader Overlay ---
    private val startContent = LinearLayout(context).apply {
        orientation = VERTICAL
        setPaddingRelative(style.dp(16), style.dp(18), style.dp(16), style.dp(28))
    }
    private val startPage = ScrollView(context).apply {
        isFillViewport = true
        setBackgroundColor(style.wall)
        addView(startContent, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
    private val errorMessage = style.text("", 14f, style.muted)
    private val errorReload = style.action(context.getText(R.string.surf_chrome_try_again), primary = true) {
        onAction(Action.Reload)
    }
    private val pageError = createPageError()
    private val readerOverlay = FrameLayout(context).apply {
        setBackgroundColor(0xFFFAF9F6.toInt())
        visibility = GONE
        isClickable = true
    }

    val body = FrameLayout(context).apply {
        setBackgroundColor(style.wall)
        addView(startPage, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(pageError, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(readerOverlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(suggestionsOverlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(style.surface)
        isFocusableInTouchMode = true
        descendantFocusability = FOCUS_BEFORE_DESCENDANTS

        addView(addressBarRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(addressEditSection, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(appHeader, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(FrameLayout(context).apply {
            setBackgroundColor(style.border)
            addView(loading, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }, LayoutParams(MATCH_PARENT, style.dp(2)))
        addView(findBar, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(body, LayoutParams(MATCH_PARENT, 0, 1f))
        addView(dock, LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        render(Page(
            sessionId = null, url = null, title = null, standalone = null,
            state = PageState.Empty, progress = 0, canBack = false, canForward = false,
            tabCount = 0, isBookmarked = false, desktopMode = false,
            searchEngineId = SurfSearchEngine.GOOGLE.id,
            bookmarks = emptyList(), history = emptyList(), openTabs = emptyList(), webApps = emptyList(),
        ))
    }

    fun render(page: Page) {
        val previous = this.page
        if (page == previous) return
        this.page = page

        val url = page.url.orEmpty()
        val hasPage = url.isNotEmpty()
        val host = style.displayHost(url)
        address.text = if (hasPage) host.ifEmpty { url } else context.getString(R.string.surf_chrome_address)
        address.setTextColor(if (hasPage) style.ink else style.muted)
        address.typeface = if (hasPage) style.medium else style.body

        when {
            !hasPage -> {
                securityIcon.setImageResource(R.drawable.ic_taku_search)
                securityIcon.imageTintList = ColorStateList.valueOf(style.muted)
            }
            // A lock is a claim about the page on screen. An address still loading, or one that
            // was refused (a bad certificate, say), has not earned it.
            page.state == PageState.Ready && url.startsWith("https://", ignoreCase = true) -> {
                securityIcon.setImageResource(R.drawable.ic_taku_lock)
                securityIcon.imageTintList = ColorStateList.valueOf(style.success)
            }
            else -> {
                securityIcon.setImageResource(R.drawable.ic_taku_internet)
                securityIcon.imageTintList = ColorStateList.valueOf(style.muted)
            }
        }

        desktopBadge.visibility = if (hasPage && page.desktopMode) VISIBLE else GONE
        bookmarkBtn.visibility = if (hasPage) VISIBLE else GONE
        if (hasPage) {
            bookmarkBtn.setImageResource(if (page.isBookmarked) R.drawable.ic_taku_star_filled else R.drawable.ic_taku_star)
            bookmarkBtn.imageTintList = ColorStateList.valueOf(if (page.isBookmarked) style.orange else style.muted)
            val label = context.getText(if (page.isBookmarked) R.string.surf_chrome_bookmark_remove else R.string.surf_chrome_bookmark_add)
            bookmarkBtn.contentDescription = label
            bookmarkBtn.tooltipText = label
        }

        val showReloadStop = page.sessionId != null && page.state != PageState.Empty
        reloadStopBtn.visibility = if (showReloadStop) VISIBLE else GONE
        if (showReloadStop) {
            val isLoading = page.state == PageState.Loading
            reloadStopBtn.setImageResource(if (isLoading) R.drawable.ic_taku_close else R.drawable.ic_taku_refresh)
            val label = context.getText(if (isLoading) R.string.surf_chrome_stop else R.string.surf_chrome_reload)
            reloadStopBtn.contentDescription = label
            reloadStopBtn.tooltipText = label
        }

        if (page.standalone != previous?.standalone) {
            appName.text = page.standalone?.name.orEmpty()
            appOrigin.text = page.standalone?.origin.orEmpty()
            appOrigin.visibility = if (page.standalone?.origin.isNullOrEmpty()) GONE else VISIBLE
        }

        back.isEnabled = page.canBack
        appBack.isEnabled = page.canBack
        forward.isEnabled = page.canForward
        tabsBadge.text = when {
            page.tabCount > 99 -> "∞"
            else -> page.tabCount.toString()
        }
        tabsButton.contentDescription = context.resources.getQuantityString(R.plurals.surf_tab_count, page.tabCount, page.tabCount)

        if (page.state == PageState.Loading) {
            loading.visibility = VISIBLE
            loading.progress = page.progress.coerceIn(8, 95)
        } else {
            loading.visibility = INVISIBLE
            loading.progress = 0
        }

        val failure = page.state as? PageState.Failed
        if (failure != null && page.state != previous?.state) {
            errorMessage.text = failure.message
            pageError.scrollTo(0, 0)
        }
        errorReload.visibility = if (page.sessionId != null) VISIBLE else GONE
        pageError.visibility = if (failure != null) VISIBLE else GONE

        val startSig = listOf(
            page.searchEngineId,
            page.tabCount,
            page.bookmarks.map { it.id to it.title },
            page.history.take(5).map { it.id to it.title },
            page.webApps.map { it.id to it.name },
        ).hashCode()
        if (startSig != lastStartSignature) {
            lastStartSignature = startSig
            renderStartPage(page)
        }

        if (currentReader != null && page.url != previous?.url) {
            hideReaderMode()
        }

        if (editingAddress && (page.sessionId != previous?.sessionId || page.standalone != null)) {
            cancelAddressEdit()
        } else {
            updateChromeVisibility()
        }
    }

    fun beginAddressEdit() {
        val current = page ?: return
        if (editingAddress || current.standalone != null) return
        if (findingInPage) closeFindBar()
        editingAddress = true
        addressEditor.setText(current.url.orEmpty())
        rebuildEditChipStrip(current)
        renderSuggestions(addressEditor.text.toString())
        updateChromeVisibility()
        addressEditor.requestFocus()
        addressEditor.selectAll()
        addressEditor.windowInsetsController?.show(WindowInsets.Type.ime())
    }

    fun cancelAddressEdit(): Boolean {
        if (!editingAddress) return false
        editingAddress = false
        requestFocus()
        addressEditor.windowInsetsController?.hide(WindowInsets.Type.ime())
        addressEditor.text.clear()
        updateChromeVisibility()
        return true
    }

    fun openFindBar() {
        if (editingAddress) cancelAddressEdit()
        findingInPage = true
        findBar.visibility = VISIBLE
        findCount.text = "0 / 0"
        findInput.requestFocus()
        findInput.selectAll()
        findInput.windowInsetsController?.show(WindowInsets.Type.ime())
    }

    fun closeFindBar(): Boolean {
        if (!findingInPage) return false
        findingInPage = false
        findBar.visibility = GONE
        findInput.text.clear()
        findInput.windowInsetsController?.hide(WindowInsets.Type.ime())
        onAction(Action.FindClose)
        return true
    }

    fun updateFindMatches(activeOrdinal: Int, total: Int) {
        findCount.text = if (total == 0) "0 / 0" else "${activeOrdinal + 1} / $total"
        findCount.setTextColor(if (total == 0 && findInput.text.isNotEmpty()) style.error else style.muted)
    }

    fun showReaderMode(article: ReaderArticle) {
        currentReader = article
        renderReaderContent()
        readerOverlay.visibility = VISIBLE
    }

    fun hideReaderMode(): Boolean {
        if (currentReader == null) return false
        currentReader = null
        readerOverlay.visibility = GONE
        readerOverlay.removeAllViews()
        return true
    }

    val isReaderActive: Boolean get() = currentReader != null

    private fun renderReaderContent() {
        val article = currentReader ?: return
        readerOverlay.removeAllViews()
        val wrapper = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        val bar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(style.surface)
            setPaddingRelative(style.dp(14), style.dp(8), style.dp(10), style.dp(8))
            addView(style.text(context.getText(R.string.surf_reader_title), 14f, style.ink, style.medium),
                LayoutParams(0, WRAP_CONTENT, 1f))
            addView(style.pill("A−") {
                readerFontSp = (readerFontSp - 1.5f).coerceAtLeast(13f)
                renderReaderContent()
            }, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(6) })
            addView(style.pill("A+") {
                readerFontSp = (readerFontSp + 1.5f).coerceAtMost(24f)
                renderReaderContent()
            }, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(8) })
            addView(style.pill(context.getText(R.string.surf_reader_exit), active = true) {
                hideReaderMode()
                onAction(Action.ExitReader)
            })
        }
        wrapper.addView(bar, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        wrapper.addView(View(context).apply { setBackgroundColor(style.border) }, LayoutParams(MATCH_PARENT, style.dp(1)))

        val scroll = ScrollView(context).apply {
            val column = LinearLayout(context).apply {
                orientation = VERTICAL
                setPaddingRelative(style.dp(22), style.dp(20), style.dp(22), style.dp(36))
                addView(style.text(article.host.uppercase(Locale.ROOT), 11.5f, style.orange, style.medium).apply {
                    letterSpacing = 0.08f
                })
                addView(style.text(article.title, 24f, style.ink, style.heading).apply {
                    setLineSpacing(0f, 1.18f)
                }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(6) })
                if (article.byline.isNotBlank()) {
                    addView(style.text(article.byline, 13.5f, style.muted),
                        LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(6) })
                }
                addView(View(context).apply { setBackgroundColor(style.border) },
                    LayoutParams(MATCH_PARENT, style.dp(1)).apply {
                        topMargin = style.dp(14)
                        bottomMargin = style.dp(16)
                    })
                article.paragraphs.forEach { para ->
                    addView(style.text(para, readerFontSp, style.ink, style.body).apply {
                        setLineSpacing(0f, 1.52f)
                        setTextIsSelectable(true)
                    }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = style.dp(14) })
                }
            }
            addView(column, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        wrapper.addView(scroll, LayoutParams(MATCH_PARENT, 0, 1f))
        readerOverlay.addView(wrapper, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    private fun submitAddress(overrideText: String? = null) {
        if (!editingAddress && overrideText == null) return
        val raw = overrideText ?: addressEditor.text.toString()
        cancelAddressEdit()
        onAction(Action.Navigate(raw))
    }

    private fun updateChromeVisibility() {
        val standalone = page?.standalone != null
        addressBarRow.visibility = if (!standalone && !editingAddress) VISIBLE else GONE
        addressEditSection.visibility = if (editingAddress) VISIBLE else GONE
        suggestionsOverlay.visibility = if (editingAddress) VISIBLE else GONE
        appHeader.visibility = if (standalone) VISIBLE else GONE
        dock.visibility = if (!standalone && !editingAddress) VISIBLE else GONE
        startPage.visibility = if (page?.state == PageState.Empty && !standalone && !editingAddress) VISIBLE else GONE
    }

    private fun createAddressBarRow(): LinearLayout {
        var downX = 0f
        var swiped = false
        val pill = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), style.shape(style.wall, 22, style.ink))
                addState(StateSet.WILD_CARD, style.shape(style.wall, 22, style.border))
            }
            setPaddingRelative(style.dp(12), style.dp(2), style.dp(4), style.dp(2))
            addView(securityIcon, LayoutParams(style.dp(16), style.dp(16)).apply { marginEnd = style.dp(6) })
            addView(address, LayoutParams(0, style.dp(40), 1f))
            addView(desktopBadge, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(4) })
            addView(bookmarkBtn, LayoutParams(style.dp(38), style.dp(38)))
            addView(reloadStopBtn, LayoutParams(style.dp(38), style.dp(38)))
        }
        return object : LinearLayout(context) {
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = ev.x
                        swiped = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.x - downX
                        if (!swiped && abs(dx) > style.dp(56) && (page?.tabCount ?: 0) > 1) {
                            swiped = true
                            onAction(Action.SwipeTab(if (dx < 0) 1 else -1))
                            return true
                        }
                    }
                }
                return super.onInterceptTouchEvent(ev)
            }
        }.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(style.dp(12), style.dp(6), style.dp(12), style.dp(6))
            addView(pill, LayoutParams(MATCH_PARENT, style.dp(44)))
        }
    }

    private fun createAddressEditSection() = LinearLayout(context).apply {
        orientation = VERTICAL
        setBackgroundColor(style.surface)
        val inputPill = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = style.shape(style.surface, 22, style.ink, strokeWidthDp = 2)
            setPaddingRelative(style.dp(12), style.dp(2), style.dp(4), style.dp(2))
            val searchIcon = ImageView(context).apply {
                setImageResource(R.drawable.ic_taku_search)
                imageTintList = ColorStateList.valueOf(style.orange)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(searchIcon, LayoutParams(style.dp(16), style.dp(16)).apply { marginEnd = style.dp(6) })
            addView(addressEditor, LayoutParams(0, style.dp(40), 1f))
            addView(clearEditorBtn, LayoutParams(style.dp(34), style.dp(34)))
        }
        val topRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(style.dp(12), style.dp(6), style.dp(12), style.dp(4))
            addView(inputPill, LayoutParams(0, style.dp(44), 1f))
            val go = style.action(context.getText(R.string.surf_chrome_go), primary = true) { submitAddress() }.apply {
                id = R.id.surf_address_go
                minWidth = style.dp(48)
                minHeight = style.dp(42)
                minimumHeight = style.dp(42)
                setPaddingRelative(style.dp(12), style.dp(6), style.dp(12), style.dp(6))
            }
            val cancel = style.action(context.getText(R.string.surf_chrome_cancel), primary = false) { cancelAddressEdit() }.apply {
                id = R.id.surf_address_cancel
                minWidth = style.dp(48)
                minHeight = style.dp(42)
                minimumHeight = style.dp(42)
                setPaddingRelative(style.dp(10), style.dp(6), style.dp(10), style.dp(6))
            }
            addView(go, LayoutParams(WRAP_CONTENT, style.dp(42)).apply { marginStart = style.dp(6) })
            addView(cancel, LayoutParams(WRAP_CONTENT, style.dp(42)).apply { marginStart = style.dp(6) })
        }
        addView(topRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(editChipStrip, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun rebuildEditChipStrip(current: Page) {
        editChipStrip.removeAllViews()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        // Reading the clip is what Android reports to the user as a paste, so only its description
        // decides whether to offer the chip. The text is read when the chip is tapped.
        if (clipboard?.primaryClipDescription?.hasMimeType("text/*") == true) {
            addChip(context.getString(R.string.surf_chrome_paste_and_go), active = true, accent = true) {
                val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
                if (!text.isNullOrEmpty() && text.length <= 2048) submitAddress(text)
            }
        }
        if (!current.url.isNullOrBlank()) {
            addChip(context.getString(R.string.surf_chrome_copy_url)) {
                val cm = context.getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("URL", current.url))
                Toast.makeText(context, R.string.surf_chrome_copied, Toast.LENGTH_SHORT).show()
            }
        }
        for (token in listOf("https://", ".com", ".org", ".dev", "/")) {
            addChip(token) {
                val existing = addressEditor.text.toString()
                val next = if (token == "https://" && !existing.startsWith("http")) "https://$existing" else "$existing$token"
                addressEditor.setText(next)
                addressEditor.setSelection(next.length)
            }
        }
    }

    private fun addChip(label: String, active: Boolean = false, accent: Boolean = false, onClick: () -> Unit) {
        editChipStrip.addView(style.pill(label, active = active, accent = accent, onClick = onClick),
            LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(6) })
    }

    private fun renderSuggestions(rawQuery: String) {
        suggestionsRows.removeAllViews()
        val current = page ?: return
        val query = rawQuery.trim()
        val qLower = query.lowercase(Locale.ROOT)
        val engine = SurfSearchEngine.fromId(current.searchEngineId)

        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            background = style.card(16)
            clipToOutline = true
        }
        var rowCount = 0

        fun addSuggestionRow(
            iconGlyph: SurfGlyph,
            iconTint: Int,
            primary: String,
            secondary: String?,
            badgeText: String? = null,
            badgeAccent: Boolean = false,
            onClick: () -> Unit,
        ) {
            if (rowCount > 0) {
                card.addView(View(context).apply { setBackgroundColor(style.border) },
                    LayoutParams(MATCH_PARENT, style.dp(1)).apply { marginStart = style.dp(50) })
            }
            rowCount++
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = style.ripple(Color.TRANSPARENT, 0)
                setPaddingRelative(style.dp(14), style.dp(11), style.dp(14), style.dp(11))
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }

                val badge = FrameLayout(context).apply {
                    background = style.shape(if (badgeAccent) style.orangeSoft else style.wall, 10)
                    val iv = ImageView(context).apply {
                        setImageResource(iconGlyph.resource)
                        imageTintList = ColorStateList.valueOf(iconTint)
                        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    addView(iv, FrameLayout.LayoutParams(style.dp(16), style.dp(16), Gravity.CENTER))
                }
                addView(badge, LayoutParams(style.dp(32), style.dp(32)).apply { marginEnd = style.dp(12) })

                val textCol = LinearLayout(context).apply {
                    orientation = VERTICAL
                    addView(style.text(primary, 14.5f, style.ink, style.medium).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    if (!secondary.isNullOrBlank()) {
                        addView(style.text(secondary, 12.5f, style.muted).apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            textDirection = TEXT_DIRECTION_LTR
                        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(1) })
                    }
                }
                addView(textCol, LayoutParams(0, WRAP_CONTENT, 1f))

                if (badgeText != null) {
                    val tag = style.text(badgeText, 11.5f, if (badgeAccent) style.orange else style.muted, style.medium).apply {
                        background = style.shape(if (badgeAccent) style.orangeSoft else style.wall, 10)
                        setPaddingRelative(style.dp(8), style.dp(4), style.dp(8), style.dp(4))
                    }
                    addView(tag, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = style.dp(8) })
                }
            }
            card.addView(row, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        if (query.isNotEmpty()) {
            val isUrl = looksLikeUrlInput(query)
            val hasExplicitScheme = query.startsWith("http://", ignoreCase = true) || query.startsWith("https://", ignoreCase = true)
            if (isUrl) {
                addSuggestionRow(
                    SurfGlyph.GLOBE, style.orange,
                    context.getString(R.string.surf_chrome_open_url, query),
                    if (hasExplicitScheme) query else "https://$query",
                    badgeText = context.getString(R.string.surf_chrome_go),
                    badgeAccent = true,
                ) { submitAddress(query) }
            }
            if (!hasExplicitScheme) {
                addSuggestionRow(
                    SurfGlyph.SEARCH, style.orange,
                    context.getString(R.string.surf_chrome_search_with, engine.label, query),
                    engine.label,
                    badgeAccent = !isUrl,
                ) {
                    val searchUrl = engine.searchUrl(query)
                    submitAddress(searchUrl)
                }
            }
        }

        // Matching Open Tabs
        val matchingTabs = current.openTabs.filter { tab ->
            tab.id != current.sessionId && (qLower.isEmpty() ||
                tab.title.lowercase(Locale.ROOT).contains(qLower) ||
                tab.url.lowercase(Locale.ROOT).contains(qLower))
        }.take(if (qLower.isEmpty()) 2 else 3)
        matchingTabs.forEach { tab ->
            addSuggestionRow(
                SurfGlyph.TABS, style.ink,
                tab.title.ifBlank { style.displayHost(tab.url) },
                style.displayHost(tab.url),
                badgeText = context.getString(R.string.surf_chrome_switch_tab),
                badgeAccent = true,
            ) {
                cancelAddressEdit()
                onAction(Action.SwitchTab(tab.id))
            }
        }

        // Matching Bookmarks
        val matchingBookmarks = current.bookmarks.filter { bm ->
            qLower.isEmpty() ||
                bm.title.lowercase(Locale.ROOT).contains(qLower) ||
                bm.url.lowercase(Locale.ROOT).contains(qLower)
        }.take(if (qLower.isEmpty()) 4 else 5)
        matchingBookmarks.forEach { bm ->
            addSuggestionRow(
                SurfGlyph.STAR_FILLED, style.orange,
                bm.title.ifBlank { style.displayHost(bm.url) },
                style.displayHost(bm.url),
            ) { submitAddress(bm.url) }
        }

        // Matching History (deduped against bookmarks shown above)
        val shownUrls = matchingBookmarks.mapTo(HashSet()) { it.url }
        val matchingHistory = current.history.filter { entry ->
            entry.url !in shownUrls && (qLower.isEmpty() ||
                entry.title.lowercase(Locale.ROOT).contains(qLower) ||
                entry.url.lowercase(Locale.ROOT).contains(qLower))
        }.take(if (qLower.isEmpty()) 5 else 6)
        matchingHistory.forEach { entry ->
            addSuggestionRow(
                SurfGlyph.HISTORY, style.muted,
                entry.title.ifBlank { style.displayHost(entry.url) },
                style.displayHost(entry.url),
            ) { submitAddress(entry.url) }
        }

        if (rowCount > 0) {
            suggestionsRows.addView(card, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    private fun createAppHeader() = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPaddingRelative(style.dp(4), style.dp(6), style.dp(4), style.dp(6))
        addView(appBack, LayoutParams(style.dp(48), style.dp(48)))
        addView(LinearLayout(context).apply {
            orientation = VERTICAL
            setPaddingRelative(style.dp(8), 0, style.dp(8), 0)
            addView(appName, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(appOrigin, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }, LayoutParams(0, WRAP_CONTENT, 1f))
        addView(icon(SurfGlyph.MORE, R.string.surf_chrome_more, Action.Menu), LayoutParams(style.dp(48), style.dp(48)))
    }

    private fun createFindBar() = LinearLayout(context).apply {
        orientation = VERTICAL
        setBackgroundColor(style.surface)
        visibility = GONE
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(style.dp(12), style.dp(4), style.dp(6), style.dp(4))
            val icon = ImageView(context).apply {
                setImageResource(R.drawable.ic_taku_search)
                imageTintList = ColorStateList.valueOf(style.muted)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(icon, LayoutParams(style.dp(16), style.dp(16)).apply { marginEnd = style.dp(6) })
            addView(findInput, LayoutParams(0, style.dp(40), 1f))
            addView(findCount, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(style.icon(SurfGlyph.CHEVRON_UP, context.getText(R.string.surf_chrome_find_prev), sizeDp = 18) {
                onAction(Action.FindPrev)
            }, LayoutParams(style.dp(40), style.dp(40)))
            addView(style.icon(SurfGlyph.CHEVRON_DOWN, context.getText(R.string.surf_chrome_find_next), sizeDp = 18) {
                onAction(Action.FindNext)
            }, LayoutParams(style.dp(40), style.dp(40)))
            addView(style.icon(SurfGlyph.CLOSE, context.getText(R.string.surf_done), sizeDp = 18) {
                closeFindBar()
            }, LayoutParams(style.dp(40), style.dp(40)))
        }
        addView(row, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(View(context).apply { setBackgroundColor(style.border) }, LayoutParams(MATCH_PARENT, style.dp(1)))
    }

    private fun createDock() = LinearLayout(context).apply {
        orientation = VERTICAL
        setBackgroundColor(style.surface)
        addView(View(context).apply { setBackgroundColor(style.border) }, LayoutParams(MATCH_PARENT, style.dp(1)))
        val newTabBtn = FrameLayout(context).apply {
            contentDescription = context.getText(R.string.surf_new_tab)
            tooltipText = contentDescription
            isClickable = true
            isFocusable = true
            setOnClickListener { onAction(Action.NewTab) }
            val pill = FrameLayout(context).apply {
                background = style.ripple(style.ink, 17)
                val plus = ImageView(context).apply {
                    setImageResource(R.drawable.ic_taku_plus)
                    imageTintList = ColorStateList.valueOf(style.surface)
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                addView(plus, FrameLayout.LayoutParams(style.dp(18), style.dp(18), Gravity.CENTER))
            }
            addView(pill, FrameLayout.LayoutParams(style.dp(46), style.dp(34), Gravity.CENTER))
        }
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(back, LayoutParams(0, style.dp(52), 1f))
            addView(forward, LayoutParams(0, style.dp(52), 1f))
            addView(newTabBtn, LayoutParams(0, style.dp(52), 1f))
            addView(tabsButton, LayoutParams(0, style.dp(52), 1f))
            addView(icon(SurfGlyph.MORE, R.string.surf_chrome_more, Action.Menu), LayoutParams(0, style.dp(52), 1f))
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun renderStartPage(current: Page) {
        startContent.removeAllViews()
        val engine = SurfSearchEngine.fromId(current.searchEngineId)

        // 1. Brand Header Row
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val logo = ImageView(context).apply {
                setImageResource(R.drawable.surf_icon)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(logo, LayoutParams(style.dp(42), style.dp(42)).apply { marginEnd = style.dp(12) })
            val titles = LinearLayout(context).apply {
                orientation = VERTICAL
                addView(style.text(context.getText(R.string.app_name), 22f, style.ink, style.heading).apply {
                    isAccessibilityHeading = true
                })
                addView(style.text(context.getText(R.string.surf_start_tagline), 12.5f, style.muted),
                    LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = style.dp(1) })
            }
            addView(titles, LayoutParams(0, WRAP_CONTENT, 1f))
            addView(style.pill(engine.label) { onAction(Action.OpenSettings) })
        }
        startContent.addView(header, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = style.dp(6)
            bottomMargin = style.dp(16)
        })

        // 2. Tactile Hero Search/URL Pill (keeps R.id.surf_enter_address!)
        val heroCard = LinearLayout(context).apply {
            id = R.id.surf_enter_address
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = style.ripple(style.surface, 20, style.border)
            setPaddingRelative(style.dp(16), style.dp(10), style.dp(10), style.dp(10))
            minimumHeight = style.dp(54)
            isClickable = true
            isFocusable = true
            contentDescription = context.getText(R.string.surf_chrome_enter_address)
            setOnClickListener { beginAddressEdit() }

            val searchIv = ImageView(context).apply {
                setImageResource(R.drawable.ic_taku_search)
                imageTintList = ColorStateList.valueOf(style.orange)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(searchIv, LayoutParams(style.dp(20), style.dp(20)).apply { marginEnd = style.dp(12) })
            addView(style.text(context.getText(R.string.surf_chrome_enter_address), 15.5f, style.muted, style.body),
                LayoutParams(0, WRAP_CONTENT, 1f))
            val goCircle = FrameLayout(context).apply {
                background = style.shape(style.ink, 16)
                val arrow = ImageView(context).apply {
                    setImageResource(R.drawable.ic_taku_arrow_right)
                    imageTintList = ColorStateList.valueOf(style.surface)
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                addView(arrow, FrameLayout.LayoutParams(style.dp(15), style.dp(15), Gravity.CENTER))
            }
            addView(goCircle, LayoutParams(style.dp(32), style.dp(32)))
        }
        startContent.addView(heroCard, LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // 3. Resume Open Tabs Pill (if user has open tabs while on start page)
        if (current.tabCount > 0 && current.sessionId == null) {
            val resumeRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = style.ripple(style.surface, 14, style.border)
                setPaddingRelative(style.dp(14), style.dp(10), style.dp(14), style.dp(10))
                isClickable = true
                isFocusable = true
                setOnClickListener { onAction(Action.Tabs) }
                addView(View(context).apply { background = style.shape(style.orange, 4) },
                    LayoutParams(style.dp(8), style.dp(8)).apply { marginEnd = style.dp(10) })
                addView(style.text(context.getString(R.string.surf_start_open_tabs_resume, current.tabCount),
                    13.5f, style.ink, style.medium), LayoutParams(0, WRAP_CONTENT, 1f))
                val arrow = ImageView(context).apply {
                    setImageResource(R.drawable.ic_taku_arrow_right)
                    imageTintList = ColorStateList.valueOf(style.muted)
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                addView(arrow, LayoutParams(style.dp(16), style.dp(16)))
            }
            startContent.addView(resumeRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(12) })
        }

        // 4. Bookmarks or Quick Access 4-Column Tile Grid
        val hasBookmarks = current.bookmarks.isNotEmpty()
        val quickItems: List<Pair<String, String>> = if (hasBookmarks) {
            current.bookmarks.take(8).map { (it.title.ifBlank { style.displayHost(it.url) }) to it.url }
        } else {
            STARTER_SITES
        }
        addSectionHeader(
            if (hasBookmarks) context.getString(R.string.surf_start_bookmarks) else context.getString(R.string.surf_start_quick_access),
            actionLabel = if (hasBookmarks) context.getString(R.string.surf_start_see_all) else null,
            onActionClick = if (hasBookmarks) { { onAction(Action.OpenBookmarks) } } else null,
        )
        val gridCard = LinearLayout(context).apply {
            orientation = VERTICAL
            background = style.card(18)
            setPaddingRelative(style.dp(8), style.dp(12), style.dp(8), style.dp(12))
        }
        quickItems.chunked(4).forEachIndexed { rowIdx, rowItems ->
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                weightSum = 4f
            }
            rowItems.forEach { (title, url) ->
                val host = style.displayHost(url)
                val tile = LinearLayout(context).apply {
                    orientation = VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    background = style.ripple(Color.TRANSPARENT, 14)
                    setPadding(style.dp(4), style.dp(8), style.dp(4), style.dp(8))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { onAction(Action.Navigate(url)) }
                    addView(style.siteIconBadge(title, url, sizeDp = 46, radiusDp = 14),
                        LayoutParams(style.dp(46), style.dp(46)))
                    addView(style.text(title, 12f, style.ink, style.medium).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        gravity = Gravity.CENTER
                    }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(6) })
                }
                row.addView(tile, LayoutParams(0, WRAP_CONTENT, 1f))
            }
            repeat(4 - rowItems.size) {
                row.addView(View(context), LayoutParams(0, 0, 1f))
            }
            gridCard.addView(row, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                if (rowIdx > 0) topMargin = style.dp(4)
            })
        }
        startContent.addView(gridCard, LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // 5. Installed Web Apps Strip (when installed)
        if (current.webApps.isNotEmpty()) {
            addSectionHeader(context.getString(R.string.surf_start_web_apps))
            val strip = LinearLayout(context).apply {
                orientation = HORIZONTAL
            }
            current.webApps.forEach { app ->
                val card = LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = style.ripple(style.surface, 14, style.border)
                    setPaddingRelative(style.dp(10), style.dp(8), style.dp(14), style.dp(8))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { onAction(Action.OpenWebApp(app.id)) }

                    val bmp = app.iconBase64?.let { raw ->
                        decodedIcons.getOrPut(app.id) {
                            runCatching {
                                val bytes = Base64.decode(raw, Base64.DEFAULT)
                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            }.getOrNull()
                        }
                    }
                    if (bmp != null) {
                        val iv = ImageView(context).apply {
                            setImageBitmap(bmp)
                            scaleType = ImageView.ScaleType.CENTER_CROP
                            background = style.shape(style.wall, 10)
                            clipToOutline = true
                        }
                        addView(iv, LayoutParams(style.dp(32), style.dp(32)).apply { marginEnd = style.dp(10) })
                    } else {
                        addView(style.monogramBadge(app.name, app.origin, sizeDp = 32, radiusDp = 10),
                            LayoutParams(style.dp(32), style.dp(32)).apply { marginEnd = style.dp(10) })
                    }
                    val col = LinearLayout(context).apply {
                        orientation = VERTICAL
                        addView(style.text(app.name, 13.5f, style.ink, style.medium).apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        })
                        addView(style.text(style.displayHost(app.origin), 11.5f, style.muted).apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        })
                    }
                    addView(col, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                }
                strip.addView(card, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(8) })
            }
            startContent.addView(HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                addView(strip, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            }, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        // 6. Recent Visits Card (when history exists)
        if (current.history.isNotEmpty()) {
            addSectionHeader(
                context.getString(R.string.surf_start_recent),
                actionLabel = context.getString(R.string.surf_start_see_all),
                onActionClick = { onAction(Action.OpenHistory) },
            )
            val recentCard = LinearLayout(context).apply {
                orientation = VERTICAL
                background = style.card(18)
                clipToOutline = true
            }
            current.history.take(5).forEachIndexed { idx, entry ->
                if (idx > 0) {
                    recentCard.addView(View(context).apply { setBackgroundColor(style.border) },
                        LayoutParams(MATCH_PARENT, style.dp(1)).apply { marginStart = style.dp(56) })
                }
                val host = style.displayHost(entry.url)
                val row = LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = style.ripple(Color.TRANSPARENT, 0)
                    setPaddingRelative(style.dp(14), style.dp(11), style.dp(14), style.dp(11))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { onAction(Action.Navigate(entry.url)) }

                    addView(style.siteIconBadge(entry.title.ifBlank { host }, entry.url, sizeDp = 34, radiusDp = 10),
                        LayoutParams(style.dp(34), style.dp(34)).apply { marginEnd = style.dp(12) })
                    val col = LinearLayout(context).apply {
                        orientation = VERTICAL
                        addView(style.text(entry.title.ifBlank { host }, 14f, style.ink, style.medium).apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        })
                        addView(style.text(host, 12f, style.muted).apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            textDirection = TEXT_DIRECTION_LTR
                        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(1) })
                    }
                    addView(col, LayoutParams(0, WRAP_CONTENT, 1f))
                    addView(style.text(style.relativeTime(entry.visitedAt), 11.5f, style.subtle),
                        LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = style.dp(8) })
                }
                recentCard.addView(row, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
            startContent.addView(recentCard, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    private fun addSectionHeader(title: String, actionLabel: String? = null, onActionClick: (() -> Unit)? = null) {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(style.dp(4), 0, style.dp(4), 0)
            addView(style.sectionLabel(title), LayoutParams(0, WRAP_CONTENT, 1f))
            if (actionLabel != null && onActionClick != null) {
                addView(style.text(actionLabel, 13f, style.orange, style.medium).apply {
                    setPaddingRelative(style.dp(8), style.dp(4), style.dp(4), style.dp(4))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { onActionClick() }
                })
            }
        }
        startContent.addView(row, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = style.dp(20)
            bottomMargin = style.dp(8)
        })
    }

    private fun createPageError() = ScrollView(context).apply {
        isFillViewport = true
        setBackgroundColor(style.wall)
        isClickable = true
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        val outer = FrameLayout(context).apply {
            setPadding(style.dp(20), style.dp(24), style.dp(20), style.dp(24))
            val card = LinearLayout(context).apply {
                orientation = VERTICAL
                background = style.card(20)
                setPadding(style.dp(20), style.dp(20), style.dp(20), style.dp(20))
                val badge = FrameLayout(context).apply {
                    background = style.shape(ColorUtils.compositeColors(style.errorSurface, style.surface), 14)
                    val iv = ImageView(context).apply {
                        setImageResource(R.drawable.ic_taku_internet)
                        imageTintList = ColorStateList.valueOf(style.error)
                        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    addView(iv, FrameLayout.LayoutParams(style.dp(22), style.dp(22), Gravity.CENTER))
                }
                addView(badge, LayoutParams(style.dp(44), style.dp(44)))
                addView(style.text(context.getText(R.string.surf_chrome_load_error), 20f, style.ink, style.heading).apply {
                    isAccessibilityHeading = true
                }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(12) })
                addView(errorMessage, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(6) })
                val buttons = LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    addView(errorReload, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(8) })
                    addView(style.action(context.getText(R.string.surf_chrome_edit_address), primary = false) {
                        beginAddressEdit()
                    })
                }
                addView(buttons, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(16) })
            }
            addView(card, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
        }
        addView(outer, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun icon(glyph: SurfGlyph, label: Int, action: Action) =
        style.icon(glyph, context.getText(label)) { onAction(action) }

    private companion object {
        const val MATCH_PARENT = LayoutParams.MATCH_PARENT
        const val WRAP_CONTENT = LayoutParams.WRAP_CONTENT
        val STARTER_SITES = listOf(
            "Wikipedia" to "https://en.wikipedia.org/",
            "GitHub" to "https://github.com/",
            "Hacker News" to "https://news.ycombinator.com/",
            "DuckDuckGo" to "https://duckduckgo.com/",
            "MDN Docs" to "https://developer.mozilla.org/",
            "Maps" to "https://www.openstreetmap.org/",
            "Archive" to "https://archive.org/",
            "Example" to "https://example.org/",
        )
    }
}

package org.taku.surf

import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Base64
import android.util.TypedValue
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
import org.agentos.design.TakuButtonHierarchy
import org.agentos.design.TakuButtonSize
import org.agentos.design.TakuColors
import org.agentos.design.TakuDivider
import org.agentos.design.TakuIcon
import org.agentos.design.TakuListGroup
import org.agentos.design.TakuRadius
import org.agentos.design.TakuSearchField
import org.agentos.design.TakuSize
import org.agentos.design.TakuSpace
import org.agentos.design.TakuText
import org.agentos.design.TakuTextField
import org.agentos.design.TakuTheme
import org.agentos.design.TakuToastTone
import java.util.Locale
import kotlin.math.abs

internal class SurfChrome(
    context: Context,
    private val style: SurfStyle,
    private val onAction: (Action) -> Unit,
) : LinearLayout(context) {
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

    private var page: Page? = null
    private var editingAddress = false
    private var findingInPage = false
    private var readerFontSp = 17f
    private var currentReader: ReaderArticle? = null
    private var lastStartSignature: Int = 0
    private val decodedIcons = mutableMapOf<String, Bitmap?>()

    // --- Top Omnibox Bar ---
    private val securityIcon = ImageView(context).apply {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val desktopBadge = style.tag("PC", TakuColors::actionsPrimaryForeground, TakuColors::actionsPrimaryBackground).apply {
        visibility = GONE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val address = Button(context).apply {
        id = R.id.surf_address_bar
        isAllCaps = false
        setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        textDirection = TEXT_DIRECTION_LTR
        minHeight = style.dp(TakuSize.BUTTON_DEFAULT)
        minimumHeight = style.dp(TakuSize.BUTTON_DEFAULT)
        stateListAnimator = null
        background = null
        setPaddingRelative(style.dp(TakuSpace.TIGHT), 0, style.dp(TakuSpace.TIGHT), 0)
        setOnClickListener { beginAddressEdit() }
    }
    private val bookmarkBtn = style.iconButton(TakuIcon.SAVED_LINE, context.getText(R.string.surf_chrome_bookmark_add),
        size = TakuButtonSize.COMPACT) { onAction(Action.ToggleBookmark) }
    private val reloadStopBtn = style.glyphButton {
        if (page?.state == PageState.Loading) onAction(Action.Stop) else onAction(Action.Reload)
    }.also { style.showGlyph(it, SurfGlyph.RELOAD, context.getText(R.string.surf_chrome_reload)) }
    private val addressBarRow = createAddressBarRow()

    // --- Omnibox Edit Row + Suggestions ---
    private val addressField = TakuSearchField(context).apply {
        // The library's clear button says "Clear search" in English; Surf's says its own localized "Clear".
        for (index in 0 until childCount) {
            (getChildAt(index) as? ImageButton)?.contentDescription = context.getText(R.string.surf_chrome_clear)
        }
    }
    private val addressEditor: EditText = addressField.editText.apply {
        id = R.id.surf_address_editor
        hint = context.getText(R.string.surf_chrome_address)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        setSingleLine(true)
        textDirection = TEXT_DIRECTION_LTR
        imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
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
                if (editingAddress) renderSuggestions(s?.toString().orEmpty())
            }
        })
    }
    private val editChipStrip = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPaddingRelative(style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.TIGHT), style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.SMALL))
    }
    private val addressEditSection = createAddressEditSection()
    private val suggestionsRows = LinearLayout(context).apply {
        orientation = VERTICAL
        setPaddingRelative(style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.SMALL), style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.RELAXED))
    }
    private val suggestionsOverlay = style.themed(ScrollView(context)) { setBackgroundColor(it.backgroundsPrimary) }.apply {
        visibility = GONE
        isClickable = true
        addView(suggestionsRows, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    // --- Standalone Web App Header ---
    private val appBack = icon(TakuIcon.ARROW_LEFT, R.string.surf_chrome_back, Action.Back)
    private val appName = style.singleLine(style.text("", TakuText.LABEL_16)).apply {
        isAccessibilityHeading = true
    }
    private val appOrigin = style.singleLine(style.text("", TakuText.CAPTION_12_COMPACT, TakuColors::labelsSecondary)).apply {
        textDirection = TEXT_DIRECTION_LTR
    }
    private val appHeader = createAppHeader()

    // --- Real Determinate Progress Bar ---
    private val loading = style.themed(ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal)) {
        progressTintList = ColorStateList.valueOf(it.accentsBrand)
    }.apply {
        max = 100
        progress = 0
        isIndeterminate = false
        progressBackgroundTintList = ColorStateList.valueOf(0)
        contentDescription = context.getText(R.string.surf_chrome_loading)
    }

    // --- Find-in-Page Bar ---
    private val findField = TakuTextField(context)
    private val findInput = findField.editText.apply {
        hint = context.getText(R.string.surf_chrome_find_hint)
        setSingleLine(true)
        imeOptions = EditorInfo.IME_ACTION_SEARCH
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
    private val findCount = style.text("0 / 0", TakuText.LABEL_12, TakuColors::labelsSecondary).apply {
        setPaddingRelative(style.dp(TakuSpace.SMALL), 0, style.dp(TakuSpace.TIGHT), 0)
    }
    private val findBar = createFindBar()

    // --- Bottom Dock ---
    private val back = icon(TakuIcon.ARROW_LEFT, R.string.surf_chrome_back, Action.Back)
    private val forward = icon(TakuIcon.ARROW_RIGHT, R.string.surf_chrome_forward, Action.Forward)
    private val tabCountPair = style.createTabCountButton(context.getText(R.string.surf_chrome_tabs)) {
        onAction(Action.Tabs)
    }
    private val tabsButton = tabCountPair.first
    private val tabsBadge = tabCountPair.second
    private val dock = createDock()

    // --- Start Page, Error Card & Reader Overlay ---
    private val startContent = LinearLayout(context).apply {
        orientation = VERTICAL
        setPaddingRelative(style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.LARGE))
    }
    private val startPage = style.themed(ScrollView(context)) { setBackgroundColor(it.backgroundsPrimary) }.apply {
        isFillViewport = true
        addView(startContent, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
    private val errorMessage = style.text("", TakuText.BODY_16_24, TakuColors::labelsSecondary)
    private val errorReload = style.button(context.getText(R.string.surf_chrome_try_again), TakuButtonHierarchy.PRIMARY) {
        onAction(Action.Reload)
    }
    private val pageError = createPageError()
    private val readerOverlay = style.themed(FrameLayout(context)) { setBackgroundColor(it.backgroundsPrimary) }.apply {
        visibility = GONE
        isClickable = true
    }

    val body = style.themed(FrameLayout(context)) { setBackgroundColor(it.backgroundsPrimary) }.apply {
        addView(startPage, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(pageError, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(readerOverlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(suggestionsOverlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    init {
        orientation = VERTICAL
        style.themed(this) { setBackgroundColor(it.backgroundsPrimary) }
        isFocusableInTouchMode = true
        descendantFocusability = FOCUS_BEFORE_DESCENDANTS

        addView(addressBarRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(addressEditSection, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(appHeader, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(style.themed(FrameLayout(context)) { setBackgroundColor(it.separatorsDefault) }.apply {
            addView(loading, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }, LayoutParams(MATCH_PARENT, style.dp(TakuSpace.EXTRA_TIGHT)))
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
        TakuTheme.text(address, if (hasPage) TakuText.LABEL_16 else TakuText.BODY_16)
        style.themed(address) { setTextColor(if (hasPage) it.labelsPrimary else it.labelsPlaceholder) }

        when {
            !hasPage -> style.glyph(securityIcon, SurfGlyph.SEARCH, TakuSize.FIELD_ICON, TakuColors::iconsPlaceholder)
            // A lock is a claim about the page on screen. An address still loading, or one that
            // was refused (a bad certificate, say), has not earned it.
            page.state == PageState.Ready && url.startsWith("https://", ignoreCase = true) ->
                style.glyph(securityIcon, SurfGlyph.LOCK, TakuSize.FIELD_ICON, TakuColors::statusPositive)
            else -> style.glyph(securityIcon, SurfGlyph.GLOBE, TakuSize.FIELD_ICON, TakuColors::iconsSecondary)
        }

        desktopBadge.visibility = if (hasPage && page.desktopMode) VISIBLE else GONE
        bookmarkBtn.visibility = if (hasPage) VISIBLE else GONE
        if (hasPage) {
            bookmarkBtn.icon = if (page.isBookmarked) TakuIcon.SAVED_FILLED else TakuIcon.SAVED_LINE
            val label = context.getText(if (page.isBookmarked) R.string.surf_chrome_bookmark_remove else R.string.surf_chrome_bookmark_add)
            bookmarkBtn.contentDescription = label
            bookmarkBtn.tooltipText = label
        }

        val showReloadStop = page.sessionId != null && page.state != PageState.Empty
        reloadStopBtn.visibility = if (showReloadStop) VISIBLE else GONE
        if (showReloadStop) {
            val isLoading = page.state == PageState.Loading
            style.showGlyph(reloadStopBtn, if (isLoading) SurfGlyph.CLOSE else SurfGlyph.RELOAD,
                context.getText(if (isLoading) R.string.surf_chrome_stop else R.string.surf_chrome_reload))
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
        val missed = total == 0 && findInput.text.isNotEmpty()
        style.themed(findCount) { setTextColor(if (missed) it.labelsDestructive else it.labelsSecondary) }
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
            setPaddingRelative(style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.SMALL), style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.SMALL))
            addView(style.text(context.getText(R.string.surf_reader_title), TakuText.LABEL_16),
                LayoutParams(0, WRAP_CONTENT, 1f))
            addView(style.button("A−", TakuButtonHierarchy.SECONDARY, TakuButtonSize.COMPACT) {
                readerFontSp = (readerFontSp - 1.5f).coerceAtLeast(13f)
                renderReaderContent()
            }, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(TakuSpace.COMPACT) })
            addView(style.button("A+", TakuButtonHierarchy.SECONDARY, TakuButtonSize.COMPACT) {
                readerFontSp = (readerFontSp + 1.5f).coerceAtMost(24f)
                renderReaderContent()
            }, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(TakuSpace.SMALL) })
            addView(style.button(context.getText(R.string.surf_reader_exit), TakuButtonHierarchy.PRIMARY, TakuButtonSize.COMPACT) {
                hideReaderMode()
                onAction(Action.ExitReader)
            })
        }
        wrapper.addView(bar, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        wrapper.addView(TakuDivider(context), LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val scroll = ScrollView(context).apply {
            val column = LinearLayout(context).apply {
                orientation = VERTICAL
                setPaddingRelative(style.dp(TakuSpace.SECTION), style.dp(TakuSpace.RELAXED), style.dp(TakuSpace.SECTION), style.dp(TakuSpace.EXTRA_LARGE))
                addView(style.text(article.host.uppercase(Locale.ROOT), TakuText.LABEL_12, TakuColors::accentsBrand))
                addView(style.text(article.title, TakuText.TITLE_24_COMPACT),
                    LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.COMPACT) })
                if (article.byline.isNotBlank()) {
                    addView(style.text(article.byline, TakuText.BODY_14, TakuColors::labelsSecondary),
                        LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.COMPACT) })
                }
                addView(TakuDivider(context),
                    LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        topMargin = style.dp(TakuSpace.STANDARD)
                        bottomMargin = style.dp(TakuSpace.STANDARD)
                    })
                article.paragraphs.forEach { para ->
                    // Body/18 Tall at the reader's own size, which the A− and A+ buttons change.
                    addView(style.text(para, TakuText.BODY_18_TALL).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, readerFontSp)
                        setLineHeight(TypedValue.COMPLEX_UNIT_SP, readerFontSp * TakuText.BODY_18_TALL.lineHeightSp / TakuText.BODY_18_TALL.sizeSp)
                        setTextIsSelectable(true)
                    }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = style.dp(TakuSpace.STANDARD) })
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
        val pill = style.fill(LinearLayout(context), TakuColors::fillsControlBackground, TakuRadius.FULL).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(style.dp(TakuSpace.STANDARD), 0, style.dp(TakuSpace.TIGHT), 0)
            addView(securityIcon, LayoutParams(style.dp(TakuSize.FIELD_ICON), style.dp(TakuSize.FIELD_ICON)).apply { marginEnd = style.dp(TakuSpace.SMALL) })
            addView(address, LayoutParams(0, style.dp(TakuSize.BUTTON_DEFAULT), 1f))
            addView(desktopBadge, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(TakuSpace.TIGHT) })
            addView(bookmarkBtn, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(TakuSpace.TIGHT) })
            addView(reloadStopBtn, LayoutParams(style.dp(TakuSize.ICON_BUTTON_COMPACT), style.dp(TakuSize.ICON_BUTTON_COMPACT)))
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
                        if (!swiped && abs(dx) > style.dp(SWIPE_TAB_DP) && (page?.tabCount ?: 0) > 1) {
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
            setPaddingRelative(style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.SMALL), style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.SMALL))
            addView(pill, LayoutParams(MATCH_PARENT, style.dp(TakuSize.FIELD_HEIGHT)))
        }
    }

    private fun createAddressEditSection() = style.themed(LinearLayout(context)) { setBackgroundColor(it.backgroundsPrimary) }.apply {
        orientation = VERTICAL
        val topRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.SMALL), style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.TIGHT))
            addView(addressField, LayoutParams(0, WRAP_CONTENT, 1f))
            val go = style.button(context.getText(R.string.surf_chrome_go), TakuButtonHierarchy.PRIMARY) { submitAddress() }.apply {
                id = R.id.surf_address_go
            }
            val cancel = style.button(context.getText(R.string.surf_chrome_cancel), TakuButtonHierarchy.TERTIARY) { cancelAddressEdit() }.apply {
                id = R.id.surf_address_cancel
            }
            addView(go, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = style.dp(TakuSpace.SMALL) })
            addView(cancel, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = style.dp(TakuSpace.TIGHT) })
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
            addChip(context.getString(R.string.surf_chrome_paste_and_go), accent = true) {
                val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
                if (!text.isNullOrEmpty() && text.length <= 2048) submitAddress(text)
            }
        }
        if (!current.url.isNullOrBlank()) {
            addChip(context.getString(R.string.surf_chrome_copy_url)) {
                val cm = context.getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("URL", current.url))
                style.toast(this, TakuToastTone.SUCCESS, R.string.surf_chrome_copied)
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

    private fun addChip(label: String, accent: Boolean = false, onClick: () -> Unit) {
        val hierarchy = if (accent) TakuButtonHierarchy.ATTENTION else TakuButtonHierarchy.SECONDARY
        editChipStrip.addView(style.button(label, hierarchy, TakuButtonSize.COMPACT, onClick = onClick),
            LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(TakuSpace.SMALL) })
    }

    private fun renderSuggestions(rawQuery: String) {
        suggestionsRows.removeAllViews()
        val current = page ?: return
        val query = rawQuery.trim()
        val qLower = query.lowercase(Locale.ROOT)
        val engine = SurfSearchEngine.fromId(current.searchEngineId)

        val card = TakuListGroup(context)
        var rowCount = 0

        fun addSuggestionRow(
            iconGlyph: SurfGlyph,
            iconTint: SurfInk,
            primary: String,
            secondary: String?,
            badgeText: String? = null,
            badgeAccent: Boolean = false,
            onClick: () -> Unit,
        ) {
            rowCount++
            val badge = style.fill(FrameLayout(context), TakuColors::fillsControlBackground, TakuRadius.FULL).apply {
                addView(style.glyph(iconGlyph, TakuSize.FIELD_ICON, iconTint),
                    FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
            val tag = badgeText?.let {
                style.tag(it, if (badgeAccent) TakuColors::accentsBrand else TakuColors::labelsSecondary)
            }
            card.addRow(style.leadingRow(badge, TakuSize.ICON_BUTTON_COMPACT, primary, secondary, tag, onClick))
        }

        if (query.isNotEmpty()) {
            val isUrl = looksLikeUrlInput(query)
            val hasExplicitScheme = query.startsWith("http://", ignoreCase = true) || query.startsWith("https://", ignoreCase = true)
            if (isUrl) {
                addSuggestionRow(
                    SurfGlyph.GLOBE, TakuColors::accentsBrand,
                    context.getString(R.string.surf_chrome_open_url, query),
                    if (hasExplicitScheme) query else "https://$query",
                    badgeText = context.getString(R.string.surf_chrome_go),
                    badgeAccent = true,
                ) { submitAddress(query) }
            }
            if (!hasExplicitScheme) {
                addSuggestionRow(
                    SurfGlyph.SEARCH, TakuColors::accentsBrand,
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
                SurfGlyph.TABS, TakuColors::iconsPrimary,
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
                SurfGlyph.BOOKMARKED, TakuColors::accentsBrand,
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
                SurfGlyph.HISTORY, TakuColors::iconsSecondary,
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
        setPaddingRelative(style.dp(TakuSpace.TIGHT), style.dp(TakuSpace.COMPACT), style.dp(TakuSpace.TIGHT), style.dp(TakuSpace.COMPACT))
        addView(cell(appBack), LayoutParams(style.dp(TakuSize.TOUCH_TARGET), style.dp(TakuSize.TOUCH_TARGET)))
        addView(LinearLayout(context).apply {
            orientation = VERTICAL
            setPaddingRelative(style.dp(TakuSpace.SMALL), 0, style.dp(TakuSpace.SMALL), 0)
            addView(appName, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(appOrigin, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.EXTRA_TIGHT) })
        }, LayoutParams(0, WRAP_CONTENT, 1f))
        addView(cell(icon(TakuIcon.MORE, R.string.surf_chrome_more, Action.Menu)),
            LayoutParams(style.dp(TakuSize.TOUCH_TARGET), style.dp(TakuSize.TOUCH_TARGET)))
    }

    private fun createFindBar() = style.themed(LinearLayout(context)) { setBackgroundColor(it.backgroundsPrimary) }.apply {
        orientation = VERTICAL
        visibility = GONE
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.SMALL), style.dp(TakuSpace.SMALL), style.dp(TakuSpace.SMALL))
            addView(findField, LayoutParams(0, WRAP_CONTENT, 1f))
            addView(findCount, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(cell(style.iconButton(TakuIcon.CHEVRON_UP, context.getText(R.string.surf_chrome_find_prev), size = TakuButtonSize.COMPACT) {
                onAction(Action.FindPrev)
            }), LayoutParams(style.dp(TakuSize.BUTTON_DEFAULT), style.dp(TakuSize.BUTTON_DEFAULT)))
            addView(cell(style.iconButton(TakuIcon.CHEVRON_DOWN, context.getText(R.string.surf_chrome_find_next), size = TakuButtonSize.COMPACT) {
                onAction(Action.FindNext)
            }), LayoutParams(style.dp(TakuSize.BUTTON_DEFAULT), style.dp(TakuSize.BUTTON_DEFAULT)))
            addView(cell(style.iconButton(TakuIcon.CLOSE, context.getText(R.string.surf_done), size = TakuButtonSize.COMPACT) {
                closeFindBar()
            }), LayoutParams(style.dp(TakuSize.BUTTON_DEFAULT), style.dp(TakuSize.BUTTON_DEFAULT)))
        }
        addView(row, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(TakuDivider(context), LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun createDock() = style.themed(LinearLayout(context)) { setBackgroundColor(it.backgroundsPrimary) }.apply {
        orientation = VERTICAL
        addView(TakuDivider(context), LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val newTabBtn = style.iconButton(TakuIcon.PLUS, context.getText(R.string.surf_new_tab), TakuButtonHierarchy.PRIMARY) {
            onAction(Action.NewTab)
        }
        val height = style.dp(TakuSize.TOUCH_TARGET + TakuSpace.SMALL)
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(cell(back), LayoutParams(0, height, 1f))
            addView(cell(forward), LayoutParams(0, height, 1f))
            addView(cell(newTabBtn), LayoutParams(0, height, 1f))
            addView(cell(tabsButton, style.dp(TakuSize.TOUCH_TARGET)), LayoutParams(0, height, 1f))
            addView(cell(icon(TakuIcon.MORE, R.string.surf_chrome_more, Action.Menu)), LayoutParams(0, height, 1f))
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    /** Centers a control in its own frame: the library's buttons keep their size, and each extends its own touch target. */
    private fun cell(control: View, extent: Int = WRAP_CONTENT) = FrameLayout(context).apply {
        addView(control, FrameLayout.LayoutParams(extent, extent, Gravity.CENTER))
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
            addView(logo, LayoutParams(style.dp(TakuSize.BUTTON_DEFAULT), style.dp(TakuSize.BUTTON_DEFAULT)).apply { marginEnd = style.dp(TakuSpace.REGULAR) })
            val titles = LinearLayout(context).apply {
                orientation = VERTICAL
                addView(style.text(context.getText(R.string.app_name), TakuText.TITLE_24_COMPACT).apply {
                    isAccessibilityHeading = true
                })
                addView(style.text(context.getText(R.string.surf_start_tagline), TakuText.CAPTION_12_COMPACT, TakuColors::labelsSecondary),
                    LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.TIGHT) })
            }
            addView(titles, LayoutParams(0, WRAP_CONTENT, 1f))
            addView(style.button(engine.label, TakuButtonHierarchy.SECONDARY, TakuButtonSize.COMPACT) { onAction(Action.OpenSettings) })
        }
        startContent.addView(header, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = style.dp(TakuSpace.SMALL)
            bottomMargin = style.dp(TakuSpace.STANDARD)
        })

        // 2. Tactile Hero Search/URL Pill (keeps R.id.surf_enter_address!)
        val heroCard = style.fill(style.pressable(), TakuColors::fillsControlBackground, TakuRadius.FULL).apply {
            id = R.id.surf_enter_address
            setPaddingRelative(style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.SMALL), style.dp(TakuSpace.SMALL), style.dp(TakuSpace.SMALL))
            minimumHeight = style.dp(TakuSize.LIST_ROW_MIN_HEIGHT)
            isClickable = true
            isFocusable = true
            contentDescription = context.getText(R.string.surf_chrome_enter_address)
            setOnClickListener { beginAddressEdit() }

            addView(style.glyph(SurfGlyph.SEARCH, TakuSize.ICON_BUTTON_ICON_COMFORTABLE, TakuColors::accentsBrand),
                LayoutParams(style.dp(TakuSize.ICON_BUTTON_ICON_COMFORTABLE), style.dp(TakuSize.ICON_BUTTON_ICON_COMFORTABLE)).apply {
                    marginEnd = style.dp(TakuSpace.REGULAR)
                })
            addView(style.text(context.getText(R.string.surf_chrome_enter_address), TakuText.BODY_16_24, TakuColors::labelsPlaceholder),
                LayoutParams(0, WRAP_CONTENT, 1f))
            val goCircle = style.fill(FrameLayout(context), TakuColors::actionsPrimaryBackground, TakuRadius.FULL).apply {
                addView(style.glyph(SurfGlyph.FORWARD, TakuSize.ICON_BUTTON_ICON_COMPACT, TakuColors::iconsOnPrimary),
                    FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
            addView(goCircle, LayoutParams(style.dp(TakuSize.ICON_BUTTON_DEFAULT), style.dp(TakuSize.ICON_BUTTON_DEFAULT)))
        }
        startContent.addView(heroCard, LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // 3. Resume Open Tabs Pill (if user has open tabs while on start page)
        if (current.tabCount > 0 && current.sessionId == null) {
            val resumeRow = style.card(style.pressable(), TakuRadius.FULL).apply {
                setPaddingRelative(style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.REGULAR))
                isClickable = true
                isFocusable = true
                setOnClickListener { onAction(Action.Tabs) }
                addView(style.fill(View(context), TakuColors::accentsBrand, TakuRadius.FULL),
                    LayoutParams(style.dp(TakuSize.STATUS_DOT), style.dp(TakuSize.STATUS_DOT)).apply { marginEnd = style.dp(TakuSpace.INTERMEDIATE) })
                addView(style.text(context.getString(R.string.surf_start_open_tabs_resume, current.tabCount), TakuText.LABEL_14),
                    LayoutParams(0, WRAP_CONTENT, 1f))
                addView(style.glyph(SurfGlyph.FORWARD, TakuSize.FIELD_ICON, TakuColors::iconsSecondary),
                    LayoutParams(style.dp(TakuSize.FIELD_ICON), style.dp(TakuSize.FIELD_ICON)))
            }
            startContent.addView(resumeRow, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.REGULAR) })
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
        val gridCard = style.card(LinearLayout(context)).apply {
            orientation = VERTICAL
            setPaddingRelative(style.dp(TakuSpace.SMALL), style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.SMALL), style.dp(TakuSpace.REGULAR))
        }
        quickItems.chunked(4).forEachIndexed { rowIdx, rowItems ->
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                weightSum = 4f
            }
            rowItems.forEach { (title, url) ->
                val tile = style.pressable().apply {
                    orientation = VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(style.dp(TakuSpace.TIGHT), style.dp(TakuSpace.SMALL), style.dp(TakuSpace.TIGHT), style.dp(TakuSpace.SMALL))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { onAction(Action.Navigate(url)) }
                    addView(style.siteIconBadge(title, url, TakuSize.BUTTON_COMFORTABLE),
                        LayoutParams(style.dp(TakuSize.BUTTON_COMFORTABLE), style.dp(TakuSize.BUTTON_COMFORTABLE)))
                    addView(style.singleLine(style.text(title, TakuText.LABEL_12)).apply {
                        gravity = Gravity.CENTER
                    }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.COMPACT) })
                }
                row.addView(tile, LayoutParams(0, WRAP_CONTENT, 1f))
            }
            repeat(4 - rowItems.size) {
                row.addView(View(context), LayoutParams(0, 0, 1f))
            }
            gridCard.addView(row, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                if (rowIdx > 0) topMargin = style.dp(TakuSpace.TIGHT)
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
                val card = style.card(style.pressable(), TakuRadius.COMPACT_CARDS).apply {
                    setPaddingRelative(style.dp(TakuSpace.INTERMEDIATE), style.dp(TakuSpace.SMALL), style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.SMALL))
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
                    val iconSize = TakuSize.ICON_BUTTON_COMPACT
                    addView(if (bmp != null) style.bitmapBadge(bmp, iconSize) else style.monogramBadge(app.name, iconSize),
                        LayoutParams(style.dp(iconSize), style.dp(iconSize)).apply { marginEnd = style.dp(TakuSpace.INTERMEDIATE) })
                    val col = LinearLayout(context).apply {
                        orientation = VERTICAL
                        addView(style.singleLine(style.text(app.name, TakuText.LABEL_14)))
                        addView(style.singleLine(style.text(style.displayHost(app.origin), TakuText.CAPTION_12_COMPACT, TakuColors::labelsSecondary)))
                    }
                    addView(col, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                }
                strip.addView(card, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(TakuSpace.SMALL) })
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
            val recentCard = TakuListGroup(context)
            current.history.take(5).forEach { entry ->
                val host = style.displayHost(entry.url)
                val title = entry.title.ifBlank { host }
                val iconSize = TakuSize.ICON_BUTTON_COMPACT
                recentCard.addRow(style.leadingRow(
                    style.siteIconBadge(title, entry.url, iconSize), iconSize, title, host,
                    style.text(style.relativeTime(entry.visitedAt), TakuText.CAPTION_12_COMPACT, TakuColors::labelsTertiary),
                ) { onAction(Action.Navigate(entry.url)) })
            }
            startContent.addView(recentCard, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    /** A Settings Group title (Label/16) with an optional Tertiary action; TakuListGroup's own title has no action. */
    private fun addSectionHeader(title: String, actionLabel: String? = null, onActionClick: (() -> Unit)? = null) {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(TakuSize.BUTTON_COMPACT)
            addView(style.text(title, TakuText.LABEL_16), LayoutParams(0, WRAP_CONTENT, 1f))
            if (actionLabel != null && onActionClick != null) {
                addView(style.button(actionLabel, TakuButtonHierarchy.TERTIARY, TakuButtonSize.COMPACT) { onActionClick() })
            }
        }
        startContent.addView(row, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = style.dp(TakuSpace.SECTION)
            bottomMargin = style.dp(TakuSpace.SMALL)
        })
    }

    private fun createPageError() = style.themed(ScrollView(context)) { setBackgroundColor(it.backgroundsPrimary) }.apply {
        isFillViewport = true
        isClickable = true
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        val outer = FrameLayout(context).apply {
            setPadding(style.dp(TakuSpace.RELAXED), style.dp(TakuSpace.SECTION), style.dp(TakuSpace.RELAXED), style.dp(TakuSpace.SECTION))
            val card = style.card(LinearLayout(context)).apply {
                orientation = VERTICAL
                setPadding(style.dp(TakuSpace.RELAXED), style.dp(TakuSpace.RELAXED), style.dp(TakuSpace.RELAXED), style.dp(TakuSpace.RELAXED))
                val badge = style.fill(FrameLayout(context), TakuColors::fillsControlBackground, TakuRadius.MEDIUM_ELEMENTS).apply {
                    addView(style.glyph(SurfGlyph.GLOBE, TakuSize.ICON_BUTTON_ICON_COMFORTABLE, TakuColors::iconsDestructive),
                        FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                }
                addView(badge, LayoutParams(style.dp(TakuSize.BUTTON_COMFORTABLE), style.dp(TakuSize.BUTTON_COMFORTABLE)))
                addView(style.text(context.getText(R.string.surf_chrome_load_error), TakuText.TITLE_20_COMPACT).apply {
                    isAccessibilityHeading = true
                }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.REGULAR) })
                addView(errorMessage, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.SMALL) })
                val buttons = LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    addView(errorReload, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(TakuSpace.SMALL) })
                    addView(style.button(context.getText(R.string.surf_chrome_edit_address), TakuButtonHierarchy.SECONDARY) {
                        beginAddressEdit()
                    })
                }
                addView(buttons, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.STANDARD) })
            }
            addView(card, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
        }
        addView(outer, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun icon(glyph: TakuIcon, label: Int, action: Action) =
        style.iconButton(glyph, context.getText(label)) { onAction(action) }

    private companion object {
        const val MATCH_PARENT = LayoutParams.MATCH_PARENT
        const val WRAP_CONTENT = LayoutParams.WRAP_CONTENT
        /** How far a drag across the address bar goes before it switches tabs. */
        const val SWIPE_TAB_DP = 56f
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

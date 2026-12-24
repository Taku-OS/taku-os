package org.taku.surf

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URI

class SurfActivity : Activity() {
    internal val displayId: Int get() = display?.displayId ?: android.view.Display.INVALID_DISPLAY
    internal val shown: Boolean get() = resumed && root.isShown && !isFinishing && !isDestroyed
    internal var selectedId: String? = null
        private set
    private var resumed = false
    private lateinit var browser: SurfBrowser
    private lateinit var root: FrameLayout
    private lateinit var chrome: SurfChrome
    private lateinit var style: SurfStyle
    private lateinit var panels: SurfPanels
    private var settingsPage: SurfSettingsPage? = null
    private var attached: SurfTarget? = null
    private var restoredId: String? = null
    private var cachedWebApps: List<SurfChrome.QuickWebApp> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        browser = SurfBrowser.get(this)
        restoredId = savedInstanceState?.getString("sessionId")
        style = SurfStyle(this)
        root = FrameLayout(this)
        chrome = SurfChrome(this, ::onChromeAction)
        root.addView(chrome, FrameLayout.LayoutParams(-1, -1))
        panels = SurfPanels(this, style, root, chrome)
        root.setOnApplyWindowInsetsListener { view, insets ->
            val safe = insets.getInsets(WindowInsets.Type.systemBars() or
                WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            WindowInsets.CONSUMED
        }
        setContentView(root)
        root.requestApplyInsets()
        refreshChrome()
        loadWebAppsCache()
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
            ) { handleBack() }
        }
        openIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openIntent(intent)
    }

    override fun onPostResume() {
        super.onPostResume()
        resumed = true
        attached?.view?.onResume()
        loadWebAppsCache()
    }

    override fun onPause() {
        resumed = false
        attached?.let { browser.capturePreview(it) }
        attached?.view?.onPause()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("sessionId", selectedId)
        super.onSaveInstanceState(outState)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::browser.isInitialized) browser.onTrimMemory(level)
    }

    override fun onDestroy() {
        panels.dismiss()
        browser.detach(this)
        super.onDestroy()
    }

    @Deprecated("Used for Android versions without predictive back")
    override fun onBackPressed() = handleBack()

    internal fun select(id: String?, target: SurfTarget?) {
        selectedId = id
        if (attached !== target) {
            attached?.let { detach(it) }
            attached = target
            if (target != null) {
                (target.view.parent as? ViewGroup)?.removeView(target.view)
                chrome.body.addView(target.view, 0, FrameLayout.LayoutParams(-1, -1))
                target.view.setFindListener { activeMatchOrdinal, numberOfMatches, _ ->
                    chrome.updateFindMatches(activeMatchOrdinal, numberOfMatches)
                }
                if (resumed) target.view.onResume() else target.view.onPause()
            }
        }
        chrome.hideReaderMode()
        chrome.closeFindBar()
        panels.selectTab(id)
        refreshChrome()
    }

    internal fun detach(target: SurfTarget, pause: Boolean = true) {
        if (attached !== target) return
        target.view.setFindListener(null)
        if (pause) target.view.onPause()
        chrome.body.removeView(target.view)
        attached = null
    }

    internal fun confirmShown(id: String, guard: () -> Unit, reply: SurfReply) {
        val deadline = SystemClock.uptimeMillis() + 5000
        val check = object : Runnable {
            override fun run() {
                deliver(reply) {
                    guard()
                    if (selectedId != id || isFinishing || isDestroyed) {
                        surfFail("DISPLAY_REQUIRED", "Session is no longer shown")
                    }
                    if (shown && attached?.view?.isShown == true && chrome.body.width > 0 && chrome.body.height > 0) {
                        reply.ok(JSONObject().put("sessionId", id).put("status", "shown").put("displayId", displayId))
                    } else if (SystemClock.uptimeMillis() >= deadline) {
                        surfFail("TIMEOUT", "Surf did not confirm visibility")
                    } else {
                        chrome.postDelayed(this, 50)
                    }
                }
            }
        }
        chrome.post(check)
    }

    internal fun refreshChrome() {
        val target = browser.currentTarget(this)
        settingsPage?.showApplied(target?.appliedUserAgent)
        settingsPage?.updateHistoryCount(browser.historyFor(this).size)
        val history = target?.view?.copyBackForwardList()
        val standalone = browser.webAppChrome(this)?.let {
            SurfChrome.Standalone(it.name, surfOrigin(it.startUrl).orEmpty())
        }
        val failure = target?.failure
        val state = when {
            selectedId == null -> SurfChrome.PageState.Empty
            target == null -> SurfChrome.PageState.Failed(getString(R.string.surf_page_closed))
            failure != null -> SurfChrome.PageState.Failed(failure)
            target.status == "loading" -> SurfChrome.PageState.Loading
            target.url == null -> SurfChrome.PageState.Empty
            else -> SurfChrome.PageState.Ready
        }
        val currentUrl = target?.displayUrl?.takeUnless { it == "about:blank" }
        val sessions = browser.sessionsFor(this)
        val openTabs = sessions.mapNotNull { s ->
            val u = s.recoverableUrl ?: s.initialUrl ?: return@mapNotNull null
            SurfChrome.OpenTabHint(s.id, s.title.orEmpty(), u)
        }
        chrome.render(SurfChrome.Page(
            sessionId = selectedId,
            url = currentUrl,
            title = target?.view?.title?.takeIf { it.isNotBlank() },
            standalone = standalone,
            state = state,
            progress = target?.loadProgress ?: 0,
            canBack = history != null && history.currentIndex > 0,
            canForward = history != null && history.currentIndex + 1 < history.size,
            tabCount = sessions.size,
            isBookmarked = browser.isBookmarked(currentUrl, this),
            desktopMode = browser.desktopModeEnabled(),
            searchEngineId = browser.searchEngineId(),
            bookmarks = browser.bookmarksFor(this),
            history = browser.historyFor(this),
            openTabs = openTabs,
            webApps = cachedWebApps,
        ))
    }

    internal fun onCommand(result: Result<JSONObject>) {
        result.onFailure { error ->
            if (!isFinishing && !isDestroyed) {
                Toast.makeText(this, (error as? SurfError)?.message ?: getString(R.string.surf_operation_failed),
                    Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun loadWebAppsCache() {
        browser.call("webapps/list", JSONObject(), this) { result ->
            if (isFinishing || isDestroyed) return@call
            result.onSuccess { json ->
                cachedWebApps = json.getJSONArray("webApps").objects().map {
                    SurfChrome.QuickWebApp(
                        id = it.getString("webAppId"),
                        name = it.getString("name"),
                        origin = it.getString("origin"),
                        iconBase64 = it.opt("icon") as? String,
                    )
                }
                refreshChrome()
            }
        }
    }

    private fun openIntent(intent: Intent) {
        val token = intent.getStringExtra(LAUNCH_TOKEN).takeIf { intent.action == SHOW_SESSION }
        val externalUrl = intent.dataString.takeIf { intent.action == Intent.ACTION_VIEW } ?: if (intent.action == Intent.ACTION_VIEW) "" else null
        browser.attach(this, token, externalUrl, restoredId)
        restoredId = null
    }

    private fun onChromeAction(action: SurfChrome.Action) {
        when (action) {
            is SurfChrome.Action.Navigate -> navigateInput(action.input)
            is SurfChrome.Action.SwitchTab -> showSession(action.sessionId)
            is SurfChrome.Action.SwipeTab -> swipeTab(action.delta)
            is SurfChrome.Action.OpenWebApp -> call("webapps/open", JSONObject().put("webAppId", action.webAppId))
            SurfChrome.Action.Back -> sessionCommand("sessions/back")
            SurfChrome.Action.Forward -> sessionCommand("sessions/forward")
            SurfChrome.Action.Reload -> sessionCommand("sessions/reload")
            SurfChrome.Action.Stop -> sessionCommand("sessions/stop")
            SurfChrome.Action.NewTab -> newSession(null)
            SurfChrome.Action.Tabs -> sessions()
            SurfChrome.Action.Menu -> menu()
            SurfChrome.Action.ToggleBookmark -> toggleBookmark()
            SurfChrome.Action.OpenBookmarks -> showBookmarks()
            SurfChrome.Action.OpenHistory -> showHistory()
            SurfChrome.Action.OpenSettings -> settings()
            is SurfChrome.Action.FindQuery -> {
                val view = browser.currentTarget(this)?.view
                if (action.query.isEmpty()) {
                    view?.clearMatches()
                    chrome.updateFindMatches(0, 0)
                } else {
                    view?.findAllAsync(action.query)
                }
            }
            SurfChrome.Action.FindNext -> browser.currentTarget(this)?.view?.findNext(true)
            SurfChrome.Action.FindPrev -> browser.currentTarget(this)?.view?.findNext(false)
            SurfChrome.Action.FindClose -> browser.currentTarget(this)?.view?.clearMatches()
            SurfChrome.Action.ExitReader -> Unit
        }
    }

    private fun navigateInput(rawInput: String) {
        val url = try {
            resolveOmniboxInput(rawInput, browser.searchEngineId())
        } catch (error: SurfError) {
            onCommand(Result.failure(error))
            return
        }
        if (selectedId == null) newSession(url)
        else sessionCommand("sessions/navigate", JSONObject().put("url", url))
    }

    private fun swipeTab(delta: Int) = call("sessions/list") { result ->
        // The Tabs sheet's sessions, minus those another Surf window holds: a swipe must not stop
        // on a tab it cannot show, or pull one away from the screen an Agent is using.
        val ids = result.getJSONArray("sessions").objects().map { it.getString("sessionId") }
            .filter { it == selectedId || !browser.attachedElsewhere(it, this) }
        if (ids.size < 2) return@call
        val index = ids.indexOfFirst { it == selectedId }.coerceAtLeast(0)
        showSession(ids[(index + delta + ids.size) % ids.size])
    }

    private fun toggleBookmark() {
        if (!browser.showsOwnerData(this)) return
        val target = browser.currentTarget(this) ?: return
        val url = target.displayUrl?.takeUnless { it == "about:blank" } ?: return
        if (browser.isBookmarked(url, this)) {
            call("bookmarks/remove", JSONObject().put("url", url)) {
                Toast.makeText(this, R.string.surf_bookmark_removed, Toast.LENGTH_SHORT).show()
                refreshChrome()
            }
        } else {
            val title = target.view.title?.trim()?.takeIf { it.isNotEmpty() } ?: style.displayHost(url)
            call("bookmarks/add", JSONObject().put("url", url).put("title", title)) {
                Toast.makeText(this, R.string.surf_bookmark_added, Toast.LENGTH_SHORT).show()
                refreshChrome()
            }
        }
    }

    private fun toggleDesktopSite() {
        val next = !browser.desktopModeEnabled()
        call("settings/set", JSONObject().put("desktopMode", next)) {
            if (selectedId != null && browser.currentTarget(this)?.url != null) {
                sessionCommand("sessions/reload")
            }
            refreshChrome()
        }
    }

    private fun toggleReaderMode() {
        if (chrome.isReaderActive) {
            chrome.hideReaderMode()
            return
        }
        val target = browser.currentTarget(this) ?: return
        val url = target.url ?: return
        target.view.evaluateJavascript(READER_EXTRACT_JS) { raw ->
            if (isFinishing || isDestroyed) return@evaluateJavascript
            val article = parseReaderResult(raw, style.displayHost(url))
            if (article != null) {
                chrome.showReaderMode(article)
            } else {
                Toast.makeText(this, R.string.surf_reader_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun parseReaderResult(raw: String?, fallbackHost: String): SurfChrome.ReaderArticle? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return runCatching {
            val unquoted = JSONTokener(raw).nextValue() as? String ?: return null
            val obj = JSONObject(unquoted)
            val title = obj.optString("title").trim()
            val byline = obj.optString("byline").trim()
            val arr = obj.optJSONArray("paragraphs") ?: return null
            val paragraphs = List(arr.length()) { arr.optString(it).trim() }.filter { it.isNotEmpty() }
            if (paragraphs.isEmpty()) null else SurfChrome.ReaderArticle(
                title = title.ifEmpty { fallbackHost },
                byline = byline,
                host = fallbackHost,
                paragraphs = paragraphs,
            )
        }.getOrNull()
    }

    private fun copyCurrentUrl() {
        val url = browser.currentTarget(this)?.displayUrl?.takeUnless { it == "about:blank" } ?: return
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText("URL", url))
        Toast.makeText(this, R.string.surf_chrome_copied, Toast.LENGTH_SHORT).show()
    }

    private fun shareCurrentUrl() {
        val target = browser.currentTarget(this) ?: return
        val url = target.displayUrl?.takeUnless { it == "about:blank" } ?: return
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, target.view.title.orEmpty())
            putExtra(Intent.EXTRA_TEXT, url)
        }
        runCatching { startActivity(Intent.createChooser(intent, getText(R.string.surf_share))) }
    }

    private fun handleBack() {
        if (panels.dismiss() || showBrowser()) return
        if (chrome.hideReaderMode()) return
        if (chrome.closeFindBar()) return
        if (chrome.cancelAddressEdit()) return
        if (browser.currentTarget(this)?.view?.canGoBack() == true) sessionCommand("sessions/back") else finish()
    }

    private fun call(method: String, args: JSONObject = JSONObject(), success: (JSONObject) -> Unit = {}) {
        browser.call(method, args, this) uiReply@ { result ->
            if (isFinishing || isDestroyed) return@uiReply
            result.onSuccess(success).onFailure { onCommand(result) }
        }
    }

    private fun sessionCommand(method: String, args: JSONObject = JSONObject(), success: (JSONObject) -> Unit = {}) {
        selectedId?.let { call(method, args.put("sessionId", it), success) }
    }

    private fun newSession(url: String?, group: String? = null) {
        val args = JSONObject()
        if (url != null) args.put("url", url)
        if (!group.isNullOrBlank()) args.put("group", group)
        call("sessions/create", args) { showSession(it.getString("sessionId")) }
    }

    private fun showSession(id: String) = call("sessions/show", JSONObject().put("sessionId", id))

    private fun listTabs(receive: (List<SurfPanels.Tab>) -> Unit) {
        val current = browser.currentTarget(this)
        current?.let { browser.capturePreview(it) }
        val sessions = browser.sessionsFor(this).sortedWith(
            compareByDescending<SurfSession> { it.id == selectedId }
                .thenByDescending { it.pinned }
                .thenByDescending { it.usedAt },
        )
        receive(sessions.map { s ->
            val listedUrl = s.recoverableUrl ?: s.initialUrl
            val url = if (current?.sessionId == s.id) current.displayUrl else listedUrl
            val trustedUrl = url?.takeIf { surfOrigin(it) != null }?.let { URI(it).toASCIIString() }
            val title = s.title?.takeIf { trustedUrl != null && it != url && url == listedUrl }
            SurfPanels.Tab(
                id = s.id,
                title = title,
                url = trustedUrl,
                group = s.group,
                pinned = s.pinned,
                live = browser.isLive(s.id),
                hibernated = browser.isHibernated(s.id),
            )
        })
    }

    private fun sessions() = listTabs { entries ->
        panels.tabs(
            entries = entries,
            selectedId = selectedId,
            liveCount = browser.liveTargetCount(),
            maxLive = browser.maxLiveTargetCount(),
            // Metadata only above: the grid decodes previews, off the UI thread, for the cards on screen.
            previews = { id, receive -> browser.loadPreview(id, this, receive) },
            open = ::showSession,
            create = { grp -> newSession(null, grp) },
            close = { id, updated ->
                call("sessions/close", JSONObject().put("sessionId", id)) { listTabs(updated) }
            },
            closeAll = { includePinned, closed ->
                call("sessions/closeAll", JSONObject().put("includePinned", includePinned)) { closed() }
            },
            onUpdateTab = { id, group, pinned, updated ->
                val args = JSONObject().put("sessionId", id)
                if (group != null) args.put("group", if (group.isEmpty()) JSONObject.NULL else group)
                if (pinned != null) args.put("pinned", pinned)
                call("sessions/update", args) { listTabs(updated) }
            },
            onDeduplicate = { done ->
                call("sessions/deduplicate") { res ->
                    val closed = res.optInt("closedCount", 0)
                    listTabs { updated -> done(closed, updated) }
                }
            },
            onCloseInactive = { done ->
                val sevenDaysMs = 7L * 24L * 60L * 60L * 1000L
                call("sessions/closeInactive", JSONObject().put("olderThanMs", sevenDaysMs)) { res ->
                    val closed = res.optInt("closedCount", 0)
                    listTabs { updated -> done(closed, updated) }
                }
            },
        )
    }

    internal fun refreshTabs() {
        if (panels.showingTabs) listTabs(panels::refreshTabs)
    }

    private fun showBookmarks() {
        panels.bookmarksSheet(
            bookmarks = browser.bookmarksFor(this),
            onOpen = { url -> navigateInput(url) },
            onRemove = { bm, updated ->
                call("bookmarks/remove", JSONObject().put("bookmarkId", bm.id)) {
                    updated(browser.bookmarksFor(this))
                    refreshChrome()
                }
            },
        )
    }

    private fun showHistory() {
        panels.historySheet(
            entries = browser.historyFor(this),
            onOpen = { url -> navigateInput(url) },
            onClearAll = { updated ->
                call("history/clear") {
                    Toast.makeText(this, R.string.surf_history_cleared, Toast.LENGTH_SHORT).show()
                    updated(browser.historyFor(this))
                    refreshChrome()
                }
            },
        )
    }

    private fun menu() {
        val target = browser.currentTarget(this)
        val currentUrl = target?.displayUrl?.takeUnless { it == "about:blank" }
        val hasPage = currentUrl != null
        val ownerData = browser.showsOwnerData(this)
        val isBookmarked = browser.isBookmarked(currentUrl, this)
        val isDesktop = browser.desktopModeEnabled()

        val toggles = listOf(
            SurfPanels.QuickToggle(
                label = getText(if (isBookmarked) R.string.surf_bookmarked else R.string.surf_bookmark),
                glyph = if (isBookmarked) SurfGlyph.STAR_FILLED else SurfGlyph.STAR,
                active = isBookmarked,
                enabled = hasPage && ownerData,
                action = ::toggleBookmark,
            ),
            SurfPanels.QuickToggle(
                label = getText(R.string.surf_find_in_page),
                glyph = SurfGlyph.SEARCH,
                active = false,
                enabled = hasPage,
                action = { chrome.openFindBar() },
            ),
            SurfPanels.QuickToggle(
                label = getText(R.string.surf_reader_mode),
                glyph = SurfGlyph.READER,
                active = chrome.isReaderActive,
                enabled = target?.url != null,
                action = ::toggleReaderMode,
            ),
            SurfPanels.QuickToggle(
                label = getText(R.string.surf_desktop_site),
                glyph = SurfGlyph.DESKTOP,
                active = isDesktop,
                enabled = true,
                action = ::toggleDesktopSite,
            ),
        )

        val bmCount = browser.bookmarksFor(this).size
        val histCount = browser.historyFor(this).size

        val groups = buildList {
            if (browser.webAppChrome(this@SurfActivity) != null) {
                add(listOf(
                    SurfPanels.Item(R.string.surf_open_in_browser, SurfGlyph.EXTERNAL) {
                        sessionCommand("sessions/showBrowserChrome") { refreshChrome() }
                    },
                    SurfPanels.Item(R.string.surf_chrome_reload, SurfGlyph.RELOAD) { sessionCommand("sessions/reload") },
                ))
            }
            if (ownerData) add(listOf(
                SurfPanels.Item(R.string.surf_bookmarks, SurfGlyph.STAR, badge = bmCount.takeIf { it > 0 }?.toString(), action = ::showBookmarks),
                SurfPanels.Item(R.string.surf_history, SurfGlyph.HISTORY, badge = histCount.takeIf { it > 0 }?.toString(), action = ::showHistory),
            ))
            add(listOf(
                SurfPanels.Item(R.string.surf_add_to_home, SurfGlyph.ADD,
                    enabled = target?.documentId != null && target.url != null) { target?.let(::inspect) },
                SurfPanels.Item(R.string.surf_installed_websites, SurfGlyph.GLOBE,
                    badge = cachedWebApps.size.takeIf { it > 0 }?.toString(), action = ::installedWebsites),
            ))
            add(listOf(
                SurfPanels.Item(R.string.surf_settings, SurfGlyph.SETTINGS, action = ::settings),
                SurfPanels.Item(R.string.surf_developer_tools, SurfGlyph.CODE, action = ::developerTools),
            ))
        }

        panels.quickMenu(
            pageTitle = target?.view?.title,
            pageUrl = currentUrl,
            toggles = toggles,
            textZoom = browser.currentTextZoom(),
            onZoomChange = { zoom ->
                call("settings/set", JSONObject().put("textZoom", zoom))
            },
            onCopyUrl = if (hasPage) ::copyCurrentUrl else null,
            onShareUrl = if (hasPage) ::shareCurrentUrl else null,
            groups = groups,
        )
    }

    private fun developerTools() {
        val target = browser.currentTarget(this)
        panels.menu(R.string.surf_developer_tools, listOf(listOf(
            SurfPanels.Item(R.string.surf_evaluate_js, SurfGlyph.CODE, enabled = target?.documentId != null) {
                target?.let { evalJs(it) }
            },
            SurfPanels.Item(R.string.surf_add_start_script, SurfGlyph.ADD, enabled = target?.documentId != null) {
                target?.let { addStartScript(it) }
            },
            SurfPanels.Item(R.string.surf_registered_scripts, SurfGlyph.TABS, enabled = target != null) {
                target?.let(::scripts)
            },
            SurfPanels.Item(R.string.surf_diagnostics, SurfGlyph.SETTINGS) {
                call("capabilities") { panels.codeOutputSheet(getText(R.string.surf_webview_diagnostics), it.toString(2)) }
            },
        )))
    }

    private fun evalJs(target: SurfTarget) {
        val document = target.documentId ?: return onCommand(Result.failure(SurfError("DOCUMENT_NOT_READY", getString(R.string.surf_wait_for_page))))
        panels.codeInputSheet(getText(R.string.surf_evaluate_js)) { expression ->
            cdp(target, "Runtime.evaluate", document, JSONObject().put("expression", expression).put("returnByValue", true)) {
                panels.codeOutputSheet(getText(R.string.surf_evaluation_result), (it.optJSONObject("exceptionDetails") ?: it).toString(2))
            }
        }
    }

    private fun addStartScript(target: SurfTarget) {
        val document = target.documentId ?: return onCommand(Result.failure(SurfError("DOCUMENT_NOT_READY", getString(R.string.surf_wait_for_page))))
        panels.codeInputSheet(getText(R.string.surf_add_start_script)) { source ->
            cdp(target, "Page.addScriptToEvaluateOnNewDocument", document, JSONObject().put("source", source)) {
                scripts(target)
            }
        }
    }

    private fun settings() {
        val page = SurfSettingsPage(
            context = this,
            style = style,
            ownerData = browser.showsOwnerData(this),
            back = { showBrowser() },
            updateSettings = { patch, complete ->
                browser.call("settings/set", patch, this, reply = complete)
            },
            clearHistory = { done ->
                call("history/clear") {
                    Toast.makeText(this, R.string.surf_history_cleared, Toast.LENGTH_SHORT).show()
                    done()
                }
            },
            clearCacheCookies = {
                call("data/clear") { Toast.makeText(this, R.string.surf_cache_cleared, Toast.LENGTH_SHORT).show() }
            },
        )
        settingsPage = page
        chrome.visibility = View.GONE
        root.addView(page, FrameLayout.LayoutParams(-1, -1))
        page.requestFocus()
        refreshSettings()
    }

    internal fun refreshSettings() {
        val page = settingsPage ?: return
        call("settings/read") { result ->
            if (settingsPage === page) {
                page.render(result)
                page.showApplied(browser.currentTarget(this)?.appliedUserAgent)
                page.updateHistoryCount(browser.historyFor(this).size)
            }
        }
    }

    internal fun showBrowser(): Boolean {
        val page = settingsPage ?: return false
        getSystemService(android.view.inputmethod.InputMethodManager::class.java).hideSoftInputFromWindow(page.windowToken, 0)
        settingsPage = null
        root.removeView(page)
        chrome.visibility = View.VISIBLE
        chrome.requestFocus()
        return true
    }

    private fun scripts(target: SurfTarget): Unit = call("scripts/list", JSONObject().put("targetId", target.id)) { result ->
        val list = result.getJSONArray("scripts").objects().map {
            SurfPanels.ScriptRow(
                identifier = it.getString("identifier"),
                origin = it.getString("origin"),
                source = it.getString("source"),
            )
        }
        panels.scriptsSheet(list) { identifier ->
            cdp(target, "Page.removeScriptToEvaluateOnNewDocument", null, JSONObject().put("identifier", identifier)) {
                scripts(target)
            }
        }
    }

    private fun cdp(target: SurfTarget, method: String, document: String?, params: JSONObject, success: (JSONObject) -> Unit) {
        val request = JSONObject().put("id", 1).put("method", method).put("params", params)
        val args = JSONObject().put("targetId", target.id).put("request", request)
        if (document != null) args.put("documentId", document)
        call("cdp/send", args) { response ->
            val error = response.optJSONObject("error")
            if (error != null) panels.codeOutputSheet(getText(R.string.surf_page_operation_failed), error.getString("message"))
            else success(response.getJSONObject("result"))
        }
    }

    private fun inspect(target: SurfTarget) {
        val document = target.documentId ?: return
        call("webapps/inspect", JSONObject().put("sessionId", target.sessionId).put("documentId", document)) { candidate ->
            val id = candidate.getString("candidateId")
            val kind = candidate.getString("kind")
            val title = if (kind == "pwa") R.string.surf_install_web_app else R.string.surf_add_shortcut
            val name = candidate.getString("name")
            val origin = candidate.getString("origin")
            val reasons = listOfNotNull(candidate.opt("manifestReason") as? String, candidate.opt("iconReason") as? String)
            val icon = candidate.opt("icon") as? String
            panels.installPreviewSheet(title, name, origin, kind, reasons, icon) {
                call("webapps/install", JSONObject().put("candidateId", id)) {
                    Toast.makeText(this, R.string.surf_added_to_home, Toast.LENGTH_SHORT).show()
                    loadWebAppsCache()
                }
            }
        }
    }

    private fun installedWebsites() = call("webapps/list") { result ->
        val apps = result.getJSONArray("webApps").objects().map {
            SurfPanels.WebAppRow(
                id = it.getString("webAppId"),
                kind = it.optString("kind", "shortcut"),
                name = it.getString("name"),
                origin = it.getString("origin"),
                iconBase64 = it.opt("icon") as? String,
            )
        }
        panels.webAppsSheet(
            apps = apps,
            onOpen = { webAppId -> call("webapps/open", JSONObject().put("webAppId", webAppId)) },
            onRemove = { webAppId ->
                call("webapps/remove", JSONObject().put("webAppId", webAppId)) {
                    loadWebAppsCache()
                }
            },
        )
    }

    private fun JSONArray.objects() = List(length()) { getJSONObject(it) }

    companion object {
        internal const val SHOW_SESSION = "org.taku.surf.SHOW_SESSION"
        internal const val LAUNCH_TOKEN = "launchToken"
        private const val READER_EXTRACT_JS = """
            (function() {
              try {
                var root = document.querySelector('article, main, [role="main"]') || document.body;
                if (!root) return null;
                var h1 = root.querySelector('h1') || document.querySelector('h1');
                var title = (h1 && h1.innerText ? h1.innerText.trim() : '') || (document.title || '').trim();
                var metaAuthor = document.querySelector('meta[name="author"]');
                var byline = metaAuthor ? (metaAuthor.content || '').trim() : '';
                var nodes = root.querySelectorAll('p, h2, h3, li, blockquote');
                var paragraphs = [];
                var seen = {};
                for (var i = 0; i < nodes.length && paragraphs.length < 120; i++) {
                  var el = nodes[i];
                  if (el.closest('nav, header, footer, aside, script, style')) continue;
                  var t = (el.innerText || '').replace(/\s+/g, ' ').trim();
                  if (t.length < 24 || seen[t]) continue;
                  seen[t] = 1;
                  paragraphs.push(t);
                }
                if (paragraphs.length === 0) return null;
                return JSON.stringify({ title: title, byline: byline, paragraphs: paragraphs });
              } catch (e) {
                return null;
              }
            })();
        """
    }
}

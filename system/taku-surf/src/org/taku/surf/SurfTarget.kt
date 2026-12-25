package org.taku.surf

import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.http.SslError
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject

internal class SurfTarget(
    val sessionId: String,
    val host: SurfActivity,
    val appliedUserAgent: String,
    val appliedDesktopMode: Boolean,
    initialTextZoom: Int,
    private val browser: SurfBrowser,
) {
    val id = newSurfId()
    val view = WebView(host)
    val page: SurfPage
    var documentId: String? = null
        private set
    var url: String? = null
        private set
    var status = "loading"
        private set
    var failure: String? = null
        private set
    var loadProgress = 0
        private set
    var lastUsed = 0L
    private var pendingGet: String? = null
    private var currentGet: String? = null
    private var loadingUrl: String? = null
    // The failure that was showing when the current load began. A stopped load returns to it.
    private var failedBefore: Pair<String?, String>? = null
    val displayUrl: String? get() = if (status == "loading" || status == "failed") loadingUrl ?: url else url
    private var alive = true
    private val accessibilityManager = host.getSystemService(AccessibilityManager::class.java)
    private val accessibilityStateListener = AccessibilityManager.AccessibilityStateChangeListener { enabled ->
        if (enabled && alive) flushWebViewAccessibility()
    }

    init {
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            safeBrowsingEnabled = true
            userAgentString = appliedUserAgent
            useWideViewPort = appliedDesktopMode
            loadWithOverviewMode = appliedDesktopMode
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            textZoom = initialTextZoom.coerceIn(75, 175)
        }
        // Before the first page: passkeys are served by Credential Manager, or hidden where they cannot be.
        browser.webAuthnConfigured(SurfWebAuthn.apply(view, host, host.displayId))
        page = SurfPage(view)
        view.webViewClient = Client()
        view.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView, title: String?) {
                if (alive && status == "ready") browser.pageUpdated(this@SurfTarget, title?.take(512))
            }

            override fun onReceivedIcon(view: WebView, icon: Bitmap?) {
                if (!alive || icon == null) return
                // An icon belongs to the document the WebView last committed. `url` still names the
                // page before it until the new one is visible, and `view.url` can name a page that
                // has only begun to load, so neither says whose icon this is.
                SurfFavicons.get(host).storeFromPage(view.copyBackForwardList().currentItem?.url, icon)
            }

            override fun onProgressChanged(view: WebView, newProgress: Int) {
                if (!alive) return
                loadProgress = newProgress.coerceIn(0, 100)
                browser.targetChanged(this@SurfTarget)
            }
        }
        accessibilityManager?.addAccessibilityStateChangeListener(accessibilityStateListener)
    }

    fun applyTextZoom(zoom: Int) {
        if (!alive) return
        view.settings.textZoom = zoom.coerceIn(75, 175)
    }

    fun stopLoading() {
        if (!alive) return
        view.stopLoading()
        if (status != "loading") return
        // A stopped load leaves the last committed document on screen: the page from before, or
        // the new one if it had already committed. Report that one, not the address it was
        // heading to, so the address bar and the page tools describe what is shown.
        val shown = view.copyBackForwardList().currentItem?.url
        val committed = httpSurfUrl(shown)
        val earlier = failedBefore
        loadProgress = 100
        when {
            earlier != null && sameRequest(earlier.first, committed ?: shown) -> fail(earlier.first, earlier.second)
            committed == null && shown != null && shown != "about:blank" -> fail(shown, "The page could not be opened")
            else -> settle(committed)
        }
    }

    fun capturePreview(): Bitmap? {
        if (!alive || url == null || view.width <= 0 || view.height <= 0) return null
        return runCatching {
            val targetWidth = 540
            val scale = targetWidth.toFloat() / view.width.toFloat()
            val targetHeight = (view.height * scale).toInt().coerceIn(320, 720)
            val bitmap = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawColor(android.graphics.Color.WHITE)
            canvas.scale(scale, scale)
            canvas.translate(-view.scrollX.toFloat(), -view.scrollY.toFloat())
            view.draw(canvas)
            bitmap
        }.getOrNull()
    }

    private fun flushWebViewAccessibility() {
        view.post {
            if (!alive) return@post
            if (accessibilityManager?.isEnabled == true) {
                view.accessibilityNodeProvider?.createAccessibilityNodeInfo(android.view.View.NO_ID)
            }
            view.postInvalidateOnAnimation()
            view.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        }
    }

    fun load(url: String?) {
        if (fragmentOnly(url)) {
            view.loadUrl(checkNotNull(url))
            return
        }
        begin(url)
        pendingGet = url
        view.loadUrl(url ?: "about:blank")
    }

    /**
     * Restores a hibernated WebView back/forward navigation stack from [tabCache] when available,
     * falling back cleanly to loading [fallbackUrl].
     */
    fun restoreOrLoad(tabCache: SurfTabCache, snapshot: String?, fallbackUrl: String?) {
        val restored = if (fallbackUrl != null) tabCache.restoreWebViewState(sessionId, snapshot, view) else null
        if (restored == null) {
            tabCache.dropSnapshot(sessionId)
            load(fallbackUrl)
            return
        }
        val history = view.copyBackForwardList()
        val restoredUrl = httpSurfUrl(history.currentItem?.url) ?: fallbackUrl
        begin(restoredUrl)
        // Only an entry the snapshot recorded as the confirmed GET may become the recovery address again.
        pendingGet = surfRestoredPendingGet(restoredUrl, history.currentIndex, restored.confirmedGet)
    }

    /** The confirmed GET shown now, with its history index, for a hibernation snapshot. */
    fun confirmedGet(): SurfConfirmedGet? {
        val get = currentGet?.takeIf { status == "ready" && it == url } ?: return null
        return SurfConfirmedGet(get, view.copyBackForwardList().currentIndex)
    }

    fun go(offset: Int) {
        val history = view.copyBackForwardList()
        val index = history.currentIndex + offset
        if (index !in 0 until history.size) surfFail("NO_HISTORY", "No history entry")
        val next = httpSurfUrl(history.getItemAtIndex(index).url)
        if (!fragmentOnly(next)) begin(next)
        view.goBackOrForward(offset)
    }

    fun reload() {
        val knownGet = currentGet
        begin(url)
        pendingGet = knownGet
        view.reload()
    }

    fun history(): JSONObject {
        val history = view.copyBackForwardList()
        val entries = JSONArray()
        for (index in 0 until history.size) {
            val item = history.getItemAtIndex(index)
            entries.put(JSONObject().put("id", index).putNullable("url", item.url)
                .putNullable("userTypedURL", item.originalUrl).putNullable("title", item.title)
                .put("transitionType", "other"))
        }
        return JSONObject().put("currentIndex", history.currentIndex).put("entries", entries)
    }

    fun destroy(rendererGone: Boolean = false) {
        alive = false
        accessibilityManager?.removeAccessibilityStateChangeListener(accessibilityStateListener)
        page.destroy()
        host.detach(this, pause = !rendererGone)
        if (!rendererGone) view.stopLoading()
        view.destroy()
    }

    private fun fragmentOnly(next: String?): Boolean = status == "ready" && next != null && url != next &&
        url?.substringBefore('#') == next.substringBefore('#')

    private fun begin(requested: String? = null) {
        if (status == "failed") failedBefore = failure?.let { loadingUrl to it }
        else if (status == "ready") failedBefore = null
        documentId = null
        status = "loading"
        failure = null
        loadProgress = 10
        currentGet = null
        pendingGet = null
        loadingUrl = requested
        page.onPageStarted()
        browser.targetChanged(this)
    }

    private fun settle(committed: String?) {
        val document = newSurfId()
        url = committed
        documentId = document
        status = "ready"
        failedBefore = null
        currentGet = surfConfirmedGet(pendingGet, committed)
        loadingUrl = null
        pendingGet = null
        if (committed != null) {
            page.onPageCommitVisible(committed, document)
            browser.checkAppScope(this, committed)
        }
        browser.pageUpdated(this, view.title?.take(512), currentGet)
        flushWebViewAccessibility()
    }

    private fun sameRequest(first: String?, second: String?): Boolean = first != null && second != null &&
        first.substringBefore('#') == second.substringBefore('#')

    private fun fail(requested: String?, message: String) {
        if (status == "failed" && sameRequest(loadingUrl, requested)) return
        loadingUrl = requested
        documentId = null
        status = "failed"
        failure = message
        loadProgress = 0
        pendingGet = null
        currentGet = null
        page.onPageStarted()
        browser.targetChanged(this)
    }

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (!alive) return true
            val url = httpSurfUrl(request.url.toString())
            if (url == null) {
                // Not a web page. A sign-in's return link goes back to Taku; anything else is ignored.
                // displayUrl is where the link came from: the redirect before it while a load is under way, else the page shown.
                if (request.isForMainFrame) browser.returnToTaku(request.url.toString(), displayUrl)
                return true
            }
            if (request.isForMainFrame) {
                browser.checkAppScope(this@SurfTarget, url)
                if (!fragmentOnly(url)) {
                    begin(url)
                    if (request.method == "GET") pendingGet = url
                }
            }
            return false
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            if (!alive) return
            val started = httpSurfUrl(url) ?: url
            // Chromium may emit a synthetic start for the error page after reporting the failure.
            if (status == "failed" && sameRequest(loadingUrl, started)) return
            if (status != "loading") begin(started)
            loadingUrl = started
            if (pendingGet != started) pendingGet = null
            httpSurfUrl(url)?.let { browser.checkAppScope(this@SurfTarget, it) }
            browser.targetChanged(this@SurfTarget)
        }

        override fun onPageCommitVisible(view: WebView, url: String?) {
            if (!alive || status != "loading") return
            val committed = httpSurfUrl(url)
            if (loadingUrl != (committed ?: url)) return
            if (committed == null && url != "about:blank") {
                fail(url, "The page could not be opened")
                return
            }
            settle(committed)
        }

        override fun onPageFinished(view: WebView, url: String?) {
            if (!alive) return
            loadProgress = 100
            browser.targetChanged(this@SurfTarget)
            flushWebViewAccessibility()
            view.postDelayed({
                if (alive) {
                    flushWebViewAccessibility()
                    browser.capturePreview(this@SurfTarget)
                }
            }, 200L)
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            val changed = httpSurfUrl(url)
            if (!alive || status != "ready" || changed == null || changed == this@SurfTarget.url) return
            val confirmed = currentGet?.let { fragmentOnly(changed) }
            this@SurfTarget.url = changed
            browser.checkAppScope(this@SurfTarget, changed)
            if (confirmed == true) {
                currentGet = changed
                browser.pageUpdated(this@SurfTarget, null, changed)
            } else {
                currentGet = null
                browser.targetChanged(this@SurfTarget)
            }
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!alive || !request.isForMainFrame) return
            val url = request.url.toString().let { httpSurfUrl(it) ?: it }
            val message = if (error.errorCode == ERROR_FAILED_SSL_HANDSHAKE) "Secure connection refused: TLS handshake failed"
                else "Page load failed (${error.errorCode})"
            fail(url, message)
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (!alive || !request.isForMainFrame) return
            val url = request.url.toString().let { httpSurfUrl(it) ?: it }
            fail(url, "The server returned HTTP ${response.statusCode}")
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            handler.cancel()
            val url = httpSurfUrl(error.url)
            if (alive && status == "loading" && sameRequest(loadingUrl, url)) {
                fail(url, certificateError(error))
            }
        }

        private fun certificateError(error: SslError): String {
            val reason = when (error.primaryError) {
                SslError.SSL_EXPIRED -> "the certificate has expired"
                SslError.SSL_IDMISMATCH -> "the certificate does not match the site"
                SslError.SSL_UNTRUSTED -> "the certificate is not trusted"
                SslError.SSL_NOTYETVALID -> "the certificate is not yet valid"
                SslError.SSL_DATE_INVALID -> "the certificate dates are invalid"
                else -> "the certificate is invalid"
            }
            return "Secure connection refused: $reason"
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (alive) browser.rendererGone(this@SurfTarget)
            return true
        }
    }

}

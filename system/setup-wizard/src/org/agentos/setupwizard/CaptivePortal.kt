// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import org.agentos.design.TakuBottomSheet
import org.agentos.design.TakuText
import org.agentos.design.TakuTheme

/**
 * "Sign in to network": the portal page in a Taku sheet, the way AOSP CaptivePortalLogin shows
 * it, without leaving setup. The wizard is platform-signed but has its own app UID, so WebView
 * runs here (it refuses only root, system, phone, NFC and Bluetooth UIDs).
 *
 * While the sheet is open the process is bound to the portal network (its private-DNS-bypassing
 * copy), so the page, and nothing else, goes over it; the previous binding returns on close. The
 * session starts and ends with no cookies, storage or cache, so nothing outlives the sign-in.
 * SSL errors are never bypassed, downloads and non-web links are refused, and the sheet closes
 * when the network validates. Anything unavailable ends in "Continue offline", never a system screen.
 */
internal fun WizardUi.signInToNetwork(network: Network, ssid: String, offline: () -> Unit, done: () -> Unit) {
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return portalUnavailable(offline)
    val users = context.getSystemService(UserManager::class.java)
    val resolver = context.contentResolver
    wifiReads.execute {
        val block = portalBlock(
            userUnlocked = runCatching { users?.isUserUnlocked == true }.getOrDefault(false),
            webViewInstalled = runCatching { WebView.getCurrentWebViewPackage() != null }.getOrDefault(false),
            networkPresent = runCatching { cm.getNetworkCapabilities(network) != null }.getOrDefault(false),
        )
        val url = portalUrl(runCatching { Settings.Global.getString(resolver, "captive_portal_http_url") }.getOrNull())
        activity.runOnUiThread {
            if (!active) return@runOnUiThread
            if (block != null) portalUnavailable(offline) else openPortal(cm, network, ssid, url, offline, done)
        }
    }
}

private fun WizardUi.portalUnavailable(offline: () -> Unit) = wifiNotice(text(R.string.network_portal_unavailable),
    text(R.string.network_portal_unavailable_hint), text(R.string.network_offline), offline)

private fun clearWebSession() {
    runCatching {
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebStorage.getInstance().deleteAllData()
    }
}

@SuppressLint("SetJavaScriptEnabled") // Portals need scripts; the page sees only this network.
private fun WizardUi.openPortal(cm: ConnectivityManager, network: Network, ssid: String, url: String,
                                offline: () -> Unit, done: () -> Unit) {
    // Like CaptivePortalLogin: resolve names on the portal's own DNS even with private DNS on.
    val target = runCatching {
        Network::class.java.getMethod("getPrivateDnsBypassingCopy").invoke(network) as Network
    }.getOrDefault(network)
    val previous = cm.boundNetworkForProcess
    if (!runCatching { cm.bindProcessToNetwork(target) }.getOrDefault(false)) return portalUnavailable(offline)
    val web = try {
        WebView(dialogContext)
    } catch (_: RuntimeException) { // No provider, or it refused this process.
        cm.bindProcessToNetwork(previous)
        return portalUnavailable(offline)
    }
    clearWebSession()
    web.clearCache(true)
    CookieManager.getInstance().setAcceptCookie(true)
    CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
    web.settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        useWideViewPort = true
        loadWithOverviewMode = true
        setSupportZoom(true)
        builtInZoomControls = true
        displayZoomControls = false
        allowFileAccess = false
        allowContentAccess = false
        setGeolocationEnabled(false)
        setSupportMultipleWindows(false)
        javaScriptCanOpenWindowsAutomatically = false
    }
    // Portal forms often ask for card or room details: keep them out of autofill and capture.
    web.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
    web.importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS

    val sheet = TakuBottomSheet(dialogContext, flatSelection = true)
    sheet.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    val status = TextView(dialogContext).apply {
        TakuTheme.text(this, TakuText.BODY_14, colors.labelsSecondary)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = View.GONE
    }
    fun say(message: Int) {
        status.text = text(message)
        status.visibility = View.VISIBLE
    }
    val content = LinearLayout(dialogContext).apply {
        orientation = LinearLayout.VERTICAL
        addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
        addView(web, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
    }

    val handler = Handler(Looper.getMainLooper())
    var lastCheck: Long? = null
    var finished = false
    fun reevaluate() {
        val now = SystemClock.elapsedRealtime()
        if (!shouldReevaluate(now, lastCheck)) return
        lastCheck = now
        // The service compares this with its own result and probes again when they differ.
        wifiReads.execute { runCatching { cm.reportNetworkConnectivity(network, true) } }
    }
    fun finish(lost: Boolean) {
        if (finished) return
        finished = true
        if (lost && active) message(text(R.string.network_portal_lost))
        if (sheet.isShowing) sheet.dismiss()
    }
    val tick = object : Runnable {
        override fun run() {
            reevaluate()
            handler.postDelayed(this, PORTAL_REEVALUATE_MS)
        }
    }
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(changed: Network, caps: NetworkCapabilities) {
            if (changed == network && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) finish(false)
        }
        override fun onLost(lost: Network) {
            if (lost == network) finish(true)
        }
    }
    val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
    val watching = runCatching { cm.registerNetworkCallback(request, callback, handler) }.isSuccess

    val mainFrames = mutableSetOf<String>()
    web.webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val target = request.url.toString()
            if (portalPage(target)) {
                if (request.isForMainFrame) mainFrames += target
                return false
            }
            say(R.string.network_portal_link_blocked)
            return true
        }
        override fun onPageStarted(view: WebView, page: String?, favicon: Bitmap?) {
            page?.let { mainFrames += it }
        }
        override fun onPageFinished(view: WebView, page: String?) = reevaluate()
        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            // Never proceed past a certificate error. Subresource errors are cancelled quietly.
            handler.cancel()
            if (error.url in mainFrames) say(R.string.network_portal_insecure)
        }
        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
            finish(false)
            return true // The sheet destroys this WebView; the wizard keeps running.
        }
    }
    web.webChromeClient = object : WebChromeClient() {
        override fun onPermissionRequest(request: PermissionRequest) = request.deny()
        override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback) =
            callback.invoke(origin, false, false)
        override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<android.net.Uri>>,
                                       params: WebChromeClient.FileChooserParams) = false
    }
    web.setDownloadListener { _, _, _, _, _ -> say(R.string.network_portal_download_blocked) }

    // Closing by any path (Close, back, validation, loss, leaving the page) ends the session.
    sheet.onClosed {
        handler.post {
            finished = true
            handler.removeCallbacksAndMessages(null)
            if (watching) runCatching { cm.unregisterNetworkCallback(callback) }
            web.stopLoading()
            web.webViewClient = WebViewClient()
            web.webChromeClient = null
            web.setDownloadListener(null)
            (web.parent as? ViewGroup)?.removeView(web)
            web.destroy()
            clearWebSession()
            runCatching { cm.bindProcessToNetwork(previous) }
            done()
        }
    }
    sheet.setContent(text(R.string.network_sign_in_title, ssid), content, text(R.string.setup_close))
    (web.layoutParams as LinearLayout.LayoutParams).height =
        (context.resources.displayMetrics.heightPixels * .62f).toInt()
    dialog(sheet)
    web.loadUrl(url)
    handler.postDelayed(tick, PORTAL_REEVALUATE_MS)
}

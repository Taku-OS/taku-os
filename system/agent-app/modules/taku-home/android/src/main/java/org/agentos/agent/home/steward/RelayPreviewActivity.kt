package org.agentos.agent.home.steward

import android.app.Activity
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.ServiceWorkerController
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.UUID
import java.util.concurrent.Executors

/** The Preview process can redeem one handle over same-UID Binder. */
class RelayPreviewProvider : ContentProvider() {
  override fun onCreate() = true
  override fun getType(uri: Uri): String? = null
  override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, sort: String?): Cursor? = null
  override fun insert(uri: Uri, values: ContentValues?): Uri? = null
  override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int = 0
  override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?): Int = 0

  override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
    if (method != "redeem" || android.os.Binder.getCallingUid() != android.os.Process.myUid()) return null
    val p = synchronized(pending) { pending.remove(arg) } ?: return null
    val context = context ?: return null
    val account = runCatching { StewardBridge.get(context).relay.account() }.getOrNull()
    if (p.until <= SystemClock.elapsedRealtime() || account != p.route.account) return null
    val bindings = runCatching { StewardComputers.relay(context) }.getOrNull() ?: return null
    if (bindings.none { it.scope == p.route.account.scope && it.machineId == p.route.machineId }) return null
    return Bundle().apply {
      putString("url", p.url)
      putString("origin", p.route.origin.toString())
      putString("machineId", p.route.machineId)
      putString("accountGeneration", p.route.account.generation)
    }
  }

  companion object {
    internal val uri: Uri by lazy { Uri.parse("content://org.agentos.agent.relay-preview") }
    private data class Pending(val route: RelaySessionStore.Route, val url: String, val until: Long)
    private val pending = LinkedHashMap<String, Pending>()

    internal fun launch(context: Context, machineId: String, next: String) {
      val bridge = StewardBridge.get(context)
      val route = bridge.preview(machineId)
      if (!previewPath(next)) throw StewardBridge.BridgeException("INVALID_PREVIEW_PATH")
      bridge.relay.verifyPreviewPolicy(route, next)
      val ticket = bridge.relay.cookieTicket(route)
      val url = route.origin.newBuilder().encodedPath("/_taku/session/attach")
        .addQueryParameter("ticket", ticket.value).addQueryParameter("next", next).build()
      val key = stagePending(route, url.toString(), ticket.expiresAt)
      context.startActivity(Intent(context, RelayPreviewActivity::class.java)
        .putExtra("handle", key).putExtra("machineId", machineId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    internal fun stagePending(route: RelaySessionStore.Route, url: String, until: Long): String {
      val key = UUID.randomUUID().toString()
      synchronized(pending) {
        pending.values.removeAll { it.until <= SystemClock.elapsedRealtime() }
        while (pending.size >= 4) pending.remove(pending.keys.first())
        pending[key] = Pending(route, url, until)
      }
      return key
    }

    internal fun clear(context: Context, machineId: String? = null) {
      synchronized(pending) { pending.values.removeAll { machineId == null || it.route.machineId == machineId } }
      context.contentResolver.notifyChange(machineId?.let { uri.buildUpon().appendPath(it).build() } ?: uri, null)
    }

    internal fun previewPath(path: String): Boolean {
      if (path.length > 2048 || path.any { it.isISOControl() || it == '\\' } || !path.startsWith("/") || path.startsWith("//")) return false
      val decoded = runCatching { java.net.URI(path).path }.getOrNull() ?: return false
      if (decoded.startsWith("//") || decoded.any { it == '\\' || it.isISOControl() }) return false
      val resolved = "https://preview.invalid".toHttpUrlOrNull()?.resolve(path) ?: return false
      return resolved.scheme == "https" && resolved.host == "preview.invalid" && !RelayPreviewActivity.isReservedRelayPath(resolved)
    }
  }
}

class RelayPreviewActivity : Activity() {
  private val worker = Executors.newSingleThreadExecutor { Thread(it, "relay-preview-attach") }
  private var view: WebView? = null
  private var machineId: String? = null
  private var accountGeneration: String? = null
  private val accountStateUri = Settings.Global.getUriFor(RelaySessionStore.ACCOUNT_SETTING)
  private val revocation = object : ContentObserver(Handler(Looper.getMainLooper())) {
    override fun onChange(selfChange: Boolean, uri: Uri?) {
      if (uri == accountStateUri) {
        val generation = accountGeneration
        if (generation != null && RelaySessionStore.publishedGeneration(this@RelayPreviewActivity) != generation) closePreview()
      } else if (uri == RelayPreviewProvider.uri || uri?.lastPathSegment == machineId || machineId == null) closePreview()
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    if (Build.VERSION.SDK_INT < 28 || savedInstanceState != null) { finish(); return }
    val handle = intent.getStringExtra("handle") ?: run { finish(); return }
    intent.removeExtra("handle")
    machineId = intent.getStringExtra("machineId")
    if (!suffixReady) {
      WebView.setDataDirectorySuffix("steward-relay-preview")
      suffixReady = true
    }
    // Preview content never installs a persistent service worker in this data directory.
    ServiceWorkerController.getInstance().serviceWorkerWebSettings.apply {
      allowContentAccess = false
      allowFileAccess = false
      blockNetworkLoads = true
    }
    contentResolver.registerContentObserver(RelayPreviewProvider.uri, true, revocation)
    contentResolver.registerContentObserver(accountStateUri, false, revocation)
    worker.execute {
      val lease = runCatching { contentResolver.call(RelayPreviewProvider.uri, "redeem", handle, null) }.getOrNull()
      runOnUiThread {
        if (isFinishing || isDestroyed) return@runOnUiThread
        if (lease == null) { finish(); return@runOnUiThread }
        val redeemedMachine = lease.getString("machineId") ?: run { finish(); return@runOnUiThread }
        if (machineId != null && machineId != redeemedMachine) { finish(); return@runOnUiThread }
        machineId = redeemedMachine
        accountGeneration = lease.getString("accountGeneration")
        if (accountGeneration == null || RelaySessionStore.publishedGeneration(this@RelayPreviewActivity) != accountGeneration) { finish(); return@runOnUiThread }
        val attach = lease.getString("url") ?: run { finish(); return@runOnUiThread }
        val origin = lease.getString("origin")?.toHttpUrlOrNull() ?: run { finish(); return@runOnUiThread }
        CookieManager.getInstance().removeAllCookies {
          if (!isFinishing && !isDestroyed) open(origin, attach)
        }
      }
    }
  }

  @Suppress("SetJavaScriptEnabled")
  private fun open(origin: HttpUrl, attach: String) {
    fun allowed(raw: String, initial: Boolean = false): Boolean = allowedUrl(origin, attach, raw, initial)
    view = WebView(this).apply {
      CookieManager.getInstance().setAcceptCookie(true)
      CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
      settings.apply {
        javaScriptEnabled = true
        allowFileAccess = false
        allowContentAccess = false
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        javaScriptCanOpenWindowsAutomatically = false
        setSupportMultipleWindows(false)
        cacheMode = WebSettings.LOAD_NO_CACHE
      }
      webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
          !allowed(request.url.toString())

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
          if (allowed(request.url.toString(), true)) null
          else WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
          if (!allowed(url, true)) closePreview()
        }

        override fun onPageFinished(view: WebView, url: String) {
          if (allowed(url)) view.clearHistory()
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
          closePreview()
          return true
        }
      }
      setContentView(this)
      loadUrl(attach)
    }
  }

  private fun closePreview() { closeView(); finish() }
  private fun closeView() {
    view?.let {
      it.stopLoading()
      it.clearHistory()
      it.clearCache(true)
      (it.parent as? android.view.ViewGroup)?.removeView(it)
      it.destroy()
    }
    view = null
  }
  override fun onDestroy() {
    if (Build.VERSION.SDK_INT >= 28 && suffixReady) {
      contentResolver.unregisterContentObserver(revocation)
      closeView()
      CookieManager.getInstance().removeAllCookies { CookieManager.getInstance().flush() }
      android.webkit.WebStorage.getInstance().deleteAllData()
    }
    worker.shutdownNow()
    super.onDestroy()
  }

  companion object {
    private var suffixReady = false

    internal fun isReservedRelayPath(url: HttpUrl): Boolean =
      url.encodedPath.startsWith("/_taku", ignoreCase = true) ||
        url.pathSegments.firstOrNull { it.isNotEmpty() }?.equals("_taku", ignoreCase = true) == true

    internal fun allowedUrl(origin: HttpUrl, attach: String, raw: String, initial: Boolean = false): Boolean {
      val url = raw.toHttpUrlOrNull() ?: return false
      if (url.scheme != origin.scheme || url.host != origin.host || url.port != origin.port ||
        url.username.isNotEmpty() || url.password.isNotEmpty()) return false
      return (initial && raw == attach) || !isReservedRelayPath(url)
    }
  }
}

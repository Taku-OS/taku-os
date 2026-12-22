package org.agentos.agent.bridge

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * Hosts the on-device Magpie console (`http://127.0.0.1:3430`). The console URL carries Magpie's
 * admin key, so it never goes to a browser: this activity is not exported, only the system Taku
 * Assistant starts it (explicit intent, [EXTRA_URL]), and navigation stays on the console. Links
 * elsewhere open in the browser without the key. Android refuses WebView in the assistant's system
 * UID, which is why the console lives here.
 *
 * It opens from Settings › Account › Model providers, so it has the Settings title row: a round Back
 * control that returns to Settings and the page title, in the app's appearance ([ChatAppearance]).
 * The system Back still steps back through the console's own pages first.
 */
class MagpieConsoleActivity : Activity() {
  private var web: WebView? = null

  @SuppressLint("SetJavaScriptEnabled")
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val url = intent.getStringExtra(EXTRA_URL)?.let(Uri::parse)
    if (url == null || !isConsole(url)) {
      finish()
      return
    }
    val view = WebView(this)
    view.settings.javaScriptEnabled = true
    view.settings.domStorageEnabled = true
    view.settings.allowFileAccess = false
    view.settings.allowContentAccess = false
    view.settings.setSupportMultipleWindows(false)
    view.webViewClient = object : WebViewClient() {
      override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val target = request.url
        if (isConsole(target)) return false
        if (target.scheme == "https" || target.scheme == "http") {
          try {
            startActivity(Intent(Intent.ACTION_VIEW, target).addCategory(Intent.CATEGORY_BROWSABLE))
          } catch (_: Exception) {
            // No browser: stay on the console.
          }
        }
        return true
      }
    }
    setContentView(frame(view))
    web = view
    view.loadUrl(url.toString())
  }

  @Deprecated("Activity back handling for API levels without OnBackInvokedCallback")
  override fun onBackPressed() {
    val view = web
    if (view != null && view.canGoBack()) view.goBack() else super.onBackPressed()
  }

  override fun onDestroy() {
    web?.apply {
      clearHistory()
      clearCache(true)
      destroy()
    }
    web = null
    // The console's session cookie is derived from the admin key; don't keep it after closing.
    if (isFinishing) CookieManager.getInstance().removeAllCookies(null)
    super.onDestroy()
  }

  /** The Settings title row over the console, below the status bar, in the app's appearance. */
  private fun frame(console: WebView): View {
    val dark = ChatAppearance.read(this) == ChatAppearance.DARK
    // Design-system tokens: backgrounds.primary, labels.primary, fills.controlBackground.
    val background = if (dark) Color.parseColor("#1B1B1B") else Color.WHITE
    val label = if (dark) Color.argb(235, 255, 255, 255) else Color.argb(235, 0, 0, 0)
    val control = if (dark) Color.argb(20, 255, 255, 255) else Color.argb(20, 0, 0, 0)
    val title = if (Locale.getDefault().language == "zh") "模型供应商" else "Model providers"
    val bar = FrameLayout(this).apply {
      minimumHeight = dp(72f)
      setPadding(dp(12f), dp(12f), dp(12f), dp(12f))
    }
    bar.addView(BackControl(this, label, control).apply {
      contentDescription = if (Locale.getDefault().language == "zh") "返回" else "Back"
      setOnClickListener { finish() }
    }, FrameLayout.LayoutParams(dp(48f), dp(48f), Gravity.START or Gravity.CENTER_VERTICAL))
    bar.addView(TextView(this).apply {
      text = title
      setTextColor(label)
      textSize = 18f
      typeface = Typeface.create(Typeface.DEFAULT, 500, false)
      gravity = Gravity.CENTER
      maxLines = 1
      isSingleLine = true
      isAccessibilityHeading = true
    }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
      marginStart = dp(60f)
      marginEnd = dp(60f)
    })
    val root = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setBackgroundColor(background)
      addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
      addView(console, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }
    // Edge to edge: the title row sits below the status bar, the console above the navigation bar and keyboard.
    root.setOnApplyWindowInsetsListener { target, insets ->
      val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
      target.setPadding(bars.left, bars.top, bars.right, bars.bottom)
      WindowInsets.CONSUMED
    }
    window.insetsController?.setSystemBarsAppearance(
      if (dark) 0 else WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
      WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
    )
    return root
  }

  private fun dp(value: Float): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

  /** Settings' Back: a 40 dp disc on the control fill with a left chevron, in a 48 dp touch target. */
  private class BackControl(context: Context, private val ink: Int, private val fill: Int) : View(context) {
    private val disc = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = ink
      style = Paint.Style.STROKE
      strokeCap = Paint.Cap.ROUND
      strokeJoin = Paint.Join.ROUND
      strokeWidth = 2f * context.resources.displayMetrics.density
    }
    private val chevron = Path()

    init {
      isClickable = true
      isFocusable = true
    }

    override fun onDraw(canvas: Canvas) {
      val unit = resources.displayMetrics.density
      val cx = width / 2f
      val cy = height / 2f
      canvas.drawCircle(cx, cy, 20f * unit, disc)
      chevron.reset()
      chevron.moveTo(cx + 3f * unit, cy - 6f * unit)
      chevron.lineTo(cx - 3f * unit, cy)
      chevron.lineTo(cx + 3f * unit, cy + 6f * unit)
      canvas.drawPath(chevron, stroke)
    }

    override fun drawableStateChanged() {
      super.drawableStateChanged()
      alpha = if (isPressed) 0.72f else 1f
    }
  }

  companion object {
    const val EXTRA_URL = "org.agentos.agent.extra.MAGPIE_CONSOLE_URL"

    fun isConsole(uri: Uri): Boolean = uri.scheme == "http" && uri.encodedAuthority == "127.0.0.1:3430"
  }
}

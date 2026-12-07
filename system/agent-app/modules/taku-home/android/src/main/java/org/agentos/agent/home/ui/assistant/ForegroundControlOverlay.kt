package org.agentos.agent.home.ui.assistant

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.net.Uri
import org.json.JSONObject

/** A separate touchable window; the glow remains entirely non-touchable. */
internal class ForegroundControlOverlay private constructor(private val context: Context) {
  private val windows = context.getSystemService(WindowManager::class.java)
  private val main = Handler(Looper.getMainLooper())
  private val glow = WorkingGlowOverlay.get(context)
  private var button: Button? = null
  private var owner = ""
  private var deadline = 0L
  private val expire = Runnable {
    if (button != null && SystemClock.uptimeMillis() >= deadline) stop("Control connection lost")
  }

  fun update(input: JSONObject): JSONObject {
    check(Looper.myLooper() == Looper.getMainLooper())
    val requested = input.getString("owner")
    if (input.getBoolean("active")) {
      if (input.optBoolean("begin")) {
        if (button != null && owner != requested) error("FOREGROUND_BUSY")
        owner = requested
        attach()
      }
      if (button != null && owner == requested) {
        deadline = SystemClock.uptimeMillis() + 1500
        main.removeCallbacks(expire)
        main.postDelayed(expire, 1500)
      }
    } else if (owner == requested) detach()
    return JSONObject().put("visible", button != null && owner == requested)
      .put("uid", Process.myUid())
  }

  private fun attach() {
    if (button != null) return
    val density = context.resources.displayMetrics.density
    val control = Button(context).apply {
      text = if (resources.configuration.locales[0].language == "zh") "Take Over · 接管" else "Take Over"
      contentDescription = text
      setTextColor(Color.WHITE)
      setBackgroundColor(Color.rgb(26, 32, 42))
      setPadding((20 * density).toInt(), (8 * density).toInt(), (20 * density).toInt(), (8 * density).toInt())
      setOnClickListener { stop("User took over") }
    }
    val layout = WindowManager.LayoutParams(
      WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
      WindowManager.LayoutParams.TYPE_SYSTEM_DIALOG,
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
      PixelFormat.TRANSLUCENT,
    ).apply {
      title = "TakuTakeOver"
      gravity = Gravity.TOP or Gravity.END
      x = (16 * density).toInt()
      y = (48 * density).toInt()
    }
    windows.addView(control, layout)
    button = control
    glow.requestForeground(this, true)
    if (!glow.available) { detach(); error("FOREGROUND_GLOW_UNAVAILABLE") }
  }

  private fun detach() {
    main.removeCallbacks(expire)
    button?.let { windows.removeViewImmediate(it) }
    button = null
    glow.release(this)
  }

  private fun stop(reason: String) {
    // Remove the controls first. Heartbeats cannot reattach; only a new explicit start can.
    detach()
    Thread({
      runCatching {
        context.contentResolver.call(Uri.parse("content://org.agentos.assistant.open-access"),
          "foreground/stop", JSONObject().put("reason", reason).toString(), null)
      }
    }, "foreground-takeover").start()
  }

  companion object {
    private var instance: ForegroundControlOverlay? = null
    fun get(context: Context): ForegroundControlOverlay = instance
      ?: ForegroundControlOverlay(context.applicationContext).also { instance = it }
  }
}

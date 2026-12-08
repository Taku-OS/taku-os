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
  // Why the current owner's controls went away; reported back on its next heartbeat.
  private var ended = ""
  private val expire = Runnable {
    if (button != null && SystemClock.uptimeMillis() >= deadline) stop(HEARTBEAT_LOST)
  }

  fun update(input: JSONObject): JSONObject {
    check(Looper.myLooper() == Looper.getMainLooper())
    val requested = input.getString("owner")
    if (input.getBoolean("active")) {
      if (input.optBoolean("begin")) {
        if (button != null && owner != requested) error("FOREGROUND_BUSY")
        owner = requested
        ended = ""
        attach()
      }
      if (button != null && owner == requested) {
        deadline = SystemClock.uptimeMillis() + HEARTBEAT_TIMEOUT_MS
        main.removeCallbacks(expire)
        main.postDelayed(expire, HEARTBEAT_TIMEOUT_MS)
      }
    } else if (owner == requested) {
      // The broker removed its own controls; a late heartbeat must not read this as Take Over.
      if (button != null) ended = OVERLAY_HIDDEN
      detach()
    }
    val visible = button != null && owner == requested
    return JSONObject().put("visible", visible)
      .put("uid", Process.myUid())
      .apply { if (!visible && owner == requested && ended.isNotEmpty()) put("ended", ended) }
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
      setOnClickListener { stop(USER_TAKEOVER) }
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
    // The broker revokes the agent turn for USER_TAKEOVER only; HEARTBEAT_LOST lets it start again.
    ended = reason
    detach()
    Thread({
      runCatching {
        context.contentResolver.call(Uri.parse("content://org.agentos.assistant.open-access"),
          "foreground/stop", JSONObject().put("reason", reason).toString(), null)
      }
    }, "foreground-takeover").start()
  }

  companion object {
    // Each broker heartbeat forks `content call` (~1.2 s on Pixel 9). Keep several rounds of
    // margin; ForegroundHeartbeat.OVERLAY_TIMEOUT_MS must stay equal (host-tested).
    const val HEARTBEAT_TIMEOUT_MS = 6_000L
    const val HEARTBEAT_LOST = "HEARTBEAT_LOST"
    const val USER_TAKEOVER = "USER_TAKEOVER"
    const val OVERLAY_HIDDEN = "OVERLAY_HIDDEN"
    private var instance: ForegroundControlOverlay? = null
    fun get(context: Context): ForegroundControlOverlay = instance
      ?: ForegroundControlOverlay(context.applicationContext).also { instance = it }
  }
}

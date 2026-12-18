package org.agentos.live.handoff

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import org.agentos.live.service.SessionNotice

/** The idle location of the global pointer. The actual touch location is drawn by SkydiveInkOverlay. */
internal class HostIndicator(private val app: Context) {
    private val density = app.resources.displayMetrics.density
    private var badge: Badge? = null
    private var last = ""

    /** [relaying]: this phone's microphone is being forwarded, so "not listening" would be untrue. */
    fun render(state: HandoffState?, relaying: Boolean = false) {
        if (state == null || !state.connected) return close()
        val label = when {
            state.error == "uncertain" -> "○  控制权待确认"
            !state.meshReady -> "○  正在连接设备"
            state.role == "host" -> "✦  ${state.localName().take(28)} · 本机操作中"
            state.role == "transferring" -> "→  正在交接"
            state.role == "standby" -> "○  ${state.ownerName().take(22).ifBlank { "其他设备" }} 操作中${if (relaying) " · 转发麦克风" else " · 本机不收音"}"
            else -> return close()
        }
        if (last == label) return
        val view = badge ?: attach() ?: return
        last = label
        view.text = label
        view.setTextColor(if (state.role == "host") Color.WHITE else Color.LTGRAY)
        view.animate().cancel()
        view.translationY = -20f * density
        view.alpha = 0f
        view.animate().translationY(0f).alpha(1f).setDuration(260).start()
    }

    private fun attach(): Badge? {
        val view = Badge(app, density)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            SessionNotice.WINDOW_TYPE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (8 * density).toInt()
            title = "TakuLiveHandoff"
            alpha = 0.72f
        }
        return runCatching {
            app.getSystemService(WindowManager::class.java).addView(view, params)
            view.also { badge = it }
        }.getOrNull()
    }

    fun close() {
        val view = badge ?: return
        view.animate().cancel()
        runCatching { app.getSystemService(WindowManager::class.java).removeViewImmediate(view) }
        badge = null
        last = ""
    }

    @SuppressLint("ViewConstructor", "AppCompatCustomView")
    private class Badge(app: Context, density: Float) : TextView(app) {
        init {
            setPadding((12 * density).toInt(), (6 * density).toInt(), (12 * density).toInt(), (6 * density).toInt())
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            textSize = 13f
            background = GradientDrawable().apply { setColor(Color.BLACK); cornerRadius = 24 * density }
        }
        override fun sendAccessibilityEvent(eventType: Int) = Unit
        override fun sendAccessibilityEventUnchecked(event: AccessibilityEvent) = Unit
    }
}

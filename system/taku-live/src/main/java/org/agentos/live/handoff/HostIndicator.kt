package org.agentos.live.handoff

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb
import org.agentos.agent.home.R
import org.agentos.agent.home.design.TakuColors
import org.agentos.live.service.SessionNotice

/** The idle location of the global pointer. The actual touch location is drawn by SkydiveInkOverlay. */
internal class HostIndicator(private val app: Context) {
    private val density = app.resources.displayMetrics.density
    private var badge: Badge? = null
    private var last = ""

    /** Static on a single display. The orange cursor moves only when this phone is the confirmed target. */
    fun render(state: HandoffState?) {
        if (state == null || !state.connected || state.role == "paused") return close()
        val label = state.compactStatus(app)
        val pointer = state.localOperation && !state.switching
        val placement = "$pointer:$label"
        if (last == placement) return
        val view = badge ?: attach() ?: return
        last = placement
        view.text = label
        val icon = if (pointer) app.getDrawable(R.drawable.live_handoff_pointer)?.mutate()?.apply {
            setTint(TakuColors.dark.accentBrand.toArgb())
        } else null
        view.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null, null, null)
    }

    private fun attach(): Badge? {
        val view = Badge(app, density)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            SessionNotice.WINDOW_TYPE,
            // Never intercept an interaction meant for the app underneath. The notification opens the card.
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
            maxWidth = (app.resources.displayMetrics.widthPixels - 32 * density).toInt().coerceAtLeast(1)
            compoundDrawablePadding = (6 * density).toInt()
            setTextColor(TakuColors.dark.islandAction.toArgb())
            background = GradientDrawable().apply { setColor(TakuColors.dark.islandSolid.toArgb()); cornerRadius = 24 * density }
        }
        override fun sendAccessibilityEvent(eventType: Int) = Unit
        override fun sendAccessibilityEventUnchecked(event: AccessibilityEvent) = Unit
    }
}

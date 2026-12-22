package org.agentos.agent.bridge

import android.content.Context
import android.graphics.Color
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.HorizontalScrollView
import android.widget.TextView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import java.io.DataInputStream
import java.util.concurrent.Executors

/** Mounted only while the user is looking at a saved key. Never register it as an input field. */
class SavedKeyView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  private val onConceal by EventDispatcher()
  private val label = TextView(context).apply {
    textSize = 16f
    gravity = Gravity.CENTER_VERTICAL
    setSingleLine()
    isSaveEnabled = false
    setTextIsSelectable(false)
  }
  private val scroll = HorizontalScrollView(context).apply {
    isHorizontalScrollBarEnabled = false
    isSaveEnabled = false
    addView(label, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
  }
  override val shouldUseAndroidLayout = true
  private var generation = 0
  private var pending: LocalSocket? = null
  private var displayed: CharArray? = null
  private var requested = false
  var source = ""
    set(value) {
      if (field == value) return
      if (requested) conceal()
      field = value
    }

  init {
    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
    importantForContentCapture = IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
    isSaveFromParentEnabled = false
    addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
  }

  fun textColor(value: String) = label.setTextColor(Color.parseColor(value))

  override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
    scroll.measure(MeasureSpec.makeMeasureSpec(r-l, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(b-t, MeasureSpec.EXACTLY))
    scroll.layout(0, 0, r-l, b-t)
  }

  private fun protectedWindow(): Boolean {
    val window = appContext.currentActivity?.window ?: return false
    return isAttachedToWindow && isShown && hasWindowFocus() && window.decorView === rootView &&
      window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    val current = ++generation
    post {
      if (current != generation || requested) return@post
      requested = true
      if (!protectedWindow() || source.isEmpty()) return@post conceal(true)
      val request = source
      val socket = LocalSocket()
      pending = socket
      reader.execute {
        val chars = runCatching {
          socket.use {
            it.connect(LocalSocketAddress("taku-audio-config"))
            check(it.peerCredentials.uid in setOf(0, Process.SYSTEM_UID))
            it.soTimeout = 5000
            it.outputStream.write((request + "\n").toByteArray())
            val input = DataInputStream(it.inputStream)
            val length = input.readInt()
            check(length in 1..16384)
            val bytes = ByteArray(length)
            try {
              input.readFully(bytes)
              bytes.decodeToString().toCharArray()
            } finally { bytes.fill(0) }
          }
        }.getOrNull()
        main.post {
          if (current != generation || chars == null || !protectedWindow()) {
            chars?.fill('\u0000')
            if (current == generation) conceal(chars == null)
          } else {
            pending = null
            displayed = chars
            label.setText(chars, 0, chars.size)
          }
        }
      }
    }
  }

  private fun conceal(failed: Boolean = false) {
    generation++
    label.text = ""
    displayed?.fill('\u0000')
    displayed = null
    runCatching { pending?.close() }
    pending = null
    if (requested && isAttachedToWindow) onConceal(mapOf("failed" to failed))
    requested = false
  }

  override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
    super.onWindowFocusChanged(hasWindowFocus)
    if (!hasWindowFocus) conceal()
  }

  override fun onVisibilityAggregated(isVisible: Boolean) {
    super.onVisibilityAggregated(isVisible)
    if (!isVisible && requested) conceal()
  }

  override fun onDetachedFromWindow() {
    requested = false
    conceal()
    super.onDetachedFromWindow()
  }

  private companion object {
    val reader = Executors.newSingleThreadExecutor()
    val main = android.os.Handler(android.os.Looper.getMainLooper())
  }
}

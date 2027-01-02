package org.agentos.agent.home.ui.assistant

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.util.Log
import android.view.Gravity
import android.widget.FrameLayout
import org.agentos.agent.home.VoiceEffectView
import org.agentos.agent.home.assistant.LiveInkMark
import org.agentos.agent.home.ui.effects.WorkingGlowClock
import org.agentos.agent.home.ui.effects.WorkingGlowView
import android.view.WindowManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Softened screen-edge glow above everything on screen: one full-display system overlay window
 * that stacks over the input method, the status bar and every app. It never takes focus or
 * touches. Any visible AI surface (Home, the cross-app assistant overlay) may request it; it
 * fades in only while Live mode is active (never during ordinary Agent Chat / AI output) and
 * fades out as soon as Live mode ends.
 *
 * The window needs `INTERNAL_SYSTEM_WINDOW` (signature; Home ships with the platform development
 * signature). Where it cannot be added, [available] turns false and callers draw the glow in their
 * own window instead (under the keyboard, as before).
 *
 * A Hey Taku call over another app also shows the designer's bottom `voice-light-field`
 * ([requestLightField]) in this same window. One window keeps the combined opacity of Taku's
 * overlays at the touch-occlusion limit; a second overlapping window would add up past it and
 * block touches to the app beneath. For the same reason the marks a Live model draws ([requestInk])
 * are a layer of this window too; they light nothing up by themselves.
 */
internal class WorkingGlowOverlay private constructor(private val context: Context) {
  private val windows = context.getSystemService(WindowManager::class.java)
  private val requests = HashMap<Any, Boolean>()
  private val fieldRequests = HashMap<Any, Boolean>()
  private val inkRequests = LinkedHashMap<Any, List<LiveInkMark>>()
  private val clock = WorkingGlowClock()
  private var root: FrameLayout? = null
  private var view: WorkingGlowView? = null
  /** The bottom light field while it shows or fades out. */
  private var lightField: VoiceEffectView? = null
  private var fieldShown = false
  private var fieldLevel = 0f
  /** The model's marks while there are any. */
  private var ink: LiveInkView? = null

  /** False once the system refused the overlay window; callers then draw the glow themselves. */
  var available by mutableStateOf(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
    private set

  /** [owner] wants the glow [on] (a response in progress on a visible surface). */
  fun request(owner: Any, on: Boolean) {
    if (!available) return
    requests[owner] = on
    update()
  }

  /**
   * [owner] wants the bottom `voice-light-field` [on], moving with the measured microphone [level]
   * (0–1), as Live Talk's chat draws it. Non-interactive, like the glow.
   */
  fun requestLightField(owner: Any, on: Boolean, level: Float = 0f) {
    if (!available) return
    fieldRequests[owner] = on
    if (on) fieldLevel = if (level.isFinite()) level.coerceIn(0f, 1f) else 0f
    update()
  }

  /** [owner] wants exactly these [marks] on the screen; none takes them away at once, without a fade. */
  fun requestInk(owner: Any, marks: List<LiveInkMark>) {
    if (!available) return
    if (marks.isEmpty()) { if (inkRequests.remove(owner) == null) return } else inkRequests[owner] = marks
    update()
  }

  /** [owner] left the screen (disposed): it no longer asks for the glow, the light field or its marks. */
  fun release(owner: Any) {
    val glow = requests.remove(owner) != null
    val light = fieldRequests.remove(owner) != null
    val marks = inkRequests.remove(owner) != null
    if (glow || light || marks) update()
  }

  private fun update() {
    val glowWanted = requests.values.any { it }
    val fieldWanted = fieldRequests.values.any { it }
    if ((glowWanted || fieldWanted || inkRequests.isNotEmpty()) && root == null && attach() == null) return
    view?.setWorking(glowWanted)
    showField(fieldWanted)
    showInk(inkRequests.values.flatten())
  }

  private fun showInk(marks: List<LiveInkMark>) {
    val host = root ?: return
    if (marks.isNotEmpty()) {
      val layer = ink ?: LiveInkView(context).also {
        host.addView(it, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        ink = it
      }
      layer.marks = marks
    } else ink?.let { layer ->
      host.removeView(layer)
      ink = null
      removeIfIdle()
    }
  }

  private fun showField(on: Boolean) {
    val host = root ?: return
    if (on) {
      val effect = lightField ?: VoiceEffectView(context).apply { kind = "light"; target = "live"; alpha = 0f }.also {
        // The designer's 412×357 band at the bottom edge, full width (see voice-effects/README.md).
        host.addView(it, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, 0, Gravity.BOTTOM))
        lightField = it
      }
      if (effect.level != fieldLevel) { effect.level = fieldLevel; effect.update() }
      if (!fieldShown) {
        fieldShown = true
        effect.animate().cancel()
        effect.animate().alpha(1f).setDuration(FIELD_FADE_IN_MS).start()
      }
    } else if (fieldShown) {
      fieldShown = false
      val effect = lightField ?: return
      effect.animate().cancel()
      effect.animate().alpha(0f).setDuration(FIELD_FADE_OUT_MS).withEndAction {
        if (fieldShown || lightField !== effect) return@withEndAction
        host.removeView(effect)
        lightField = null
        removeIfIdle()
      }.start()
    }
  }

  private fun attach(): FrameLayout? {
    val glow = WorkingGlowView(context, clock, MAX_OBSCURING_ALPHA, ::glowHidden)
    val host = object : FrameLayout(context) {
      override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        lightField?.layoutParams?.height = (android.view.View.MeasureSpec.getSize(widthMeasureSpec) * FIELD_ASPECT).toInt()
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
      }
    }
    host.addView(glow, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    val params = WindowManager.LayoutParams(
      WindowManager.LayoutParams.MATCH_PARENT,
      WindowManager.LayoutParams.MATCH_PARENT,
      @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY,
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
        WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
      PixelFormat.TRANSLUCENT,
    ).apply {
      title = "TakuWorkingGlow"
      // Under the system's touch-occlusion limit (0.8), so taps keep reaching the keyboard and
      // apps beneath; the shader compensates its premultiplied output for this alpha.
      alpha = MAX_OBSCURING_ALPHA
      layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
      fitInsetsTypes = 0
    }
    return try {
      windows.addView(host, params)
      root = host
      view = glow
      host
    } catch (e: RuntimeException) {
      // WindowManager.BadTokenException / SecurityException: no overlay on this build.
      Log.w(TAG, "working glow overlay unavailable; drawing it in the app window", e)
      available = false
      requests.clear()
      fieldRequests.clear()
      inkRequests.clear()
      null
    }
  }

  private fun glowHidden(glow: WorkingGlowView) {
    if (view === glow) removeIfIdle()
  }

  /** The window goes once the glow has faded out and the light field and the marks are gone. */
  private fun removeIfIdle() {
    val host = root ?: return
    if (clock.visible || lightField != null || ink != null) return
    root = null
    view = null
    fieldShown = false
    runCatching { windows.removeViewImmediate(host) }
    // A request may have come back while the fade-out finished.
    if (requests.values.any { it } || fieldRequests.values.any { it } || inkRequests.isNotEmpty()) update()
  }

  companion object {
    private const val TAG = "TakuWorkingGlow"
    /** InputManager's default maximum obscuring opacity for touches passing to other apps. */
    private const val MAX_OBSCURING_ALPHA = 0.8f
    /** The light field's designer band, 357 high per 412 wide. */
    private const val FIELD_ASPECT = 357f / 412f
    private const val FIELD_FADE_IN_MS = 200L
    private const val FIELD_FADE_OUT_MS = 400L
    @Volatile private var instance: WorkingGlowOverlay? = null
    fun get(context: Context): WorkingGlowOverlay = instance ?: synchronized(this) {
      instance ?: WorkingGlowOverlay(context.applicationContext).also { instance = it }
    }
  }
}

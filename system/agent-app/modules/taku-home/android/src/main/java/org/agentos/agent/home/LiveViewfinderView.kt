package org.agentos.agent.home

import android.content.Context
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Bundle
import android.view.Surface
import android.view.TextureView
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Live Talk's camera viewfinder. The camera belongs to the Audio Engine: this view opens no camera
 * and holds no frames. While [active] and laid out it lends its Surface to the engine (`preview`
 * `attach` on Taku Audio's open-access provider), which draws the same upright image it sends to the
 * Live provider; it takes the Surface back (`detach`) when it is hidden, resized or destroyed.
 * The engine lets go of the Surface by itself whenever the camera restarts or a draw fails, so the
 * Surface is lent again on every engine camera report ([epoch]) and when frames stop arriving
 * ([LiveViewfinderWatch]). What the engine answers is reported through [onState]; a refusal is never
 * painted over.
 */
class LiveViewfinderView(context: Context) : TextureView(context), TextureView.SurfaceTextureListener {
  /** Set by React while the Live video source is the camera. Call [sync] after changing it. */
  var active = false
  /** The snapshot's `cameraEpoch`: the engine reported the camera starting or running again, so it holds no Surface of ours. */
  var epoch = 0
    set(value) { if (field != value) { field = value; stale = true } }
  /** `attached`, `idle`, or `error` with the engine's code (`CAMERA_UNAVAILABLE`, `PERMISSION_DENIED`; empty when Taku Audio did not answer). */
  var onState: (state: String, code: String) -> Unit = { _, _ -> }

  private var surface: Surface? = null
  private var lent = false
  private var lentWidth = 0
  private var lentHeight = 0
  /** The engine may have dropped the lent Surface: the next [sync] lends it again. */
  private var stale = false
  private var frames = 0L
  private val watch = LiveViewfinderWatch()
  private val check = object : Runnable {
    override fun run() {
      val target = surface
      if (!lent || target == null) return
      // Nothing is drawn while the view is not on screen; that is no sign of a dropped preview.
      if (!isShown) { postDelayed(this, LiveViewfinderWatch.CHECK_MS); return }
      when (watch.check(frames)) {
        LiveViewfinderWatch.Verdict.KEEP -> postDelayed(this, LiveViewfinderWatch.CHECK_MS)
        LiveViewfinderWatch.Verdict.REATTACH -> attach(target)
        LiveViewfinderWatch.Verdict.GIVE_UP -> { detach(); onState("error", "") }
      }
    }
  }
  /** Bumped on every attach or detach, so only the latest answer is reported. */
  private var request = 0

  init {
    surfaceTextureListener = this
    isOpaque = true
    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
  }

  override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
    surface = Surface(texture)
    sync()
  }

  override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = sync()

  override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
    val old = surface
    surface = null
    // The engine's `detach` only asks its video thread to let go and returns, so a frame may still be
    // on its way when the buffers are released: that draw fails on the engine's side, which then
    // drops the preview by itself and keeps encoding. Releasing after the call keeps that window short.
    detach { old?.release(); texture.release() }
    return false
  }

  override fun onSurfaceTextureUpdated(texture: SurfaceTexture) { frames++ }

  /** Lends the Surface when it exists and the camera is the source; takes it back otherwise. */
  fun sync() {
    val target = surface
    if (target == null || !active || width <= 0 || height <= 0) return detach()
    if (lent && !stale && lentWidth == width && lentHeight == height) return
    watch.reset()
    attach(target)
  }

  /** Lends [target] to the engine, which replaces whatever Surface it held before. */
  private fun attach(target: Surface) {
    lent = true; stale = false; lentWidth = width; lentHeight = height
    owner = this
    removeCallbacks(check)
    val id = ++request
    val extras = Bundle().apply { putParcelable("surface", target); putInt("width", width); putInt("height", height) }
    io.execute {
      val answer = call("attach", extras)
      post {
        if (id != request) return@post
        if (answer.optBoolean("ok")) {
          onState("attached", "")
          postDelayed(check, LiveViewfinderWatch.CHECK_MS)
        } else {
          lent = false
          onState("error", answer.optString("code"))
        }
      }
    }
  }

  private fun detach(after: () -> Unit = {}) {
    val wasLent = lent
    lent = false
    stale = false
    removeCallbacks(check)
    request++
    // A newer viewfinder (a remount) may already own the engine's preview; its Surface is not taken away.
    val mine = owner === this
    if (mine) owner = null
    io.execute {
      if (wasLent && mine) call("detach", null)
      after()
    }
    if (wasLent) onState("idle", "")
  }

  /** Taku Audio's answer (`{"ok":true}` or `{"ok":false,"code":...}`); `{}` when it did not answer. */
  private fun call(arg: String, extras: Bundle?): JSONObject = try {
    JSONObject(context.contentResolver.call(AUDIO, "preview", arg, extras)?.getString("result") ?: "{}")
  } catch (_: Exception) { JSONObject() }

  private companion object {
    val AUDIO: Uri = Uri.parse("content://org.agentos.audio.open-access")
    /** One thread for every viewfinder, so an attach never overtakes the detach before it. */
    val io = Executors.newSingleThreadExecutor { Thread(it, "taku-viewfinder").apply { isDaemon = true } }
    /** The viewfinder whose Surface the engine was last given (main thread only). */
    var owner: LiveViewfinderView? = null
  }
}

class LiveViewfinderExpoView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  private val onPreviewState by EventDispatcher()
  val viewfinder = LiveViewfinderView(context)
  override val shouldUseAndroidLayout = true

  init {
    viewfinder.onState = { state, code -> onPreviewState(mapOf("state" to state, "code" to code)) }
    addView(viewfinder, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
  }
}

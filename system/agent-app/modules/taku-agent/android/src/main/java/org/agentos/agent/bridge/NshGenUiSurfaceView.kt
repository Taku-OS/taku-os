package org.agentos.agent.bridge

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import android.view.Display
import android.view.MotionEvent
import android.view.SurfaceControlViewHost
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.window.InputTransferToken
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.ceil
import org.json.JSONObject

/**
 * Inline cross-process NSH GenUI surface for Chat, Panels, and Home Feed.
 * Binds to `org.agentos.nshgenui/.InlineRenderService`, mounts the compiled NSH bundle
 * in a non-privileged [SurfaceControlViewHost], and attaches its [SurfaceControlViewHost.SurfacePackage]
 * to this [SurfaceView] via `setChildSurfacePackage`.
 */
class NshGenUiSurfaceView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  val onMountStatus by EventDispatcher()
  val onContentSize by EventDispatcher()

  private val instanceId = UUID.randomUUID().toString()
  private val mainHandler = Handler(Looper.getMainLooper())
  private var mountRetries = 0
  private var retryRunnable: Runnable? = null

  private var surfaceOnTop = false

  private val surfaceView = SurfaceView(context).apply {
    setZOrderOnTop(false)
    holder.setFormat(PixelFormat.TRANSLUCENT)
    setBackgroundColor(Color.TRANSPARENT)
    isClickable = true
    isFocusable = true
    layoutParams = FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
  }

  private var presentationRef: String = ""
  private var artifactKey: String = ""
  private var projectId: String = "taku.genui"
  private var projectRevision: Long = 1L
  private var surfaceKind: String = "inline"
  private var paramsJson: String = "{}"
  private var grantsJson: String = "{}"
  private var surfaceReady = false
  private var serviceMessenger: Messenger? = null
  private var bound = false
  private var lastMountedKey = ""
  private var childInputTransferToken: InputTransferToken? = null

  private val replyMessenger = Messenger(object : Handler(Looper.getMainLooper()) {
    override fun handleMessage(msg: Message) {
      val data = msg.data ?: return
      val replyInstance = data.getString("instanceId").orEmpty()
      if (replyInstance.isNotEmpty() && replyInstance != instanceId) return
      if (!surfaceReady) return
      if (msg.what == MSG_CONTENT_SIZE) {
        val heightPx = data.getInt("heightPx", 0)
        if (heightPx > 0) {
          val density = resources.displayMetrics.density.coerceAtLeast(1f)
          val heightDp = ceil(heightPx / density).toInt()
          onContentSize(mapOf(
            "height" to heightDp,
            "presentationRef" to presentationRef,
          ))
        }
        return
      }
      if (msg.what == MSG_MOUNT_ERROR) {
        onMountStatus(mapOf(
          "status" to "failed",
          "code" to data.getString("code", "RUNTIME_ERROR"),
          "message" to data.getString("message", "NSH runtime error"),
          "presentationRef" to presentationRef,
        ))
        return
      }
      if (msg.what == MSG_HOST_ACTION) {
        val actionRequestId = data.getString("actionRequestId").orEmpty()
        val actionId = data.getString("actionId").orEmpty()
        val valuesJson = data.getString("valuesJson").orEmpty().ifBlank { "{}" }
        val targetRef = data.getString("presentationRef").orEmpty().ifBlank { presentationRef }
        dispatchHostActionAsync(actionRequestId, targetRef, actionId, valuesJson)
        return
      }
      if (msg.what == MSG_MOUNT_REPLY) {
        if (data.getBoolean("ok", false)) {
          val pkg = data.getParcelable("surfacePackage", SurfaceControlViewHost.SurfacePackage::class.java)
          if (pkg != null) {
            mountRetries = 0
            if (Build.VERSION.SDK_INT >= 35) {
              childInputTransferToken = pkg.inputTransferToken
            }
            surfaceView.setChildSurfacePackage(pkg)
            onMountStatus(mapOf(
              "status" to "mounted",
              "presentationRef" to presentationRef,
              "mountId" to data.getString("mountId").orEmpty(),
            ))
          } else {
            lastMountedKey = ""
            scheduleMountRetry(delayMs = 150L)
            onMountStatus(mapOf("status" to "failed", "code" to "NO_SURFACE_PACKAGE", "presentationRef" to presentationRef))
          }
        } else {
          lastMountedKey = ""
          onMountStatus(mapOf(
            "status" to "failed",
            "code" to data.getString("code", "MOUNT_FAILED"),
            "message" to data.getString("message", "Unable to mount NSH view"),
            "presentationRef" to presentationRef,
          ))
        }
      }
    }
  })

  private val connection = object : ServiceConnection {
    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
      serviceMessenger = Messenger(service)
      mountRetries = 0
      maybeMount(force = true)
    }

    override fun onServiceDisconnected(name: ComponentName?) {
      serviceMessenger = null
      bound = false
      lastMountedKey = ""
      childInputTransferToken = null
      if (isAttachedToWindow && surfaceReady) {
        scheduleMountRetry(delayMs = 180L)
      }
    }

    override fun onBindingDied(name: ComponentName?) {
      serviceMessenger = null
      bound = false
      lastMountedKey = ""
      childInputTransferToken = null
      if (isAttachedToWindow && surfaceReady) {
        scheduleMountRetry(delayMs = 250L)
      }
    }
  }

  init {
    addView(surfaceView)
    surfaceView.setOnTouchListener { view, event ->
      if (event.actionMasked == MotionEvent.ACTION_DOWN && Build.VERSION.SDK_INT >= 35) {
        val hostToken = surfaceView.rootSurfaceControl?.inputTransferToken
        val childToken = childInputTransferToken
        if (hostToken != null && childToken != null) {
          val wm = context.getSystemService(WindowManager::class.java)
          val transferred = runCatching {
            wm?.transferTouchGesture(hostToken, childToken) == true
          }.getOrDefault(false)
          if (transferred) {
            view.parent?.requestDisallowInterceptTouchEvent(true)
            return@setOnTouchListener true
          }
        }
      }
      false
    }
    surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
      override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        ensureBound()
        maybeMount(force = true)
      }

      override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (width > 0 && height > 0) {
          if (lastMountedKey.isNotEmpty()) {
            sendRelayout(width, height)
          } else {
            maybeMount(force = false)
          }
        }
      }

      override fun surfaceDestroyed(holder: SurfaceHolder) {
        cancelMountRetry()
        surfaceReady = false
        childInputTransferToken = null
        sendRelease()
        lastMountedKey = ""
      }
    })
  }

  fun setPresentationRef(value: String) {
    if (presentationRef != value) {
      if (presentationRef.isNotEmpty()) sendRelease()
      presentationRef = value
      lastMountedKey = ""
      maybeMount(force = false)
    }
  }

  fun setArtifactKey(value: String) {
    if (artifactKey != value) {
      artifactKey = value
      lastMountedKey = ""
      maybeMount(force = false)
    }
  }

  fun setProjectId(value: String) {
    projectId = value.ifBlank { "taku.genui" }
  }

  fun setProjectRevision(value: Double) {
    projectRevision = value.toLong().coerceAtLeast(1L)
  }

  fun setSurfaceKind(value: String) {
    val next = value.ifBlank { "inline" }
    surfaceKind = next
    val wantOnTop = next == "panels"
    if (wantOnTop != surfaceOnTop) {
      surfaceOnTop = wantOnTop
      val wasAttached = surfaceView.parent === this
      if (wasAttached) removeView(surfaceView)
      surfaceView.setZOrderOnTop(wantOnTop)
      surfaceView.holder.setFormat(PixelFormat.TRANSLUCENT)
      if (wasAttached) addView(surfaceView)
    }
  }

  fun setParamsJson(value: String) {
    if (paramsJson != value) {
      paramsJson = value.ifBlank { "{}" }
      if (lastMountedKey.isNotEmpty()) {
        sendPushData(paramsJson)
      }
    }
  }

  fun setGrantsJson(value: String) {
    grantsJson = value.ifBlank { "{}" }
  }

  private fun ensureBound() {
    if (bound) return
    val intent = Intent().setComponent(ComponentName(HOST_PACKAGE, "$HOST_PACKAGE.InlineRenderService"))
    bound = runCatching {
      context.applicationContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }.onFailure { err ->
      Log.w(TAG, "bindService to $HOST_PACKAGE failed: ${err.message}", err)
    }.getOrDefault(false)
    if (!bound) {
      Log.w(TAG, "bindService returned false for $HOST_PACKAGE.InlineRenderService")
      onMountStatus(mapOf("status" to "failed", "code" to "BIND_FAILED", "presentationRef" to presentationRef))
    }
  }

  private fun cancelMountRetry() {
    retryRunnable?.let { mainHandler.removeCallbacks(it) }
    retryRunnable = null
  }

  private fun scheduleMountRetry(delayMs: Long = 60L) {
    if (!isAttachedToWindow || !surfaceReady || presentationRef.isEmpty() || artifactKey.isEmpty()) return
    if (mountRetries >= 15) return
    cancelMountRetry()
    mountRetries += 1
    val task = Runnable {
      retryRunnable = null
      ensureBound()
      maybeMount(force = true)
    }
    retryRunnable = task
    mainHandler.postDelayed(task, delayMs)
  }

  private fun maybeMount(force: Boolean) {
    if (!surfaceReady || presentationRef.isEmpty() || artifactKey.isEmpty()) return
    val messenger = serviceMessenger
    if (messenger == null) {
      ensureBound()
      scheduleMountRetry(delayMs = 80L)
      return
    }
    val hostToken = surfaceView.hostToken
    val hostInputTransferToken = if (Build.VERSION.SDK_INT >= 35) {
      surfaceView.rootSurfaceControl?.inputTransferToken
    } else {
      null
    }
    if (hostToken == null && hostInputTransferToken == null) {
      scheduleMountRetry(delayMs = 60L)
      return
    }
    val width = surfaceView.width
    val height = surfaceView.height
    if (width <= 0 || height <= 0) {
      scheduleMountRetry(delayMs = 60L)
      return
    }

    val key = "$presentationRef|$artifactKey|$projectRevision"
    if (!force && key == lastMountedKey) return
    cancelMountRetry()
    lastMountedKey = key

    val msg = Message.obtain(null, MSG_MOUNT).apply {
      replyTo = replyMessenger
      data = Bundle().apply {
        putString("presentationRef", presentationRef)
        putString("instanceId", instanceId)
        putString("artifactKey", artifactKey)
        if (hostToken != null) putBinder("hostToken", hostToken)
        if (Build.VERSION.SDK_INT >= 35 && hostInputTransferToken != null) {
          putParcelable("hostInputTransferToken", hostInputTransferToken)
        }
        putInt("displayId", display?.displayId ?: Display.DEFAULT_DISPLAY)
        putInt("width", width)
        putInt("height", height)
        putString("projectId", projectId)
        putLong("projectRevision", projectRevision)
        putString("surface", surfaceKind)
        putString("paramsJson", paramsJson)
        putString("grantsJson", grantsJson)
      }
    }
    runCatching { messenger.send(msg) }.onFailure { err ->
      Log.w(TAG, "MSG_MOUNT send failed (${err.message}); rebinding")
      serviceMessenger = null
      bound = false
      lastMountedKey = ""
      scheduleMountRetry(delayMs = 150L)
    }
  }

  private fun sendRelayout(width: Int, height: Int) {
    val messenger = serviceMessenger ?: return
    if (presentationRef.isEmpty()) return
    val msg = Message.obtain(null, MSG_RELAYOUT).apply {
      data = Bundle().apply {
        putString("presentationRef", presentationRef)
        putString("instanceId", instanceId)
        putInt("width", width)
        putInt("height", height)
      }
    }
    runCatching { messenger.send(msg) }
  }

  private fun sendPushData(dataJson: String) {
    val messenger = serviceMessenger ?: return
    if (presentationRef.isEmpty()) return
    val msg = Message.obtain(null, MSG_PUSH_DATA).apply {
      data = Bundle().apply {
        putString("presentationRef", presentationRef)
        putString("instanceId", instanceId)
        putLong("dataRevision", System.currentTimeMillis())
        putString("dataJson", dataJson)
      }
    }
    runCatching { messenger.send(msg) }
  }

  private fun dispatchHostActionAsync(
    actionRequestId: String,
    targetRef: String,
    actionId: String,
    valuesJson: String,
  ) {
    if (actionRequestId.isEmpty()) return
    actionExecutor.execute {
      var ok = false
      var code = "ACTION_UNSUPPORTED"
      var message = "No host action handler for $targetRef"
      var resultJson = "{}"
      if (targetRef.startsWith("feed:") && actionId.isNotEmpty()) {
        val cardId = targetRef.removePrefix("feed:").trim()
        runCatching {
          val valuesObj = runCatching { JSONObject(valuesJson) }.getOrElse { JSONObject() }
          val payload = JSONObject()
            .put("id", cardId)
            .put("actionId", actionId)
            .put("values", valuesObj)
          val bundle = context.contentResolver.call(
            Uri.parse("content://org.agentos.agent.home-feed"),
            "feed/action",
            payload.toString(),
            null,
          )
          val raw = bundle?.getString("result")
          if (raw != null) {
            val env = JSONObject(raw)
            ok = env.optBoolean("ok", false)
            if (ok) {
              resultJson = (env.opt("result") ?: JSONObject()).toString()
            } else {
              code = env.optString("code", "ACTION_FAILED")
              message = env.optString("message", code)
            }
          } else {
            code = "FEED_UNAVAILABLE"
            message = "Home Feed provider unavailable"
          }
        }.onFailure { err ->
          ok = false
          code = "ACTION_FAILED"
          message = err.message ?: "Action dispatch failed"
        }
      }
      mainHandler.post {
        val messenger = serviceMessenger ?: return@post
        val reply = Message.obtain(null, MSG_HOST_ACTION_REPLY).apply {
          data = Bundle().apply {
            putString("actionRequestId", actionRequestId)
            putBoolean("ok", ok)
            putString("code", code)
            putString("message", message)
            putString("resultJson", resultJson)
          }
        }
        runCatching { messenger.send(reply) }
      }
    }
  }

  private fun sendRelease() {
    val messenger = serviceMessenger ?: return
    if (presentationRef.isEmpty()) return
    val msg = Message.obtain(null, MSG_RELEASE).apply {
      data = Bundle().apply {
        putString("presentationRef", presentationRef)
        putString("instanceId", instanceId)
      }
    }
    runCatching { messenger.send(msg) }
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    if (surfaceReady && lastMountedKey.isEmpty()) {
      ensureBound()
      maybeMount(force = true)
    }
  }

  override fun onWindowVisibilityChanged(visibility: Int) {
    super.onWindowVisibilityChanged(visibility)
    if (visibility == View.VISIBLE && isAttachedToWindow && surfaceReady && lastMountedKey.isEmpty()) {
      ensureBound()
      maybeMount(force = true)
    }
  }

  override fun onDetachedFromWindow() {
    cancelMountRetry()
    sendRelease()
    childInputTransferToken = null
    if (bound) {
      runCatching { context.applicationContext.unbindService(connection) }
      bound = false
    }
    serviceMessenger = null
    lastMountedKey = ""
    super.onDetachedFromWindow()
  }

  companion object {
    private val actionExecutor = Executors.newCachedThreadPool()
    private const val TAG = "NshGenUiSurfaceView"
    private const val HOST_PACKAGE = "org.agentos.nshgenui"
    private const val MSG_MOUNT = 1
    private const val MSG_MOUNT_REPLY = 2
    private const val MSG_RELAYOUT = 3
    private const val MSG_PUSH_DATA = 4
    private const val MSG_RELEASE = 5
    private const val MSG_CONTENT_SIZE = 6
    private const val MSG_HOST_ACTION = 7
    private const val MSG_HOST_ACTION_REPLY = 8
    private const val MSG_MOUNT_ERROR = 9
  }
}

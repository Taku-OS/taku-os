package org.agentos.nshgenui

import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.view.Display
import android.view.SurfaceControlViewHost
import android.window.InputTransferToken
import com.longbridge.nsh.NshHostReply
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Cross-process inline embedding service for Chat, Panels, and Home Feed.
 * Hosts each mounted [NshView] inside an Android [SurfaceControlViewHost] and returns its
 * [SurfaceControlViewHost.SurfacePackage] to the embedding client's `SurfaceView.setChildSurfacePackage`.
 */
class InlineRenderService : Service() {
    private data class EmbeddedHost(
        val instanceId: String,
        val host: SurfaceControlViewHost,
        val session: RenderHostSession,
    )

    private val embedded = ConcurrentHashMap<String, EmbeddedHost>()
    private val pendingActions = ConcurrentHashMap<String, NshHostReply>()

    private val handler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            if (!CallerAuth.isTrusted(this@InlineRenderService, msg.sendingUid)) {
                replyError(msg.replyTo, msg.what, "PERMISSION_DENIED", "Caller is not trusted")
                return
            }
            val data = msg.data ?: Bundle()
            when (msg.what) {
                MSG_MOUNT -> handleMount(data, msg.replyTo)
                MSG_RELAYOUT -> handleRelayout(data, msg.replyTo)
                MSG_PUSH_DATA -> handlePushData(data, msg.replyTo)
                MSG_RELEASE -> handleRelease(data, msg.replyTo)
                MSG_HOST_ACTION_REPLY -> handleHostActionReply(data)
                else -> replyError(msg.replyTo, msg.what, "UNKNOWN_MESSAGE", "Unknown message ${msg.what}")
            }
        }
    }

    private val messenger = Messenger(handler)

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        embedded.values.forEach {
            RenderSessionRegistry.unregister(it.session.presentationRef, it.session)
            it.session.destroy()
            runCatching { it.host.release() }
        }
        embedded.clear()
        super.onDestroy()
    }

    private fun handleMount(data: Bundle, replyTo: Messenger?) {
        val presentationRef = data.getString("presentationRef").orEmpty().trim()
        val instanceId = data.getString("instanceId").orEmpty().trim()
        val artifactKey = data.getString("artifactKey").orEmpty().trim()
        val hostToken = data.getBinder("hostToken")
        val hostInputTransferToken = if (Build.VERSION.SDK_INT >= 35) {
            data.getParcelable("hostInputTransferToken", InputTransferToken::class.java)
        } else {
            null
        }
        val displayId = data.getInt("displayId", Display.DEFAULT_DISPLAY)
        val width = data.getInt("width", 0).coerceAtLeast(1)
        val height = data.getInt("height", 0).coerceAtLeast(1)
        val projectId = data.getString("projectId").orEmpty().ifBlank { "taku.genui" }
        val projectRevision = data.getLong("projectRevision", 1L)
        val surface = data.getString("surface").orEmpty().ifBlank { "inline" }
        val paramsJson = data.getString("paramsJson")?.let { runCatching { JSONObject(it) }.getOrNull() }
        val grantsJson = data.getString("grantsJson")?.let { runCatching { JSONObject(it) }.getOrNull() }

        if (presentationRef.isEmpty() || artifactKey.isEmpty() || (hostToken == null && hostInputTransferToken == null)) {
            replyError(replyTo, MSG_MOUNT_REPLY, "INVALID_ARGUMENT", "presentationRef, artifactKey, and hostToken are required")
            return
        }
        val artifactDir = BuiltinTemplates.ensureArtifactDir(this, artifactKey)
        if (artifactDir == null) {
            replyError(replyTo, MSG_MOUNT_REPLY, "ARTIFACT_NOT_FOUND", "Compiled artifact not found: $artifactKey")
            return
        }

        val dm = getSystemService(DisplayManager::class.java)
        val display = dm?.getDisplay(displayId) ?: dm?.getDisplay(Display.DEFAULT_DISPLAY)
        if (display == null) {
            replyError(replyTo, MSG_MOUNT_REPLY, "DISPLAY_UNAVAILABLE", "Target display $displayId unavailable")
            return
        }

        // Release any previous mount for this presentationRef.
        embedded.remove(presentationRef)?.let { prev ->
            RenderSessionRegistry.unregister(prev.session.presentationRef, prev.session)
            prev.session.destroy()
            runCatching { prev.host.release() }
        }

        val displayContext = createDisplayContext(display)
        val scvh = if (Build.VERSION.SDK_INT >= 35 && hostInputTransferToken != null) {
            SurfaceControlViewHost(displayContext, display, hostInputTransferToken)
        } else {
            @Suppress("DEPRECATION")
            SurfaceControlViewHost(displayContext, display, hostToken!!)
        }
        val session = RenderHostSession(
            context = displayContext,
            presentationRef = presentationRef,
            artifactKey = artifactKey,
            projectId = projectId,
            projectRevision = projectRevision,
            surface = surface,
            onActionRequest = { actionObj, reply ->
                if (replyTo == null) {
                    reply.reject("HOST_ACTION_BRIDGE_UNAVAILABLE")
                } else {
                    val actionRequestId = UUID.randomUUID().toString()
                    pendingActions[actionRequestId] = reply
                    handler.postDelayed({
                        pendingActions.remove(actionRequestId)?.reject("ACTION_TIMEOUT")
                    }, 10_000L)
                    val actionId = actionObj.optString("actionId").trim()
                    val valuesJson = (actionObj.optJSONObject("values") ?: JSONObject()).toString()
                    sendReply(
                        replyTo,
                        MSG_HOST_ACTION,
                        Bundle().apply {
                            putString("presentationRef", presentationRef)
                            putString("instanceId", instanceId)
                            putString("actionRequestId", actionRequestId)
                            putString("actionId", actionId)
                            putString("valuesJson", valuesJson)
                        },
                    )
                }
            },
        )
        session.onContentHeightPx = { heightPx ->
            sendReply(
                replyTo,
                MSG_CONTENT_SIZE,
                Bundle().apply {
                    putBoolean("ok", true)
                    putString("presentationRef", presentationRef)
                    putString("instanceId", instanceId)
                    putInt("heightPx", heightPx)
                },
            )
        }
        session.onRuntimeError = { errMsg ->
            sendReply(
                replyTo,
                MSG_MOUNT_ERROR,
                Bundle().apply {
                    putBoolean("ok", false)
                    putString("presentationRef", presentationRef)
                    putString("instanceId", instanceId)
                    putString("code", "RUNTIME_ERROR")
                    putString("message", errMsg)
                },
            )
        }
        // Match Chat's translucent backdrop tint (#E0000000) so punch-hole SurfaceView corners
        // blend seamlessly into MainActivity instead of exposing untinted wallpaper behind it.
        session.view.setBackgroundColor(
            if (surface == "chat") Color.parseColor("#E0000000") else Color.TRANSPARENT,
        )
        scvh.setView(session.view, width, height)
        RenderSessionRegistry.register(session)
        embedded[presentationRef] = EmbeddedHost(instanceId, scvh, session)

        val mounted = session.mount(artifactDir, paramsJson, grantsJson)
        val surfacePkg = scvh.surfacePackage
        if (!mounted || surfacePkg == null) {
            embedded.remove(presentationRef)
            RenderSessionRegistry.unregister(presentationRef, session)
            session.destroy()
            runCatching { scvh.release() }
            replyError(replyTo, MSG_MOUNT_REPLY, "MOUNT_FAILED", session.lastError ?: "SurfacePackage unavailable")
            return
        }

        val replyBundle = Bundle().apply {
            putBoolean("ok", true)
            putString("presentationRef", presentationRef)
            putString("instanceId", instanceId)
            putString("mountId", session.mountId)
            putParcelable("surfacePackage", surfacePkg)
        }
        sendReply(replyTo, MSG_MOUNT_REPLY, replyBundle)
    }

    private fun handleRelayout(data: Bundle, replyTo: Messenger?) {
        val presentationRef = data.getString("presentationRef").orEmpty()
        val instanceId = data.getString("instanceId").orEmpty().trim()
        val width = data.getInt("width", 0).coerceAtLeast(1)
        val height = data.getInt("height", 0).coerceAtLeast(1)
        val entry = embedded[presentationRef]
        if (entry == null) {
            replyError(replyTo, MSG_RELAYOUT, "VIEW_NOT_MOUNTED", "No embedded host for $presentationRef")
            return
        }
        if (instanceId.isNotEmpty() && entry.instanceId.isNotEmpty() && entry.instanceId != instanceId) {
            sendReply(replyTo, MSG_RELAYOUT, Bundle().apply { putBoolean("ok", true); putBoolean("ignoredStale", true) })
            return
        }
        entry.host.relayout(width, height)
        sendReply(replyTo, MSG_RELAYOUT, Bundle().apply { putBoolean("ok", true) })
    }

    private fun handlePushData(data: Bundle, replyTo: Messenger?) {
        val presentationRef = data.getString("presentationRef").orEmpty()
        val instanceId = data.getString("instanceId").orEmpty().trim()
        val dataRevision = data.getLong("dataRevision", 0L)
        val payload = data.getString("dataJson")?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        val entry = embedded[presentationRef]
        if (entry == null) {
            replyError(replyTo, MSG_PUSH_DATA, "VIEW_NOT_MOUNTED", "No embedded host for $presentationRef")
            return
        }
        if (instanceId.isNotEmpty() && entry.instanceId.isNotEmpty() && entry.instanceId != instanceId) {
            sendReply(replyTo, MSG_PUSH_DATA, Bundle().apply { putBoolean("ok", true); putBoolean("ignoredStale", true) })
            return
        }
        val delivered = entry.session.pushData(dataRevision, payload)
        sendReply(replyTo, MSG_PUSH_DATA, Bundle().apply { putBoolean("ok", delivered) })
    }

    private fun handleHostActionReply(data: Bundle) {
        val actionRequestId = data.getString("actionRequestId").orEmpty()
        val reply = pendingActions.remove(actionRequestId) ?: return
        if (data.getBoolean("ok", false)) {
            val resultJson = data.getString("resultJson").orEmpty()
            reply.resolve(mapOf("ok" to true, "result" to resultJson))
        } else {
            val code = data.getString("code", "ACTION_FAILED")
            val message = data.getString("message", code)
            reply.reject(message.ifBlank { code })
        }
    }

    private fun handleRelease(data: Bundle, replyTo: Messenger?) {
        val presentationRef = data.getString("presentationRef").orEmpty()
        val instanceId = data.getString("instanceId").orEmpty().trim()
        val current = embedded[presentationRef]
        if (current != null && (instanceId.isEmpty() || current.instanceId.isEmpty() || current.instanceId == instanceId)) {
            if (embedded.remove(presentationRef, current)) {
                RenderSessionRegistry.unregister(current.session.presentationRef, current.session)
                current.session.destroy()
                runCatching { current.host.release() }
            }
        }
        sendReply(replyTo, MSG_RELEASE, Bundle().apply { putBoolean("ok", true) })
    }

    private fun replyError(replyTo: Messenger?, what: Int, code: String, message: String) {
        sendReply(
            replyTo,
            what,
            Bundle().apply {
                putBoolean("ok", false)
                putString("code", code)
                putString("message", message)
            },
        )
    }

    private fun sendReply(replyTo: Messenger?, what: Int, bundle: Bundle) {
        if (replyTo == null) return
        runCatching {
            val m = Message.obtain(null, what)
            m.data = bundle
            replyTo.send(m)
        }
    }

    companion object {
        const val MSG_MOUNT = 1
        const val MSG_MOUNT_REPLY = 2
        const val MSG_RELAYOUT = 3
        const val MSG_PUSH_DATA = 4
        const val MSG_RELEASE = 5
        const val MSG_CONTENT_SIZE = 6
        const val MSG_HOST_ACTION = 7
        const val MSG_HOST_ACTION_REPLY = 8
        const val MSG_MOUNT_ERROR = 9
    }
}

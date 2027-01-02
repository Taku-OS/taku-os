package org.agentos.nshgenui

import android.app.Service
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import android.view.Display
import android.view.SurfaceControlViewHost
import android.view.ViewGroup
import android.view.WindowManager
import android.window.InputTransferToken
import com.longbridge.nsh.NshHostReply
import org.agentos.genui.CardGround
import org.agentos.genui.InlineRenderContract.ARTIFACT_NOT_FOUND
import org.agentos.genui.InlineRenderContract.ARTIFACT_OUTDATED
import org.agentos.genui.InlineRenderContract.CAPABILITY_VERSION
import org.agentos.genui.InlineRenderContract.KEY_CAPABILITY_VERSION
import org.agentos.genui.InlineRenderContract.KEY_ON_SCREEN
import org.agentos.genui.InlineRenderContract.KEY_REPORTS_TOUCHES
import org.agentos.genui.InlineRenderContract.MOUNT_FAILED
import org.agentos.genui.InlineRenderContract.MSG_CONTENT_SIZE
import org.agentos.genui.InlineRenderContract.MSG_FIRST_FRAME
import org.agentos.genui.InlineRenderContract.MSG_FREE
import org.agentos.genui.InlineRenderContract.MSG_GROUND
import org.agentos.genui.InlineRenderContract.MSG_HOST_ACTION
import org.agentos.genui.InlineRenderContract.MSG_HOST_ACTION_REPLY
import org.agentos.genui.InlineRenderContract.MSG_LONG_PRESS
import org.agentos.genui.InlineRenderContract.MSG_MOUNT
import org.agentos.genui.InlineRenderContract.MSG_MOUNT_ERROR
import org.agentos.genui.InlineRenderContract.MSG_MOUNT_REPLY
import org.agentos.genui.InlineRenderContract.MSG_ON_SCREEN
import org.agentos.genui.InlineRenderContract.MSG_PICTURE
import org.agentos.genui.InlineRenderContract.MSG_PUSH_DATA
import org.agentos.genui.InlineRenderContract.MSG_RELAYOUT
import org.agentos.genui.InlineRenderContract.MSG_RELEASE
import org.agentos.genui.InlineRenderContract.MSG_TAKEN
import org.agentos.genui.InlineRenderContract.MSG_CONTROLS
import org.agentos.genui.InlineRenderContract.MSG_CLICK_CONTROL
import org.agentos.genui.InlineRenderContract.MSG_TAP
import org.agentos.genui.MountIdentity
import org.agentos.genui.RenderTarget
import org.agentos.nshgenui.activation.UserActivationRoot
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Cross-process inline embedding service for Chat, Panels, and Home Feed.
 * Hosts each mounted [NshView] inside an Android [SurfaceControlViewHost] and returns its
 * [SurfaceControlViewHost.SurfacePackage] to the embedding client's `SurfaceView.setChildSurfacePackage`.
 * Every message names its mount ([MountIdentity]) and every answer repeats it, so a view that has
 * moved on to another card can tell a late answer from its own.
 *
 * A presentation has one session, which the view that asks last gets. The view it is taken from is told
 * ([MSG_TAKEN]) and again once it is free ([MSG_FREE]), see [Displaced]: it believed it was showing the card.
 */
class InlineRenderService : Service() {
    private data class EmbeddedHost(
        val mount: MountIdentity,
        val host: SurfaceControlViewHost,
        val root: UserActivationRoot,
        val session: RenderHostSession,
        val replyTo: Messenger?,
    )

    private val embedded = ConcurrentHashMap<String, EmbeddedHost>()
    private val displaced = Displaced<Messenger>()
    private val pendingActions = ConcurrentHashMap<String, NshHostReply>()

    private val handler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            val data = msg.data ?: Bundle()
            if (!CallerAuth.isTrusted(this@InlineRenderService, msg.sendingUid)) {
                Log.w(TAG, "message ${msg.what} from untrusted uid ${msg.sendingUid} refused")
                return
            }
            if (msg.what == MSG_HOST_ACTION_REPLY) return handleHostActionReply(data)
            val mount = MountIdentity.from(data)
            if (mount == null) {
                Log.w(TAG, "message ${msg.what} does not name its mount")
                return
            }
            when (msg.what) {
                MSG_MOUNT -> handleMount(mount, data, msg.replyTo)
                MSG_RELAYOUT -> handleRelayout(mount, data, msg.replyTo)
                MSG_PUSH_DATA -> handlePushData(mount, data, msg.replyTo)
                MSG_GROUND -> handleGround(mount, data, msg.replyTo)
                MSG_ON_SCREEN -> handleOnScreen(mount, msg.replyTo)
                MSG_CLICK_CONTROL -> mountedOrReply(msg.what, mount, msg.replyTo)?.root?.controls?.click(data.getInt("control"))
                MSG_PICTURE -> handlePicture(mount, msg.replyTo)
                MSG_RELEASE -> handleRelease(mount, msg.replyTo)
                else -> replyError(msg.replyTo, msg.what, mount, "UNKNOWN_MESSAGE", "Unknown message ${msg.what}")
            }
        }
    }

    private val messenger = Messenger(handler)

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        embedded.values.forEach(::end)
        embedded.clear()
        super.onDestroy()
    }

    private fun handleMount(mount: MountIdentity, data: Bundle, replyTo: Messenger?) {
        val presentationRef = mount.presentationRef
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

        if (artifactKey.isEmpty() || (hostToken == null && hostInputTransferToken == null)) {
            replyError(replyTo, MSG_MOUNT_REPLY, mount, "INVALID_ARGUMENT", "artifactKey and hostToken are required")
            return
        }
        val artifactDir = CompiledArtifacts.directory(filesDir, artifactKey)
        if (artifactDir == null) {
            val code = if (CompiledArtifacts.outdated(filesDir, artifactKey)) ARTIFACT_OUTDATED else ARTIFACT_NOT_FOUND
            replyError(replyTo, MSG_MOUNT_REPLY, mount, code, "No current artifact: $artifactKey")
            return
        }

        val dm = getSystemService(DisplayManager::class.java)
        val display = dm?.getDisplay(displayId) ?: dm?.getDisplay(Display.DEFAULT_DISPLAY)
        if (display == null) {
            replyError(replyTo, MSG_MOUNT_REPLY, mount, "DISPLAY_UNAVAILABLE", "Target display $displayId unavailable")
            return
        }

        // One session for this presentationRef. A view that mounts again has left its own; any other is told.
        embedded.remove(presentationRef)?.let { previous ->
            end(previous)
            if (previous.replyTo != null && displaced.take(previous.mount, previous.replyTo, by = mount)) {
                sendReply(previous.replyTo, MSG_TAKEN, previous.mount, Bundle())
            }
        }
        displaced.has(mount)

        // NshView takes light or dark from its context, which would otherwise follow the system setting.
        val ground = CardGround.from(data)
        val displayContext = AppearanceContext(createDisplayContext(display), ground.dark)
        val scvh = if (Build.VERSION.SDK_INT >= 35 && hostInputTransferToken != null) {
            SurfaceControlViewHost(displayContext, display, hostInputTransferToken)
        } else {
            @Suppress("DEPRECATION")
            SurfaceControlViewHost(displayContext, display, hostToken!!)
        }
        val root = UserActivationRoot(displayContext).apply { followsFinger = FingerFollowers::has }
        val session = RenderHostSession(
            context = displayContext,
            mountId = mount.key,
            target = RenderTarget(
                presentationRef = presentationRef,
                projectId = projectId,
                projectRevision = projectRevision,
                artifactKey = artifactKey,
                buildId = data.getString("buildId").orEmpty(),
                publication = data.getString("publication").orEmpty().ifEmpty { null },
            ),
            surface = surface,
            ground = ground.argb,
            onScreen = data.getBoolean(KEY_ON_SCREEN, true),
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
                        mount,
                        Bundle().apply {
                            root.takeActivation()?.writeTo(this)
                            putString("actionRequestId", actionRequestId)
                            putString("actionId", actionId)
                            putString("valuesJson", valuesJson)
                        },
                    )
                }
            },
        )
        session.onContentSizePx = { widthPx, heightPx ->
            sendReply(
                replyTo,
                MSG_CONTENT_SIZE,
                mount,
                Bundle().apply {
                    putBoolean("ok", true)
                    putInt("widthPx", widthPx)
                    putInt("heightPx", heightPx)
                },
            )
        }
        session.onFirstFrame = {
            sendReply(replyTo, MSG_FIRST_FRAME, mount, Bundle().apply { putBoolean("ok", true); putInt(KEY_CAPABILITY_VERSION, CAPABILITY_VERSION) })
        }
        session.onRuntimeError = { errMsg ->
            replyError(replyTo, MSG_MOUNT_ERROR, mount, "RUNTIME_ERROR", errMsg)
        }
        if (data.getBoolean(KEY_REPORTS_TOUCHES)) {
            root.onLongPress = { sendReply(replyTo, MSG_LONG_PRESS, mount, Bundle()) }
            root.onTap = { sendReply(replyTo, MSG_TAP, mount, Bundle()) }
        }
        root.onControls = { controls ->
            sendReply(replyTo, MSG_CONTROLS, mount, Bundle().apply {
                putParcelableArrayList("controls", ArrayList(controls.map { it.encode() }))
            })
        }
        root.addView(session.view, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        scvh.setView(root, width, height)
        RenderSessionRegistry.register(session)
        val entry = EmbeddedHost(mount, scvh, root, session, replyTo)
        embedded[presentationRef] = entry

        val mounted = session.mount(artifactDir, paramsJson, grantsJson)
        val surfacePkg = scvh.surfacePackage
        if (!mounted || surfacePkg == null) {
            embedded.remove(presentationRef)
            end(entry)
            free(presentationRef)
            replyError(replyTo, MSG_MOUNT_REPLY, mount, MOUNT_FAILED, session.lastError ?: "SurfacePackage unavailable")
            return
        }

        val cardInputTransferToken = if (Build.VERSION.SDK_INT >= 35) surfacePkg.inputTransferToken else null
        if (cardInputTransferToken != null && hostInputTransferToken != null) {
            // The host window gave the touch away as it began; from here it gets the rest, starting with a new DOWN.
            root.onPageScroll = {
                val givenBack = displayContext.getSystemService(WindowManager::class.java)
                    .transferTouchGesture(cardInputTransferToken, hostInputTransferToken)
                if (!givenBack) Log.i(TAG, "the touch on ${mount.presentationRef} was over before the page could have it")
            }
        }

        val replyBundle = Bundle().apply {
            putBoolean("ok", true)
            putInt(KEY_CAPABILITY_VERSION, CAPABILITY_VERSION)
            putParcelable("surfacePackage", surfacePkg)
        }
        sendReply(replyTo, MSG_MOUNT_REPLY, mount, replyBundle)
    }

    private fun handleRelayout(mount: MountIdentity, data: Bundle, replyTo: Messenger?) {
        val width = data.getInt("width", 0).coerceAtLeast(1)
        val height = data.getInt("height", 0).coerceAtLeast(1)
        val entry = mountedOrReply(MSG_RELAYOUT, mount, replyTo) ?: return
        entry.host.relayout(width, height)
        sendReply(replyTo, MSG_RELAYOUT, mount, Bundle().apply { putBoolean("ok", true) })
    }

    private fun handlePushData(mount: MountIdentity, data: Bundle, replyTo: Messenger?) {
        val dataRevision = data.getLong("dataRevision", 0L)
        val payload = data.getString("dataJson")?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        val entry = mountedOrReply(MSG_PUSH_DATA, mount, replyTo) ?: return
        val delivered = entry.session.pushData(dataRevision, payload)
        sendReply(replyTo, MSG_PUSH_DATA, mount, Bundle().apply { putBoolean("ok", delivered) })
    }

    private fun handleGround(mount: MountIdentity, data: Bundle, replyTo: Messenger?) {
        val entry = mountedOrReply(MSG_GROUND, mount, replyTo) ?: return
        entry.session.standOn(CardGround.from(data))
        sendReply(replyTo, MSG_GROUND, mount, Bundle().apply { putBoolean("ok", true) })
    }

    private fun handleOnScreen(mount: MountIdentity, replyTo: Messenger?) {
        val entry = mountedOrReply(MSG_ON_SCREEN, mount, replyTo) ?: return
        entry.session.comeOnScreen()
        sendReply(replyTo, MSG_ON_SCREEN, mount, Bundle().apply { putBoolean("ok", true) })
    }

    private fun handlePicture(mount: MountIdentity, replyTo: Messenger?) {
        val entry = mountedOrReply(MSG_PICTURE, mount, replyTo) ?: return
        CardPicture.take(entry.root, handler) { picture ->
            sendReply(replyTo, MSG_PICTURE, mount, Bundle().apply {
                putBoolean("ok", picture != null)
                if (picture != null) putParcelable("picture", picture)
            })
        }
    }

    /** What [mount] shows, or null after answering that it has ended or was replaced. */
    private fun mountedOrReply(what: Int, mount: MountIdentity, replyTo: Messenger?): EmbeddedHost? {
        val entry = embedded[mount.presentationRef]
        when {
            entry == null -> replyError(replyTo, what, mount, "VIEW_NOT_MOUNTED", "No embedded host for ${mount.presentationRef}")
            entry.mount != mount -> sendReply(replyTo, what, mount, Bundle().apply { putBoolean("ok", true); putBoolean("ignoredStale", true) })
            else -> return entry
        }
        return null
    }

    private fun handleHostActionReply(data: Bundle) {
        val actionRequestId = data.getString("actionRequestId").orEmpty()
        val reply = pendingActions.remove(actionRequestId) ?: return
        if (data.getBoolean("ok", false)) {
            val resultJson = data.getString("resultJson").orEmpty()
            reply.resolve(mapOf("ok" to true, "result" to resultJson))
        } else {
            val code = data.getString("code", "ACTION_FAILED")
            Log.i(TAG, "card action refused: $code ${data.getString("message").orEmpty()}")
            // A rejection is one string; scripts compare it, so it is the code and not the explanation.
            reply.reject(code)
        }
    }

    private fun handleRelease(mount: MountIdentity, replyTo: Messenger?) {
        val current = embedded[mount.presentationRef]
        if (current?.mount == mount && embedded.remove(mount.presentationRef, current)) {
            end(current)
            free(mount.presentationRef)
        }
        displaced.leaves(mount)
        sendReply(replyTo, MSG_RELEASE, mount, Bundle().apply { putBoolean("ok", true) })
    }

    /** Nobody shows [presentationRef] any more: the views it was taken from may have it back. */
    private fun free(presentationRef: String) {
        for ((taken, view) in displaced.free(presentationRef)) sendReply(view, MSG_FREE, taken, Bundle())
    }

    private fun end(entry: EmbeddedHost) {
        RenderSessionRegistry.unregister(entry.session)
        entry.session.destroy()
        runCatching { entry.host.release() }
    }

    private fun replyError(replyTo: Messenger?, what: Int, mount: MountIdentity, code: String, message: String) {
        sendReply(
            replyTo,
            what,
            mount,
            Bundle().apply {
                putBoolean("ok", false)
                putString("code", code)
                putString("message", message)
            },
        )
    }

    private fun sendReply(replyTo: Messenger?, what: Int, mount: MountIdentity, bundle: Bundle) {
        if (what == MSG_MOUNT_REPLY) HostRestart.answered(mount.key)
        if (replyTo == null) return
        mount.writeTo(bundle)
        runCatching {
            val m = Message.obtain(null, what)
            m.data = bundle
            replyTo.send(m)
        }
    }

    private companion object {
        const val TAG = "InlineRenderService"
    }
}

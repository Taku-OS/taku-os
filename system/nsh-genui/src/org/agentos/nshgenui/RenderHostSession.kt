package org.agentos.nshgenui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import com.longbridge.nsh.NshHostReply
import com.longbridge.nsh.NshView
import kotlin.math.abs
import kotlin.math.ceil
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Owns one mounted [NshView] instance bound to a single `presentationRef`.
 * Applies Taku's capability policy, QuickJS VM limits, per-target storage isolation,
 * TakuOS theme overrides, and standard `taku.*` host channels.
 */
internal class RenderHostSession(
    private val context: Context,
    val presentationRef: String,
    val artifactKey: String,
    val projectId: String,
    val projectRevision: Long,
    val surface: String,
    private val onActionRequest: ((JSONObject, NshHostReply) -> Unit)? = null,
) {
    val mountId: String = "mnt-${System.nanoTime()}"
    val view: NshView = NshView(context)
    private val main = Handler(Looper.getMainLooper())
    private val destroyed = AtomicBoolean(false)
    private val firstFrameRendered = AtomicBoolean(false)
    @Volatile var firstFrameMs: Long = -1L
        private set
    @Volatile var mountOutcome: String = "mounting"
        private set
    @Volatile var lastError: String? = null
        private set
    @Volatile var stateRevision: Long = 0L
        private set
    private val readableState = AtomicReference<JSONObject>(JSONObject())
    private val operations = AtomicReference<JSONArray>(JSONArray())
    private val pendingDispatches = ConcurrentHashMap<String, CompletableFuture<JSONObject>>()
    private val loadStartElapsedMs = SystemClock.elapsedRealtime()
    @Volatile var onContentHeightPx: ((Int) -> Unit)? = null
    @Volatile var onRuntimeError: ((String) -> Unit)? = null
    private var lastReportedHeightPx = 0
    private var layoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
    private val measureRunnable = Runnable { reportContentHeightIfChanged() }

    private val draftFile: File = run {
        val dir = File(context.filesDir, "genui-drafts")
        dir.mkdirs()
        File(dir, "${safeKey(presentationRef)}.json")
    }

    fun mount(
        artifactDir: File,
        launchParams: JSONObject?,
        grantedCapabilities: JSONObject?,
    ): Boolean {
        if (destroyed.get()) return false
        val bundleFile = File(artifactDir, "bundle.js")
        if (!bundleFile.isFile) {
            mountOutcome = "failed"
            lastError = "Compiled bundle missing for $artifactKey"
            return false
        }

        // 1. Apply explicit capability policy & QuickJS resource limits BEFORE loading.
        val grantsJson = CompilerQuotas.sanitizeGrantedCapabilities(grantedCapabilities)
        view.setGrantedCapabilities(grantsJson)
        view.setLimits(
            VM_HEAP_MB,
            VM_STACK_KB,
            VM_LOAD_MS,
            VM_CALL_MS,
            VM_MAX_NODES,
        )

        // 2. Scope persistent nsh/storage strictly to this presentation target.
        val storageDir = File(File(context.filesDir, "genui-storage"), safeKey(presentationRef))
        storageDir.mkdirs()
        view.setStorageDirectory(storageDir)

        // 3. Apply TakuOS design tokens as base theme overrides.
        loadTakuThemeCssVars()?.let { cssVarsJson ->
            runCatching { view.setThemeOverrides(cssVarsJson) }
        }

        // 4. Bind launch params (`host.params`).
        val params = JSONObject()
        if (launchParams != null) {
            val keys = launchParams.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                params.put(k, launchParams.opt(k))
            }
        }
        params.put("presentationRef", presentationRef)
        params.put("projectId", projectId)
        params.put("projectRevision", projectRevision)
        params.put("surface", surface)
        view.setParams(params)

        // 5. Register standard Taku host channels (`nsh/host`).
        view.setErrorListener { message ->
            lastError = message
            if (!firstFrameRendered.get()) {
                mountOutcome = "failed"
            }
            onRuntimeError?.invoke(message)
        }
        view.handle("taku.ready") { data, reply ->
            val obj = toJsonObject(data)
            obj.optJSONObject("state")?.let {
                readableState.set(it)
                stateRevision = obj.optLong("stateRevision", stateRevision + 1)
            }
            obj.optJSONArray("operations")?.let { operations.set(it) }
            reply.resolve(mapOf("ok" to true, "mountId" to mountId))
        }
        view.handle("taku.state") { data, reply ->
            val obj = toJsonObject(data)
            val nextState = obj.optJSONObject("state") ?: obj
            readableState.set(nextState)
            stateRevision = obj.optLong("stateRevision", stateRevision + 1)
            obj.optJSONArray("operations")?.let { operations.set(it) }
            reply.resolve(mapOf("ok" to true, "stateRevision" to stateRevision))
        }
        view.handle("taku.op.result") { data, reply ->
            val obj = toJsonObject(data)
            val reqId = obj.optString("requestId")
            pendingDispatches.remove(reqId)?.complete(obj)
            reply.resolve(mapOf("ok" to true))
        }
        view.handle("taku.draft.read") { _, reply ->
            val content = runCatching {
                if (draftFile.isFile) draftFile.readText(StandardCharsets.UTF_8) else "{}"
            }.getOrDefault("{}")
            reply.resolve(mapOf("ok" to true, "draftJson" to content))
        }
        view.handle("taku.draft.write") { data, reply ->
            val obj = toJsonObject(data)
            runCatching {
                draftFile.writeText(obj.toString(), StandardCharsets.UTF_8)
                reply.resolve(mapOf("ok" to true))
            }.onFailure { err ->
                reply.reject("DRAFT_WRITE_FAILED: ${err.message}")
            }
        }
        view.handle("taku.action") { data, reply ->
            val obj = toJsonObject(data)
            val handler = onActionRequest
            if (handler != null) {
                handler(obj, reply)
            } else {
                reply.reject("HOST_ACTION_BRIDGE_UNAVAILABLE")
            }
        }

        // 6. Observe actual first drawn interactive frame.
        view.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (destroyed.get()) {
                    view.viewTreeObserver.removeOnPreDrawListener(this)
                    return true
                }
                if (view.width > 0 && view.height > 0 && firstFrameRendered.compareAndSet(false, true)) {
                    view.viewTreeObserver.removeOnPreDrawListener(this)
                    Choreographer.getInstance().postFrameCallback {
                        if (!destroyed.get() && lastError == null) {
                            firstFrameMs = SystemClock.elapsedRealtime() - loadStartElapsedMs
                            mountOutcome = "mounted"
                            scheduleContentHeightReport()
                        }
                    }
                }
                return true
            }
        })
        val listener = ViewTreeObserver.OnGlobalLayoutListener {
            if (!destroyed.get() && firstFrameRendered.get()) {
                scheduleContentHeightReport()
            }
        }
        layoutListener = listener
        view.viewTreeObserver.addOnGlobalLayoutListener(listener)

        // 7. Load compiled local JS bundle with sibling source map and assets/.
        val ok = view.loadBundleFile(bundleFile)
        if (!ok) {
            mountOutcome = "failed"
            if (lastError == null) lastError = "NshView.loadBundleFile returned false"
        }
        return ok
    }

    fun pushData(dataRevision: Long, data: JSONObject): Boolean {
        if (destroyed.get()) return false
        val envelope = JSONObject()
            .put("dataRevision", dataRevision)
            .put("data", data)
        return view.send("taku.data", envelope)
    }

    fun dispatchOperation(
        requestId: String,
        operationId: String,
        args: JSONObject,
        timeoutMs: Long = 5000L,
    ): JSONObject {
        if (destroyed.get() || mountOutcome != "mounted") {
            return JSONObject()
                .put("ok", false)
                .put("code", "VIEW_NOT_MOUNTED")
                .put("message", "Presentation is not mounted (state=$mountOutcome)")
        }
        val future = CompletableFuture<JSONObject>()
        pendingDispatches[requestId] = future
        val sent = view.send(
            "taku.operation",
            JSONObject()
                .put("requestId", requestId)
                .put("operationId", operationId)
                .put("args", args),
        )
        if (!sent) {
            pendingDispatches.remove(requestId)
            return JSONObject()
                .put("ok", false)
                .put("code", "DISPATCH_FAILED")
                .put("message", "Unable to deliver operation to NshView")
        }
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            pendingDispatches.remove(requestId)
            JSONObject()
                .put("ok", false)
                .put("code", "OPERATION_TIMEOUT")
                .put("message", "Operation $operationId did not reply within ${timeoutMs}ms")
        }
    }

    fun snapshot(): JSONObject = JSONObject()
        .put("presentationRef", presentationRef)
        .put("mountId", mountId)
        .put("projectId", projectId)
        .put("projectRevision", projectRevision)
        .put("artifactKey", artifactKey)
        .put("surface", surface)
        .put("mountOutcome", mountOutcome)
        .put("visible", !destroyed.get() && view.isShown && firstFrameRendered.get())
        .put("firstFrameMs", firstFrameMs)
        .put("stateRevision", stateRevision)
        .put("state", readableState.get())
        .put("operations", operations.get())
        .put("error", lastError ?: JSONObject.NULL)

    private fun scheduleContentHeightReport() {
        main.removeCallbacks(measureRunnable)
        main.postDelayed(measureRunnable, 48L)
    }

    private fun reportContentHeightIfChanged() {
        if (destroyed.get()) return
        val cb = onContentHeightPx ?: return
        val measured = computeContentHeightPx()
        if (measured <= 0) return
        val hostH = view.height
        if (abs(measured - hostH) < 4) {
            lastReportedHeightPx = hostH
            return
        }
        if (abs(measured - lastReportedHeightPx) >= 4) {
            lastReportedHeightPx = measured
            cb(measured)
        }
    }

    private fun computeContentHeightPx(): Int {
        val hostH = view.height
        if (hostH <= 0 || view.childCount == 0) return 0
        val density = context.resources.displayMetrics.density
        val maxSymPadPx = (24f * density).toInt()
        val safetyPadPx = ceil(2f * density).toInt()

        // Depth 0 inside NshView is NshView's full-viewport root screen Box.
        var maxBottom = 0
        var matchedHostFlex = false
        for (i in 0 until view.childCount) {
            val screenChild = view.getChildAt(i)
            if (screenChild.visibility == View.GONE) continue
            val rootGroup = screenChild as? ViewGroup
            if (rootGroup != null && rootGroup.childCount > 0 && abs(screenChild.bottom - hostH) <= 2) {
                for (j in 0 until rootGroup.childCount) {
                    val appRoot = rootGroup.getChildAt(j)
                    if (appRoot.visibility == View.GONE) continue
                    val appTop = screenChild.top + appRoot.top
                    val appBottom = screenChild.top + appRoot.bottom
                    if (appBottom <= appTop) continue
                    if (appRoot is ViewGroup && appRoot.childCount > 0 && abs(appBottom - hostH) <= 2) {
                        // Full-height container (e.g. flex-1 TakuSurface, or an already-fitted root card):
                        // measure its actual children + bottom padding so we never grow past real content.
                        var innerMaxBottom = 0
                        var firstChildTop = Int.MAX_VALUE
                        for (k in 0 until appRoot.childCount) {
                            val item = appRoot.getChildAt(k)
                            if (item.visibility == View.GONE || item.height <= 0) continue
                            innerMaxBottom = maxOf(innerMaxBottom, appTop + item.bottom)
                            firstChildTop = minOf(firstChildTop, item.top)
                        }
                        if (innerMaxBottom > 0) {
                            val pad = if (appRoot.paddingBottom > 0) {
                                appRoot.paddingBottom
                            } else if (firstChildTop < Int.MAX_VALUE) {
                                firstChildTop.coerceIn(0, maxSymPadPx)
                            } else {
                                0
                            }
                            val contentFit = innerMaxBottom + pad
                            if (contentFit <= hostH) {
                                matchedHostFlex = true
                                maxBottom = maxOf(maxBottom, contentFit)
                                continue
                            }
                        }
                        matchedHostFlex = true
                    }
                    maxBottom = maxOf(maxBottom, appBottom)
                }
            } else if (screenChild.bottom > screenChild.top) {
                maxBottom = maxOf(maxBottom, screenChild.bottom)
            }
        }
        if (maxBottom <= 0) return 0
        // Never add safetyPadPx on top of a container that already matched hostH (prevents +2dp feedback creep).
        return if (matchedHostFlex) maxBottom else maxBottom + safetyPadPx
    }

    fun destroy() {
        if (!destroyed.compareAndSet(false, true)) return
        main.removeCallbacks(measureRunnable)
        layoutListener?.let { listener ->
            if (view.viewTreeObserver.isAlive) {
                view.viewTreeObserver.removeOnGlobalLayoutListener(listener)
            }
        }
        layoutListener = null
        onContentHeightPx = null
        onRuntimeError = null
        mountOutcome = "closed"
        pendingDispatches.values.forEach { it.cancel(true) }
        pendingDispatches.clear()
        val task = Runnable { runCatching { view.destroy() } }
        if (Looper.myLooper() == Looper.getMainLooper()) task.run() else main.post(task)
    }

    private fun loadTakuThemeCssVars(): String? = runCatching {
        val raw = context.assets.open("taku-ui/tokens.json").use { it.readBytes().toString(StandardCharsets.UTF_8) }
        val root = JSONObject(raw)
        val cssVars = root.optJSONObject("cssVars") ?: return null
        JSONObject().put("cssVars", cssVars).toString()
    }.getOrNull()

    private fun toJsonObject(data: Any?): JSONObject = when (data) {
        is JSONObject -> data
        is Map<*, *> -> JSONObject(data)
        is String -> runCatching { JSONObject(data) }.getOrDefault(JSONObject().put("value", data))
        else -> JSONObject()
    }

    companion object {
        private const val VM_HEAP_MB = 32
        private const val VM_STACK_KB = 512
        private const val VM_LOAD_MS = 2000
        private const val VM_CALL_MS = 500
        private const val VM_MAX_NODES = 4096

        internal fun safeKey(raw: String): String =
            raw.replace(Regex("[^A-Za-z0-9._-]"), "_").take(96).ifBlank { "default" }
    }
}

internal object RenderSessionRegistry {
    private val sessions = ConcurrentHashMap<String, RenderHostSession>()

    fun register(session: RenderHostSession) {
        sessions.put(session.presentationRef, session)?.destroy()
    }

    fun get(presentationRef: String): RenderHostSession? = sessions[presentationRef]

    fun unregister(presentationRef: String, session: RenderHostSession) {
        sessions.remove(presentationRef, session)
    }

    fun close(presentationRef: String): Boolean {
        val existing = sessions.remove(presentationRef) ?: return false
        existing.destroy()
        return true
    }

    fun list(): JSONArray {
        val arr = JSONArray()
        sessions.values.forEach { arr.put(it.snapshot()) }
        return arr
    }
}

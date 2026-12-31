package org.agentos.nshgenui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewTreeObserver
import com.longbridge.nsh.NshHostReply
import com.longbridge.nsh.NshView
import kotlin.math.abs
import org.agentos.genui.CardGround
import org.agentos.genui.RenderTarget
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
 * TakuOS theme overrides and fonts, the state the target was left in, and standard `taku.*` host channels.
 */
internal class RenderHostSession(
    private val context: Context,
    /** The version this shows, as its caller names it. */
    override val target: RenderTarget,
    val surface: String,
    /** The color behind the card, which the project has not drawn. */
    ground: Int = 0,
    /** Whether the user has the card before them; one that is only prepared plays no entrance yet. */
    private var onScreen: Boolean = true,
    val mountId: String = "mnt-${System.nanoTime()}",
    private val onActionRequest: ((JSONObject, NshHostReply) -> Unit)? = null,
) : MountedProject {
    val presentationRef: String get() = target.presentationRef
    val artifactKey: String get() = target.artifactKey
    private val projectId: String get() = target.projectId
    private val projectRevision: Long get() = target.projectRevision
    val view: NshView = ProjectView(context)
    private val main = Handler(Looper.getMainLooper())
    private val destroyed = AtomicBoolean(false)
    @Volatile private var firstFrameRendered = false
    var ground: Int = ground
        private set
    @Volatile var firstFrameMs: Long = -1L
        private set
    @Volatile var mountOutcome: String = "mounting"
        private set
    override val isMounted: Boolean get() = !destroyed.get() && mountOutcome == "mounted"
    @Volatile var lastError: String? = null
        private set
    @Volatile var stateRevision: Long = 0L
    /** The state the card was shown with, before what the user had set was put in its place; see [CardStates.restore]. */
    @Volatile private var publishedState = ""
        private set
    private val readableState = AtomicReference<JSONObject>(JSONObject())
    private val states = CardStates.get(context.filesDir)
    private val operations = AtomicReference<JSONArray>(JSONArray())
    private val pendingDispatches = ConcurrentHashMap<String, CompletableFuture<JSONObject>>()
    private val loadStartElapsedMs = SystemClock.elapsedRealtime()
    /** The width and height the content takes, in pixels. */
    @Volatile var onContentSizePx: ((Int, Int) -> Unit)? = null
    @Volatile var onRuntimeError: ((String) -> Unit)? = null
    @Volatile var onFirstFrame: (() -> Unit)? = null
    private var lastReportedHeightPx = 0
    private var lastReportedWidthPx = 0
    private val firstFrame = FirstFrameWatch(view, main, { this.ground }, ::onDrawn)
    private var layoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
    private val measureRunnable = Runnable { reportContentSizeIfChanged() }

    init {
        view.setBackgroundColor(ground)
    }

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

        // 3. Apply the design system's tokens. Without them every class of taku-ui is unknown, so a card
        // that cannot have them does not mount.
        try {
            view.setThemeOverrides(context.assets.open("taku-ui/tokens.json").use { it.readBytes().toString(StandardCharsets.UTF_8) })
        } catch (e: Exception) {
            mountOutcome = "failed"
            lastError = "Taku theme is unavailable: ${e.message}"
            return false
        }
        // A card without them is still readable in the system's.
        runCatching { CardFonts.registerIn(view, context.assets) }.onFailure { Log.w(TAG, "card fonts are unavailable: ${it.message}") }

        // 4. Bind launch params (`host.params`), with the state this presentation was left in.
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
        params.put("entered", RenderSessionRegistry.hasShown(this))
        params.put("onScreen", onScreen)
        publishedState = CardStates.stateOf(params)
        states.restore(presentationRef, projectId, params)?.let { saved ->
            readableState.set(saved.state)
            stateRevision = saved.revision
        }
        view.setParams(params)

        // 5. Register standard Taku host channels (`nsh/host`).
        view.setErrorListener { message ->
            lastError = message
            if (mountOutcome != "mounted") mountOutcome = "failed"
            onRuntimeError?.invoke(message)
        }
        view.handle("taku.ready") { data, reply ->
            val obj = toJsonObject(data)
            // What the card shows, not what the user set: it can be read, but is not kept.
            obj.optJSONObject("state")?.let { onStateReported(it, obj) }
            obj.optJSONArray("operations")?.let { operations.set(it) }
            reply.resolve(mapOf("ok" to true, "mountId" to mountId))
        }
        view.handle("taku.state") { data, reply ->
            // The next session of this presentation may have reported already.
            if (destroyed.get()) return@handle
            val obj = toJsonObject(data)
            val state = obj.optJSONObject("state") ?: obj
            onStateReported(state, obj)
            states.save(presentationRef, projectId, projectRevision, stateRevision, state, publishedState)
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

        // 6. Watch for the first frame that has something of the project in it.
        firstFrame.start()
        val listener = ViewTreeObserver.OnGlobalLayoutListener {
            if (!destroyed.get() && firstFrameRendered) {
                scheduleContentSizeReport()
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

    private fun onStateReported(state: JSONObject, report: JSONObject) {
        readableState.set(state)
        stateRevision = report.optLong("stateRevision", stateRevision + 1)
    }

    private fun onDrawn() {
        if (destroyed.get() || lastError != null) return
        firstFrameRendered = true
        firstFrameMs = SystemClock.elapsedRealtime() - loadStartElapsedMs
        mountOutcome = "mounted"
        rememberShown()
        // Before the word that it has drawn, so its frame is on the way to that size when the card comes out.
        reportContentSizeIfChanged()
        onFirstFrame?.invoke()
        scheduleContentSizeReport()
    }

    /** What the card is shown on now. It stays as it is, in the colors of that appearance. */
    fun standOn(next: CardGround) {
        if (destroyed.get()) return
        if (context is AppearanceContext && context.appear(next.dark)) view.dispatchConfigurationChanged(context.resources.configuration)
        ground = next.argb
        view.setBackgroundColor(next.argb)
    }

    /** The user has turned to the page this card was prepared on: what is new about it is played now. */
    fun comeOnScreen() {
        if (destroyed.get() || onScreen) return
        onScreen = true
        view.send("taku.onScreen", JSONObject())
        rememberShown()
    }

    private fun rememberShown() {
        if (onScreen && firstFrameRendered) RenderSessionRegistry.shown(this)
    }

    fun pushData(dataRevision: Long, data: JSONObject): Boolean {
        if (destroyed.get()) return false
        val envelope = JSONObject()
            .put("dataRevision", dataRevision)
            .put("data", data)
        return view.send("taku.data", envelope)
    }

    /** Gives [operationId] to the script, whose answer [awaitOperation] waits for. Null when the view did not take it. */
    fun startOperation(requestId: String, operationId: String, args: JSONObject): CompletableFuture<JSONObject>? {
        val answer = CompletableFuture<JSONObject>()
        pendingDispatches[requestId] = answer
        val sent = view.send(
            "taku.operation",
            JSONObject()
                .put("requestId", requestId)
                .put("operationId", operationId)
                .put("args", args),
        )
        if (sent) return answer
        pendingDispatches.remove(requestId, answer)
        return null
    }

    /** What the script says to [requestId]. Not for the render thread, on which that arrives. */
    fun awaitOperation(requestId: String, answer: CompletableFuture<JSONObject>, timeoutMs: Long = 5000L): JSONObject = try {
        answer.get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (_: Exception) {
        JSONObject()
            .put("ok", false)
            .put("code", "OPERATION_TIMEOUT")
            .put("message", "Operation $requestId did not reply within ${timeoutMs}ms")
    } finally {
        pendingDispatches.remove(requestId, answer)
    }

    fun snapshot(): JSONObject = JSONObject()
        .put("presentationRef", presentationRef)
        .put("mountId", mountId)
        .put("projectId", projectId)
        .put("projectRevision", projectRevision)
        .put("artifactKey", artifactKey)
        .put("buildId", target.buildId)
        .put("publication", target.publication.orEmpty())
        .put("surface", surface)
        .put("mountOutcome", mountOutcome)
        .put("visible", !destroyed.get() && view.isShown && firstFrameRendered)
        .put("firstFrameMs", firstFrameMs)
        .put("stateRevision", stateRevision)
        .put("state", readableState.get())
        .put("operations", operations.get())
        .put("error", lastError ?: JSONObject.NULL)

    private fun scheduleContentSizeReport() {
        main.removeCallbacks(measureRunnable)
        main.postDelayed(measureRunnable, 48L)
    }

    private fun reportContentSizeIfChanged() {
        if (destroyed.get()) return
        val cb = onContentSizePx ?: return
        val screens = (0 until view.childCount).map(view::getChildAt).filter { it.visibility != View.GONE }
        val density = context.resources.displayMetrics.density
        val height = ContentHeight.of(screens.map(ContentHeight::frame), view.height, density)
        val width = ContentWidth.of(screens.map(ContentWidth::frame), view.width, density)
        if (height <= 0 || width <= 0) return
        val fits = abs(height - view.height) < 4
        val heightChanged = !fits && abs(height - lastReportedHeightPx) >= 4
        val widthChanged = width != lastReportedWidthPx
        lastReportedHeightPx = if (fits) view.height else if (heightChanged) height else lastReportedHeightPx
        lastReportedWidthPx = width
        if (heightChanged || widthChanged) cb(width, height)
    }

    override fun destroy() {
        if (!destroyed.compareAndSet(false, true)) return
        main.removeCallbacks(measureRunnable)
        firstFrame.stop()
        layoutListener?.let { listener ->
            if (view.viewTreeObserver.isAlive) {
                view.viewTreeObserver.removeOnGlobalLayoutListener(listener)
            }
        }
        layoutListener = null
        onContentSizePx = null
        onRuntimeError = null
        onFirstFrame = null
        mountOutcome = "closed"
        pendingDispatches.values.forEach { it.cancel(true) }
        pendingDispatches.clear()
        states.flush(presentationRef)
        val task = Runnable { runCatching { view.destroy() } }
        if (Looper.myLooper() == Looper.getMainLooper()) task.run() else main.post(task)
    }

    private fun toJsonObject(data: Any?): JSONObject = when (data) {
        is JSONObject -> data
        is Map<*, *> -> JSONObject(data)
        is String -> runCatching { JSONObject(data) }.getOrDefault(JSONObject().put("value", data))
        else -> JSONObject()
    }

    companion object {
        private const val TAG = "RenderHostSession"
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
    private const val MAX_SHOWN = 256
    private val main = Handler(Looper.getMainLooper())
    private val sessions = MountedProjects<RenderHostSession>(RenderThread({ Looper.myLooper() == Looper.getMainLooper() }, { main.post(it) }))

    /**
     * Which project each presentation has shown the user since this process started. A card is mounted again whenever it
     * scrolls in or moves to another surface; it plays its entrance the first time only.
     */
    private val shown = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, String>) = size > MAX_SHOWN
    }

    fun hasShown(session: RenderHostSession): Boolean = synchronized(shown) { shown[session.presentationRef] == session.artifactKey }

    fun shown(session: RenderHostSession) {
        synchronized(shown) { shown[session.presentationRef] = session.artifactKey }
    }

    fun register(session: RenderHostSession) = sessions.register(session)

    fun get(presentationRef: String): RenderHostSession? = sessions.get(presentationRef)

    fun unregister(session: RenderHostSession) = sessions.unregister(session)

    fun close(presentationRef: String): Boolean = sessions.close(presentationRef)

    fun sendIfCurrent(target: RenderTarget, send: (RenderHostSession) -> Boolean): Delivery = sessions.sendIfCurrent(target, send)

    fun list(): JSONArray {
        val arr = JSONArray()
        sessions.all().forEach { arr.put(it.snapshot()) }
        return arr
    }
}

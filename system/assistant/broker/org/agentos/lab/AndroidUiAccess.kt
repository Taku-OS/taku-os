package org.agentos.lab

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.graphics.Point
import android.graphics.Rect
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlin.math.hypot
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.system.exitProcess
import org.json.JSONArray
import org.json.JSONObject

/**
 * Android UI Access: owns target window selection, normalized semantic trees, live Android-node
 * actions, shared `UiAutomation` lifecycle, and `FLAG_SECURE` / sensitive-node protection checks.
 *
 * All `AccessibilityNodeInfo` and `AccessibilityWindowInfo` objects stay inside the short-lived
 * helper process. Broker-issued typed [Target] capabilities distinguish Agent-controlled workspaces,
 * standalone Shortcut runs, and Recorder sessions so general inspection requests can never inspect
 * a Recorder-owned or user-controlled workspace.
 */
object AndroidUiAccess {
    private const val MAX_INSPECT_BYTES = 24 * 1024
    private const val MAX_ACTION_SNAPSHOT_BYTES = 48 * 1024
    private const val MAX_NODES = 200
    private const val MAX_VISITED = 800
    private const val MAX_DEPTH = 32
    private const val MAX_STRING = 512
    private const val MAX_HELPER_REQUEST_BYTES = 32 * 1024
    private val helperExitReserve = TimeUnit.MILLISECONDS.toNanos(100)
    @Volatile
    private var stoppingHelper: Process? = null

    /**
     * Broker-issued capability binding one authorized lease, subject kind, and expected package.
     * Constructors are internal so callers outside the Broker cannot forge a target.
     */
    sealed class Target {
        abstract val subjectId: String
        abstract val screenKey: String
        abstract val generation: String
        abstract val allocationId: String
        abstract val displayId: Int
        abstract val userId: Int
        abstract val controlRevision: Long
        abstract val policyRevision: Long
        abstract val expectedPackage: String

        fun screenJson(): JSONObject = JSONObject()
            .put("threadId", subjectId)
            .put("screenKey", screenKey)
            .put("generation", generation)
            .put("allocationId", allocationId)
            .put("displayId", displayId)
            .put("controlRevision", controlRevision)

        internal data class AgentWorkspace(
            override val subjectId: String,
            val turnId: String,
            override val screenKey: String,
            override val generation: String,
            override val allocationId: String,
            override val displayId: Int,
            override val userId: Int,
            override val controlRevision: Long,
            override val policyRevision: Long,
            override val expectedPackage: String,
        ) : Target()

        internal data class StandaloneShortcut(
            override val subjectId: String,
            override val screenKey: String,
            override val generation: String,
            override val allocationId: String,
            override val displayId: Int,
            override val userId: Int,
            override val controlRevision: Long,
            override val policyRevision: Long,
            override val expectedPackage: String,
        ) : Target()

        internal data class RecorderSession(
            override val subjectId: String,
            val recordingId: String,
            override val screenKey: String,
            override val generation: String,
            override val allocationId: String,
            override val displayId: Int,
            override val userId: Int,
            override val controlRevision: Long,
            override val policyRevision: Long,
            override val expectedPackage: String,
        ) : Target()
    }

    internal data class SnapshotResult(
        val rawInspectJson: JSONObject,
        val snapshot: ShortcutMatcher.Snapshot,
    )

    internal sealed class ActResult {
        data class Acknowledged(val windowId: Int, val nodeId: Int) : ActResult()
        data class Pending(val timeoutCode: String) : ActResult()
        data class Failed(val code: String) : ActResult()
        data class OutcomeUnknown(val code: String = "ACTION_OUTCOME_UNKNOWN") : ActResult()
    }

    internal interface LiveWatcher {
        @Throws(Exception::class)
        fun inspect(expectedPackage: String, deadlineNanos: Long): SnapshotResult

        fun safeSidekickFocus(expectedPackage: String, deadlineNanos: Long): Boolean = false

        fun close()
    }

    internal interface Backend {
        @Throws(Exception::class)
        fun snapshot(target: Target, deadlineNanos: Long, includeActions: Boolean): SnapshotResult

        @Throws(Exception::class)
        fun act(
            target: Target,
            step: ShortcutDefinition.Step,
            inputValue: String?,
            deadlineNanos: Long,
            beforeCommit: (windowId: Int, nodeId: Int) -> Boolean,
        ): ActResult

        @Throws(Exception::class)
        fun startLiveWatch(onEvent: (JSONObject) -> Unit): LiveWatcher =
            throw IOException("LIVE_RECORDING_UNAVAILABLE")
    }

    internal val DEVICE_BACKEND: Backend = object : Backend {
        override fun snapshot(target: Target, deadlineNanos: Long, includeActions: Boolean): SnapshotResult {
            val raw = captureRaw(target.screenJson(), target.expectedPackage, deadlineNanos, includeActions)
            return SnapshotResult(raw, ShortcutMatcher.Snapshot.fromInspectJson(raw))
        }

        override fun act(
            target: Target,
            step: ShortcutDefinition.Step,
            inputValue: String?,
            deadlineNanos: Long,
            beforeCommit: (windowId: Int, nodeId: Int) -> Boolean,
        ): ActResult = performAction(target, step, inputValue, deadlineNanos, beforeCommit)

        override fun startLiveWatch(onEvent: (JSONObject) -> Unit): LiveWatcher =
            openLiveWatcher(onEvent)
    }

    /** Read-only adapter preserving `PhoneUiInspector.capture`'s exact `taku.ui-inspect/1` contract. */
    @JvmStatic
    @Throws(Exception::class)
    fun captureInspectorSnapshot(screen: JSONObject, packageName: String, deadlineNanos: Long): JSONObject =
        captureRaw(screen, packageName, deadlineNanos, includeActions = false)

    @Throws(Exception::class)
    private fun captureRaw(
        screen: JSONObject,
        packageName: String,
        deadlineNanos: Long,
        includeActions: Boolean,
    ): JSONObject {
        val maxBytes = if (includeActions) MAX_ACTION_SNAPSHOT_BYTES else MAX_INSPECT_BYTES
        val lock = PhoneTextInput.AUTOMATION_LOCK
        val available = deadlineNanos - System.nanoTime()
        if (available <= 0 || !lock.tryLock(available, TimeUnit.NANOSECONDS)) fail("UI_INSPECT_BUSY")
        try {
            if (stoppingHelper?.isAlive == true) fail("UI_INSPECT_BUSY")
            stoppingHelper = null
            if (System.nanoTime() >= deadlineNanos) fail("UI_INSPECT_TIMEOUT")
            val helper = startHelper()
            try {
                val read = FutureTask { helper.inputStream.use { it.readNBytes(maxBytes + 1) } }
                Thread(read, "android-ui-access-output").apply { isDaemon = true }.start()
                helper.outputStream.use {
                    val waitBudgetMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()).minus(900L).coerceIn(0L, 1_500L)
                    val req = JSONObject()
                        .put("mode", "snapshot")
                        .put("screen", screen)
                        .put("packageName", packageName)
                        .put("includeActions", includeActions)
                        .put("maxWaitMs", waitBudgetMs)
                    it.write(req.toString().toByteArray(StandardCharsets.UTF_8))
                }
                val remaining = deadlineNanos - System.nanoTime() - helperExitReserve
                if (remaining <= 0 || !helper.waitFor(remaining, TimeUnit.NANOSECONDS)) fail("UI_INSPECT_TIMEOUT")
                val bytes = read.get((deadlineNanos - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
                if (helper.exitValue() != 0 || bytes.size > maxBytes) fail("UI_INSPECT_UNAVAILABLE")
                val reply = JSONObject(String(bytes, StandardCharsets.UTF_8))
                if (reply.optBoolean("ok")) return reply.getJSONObject("result")
                fail(mapSnapshotError(reply.optString("code")))
            } finally {
                stopHelper(helper, deadlineNanos)
            }
        } catch (_: TimeoutException) {
            fail("UI_INSPECT_TIMEOUT")
        } finally {
            lock.unlock()
        }
    }

    /**
     * Two-phase prepare/commit live node action.
     *
     * Phase 1 (prepare): Helper checks window protection, evaluates the step with [ShortcutMatcher],
     * locates the unique live node, and emits `{"phase":"ready","windowId":...,"nodeId":...}`.
     * Phase 2 (commit): Broker invokes [beforeCommit] (rechecking ledger/owner/cancellation and
     * persisting the uncertain dispatch marker) before sending `"COMMIT"` to the helper.
     * Any failure or timeout AFTER `"COMMIT"` returns [ActResult.OutcomeUnknown] so the engine
     * never silently replays an action whose Android acknowledgement was lost.
     */
    @Throws(Exception::class)
    private fun performAction(
        target: Target,
        step: ShortcutDefinition.Step,
        inputValue: String?,
        deadlineNanos: Long,
        beforeCommit: (windowId: Int, nodeId: Int) -> Boolean,
    ): ActResult {
        val lock = PhoneTextInput.AUTOMATION_LOCK
        val available = deadlineNanos - System.nanoTime()
        if (available <= 0 || !lock.tryLock(available, TimeUnit.NANOSECONDS)) return ActResult.Failed("UI_INSPECT_BUSY")
        var committed = false
        try {
            if (stoppingHelper?.isAlive == true) return ActResult.Failed("UI_INSPECT_BUSY")
            stoppingHelper = null
            if (System.nanoTime() >= deadlineNanos) return ActResult.Failed("UI_INSPECT_TIMEOUT")
            val helper = startHelper()
            try {
                val reader = BufferedReader(InputStreamReader(helper.inputStream, StandardCharsets.UTF_8))
                val writer = OutputStreamWriter(helper.outputStream, StandardCharsets.UTF_8)
                val waitBudgetMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()).minus(900L).coerceIn(0L, 2_200L)
                val req = JSONObject()
                    .put("mode", "act")
                    .put("screen", target.screenJson())
                    .put("packageName", target.expectedPackage)
                    .put("step", step.toJson())
                    .put("maxWaitMs", waitBudgetMs)
                if (inputValue != null) req.put("inputValue", inputValue)
                writer.write(req.toString())
                writer.write("\n")
                writer.flush()

                val firstLine = readLineBounded(reader, deadlineNanos)
                    ?: return ActResult.Failed("UI_INSPECT_UNAVAILABLE")
                val phase1 = JSONObject(firstLine)
                if (phase1.optString("phase") != "ready") {
                    val code = phase1.optString("code", "UI_INSPECT_UNAVAILABLE")
                    return if (phase1.optBoolean("pending", false)) {
                        ActResult.Pending(code)
                    } else {
                        ActResult.Failed(mapActionError(code))
                    }
                }
                val windowId = phase1.getInt("windowId")
                val nodeId = phase1.getInt("nodeId")

                val proceed = try {
                    beforeCommit(windowId, nodeId)
                } catch (failure: IOException) {
                    runCatching {
                        writer.write("ABORT\n")
                        writer.flush()
                    }
                    throw failure
                }
                if (!proceed || Thread.currentThread().isInterrupted || System.nanoTime() >= deadlineNanos) {
                    runCatching {
                        writer.write("ABORT\n")
                        writer.flush()
                    }
                    return if (System.nanoTime() >= deadlineNanos) ActResult.Failed("UI_INSPECT_TIMEOUT")
                    else ActResult.Failed("SCREEN_CHANGED")
                }

                // Point of no return: dispatch marker is persisted; submit COMMIT to Android helper.
                committed = true
                writer.write("COMMIT\n")
                writer.flush()

                val secondLine = readLineBounded(reader, deadlineNanos)
                    ?: return ActResult.OutcomeUnknown()
                val phase2 = JSONObject(secondLine)
                if (phase2.optBoolean("ok", false) && phase2.optBoolean("accepted", false)) {
                    return ActResult.Acknowledged(windowId, nodeId)
                }
                val code = phase2.optString("code", "ACTION_OUTCOME_UNKNOWN")
                if (phase2.optBoolean("preDispatch", false)) {
                    return ActResult.Failed(mapActionError(code))
                }
                return if (code == "ACTION_REJECTED") ActResult.Failed("ACTION_REJECTED")
                else ActResult.OutcomeUnknown()
            } catch (_: TimeoutException) {
                return if (committed) ActResult.OutcomeUnknown() else ActResult.Failed("UI_INSPECT_TIMEOUT")
            } catch (stopped: InterruptedException) {
                Thread.currentThread().interrupt()
                if (committed) return ActResult.OutcomeUnknown()
                throw stopped
            } catch (io: IOException) {
                if (committed) return ActResult.OutcomeUnknown()
                throw io
            } finally {
                stopHelper(helper, deadlineNanos)
            }
        } finally {
            lock.unlock()
        }
    }

    private fun readLineBounded(reader: BufferedReader, deadlineNanos: Long): String? {
        val readTask = FutureTask { reader.readLine() }
        Thread(readTask, "android-ui-access-line").apply { isDaemon = true }.start()
        val remaining = deadlineNanos - System.nanoTime() - helperExitReserve
        if (remaining <= 0) {
            readTask.cancel(true)
            throw TimeoutException("UI_INSPECT_TIMEOUT")
        }
        return try {
            readTask.get(remaining, TimeUnit.NANOSECONDS)
        } catch (timeout: TimeoutException) {
            readTask.cancel(true)
            throw timeout
        } catch (exec: java.util.concurrent.ExecutionException) {
            val cause = exec.cause
            if (cause is IOException) throw cause
            throw IOException("UI_INSPECT_UNAVAILABLE", cause)
        }
    }

    private fun openLiveWatcher(onEvent: (JSONObject) -> Unit): LiveWatcher {
        val helper = startHelper()
        val writer = OutputStreamWriter(helper.outputStream, StandardCharsets.UTF_8)
        val writeLock = Any()
        val ready = CompletableFuture<Boolean>()
        val inspectLock = Any()
        var pendingInspect: CompletableFuture<JSONObject>? = null
        var inspectSequence = 0L
        val eventDispatch = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "taku-live-watch-events").apply { isDaemon = true }
        }

        val readerThread = Thread({
            try {
                BufferedReader(InputStreamReader(helper.inputStream, StandardCharsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) continue
                        val msg = try {
                            JSONObject(line)
                        } catch (_: Exception) {
                            continue
                        }
                        when (msg.optString("kind")) {
                            "ready" -> ready.complete(true)
                            "error" -> {
                                val code = msg.optString("code", "UI_INSPECT_UNAVAILABLE")
                                if (!ready.isDone) ready.completeExceptionally(IOException(code))
                                synchronized(inspectLock) {
                                    pendingInspect?.completeExceptionally(IOException(code))
                                    pendingInspect = null
                                }
                            }
                            "event" -> {
                                eventDispatch.execute {
                                    try {
                                        onEvent(msg)
                                    } catch (_: Exception) {
                                    }
                                }
                            }
                            "inspect" -> {
                                synchronized(inspectLock) {
                                    // Ignore late replies from timed-out requests, including focus checks.
                                    if (msg.optLong("sequence") != inspectSequence) return@synchronized
                                    val f = pendingInspect
                                    pendingInspect = null
                                    if (f != null) {
                                        if (msg.optBoolean("ok", false)) {
                                            f.complete(msg.getJSONObject("result"))
                                        } else {
                                            f.completeExceptionally(IOException(msg.optString("code", "UI_INSPECT_UNAVAILABLE")))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (!ready.isDone) ready.completeExceptionally(IOException("UI_INSPECT_UNAVAILABLE", e))
            } finally {
                if (!ready.isDone) ready.completeExceptionally(IOException("UI_INSPECT_UNAVAILABLE"))
                synchronized(inspectLock) {
                    pendingInspect?.completeExceptionally(IOException("UI_INSPECT_UNAVAILABLE"))
                    pendingInspect = null
                }
            }
        }, "taku-live-watch-reader").apply { isDaemon = true }
        readerThread.start()

        try {
            synchronized(writeLock) {
                writer.write(JSONObject().put("mode", "watch").toString())
                writer.write("\n")
                writer.flush()
            }
            ready.get(4, TimeUnit.SECONDS)
        } catch (e: Exception) {
            stopHelper(helper, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500))
            eventDispatch.shutdownNow()
            val cause = if (e is java.util.concurrent.ExecutionException && e.cause != null) e.cause!! else e
            if (cause is IOException) throw cause
            throw IOException("UI_INSPECT_UNAVAILABLE", cause)
        }

        return object : LiveWatcher {
            @Volatile
            private var closed = false

            override fun inspect(expectedPackage: String, deadlineNanos: Long): SnapshotResult {
                val raw = request("inspect", expectedPackage, deadlineNanos)
                return SnapshotResult(raw, ShortcutMatcher.Snapshot.fromInspectJson(raw))
            }

            override fun safeSidekickFocus(expectedPackage: String, deadlineNanos: Long): Boolean =
                request("sidekickFocus", expectedPackage, deadlineNanos).optBoolean("safe", false)

            private fun request(command: String, expectedPackage: String, deadlineNanos: Long): JSONObject {
                if (closed || !helper.isAlive) throw IOException("UI_INSPECT_UNAVAILABLE")
                val fut = CompletableFuture<JSONObject>()
                val sequence = synchronized(inspectLock) {
                    if (pendingInspect != null) throw IOException("UI_INSPECT_BUSY")
                    pendingInspect = fut
                    ++inspectSequence
                }
                try {
                    synchronized(writeLock) {
                        writer.write(
                            JSONObject()
                                .put("cmd", command)
                                .put("sequence", sequence)
                                .put("packageName", expectedPackage)
                                .toString(),
                        )
                        writer.write("\n")
                        writer.flush()
                    }
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()).coerceAtLeast(500L)
                    return fut.get(remainingMs, TimeUnit.MILLISECONDS)
                } catch (e: Exception) {
                    synchronized(inspectLock) {
                        if (pendingInspect === fut) pendingInspect = null
                    }
                    val cause = if (e is java.util.concurrent.ExecutionException && e.cause != null) e.cause!! else e
                    if (cause is TimeoutException) throw IOException("UI_INSPECT_TIMEOUT", cause)
                    if (cause is IOException) throw cause
                    throw IOException("UI_INSPECT_UNAVAILABLE", cause)
                }
            }

            override fun close() {
                if (closed) return
                closed = true
                try {
                    synchronized(writeLock) {
                        writer.write(JSONObject().put("cmd", "stop").toString())
                        writer.write("\n")
                        writer.flush()
                    }
                } catch (_: Exception) {
                }
                stopHelper(helper, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(600))
                eventDispatch.shutdownNow()
            }
        }
    }

    private fun startHelper(): Process =
        ProcessBuilder("/system_ext/bin/taku-ui-inspect")
            .apply {
                environment()["CLASSPATH"] = System.getProperty("java.class.path")
                redirectError(File("/dev/null"))
            }.start()

    private fun stopHelper(helper: Process, deadlineNanos: Long) {
        if (!helper.isAlive) return
        stoppingHelper = helper
        synchronized(helper) {
            if (!helper.isAlive) return
            try {
                val pid = helper.javaClass.getDeclaredField("pid").apply { isAccessible = true }.getInt(helper)
                android.os.Process.killProcess(pid)
            } catch (_: Exception) {
                helper.destroyForcibly()
            }
        }
        val remaining = deadlineNanos - System.nanoTime()
        if (remaining > 0 && !Thread.currentThread().isInterrupted) {
            try {
                helper.waitFor(remaining, TimeUnit.NANOSECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun mapSnapshotError(code: String): String = when (code) {
        "SCREEN_CHANGED", "UI_INSPECT_PROTECTED", "UI_INSPECT_BUSY", "UI_INSPECT_TIMEOUT" -> code
        else -> "UI_INSPECT_UNAVAILABLE"
    }

    private fun mapActionError(code: String): String = when (code) {
        "SCREEN_CHANGED", "UI_INSPECT_PROTECTED", "UI_INSPECT_BUSY", "UI_INSPECT_TIMEOUT",
        "UI_INSPECT_UNAVAILABLE", "TARGET_NOT_FOUND", "TARGET_AMBIGUOUS", "TARGET_STALE",
        "SNAPSHOT_INCOMPLETE", "VALUE_UNAVAILABLE", "SIGN_IN_REQUIRED", "UNEXPECTED_PAGE",
        "ACTION_NOT_SUPPORTED", "ACTION_REJECTED", "ACTION_OUTCOME_UNKNOWN" -> code
        else -> "UI_INSPECT_UNAVAILABLE"
    }

    @JvmStatic
    fun main(args: Array<String>) {
        try {
            Looper.prepareMainLooper()
            val reader = BufferedReader(InputStreamReader(System.`in`, StandardCharsets.UTF_8))
            val firstLine = reader.readLine() ?: fail("UI_INSPECT_UNAVAILABLE")
            if (firstLine.toByteArray(StandardCharsets.UTF_8).size > MAX_HELPER_REQUEST_BYTES) {
                fail("UI_INSPECT_UNAVAILABLE")
            }
            val input = JSONObject(firstLine)
            when (input.optString("mode", "snapshot")) {
                "snapshot" -> {
                    val screen = input.getJSONObject("screen")
                    val pkg = input.getString("packageName")
                    val includeActions = input.optBoolean("includeActions", false)
                    val maxWaitMs = input.optLong("maxWaitMs", 0L).coerceIn(0L, 1_500L)
                    val result = inspectWindow(screen, pkg, includeActions, maxWaitMs)
                    System.out.print(ok(result).toString())
                    System.out.flush()
                }
                "act" -> {
                    runActSession(input, reader)
                }
                "watch" -> {
                    runLiveWatchSession(reader)
                }
                else -> fail("INVALID_ARGUMENT")
            }
        } catch (failure: Exception) {
            val code = classifyHelperFailure(failure)
            System.out.println(JSONObject().put("ok", false).put("code", code).toString())
            System.out.flush()
        }
        exitProcess(0)
    }

    private fun classifyHelperFailure(failure: Exception): String {
        var cause: Throwable = failure
        while (cause is InvocationTargetException && cause.targetException != null) {
            cause = cause.targetException
        }
        return when {
            cause is TimeoutException -> "UI_INSPECT_TIMEOUT"
            cause is IOException && cause.message != null -> mapActionError(cause.message!!)
            else -> "UI_INSPECT_UNAVAILABLE"
        }
    }

    private fun inspectWindow(
        screen: JSONObject,
        packageName: String,
        includeActions: Boolean,
        maxWaitMs: Long = 0L,
    ): JSONObject {
        val displayId = screen.getInt("displayId")
        if (displayId <= 0) fail("UI_INSPECT_UNAVAILABLE")
        val displayBounds = displayBounds(displayId)
        val maxBytes = if (includeActions) MAX_ACTION_SNAPSHOT_BYTES else MAX_INSPECT_BYTES
        val callbacks = HandlerThread("android-ui-access-callbacks").apply { start() }
        try {
            val automation = connect(callbacks.looper)
            try {
                val clearCache = UiAutomation::class.java.getMethod("clearCache")
                val client = Class.forName("android.view.accessibility.AccessibilityInteractionClient")
                val connectionId = UiAutomation::class.java.getMethod("getConnectionId").invoke(automation) as Int
                val gate = WindowProtection(client, connectionId)
                val (window, root) = awaitWindow(automation, clearCache, displayId)
                if (root.windowId != window.id || root.packageName?.toString() != packageName) {
                    fail("UI_INSPECT_UNAVAILABLE")
                }
                gate.requireReadable(window.id)
                var collector = SnapshotCollector(screen, window.id, packageName, displayBounds, includeActions, maxBytes)
                collector.collect(root, 0, null)
                var capturedAtMs = System.currentTimeMillis()
                var finished = collector.finish(capturedAtMs)
                // Keep UiAutomation connected briefly if a WebView hasn't populated its lazy a11y tree yet
                // (even when the WebView itself is unfocused and omitted from emitted nodes).
                val hydrateDeadline = SystemClock.uptimeMillis() + minOf(maxWaitMs, 1_200L)
                while ((collector.sawUnpopulatedWebView || hasUnpopulatedWebView(finished)) &&
                    SystemClock.uptimeMillis() < hydrateDeadline
                ) {
                    Thread.sleep(150)
                    clearCache.invoke(automation)
                    val cur = topWindow(automation, displayId)
                    val curRoot = cur?.root
                    if (cur == null || cur.id != window.id || curRoot == null ||
                        curRoot.windowId != window.id || curRoot.packageName?.toString() != packageName
                    ) fail("SCREEN_CHANGED")
                    collector = SnapshotCollector(screen, window.id, packageName, displayBounds, includeActions, maxBytes)
                    collector.collect(curRoot, 0, null)
                    capturedAtMs = System.currentTimeMillis()
                    finished = collector.finish(capturedAtMs)
                }
                clearCache.invoke(automation)
                val current = topWindow(automation, displayId)
                if (current?.id != window.id) fail("SCREEN_CHANGED")
                val currentRoot = current.root
                if (currentRoot == null || currentRoot.windowId != window.id ||
                    currentRoot.packageName?.toString() != packageName
                ) fail("SCREEN_CHANGED")
                gate.requireReadable(window.id)
                clearCache.invoke(automation)
                if (topWindow(automation, displayId)?.id != window.id) fail("SCREEN_CHANGED")
                return finished
            } finally {
                UiAutomation::class.java.getMethod("disconnect").invoke(automation)
            }
        } finally {
            callbacks.quitSafely()
        }
    }

    private fun runActSession(input: JSONObject, reader: BufferedReader) {
        val screen = input.getJSONObject("screen")
        val packageName = input.getString("packageName")
        val stepJson = input.getJSONObject("step")
        var inputValue: String? = if (input.has("inputValue") && !input.isNull("inputValue")) {
            input.getString("inputValue")
        } else null
        val displayId = screen.getInt("displayId")
        if (displayId <= 0) fail("UI_INSPECT_UNAVAILABLE")
        val displayBounds = displayBounds(displayId)
        val step = parseSingleActionStep(stepJson)

        val callbacks = HandlerThread("android-ui-access-act").apply { start() }
        try {
            val automation = connect(callbacks.looper)
            try {
                val clearCache = UiAutomation::class.java.getMethod("clearCache")
                val client = Class.forName("android.view.accessibility.AccessibilityInteractionClient")
                val connectionId = UiAutomation::class.java.getMethod("getConnectionId").invoke(automation) as Int
                val gate = WindowProtection(client, connectionId)
                val (window, root) = awaitWindow(automation, clearCache, displayId)
                if (root.windowId != window.id || root.packageName?.toString() != packageName) {
                    fail("UI_INSPECT_UNAVAILABLE")
                }
                gate.requireReadable(window.id)
                var activeWindow = window
                var collector = SnapshotCollector(screen, activeWindow.id, packageName, displayBounds, includeActions = true, maxBytes = MAX_ACTION_SNAPSHOT_BYTES)
                collector.collect(root, 0, null)
                var rawSnapshot = collector.finish(System.currentTimeMillis())
                var normalized = ShortcutMatcher.Snapshot.fromInspectJson(rawSnapshot)
                var eval = ShortcutMatcher.evaluateStep(normalized, step)

                val maxWaitMs = input.optLong("maxWaitMs", 1_800L).coerceIn(0L, 2_200L)
                // Keep this UiAutomation connection alive while the target is still Pending so lazy
                // WebView accessibility trees and fresh page transitions settle without UiAutomation
                // flapping off between short-lived helper invocations.
                val hydrateDeadline = SystemClock.uptimeMillis() + maxWaitMs
                while (eval is ShortcutMatcher.StepEvaluation.Pending &&
                    SystemClock.uptimeMillis() < hydrateDeadline
                ) {
                    Thread.sleep(150)
                    clearCache.invoke(automation)
                    val cur = topWindow(automation, displayId)
                    val curRoot = cur?.root
                    if (cur == null || curRoot == null || curRoot.windowId != cur.id ||
                        curRoot.packageName?.toString() != packageName
                    ) {
                        continue
                    }
                    if (cur.id != activeWindow.id) {
                        activeWindow = cur
                        gate.requireReadable(activeWindow.id)
                    }
                    collector = SnapshotCollector(screen, activeWindow.id, packageName, displayBounds, includeActions = true, maxBytes = MAX_ACTION_SNAPSHOT_BYTES)
                    collector.collect(curRoot, 0, null)
                    rawSnapshot = collector.finish(System.currentTimeMillis())
                    normalized = ShortcutMatcher.Snapshot.fromInspectJson(rawSnapshot)
                    eval = ShortcutMatcher.evaluateStep(normalized, step)
                }

                when (val finalEval = eval) {
                    is ShortcutMatcher.StepEvaluation.Pending -> {
                        System.out.println(JSONObject().put("ok", false).put("pending", true).put("code", finalEval.timeoutCode).toString())
                        System.out.flush()
                        return
                    }
                    is ShortcutMatcher.StepEvaluation.Failed -> {
                        System.out.println(JSONObject().put("ok", false).put("pending", false).put("code", finalEval.code).toString())
                        System.out.flush()
                        return
                    }
                    is ShortcutMatcher.StepEvaluation.Matched -> {
                        val liveNode = collector.liveNode(finalEval.node.id) ?: fail("TARGET_STALE")
                        clearCache.invoke(automation)
                        if (topWindow(automation, displayId)?.id != activeWindow.id) fail("SCREEN_CHANGED")
                        if (!liveNode.refresh() || liveNode.windowId != activeWindow.id ||
                            liveNode.packageName?.toString() != packageName ||
                            liveNode.isPassword || liveNode.isAccessibilityDataSensitive ||
                            !liveNode.isVisibleToUser || !liveNode.isEnabled
                        ) fail("TARGET_STALE")
                        gate.requireReadable(activeWindow.id)

                        // Phase 1 complete: signal Broker that live target is bound and ready.
                        System.out.println(
                            JSONObject()
                                .put("phase", "ready")
                                .put("windowId", activeWindow.id)
                                .put("nodeId", finalEval.node.id)
                                .toString(),
                        )
                        System.out.flush()

                        // Wait for Broker's commit decision after ledger check & dispatch persistence.
                        val decision = reader.readLine()?.trim()
                        if (decision != "COMMIT") {
                            System.out.println(JSONObject().put("ok", false).put("preDispatch", true).put("code", "SCREEN_CHANGED").toString())
                            System.out.flush()
                            return
                        }

                        // Final live recheck as close to Android dispatch as possible.
                        clearCache.invoke(automation)
                        val currentWindow = topWindow(automation, displayId)
                        if (currentWindow?.id != activeWindow.id) {
                            System.out.println(JSONObject().put("ok", false).put("preDispatch", true).put("code", "SCREEN_CHANGED").toString())
                            System.out.flush()
                            return
                        }
                        if (!liveNode.refresh() || liveNode.windowId != activeWindow.id ||
                            liveNode.packageName?.toString() != packageName ||
                            liveNode.isPassword || liveNode.isAccessibilityDataSensitive ||
                            !liveNode.isVisibleToUser || !liveNode.isEnabled
                        ) {
                            System.out.println(JSONObject().put("ok", false).put("preDispatch", true).put("code", "TARGET_STALE").toString())
                            System.out.flush()
                            return
                        }
                        try {
                            gate.requireReadable(activeWindow.id)
                        } catch (prot: IOException) {
                            System.out.println(JSONObject().put("ok", false).put("preDispatch", true).put("code", prot.message ?: "UI_INSPECT_UNAVAILABLE").toString())
                            System.out.flush()
                            return
                        }

                        val accepted = when (step) {
                            is ShortcutDefinition.Step.Click -> {
                                var clickTarget: AccessibilityNodeInfo? = liveNode
                                var hops = 0
                                while (clickTarget != null && !clickTarget.isClickable && hops < 4) {
                                    clickTarget = clickTarget.parent
                                    hops++
                                }
                                val resolvedTarget = clickTarget ?: liveNode
                                val webViewBounds = findWebViewAncestorBounds(resolvedTarget)
                                if (webViewBounds != null) {
                                    performWebViewTap(resolvedTarget, webViewBounds, displayBounds, displayId)
                                } else {
                                    resolvedTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                }
                            }
                            is ShortcutDefinition.Step.Scroll -> {
                                val actionId = when (step.direction) {
                                    ShortcutDefinition.ScrollDirection.FORWARD -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                                    ShortcutDefinition.ScrollDirection.BACKWARD -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                                }
                                liveNode.performAction(actionId)
                            }
                            is ShortcutDefinition.Step.SetText -> {
                                if (!liveNode.isEditable || inputValue == null) false
                                else {
                                    liveNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                                    val bundle = Bundle()
                                    bundle.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, inputValue)
                                    inputValue = null
                                    val setOk = liveNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)
                                    if (setOk && step.submit) {
                                        val imeOk = try {
                                            liveNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                                        } catch (_: Throwable) {
                                            false
                                        }
                                        if (!imeOk) {
                                            injectDisplayEnter(automation, displayId)
                                        }
                                    }
                                    setOk
                                }
                            }
                            else -> false
                        }
                        if (accepted) {
                            System.out.println(JSONObject().put("ok", true).put("accepted", true).toString())
                        } else {
                            System.out.println(JSONObject().put("ok", false).put("accepted", false).put("code", "ACTION_REJECTED").toString())
                        }
                        System.out.flush()
                    }
                }
            } finally {
                inputValue = null
                UiAutomation::class.java.getMethod("disconnect").invoke(automation)
            }
        } finally {
            callbacks.quitSafely()
        }
    }

    private fun hasWebViewNode(rawSnapshot: JSONObject): Boolean {
        val nodes = rawSnapshot.optJSONArray("nodes") ?: return false
        for (i in 0 until nodes.length()) {
            val row = nodes.optJSONObject(i) ?: continue
            if (row.optString("className") == "android.webkit.WebView") return true
        }
        return false
    }

    private fun hasUnpopulatedWebView(rawSnapshot: JSONObject): Boolean {
        val nodes = rawSnapshot.optJSONArray("nodes") ?: return false
        val webViewIds = HashSet<Int>()
        for (i in 0 until nodes.length()) {
            val row = nodes.optJSONObject(i) ?: continue
            if (row.optString("className") == "android.webkit.WebView") {
                webViewIds.add(row.getInt("id"))
            }
        }
        if (webViewIds.isEmpty()) return false
        for (i in 0 until nodes.length()) {
            val row = nodes.optJSONObject(i) ?: continue
            if (!row.isNull("parentId") && row.getInt("parentId") in webViewIds) {
                webViewIds.remove(row.getInt("parentId"))
            }
        }
        return webViewIds.isNotEmpty()
    }

    private fun findWebViewAncestorBounds(node: AccessibilityNodeInfo): Rect? {
        var cur: AccessibilityNodeInfo? = node.parent
        var hops = 0
        while (cur != null && hops < 24) {
            if (cur.className?.toString() == "android.webkit.WebView") {
                val rect = Rect()
                cur.getBoundsInScreen(rect)
                return rect
            }
            cur = cur.parent
            hops++
        }
        return null
    }

    /**
     * Dispatches a real display-scoped touch tap on WebView DOM elements (e.g. `<a>` links and
     * `<button>` controls) where Chromium's accessibility `ACTION_CLICK` returns `true` without
     * triggering link navigation on a virtual display. Fails cleanly (`false` -> `ACTION_REJECTED`)
     * if the target has no visible hit bounds on the display or if input injection is rejected.
     */
    private fun performWebViewTap(
        node: AccessibilityNodeInfo,
        webViewBounds: Rect,
        displayBounds: Rect,
        displayId: Int,
    ): Boolean {
        fun visibleRect(target: AccessibilityNodeInfo): Rect {
            val r = Rect()
            target.getBoundsInScreen(r)
            if (r.isEmpty) return Rect()
            if (!r.intersect(displayBounds)) return Rect()
            if (!webViewBounds.isEmpty && !r.intersect(webViewBounds)) return Rect()
            return r
        }

        var visible = visibleRect(node)
        if (visible.isEmpty) {
            try {
                node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)
                Thread.sleep(80)
                node.refresh()
                visible = visibleRect(node)
            } catch (_: Throwable) {
            }
        }
        if (visible.isEmpty) return false
        return injectDisplayTap(displayId, visible.centerX(), visible.centerY())
    }

    private fun injectDisplayTap(displayId: Int, x: Int, y: Int): Boolean {
        return try {
            val mgrClass = Class.forName("android.hardware.input.InputManagerGlobal")
            val mgr = mgrClass.getMethod("getInstance").invoke(null) ?: return false
            val inject = mgrClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
            val setDisplay = InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
            val downAt = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(downAt, downAt, MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat(), 1f, 1f, 0, 1f, 1f, 0, 0)
            val up = MotionEvent.obtain(downAt, downAt + 35L, MotionEvent.ACTION_UP, x.toFloat(), y.toFloat(), 0f, 1f, 0, 1f, 1f, 0, 0)
            try {
                down.source = InputDevice.SOURCE_TOUCHSCREEN
                up.source = InputDevice.SOURCE_TOUCHSCREEN
                setDisplay.invoke(down, displayId)
                setDisplay.invoke(up, displayId)
                val downOk = inject.invoke(mgr, down, 2) == true
                if (!downOk) return false
                Thread.sleep(35)
                inject.invoke(mgr, up, 2) == true
            } finally {
                down.recycle()
                up.recycle()
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun injectDisplayEnter(automation: UiAutomation, displayId: Int) {
        try {
            val now = SystemClock.uptimeMillis()
            val setDisplay = KeyEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
            val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0)
            val up = KeyEvent(now, now + 20, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0)
            setDisplay.invoke(down, displayId)
            setDisplay.invoke(up, displayId)
            automation.injectInputEvent(down, true)
            automation.injectInputEvent(up, true)
        } catch (_: Throwable) {
        }
    }

    private val LIVE_IGNORED_PACKAGES = setOf(
        "org.taku.actionrecorder",
        "com.android.systemui",
        "android",
        "org.agentos.agent",
        "org.agentos.surfaces",
        "org.agentos.assistant",
        "com.android.launcher3",
        "com.google.android.apps.nexuslauncher",
    )

    private data class PendingTap(
        val pkg: String,
        val label: String,
        val selector: JSONObject?,
        val isEditable: Boolean,
        val skippedReason: String?,
        val checkUnmatchedOnUp: Boolean,
        val downX: Int,
        val downY: Int,
        val downTime: Long,
    )

    private data class CachedSnapshot(
        val snapshot: ShortcutMatcher.Snapshot,
        val packageName: String,
        val windowId: Int,
        val capturedUptimeMs: Long,
        val hasUnpopulatedWebView: Boolean,
    )

    private class LiveWatchState {
        @Volatile var lastTouchClickMs: Long = 0L
        @Volatile var lastTouchClickPkg: String = ""
        @Volatile var lastRecordedActionMs: Long = 0L
        @Volatile var unmatchedTapMs: Long = 0L
        @Volatile var unmatchedTapPkg: String = ""
        @Volatile var unmatchedTapLabel: String = ""
        /** Package whose non-editable selection was last reported, until it collapses. */
        @Volatile var selectionReportedPkg: String = ""
        val uiLock = Any()
        val snapshotLock = Any()
        val recentSnapshots = ArrayDeque<CachedSnapshot>()
        @Volatile var lastRefreshUptimeMs: Long = 0L
        @Volatile var refreshScheduled: Boolean = false
        @Volatile var refreshDirty: Boolean = false
        var pendingTap: PendingTap? = null
        var pendingImeSubmit: Boolean = false
        var downX: Int = 0
        var downY: Int = 0
        var downTime: Long = 0L

        fun recordSnapshot(snap: CachedSnapshot) {
            if (snap.snapshot.nodes.isEmpty()) return
            synchronized(snapshotLock) {
                recentSnapshots.addLast(snap)
                while (recentSnapshots.size > 6) recentSnapshots.removeFirst()
                lastRefreshUptimeMs = snap.capturedUptimeMs
            }
        }

        fun snapshotsFor(pkg: String, windowId: Int, downTimeUptimeMs: Long): List<CachedSnapshot> {
            synchronized(snapshotLock) {
                val out = ArrayList<CachedSnapshot>(recentSnapshots.size)
                // 1. Newest snapshot captured at or before downTime on same window.
                for (i in recentSnapshots.size - 1 downTo 0) {
                    val s = recentSnapshots[i]
                    if (s.packageName == pkg && s.windowId == windowId && s.capturedUptimeMs <= downTimeUptimeMs) {
                        out.add(s)
                    }
                }
                // 2. Any other recent snapshot for same pkg captured at or before downTime.
                for (i in recentSnapshots.size - 1 downTo 0) {
                    val s = recentSnapshots[i]
                    if (s.packageName == pkg && s.capturedUptimeMs <= downTimeUptimeMs && s !in out) {
                        out.add(s)
                    }
                }
                // 3. Fallback: recent snapshot for same pkg even if clock/in-flight slightly overlapped downTime.
                for (i in recentSnapshots.size - 1 downTo 0) {
                    val s = recentSnapshots[i]
                    if (s.packageName == pkg && s !in out) {
                        out.add(s)
                    }
                }
                return out
            }
        }
    }

    private fun runLiveWatchSession(reader: BufferedReader) {
        val displayId = Display.DEFAULT_DISPLAY
        val displayBounds = displayBounds(displayId)
        val callbacks = HandlerThread("android-ui-access-watch").apply { start() }
        val cacheThread = HandlerThread("android-ui-access-cache").apply { start() }
        val cacheHandler = Handler(cacheThread.looper)
        val watchState = LiveWatchState()
        val outLock = Any()
        fun emit(obj: JSONObject) {
            synchronized(outLock) {
                System.out.println(obj.toString())
                System.out.flush()
            }
        }

        try {
            val automation = connect(callbacks.looper)
            var disposeTapMonitor: (() -> Unit)? = null
            try {
                val clearCache = UiAutomation::class.java.getMethod("clearCache")
                val client = Class.forName("android.view.accessibility.AccessibilityInteractionClient")
                val connectionId = UiAutomation::class.java.getMethod("getConnectionId").invoke(automation) as Int
                val gate = WindowProtection(client, connectionId)

                // Leading + trailing throttled cache refresh: NEVER starves under continuous content events!
                lateinit var scheduleCacheRefresh: (Boolean) -> Unit
                val refreshTask = Runnable {
                    watchState.refreshScheduled = false
                    watchState.refreshDirty = false
                    try {
                        val captured = synchronized(watchState.uiLock) {
                            captureAppSnapshotForCache(automation, clearCache, displayBounds)
                        }
                        if (captured != null) {
                            watchState.recordSnapshot(captured)
                            if (captured.snapshot.nodes.isEmpty() || captured.hasUnpopulatedWebView) {
                                cacheHandler.postDelayed({ scheduleCacheRefresh(false) }, 180L)
                            }
                        }
                    } catch (_: Throwable) {
                    }
                    if (watchState.refreshDirty) {
                        scheduleCacheRefresh(false)
                    }
                }
                scheduleCacheRefresh = { urgent ->
                    synchronized(watchState.snapshotLock) {
                        if (watchState.refreshScheduled) {
                            watchState.refreshDirty = true
                            if (urgent) {
                                cacheHandler.removeCallbacks(refreshTask)
                                cacheHandler.post(refreshTask)
                            }
                        } else {
                            watchState.refreshScheduled = true
                            val elapsed = SystemClock.uptimeMillis() - watchState.lastRefreshUptimeMs
                            val delay = if (urgent || elapsed >= 140L) 0L else (140L - elapsed)
                            if (delay == 0L) cacheHandler.post(refreshTask)
                            else cacheHandler.postDelayed(refreshTask, delay)
                        }
                    }
                }

                // Periodic lightweight heartbeat refresh (every 450ms) guarantees the foreground app's
                // pre-tap snapshot is always warm even if a window switch/animation missed an event.
                val heartbeatTask = object : Runnable {
                    override fun run() {
                        val elapsed = SystemClock.uptimeMillis() - watchState.lastRefreshUptimeMs
                        if (elapsed >= 400L) {
                            scheduleCacheRefresh(false)
                        }
                        cacheHandler.postDelayed(this, 450L)
                    }
                }

                disposeTapMonitor = startDisplay0TapMonitor(
                    callbacks.looper,
                    automation,
                    clearCache,
                    displayBounds,
                    watchState,
                    scheduleCacheRefresh,
                    ::emit,
                )

                automation.setOnAccessibilityEventListener { event ->
                    try {
                        handleLiveAccessibilityEvent(automation, clearCache, watchState, scheduleCacheRefresh, event, ::emit)
                    } catch (_: Exception) {
                    }
                }

                scheduleCacheRefresh(true)
                cacheHandler.postDelayed(heartbeatTask, 450L)
                emit(JSONObject().put("kind", "ready"))

                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    val cmdObj = try {
                        JSONObject(line)
                    } catch (_: Exception) {
                        continue
                    }
                    when (cmdObj.optString("cmd")) {
                        "stop" -> break
                        "inspect", "sidekickFocus" -> {
                            val reply = JSONObject().put("kind", "inspect").put("sequence", cmdObj.optLong("sequence"))
                            val expectedPkg = cmdObj.optString("packageName")
                            try {
                                val raw = synchronized(watchState.uiLock) {
                                    inspectLiveDisplay(automation, clearCache, gate, displayBounds, expectedPkg,
                                        focusOnly = cmdObj.optString("cmd") == "sidekickFocus")
                                }
                                emit(reply.put("ok", true).put("result", raw))
                            } catch (e: Exception) {
                                val code = classifyHelperFailure(e)
                                emit(reply.put("ok", false).put("code", code))
                            }
                        }
                    }
                }
            } finally {
                cacheHandler.removeCallbacksAndMessages(null)
                try {
                    disposeTapMonitor?.invoke()
                } catch (_: Exception) {
                }
                try {
                    automation.setOnAccessibilityEventListener(null)
                } catch (_: Exception) {
                }
                UiAutomation::class.java.getMethod("disconnect").invoke(automation)
            }
        } catch (e: Exception) {
            emit(JSONObject().put("kind", "error").put("code", classifyHelperFailure(e)))
        } finally {
            cacheThread.quitSafely()
            callbacks.quitSafely()
        }
    }

    private fun captureAppSnapshotForCache(
        automation: UiAutomation,
        clearCache: java.lang.reflect.Method,
        displayBounds: Rect,
    ): CachedSnapshot? {
        val startUptime = SystemClock.uptimeMillis()
        clearCache.invoke(automation)
        val window = topAppWindowOnDefaultDisplay(automation) ?: return null
        val root = window.root ?: return null
        val pkg = root.packageName?.toString()?.trim().orEmpty()
        if (pkg.isEmpty() || pkg in LIVE_IGNORED_PACKAGES) return null
        val screen = JSONObject()
            .put("threadId", "live-recording")
            .put("screenKey", "display-0")
            .put("generation", "live")
            .put("allocationId", "live")
            .put("displayId", Display.DEFAULT_DISPLAY)
            .put("controlRevision", 0)
        val collector = SnapshotCollector(screen, window.id, pkg, displayBounds, includeActions = true, maxBytes = MAX_ACTION_SNAPSHOT_BYTES)
        collector.collect(root, 0, null)
        val raw = collector.finish(System.currentTimeMillis())
        val snap = ShortcutMatcher.Snapshot.fromInspectJson(raw)
        val webViewNodes = snap.nodes.filter { it.className == "android.webkit.WebView" }
        val hasUnpopulatedWebView = webViewNodes.any { wv -> snap.nodes.none { it.parentId == wv.id } }
        return CachedSnapshot(
            snapshot = snap,
            packageName = pkg,
            windowId = window.id,
            capturedUptimeMs = startUptime,
            hasUnpopulatedWebView = hasUnpopulatedWebView,
        )
    }

    /**
     * Monitors Display 0 touch gestures via `InputManagerGlobal.monitorGestureInput` so taps are
     * hit-tested against the pre-tap snapshot BEFORE `View.onClick` detaches/hides the control or a
     * WebView navigates without emitting `TYPE_VIEW_CLICKED`.
     */
    private fun startDisplay0TapMonitor(
        looper: Looper,
        automation: UiAutomation,
        clearCache: java.lang.reflect.Method,
        displayBounds: Rect,
        state: LiveWatchState,
        scheduleCacheRefresh: (Boolean) -> Unit,
        emit: (JSONObject) -> Unit,
    ): (() -> Unit)? {
        val initFuture = CompletableFuture<(() -> Unit)?>()
        Handler(looper).post {
            try {
                val mgrClass = Class.forName("android.hardware.input.InputManagerGlobal")
                val mgr = mgrClass.getMethod("getInstance").invoke(null)
                val monitor = mgrClass.getMethod("monitorGestureInput", String::class.java, Int::class.javaPrimitiveType)
                    .invoke(mgr, "taku-live-recorder", Display.DEFAULT_DISPLAY)
                val channel = monitor.javaClass.getMethod("getInputChannel").invoke(monitor)
                val receiverClass = Class.forName("android.view.BatchedInputEventReceiver\$SimpleBatchedInputEventReceiver")
                val listenerClass = Class.forName("android.view.BatchedInputEventReceiver\$SimpleBatchedInputEventReceiver\$InputEventListener")
                val channelClass = Class.forName("android.view.InputChannel")
                val choreographer = Choreographer.getInstance()
                val listener = Proxy.newProxyInstance(listenerClass.classLoader, arrayOf(listenerClass)) { _, method, args ->
                    if (method.name == "onInputEvent" && args != null && args.isNotEmpty()) {
                        val ev = args[0] as? MotionEvent
                        if (ev != null) {
                            try {
                                handleDisplay0MotionEvent(
                                    automation,
                                    clearCache,
                                    displayBounds,
                                    state,
                                    scheduleCacheRefresh,
                                    ev,
                                    emit,
                                )
                            } catch (_: Throwable) {
                            }
                        }
                        true
                    } else {
                        null
                    }
                }
                val receiver = receiverClass.getConstructor(
                    channelClass,
                    Looper::class.java,
                    Choreographer::class.java,
                    listenerClass,
                ).newInstance(channel, looper, choreographer, listener)

                val dispose: () -> Unit = {
                    Handler(looper).post {
                        runCatching { receiverClass.getMethod("dispose").invoke(receiver) }
                        runCatching { monitor.javaClass.getMethod("dispose").invoke(monitor) }
                    }
                }
                initFuture.complete(dispose)
            } catch (_: Throwable) {
                initFuture.complete(null)
            }
        }
        return try {
            initFuture.get(1500, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolveTapNode(snapshot: ShortcutMatcher.Snapshot, x: Int, y: Int): ShortcutMatcher.UiNode? {
        val rawHit: ShortcutMatcher.UiNode? = when (val hit = ShortcutMatcher.hitTestClick(snapshot, x, y)) {
            is ShortcutMatcher.HitTestResult.Single -> hit.node
            is ShortcutMatcher.HitTestResult.Ambiguous -> hit.candidates.firstOrNull()
            is ShortcutMatcher.HitTestResult.None -> null
        }
        return rawHit?.takeUnless { it.className == "android.webkit.WebView" }
    }

    private fun handleDisplay0MotionEvent(
        automation: UiAutomation,
        clearCache: java.lang.reflect.Method,
        displayBounds: Rect,
        state: LiveWatchState,
        scheduleCacheRefresh: (Boolean) -> Unit,
        event: MotionEvent,
        emit: (JSONObject) -> Unit,
    ) {
        if ((event.source and InputDevice.SOURCE_TOUCHSCREEN) == 0) return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val x = event.rawX.toInt()
                val y = event.rawY.toInt()
                state.downX = x
                state.downY = y
                state.downTime = event.downTime
                state.pendingTap = null
                state.pendingImeSubmit = false

                val hitWindow: AccessibilityWindowInfo
                val root: AccessibilityNodeInfo
                val pkg: String
                val isIme: Boolean
                synchronized(state.uiLock) {
                    val w = topmostTouchableWindowAt(automation, displayBounds, x, y) ?: return
                    val r = w.root ?: return
                    val p = r.packageName?.toString()?.trim().orEmpty()
                    if (p.isEmpty()) return
                    val ime = w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                        p.contains("inputmethod") || p.contains("keyboard") || p.contains("latin")
                    if (ime) {
                        if (isImeSubmitAtPoint(r, x, y)) {
                            state.pendingImeSubmit = true
                        }
                        return
                    }
                    if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION || p in LIVE_IGNORED_PACKAGES) return
                    hitWindow = w
                    root = r
                    pkg = p
                    isIme = false
                }
                if (isIme) return

                // 1. Search cached pre-tap snapshots (newest before downTime first) so fast taps whose
                // onClick hides/replaces views or starts WebView navigation never race with VSync.
                var chosenSnapshot: ShortcutMatcher.Snapshot? = null
                var hitNode: ShortcutMatcher.UiNode? = null
                val cachedList = state.snapshotsFor(pkg, hitWindow.id, event.downTime)
                for (cand in cachedList) {
                    val hit = resolveTapNode(cand.snapshot, x, y)
                    if (hit != null) {
                        chosenSnapshot = cand.snapshot
                        hitNode = hit
                        break
                    }
                }

                // 2. If no cached snapshot matched (e.g. brand-new UI control appeared milliseconds ago),
                // take a fresh live snapshot right now.
                if (hitNode == null) {
                    val liveSnap = synchronized(state.uiLock) {
                        clearCache.invoke(automation)
                        val freshRoot = hitWindow.root ?: root
                        val screen = JSONObject()
                            .put("threadId", "live-recording")
                            .put("screenKey", "display-0")
                            .put("generation", "live")
                            .put("allocationId", "live")
                            .put("displayId", Display.DEFAULT_DISPLAY)
                            .put("controlRevision", 0)
                        val collector = SnapshotCollector(screen, hitWindow.id, pkg, displayBounds, includeActions = true, maxBytes = MAX_ACTION_SNAPSHOT_BYTES)
                        collector.collect(freshRoot, 0, null)
                        ShortcutMatcher.Snapshot.fromInspectJson(collector.finish(System.currentTimeMillis()))
                    }
                    chosenSnapshot = liveSnap
                    hitNode = resolveTapNode(liveSnap, x, y)
                }

                val snapshot = chosenSnapshot ?: return
                if (hitNode != null) {
                    if (hitNode.editable) {
                        state.pendingTap = PendingTap(
                            pkg = pkg,
                            label = extractUiNodeLabel(snapshot, hitNode),
                            selector = null,
                            isEditable = true,
                            skippedReason = null,
                            checkUnmatchedOnUp = false,
                            downX = x,
                            downY = y,
                            downTime = event.downTime,
                        )
                        return
                    }
                    val label = extractUiNodeLabel(snapshot, hitNode)
                    val derived = ShortcutMatcher.deriveSelector(snapshot, hitNode, excludedReadField = null)
                    val selectorJson: JSONObject? = when (derived) {
                        is ShortcutMatcher.DerivedSelector.Unique -> derived.selector.toJson()
                        else -> null
                    }
                    val skipReason = if (selectorJson == null) "Control \"$label\" could not be uniquely identified" else null
                    state.pendingTap = PendingTap(
                        pkg = pkg,
                        label = label,
                        selector = selectorJson,
                        isEditable = false,
                        skippedReason = skipReason,
                        checkUnmatchedOnUp = false,
                        downX = x,
                        downY = y,
                        downTime = event.downTime,
                    )
                } else {
                    val displayArea = maxOf(1L, displayBounds.width().toLong() * displayBounds.height().toLong())
                    val touched = snapshot.nodes
                        .filter { it.bounds.contains(x, y) && it.bounds.area() < (displayArea * 3L) / 4L }
                        .minByOrNull { it.bounds.area() }
                    state.pendingTap = PendingTap(
                        pkg = pkg,
                        label = touched?.let { extractUiNodeLabel(snapshot, it) } ?: "control",
                        selector = null,
                        isEditable = false,
                        skippedReason = null,
                        checkUnmatchedOnUp = true,
                        downX = x,
                        downY = y,
                        downTime = event.downTime,
                    )
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (state.pendingTap != null || state.pendingImeSubmit) {
                    val dist = hypot((event.rawX - state.downX).toDouble(), (event.rawY - state.downY).toDouble())
                    if (dist > 40.0) {
                        state.pendingTap = null
                        state.pendingImeSubmit = false
                    }
                }
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                state.pendingTap = null
                state.pendingImeSubmit = false
            }
            MotionEvent.ACTION_UP -> {
                val now = System.currentTimeMillis()
                val duration = event.eventTime - state.downTime
                // Refresh snapshot cache shortly after touch finishes so the post-tap screen is ready.
                scheduleCacheRefresh(false)
                if (state.pendingImeSubmit) {
                    state.pendingImeSubmit = false
                    if (duration < 750L) {
                        emit(JSONObject().put("kind", "event").put("type", "ime_submit").put("ts", now))
                    }
                    return
                }
                val tap = state.pendingTap
                state.pendingTap = null
                if (tap == null || duration >= 750L || tap.isEditable) return
                when {
                    tap.selector != null -> {
                        state.lastTouchClickMs = now
                        state.lastTouchClickPkg = tap.pkg
                        state.lastRecordedActionMs = now
                        state.unmatchedTapMs = 0L
                        emit(
                            JSONObject()
                                .put("kind", "event")
                                .put("type", "click")
                                .put("packageName", tap.pkg)
                                .put("label", tap.label)
                                .put("selector", tap.selector)
                                .put("ts", now),
                        )
                    }
                    tap.skippedReason != null -> {
                        state.lastTouchClickMs = now
                        state.lastTouchClickPkg = tap.pkg
                        state.unmatchedTapMs = 0L
                        emit(
                            JSONObject()
                                .put("kind", "event")
                                .put("type", "skipped")
                                .put("packageName", tap.pkg)
                                .put("label", tap.label)
                                .put("reason", tap.skippedReason)
                                .put("ts", now),
                        )
                    }
                    tap.checkUnmatchedOnUp -> {
                        state.unmatchedTapMs = now
                        state.unmatchedTapPkg = tap.pkg
                        state.unmatchedTapLabel = tap.label
                    }
                }
            }
        }
    }

    private fun topmostTouchableWindowAt(
        automation: UiAutomation,
        displayBounds: Rect,
        x: Int,
        y: Int,
    ): AccessibilityWindowInfo? {
        val windows = automation.windowsOnAllDisplays.get(Display.DEFAULT_DISPLAY) ?: return null
        val rect = Rect()
        for (w in windows) {
            if (w.displayId != Display.DEFAULT_DISPLAY || w.id < 0) continue
            if (w.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
            val title = w.title?.toString().orEmpty()
            if (title == "Taku Recording Glow") continue
            w.getBoundsInScreen(rect)
            if (!rect.contains(x, y)) continue
            val pkg = w.root?.packageName?.toString().orEmpty()
            // Skip Action Recorder's full-screen non-touchable edge glow even if title is absent.
            if (pkg == "org.taku.actionrecorder" &&
                rect.width() >= displayBounds.width() - 8 &&
                rect.height() >= displayBounds.height() - 8
            ) continue
            return w
        }
        return null
    }

    private fun isImeSubmitAtPoint(root: AccessibilityNodeInfo, x: Int, y: Int): Boolean {
        val rect = Rect()
        fun walk(node: AccessibilityNodeInfo, depth: Int): Boolean {
            if (depth > 16) return false
            node.getBoundsInScreen(rect)
            if (!rect.contains(x, y)) return false
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                if (walk(child, depth + 1)) return true
            }
            val desc = node.contentDescription?.toString()?.lowercase()?.trim().orEmpty()
            val txt = node.text?.toString()?.lowercase()?.trim().orEmpty()
            val rid = node.viewIdResourceName?.lowercase().orEmpty()
            return desc in setOf("go", "search", "done", "enter", "send", "return", "next") ||
                txt in setOf("go", "search", "done", "enter", "send", "return") ||
                rid.contains("ime_action") || rid.contains("key_pos_ime") || rid.contains("enter")
        }
        return walk(root, 0)
    }

    private fun extractUiNodeLabel(snapshot: ShortcutMatcher.Snapshot, node: ShortcutMatcher.UiNode): String {
        val resTail = node.resourceId?.substringAfterLast('/')?.trim()?.takeIf { it.isNotEmpty() }
        // Avoid embedding a live URL as a button label (e.g. Surf's address bar showing current page URL).
        val ownText = node.text?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("http://") && !it.startsWith("https://") }
        ownText?.let { return it.take(48) }
        node.contentDescription?.trim()?.takeIf { it.isNotEmpty() }?.let { return it.take(48) }
        val descendantText = snapshot.nodes.firstOrNull { child ->
            child.id != node.id &&
                !child.editable &&
                (!child.text.isNullOrBlank() || !child.contentDescription.isNullOrBlank()) &&
                snapshot.ancestorsOf(child).any { it.id == node.id }
        }?.let { it.text?.trim()?.takeIf { s -> s.isNotEmpty() } ?: it.contentDescription?.trim() }
        if (!descendantText.isNullOrBlank()) return descendantText.take(48)
        resTail?.replace('_', ' ')?.let { return it.take(48) }
        return node.className?.substringAfterLast('.') ?: "control"
    }

    private fun unsafeSidekickField(node: AccessibilityNodeInfo): Boolean =
        node.isPassword || node.isAccessibilityDataSensitive || node.isEditable ||
            node.className?.toString()?.endsWith("EditText") == true ||
            node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }

    private fun bookmarkEvent(pkg: String, node: AccessibilityNodeInfo): JSONObject? {
        val target = climbToActionable(node, wantClickable = true)
        if (unsafeSidekickField(target) || !target.isVisibleToUser) return null
        val name = (target.contentDescription ?: node.contentDescription ?: target.text)?.toString().orEmpty()
        if (!SidekickBookmark.clicked(pkg, target.viewIdResourceName.orEmpty(), name,
                target.isSelected || target.isChecked)) return null
        var parent = target.parent
        repeat(6) {
            val box = parent ?: return null
            if (unsafeSidekickField(box) || box.isScrollable || box.childCount > 40 ||
                box.className?.toString()?.endsWith("RecyclerView") == true) return null
            val fields = mutableListOf<SidekickBookmark.Field>()
            val queue = java.util.ArrayDeque<AccessibilityNodeInfo>()
            queue.add(box)
            var budget = 90
            var controls = 0
            while (queue.isNotEmpty() && budget-- > 0) {
                val current = queue.removeFirst()
                if (current.packageName?.toString() != pkg || !current.isVisibleToUser || unsafeSidekickField(current)) continue
                val id = current.viewIdResourceName.orEmpty().substringAfterLast('/')
                val value = (current.text ?: current.contentDescription)?.toString()?.trim().orEmpty()
                if (SidekickBookmark.clicked(pkg, id, value, true)) {
                    if (++controls > 1) return null
                    continue
                }
                if (value.isNotBlank() && (!current.isClickable || id.contains("username") || value.length >= 24)) {
                    fields.add(SidekickBookmark.Field(id, value.take(4000)))
                    (current.text as? android.text.Spanned)?.let { text ->
                        text.getSpans(0, text.length, android.text.style.URLSpan::class.java).take(4).forEach {
                            fields.add(SidekickBookmark.Field("link", it.url))
                        }
                    }
                }
                for (i in 0 until minOf(32, current.childCount)) current.getChild(i)?.let { queue.add(it) }
            }
            val post = SidekickBookmark.post(pkg, fields)
            if (post != null && (post.optString("author").isNotBlank() || post.optString("sourceUrl").isNotBlank() ||
                    fields.any { it.id.contains("caption") || it.id == "tweet_text" })) return post
            parent = box.parent
        }
        return null
    }

    private fun handleLiveAccessibilityEvent(
        automation: UiAutomation,
        clearCache: java.lang.reflect.Method,
        state: LiveWatchState,
        scheduleCacheRefresh: (Boolean) -> Unit,
        event: AccessibilityEvent,
        emit: (JSONObject) -> Unit,
    ) {
        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_VIEW_CLICKED &&
            type != AccessibilityEvent.TYPE_VIEW_LONG_CLICKED &&
            type != AccessibilityEvent.TYPE_VIEW_SCROLLED &&
            type != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED &&
            type != AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return

        val pkg = event.packageName?.toString()?.trim().orEmpty()
        if (pkg.isEmpty()) return
        val isIme = pkg.contains("inputmethod") || pkg.contains("keyboard") || pkg.contains("latin")
        if (isIme) {
            if (type == AccessibilityEvent.TYPE_VIEW_CLICKED) {
                val src = event.source
                val desc = src?.contentDescription?.toString()?.lowercase()?.trim().orEmpty()
                val txt = src?.text?.toString()?.lowercase()?.trim().orEmpty()
                val rid = src?.viewIdResourceName?.lowercase().orEmpty()
                val isSubmit = desc in setOf("go", "search", "done", "enter", "send", "return", "next") ||
                    txt in setOf("go", "search", "done", "enter", "send", "return") ||
                    rid.contains("ime_action") || rid.contains("key_pos_ime") || rid.contains("enter")
                if (isSubmit) {
                    emit(JSONObject().put("kind", "event").put("type", "ime_submit").put("ts", System.currentTimeMillis()))
                }
            }
            return
        }
        if (pkg in LIVE_IGNORED_PACKAGES) return

        val now = System.currentTimeMillis()
        when (type) {
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                scheduleCacheRefresh(false)
                val tapAt = state.unmatchedTapMs
                if (tapAt > 0L && now - tapAt < 280L && pkg == state.unmatchedTapPkg && now - state.lastRecordedActionMs > 300L) {
                    state.unmatchedTapMs = 0L
                    emit(
                        JSONObject()
                            .put("kind", "event")
                            .put("type", "skipped")
                            .put("packageName", pkg)
                            .put("label", state.unmatchedTapLabel.ifEmpty { "control" })
                            .put("reason", "Tapped control could not be resolved for replay")
                            .put("ts", now),
                    )
                }
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                scheduleCacheRefresh(true)
                val top = synchronized(state.uiLock) { topAppWindowOnDefaultDisplay(automation) } ?: return
                val topPkg = top.root?.packageName?.toString() ?: return
                if (topPkg != pkg) return
                val cls = event.className?.toString().orEmpty()
                val titleText = event.text.firstOrNull()?.toString()?.trim().orEmpty()
                emit(
                    JSONObject()
                        .put("kind", "event")
                        .put("type", "window")
                        .put("packageName", pkg)
                        .put("className", cls)
                        .put("screenName", titleText.ifEmpty { cls.substringAfterLast('.') })
                        .put("ts", now),
                )
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val src = event.source
                // A motion-based recording may already have consumed this tap. The accessibility
                // click still carries the post subtree, so inspect it before deduplicating clicks.
                if (src != null && !event.isPassword && !unsafeSidekickField(src) &&
                    pkg in setOf("com.twitter.android", "com.instagram.android")) {
                    bookmarkEvent(pkg, src)?.let { emit(it.put("kind", "event").put("ts", now)) }
                }
                if (now - state.lastTouchClickMs < 400L && pkg == state.lastTouchClickPkg) return
                if (src == null) {
                    val fallbackText = event.text.firstOrNull()?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                    val fallbackDesc = event.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                    val fallbackCls = event.className?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                    if (fallbackText != null || fallbackDesc != null) {
                        val sel = JSONObject()
                        if (fallbackCls != null) sel.put("className", fallbackCls)
                        if (fallbackText != null) sel.put("text", fallbackText.take(MAX_STRING))
                        if (fallbackDesc != null) sel.put("contentDescription", fallbackDesc.take(MAX_STRING))
                        state.lastRecordedActionMs = now
                        state.unmatchedTapMs = 0L
                        emit(
                            JSONObject()
                                .put("kind", "event")
                                .put("type", "click")
                                .put("packageName", pkg)
                                .put("label", (fallbackText ?: fallbackDesc ?: "control").take(48))
                                .put("selector", sel)
                                .put("ts", now),
                        )
                    } else {
                        state.unmatchedTapMs = 0L
                        emit(
                            JSONObject()
                                .put("kind", "event")
                                .put("type", "skipped")
                                .put("packageName", pkg)
                                .put("label", "control")
                                .put("reason", "Control changed before Android could identify it")
                                .put("ts", now),
                        )
                    }
                    return
                }
                if (src.isPassword || src.isAccessibilityDataSensitive) return
                val target = climbToActionable(src, wantClickable = true)
                if (target.isPassword || target.isAccessibilityDataSensitive) return
                if (target.isEditable) return
                val semanticNode = pickSemanticClickNode(target)
                val label = extractNodeLabel(target, event)
                val selector = buildLiveSelector(semanticNode)
                if (selector.length() == 0) {
                    state.unmatchedTapMs = 0L
                    emit(
                        JSONObject()
                            .put("kind", "event")
                            .put("type", "skipped")
                            .put("packageName", pkg)
                            .put("label", label)
                            .put("reason", "Tapped control has no replayable selector")
                            .put("ts", now),
                    )
                    return
                }
                state.lastRecordedActionMs = now
                state.unmatchedTapMs = 0L
                emit(
                    JSONObject()
                        .put("kind", "event")
                        .put("type", "click")
                        .put("packageName", pkg)
                        .put("label", label)
                        .put("selector", selector)
                        .put("ts", now),
                )
            }
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                val src = event.source ?: return
                if (src.isPassword || src.isAccessibilityDataSensitive) return
                val target = climbToActionable(src, wantScrollable = true)
                if (!target.isScrollable || target.isPassword || target.isAccessibilityDataSensitive) return
                val selector = buildLiveSelector(target)
                if (selector.length() == 0) return
                val deltaY = try { event.scrollDeltaY } catch (_: Throwable) { 0 }
                val deltaX = try { event.scrollDeltaX } catch (_: Throwable) { 0 }
                if (deltaY == 0 && deltaX == 0) return
                val direction = if (deltaY > 0 || deltaX > 0) "forward" else "backward"
                state.lastRecordedActionMs = now
                state.unmatchedTapMs = 0L
                emit(
                    JSONObject()
                        .put("kind", "event")
                        .put("type", "scroll")
                        .put("packageName", pkg)
                        .put("direction", direction)
                        .put("selector", selector)
                        .put("ts", now),
                )
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                val src = event.source ?: return
                if (!src.isEditable || src.isPassword || src.isAccessibilityDataSensitive) return
                val label = src.hintText?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: src.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: src.viewIdResourceName?.substringAfterLast('/')
                    ?: "text field"
                val selector = buildLiveSelector(src)
                if (selector.length() == 0) return
                val supportsImeEnter = src.actionList.any {
                    it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
                }
                val lowerMeta = "${src.viewIdResourceName.orEmpty()} $label".lowercase()
                val looksLikeSubmitField = !src.isMultiLine && (
                    supportsImeEnter ||
                        lowerMeta.contains("url") ||
                        lowerMeta.contains("search") ||
                        lowerMeta.contains("address") ||
                        lowerMeta.contains("query")
                    )
                state.lastRecordedActionMs = now
                state.unmatchedTapMs = 0L
                emit(
                    JSONObject()
                        .put("kind", "event")
                        .put("type", "text")
                        .put("packageName", pkg)
                        .put("label", label)
                        .put("autoSubmit", looksLikeSubmitField)
                        .put("selector", selector)
                        .put("ts", now),
                )
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> {
                val src = event.source
                val webBridge = pkg in setOf("org.taku.surf", "org.lineageos.jelly") &&
                    event.className?.toString() == "android.webkit.WebView"
                if (event.isPassword || event.isAccessibilityDataSensitive || src == null ||
                    SensitiveAppPolicy.isSensitivePackage(pkg) || src.packageName?.toString() != pkg ||
                    generateSequence(src) { it.parent }.take(6).any(::unsafeSidekickField)) {
                    state.selectionReportedPkg = ""
                    emit(JSONObject().put("kind", "event").put("type", "text_deselected")
                        .put("sensitive", true).put("packageName", pkg).put("ts", now)
                        .put("recheckFocus", !event.isPassword && src?.isPassword != true &&
                            !event.isAccessibilityDataSensitive && src?.isAccessibilityDataSensitive != true &&
                            (src == null || src.packageName?.toString() == pkg)))
                    return
                }
                val fullText = if (webBridge) event.text.firstOrNull()?.toString().orEmpty()
                    else src.text?.toString()?.takeIf { it.isNotEmpty() } ?: event.text.firstOrNull()?.toString().orEmpty()
                val from = minOf(event.fromIndex, event.toIndex)
                val to = maxOf(event.fromIndex, event.toIndex)
                val selected = if (from >= 0 && to > from && to <= fullText.length) fullText.substring(from, to).trim() else ""
                if (selected.isEmpty()) {
                    if (state.selectionReportedPkg == pkg) {
                        state.selectionReportedPkg = ""
                        emit(JSONObject().put("kind", "event").put("type", "text_deselected").put("packageName", pkg).put("ts", now))
                    }
                    return
                }
                state.selectionReportedPkg = pkg
                val screenName = event.contentDescription?.toString()?.trim().orEmpty().take(180)
                val maybeUrl = when {
                    webBridge && event.text.size >= 2 -> event.text[1]?.toString()?.trim().orEmpty()
                    pkg == "com.android.chrome" -> {
                        val top = topAppWindowOnDefaultDisplay(automation)?.root
                        val address = top?.findAccessibilityNodeInfosByViewId("com.android.chrome:id/url_bar")
                            ?.firstOrNull { !it.isFocused && !it.isPassword && !it.isAccessibilityDataSensitive }
                            ?.text?.toString().orEmpty()
                        if ('.' in address && "://" !in address) "https://$address" else address
                    }
                    else -> ""
                }
                val sourceUrl = if (maybeUrl.startsWith("http://") || maybeUrl.startsWith("https://")) {
                    maybeUrl.take(1024)
                } else ""
                val payload = JSONObject()
                    .put("kind", "event")
                    .put("type", "text_selected")
                    .put("packageName", pkg)
                    .put("className", event.className?.toString().orEmpty())
                    .put("resourceId", src.viewIdResourceName.orEmpty())
                    .put("text", selected.take(4000))
                    .put("editable", false)
                    .put("ts", now)
                if (screenName.isNotEmpty()) payload.put("screenName", screenName)
                if (sourceUrl.isNotEmpty()) payload.put("sourceUrl", sourceUrl)
                emit(payload)
            }
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> {
                val src = event.source ?: return
                if (src.isPassword || src.isAccessibilityDataSensitive) return
                val label = extractNodeLabel(src, event)
                val selector = buildLiveSelector(src)
                emit(
                    JSONObject()
                        .put("kind", "event")
                        .put("type", "long_click")
                        .put("packageName", pkg)
                        .put("label", label)
                        .put("selector", selector)
                        .put("ts", now),
                )
            }
        }
    }

    private fun climbToActionable(
        start: AccessibilityNodeInfo,
        wantClickable: Boolean = false,
        wantScrollable: Boolean = false,
    ): AccessibilityNodeInfo {
        var cur: AccessibilityNodeInfo? = start
        var steps = 0
        while (cur != null && steps < 5) {
            if (wantClickable && cur.isClickable) return cur
            if (wantScrollable && cur.isScrollable) return cur
            cur = cur.parent
            steps++
        }
        return start
    }

    private fun extractNodeLabel(node: AccessibilityNodeInfo, event: AccessibilityEvent): String {
        node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it.take(48) }
        node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it.take(48) }
        findFirstDescendantText(node, 0)?.let { return it.take(48) }
        for (t in event.text) {
            val s = t?.toString()?.trim().orEmpty()
            if (s.isNotEmpty()) return s.take(48)
        }
        node.viewIdResourceName?.substringAfterLast('/')?.takeIf { it.isNotEmpty() }?.let { return it.take(48) }
        return node.className?.toString()?.substringAfterLast('.') ?: "control"
    }

    private fun findFirstDescendantText(node: AccessibilityNodeInfo, depth: Int): String? {
        if (depth > 4) return null
        for (i in 0 until node.childCount.coerceAtMost(12)) {
            val child = node.getChild(i) ?: continue
            if (child.isPassword || child.isAccessibilityDataSensitive || !child.isVisibleToUser) continue
            child.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            child.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            findFirstDescendantText(child, depth + 1)?.let { return it }
        }
        return null
    }

    private fun pickSemanticClickNode(target: AccessibilityNodeInfo): AccessibilityNodeInfo {
        val hasOwnLabel = !target.text.isNullOrBlank() || !target.contentDescription.isNullOrBlank()
        if (hasOwnLabel) return target
        return findFirstDescendantLabeledNode(target, 0) ?: target
    }

    private fun findFirstDescendantLabeledNode(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > 4) return null
        for (i in 0 until node.childCount.coerceAtMost(12)) {
            val child = node.getChild(i) ?: continue
            if (child.isPassword || child.isAccessibilityDataSensitive || !child.isVisibleToUser || child.isEditable) continue
            if (!child.text.isNullOrBlank() || !child.contentDescription.isNullOrBlank()) return child
            findFirstDescendantLabeledNode(child, depth + 1)?.let { return it }
        }
        return null
    }

    /**
     * Emits a strict `taku.shortcut/1` selector containing only allowed keys
     * (`resourceId`, `className`, `text`, `contentDescription`, and optional `ancestor`).
     */
    private fun buildLiveSelector(target: AccessibilityNodeInfo): JSONObject {
        val sel = JSONObject()
        val resId = target.viewIdResourceName?.trim()?.takeIf { it.isNotEmpty() }
        val cls = target.className?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        val text = if (target.isEditable) null else target.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        val desc = if (target.isEditable) null else target.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }

        // Prefer stable resourceId alone (never pin volatile button text like a live URL when resourceId exists).
        if (resId != null) {
            sel.put("resourceId", resId)
            return sel
        }
        if (cls != null) sel.put("className", cls)
        if (text != null) sel.put("text", text.take(MAX_STRING))
        if (desc != null) sel.put("contentDescription", desc.take(MAX_STRING))

        // Attach a lightweight ancestor resourceId if available for extra disambiguation.
        var p = target.parent
        var hops = 0
        while (p != null && hops < 3) {
            val ancResId = p.viewIdResourceName?.trim()?.takeIf { it.isNotEmpty() }
            if (ancResId != null) {
                sel.put("ancestor", JSONObject().put("resourceId", ancResId))
                break
            }
            p = p.parent
            hops++
        }
        return sel
    }

    private fun topAppWindowOnDefaultDisplay(automation: UiAutomation): AccessibilityWindowInfo? {
        val windows = automation.windowsOnAllDisplays.get(Display.DEFAULT_DISPLAY) ?: return null
        return windows.firstOrNull { w ->
            w.displayId == Display.DEFAULT_DISPLAY &&
                w.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                w.id >= 0 &&
                w.root?.packageName?.toString()?.let { pkg -> pkg !in LIVE_IGNORED_PACKAGES } == true
        }
    }

    private fun inspectLiveDisplay(
        automation: UiAutomation,
        clearCache: java.lang.reflect.Method,
        gate: WindowProtection,
        displayBounds: Rect,
        expectedPackage: String,
        focusOnly: Boolean,
    ): JSONObject {
        clearCache.invoke(automation)
        val window = topAppWindowOnDefaultDisplay(automation) ?: fail("UI_INSPECT_UNAVAILABLE")
        val root = window.root ?: fail("UI_INSPECT_UNAVAILABLE")
        val pkg = root.packageName?.toString() ?: fail("UI_INSPECT_UNAVAILABLE")
        if (expectedPackage.isNotEmpty() && pkg != expectedPackage) fail("UI_INSPECT_UNAVAILABLE")
        gate.requireReadable(window.id)
        if (focusOnly) {
            val windows = automation.windowsOnAllDisplays.get(Display.DEFAULT_DISPLAY)
            val safe = window.isFocused && !SensitiveAppPolicy.isSensitivePackage(pkg) &&
                windows?.none { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } == true &&
                !unsafeSidekickField(root) &&
                listOf(AccessibilityNodeInfo.FOCUS_INPUT, AccessibilityNodeInfo.FOCUS_ACCESSIBILITY).all { kind ->
                    generateSequence(root.findFocus(kind)) { it.parent }.take(6).none {
                        it.packageName?.toString() != pkg || unsafeSidekickField(it)
                    }
                }
            return JSONObject().put("safe", safe)
        }
        val screen = JSONObject()
            .put("threadId", "live-recording")
            .put("screenKey", "display-0")
            .put("generation", "live")
            .put("allocationId", "live")
            .put("displayId", Display.DEFAULT_DISPLAY)
            .put("controlRevision", 0)
        val collector = SnapshotCollector(screen, window.id, pkg, displayBounds, includeActions = true, maxBytes = MAX_ACTION_SNAPSHOT_BYTES)
        collector.collect(root, 0, null)
        return collector.finish(System.currentTimeMillis())
    }

    private fun parseSingleActionStep(obj: JSONObject): ShortcutDefinition.Step {
        val inputs = JSONObject()
        if (obj.optString("op") == ShortcutDefinition.OP_SET_TEXT && obj.has("input")) {
            inputs.put(obj.getString("input"), JSONObject().put("type", "string").put("label", "Input"))
        }
        val synthetic = JSONObject()
            .put("schema", ShortcutDefinition.SCHEMA)
            .put("title", "Act")
            .put("appId", "org.taku.synthetic/.MainActivity")
            .put("inputs", inputs)
            .put("steps", JSONArray().put(JSONObject().put("id", "open").put("op", "launch")).put(obj))
        return ShortcutDefinition.fromJson(synthetic).steps[1]
    }

    private fun awaitWindow(
        automation: UiAutomation,
        clearCache: java.lang.reflect.Method,
        displayId: Int,
    ): Pair<AccessibilityWindowInfo, AccessibilityNodeInfo> {
        val deadline = SystemClock.uptimeMillis() + 800
        do {
            clearCache.invoke(automation)
            val window = topWindow(automation, displayId)
            val root = window?.root
            if (root != null) return window to root
            Thread.sleep(75)
        } while (SystemClock.uptimeMillis() < deadline)
        fail("UI_INSPECT_UNAVAILABLE")
    }

    private fun topWindow(automation: UiAutomation, displayId: Int): AccessibilityWindowInfo? {
        val windows = automation.windowsOnAllDisplays.get(displayId) ?: return null
        val top = windows.firstOrNull { it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD } ?: return null
        return top.takeIf { it.displayId == displayId && it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.id >= 0 }
    }

    private fun displayBounds(id: Int): Rect {
        val manager = Class.forName("android.hardware.display.DisplayManagerGlobal")
        val display = manager.getMethod("getRealDisplay", Int::class.javaPrimitiveType)
            .invoke(manager.getMethod("getInstance").invoke(null), id) as? Display
            ?: fail("UI_INSPECT_UNAVAILABLE")
        if (display.state != Display.STATE_ON) fail("UI_INSPECT_UNAVAILABLE")
        val size = Point()
        display.getRealSize(size)
        return Rect(0, 0, size.x, size.y)
    }

    private fun connect(looper: Looper): UiAutomation {
        val interfaceType = Class.forName("android.app.IUiAutomationConnection")
        val serviceManager = Class.forName("android.os.ServiceManager")
        val accessibilityBinder = serviceManager.getMethod("getService", String::class.java).invoke(null, "accessibility")
        val manager = Class.forName("android.view.accessibility.IAccessibilityManager")
        val service = Class.forName("android.view.accessibility.IAccessibilityManager\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, accessibilityBinder)
            ?: fail("UI_INSPECT_UNAVAILABLE")
        val clientType = Class.forName("android.accessibilityservice.IAccessibilityServiceClient")
        val owner = Binder()
        var client: Any? = null
        val connection = Proxy.newProxyInstance(interfaceType.classLoader, arrayOf(interfaceType)) { _, method, args ->
            when (method.name) {
                "connect" -> {
                    val info = AccessibilityServiceInfo()
                    info.eventTypes = AccessibilityEvent.TYPES_ALL_MASK
                    info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
                    info.flags = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                        AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                    AccessibilityServiceInfo::class.java.getMethod("setCapabilities", Int::class.javaPrimitiveType)
                        .invoke(
                            info,
                            AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT or
                                AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT,
                        )
                    manager.getMethod(
                        "registerUiTestAutomationService",
                        IBinder::class.java,
                        clientType,
                        AccessibilityServiceInfo::class.java,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                    ).invoke(service, owner, args[0], info, 0, args[1])
                    client = args[0]
                    null
                }
                "disconnect" -> {
                    client?.let {
                        manager.getMethod("unregisterUiTestAutomationService", clientType).invoke(service, it)
                    }
                    null
                }
                "asBinder" -> owner
                else -> throw UnsupportedOperationException(method.name)
            }
        }
        val automation = UiAutomation::class.java.getDeclaredConstructor(Looper::class.java, interfaceType)
            .newInstance(looper, connection)
        UiAutomation::class.java.getMethod("connectWithTimeout", Int::class.javaPrimitiveType, Long::class.javaPrimitiveType)
            .invoke(automation, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES, 1_500L)
        return automation
    }

    private class WindowProtection(client: Class<*>, private val connectionId: Int) {
        private val instance = client.getMethod("getInstance").invoke(null)
        private val check = client.getMethod(
            "takeScreenshotOfWindow",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            java.util.concurrent.Executor::class.java,
            AccessibilityService.TakeScreenshotCallback::class.java,
        )
        private var earliestMs = 0L

        fun requireReadable(windowId: Int) {
            val pause = earliestMs - SystemClock.uptimeMillis()
            if (pause > 0) Thread.sleep(pause)
            val result = CompletableFuture<Int>()
            check.invoke(
                instance,
                connectionId,
                windowId,
                java.util.concurrent.Executor { it.run() },
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        screenshot.hardwareBuffer.close()
                        result.complete(0)
                    }

                    override fun onFailure(errorCode: Int) {
                        result.complete(errorCode)
                    }
                },
            )
            when (result.get(1, TimeUnit.SECONDS)) {
                0 -> earliestMs = SystemClock.uptimeMillis() + 334
                AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> fail("UI_INSPECT_PROTECTED")
                AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> fail("UI_INSPECT_BUSY")
                AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY,
                AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW -> fail("SCREEN_CHANGED")
                else -> fail("UI_INSPECT_UNAVAILABLE")
            }
        }
    }

    private class SnapshotCollector(
        screen: JSONObject,
        private val windowId: Int,
        private val packageName: String,
        private val displayBounds: Rect,
        private val includeActions: Boolean,
        private val maxBytes: Int,
    ) {
        private val nodes = JSONArray()
        private val liveNodes = HashMap<Int, AccessibilityNodeInfo>()
        private val result = JSONObject()
            .put("schema", "taku.ui-inspect/1")
            .put("screen", screen)
            .put("window", JSONObject().put("id", windowId).put("packageName", packageName))
            .put("capturedAtMs", Long.MAX_VALUE)
            .put("nodes", nodes)
            .put("truncated", false)
        private var bytes = ok(result).toString().toByteArray(StandardCharsets.UTF_8).size
        private var visited = 0
        private var truncated = false
        private var full = false
        var sawUnpopulatedWebView: Boolean = false
            private set

        fun liveNode(id: Int): AccessibilityNodeInfo? = liveNodes[id]

        fun collect(node: AccessibilityNodeInfo, depth: Int, parentId: Int?) {
            if (full) return
            if (visited == MAX_VISITED) {
                full = true
                return
            }
            visited++
            if (node.windowId != windowId || node.packageName?.toString() != packageName ||
                node.isPassword || node.isAccessibilityDataSensitive
            ) return
            if (node.className?.toString() == "android.webkit.WebView" && node.childCount == 0) {
                sawUnpopulatedWebView = true
            }
            val bounds = Rect().also(node::getBoundsInScreen)
            var ancestor = parentId
            if (node.isVisibleToUser && Rect.intersects(displayBounds, bounds)) {
                ancestor = append(node, bounds, parentId)
            }
            if (depth == MAX_DEPTH) {
                if (node.childCount > 0) truncated = true
                return
            }
            for (index in 0 until node.childCount) {
                if (full) break
                if (visited == MAX_VISITED) {
                    full = true
                    break
                }
                val child = node.getChild(index)
                if (child == null) visited++ else collect(child, depth + 1, ancestor)
            }
        }

        private fun append(node: AccessibilityNodeInfo, bounds: Rect, parentId: Int?): Int? {
            val editable = node.isEditable
            val text = if (editable) null else node.text
            val description = if (editable) null else node.contentDescription
            val resourceId = node.viewIdResourceName
            if (text.isNullOrBlank() && description.isNullOrBlank() && resourceId.isNullOrBlank() &&
                !editable && !node.isClickable && !node.isLongClickable && !node.isScrollable &&
                !node.isFocused && !node.isSelected && !node.isCheckable
            ) return parentId
            if (nodes.length() == MAX_NODES) {
                full = true
                return parentId
            }
            val id = nodes.length() + 1
            val state = JSONObject()
                .put("enabled", node.isEnabled)
                .put("clickable", node.isClickable)
                .put("editable", editable)
                .put("focused", node.isFocused)
                .put("scrollable", node.isScrollable)
                .put("selected", node.isSelected)
                .put("checkable", node.isCheckable)
                .put("checked", checked(node))
                .put("heading", node.isHeading)
            val row = JSONObject()
                .put("id", id)
                .put("parentId", parentId ?: JSONObject.NULL)
                .put("className", value(node.className))
                .put("resourceId", value(resourceId))
                .put("text", value(text))
                .put("contentDescription", value(description))
                .put(
                    "bounds",
                    JSONObject()
                        .put("left", bounds.left)
                        .put("top", bounds.top)
                        .put("right", bounds.right)
                        .put("bottom", bounds.bottom),
                )
                .put("state", state)
            if (includeActions) {
                val actionList = node.actionList
                var canClick = false
                var canScrollForward = false
                var canScrollBackward = false
                var canSetText = false
                for (action in actionList) {
                    when (action.id) {
                        AccessibilityNodeInfo.ACTION_CLICK -> canClick = true
                        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> canScrollForward = true
                        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> canScrollBackward = true
                        AccessibilityNodeInfo.ACTION_SET_TEXT -> canSetText = true
                    }
                }
                row.put(
                    "actions",
                    JSONObject()
                        .put("click", canClick)
                        .put("scrollForward", canScrollForward)
                        .put("scrollBackward", canScrollBackward)
                        .put("setText", canSetText),
                )
            }
            val width = row.toString().toByteArray(StandardCharsets.UTF_8).size + if (id == 1) 0 else 1
            if (bytes + width > maxBytes) {
                full = true
                return parentId
            }
            nodes.put(row)
            liveNodes[id] = node
            bytes += width
            return id
        }

        fun finish(capturedAtMs: Long): JSONObject =
            result.put("capturedAtMs", capturedAtMs).put("truncated", truncated || full)

        private fun value(value: CharSequence?): Any {
            if (value == null || value.isBlank()) return JSONObject.NULL
            var end = 0
            var count = 0
            while (end < value.length && count < MAX_STRING) {
                end += Character.charCount(Character.codePointAt(value, end))
                count++
            }
            if (end < value.length) truncated = true
            return value.subSequence(0, end).toString()
        }

        private fun checked(node: AccessibilityNodeInfo): Any {
            if (!node.isCheckable) return JSONObject.NULL
            return when (checkedState?.invoke(node) as? Int) {
                1 -> true
                2 -> JSONObject.NULL
                else -> node.isChecked
            }
        }
    }

    private val checkedState =
        AccessibilityNodeInfo::class.java.methods.firstOrNull { it.name == "getChecked" && it.parameterCount == 0 }

    private fun ok(result: JSONObject): JSONObject = JSONObject().put("ok", true).put("result", result)
    private fun fail(code: String): Nothing = throw IOException(code)
}

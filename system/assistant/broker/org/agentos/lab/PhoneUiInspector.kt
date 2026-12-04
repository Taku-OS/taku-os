package org.agentos.lab

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.graphics.Point
import android.graphics.Rect
import android.os.Binder
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.system.exitProcess
import org.json.JSONArray
import org.json.JSONObject

object PhoneUiInspector {
    private const val MAX_BYTES = 24 * 1024
    private const val MAX_NODES = 200
    private const val MAX_VISITED = 800
    private const val MAX_DEPTH = 32
    private const val MAX_STRING = 512
    private val helperExitReserve = TimeUnit.MILLISECONDS.toNanos(100)
    private var stoppingHelper: Process? = null

    @JvmStatic
    @Throws(Exception::class)
    fun capture(screen: JSONObject, packageName: String, deadlineNanos: Long): JSONObject {
        val lock = PhoneTextInput.AUTOMATION_LOCK
        val available = deadlineNanos - System.nanoTime()
        if (available <= 0 || !lock.tryLock(available, TimeUnit.NANOSECONDS)) fail("UI_INSPECT_BUSY")
        try {
            if (stoppingHelper?.isAlive == true) fail("UI_INSPECT_BUSY")
            stoppingHelper = null
            if (System.nanoTime() >= deadlineNanos) fail("UI_INSPECT_TIMEOUT")
            val helper = ProcessBuilder("/system_ext/bin/taku-ui-inspect")
                .apply {
                    redirectError(File("/dev/null"))
                }.start()
            try {
                val read = FutureTask { helper.inputStream.use { it.readNBytes(MAX_BYTES + 1) } }
                Thread(read, "phone-inspect-output").apply { isDaemon = true }.start()
                helper.outputStream.use {
                    it.write(JSONObject().put("screen", screen).put("packageName", packageName)
                        .toString().toByteArray(Charsets.UTF_8))
                }
                val remaining = deadlineNanos - System.nanoTime() - helperExitReserve
                if (remaining <= 0 || !helper.waitFor(remaining, TimeUnit.NANOSECONDS)) fail("UI_INSPECT_TIMEOUT")
                val bytes = read.get((deadlineNanos - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
                if (helper.exitValue() != 0 || bytes.size > MAX_BYTES) fail("UI_INSPECT_UNAVAILABLE")
                val reply = JSONObject(String(bytes, Charsets.UTF_8))
                if (reply.optBoolean("ok")) return reply.getJSONObject("result")
                fail(when (val code = reply.optString("code")) {
                    "SCREEN_CHANGED", "UI_INSPECT_PROTECTED", "UI_INSPECT_BUSY", "UI_INSPECT_TIMEOUT" -> code
                    else -> "UI_INSPECT_UNAVAILABLE"
                })
            } finally {
                stopHelper(helper, deadlineNanos)
            }
        } catch (failure: TimeoutException) {
            fail("UI_INSPECT_TIMEOUT")
        } finally {
            lock.unlock()
        }
    }

    private fun stopHelper(helper: Process, deadlineNanos: Long) {
        if (!helper.isAlive) return
        stoppingHelper = helper
        synchronized(helper) {
            if (!helper.isAlive) return
            // ART's UNIXProcess inherits destroyForcibly(), which sends SIGTERM.
            val pid = helper.javaClass.getDeclaredField("pid").apply { isAccessible = true }.getInt(helper)
            android.os.Process.killProcess(pid)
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

    @JvmStatic
    fun main(args: Array<String>) {
        val response = try {
            Looper.prepareMainLooper()
            val request = System.`in`.readNBytes(4097)
            if (request.size > 4096) fail("UI_INSPECT_UNAVAILABLE")
            val input = JSONObject(String(request, Charsets.UTF_8))
            val screen = input.getJSONObject("screen")
            ok(inspectWindow(screen, input.getString("packageName")))
        } catch (failure: Exception) {
            var cause: Throwable = failure
            while (cause is InvocationTargetException && cause.targetException != null) cause = cause.targetException
            val code = when {
                cause is TimeoutException -> "UI_INSPECT_TIMEOUT"
                cause is IOException && cause.message in setOf("SCREEN_CHANGED", "UI_INSPECT_PROTECTED", "UI_INSPECT_BUSY") -> cause.message
                else -> "UI_INSPECT_UNAVAILABLE"
            }
            JSONObject().put("ok", false).put("code", code)
        }
        System.out.print(response.toString())
        exitProcess(0)
    }

    private fun inspectWindow(screen: JSONObject, packageName: String): JSONObject {
        val displayId = screen.getInt("displayId")
        if (displayId <= 0) fail("UI_INSPECT_UNAVAILABLE")
        val displayBounds = displayBounds(displayId)
        val callbacks = HandlerThread("phone-inspect-callbacks").apply { start() }
        try {
            val automation = connect(callbacks.looper)
            try {
                val clearCache = UiAutomation::class.java.getMethod("clearCache")
                val client = Class.forName("android.view.accessibility.AccessibilityInteractionClient")
                val connectionId = UiAutomation::class.java.getMethod("getConnectionId").invoke(automation) as Int
                val gate = WindowProtection(client, connectionId)
                val (window, root) = awaitWindow(automation, clearCache, displayId)
                // The broker checked the top App just before starting this helper; another App or window
                // on top now means the screen moved on, as in the checks after the read.
                if (root.windowId != window.id || root.packageName?.toString() != packageName) fail("SCREEN_CHANGED")
                gate.requireReadable(window.id)
                val snapshot = Snapshot(screen, window.id, packageName, displayBounds)
                snapshot.collect(root, 0, null)
                val capturedAtMs = System.currentTimeMillis()
                clearCache.invoke(automation)
                val current = topWindow(automation, displayId)
                if (current?.id != window.id) fail("SCREEN_CHANGED")
                val currentRoot = current.root
                if (currentRoot == null || currentRoot.windowId != window.id ||
                    currentRoot.packageName?.toString() != packageName) fail("SCREEN_CHANGED")
                gate.requireReadable(window.id)
                clearCache.invoke(automation)
                if (topWindow(automation, displayId)?.id != window.id) fail("SCREEN_CHANGED")
                return snapshot.finish(capturedAtMs)
            } finally {
                // A failed disconnect must not replace the read's result or failure. The helper exits
                // right after replying, and Android drops the connection with the process.
                try {
                    UiAutomation::class.java.getMethod("disconnect").invoke(automation)
                } catch (_: Exception) {
                }
            }
        } finally {
            callbacks.quitSafely()
        }
    }

    private fun awaitWindow(automation: UiAutomation, clearCache: java.lang.reflect.Method, displayId: Int): Pair<AccessibilityWindowInfo, AccessibilityNodeInfo> {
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
            .invoke(manager.getMethod("getInstance").invoke(null), id) as? Display ?: fail("UI_INSPECT_UNAVAILABLE")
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
        // UiAutomation's default connection cannot use Android's window screenshot protection check.
        val connection = Proxy.newProxyInstance(interfaceType.classLoader, arrayOf(interfaceType)) { _, method, args ->
            when (method.name) {
                "connect" -> {
                    val info = AccessibilityServiceInfo()
                    info.eventTypes = AccessibilityEvent.TYPES_ALL_MASK
                    info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
                    info.flags = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                        AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                    AccessibilityServiceInfo::class.java.getMethod("setCapabilities", Int::class.javaPrimitiveType)
                        .invoke(info, AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT or
                            AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT)
                    manager.getMethod("registerUiTestAutomationService", IBinder::class.java, clientType,
                        AccessibilityServiceInfo::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                        .invoke(service, owner, args[0], info, 0, args[1])
                    client = args[0]
                    null
                }
                "disconnect" -> {
                    client?.let { manager.getMethod("unregisterUiTestAutomationService", clientType).invoke(service, it) }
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
        private val check = client.getMethod("takeScreenshotOfWindow", Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, java.util.concurrent.Executor::class.java,
            AccessibilityService.TakeScreenshotCallback::class.java)
        private var earliestMs = 0L

        fun requireReadable(windowId: Int) {
            val pause = earliestMs - SystemClock.uptimeMillis()
            if (pause > 0) Thread.sleep(pause)
            val result = CompletableFuture<Int>()
            check.invoke(instance, connectionId, windowId, java.util.concurrent.Executor { it.run() },
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        screenshot.hardwareBuffer.close()
                        result.complete(0)
                    }
                    override fun onFailure(errorCode: Int) {
                        result.complete(errorCode)
                    }
                })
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

    private class Snapshot(
        screen: JSONObject,
        private val windowId: Int,
        private val packageName: String,
        private val displayBounds: Rect,
    ) {
        private val nodes = JSONArray()
        private val result = JSONObject().put("schema", "taku.ui-inspect/1").put("screen", screen)
            .put("window", JSONObject().put("id", windowId).put("packageName", packageName))
            .put("capturedAtMs", Long.MAX_VALUE).put("nodes", nodes).put("truncated", false)
        private var bytes = ok(result).toString().toByteArray(Charsets.UTF_8).size
        private var visited = 0
        private var truncated = false
        private var full = false

        fun collect(node: AccessibilityNodeInfo, depth: Int, parentId: Int?) {
            if (full) return
            if (visited == MAX_VISITED) {
                full = true
                return
            }
            visited++
            if (node.windowId != windowId || node.packageName?.toString() != packageName ||
                node.isPassword || node.isAccessibilityDataSensitive) return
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
                !node.isFocused && !node.isSelected && !node.isCheckable) return parentId
            if (nodes.length() == MAX_NODES) {
                full = true
                return parentId
            }
            val id = nodes.length() + 1
            val state = JSONObject().put("enabled", node.isEnabled).put("clickable", node.isClickable)
                .put("editable", editable).put("focused", node.isFocused).put("scrollable", node.isScrollable)
                .put("selected", node.isSelected).put("checkable", node.isCheckable).put("checked", checked(node))
            val row = JSONObject().put("id", id).put("parentId", parentId ?: JSONObject.NULL)
                .put("className", value(node.className)).put("resourceId", value(resourceId))
                .put("text", value(text)).put("contentDescription", value(description))
                .put("bounds", JSONObject().put("left", bounds.left).put("top", bounds.top)
                    .put("right", bounds.right).put("bottom", bounds.bottom))
                .put("state", state)
            val width = row.toString().toByteArray(Charsets.UTF_8).size + if (id == 1) 0 else 1
            if (bytes + width > MAX_BYTES) {
                full = true
                return parentId
            }
            nodes.put(row)
            bytes += width
            return id
        }

        fun finish(capturedAtMs: Long): JSONObject = result.put("capturedAtMs", capturedAtMs).put("truncated", truncated || full)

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

    private val checkedState = AccessibilityNodeInfo::class.java.methods.firstOrNull { it.name == "getChecked" && it.parameterCount == 0 }
    private fun ok(result: JSONObject): JSONObject = JSONObject().put("ok", true).put("result", result)
    private fun fail(code: String): Nothing = throw IOException(code)
}

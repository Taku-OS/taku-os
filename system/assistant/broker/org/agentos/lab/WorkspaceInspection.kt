package org.agentos.lab

import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** An explicit read of one authorized BScreen allocation. */
object WorkspaceInspection {
    private const val TIMEOUT = "UI_INSPECT_TIMEOUT"
    private const val UNAVAILABLE = "UI_INSPECT_UNAVAILABLE"
    private const val OWNER = 0
    private val workspaceFields = setOf("op", "action", "threadId", "screenKey", "generation", "allocationId")
    private val uuid = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
    private val screenKey = Regex("task-[a-f0-9]{20}")
    private val toolNames = setOf("inspect_ui", "taku_phone.inspect_ui", "taku_phone/inspect_ui", "taku_phone__inspect_ui")
    private val errorCodes = setOf(
        "INVALID_ARGUMENT", "PERMISSION_DENIED", "USER_LOCKED", "USER_UNAVAILABLE",
        "APPS_NOT_REQUESTED", "APP_NOT_ALLOWED", "UNHELD_APP_ON_TOP", "TURN_NOT_ACTIVE",
        "SCREEN_AGENT_PAUSED", "SCREEN_CHANGED", "UI_INSPECT_PROTECTED", "UI_INSPECT_BUSY",
        TIMEOUT, UNAVAILABLE,
    )
    private val rootTaskLine = Regex("""^RootTask id=(\d+) .*\bdisplayId=(-?\d+) userId=(\d+)$""")
    private val userStateField = Regex("""\bstate=([A-Z_]+)""")
    private const val SECTION = "--taku-workspace-inspection--"
    // $1 is the owner user and $2 a validated screen key; neither reaches the script text.
    private const val DEVICE_READ = "/system/bin/am get-current-user || exit 11; echo; echo $SECTION; " +
        "/system/bin/am get-started-user-state \"$1\" || exit 11; echo; echo $SECTION; " +
        "/system_ext/bin/phone-display removal-read \"$2\" || exit 12; echo; echo $SECTION; " +
        "/system/bin/am stack list || exit 13"
    private val topActivityLine = Regex("""\buserId=(\d+) visible=(?:true|false) topActivity=ComponentInfo\{([^/\s}]+)/([^\s}]+)\}$""")

    private sealed interface Target {
        val thread: String

        data class Workspace(
            override val thread: String,
            val key: String,
            val generation: String,
            val allocation: String,
        ) : Target

        data class Turn(override val thread: String, val turn: String) : Target {
            val identity: JSONObject = JSONObject().put("threadId", thread).put("turnId", turn)
        }
    }

    private data class TopTask(val rootId: Int, val taskId: Int, val packageName: String, val activity: String)

    class ToolResult internal constructor(private val facade: JSONObject, private val checkLease: (() -> Unit)?) {
        @Throws(InterruptedException::class)
        fun reply(): JSONObject = try {
            checkLease?.invoke()
            facade
        } catch (failure: IOException) {
            toolFailure(failureCode(failure))
        }
    }

    private data class Capture(
        val registry: DedicatedScreens,
        val lease: DedicatedScreens.InspectionLease,
        val packageName: String,
        val snapshot: JSONObject,
    ) {
        fun checkLease(deadline: Long) {
            registry.checkInspectionLease(lease, packageName, null, deadline)
            remainingNanos(deadline)
        }
    }

    @JvmStatic
    fun deadlineNanos(): Long = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)

    @JvmStatic
    @Throws(IOException::class)
    fun workspace(request: JSONObject): JSONObject {
        val deadline = deadlineNanos()
        try {
            if (request.keys().asSequence().toSet() != workspaceFields || request.opt("op") != "workspaces" ||
                request.opt("action") != "inspectUi"
            ) throw IOException("INVALID_ARGUMENT")
            val target = Target.Workspace(
                selector(request, "threadId", uuid), selector(request, "screenKey", screenKey),
                selector(request, "generation", uuid), selector(request, "allocationId", uuid),
            )
            val capture = inspect(target, deadline)
            capture.checkLease(deadline)
            return capture.snapshot
        } catch (stopped: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException(UNAVAILABLE)
        } catch (failure: Exception) {
            throw IOException(failureCode(failure))
        }
    }

    @JvmStatic
    @Throws(InterruptedException::class)
    fun tool(call: JSONObject): JSONObject = prepareTool(call, deadlineNanos()).reply()

    @JvmStatic
    @Throws(InterruptedException::class)
    fun prepareTool(call: JSONObject, deadlineNanos: Long): ToolResult {
        try {
            val tool = call.opt("tool") as? String ?: throw IOException("INVALID_ARGUMENT")
            if (!emptyArguments(call.opt("arguments")) || tool !in toolNames)
                throw IOException("INVALID_ARGUMENT")
            val thread = selector(call, "threadId", uuid)
            val turn = call.opt("turnId") as? String ?: throw IOException("INVALID_ARGUMENT")
            if (turn.isEmpty()) throw IOException("TURN_NOT_ACTIVE")
            if (turn.length > 128) throw IOException("INVALID_ARGUMENT")
            val target = Target.Turn(thread, turn)
            val capture = inspect(target, deadlineNanos)
            val envelope = JSONObject().put("ok", true).put("result", capture.snapshot)
            return ToolResult(PhoneNativeTools.text(envelope.toString())) {
                requireTurn(target, deadlineNanos)
                capture.checkLease(deadlineNanos)
            }
        } catch (stopped: InterruptedException) {
            throw stopped
        } catch (failure: Exception) {
            return ToolResult(toolFailure(failureCode(failure)), null)
        }
    }

    @JvmStatic
    @JvmOverloads
    fun toolFailure(code: String, message: String? = null): JSONObject {
        val safeCode = if (code in errorCodes) code else UNAVAILABLE
        val envelope = JSONObject().put("ok", false).put("code", safeCode).put("message", message ?: safeCode)
        return PhoneNativeTools.failure(envelope.toString())
    }

    /** Like the other phone tools, an omitted or null `arguments` is the empty call. */
    private fun emptyArguments(arguments: Any?): Boolean =
        arguments == null || arguments == JSONObject.NULL || arguments is JSONObject && arguments.length() == 0

    private fun selector(request: JSONObject, field: String, pattern: Regex): String {
        val value = request.opt(field) as? String ?: throw IOException("INVALID_ARGUMENT")
        if (!pattern.matches(value)) throw IOException("INVALID_ARGUMENT")
        return value
    }

    private fun inspect(target: Target, deadline: Long): Capture {
        requireTurn(target, deadline)
        val registry = DedicatedScreensOnDevice.shared()
        val lease = when (target) {
            is Target.Workspace -> registry.inspectionLease(
                target.thread, "", target.key, target.generation, target.allocation, deadline,
            )
            is Target.Turn -> registry.inspectionLease(target.thread, target.turn, null, null, null, deadline)
        }
        if (lease.userId() != OWNER) throw IOException("USER_UNAVAILABLE")
        val top = readDevice(lease, deadline)
        val blocked = blockedPackages(deadline)
        registry.checkInspectionLease(lease, top.packageName, blocked, deadline)
        requireTurn(target, deadline)
        val screen = JSONObject().put("threadId", lease.threadId()).put("screenKey", lease.screenKey())
            .put("generation", lease.generation()).put("allocationId", lease.allocationId())
            .put("displayId", lease.displayId()).put("controlRevision", lease.controlRevision())
        val snapshot = PhoneUiInspector.capture(screen, top.packageName, deadline)
        val owner = if (target is Target.Turn) VaultSecretScrubber.ownerKey(target.thread, target.turn) else null
        VaultSecretScrubber.redactUiSnapshot(lease.displayId(), owner, snapshot)
        if (readDevice(lease, deadline) != top) throw IOException("SCREEN_CHANGED")
        requireTurn(target, deadline)
        return Capture(registry, lease, top.packageName, snapshot).also { it.checkLease(deadline) }
    }

    private fun requireTurn(target: Target, deadline: Long) {
        if (target !is Target.Turn) return
        NativeBridge.lockInspection(deadline).use {
            if (!NativeBridge.phoneTurnActive(target.identity)) throw IOException("TURN_NOT_ACTIVE")
            // The pending notice stays queued; the turn's next phone call delivers its text.
            if (NativeBridge.phonePolicyChanges.containsKey(target.thread + "\n" + target.turn))
                throw IOException("SCREEN_CHANGED")
        }
    }

    /**
     * Owner, host and top task from one process: `am` user state, `phone-display` and `am stack
     * list` run in one shell, and each exit status keeps its own failure code.
     */
    private fun readDevice(lease: DedicatedScreens.InspectionLease, deadline: Long): TopTask {
        val (exit, output) = command(deadline, UNAVAILABLE, 1024 * 1024 + 32 * 1024,
            "/system/bin/sh", "-c", DEVICE_READ, "workspace-inspection", OWNER.toString(), lease.screenKey())
        when (exit) {
            0 -> Unit
            11 -> throw IOException("USER_UNAVAILABLE")
            12 -> throw IOException("SCREEN_CHANGED")
            else -> throw IOException(UNAVAILABLE)
        }
        val sections = output.split("\n$SECTION\n")
        if (sections.size != 4) throw IOException(UNAVAILABLE)
        if (sections[0].trim() != OWNER.toString()) throw IOException("USER_UNAVAILABLE")
        when (userState(sections[1])) {
            "RUNNING_UNLOCKED" -> Unit
            "BOOTING", "RUNNING_LOCKED", "RUNNING_UNLOCKING" -> throw IOException("USER_LOCKED")
            else -> throw IOException("USER_UNAVAILABLE")
        }
        val live = try {
            PhoneExecutionScreens.descriptor(lease.screenKey(), JSONObject(sections[2].trim()), false)
        } catch (_: Exception) {
            throw IOException("SCREEN_CHANGED")
        }
        if (live.generation != lease.generation() || live.displayId != lease.displayId())
            throw IOException("SCREEN_CHANGED")
        return topTask(sections[3], lease) ?: throw IOException(UNAVAILABLE)
    }

    /** Android prints either the bare state or `[UserState: id=0, state=RUNNING_UNLOCKED, ...]`. */
    private fun userState(output: String): String {
        val text = output.trim()
        if (Regex("[A-Z_]+").matches(text)) return text
        return userStateField.find(text)?.groupValues?.get(1) ?: ""
    }

    private fun topTask(stack: String, lease: DedicatedScreens.InspectionLease): TopTask? {
        var rootId: Int? = null
        var top: TopTask? = null
        // Android lists roots top to bottom and each root's leaf tasks bottom to top. Roots on
        // other displays only need a display ID, so their format cannot fail this screen's read.
        for (line in stack.lineSequence()) {
            if (line.startsWith("RootTask ")) {
                if (rootId != null) break
                val display = PhoneTasks.ROOT.matcher(line)
                if (!display.find() || display.group(1)?.toIntOrNull() != lease.displayId()) continue
                val root = rootTaskLine.matchEntire(line) ?: return null
                if (root.groupValues[3].toIntOrNull() != lease.userId()) return null
                rootId = root.groupValues[1].toIntOrNull() ?: return null
            } else if (rootId != null) {
                val leaf = PhoneTasks.CHILD.matcher(line)
                if (!leaf.find()) continue
                val taskId = leaf.group(1)?.toIntOrNull() ?: return null
                val activity = topActivityLine.find(line)
                top = if (activity != null && activity.groupValues[1].toIntOrNull() == lease.userId()) {
                    TopTask(rootId, taskId, activity.groupValues[2], activity.groupValues[3])
                } else null
            }
        }
        return top
    }

    private fun blockedPackages(deadline: Long): Set<String> {
        val waitMillis = TimeUnit.NANOSECONDS.toMillis(remainingNanos(deadline)).coerceAtLeast(1)
        try {
            CleanupWork(waitMillis).use {
                return WorkspacePolicy.blockedPackages(WorkspacePolicy.snapshot())
            }
        } catch (failure: CleanupWork.WaitFailed) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            throw IOException(TIMEOUT)
        }
    }

    private fun remainingNanos(deadline: Long): Long {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0) throw IOException(TIMEOUT)
        return remaining
    }

    private fun command(deadline: Long, failureCode: String, limit: Int, vararg args: String): Pair<Int, String> {
        remainingNanos(deadline)
        val process = try {
            ProcessBuilder(*args).redirectErrorStream(true).start()
        } catch (_: IOException) {
            throw IOException(failureCode)
        }
        val output = FutureTask { process.inputStream.use { it.readNBytes(limit + 1) } }
        try {
            process.outputStream.close()
            Thread(output, "workspace-inspection-command").apply { isDaemon = true }.start()
            val bytes = output.get(remainingNanos(deadline), TimeUnit.NANOSECONDS)
            if (bytes.size > limit) throw IOException(failureCode)
            if (!process.waitFor(remainingNanos(deadline), TimeUnit.NANOSECONDS)) throw IOException(TIMEOUT)
            return process.exitValue() to String(bytes, Charsets.UTF_8)
        } catch (_: TimeoutException) {
            throw IOException(TIMEOUT)
        } catch (_: ExecutionException) {
            throw IOException(failureCode)
        } finally {
            if (process.isAlive) process.destroyForcibly()
            output.cancel(true)
        }
    }

    private fun failureCode(failure: Exception): String {
        val code = failure.message
        return if (failure is IOException && code != null && code in errorCodes) code else UNAVAILABLE
    }
}

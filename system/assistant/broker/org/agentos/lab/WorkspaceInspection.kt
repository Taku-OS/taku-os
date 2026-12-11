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
            if (call.optJSONObject("arguments")?.length() != 0 || tool !in toolNames)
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
    fun toolFailure(code: String): JSONObject {
        val safeCode = if (code in errorCodes) code else UNAVAILABLE
        val envelope = JSONObject().put("ok", false).put("code", safeCode).put("message", safeCode)
        return PhoneNativeTools.failure(envelope.toString())
    }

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
        requireOwner(deadline)
        requireHost(lease, deadline)
        val top = readTopTask(lease, deadline) ?: throw IOException(UNAVAILABLE)
        val blocked = blockedPackages(deadline)
        registry.checkInspectionLease(lease, top.packageName, blocked, deadline)
        requireTurn(target, deadline)
        val screen = JSONObject().put("threadId", lease.threadId()).put("screenKey", lease.screenKey())
            .put("generation", lease.generation()).put("allocationId", lease.allocationId())
            .put("displayId", lease.displayId()).put("controlRevision", lease.controlRevision())
        val snapshot = PhoneUiInspector.capture(screen, top.packageName, deadline)
        val owner = if (target is Target.Turn) VaultSecretScrubber.ownerKey(target.thread, target.turn) else null
        VaultSecretScrubber.redactUiSnapshot(lease.displayId(), owner, snapshot)
        requireOwner(deadline)
        requireHost(lease, deadline)
        if (readTopTask(lease, deadline) != top) throw IOException("SCREEN_CHANGED")
        requireTurn(target, deadline)
        return Capture(registry, lease, top.packageName, snapshot).also { it.checkLease(deadline) }
    }

    private fun requireTurn(target: Target, deadline: Long) {
        if (target !is Target.Turn) return
        NativeBridge.lockInspection(deadline).use {
            if (!NativeBridge.phoneTurnActive(target.identity)) throw IOException("TURN_NOT_ACTIVE")
            if (NativeBridge.phonePolicyChanges.containsKey(target.thread + "\n" + target.turn))
                throw IOException("PERMISSION_DENIED")
        }
    }

    private fun requireOwner(deadline: Long) {
        if (command(deadline, "USER_UNAVAILABLE", 256, "/system/bin/am", "get-current-user").trim() != OWNER.toString())
            throw IOException("USER_UNAVAILABLE")
        val state = command(deadline, "USER_UNAVAILABLE", 256, "/system/bin/am", "get-started-user-state", OWNER.toString()).trim()
        when (state) {
            "RUNNING_UNLOCKED" -> return
            "BOOTING", "RUNNING_LOCKED", "RUNNING_UNLOCKING" -> throw IOException("USER_LOCKED")
            else -> throw IOException("USER_UNAVAILABLE")
        }
    }

    private fun requireHost(lease: DedicatedScreens.InspectionLease, deadline: Long) {
        val status = command(deadline, "SCREEN_CHANGED", 16 * 1024,
            "/system_ext/bin/phone-display", "removal-read", lease.screenKey())
        val live = try {
            PhoneExecutionScreens.descriptor(lease.screenKey(), JSONObject(status), false)
        } catch (_: Exception) {
            throw IOException("SCREEN_CHANGED")
        }
        if (live.generation != lease.generation() || live.displayId != lease.displayId())
            throw IOException("SCREEN_CHANGED")
    }

    private fun readTopTask(lease: DedicatedScreens.InspectionLease, deadline: Long): TopTask? {
        val stack = command(deadline, UNAVAILABLE, 1024 * 1024, "/system/bin/am", "stack", "list")
        var rootId: Int? = null
        var top: TopTask? = null
        // Android lists roots top to bottom and each root's leaf tasks bottom to top.
        for (line in stack.lineSequence()) {
            if (line.startsWith("RootTask ")) {
                if (rootId != null) break
                val root = rootTaskLine.matchEntire(line) ?: return null
                if (root.groupValues[2].toIntOrNull() != lease.displayId()) continue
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

    private fun command(deadline: Long, failureCode: String, limit: Int, vararg args: String): String {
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
            if (process.exitValue() != 0) throw IOException(failureCode)
            return String(bytes, Charsets.UTF_8)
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

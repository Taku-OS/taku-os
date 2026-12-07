package org.agentos.lab

import java.io.File
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.json.JSONObject

/**
 * On-device singleton wiring [ShortcutEngine] to [DedicatedScreensOnDevice], [PhoneAppCatalog],
 * [PhoneAppLaunch], [WorkspaceControl], [AndroidUiAccess.DEVICE_BACKEND], and [NativeBridge].
 */
internal object ShortcutEngineOnDevice {
    private const val OWNER_USER = 0
    private val STORE_DIR = File(TaskBroker.ROOT, "shortcuts")

    @Volatile
    private var instance: ShortcutEngine? = null

    @JvmStatic
    @Synchronized
    fun shared(): ShortcutEngine {
        instance?.let { return it }
        val engine = ShortcutEngine(
            store = ShortcutStore(STORE_DIR),
            env = DeviceEnvironment,
        )
        DedicatedScreensOnDevice.shared().policyListener { blocked ->
            engine.onPackagesBlocked(blocked)
        }
        instance = engine
        return engine
    }

    @JvmStatic
    fun initialize() {
        shared().recoverOnStartup()
    }

    @JvmStatic
    @Throws(IOException::class)
    fun control(request: JSONObject): JSONObject {
        val method = request.optString("method")
        if (method.isEmpty()) throw IOException("INVALID_ARGUMENT")
        val rawArg = if (request.has("rawArg") && !request.isNull("rawArg")) {
            request.getString("rawArg")
        } else null
        return if (rawArg != null) {
            shared().dispatch(method, rawArg)
        } else {
            val params = request.optJSONObject("params") ?: JSONObject()
            shared().dispatch(method, params)
        }
    }

    @JvmStatic
    fun listModelShortcutsTool(): JSONObject = try {
        val result = shared().listModelShortcuts()
        PhoneNativeTools.text(JSONObject().put("ok", true).put("result", result).toString())
    } catch (failure: Exception) {
        modelToolFailure(ShortcutEngine.normalizeErrorCode(failure))
    }

    @JvmStatic
    fun modelToolFailure(code: String): JSONObject {
        val envelope = JSONObject().put("ok", false).put("code", code).put("message", code)
        return PhoneNativeTools.failure(envelope.toString())
    }

    private object DeviceEnvironment : ShortcutEngine.Environment {
        override val uiBackend: AndroidUiAccess.Backend = AndroidUiAccess.DEVICE_BACKEND

        override fun requireOwnerUnlocked(deadlineNanos: Long) {
            val currentUser = command(deadlineNanos, "USER_UNAVAILABLE", 256, "/system/bin/am", "get-current-user").trim()
            if (currentUser != OWNER_USER.toString()) {
                instance?.onOwnerUnavailable()
                throw IOException("USER_UNAVAILABLE")
            }
            val state = command(
                deadlineNanos,
                "USER_UNAVAILABLE",
                256,
                "/system/bin/am",
                "get-started-user-state",
                OWNER_USER.toString(),
            ).trim()
            when (state) {
                "RUNNING_UNLOCKED" -> return
                "BOOTING", "RUNNING_LOCKED", "RUNNING_UNLOCKING" -> {
                    instance?.onOwnerUnavailable()
                    throw IOException("USER_LOCKED")
                }
                else -> {
                    instance?.onOwnerUnavailable()
                    throw IOException("USER_UNAVAILABLE")
                }
            }
        }

        override fun requireLaunchableApp(packageName: String, normalizedComponent: String): ShortcutEngine.AppMetadata {
            val metadata = PhoneAppCatalog.requireLaunchableComponent(packageName, normalizedComponent)
            return ShortcutEngine.AppMetadata(
                label = metadata.optString("label").ifBlank { packageName },
                launchComponent = metadata.getString("launchComponent"),
            )
        }

        override fun resolveLaunchablePackage(packageName: String): ShortcutEngine.AppMetadata? = try {
            val metadata = PhoneAppCatalog.requireLaunchable(packageName)
            ShortcutEngine.AppMetadata(
                label = metadata.optString("label").ifBlank { packageName },
                launchComponent = metadata.getString("launchComponent"),
            )
        } catch (_: Exception) {
            null
        }

        override fun launchStandalone(
            subjectId: String,
            subjectKind: DedicatedScreens.SubjectKind,
            packageName: String,
            normalizedComponent: String,
            label: String,
        ): DedicatedScreens.StandaloneLease {
            val metadata = PhoneAppCatalog.requireLaunchableComponent(packageName, normalizedComponent)
            return DedicatedScreensOnDevice.shared().launchStandalone(subjectId, subjectKind, packageName, label) { handle ->
                PhoneAppLaunch.open(handle, packageName, normalizedComponent, metadata)
            }
        }

        override fun releaseStandalone(
            subjectId: String,
            screenKey: String,
            generation: String,
            allocationId: String,
        ): Boolean = DedicatedScreensOnDevice.shared().releaseStandalone(subjectId, screenKey, generation, allocationId)

        override fun checkStandaloneLease(
            lease: DedicatedScreens.StandaloneLease,
            expectedPackage: String,
            deadlineNanos: Long,
        ) {
            val blocked = blockedPackages(deadlineNanos)
            DedicatedScreensOnDevice.shared().checkStandaloneLease(lease, expectedPackage, blocked, deadlineNanos)
            requireHostLive(lease.screenKey(), lease.generation(), lease.displayId(), deadlineNanos)
        }

        override fun <T> withStandaloneInput(
            lease: DedicatedScreens.StandaloneLease,
            expectedPackage: String,
            deadlineNanos: Long,
            block: () -> T,
        ): T {
            var out: T? = null
            DedicatedScreensOnDevice.shared().withStandaloneInput(lease, expectedPackage, deadlineNanos) {
                requireHostLive(lease.screenKey(), lease.generation(), lease.displayId(), deadlineNanos)
                out = block()
                JSONObject()
            }
            @Suppress("UNCHECKED_CAST")
            return out as T
        }

        override fun sendExploreInput(
            lease: DedicatedScreens.StandaloneLease,
            expectedPackage: String,
            input: JSONObject,
            deadlineNanos: Long,
        ) {
            DedicatedScreensOnDevice.shared().withStandaloneInput(lease, expectedPackage, deadlineNanos) { screen ->
                requireHostLive(lease.screenKey(), lease.generation(), lease.displayId(), deadlineNanos)
                WorkspaceControl.input(screen, input)
            }
        }

        override fun <T> withTurnShortcut(
            threadId: String,
            turnId: String,
            expectedPackage: String,
            appInput: Boolean,
            deadlineNanos: Long,
            block: (DedicatedScreens.InspectionLease, () -> Unit) -> T,
        ): T = DedicatedScreensOnDevice.shared().withTurnShortcut(
            threadId,
            turnId,
            expectedPackage,
            appInput,
            deadlineNanos,
        ) { lease, recheck ->
            requireHostLive(lease.screenKey(), lease.generation(), lease.displayId(), deadlineNanos)
            block(lease) {
                recheck.run()
                requireHostLive(lease.screenKey(), lease.generation(), lease.displayId(), deadlineNanos)
            }
        }

        override fun reconcileAbandonedHost(screenKey: String, generation: String): Boolean =
            DedicatedScreensOnDevice.shared().reconcileAbandonedHost(screenKey, generation)

        override fun onModelAccessRevoked(shortcutId: String) {
            NativeBridge.invalidateShortcutApprovals(shortcutId)
        }

        private fun requireHostLive(screenKey: String, generation: String, displayId: Int, deadlineNanos: Long) {
            val status = command(
                deadlineNanos,
                "SCREEN_CHANGED",
                16 * 1024,
                "/system_ext/bin/phone-display",
                "removal-read",
                screenKey,
            )
            val live = try {
                PhoneExecutionScreens.descriptor(screenKey, JSONObject(status), false)
            } catch (_: Exception) {
                throw IOException("SCREEN_CHANGED")
            }
            if (live.generation != generation || live.displayId != displayId) {
                throw IOException("SCREEN_CHANGED")
            }
        }

        private fun blockedPackages(deadlineNanos: Long): Set<String> {
            val remaining = deadlineNanos - System.nanoTime()
            if (remaining <= 0) throw IOException("UI_INSPECT_TIMEOUT")
            val waitMillis = TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1)
            return try {
                CleanupWork(waitMillis).use {
                    WorkspacePolicy.blockedPackages(WorkspacePolicy.snapshot())
                }
            } catch (_: CleanupWork.WaitFailed) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                throw IOException("UI_INSPECT_TIMEOUT")
            }
        }

        private fun command(deadlineNanos: Long, failureCode: String, limit: Int, vararg args: String): String {
            val remaining = deadlineNanos - System.nanoTime()
            if (remaining <= 0) throw IOException("UI_INSPECT_TIMEOUT")
            val process = try {
                ProcessBuilder(*args).redirectErrorStream(true).start()
            } catch (_: IOException) {
                throw IOException(failureCode)
            }
            val output = FutureTask { process.inputStream.use { it.readNBytes(limit + 1) } }
            try {
                process.outputStream.close()
                Thread(output, "shortcut-engine-cmd").apply { isDaemon = true }.start()
                val left = (deadlineNanos - System.nanoTime()).coerceAtLeast(1)
                val bytes = output.get(left, TimeUnit.NANOSECONDS)
                if (bytes.size > limit) throw IOException(failureCode)
                val waitLeft = (deadlineNanos - System.nanoTime()).coerceAtLeast(1)
                if (!process.waitFor(waitLeft, TimeUnit.NANOSECONDS)) throw IOException("UI_INSPECT_TIMEOUT")
                if (process.exitValue() != 0) throw IOException(failureCode)
                return String(bytes, Charsets.UTF_8)
            } catch (_: TimeoutException) {
                throw IOException("UI_INSPECT_TIMEOUT")
            } catch (_: ExecutionException) {
                throw IOException(failureCode)
            } finally {
                if (process.isAlive) process.destroyForcibly()
                output.cancel(true)
            }
        }
    }
}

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
        // Recovery runs once, whenever the engine is first built: at broker start, or on the first
        // Shortcut call if startup could not open the store.
        engine.recoverOnStartup()
        DedicatedScreensOnDevice.shared().policyListener { blocked ->
            engine.onPackagesBlocked(blocked)
        }
        instance = engine
        return engine
    }

    @JvmStatic
    fun initialize() {
        shared()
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

    /** The assistant's Taku AI consumer; its text scene is "App text processing". */
    private const val AI_CONSUMER = "org.agentos.assistant"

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

        override val enableTriggerScheduler: Boolean = true

        override fun readDeviceEnv(deadlineNanos: Long): JSONObject {
            val nowMs = System.currentTimeMillis()
            val cal = java.util.Calendar.getInstance()
            cal.timeInMillis = nowMs
            val dow = when (cal.get(java.util.Calendar.DAY_OF_WEEK)) {
                java.util.Calendar.MONDAY -> 1
                java.util.Calendar.TUESDAY -> 2
                java.util.Calendar.WEDNESDAY -> 3
                java.util.Calendar.THURSDAY -> 4
                java.util.Calendar.FRIDAY -> 5
                java.util.Calendar.SATURDAY -> 6
                else -> 7
            }
            val dowName = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")[dow - 1]
            // A signal that cannot be read is null, never a guess: triggers on it do not fire.
            val (batteryLevel, charging) = try {
                ShortcutDeviceSignals.parseBattery(command(deadlineNanos, "UI_INSPECT_UNAVAILABLE", 16 * 1024, "/system/bin/dumpsys", "battery"))
            } catch (_: Exception) {
                null to null
            }
            val wifiConnected = try {
                ShortcutDeviceSignals.parseWifiStatus(command(deadlineNanos, "UI_INSPECT_UNAVAILABLE", 16 * 1024, "/system/bin/cmd", "wifi", "status"))
            } catch (_: Exception) {
                null
            }

            return JSONObject()
                .put("batteryLevel", batteryLevel ?: JSONObject.NULL)
                .put("charging", charging ?: JSONObject.NULL)
                .put("wifiConnected", wifiConnected ?: JSONObject.NULL)
                .put("hour", cal.get(java.util.Calendar.HOUR_OF_DAY))
                .put("minute", cal.get(java.util.Calendar.MINUTE))
                .put("dayOfWeek", dowName)
                .put("dayOfWeekNum", dow)
                .put("timestampMs", nowMs)
        }

        override fun readSetting(namespace: String, key: String, deadlineNanos: Long): String? = try {
            val raw = command(deadlineNanos, "UI_INSPECT_UNAVAILABLE", 2048, "/system/bin/settings", "get", namespace, key).trim()
            if (raw == "null") null else raw
        } catch (_: Exception) {
            null
        }

        override fun writeSetting(namespace: String, key: String, value: String, deadlineNanos: Long): Boolean = try {
            command(deadlineNanos, "ACTION_REJECTED", 2048, "/system/bin/settings", "put", namespace, key, value)
            true
        } catch (_: Exception) {
            false
        }

        override fun searchMemory(query: String, limit: Int, deadlineNanos: Long): JSONObject = try {
            val res = MemoryBridge.provider("search", JSONObject().put("query", query).put("limit", limit))
            val items = res.optJSONArray("items")
                ?: res.optJSONArray("memories")
                ?: res.optJSONArray("results")
                ?: org.json.JSONArray()
            val summaryLines = ArrayList<String>()
            for (i in 0 until minOf(items.length(), limit)) {
                val item = items.optJSONObject(i) ?: continue
                val text = item.optString("summary")
                    .ifBlank { item.optString("title") }
                    .ifBlank { item.optString("body") }
                    .ifBlank { item.optString("text") }
                    .take(180)
                if (text.isNotBlank()) summaryLines.add("- $text")
            }
            JSONObject()
                .put("count", items.length())
                .put("items", items)
                .put("summary", summaryLines.joinToString("\n"))
        } catch (_: Exception) {
            JSONObject()
                .put("count", 0)
                .put("items", org.json.JSONArray())
                .put("summary", "")
        }

        override fun runSystemAi(prompt: String, timeoutMs: Int, deadlineNanos: Long): String? = try {
            val req = JSONObject()
                .put("consumer", AI_CONSUMER)
                .put("role", "text")
                .put("prompt", prompt.take(7_800))
            val resp = SystemAi.generate(req)
            resp.optString("text").ifBlank { null }
        } catch (_: Exception) {
            null
        }

        /**
         * Same consumer and route as [runSystemAi] (the assistant's Taku AI switch and "App text
         * processing"), but checks why it cannot run first, as notification AI actions do.
         */
        override fun compileWithSystemAi(prompt: String, timeoutMs: Int, deadlineNanos: Long): String =
            answerWithSystemAi(prompt, timeoutMs, deadlineNanos, "compile flows")

        override fun answerWithSystemAi(prompt: String, timeoutMs: Int, deadlineNanos: Long, purpose: String): String {
            fun unavailable(reason: String, detail: String): Nothing = throw ShortcutFailure("AI_UNAVAILABLE", reason, detail)
            val config = try {
                SystemAi.config()
            } catch (_: Exception) {
                unavailable("unavailable", "System AI is unavailable right now.")
            }
            if (!config.optBoolean("enabled")) {
                unavailable("paused", "Taku AI is paused. Resume it in Taku AI settings to $purpose.")
            }
            if (config.optJSONObject("apps")?.optBoolean(AI_CONSUMER, false) != true) {
                unavailable("assistant_off", "Taku AI is off for Taku Assistant. Turn it on in Taku AI settings to $purpose.")
            }
            val bound = try {
                MagpieSettings.binding(AI_CONSUMER, "text").isNotEmpty()
            } catch (_: Exception) {
                false
            }
            if (!bound) unavailable("no_model", "No model is set for App text processing. Choose one in Taku AI settings.")
            if (prompt.length > 7_800) unavailable("unavailable", "The text is too long for System AI.")
            val text = try {
                SystemAi.generate(JSONObject().put("consumer", AI_CONSUMER).put("role", "text").put("prompt", prompt))
                    .optString("text")
            } catch (e: Exception) {
                when (SystemAi.errorCode(e)) {
                    "rate_limited" -> unavailable("busy", "System AI is busy. Try again shortly.")
                    "timeout" -> unavailable("timeout", "System AI did not answer in time. Try again.")
                    "disabled" -> unavailable("assistant_off", "Taku AI is off for Taku Assistant. Turn it on in Taku AI settings to $purpose.")
                    else -> unavailable("unavailable", "System AI is unavailable right now.")
                }
            }
            if (text.isBlank()) unavailable("unavailable", "System AI returned an empty answer.")
            return text
        }

        override fun postNotification(title: String, body: String, channel: String, deadlineNanos: Long): Boolean = try {
            command(
                deadlineNanos,
                "UI_INSPECT_UNAVAILABLE",
                4096,
                "/system/bin/am",
                "broadcast",
                "--user",
                OWNER_USER.toString(),
                "-a",
                "org.agentos.assistant.SHORTCUT_NOTIFY",
                "-n",
                "org.agentos.assistant/.TaskNotificationReceiver",
                "--es",
                "title",
                title.take(120),
                "--es",
                "body",
                body.take(500),
                "--es",
                "channel",
                channel,
            )
            true
        } catch (_: Exception) {
            false
        }

        override fun saveNotebookNote(
            title: String,
            body: String,
            category: String,
            sourcePackage: String,
            sourceLabel: String,
            sourceUrl: String,
            deadlineNanos: Long,
        ): JSONObject {
            val payload = JSONObject()
                .put("title", title.take(280))
                .put("text", body.take(4000))
            if (category.isNotEmpty()) payload.put("category", category.take(80))
            if (sourcePackage.isNotEmpty()) payload.put("sourcePackage", sourcePackage.take(200))
            if (sourceLabel.isNotEmpty()) payload.put("sourceLabel", sourceLabel.take(200))
            if (sourceUrl.isNotEmpty()) payload.put("sourceUrl", sourceUrl.take(512))
            val out = command(
                deadlineNanos,
                "NOTEBOOK_UNAVAILABLE",
                16384,
                "/system/bin/content",
                "call",
                "--user",
                OWNER_USER.toString(),
                "--uri",
                "content://org.agentos.notebook",
                "--method",
                "saveNote",
                "--arg",
                payload.toString(),
            )
            val parsed = MemoryBridge.contentResult(out)
                ?: throw IOException("NOTEBOOK_UNAVAILABLE")
            if (!parsed.optBoolean("ok", false)) {
                throw IOException(parsed.optString("error", parsed.optString("code", "NOTEBOOK_UNAVAILABLE")))
            }
            return parsed.optJSONObject("result") ?: JSONObject()
        }

        override fun resolveForegroundApp(): JSONObject? = try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            val out = command(deadline, "UI_INSPECT_UNAVAILABLE", 16384, "/system/bin/sh", "-c", "dumpsys window | grep mCurrentFocus")
            val match = Regex("([a-zA-Z0-9._]+)/([a-zA-Z0-9._\$]+)").find(out)
            if (match != null) {
                val pkg = match.groupValues[1]
                val act = match.groupValues[2].substringAfterLast('.')
                JSONObject().put("packageName", pkg).put("screenName", act)
            } else null
        } catch (_: Exception) {
            null
        }

        override fun resolveSidekickContext(
            packageName: String,
            eventType: String,
            eventTsMs: Long,
            minNoteTsMs: Long,
        ): JSONObject? {
            if (packageName != "com.flyersoft.moonreader" && packageName != "com.flyersoft.moonreaderp") {
                return null
            }
            // On enforcing production ROMs, taku_broker runs without untrusted app_data_file read
            // permission; canRead() fails closed cleanly and Moon+ Reader Copy falls back to clipboard.
            val dbPath = "/data/data/$packageName/databases/mrbooks.db"
            val dbFile = File(dbPath)
            if (!dbFile.isFile || !dbFile.canRead()) return null
            return try {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                val out = command(
                    deadline,
                    "UI_INSPECT_UNAVAILABLE",
                    16384,
                    "/system/bin/sqlite3",
                    "-readonly",
                    "-json",
                    dbPath,
                    "SELECT book, original, time FROM notes WHERE length(trim(original)) > 0 ORDER BY _id DESC LIMIT 1;",
                ).trim()
                if (out.isEmpty() || !out.startsWith("[")) return null
                val rows = org.json.JSONArray(out)
                if (rows.length() == 0) return null
                val row = rows.getJSONObject(0)
                val book = row.optString("book", "").trim()
                val passage = row.optString("original", "").trim()
                val noteTimeMs: Long = row.optLong("time", 0L)
                if (passage.isEmpty()) return null
                if (eventType != "manual") {
                    // Require a note strictly newer than any previously consumed highlight AND
                    // committed right around this click (never reuse an older highlight from another page).
                    if (noteTimeMs <= 0L || noteTimeMs <= minNoteTsMs) return null
                    if (noteTimeMs < eventTsMs - 2_000L || noteTimeMs > System.currentTimeMillis() + 5_000L) return null
                }
                JSONObject()
                    .put("selection", passage)
                    .put("screenName", book.ifEmpty { "Moon+ Reader" })
                    .put("ts", noteTimeMs)
            } catch (_: Exception) {
                null
            }
        }

        override fun readClipboard(deadlineNanos: Long): String {
            val out = try {
                command(
                deadlineNanos,
                "CLIPBOARD_UNAVAILABLE",
                64 * 1024,
                "/system/bin/content",
                "call",
                "--user",
                OWNER_USER.toString(),
                "--uri",
                "content://org.agentos.assistant.open-access",
                "--method",
                "shortcuts/clipboardGet",
                "--arg",
                "{}",
                )
            } catch (_: IOException) {
                throw IOException("CLIPBOARD_UNAVAILABLE")
            }
            val result = MemoryBridge.contentResult(out)?.optJSONObject("result")
            if (result == null || !result.has("text")) throw IOException("CLIPBOARD_UNAVAILABLE")
            return result.optString("text", "")
        }

        override fun writeClipboard(text: String, deadlineNanos: Long): Boolean = try {
            val arg = JSONObject().put("text", text.take(8192)).toString()
            val out = command(
                deadlineNanos,
                "CLIPBOARD_UNAVAILABLE",
                8192,
                "/system/bin/content",
                "call",
                "--user",
                OWNER_USER.toString(),
                "--uri",
                "content://org.agentos.assistant.open-access",
                "--method",
                "shortcuts/clipboardSet",
                "--arg",
                arg,
            )
            val parsed = MemoryBridge.contentResult(out)
            parsed?.optBoolean("ok", false) == true &&
                parsed.optJSONObject("result")?.optBoolean("copied", false) == true
        } catch (_: Exception) {
            false
        }

        override fun sendMediaControl(action: String, deadlineNanos: Long): Boolean {
            val keyCode = when (action) {
                "playPause" -> "85"
                "next" -> "87"
                "previous" -> "88"
                "volumeUp" -> "24"
                "volumeDown" -> "25"
                "mute" -> "164"
                else -> return false
            }
            return try {
                command(deadlineNanos, "ACTION_REJECTED", 1024, "/system/bin/input", "keyevent", keyCode)
                true
            } catch (_: Exception) {
                false
            }
        }

        override fun resolveVaultHttpSecret(url: String, vaultId: String, field: String): PhoneVault.ResolvedHttpSecret =
            // Shortcut runs belong to the owner user (requireOwnerUnlocked), so its Vault is the one used.
            PhoneVault.resolveHttpSecret(OWNER_USER, url, vaultId, field, "shortcut")

        override fun httpFetch(
            method: String,
            url: String,
            headers: Map<String, String>,
            body: String?,
            timeoutMs: Int,
            deadlineNanos: Long,
        ): JSONObject = httpFetchWithAllowedHosts(method, url, headers, body, timeoutMs, deadlineNanos, null)

        override fun httpFetchWithAllowedHosts(
            method: String,
            url: String,
            headers: Map<String, String>,
            body: String?,
            timeoutMs: Int,
            deadlineNanos: Long,
            allowedRedirectHosts: Set<String>?,
        ): JSONObject {
            // Redirects are followed here, GET only and at most 5 hops, so that every hop passes the
            // same URL allowlist (and Vault allowedHttpHosts) as the original request.
            var currentUrl = url
            var hops = 0
            var conn: java.net.HttpURLConnection
            while (true) {
                if (!ShortcutFlow.isAllowedHttpUrl(currentUrl)) throw IOException("INVALID_ARGUMENT")
                // Resolve and check every address before each hop; Vault requests never go to loopback.
                ShortcutNetGuard.check(currentUrl, allowLoopback = allowedRedirectHosts == null)
                if (allowedRedirectHosts != null) {
                    val hopHost = try { java.net.URI(currentUrl.trim()).host?.lowercase(java.util.Locale.US) } catch (_: Exception) { null }
                    if (hopHost == null || hopHost !in allowedRedirectHosts) throw IOException("HOST_NOT_ALLOWED")
                }
                conn = try {
                    java.net.URI(currentUrl.trim()).toURL().openConnection() as java.net.HttpURLConnection
                } catch (_: Exception) {
                    throw IOException("HTTP_FAILED")
                }
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()).coerceAtLeast(500L)
                val effTimeout = minOf(timeoutMs.toLong(), remainingMs).toInt()
                try {
                    conn.requestMethod = method
                    conn.connectTimeout = effTimeout
                    conn.readTimeout = effTimeout
                    conn.instanceFollowRedirects = false
                    for ((k, v) in headers) conn.setRequestProperty(k, v)
                    if (body != null && (method == "POST" || method == "PUT")) {
                        conn.doOutput = true
                        if (!headers.keys.any { it.equals("Content-Type", ignoreCase = true) }) {
                            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                        }
                        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                    }
                    val code = conn.responseCode
                    val location = conn.getHeaderField("Location")
                    if (method != "GET" || code !in setOf(301, 302, 303, 307, 308) || location == null) break
                    if (++hops > 5) throw IOException("HTTP_FAILED")
                    currentUrl = java.net.URI(currentUrl.trim()).resolve(location.trim()).toString()
                } catch (e: IOException) {
                    conn.disconnect()
                    throw if (e.message == "INVALID_ARGUMENT" || e.message == "HOST_NOT_ALLOWED" || e.message == "HTTPS_REQUIRED" || e.message == "ADDRESS_NOT_ALLOWED") e else IOException("HTTP_FAILED", e)
                } catch (e: Exception) {
                    conn.disconnect()
                    throw IOException("HTTP_FAILED", e)
                }
                conn.disconnect()
            }
            try {
                val status = conn.responseCode
                val stream = if (status in 200..399) conn.inputStream else (conn.errorStream ?: conn.inputStream)
                val maxBytes = 128 * 1024
                val rawBytes = if (stream != null) {
                    stream.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(4096)
                        var n: Int
                        while (input.read(buf).also { n = it } > 0) {
                            val allow = minOf(n, maxBytes - out.size())
                            if (allow > 0) out.write(buf, 0, allow)
                            if (out.size() >= maxBytes) break
                        }
                        out.toByteArray()
                    }
                } else ByteArray(0)
                val respBody = String(rawBytes, Charsets.UTF_8)
                val res = JSONObject()
                    .put("status", status)
                    .put("ok", status in 200..299)
                    .put("body", respBody)
                val trimmed = respBody.trim()
                try {
                    when {
                        trimmed.startsWith("{") -> res.put("json", JSONObject(trimmed))
                        trimmed.startsWith("[") -> res.put("json", org.json.JSONArray(trimmed))
                    }
                } catch (_: Exception) {
                }
                return res
            } catch (e: IOException) {
                throw IOException("HTTP_FAILED", e)
            } finally {
                conn.disconnect()
            }
        }

        override fun listLaunchableApps(): List<JSONObject> = try {
            val resp = PhoneAppCatalog.query(JSONObject().put("limit", 50))
            val arr = resp.optJSONArray("apps") ?: org.json.JSONArray()
            val out = ArrayList<JSONObject>(arr.length())
            for (i in 0 until arr.length()) {
                val app = arr.optJSONObject(i) ?: continue
                val comp = app.optString("launchComponent")
                if (comp.isNotBlank()) {
                    out.add(
                        JSONObject()
                            .put("appId", comp)
                            .put("packageName", app.optString("packageName"))
                            .put("label", app.optString("label")),
                    )
                }
            }
            out
        } catch (_: Exception) {
            emptyList()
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

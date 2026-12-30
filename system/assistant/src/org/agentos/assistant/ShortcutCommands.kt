package org.agentos.assistant

import android.content.Context
import android.content.Intent
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.UserManager
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.nio.charset.StandardCharsets
import org.json.JSONObject

/**
 * On-device `content://org.agentos.assistant.open-access` bridge for Shortcut and Recording
 * commands (`shortcuts/` and `recordings/`).
 *
 * Authenticates owner-scoped trusted callers (root, system, shell, and platform-signed Action
 * Recorder / Assistant / Agent), checks that the owner user is current and unlocked, and forwards
 * the raw JSON argument verbatim to the Broker so strict duplicate-key validation and authoritative
 * persistence run in one place.
 */
internal object ShortcutCommands {
    const val RECORDER_PACKAGE = "org.taku.actionrecorder"
    private const val MAX_REQUEST_BYTES = 64 * 1024

    private val SHORTCUT_METHODS = setOf(
        "shortcuts/list",
        "shortcuts/get",
        "shortcuts/save",
        "shortcuts/delete",
        "shortcuts/run",
        "shortcuts/test",
        "shortcuts/runs",
        "shortcuts/runStatus",
        "shortcuts/runPreview",
        "shortcuts/cancel",
        "shortcuts/export",
        "shortcuts/import",
        "shortcuts/templates",
        "shortcuts/compileGoal",
        "shortcuts/applyHeal",
        "shortcuts/triggers/list",
        "shortcuts/triggers/save",
        "shortcuts/triggers/delete",
        "shortcuts/triggers/toggle",
        "shortcuts/triggers/evaluate",
        "shortcuts/kv/list",
        "shortcuts/kv/get",
        "shortcuts/kv/set",
        "shortcuts/kv/delete",
        "shortcuts/clipboardGet",
        "shortcuts/clipboardSet",
        "shortcuts/delegate",
        "shortcuts/openThread",
        "shortcuts/sidekick/config/get",
        "shortcuts/sidekick/config/set",
        "shortcuts/sidekick/show",
        "shortcuts/sidekick/dismiss",
        "shortcuts/sidekick/capture",
        "shortcuts/sidekick/status",
        "shortcuts/sidekick/setEnabled",
        "shortcuts/sidekick/respond",
        "shortcuts/sidekick/run",
        "shortcuts/sidekick/context",
        "shortcuts/sidekick/quickAction",
        "shortcuts/sidekick/operation",
        "shortcuts/sidekick/cancel",
    )

    private val RECORDING_METHODS = setOf(
        "recordings/start",
        "recordings/preview",
        "recordings/inspect",
        "recordings/step",
        "recordings/explore",
        "recordings/pause",
        "recordings/status",
        "recordings/drafts",
        "recordings/createDraft",
        "recordings/get",
        "recordings/update",
        "recordings/end",
        "recordings/discard",
    )

    @JvmStatic
    fun isShortcutMethod(method: String): Boolean =
        method.startsWith("shortcuts/") || method.startsWith("recordings/")

    @JvmStatic
    fun isTrustedCaller(context: Context, callerUid: Int): Boolean {
        if (AppPermissionCatalog.isSystemOrShellUid(callerUid)) return true
        val pm = context.packageManager
        val pkgs = pm.getPackagesForUid(callerUid) ?: return false
        if (pkgs.size != 1) return false
        val pkg = pkgs[0]
        if (!AppPermissionCatalog.isPlatformSigned(pm, pkg)) return false
        return pkg == RECORDER_PACKAGE ||
            pkg == context.packageName ||
            pkg == "org.agentos.agent"
    }

    @JvmStatic
    fun canCall(context: Context, uid: Int, method: String): Boolean {
        val pm = context.packageManager
        if (method == "shortcuts/sidekick/capture") {
            val systemUi = "com.android.systemui"
            return AppPermissionCatalog.isPlatformSigned(pm, systemUi) &&
                pm.getPackagesForUid(uid)?.contains(systemUi) == true
        }
        if (!isTrustedCaller(context, uid)) return false
        if (method.startsWith("shortcuts/sidekick/config/") || method == "shortcuts/sidekick/show") {
            return AppPermissionCatalog.isSystemOrShellUid(uid) || pm.getPackagesForUid(uid)?.singleOrNull() == "org.agentos.agent"
        }
        return true
    }

    @JvmStatic
    @Throws(Exception::class)
    fun call(context: Context, method: String, rawArg: String?, callerUid: Int): JSONObject {
        if (!canCall(context, callerUid, method)) throw IOException("PERMISSION_DENIED")
        if (method !in SHORTCUT_METHODS && method !in RECORDING_METHODS) {
            throw IOException("INVALID_ARGUMENT")
        }
        ComposerState.userError(context, callerUid)?.let { throw IOException(it) }
        val normalizedArg = if (rawArg.isNullOrBlank()) "{}" else rawArg
        if (normalizedArg.toByteArray(Charsets.UTF_8).size > MAX_REQUEST_BYTES) {
            throw IOException("INVALID_ARGUMENT")
        }
        if (method == "shortcuts/sidekick/operation" || method == "shortcuts/sidekick/cancel") {
            val args = JSONObject(normalizedArg)
            if (args.length() != 2 || args.opt("selectionId") !is String || args.opt("operationId") !is String) {
                throw IOException("INVALID_ARGUMENT")
            }
            val cancel = method.endsWith("/cancel")
            if (!cancel) {
                val active = NativeClient.exchange(JSONObject().put("op", "shortcuts")
                    .put("method", "shortcuts/sidekick/status").put("rawArg", "{}")).optJSONObject("selection")
                if (active?.optString("selectionId") != args.getString("selectionId")) {
                    runCatching { notebook(context, "sidekickCancel", args, callerUid) }
                    throw IOException("SIDEKICK_SELECTION_EXPIRED")
                }
            }
            return notebook(context, if (cancel) "sidekickCancel" else "sidekickOperation", args, callerUid)
        }
        if (method == "shortcuts/delegate") {
            return delegateToAgent(context, JSONObject(normalizedArg))
        }
        if (method == "shortcuts/openThread") {
            val req = JSONObject(normalizedArg)
            val tid = req.optString("threadId")
            val opened = if (tid.isNotEmpty()) {
                AgentFrontendLauncher.openThread(context, tid)
            } else {
                AgentFrontendLauncher.openRoute(context, "/")
            }
            return JSONObject().put("opened", opened).put("threadId", tid)
        }
        if (method == "shortcuts/clipboardGet") {
            // "" is an empty clipboard; a read that failed or timed out is an error, never stale text.
            val text = readClipboardMainThread(context) ?: throw IOException("CLIPBOARD_UNAVAILABLE")
            return JSONObject().put("text", text)
        }
        if (method == "shortcuts/clipboardSet") {
            val req = JSONObject(normalizedArg)
            val text = req.optString("text", "")
            val copied = writeClipboardMainThread(context, text)
            return JSONObject().put("copied", copied)
        }
        val op = if (method.startsWith("shortcuts/")) "shortcuts" else "recordings"
        val request = JSONObject()
            .put("op", op)
            .put("method", method)
            .put("rawArg", normalizedArg)
        val result = NativeClient.exchange(request)
        if (method == "recordings/preview") {
            launchRecorderPreview(context, result)
        } else if (method == "shortcuts/sidekick/setEnabled") {
            val enabled = result.getBoolean("enabled")
            applySidekickState(context, enabled)
        } else if (method == "shortcuts/sidekick/show" || method == "shortcuts/sidekick/capture") {
            if (result.optBoolean("accepted") || result.optJSONObject("selection") != null) syncSidekickOverlay(context, true)
        } else if (method == "shortcuts/sidekick/quickAction" && result.has("delivery")) {
            return SidekickDelivery.execute(result, image = { value ->
                val uri = android.net.Uri.parse(value)
                val mime = context.contentResolver.getType(uri) ?: throw IOException("ATTACHMENT_UNAVAILABLE")
                val input = context.contentResolver.openInputStream(uri) ?: throw IOException("ATTACHMENT_UNAVAILABLE")
                ComposerAttachments.sidekickImage(context, mime, input)
            }, notebook = { plan ->
                notebook(context, "sidekickAction", plan, callerUid)
            }, create = { ComposerDelivery.createThread() }, submit = { prompt, label, thread, options ->
                TaskRequests.submit(prompt, label, null, thread, options) {}
            }, open = { AgentFrontendLauncher.openThread(context, it) }, dismiss = { id ->
                NativeClient.exchange(JSONObject().put("op", "shortcuts").put("method", "shortcuts/sidekick/dismiss")
                    .put("rawArg", JSONObject().put("selectionId", id).toString()))
            })
        }
        return result
    }

    private fun notebook(context: Context, method: String, plan: JSONObject, callerUid: Int): JSONObject {
        val response = context.contentResolver.call(android.net.Uri.parse("content://org.agentos.notebook"),
            method, plan.put("callerUid", callerUid).toString(), null)?.getString("result") ?: throw IOException("NOTEBOOK_UNAVAILABLE")
        val envelope = JSONObject(response)
        if (!envelope.optBoolean("ok")) throw IOException(envelope.optString("error", "NOTEBOOK_UNAVAILABLE"))
        return envelope.getJSONObject("result")
    }

    @JvmStatic
    @Synchronized
    fun restoreSidekick(context: Context) {
        val status = call(context, "shortcuts/sidekick/status", "{}", android.os.Process.myUid())
        val enabled = status.getBoolean("enabled")
        if (enabled || android.provider.Settings.Secure.getInt(context.contentResolver, "taku_sidekick_enabled", 0) != 0) {
            applySidekickState(context, enabled)
        }
    }

    @Synchronized
    private fun applySidekickState(context: Context, enabled: Boolean) {
        if (!android.provider.Settings.Secure.putInt(context.contentResolver, "taku_sidekick_enabled", if (enabled) 1 else 0)) {
            throw IOException("SIDEKICK_CONFIG_UNAVAILABLE")
        }
        syncSidekickOverlay(context, enabled)
    }

    private fun syncSidekickOverlay(context: Context, enabled: Boolean) {
        val intent = Intent(
            if (enabled) "org.taku.actionrecorder.SIDEKICK_START"
            else "org.taku.actionrecorder.SIDEKICK_STOP",
        ).setClassName(RECORDER_PACKAGE, "org.taku.actionrecorder.SidekickOverlayService")
        runCatching {
            if (enabled) {
                context.startForegroundService(intent) ?: throw IOException("SIDEKICK_SERVICE_UNAVAILABLE")
            } else {
                context.stopService(intent)
            }
        }.getOrElse { throw IOException("SIDEKICK_SERVICE_UNAVAILABLE", it) }
    }

    private fun delegateToAgent(context: Context, input: JSONObject): JSONObject {
        val goal = input.optString("goal").trim()
        if (goal.isEmpty() || goal.length > 2000) throw IOException("INVALID_ARGUMENT")
        val prompt = buildString {
            append("Create, test, and save a reusable Taku Shortcut in Action Recorder for this request: \"")
            append(goal)
            append("\". Use `workspaces/apps` to find any needed appIds, inspect apps on a background screen using `recordings/start` and `recordings/inspect` (or build a rich `taku.shortcut/1` workflow with `if`, `repeat`, `setVar`, `switchApp`, `deviceEnv`, `settingGet`/`settingSet`, `memorySearch`, `aiTransform`, `notify`, `heal: true`, and `callShortcut`), test it with `shortcuts/test`, and save it with `shortcuts/save`. Keep titles concise and use real installed app IDs and selectors.")
        }
        val created = ComposerDelivery.createThread()
        val threadId = created.optJSONObject("thread")?.optString("id")?.takeIf { it.isNotEmpty() }
            ?: created.optString("threadId").takeIf { it.isNotEmpty() }
            ?: throw IOException("THREAD_UNAVAILABLE")
        val options = JSONObject()
            .put("includeScreenshot", false)
            .put("responseStyle", "concise")
        val taskId = TaskRequests.submit(prompt, "Action Recorder", null, threadId, options) {}
        val opened = if (input.optBoolean("openChat", false)) {
            AgentFrontendLauncher.openThread(context, threadId)
        } else {
            false
        }
        return JSONObject()
            .put("threadId", threadId)
            .put("taskId", taskId)
            .put("state", "queued")
            .put("opened", opened)
    }

    private fun launchRecorderPreview(context: Context, previewResult: JSONObject) {
        val lease = previewResult.optJSONObject("lease") ?: return
        if (lease.optInt("userId", -1) != 0 ||
            context.getSystemService(UserManager::class.java)?.isUserForeground != true
        ) {
            throw IOException("USER_UNAVAILABLE")
        }
        // Launch Action Recorder's live preview activity if installed; otherwise return verified lease metadata.
        val launchIntent = Intent("org.taku.actionrecorder.ACTION_PREVIEW").apply {
            setPackage(RECORDER_PACKAGE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra("recordingId", previewResult.optString("recordingId"))
            putExtra("draftId", previewResult.optString("draftId"))
            putExtra("screenKey", lease.optString("screenKey"))
            putExtra("generation", lease.optString("generation"))
            putExtra("allocationId", lease.optString("allocationId"))
            putExtra("displayId", lease.optInt("displayId", -1))
            putExtra("mirrorSocket", lease.optString("mirrorSocket"))
        }
        if (launchIntent.resolveActivity(context.packageManager) != null) {
            context.startActivity(launchIntent)
            previewResult.put("opened", true)
        } else {
            previewResult.put("opened", false)
        }
    }

    /**
     * Fetches one live JPEG frame for an active Recorder lease inside the privileged Assistant
     * process so Action Recorder never needs direct Unix socket access to `taku-mirror-*`.
     */
    @JvmStatic
    @Throws(Exception::class)
    fun fetchRecordingFrame(context: Context, recordingId: String, callerUid: Int): ByteArray {
        if (!isTrustedCaller(context, callerUid)) throw IOException("PERMISSION_DENIED")
        ComposerState.userError(context, callerUid)?.let { throw IOException(it) }
        if (!Regex("^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$").matches(recordingId)) {
            throw IOException("INVALID_ARGUMENT")
        }
        val request = JSONObject()
            .put("op", "recordings")
            .put("method", "recordings/preview")
            .put("rawArg", JSONObject().put("recordingId", recordingId).toString())
        val preview = NativeClient.exchange(request, 5_000)
        return fetchMirrorFrame(preview.getJSONObject("lease"))
    }

    /**
     * Fetches one live JPEG frame for an active standalone Shortcut run's background screen.
     */
    @JvmStatic
    @Throws(Exception::class)
    fun fetchRunFrame(context: Context, runId: String, callerUid: Int): ByteArray {
        if (!isTrustedCaller(context, callerUid)) throw IOException("PERMISSION_DENIED")
        ComposerState.userError(context, callerUid)?.let { throw IOException(it) }
        if (!Regex("^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$").matches(runId)) {
            throw IOException("INVALID_ARGUMENT")
        }
        val request = JSONObject()
            .put("op", "shortcuts")
            .put("method", "shortcuts/runPreview")
            .put("rawArg", JSONObject().put("runId", runId).toString())
        val preview = NativeClient.exchange(request, 5_000)
        return fetchMirrorFrame(preview.getJSONObject("lease"))
    }

    private fun fetchMirrorFrame(lease: JSONObject): ByteArray {
        val socketName = lease.getString("mirrorSocket")
        val expectedKey = lease.getString("screenKey")
        val expectedGen = lease.getString("generation")
        val expectedDisplay = lease.getInt("displayId")
        LocalSocket().use { socket ->
            socket.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
            socket.soTimeout = 4_000
            val peer = socket.peerCredentials
            if (peer.uid != 0 && peer.uid != 1000 && peer.uid != 2000) throw IOException("SCREEN_HOST_IDENTITY")
            val out = PrintWriter(OutputStreamWriter(socket.outputStream, StandardCharsets.UTF_8), true)
            val input = DataInputStream(socket.inputStream)
            fun call(cmd: String): ByteArray {
                out.println(cmd)
                val size = input.readInt()
                if (size < 0 || size > 4_000_000) throw IOException("INVALID_FRAME_SIZE")
                return ByteArray(size).also { input.readFully(it) }
            }
            val meta = JSONObject(String(call("status"), StandardCharsets.UTF_8))
            if (meta.optInt("uid") != peer.uid || meta.optInt("pid") != peer.pid ||
                meta.optInt("displayId") != expectedDisplay ||
                meta.optString("screenKey") != expectedKey ||
                meta.optString("generation") != expectedGen
            ) {
                throw IOException("SCREEN_GENERATION_CHANGED")
            }
            return call("frame")
        }
    }

    /** Returns the primary clip as text, "" when the clipboard is empty, or null if the read failed. */
    private fun readClipboardMainThread(context: Context): String? {
        val latch = java.util.concurrent.CountDownLatch(1)
        val result = java.util.concurrent.atomic.AtomicReference<String?>(null)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try {
                val cm = context.getSystemService(android.content.ClipboardManager::class.java)
                if (cm != null) {
                    val clip = cm.primaryClip
                    result.set(
                        if (clip != null && clip.itemCount > 0) {
                            clip.getItemAt(0).coerceToText(context)?.toString().orEmpty()
                        } else {
                            ""
                        },
                    )
                }
            } catch (_: Exception) {
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)) return null
        return result.get()
    }

    private fun writeClipboardMainThread(context: Context, text: String): Boolean {
        val latch = java.util.concurrent.CountDownLatch(1)
        val ok = java.util.concurrent.atomic.AtomicBoolean(false)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try {
                val cm = context.getSystemService(android.content.ClipboardManager::class.java)
                if (cm != null) {
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("Taku Shortcut", text))
                    ok.set(true)
                }
            } catch (_: Exception) {
            } finally {
                latch.countDown()
            }
        }
        return latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS) && ok.get()
    }
}

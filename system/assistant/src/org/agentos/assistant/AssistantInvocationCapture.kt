package org.agentos.assistant

import android.content.Context
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.provider.Settings
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import org.agentos.lab.SensitiveAppPolicy
import org.json.JSONArray
import org.json.JSONObject

internal object AssistantInvocationCapture {
    private const val SCREENSHOT_RETENTION_MS = 60L * 60 * 1000
    private val screenshots = InvocationScreenshots<Bitmap>(JevScreenDecision.MAX_AGE_MS, SystemClock::elapsedRealtime)
    private val main = Handler(Looper.getMainLooper())
    private var observingPolicy = false

    @JvmStatic
    fun clear() { screenshots.clear() }

    private fun current(context: Context): InvocationScreenshots.Invocation<Bitmap>? =
        screenshots.current { screenshotsAllowed(context) }

    @Synchronized
    fun receive(context: Context, input: JSONObject, extras: Bundle?): JSONObject {
        val descriptor = extras?.getParcelable("capture", ParcelFileDescriptor::class.java)
        return descriptor.use {
            ComposerState.userError(context, android.os.Process.myUid())?.let { throw IOException(it) }
            when (input.optString("operation")) {
                "begin" -> {
                    if (!InvocationGrant.validBegin(input) || descriptor != null) throw IOException("INVALID_ARGUMENT")
                    if (!observingPolicy) {
                        context.applicationContext.contentResolver.registerContentObserver(
                            Settings.Secure.getUriFor("assist_screenshot_enabled"), false, object : ContentObserver(main) {
                                override fun onChange(selfChange: Boolean) {
                                    if (!screenshotsAllowed(context)) clear()
                                }
                            })
                        observingPolicy = true
                    }
                    val at = input.getLong("capturedAt")
                    val token = screenshots.begin(at, input.opt("invocationId") as String?, input.optBoolean("autoScreenshot"))
                    main.postDelayed({ screenshots.expire(token) }, JevScreenDecision.MAX_AGE_MS - (SystemClock.elapsedRealtime() - at) + 1)
                    JSONObject().put("token", token)
                }
                "receive" -> {
                    if (input.length() != 3 || input.opt("token") !is String || input.opt("foreground") !is String ||
                        input.getString("foreground").length > 512) throw IOException("INVALID_ARGUMENT")
                    val foreground = input.getString("foreground")
                    val available = screenshots.receive(input.getString("token"), foreground,
                        SensitiveAppPolicy.isSensitiveForeground(foreground)) {
                        if (screenshotsAllowed(context)) descriptor?.let { AssistantCaptureBackend.decode(it, false) } else null
                    }
                    JSONObject().put("available", available)
                }
                else -> throw IOException("INVALID_ARGUMENT")
            }
        }
    }

    fun suggest(context: Context): JSONObject {
        val current = current(context)
        return AssistantCaptureBackend.suggest(context, current?.image,
            current?.capturedAt ?: SystemClock.elapsedRealtime(), current?.foreground ?: "Current app")
    }

    /**
     * Removes screenshots that outlived their request. A steer the runtime accepted directly reads
     * its screenshot as the turn continues, and a request whose delivery is unknown may still be
     * retried, so neither can be deleted the moment it settles; an hour later the accepted steer
     * is done with. A request a conversation is still waiting on keeps its screenshot until it
     * settles (settle/discard), however long that takes. A screenshot of the user's screen must
     * not stay on disk indefinitely otherwise.
     */
    fun sweep(context: Context) {
        val cutoff = System.currentTimeMillis() - SCREENSHOT_RETENTION_MS
        val waiting = ComposerState.pendingRequestIds(context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE))
            .mapTo(HashSet()) { "screen-$it.png" }
        val attachmentsDir = File(if (File(TaskRuntime.ROOT, "composer-attachments").isDirectory) TaskRuntime.ROOT else context.filesDir, "composer-attachments")
        attachmentsDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith("screen-") && file.name !in waiting && file.lastModified() < cutoff) file.delete()
        }
    }

    /**
     * Decides whether the submission [requestId] carries the invocation screenshot
     * ([InvocationScreenshots.reserve]): with [invocationId] (the client's ID for the invocation its
     * composer belongs to) only that invocation's received capture, without it the latest capture
     * when the composer screenshot switch ([requested]) is on. A message without a usable, saved
     * screenshot goes as text. The power-key one-shot screenshot ([InvocationGrant]) is claimed only
     * by a submit naming its invocation and settles with that request's delivery ([settle], [discard]).
     *
     * Runs before the composer reservation, outside its lock: the PNG is encoded and synced beside
     * its place here, and the reservation only moves it there ([StagedScreenshot.commit]). [prompt]
     * is the draft text being sent.
     */
    fun stage(context: Context, requestId: String, requested: Boolean, invocationId: String?, prompt: String): StagedScreenshot {
        sweep(context)
        val decision = JSONObject().put("includeScreenshot", requested)
        val target = screenshotFile(context, requestId)
        val staged = File(target.parentFile, "${target.name}.${UUID.randomUUID()}.tmp")
        val granted = screenshots.reserve(requestId, decision, invocationId, prompt, { screenshotsAllowed(context) }) { image -> save(staged, image) }
        return StagedScreenshot(decision, staged, target, granted)
    }

    /** Writes [image] to [file]; a failure leaves no file behind and the message goes as text. */
    private fun save(file: File, image: Bitmap): Boolean = try {
        writePng(file, image)
        true
    } catch (failure: Exception) {
        file.delete()
        Log.w("AssistantInvocationCapture", "Invocation screenshot not saved; the message goes as text", failure)
        false
    }

    private fun writePng(file: File, image: Bitmap) {
        val root = file.parentFile!!
        if (!root.isDirectory && !root.mkdirs() && !root.isDirectory) throw IOException("cannot create ${root.path}")
        FileOutputStream(file).use { output ->
            if (!image.compress(Bitmap.CompressFormat.PNG, 100, output)) throw IOException("PNG encoding failed")
            output.fd.sync()
        }
    }

    /**
     * Whether the next message from the overlay of the current invocation would carry its
     * screenshot automatically (read through `manageSystemAi` `readComposerScreenshots`).
     */
    @JvmStatic
    fun grantPending(context: Context): Boolean = screenshots.grantPending { screenshotsAllowed(context) }

    fun check(context: Context, request: JSONObject) {
        val options = request.optJSONObject("options") ?: return
        if (!options.optBoolean("includeScreenshot")) return
        val id = options.optString("invocationScreenshot")
        if (id != request.getString("requestId") || !AgentGatewayProtocol.isUuid(id) || !screenshotsAllowed(context))
            throw IOException("SCREENSHOT_UNAVAILABLE")
        val file = screenshotFile(context, id)
        if (!file.isFile || !file.canRead() || file.length() == 0L) throw IOException("SCREENSHOT_UNAVAILABLE")
    }

    fun image(context: Context, request: JSONObject): Bitmap? {
        check(context, request)
        val options = request.optJSONObject("options") ?: return null
        if (!options.optBoolean("includeScreenshot")) return null
        return BitmapFactory.decodeFile(screenshotFile(context, request.getString("requestId")).path)
            ?: throw IOException("SCREENSHOT_UNAVAILABLE")
    }

    fun append(context: Context, request: JSONObject, input: JSONArray) {
        check(context, request)
        if (request.optJSONObject("options")?.optBoolean("includeScreenshot") == true)
            input.put(JSONObject().put("type", "localImage").put("path", screenshotFile(context, request.getString("requestId")).path))
    }

    fun settle(context: Context, request: JSONObject, receipt: JSONObject) {
        sweep(context)
        val state = receipt.optString("state")
        screenshots.settle(request.getString("requestId"), state)
        if (state == "notSent" || state == "queued" ||
            state == "accepted" && receipt.optJSONObject("result")?.optBoolean("queuedAfterTurn") == true) {
            if (request.optJSONObject("options")?.optString("invocationScreenshot") == request.getString("requestId"))
                discard(context, request.getString("requestId"))
        }
    }

    fun discard(context: Context, requestId: String) {
        screenshots.release(requestId)
        screenshotFile(context, requestId).delete()
    }

    /** Live Talk may attach the shared screen only under [LiveGateway.screenshotAllowed]. */
    fun liveScreenshotAllowed(context: Context): Boolean = LiveGateway.screenshotAllowed(
        screenshotsAllowed(context),
        context.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked,
        context.getSystemService(android.os.PowerManager::class.java)?.isInteractive,
        { AssistantCaptureBackend.foreground(context, includeTaku = true) },
    ) { pkg ->
        val blocked = WorkspaceCommands.catalog(context).getJSONObject("policy").getJSONArray("blockedPackages")
        (0 until blocked.length()).any { blocked.getString(it) == pkg }
    }

    /**
     * Stores Live Talk's screenshot for [requestId]; it is swept like any request screenshot. The
     * image is written to a temporary file and renamed into place, so a reader never sees a partial PNG.
     */
    fun storeLive(context: Context, requestId: String, image: Bitmap) {
        sweep(context)
        val file = screenshotFile(context, requestId)
        val temporary = File(file.parentFile, "${file.name}.${UUID.randomUUID()}.tmp")
        try {
            writePng(temporary, image)
            java.nio.file.Files.move(temporary.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } catch (failure: Exception) {
            temporary.delete()
            throw IOException("SCREENSHOT_UNAVAILABLE", failure)
        }
    }

    private fun screenshotFile(context: Context, id: String): File {
        if (!AgentGatewayProtocol.isUuid(id)) throw IOException("INVALID_REQUEST_ID")
        val root = if (File(TaskRuntime.ROOT, "composer-attachments").isDirectory) TaskRuntime.ROOT else context.filesDir
        return File(File(root, "composer-attachments"), "screen-$id.png")
    }

    private fun screenshotsAllowed(context: Context): Boolean =
        Settings.Secure.getInt(context.contentResolver, "assist_screenshot_enabled", 1) != 0
}

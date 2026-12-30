package org.agentos.assistant

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import org.json.JSONObject

internal object ComposerAttachments {
    private const val LIMIT = 20_000_000L
    private const val THUMBNAIL_PX = 256
    private const val UNREFERENCED_MS = 7L * 24 * 60 * 60 * 1000
    /**
     * A sent image stays viewable in its conversation (issue #131 F04) this long: nothing but the
     * conversation's history names it once it is sent, so the week for unreferenced files is too short.
     */
    private const val SENT_IMAGE_MS = 90L * 24 * 60 * 60 * 1000
    /** Sent images are served this large at most to view, and thumbnails at this size. */
    private const val VIEW_PX = 2048
    private const val SENT_THUMBNAIL_PX = 512
    private val FILE_ID = Regex("[0-9a-fA-F-]{36}")
    /** Inside the attachments folder: files [sweep] took out of place, deleted outside the composer lock. */
    private const val SWEEP_FOLDER = SidekickDelivery.SWEEP_FOLDER
    /** An attachment path as stored in preferences; JSON text may escape the slash. */
    private val STORED_NAME = Regex("""composer-attachments\\?/([0-9a-fA-F-]{36})""")

    /** Sidekick publishes directly through TaskRequests and skips ComposerDelivery.finish. */
    fun sidekickImage(context: Context, mime: String, input: InputStream): JSONObject {
        val root = SongAttachment.root(context)
        try { sweep(context) } catch (_: Exception) { /* Best effort, just like normal sends. */ }
        return SidekickDelivery.attachment(root, mime, input)
    }

    @JvmStatic
    fun attach(context: Context, input: JSONObject, extras: Bundle?, uid: Int, pid: Int): JSONObject {
        val supplied = extras?.getParcelable("attachment", ParcelFileDescriptor::class.java)
        val uri = input.optString("uri")
        val descriptor = if (supplied == null) {
            val source = Uri.parse(uri)
            if (source.scheme != "content" || source.authority.isNullOrEmpty() ||
                context.checkUriPermission(source, pid, uid, Intent.FLAG_GRANT_READ_URI_PERMISSION) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                throw IOException("ATTACHMENT_ACCESS_DENIED")
            try { context.contentResolver.openFileDescriptor(source, "r") }
            catch (_: Exception) { throw IOException("ATTACHMENT_UNAVAILABLE") }
        } else if (uri.isNotEmpty()) {
            supplied.close()
            throw IOException("INVALID_ARGUMENT")
        } else supplied
        return attachFd(context, input, descriptor ?: throw IOException("ATTACHMENT_UNAVAILABLE"))
    }

    /**
     * Deletes copied attachment files that no draft, saved draft or kept request refers to any
     * more. Removing an attachment or finishing a send only drops the reference, so without this
     * the files (up to 20 MB each) would stay for good. Files stay a week after their last
     * reference so a queued or failed task that still names one can use or restore it.
     */
    @JvmStatic
    fun sweep(context: Context) = sweep(context) { it.delete() }

    /** [sweep], with [free] deleting each file it condemned once the composer lock is released. */
    @JvmStatic
    fun sweep(context: Context, free: (File) -> Unit) {
        // Old app-private copies also expire after the shared runtime directory appears.
        for (root in listOf(TaskRuntime.ROOT, context.filesDir).distinct()) {
            val folder = File(root, "composer-attachments")
            if (folder.isDirectory && folder.canonicalFile.parentFile == root.canonicalFile) {
                sweepFolder(context, folder, free)
            }
        }
    }

    private fun sweepFolder(context: Context, folder: File, free: (File) -> Unit) {
        val trash = File(folder, SWEEP_FOLDER)
        // What an earlier sweep took out of place but did not get to delete.
        trash.listFiles()?.forEach { it.delete() }
        val files = folder.listFiles() ?: return
        val now = System.currentTimeMillis()
        val cutoff = now - UNREFERENCED_MS
        val stale = files.filter { it.isFile && !it.name.startsWith("screen-") && it.lastModified() < cutoff &&
            (it.lastModified() < now - SENT_IMAGE_MS || !isImage(it)) }
        if (stale.isEmpty()) return
        val prefs = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE)
        if (!trash.isDirectory && !trash.mkdirs() && !trash.isDirectory) return
        // Judged and moved out of place under the lock composer state changes under, so a file is never
        // judged while it is being referenced, nor referenced once judged. Freeing its storage (up to
        // 20 MB a file) happens after, so drafts stay readable meanwhile.
        val condemned = synchronized(ComposerPreferences::class.java) {
            val referenced = HashSet<String>()
            for (value in prefs.all.values)
                if (value is String && value.contains("composer-attachments"))
                    STORED_NAME.findAll(value).forEach { referenced.add(it.groupValues[1]) }
            stale.filter { it.name !in referenced }.mapNotNull { file -> File(trash, file.name).takeIf(file::renameTo) }
        }
        for (file in condemned) free(file)
    }

    private fun isImage(file: File): Boolean {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        return bounds.outWidth > 0 && bounds.outHeight > 0
    }

    /**
     * An image sent in a conversation, by the stored file's ID (the last segment of the path its
     * message names): a thumbnail, or the image to view, as JPEG. Only files directly in the
     * attachments folder; `ATTACHMENT_UNAVAILABLE` once it is gone.
     */
    @JvmStatic
    fun sentImage(context: Context, id: String, thumb: Boolean): ByteArray {
        if (!FILE_ID.matches(id)) throw IOException("INVALID_ARGUMENT")
        // The shared runtime folder holds new attachments; images sent before it existed stay in app files.
        for (base in listOf(TaskRuntime.ROOT, context.filesDir)) {
            val root = File(base, "composer-attachments").canonicalFile
            val file = File(root, id).canonicalFile
            if (file.parentFile == root && file.isFile) return jpeg(file.path, if (thumb) SENT_THUMBNAIL_PX else VIEW_PX)
        }
        throw IOException("ATTACHMENT_UNAVAILABLE")
    }

    private fun jpeg(path: String, maxPx: Int): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        if (longest <= 0 || longest > 32_768) throw IOException("ATTACHMENT_UNAVAILABLE")
        var sample = 1
        while (longest / sample > maxPx) sample *= 2
        val bitmap = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw IOException("ATTACHMENT_UNAVAILABLE")
        try {
            return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    /** A small JPEG of an image attached to [thread]'s draft, for the composer's attachment strip. */
    @JvmStatic
    fun thumbnail(context: Context, thread: String, id: String): ByteArray {
        if (thread.isNotEmpty() && !AgentGatewayProtocol.isUuid(thread)) throw IOException("INVALID_ARGUMENT")
        val items = ComposerPreferences.attachments(context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE), thread)
        val item = (0 until items.length()).map(items::getJSONObject).firstOrNull { ComposerState.attachmentId(it) == id }
            ?: throw IOException("ATTACHMENT_UNAVAILABLE")
        if (!item.optString("mime").startsWith("image/")) throw IOException("ATTACHMENT_UNAVAILABLE")
        val path = item.getString("path")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        if (longest <= 0 || longest > 32_768) throw IOException("ATTACHMENT_UNAVAILABLE")
        var sample = 1
        while (longest / sample > THUMBNAIL_PX) sample *= 2
        val bitmap = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw IOException("ATTACHMENT_UNAVAILABLE")
        try {
            return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    @JvmStatic
    fun attachFd(context: Context, input: JSONObject, descriptor: ParcelFileDescriptor): JSONObject {
        val root = if (File(TaskRuntime.ROOT, "composer-attachments").isDirectory) TaskRuntime.ROOT else context.filesDir
        val file = File(File(root, "composer-attachments"), UUID.randomUUID().toString())
        var saved = false
        try {
            var size = 0L
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
                val access = Os.fcntlInt(descriptor.fileDescriptor, OsConstants.F_GETFL, 0) and OsConstants.O_ACCMODE
                if (access != OsConstants.O_RDONLY) throw IOException("ATTACHMENT_ACCESS_DENIED")
                if (descriptor.statSize > LIMIT) throw IOException("ATTACHMENT_TOO_LARGE")
                val directory = file.parentFile!!
                if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) throw IOException("DRAFT_SAVE_FAILED")
                FileOutputStream(file).use { output ->
                    val bytes = ByteArray(8192)
                    while (true) {
                        val count = stream.read(bytes, 0, minOf(bytes.size.toLong(), LIMIT - size + 1).toInt())
                        if (count < 0) break
                        size += count
                        if (size > LIMIT) throw IOException("ATTACHMENT_TOO_LARGE")
                        digest.update(bytes, 0, count)
                        output.write(bytes, 0, count)
                    }
                    output.fd.sync()
                }
            }
            if (size == 0L) throw IOException("ATTACHMENT_UNAVAILABLE")
            val item = JSONObject().put("path", file.path).put("name", input.getString("name"))
                .put("mime", input.getString("mime")).put("size", size)
                .put("songDigest", java.util.Base64.getEncoder().encodeToString(digest.digest()))
            input.optJSONObject("menuContext")?.let { item.put("menuContext", it) }
            val prefs = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE)
            val updated = ComposerState.addAttachment(prefs, input.getString("threadId"), input.getString("expectedRevision"), item)
            saved = true
            return updated
        } finally {
            if (!saved) file.delete()
        }
    }
}

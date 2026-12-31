package org.agentos.assistant

import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Log
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Base64
import org.agentos.assistant.CardImageOwnership.Companion.sha256

/**
 * The pictures a project names instead of carrying: `assets {"assets/cover.jpg": {"imageRef": ...}}`, with a
 * reference `fetch_card_image` gave out. A submit takes the picture out of the broker's [cache] into
 * [snapshots], where it stays as long as a project needs it, so that the project compiles again when the
 * cache has dropped the picture or the phone is offline. Nothing here reaches the network.
 *
 * A project is stored with the digest of each picture, never with its bytes. The compiler is given them as
 * read-only files, since a picture does not fit in a Binder call.
 */
internal class GenUiImages(
    private val cache: File,
    private val snapshots: File,
    private val ownership: CardImageOwnership,
    private val clock: () -> Long,
) {
    /** [assets] as the project is stored with them, and in [warnings] the pictures that were not to be had. */
    class Resolved(val assets: JSONObject, val warnings: JSONArray)

    private class Picture(val bytes: ByteArray, val format: String)

    /**
     * Takes the pictures [assets] names. One that has expired or is gone is taken from [origin], the assets of
     * the project this one derives from, and otherwise becomes a gray placeholder of the same format. A
     * reference that is not of the account signed in at the start, or a malformed one, is refused.
     */
    fun resolve(assets: JSONObject, origin: JSONObject?): Resolved {
        val account = ownership.current()
        val stored = JSONObject()
        val warnings = JSONArray()
        var named = 0
        for (path in assets.keys().asSequence().toList()) {
            val asset = assets.get(path)
            if (asset is String) {
                stored.put(path, asset)
                continue
            }
            val ref = (asset as? JSONObject)?.takeIf { it.length() == 1 }?.opt(REFERENCE) as? String ?: throw IOException("INVALID_ASSET")
            val id = CACHED.matchEntire(ref)?.groupValues?.get(1) ?: throw IOException("INVALID_IMAGE_REF")
            if (++named > MAX_IMAGES) throw IOException("TOO_MANY_IMAGES")
            val format = FORMATS[path.substringAfterLast('/').substringAfterLast('.', "").lowercase()] ?: throw IOException("IMAGE_FORMAT_MISMATCH")
            val picture = cached(id, account)
            if (picture != null && picture.format != format) throw IOException("IMAGE_FORMAT_MISMATCH")
            val image = JSONObject().put(REFERENCE, ref).put("format", format).put("account", account.owner)
            val kept = if (picture == null) origin?.let { keptBy(it, image) } else null
            when {
                picture != null -> image.put(DIGEST, keep(picture))
                kept != null -> image.put(DIGEST, kept)
                else -> {
                    image.put(DIGEST, keep(placeholder(format))).put("placeholder", true)
                    warnings.put(JSONObject().put("asset", path).put("code", "IMAGE_UNAVAILABLE"))
                }
            }
            stored.put(path, image)
        }
        return Resolved(stored, warnings)
    }

    /** Refuses the stored [assets] when one of their pictures was fetched for another account than the one signed in now. */
    fun requireOwn(assets: JSONObject) {
        val pictures = images(assets).ifEmpty { return }
        val account = ownership.current()
        pictures.forEach { (_, image) -> account.require(image.getString("account")) }
    }

    /**
     * The files of [assets] as the compiler takes them beside its request; null when no picture is named. The
     * caller closes them. Pictures of another account are refused, also when it signs in while they are opened.
     */
    fun open(assets: JSONObject): Files? {
        requireOwn(assets)
        val opened = LinkedHashMap<String, ParcelFileDescriptor>()
        try {
            for ((path, image) in images(assets)) {
                val format = image.getString("format")
                val file = snapshot(image.getString(DIGEST), format).takeIf(File::isFile)
                    ?: snapshot(keep(placeholder(format)), format).also { Log.w(TAG, "a stored picture is gone") }
                opened[path] = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            requireOwn(assets)
        } catch (failure: Exception) {
            opened.values.forEach(ParcelFileDescriptor::close)
            throw failure
        }
        return if (opened.isEmpty()) null else Files(opened)
    }

    class Files(private val opened: Map<String, ParcelFileDescriptor>) : AutoCloseable {
        fun extras() = Bundle().apply {
            putBundle(ASSET_FILES, Bundle().also { files -> opened.forEach { (path, file) -> files.putParcelable(path, file) } })
        }

        override fun close() = opened.values.forEach(ParcelFileDescriptor::close)
    }

    /** Deletes the snapshots no project in [kept] names, unless one was taken after [before] for a project still to be stored. */
    fun prune(kept: Set<String>, before: Long) {
        snapshots.listFiles()?.filter { it.name.substringBefore('.') !in kept && it.lastModified() < before }?.forEach(File::delete)
    }

    /** Null when the cache has no such picture any more. One that is not of [account] is refused. */
    private fun cached(id: String, account: CardImageOwnership.Account): Picture? {
        val meta = try {
            JSONObject(File(cache, "$id.json").readText(StandardCharsets.UTF_8))
        } catch (_: IOException) {
            return null
        } catch (_: JSONException) {
            return null
        }
        account.require(meta.opt("owner") as? String)
        val format = meta.optString("format")
        if (meta.optLong("expiresAt") <= clock() || format !in FORMATS.values) return null
        val bytes = try {
            File(cache, "$id.$format").inputStream().use { it.readNBytes(MAX_IMAGE_BYTES + 1) }
        } catch (_: IOException) {
            return null
        }
        return if (bytes.size > MAX_IMAGE_BYTES || sha256(bytes) != meta.optString(DIGEST)) null else Picture(bytes, format)
    }

    /** The digest under which [origin] has the picture [wanted] names. */
    private fun keptBy(origin: JSONObject, wanted: JSONObject): String? = images(origin).map { it.second }
        .firstOrNull { image -> !image.optBoolean("placeholder") && IDENTITY.all { image.optString(it) == wanted.getString(it) } }
        ?.getString(DIGEST)?.takeIf { touch(snapshot(it, wanted.getString("format"))) }

    /** Marks [file] as needed now, so that [prune] leaves it. False when it is not there. */
    private fun touch(file: File) = file.setLastModified(clock())

    private fun snapshot(digest: String, format: String) = File(snapshots, "$digest.$format")

    /** Stores [picture] under its digest, which never changes what is there already. */
    private fun keep(picture: Picture): String {
        val digest = sha256(picture.bytes)
        val file = snapshot(digest, picture.format)
        if (touch(file)) return digest
        snapshots.mkdirs()
        var staged: File? = null
        val stored = try {
            staged = File.createTempFile("staged", ".tmp", snapshots)
            staged.writeBytes(picture.bytes)
            staged.renameTo(file)
        } catch (_: IOException) {
            false
        } finally {
            staged?.delete()
        }
        if (!stored) throw IOException("STORAGE_UNAVAILABLE")
        return digest
    }

    companion object {
        private const val TAG = "GenUiImages"
        private const val REFERENCE = "imageRef"
        private const val DIGEST = "sha256"
        /** A cover and five more to choose from. */
        private const val MAX_IMAGES = 6
        /** What `fetch_card_image` stores at most, and what the compiler takes as one asset. */
        private const val MAX_IMAGE_BYTES = 2 * 1024 * 1024
        /** In the extras of the compiler's `bundle`: a Bundle of read-only files by the project's path. */
        private const val ASSET_FILES = "assetFiles"
        private val CACHED = Regex("^taku-media://cache/([a-f0-9]{64})$")
        private val FORMATS = mapOf("jpg" to "jpg", "jpeg" to "jpg", "png" to "png")
        private val IDENTITY = arrayOf(REFERENCE, "format", "account")

        /** Whether [assets] has anything but content of its own. */
        fun named(assets: JSONObject?): Boolean = assets != null && assets.keys().asSequence().any { assets.opt(it) !is String }

        /** The assets that travel in the request itself. */
        fun inline(assets: JSONObject): JSONObject = mapped(assets) { null }

        /** [assets] as whoever wrote the project gave them. */
        fun declared(assets: JSONObject): JSONObject = mapped(assets) { JSONObject().put(REFERENCE, it.getString(REFERENCE)) }

        /** [assets] as far as they decide what the bundle looks like: the same picture is the same, whatever it was called. */
        fun content(assets: JSONObject): JSONObject = mapped(assets) { JSONObject().put(DIGEST, it.getString(DIGEST)) }

        /** The digests of the pictures [assets] is stored with. */
        fun digests(assets: JSONObject?): List<String> = assets?.let(::images).orEmpty().map { it.second.getString(DIGEST) }

        private fun images(assets: JSONObject): List<Pair<String, JSONObject>> =
            assets.keys().asSequence().mapNotNull { path -> assets.optJSONObject(path)?.let { path to it } }.toList()

        /** [assets] with each picture as [image] gives it, or without it for null. */
        private fun mapped(assets: JSONObject, image: (JSONObject) -> JSONObject?) = JSONObject().also { out ->
            for (path in assets.keys()) {
                val picture = assets.optJSONObject(path)
                out.put(path, if (picture == null) assets.get(path) else image(picture))
            }
        }

        private fun placeholder(format: String) = Picture(Base64.getDecoder().decode(if (format == "png") GRAY_PNG else GRAY_JPEG), format)

        private const val GRAY_PNG = "iVBORw0KGgoAAAANSUhEUgAAABAAAAAQCAIAAACQkWg2AAAAFElEQVR42mO4SSJgGNUwqmH4agAAFXuLH+GRldYAAAAASUVORK5CYII="
        private const val GRAY_JPEG =
            "/9j/4AAQSkZJRgABAgAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/2wBDAQkJCQwLDBgNDRgyIRwhMjIyMj" +
                "IyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjL/wAARCAAQABADASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUF" +
                "BAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmq" +
                "KjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAEC" +
                "AxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqK" +
                "mqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwD1miiigD//2Q=="
    }
}

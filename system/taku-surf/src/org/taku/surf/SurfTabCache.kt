package org.taku.surf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Parcel
import android.util.LruCache
import android.webkit.WebView
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

/**
 * Disk-backed tab preview cache (WebP thumbnails + bounded RAM LruCache) and true WebView state
 * hibernation (`saveState` / `restoreState` serialized to private disk files) so Taku Surf can
 * hold hundreds of open tabs with near-zero idle RAM and preserve full back/forward history across
 * renderer evictions.
 */
internal class SurfTabCache(context: Context) {
    private val previewDir = File(context.filesDir, "surf-previews")
    private val stateDir = File(context.filesDir, "surf-webstates")
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "taku-surf-tabcache").apply { isDaemon = true }
    }

    // Bounded RAM cache (~16 visible tab cards) — prevents unbounded Bitmap RAM growth with 100+ tabs.
    private val previewMem = object : LruCache<String, Bitmap>(MAX_MEM_PREVIEWS) {}

    fun putPreview(sessionId: String, bitmap: Bitmap) {
        val key = safeKey(sessionId) ?: return
        previewMem.put(key, bitmap)
        // Compress on the calling thread only if cheap? Better: copy immutable snapshot or compress to bytes
        // immediately on a background thread; WebView.capturePreview creates a fresh unshared Bitmap.
        io.execute {
            runCatching {
                previewDir.mkdirs()
                val out = ByteArrayOutputStream(16 * 1024)
                bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, WEBP_QUALITY, out)
                val target = File(previewDir, "$key.webp")
                val tmp = File(previewDir, "$key.webp.tmp")
                FileOutputStream(tmp).use { fos -> fos.write(out.toByteArray()) }
                tmp.renameTo(target)
            }
        }
    }

    fun getPreview(sessionId: String): Bitmap? {
        val key = safeKey(sessionId) ?: return null
        previewMem.get(key)?.takeIf { !it.isRecycled }?.let { return it }
        val file = File(previewDir, "$key.webp")
        if (!file.isFile) return null
        val decoded = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull() ?: return null
        previewMem.put(key, decoded)
        return decoded
    }

    fun saveWebViewState(sessionId: String, webView: WebView): Boolean {
        val key = safeKey(sessionId) ?: return false
        val bundle = Bundle()
        val list = runCatching { webView.saveState(bundle) }.getOrNull()
        if (list == null || list.size == 0 || bundle.isEmpty) return false
        val bytes = marshalBundle(bundle) ?: return false
        if (bytes.isEmpty() || bytes.size > MAX_WEBSTATE_BYTES) return false
        io.execute {
            runCatching {
                stateDir.mkdirs()
                val target = File(stateDir, "$key.bin")
                val tmp = File(stateDir, "$key.bin.tmp")
                FileOutputStream(tmp).use { fos -> fos.write(bytes) }
                tmp.renameTo(target)
            }
        }
        return true
    }

    fun restoreWebViewState(sessionId: String, webView: WebView): Boolean {
        val key = safeKey(sessionId) ?: return false
        val file = File(stateDir, "$key.bin")
        if (!file.isFile || file.length() <= 0L || file.length() > MAX_WEBSTATE_BYTES) return false
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return false
        val bundle = unmarshalBundle(bytes) ?: return false
        val restored = runCatching { webView.restoreState(bundle) }.getOrNull()
        return restored != null && restored.size > 0
    }

    fun hasSavedState(sessionId: String): Boolean {
        val key = safeKey(sessionId) ?: return false
        return File(stateDir, "$key.bin").isFile
    }

    fun delete(sessionId: String) {
        val key = safeKey(sessionId) ?: return
        previewMem.remove(key)
        io.execute {
            runCatching { File(previewDir, "$key.webp").delete() }
            runCatching { File(stateDir, "$key.bin").delete() }
        }
    }

    fun clearRamCache() {
        previewMem.evictAll()
    }

    fun clearAll() {
        previewMem.evictAll()
        io.execute {
            previewDir.listFiles()?.forEach { runCatching { it.delete() } }
            stateDir.listFiles()?.forEach { runCatching { it.delete() } }
        }
    }

    fun pruneExcept(validSessionIds: Set<String>) {
        val allowed = validSessionIds.mapNotNullTo(HashSet()) { safeKey(it) }
        io.execute {
            previewDir.listFiles()?.forEach { f ->
                val stem = f.name.removeSuffix(".webp").removeSuffix(".webp.tmp")
                if (stem !in allowed) runCatching { f.delete() }
            }
            stateDir.listFiles()?.forEach { f ->
                val stem = f.name.removeSuffix(".bin").removeSuffix(".bin.tmp")
                if (stem !in allowed) runCatching { f.delete() }
            }
        }
    }

    private fun safeKey(sessionId: String): String? {
        if (sessionId.isEmpty() || sessionId.length > 64) return null
        if (!sessionId.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }) return null
        return sessionId
    }

    private fun marshalBundle(bundle: Bundle): ByteArray? {
        val parcel = Parcel.obtain()
        return try {
            bundle.writeToParcel(parcel, 0)
            parcel.marshall()
        } catch (_: Exception) {
            null
        } finally {
            parcel.recycle()
        }
    }

    private fun unmarshalBundle(bytes: ByteArray): Bundle? {
        val parcel = Parcel.obtain()
        return try {
            parcel.unmarshall(bytes, 0, bytes.size)
            parcel.setDataPosition(0)
            Bundle.CREATOR.createFromParcel(parcel)
        } catch (_: Exception) {
            null
        } finally {
            parcel.recycle()
        }
    }

    companion object {
        private const val MAX_MEM_PREVIEWS = 16
        private const val WEBP_QUALITY = 72
        private const val MAX_WEBSTATE_BYTES = 256 * 1024
    }
}

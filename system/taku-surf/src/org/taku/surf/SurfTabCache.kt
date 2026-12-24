package org.taku.surf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.util.LruCache
import android.webkit.WebView
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

/**
 * Disk-backed tab previews (WebP thumbnails, decoded off the UI thread into a bounded RAM cache)
 * and WebView state hibernation (`saveState` / `restoreState` in [SurfSnapshotStore]) so Taku Surf
 * can hold hundreds of open tabs with near-zero idle RAM and keep back/forward history across
 * renderer evictions. Every file counts against [budget].
 */
internal class SurfTabCache(context: Context, private val budget: SurfStorageBudget = SurfStorageBudget()) {
    private val previewDir = File(context.filesDir, "surf-previews")
    private val stateDir = File(context.filesDir, "surf-webstates")
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "taku-surf-tabcache").apply { isDaemon = true }
    }
    private val snapshots = SurfSnapshotStore(stateDir, io, budget)

    // Bounded RAM cache (~16 tab cards): the grid binds previews only to the cards on screen.
    private val previewMem = object : LruCache<String, Bitmap>(MAX_MEM_PREVIEWS) {}
    private val decoding = mutableMapOf<String, MutableList<(Bitmap?) -> Unit>>()

    fun putPreview(sessionId: String, pool: String, bitmap: Bitmap) {
        val key = safeKey(sessionId) ?: return
        previewMem.put(key, bitmap)
        io.execute {
            runCatching {
                val out = ByteArrayOutputStream(16 * 1024)
                bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, WEBP_QUALITY, out)
                if (!budget.reserve(key, PREVIEW, pool, out.size().toLong())) return@runCatching
                previewDir.mkdirs()
                val target = File(previewDir, "$key.webp")
                val tmp = File(previewDir, "$key.webp.tmp")
                FileOutputStream(tmp).use { fos -> fos.write(out.toByteArray()) }
                if (!tmp.renameTo(target)) {
                    tmp.delete()
                    target.delete()
                    budget.release(key, PREVIEW)
                }
            }
        }
    }

    /**
     * Delivers the preview of [sessionId] on the main thread: at once from RAM, otherwise after
     * decoding it on the cache thread. Nothing is decoded on the UI thread.
     */
    fun loadPreview(sessionId: String, receive: (Bitmap?) -> Unit) {
        val key = safeKey(sessionId) ?: return receive(null)
        previewMem.get(key)?.takeIf { !it.isRecycled }?.let { return receive(it) }
        decoding[key]?.let { it.add(receive); return }
        decoding[key] = mutableListOf(receive)
        io.execute {
            val file = File(previewDir, "$key.webp")
            val decoded = if (!file.isFile) null else runCatching {
                BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.RGB_565
                })
            }.getOrNull()
            main.post {
                if (decoded != null) previewMem.put(key, decoded)
                decoding.remove(key)?.forEach { it(decoded) }
            }
        }
    }

    /**
     * Hibernates [webView] under [token], invalidating every earlier snapshot of the session first.
     * Returns whether the snapshot was kept; the session records [token] only then and otherwise
     * reopens from its last confirmed GET.
     */
    fun saveWebViewState(sessionId: String, token: String, confirmedGet: SurfConfirmedGet?, pool: String, webView: WebView): Boolean {
        val key = safeKey(sessionId) ?: return false
        val bundle = Bundle()
        val list = runCatching { webView.saveState(bundle) }.getOrNull()
        val bytes = if (list == null || list.size == 0 || bundle.isEmpty) null else marshalBundle(bundle)
        return snapshots.save(key, token, confirmedGet, bytes, pool)
    }

    /** Restores the snapshot saved under [token] into [webView]; returns its confirmed-GET record, or null. */
    fun restoreWebViewState(sessionId: String, token: String?, webView: WebView): Restored? {
        val key = safeKey(sessionId) ?: return null
        val snapshot = snapshots.read(key, token) ?: return null
        // Consumed: the tab is live again and its next hibernation writes a new generation.
        snapshots.delete(key)
        val bundle = unmarshalBundle(snapshot.state) ?: return null
        val restored = runCatching { webView.restoreState(bundle) }.getOrNull()
        return if (restored != null && restored.size > 0) Restored(snapshot.confirmedGet) else null
    }

    class Restored(val confirmedGet: SurfConfirmedGet?)

    /** Forgets the session's snapshot (it went live without restoring one). */
    fun dropSnapshot(sessionId: String) {
        safeKey(sessionId)?.let(snapshots::delete)
    }

    fun delete(sessionId: String) {
        val key = safeKey(sessionId) ?: return
        previewMem.remove(key)
        snapshots.delete(key)
        budget.releaseSession(key)
        io.execute { runCatching { File(previewDir, "$key.webp").delete() } }
    }

    fun clearRamCache() {
        previewMem.evictAll()
    }

    fun clearAll() {
        previewMem.evictAll()
        snapshots.clear()
        budget.clear()
        io.execute { previewDir.listFiles()?.forEach { runCatching { it.delete() } } }
    }

    /** Deletes the files of sessions not in [pools] and counts the rest against their pool's budget. */
    fun pruneExcept(pools: Map<String, String>) {
        val allowed = pools.mapNotNull { (id, pool) -> safeKey(id)?.let { it to pool } }.toMap()
        io.execute {
            for ((dir, suffix, file) in listOf(Triple(previewDir, ".webp", PREVIEW), Triple(stateDir, ".bin", SurfSnapshotStore.FILE))) {
                dir.listFiles()?.forEach { f ->
                    val pool = allowed[f.name.removeSuffix(suffix)]
                    if (pool == null) runCatching { f.delete() }
                    else budget.record(f.name.removeSuffix(suffix), file, pool, f.length())
                }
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
        const val MAX_MEM_PREVIEWS = 16
        private const val PREVIEW = "preview"
        private const val WEBP_QUALITY = 72
    }
}

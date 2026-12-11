package org.taku.surf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

internal class SurfFavicons private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val cacheDir = File(appContext.cacheDir, "favicons").apply { mkdirs() }
    private val memory = LruCache<String, Bitmap>(96)
    private val negative = ConcurrentHashMap.newKeySet<String>()
    private val inflight = mutableMapOf<String, MutableList<(Bitmap?) -> Unit>>()
    private val worker = Executors.newFixedThreadPool(4)

    fun getCached(urlOrHost: String?): Bitmap? {
        val host = normalizeHost(urlOrHost) ?: return null
        return memory.get(host)
    }

    fun storeFromPage(url: String?, icon: Bitmap?) {
        val host = normalizeHost(url) ?: return
        if (icon == null || icon.isRecycled || icon.width < 16 || icon.height < 16) return
        val copy = icon.copy(Bitmap.Config.ARGB_8888, false) ?: return
        val existing = memory.get(host)
        if (existing != null && existing.width >= copy.width) return
        memory.put(host, copy)
        negative.remove(host)
        worker.execute { saveToDisk(host, copy) }
    }

    fun load(urlOrHost: String?, callback: (Bitmap?) -> Unit) {
        val host = normalizeHost(urlOrHost)
        if (host == null) {
            callback(null)
            return
        }
        memory.get(host)?.let {
            callback(it)
            return
        }
        if (host in negative) {
            callback(null)
            return
        }
        val shouldFetch: Boolean
        synchronized(inflight) {
            val listeners = inflight[host]
            if (listeners != null) {
                listeners.add(callback)
                shouldFetch = false
            } else {
                inflight[host] = mutableListOf(callback)
                shouldFetch = true
            }
        }
        if (!shouldFetch) return

        worker.execute {
            val bitmap = loadFromDisk(host) ?: fetchForHost(host)?.also { saveToDisk(host, it) }
            if (bitmap != null) {
                memory.put(host, bitmap)
            } else {
                negative.add(host)
            }
            val callbacks = synchronized(inflight) { inflight.remove(host).orEmpty() }
            main.post {
                callbacks.forEach { it(bitmap) }
            }
        }
    }

    /** Forgets every stored icon. The file names are derived from the sites the user opened. */
    fun clear() {
        memory.evictAll()
        negative.clear()
        worker.execute { cacheDir.listFiles()?.forEach { it.delete() } }
    }

    private fun loadFromDisk(host: String): Bitmap? {
        val file = diskFile(host)
        if (!file.exists()) return null
        return runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
    }

    private fun saveToDisk(host: String, bitmap: Bitmap) {
        runCatching {
            val tmp = File(cacheDir, "${hashHost(host)}.tmp")
            FileOutputStream(tmp).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            tmp.renameTo(diskFile(host))
        }
    }

    private fun fetchForHost(host: String): Bitmap? {
        if (isLocalHost(host)) return null
        // Only the site itself is asked. An icon service would learn every host the user opens.
        val candidates = listOf(
            "https://$host/apple-touch-icon.png" to 32,
            "https://$host/apple-touch-icon-precomposed.png" to 32,
            "https://$host/favicon.ico" to 16,
        )
        var fallbackSmall: Bitmap? = null
        for ((endpoint, minDim) in candidates) {
            val bmp = downloadBitmap(endpoint) ?: continue
            if (bmp.width >= minDim && bmp.height >= minDim) {
                return bmp
            }
            if (fallbackSmall == null && bmp.width >= 16 && bmp.height >= 16) {
                fallbackSmall = bmp
            }
        }
        return fallbackSmall
    }

    private fun downloadBitmap(endpoint: String): Bitmap? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                connectTimeout = 3500
                readTimeout = 3500
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36")
                setRequestProperty("Accept", "image/png,image/webp,image/jpeg,image/x-icon,image/*;q=0.8")
            }
            if (conn.responseCode !in 200..299) return null
            val contentType = conn.contentType?.lowercase(Locale.ROOT).orEmpty()
            if (contentType.contains("text/html") || contentType.contains("text/plain") || contentType.contains("svg")) {
                return null
            }
            val bytes = conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_ICON_BYTES) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            if (bytes.isEmpty()) return null
            // A small file can still declare a huge picture; check the size before decoding it.
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth !in 1..MAX_ICON_SIDE || bounds.outHeight !in 1..MAX_ICON_SIDE) return null
            val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            if (raw.width > 192 || raw.height > 192) {
                Bitmap.createScaledBitmap(raw, 128, 128, true).also { raw.recycle() }
            } else {
                raw
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun diskFile(host: String): File = File(cacheDir, "${hashHost(host)}.png")

    private fun hashHost(host: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(host.toByteArray(Charsets.UTF_8))
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }

    private fun normalizeHost(urlOrHost: String?): String? {
        if (urlOrHost.isNullOrBlank()) return null
        val trimmed = urlOrHost.trim()
        val host = try {
            if (trimmed.contains("://")) URI(trimmed).host else URI("https://$trimmed").host
        } catch (_: Exception) {
            null
        }?.lowercase(Locale.ROOT)?.trimEnd('.')
        return host?.takeIf { it.isNotEmpty() && '.' in it }
    }

    private fun isLocalHost(host: String): Boolean =
        host == "localhost" || host.startsWith("127.") || host.startsWith("10.") ||
            host.startsWith("192.168.") || host.endsWith(".local")

    companion object {
        private const val MAX_ICON_BYTES = 512 * 1024
        private const val MAX_ICON_SIDE = 1024
        @Volatile
        private var instance: SurfFavicons? = null

        fun get(context: Context): SurfFavicons =
            instance ?: synchronized(this) {
                instance ?: SurfFavicons(context).also { instance = it }
            }
    }
}

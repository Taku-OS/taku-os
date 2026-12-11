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
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

internal class SurfFavicons private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val cacheDir = File(appContext.cacheDir, "favicons").apply { mkdirs() }
    private val memory = object : LruCache<String, Bitmap>(MEMORY_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    // Guards the stored icons against a clear: anything begun before one may not be kept after it.
    private val storeLock = Any()
    private var generation = 0
    private val negative = ConcurrentHashMap.newKeySet<String>()
    private val inflight = mutableMapOf<Pair<String, Int>, MutableList<(Bitmap?) -> Unit>>()
    private val worker = Executors.newFixedThreadPool(4)

    fun getCached(urlOrHost: String?): Bitmap? {
        val host = normalizeHost(urlOrHost) ?: return null
        return memory.get(host)
    }

    fun storeFromPage(url: String?, icon: Bitmap?) {
        val host = normalizeHost(url) ?: return
        if (icon == null || icon.isRecycled || icon.width < 16 || icon.height < 16) return
        // A page chooses its own icon, so it is held to the same size as a downloaded one.
        val copy = runCatching {
            if (icon.width > MAX_KEPT_SIDE || icon.height > MAX_KEPT_SIDE) Bitmap.createScaledBitmap(icon, SCALED_SIDE, SCALED_SIDE, true)
            else icon.copy(Bitmap.Config.ARGB_8888, false)
        }.getOrNull() ?: return
        val existing = memory.get(host)
        if (existing != null && existing.width >= copy.width) return
        val started = synchronized(storeLock) {
            memory.put(host, copy)
            generation
        }
        negative.remove(host)
        worker.execute { keep(started, host, copy, cache = false) }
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
        // Requests after a clear must not join a download from the previous generation.
        val key = synchronized(storeLock) { host to generation }
        val started = key.second
        val shouldFetch: Boolean
        synchronized(inflight) {
            val listeners = inflight[key]
            if (listeners != null) {
                listeners.add(callback)
                shouldFetch = false
            } else {
                inflight[key] = mutableListOf(callback)
                shouldFetch = true
            }
        }
        if (!shouldFetch) return

        worker.execute {
            val stored = loadFromDisk(host, started)
            val current = synchronized(storeLock) { started == generation }
            val bitmap = if (current) stored ?: fetchForHost(host) else null
            if (bitmap != null) {
                keep(started, host, bitmap, cache = true, save = stored == null)
            } else {
                synchronized(storeLock) { if (started == generation) negative.add(host) }
            }
            val callbacks = synchronized(inflight) { inflight.remove(key).orEmpty() }
            main.post {
                val result = synchronized(storeLock) { if (started == generation) bitmap else null }
                callbacks.forEach { it(result) }
            }
        }
    }

    /** Forgets every stored icon. The file names are derived from the sites the user opened. */
    fun clear() {
        synchronized(storeLock) {
            generation++
            memory.evictAll()
            negative.clear()
            // Delete the bounded disk cache before exposing the new generation to readers.
            // Deferring this to the download pool lets a new load revive a pre-clear file.
            cacheDir.listFiles()?.forEach {
                if (!it.delete() && it.exists()) throw IOException("Could not clear site icons")
            }
        }
    }

    /** Stores an icon obtained while [started] was the generation, unless a clear ran since. */
    private fun keep(started: Int, host: String, bitmap: Bitmap, cache: Boolean, save: Boolean = true) {
        synchronized(storeLock) {
            if (started != generation) return
            if (cache) memory.put(host, bitmap)
            if (!save) return
            saveToDisk(host, bitmap)
            val files = cacheDir.listFiles { file -> file.name.endsWith(".png") } ?: return
            if (files.size > MAX_ICON_FILES) {
                files.sortedBy { it.lastModified() }.take(files.size - MAX_ICON_FILES).forEach { it.delete() }
            }
        }
    }

    private fun loadFromDisk(host: String, started: Int): Bitmap? = synchronized(storeLock) {
        if (started != generation) return null
        val file = diskFile(host)
        if (!file.exists()) return null
        runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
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
        var next = endpoint
        // A redirect is a new destination chosen by the site, so each one is checked like the first.
        repeat(MAX_REDIRECTS + 1) {
            val url = runCatching { URL(next) }.getOrNull() ?: return null
            if (url.protocol != "https" || !resolvesToPublic(url.host)) return null
            when (val result = request(url)) {
                is Fetched.Redirect -> next = result.location
                is Fetched.Icon -> return result.bitmap
            }
        }
        return null
    }

    private sealed interface Fetched {
        class Redirect(val location: String) : Fetched
        class Icon(val bitmap: Bitmap?) : Fetched
    }

    private fun request(url: URL): Fetched {
        var conn: HttpsURLConnection? = null
        return Fetched.Icon(try {
            // No proxy: the connection must end at the address that is checked.
            conn = (url.openConnection(Proxy.NO_PROXY) as HttpsURLConnection).apply {
                sslSocketFactory = PublicSockets
                connectTimeout = 3500
                readTimeout = 3500
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36")
                setRequestProperty("Accept", "image/png,image/webp,image/jpeg,image/x-icon,image/*;q=0.8")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location") ?: return Fetched.Icon(null)
                return Fetched.Redirect(URL(url, location).toString())
            }
            if (code !in 200..299) return Fetched.Icon(null)
            val contentType = conn.contentType?.lowercase(Locale.ROOT).orEmpty()
            if (contentType.contains("text/html") || contentType.contains("text/plain") || contentType.contains("svg")) {
                return Fetched.Icon(null)
            }
            val bytes = conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_ICON_BYTES) return Fetched.Icon(null)
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            if (bytes.isEmpty()) return Fetched.Icon(null)
            // A small file can still declare a huge picture; check the size before decoding it.
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth !in 1..MAX_ICON_SIDE || bounds.outHeight !in 1..MAX_ICON_SIDE) return Fetched.Icon(null)
            val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return Fetched.Icon(null)
            if (raw.width > MAX_KEPT_SIDE || raw.height > MAX_KEPT_SIDE) {
                Bitmap.createScaledBitmap(raw, SCALED_SIDE, SCALED_SIDE, true).also { raw.recycle() }
            } else {
                raw
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        })
    }

    private fun resolvesToPublic(host: String): Boolean {
        val addresses = runCatching { InetAddress.getAllByName(host) }.getOrNull() ?: return false
        return addresses.isNotEmpty() && addresses.all { isPublic(it) }
    }

    /**
     * Refuses a connection that reached anything but a public address. The name was resolved and
     * checked a moment earlier, but this is the address the request would actually be sent to.
     */
    private object PublicSockets : SSLSocketFactory() {
        private val base = HttpsURLConnection.getDefaultSSLSocketFactory()
        private fun checked(socket: Socket): Socket {
            if (isPublic(socket.inetAddress)) return socket
            runCatching { socket.close() }
            throw IOException("Icon host is not a public address")
        }
        override fun getDefaultCipherSuites(): Array<String> = base.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = base.supportedCipherSuites
        override fun createSocket(socket: Socket, host: String, port: Int, autoClose: Boolean): Socket =
            base.createSocket(checked(socket), host, port, autoClose)
        override fun createSocket(host: String, port: Int): Socket = checked(base.createSocket(host, port))
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            checked(base.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: InetAddress, port: Int): Socket = checked(base.createSocket(host, port))
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            checked(base.createSocket(address, port, localAddress, localPort))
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
        private const val MAX_KEPT_SIDE = 192
        private const val SCALED_SIDE = 128
        private const val MAX_REDIRECTS = 3
        private const val MAX_ICON_FILES = 512
        private const val MEMORY_BYTES = 8 * 1024 * 1024

        /** Loopback, private, link-local, shared (100.64/10), multicast and unspecified addresses are not public. */
        private fun isPublic(address: InetAddress?): Boolean {
            if (address == null || address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
                address.isSiteLocalAddress || address.isMulticastAddress) return false
            val bytes = address.address
            val first = bytes[0].toInt() and 0xff
            return if (bytes.size == 4) first != 0 && !(first == 100 && (bytes[1].toInt() and 0xc0) == 64)
            else (first and 0xfe) != 0xfc
        }
        @Volatile
        private var instance: SurfFavicons? = null

        fun get(context: Context): SurfFavicons =
            instance ?: synchronized(this) {
                instance ?: SurfFavicons(context).also { instance = it }
            }
    }
}

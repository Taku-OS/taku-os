package org.agentos.suiji

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.net.URL
import java.security.KeyStore
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection

/** Separate from Live. No key getter on the IPC boundary or key in the request URL. */
class Cloud(private val context: Context) {
    private val prefs = context.getSharedPreferences("suiji.cloud",Context.MODE_PRIVATE)
    val since get() = if (Demo.enabled) 0L else prefs.getLong("since",0)
    val enabled get() = since>0
    val summaries = Summaries(context.filesDir.resolve("summaries")) { since }

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS,null) as? SecretKey)?.let { return it }
        check(create)
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUnlockedDeviceRequired(true).setKeySize(256).build())
        return generator.generateKey()
    }

    private fun read(): String? {
        val stored = prefs.getString("token",null) ?: return null
        val bytes = Base64.decode(stored,Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE,key(false),GCMParameterSpec(128,bytes,0,12))
        return String(cipher.doFinal(bytes,12,bytes.size-12),Charsets.UTF_8)
    }

    fun save(value: String) = synchronized(lock) {
        require(!Demo.enabled && value.matches(Regex("sk-or-[A-Za-z0-9_-]{20,480}")))
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE,key(true))
        val encrypted = cipher.iv + cipher.doFinal(value.toByteArray())
        if (!context.unlocked()) throw Failure("UNLOCK_REQUIRED")
        check(prefs.edit().putString("token",Base64.encodeToString(encrypted,Base64.NO_WRAP)).commit())
    }

    fun remove() = synchronized(lock) {
        check(prefs.edit().clear().commit())
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(ALIAS) }
    }

    fun setEnabled(value: Boolean) = synchronized(lock) {
        if (value && (Demo.enabled || read()==null)) throw Failure("KEY_REQUIRED")
        if (value!=enabled) check(prefs.edit().putLong("since",if (value) System.currentTimeMillis() else 0L).commit())
    }

    fun status(): JSONObject {
        val items = context.filesDir.resolve("summaries").listFiles().orEmpty()
        return JSONObject().put("configured",runCatching { read()!=null }.getOrDefault(false))
            .put("enabled",enabled).put("since",since).put("model",SummaryFormat.MODEL)
            .put("attempted",items.count { it.extension=="attempt" }).put("cached",items.count { it.extension=="note" })
    }

    private fun complete(body: JSONObject, epoch: Long): JSONObject {
        val conn = URL("https://openrouter.ai/api/v1/chat/completions").openConnection() as HttpsURLConnection
        try {
            conn.connectTimeout=6000
            conn.readTimeout=20000
            conn.instanceFollowRedirects=false
            conn.useCaches=false
            conn.doOutput=true
            conn.requestMethod="POST"
            conn.setRequestProperty("Content-Type","application/json")
            conn.setRequestProperty("Authorization","Bearer "+requireNotNull(read()))
            val bytes = body.toString().toByteArray()
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use {
                check(context.unlocked() && since==epoch && epoch>0)
                it.write(bytes)
            }
            check(conn.responseCode==200)
            val result = conn.inputStream.use { it.readNBytes(65537) }
            require(result.size<=65536)
            val choice = JSONObject(String(result,Charsets.UTF_8)).getJSONArray("choices").getJSONObject(0)
            require(choice.getString("finish_reason")=="stop")
            return JSONObject(choice.getJSONObject("message").getString("content"))
        } finally { conn.disconnect() }
    }

    fun enqueue(db: Store) {
        if (!enabled || !running.compareAndSet(false,true)) return
        network.execute {
            try {
                val epoch = since
                val manager = context.getSystemService(ConnectivityManager::class.java)
                if (epoch<=0 || manager.getNetworkCapabilities(manager.activeNetwork)
                    ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)!=true) return@execute
                val now = System.currentTimeMillis()
                for (date in db.days().takeWhile { it >= epoch.local().toLocalDate() }) {
                    if (!context.unlocked() || since!=epoch) break
                    for (talk in db.read(date).cards.asReversed()) {
                        if (!context.unlocked() || since!=epoch) return@execute
                        runCatching { summaries.generate(talk,now) { complete(it,epoch) } }
                    }
                }
            } catch (_: Exception) {
                // No request, response, exception text or credential in logs.
            } finally { running.set(false) }
        }
    }

    companion object {
        private const val ALIAS="org.agentos.suiji.openrouter"
        private const val TRANSFORMATION="AES/GCM/NoPadding"
        private val lock = Any()
        private val network = Executors.newSingleThreadExecutor()
        private val running = AtomicBoolean()
    }
}

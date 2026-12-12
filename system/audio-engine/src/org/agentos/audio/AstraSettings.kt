// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.os.ParcelFileDescriptor
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/** Opt-in for the Gemini robot session. No credential leaves this application in a settings response. */
internal object AstraSettings {
    private const val NAME = "robot_astra_v1"
    private const val STORE = "AndroidKeyStore"
    private const val AES = "AES/GCM/NoPadding"
    private const val LIMIT = 1024

    fun prefs(context: Context) = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
    fun configured(context: Context) = prefs(context).contains("sealed")
    fun enabled(context: Context) = configured(context) && prefs(context).getBoolean("enabled", false)

    private fun secret(create: Boolean): SecretKey {
        val store = KeyStore.getInstance(STORE).apply { load(null) }
        (store.getKey(NAME, null) as? SecretKey)?.let { return it }
        check(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE).run {
            init(KeyGenParameterSpec.Builder(NAME, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    private fun decrypt(context: Context): String {
        val blob = Base64.decode(prefs(context).getString("sealed", null) ?: return "", Base64.NO_WRAP)
        return Cipher.getInstance(AES).run {
            init(Cipher.DECRYPT_MODE, secret(false), GCMParameterSpec(128, blob, 0, 12))
            String(doFinal(blob, 12, blob.size - 12), Charsets.UTF_8)
        }
    }

    @Synchronized fun key(context: Context): String =
        if (enabled(context)) runCatching { decrypt(context) }.getOrDefault("") else ""

    @Synchronized fun update(context: Context, action: String?, value: String? = null): JSONObject {
        val prefs = prefs(context)
        try {
            val edit = prefs.edit()
            when (action) {
                "read" -> Unit
                "save" -> {
                    val text = value?.trim().orEmpty()
                    if (!text.startsWith("sk-") || text.length !in 16..LIMIT || text.any { it.code !in 33..126 })
                        throw AudioSettings.failure("INVALID_ARGUMENT")
                    val cipher = Cipher.getInstance(AES)
                    cipher.init(Cipher.ENCRYPT_MODE, secret(true))
                    check(cipher.iv.size == 12)
                    val bytes = cipher.iv + cipher.doFinal(text.toByteArray())
                    edit.putString("sealed", Base64.encodeToString(bytes, Base64.NO_WRAP)).putBoolean("enabled", false)
                }
                "enable" -> {
                    if (decrypt(context).isEmpty()) throw AudioSettingsFailure("ASTRA_NOT_CONFIGURED", "Save an OpenAI key first")
                    edit.putBoolean("enabled", true)
                }
                "disable" -> edit.putBoolean("enabled", false)
                "remove" -> edit.clear()
                else -> throw AudioSettings.failure("INVALID_ARGUMENT")
            }
            if (action != "read" && !edit.commit()) throw AudioSettings.failure("SETTINGS_NOT_SAVED")
            return JSONObject().put("configured", configured(context)).put("enabled", enabled(context))
        } catch (e: AudioSettingsFailure) {
            throw e
        } catch (_: Exception) {
            throw AudioSettings.failure("CONFIG_UNAVAILABLE")
        }
    }

    /** Keep API keys out of shell argv. The caller checks status after closing stdin. */
    fun importPipe(context: Context): ParcelFileDescriptor {
        val (reader, writer) = ParcelFileDescriptor.createReliablePipe()
        Thread({
            try {
                val input = ParcelFileDescriptor.AutoCloseInputStream(reader)
                val bytes = input.readNBytes(LIMIT + 2)
                if (bytes.size > LIMIT + 1) throw AudioSettings.failure("INVALID_ARGUMENT")
                reader.checkError()
                update(context, "save", String(bytes, Charsets.UTF_8))
                reader.close()
            } catch (_: Exception) {
                runCatching { reader.closeWithError("Key import failed") }
            }
        }, "audio-astra-import").start()
        return writer
    }
}

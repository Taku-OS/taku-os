package org.taku.vault

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.UserManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import android.util.Base64
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Arrays
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Android Keystore envelope encryption for Taku Vault:
 * - KEK_STANDARD: AES-256-GCM key in AndroidKeyStore (StrongBox with graceful TEE fallback).
 * - Per-item 256-bit random DEK wrapped by KEK, encrypting item secret fields with AAD = "vaultId|kind|version".
 */
internal class VaultCrypto(private val context: Context) : VaultCipher {
    private val rng = SecureRandom()
    private val keyStore: KeyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }

    override fun ensureDeviceUnlocked() {
        val um = context.getSystemService(UserManager::class.java)
        val km = context.getSystemService(KeyguardManager::class.java)
        if (um?.isUserUnlocked == false || km?.isDeviceLocked == true) {
            vaultFail("VAULT_LOCKED", "Unlock this device before accessing Taku Vault")
        }
    }

    override fun isDeviceSecure(): Boolean =
        context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true

    override fun keystoreBackend(): String {
        val key = getOrCreateStandardKek()
        return try {
            val factory = SecretKeyFactory.getInstance(key.algorithm, KEYSTORE_PROVIDER)
            val info = factory.getKeySpec(key, KeyInfo::class.java) as KeyInfo
            if (Build.VERSION.SDK_INT >= 31) {
                when (info.securityLevel) {
                    KeyProperties.SECURITY_LEVEL_STRONGBOX -> "strongbox"
                    KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> "tee"
                    else -> "tee"
                }
            } else "tee"
        } catch (_: Exception) {
            "tee"
        }
    }

    override fun encryptSecrets(vaultId: String, kind: String, version: Int, secrets: Map<String, String>): JSONObject {
        ensureDeviceUnlocked()
        val kek = getOrCreateStandardKek()
        val dekBytes = ByteArray(32)
        val plainBytes = serializeSecrets(secrets)
        try {
            rng.nextBytes(dekBytes)
            val dek = SecretKeySpec(dekBytes, "AES")

            val wrapCipher = Cipher.getInstance(AES_GCM)
            wrapCipher.init(Cipher.ENCRYPT_MODE, kek)
            val wrappedDek = wrapCipher.doFinal(dekBytes)
            val wrapIv = wrapCipher.iv

            val aad = aadBytes(vaultId, kind, version)
            val dataIv = ByteArray(12).also { rng.nextBytes(it) }
            val dataCipher = Cipher.getInstance(AES_GCM)
            dataCipher.init(Cipher.ENCRYPT_MODE, dek, GCMParameterSpec(128, dataIv))
            dataCipher.updateAAD(aad)
            val ciphertext = dataCipher.doFinal(plainBytes)

            return JSONObject()
                .put("v", ENVELOPE_VERSION)
                .put("kekAlias", KEK_STANDARD_ALIAS)
                .put("wrapIv", b64(wrapIv))
                .put("wrappedDek", b64(wrappedDek))
                .put("dataIv", b64(dataIv))
                .put("ciphertext", b64(ciphertext))
        } finally {
            Arrays.fill(dekBytes, 0.toByte())
            Arrays.fill(plainBytes, 0.toByte())
        }
    }

    override fun decryptSecrets(vaultId: String, kind: String, version: Int, envelope: JSONObject): LinkedHashMap<String, String> {
        ensureDeviceUnlocked()
        val kekAlias = envelope.optString("kekAlias", KEK_STANDARD_ALIAS)
        val kek = (keyStore.getKey(kekAlias, null) as? SecretKey)
            ?: vaultFail("VAULT_LOCKED", "Vault encryption key is unavailable")
        val wrapIv = unb64(envelope.getString("wrapIv"))
        val wrappedDek = unb64(envelope.getString("wrappedDek"))
        val dataIv = unb64(envelope.getString("dataIv"))
        val ciphertext = unb64(envelope.getString("ciphertext"))

        val wrapCipher = Cipher.getInstance(AES_GCM)
        wrapCipher.init(Cipher.DECRYPT_MODE, kek, GCMParameterSpec(128, wrapIv))
        val dekBytes = wrapCipher.doFinal(wrappedDek)
        var plainBytes: ByteArray? = null
        try {
            val dek = SecretKeySpec(dekBytes, "AES")
            val dataCipher = Cipher.getInstance(AES_GCM)
            dataCipher.init(Cipher.DECRYPT_MODE, dek, GCMParameterSpec(128, dataIv))
            dataCipher.updateAAD(aadBytes(vaultId, kind, version))
            plainBytes = dataCipher.doFinal(ciphertext)
            return deserializeSecrets(plainBytes)
        } finally {
            Arrays.fill(dekBytes, 0.toByte())
            plainBytes?.let { Arrays.fill(it, 0.toByte()) }
        }
    }

    private fun getOrCreateStandardKek(): SecretKey {
        (keyStore.getKey(KEK_STANDARD_ALIAS, null) as? SecretKey)?.let { return it }
        return try {
            generateKek(KEK_STANDARD_ALIAS, strongBox = true)
        } catch (_: StrongBoxUnavailableException) {
            generateKek(KEK_STANDARD_ALIAS, strongBox = false)
        } catch (_: Exception) {
            generateKek(KEK_STANDARD_ALIAS, strongBox = false)
        }
    }

    private fun generateKek(alias: String, strongBox: Boolean): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val builder = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUnlockedDeviceRequired(true)
            .setRandomizedEncryptionRequired(true)
        if (strongBox) {
            builder.setIsStrongBoxBacked(true)
        }
        generator.init(builder.build())
        return generator.generateKey()
    }

    private fun aadBytes(vaultId: String, kind: String, version: Int): ByteArray =
        "$vaultId|$kind|$version".toByteArray(StandardCharsets.UTF_8)

    private fun serializeSecrets(secrets: Map<String, String>): ByteArray {
        val obj = JSONObject()
        for ((k, v) in secrets) obj.put(k, v)
        return obj.toString().toByteArray(StandardCharsets.UTF_8)
    }

    private fun deserializeSecrets(bytes: ByteArray): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        val obj = JSONObject(String(bytes, StandardCharsets.UTF_8))
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            out[k] = obj.optString(k, "")
        }
        return out
    }

    private fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun unb64(text: String): ByteArray = Base64.decode(text, Base64.NO_WRAP)

    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEK_STANDARD_ALIAS = "taku_vault_kek_standard_v1"
        private const val AES_GCM = "AES/GCM/NoPadding"
        private const val ENVELOPE_VERSION = 1
    }
}

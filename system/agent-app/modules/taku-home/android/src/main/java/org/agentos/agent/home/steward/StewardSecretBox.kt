package org.agentos.agent.home.steward

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal interface KeyProvider {
  fun getOrCreate(): SecretKey
  fun delete()
}

internal object AndroidKeyStoreProvider : KeyProvider {
  private const val STORE = "AndroidKeyStore"
  private const val KEY_ALIAS = "taku.steward.computers.v1"
  private val lock = Any()

  override fun getOrCreate(): SecretKey = synchronized(lock) {
    val store = KeyStore.getInstance(STORE).apply { load(null) }
    (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE)
    generator.init(
      KeyGenParameterSpec.Builder(
        KEY_ALIAS,
        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
      )
        .setKeySize(256)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setRandomizedEncryptionRequired(true)
        .build(),
    )
    generator.generateKey()
  }

  override fun delete() = synchronized(lock) {
    val store = KeyStore.getInstance(STORE).apply { load(null) }
    if (store.containsAlias(KEY_ALIAS)) {
      store.deleteEntry(KEY_ALIAS)
    }
  }
}

/** Envelope AES-256-GCM box binding each Steward preference payload to its key name as AAD. */
internal object StewardSecretBox {
  internal const val PREFIX = "enc:v1:"
  private const val IV_BYTES = 12
  private const val TAG_BITS = 128
  private const val TAG_BYTES = TAG_BITS / 8
  private const val TRANSFORMATION = "AES/GCM/NoPadding"

  @Volatile
  internal var keyProvider: KeyProvider = AndroidKeyStoreProvider

  fun isEncrypted(raw: String): Boolean = raw.startsWith(PREFIX)

  fun encrypt(plaintext: String, aad: String): String {
    val clear = plaintext.toByteArray(Charsets.UTF_8)
    return try {
      val cipher = Cipher.getInstance(TRANSFORMATION)
      cipher.init(Cipher.ENCRYPT_MODE, keyProvider.getOrCreate())
      val iv = cipher.iv
      require(iv != null && iv.size == IV_BYTES) { "Unexpected GCM IV length" }
      cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
      val ciphertext = cipher.doFinal(clear)
      val encoder = Base64.getEncoder()
      "$PREFIX${encoder.encodeToString(iv)}:${encoder.encodeToString(ciphertext)}"
    } finally {
      clear.fill(0)
    }
  }

  fun decrypt(encoded: String, aad: String): String {
    require(encoded.startsWith(PREFIX)) { "Missing Steward encryption prefix" }
    val parts = encoded.removePrefix(PREFIX).split(':')
    require(parts.size == 2 && parts[0].isNotEmpty() && parts[1].isNotEmpty()) {
      "Malformed Steward ciphertext"
    }
    val decoder = Base64.getDecoder()
    val iv = decoder.decode(parts[0])
    val ciphertext = decoder.decode(parts[1])
    var clear: ByteArray? = null
    return try {
      require(iv.size == IV_BYTES && ciphertext.size > TAG_BYTES) { "Invalid Steward GCM payload" }
      val cipher = Cipher.getInstance(TRANSFORMATION)
      cipher.init(Cipher.DECRYPT_MODE, keyProvider.getOrCreate(), GCMParameterSpec(TAG_BITS, iv))
      cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
      clear = cipher.doFinal(ciphertext)
      String(clear, Charsets.UTF_8)
    } finally {
      iv.fill(0)
      ciphertext.fill(0)
      clear?.fill(0)
    }
  }
}

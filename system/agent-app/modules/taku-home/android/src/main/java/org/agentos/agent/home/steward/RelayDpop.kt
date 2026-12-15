package org.agentos.agent.home.steward

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.math.BigInteger
import java.net.URI
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Locale
import java.util.UUID

internal class RelayDpop private constructor(
  private val privateKey: PrivateKey,
  publicKey: ECPublicKey,
  val hardwareBacked: Boolean,
) {
  private val x = base64(coordinate(publicKey.w.affineX))
  private val y = base64(coordinate(publicKey.w.affineY))
  fun jwk() = JSONObject().put("kty", "EC").put("crv", "P-256").put("x", x).put("y", y)
  val thumbprint = digest("""{"crv":"P-256","kty":"EC","x":"$x","y":"$y"}""")

  fun proof(method: String, url: String, token: String?, epochSeconds: Long = System.currentTimeMillis() / 1000): String {
    val header = JSONObject().put("typ", "dpop+jwt").put("alg", "ES256").put("jwk", jwk())
    val claims = JSONObject().put("htm", method.uppercase(Locale.ROOT)).put("htu", htu(url))
      .put("iat", epochSeconds).put("jti", UUID.randomUUID().toString())
    if (token != null) claims.put("ath", digest(token))
    val input = base64(header.toString().toByteArray(Charsets.UTF_8)) + "." +
      base64(claims.toString().toByteArray(Charsets.UTF_8))
    val signature = Signature.getInstance("SHA256withECDSA").run {
      initSign(privateKey)
      update(input.toByteArray(Charsets.US_ASCII))
      sign()
    }
    return "$input.${base64(p1363(signature))}"
  }

  companion object {
    private const val STORE = "AndroidKeyStore"
    private val order = BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16)
    private val keys = Any()
    private fun store() = KeyStore.getInstance(STORE).apply { load(null) }
    fun open(alias: String): RelayDpop = synchronized(keys) {
      val entry = store().getEntry(alias, null) as? KeyStore.PrivateKeyEntry
      val pair = if (entry == null) KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE).run {
        initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
          .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
          .setDigests(KeyProperties.DIGEST_SHA256).build())
        generateKeyPair()
      } else java.security.KeyPair(entry.certificate.publicKey, entry.privateKey)
      val info = KeyFactory.getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE)
        .getKeySpec(pair.private, KeyInfo::class.java)
      val hardware = if (Build.VERSION.SDK_INT >= 31) info.securityLevel in setOf(
        KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT, KeyProperties.SECURITY_LEVEL_STRONGBOX,
      ) else {
        @Suppress("DEPRECATION")
        info.isInsideSecureHardware
      }
      check(pair.private.encoded == null)
      RelayDpop(pair.private, pair.public as ECPublicKey, hardware)
    }

    fun delete(alias: String) = synchronized(keys) { store().deleteEntry(alias) }

    private fun base64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun digest(ascii: String): String {
      require(ascii.all { it.code <= 127 })
      return base64(MessageDigest.getInstance("SHA-256").digest(ascii.toByteArray(Charsets.US_ASCII)))
    }

    private fun coordinate(value: BigInteger): ByteArray {
      require(value.signum() >= 0 && value.bitLength() <= 256)
      val bytes = value.toByteArray()
      val start = if (bytes.size == 33) 1 else 0
      return ByteArray(32).also { bytes.copyInto(it, 32 - (bytes.size - start), start) }
    }

    fun htu(raw: String): String {
      val uri = URI(raw)
      val scheme = uri.scheme?.lowercase(Locale.ROOT)
      val host = uri.host?.lowercase(Locale.ROOT)
      require(scheme in setOf("https", "http") && host != null && uri.rawUserInfo == null)
      val port = if (uri.port == -1) "" else ":${uri.port}"
      return "$scheme://$host$port${uri.rawPath.ifEmpty { "/" }}"
    }

    fun p1363(der: ByteArray): ByteArray {
      // P-256 signatures fit in short-form DER lengths, even with both sign octets.
      var offset = 0
      fun octet(): Int {
        require(offset < der.size)
        return der[offset++].toInt() and 255
      }
      require(der.size in 8..72 && octet() == 0x30 && octet() == der.size - 2)
      fun integer(): ByteArray {
        require(octet() == 0x02)
        val size = octet()
        require(size in 1..33 && offset + size <= der.size)
        val start = offset
        offset += size
        require(der[start] >= 0)
        require(size == 1 || der[start] != 0.toByte() || der[start + 1] < 0)
        val value = BigInteger(der.copyOfRange(start, offset))
        require(value.signum() > 0 && value < order)
        return coordinate(value)
      }
      val result = integer() + integer()
      require(offset == der.size)
      return result
    }
  }
}

package org.agentos.agent.home.steward

import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** The bridge stores SHA-256(token). Only challenges and request-scoped proofs cross the network. */
internal object BridgeAuth {
  private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
  private fun sha(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).hex()
  private fun mac(key: String, message: String) = Mac.getInstance("HmacSHA256").run {
    init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), algorithm))
    doFinal(message.toByteArray(Charsets.UTF_8)).hex()
  }

  fun matches(actual: String, expected: String) = MessageDigest.isEqual(
    actual.toByteArray(Charsets.US_ASCII), expected.toByteArray(Charsets.US_ASCII),
  )

  fun version(identity: String, generation: String?) = sha("steward pairing\n${generation.orEmpty()}\n$identity")

  fun challenge(token: String, computerId: String, nonce: String = UUID.randomUUID().toString()): List<String> {
    val key = sha(token)
    return listOf(sha(key), nonce, mac(key, "peer\n$computerId\n$nonce"))
  }

  fun authorization(token: String, method: String, path: String, body: String,
                    at: Long = System.currentTimeMillis(), nonce: String = UUID.randomUUID().toString()): String {
    val key = sha(token)
    val digest = sha(body)
    val signature = mac(key, listOf(method, path, at, nonce, digest).joinToString("\n"))
    return "Taku1 ${sha(key)}:$at:$nonce:$digest:$signature"
  }
}

package org.agentos.agent.home.steward

import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

internal class TestStewardKeyProvider : KeyProvider {
  private var key: SecretKey? = null

  @Synchronized
  override fun getOrCreate(): SecretKey {
    key?.let { return it }
    val generator = KeyGenerator.getInstance("AES")
    generator.init(256)
    return generator.generateKey().also { key = it }
  }

  @Synchronized
  override fun delete() {
    key = null
  }
}

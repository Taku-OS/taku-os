package org.agentos.agent.bridge

import java.security.MessageDigest

internal object MenuAppTrust {
  const val INSTALLER = "org.agentos.localinstaller"
  private val menuPackage = Regex("org\\.agentos\\.localapp\\.menu\\.m[a-f0-9]{32}")

  fun accepts(packageName: String, source: () -> String?, signer: () -> ByteArray?, deviceSigner: () -> ByteArray?): Boolean {
    if (!menuPackage.matches(packageName)) return false
    return try {
      if (source() != INSTALLER) return false
      val expected = deviceSigner()?.takeIf { it.isNotEmpty() } ?: return false
      MessageDigest.isEqual(expected, signer())
    } catch (_: Exception) {
      false
    }
  }
}

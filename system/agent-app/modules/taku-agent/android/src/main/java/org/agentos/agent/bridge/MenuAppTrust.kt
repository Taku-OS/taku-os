package org.agentos.agent.bridge

import java.security.MessageDigest

internal object MenuAppTrust {
  const val INSTALLER = "org.agentos.localinstaller"
  private val menuPackage = Regex("org\\.agentos\\.localapp\\.menu\\.m[a-f0-9]{32}")

  /**
   * False for an app that is not a reserved menu app from the device installer with its current
   * key. A failure to read the origin or a certificate propagates: it says nothing about the app
   * and may pass, so the card can ask again instead of retiring the app.
   */
  fun accepts(packageName: String, source: () -> String?, signer: () -> ByteArray?, deviceSigner: () -> ByteArray?): Boolean {
    if (!menuPackage.matches(packageName)) return false
    if (source() != INSTALLER) return false
    val expected = deviceSigner()?.takeIf { it.isNotEmpty() } ?: return false
    return MessageDigest.isEqual(expected, signer())
  }
}

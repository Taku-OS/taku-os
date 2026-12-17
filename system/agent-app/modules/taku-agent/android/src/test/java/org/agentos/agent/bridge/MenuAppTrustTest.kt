package org.agentos.agent.bridge

import java.io.IOException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuAppTrustTest {
  private val name = "org.agentos.localapp.menu.m" + "a".repeat(32)
  private val cert = byteArrayOf(1, 2, 3)

  @Test fun onlyAReservedMenuFromTheDeviceInstallerWithItsCurrentKeyIsTrusted() {
    fun accepts(pkg: String = name, source: String? = MenuAppTrust.INSTALLER, signer: ByteArray? = cert,
                expected: ByteArray? = cert) = MenuAppTrust.accepts(pkg, { source }, { signer }, { expected })
    assertTrue(accepts())
    assertFalse(accepts(pkg = name.replace(".localapp.", ".generated.")))
    assertFalse(accepts(source = "com.android.shell"))
    assertFalse(accepts(source = null))
    assertFalse(accepts(signer = byteArrayOf(9)))
    assertFalse(accepts(expected = null))
    assertFalse(accepts(signer = null))
  }

  @Test fun aCertificateThatCannotBeReadNowIsNotAVerdict() {
    assertThrows(SecurityException::class.java) { MenuAppTrust.accepts(name, { throw SecurityException() }, { cert }, { cert }) }
    assertThrows(IOException::class.java) {
      MenuAppTrust.accepts(name, { MenuAppTrust.INSTALLER }, { cert }, { throw IOException("Installer restarting") })
    }
    assertThrows(IllegalStateException::class.java) {
      MenuAppTrust.accepts(name, { MenuAppTrust.INSTALLER }, { throw IllegalStateException() }, { cert })
    }
  }
}

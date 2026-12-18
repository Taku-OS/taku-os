package org.agentos.live.handoff

import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** JVM only. Use the JDK's own certificate generator and the real TLS key
 * manager. The public wire format still uses a numeric RFC1918 address. */
internal class PhoneTestPlatform(private val address: String = "192.168.10.10") : PhoneListener.Platform {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    val activeKeys = AtomicInteger()
    override fun address(): String = address
    override fun resolve(ip: String): InetAddress {
        require(Wire.local(ip))
        return loopback
    }
    override fun allowed(remote: InetAddress): Boolean = remote == loopback

    override fun identity(): PhoneListener.Identity {
        val folder = Files.createTempDirectory("handoff-test")
        val path = folder.resolve("device.p12")
        val password = UUID.randomUUID().toString()
        val alias = UUID.randomUUID().toString()
        try {
            val command = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/keytool").absolutePath,
                "-genkeypair", "-keystore", path.toString(), "-storetype", "PKCS12",
                "-storepass:env", "PHONE_FIXTURE_PASSWORD", "-dname", "CN=Taku Live Fixture",
                "-alias", alias, "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "1",
            )
            command.environment()["PHONE_FIXTURE_PASSWORD"] = password
            val process = command.start()
            try {
                check(process.waitFor(15, TimeUnit.SECONDS) && process.exitValue() == 0)
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
            val store = KeyStore.getInstance("PKCS12")
            Files.newInputStream(path).use { store.load(it, password.toCharArray()) }
            val key = store.getKey(alias, password.toCharArray()) as PrivateKey
            val cert = store.getCertificate(alias) as X509Certificate
            val value = PhoneServerKey(alias, cert, key).identity { activeKeys.decrementAndGet() }
            activeKeys.incrementAndGet()
            return value
        } finally {
            Files.deleteIfExists(path)
            Files.deleteIfExists(folder)
        }
    }
}

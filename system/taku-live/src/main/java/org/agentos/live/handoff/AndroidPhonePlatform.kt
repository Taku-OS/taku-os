package org.agentos.live.handoff

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Collections
import java.util.Date
import java.util.UUID
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.security.auth.x500.X500Principal

/** A new alias per invitation, including concurrent links on the same phone.
 * No user credential or device administrator permission is involved. */
internal object AndroidPhonePlatform : PhoneListener.Platform {
    override fun allowed(remote: InetAddress): Boolean = remote is Inet4Address && Wire.local(remote.hostAddress.orEmpty())

    override fun address(): String = Collections.list(NetworkInterface.getNetworkInterfaces())
        .filter { it.name.startsWith("wlan") || it.name.startsWith("eth") || it.name.startsWith("ap") }
        .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
        .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
        .flatMap { Collections.list(it.inetAddresses) }
        .first(::allowed).hostAddress!!

    // The QR code is an IPv4 literal. Never pass its contents to DNS.
    override fun resolve(ip: String): InetAddress {
        require(Wire.local(ip))
        return InetAddress.getByAddress(ip.split('.').map { it.toInt().toByte() }.toByteArray())
    }

    override fun identity(): PhoneListener.Identity {
        val alias = "taku-live-handoff-" + UUID.randomUUID()
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val now = System.currentTimeMillis()
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        generator.initialize(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                // Conscrypt supplies the TLS handshake digest itself.
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                .setCertificateSubject(X500Principal("CN=Taku Live"))
                .setCertificateNotBefore(Date(now - 300_000L))
                .setCertificateNotAfter(Date(now + 86_400_000L))
                .build(),
        )
        try {
            val key = generator.generateKeyPair().private
            val cert = store.getCertificate(alias) as X509Certificate
            return PhoneServerKey(alias, cert, key).identity { store.deleteEntry(alias) }
        } catch (failure: Exception) {
            runCatching { store.deleteEntry(alias) }
            throw failure
        }
    }
}

/** Expose only this transient server key to JSSE, never unrelated keystore entries. */
internal class PhoneServerKey(
    private val alias: String,
    private val certificate: X509Certificate,
    private val key: PrivateKey,
) : X509ExtendedKeyManager() {
    fun identity(remove: () -> Unit = {}): PhoneListener.Identity {
        val context = SSLContext.getInstance("TLS").apply { init(arrayOf(this@PhoneServerKey), null, null) }
        return PhoneListener.Identity(context, certificate, remove)
    }

    override fun getPrivateKey(alias: String?): PrivateKey? = key.takeIf { alias == this.alias }
    override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
        arrayOf(certificate).takeIf { alias == this.alias }

    override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null
    override fun getClientAliases(type: String?, issuers: Array<out Principal>?): Array<String>? = null
    override fun getServerAliases(type: String?, issuers: Array<out Principal>?): Array<String>? =
        arrayOf(alias).takeIf { type == "EC" }
    override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?): String? =
        alias.takeIf { type == "EC" }
    override fun chooseEngineServerAlias(type: String?, issuers: Array<out Principal>?, engine: SSLEngine?): String? =
        alias.takeIf { type == "EC" }
}

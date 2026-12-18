package org.agentos.live.handoff

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import org.junit.Assert.*
import org.junit.Test

class PhoneListenerTest {
    private class Peer(platform: PhoneListener.Platform) : PhoneListener.Events, AutoCloseable {
        val link = PhoneListener(this, platform)
        val opened = CountDownLatch(1)
        val openCount = AtomicInteger()
        val texts = LinkedBlockingQueue<String>()
        val ended = LinkedBlockingQueue<String>()
        private val invitations = LinkedBlockingQueue<String>()
        override fun onInvitation(code: String) { invitations.add(code) }
        override fun onOpen() { openCount.incrementAndGet(); opened.countDown() }
        override fun onText(text: String) { texts.add(text) }
        override fun onClosed(reason: String) { ended.add(reason) }
        override fun close() = link.close()
        fun invitation() = checkNotNull(invitations.poll(20, TimeUnit.SECONDS)) { "No invitation" }
        fun connected() = assertTrue("Peer did not authenticate", opened.await(8, TimeUnit.SECONDS))
        fun received() = checkNotNull(texts.poll(5, TimeUnit.SECONDS)) { "No frame" }
        fun closed() = checkNotNull(ended.poll(12, TimeUnit.SECONDS)) { "No terminal event" }
    }

    @Test fun acceptsOnlyCanonicalLocalEndpoints() {
        fun candidate(host: String, port: String = "44000") =
            "taku2:$host:$port:" + "A".repeat(43) + ":" + "b".repeat(32)
        for (host in listOf("10.0.2.2", "172.16.0.2", "172.31.1.254", "192.168.1.90")) {
            assertTrue(PhoneListener.accepts(candidate(host)))
            assertTrue(AndroidPhonePlatform.allowed(AndroidPhonePlatform.resolve(host)))
        }
        for (host in listOf("127.0.0.1", "localhost", "10.1.01.4", "172.32.0.1", "192.168.0.256",
            "169.254.169.254", "::1", "0.0.0.0", "8.8.8.8", "10.0.0.1/x", "user@192.168.1.90")) {
            assertFalse(PhoneListener.accepts(candidate(host)))
        }
        for (port in listOf("80", "65536", "04800", " 4500", "+4500")) {
            assertFalse(PhoneListener.accepts(candidate("10.1.1.1", port)))
        }
        val code = candidate("10.1.1.1")
        for (bad in listOf(code.replaceFirst("taku2", "taku1"), code + "\n", code + "=", code.dropLast(1),
            code.replaceFirst("A", "/"), code.replace(":bbb", ":#bb"), "x".repeat(4096))) {
            assertFalse(PhoneListener.accepts(bad))
        }
        Peer(PhoneTestPlatform()).use { client ->
            client.link.connect("invalid")
            assertEquals("invalid", client.closed())
            assertFalse(client.link.send("x"))
        }
    }

    @Test fun wrongCertificateOrSecretNeverOpensOrConsumesAnInvitation() {
        val platform = PhoneTestPlatform()
        Peer(platform).use { server ->
            server.link.listen()
            val code = server.invitation()
            assertTrue(PhoneListener.accepts(code))
            for (index in listOf(3, 4)) {
                val fields = code.split(':').toMutableList()
                fields[index] = (if (fields[index][0] == 'A') "B" else "A") + fields[index].drop(1)
                val bad = fields.joinToString(":")
                assertTrue(PhoneListener.accepts(bad))
                Peer(platform).use { peer ->
                    peer.link.connect(bad)
                    peer.closed()
                    assertEquals(0, peer.openCount.get())
                    assertEquals(0, server.openCount.get())
                }
            }
            Peer(platform).use { peer ->
                peer.link.connect(code)
                peer.connected()
                server.connected()
                assertTrue(peer.link.send("接手相機"))
                assertEquals("接手相機", server.received())
                assertTrue(server.link.send("回到 Pixel"))
                assertEquals("回到 Pixel", peer.received())
                assertFalse(server.link.send(""))
                assertFalse(server.link.send("a".repeat(20001)))
                assertFalse(server.link.send("中".repeat(6667)))
                val large = "x".repeat(20_000)
                assertTrue(peer.link.send(large))
                assertTrue(server.received() == large)
                peer.close()
                server.closed()
                assertFalse(server.link.send("stale"))
                assertEquals(0, platform.activeKeys.get())
            }
        }
    }

    @Test fun oneInvitationAdmitsOnlyOneConcurrentPeer() {
        val platform = PhoneTestPlatform()
        val clients = List(4) { Peer(platform) }
        try {
            Peer(platform).use { server ->
                server.link.listen()
                val code = server.invitation()
                clients.forEach { it.link.connect(code) }
                server.connected()
                assertTrue(server.link.send("identified"))
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
                while (System.nanoTime() < deadline && clients.count { it.ended.isNotEmpty() } < 3) {
                    Thread.sleep(10)
                }
                assertEquals(3, clients.count { it.ended.isNotEmpty() })
                val winner = clients.single { it.ended.isEmpty() }
                assertEquals("identified", winner.received())
                Peer(platform).use { replay ->
                    replay.link.connect(code)
                    replay.closed()
                    assertEquals(0, replay.openCount.get())
                }
                assertEquals(1, clients.sumOf { it.openCount.get() })
                assertEquals(1, server.openCount.get())
                assertTrue(winner.link.send("still connected"))
                assertEquals("still connected", server.received())
            }
        } finally {
            clients.forEach { it.close() }
        }
    }

    @Test fun fourPhonesCanHoldSixIndependentLinks() {
        val phones = List(4) { PhoneTestPlatform("192.168.10.${it + 10}") }
        val pairs = phones.indices.flatMap { i -> ((i + 1)..phones.lastIndex).map { j -> Peer(phones[i]) to Peer(phones[j]) } }
        try {
            pairs.forEach { it.first.link.listen() }
            val codes = pairs.map { it.first.invitation() }
            assertEquals(6, codes.map { it.split(':')[2] }.toSet().size)
            assertEquals(6, codes.map { it.split(':')[3] }.toSet().size)
            assertEquals(6, codes.map { it.split(':')[4] }.toSet().size)
            pairs.forEachIndexed { index, pair -> pair.second.link.connect(codes[index]) }
            pairs.forEach { (a, b) -> a.connected(); b.connected() }
            assertEquals(6, phones.sumOf { it.activeKeys.get() })
            pairs.forEachIndexed { n, (a, b) ->
                for (i in n..pairs.lastIndex) {
                    val (server, client) = pairs[i]
                    assertTrue(server.link.send("forward $i"))
                    assertTrue(client.link.send("reverse $i"))
                    assertEquals("forward $i", client.received())
                    assertEquals("reverse $i", server.received())
                }
                a.close()
                b.closed()
                a.closed()
                assertEquals(5 - n, phones.sumOf { it.activeKeys.get() })
            }
        } finally {
            pairs.forEach { (a, b) -> a.close(); b.close() }
        }
    }

    @Test fun cancelledInvitationAndPreAuthenticationStallAreCleanedUp() {
        val platform = PhoneTestPlatform()
        Peer(platform).use { server ->
            server.link.listen()
            val code = server.invitation()
            val port = code.split(':')[2].toInt()
            Socket(Proxy.NO_PROXY).use { stalled ->
                stalled.connect(InetSocketAddress(platform.resolve(platform.address()), port), 2000)
                server.close()
                server.close()
                assertEquals("closed", server.closed())
                assertEquals(0, server.openCount.get())
                assertEquals(0, platform.activeKeys.get())
            }
            Peer(platform).use { later ->
                later.link.connect(code)
                later.closed()
                assertEquals(0, later.openCount.get())
            }
        }
    }

    @Test fun invalidLengthAndMalformedTextCannotReachApplication() {
        for (bad in listOf(-1, 20001, Int.MAX_VALUE, 1)) {
            withRawClient { server, out ->
                out.writeInt(bad)
                if (bad == 1) out.writeByte(0xff)
                out.flush()
                server.closed()
                assertTrue(server.texts.isEmpty())
            }
        }
    }

    @Test fun heartbeatIsInvisibleAndSilentPeerTimesOut() {
        withRawClient { server, out ->
            out.writeInt(0)
            out.flush()
            server.closed()
            assertTrue(server.texts.isEmpty())
        }
    }

    private fun withRawClient(test: (Peer, DataOutputStream) -> Unit) {
        val platform = PhoneTestPlatform()
        val key = platform.identity()
        val fixture = object : PhoneListener.Platform by platform {
            override fun identity() = key
        }
        val store = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("fixture", key.certificate)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        val context = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
        Peer(fixture).use { server ->
            server.link.listen()
            val parts = server.invitation().split(':')
            val port = parts[2].toInt()
            Socket(Proxy.NO_PROXY).use { raw ->
                raw.connect(InetSocketAddress(platform.resolve(platform.address()), port), 2000)
                val secure = context.socketFactory.createSocket(raw, "127.0.0.1", port, true) as SSLSocket
                secure.soTimeout = 5000
                secure.startHandshake()
                val out = DataOutputStream(secure.outputStream)
                out.writeInt(32)
                out.write(parts[4].toByteArray(Charsets.US_ASCII))
                out.flush()
                val reply = DataInputStream(secure.inputStream)
                assertEquals(2, reply.readInt())
                assertEquals("ok", ByteArray(2).also(reply::readFully).decodeToString())
                server.connected()
                test(server, out)
            }
        }
    }
}

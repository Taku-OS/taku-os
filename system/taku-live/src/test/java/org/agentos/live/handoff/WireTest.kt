package org.agentos.live.handoff

import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class WireTest {
    @Test fun addressAndIdentity() {
        val pin = "A".repeat(43)
        val secret = "b".repeat(32)
        fun parse(address: String) = Wire.parse("taku1:$address:49153:$pin:$secret")
        assertTrue(listOf("10.0.2.2", "192.168.0.2", "172.16.2.1", "172.31.3.4").all { parse(it) != null })
        for (address in listOf("", "localhost", "10.0.2.2/hi", "10.0.1.2222", "::1", "127.0.0.1",
            "192.168.0.001", "8.8.8.8", "172.32.0.1", "169.254.169.254", "user@10.1.2.3")) {
            assertNull(parse(address))
        }
        assertNull(Wire.parse("taku1:10.1.1.2:22:$pin:$secret"))
        assertNull(Wire.parse("taku1:10.1.1.2:4444:$pin:short"))
        assertFalse(parse("10.1.1.2").toString().contains(secret))
    }
}

// SPDX-License-Identifier: Apache-2.0
package android.net

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream

class LocalSocketAddress(val name: String)
class Credentials(val uid: Int)
class LocalSocket : Closeable {
    companion object {
        var uid = 1000
        var frames = ""
        var latest: LocalSocket? = null
    }
    val peerCredentials = Credentials(uid)
    val outputStream = ByteArrayOutputStream()
    val inputStream: InputStream = frames.byteInputStream()
    var soTimeout = 0
    fun connect(address: LocalSocketAddress) {
        check(address.name == "taku-audio-config")
        latest = this
    }
    override fun close() {}
}

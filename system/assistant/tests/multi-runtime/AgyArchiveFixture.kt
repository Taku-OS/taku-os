package org.agentos.lab

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import org.taku.acphost.hex

/** Deterministic tar fixture shared by the host and Android update tests. */
internal object AgyArchiveFixture {
    private val elf = ByteArray(64).apply {
        byteArrayOf(127, 69, 76, 70, 2, 1, 1).copyInto(this)
        byteArrayOf(3, 0, -73, 0).copyInto(this, 16)
    }
    private fun ByteArray.sha() = MessageDigest.getInstance("SHA-256").digest(this).hex()

    val executableHash get() = elf.sha()
    val executableSize get() = elf.size

    fun archive(member: String = "antigravity", type: String = "0", extra: Boolean = false): ByteArray {
        val header = ByteArray(512)
        fun field(offset: Int, value: String) = value.toByteArray().copyInto(header, offset)
        field(0, member)
        field(124, elf.size.toString(8))
        field(156, type)
        field(257, "ustar")
        header.fill(32, 148, 156)
        field(148, header.sumOf { it.toInt() }.toString(8).padStart(6, '0') + "\u0000 ")
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use {
            it.write(header)
            it.write(elf.copyOf(512))
            if (extra) it.write(header)
            it.write(ByteArray(1024))
        }
        return output.toByteArray()
    }
}

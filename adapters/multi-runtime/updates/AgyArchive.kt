package org.taku.acphost

import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException

/**
 * The Google Android archive contains one regular file. Copy its bytes to
 * our own fixed destination. Never pass archive paths or permissions to tar.
 * The caller verifies the compressed bytes first. The ROM or the signed
 * catalog independently pins the hash of the ELF the launcher will open.
 */
internal fun extractAgy(
    archive: File,
    destination: File,
    expectedHash: String,
    expectedSize: Long? = null,
    checkCancelled: () -> Unit = {},
) {
    fun valid(test: Boolean) {
        if (!test) updateError("INTEGRITY_FAILED")
    }
    val parent = requireNotNull(destination.parentFile)
    val temporary = File.createTempFile(".agy-", ".tmp", parent)
    try {
        archive.inputStream().buffered().use { source ->
            DataInputStream(GZIPInputStream(source, 65536)).use { input ->
                val header = ByteArray(512)
                input.readFully(header)
                fun field(offset: Int, size: Int) = String(header, offset, size, Charsets.ISO_8859_1)
                    .trimEnd('\u0000', ' ')
                valid(field(0, 100) == "antigravity" && field(156, 1) == "0" &&
                    field(157, 100).isEmpty() && field(257, 6) == "ustar" && field(345, 155).isEmpty())
                val check = field(148, 8).toIntOrNull(8)
                header.fill(32, 148, 156)
                valid(check == header.sumOf { it.toInt() and 255 })
                val size = field(124, 12).toLongOrNull(8) ?: updateError("INTEGRITY_FAILED")
                valid(size in 64..1073741824L && (expectedSize == null || size == expectedSize))
                if (parent.usableSpace < size) updateError("STORAGE_ERROR")
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(128 * 1024)
                FileOutputStream(temporary).use { out ->
                    var left = size
                    while (left > 0) {
                        checkCancelled()
                        val count = minOf(left, buffer.size.toLong()).toInt()
                        input.readFully(buffer, 0, count)
                        if (left == size) {
                            // ELF64 little-endian PIE, EM_AARCH64.
                            valid(buffer.copyOfRange(0, 7).contentEquals(byteArrayOf(127, 69, 76, 70, 2, 1, 1)) &&
                                buffer.copyOfRange(16, 20).contentEquals(byteArrayOf(3, 0, -73, 0)))
                        }
                        digest.update(buffer, 0, count)
                        out.write(buffer, 0, count)
                        left -= count
                    }
                    out.fd.sync()
                }
                valid(digest.digest().hex() == expectedHash)
                // Only member padding, the end marker and bounded zero padding may follow.
                var padding = 0
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    padding += n
                    valid(padding <= 1048576 && (0 until n).all { buffer[it] == 0.toByte() })
                }
                valid(padding >= 1024 && (size + padding) % 512 == 0L)
            }
        }
        checkCancelled()
        if (!temporary.setReadOnly()) updateError("STORAGE_ERROR")
        Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING)
    } catch (_: ZipException) {
        updateError("INTEGRITY_FAILED")
    } catch (_: java.io.EOFException) {
        updateError("INTEGRITY_FAILED")
    } catch (failure: IOException) {
        if (failure.message == "CANCELLED" || failure.message?.startsWith("RUNTIME_") == true) throw failure
        updateError("STORAGE_ERROR")
    } finally {
        temporary.delete()
    }
}

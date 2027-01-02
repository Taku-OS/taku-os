package org.taku.acphost

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Shared by first installs and Google archive updates. Partial files are
 * reusable only with a matching Range. The finished object always needs a
 * full digest check, including bytes read before a restart.
 */
internal fun transferPinned(
    asset: RuntimeFile,
    part: File,
    destination: File,
    transport: Transport,
    allowance: Long,
    digest: (File) -> String = { it.sha256() },
    onIgnoredRange: () -> Unit = {},
    checkpoint: () -> Unit = {},
    progress: (received: Long, available: Long) -> Unit,
): Long {
    fun removePart() {
        if (Files.exists(part.toPath(), LinkOption.NOFOLLOW_LINKS) && !part.delete()) updateError("STORAGE_ERROR")
    }
    fun invalid(): Nothing {
        removePart()
        updateError("INTEGRITY_FAILED")
    }
    if (Files.exists(part.toPath(), LinkOption.NOFOLLOW_LINKS) &&
        !Files.isRegularFile(part.toPath(), LinkOption.NOFOLLOW_LINKS)) updateError("STORAGE_ERROR")
    if (part.length() > asset.size) removePart()
    var received = 0L
    val offset = part.length()
    if (offset < asset.size) {
        if (asset.size - offset > allowance) updateError("COST_CHANGED")
        transport.get(asset.url, offset).use { response ->
            val append = when (response.code) {
                200 -> {
                    if (offset > 0) {
                        onIgnoredRange()
                        if (asset.size > allowance) updateError("COST_CHANGED")
                    }
                    false
                }
                206 -> {
                    if (offset == 0L ||
                        response.header("Content-Range") != "bytes $offset-${asset.size - 1}/${asset.size}") invalid()
                    true
                }
                else -> updateError("DOWNLOAD_FAILED")
            }
            var left = asset.size - if (append) offset else 0L
            if (response.header("Content-Length")?.toLongOrNull() != left) invalid()
            if (part.parentFile!!.usableSpace < left) updateError("STORAGE_ERROR")
            FileOutputStream(part, append).use { out ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    checkpoint()
                    val count = response.body.read(buffer)
                    if (count < 0) break
                    if (count > left) invalid()
                    received += count
                    left -= count
                    progress(received, asset.size - left)
                    out.write(buffer, 0, count)
                }
                if (left != 0L) updateError("DOWNLOAD_FAILED")
                out.fd.sync()
            }
        }
    }
    if (digest(part) != asset.digest) invalid()
    if (!part.setReadOnly() || !part.renameTo(destination)) updateError("STORAGE_ERROR")
    return received
}

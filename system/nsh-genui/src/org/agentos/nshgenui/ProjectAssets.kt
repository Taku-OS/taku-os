package org.agentos.nshgenui

import java.io.File
import java.io.InputStream

/**
 * The assets of a project in its compile workspace, which has [files] files already. However an asset
 * arrives, in the request or as a file beside it, the same checks and limits hold.
 */
internal class ProjectAssets(private val workRoot: File, private var files: Int) {
    private var bytes = 0L
    val paths = mutableListOf<String>()

    fun write(path: String, content: ByteArray) {
        val relative = CompilerQuotas.sanitizeRelativePath(path)
        CompilerQuotas.validateAssetFile(relative, content.size)
        if (++files > CompilerQuotas.MAX_FILES) {
            throw CompilerQuotaException("PROJECT_TOO_LARGE", "Exceeds ${CompilerQuotas.MAX_FILES} files")
        }
        bytes += content.size
        if (bytes > CompilerQuotas.MAX_ASSET_BYTES) {
            throw CompilerQuotaException("ASSET_TOO_LARGE", "Total assets exceed ${CompilerQuotas.MAX_ASSET_BYTES} bytes")
        }
        val target = File(workRoot, relative)
        if (target.exists()) throw CompilerQuotaException("INVALID_PROJECT", "Asset $relative is given twice")
        target.parentFile?.mkdirs()
        target.writeBytes(content)
        paths.add(relative)
    }

    /** Reads no more of [content] than it takes to see that it is too large. */
    fun write(path: String, content: InputStream) = write(path, content.readNBytes(CompilerQuotas.MAX_SINGLE_ASSET_BYTES + 1))
}

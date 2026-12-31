package org.agentos.nshgenui

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal data class CompilerQuotaException(
    val code: String,
    override val message: String,
) : RuntimeException(message)

internal object CompilerQuotas {
    const val MAX_FILES = 64
    const val MAX_SOURCE_BYTES = 512 * 1024
    const val MAX_ASSET_BYTES = 8 * 1024 * 1024
    const val MAX_SINGLE_ASSET_BYTES = 2 * 1024 * 1024
    const val MAX_OUTPUT_BYTES = 2 * 1024 * 1024
    const val MAX_QUEUE_DEPTH = 8
    const val COMPILE_TIMEOUT_MS = 30_000L
    const val MIN_PRUNE_AGE_MS = 3_600_000L

    /** Where a compile workspace has the library; no path of a project can name it. */
    const val TAKU_UI_DIRECTORY = ".taku-deps/taku-ui"

    private val ALLOWED_SOURCE_EXT = setOf(
        ".ts", ".tsx", ".js", ".jsx", ".json", ".css", ".yml", ".yaml",
    )
    private val ALLOWED_ASSET_EXT = setOf(
        ".png", ".jpg", ".jpeg", ".webp", ".gif", ".svg",
        ".ttf", ".otf", ".woff", ".woff2",
    )
    private val FORBIDDEN_FILE_NAMES = setOf(
        "package.json", "package-lock.json", "pnpm-lock.yaml", "yarn.lock",
        "build.sh", "makefile", "cargo.toml", "cargo.lock",
    )
    private val REMOTE_IMPORT_RE = Regex(
        """(?m)(?:from\s+["']https?://|import\s*\(\s*["']https?://|import\s+["']https?://)""",
    )

    fun limitsJson(): JSONObject = JSONObject()
        .put("maxFiles", MAX_FILES)
        .put("maxSourceBytes", MAX_SOURCE_BYTES)
        .put("maxAssetBytes", MAX_ASSET_BYTES)
        .put("maxSingleAssetBytes", MAX_SINGLE_ASSET_BYTES)
        .put("maxOutputBytes", MAX_OUTPUT_BYTES)
        .put("maxQueueDepth", MAX_QUEUE_DEPTH)
        .put("compileTimeoutMs", COMPILE_TIMEOUT_MS)

    /** Validates and normalizes a project-relative POSIX path, rejecting traversal or escapes. */
    fun sanitizeRelativePath(raw: String): String {
        val trimmed = raw.trim().replace('\\', '/')
        if (trimmed.isEmpty() || trimmed.startsWith("/") || trimmed.contains('\u0000')) {
            throw CompilerQuotaException("INVALID_PROJECT", "Invalid project path: $raw")
        }
        val segments = trimmed.split('/')
        for (seg in segments) {
            if (seg.isEmpty() || seg == "." || seg == ".." || seg.startsWith(".taku")) {
                throw CompilerQuotaException("INVALID_PROJECT", "Disallowed path segment in: $raw")
            }
        }
        val normalized = segments.joinToString("/")
        if (normalized.lowercase(Locale.ROOT) in FORBIDDEN_FILE_NAMES) {
            throw CompilerQuotaException("INVALID_PROJECT", "Disallowed build script or manifest file: $normalized")
        }
        return normalized
    }

    /**
     * The path of an asset the bundler ships, under which the bundle asks for it: a project's own, or one
     * of the library's, which is the only name below [TAKU_UI_DIRECTORY] that leaves the workspace.
     */
    fun sanitizeBundledAssetPath(raw: String): String {
        val library = "$TAKU_UI_DIRECTORY/"
        val path = if (raw.startsWith(library)) library + sanitizeRelativePath(raw.removePrefix(library)) else sanitizeRelativePath(raw)
        requireAssetExtension(path)
        return path
    }

    fun validateSourceFile(relPath: String, content: String) {
        val ext = extension(relPath)
        if (ext !in ALLOWED_SOURCE_EXT) {
            throw CompilerQuotaException("INVALID_PROJECT", "Unsupported source file extension: $relPath")
        }
        if (ext != ".json" && REMOTE_IMPORT_RE.containsMatchIn(content)) {
            throw CompilerQuotaException("REMOTE_IMPORT_FORBIDDEN", "Remote URL imports are forbidden in $relPath")
        }
    }

    /**
     * Guard against the most common LLM authoring mistake in NSH v0.10.1:
     * writing `export default function App()` without calling `mount(App)`, which compiles
     * silently to a blank view.
     */
    fun validateEntryMount(entryPath: String, content: String) {
        if (!ENTRY_MOUNT_RE.containsMatchIn(content)) {
            throw CompilerQuotaException(
                "COMPILE_FAILED",
                "$entryPath must call mount(App) from \"nsh\" (export default alone renders a blank screen). " +
                    "Also read/write NSH signals with s() and s.set(next), not s.value.",
            )
        }
    }

    private val ENTRY_MOUNT_RE = Regex("""\bmount\s*\(""")

    fun validateAssetFile(relPath: String, byteCount: Int) {
        requireAssetExtension(relPath)
        if (byteCount <= 0 || byteCount > MAX_SINGLE_ASSET_BYTES) {
            throw CompilerQuotaException("ASSET_TOO_LARGE", "Asset $relPath exceeds ${MAX_SINGLE_ASSET_BYTES} bytes")
        }
    }

    private fun requireAssetExtension(relPath: String) {
        if (extension(relPath) !in ALLOWED_ASSET_EXT) {
            throw CompilerQuotaException("INVALID_ASSET", "Unsupported asset file extension: $relPath")
        }
    }

    /** With its dot and in lower case; empty for a name without one. */
    private fun extension(relPath: String): String {
        val name = relPath.substringAfterLast('/').lowercase(Locale.ROOT)
        val dot = name.lastIndexOf('.')
        return if (dot >= 0) name.substring(dot) else ""
    }

    /**
     * Builds the Taku-controlled `nsh.json` for compilation: preserves safe project theme/locales/entry
     * while stripping unauthorized capabilities, URL schemes, links, native rust extensions, and scripts,
     * and injects the fixed on-device `taku-ui` in [takuUiDir]: its alias, and its theme for a project
     * that has none.
     */
    fun buildControlledNshConfig(
        rawProjectNshJson: String?,
        projectId: String,
        entryPath: String,
        takuUiDir: String,
    ): JSONObject {
        val parsed = if (!rawProjectNshJson.isNullOrBlank()) {
            try {
                JSONObject(rawProjectNshJson)
            } catch (e: Exception) {
                throw CompilerQuotaException("INVALID_PROJECT", "Malformed nsh.json: ${e.message}")
            }
        } else {
            JSONObject()
        }

        val out = JSONObject()
        out.put("id", projectId)
        out.put("name", parsed.optString("name").ifBlank { "Taku GenUI" })
        out.put("version", parsed.optString("version").ifBlank { "1.0.0" })
        out.put("entry", entryPath)

        // Preserve optional theme and locales configuration if valid.
        out.put("theme", parsed.opt("theme") ?: "$takuUiDir/tokens.json")
        parsed.opt("locales")?.let { out.put("locales", it) }

        // Explicitly bind fixed on-device dependencies (`taku-ui`) via resolve.alias.
        val alias = JSONObject()
        alias.put("taku-ui", "$takuUiDir/index.tsx")
        out.put("resolve", JSONObject().put("alias", alias))

        // Grant only Taku's structured host bridge (`taku.*`); deny network, fs, shell, and external URLs.
        out.put("capabilities", JSONObject().put("host", JSONArray().put("taku.*")))
        return out
    }

    fun sanitizeGrantedCapabilities(requested: JSONObject?): String {
        // Default deny-all for network/filesystem/shell/sensitive OS APIs.
        // Always allow Taku's host channel (`taku.*`) and only safe UI-local capabilities when explicitly authorized.
        val safe = JSONObject().put("host", JSONArray().put("taku.*"))
        if (requested != null) {
            val allowedFlags = setOf("clipboard", "haptics")
            for (key in allowedFlags) {
                if (requested.optBoolean(key, false)) safe.put(key, true)
            }
        }
        return safe.toString()
    }

    fun approvedModulesList(): JSONArray = JSONArray(
        listOf(
            "nsh",
            "nsh/base",
            "nsh/base/plot",
            "nsh/i18n",
            "nsh/mobile",
            "taku-ui",
        ),
    )
}

package org.agentos.nshgenui

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Resolves and lazily compiles built-in NSH TSX feed templates shipped in APK assets
 * (`assets/builtin-templates/<dir>/App.tsx`) so system Feed producers (Memory, Dining, Sample Feed)
 * mount genuine native NSH views without a separate network or host build step.
 */
internal object BuiltinTemplates {
    private const val DINING_TEMPLATE = "taku-dining-reservation-v1"
    private val SAMPLE_KEY_RE = Regex("^taku-sample-[a-z0-9-]+-v1$")

    fun templateAssetDir(artifactKey: String): String? = when {
        artifactKey == "taku-memory-evening-v1" -> "builtin-templates/memory-evening"
        artifactKey == "taku-memory-message-v1" -> "builtin-templates/memory-message"
        artifactKey == DINING_TEMPLATE -> "builtin-templates/dining-reservation"
        SAMPLE_KEY_RE.matches(artifactKey) -> "builtin-templates/feed-sample-card"
        else -> null
    }

    fun projectIdFor(artifactKey: String): String = when {
        artifactKey == "taku-memory-evening-v1" -> "taku.memory.evening"
        artifactKey == "taku-memory-message-v1" -> "taku.memory.message"
        artifactKey == DINING_TEMPLATE -> "taku.dining.reservation"
        SAMPLE_KEY_RE.matches(artifactKey) ->
            "taku.sample." + artifactKey.removePrefix("taku-sample-").removeSuffix("-v1")
        else -> "taku.builtin.$artifactKey"
    }

    fun loadTemplateFiles(ctx: Context, artifactKey: String): JSONObject? {
        val dir = templateAssetDir(artifactKey) ?: return null
        val appSource = runCatching {
            ctx.assets.open("$dir/App.tsx").use { it.readBytes().toString(StandardCharsets.UTF_8) }
        }.getOrNull() ?: return null
        return JSONObject().put("App.tsx", appSource)
    }

    /**
     * Returns the committed artifact directory for [artifactKey], auto-compiling it through the
     * isolated `:compiler` worker if it is a known built-in template not yet cached on disk.
     */
    fun ensureArtifactDir(ctx: Context, artifactKey: String): File? {
        if (artifactKey.isBlank()) return null
        val artifactDir = File(File(ctx.filesDir, CompilerProvider.ARTIFACTS_DIR), artifactKey)
        if (File(artifactDir, "bundle.js").isFile) return artifactDir
        if (templateAssetDir(artifactKey) == null) return null

        val callResult = runCatching {
            ctx.contentResolver.call(
                Uri.parse("content://org.agentos.nshgenui.compiler"),
                "ensureBuiltin",
                JSONObject().put("artifactKey", artifactKey).toString(),
                null,
            )
        }.getOrNull()?.getString("result") ?: return null
        val parsed = runCatching { JSONObject(callResult) }.getOrNull() ?: return null
        if (!parsed.optBoolean("ok", false)) return null
        return if (File(artifactDir, "bundle.js").isFile) artifactDir else null
    }
}

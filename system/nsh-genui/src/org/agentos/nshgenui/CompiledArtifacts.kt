package org.agentos.nshgenui

import org.agentos.genui.GenUiToolchain
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets

/** The compiled projects under the app's files directory, one directory for each artifact key. */
internal object CompiledArtifacts {
    private const val DIRECTORY = "genui-artifacts"
    /** How the key of a submitted project starts (GenUiCoordinator.computeArtifactKey). */
    private const val SUBMITTED = "art-"
    private val lock = Any()

    fun root(filesDir: File) = File(filesDir, DIRECTORY)

    /**
     * The manifest of [artifactKey], or null when it is not compiled. One compiled with another NSH or
     * taku-ui counts as not compiled: the keys of published cards outlive an update of this app, and the
     * bundle under them has the old library inside.
     */
    fun manifest(filesDir: File, artifactKey: String): JSONObject? {
        val directory = File(root(filesDir), artifactKey)
        val file = File(directory, "manifest.json")
        if (!file.isFile || !File(directory, "bundle.js").isFile) return null
        val manifest = runCatching { JSONObject(file.readText(StandardCharsets.UTF_8)) }.getOrNull() ?: return null
        return manifest.takeIf(GenUiToolchain::compiled)
    }

    /**
     * Whether [artifactKey] is compiled, but with another NSH or taku-ui, and will be compiled again.
     * Only a submitted project is: Taku Assistant keeps its source. A card from before that names a
     * template this app no longer has, and must not wait for it.
     */
    fun outdated(filesDir: File, artifactKey: String): Boolean =
        artifactKey.startsWith(SUBMITTED) && File(root(filesDir), "$artifactKey/bundle.js").isFile && manifest(filesDir, artifactKey) == null

    /**
     * [reply] as the compiler gives it out: with the versions that decided it, so a caller of another
     * version can tell. When these versions cannot compile the source, no bundle is coming back under
     * [artifactKey], and an earlier one must not keep the views that show it waiting.
     */
    fun answered(filesDir: File, artifactKey: String, reply: JSONObject): JSONObject {
        val refused = !reply.optBoolean("ok", false) && !GenUiToolchain.mayPass(reply.optString("code"))
        if (refused && outdated(filesDir, artifactKey)) File(root(filesDir), artifactKey).deleteRecursively()
        return GenUiToolchain.stamp(reply)
    }

    /**
     * [manifest] for a build that is about to name [artifactKey] again. It counts as new from now on, so
     * [prune], whose caller may not know of that build yet, leaves it alone.
     */
    fun claim(filesDir: File, artifactKey: String): JSONObject? = synchronized(lock) {
        manifest(filesDir, artifactKey)?.also { File(root(filesDir), artifactKey).setLastModified(System.currentTimeMillis()) }
    }

    /**
     * Deletes what is neither in [keep] nor changed since [before], with the staging directories that a
     * stopped compiler left behind. Returns how many went.
     */
    fun prune(filesDir: File, keep: Set<String>, before: Long): Int =
        root(filesDir).listFiles().orEmpty().count { directory ->
            synchronized(lock) { directory.name !in keep && directory.lastModified() < before && directory.deleteRecursively() }
        }

    /** The directory of [artifactKey] when it is compiled and current. */
    fun directory(filesDir: File, artifactKey: String): File? =
        manifest(filesDir, artifactKey)?.let { File(root(filesDir), artifactKey) }
}

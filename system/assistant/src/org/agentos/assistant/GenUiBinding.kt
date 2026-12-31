package org.agentos.assistant

import org.json.JSONArray
import org.json.JSONObject

/**
 * What one presentation shows, and what it goes back to. A compiled project is only a candidate until
 * a surface reports its first frame: a script can compile and still end, or never draw. The last
 * version that drew stays in `stable` until then, whole, since its data may not suit another project.
 */
internal object GenUiBinding {
    private const val CONFIRMED = "confirmed"
    private const val STABLE = "stable"

    /** The publication the project drew as. New data can end a script that drew with the old. */
    private const val DRAWN_AS = "drawnPublication"
    /** The latest publication known of this presentation. It outlasts the version that was shown as it. */
    private const val NEWEST = "newestPublication"
    private const val SETTLED = "settled"
    private const val MAX_SETTLED = 16

    /** What a version is: the project, the build it came from, what it was designed for, and what it is shown with and in. */
    private val VERSION = arrayOf(
        "projectId", "projectRevision", "artifactKey", "buildId", "reused", "derivedFrom", "params", "fallbackText", "layout", "pin", "design", "publication",
    )
    private val PROJECT = arrayOf("projectId", "projectRevision", "artifactKey")
    private val REFERENCE = arrayOf(*PROJECT, "buildId")
    /** What belongs to the presentation, whichever version it shows. */
    private val LASTING = arrayOf(NEWEST, SETTLED)
    private val PUBLICATION_NAME = Regex("^(.+:i?)([0-9]{1,18})$")

    /** Whether there is a project at all: a first one that was refused leaves only the text. */
    fun shows(binding: JSONObject) = binding.optString("artifactKey").isNotEmpty()

    /** Bindings stored before candidates were told apart were shown as they are. */
    fun confirmed(binding: JSONObject) = shows(binding) && binding.optBoolean(CONFIRMED, true)

    fun stable(binding: JSONObject): JSONObject? = binding.optJSONObject(STABLE)

    /** Whether [project] is the very build bound here. One that does not say which build it is never is. */
    fun names(binding: JSONObject, project: JSONObject) = shows(binding) && project.optString("buildId").isNotEmpty() && same(REFERENCE, binding, project)

    /** Whether [project] was shown as the publication bound here, where publications are told apart. */
    fun published(binding: JSONObject, project: JSONObject) = binding.optString("publication").ifEmpty { null }?.equals(project.optString("publication")) ?: true

    /** Whether the project drew as the publication bound here. Without publications a first frame counts for good. */
    fun drew(binding: JSONObject): Boolean {
        val publication = binding.optString("publication")
        return confirmed(binding) && (publication.isEmpty() || binding.optString(DRAWN_AS) == publication)
    }

    /** The latest publication known of this presentation; empty when none is. */
    fun newest(binding: JSONObject): String = binding.optString(NEWEST).ifEmpty { binding.optString("publication") }

    /** Whether something was published here after [publication], so that a receipt for it comes too late. */
    fun overtaken(binding: JSONObject, publication: String) = precedes(publication, newest(binding))

    /** Home counts publications up within one series; two of different series are not ordered. */
    private fun precedes(one: String, other: String): Boolean {
        val (series, number) = PUBLICATION_NAME.matchEntire(one)?.destructured ?: return false
        val (otherSeries, otherNumber) = PUBLICATION_NAME.matchEntire(other)?.destructured ?: return false
        return series == otherSeries && number.toLong() < otherNumber.toLong()
    }

    /** Home shows [binding] as [publication]. */
    fun publish(binding: JSONObject, publication: String) {
        binding.put("publication", publication)
        notePublication(binding, publication)
    }

    /** Home published something here as [publication], which need not be what is bound by now. */
    fun notePublication(binding: JSONObject, publication: String) {
        if (!overtaken(binding, publication)) binding.put(NEWEST, publication)
    }

    private fun same(fields: Array<String>, one: JSONObject, other: JSONObject) = fields.all { one.opt(it)?.toString() == other.opt(it)?.toString() }

    /** The project as a surface mounts it. */
    fun reference(binding: JSONObject) = JSONObject().also { out ->
        for (field in REFERENCE) out.put(field, binding.opt(field))
        out.put("design", binding.optString("design"))
        out.put("params", binding.optJSONObject("params") ?: JSONObject())
        out.put("fallbackText", binding.optString("fallbackText"))
    }

    /** [candidate] in place of [previous]. The project that is already shown needs no other first frame. */
    fun next(previous: JSONObject?, candidate: JSONObject): JSONObject {
        val next = version(candidate)
        if (previous == null) return next.put(CONFIRMED, false)
        val same = shows(previous) && same(PROJECT, previous, candidate) && confirmed(previous)
        val stable = if (confirmed(previous) && !same) version(previous) else stable(previous)
        for (field in LASTING) if (previous.has(field)) next.put(field, previous.get(field))
        return next.put(CONFIRMED, same).apply { if (stable != null && !same) put(STABLE, stable) }
    }

    /** [previous] again, whole, in place of [candidate], which was never shown. */
    fun restore(previous: JSONObject, candidate: JSONObject) = JSONObject(previous.toString()).also { restored ->
        for (field in LASTING) if (candidate.has(field)) restored.put(field, candidate.get(field))
    }

    fun confirm(binding: JSONObject) {
        binding.put(CONFIRMED, true).put(DRAWN_AS, binding.optString("publication"))
        binding.remove(STABLE)
        binding.remove("refused")
    }

    /**
     * [binding] without its candidate, which ended with [failure] before it drew. A Feed card's data comes
     * with the card and not with the version, so there only a version of the same design can take over.
     */
    fun refuse(binding: JSONObject, failure: JSONObject): JSONObject {
        val refused = JSONObject(failure.toString())
        for (field in REFERENCE) refused.put(field, binding.opt(field))
        val restored = JSONObject()
        for (field in arrayOf("presentationRef", "ownerKey", "dataRevision", *LASTING)) if (binding.has(field)) restored.put(field, binding.get(field))
        val stable = stable(binding)?.takeIf { version ->
            !binding.optString("presentationRef").startsWith("feed:") ||
                binding.optString("design").isNotEmpty() && binding.optString("design") == version.optString("design")
        }
        if (stable == null) restored.put("fallbackText", binding.optString("fallbackText"))
        else for (field in VERSION) if (stable.has(field)) restored.put(field, stable.get(field))
        // The version that takes over is shown as the publication that was refused.
        if (stable != null && binding.has("publication")) restored.put("publication", binding.get("publication"))
        return restored.put(CONFIRMED, stable != null).put("refused", refused)
    }

    /** Whether [receiptId] was applied here before: a surface repeats a receipt until it knows it arrived. */
    fun settled(binding: JSONObject, receiptId: String) = binding.optJSONArray(SETTLED)?.let { ids -> (0 until ids.length()).any { ids.getString(it) == receiptId } } == true

    fun remember(binding: JSONObject, receiptId: String) {
        val ids = binding.optJSONArray(SETTLED) ?: JSONArray().also { binding.put(SETTLED, it) }
        ids.put(receiptId)
        while (ids.length() > MAX_SETTLED) ids.remove(0)
    }

    private fun version(from: JSONObject) = JSONObject().also { out ->
        for (field in VERSION) if (from.has(field)) out.put(field, from.get(field))
    }
}

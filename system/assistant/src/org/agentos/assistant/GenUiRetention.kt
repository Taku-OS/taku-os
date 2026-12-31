package org.agentos.assistant

import org.json.JSONArray
import org.json.JSONObject

/** What something still shows, returns to, builds or may adopt: [projects] by `projectId@revision`, and compiled [bundles] by key. */
internal class GenUiReferences {
    val projects = HashSet<String>()
    val bundles = HashSet<String>()

    /** [record] names a project the way bindings, builds, cards and views do. */
    fun add(record: JSONObject) {
        if (record.optString("projectId").isNotEmpty()) projects += "${record.getString("projectId")}@${record.optLong("projectRevision")}"
        record.optString("artifactKey").takeIf { it.isNotEmpty() }?.let(bundles::add)
    }
}

/**
 * Which of the coordinator's records may go. A project keeps its source while something names that
 * project, a bundle stays while anything names its key, and either is kept [RETENTION_MS] after its last use
 * and [RETIREMENT_MS] after it was first found unused.
 */
internal object GenUiRetention {
    const val RETENTION_MS = 7 * 86_400_000L
    /** How long a project found unused is still there for a card that was published just then, or by whoever just asked for it. */
    const val RETIREMENT_MS = 86_400_000L
    /** A bundle this young may belong to a build that is not recorded yet, and a build this young to a card still to come. */
    const val BUNDLE_GRACE_MS = 86_400_000L
    /** Projects kept only because another conversation may find and reuse them, newest first. */
    const val MAX_REUSABLE = 64
    /** Among the builds: by request, which of them it made. */
    const val REQUESTS = "_requests"
    private const val LAST_USED_AT = "lastUsedAt"
    /** In a stored project: when it was found unused. Absent while it is needed. */
    private const val RETIRING_AT = "retiringAt"
    val UNDER_WAY = setOf("queued", "compiling")

    /**
     * What the Home Feed holds, visible or not: the IDs of its cards and the projects they name, as of
     * [eventCursor]. Every later publication moves that on.
     */
    class HomeCards(val ids: Set<String>, val projects: List<JSONObject>, val eventCursor: String) {
        companion object {
            fun parse(json: JSONObject) = HomeCards(
                json.getJSONArray("cardIds").let { ids -> (0 until ids.length()).mapTo(HashSet()) { ids.getString(it) } },
                json.getJSONArray("projects").objects(),
                json.getString("eventCursor"),
            )
        }
    }

    fun JSONArray.objects(): List<JSONObject> = (0 until length()).map(::getJSONObject)

    /** A Feed card's binding goes with the card; every other presentation can be opened again. */
    fun dropBindings(bindings: JSONObject, home: HomeCards, now: Long): Boolean = drop(bindings) { ref, binding ->
        ref.startsWith("feed:") && ref.removePrefix("feed:") !in home.ids && old(binding.optLong("updatedAt"), now)
    }

    /**
     * Marks the projects nothing needs, and drops those that were marked [RETIREMENT_MS] ago and are still
     * not needed. Home publishes in a process of its own, so a card can name a project right after Home was
     * asked; the next round sees that card and takes the mark away. True when a record changed.
     */
    fun retireProjects(projects: JSONObject, live: GenUiReferences, now: Long): Boolean {
        val stored = projects.keys().asSequence().mapNotNull { key -> projects.optJSONObject(key)?.let { key to it } }.toList()
        val reusable = stored.filter { (_, project) -> project.optBoolean("reusable") && project.optBoolean("mountVerified") }
            .sortedByDescending { (_, project) -> usedAt(project) }.take(MAX_REUSABLE).mapTo(HashSet()) { it.first }
        var changed = false
        for ((key, project) in stored) {
            when {
                key in live.projects || key in reusable || !old(usedAt(project), now) -> if (!revive(project)) continue
                !project.has(RETIRING_AT) -> project.put(RETIRING_AT, now)
                project.getLong(RETIRING_AT) <= now - RETIREMENT_MS -> projects.remove(key)
                else -> continue
            }
            changed = true
        }
        return changed
    }

    /** The pictures the stored projects are compiled with; each goes with the last project that has it. */
    fun images(projects: JSONObject): Set<String> = projects.keys().asSequence().mapNotNull(projects::optJSONObject)
        .flatMapTo(HashSet()) { GenUiImages.digests(it.optJSONObject("assets")) }

    /** Takes back that [project] was found unused; it has to be found so anew. False when it was not. */
    fun revive(project: JSONObject): Boolean = project.remove(RETIRING_AT) != null

    fun use(project: JSONObject, now: Long) {
        project.put(LAST_USED_AT, now)
        revive(project)
    }

    /** Builds and receipts are history: they are only read back shortly after they were made. */
    fun dropHistory(builds: JSONObject, receipts: JSONObject, now: Long): Boolean {
        val dropped = drop(builds) { id, build -> id != REQUESTS && build.optString("state") !in UNDER_WAY && !GenUiPublications.unsettled(build) && old(build.optLong("updatedAt"), now) }
        val forgotten = builds.optJSONObject(REQUESTS)?.let { requests ->
            drop(requests) { _, request -> if (request.has("buildId")) !builds.has(request.getString("buildId")) else old(request.optLong("cancelledAt"), now) }
        } == true
        return drop(receipts) { _, receipt -> !GenUiReceipts.underWay(receipt) && old(receipt.optLong("createdAt"), now) } || dropped || forgotten
    }

    /** What the bindings show and return to, also when a build on its way is not taken, and what was built within [BUNDLE_GRACE_MS]. */
    fun addStored(live: GenUiReferences, bindings: JSONObject, builds: JSONObject, now: Long) {
        val built = builds.keys().asSequence().filter { it != REQUESTS }.mapNotNull(builds::optJSONObject).toList()
        for (binding in bindings.keys().asSequence().mapNotNull(bindings::optJSONObject) + built.mapNotNull(GenUiPublications::previous)) {
            live.add(binding)
            GenUiBinding.stable(binding)?.let(live::add)
        }
        built.filter { GenUiPublications.unsettled(it) || it.optLong("updatedAt") >= now - BUNDLE_GRACE_MS }.forEach(live::add)
    }

    /** Projects stored before their use was recorded count from when they were made. */
    private fun usedAt(project: JSONObject) = project.optLong(LAST_USED_AT, project.optLong("createdAt"))

    private fun old(at: Long, now: Long) = at < now - RETENTION_MS

    private fun drop(records: JSONObject, unused: (String, JSONObject) -> Boolean): Boolean {
        val gone = records.keys().asSequence().filter { key -> records.optJSONObject(key)?.let { unused(key, it) } == true }.toList()
        gone.forEach(records::remove)
        return gone.isNotEmpty()
    }
}

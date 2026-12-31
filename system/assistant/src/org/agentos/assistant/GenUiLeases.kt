package org.agentos.assistant

import org.json.JSONObject
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The projects that are being compiled right now, from when their source is read until what became of it
 * is recorded. Their records can say too little in between: a reused project may be old and named by
 * nothing, and a new one has no record at all, though its revision is taken. Each build holds a lease of
 * its own. [take], [release] and [projects] are called under [GenUiCoordinator]'s lock.
 */
internal class GenUiLeases {
    private class Lease(val project: JSONObject, var holders: Int)

    private val held = HashMap<String, Lease>()
    private val gate = ReentrantLock()
    private val pruned = gate.newCondition()
    private var pruning = false

    /** [buildId] is empty for a stored project that is compiled again. */
    fun take(project: JSONObject, buildId: String = "") {
        held.getOrPut(key(project, buildId)) { Lease(JSONObject().also { leased -> for (field in LEASED) leased.put(field, project.opt(field)) }, 0) }.holders++
    }

    fun release(project: JSONObject, buildId: String = "") {
        val key = key(project, buildId)
        val lease = held[key] ?: return
        if (--lease.holders == 0) held.remove(key)
    }

    fun projects(): Collection<JSONObject> = held.values.map { it.project }

    /** Runs [work], which deletes bundles, while no compilation starts. Those under way hold a lease already. */
    fun pruning(work: () -> Unit) {
        gate.withLock { pruning = true }
        try {
            work()
        } finally {
            gate.withLock {
                pruning = false
                pruned.signalAll()
            }
        }
    }

    /** Called with a lease taken, right before the compiler is asked. */
    fun awaitPruned() = gate.withLock { while (pruning) pruned.await() }

    private fun key(project: JSONObject, buildId: String) = "${project.optString("projectId")}@${project.optLong("projectRevision")} $buildId"

    private companion object {
        val LEASED = arrayOf("ownerKey", "projectId", "projectRevision", "artifactKey")
    }
}

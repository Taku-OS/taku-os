package org.agentos.assistant

import android.util.Log
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.CountDownLatch

/** A submitted build has compiled and is not shown where it was to be. [details] is that build, whose `publish` says how it stands. */
internal class GenUiUnpublished(val code: String, val details: JSONObject) : IOException(code)

/**
 * Brings compiled builds to the Home Feed and the Panels. That a build compiled and that it is shown are two
 * things: the second is kept with the build as `publish` until it is settled, so that a destination that is
 * away, or the end of this process, only delays it, and nothing is compiled again for it.
 *
 * `pending` → `publishing` → `published`, or `retry_wait` and `publishing` again, or for good `failed`,
 * `cancelled` or `superseded`. The build's binding is a candidate meanwhile; one that is not shown gives the
 * presentation back what it was bound to before. Whoever wants a build shown, a submit, its repetition, a
 * timer or the next start of this process, asks [publishIfCurrent], the only place that sends anything.
 *
 * [builds] and [bindings] are the coordinator's records and are touched under its [lock] only; a
 * [GenUiDestination] is never called under it. [later] runs a task after a delay in milliseconds.
 */
internal class GenUiPublications(
    private val lock: Any,
    private val builds: JSONObject,
    private val bindings: JSONObject,
    private val saveBuilds: () -> Unit,
    private val saveBindings: () -> Unit,
    private val destinations: Map<String, GenUiDestination>,
    private val later: (Long, Runnable) -> Unit,
    private val clock: () -> Long,
) {
    /** The one build that is being sent to a presentation. */
    private class Flight(val buildId: String) {
        val ended = CountDownLatch(1)
    }

    /** [replaces] is null while nobody could say yet what the destination shows. */
    private class Sending(val build: JSONObject, val flight: Flight, val destination: GenUiDestination, val request: JSONObject, val replaces: String?)

    private val flights = HashMap<String, Flight>()
    /** The builds whose next attempt has been given to [later]. */
    private val timed = HashSet<String>()

    /** Under [lock]: goes on with what an earlier process left unsettled. */
    fun resume() {
        for (build in unsettled().toList()) {
            val publish = build.getJSONObject(PUBLISH)
            if (publish.getString(STATUS) == PUBLISHING) publish.put(STATUS, RETRY_WAIT).put(CODE, "INTERRUPTED").put(NEXT_RETRY_AT, clock())
            if (publish.getJSONObject(WORK).optBoolean(UNWANTED)) fail(build, CANCELLED_CODE) else schedule(build)
        }
    }

    /**
     * The version at [place] that a build submitted now is to replace; asked before it is compiled, since whatever
     * happens there meanwhile is news to whoever submitted it. A [destination] that cannot say leaves it at the
     * latest version known of the presentation, whose binding is [bound], and null where that has none. Not called
     * under [lock].
     */
    fun replacedBy(destination: String, place: String, bound: JSONObject?): String? = try {
        destinations.getValue(destination).shown(place).version
    } catch (failure: Exception) {
        Log.w(TAG, "$destination does not say what it shows at $place", failure)
        if (bound == null) "" else GenUiBinding.newest(bound).ifEmpty { null }
    }

    /**
     * Under [lock]: the build that a presentation bound as [bound] is still waiting for, which one submitted now
     * comes right after; null when it waits for none. Asked when the later one is submitted, like [replacedBy].
     */
    fun awaited(bound: JSONObject?): String? = bound?.optString("buildId")?.takeIf { builds.optJSONObject(it)?.let(::unsettled) == true }

    /**
     * Under [lock]: [build] is to be shown at [destination] as [request] says, in place of the version it was
     * [replacedBy] before it was compiled, or of the build [awaited] then, and to be bound as [candidate].
     */
    fun intend(build: JSONObject, destination: String, request: JSONObject, candidate: JSONObject, replaces: String?, awaited: String?) {
        val work = JSONObject().put(REQUEST, request).put(CANDIDATE, candidate).put(REPLACES, replaces).put(PRIOR, awaited)
        // One that was not even bound yet has nothing to take back.
        unsettled(build.getString("presentationRef")).filter { it.getJSONObject(PUBLISH).getJSONObject(WORK).has(CANDIDATE) }.toList().forEach(::supersede)
        build.put(PUBLISH, JSONObject().put(STATUS, PENDING).put("destination", destination).put(ATTEMPT, 0).put(WORK, work))
        store()
    }

    /**
     * Under [lock]: [build] is not to be shown any more. One that is being sent just now may still arrive, and
     * is published then; it is not sent again.
     */
    fun cancel(build: JSONObject) {
        if (!unsettled(build)) return
        if (flights[build.getString("presentationRef")]?.buildId != build.getString("buildId")) return fail(build, CANCELLED_CODE)
        build.getJSONObject(PUBLISH).getJSONObject(WORK).put(UNWANTED, true)
        store()
    }

    /** Under [lock]: whether something is still on its way to [ref], so that nobody can say yet what it shows. */
    fun underWay(ref: String): Boolean = unsettled(ref).any()

    /** Sends the build if it is still to be shown, and returns once an attempt has ended. Not called under [lock]. */
    fun publishIfCurrent(buildId: String) {
        while (true) {
            var begun: Sending? = null
            val other = synchronized(lock) {
                val build = builds.optJSONObject(buildId)?.takeIf(::unsettled) ?: return
                flights[build.getString("presentationRef")] ?: run {
                    begun = begin(build) ?: return
                    null
                }
            }
            if (other == null) return attempt(begun!!)
            other.ended.await()
            if (other.buildId == buildId) return
        }
    }

    private fun attempt(sending: Sending) {
        var settle = { delayOrFail(sending.build, "INTERNAL_ERROR") }
        try {
            val arrived = send(sending)
            settle = {
                answered(sending.build)
                land(sending.build, arrived)
            }
        } catch (refused: GenUiDestination.Refused) {
            settle = {
                answered(sending.build)
                fail(sending.build, refused.code)
            }
        } catch (failure: Exception) {
            Log.w(TAG, "${sending.flight.buildId} is not shown yet", failure)
            settle = { delayOrFail(sending.build, failure.message?.takeIf(CODE_FORM::matches) ?: "STORAGE_UNAVAILABLE") }
        } finally {
            synchronized(lock) {
                try {
                    settle()
                } finally {
                    flights.remove(sending.build.getString("presentationRef"))
                    sending.flight.ended.countDown()
                }
            }
        }
    }

    private fun send(sending: Sending): GenUiDestination.Landed {
        if (sending.replaces != null) {
            try {
                return sending.destination.publish(sending.request, sending.replaces)
            } catch (refused: GenUiDestination.Refused) {
                if (refused.code != GenUiDestination.VERSION_CONFLICT) throw refused
            }
        }
        return sending.destination.publish(sending.request, predecessor(sending))
    }

    /** Under [lock]: the destination said what became of [build], so what it shows from now on is no lost answer. */
    private fun answered(build: JSONObject) {
        build.getJSONObject(PUBLISH).remove(UNANSWERED)
    }

    /**
     * The version that is there because the build right before [sending]'s arrived and nobody heard: that is what
     * it replaces. That such a build is shown proves nothing, since others can publish it again; it has to be
     * there in place of the very version it was sent for. One whose answer was heard is known by its version, and
     * an older one was replaced before: either is there again only because somebody else put it there.
     */
    private fun predecessor(sending: Sending): String {
        val shown = sending.destination.shown(sending.request.getString(GenUiDestination.PLACE))
        synchronized(lock) {
            val work = sending.build.getJSONObject(PUBLISH).getJSONObject(WORK)
            if (work.optBoolean(UNWANTED)) throw GenUiDestination.Refused(CANCELLED_CODE)
            val lost = builds.optJSONObject(work.optString(PRIOR))?.takeIf { it.getString("buildId") == shown.buildId }?.optJSONObject(PUBLISH)?.takeIf { it.optBoolean(UNANSWERED) }
            val arrived = shown.replaced != null && lost?.opt(SENT_FOR) == shown.replaced
            val nothingYet = sending.replaces == null && shown.version.isEmpty()
            if (!arrived && !nothingYet) throw GenUiDestination.Refused(GenUiDestination.VERSION_CONFLICT)
            work.put(REPLACES, shown.version)
            saveBuilds()
        }
        return shown.version
    }

    /** Under [lock], with nothing on its way to the presentation: null when [build] is not sent now. */
    private fun begin(build: JSONObject): Sending? {
        val ref = build.getString("presentationRef")
        val publish = build.getJSONObject(PUBLISH)
        val work = publish.getJSONObject(WORK)
        // Whoever asks before the next attempt is due gets one that does not count.
        if (remaining(publish) == 0L) publish.put(ATTEMPT, publish.getInt(ATTEMPT) + 1).remove(NEXT_RETRY_AT)
        try {
            if (work.has(CANDIDATE) && !install(ref, build, work)) {
                fail(build, GenUiDestination.VERSION_CONFLICT)
                return null
            }
            if (!current(ref, build, work)) {
                supersede(build)
                saveBuilds()
                return null
            }
            publish.put(STATUS, PUBLISHING).put(UNANSWERED, true)
            saveBuilds()
        } catch (failure: IOException) {
            Log.w(TAG, "${build.getString("buildId")} is not sent before that is stored", failure)
            delayOrFail(build, "STORAGE_UNAVAILABLE")
            return null
        }
        val flight = Flight(build.getString("buildId")).also { flights[ref] = it }
        return Sending(build, flight, destinations.getValue(publish.getString("destination")), JSONObject(work.getJSONObject(REQUEST).toString()), work.opt(REPLACES) as? String)
    }

    /**
     * Binds the candidate. What it is to replace and to give back is stored first, for a process that ends in
     * between. False when something else than the build bound before was published since this one was submitted.
     */
    private fun install(ref: String, build: JSONObject, work: JSONObject): Boolean {
        val bound = bindings.optJSONObject(ref)
        if (bound == null || !GenUiBinding.names(bound, build)) {
            val others = unsettled(ref).filter { it !== build }.toList()
            // A candidate that was never shown is not what the presentation goes back to.
            val unshown = others.firstOrNull { bound != null && GenUiBinding.names(bound, it) }
            val previous = if (unshown == null) bound else unshown.getJSONObject(PUBLISH).getJSONObject(WORK).optJSONObject(PREVIOUS)
            val landed = builds.optJSONObject(bound?.optString("buildId").orEmpty())?.takeIf { it.optJSONObject(PUBLISH)?.optString(STATUS) == PUBLISHED }
            if (bound != null && GenUiBinding.overtaken(bound, work.optString(REPLACES))) {
                val newest = GenUiBinding.newest(bound)
                if (landed?.optString("publication") != newest) return false
                work.put(REPLACES, newest)
            } else if (landed != null && landed.getString("buildId") == work.optString(PRIOR)) {
                // It arrived while this one was compiled, in place of what this one was to replace.
                val publish = landed.getJSONObject(PUBLISH)
                if (!work.has(REPLACES) || work.get(REPLACES) == publish.opt(SENT_FOR)) work.put(REPLACES, publish.getString(LANDED_AS))
            }
            work.put(PREVIOUS, previous?.let { JSONObject(it.toString()) } ?: JSONObject.NULL)
            others.forEach(::supersede)
            saveBuilds()
            bindings.put(
                ref,
                GenUiBinding.next(bound, work.getJSONObject(CANDIDATE)).put("presentationRef", ref).put("ownerKey", build.getString("ownerKey"))
                    .put("dataRevision", bound?.optLong("dataRevision", 0L) ?: 0L).put("updatedAt", clock()),
            )
        }
        saveBindings()
        work.remove(CANDIDATE)
        return true
    }

    /** Whether the presentation is still bound to this very build, for its owner, and nothing was published there since. */
    private fun current(ref: String, build: JSONObject, work: JSONObject): Boolean {
        val bound = bindings.optJSONObject(ref) ?: return false
        return bound.optString("ownerKey") == build.getString("ownerKey") && GenUiBinding.names(bound, build) &&
            !GenUiBinding.overtaken(bound, bound.optString("publication").ifEmpty { work.optString(REPLACES) })
    }

    private fun land(build: JSONObject, landed: GenUiDestination.Landed) {
        val ref = build.getString("presentationRef")
        val publish = build.getJSONObject(PUBLISH)
        val work = publish.getJSONObject(WORK)
        val publication = landed.receipt.optString("publication")
        val bound = bindings.optJSONObject(ref)
        if (bound == null || !current(ref, build, work) || GenUiBinding.overtaken(bound, publication)) {
            if (bound != null && publication.isNotEmpty()) GenUiBinding.notePublication(bound, publication)
            supersede(build)
            return store()
        }
        try {
            if (publication.isNotEmpty()) GenUiBinding.publish(bound, publication)
            saveBindings()
            for (field in landed.receipt.keys()) build.put(field, landed.receipt.get(field))
            end(build, PUBLISHED).put("destinationReceipt", landed.receipt).put(LANDED_AS, landed.version)
            saveBuilds()
        } catch (failure: IOException) {
            // The destination answers the same build with the same receipt.
            Log.w(TAG, "${build.getString("buildId")} is shown, which was not stored", failure)
            publish.put(WORK, work)
            for (field in arrayOf("destinationReceipt", LANDED_AS)) publish.remove(field)
            delayOrFail(build, "STORAGE_UNAVAILABLE")
        }
    }

    private fun delayOrFail(build: JSONObject, code: String) {
        val publish = build.getJSONObject(PUBLISH)
        if (publish.getJSONObject(WORK).optBoolean(UNWANTED)) return fail(build, CANCELLED_CODE)
        val attempt = publish.getInt(ATTEMPT)
        val wait = RetriedWork.WAITS_MS.getOrNull(attempt - 1) ?: return fail(build, code)
        publish.put(STATUS, RETRY_WAIT).put(CODE, code)
        if (!publish.has(NEXT_RETRY_AT)) publish.put(NEXT_RETRY_AT, clock() + wait)
        store()
        schedule(build)
    }

    /** For good. The presentation is bound to what it was before, unless something else took the build's place by now. */
    private fun fail(build: JSONObject, code: String) {
        val ref = build.getString("presentationRef")
        val work = build.getJSONObject(PUBLISH).getJSONObject(WORK)
        val bound = bindings.optJSONObject(ref)
        if (bound != null && current(ref, build, work)) {
            val previous = work.optJSONObject(PREVIOUS)
            if (previous == null) bindings.remove(ref) else bindings.put(ref, GenUiBinding.restore(previous, bound))
        } else if (!work.has(CANDIDATE)) {
            supersede(build)
            return store()
        }
        val status = when (code) {
            GenUiDestination.VERSION_CONFLICT, GenUiDestination.CARD_REMOVED -> SUPERSEDED
            CANCELLED_CODE -> CANCELLED
            else -> FAILED
        }
        end(build, status).put(CODE, code)
        store()
    }

    private fun supersede(build: JSONObject) {
        end(build, SUPERSEDED).put(CODE, "SUPERSEDED")
    }

    private fun end(build: JSONObject, status: String): JSONObject {
        val publish = build.put("updatedAt", clock()).getJSONObject(PUBLISH).put(STATUS, status)
        publish.optJSONObject(WORK)?.let { work -> publish.put(SENT_FOR, work.opt(REPLACES)) }
        for (field in arrayOf(WORK, CODE, NEXT_RETRY_AT)) publish.remove(field)
        return publish
    }

    /** What cannot be stored is still so in this process, and the next one finds the build unsettled and asks again. */
    private fun store() {
        try {
            saveBindings()
            saveBuilds()
        } catch (failure: IOException) {
            Log.w(TAG, "how a publication stands was not stored", failure)
        }
    }

    private fun schedule(build: JSONObject) {
        val buildId = build.getString("buildId")
        if (!timed.add(buildId)) return
        later(remaining(build.getJSONObject(PUBLISH)), Runnable {
            synchronized(lock) {
                timed -= buildId
                val waiting = builds.optJSONObject(buildId)?.takeIf(::unsettled) ?: return@Runnable
                if (remaining(waiting.getJSONObject(PUBLISH)) > 0L) {
                    schedule(waiting)
                    return@Runnable
                }
            }
            publishIfCurrent(buildId)
        })
    }

    /** How long until the next attempt is due. A clock that was set back must not hold it for longer than it was to wait. */
    private fun remaining(publish: JSONObject) = (publish.optLong(NEXT_RETRY_AT) - clock()).coerceIn(0L, RetriedWork.WAITS_MS.last())

    private fun unsettled(ref: String) = unsettled().filter { it.optString("presentationRef") == ref }

    private fun unsettled() = builds.keys().asSequence().toList().asSequence().mapNotNull(builds::optJSONObject).filter(::unsettled)

    companion object {
        private const val TAG = "GenUiPublications"
        /** In a build: how it stands with showing it. */
        const val PUBLISH = "publish"
        const val STATUS = "status"
        const val CODE = "code"
        const val PUBLISHED = "published"
        private const val PENDING = "pending"
        private const val PUBLISHING = "publishing"
        private const val RETRY_WAIT = "retry_wait"
        private const val FAILED = "failed"
        private const val SUPERSEDED = "superseded"
        private const val CANCELLED = "cancelled"
        private const val CANCELLED_CODE = "BUILD_CANCELLED"
        private const val ATTEMPT = "attempt"
        private const val NEXT_RETRY_AT = "nextRetryAt"

        /** What it takes to go on, there until the publication is settled and never given out. */
        private const val WORK = "work"
        /** As it was first to be sent; every attempt sends the same. */
        private const val REQUEST = "request"
        /** The version to bind, until it is bound. */
        private const val CANDIDATE = "candidate"
        private const val PREVIOUS = "previous"
        /** The version the destination showed before; it takes the build in place of no other. Absent while nobody knows. */
        private const val REPLACES = "replaces"
        /** The build that was [awaited] when this one was submitted. Absent when there was none. */
        private const val PRIOR = "prior"
        /** Whoever submitted the build does not want it any more, and it was being sent just then. */
        private const val UNWANTED = "unwanted"
        /** Once settled: the version the build was last to replace. A build that arrived is told by it. */
        private const val SENT_FOR = "sentFor"
        /** The build was sent, and the destination has not said yet what became of it. */
        private const val UNANSWERED = "unanswered"
        /** Once published: the version the destination shows the build as. */
        private const val LANDED_AS = "landedAs"
        /** What callers do not get to read. */
        private val INTERNAL = arrayOf(WORK, SENT_FOR, UNANSWERED, LANDED_AS)
        private val CODE_FORM = Regex("[A-Z][A-Z_]{2,80}")

        fun unsettled(build: JSONObject): Boolean = build.optJSONObject(PUBLISH)?.has(WORK) == true

        /** What an unsettled [build] may give its presentation back. */
        fun previous(build: JSONObject): JSONObject? = build.optJSONObject(PUBLISH)?.optJSONObject(WORK)?.optJSONObject(PREVIOUS)

        /** [build] as callers read it. */
        fun view(build: JSONObject): JSONObject = JSONObject(build.toString()).apply { optJSONObject(PUBLISH)?.run { INTERNAL.forEach(::remove) } }
    }
}

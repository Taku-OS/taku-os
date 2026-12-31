package org.agentos.assistant

import org.agentos.genui.GenUiToolchain
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * What the Agent was asked to design for the Home Feed, and what it cost. An entry stands for one design
 * of one card: its model calls, the source the model gave and the build made of it. Everything that could
 * spend a model call or compile again asks [begin] first.
 *
 * A model call is counted when it is reserved. Only one that is known not to have left the phone is
 * given back; one that timed out, was cancelled, or was under way when the process ended stays counted.
 *
 * Not synchronized: [GenUiCoordinator] calls it under its own lock, never while a model or the compiler works.
 */
internal class GenUiDesignLedger(
    private val stored: JSONObject,
    private val save: (JSONObject) -> Unit,
    /** Names this process, so that compilations given up in an earlier one get another round. */
    private val session: String = UUID.randomUUID().toString(),
) {
    /** What a request for a design may do now. */
    sealed interface Step {
        class Ask(val attemptId: String, val complaint: String) : Step
        class Compile(val attemptId: String, val source: JSONObject) : Step
        class Ready(val entry: JSONObject) : Step
        class Wait(val afterMs: Long, val code: String) : Step
        class Exhausted(val code: String) : Step
    }

    /** What one card asks for. [design] is Home's own name for what it asks, given back with the build. [account] is who is signed in; what comes back after somebody else has signed in is not used. */
    class Request(val designKey: String, val design: String, val owner: String, val cardId: String, val publication: String, val account: String)

    private val designs = stored.optJSONObject(DESIGNS) ?: JSONObject().also { stored.put(DESIGNS, it) }
    private val calls = stored.optJSONArray(CALLS) ?: JSONArray().also { stored.put(CALLS, it) }
    /** Attempts of this process that are still out: their model call or compilation may yet return. */
    private val running = HashSet<String>()

    init {
        for (entry in entries()) if (entry.optString(STATE) == ASKING) unanswered(entry, "INTERRUPTED", 0L)
    }

    /** Counts up whenever another account is seen, also across restarts. */
    fun accountGeneration(account: String): Long {
        if (stored.optString(ACCOUNT) != account || !stored.has(GENERATION)) {
            stored.put(ACCOUNT, account).put(GENERATION, stored.optLong(GENERATION) + 1)
            save(stored)
        }
        return stored.getLong(GENERATION)
    }

    /**
     * Decides the next step and reserves it. A [Step.Ask] is already counted when this returns. Whoever is
     * given a step settles its attempt, gives it up with [abandoned], or, without having begun, returns it
     * with [withdraw].
     */
    fun begin(request: Request, now: Long): Step {
        val generation = accountGeneration(request.account)
        val entry = designs.optJSONObject(request.designKey) ?: JSONObject().put("owner", request.owner).put("cardId", request.cardId)
            .put(STATE, ASKABLE).put(MODEL_CALLS, 0).also { designs.put(request.designKey, it) }
        val published = entry.optString(PUBLICATION) != request.publication
        // Home checks the build against its present name for the design, which may have changed with Home.
        entry.put(PUBLICATION, request.publication).put("design", request.design).put(USED_AT, now)
        val step = when (entry.getString(STATE)) {
            COMPILED, ADOPTED -> {
                entry.put(ACCOUNT_GENERATION, generation)
                Step.Ready(JSONObject(entry.toString()))
            }
            SOURCE_READY -> compileStep(entry, published, generation, now)
            ASKING -> Step.Wait(RUNNING_MS, "BUSY")
            ASKABLE -> askStep(entry, request.cardId, generation, now)
            else -> Step.Exhausted(entry.optString(LAST_CODE))
        }
        try {
            save(stored)
        } catch (unsaved: Exception) {
            // Nobody takes a step that was not written down.
            when (step) {
                is Step.Ask -> giveBack(entry, step.attemptId, now)
                is Step.Compile -> running -= step.attemptId
                else -> Unit
            }
            throw unsaved
        }
        return step
    }

    private fun giveBack(entry: JSONObject, attemptId: String, now: Long) {
        running -= attemptId
        uncount(entry, attemptId)
        unanswered(entry, "STORAGE_UNAVAILABLE", now)
    }

    /** Nobody was free to take the step: nothing was spent, and the design stands as before [begin]. */
    fun withdraw(designKey: String, attemptId: String) {
        running -= attemptId
        val entry = designs.optJSONObject(designKey)?.takeIf { it.optString(ATTEMPT) == attemptId } ?: return
        if (entry.optString(STATE) == ASKING) {
            uncount(entry, attemptId)
            entry.put(STATE, ASKABLE)
        }
        save(stored)
    }

    private fun compileStep(entry: JSONObject, published: Boolean, generation: Long, now: Long): Step {
        if (entry.optString(ATTEMPT) in running) return Step.Wait(RUNNING_MS, "BUSY")
        val round = "$session ${GenUiToolchain.NSH_VERSION} ${GenUiToolchain.TAKU_UI_VERSION}"
        if (entry.optString(COMPILE_ROUND) != round || (published && entry.optInt(COMPILE_TRIES) > RetriedWork.WAITS_MS.size)) {
            entry.put(COMPILE_ROUND, round).put(COMPILE_TRIES, 0).put(NOT_BEFORE, 0L)
        }
        if (entry.optInt(COMPILE_TRIES) > RetriedWork.WAITS_MS.size) return Step.Wait(PARKED_MS, entry.optString(LAST_CODE))
        val wait = remaining(entry, now)
        if (wait > 0) return Step.Wait(wait, entry.optString(LAST_CODE).ifEmpty { "BUSY" })
        return Step.Compile(start(entry, generation), JSONObject(entry.getJSONObject(SOURCE).toString()))
    }

    private fun askStep(entry: JSONObject, cardId: String, generation: Long, now: Long): Step {
        val wait = maxOf(remaining(entry, now), budgetWait(cardId, now))
        if (wait > 0) return Step.Wait(wait, entry.optString(LAST_CODE).ifEmpty { DESIGN_BUDGET_SPENT })
        val attemptId = start(entry, generation)
        entry.put(STATE, ASKING).put(MODEL_CALLS, entry.getInt(MODEL_CALLS) + 1)
        calls.put(JSONObject().put("at", now).put("cardId", cardId).put("attemptId", attemptId))
        return Step.Ask(attemptId, entry.optString(COMPLAINT))
    }

    private fun start(entry: JSONObject, generation: Long): String {
        val attemptId = UUID.randomUUID().toString()
        entry.put(ATTEMPT, attemptId).put(ACCOUNT_GENERATION, generation)
        running += attemptId
        return attemptId
    }

    /**
     * The model's project, and the step to compile it when [mayCompile] and there is nothing to wait for. Null
     * otherwise; a call nobody waits for any more stays counted. Which publication asks, and by which name,
     * stays what [begin] heard last: that may have been while the model was at work.
     */
    fun answered(designKey: String, attemptId: String, account: String, source: JSONObject, now: Long, mayCompile: Boolean): Step.Compile? {
        val entry = settling(designKey, attemptId, account) ?: return null
        entry.put(STATE, SOURCE_READY).put(SOURCE, source.put("sourceId", attemptId)).put(COMPILE_TRIES, 0).put(NOT_BEFORE, 0L)
        entry.remove(COMPLAINT)
        val next = if (mayCompile) compileStep(entry, false, entry.getLong(ACCOUNT_GENERATION), now) as? Step.Compile else null
        try {
            save(stored)
        } catch (unsaved: Exception) {
            next?.let { running -= it.attemptId }
            throw unsaved
        }
        return next
    }

    /** The model did not give a project. [dispatched] is false only when the request certainly never left the phone. */
    fun askFailed(designKey: String, attemptId: String, code: String, dispatched: Boolean, now: Long) {
        running -= attemptId
        val entry = designs.optJSONObject(designKey)?.takeIf { it.optString(ATTEMPT) == attemptId && it.optString(STATE) == ASKING } ?: return
        if (!dispatched) uncount(entry, attemptId)
        unanswered(entry, code, now)
        save(stored)
    }

    private fun uncount(entry: JSONObject, attemptId: String) {
        entry.put(MODEL_CALLS, entry.getInt(MODEL_CALLS) - 1)
        for (i in calls.length() - 1 downTo 0) if (calls.getJSONObject(i).optString("attemptId") == attemptId) calls.remove(i)
    }

    /** Whoever was given [attemptId] is done with it. Nothing changes if it was settled; a model call without a word stays counted. */
    fun abandoned(designKey: String, attemptId: String, now: Long) {
        if (attemptId in running) askFailed(designKey, attemptId, "INTERRUPTED", dispatched = true, now)
    }

    private fun unanswered(entry: JSONObject, code: String, now: Long) {
        val failures = entry.optInt(ASK_FAILURES)
        entry.put(ASK_FAILURES, failures + 1).put(NOT_BEFORE, if (now == 0L) 0L else now + ASK_WAITS_MS[failures.coerceAtMost(ASK_WAITS_MS.lastIndex)])
        askAgain(entry, code, "")
    }

    /** The design itself is at fault: it did not parse, did not compile, or did not draw. */
    fun designRefused(designKey: String, attemptId: String, code: String, complaint: String) {
        running -= attemptId
        val entry = designs.optJSONObject(designKey)?.takeIf { it.optString(ATTEMPT) == attemptId } ?: return
        refuse(entry, code, complaint)
    }

    private fun refuse(entry: JSONObject, code: String, complaint: String) {
        entry.put(NOT_BEFORE, 0L)
        for (field in BUILD) entry.remove(field)
        entry.remove(SOURCE)
        askAgain(entry, code, complaint)
        save(stored)
    }

    private fun askAgain(entry: JSONObject, code: String, complaint: String) {
        entry.put(LAST_CODE, code).put(STATE, if (entry.getInt(MODEL_CALLS) >= MAX_CALLS_PER_DESIGN) EXHAUSTED else ASKABLE)
        if (complaint.isNotEmpty()) entry.put(COMPLAINT, complaint)
    }

    fun compiled(designKey: String, attemptId: String, account: String, build: JSONObject): Boolean {
        val entry = settling(designKey, attemptId, account) ?: return false
        for (field in BUILD) entry.put(field, build.get(field))
        entry.put(STATE, COMPILED).put(ASK_FAILURES, 0)
        entry.remove(LAST_CODE)
        save(stored)
        return true
    }

    /** The compiler could not take the source for now; the source stays and is compiled again. */
    fun compileDelayed(designKey: String, attemptId: String, code: String, now: Long) {
        running -= attemptId
        val entry = designs.optJSONObject(designKey)?.takeIf { it.optString(ATTEMPT) == attemptId && it.optString(STATE) == SOURCE_READY } ?: return
        val tries = entry.optInt(COMPILE_TRIES)
        entry.put(COMPILE_TRIES, tries + 1).put(LAST_CODE, code).put(NOT_BEFORE, now + (RetriedWork.WAITS_MS.getOrNull(tries) ?: 0L))
        save(stored)
    }

    /** The entry whose attempt this still is, for the account it was started under. */
    private fun settling(designKey: String, attemptId: String, account: String): JSONObject? {
        running -= attemptId
        val entry = designs.optJSONObject(designKey)?.takeIf { it.optString(ATTEMPT) == attemptId } ?: return null
        if (entry.optLong(ACCOUNT_GENERATION) == accountGeneration(account)) return entry
        if (entry.optString(STATE) == ASKING) askAgain(entry, "ACCOUNT_CHANGED", "") else entry.put(LAST_CODE, "ACCOUNT_CHANGED")
        save(stored)
        return null
    }

    /** Whether [buildId] is a design no card has reported to show yet. */
    fun awaitsAdoption(buildId: String): Boolean = ofBuild(buildId)?.optString(STATE) == COMPILED

    /**
     * The card [cardId] shows [buildId] as [publication], which it was given under account [generation].
     * The version to bind, or null when the build was refused, belongs to another card, or another account
     * has signed in since.
     */
    fun adopted(cardId: String, buildId: String, publication: String, generation: Long, account: String): JSONObject? {
        val entry = ofBuild(buildId) ?: return null
        if (entry.optString("cardId") != cardId || generation != accountGeneration(account) || entry.optLong(ACCOUNT_GENERATION) != generation) return null
        entry.put(STATE, ADOPTED).put(PUBLICATION, publication)
        save(stored)
        return JSONObject().put("design", entry.getString("design")).put("publication", publication).also { version -> for (field in BUILD) version.put(field, entry.get(field)) }
    }

    /** The build did not draw: the design is asked for again, with what was wrong, while it may be. */
    fun buildRefused(buildId: String, code: String) {
        val entry = ofBuild(buildId) ?: return
        refuse(entry, code, "The project compiled but ended before it drew anything ($code).")
    }

    /** The builds of the designs, whether a card shows them yet or not. */
    fun builds(): Sequence<JSONObject> = entries().filter { it.has("buildId") }

    /** Forgets old designs of cards Home no longer holds. A spent one stays while its card does. */
    fun drop(heldCards: Set<String>, before: Long): Boolean {
        val gone = designs.keys().asSequence().filter { key ->
            val entry = designs.getJSONObject(key)
            entry.optString("cardId") !in heldCards && entry.optLong(USED_AT) < before && entry.optString(ATTEMPT) !in running
        }.toList()
        gone.forEach(designs::remove)
        if (gone.isNotEmpty()) save(stored)
        return gone.isNotEmpty()
    }

    private fun ofBuild(buildId: String): JSONObject? = entries().firstOrNull { buildId.isNotEmpty() && it.optString("buildId") == buildId }

    private fun entries() = designs.keys().asSequence().toList().asSequence().map(designs::getJSONObject)

    /** A clock that was set back must not hold a design for longer than it was ever asked to wait. */
    private fun remaining(entry: JSONObject, now: Long) = (entry.optLong(NOT_BEFORE) - now).coerceIn(0L, ASK_WAITS_MS.last())

    /** How long until one more call fits both the card's and the phone's day; 0 when it does now. */
    private fun budgetWait(cardId: String, now: Long): Long {
        for (i in calls.length() - 1 downTo 0) {
            val call = calls.getJSONObject(i)
            if (call.getLong("at") > now) call.put("at", now)
            if (call.getLong("at") <= now - DAY_MS) calls.remove(i)
        }
        val all = (0 until calls.length()).map(calls::getJSONObject)
        fun wait(limit: Int, made: List<JSONObject>): Long {
            if (made.size < limit) return 0L
            return made.map { it.getLong("at") }.sorted()[made.size - limit] + DAY_MS - now
        }
        return maxOf(wait(MAX_CALLS_PER_DAY, all), wait(MAX_CALLS_PER_CARD, all.filter { it.optString("cardId") == cardId }))
    }

    companion object {
        /** The phone or this card had its designs for the day. */
        const val DESIGN_BUDGET_SPENT = "DESIGN_BUDGET_SPENT"
        const val MAX_CALLS_PER_DESIGN = 3
        const val MAX_CALLS_PER_CARD = 6
        const val MAX_CALLS_PER_DAY = 30
        const val DAY_MS = 86_400_000L

        /** When to ask again for a design that somebody is at work on. */
        const val RUNNING_MS = 5_000L
        /** Nothing happens before a restart, another toolchain or another publication; this only paces the question. */
        private const val PARKED_MS = 1_800_000L
        private val ASK_WAITS_MS = longArrayOf(5_000L, 30_000L, 120_000L, 600_000L, 1_800_000L)

        private const val DESIGNS = "designs"
        private const val CALLS = "calls"
        private const val ACCOUNT = "account"
        private const val GENERATION = "generation"
        private const val STATE = "state"
        private const val MODEL_CALLS = "modelCalls"
        private const val ASK_FAILURES = "askFailures"
        private const val ATTEMPT = "attemptId"
        private const val PUBLICATION = "publication"
        private const val ACCOUNT_GENERATION = "accountGeneration"
        private const val SOURCE = "source"
        private const val COMPLAINT = "complaint"
        private const val COMPILE_ROUND = "compileRound"
        private const val COMPILE_TRIES = "compileTries"
        private const val NOT_BEFORE = "notBefore"
        private const val LAST_CODE = "lastCode"
        private const val USED_AT = "lastUsedAt"
        private val BUILD = arrayOf("buildId", "projectId", "projectRevision", "artifactKey")

        private const val ASKABLE = "ASKABLE"
        private const val ASKING = "ASKING"
        private const val SOURCE_READY = "SOURCE_READY"
        private const val COMPILED = "COMPILED"
        private const val ADOPTED = "ADOPTED"
        private const val EXHAUSTED = "EXHAUSTED"
    }
}

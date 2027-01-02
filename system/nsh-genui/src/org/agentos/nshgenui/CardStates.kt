package org.agentos.nshgenui

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * What each presentation last reported with `taku.state`, one file each in [directory]. A surface ends a
 * card's session whenever it scrolls away or its page is left; without this the ticks and sliders the
 * user set would end with it. Only the cards that [keeps] names are kept, and of those the [MAX_KEPT] that
 * reported last: nothing tells this process that a conversation or a card is gone for good.
 *
 * Reports come many times during a drag, so only the latest is written, [writeDelayMs] after the first
 * of them and on a thread of its own. [restore] sees a report at once, written or not. One that could
 * not be written waits here and is tried again.
 */
internal class CardStates @JvmOverloads constructor(private val directory: File, private val writeDelayMs: Long = WRITE_DELAY_MS, private val maxKept: Int = MAX_KEPT) {
    class Saved(val revision: Long, val state: JSONObject)

    private val unwritten = ConcurrentHashMap<String, JSONObject>()
    private val scheduled = ConcurrentHashMap.newKeySet<String>()
    private val writer = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "taku-card-states").apply { isDaemon = true } }

    /** [published] is the state the card was shown with, as [stateOf] names it: what the user has changed since. */
    @JvmOverloads
    fun save(presentationRef: String, projectId: String, projectRevision: Long, stateRevision: Long, state: JSONObject, published: String = "") {
        if (!keeps(presentationRef)) return
        val record = JSONObject()
            .put("presentationRef", presentationRef)
            .put("projectId", projectId)
            .put("projectRevision", projectRevision)
            .put("stateRevision", stateRevision)
            .put("published", published)
            .put("state", state)
        unwritten[presentationRef] = record
        schedule(presentationRef, writeDelayMs)
    }

    /**
     * What [projectId] last reported at [presentationRef], also put into [params] as the `state` the project
     * starts from. Null, with [params] left alone, when it was another project that reported, or when the caller
     * gives a state that it did not give then: a card that is published again with other data starts from that,
     * and one that is only shown again, with the state it was published with, is as the user left it.
     */
    fun restore(presentationRef: String, projectId: String, params: JSONObject): Saved? {
        if (!keeps(presentationRef)) return null
        val given = stateOf(params)
        val record = unwritten[presentationRef] ?: read(presentationRef) ?: return null
        if (given.isNotEmpty() && given != record.optString("published")) return null
        if (record.optString("projectId") != projectId) return null
        val state = record.optJSONObject("state")?.takeIf { it.length() > 0 } ?: return null
        params.put("state", state)
        // Published Feed selectors predating params.state read only the top-level initial choice.
        // Never project other state into params, or restore a choice removed by the publisher.
        if (presentationRef.startsWith("feed:") && given.isEmpty() && params.has("choice")) {
            val choice = state.opt("choice") as? String
            val options = params.optJSONArray("options")
            if (choice != null && options != null && (0 until options.length()).any { options.optJSONObject(it)?.opt("id") == choice }) {
                params.put("choice", choice)
            }
        }
        return Saved(record.optLong("stateRevision", 0L), state)
    }

    /** Writes what [presentationRef] still has to, without the delay and without making the caller wait. */
    fun flush(presentationRef: String) {
        if (unwritten.containsKey(presentationRef)) writer.execute { write(presentationRef) }
    }

    private fun schedule(presentationRef: String, delayMs: Long) {
        if (scheduled.add(presentationRef)) writer.schedule({ write(presentationRef) }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun write(presentationRef: String) {
        // Before the record is read, so a report that comes in from here on schedules a write of its own.
        scheduled.remove(presentationRef)
        val record = unwritten[presentationRef] ?: return
        runCatching { replace(file(presentationRef), record) }
            .onSuccess { unwritten.remove(presentationRef, record) }
            .onFailure { schedule(presentationRef, writeDelayMs * RETRY_DELAYS) }
    }

    private fun replace(target: File, record: JSONObject) {
        directory.mkdirs()
        val added = !target.exists()
        val staged = File(directory, "${target.name}.tmp")
        staged.writeText(record.toString(), StandardCharsets.UTF_8)
        Files.move(staged.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        if (added) forgetOldest()
    }

    /** On the writer's thread, after a card reported for the first time. */
    private fun forgetOldest() {
        val kept = directory.listFiles { file -> file.name.endsWith(".json") } ?: return
        if (kept.size > maxKept) kept.sortedBy(File::lastModified).take(kept.size - maxKept).forEach(File::delete)
    }

    private fun read(presentationRef: String): JSONObject? =
        runCatching { JSONObject(file(presentationRef).readText(StandardCharsets.UTF_8)) }.getOrNull()

    /** Named by a digest: a name made readable would be the same for `feed:a:b` and `feed:a_b`. */
    private fun file(presentationRef: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(presentationRef.toByteArray(StandardCharsets.UTF_8))
        return File(directory, digest.joinToString("", postfix = ".json") { "%02x".format(it) })
    }

    companion object {
        /**
         * Automatic reminders cards show the mail and calendar of one Taku account. Their text lives only in
         * the card, which its owner withdraws (GenUiCoordinator), so nothing they report is kept here.
         */
        const val REMINDER_CARDS = "feed:rec.connector."
        /** Taku Memory's invitations, briefs and nudges quote messages and plans; Memory owns when they end. */
        private const val MEMORY_CARDS = "feed:memory."
        /** The receipt of a booking: where the user will be, and when. */
        private const val BOOKING_CARDS = "feed:dining.calendar."
        private val PRIVATE_CARDS = listOf(REMINDER_CARDS, MEMORY_CARDS, BOOKING_CARDS)
        private const val WRITE_DELAY_MS = 250L
        /** A write that failed is tried again after this many times the usual delay: a full disk stays full for a while. */
        private const val RETRY_DELAYS = 20
        private const val MAX_KEPT = 512

        /**
         * Panels, the cards of a conversation, and the Feed cards that are the user's own and not a system service's
         * private data. A card in Chat is mounted again each time the user comes back to its conversation.
         */
        private fun keeps(presentationRef: String) = presentationRef.startsWith("panel:") || presentationRef.startsWith("chat:") ||
            (presentationRef.startsWith("feed:") && PRIVATE_CARDS.none(presentationRef::startsWith))

        /** Names the `state` in [params] a card is shown with; empty for none. The same state has the same name however its keys are ordered. */
        @JvmStatic fun stateOf(params: JSONObject?): String {
            val state = params?.optJSONObject("state")?.takeIf { it.length() > 0 } ?: return ""
            val digest = MessageDigest.getInstance("SHA-256").digest(ordered(state).toByteArray(StandardCharsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        private fun ordered(value: Any?): String = when (value) {
            is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") { key -> JSONObject.quote(key) + ":" + ordered(value.opt(key)) }
            is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { ordered(value.opt(it)) }
            is String -> JSONObject.quote(value)
            else -> value.toString()
        }

        @Volatile private var instance: CardStates? = null

        /** One for the process: the next session of a card has to see what the last one did not write yet. */
        fun get(filesDir: File): CardStates = instance ?: synchronized(this) {
            instance ?: CardStates(File(filesDir, "genui-state")).also { instance = it }
        }
    }
}

package org.agentos.nshgenui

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
 * user set would end with it. Only the cards that [keeps] names are kept.
 *
 * Reports come many times during a drag, so only the latest is written, [writeDelayMs] after the first
 * of them and on a thread of its own. [restore] sees a report at once, written or not. One that could
 * not be written waits here and is tried again.
 */
internal class CardStates(private val directory: File, private val writeDelayMs: Long = WRITE_DELAY_MS) {
    class Saved(val revision: Long, val state: JSONObject)

    private val unwritten = ConcurrentHashMap<String, JSONObject>()
    private val scheduled = ConcurrentHashMap.newKeySet<String>()
    private val writer = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "taku-card-states").apply { isDaemon = true } }

    fun save(presentationRef: String, projectId: String, projectRevision: Long, stateRevision: Long, state: JSONObject) {
        if (!keeps(presentationRef)) return
        val record = JSONObject()
            .put("presentationRef", presentationRef)
            .put("projectId", projectId)
            .put("projectRevision", projectRevision)
            .put("stateRevision", stateRevision)
            .put("state", state)
        unwritten[presentationRef] = record
        schedule(presentationRef, writeDelayMs)
    }

    /**
     * What [projectId] last reported at [presentationRef], also put into [params] as the `state` the project
     * starts from. Null, with [params] left alone, when the caller gives a state itself, or when it was
     * another project that reported.
     */
    fun restore(presentationRef: String, projectId: String, params: JSONObject): Saved? {
        if (!keeps(presentationRef)) return null
        if ((params.optJSONObject("state")?.length() ?: 0) > 0) return null
        val record = unwritten[presentationRef] ?: read(presentationRef) ?: return null
        if (record.optString("projectId") != projectId) return null
        val state = record.optJSONObject("state")?.takeIf { it.length() > 0 } ?: return null
        params.put("state", state)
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
        val staged = File(directory, "${target.name}.tmp")
        staged.writeText(record.toString(), StandardCharsets.UTF_8)
        Files.move(staged.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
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

        /** Panels, and the Feed cards that are the user's own and not a system service's private data. */
        private fun keeps(presentationRef: String) =
            presentationRef.startsWith("panel:") || (presentationRef.startsWith("feed:") && PRIVATE_CARDS.none(presentationRef::startsWith))

        @Volatile private var instance: CardStates? = null

        /** One for the process: the next session of a card has to see what the last one did not write yet. */
        fun get(filesDir: File): CardStates = instance ?: synchronized(this) {
            instance ?: CardStates(File(filesDir, "genui-state")).also { instance = it }
        }
    }
}

package org.agentos.memory

import android.net.Uri
import java.time.LocalDate
import java.time.ZoneId
import org.agentos.notebook.NotebookStore
import org.json.JSONObject

internal enum class MomentKind { SAVED, NOTE, SEEN, CHAT }

internal enum class TimelineFilter(val label: Int) {
    ALL(R.string.timeline_all),
    SAVED(R.string.tab_saved),
    NOTES(R.string.timeline_notes),
    SEEN(R.string.timeline_seen),
    CHATS(R.string.timeline_chats),
}

/** One timeline card. Both stores keep their own record; [id] opens it there. */
internal class Moment(
    val kind: MomentKind,
    val id: String,
    val title: String,
    val summary: String,
    val origin: String,
    val at: Long,
    val image: Uri? = null,
)

/** Whether the saved library can be read; its catalog may still be moving out of the old Notebook package. */
internal enum class SavedLibrary { READY, MOVING, MOVE_FAILED, KEY_REQUIRED, UNAVAILABLE }

internal class TimelinePage(
    val moments: List<Moment>,
    val more: Boolean,
    val today: List<Moment>,
    val library: SavedLibrary,
)

/** Reads the saved library and the memory store as one timeline. Call on a worker thread. */
internal class TimelineReader(private val a: MemoryActivity) {
    private val notebook = NotebookStore(a)
    private val copy = MemoryCopy(a)
    private val appNames = HashMap<String, String>()

    fun read(filter: TimelineFilter, size: Int): TimelinePage {
        var library = savedLibrary()
        // Recorded moments need the same key. Show the transfer reason before querying either store.
        if (library == SavedLibrary.KEY_REQUIRED) return TimelinePage(emptyList(), false, emptyList(), library)
        fun saved(filter: TimelineFilter, from: Long, size: Int): List<Moment> {
            if (library != SavedLibrary.READY) return emptyList()
            return try {
                savedMoments(filter, from, size)
            } catch (unavailable: java.io.IOException) {
                library = SavedLibrary.UNAVAILABLE
                emptyList()
            }
        }
        // One row past the page tells whether more exist.
        val rows = newestFirst(saved(filter, 0, size + 1), recordedMoments(filter, 0, size + 1))
        val midnight = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val today = newestFirst(saved(TimelineFilter.ALL, midnight, Int.MAX_VALUE),
            recordedMoments(TimelineFilter.ALL, midnight, Int.MAX_VALUE))
        return TimelinePage(rows.take(size), rows.size > size, today, library)
    }

    fun retryTransfer() {
        notebook.transferStatus(true)
    }

    private fun savedLibrary(): SavedLibrary {
        val migration = notebook.transferStatus(false)
        return when (migration.getString("state")) {
            "complete" -> SavedLibrary.READY
            "failed" -> if (migration.optString("error") == "LIBRARY_HARDWARE_KEY_REQUIRED")
                SavedLibrary.KEY_REQUIRED else SavedLibrary.MOVE_FAILED
            else -> SavedLibrary.MOVING
        }
    }

    private fun newestFirst(saved: List<Moment>, recorded: List<Moment>) =
        (saved + recorded).sortedByDescending { it.at }

    private fun savedMoments(filter: TimelineFilter, from: Long, size: Int): List<Moment> {
        val notes = when (filter) {
            TimelineFilter.ALL -> null
            TimelineFilter.SAVED -> false
            TimelineFilter.NOTES -> true
            TimelineFilter.SEEN, TimelineFilter.CHATS -> return emptyList()
        }
        return pages(size) { limit, offset -> notebook.recent(notes, from, limit, offset) }.map { entry ->
            val note = entry.kind == NOTE
            Moment(
                if (note) MomentKind.NOTE else MomentKind.SAVED,
                entry.id,
                entry.title,
                entry.summary.ifBlank { entry.description },
                if (note) "" else entry.sourceLabel,
                entry.savedAt,
                if (entry.hasImage()) entry.imageUri else null,
            )
        }
    }

    private fun recordedMoments(filter: TimelineFilter, from: Long, size: Int): List<Moment> {
        val chats = when (filter) {
            TimelineFilter.ALL -> null
            TimelineFilter.SEEN -> false
            TimelineFilter.CHATS -> true
            TimelineFilter.SAVED, TimelineFilter.NOTES -> return emptyList()
        }
        return pages(size) { limit, offset ->
            val rows = a.store.recent(chats, from, limit, offset, true)
            List(rows.length()) { rows.getJSONObject(it) }
        }.map(::recorded)
    }

    private fun recorded(record: JSONObject): Moment {
        val source = record.getString("source")
        val at = record.getLong("last_seen")
        val id = record.getString("id")
        if (source == ChatTurn.SOURCE) {
            // Every turn is stored under one fixed title, so the card shows what was said.
            val speaker = if (record.getString("speaker") == "user") R.string.chat_you else R.string.chat_taku
            return Moment(MomentKind.CHAT, id, a.s(speaker, record.getString("body")), "", "", at)
        }
        val app = appNames.getOrPut(source) { a.source(source) }
        return Moment(MomentKind.SEEN, id, copy.title(record), copy.excerpt(record, EXCERPT_LENGTH), app, at)
    }

    private fun <T> pages(size: Int, read: (limit: Int, offset: Int) -> List<T>): List<T> {
        val rows = ArrayList<T>()
        while (rows.size < size) {
            val limit = minOf(size - rows.size, NotebookStore.MAX_PAGE_SIZE)
            val page = read(limit, rows.size)
            rows += page
            if (page.size < limit) break
        }
        return rows
    }

    private companion object {
        /** NotebookStore's kind for a text note; every other entry is a screenshot or an item saved in another app. */
        const val NOTE = "knowledge"
        const val EXCERPT_LENGTH = 180
    }
}

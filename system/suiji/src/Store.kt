package org.agentos.suiji

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import org.json.JSONArray
import org.json.JSONObject

/** One atomic file per local calendar day. Notes and cuts are deterministic views over
 * the permanent utterances. Media stays in the engine. Never replace history with a partial read. */
class Store(private val root: File, private val writer: Writer = Extracts) {
    init { check(root.isDirectory || root.mkdirs()) }
    fun days() = root.listFiles().orEmpty().mapNotNull {
        if (it.extension == "json") LocalDate.parse(it.nameWithoutExtension) else null
    }.sortedDescending()
    fun bytes() = root.listFiles().orEmpty().sumOf { it.length() }

    fun read(date: LocalDate): Journal {
        val file = root.resolve("$date.json")
        if (!file.exists()) return Journal(date)
        val data = JSONObject(file.readText())
        fun <T> rows(key: String, decode: (JSONArray) -> T): List<T> {
            val array = data.getJSONArray(key)
            return List(array.length()) { decode(array.getJSONArray(it)) }
        }
        return Journal(date,
            rows("lines") { Line(it.getLong(0), it.getLong(1), it.getString(2), it.getBoolean(3)) },
            rows("segments") { Segment(it.getString(0), it.getLong(1), it.getLong(2), it.getBoolean(3)) },
            rows("events") { Event(it.getLong(0), it.getString(1)) }, writer)
    }

    @Synchronized fun save(update: Journal) {
        val before = read(update.date)
        val day = before.merge(update)
        if (day == before) return
        val data = JSONObject()
            .put("lines", JSONArray(day.lines.map { JSONArray(listOf(it.start,it.end,it.text,it.call)) }))
            .put("segments", JSONArray(day.segments.map { JSONArray(listOf(it.id,it.start,it.end,it.call)) }))
            .put("events", JSONArray(day.events.map { JSONArray(listOf(it.at,it.type)) }))
        val tmp = root.resolve("writing.tmp")
        FileOutputStream(tmp).use { it.write(data.toString().toByteArray()); it.fd.sync() }
        Files.move(tmp.toPath(), root.resolve("${day.date}.json").toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    data class Hit(val date: LocalDate, val talk: Talk, val index: Int)
    fun search(query: String, limit: Int = 30) = sequence {
        val keyword = Keyword(query)
        for (date in days()) for (talk in read(date).talks.asReversed()) {
            val title = keyword.matches(talk.note.title) || keyword.matches(talk.note.gist)
            for (i in talk.lines.indices.reversed())
                if (keyword.matches(talk.lines[i].text) || (i == 0 && title)) yield(Hit(date, talk, i))
        }
    }.take(limit).toList()
}

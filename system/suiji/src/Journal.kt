package org.agentos.suiji

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

const val MIN = 60000L
const val DAY = 1440 * MIN
fun Long.local() = Instant.ofEpochMilli(this).atZone(ZoneId.systemDefault())
fun LocalDate.start() = atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
private val clock = DateTimeFormatter.ofPattern("HH:mm", java.util.Locale.ROOT)
fun Long.hm() = local().format(clock)

data class Line(val start: Long, val end: Long, val text: String, val call: Boolean = false,
                val segmentId: String? = null, val offsetMs: Long? = null,
                val model: String? = null, val modelVersion: String? = null,
                val audioState: String = "unknown", val speech: Boolean = false,
                val media: Boolean = false, val cleaned: Derived? = null, val corrected: Derived? = null, val modelMedia: Boolean=false) {
    val id by lazy {
        val data = "$start:$end:$call:$text".toByteArray()
        java.math.BigInteger(1,java.security.MessageDigest.getInstance("SHA-256").digest(data))
            .toString(16).padStart(64,'0')
    }
    val display get() = corrected ?: cleaned
    val background get() = media || modelMedia
    fun raw() = copy(cleaned=null,corrected=null)
}
data class Derived(val text: String, val model: String, val createdAt: Long, val prompt: String,
                   val rawId: String, val kind: String, val audioHash: String? = null,
                   val confidence: Double? = null)

data class Segment(val id: String, val start: Long, val end: Long, val call: Boolean = false, val speech: Boolean=false)
data class Event(val at: Long, val type: String)
data class Gap(val start: Long, val end: Long, val reason: String)
data class Note(val title: String, val gist: String, val citations: List<List<Int>>)
fun interface Writer { fun write(lines: List<Line>): Note }

object Extracts : Writer {
    override fun write(lines: List<Line>): Note {
        val words = lines.firstOrNull { it.text.count(Char::isLetterOrDigit) >= 4 } ?: lines.first()
        val range = "${lines.first().start.hm()}–${lines.last().end.hm()}"
        val excerpts = lines.indices.distinctBy { lines[it].text.trim() }.sortedByDescending { lines[it].text.length }.take(3).sorted()
        return Note("$range　${words.text.trim().take(16)}", "", excerpts.map { listOf(it) })
    }
}

data class Talk(val lines: List<Line>, val fragment: Boolean, val note: Note) {
    val start = lines.first().start
    val end = lines.last().end
    val call = lines.any { it.call }
}

data class Journal(val date: LocalDate, val lines: List<Line> = emptyList(),
                   val segments: List<Segment> = emptyList(), val events: List<Event> = emptyList(),
                   val writer: Writer = Extracts) {
    val talks by lazy { Cutting.talks(lines,writer) }
    val cards by lazy { talks.filterNot { it.fragment } }
    val spoken get() = cards.sumOf { it.end - it.start }
    val first get() = listOfNotNull(segments.firstOrNull()?.start, lines.firstOrNull()?.start,
        events.firstOrNull { it.type == "started" }?.at).minOrNull()?.coerceAtLeast(date.start())
    fun gaps(now: Long) = Cutting.gaps(segments, events, minOf(now, date.plusDays(1).start()))
    fun merge(other: Journal): Journal {
        require(date == other.date)
        return Journal(date,
            (lines + other.lines).groupBy { it.id }.values.map { versions ->
                // Legacy data can only be enriched by an exact source/time/text match.
                val first = versions.first()
                val latest = versions.last()
                when {
                    first.segmentId == null && latest.segmentId != null -> latest
                    first.segmentId != null && latest.segmentId == first.segmentId ->
                        first.copy(audioState=latest.audioState,media=first.media || latest.media,speech=first.speech || latest.speech)
                    else -> first
                }
            }.sortedBy { it.start },
            (segments + other.segments).distinctBy { it.id }.sortedBy { it.start },
            (events + other.events).distinct().sortedBy { it.at }, writer)
    }
}

object Cutting {
    fun talks(input: List<Line>, writer: Writer = Extracts): List<Talk> = buildList {
        val group = mutableListOf<Line>()
        fun close() {
            if (group.isEmpty()) return
            val lines = group.toList()
            val short = lines.all { it.background } || lines.size < 2 || lines.sumOf { it.text.count { c -> !c.isWhitespace() } } < 100
            add(Talk(lines, short, writer.write(lines)))
            group.clear()
        }
        for (line in input.sortedBy { it.start }) {
            if (line.text.isBlank() || line.end <= line.start) continue
            if (group.isNotEmpty() && (line.start - group.last().end >= 2 * MIN ||
                line.end - group.first().start > 90 * MIN || line.call != group.last().call)) close()
            group.add(line)
        }
        close()
    }

    fun gaps(segments: List<Segment>, events: List<Event>, until: Long): List<Gap> {
        val result = mutableListOf<Gap>()
        var open: Event? = null
        fun close(at: Long) {
            open?.let {
                if (at > it.at) result += Gap(it.at, at, when (it.type) {
                    "paused" -> "已暫停"
                    "stopped" -> "已停止"
                    "silenced" -> "麥克風被靜音"
                    else -> "收音中斷"
                })
            }
            open = null
        }
        for (e in events.sortedBy { it.at }) when (e.type) {
            "paused", "stopped" -> { close(e.at); open = e }
            "gap", "silenced" -> if (open == null) open = e
            "started", "resumed", "recovered", "unsilenced", "segmentOpened" -> close(e.at)
        }
        if (open?.type != "stopped") close(until)
        // Segment boundaries can drift by a few samples. Never label the unsealed tail missing.
        var through = 0L
        for (s in segments.sortedBy { it.start }) {
            if (!s.speech && through > 0 && s.start - through >= 1000 && result.none { it.start < s.start && it.end > through })
                result += Gap(through, s.start, "缺少錄音")
            through = if (s.speech) 0 else maxOf(through, s.end)
        }
        return result.sortedBy { it.start }
    }
}

class Keyword(raw: String) {
    private fun normalize(s: String) = s.filterNot(Char::isWhitespace).lowercase()
    private val q = normalize(raw)
    fun matches(text: String): Boolean {
        if (q.isEmpty()) return false
        val t = normalize(text)
        if (q in t) return true
        if (q.length < 3 || q.length > t.length + 1) return false
        for (start in 0..t.length - q.length + 1) {
            var i = 0
            while (i < q.length && start + i < t.length && t[start+i] == q[i]) i++
            val left = q.length - i
            if (left <= 1 || t.regionMatches(start+i, q, i+1, left-1) ||
                t.regionMatches(start+i+1, q, i+1, left-1) ||
                t.regionMatches(start+i+1, q, i, left)) return true
        }
        return false
    }
}

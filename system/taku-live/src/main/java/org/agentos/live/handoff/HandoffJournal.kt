package org.agentos.live.handoff

import java.io.File
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

/**
 * Why control moved, or did not. One line per transition, newest last. It never holds a pairing
 * code, a pin, a secret or the words of a handed-over task: lengths, short ids and reasons only.
 * The pure coordinator writes here without knowing Android. [attach] adds the file and logcat.
 */
internal class HandoffJournal(
    private val keep: Int = 300,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val ring = ArrayDeque<JSONObject>()
    private val listeners = CopyOnWriteArrayList<(JSONObject) -> Unit>()
    @Volatile private var out: ((String) -> Unit)? = null

    /** A null value is left out. Call from any thread. */
    fun note(kind: String, vararg fields: Pair<String, Any?>) {
        val event = JSONObject().put("at", Instant.ofEpochMilli(now()).toString()).put("kind", kind)
        for ((key, value) in fields) if (value != null) event.put(key, if (value is String) value.take(MAX_TEXT) else value)
        synchronized(ring) {
            ring.addLast(event)
            while (ring.size > keep) ring.removeFirst()
        }
        runCatching { out?.invoke(event.toString()) }
        for (listener in listeners) runCatching { listener(event) }
    }

    fun recent(count: Int = 30): JSONArray = JSONArray().apply {
        synchronized(ring) { ring.toList() }.takeLast(count).forEach { put(JSONObject(it.toString())) }
    }

    /** What a Live session copies into its own log while it runs. */
    fun listen(listener: (JSONObject) -> Unit): () -> Unit {
        listeners += listener
        return { listeners -= listener }
    }

    /** [print] is logcat. A full disk costs the file, not the session. */
    fun attach(directory: File, print: (String) -> Unit, executor: Executor = writer) {
        if (out != null) return
        val file = File(directory, FILE)
        out = { line ->
            runCatching { print(line) }
            executor.execute {
                runCatching {
                    directory.mkdirs()
                    if (file.length() > MAX_BYTES) {
                        val old = File(directory, OLD)
                        old.delete()
                        file.renameTo(old)
                    }
                    file.appendText(line + "\n")
                }
            }
        }
    }

    companion object {
        const val FILE = "handoff.jsonl"
        const val OLD = "handoff.1.jsonl"
        const val MAX_BYTES = 512_000L
        private const val MAX_TEXT = 120
        private val writer by lazy {
            Executors.newSingleThreadExecutor { Thread(it, "Handoff journal").apply { isDaemon = true } }
        }

        /** The one this phone's own endpoint writes. Tests give each node its own. */
        val device = HandoffJournal()

        /** Enough to tell two peers apart, never a whole identifier. */
        fun short(id: String?): String? = id?.takeIf { it.isNotEmpty() }?.let { if (it == MAC_ID) it else it.take(4) }
    }
}

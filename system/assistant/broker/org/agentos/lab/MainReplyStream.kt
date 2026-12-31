package org.agentos.lab

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.security.MessageDigest

/**
 * Reads the main model's framed replies: the data records of a turn that needs them, and every reply saved
 * while Chat still drew JSON layouts. Those keep their facts and text; what only described a layout (element
 * records, a preset's own drawing) is read past. No device, model, settings or storage access.
 */
internal class MainReplyStream(
    threadId: String,
    turnId: String,
    anchorOrdinal: Int,
    anchorHash: String
) {
    private enum class Frame { Probe, Plain, Records }
    internal enum class Prefix { Pending, Plain, Header, Invalid, Unsupported }
    private class LimitExceeded : IllegalArgumentException()
    private var frame = Frame.Probe
    private val line = StringBuilder()
    private var total = 0
    private var count = 0
    private val records = ArrayList<String>()
    // Claims stay local to the parser. Only the session knows what was actually supplied.
    internal var memoryIds: List<String> = emptyList()
        private set
    private var sealed = false
    private var terminal = false
    private var phase = "streaming"
    private var code: String? = null
    /** Why the reply failed, for a record the contract refused: which record and the field the validator named. */
    private var detail: String? = null
    private val id = "reply-" + hash("$threadId\n$turnId\n$anchorOrdinal").take(32)
    private val provenance = JSONObject().put("kind", "primary-assistant-reply").put("threadId", threadId).put("turnId", turnId)
        .put("anchorOrdinal", anchorOrdinal).put("anchorHash", anchorHash).put("sourceItemIds", JSONArray())
        .put("contractHash", UiCardRequest.CONTRACT_HASH)
    private var request = JSONObject().put("version", 2).put("key", id).put("mode", "card")
        .put("title", "").put("summary", "").put("blocks", JSONArray()).put("actions", JSONArray())
    private var fallbackText: String? = null
    private var revision = 0
    private var published: JSONObject? = null

    fun isPlain(): Boolean = frame == Frame.Plain
    fun isFramed(): Boolean = frame == Frame.Records
    fun snapshot(): JSONObject? = published?.let(::copy)
    fun snapshotRevision(): Int = revision
    fun replyId(): String = id
    fun hasSource(): Boolean = total > 0

    fun sources(ids: JSONArray) {
        if (canonical(ids) == canonical(provenance.getJSONArray("sourceItemIds"))) return
        val previous = provenance.getJSONArray("sourceItemIds")
        provenance.put("sourceItemIds", JSONArray(ids.toString()))
        if (published != null && snapshotValue(phase).toString().length > MAX_SNAPSHOT - 128) {
            provenance.put("sourceItemIds", previous)
            fail("REPLY_LIMIT_EXCEEDED")
        } else if (published != null) publish()
    }

    fun push(delta: String) {
        if (terminal || frame == Frame.Plain || delta.isEmpty()) return
        if (delta.length > MAX_SOURCE - total) {
            val probe = (line.toString() + delta.take(MAX_LINE)).take(MAX_LINE)
            if (frame == Frame.Probe && prefix(probe, true) == Prefix.Plain) frame = Frame.Plain
            else fail("REPLY_LIMIT_EXCEEDED")
            return
        }
        total += delta.length
        for (c in delta) {
            if (terminal || frame == Frame.Plain) break
            if (frame == Frame.Probe) {
                if (line.length == MAX_LINE) {
                    if (prefix(line.toString(), true) == Prefix.Plain) frame = Frame.Plain else fail("REPLY_LIMIT_EXCEEDED")
                    break
                }
                line.append(c)
                if (c == '\n' || line.length <= HEADER.length + 3) advanceProbe(false)
            } else if (c == '\n') {
                val text = line.toString()
                line.setLength(0)
                accept(text)
            } else {
                if (line.length == MAX_LINE) { fail("REPLY_LIMIT_EXCEEDED"); break }
                line.append(c)
            }
        }
    }

    private fun advanceProbe(ended: Boolean) {
        when (prefix(line.toString(), ended)) {
            Prefix.Pending -> Unit
            Prefix.Plain -> { frame = Frame.Plain; line.setLength(0) }
            Prefix.Header -> { frame = Frame.Records; line.setLength(0) }
            Prefix.Invalid -> fail("INVALID_REPLY_FRAME")
            Prefix.Unsupported -> fail("UNSUPPORTED_REPLY_VERSION")
        }
    }

    fun finish(status: String) {
        if (terminal || frame == Frame.Plain) return
        if (frame == Frame.Probe) {
            advanceProbe(true)
            if (terminal || frame == Frame.Plain) return
        }
        if (status != "completed") { fail(if (status == "interrupted" || status == "cancelled") "TURN_INTERRUPTED" else "TURN_FAILED"); return }
        if (line.isNotEmpty()) {
            val last = line.toString()
            line.setLength(0)
            try { StrictReplyJson(last).check() } catch (_: Exception) { fail("INCOMPLETE_REPLY"); return }
            accept(last)
        }
        if (terminal) return
        if (!sealed) { fail("INCOMPLETE_REPLY"); return }
        phase = "completed"
        terminal = true
        publish()
    }

    @JvmOverloads
    fun fail(reason: String, cause: String? = null) {
        if (terminal && (phase != "completed" || reason != "SOURCE_CHANGED")) return
        if (frame == Frame.Plain || frame == Frame.Probe && total == 0 && reason in setOf("TURN_INTERRUPTED", "USER_ANCHOR_CHANGED", "RUNTIME_LOST")) return
        frame = Frame.Records
        terminal = true
        phase = if (reason in setOf("TURN_INTERRUPTED", "USER_ANCHOR_CHANGED", "RUNTIME_LOST")) "interrupted" else "failed"
        code = reason
        detail = cause?.replace(Regex("\\p{Cntrl}+"), " ")?.trim()?.take(DETAIL_CHARS)?.ifEmpty { null }
        // Include the failure detail in the size check before publishing recovered text.
        if (fallbackText != null && snapshotValue(phase).toString().length > MAX_SNAPSHOT - 128) fallbackText = null
        publish()
    }

    private fun accept(text: String) {
        if (terminal) return
        var recordType = "unknown"
        var body: String? = null
        try {
            require(text.isNotBlank())
            StrictReplyJson(text).check()
            val record = JSONObject(text)
            val n = record.opt("n")
            require(n is Number && n.toDouble() == n.toInt().toDouble() && n.toInt() > 0)
            val number = n.toInt()
            val serialized = canonical(record)
            if (number <= records.size) {
                if (records[number - 1] != serialized) fail("RECORD_SEQUENCE_CONFLICT")
                return
            }
            if (number != records.size + 1) { fail("RECORD_SEQUENCE_CONFLICT"); return }
            if (sealed) { fail("INVALID_REPLY_RECORD"); return }
            if (++count > MAX_RECORDS) { fail("REPLY_LIMIT_EXCEEDED"); return }
            val next = copy(request)
            val type = record.getString("type")
            recordType = type.takeIf { it in RECORD_TYPES } ?: "unknown"
            // A missing begin uses the initial card defaults. Keep the original sequence for replays.
            val content = type == "preset" || type == "block"
            require(number > 1 || type == "begin" || content)
            if (content) body = record.opt("text") as? String
            when (type) {
                "begin" -> {
                    exact(record, setOf("n", "type", "catalogVersion", "mode", "title", "summary", "pending"))
                    require(number == 1 && record.getString("catalogVersion") == CATALOG_VERSION)
                    require(record.getString("mode") in setOf("card", "panel"))
                    next.put("mode", record.getString("mode"))
                    card(record, next)
                }
                "preset" -> {
                    // A card held one preset; a Panel up to six, and neither anything composed.
                    val blocks = next.getJSONArray("blocks")
                    if (next.getString("mode") == "panel") require(blocks.length() < 6 && (0 until blocks.length()).all { blocks.getJSONObject(it).getString("kind") == "preset" })
                    else require(blocks.length() == 0 && next.getJSONArray("actions").length() == 0)
                    preset(record, next)
                }
                "card" -> {
                    exact(record, setOf("n", "type", "title", "summary", "pending"))
                    require(record.has("title") || record.has("summary"))
                    card(record, next)
                }
                "block" -> {
                    require(!hasPreset(next))
                    exact(record, setOf("n", "type", "id", "kind", "title", "text", "value", "image", "url", "items", "config", "pending"))
                    val blockId = identity(record.getString("id"))
                    val blocks = next.getJSONArray("blocks")
                    val old = find(blocks, blockId)
                    val block = old ?: emptyBlock(blockId, record.getString("kind"))
                    // A preset is only ever a preset record; a composed block is laid out as itself.
                    require(block.getString("kind") != "preset")
                    if (old == null) {
                        if (blocks.length() >= 8) throw LimitExceeded()
                        if (block.getString("kind") in setOf("metric", "progress", "input")) require(record.has("value"))
                        if (block.getString("kind") == "input") require(record.optJSONObject("config")?.has("editor") == true)
                        blocks.put(block)
                    } else {
                        if (record.has("kind")) require(record.getString("kind") == old.getString("kind"))
                        if (record.has("value")) require(record.getJSONObject("value").getString("type") == old.getJSONObject("value").getString("type"))
                        if (record.has("config")) require(canonical(record.getJSONObject("config")) == canonical(old.getJSONObject("config")))
                    }
                    merge(block, record, setOf("n", "type", "pending", "items"))
                    val supplied = record.optJSONArray("items")
                    if (supplied != null) {
                        val seen = HashSet<String>()
                        for (i in 0 until supplied.length()) {
                            val item = supplied.getJSONObject(i)
                            require(seen.add(item.getString("id")))
                            mergeItem(block, item)
                        }
                    }
                }
                "item" -> {
                    require(!hasPreset(next))
                    exact(record, setOf("n", "type", "blockId", "id", "label", "detail", "value", "image", "url", "icon", "pending"))
                    mergeItem(find(next.getJSONArray("blocks"), record.getString("blockId")) ?: error("missing parent"), record)
                }
                "action" -> {
                    require(!hasPreset(next))
                    exact(record, setOf("n", "type", "id", "label", "reply", "style"))
                    val actionId = identity(record.getString("id"))
                    val actions = next.getJSONArray("actions")
                    val action = find(actions, actionId) ?: JSONObject().put("id", actionId).also {
                        if (actions.length() >= 32) throw LimitExceeded()
                        require(record.has("label") && record.has("reply") && record.has("style"))
                        actions.put(it)
                    }
                    merge(action, record, setOf("n", "type"))
                }
                // Where a saved reply had put its blocks. Nothing draws that any more.
                "element" -> require(!hasPreset(next))
                "done" -> {
                    exact(record, setOf("n", "type", "memoryIds"))
                    val ids = record.optJSONArray("memoryIds")
                    if (ids != null && ids.length() in 1..2) {
                        memoryIds = (0 until ids.length()).mapNotNull { ids.opt(it) as? String }.distinct()
                    }
                }
                else -> error("unknown record")
            }
            validateRequest(next)
            if (type == "done") require(next.getJSONArray("blocks").length() > 0 && readable(next).isNotBlank())
            val previousRequest = request
            request = next
            // Reserve terminal lifecycle metadata and revision digits inside the persisted record bound.
            if (snapshotValue(phase).toString().length > MAX_SNAPSHOT - 128) {
                request = previousRequest
                fail("REPLY_LIMIT_EXCEEDED")
                return
            }
            records.add(serialized)
            if (type == "done") { sealed = true; phase = "sealed" }
            publish()
        } catch (error: Exception) {
            if (error !is LimitExceeded && body != null && published?.optJSONObject("card") == null) recoverText(body)
            fail(if (error is LimitExceeded) "REPLY_LIMIT_EXCEEDED" else "INVALID_REPLY_RECORD",
                "record ${records.size + 1} ($recordType): ${failureReason(error)}")
        }
    }

    // JSON and date libraries can include rejected values in their exception messages. Only
    // publish our own field diagnostics and contract rules, never the library's raw message.
    private fun failureReason(error: Exception): String {
        if (error is LimitExceeded) return "reply limit exceeded"
        if (error.javaClass == IllegalArgumentException::class.java) {
            val reason = error.message.orEmpty()
            if (reason.endsWith(" is not an allowed field")) return "unexpected field"
            if (reason.startsWith("request.") || reason.startsWith("preset.")) return reason
        }
        return "missing or invalid field"
    }

    /** Only the display string from a complete, in-sequence record can supplement a failed reply. */
    private fun recoverText(text: String) {
        // Only complete trailing receipts can name apps. Removing one can expose another.
        val prose = stripRecords(text).lines().filterNot { REPLY_HEADER_LINE.matches(it.trim()) }
            .dropLastWhile {
                val line = it.trimEnd { c -> c.isWhitespace() || c == '\uFEFF' }
                line.isEmpty() || RECEIPT_LINE.matches(line)
            }.joinToString("\n").trimEnd()
        if (prose.isBlank()) return
        val prefix = readable(request)
        fallbackText = if (prefix.isBlank()) prose else "$prefix\n$prose"
    }

    /** Embedded records can span lines or follow ordinary prose. Scan one bounded object at a time. */
    private fun stripRecords(text: String): String = buildString {
        var from = 0
        var inFrame = false
        while (from < text.length) {
            val start = text.indexOf('{', from)
            if (start < 0) break
            val before = text.substring(from, start)
            append(before)
            val end = objectBoundary(text, start)
            val candidate = text.substring(start, end)
            val header = REPLY_HEADER_LINE.matches(before.trimEnd().substringAfterLast('\n').trimStart())
            val framed = header || (inFrame && before.isBlank())
            val type = embeddedRecordType(candidate, framed)
            // A header can introduce several unnumbered records. Stop at prose, ordinary JSON or done.
            inFrame = framed && type != null && type != "done"
            from = end
            if (!header && type == null) append(candidate)
            else if (isEmpty() || last() == '\n') {
                if (text.startsWith("\r\n", end)) from += 2
                else if (text.getOrNull(end) == '\n') from++
            }
        }
        append(text, from, text.length)
    }

    // Inspect one object at a time: a row's type and its container's n are unrelated.
    private fun embeddedRecordType(text: String, framed: Boolean): String? {
        val record = try {
            StrictReplyJson(text).check()
            JSONObject(text)
        } catch (_: Exception) {
            // Truncated or malformed records cannot be inspected structurally.
            val type = RECORD_TYPE.find(text)?.groupValues?.get(1) ?: return null
            return type.takeIf { framed || "\"n\"" in text || "\"catalogVersion\"" in text ||
                (type == "action" && "\"id\"" in text && "\"reply\"" in text) }
        }
        val type = record.optString("type")
        if (type !in RECORD_TYPES) return null
        return type.takeIf { framed || record.has("n") ||
            (type == "begin" && record.has("catalogVersion")) ||
            (type == "action" && record.has("id") && record.has("reply")) }
    }

    // A malformed multiline object can still contain action fields. Keep it together even if
    // validation fails, and treat a truncated object as extending to the end of the text.
    private fun objectBoundary(text: String, start: Int): Int {
        var depth = 0
        var quoted = false
        var i = start
        while (i < text.length) {
            when (text[i++]) {
                '\\' -> if (quoted) i++
                '"' -> quoted = !quoted
                '{' -> if (!quoted) depth++
                '}' -> if (!quoted && --depth == 0) return i
            }
        }
        return text.length
    }

    /** A saved preset keeps its data under the name it was sent with; [readable] tells it in lines of text. */
    private fun preset(record: JSONObject, next: JSONObject) {
        exact(record, setOf("n", "type", "id", "preset", "text", "data", "actions", "span"))
        val blockId = identity(record.getString("id"))
        val text = record.opt("text") ?: ""
        require(text is String) { "preset.text must be a string" }
        val data = requireNotNull(record.optJSONObject("data")) { "preset.data must be an object" }
        val blocks = next.getJSONArray("blocks")
        require(find(blocks, blockId) == null)
        blocks.put(emptyBlock(blockId, "preset").put("text", text).put("config", JSONObject().put("preset", record.getString("preset"))).put("data", data))
        require(!record.has("actions") || record.opt("actions") is JSONArray) { "preset.actions must be an array" }
        val supplied = record.optJSONArray("actions") ?: return
        if (supplied.length() > 3) throw LimitExceeded()
        for (i in 0 until supplied.length()) {
            val action = requireNotNull(supplied.optJSONObject(i)) { "preset.actions[$i] must be an object" }
            exact(action, setOf("id", "label", "reply", "style"))
            for (key in arrayOf("id", "label", "reply", "style")) {
                require(action.opt(key) is String) { "preset.actions[$i].$key must be a string" }
            }
            require(find(next.getJSONArray("actions"), identity(action.getString("id"))) == null)
            next.getJSONArray("actions").put(copy(action))
        }
    }

    private fun card(record: JSONObject, next: JSONObject) {
        for (key in arrayOf("title", "summary")) if (record.has(key)) next.put(key, record.get(key))
    }

    private fun mergeItem(block: JSONObject, record: JSONObject) {
        exact(record, setOf("n", "type", "blockId", "id", "label", "detail", "value", "image", "url", "icon", "pending"))
        val itemId = identity(record.getString("id"))
        val items = block.getJSONArray("items")
        val old = find(items, itemId)
        val item = old ?: emptyItem(itemId).also {
            if (items.length() >= 20) throw LimitExceeded()
            require(record.has("label"))
            items.put(it)
        }
        if (old != null && record.has("value") && meaningful(old.getJSONObject("value"))) require(record.getJSONObject("value").getString("type") == old.getJSONObject("value").getString("type"))
        merge(item, record, setOf("n", "type", "blockId", "pending"))
    }

    private fun validateRequest(value: JSONObject) {
        val schema = UiCardRequest.schema()
        for (key in arrayOf("version", "key", "mode", "title", "summary", "actions")) UiCardRequest.validateSchema(value.get(key), schema.getJSONObject(key), "request.$key")
        if (value.getJSONArray("blocks").length() > 0) {
            UiCardRequest.validateSchema(value.getJSONArray("blocks"), schema.getJSONObject("blocks"), "request.blocks")
            UiCardRequest.validate(value)
        }
    }

    private fun publish() {
        val value = snapshotValue(phase)
        val prior = published
        if (prior != null && canonical(copy(prior).put("revision", 0)) == canonical(value)) return
        value.put("revision", ++revision)
        published = value
    }

    private fun snapshotValue(currentPhase: String): JSONObject {
        val lifecycle = JSONObject().put("phase", currentPhase)
        if (code != null) lifecycle.put("code", code)
        if (detail != null) lifecycle.put("detail", detail)
        val value = JSONObject().put("schema", "taku.main-reply/1").put("id", id).put("key", id).put("revision", 0)
            .put("readableText", fallbackText ?: readable(request)).put("provenance", copy(provenance)).put("lifecycle", lifecycle).put("card", JSONObject.NULL)
        if (request.getJSONArray("blocks").length() > 0) value.put("card", JSONObject().put("request", copy(request)))
        return value
    }

    companion object {
        /** At most this much of a failure's cause is kept with the reply ([detail]). */
        const val DETAIL_CHARS = 300
        private val RECORD_TYPES = setOf("begin", "card", "block", "item", "action", "element", "preset", "done")
        private val RECORD_TYPE = Regex("\"type\"\\s*:\\s*\"(begin|card|block|item|action|element|preset|done)\"")
        private val RECORD_NUMBER = Regex("\"n\"\\s*:\\s*[1-9][0-9]*")
        private val REPLY_HEADER_LINE = Regex("""@taku\.reply(?:/[0-9]+)?""")
        // Match the standalone line formats in localAppReply.ts and appReply.ts.
        private val RECEIPT_LINE = Regex(
            """taku-menu-app:org\.agentos\.localapp\.menu\.m[0-9a-f]{32}|""" +
            """taku-figurine-app:org\.agentos\.localapp\.figurine\.f[0-9a-f]{32}|""" +
            """taku-web-app:[a-z][a-z0-9-]{0,47}@[0-9a-f]{64}"""
        )
        internal fun prefix(text: String, ended: Boolean): Prefix {
            val probe = text.trimStart()
            if (probe.isEmpty()) return if (ended) Prefix.Plain else Prefix.Pending
            if (probe.startsWith("@taku.reply")) {
                if (!probe.contains('\n') && !ended) return Prefix.Pending
                val header = probe.substringBefore('\n').trimEnd()
                if (header != HEADER && header.startsWith("@taku.reply/")) return Prefix.Unsupported
                return if (text.startsWith(HEADER + "\n")) Prefix.Header else Prefix.Invalid
            }
            if (HEADER.startsWith(probe)) return if (ended) Prefix.Plain else Prefix.Pending
            if (probe.startsWith("```") || "```".startsWith(probe)) {
                if (probe.removePrefix("```").trimStart().startsWith("@taku.reply")) return Prefix.Invalid
                if (!probe.contains('\n')) return if (ended) Prefix.Plain else Prefix.Pending
                val body = probe.substringAfter('\n').trimStart()
                if (body.startsWith("@taku.reply") || primaryRecord(body.substringBefore('\n'))) return Prefix.Invalid
                if (body.isEmpty() || HEADER.startsWith(body) || body.startsWith("{") && !body.contains('\n')) return if (ended) Prefix.Plain else Prefix.Pending
                return Prefix.Plain
            }
            if (probe.startsWith("{")) {
                if (primaryRecord(probe.substringBefore('\n'))) return Prefix.Invalid
                return if (ended || probe.contains('\n')) Prefix.Plain else Prefix.Pending
            }
            return Prefix.Plain
        }

        private fun primaryRecord(text: String): Boolean {
            if (!text.startsWith("{")) return false
            try {
                val record = JSONObject(text)
                val type = record.optString("type")
                return type in RECORD_TYPES && (record.opt("n") is Number || type == "begin" && record.has("catalogVersion"))
            } catch (_: Exception) {
                return RECORD_TYPE.containsMatchIn(text) && (RECORD_NUMBER.containsMatchIn(text) || text.contains("\"catalogVersion\""))
            }
        }
        const val HEADER = "@taku.reply/1"
        const val CATALOG_VERSION = "taku-chat-feed-1"
        const val MAX_SOURCE = 262144
        const val MAX_LINE = 16384
        const val MAX_RECORDS = 4096
        const val MAX_SNAPSHOT = 128000
        private val LEAD = listOf("title", "name", "airline", "brand", "home", "city", "app", "heading", "label", "day", "time")
        private val QUIET = setOf("id", "icon", "image", "airlineIcon", "brandIcon", "sourceIcons", "recommended", "selected")
        private fun hasPreset(request: JSONObject): Boolean {
            val blocks = request.getJSONArray("blocks")
            return (0 until blocks.length()).any { blocks.getJSONObject(it).getString("kind") == "preset" }
        }
        /** A preset's data as lines for copy, search and history: one line per object's own text. */
        private fun presetLines(value: Any?, into: MutableList<String>) {
            when (value) {
                is JSONObject -> {
                    // org.json keeps no field order: names lead, then the rest sorted, so the text is stable.
                    val own = keys(value).sortedWith(compareBy({ LEAD.indexOf(it).let { i -> if (i < 0) LEAD.size else i } }, { it })).filter { it !in QUIET }.mapNotNull { key -> when (val v = value.opt(key)) { is String -> v.takeIf { it.isNotBlank() }; is Number -> canonical(v); else -> null } }
                    if (own.isNotEmpty()) into.add(own.joinToString(" · "))
                    for (key in keys(value).sorted()) if (key !in QUIET) { val v = value.get(key); if (v is JSONObject || v is JSONArray) presetLines(v, into) }
                }
                is JSONArray -> for (i in 0 until value.length()) presetLines(value.get(i), into)
            }
        }
        internal fun copy(value: JSONObject) = JSONObject(value.toString())
        internal fun keys(value: JSONObject): List<String> = value.keys().asSequence().toList()
        internal fun hash(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
        internal fun canonical(value: Any?): String = when (value) {
            null, JSONObject.NULL -> "null"
            is JSONObject -> keys(value).sorted().joinToString(",", "{", "}") { quote(it) + ":" + canonical(value.get(it)) }
            is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
            is String -> quote(value)
            is Number -> {
                val number = value.toDouble()
                require(number.isFinite())
                if (number == 0.0) "0" else {
                    val decimal = BigDecimal(value.toString()).stripTrailingZeros()
                    if (Math.abs(number) >= 1e21 || Math.abs(number) < 1e-6) decimal.toString().replace('E', 'e') else decimal.toPlainString()
                }
            }
            else -> value.toString()
        }
        private fun quote(text: String): String {
            val result = StringBuilder(text.length + 2).append('"')
            for (i in text.indices) {
                val c = text[i]
                when (c) {
                    '"', '\\' -> result.append('\\').append(c)
                    '\b' -> result.append("\\b")
                    '\u000c' -> result.append("\\f")
                    '\n' -> result.append("\\n")
                    '\r' -> result.append("\\r")
                    '\t' -> result.append("\\t")
                    else -> {
                        val unpaired = Character.isSurrogate(c) && !(Character.isHighSurrogate(c) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1]) || Character.isLowSurrogate(c) && i > 0 && Character.isHighSurrogate(text[i - 1]))
                        if (c < ' ' || unpaired) result.append("\\u").append(c.code.toString(16).padStart(4, '0')) else result.append(c)
                    }
                }
            }
            return result.append('"').toString()
        }
        private fun identity(id: String): String { require(id.matches(Regex("[a-z0-9-]{1,64}"))); return id }
        private fun exact(value: JSONObject, allowed: Set<String>) { require(keys(value).all { it in allowed }) }
        private fun merge(target: JSONObject, source: JSONObject, excluded: Set<String>) { for (key in keys(source)) if (key !in excluded) target.put(key, source.get(key)) }
        internal fun find(array: JSONArray, id: String): JSONObject? { for (i in 0 until array.length()) if (array.getJSONObject(i).optString("id") == id) return array.getJSONObject(i); return null }
        private fun unknown() = JSONObject().put("type", "text").put("value", JSONObject.NULL)
        private fun emptyBlock(id: String, kind: String) = JSONObject().put("id", id).put("kind", kind).put("title", "").put("text", "")
            .put("value", unknown()).put("image", "").put("url", "").put("items", JSONArray()).put("config", JSONObject())
        private fun emptyItem(id: String) = JSONObject().put("id", id).put("label", "").put("detail", "").put("value", unknown()).put("image", "").put("url", "").put("icon", "")
        private fun meaningful(value: Any?): Boolean = when (value) {
            null, JSONObject.NULL -> false
            is String -> value.isNotBlank()
            is JSONArray -> value.length() > 0
            is JSONObject -> if (value.has("type") && value.has("value")) meaningful(value.opt("value")) else value.length() > 0
            else -> true
        }
        @JvmStatic fun readable(request: JSONObject): String {
            val lines = ArrayList<String>()
            fun text(value: JSONObject, key: String) { if (!value.isNull(key) && value.optString(key).isNotBlank()) lines.add(value.getString(key)) }
            fun scalar(value: JSONObject) {
                if (value.isNull("value")) return
                val raw = value.get("value")
                val rendered = when (value.getString("type")) {
                    "money" -> BigDecimal(raw.toString()).movePointLeft(value.getInt("scale")).setScale(value.getInt("scale")).toPlainString() + " " + value.getString("currency")
                    "instant" -> raw.toString() + " [" + value.getString("timeZone") + "]"
                    "duration" -> canonical(raw) + " ms"
                    "number" -> canonical(raw)
                    else -> raw.toString()
                }
                if (rendered.isNotBlank()) lines.add(rendered + if (value.optString("unit").isNotBlank()) " " + value.getString("unit") else "")
            }
            text(request, "title"); text(request, "summary")
            val blocks = request.getJSONArray("blocks")
            for (i in 0 until blocks.length()) {
                val block = blocks.getJSONObject(i)
                text(block, "title"); text(block, "text"); scalar(block.getJSONObject("value")); text(block, "url"); text(block, "image")
                if (block.has("data")) presetLines(block.get("data"), lines)
                val items = block.getJSONArray("items")
                for (j in 0 until items.length()) {
                    val item = items.getJSONObject(j)
                    text(item, "label"); text(item, "detail"); scalar(item.getJSONObject("value")); text(item, "url"); text(item, "image")
                }
            }
            val actions = request.getJSONArray("actions")
            for (i in 0 until actions.length()) text(actions.getJSONObject(i), "label")
            return lines.joinToString("\n")
        }
    }
}

/** org.json is lenient. Reject extensions and duplicate decoded keys before constructing records. */
private class StrictReplyJson(private val text: String) {
    private var at = 0
    fun check() { space(); require(at < text.length && text[at] == '{'); value(0); space(); require(at == text.length) }
    private fun value(depth: Int) {
        require(depth <= 32)
        space(); require(at < text.length)
        val c = text[at++]
        if (c == '{' || c == '[') {
            val end = if (c == '{') '}' else ']'
            val fields = if (c == '{') HashSet<String>() else null
            space(); if (take(end)) return
            while (true) {
                if (fields != null) {
                    space(); val start = at; string()
                    require(fields.add(JSONArray("[" + text.substring(start, at) + "]").getString(0)))
                    space(); require(take(':'))
                }
                value(depth + 1); space(); if (take(end)) return; require(take(','))
            }
        }
        if (c == '"') { at--; string(); return }
        if (c == 't' && literal("rue") || c == 'f' && literal("alse") || c == 'n' && literal("ull")) return
        at--; val start = at
        while (at < text.length && text[at] in "0123456789+-.eE") at++
        require(text.substring(start, at).matches(Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")))
    }
    private fun string() {
        require(take('"'))
        while (at < text.length) {
            val c = text[at++]
            if (c == '"') return
            require(c >= ' ')
            if (c == '\\') {
                require(at < text.length)
                val escape = text[at++]
                if (escape == 'u') repeat(4) { require(at < text.length && text[at++] in "0123456789abcdefABCDEF") }
                else require(escape in "\"\\/bfnrt")
            }
        }
        error("unterminated string")
    }
    private fun literal(suffix: String): Boolean { if (!text.startsWith(suffix, at)) return false; at += suffix.length; return true }
    private fun take(c: Char): Boolean { if (at == text.length || text[at] != c) return false; at++; return true }
    private fun space() { while (at < text.length && text[at] in " \t\r\n") at++ }
}

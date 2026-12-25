package org.agentos.lab

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.security.MessageDigest

/** The main model's bounded reply protocol. No device, model, settings or storage access. */
internal class MainReplyStream(
    private val contract: JSONObject,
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
        .put("contractHash", contract.getString("contractHash"))
    private var request = JSONObject().put("version", 2).put("key", id).put("mode", "card")
        .put("title", "").put("summary", "").put("blocks", JSONArray()).put("actions", JSONArray())
    private var fields = JSONObject().put("title", "absent").put("summary", "absent").put("body", "absent").put("actions", "absent")
    private var elements = JSONObject()
    private var parents = LinkedHashMap<String, String?>()
    private var root: String? = null
    /** The tree the card shows, chosen once per accepted record (see [view]). */
    private var shown: Pair<String, JSONObject>? = null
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
        settle(fields, true)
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
            val readiness = copy(fields)
            val nodes = copy(elements)
            val ancestry = LinkedHashMap(parents)
            var nextRoot = root
            val type = record.getString("type")
            recordType = type.takeIf { it in RECORD_TYPES } ?: "unknown"
            // A missing begin uses the initial card defaults. Keep the original sequence for replays.
            val content = type == "preset" || type == "block"
            require(number > 1 || type == "begin" || content)
            if (content) body = record.opt("text") as? String
            when (type) {
                "begin" -> {
                    exact(record, setOf("n", "type", "catalogVersion", "mode", "title", "summary", "pending"))
                    require(number == 1 && record.getString("catalogVersion") == contract.getString("catalogVersion"))
                    require(record.getString("mode") in setOf("card", "panel"))
                    next.put("mode", record.getString("mode"))
                    card(record, next, readiness)
                }
                "preset" -> {
                    // A card holds one preset; a Panel holds up to six modules and nothing composed.
                    val panel = next.getString("mode") == "panel"
                    val modules = (0 until next.getJSONArray("blocks").length()).count { next.getJSONArray("blocks").getJSONObject(it).getString("kind") == "preset" }
                    if (panel) require(modules == keys(nodes).count { it.startsWith("module-") } && modules < 6 && keys(nodes).all { it == "root" || it.startsWith("module-") || it.startsWith("action-") })
                    else require(keys(nodes).isEmpty() && next.getJSONArray("blocks").length() == 0 && next.getJSONArray("actions").length() == 0)
                    nextRoot = preset(record, next, readiness, nodes, ancestry, panel)
                }
                "card" -> {
                    exact(record, setOf("n", "type", "title", "summary", "pending"))
                    require(record.has("title") || record.has("summary"))
                    card(record, next, readiness)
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
                            mergeItem(block, item, readiness)
                        }
                    }
                    readiness(record, block, "blocks/$blockId/", BLOCK_FIELDS, readiness, old == null)
                    readiness.put("body", "ready")
                }
                "item" -> {
                    require(!hasPreset(next))
                    exact(record, setOf("n", "type", "blockId", "id", "label", "detail", "value", "image", "url", "icon", "pending"))
                    mergeItem(find(next.getJSONArray("blocks"), record.getString("blockId")) ?: error("missing parent"), record, readiness)
                    readiness.put("body", "ready")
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
                    readiness.put("actions", "ready")
                }
                "element" -> {
                    require(!hasPreset(next))
                    exact(record, setOf("n", "type", "id", "parent", "component", "props", "on"))
                    val nodeId = identity(record.getString("id"))
                    require(record.has("parent"))
                    val parent = if (record.isNull("parent")) null else identity(record.getString("parent"))
                    val component = record.getString("component")
                    val definition = contract.getJSONObject("components").getJSONObject(component)
                    val node = JSONObject().put("type", component).put("props", record.getJSONObject("props")).put("children", JSONArray())
                    if (record.has("on")) node.put("on", record.getJSONObject("on"))
                    if (nodes.has(nodeId)) {
                        val previous = copy(nodes.getJSONObject(nodeId)).put("children", JSONArray())
                        require(ancestry[nodeId] == parent && canonical(previous) == canonical(node))
                    } else {
                        if (nodes.length() >= 96) throw LimitExceeded()
                        if (parent == null) {
                            require(nextRoot == null && component == "Card")
                            nextRoot = nodeId
                        } else {
                            require(component != "Card" && nodes.has(parent))
                            val parentNode = nodes.getJSONObject(parent)
                            require(contract.getJSONObject("components").getJSONObject(parentNode.getString("type")).getBoolean("children"))
                            var depth = 1
                            var cursor: String? = parent
                            while (cursor != null) { depth++; cursor = ancestry[cursor] }
                            if (depth > 32) throw LimitExceeded()
                            parentNode.getJSONArray("children").put(nodeId)
                        }
                        require(definition.has("props"))
                        nodes.put(nodeId, node)
                        ancestry[nodeId] = parent
                    }
                }
                "done" -> {
                    exact(record, setOf("n", "type", "memoryIds"))
                    val ids = record.optJSONArray("memoryIds")
                    if (ids != null && ids.length() in 1..2) {
                        memoryIds = (0 until ids.length()).mapNotNull { ids.opt(it) as? String }.distinct()
                    }
                    settle(readiness, false)
                }
                else -> error("unknown record")
            }
            validateRequest(next)
            // The model's own elements (or a preset's) are checked as they arrive; the tree shown
            // is chosen once, and an automatic layout is checked like any other.
            if (nodes.length() > 0) validateView(next, nodes, false)
            val tree = view(next, nodes, nextRoot)
            if (tree != null && tree.second !== nodes) validateView(next, tree.second, false)
            if (type == "done") {
                require(tree != null && useful(next) && next.getJSONArray("blocks").length() > 0)
                validateView(next, tree.second, true)
            }
            val previousRequest = request
            val previousFields = fields
            val previousElements = elements
            val previousParents = parents
            val previousRoot = root
            val previousShown = shown
            request = next; fields = readiness; elements = nodes; parents = ancestry; root = nextRoot; shown = tree
            // Reserve terminal lifecycle metadata and revision digits inside the persisted record bound.
            if (snapshotValue(phase).toString().length > MAX_SNAPSHOT - 128) {
                request = previousRequest; fields = previousFields; elements = previousElements; parents = previousParents; root = previousRoot; shown = previousShown
                fail("REPLY_LIMIT_EXCEEDED")
                return
            }
            records.add(serialized)
            if (type == "done") { sealed = true; phase = "sealed" }
            publish()
        } catch (error: Exception) {
            if (error !is LimitExceeded && body != null && published?.optJSONObject("card") == null) recoverText(body)
            fail(if (error is LimitExceeded) "REPLY_LIMIT_EXCEEDED" else if (recordType == "element" || recordType == "done") "INVALID_REPLY_VIEW" else "INVALID_REPLY_RECORD",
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

    /**
     * One preset record becomes an ordinary card: a preset block holding its data, a choices block
     * mirroring what the user picks from, the declared actions, and the fixed layout the app draws
     * (agent-app presetSpec). Data that does not fit its preset is drawn as the generic list.
     */
    private fun preset(record: JSONObject, next: JSONObject, readiness: JSONObject, nodes: JSONObject, ancestry: LinkedHashMap<String, String?>, panel: Boolean): String {
        exact(record, if (panel) setOf("n", "type", "id", "preset", "text", "data", "actions", "span") else setOf("n", "type", "id", "preset", "text", "data", "actions"))
        val blockId = identity(record.getString("id"))
        require(blockId.length <= 57)
        val text = record.opt("text") ?: ""
        require(text is String) { "preset.text must be a string" }
        val requested = record.getString("preset")
        val presets = contract.getJSONObject("presets")
        var name = requested
        var data = requireNotNull(record.optJSONObject("data")) { "preset.data must be an object" }
        if (!presetFits(name, data)) {
            name = "list"
            data = fallbackList(data, text)
            if (!presetFits(name, data)) data = JSONObject().put("items", JSONArray().put(JSONObject().put("id", "item-1").put("title", text.ifBlank { "-" }.take(80))))
        }
        val config = JSONObject().put("preset", name)
        if (name != requested) config.put("fallbackFrom", requested.take(40))
        val definition = presets.getJSONObject(name)
        // Half width only for presets designed to share a row; anything else spans the Panel.
        val span = if (panel && record.optString("span") == "half" && definition.optBoolean("half")) "half" else "full"
        if (panel) require(!record.has("span") || record.get("span") == "full" || record.get("span") == "half")
        val block = emptyBlock(blockId, "preset").put("text", text).put("config", config).put("data", data)
        val blocks = next.getJSONArray("blocks")
        val mirrored = definition.optJSONObject("choices")?.let { data.optJSONArray(it.getString("array"))?.length() ?: 0 } ?: 0
        if (blocks.length() + 1 + (if (mirrored > 0) 1 else 0) > 8) throw LimitExceeded()
        require(find(blocks, blockId) == null && find(blocks, "$blockId-choice") == null)
        blocks.put(block)
        readiness(JSONObject(), block, "blocks/$blockId/", BLOCK_FIELDS, readiness, true)
        val component = definition.getString("component")
        val props = JSONObject().put("text", bind("/data/blocksById/$blockId/text")).put("data", bind("/data/blocksById/$blockId/data"))
        val select = JSONArray()
        val choices = definition.optJSONObject("choices")
        val entries = choices?.let { data.optJSONArray(it.getString("array")) }
        if (choices != null && entries != null && entries.length() > 0) {
            val choiceId = "$blockId-choice"
            val choice = emptyBlock(choiceId, "choices")
            // A ticked preset (a checklist) is a multiple choice whose selection is the ticked set.
            if (choices.has("checked")) choice.getJSONObject("config").put("multi", true)
            for (i in 0 until entries.length()) {
                val entry = entries.getJSONObject(i)
                val item = emptyItem(identity(entry.getString("id"))).put("label", entry.getString(choices.getString("label")).take(80))
                if (choices.has("checked")) item.put("value", JSONObject().put("type", "boolean").put("value", entry.optBoolean(choices.getString("checked"))))
                choice.getJSONArray("items").put(item)
                readiness(JSONObject(), item, "blocks/$choiceId/items/${item.getString("id")}/", ITEM_FIELDS, readiness, true)
            }
            blocks.put(choice)
            readiness(JSONObject(), choice, "blocks/$choiceId/", BLOCK_FIELDS, readiness, true)
            readiness.put("blocks/$choiceId/items", "ready")
            props.put("options", bind("/data/blocksById/$choiceId/items")).put("selection", JSONObject().put("\$bindState", "/ui/collections/$choiceId/selectedItemIds"))
            select.put("/ui/collections/$choiceId/selectedItemIds")
        }
        val element = if (panel) "module-$blockId" else "preset"
        val supplied = record.optJSONArray("actions") ?: JSONArray()
        require(!record.has("actions") || record.opt("actions") is JSONArray) { "preset.actions must be an array" }
        if (supplied.length() > 3) throw LimitExceeded()
        val buttons = JSONArray()
        val actionIds = JSONArray()
        for (i in 0 until supplied.length()) {
            val action = requireNotNull(supplied.optJSONObject(i)) { "preset.actions[$i] must be an object" }
            exact(action, setOf("id", "label", "reply", "style"))
            for (key in arrayOf("id", "label", "reply", "style")) {
                require(action.opt(key) is String) { "preset.actions[$i].$key must be a string" }
            }
            val actionId = identity(action.getString("id"))
            require(find(next.getJSONArray("actions"), actionId) == null)
            next.getJSONArray("actions").put(JSONObject().put("id", actionId).put("label", action.getString("label")).put("reply", action.getString("reply")).put("style", action.getString("style")))
            nodes.put("action-$actionId", replyButton(actionId, select, action.getString("style") == "primary"))
            ancestry["action-$actionId"] = element
            buttons.put("action-$actionId")
            actionIds.put(actionId)
        }
        if (supplied.length() > 0) readiness.put("actions", "ready")
        if (panel) {
            // Each module keeps its own buttons (agent-app presetSpec reads config.actions).
            config.put("actions", actionIds).put("span", span)
            props.put("span", span)
            if (!nodes.has("root")) {
                nodes.put("root", JSONObject().put("type", "Card").put("props", JSONObject().put("surface", "none").put("layout", "grid")).put("children", JSONArray()))
                ancestry["root"] = null
            }
            nodes.getJSONObject("root").getJSONArray("children").put(element)
        } else {
            nodes.put("root", JSONObject().put("type", "Card").put("props", JSONObject().put("surface", "none")).put("children", JSONArray().put(element)))
            ancestry["root"] = null
        }
        nodes.put(element, JSONObject().put("type", component).put("props", props).put("children", buttons))
        ancestry[element] = "root"
        readiness.put("body", "ready")
        return "root"
    }

    private fun presetFits(name: String, data: JSONObject): Boolean {
        val presets = contract.getJSONObject("presets")
        if (!presets.has(name)) return false
        val component = contract.getJSONObject("components").getJSONObject(presets.getJSONObject(name).getString("component"))
        return try { UiCardRequest.validateSchema(data, component.getJSONObject("props").getJSONObject("properties").getJSONObject("data")); true }
        catch (_: IllegalArgumentException) { false }
    }

    private fun card(record: JSONObject, next: JSONObject, readiness: JSONObject) {
        for (key in arrayOf("title", "summary")) if (record.has(key)) next.put(key, record.get(key))
        readiness(record, next, "", arrayOf("title", "summary", "body", "actions"), readiness, false)
    }

    /**
     * The card's element tree: a preset's native layout; for a composed reply, the model's own
     * elements once they show every block and action, and the automatic layout until then (a reply
     * that streams its blocks first keeps a full card while its elements arrive) or if they never
     * do by `done`.
     */
    private fun view(request: JSONObject, nodes: JSONObject, root: String?): Pair<String, JSONObject>? {
        if (hasPreset(request)) return root?.let { it to nodes }
        if (root != null && covers(request, nodes)) return root to nodes
        return if (request.getJSONArray("blocks").length() > 0) "root" to autoLayout(request) else null
    }

    private fun covers(request: JSONObject, nodes: JSONObject): Boolean =
        try { validateView(request, nodes, true); true } catch (_: Exception) { false }

    private fun mergeItem(block: JSONObject, record: JSONObject, readiness: JSONObject) {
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
        val prefix = "blocks/${block.getString("id")}/items"
        readiness(record, item, "$prefix/$itemId/", ITEM_FIELDS, readiness, old == null)
        readiness.put(prefix, "ready")
    }

    private fun readiness(record: JSONObject, value: JSONObject, prefix: String, names: Array<String>, into: JSONObject, fresh: Boolean) {
        val pending = record.optJSONArray("pending")
        val waiting = HashSet<String>()
        if (record.has("pending")) require(pending != null)
        if (pending != null) for (i in 0 until pending.length()) {
            val name = pending.getString(i)
            require(name in names && waiting.add(name))
        }
        for (name in names) {
            if (!fresh && !record.has(name) && name !in waiting) continue
            val present = meaningful(value.opt(name)) || name == "value" && record.has(name) && name !in waiting
            into.put(prefix + name, if (name in waiting) { if (present) "streaming" else "pending" } else if (present) "ready" else "absent")
        }
    }

    private fun settle(readiness: JSONObject, failed: Boolean) {
        for (path in keys(readiness)) when (readiness.getString(path)) {
            "pending" -> readiness.put(path, if (failed) "failed" else "absent")
            "streaming" -> readiness.put(path, if (failed) "failed" else "ready")
        }
    }

    private fun validateRequest(value: JSONObject) {
        val schema = UiCardRequest.schema()
        for (key in arrayOf("version", "key", "mode", "title", "summary", "actions")) UiCardRequest.validateSchema(value.get(key), schema.getJSONObject(key), "request.$key")
        if (value.getJSONArray("blocks").length() > 0) {
            UiCardRequest.validateSchema(value.getJSONArray("blocks"), schema.getJSONObject("blocks"), "request.blocks")
            UiCardRequest.validate(value)
        }
    }

    private fun validateView(data: JSONObject, nodes: JSONObject, complete: Boolean) {
        val state = state(data)
        val reads = HashSet<String>()
        val writes = HashSet<String>()
        val actionIds = HashSet<String>()
        val writable = writable(data)
        for (nodeId in keys(nodes)) {
            val node = nodes.getJSONObject(nodeId)
            val definition = contract.getJSONObject("components").getJSONObject(node.getString("type"))
            val props = node.getJSONObject("props")
            val content = definition.getJSONArray("contentProps")
            for (i in 0 until content.length()) {
                val prop = content.getString(i)
                if (!props.has(prop)) continue
                val binding = props.optJSONObject(prop) ?: error("content must bind source")
                require(binding.optString("\$state").startsWith("/data/") || binding.optString("\$bindState") in writable)
            }
            UiCardRequest.validateSchema(resolve(props, state, writable, reads, writes), definition.getJSONObject("props"))
            val on = node.optJSONObject("on") ?: continue
            val events = definition.getJSONArray("events")
            for (event in keys(on)) {
                require((0 until events.length()).any { events.getString(it) == event })
                val raw = on.get(event)
                val handlers = if (raw is JSONArray) raw else JSONArray().put(raw)
                require(handlers.length() in 1..8)
                for (i in 0 until handlers.length()) {
                    val handler = handlers.getJSONObject(i)
                    exact(handler, setOf("action", "params"))
                    val action = handler.getString("action")
                    val params = handler.getJSONObject("params")
                    val resolved = resolve(params, state, writable, reads, writes) as JSONObject
                    UiCardRequest.validateSchema(resolved, contract.getJSONObject("actions").getJSONObject(action).getJSONObject("params"))
                    when (action) {
                        "setState" -> require(params.getString("statePath") in writable)
                        "reply" -> {
                            val actionId = params.getString("actionId")
                            require(find(data.getJSONArray("actions"), actionId) != null)
                            require(params.getJSONObject("text").optString("\$state") == "/data/actionsById/$actionId/reply")
                            require(props.optJSONObject("disabled")?.optString("\$state") == "/data/actionsById/$actionId/disabled")
                            val select = params.optJSONArray("select")
                            if (select != null) for (j in 0 until select.length()) require(select.getString(j) in writable && select.getString(j).startsWith("/ui/collections/"))
                            actionIds.add(actionId)
                        }
                        "openURL" -> {
                            require(params.optJSONObject("url")?.optString("\$state")?.startsWith("/data/") == true)
                            require(resolved.getString("url").matches(Regex("https?://\\S+")))
                        }
                    }
                }
            }
        }
        validateGroups(data, nodes, complete)
        if (!complete) return
        fun has(path: String) = reads.any { it == path || it.startsWith("$path/") }
        val blocks = data.getJSONArray("blocks")
        for (i in 0 until blocks.length()) {
            val block = blocks.getJSONObject(i)
            val blockId = block.getString("id")
            val p = "/data/blocksById/$blockId"
            require(when (block.getString("kind")) {
                "input" -> "/ui/fields/$blockId/draft" in writes
                "choices" -> has("$p/items") && "/ui/collections/$blockId/selectedItemIds" in writes
                "collection", "timeline", "route", "sources" -> has("$p/items")
                "metric" -> has("$p/value") && (block.getJSONArray("items").length() == 0 || has("$p/items"))
                "progress" -> has("$p/value")
                // Either shows a media block; a camera block has neither until capture (TAKU-555 13).
                "media" -> has("$p/image") || has("$p/url")
                "overlay" -> has("$p/image") && has("$p/text")
                "text" -> has("$p/text")
                "preset" -> has("$p/data")
                else -> false
            })
        }
        val actions = data.getJSONArray("actions")
        for (i in 0 until actions.length()) require(actions.getJSONObject(i).getString("id") in actionIds)
    }

    private fun validateGroups(data: JSONObject, nodes: JSONObject, complete: Boolean) {
        val rows = data.getJSONArray("blocks")
        val groups = LinkedHashMap<String, MutableList<JSONObject>>()
        for (i in 0 until rows.length()) {
            val block = rows.getJSONObject(i)
            val config = block.getJSONObject("config")
            if (config.has("group")) groups.getOrPut(config.getString("group")) { ArrayList() }.add(block)
        }
        for ((group, members) in groups) {
            val primary = members.first()
            if (!groupPrimary(primary) || primary.getJSONObject("config").getString("size") == "full_size") continue
            val valuePath = "/data/blocksById/${primary.getString("id")}/value"
            val parent = keys(nodes).firstOrNull { nodes.getJSONObject(it).getString("type") == "Metric" && nodes.getJSONObject(it).getJSONObject("props").optJSONObject("value")?.optString("\$state") == valuePath }
            if (parent == null && !complete) continue
            require(parent != null)
            require(nodes.getJSONObject(parent).getJSONObject("props").optJSONObject("expanded")?.optString("\$bindState") == "/ui/views/$group/expanded")
            val descendants = HashSet<String>()
            fun visit(id: String) {
                val children = nodes.getJSONObject(id).getJSONArray("children")
                for (i in 0 until children.length()) if (descendants.add(children.getString(i))) visit(children.getString(i))
            }
            visit(parent)
            for (member in members.drop(1)) for (nodeId in keys(nodes)) {
                val paths = HashSet<String>()
                resolve(nodes.getJSONObject(nodeId).getJSONObject("props"), state(data), writable(data), paths, HashSet())
                if (paths.any { it.startsWith("/data/blocksById/${member.getString("id")}/") }) require(nodeId in descendants)
            }
        }
    }

    private fun resolve(value: Any, state: JSONObject, allowed: Set<String>, reads: MutableSet<String>, writes: MutableSet<String>): Any {
        if (value is JSONArray) return JSONArray().also { array -> for (i in 0 until value.length()) array.put(resolve(value.get(i), state, allowed, reads, writes)) }
        if (value !is JSONObject) return value
        val read = value.opt("\$state")
        val write = value.opt("\$bindState")
        if (read != null || write != null) {
            require(value.length() == 1)
            val path = (read ?: write) as? String ?: error("invalid binding")
            require(path.startsWith("/") && !Regex("/(?:blocks|actions|items)/[0-9]+(?:/|$)").containsMatchIn(path))
            if (write != null) { require(path in allowed); writes.add(path) }
            else { require(path.startsWith("/data/") || path in allowed); reads.add(path) }
            var cursor: Any = state
            for (part in path.drop(1).split('/')) cursor = (cursor as? JSONObject)?.opt(part) ?: error("unresolved binding")
            return cursor
        }
        val result = JSONObject()
        for (key in keys(value)) { require(!key.startsWith("$")); result.put(key, resolve(value.get(key), state, allowed, reads, writes)) }
        return result
    }

    private fun groupPrimary(block: JSONObject): Boolean {
        val type = block.getJSONObject("value").getString("type")
        return block.getString("kind") == "metric" && type != "instant" && type != "duration" && block.getJSONObject("config").has("size")
    }

    private fun writable(data: JSONObject): Set<String> {
        val allowed = HashSet<String>()
        val blocks = data.getJSONArray("blocks")
        val groups = HashSet<String>()
        for (i in 0 until blocks.length()) {
            val block = blocks.getJSONObject(i)
            val id = block.getString("id")
            if (block.getString("kind") == "input") allowed.add("/ui/fields/$id/draft")
            if (block.getString("kind") == "choices") allowed.add("/ui/collections/$id/selectedItemIds")
            val config = block.getJSONObject("config")
            if (config.has("group") && groups.add(config.getString("group")) && groupPrimary(block))
                allowed.add("/ui/views/${config.getString("group")}/expanded")
        }
        return allowed
    }

    /** A preset's multiple choice (a checklist) starts with the entries its data marks done; any other choice starts empty. */
    private fun checked(rows: JSONArray, choiceId: String): JSONArray {
        val ticked = JSONArray()
        val block = find(rows, choiceId) ?: return ticked
        if (!block.getJSONObject("config").optBoolean("multi") || !choiceId.endsWith("-choice")) return ticked
        val owner = find(rows, choiceId.removeSuffix("-choice"))
        if (owner?.getString("kind") != "preset") return ticked
        val items = block.getJSONArray("items")
        for (i in 0 until items.length()) items.getJSONObject(i).let { item ->
            val value = item.optJSONObject("value")
            if (value?.optString("type") == "boolean" && value.opt("value") == true) ticked.put(item.getString("id"))
        }
        return ticked
    }

    private fun state(data: JSONObject): JSONObject {
        val projected = copy(data)
        val blocks = JSONObject()
        val actions = JSONObject()
        val uiFields = JSONObject()
        val collections = JSONObject()
        val views = JSONObject()
        val rows = data.getJSONArray("blocks")
        for (i in 0 until rows.length()) {
            val block = rows.getJSONObject(i)
            val id = block.getString("id")
            blocks.put(id, block)
            if (block.getString("kind") == "input") uiFields.put(id, JSONObject().put("draft", block.getJSONObject("value").get("value")))
            if (block.getString("kind") == "choices") collections.put(id, JSONObject().put("selectedItemIds", checked(rows, id)))
            val group = block.getJSONObject("config").optString("group")
            if (group.isNotEmpty()) views.put(group, JSONObject().put("expanded", false))
        }
        val commands = data.getJSONArray("actions")
        for (i in 0 until commands.length()) { val action = copy(commands.getJSONObject(i)); actions.put(action.getString("id"), action.put("disabled", true)) }
        projected.put("blocksById", blocks).put("actionsById", actions)
        return JSONObject().put("data", projected).put("ui", JSONObject().put("fields", uiFields).put("collections", collections).put("views", views))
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
        val tree = shown
        if (tree != null && request.getJSONArray("blocks").length() > 0 && renderable(tree.second)) {
            val metrics = JSONObject().put("level", "primary").put("fallback", "").put("ms", 0).put("jevSteps", 0)
                .put("inputTokens", JSONObject.NULL).put("llmUsage", JSONObject.NULL)
            val view = JSONObject().put("catalogVersion", contract.getString("catalogVersion")).put("signature", signature(request))
                .put("spec", JSONObject().put("root", tree.first).put("elements", copy(tree.second))).put("metrics", metrics)
            value.put("card", JSONObject().put("request", copy(request)).put("view", view).put("assembly", JSONObject().put("version", 1).put("fields", copy(fields))))
        }
        return value
    }

    private fun renderable(nodes: JSONObject): Boolean {
        val state = state(request)
        for (nodeId in keys(nodes)) {
            val node = nodes.getJSONObject(nodeId)
            val content = contract.getJSONObject("components").getJSONObject(node.getString("type")).getJSONArray("contentProps")
            val props = node.getJSONObject("props")
            for (i in 0 until content.length()) {
                val name = content.getString(i)
                if (name == "config" || !props.has(name)) continue
                val value = resolve(props.get(name), state, writable(request), HashSet(), HashSet())
                if (meaningful(value)) return true
            }
        }
        return false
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
        const val MAX_SOURCE = 262144
        const val MAX_LINE = 16384
        const val MAX_RECORDS = 4096
        const val MAX_SNAPSHOT = 128000
        private val BLOCK_FIELDS = arrayOf("title", "text", "value", "image", "url", "items", "config")
        private val ITEM_FIELDS = arrayOf("label", "detail", "value", "image", "url", "icon")
        private val STRUCTURAL = setOf("layout", "emphasis", "size", "group", "editor", "multi", "mediaType", "captureSource", "preset", "span")
        private val LEAD = listOf("title", "name", "airline", "brand", "home", "city", "app", "heading", "label", "day", "time")
        private val QUIET = setOf("id", "icon", "image", "airlineIcon", "brandIcon", "sourceIcons", "recommended", "selected")
        private fun bind(path: String) = JSONObject().put("\$state", path)
        /**
         * The layout of a composed reply that sends no element records: agent-app genui.ts
         * templateSpec, node for node (both sides check composedReplyFixture.json). One Card bound to
         * the title and summary, each block's widget in order (a sized metric group nests its members
         * under its first metric), then the actions as a row of buttons.
         */
        internal fun autoLayout(request: JSONObject): JSONObject {
            val blocks = request.getJSONArray("blocks")
            val rows = (0 until blocks.length()).map { blocks.getJSONObject(it) }
            fun group(block: JSONObject): Any? = block.getJSONObject("config").opt("group")
            val groups = rows.filterIndexed { index, block ->
                val config = block.getJSONObject("config")
                block.getString("kind") == "metric" && block.getJSONObject("value").getString("type") !in setOf("instant", "duration")
                    && config.optString("group").isNotEmpty() && config.optString("size").isNotEmpty() && rows.indexOfFirst { group(it) == config.getString("group") } == index
            }.map { primary -> primary to rows.filter { group(it) == primary.getJSONObject("config").getString("group") } }
            val owners = HashMap<String, String>()
            for ((primary, members) in groups) for (member in members) owners[member.getString("id")] = primary.getString("id")
            val children = JSONArray()
            val rootProps = JSONObject().put("title", bind("/data/title")).put("subtitle", bind("/data/summary"))
            val nodes = JSONObject().put("root", node("Card", rootProps, children))
            for (block in rows) {
                val id = block.getString("id")
                val key = "block-$id"
                val owner = owners[id]
                if (owner == null || owner == id) children.put(key)
                nodes.put(key, blockNode(block))
                if (block.getString("kind") == "text") {
                    nodes.getJSONObject(key).put("children", JSONArray().put("$key-title").put("$key-text"))
                    nodes.put("$key-title", node("Text", JSONObject().put("text", bind("/data/blocksById/$id/title")).put("variant", "body-lg-medium"), JSONArray()))
                    nodes.put("$key-text", node("Text", JSONObject().put("text", bind("/data/blocksById/$id/text")).put("selectable", true), JSONArray()))
                }
            }
            for ((primary, members) in groups) {
                val element = nodes.getJSONObject("block-${primary.getString("id")}")
                element.getJSONObject("props").put("expanded", JSONObject().put("\$bindState", "/ui/views/${primary.getJSONObject("config").getString("group")}/expanded"))
                element.put("children", JSONArray(members.drop(1).map { "block-${it.getString("id")}" }))
            }
            val actions = request.getJSONArray("actions")
            if (actions.length() > 0) {
                children.put("actions")
                val buttons = JSONArray()
                val select = JSONArray(rows.filter { it.getString("kind") == "choices" }.map { "/ui/collections/${it.getString("id")}/selectedItemIds" })
                nodes.put("actions", node("Row", JSONObject().put("gap", 8).put("wrap", true), buttons))
                for (i in 0 until actions.length()) {
                    val actionId = actions.getJSONObject(i).getString("id")
                    buttons.put("action-$actionId")
                    nodes.put("action-$actionId", replyButton(actionId, select, false))
                }
            }
            return nodes
        }
        private fun node(type: String, props: JSONObject, children: JSONArray) = JSONObject().put("type", type).put("props", props).put("children", children)
        /**
         * A declared reply action's button, as validateView requires it: label, style and disabled
         * bound to the action, a press that sends its bound reply with [select]'s selections. A
         * preset's primary button carries the sparkle ([sparkle]); the composed layout's does not
         * (genui.ts templateSpec).
         */
        private fun replyButton(actionId: String, select: JSONArray, sparkle: Boolean): JSONObject {
            val p = "/data/actionsById/$actionId"
            val props = JSONObject().put("label", bind("$p/label")).put("variant", bind("$p/style")).put("disabled", bind("$p/disabled"))
            if (sparkle) props.put("icon", "sparkle")
            val press = JSONObject().put("action", "reply").put("params", JSONObject().put("actionId", actionId).put("text", bind("$p/reply")).put("select", JSONArray(select.toString())))
            return node("Button", props, JSONArray()).put("on", JSONObject().put("press", press))
        }
        /** One block's widget, as genui.ts blockElement. */
        private fun blockNode(block: JSONObject): JSONObject {
            val id = block.getString("id")
            val p = "/data/blocksById/$id"
            val props = JSONObject().put("title", bind("$p/title")).put("text", bind("$p/text")).put("value", bind("$p/value")).put("config", bind("$p/config"))
            return when (block.getString("kind")) {
                "metric" -> node(if (block.getJSONObject("value").getString("type") in setOf("instant", "duration")) "TimeDisplay" else "Metric", props.put("items", bind("$p/items")), JSONArray())
                "collection", "timeline", "sources" -> node("Collection", props.put("items", bind("$p/items")).put("url", bind("$p/url")).put("role", block.getString("kind")), JSONArray())
                "choices" -> node("ChoiceGroup", props.put("options", bind("$p/items")).put("selection", JSONObject().put("\$bindState", "/ui/collections/$id/selectedItemIds"))
                    .put("multi", block.getJSONObject("config").optBoolean("multi", false)), JSONArray())
                "input" -> node("Field", props.put("draft", JSONObject().put("\$bindState", "/ui/fields/$id/draft")), JSONArray())
                "route" -> node("RouteView", props.put("items", bind("$p/items")).put("image", bind("$p/image")).put("url", bind("$p/url")), JSONArray())
                "media" -> node("MediaSurface", props.put("image", bind("$p/image")).put("url", bind("$p/url")), JSONArray())
                "progress" -> node("Progress", props, JSONArray())
                "overlay" -> node("Overlay", props.put("image", bind("$p/image")), JSONArray())
                "text" -> node("Column", JSONObject().put("gap", 4), JSONArray()).put("visible", JSONObject().put("\$state", "$p/id").put("eq", id))
                else -> error("no automatic layout for ${block.getString("kind")}")
            }
        }
        private fun hasPreset(request: JSONObject): Boolean {
            val blocks = request.getJSONArray("blocks")
            return (0 until blocks.length()).any { blocks.getJSONObject(it).getString("kind") == "preset" }
        }
        /** A preset whose data did not fit: its rows of text, as the generic list's items. */
        internal fun fallbackList(data: JSONObject, text: String): JSONObject {
            fun strings(value: JSONObject): List<String> = keys(value).filter { it !in QUIET }.mapNotNull { key ->
                when (val v = value.opt(key)) { is String -> v.trim().takeIf { it.isNotEmpty() }; is Number -> canonical(v); else -> null }
            }
            fun rows(value: Any?, depth: Int): JSONArray? {
                if (depth > 3) return null
                if (value is JSONArray && value.length() > 0 && value.opt(0) is JSONObject) return value
                if (value is JSONObject) for (key in keys(value)) rows(value.get(key), depth + 1)?.let { return it }
                return null
            }
            val found = rows(data, 0)
            val sources = if (found != null) (0 until found.length()).mapNotNull { found.optJSONObject(it) } else listOf(data)
            val items = JSONArray()
            for (source in sources.take(20)) {
                val values = strings(source)
                if (values.isEmpty()) continue
                val item = JSONObject().put("id", "item-${items.length() + 1}").put("title", values[0].take(80))
                if (values.size > 1) item.put("subtitle", values.drop(1).take(4).joinToString(" · ").take(120))
                items.put(item)
            }
            if (items.length() == 0) items.put(JSONObject().put("id", "item-1").put("title", text.ifBlank { "-" }.take(80)))
            return JSONObject().put("items", items)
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
        @JvmStatic fun manifestHash(manifest: JSONObject): String = hash(canonical(manifest))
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
        private fun useful(request: JSONObject): Boolean = readable(request).isNotBlank()
        @JvmStatic fun signature(request: JSONObject): String {
            val blocks = request.getJSONArray("blocks")
            val sorted = (0 until blocks.length()).map { blocks.getJSONObject(it) }.sortedBy { it.getString("id") }
            val shape = sorted.joinToString(",", "[", "]") { block ->
                val config = block.getJSONObject("config")
                val structural = keys(config).filter { it in STRUCTURAL }.sorted().joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + canonical(config.get(it)) }
                "{\"id\":" + JSONObject.quote(block.getString("id")) + ",\"kind\":" + JSONObject.quote(block.getString("kind")) + ",\"type\":" + JSONObject.quote(block.getJSONObject("value").getString("type")) + ",\"config\":" + structural + "}"
            }
            val actions = request.getJSONArray("actions")
            val ids = (0 until actions.length()).map { actions.getJSONObject(it).getString("id") }.sorted().joinToString(",", "[", "]") { JSONObject.quote(it) }
            return "{\"version\":2,\"mode\":" + JSONObject.quote(request.getString("mode")) + ",\"layout\":" + JSONObject.quote(request.optString("layout", "compose")) + ",\"blocks\":" + shape + ",\"actions\":" + ids + "}"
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
            val mirrors = (0 until blocks.length()).map { blocks.getJSONObject(it) }.filter { it.getString("kind") == "preset" }.map { it.getString("id") + "-choice" }.toSet()
            for (i in 0 until blocks.length()) {
                val block = blocks.getJSONObject(i)
                // A preset's choices block repeats its items; its data is read below.
                if (block.getString("id") in mirrors) continue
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

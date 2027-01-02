package org.agentos.assistant

import android.content.Context
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.agentos.lab.ComposerInput
import org.json.JSONArray
import org.json.JSONObject

internal class PanelRegistry(private val context: Context, private val runtime: MatterRuntime, private val store: MatterStore) {
    private val services get() = runtime.services
    @Throws(Exception::class)
    fun call(operation: String, raw: JSONObject): JSONObject {
        val input = PanelProtocol.parse("panels/$operation", PanelProtocol.copy(raw))
        if (operation == "describe") return PanelProtocol.describe().put("migration", runtime.migrationReport())
        if (operation == "navigation") return services.navigation()
        if (operation == "open") {
            runtime.state { panel(input.getString("panelId")) }
            services.open(input.getString("panelId"))
            return JSONObject().put("accepted", true).put("panelId", input.getString("panelId"))
        }
        if (operation == "get") {
            val record = runtime.state { panel(input.getString("panelId")) }
            val originThreadId = record.getString("originThreadId")
            val availability = if (originThreadId == "nsh-genui") "current" else services.threadState(originThreadId)
            return runtime.state {
                val current = panel(record.getString("panelId"))
                val matterId = current.getString("matterId")
                val isNsh = matterId.startsWith("nsh:")
                val matter = if (isNsh) null else store.get("matters", matterId)
                val sourceState = JSONObject().put("state", if (isNsh) "current" else if (matter == null) "unavailable" else availability)
                if (isNsh) sourceState.put("observedAt", current.optLong("updatedAt"))
                else if (matter != null) sourceState.put("observedAt", matter.getJSONObject("meta").optLong("observedAt"))
                if (!isNsh && availability == "thread-unavailable") sourceState.put("code", "SOURCE_THREAD_NOT_FOUND")
                if (!isNsh && matter == null) sourceState.put("code", "SOURCE_UNAVAILABLE")
                JSONObject().put("panel", current).put("sourceState", sourceState).put("updateReceipt", latestUpdate(current.getString("panelId")) ?: JSONObject.NULL)
                    .put("capabilities", JSONObject().put("canOpen", true).put("canContinue", originThreadId != "nsh-genui" && availability != "thread-unavailable").put("canUnpin", true))
                    .put("listRevision", revision())
            }
        }
        if (operation == "continue") return continuePanel(input)
        if (operation == "list") return runtime.state { list(input) }
        val request = input.getString("requestId")
        val hash = PanelProtocol.hash(operation + "\n" + PanelProtocol.canonical(input))
        val prior = runtime.state { receipt(request, operation, hash) }
        if (prior != null) return prior.put("replayed", true)
        val prepared = if (operation == "pin") runtime.preparePin(input.getJSONObject("source")) else null
        val result = runtime.state(true) {
            val replay = receipt(request, operation, hash)
            if (replay != null) replay.put("replayed", true)
            else {
                val result = when (operation) {
                    "pin" -> pin(prepared!!)
                    "unpin" -> {
                        expect(revision(), input.getLong("expectedListRevision"))
                        val old = panel(input.getString("panelId"))
                        store.remove("panel_records", old.getString("panelId"))
                        if (old.has("nshGenUi")) store.put("panel_directory", removal(old.getString("panelId")), JSONObject().put("sourceVersion", old.getLong("sourceVersion")))
                        val revision = advance()
                        runtime.invalidateMatter(old.getString("matterId"))
                        JSONObject().put("removed", true).put("listRevision", revision)
                    }
                    "rename" -> {
                        val record = panel(input.getString("panelId"))
                        expect(record.getLong("metadataRevision"), input.getLong("expectedMetadataRevision"))
                        if (record.getString("title") != input.getString("title")) {
                            record.put("title", input.getString("title")).put("metadataRevision", record.getLong("metadataRevision") + 1).put("updatedAt", System.currentTimeMillis())
                            store.put("panel_records", record.getString("panelId"), record); advance()
                        }
                        JSONObject().put("panel", record).put("listRevision", revision())
                    }
                    "move" -> move(input)
                    else -> throw IOException("UNKNOWN_METHOD")
                }.put("replayed", false)
                store.put("panel_receipts", request, JSONObject().put("operation", operation).put("hash", hash).put("result", result))
                result
            }
        }
        services.notifyDirectory()
        return result
    }

    /** The record of the panel [rawPanelId] names; null when the user has none. */
    @Throws(Exception::class)
    fun nshPanel(rawPanelId: String): JSONObject? = runtime.state { store.get("panel_records", nshPanelUuid(rawPanelId)) }

    /**
     * The version of the panel [rawPanelId] names: its `sourceVersion`, that of the panel the user removed
     * as a negative number, and 0 where there never was one. No two states of a panel have the same.
     */
    @Throws(Exception::class)
    fun nshPanelVersion(rawPanelId: String): Long = runtime.state { nshVersion(nshPanelUuid(rawPanelId)) }

    private fun nshVersion(panelId: String): Long =
        store.get("panel_records", panelId)?.optLong("sourceVersion", 0L) ?: -(store.get("panel_directory", removal(panelId))?.getLong("sourceVersion") ?: 0L)

    /** In the panel directory: the version at which the user removed a panel. */
    private fun removal(panelId: String) = "removed:$panelId"

    /**
     * Shows [project] on the panel [rawPanelId] names, once: the build it shows already changes nothing.
     * [replaces] is the [nshPanelVersion] the panel is to have; at any other a later version stays, and so
     * does the user's choice to have the panel no more.
     * [originTurnId] is the turn of [originThreadId] that submitted the project, where one did: the record keeps
     * the turn that made the panel as `createdTurnId` and the one that changed it last as `updatedTurnId`, so
     * the conversation can show, under those answers, the way to the panel.
     */
    @JvmOverloads
    @Throws(Exception::class)
    fun upsertNshPanel(
        rawPanelId: String,
        rawTitle: String,
        originThreadId: String,
        project: JSONObject,
        replaces: Long,
        originTurnId: String = "",
    ): JSONObject {
        val rawSlug = rawPanelId.trim()
        val panelId = nshPanelUuid(rawSlug)
        val legacyKey = rawSlug.replace(Regex("[^A-Za-z0-9._-]"), "-").take(64)
        val cleanTitle = rawTitle.trim().ifBlank { rawSlug.ifBlank { panelId } }
        val boundedTitle = cleanTitle.substring(0, cleanTitle.offsetByCodePoints(0, minOf(120, cleanTitle.codePointCount(0, cleanTitle.length))))
        val thread = originThreadId.trim().ifBlank { "nsh-genui" }
        val turn = originTurnId.trim().takeIf { thread != "nsh-genui" && TURN_ID.matches(it) }
        val now = System.currentTimeMillis()
        val shown = nshReference(JSONObject().put("presentationRef", "panel:$panelId").put("slug", rawSlug), project).put("inPlaceOf", replaces)
        var changed = false
        val result = runtime.state(true) {
            val existing = store.get("panel_records", panelId)
            if (existing?.optJSONObject("nshGenUi")?.optString("buildId") == project.getString("buildId")) {
                return@state JSONObject().put("panel", existing).put("listRevision", revision())
            }
            val version = nshVersion(panelId)
            expect(version, replaces)
            changed = true
            if (legacyKey.isNotEmpty() && legacyKey != panelId && store.get("panel_records", legacyKey) != null) {
                store.remove("panel_records", legacyKey)
            }
            val record = if (existing != null) {
                val existingThread = existing.optString("originThreadId", "")
                val nextThread = if (thread != "nsh-genui") thread else existingThread.ifBlank { "nsh-genui" }
                val nextSourceVersion = maxOf(existing.optLong("sourceVersion", 0L) + 1L, project.getLong("projectRevision"))
                // The turns of a conversation the panel has left are no longer its own.
                if (nextThread != existingThread) for (field in TURN_FIELDS) existing.remove(field)
                if (turn != null) existing.put("updatedTurnId", turn)
                existing
                    .put("originThreadId", nextThread)
                    .put("title", boundedTitle)
                    .put("sourceVersion", nextSourceVersion)
                    .put("metadataRevision", existing.optLong("metadataRevision", 0L) + 1L)
                    .put("updatedAt", now)
                    .put("nshGenUi", shown)
            } else {
                store.remove("panel_directory", removal(panelId))
                val rows = store.all("panel_records")
                var position = 0L
                for (i in 0 until rows.length()) position = maxOf(position, rows.getJSONObject(i).getLong("position") + 1)
                JSONObject()
                    .put("panelId", panelId)
                    .put("originThreadId", thread)
                    .put("matterId", "nsh:$panelId")
                    .put("sourceVersion", maxOf(1L - version, project.getLong("projectRevision")))
                    .put("metadataRevision", 0L)
                    .put("title", boundedTitle)
                    .put("position", position)
                    .put("createdAt", now)
                    .put("updatedAt", now)
                    .put("nshGenUi", shown)
                    .apply { if (turn != null) put("createdTurnId", turn) }
            }
            store.put("panel_records", panelId, record)
            val rev = advance()
            JSONObject().put("panel", record).put("listRevision", rev)
        }
        if (changed) services.notifyDirectory()
        return result
    }

    /** The panel shows an earlier project of its own again: the one that replaced it never drew. */
    @Throws(Exception::class)
    fun restoreNshPanel(panelId: String, project: JSONObject) {
        val restored = runtime.state(true) {
            val record = store.get("panel_records", panelId) ?: return@state false
            val shown = record.optJSONObject("nshGenUi") ?: return@state false
            nshReference(shown, project).remove("inPlaceOf")
            record.put("sourceVersion", record.optLong("sourceVersion", 0L) + 1L).put("updatedAt", System.currentTimeMillis())
            store.put("panel_records", panelId, record)
            advance()
            true
        }
        if (restored) services.notifyDirectory()
    }

    private fun nshReference(record: JSONObject, project: JSONObject): JSONObject {
        for (field in arrayOf("projectId", "projectRevision", "artifactKey", "buildId")) record.put(field, project.opt(field))
        return record
    }

    @Throws(Exception::class)
    fun cardView(operation: String, raw: JSONObject): JSONObject {
        val input = PanelProtocol.parse("card-view/$operation", PanelProtocol.copy(raw))
        val result = runtime.state(operation == "apply") {
            if (operation == "read") {
                val matter = store.get("matters", input.getString("matterId"))
                if (matter == null) store.get("card_view_states", input.getString("matterId")) ?: throw IOException("SOURCE_UNAVAILABLE") else runtime.cardViews.read(matter)
            } else {
                runtime.cardViews.apply(input).also { if (!it.optBoolean("replayed")) runtime.invalidateMatter(input.getString("matterId")) }
            }
        }
        if (operation == "apply") services.notifyMatter(input.getString("matterId"))
        return result
    }

    private fun directory(): JSONObject = store.get("panel_directory", "directory") ?: throw IOException("STORAGE_ERROR")
    fun revision(): Long = directory().getLong("listRevision")
    private fun advance(): Long {
        val row = directory()
        val next = row.getLong("listRevision") + 1
        if (next > PanelProtocol.MAX_INTEGER) throw IOException("MATTER_STORAGE_FULL")
        store.put("panel_directory", "directory", row.put("listRevision", next))
        return next
    }
    private fun panel(id: String) = store.get("panel_records", id) ?: throw IOException("PANEL_NOT_FOUND")
    private fun expect(actual: Long, expected: Long) { if (actual != expected) throw IOException("VERSION_CONFLICT") }
    private fun receipt(id: String, operation: String, hash: String): JSONObject? {
        if (store.get("panel_updates", id) != null || store.hasCardViewReceipt(id)) throw IOException("IDEMPOTENCY_CONFLICT")
        val previous = store.get("panel_receipts", id) ?: return null
        if (previous.getString("operation") != operation || previous.getString("hash") != hash) throw IOException("IDEMPOTENCY_CONFLICT")
        return PanelProtocol.copy(previous.getJSONObject("result"))
    }
    private fun pin(prepared: JSONObject): JSONObject {
        val matter = runtime.admitPin(prepared)
        val matterId = matter.getString("matterId")
        val existing = store.panelForMatter(matterId)
        if (existing != null) return JSONObject().put("panel", existing).put("created", false).put("listRevision", revision())
        pinCode(matter)?.let { throw IOException(it) }
        val rows = store.all("panel_records")
        var position = 0L
        for (i in 0 until rows.length()) position = maxOf(position, rows.getJSONObject(i).getLong("position") + 1)
        val now = System.currentTimeMillis()
        val title = matter.getJSONObject("baseRequest").optString("title").trim().ifEmpty { "Panel" }
        val record = JSONObject().put("panelId", UUID.randomUUID().toString()).put("originThreadId", matter.getString("threadId"))
            .put("matterId", matterId).put("sourceVersion", 0).put("metadataRevision", 0)
            .put("title", title.substring(0, title.offsetByCodePoints(0, minOf(120, title.codePointCount(0, title.length))))).put("position", position).put("createdAt", now).put("updatedAt", now)
        store.put("panel_records", record.getString("panelId"), record)
        val revision = advance()
        runtime.invalidateMatter(matterId)
        return JSONObject().put("panel", record).put("created", true).put("listRevision", revision)
    }
    private fun move(input: JSONObject): JSONObject {
        expect(revision(), input.getLong("expectedListRevision"))
        val id = panel(input.getString("panelId")).getString("panelId")
        val before = if (input.isNull("beforePanelId")) null else panel(input.getString("beforePanelId")).getString("panelId")
        if (id == before) return JSONObject().put("listRevision", revision())
        val ordered = store.panelPage(-1, "", Int.MAX_VALUE)
        val rows = (0 until ordered.length()).map { ordered.getJSONObject(it) }.toMutableList()
        val previous = rows.map { it.getString("panelId") }
        val moving = rows.first { it.getString("panelId") == id }
        rows.remove(moving)
        rows.add(if (before == null) rows.size else rows.indexOfFirst { it.getString("panelId") == before }, moving)
        if (previous != rows.map { it.getString("panelId") }) {
            for ((index, record) in rows.withIndex()) if (record.getLong("position") != index.toLong())
                store.put("panel_records", record.getString("panelId"), record.put("position", index).put("updatedAt", System.currentTimeMillis()))
            advance()
        }
        return JSONObject().put("listRevision", revision())
    }
    private fun list(input: JSONObject): JSONObject {
        val revision = revision()
        var position = -1L
        var id = ""
        if (input.has("cursor") && !input.isNull("cursor")) {
            val cursor = decodeCursor(input.getString("cursor"))
            if (cursor.getLong("revision") != revision) throw IOException("LIST_CHANGED")
            position = cursor.getLong("position"); id = cursor.getString("id")
        }
        val limit = input.optInt("limit", 50)
        val rows = store.panelPage(position, id, limit + 1)
        val items = JSONArray()
        for (i in 0 until minOf(limit, rows.length())) items.put(rows.get(i))
        val next = if (rows.length() > limit) items.getJSONObject(items.length() - 1).let {
            encodeCursor(JSONObject().put("revision", revision).put("position", it.getLong("position")).put("id", it.getString("panelId")))
        } else JSONObject.NULL
        return JSONObject().put("items", items).put("nextCursor", next).put("listRevision", revision)
    }
    private fun signature(value: String): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(directory().getString("cursorSecret").toByteArray(Charsets.UTF_8), "HmacSHA256")); doFinal(value.toByteArray(Charsets.UTF_8))
    }
    private fun encodeCursor(value: JSONObject): String {
        val body = Base64.getUrlEncoder().withoutPadding().encodeToString(value.toString().toByteArray(Charsets.UTF_8))
        return body + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(signature(body))
    }
    private fun decodeCursor(value: String): JSONObject = try {
        val parts = value.split('.')
        if (parts.size != 2 || !MessageDigest.isEqual(signature(parts[0]), Base64.getUrlDecoder().decode(parts[1]))) throw IOException("INVALID_ARGUMENT")
        JSONObject(String(Base64.getUrlDecoder().decode(parts[0]), Charsets.UTF_8))
    } catch (failure: Exception) { throw IOException("INVALID_ARGUMENT", failure) }

    fun retained(): MutableSet<String> {
        val result = HashSet<String>()
        for (rows in arrayOf(store.all("panel_records"), store.pendingPanelUpdates())) {
            for (i in 0 until rows.length()) result.add(rows.getJSONObject(i).getString("matterId"))
        }
        return result
    }
    fun pinState(matter: JSONObject): JSONObject {
        val id = matter.getString("matterId")
        val existing = store.panelForMatter(id)
        val code = pinCode(matter)
        val provenance = matter.getJSONObject("meta").getJSONObject("provenance")
        val source = if (provenance.optString("kind") == "primary-assistant-reply") JSONObject().put("kind", "primary")
            .put("threadId", matter.getString("threadId")).put("turnId", provenance.getString("turnId")).put("replyId", provenance.getString("replyId"))
            .put("revision", provenance.getLong("replyRevision")).put("contractHash", provenance.getString("contractHash"))
            else JSONObject().put("kind", "matter").put("matterId", id)
        return JSONObject().put("canPin", code == null).put("panelId", existing?.getString("panelId") ?: JSONObject.NULL)
            .put("source", if (code == null) source else JSONObject.NULL).put("listRevision", revision()).also { if (code != null) it.put("code", code) }
    }
    fun pinCode(matter: JSONObject): String? {
        if (store.get("display_supersessions", matter.getString("matterId")) != null) return "STALE_SOURCE"
        val provenance = matter.getJSONObject("meta").getJSONObject("provenance")
        if (provenance.optString("kind") != "primary-assistant-reply") return null
        if (provenance.optString("replyPhase", "completed") != "completed") return "REPLY_INCOMPLETE"
        if (provenance.optString("contractHash") != services.contractHash()) return "SOURCE_CHANGED"
        val rows = store.pendingPanelUpdates()
        for (i in 0 until rows.length()) {
            val update = rows.getJSONObject(i)
            if (update.getString("originThreadId") != matter.getString("threadId")) continue
            if (update.optString("taskId").isEmpty()) continue
            if (update.optString("turnId").isNotEmpty()) {
                if (update.getString("turnId") == provenance.optString("turnId")) return "PANEL_UPDATE_PENDING"
            } else if (!(update.optJSONArray("knownReplies") ?: JSONArray()).let { known -> (0 until known.length()).any { known.optString(it) == provenance.optString("replyId") } }) return "PANEL_UPDATE_PENDING"
        }
        return null
    }

    fun composerReceipt(input: JSONObject): JSONObject {
        val requestId = input.getString("requestId")
        val thread = input.getString("threadId")
        val action = input.getString("action")
        if (action != "continue") {
            if (action == "sendMessage" && runtime.state { store.get("panel_updates", requestId) != null })
                throw IOException("REQUEST_ID_REUSED")
            return services.submissions.lookup(requestId, thread, input.getString("text"), input.optString("expectedTurnId").takeIf { it.isNotEmpty() }, composer = input.has("options"))
        }
        val args = JSONObject().put("requestId", requestId).put("panelId", input.getString("panelId"))
            .put("expectedSourceVersion", input.getLong("expectedSourceVersion")).put("text", input.getString("text"))
        val target = runtime.state { store.get("panel_updates", requestId) }
            ?: return JSONObject().put("requestId", requestId).put("threadId", thread).put("state", "missing")
        if (target.getString("originThreadId") != thread || target.getString("hash") != continueHash(args))
            throw IOException("REQUEST_ID_REUSED")
        val receipt = services.submissions.lookup(requestId, thread, input.getString("text"), panel = target, composer = input.has("options"))
        return (if (receipt.getString("state") == "missing") target.getJSONObject("submission") else receipt)
            .put("panelId", args.getString("panelId"))
    }

    private fun continueHash(input: JSONObject): String = PanelProtocol.hash("continue\n" + PanelProtocol.canonical(input))

    fun continueComposer(request: JSONObject): JSONObject {
        val args = JSONObject().put("requestId", request.getString("requestId")).put("panelId", request.getString("panelId"))
            .put("expectedSourceVersion", request.getLong("expectedSourceVersion")).put("text", request.getString("text"))
        return continuePanel(args, request)
    }

    private fun continuePanel(input: JSONObject, composerRequest: JSONObject? = null): JSONObject {
        val requestId = input.getString("requestId")
        val hash = continueHash(input)
        val existingSubmission = AgentGatewaySubmissions.existing(context.filesDir, requestId)
        var created = false
        val target = runtime.state(true) {
            val old = store.get("panel_updates", requestId)
            if (old != null) {
                if (old.getString("hash") != hash) throw IOException("IDEMPOTENCY_CONFLICT")
                old
            } else {
                if (existingSubmission != null || store.get("panel_receipts", requestId) != null || store.hasCardViewReceipt(requestId)) throw IOException("IDEMPOTENCY_CONFLICT")
                val record = panel(input.getString("panelId"))
                if (composerRequest != null && composerRequest.getString("threadId") != record.getString("originThreadId"))
                    throw IOException("SOURCE_CHANGED")
                expect(record.getLong("sourceVersion"), input.getLong("expectedSourceVersion"))
                val known = runtime.knownReplyIds(record.getString("originThreadId"))
                JSONObject().put("requestId", requestId).put("panelId", record.getString("panelId")).put("originThreadId", record.getString("originThreadId"))
                    .put("matterId", record.getString("matterId")).put("sourceVersion", record.getLong("sourceVersion")).put("hash", hash)
                    .put("text", input.getString("text"))
                    .put("knownReplies", known).put("settled", false).put("outcome", "pending").put("createdAt", System.currentTimeMillis())
                    .put("submission", JSONObject().put("requestId", requestId).put("threadId", record.getString("originThreadId")).put("state", "deliveryUnknown"))
                    .also { store.put("panel_updates", requestId, it); created = true }
            }
        }
        if (created) submitUpdate(target, composerRequest)
        runtime.recoverPanelUpdates()
        return runtime.state { submissionResult(store.get("panel_updates", requestId)!!, !created) }
    }

    /** Submits a stored update again after an interruption, with the composer options it was sent with. */
    internal fun resubmitUpdate(target: JSONObject): JSONObject {
        val prefs = context.getSharedPreferences("agent-settings", android.content.Context.MODE_PRIVATE)
        return submitUpdate(target, ComposerState.submission(prefs, target.getString("requestId")))
    }

    private fun submitUpdate(target: JSONObject, composerRequest: JSONObject?): JSONObject {
        val requestId = target.getString("requestId")
        val trusted = JSONObject()
        for (key in arrayOf("panelId", "originThreadId", "matterId", "sourceVersion", "requestId")) trusted.put(key, target.get(key))
        val publication = JSONObject().put("threadId", target.getString("originThreadId")).put("text", target.getString("text"))
            .put("requestId", requestId).put("panelUpdate", trusted)
        if (composerRequest != null) publication.put("options", composerRequest.getJSONObject("options"))
        val receipt = services.submissions.submit(requestId, target.getString("originThreadId"), target.getString("text"), {
            services.checkSubmit(target.getString("originThreadId"))
            services.checkScreenshot(publication)
            // The model gets the panel's current card next to the user's words, read after the target
            // check on every (re)submission so it describes the version this update is bound to.
            publication.put("panelContext", runtime.state(background = true) { checkTarget(target); panelContext(target) })
        }, { before -> services.publish(publication) { task ->
            before.persist(task)
            runtime.state(true, true) {
                checkTarget(target)
                val update = store.get("panel_updates", requestId)!!
                update.put("taskId", task)
                runtime.reservePanelTask(update)
                store.put("panel_updates", requestId, update)
            }
            runtime.observePanelTasks()
        } })
        runtime.state(true, true) {
            val update = store.get("panel_updates", requestId)!!
            update.put("submission", receipt)
            if (receipt.optString("state") == "notSent") settle(update, "not-sent", receipt.optString("code"))
            store.put("panel_updates", requestId, update)
        }
        services.notifyDirectory()
        return receipt
    }
    /** The card as the panel shows it plus the user's card-view state; ComposerInput drops capability refs. */
    private fun panelContext(target: JSONObject): String {
        val record = panel(target.getString("panelId"))
        val matterId = target.getString("matterId")
        val content = JSONObject()
        if (matterId.startsWith("nsh:")) {
            val nshMeta = record.optJSONObject("nshGenUi") ?: JSONObject()
            val presRef = nshMeta.optString("presentationRef", "panel:${record.getString("panelId")}")
            val projectId = nshMeta.optString("projectId", "")
            val projectRevision = nshMeta.optLong("projectRevision", 0L)
            val nshPayload = JSONObject()
                .put("panelId", record.getString("panelId"))
                .put("title", record.optString("title", ""))
                .put("presentationRef", presRef)
                .put("slug", nshMeta.optString("slug", ""))
                .put("projectId", projectId)
                .put("projectRevision", projectRevision)
                .put("artifactKey", nshMeta.optString("artifactKey", ""))
                .put(
                    "editInstruction",
                    "Update this NSH Panel in place by submitting a new NSH TSX revision via genui(action='submit_project') " +
                        "(or content call genui/builds/submit) with presentationRef='$presRef' and expectedProjectRevision=$projectRevision.",
                )
            if (projectId.isNotEmpty() && projectRevision > 0L) {
                runCatching {
                    val proj = GenUiCoordinator.get(context).call(
                        "genui/projects/get",
                        JSONObject().put("projectId", projectId).put("projectRevision", projectRevision),
                        GenUiCoordinator.Caller.owner(android.os.Process.myUid()),
                    )
                    nshPayload.put("entry", proj.optString("entry", "App.tsx"))
                    nshPayload.put("files", proj.optJSONObject("files") ?: JSONObject())
                    nshPayload.put("purpose", proj.optString("purpose", ""))
                }
            }
            content.put("nshPanel", nshPayload)
            return ComposerInput.panelContext(
                record.getString("title"),
                record.getString("panelId"),
                matterId,
                record.getLong("sourceVersion"),
                content,
            )
        }
        val matter = store.get("matters", matterId)
        if (matter == null) content.put("card", JSONObject.NULL).put("unavailable", true)
        else {
            content.put("card", PanelProtocol.copy(matter.optJSONObject("request") ?: matter.getJSONObject("baseRequest")))
        }
        val view = (if (matter == null) store.get("card_view_states", matterId) else cardViewsOrNull(matter))
        if (view != null) {
            val state = JSONObject()
            view.optJSONObject("ui")?.let { state.put("ui", it) }
            view.optJSONArray("review")?.takeIf { it.length() > 0 }?.let { state.put("review", it) }
            if (state.length() > 0) content.put("cardView", state)
        }
        return ComposerInput.panelContext(record.getString("title"), target.getString("panelId"), matterId, target.getLong("sourceVersion"), content)
    }
    private fun cardViewsOrNull(matter: JSONObject): JSONObject? = try { runtime.cardViews.read(matter) } catch (_: Exception) { null }
    private fun checkTarget(target: JSONObject) {
        val current = store.get("panel_records", target.getString("panelId")) ?: throw IOException("PANEL_NOT_FOUND")
        if (current.getString("originThreadId") != target.getString("originThreadId") || current.getString("matterId") != target.getString("matterId") ||
            current.getLong("sourceVersion") != target.getLong("sourceVersion")) throw IOException("STALE_SOURCE")
    }
    private fun submissionResult(update: JSONObject, replayed: Boolean): JSONObject = PanelProtocol.copy(update.getJSONObject("submission"))
        .put("panelId", update.getString("panelId")).put("update", updateReceipt(update)).put("replayed", replayed)
    private fun updateReceipt(update: JSONObject): JSONObject {
        val result = JSONObject()
        for (key in arrayOf("requestId", "panelId", "taskId", "originThreadId", "matterId", "sourceVersion", "turnId", "outcome", "code", "candidates", "publishedMatterId", "publishedSourceVersion", "settled", "createdAt", "updatedAt"))
            if (update.has(key)) result.put(key, update.get(key))
        return result
    }
    private fun latestUpdate(panelId: String): JSONObject? = store.latestPanelUpdate(panelId)?.let { updateReceipt(it) }

    fun publish(update: JSONObject, next: JSONObject) {
        val old = store.get("panel_records", update.getString("panelId"))
        if (old == null) { settle(update, "unpinned", "PANEL_NOT_FOUND"); return }
        if (old.getLong("sourceVersion") != update.getLong("sourceVersion") || old.getString("matterId") != update.getString("matterId")) {
            settle(update, "stale", "STALE_SOURCE"); return
        }
        val id = next.getString("matterId")
        val other = store.panelForMatter(id)
        if (other != null && other.getString("panelId") != old.getString("panelId")) { settle(update, "rejected", "SOURCE_ALREADY_PINNED"); return }
        val previous = runtime.requireMatter(old.getString("matterId"))
        if (previous.getString("matterId") != id) runtime.supersede(previous, update.getString("requestId"))
        runtime.cardViews.migrate(previous, next)
        old.put("matterId", id).put("sourceVersion", old.getLong("sourceVersion") + 1).put("updatedAt", System.currentTimeMillis())
        store.put("panel_records", old.getString("panelId"), old)
        update.put("publishedMatterId", id).put("publishedSourceVersion", old.getLong("sourceVersion"))
        settle(update, "published", null)
        advance()
        runtime.invalidateMatter(previous.getString("matterId")); runtime.invalidateMatter(id)
    }
    fun settle(update: JSONObject, outcome: String, code: String?) {
        update.put("settled", true).put("outcome", outcome).put("updatedAt", System.currentTimeMillis())
        if (code != null) update.put("code", code)
        store.put("panel_updates", update.getString("requestId"), update)
    }
    companion object {
        @JvmStatic fun get(context: Context): PanelRegistry = MatterRuntime.get(context).panels

        private val TURN_FIELDS = arrayOf("createdTurnId", "updatedTurnId")
        /** A turn's ID as the runtimes give them; anything else is not recorded. */
        private val TURN_ID = Regex("[A-Za-z0-9_.:@-]{1,128}")

        @JvmStatic
        fun nshPanelUuid(rawPanelId: String): String {
            val trimmed = rawPanelId.trim()
            return try {
                UUID.fromString(trimmed).toString()
            } catch (_: Exception) {
                if (trimmed.isEmpty()) {
                    UUID.randomUUID().toString()
                } else {
                    UUID.nameUUIDFromBytes("taku-nsh-panel:$trimmed".toByteArray(Charsets.UTF_8)).toString()
                }
            }
        }
    }
}

package org.agentos.assistant

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import org.agentos.genui.GenUiPin
import org.agentos.genui.GenUiToolchain
import org.agentos.genui.RenderTarget
import org.agentos.lab.FeedRank
import org.agentos.assistant.GenUiRetention.REQUESTS
import org.agentos.assistant.GenUiRetention.UNDER_WAY
import org.agentos.assistant.GenUiRetention.objects
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.TreeMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Authoritative Taku GenUI compilation coordinator, project-reuse catalog, and presentation binding store.
 * Both GUI surfaces (Chat, Panels, Home Feed) and Agent Open Access commands (`content://org.agentos.assistant.open-access`)
 * share this exact state, authorization, revision checks, and idempotency records.
 */
internal class GenUiCoordinator @JvmOverloads internal constructor(
    private val context: Context,
    later: (Long, Runnable) -> Unit,
    private val askModel: (JSONObject, Deadline) -> JSONObject = GenUiCardComposer::askBroker,
    /** Names who is signed in to Taku; empty when nobody is. */
    private val account: () -> String = { "" },
    private val clock: () -> Long = System::currentTimeMillis,
    /** Where the broker keeps the pictures it fetched for cards (CardMedia). */
    imageCache: File = File(TaskRuntime.ROOT, "card-media/cache"),
    /** Design cards while their callers go on: two at once, and one for each caller. */
    designers: NativeProviderJobs = NativeProviderJobs("taku-genui-designer", 2, 1),
    /** Measures how long a design takes, which [clock] cannot when it is set. */
    nanoClock: NativeAnswer.Clock = NativeAnswer.Clock(System::nanoTime),
) {
    private val lock = Any()
    private val rootDir = File(context.filesDir, "nsh-genui").apply { mkdirs() }
    private val projectsFile = File(rootDir, "projects.json")
    private val buildsFile = File(rootDir, "builds.json")
    private val bindingsFile = File(rootDir, "bindings.json")
    private val receiptsFile = File(rootDir, "receipts.json")

    private var projects: JSONObject = loadJson(projectsFile)
    private var builds: JSONObject = loadJson(buildsFile).also(::endInterruptedBuilds)
    private var bindings: JSONObject = loadJson(bindingsFile).also(::dropReminderCards)
    private val receipts: JSONObject = loadJson(receiptsFile)
    private val operations = GenUiReceipts(receipts, { saveJson(receiptsFile, receipts) }, clock)
    /** The presentations that data is on its way to. */
    private val pushing = HashSet<String>()
    /** By conversation, the turn under way. */
    private val activeTurns = ConcurrentHashMap<String, String>()
    private val recompilation = RetriedWork(later, ::recompileOutdated)
    private val designsFile = File(rootDir, "designs.json")
    private val ledger = GenUiDesignLedger(loadJson(designsFile), { saveJson(designsFile, it) })
    private val composer = GenUiCardComposer(lock, ledger, designers, askModel, ::compileDesign, account, clock, nanoClock)
    private val leases = GenUiLeases()
    private val images = GenUiImages(imageCache, File(rootDir, "images"), CardImageOwnership(account), clock)
    private val publications = GenUiPublications(
        lock, builds, bindings, { saveJson(buildsFile, builds) }, { saveJson(bindingsFile, bindings) },
        mapOf(FEED to HomeFeedDestination(::callHome), PANELS to PanelsDestination { PanelRegistry.get(context) }), later, clock,
    )

    // Last, and under the lock: what goes on from here runs on another thread and needs everything above.
    init {
        synchronized(lock) { publications.resume() }
    }

    /**
     * Who calls, as the provider that admitted the call knows it and never as the request says. Everything
     * is kept for the phone's owner and shared by all trusted callers; [uid] only says whose work something is.
     */
    class Caller(val ownerKey: String, val uid: Int) {
        companion object {
            /** A trusted caller [ComposerState.userError] found to be the phone's owner. */
            @JvmStatic fun owner(uid: Int) = Caller("u0", uid)
        }
    }

    @Throws(Exception::class)
    fun call(method: String, input: JSONObject, caller: Caller): JSONObject =
        if (method == "genui/cards/compose") cardsCompose(caller, input) else call(method, input, caller.ownerKey)

    private fun call(method: String, input: JSONObject, ownerKey: String): JSONObject = when (method) {
        "genui/capabilities" -> capabilities()
        "genui/turns/active" -> reportedTurn(input) { thread, turn -> activeTurns[thread] = turn }
        // Only the turn that ended: the next one may have begun before this is heard.
        "genui/turns/ended" -> reportedTurn(input) { thread, turn -> activeTurns.remove(thread, turn) }
        "genui/projects/find" -> projectsFind(ownerKey, input)
        "genui/projects/get" -> projectsGet(ownerKey, input)
        "genui/projects/recompile" -> projectsRecompile(ownerKey, input)
        "genui/builds/submit" -> buildsSubmit(ownerKey, input)
        "genui/builds/list" -> buildsList(ownerKey, input)
        "genui/builds/get" -> buildsGet(ownerKey, input)
        "genui/builds/cancel" -> buildsCancel(ownerKey, input)
        "genui/builds/open" -> buildsOpen(ownerKey, input)
        "genui/views/get" -> viewsGet(ownerKey, input)
        "genui/views/settle" -> viewsSettle(ownerKey, input)
        "genui/views/pushData" -> viewsPushData(ownerKey, input)
        "genui/views/dispatch" -> viewsDispatch(ownerKey, input)
        "genui/views/receipts/get" -> viewsReceiptsGet(ownerKey, input)
        else -> throw IOException("UNKNOWN_METHOD")
    }

    private fun reportedTurn(input: JSONObject, record: (threadId: String, turnId: String) -> Unit): JSONObject {
        val threadId = input.optString("threadId").trim()
        val turnId = input.optString("turnId").trim()
        if (threadId.isEmpty() || turnId.isEmpty()) throw IOException("INVALID_ARGUMENT")
        record(threadId, turnId)
        return JSONObject().put("threadId", threadId).put("turnId", turnId)
    }

    private fun capabilities(): JSONObject {
        val host = callRenderHost(HOST_AUTHORITY, "capabilities", JSONObject())
        host.put("hostInterface", HOST_INTERFACE)
        host.put("abi", TARGET_ABI)
        host.put("grantConditions", JSONObject().put("defaultPolicy", "deny").put("hostChannel", "taku.*"))
        return host
    }

    private fun projectsFind(ownerKey: String, input: JSONObject): JSONObject {
        val presentationRef = input.optString("presentationRef").trim()
        if (presentationRef.isEmpty()) throw IOException("INVALID_ARGUMENT")
        val query = input.optString("query").trim().lowercase(Locale.ROOT)
        val offset = input.optString("cursor").toIntOrNull()?.coerceAtLeast(0) ?: 0
        val limit = input.optInt("limit", 20).coerceIn(1, 50)

        val matches = ArrayList<JSONObject>()
        val arr = JSONArray()
        synchronized(lock) {
            val keys = projects.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val rev = projects.optJSONObject(key) ?: continue
                if (rev.optString("ownerKey") != ownerKey) continue
                if (!rev.optBoolean("reusable", false)) continue
                if (!rev.optBoolean("mountVerified", false)) continue
                if (!rev.optBoolean("sourceIndependentOfConversation", true)) continue
                val haystack = buildString {
                    append(rev.optString("projectId")).append(' ')
                    append(rev.optString("purpose")).append(' ')
                    append(rev.optJSONObject("inputContract")?.toString().orEmpty()).append(' ')
                    append(rev.optJSONArray("operationContract")?.toString().orEmpty())
                }.lowercase(Locale.ROOT)
                if (query.isNotEmpty() && !haystack.contains(query)) continue
                matches.add(rev)
            }
            matches.sortByDescending { it.optLong("createdAt", 0L) }
            val page = matches.drop(offset).take(limit)
            page.forEach { arr.put(projectSummary(it)) }
            if (page.count(GenUiRetention::revive) > 0) saveJson(projectsFile, projects)
        }
        val out = JSONObject()
            .put("presentationRef", presentationRef)
            .put("projects", arr)
            .put("totalCount", matches.size)
        if (offset + arr.length() < matches.size) {
            out.put("nextCursor", (offset + arr.length()).toString())
        }
        return out
    }

    private fun projectsGet(ownerKey: String, input: JSONObject): JSONObject {
        val projectId = input.optString("projectId").trim()
        val projectRevision = input.optLong("projectRevision", -1L)
        if (projectId.isEmpty() || projectRevision <= 0L) throw IOException("INVALID_ARGUMENT")
        val rev = synchronized(lock) { JSONObject(requestedProject(ownerKey, projectId, projectRevision).toString()) }
        return JSONObject()
            .put("projectId", rev.getString("projectId"))
            .put("projectRevision", rev.getLong("projectRevision"))
            .put("purpose", rev.optString("purpose"))
            .put("entry", rev.optString("entry", "App.tsx"))
            .put("files", rev.optJSONObject("files") ?: JSONObject())
            .put("assets", GenUiImages.declared(rev.optJSONObject("assets") ?: JSONObject()))
            .put("inputContract", rev.optJSONObject("inputContract") ?: JSONObject())
            .put("operationContract", rev.optJSONArray("operationContract") ?: JSONArray())
            .put("requiredCapabilities", rev.optJSONObject("requiredCapabilities") ?: JSONObject())
            .put("reusable", rev.optBoolean("reusable", false))
            .put("mountVerified", rev.optBoolean("mountVerified", false))
            .put("takuUiVersion", rev.optString("takuUiVersion"))
            .put("nshVersion", rev.optString("nshVersion"))
            .put("derivedFrom", rev.optJSONObject("derivedFrom") ?: JSONObject.NULL)
            .put("artifactKey", rev.optString("artifactKey"))
    }

    /** Under [lock]: the caller's stored project. Whoever asks for one may go on to show it, so it is not about to go any more. */
    private fun requestedProject(ownerKey: String, projectId: String, projectRevision: Long): JSONObject {
        val stored = projects.optJSONObject(projectKey(projectId, projectRevision)) ?: throw IOException("PROJECT_NOT_FOUND")
        if (stored.optString("ownerKey") != ownerKey) throw IOException("PERMISSION_DENIED")
        if (GenUiRetention.revive(stored)) saveJson(projectsFile, projects)
        return stored
    }

    /**
     * A surface was told that the bundle of this project is outdated. It names the project itself, since
     * a Home Feed card may have no binding. One that is unknown here, not the caller's, or under another
     * key is left alone, like one that needs nothing: the card shows its summary either way.
     */
    private fun projectsRecompile(ownerKey: String, input: JSONObject): JSONObject {
        val projectId = input.optString("projectId").trim()
        val projectRevision = input.optLong("projectRevision", -1L)
        val artifactKey = input.optString("artifactKey").trim()
        if (projectId.isEmpty() || projectRevision <= 0L || artifactKey.isEmpty()) throw IOException("INVALID_ARGUMENT")
        val key = projectKey(projectId, projectRevision)
        val known = synchronized(lock) {
            val project = projects.optJSONObject(key)?.takeIf { it.optString("ownerKey") == ownerKey && it.optString("artifactKey") == artifactKey }
            if (project != null) {
                // The render host lost the bundle, whatever the record says of it.
                val lost = input.optBoolean("missing", false) && GenUiToolchain.compiled(project)
                if (lost) GenUiToolchain.unstamp(project)
                if (GenUiRetention.revive(project) || lost) saveJson(projectsFile, projects)
            }
            project != null
        }
        val recompiling = known && recompileWaiting(key)
        val compiled = known && synchronized(lock) { projects.optJSONObject(key)?.let(GenUiToolchain::compiled) == true }
        return JSONObject().put("recompiling", recompiling).put("compiled", compiled)
    }

    private fun canonicalPresentationRef(rawRef: String): String {
        val trimmed = rawRef.trim()
        if (trimmed.startsWith("panel:")) {
            val rawPanelId = trimmed.removePrefix("panel:").trim()
            if (rawPanelId.isNotEmpty()) {
                return "panel:" + PanelRegistry.nshPanelUuid(rawPanelId)
            }
        }
        if (trimmed.startsWith("feed:")) {
            // The ID Home stores the card under, so what is checked here is the card that gets published.
            val cardId = trimmed.removePrefix("feed:").trim().replace(Regex("[^A-Za-z0-9._:-]"), "-").take(96)
            if (cardId.isNotEmpty()) return "feed:$cardId"
        }
        return trimmed
    }

    /** `chat:<threadId>`: names a conversation, not yet the turn whose answer the card belongs to. */
    private fun namesConversation(ref: String) = ref.startsWith("chat:") && ':' !in ref.removePrefix("chat:")

    /** Where Chat shows a card submitted for [ref]: under the turn [input] names, else the one under way. Null when neither is known. */
    private fun chatTurnRef(input: JSONObject, ref: String): String? {
        val thread = input.optString("threadId").trim().ifEmpty { ref.removePrefix("chat:").substringBefore(':').trim() }
        val turn = input.optString("turnId").trim().ifEmpty { activeTurns[thread].orEmpty() }
        return if (thread.isEmpty() || turn.isEmpty()) null else "chat:$thread:$turn"
    }

    /** The presentation a submit is for and, in Chat, the turn whose answer shows it; null when that turn is not known. */
    private class Destination(val ref: String, val turnRef: String?)

    /**
     * Where a submit goes. Asked once, when it arrives: the next turn may begin while it compiles. Each
     * turn has a card of its own, so the revision of an earlier turn's card is no conflict.
     */
    private fun destination(input: JSONObject): Destination {
        val ref = canonicalPresentationRef(input.optString("presentationRef"))
        val turnRef = if (ref.startsWith("chat:")) chatTurnRef(input, ref) else null
        return Destination(if (namesConversation(ref)) turnRef ?: ref else ref, turnRef)
    }

    /** The view [rawRef] names. For a conversation that is the card of the turn under way, else the one that changed last. */
    private fun viewRef(rawRef: String): String {
        val ref = canonicalPresentationRef(rawRef)
        if (!namesConversation(ref)) return ref
        return synchronized(lock) {
            chatTurnRef(JSONObject(), ref)?.takeIf(bindings::has)
                ?: bindings.keys().asSequence().filter { it == ref || it.startsWith("$ref:") }.maxByOrNull { bindings.getJSONObject(it).optLong("updatedAt") }
                ?: ref
        }
    }

    /**
     * Automatic reminders cards draw mail and calendar text for one Taku account, while a binding
     * belongs to the Android user and outlives the card. Their data therefore lives only in the card
     * itself, which its owner withdraws; earlier builds bound it here as well.
     */
    private fun dropReminderCards(stored: JSONObject) {
        val reminders = stored.keys().asSequence().filter { it.startsWith(REMINDER_CARDS) }.toList()
        if (reminders.isEmpty()) return
        reminders.forEach(stored::remove)
        saveJson(bindingsFile, stored)
    }

    /** No worker of an earlier process still compiles; whoever asked may ask again. */
    private fun endInterruptedBuilds(stored: JSONObject) {
        val left = stored.keys().asSequence().mapNotNull(stored::optJSONObject).filter { it.optString("state") in UNDER_WAY }.toList()
        if (left.isEmpty()) return
        for (build in left) build.put("state", "failed").put("diagnostics", Compilation.Failed("INTERRUPTED", "Taku Assistant restarted during the build").diagnostics())
        saveJson(buildsFile, stored)
    }

    private fun cardsCompose(caller: Caller, input: JSONObject): JSONObject {
        if ("feed:${input.optString("cardId")}".startsWith(REMINDER_CARDS)) throw IOException("RESERVED_PRESENTATION")
        return composer.compose(caller, input, PanelProtocol::hash)
    }

    /**
     * Compiles a designed [source] and nothing else: no presentation is bound to it and no other build of
     * [ref] ends for it. The build is named after the source and the toolchain, so the same step taken
     * again finds what it already made, and one of another version is made anew. A build that failed left
     * its revision free for another source of the project, so each attempt takes one of its own.
     */
    private fun compileDesign(ownerKey: String, ref: String, projectId: String, designKey: String, source: JSONObject, deadline: Deadline): JSONObject {
        val files = source.getJSONObject("files")
        val entry = source.getString("entry")
        val artifactKey = computeArtifactKey(ownerKey, entry, files, JSONObject(), false)
        val buildId = "bld-" + PanelProtocol.hash("$designKey\n${source.getString("sourceId")}\n$artifactKey").take(24)
        val project = synchronized(lock) {
            val before = builds.optJSONObject(buildId)
            if (before?.optString("state") == "compiled" && projects.has(projectKey(projectId, before.getLong("projectRevision")))) return JSONObject(before.toString())
            projectRecord(ownerKey, projectId, nextRevisionForProject(projectId), artifactKey, source).also { project ->
                builds.put(buildId, buildRecord(buildId, "", ownerKey, ref, project))
                saveJson(buildsFile, builds)
                leases.take(project, buildId)
            }
        }
        try {
            val outcome = compileBefore(deadline, project, buildId)
            return synchronized(lock) {
                val build = builds.getJSONObject(buildId)
                finishBuild(build, project, outcome)
                saveJson(buildsFile, builds)
                JSONObject(build.toString())
            }
        } finally {
            synchronized(lock) { leases.release(project, buildId) }
        }
    }

    /**
     * [compile] for a caller that is not to wait past [deadline]. The compiler's own limit begins only once it
     * has the build, so the call is left to a thread of its own; what it still answers after that is not used.
     */
    private fun compileBefore(deadline: Deadline, project: JSONObject, buildId: String): Compilation {
        synchronized(lock) { leases.take(project, buildId) }
        val compiling = FutureTask {
            try {
                compile(project) { put("buildId", buildId) }
            } finally {
                synchronized(lock) { leases.release(project, buildId) }
            }
        }
        Thread(compiling, "taku-genui-design-compiler").apply { isDaemon = true }.start()
        val outcome = try {
            compiling.get(deadline.remainingMs().toLong(), TimeUnit.MILLISECONDS).takeIf { deadline.remainingMs() > 0 }
        } catch (_: TimeoutException) {
            null
        } catch (failed: ExecutionException) {
            throw failed.cause ?: failed
        }
        if (outcome != null) return outcome
        // A compiler that hangs may not hear this either, and whoever waited is not to be held up by it.
        Thread({ callRenderHostEnvelope(COMPILER_AUTHORITY, "cancel", JSONObject().put("buildId", buildId)) }, "taku-genui-design-cancel").apply { isDaemon = true }.start()
        return Compilation.Failed("COMPILER_TIMEOUT", "The compiler did not finish the design in time")
    }

    /**
     * Compiles a project once for its request and, unless Chat or its caller shows it, has it shown. A build
     * that compiled and is not shown is a failure, and the same request again only tries to show that build.
     */
    private fun buildsSubmit(ownerKey: String, input: JSONObject): JSONObject {
        val built = submittedBuild(ownerKey, input)
        if (!built.has(GenUiPublications.PUBLISH)) return built
        val buildId = built.getString("buildId")
        publications.publishIfCurrent(buildId)
        val build = synchronized(lock) { GenUiPublications.view(builds.getJSONObject(buildId)) }
        if (built.has("replayed")) build.put("replayed", true)
        val publish = build.getJSONObject(GenUiPublications.PUBLISH)
        if (publish.getString(GenUiPublications.STATUS) != GenUiPublications.PUBLISHED) throw GenUiUnpublished(publish.getString(GenUiPublications.CODE), build)
        return build
    }

    private fun submittedBuild(ownerKey: String, input: JSONObject): JSONObject {
        val requestId = input.optString("requestId").trim()
        val destination = destination(input)
        val presentationRef = destination.ref
        if (requestId.isEmpty() || presentationRef.isEmpty()) throw IOException("INVALID_ARGUMENT")
        // Automatic reminders cards carry reply actions, times and a revision that only their owner, the
        // task service, publishes; an automatic publication here would replace one with a bare card.
        if (presentationRef.startsWith(REMINDER_CARDS) && !input.optBoolean("skipAutoPublish", false)) {
            throw IOException("RESERVED_PRESENTATION")
        }
        // The Feed is an inbox of events. Its publishers name no conversation; whoever does is answering one.
        if (publishesCard(input, presentationRef) && input.optString("threadId").isNotBlank()) throw IOException("FEED_NOT_FROM_CHAT")
        if (!input.has("expectedProjectRevision")) throw IOException("INVALID_ARGUMENT")
        val expectedRevision = input.optLong("expectedProjectRevision", -1L)
        if (expectedRevision < 0L) throw IOException("INVALID_ARGUMENT")
        val projectInput = input.optJSONObject("project") ?: throw IOException("INVALID_ARGUMENT")
        val params = input.optJSONObject("params")
        val fallbackText = input.optString("fallbackText", "")
        val minify = input.optBoolean("minify", false)
        // Reused by reference, or a new or derived source.
        val reusing = !projectInput.has("files") && projectInput.has("projectId") && projectInput.has("projectRevision")

        // Pictures are read and their account is asked for outside the lock, and only for a submit that is welcome so far.
        var pictures: GenUiImages.Resolved? = null
        if (reusing || GenUiImages.named(projectInput.optJSONObject("assets"))) {
            val stored = synchronized(lock) {
                admitted(ownerKey, requestId, input, presentationRef, expectedRevision)?.let { return it }
                (if (reusing) projectInput else input.optJSONObject("derivedFrom"))
                    ?.let { requestedProject(ownerKey, it.optString("projectId").trim(), it.optLong("projectRevision", -1L)) }
                    ?.optJSONObject("assets")?.let { JSONObject(it.toString()) }
            }
            if (reusing) stored?.let(images::requireOwn) else pictures = images.resolve(projectInput.getJSONObject("assets"), stored)
        }

        val buildId: String
        val project: JSONObject
        val bound: JSONObject?
        val awaited: String?
        synchronized(lock) {
            admitted(ownerKey, requestId, input, presentationRef, expectedRevision)?.let { return it }
            project = if (reusing) reusedProject(ownerKey, projectInput)
                else submittedProject(ownerKey, projectInput, pictures?.assets ?: projectInput.optJSONObject("assets") ?: JSONObject(), input.optJSONObject("derivedFrom"), minify)
            val requestedBuildId = input.optString("buildId").trim()
            buildId = requestedBuildId.takeIf { it.matches(Regex("^bld-[A-Za-z0-9_-]{8,32}$")) && !builds.has(it) }
                ?: ("bld-" + UUID.randomUUID().toString().take(12))
            // Any earlier build of this presentation still under way has been overtaken.
            for (key in builds.keys().asSequence().toList()) {
                val earlier = builds.optJSONObject(key)?.takeIf { it.optString("presentationRef") == presentationRef && it.optString("state") in UNDER_WAY } ?: continue
                earlier.put("state", "superseded").put("updatedAt", clock())
            }
            val record = buildRecord(buildId, requestId, ownerKey, presentationRef, project)
            pictures?.warnings?.takeIf { it.length() > 0 }?.let { record.put("warnings", it) }
            builds.put(buildId, record)
            submissions().put(requestId, submission(ownerKey, input).put("hash", submissionHash(input)).put("buildId", buildId))
            saveJson(buildsFile, builds)
            leases.take(project, buildId)
            bound = bindings.optJSONObject(presentationRef)?.let { JSONObject(it.toString()) }
            awaited = publications.awaited(bound)
        }

        val out = try {
            val surface = publishedOn(input, presentationRef)
            // Before it is compiled: a card or a panel that is changed or removed meanwhile is not the one it is for.
            val replaces = surface?.let { publications.replacedBy(it, place(it, input, presentationRef), bound) }
            val outcome = compile(project) { put("buildId", buildId).put("minify", minify) }
            synchronized(lock) {
                val build = builds.getJSONObject(buildId)
                val stillWanted = build.optString("state") in UNDER_WAY
                finishBuild(build, project, outcome)
                if (stillWanted && outcome is Compilation.Done && !presentationRef.startsWith(REMINDER_CARDS)) {
                    val previous = bindings.optJSONObject(presentationRef)
                    val candidate = candidate(previous, build, params, fallbackText, cardLayout(input), GenUiPin.asked(input))
                    if (surface == null) putBinding(ownerKey, presentationRef, GenUiBinding.next(previous, candidate), previous)
                    else publications.intend(build, surface, publication(surface, input, presentationRef, project, build, candidate), candidate, replaces, awaited)
                }
                if (!build.has(GenUiPublications.PUBLISH)) saveJson(buildsFile, builds)
                JSONObject(build.toString())
            }
        } finally {
            synchronized(lock) { leases.release(project, buildId) }
        }
        if (out.optString("state") == "compiled" && presentationRef.startsWith("chat:")) presentInTurn(destination, out)
        return out
    }

    /** Where, besides Chat, a build for [presentationRef] is to be shown; null when its caller does that, or nobody. */
    private fun publishedOn(input: JSONObject, presentationRef: String): String? = when {
        publishesCard(input, presentationRef) -> FEED
        presentationRef.startsWith("panel:") -> PANELS
        else -> null
    }?.takeIf { place(it, input, presentationRef).isNotEmpty() }

    /** What [surface] calls the presentation. */
    private fun place(surface: String, input: JSONObject, presentationRef: String): String =
        if (surface == FEED) presentationRef.removePrefix("feed:") else input.getString("presentationRef").trim().removePrefix("panel:").trim()

    /** What is sent to [surface] to have [build] shown there, in the frame of the [candidate] made of it. */
    private fun publication(surface: String, input: JSONObject, presentationRef: String, project: JSONObject, build: JSONObject, candidate: JSONObject): JSONObject {
        val place = place(surface, input, presentationRef)
        val title = project.optString("purpose").ifBlank { null }
        val text = input.optString("fallbackText").ifBlank { null }
        val request = JSONObject().put(GenUiDestination.PLACE, place)
        return if (surface == FEED) {
            request.put("card", feedCard(place, title ?: place, text ?: title ?: place, candidate, GenUiBinding.reference(build).put("presentationRef", presentationRef).put("params", input.optJSONObject("params") ?: JSONObject())))
        } else {
            // The turn whose answer leads to the panel, by the rule for a card of the conversation: the one named, else the one under way.
            val thread = input.optString("threadId").trim()
            request.put("title", title ?: text ?: place).put("originThreadId", thread)
                .put("originTurnId", input.optString("turnId").trim().ifEmpty { activeTurns[thread].orEmpty() })
                .put("project", GenUiBinding.reference(build))
        }
    }

    private fun publishesCard(input: JSONObject, presentationRef: String) = presentationRef.startsWith("feed:") && !input.optBoolean("skipAutoPublish", false)

    /** Under [lock]: refuses a submit that is not the caller's or not up to date; answers one that was made already. */
    private fun admitted(ownerKey: String, requestId: String, input: JSONObject, presentationRef: String, expectedRevision: Long): JSONObject? {
        replayed(ownerKey, requestId, input)?.let { return it }
        val currentBinding = bindings.optJSONObject(presentationRef)
        if (currentBinding != null && currentBinding.optString("ownerKey") != ownerKey) throw IOException("PERMISSION_DENIED")
        if ((currentBinding?.optLong("projectRevision", 0L) ?: 0L) != expectedRevision) throw IOException("VERSION_CONFLICT")
        return null
    }

    /** Under [lock]: the build this request already made, unless it ended in what may pass. */
    private fun replayed(ownerKey: String, requestId: String, input: JSONObject): JSONObject? {
        val prior = submissions().optJSONObject(requestId) ?: return null
        if (!prior.has("buildId")) {
            if (sameSubmitter(prior, submission(ownerKey, input))) throw IOException("BUILD_CANCELLED")
            return null
        }
        if (prior.optString("ownerKey") != ownerKey || !submittedBefore(prior, input)) throw IOException("IDEMPOTENCY_CONFLICT")
        if (mayBeTriedAgain(prior)) {
            if (prior.optBoolean(CANCELLED)) throw IOException("BUILD_CANCELLED")
            return null
        }
        val build = builds.optJSONObject(prior.getString("buildId")) ?: throw IOException("BUILD_NOT_FOUND")
        return JSONObject(build.toString()).put("replayed", true)
    }

    /** Under [lock]: by the request that submitted it, which build was admitted, or that it was cancelled before it arrived. */
    private fun submissions(): JSONObject = builds.optJSONObject(REQUESTS) ?: JSONObject().also { builds.put(REQUESTS, it) }

    /** Who submits [input]: a request belongs to one turn of one conversation, where it is made in one. */
    private fun submission(ownerKey: String, input: JSONObject) = JSONObject().put("ownerKey", ownerKey)
        .put("threadId", input.optString("threadId").trim()).put("turnId", input.optString("turnId").trim())

    private fun sameSubmitter(one: JSONObject, other: JSONObject) = SUBMITTER.all { one.opt(it) == other.opt(it) }

    /** What [input] asks for. The ID a build is to have says nothing about that, and a repeated request names another. */
    private fun submissionHash(input: JSONObject): String {
        val meaning = JSONObject()
        for (field in input.keys()) if (field != "buildId") meaning.put(field, input.get(field))
        return SUBMISSION_HASH + PanelProtocol.hash(PanelProtocol.canonical(meaning))
    }

    /** Under [lock]: whether [prior] was submitted with the same content. One hashed with its build ID is hashed anew once it matches. */
    private fun submittedBefore(prior: JSONObject, input: JSONObject): Boolean {
        val hash = submissionHash(input)
        if (prior.optString("hash").startsWith(SUBMISSION_HASH)) return prior.getString("hash") == hash
        val asSubmitted = JSONObject()
        for (field in input.keys()) asSubmitted.put(field, input.get(field))
        val same = listOf(prior.getString("buildId"), null).any { PanelProtocol.hash(canonicalJson(asSubmitted.put("buildId", it))) == prior.optString("hash") }
        if (same) {
            prior.put("hash", hash)
            saveJson(buildsFile, builds)
        }
        return same
    }

    // Its artifact key is the one this revision's cards and panels name, whichever version it was computed
    // with: a second key would compile the same source twice and be missed by the next update.
    private fun reusedProject(ownerKey: String, input: JSONObject): JSONObject =
        JSONObject(requestedProject(ownerKey, input.optString("projectId").trim(), input.optLong("projectRevision", -1L)).toString())

    private fun submittedProject(ownerKey: String, input: JSONObject, assets: JSONObject, derivedFrom: JSONObject?, minify: Boolean): JSONObject {
        val origin = derivedFrom?.let {
            val projectId = it.optString("projectId").trim()
            val revision = it.optLong("projectRevision", -1L)
            requestedProject(ownerKey, projectId, revision)
            JSONObject().put("projectId", projectId).put("projectRevision", revision)
        }
        val supplied = input.optString("projectId").trim()
        val projectId = if (supplied.isNotEmpty() && !isProjectOwnedByOther(supplied, ownerKey)) supplied else "proj-" + UUID.randomUUID().toString().take(12)
        val files = input.optJSONObject("files") ?: throw IOException("INVALID_PROJECT")
        // Deterministic over owner, source & asset digests, settings, deps, compiler, ABI, runtime, host.
        val artifactKey = computeArtifactKey(ownerKey, input.optString("entry").ifBlank { "App.tsx" }, files, GenUiImages.content(assets), minify)
        return projectRecord(ownerKey, projectId, nextRevisionForProject(projectId), artifactKey, input).put("assets", assets).put("derivedFrom", origin ?: JSONObject.NULL)
    }

    /** A project revision as it is stored once it has compiled. */
    private fun projectRecord(ownerKey: String, projectId: String, revision: Long, artifactKey: String, source: JSONObject) = JSONObject()
        .put("ownerKey", ownerKey)
        .put("projectId", projectId)
        .put("projectRevision", revision)
        .put("artifactKey", artifactKey)
        .put("purpose", source.optString("purpose").trim())
        .put("entry", source.optString("entry").ifBlank { "App.tsx" })
        .put("files", source.getJSONObject("files"))
        .put("assets", source.optJSONObject("assets") ?: JSONObject())
        .put("inputContract", source.optJSONObject("inputContract") ?: JSONObject())
        .put("operationContract", source.optJSONArray("operationContract") ?: JSONArray())
        .put("requiredCapabilities", source.optJSONObject("requiredCapabilities") ?: JSONObject())
        .put("reusable", source.optBoolean("reusable", false))
        .put("sourceIndependentOfConversation", source.optBoolean("sourceIndependentOfConversation", true))
        .put("mountVerified", false)
        .put("derivedFrom", JSONObject.NULL)
        .put("createdAt", clock())

    private fun buildRecord(buildId: String, requestId: String, ownerKey: String, presentationRef: String, project: JSONObject) = JSONObject()
        .put("buildId", buildId)
        .put("requestId", requestId)
        .put("ownerKey", ownerKey)
        .put("presentationRef", presentationRef)
        .put("projectId", project.getString("projectId"))
        .put("projectRevision", project.getLong("projectRevision"))
        .put("derivedFrom", project.opt("derivedFrom") ?: JSONObject.NULL)
        .put("artifactKey", project.getString("artifactKey"))
        .put("reused", false)
        .put("state", "compiling")
        .put("diagnostics", JSONObject.NULL)
        .put("createdAt", clock())
        .put("updatedAt", clock())

    /** Everything of [project] that fits in the call; [compile] sends the pictures beside it. */
    private fun compileRequest(project: JSONObject) = JSONObject()
        .put("projectId", project.getString("projectId"))
        .put("projectRevision", project.getLong("projectRevision"))
        .put("artifactKey", project.getString("artifactKey"))
        .put("entry", project.optString("entry", "App.tsx"))
        .put("files", project.optJSONObject("files") ?: JSONObject())
        .put("assets", GenUiImages.inline(project.optJSONObject("assets") ?: JSONObject()))
        .put("grantedCapabilities", project.optJSONObject("requiredCapabilities") ?: JSONObject())

    /**
     * Under [lock]: records what became of [build], and with a bundle the project it is of, whether that
     * is new or reused. A build that was cancelled or overtaken meanwhile keeps saying so.
     */
    private fun finishBuild(build: JSONObject, project: JSONObject, outcome: Compilation) {
        val now = clock()
        val key = projectKey(project.getString("projectId"), project.getLong("projectRevision"))
        val wanted = build.optString("state") in UNDER_WAY
        when (outcome) {
            is Compilation.Done -> if (wanted || projects.has(key)) storeProject(key, project, outcome.manifest, now)
            is Compilation.Failed -> recordOutcome(key, outcome)
        }
        if (!wanted) return
        build.put("updatedAt", now)
        when (outcome) {
            is Compilation.Done -> build.put("state", "compiled").put("reused", outcome.manifest.optBoolean("reused", false))
                .put("bundleBytes", outcome.manifest.optInt("bundleBytes", 0))
                .put("bundleSha256", outcome.manifest.optString("bundleSha256"))
                .put("compileMs", outcome.manifest.optDouble("compileMs", 0.0))
                .put("assets", outcome.manifest.optJSONArray("assets") ?: JSONArray())
                .put("natives", outcome.manifest.optJSONArray("natives") ?: JSONArray())
                .put("diagnostics", JSONObject.NULL)
            is Compilation.Failed -> build.put("state", if (outcome.code == "CANCELLED") "cancelled" else "failed").put("diagnostics", outcome.diagnostics())
        }
    }

    private fun storeProject(key: String, project: JSONObject, manifest: JSONObject, now: Long) {
        val stored = projects.optJSONObject(key) ?: project.also { projects.put(key, it) }
        GenUiToolchain.stamp(stored).put("natives", manifest.optJSONArray("natives") ?: JSONArray()).remove(REFUSAL)
        GenUiRetention.use(stored, now)
        saveJson(projectsFile, projects)
    }

    /** [build] as a presentation is bound to it, with what is not said taken from its [previous] version. */
    private fun candidate(previous: JSONObject?, build: JSONObject, params: JSONObject?, fallbackText: String, layout: JSONObject?, pin: JSONObject?): JSONObject {
        val candidate = JSONObject(build.toString())
            .put("params", params ?: previous?.optJSONObject("params") ?: JSONObject())
            .put("fallbackText", fallbackText.ifEmpty { previous?.optString("fallbackText", "").orEmpty() })
        (layout ?: previous?.optJSONObject("layout"))?.let { candidate.put("layout", it) }
        (pin ?: previous?.optJSONObject("pin"))?.let { candidate.put("pin", it) }
        return candidate
    }

    /** The frame Home is asked to give a Feed card, or null when [input] does not say. What Home does not know becomes the plain full card. */
    private fun cardLayout(input: JSONObject): JSONObject? = input.optJSONObject("layout")?.let { asked ->
        JSONObject()
            .put("span", asked.optString("span").takeIf { it in CARD_SPANS } ?: PLAIN_SPAN)
            .put("surface", asked.optString("surface").takeIf { it in CARD_SURFACES } ?: PLAIN_SURFACE)
    }

    private fun putBinding(ownerKey: String, ref: String, binding: JSONObject, previous: JSONObject?) {
        bindings.put(
            ref,
            binding.put("presentationRef", ref).put("ownerKey", ownerKey).put("dataRevision", previous?.optLong("dataRevision", 0L) ?: 0L).put("updatedAt", clock()),
        )
        saveJson(bindingsFile, bindings)
    }

    /** A new version of an earlier turn's card also shows under the answer of the turn that made it. [out] says where that is. */
    private fun presentInTurn(destination: Destination, out: JSONObject) {
        destination.turnRef?.let { targetRef ->
            synchronized(lock) {
                val srcBinding = bindings.optJSONObject(destination.ref)
                if (srcBinding != null && targetRef != destination.ref) {
                    bindings.put(targetRef, JSONObject(srcBinding.toString()).put("presentationRef", targetRef))
                    saveJson(bindingsFile, bindings)
                }
            }
            out.put("presentationRef", targetRef)
        }
        out.put("surface", "chat")
    }

    /** Whether [request] ended in a failure that was not its project's, so the same request compiles again. */
    private fun mayBeTriedAgain(request: JSONObject): Boolean {
        val build = builds.optJSONObject(request.optString("buildId")) ?: return false
        return build.optString("state") == "failed" &&
            GenUiToolchain.mayPass(build.optJSONObject("diagnostics")?.optString("code").orEmpty())
    }

    /** What became of one compilation. */
    private sealed interface Compilation {
        class Done(val manifest: JSONObject) : Compilation

        class Failed(val code: String, val message: String) : Compilation {
            fun diagnostics(): JSONObject = JSONObject().put("code", code).put("message", message)
        }
    }

    /**
     * Has the render host compile [project]; every compilation goes through here. Taku Assistant and the
     * render host are updated apart, and an earlier compiler answers with the bundle it already has. So
     * an answer counts only when it is of this version and, for a bundle, under the key that was asked for.
     */
    private fun compile(project: JSONObject, options: JSONObject.() -> Unit): Compilation {
        val request = compileRequest(project).apply(options)
        leases.awaitPruned()
        val pictures = try {
            images.open(project.optJSONObject("assets") ?: JSONObject())
        } catch (denied: CardImageOwnership.Denied) {
            return Compilation.Failed(denied.message!!, "The project's pictures belong to another Taku account")
        } catch (_: IOException) {
            return Compilation.Failed("STORAGE_UNAVAILABLE", "The project's pictures cannot be read")
        }
        val reply = pictures.use { callRenderHostEnvelope(COMPILER_AUTHORITY, "bundle", request, it?.extras()) }
        val manifest = reply.optJSONObject("result")?.takeIf { reply.optBoolean("ok", false) }
        val code = reply.optString("code", "COMPILE_FAILED")
        return when {
            manifest != null && GenUiToolchain.compiled(manifest) &&
                manifest.optString("artifactKey") == request.getString("artifactKey") -> Compilation.Done(manifest)
            manifest == null && (GenUiToolchain.compiled(reply) || GenUiToolchain.mayPass(code)) ->
                Compilation.Failed(code, reply.optString("message", "Compilation failed"))
            else -> Compilation.Failed(
                GenUiToolchain.COMPILER_OUTDATED,
                "The on-device compiler is not of Taku Assistant's version; submit again once both are updated",
            )
        }
    }

    /**
     * Keeps with the stored project [key] what [outcome] says about it, under [lock]: that it is of this
     * version, or why this version cannot compile it. After a failure that may pass it stays outdated.
     */
    private fun recordOutcome(key: String, outcome: Compilation) {
        val project = projects.optJSONObject(key)?.takeUnless(GenUiToolchain::compiled) ?: return
        when (outcome) {
            is Compilation.Done -> {
                GenUiToolchain.stamp(project).remove(REFUSAL)
                GenUiRetention.use(project, clock())
            }
            is Compilation.Failed -> {
                if (GenUiToolchain.mayPass(outcome.code)) return
                project.put(REFUSAL, GenUiToolchain.stamp(outcome.diagnostics()))
            }
        }
        saveJson(projectsFile, projects)
    }

    /** Whether [project] is of another version and this one has not refused its source. */
    private fun awaitsCompilation(project: JSONObject): Boolean =
        !GenUiToolchain.compiled(project) && project.optJSONObject(REFUSAL)?.let(GenUiToolchain::compiled) != true

    /**
     * Compiles the projects made with an earlier NSH or taku-ui again in the background, and retries
     * those a busy, stopped or not yet updated compiler left out. Starts over when that is under way.
     */
    fun recompileInBackground() = recompilation.restart()

    /**
     * Gives the stored project [key] another round if it still waits; retries under way go on as they are.
     * False when there is nothing to wait for.
     */
    private fun recompileWaiting(key: String): Boolean {
        val waiting = synchronized(lock) { projects.optJSONObject(key)?.let(::awaitsCompilation) == true }
        if (waiting) recompilation.start()
        return waiting
    }

    /**
     * Compiles each project that awaits it, from its stored source and under the artifact key its cards
     * and panels name. The render host shows none of them until then. True when some still wait.
     */
    private fun recompileOutdated(): Boolean {
        val outdated = synchronized(lock) {
            projects.keys().asSequence().mapNotNull { key ->
                projects.optJSONObject(key)?.takeIf(::awaitsCompilation)?.let { key to JSONObject(it.toString()) }
            }.toList()
        }
        var waiting = false
        for ((key, project) in outdated) {
            val outcome = try {
                synchronized(lock) { leases.take(project) }
                compile(project) { put("published", true) }
            } catch (damaged: JSONException) {
                Compilation.Failed("INVALID_PROJECT", "The stored project is incomplete: ${damaged.message}")
            } finally {
                synchronized(lock) { leases.release(project) }
            }
            if (outcome is Compilation.Failed) {
                Log.w(TAG, "$key is not compiled for this version: ${outcome.code}")
                waiting = waiting || GenUiToolchain.mayPass(outcome.code)
            }
            // A write that fails must not keep the other projects from being compiled. The next start asks
            // for this one again and is given the bundle that is there.
            try {
                synchronized(lock) { recordOutcome(key, outcome) }
            } catch (failure: IOException) {
                Log.w(TAG, "$key was not recorded", failure)
            }
        }
        return waiting
    }

    /**
     * Forgets what nothing shows, returns to, builds or may reuse, and has the render host delete its
     * bundles. The Home Feed and the render host are asked first, since their cards and views name projects
     * themselves; without either answer nothing is known to be unused, and nothing goes. A project goes in
     * a later round than the one that found it unused, and its bundle with it.
     */
    fun tidy(now: Long = clock()) {
        val home = homeCards() ?: return
        val views = answered(HOST_AUTHORITY, "view/list") { it.getJSONArray("views").objects() } ?: return
        // From here on a compilation waits, so that none is given a bundle that is about to be deleted.
        leases.pruning {
            val keep = synchronized(lock) {
                // A card published since then can name a project that nothing else does. What goes now goes as of this answer.
                if (homeCards()?.eventCursor != home.eventCursor) {
                    Log.i(TAG, "unused projects stay: the Home Feed changed meanwhile")
                    return@pruning
                }
                if (GenUiRetention.dropBindings(bindings, home, now)) saveJson(bindingsFile, bindings)
                ledger.drop(home.ids, now - GenUiRetention.RETENTION_MS)
                val live = liveReferences(home, views, now)
                if (GenUiRetention.retireProjects(projects, live, now)) saveJson(projectsFile, projects)
                images.prune(GenUiRetention.images(projects), now - GenUiRetention.BUNDLE_GRACE_MS)
                if (GenUiRetention.dropHistory(builds, receipts, now)) {
                    saveJson(buildsFile, builds)
                    saveJson(receiptsFile, receipts)
                }
                projects.keys().asSequence().mapNotNullTo(live.bundles) { projects.optJSONObject(it)?.optString("artifactKey") }
            }
            val pruned = callRenderHostEnvelope(
                COMPILER_AUTHORITY,
                "pruneArtifacts",
                JSONObject().put("keepKeys", JSONArray(keep)).put("minAgeMs", GenUiRetention.BUNDLE_GRACE_MS),
            )
            Log.i(TAG, "kept ${keep.size} bundles; ${pruned.optJSONObject("result") ?: pruned.optString("code")}")
        }
    }

    private fun homeCards() = answered(HOME_FEED_AUTHORITY, "feed/projects") { GenUiRetention.HomeCards.parse(it) }

    private fun <T> answered(authority: String, method: String, parse: (JSONObject) -> T): T? {
        val answer = callRenderHostEnvelope(authority, method, JSONObject())
        val value = answer.optJSONObject("result")?.takeIf { answer.optBoolean("ok", false) }?.let { runCatching { parse(it) }.getOrNull() }
        if (value == null) Log.w(TAG, "unused projects stay: $method ${answer.optString("code", "INVALID_ANSWER")}")
        return value
    }

    /** Under [lock]: everything that names a project or a bundle. Nothing else keeps one from being deleted. */
    private fun liveReferences(home: GenUiRetention.HomeCards, views: List<JSONObject>, now: Long) = GenUiReferences().also { live ->
        GenUiRetention.addStored(live, bindings, builds, now)
        home.projects.forEach(live::add)
        views.forEach(live::add)
        ledger.builds().forEach(live::add)
        leases.projects().forEach(live::add)
    }

    /** [project] as a card of its own on the Home Feed, with the layout and the pin of [candidate]. */
    private fun feedCard(cardId: String, title: String, summary: String, candidate: JSONObject, project: JSONObject): JSONObject {
        val now = clock()
        return JSONObject()
            .put("schema", "taku.feed-card/1")
            .put("id", cardId)
            .put("source", JSONObject().put("id", "agent").put("app", "Taku"))
            .put("layout", candidate.optJSONObject("layout") ?: JSONObject().put("span", PLAIN_SPAN).put("surface", PLAIN_SURFACE))
            .put("rank", FeedRank.of(FeedRank.PLAIN, now))
            .put("createdAt", now)
            .put("pinned", false)
            .put("summary", summary.trim().take(200).ifBlank { cardId })
            .put("pin", GenUiPin.of(candidate.optJSONObject("pin"), title, summary))
            .put("ui", JSONObject().put("catalog", "taku-nsh-1").put("project", project))
            .put("actions", JSONObject())
    }

    private fun callHome(method: String, input: JSONObject): JSONObject {
        val answer = callRenderHostEnvelope(HOME_FEED_AUTHORITY, method, input)
        return if (answer.optString("code") == "RENDER_HOST_UNAVAILABLE" || answer.optBoolean(UNANSWERED, false)) answer.put("code", HomeFeedDestination.UNAVAILABLE) else answer
    }

    private fun buildsList(ownerKey: String, input: JSONObject): JSONObject {
        val rawRef = input.optString("presentationRef").trim()
        val presentationRef = if (rawRef.isNotEmpty()) canonicalPresentationRef(rawRef) else ""
        val ofConversation = namesConversation(presentationRef)
        val offset = input.optString("cursor").toIntOrNull()?.coerceAtLeast(0) ?: 0
        val limit = input.optInt("limit", 20).coerceIn(1, 50)
        val rows = ArrayList<JSONObject>()
        synchronized(lock) {
            val keys = builds.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (k == REQUESTS) continue
                val b = builds.optJSONObject(k) ?: continue
                if (b.optString("ownerKey") != ownerKey) continue
                val builtFor = b.optString("presentationRef")
                if (presentationRef.isNotEmpty() && builtFor != presentationRef && !(ofConversation && builtFor.startsWith("$presentationRef:"))) continue
                rows.add(GenUiPublications.view(b))
            }
        }
        rows.sortByDescending { it.optLong("createdAt", 0L) }
        val page = rows.drop(offset).take(limit)
        val arr = JSONArray()
        page.forEach { arr.put(it) }
        val out = JSONObject().put("builds", arr).put("totalCount", rows.size)
        if (offset + page.size < rows.size) out.put("nextCursor", (offset + page.size).toString())
        return out
    }

    private fun buildsGet(ownerKey: String, input: JSONObject): JSONObject {
        val buildId = input.optString("buildId").trim()
        if (buildId.isEmpty()) throw IOException("INVALID_ARGUMENT")
        return synchronized(lock) {
            val b = builds.optJSONObject(buildId) ?: throw IOException("BUILD_NOT_FOUND")
            if (b.optString("ownerKey") != ownerKey) throw IOException("PERMISSION_DENIED")
            GenUiPublications.view(b)
        }
    }

    /**
     * Cancels the build named by `buildId`, or whatever build the request `submitRequestId` of a turn made
     * or is still to make: whoever stops a turn does not know yet which build its submit was given. One that
     * has compiled and still waits to be shown is not shown any more.
     */
    private fun buildsCancel(ownerKey: String, input: JSONObject): JSONObject {
        val buildId = input.optString("buildId").trim()
        val submitRequestId = input.optString("submitRequestId").trim()
        if (buildId.isEmpty() == submitRequestId.isEmpty() || input.optString("requestId").isBlank()) throw IOException("INVALID_ARGUMENT")
        return cancelBuild(ownerKey, buildId.ifEmpty { cancelSubmission(submitRequestId, submission(ownerKey, input)) ?: return JSONObject().put("state", "cancelled") })
    }

    /** The build that [requestId] of [submitter] was admitted as; null when it has not arrived, and then it is refused when it does. */
    private fun cancelSubmission(requestId: String, submitter: JSONObject): String? {
        if (submitter.getString("threadId").isEmpty() || submitter.getString("turnId").isEmpty()) throw IOException("INVALID_ARGUMENT")
        return synchronized(lock) {
            val known = submissions().optJSONObject(requestId)
            if (known?.has("buildId") == true && !sameSubmitter(known, submitter)) throw IOException("BUILD_NOT_FOUND")
            // Also once it has a build: one that failed for now would be made again by the same request.
            submissions().put(requestId, (known?.takeIf { it.has("buildId") } ?: submitter).put(CANCELLED, true).put("cancelledAt", clock()))
            saveJson(buildsFile, builds)
            known?.optString("buildId")?.ifEmpty { null }
        }
    }

    private fun cancelBuild(ownerKey: String, buildId: String): JSONObject {
        val shouldForward = synchronized(lock) {
            val b = builds.optJSONObject(buildId) ?: throw IOException("BUILD_NOT_FOUND")
            if (b.optString("ownerKey") != ownerKey) throw IOException("PERMISSION_DENIED")
            val state = b.optString("state")
            if (state in UNDER_WAY) {
                b.put("state", "cancelled").put("updatedAt", clock())
                saveJson(buildsFile, builds)
                true
            } else {
                publications.cancel(b)
                false
            }
        }
        if (shouldForward) callRenderHostEnvelope(COMPILER_AUTHORITY, "cancel", JSONObject().put("buildId", buildId))
        return synchronized(lock) {
            GenUiPublications.view(builds.getJSONObject(buildId))
        }
    }

    private fun buildsOpen(ownerKey: String, input: JSONObject): JSONObject {
        val buildId = input.optString("buildId").trim()
        if (buildId.isEmpty()) throw IOException("INVALID_ARGUMENT")
        val (build, binding) = synchronized(lock) {
            val b = builds.optJSONObject(buildId) ?: throw IOException("BUILD_NOT_FOUND")
            if (b.optString("ownerKey") != ownerKey) throw IOException("PERMISSION_DENIED")
            if (b.optString("state") != "compiled") throw IOException("BUILD_NOT_COMPILED")
            val ref = b.getString("presentationRef")
            val bind = bindings.optJSONObject(ref)
            JSONObject(b.toString()) to bind?.let { JSONObject(it.toString()) }
        }
        val ref = build.getString("presentationRef")
        if (ref.startsWith("panel:")) {
            val panelId = ref.removePrefix("panel:").trim()
            if (panelId.isNotEmpty()) {
                PanelRegistry.get(context).call("open", JSONObject().put("panelId", panelId))
                return JSONObject()
                    .put("buildId", buildId)
                    .put("presentationRef", ref)
                    .put("panelId", panelId)
                    .put("surface", "panels")
                    .put("status", "opening")
            }
        }
        val intent = Intent().apply {
            component = ComponentName(RENDER_HOST_PACKAGE, "$RENDER_HOST_PACKAGE.RenderActivity")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra("artifactKey", build.getString("artifactKey"))
            putExtra("presentationRef", ref)
            putExtra("projectId", build.getString("projectId"))
            putExtra("projectRevision", build.getLong("projectRevision"))
            putExtra("buildId", buildId)
            binding?.takeIf { GenUiBinding.names(it, build) }?.let { putExtra("publication", it.optString("publication")) }
            putExtra("surface", surfaceOf(ref))
            binding?.optJSONObject("params")?.let { putExtra("paramsJson", it.toString()) }
            binding?.optString("fallbackText")?.takeIf { it.isNotEmpty() }?.let { putExtra("fallbackText", it) }
        }
        val options = android.app.ActivityOptions.makeBasic()
            .setShareIdentityEnabled(true)
            .toBundle()
        context.startActivity(intent, options)
        return JSONObject()
            .put("buildId", buildId)
            .put("presentationRef", ref)
            .put("status", "opening")
    }

    private fun viewsGet(ownerKey: String, input: JSONObject): JSONObject {
        val ref = viewRef(input.optString("presentationRef"))
        if (ref.isEmpty()) throw IOException("INVALID_ARGUMENT")
        val bound = boundView(ownerKey, ref)
        // Someone is about to look at this card: a project whose retries are spent gets another round.
        if (bound != null && GenUiBinding.shows(bound)) {
            recompileWaiting(projectKey(bound.getString("projectId"), bound.getLong("projectRevision")))
        }
        val liveEnv = callRenderHostEnvelope(HOST_AUTHORITY, "view/get", JSONObject().put("presentationRef", ref))
        val live = liveEnv.optJSONObject("result") ?: JSONObject()
        val mountOutcome = live.optString("mountOutcome", "unmounted")
        // The dedicated screen has no view in a Taku app that reports for it. A Feed card's view reports itself,
        // and only it knows which publication of the card was drawn.
        if (bound != null && !ref.startsWith("feed:") && mountOutcome in DEDICATED_OUTCOMES) {
            val failure = JSONObject().put("code", "RUNTIME_ERROR").put("message", live.optString("error"))
            val rolledBack = synchronized(lock) { settle(ownerKey, ref, live, mountOutcome == "mounted", failure) }.rolledBack
            rolledBack.forEach(::restorePanel)
        }
        val binding = boundView(ownerKey, ref)

        return JSONObject()
            .put("presentationRef", ref)
            .put("projectId", binding?.optString("projectId") ?: live.optString("projectId", ""))
            .put("projectRevision", binding?.optLong("projectRevision", 0L) ?: live.optLong("projectRevision", 0L))
            .put("derivedFrom", binding?.opt("derivedFrom") ?: JSONObject.NULL)
            .put("reused", binding?.optBoolean("reused", false) ?: false)
            .put("artifactKey", binding?.optString("artifactKey") ?: live.optString("artifactKey", ""))
            .put("buildId", binding?.optString("buildId", "").orEmpty())
            .put("params", binding?.optJSONObject("params") ?: JSONObject())
            .put("dataRevision", binding?.optLong("dataRevision", 0L) ?: 0L)
            .put("mountOutcome", mountOutcome)
            .put("visible", live.optBoolean("visible", false))
            .put("firstFrameMs", live.optLong("firstFrameMs", -1L))
            .put("stateRevision", live.optLong("stateRevision", 0L))
            .put("state", live.optJSONObject("state") ?: JSONObject())
            .put("operations", live.optJSONArray("operations") ?: JSONArray())
            .put("fallbackText", binding?.optString("fallbackText", "").orEmpty())
            .put("publication", binding?.optString("publication", "").orEmpty())
            .put("confirmed", binding != null && GenUiBinding.confirmed(binding))
            .put("refused", binding?.optJSONObject("refused") ?: JSONObject.NULL)
            .put("error", live.opt("error") ?: JSONObject.NULL)
    }

    private fun boundView(ownerKey: String, ref: String): JSONObject? = synchronized(lock) {
        val binding = bindings.optJSONObject(ref) ?: return null
        if (binding.optString("ownerKey") != ownerKey) throw IOException("PERMISSION_DENIED")
        JSONObject(binding.toString())
    }

    /**
     * A surface's receipt for the build it was given: Home put it on a card (`adopted`), it drew (`drawn`),
     * or it ended before it could (`refused`). A first frame makes it the version the presentation returns
     * to; a refusal gives the presentation back the version before it, answered as `project`, or leaves it
     * with its text, and has a designed card designed anew. Receipts arrive again until they are answered,
     * so each counts once. `retry` asks for the same receipt later: what it refers to is still on its way.
     */
    private fun viewsSettle(ownerKey: String, input: JSONObject): JSONObject {
        val ref = canonicalPresentationRef(input.optString("presentationRef"))
        val receiptId = input.optString("receiptId")
        val outcome = input.optString("outcome")
        if (ref.isEmpty() || receiptId.isBlank() || input.optString("projectId").isBlank() || input.optLong("projectRevision", 0L) <= 0L ||
            input.optString("artifactKey").isBlank() || outcome !in RECEIPTS
        ) throw IOException("INVALID_ARGUMENT")
        val signedIn = account()
        val settled: Settled
        val answer: JSONObject
        synchronized(lock) {
            val repeated = boundView(ownerKey, ref)?.let { GenUiBinding.settled(it, receiptId) } == true
            settled = when {
                repeated -> Settled(APPLIED)
                publications.underWay(ref) -> Settled(RETRY)
                outcome == "adopted" -> adopt(ownerKey, ref, input, signedIn)
                else -> settle(ownerKey, ref, input, outcome == "drawn", JSONObject().put("code", input.optString("code", "RUNTIME_ERROR")).put("message", input.optString("message")))
            }
            val now = bindings.optJSONObject(ref)
            // The version that took over from the refused one, also when another receipt already refused it.
            val instead = now?.takeIf {
                outcome == "refused" && GenUiBinding.confirmed(it) && it.optJSONObject("refused")?.optString("buildId") == input.optString("buildId").ifEmpty { null }
            }
            answer = JSONObject().put("presentationRef", ref).put("state", settled.state)
                .put("confirmed", now != null && GenUiBinding.names(now, input) && GenUiBinding.confirmed(now))
                .put("project", instead?.let { GenUiBinding.reference(it).put("presentationRef", ref) } ?: JSONObject.NULL)
            if (settled.state == APPLIED && !repeated && now != null) {
                GenUiBinding.remember(now, receiptId)
                saveJson(bindingsFile, bindings)
            }
        }
        settled.rolledBack.forEach(::restorePanel)
        return answer
    }

    private class Settled(val state: String, val rolledBack: List<JSONObject> = emptyList())

    /**
     * Under [lock]: binds the design the card shows now. Only here does a designed build replace another,
     * and never one that was published after it: a receipt can arrive long after its card was replaced.
     */
    private fun adopt(ownerKey: String, ref: String, input: JSONObject, signedIn: String): Settled {
        val previous = bindings.optJSONObject(ref)
        val publication = input.optString("publication")
        if (previous != null && GenUiBinding.overtaken(previous, publication)) return Settled(SUPERSEDED)
        val version = ledger.adopted(ref.removePrefix("feed:"), input.optString("buildId"), publication, input.optLong("accountGeneration"), signedIn) ?: return Settled(SUPERSEDED)
        val next = if (previous != null && GenUiBinding.names(previous, version)) previous.put("design", version.getString("design")) else GenUiBinding.next(previous, version)
        GenUiBinding.publish(next, publication)
        putBinding(ownerKey, ref, next, previous)
        return Settled(APPLIED)
    }

    /** Under [lock]: applies the outcome of [project] to [ref] and to every presentation of the same build. */
    private fun settle(ownerKey: String, ref: String, project: JSONObject, drawn: Boolean, failure: JSONObject): Settled {
        if (drawn) markMountVerified(ownerKey, project)
        val build = project.optString("buildId")
        val bound = bindings.optJSONObject(ref)
        val shown = bound?.takeIf { it.optString("ownerKey") == ownerKey && GenUiBinding.names(it, project) && GenUiBinding.published(it, project) }
        if (shown == null) {
            // One that was overtaken is never adopted any more, and would hold up the receipts after it.
            val overtaken = bound != null && GenUiBinding.overtaken(bound, project.optString("publication"))
            return Settled(if (!overtaken && ledger.awaitsAdoption(build)) RETRY else SUPERSEDED)
        }
        if (GenUiBinding.drew(shown)) return Settled(APPLIED)
        val rolledBack = ArrayList<JSONObject>()
        for (key in bindings.keys().asSequence().toList()) {
            val binding = bindings.getJSONObject(key)
            if (key != ref && (binding.optString("ownerKey") != ownerKey || binding.optString("buildId") != build)) continue
            if (drawn) {
                GenUiBinding.confirm(binding)
            } else {
                // A script's message can quote the card, whose text is only ever kept in the card.
                val reason = if (key.startsWith("feed:")) JSONObject().put("code", failure.optString("code")) else failure
                val restored = GenUiBinding.refuse(binding, reason).put("updatedAt", clock())
                bindings.put(key, restored)
                if (GenUiBinding.shows(restored)) rolledBack.add(JSONObject(restored.toString()))
            }
        }
        saveJson(bindingsFile, bindings)
        if (!drawn) ledger.buildRefused(build, failure.optString("code"))
        return Settled(APPLIED, rolledBack)
    }

    private fun markMountVerified(ownerKey: String, project: JSONObject) {
        val stored = projects.optJSONObject(projectKey(project.optString("projectId"), project.optLong("projectRevision", 0L))) ?: return
        if (stored.optString("ownerKey") != ownerKey || stored.optString("artifactKey") != project.optString("artifactKey")) return
        GenUiRetention.use(stored.put("mountVerified", true), clock())
        saveJson(projectsFile, projects)
    }

    /** The Panels screen keeps its own record of the project a panel shows. */
    private fun restorePanel(binding: JSONObject) {
        val panelId = binding.getString("presentationRef").takeIf { it.startsWith("panel:") }?.removePrefix("panel:") ?: return
        try {
            PanelRegistry.get(context).restoreNshPanel(panelId, binding)
        } catch (failure: Exception) {
            Log.w(TAG, "panel $panelId keeps the project that was refused", failure)
        }
    }

    /**
     * Sends [method] to the view that shows [target], and to no other. A render host that does not know the
     * method would send to whatever it shows by now; it is not asked in the way it knows.
     */
    private fun deliver(method: String, target: RenderTarget, message: JSONObject): JSONObject {
        val request = target.toJson()
        for (field in message.keys()) request.put(field, message.get(field))
        val answer = callRenderHostEnvelope(HOST_AUTHORITY, method, request)
        return if (answer.optString("code") == "UNKNOWN_METHOD") answer.put("code", "RENDER_HOST_OUTDATED") else answer
    }

    /** Under [lock]: the binding of [ref] and the version it shows, which is the only one anything is sent to. */
    private fun shownVersion(ownerKey: String, ref: String): Pair<JSONObject, RenderTarget> {
        val binding = bindings.optJSONObject(ref) ?: throw IOException("VIEW_NOT_FOUND")
        if (binding.optString("ownerKey") != ownerKey) throw IOException("PERMISSION_DENIED")
        // A card from before builds were named, or one that is only its text, can be read but not told from another.
        val target = RenderTarget.from(binding) ?: throw IOException("BUILD_NOT_FOUND")
        // Whoever compiled it published the card itself, or it is not published yet.
        if (!target.namesPublication) throw IOException("PUBLICATION_UNKNOWN")
        return binding to target
    }

    /** Gives a card new data. Its `dataRevision` counts what the card has taken, so data that did not arrive leaves it as it was. */
    private fun viewsPushData(ownerKey: String, input: JSONObject): JSONObject {
        val ref = viewRef(input.optString("presentationRef"))
        val data = input.optJSONObject("data") ?: throw IOException("INVALID_ARGUMENT")
        if (ref.isEmpty()) throw IOException("INVALID_ARGUMENT")
        val (target, revision) = synchronized(lock) {
            val (binding, target) = shownVersion(ownerKey, ref)
            if (!pushing.add(ref)) throw IOException("BUSY")
            target to binding.optLong("dataRevision", 0L) + 1L
        }
        try {
            val answer = deliver("view/pushDataV2", target, JSONObject().put("dataRevision", revision).put("data", data))
            val taken = answer.optJSONObject("result")?.takeIf { answer.optBoolean("ok", false) }
                ?.let { it.optBoolean("delivered", false) && it.optLong("dataRevision") == revision } == true
            return synchronized(lock) {
                val binding = bindings.optJSONObject(ref)
                val current = binding != null && RenderTarget.from(binding) == target
                val out = JSONObject().put("presentationRef", ref).put("delivered", taken && current)
                if (taken && current) {
                    binding.put("dataRevision", revision).put("updatedAt", clock())
                    saveJson(bindingsFile, bindings)
                } else {
                    out.put("attemptedDataRevision", revision)
                        .put("code", if (taken) "VERSION_CONFLICT" else answer.optString("code").ifEmpty { "DATA_NOT_DELIVERED" })
                }
                out.put("dataRevision", binding?.optLong("dataRevision", 0L) ?: 0L)
            }
        } finally {
            synchronized(lock) { pushing -= ref }
        }
    }

    /** Has a card carry out an operation, once: the same request again is answered with what became of it. */
    private fun viewsDispatch(ownerKey: String, input: JSONObject): JSONObject {
        val asked = canonicalPresentationRef(input.optString("presentationRef"))
        val requestId = input.optString("requestId").trim()
        val operationId = input.optString("operationId").trim()
        val expectedProjectRev = input.optLong("projectRevision", -1L)
        val args = input.optJSONObject("args") ?: JSONObject()
        if (asked.isEmpty() || requestId.isEmpty() || operationId.isEmpty() || expectedProjectRev <= 0L) {
            throw IOException("INVALID_ARGUMENT")
        }
        // As it was asked: a conversation means another card once its next turn begins, and the same request does not.
        val meaning = JSONObject().put("presentationRef", asked).put("projectRevision", expectedProjectRev).put("operationId", operationId).put("args", args)
        if (input.has("expectedDataRevision")) meaning.put("expectedDataRevision", input.optLong("expectedDataRevision", -1L))
        val requestHash = PanelProtocol.hash(PanelProtocol.canonical(meaning))

        val entry = synchronized(lock) {
            operations.find(ownerKey, requestId, requestHash) ?: run {
                val (binding, target) = shownVersion(ownerKey, viewRef(asked))
                if (target.projectRevision != expectedProjectRev) throw IOException("VERSION_CONFLICT")
                if (meaning.has("expectedDataRevision") && meaning.getLong("expectedDataRevision") != binding.optLong("dataRevision", 0L)) {
                    throw IOException("DATA_REVISION_CONFLICT")
                }
                operations.begin(ownerKey, requestId, requestHash, target, operationId)
            }
        }
        if (entry.sendTo == null) {
            entry.finished?.await()
            return synchronized(lock) { operations.answer(ownerKey, entry.receiptId) }.put("replayed", true)
        }
        carryOut(entry.receiptId, entry.sendTo, JSONObject().put("requestId", requestId).put("operationId", operationId).put("args", args))
        return synchronized(lock) { operations.answer(ownerKey, entry.receiptId) }
    }

    private fun carryOut(receiptId: String, target: RenderTarget, operation: JSONObject) {
        // What stays of a call that throws: an answer that says nothing.
        var answer = JSONObject()
        try {
            answer = deliver("view/dispatchV2", target, operation)
        } finally {
            val code = answer.optString("code").ifEmpty { "DISPATCH_FAILED" }
            synchronized(lock) {
                when {
                    answer.optBoolean("ok", false) -> operations.complete(receiptId, answer.optJSONObject("result") ?: JSONObject())
                    !answer.has("ok") || answer.optBoolean(UNANSWERED, false) || code in UNKNOWN_OUTCOMES -> operations.loseTrack(receiptId)
                    else -> operations.fail(receiptId, code)
                }
            }
        }
    }

    private fun viewsReceiptsGet(ownerKey: String, input: JSONObject): JSONObject {
        val receiptId = input.optString("receiptId").trim()
        if (receiptId.isEmpty()) throw IOException("INVALID_ARGUMENT")
        return synchronized(lock) { operations.get(ownerKey, receiptId) }
    }

    private fun projectSummary(rev: JSONObject): JSONObject = JSONObject()
        .put("projectId", rev.getString("projectId"))
        .put("projectRevision", rev.getLong("projectRevision"))
        .put("purpose", rev.optString("purpose"))
        .put("inputContract", rev.optJSONObject("inputContract") ?: JSONObject())
        .put("operationContract", rev.optJSONArray("operationContract") ?: JSONArray())
        .put("requiredCapabilities", rev.optJSONObject("requiredCapabilities") ?: JSONObject())
        .put("natives", rev.optJSONArray("natives") ?: JSONArray())
        .put("takuUiVersion", rev.optString("takuUiVersion"))
        .put("nshVersion", rev.optString("nshVersion"))
        .put("artifactKey", rev.optString("artifactKey"))
        .put("derivedFrom", rev.opt("derivedFrom") ?: JSONObject.NULL)
        .put("createdAt", rev.optLong("createdAt", 0L))

    /** Under [lock]: the revisions of [projectId] there are, stored or still being compiled. */
    private fun revisionsOf(projectId: String): Sequence<JSONObject> =
        (projects.keys().asSequence().mapNotNull(projects::optJSONObject) + leases.projects()).filter { it.optString("projectId") == projectId }

    private fun isProjectOwnedByOther(projectId: String, ownerKey: String): Boolean = revisionsOf(projectId).any { it.optString("ownerKey") != ownerKey }

    private fun nextRevisionForProject(projectId: String): Long = (revisionsOf(projectId).maxOfOrNull { it.optLong("projectRevision") } ?: 0L) + 1L

    private fun callRenderHost(authority: String, method: String, args: JSONObject): JSONObject {
        val env = callRenderHostEnvelope(authority, method, args)
        if (!env.optBoolean("ok", false)) {
            throw IOException(env.optString("code", "RENDER_HOST_UNAVAILABLE"))
        }
        return env.getJSONObject("result")
    }

    /** The provider's answer, or a failure of its own form; one that is [UNANSWERED] may have been carried out all the same. */
    private fun callRenderHostEnvelope(authority: String, method: String, args: JSONObject, extras: Bundle? = null): JSONObject {
        // Use an unstable ContentProviderClient so terminating the isolated :compiler worker on
        // timeout or cancellation never tears down TakuAssistant (the caller).
        val client = context.contentResolver.acquireUnstableContentProviderClient(authority)
            ?: return JSONObject()
                .put("ok", false)
                .put("code", "RENDER_HOST_UNAVAILABLE")
                .put("message", "TakuNshGenUi provider unreachable")
        return try {
            val reply = client.call(method, args.toString(), extras)
                ?: return JSONObject()
                    .put("ok", false)
                    .put(UNANSWERED, true)
                    .put("code", "RENDER_HOST_UNAVAILABLE")
                    .put("message", "Empty reply from $authority")
            val raw = reply.getString("result")
                ?: return JSONObject()
                    .put("ok", false)
                    .put(UNANSWERED, true)
                    .put("code", "RENDER_HOST_UNAVAILABLE")
                    .put("message", "Empty reply from $authority")
            JSONObject(raw)
        } catch (e: android.os.DeadObjectException) {
            JSONObject()
                .put("ok", false)
                .put(UNANSWERED, true)
                .put("code", if (authority == COMPILER_AUTHORITY) "COMPILER_TIMEOUT" else "RENDER_HOST_DIED")
                .put("message", "Isolated $authority worker terminated: ${e.message ?: "dead"}")
        } catch (e: Exception) {
            JSONObject()
                .put("ok", false)
                .put(UNANSWERED, true)
                .put("code", "RENDER_HOST_UNAVAILABLE")
                .put("message", e.message ?: "Provider call failed")
        } finally {
            client.close()
        }
    }

    private fun surfaceOf(ref: String): String = when {
        ref.startsWith("chat:") -> "chat"
        ref.startsWith("panel:") -> "panels"
        ref.startsWith("feed:") -> "feed"
        else -> "dedicated"
    }

    private fun computeArtifactKey(
        ownerKey: String,
        entry: String,
        files: JSONObject,
        assets: JSONObject,
        minify: Boolean,
    ): String {
        val canonical = JSONObject()
            .put("owner", ownerKey)
            .put("entry", entry)
            .put("files", canonicalJson(files))
            .put("assets", canonicalJson(assets))
            .put("minify", minify)
            .put("takuUi", GenUiToolchain.TAKU_UI_VERSION)
            .put("nsh", GenUiToolchain.NSH_VERSION)
            .put("abi", TARGET_ABI)
            .put("hostInterface", HOST_INTERFACE)
        return "art-" + PanelProtocol.hash(canonical.toString()).take(32)
    }

    /**
     * What the keys of the bundles that are already compiled were made from. It writes every value as text
     * and is kept for them; whether two requests are the same is told by [PanelProtocol.canonical].
     */
    private fun canonicalJson(obj: JSONObject): String {
        val sorted = TreeMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.opt(k)
            sorted[k] = when (v) {
                is JSONObject -> canonicalJson(v)
                else -> v?.toString() ?: "null"
            }
        }
        val sb = StringBuilder("{")
        var first = true
        for ((k, v) in sorted) {
            if (!first) sb.append(',')
            first = false
            sb.append(JSONObject.quote(k)).append(':').append(JSONObject.quote(v))
        }
        sb.append('}')
        return sb.toString()
    }

    private fun projectKey(projectId: String, rev: Long) = "$projectId@$rev"

    private fun loadJson(file: File): JSONObject = runCatching {
        if (file.isFile) JSONObject(file.readText(StandardCharsets.UTF_8)) else JSONObject()
    }.getOrDefault(JSONObject())

    private fun saveJson(file: File, json: JSONObject) {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(json.toString(2), StandardCharsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(json.toString(2), StandardCharsets.UTF_8)
            tmp.delete()
        }
    }

    companion object {
        private const val TAG = "GenUiCoordinator"
        const val RENDER_HOST_PACKAGE = "org.agentos.nshgenui"
        const val COMPILER_AUTHORITY = "org.agentos.nshgenui.compiler"
        const val HOST_AUTHORITY = "org.agentos.nshgenui.host"
        private const val HOME_FEED_AUTHORITY = "org.agentos.agent.home-feed"
        private const val FEED = "feed"
        private const val PANELS = "panels"
        const val TARGET_ABI = "arm64-v8a"
        const val HOST_INTERFACE = "taku.genui/1"
        private const val REMINDER_CARDS = "feed:rec.connector."
        /** `layout` of a `taku.feed-card/1` (FeedCard.kt). */
        private const val PLAIN_SPAN = "full"
        private const val PLAIN_SURFACE = "card"
        private val CARD_SPANS = setOf(PLAIN_SPAN, "half")
        private val CARD_SURFACES = setOf(PLAIN_SURFACE, "control", "media")
        /** In a stored project: why the versions stamped on it cannot compile its source. */
        private const val REFUSAL = "refusal"
        private val RECEIPTS = setOf("adopted", "drawn", "refused")
        private val DEDICATED_OUTCOMES = setOf("mounted", "failed")
        private val SUBMITTER = listOf("ownerKey", "threadId", "turnId")
        /** In a submitted request: whoever made it does not want it any more. */
        private const val CANCELLED = "cancelled"
        /** Begins the hash of a submitted request that leaves out the ID its build was to have. */
        private const val SUBMISSION_HASH = "v2:"
        private const val UNANSWERED = "unanswered"
        /** The render host's answers that do not tell whether the card carried the operation out. */
        private val UNKNOWN_OUTCOMES = setOf("OPERATION_TIMEOUT", "INTERNAL_ERROR")
        private const val APPLIED = "applied"
        private const val SUPERSEDED = "superseded"
        private const val RETRY = "retry"

        @Volatile
        private var instance: GenUiCoordinator? = null

        @JvmStatic
        fun get(context: Context): GenUiCoordinator =
            instance ?: synchronized(this) {
                instance ?: context.applicationContext.let { app ->
                    GenUiCoordinator(app, ::onRecompileThread, account = { signedInAccount(app) }).also { instance = it }
                }
            }

        /** Names who is signed in to Taku; empty when nobody is. */
        fun signedInAccount(context: Context): String = try {
            TakuAuthManager.get(context).localAccountSubject
        } catch (_: Exception) {
            ""
        }

        private val recompileThread by lazy {
            Executors.newSingleThreadScheduledExecutor { Thread(it, "taku-genui-recompile").apply { isDaemon = true } }
        }

        /** Tidies some time after a start, when the outdated projects are compiled, and then once a day. */
        fun tidyDaily(context: Context) {
            recompileThread.scheduleWithFixedDelay({
                try {
                    get(context).tidy()
                } catch (failure: Throwable) {
                    Log.w(TAG, "unused projects stay", failure)
                }
            }, TIDY_AFTER_START_MINUTES, TIDY_INTERVAL_MINUTES, TimeUnit.MINUTES)
        }

        private const val TIDY_AFTER_START_MINUTES = 15L
        private const val TIDY_INTERVAL_MINUTES = 24 * 60L

        private fun onRecompileThread(delayMs: Long, work: Runnable) {
            recompileThread.schedule(work, delayMs, TimeUnit.MILLISECONDS)
        }
    }
}

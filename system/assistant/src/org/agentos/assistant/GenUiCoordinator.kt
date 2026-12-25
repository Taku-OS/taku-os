package org.agentos.assistant

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.TreeMap
import java.util.UUID

/**
 * Authoritative Taku GenUI compilation coordinator, project-reuse catalog, and presentation binding store.
 * Both GUI surfaces (Chat, Panels, Home Feed) and Agent Open Access commands (`content://org.agentos.assistant.open-access`)
 * share this exact state, authorization, revision checks, and idempotency records.
 */
internal class GenUiCoordinator private constructor(private val context: Context) {
    private val lock = Any()
    private val rootDir = File(context.filesDir, "nsh-genui").apply { mkdirs() }
    private val projectsFile = File(rootDir, "projects.json")
    private val buildsFile = File(rootDir, "builds.json")
    private val bindingsFile = File(rootDir, "bindings.json")
    private val receiptsFile = File(rootDir, "receipts.json")

    private var projects: JSONObject = loadJson(projectsFile)
    private var builds: JSONObject = loadJson(buildsFile)
    private var bindings: JSONObject = loadJson(bindingsFile)
    private var receipts: JSONObject = loadJson(receiptsFile)
    private val activeTurns = java.util.concurrent.ConcurrentHashMap<String, String>()

    @Throws(Exception::class)
    fun call(method: String, input: JSONObject, ownerKey: String): JSONObject = when (method) {
        "genui/capabilities" -> capabilities()
        "genui/turns/active" -> turnsActive(input)
        "genui/projects/find" -> projectsFind(ownerKey, input)
        "genui/projects/get" -> projectsGet(ownerKey, input)
        "genui/builds/submit" -> buildsSubmit(ownerKey, input)
        "genui/builds/list" -> buildsList(ownerKey, input)
        "genui/builds/get" -> buildsGet(ownerKey, input)
        "genui/builds/cancel" -> buildsCancel(ownerKey, input)
        "genui/builds/open" -> buildsOpen(ownerKey, input)
        "genui/views/get" -> viewsGet(ownerKey, input)
        "genui/views/pushData" -> viewsPushData(ownerKey, input)
        "genui/views/dispatch" -> viewsDispatch(ownerKey, input)
        "genui/views/receipts/get" -> viewsReceiptsGet(ownerKey, input)
        else -> throw IOException("UNKNOWN_METHOD")
    }

    private fun turnsActive(input: JSONObject): JSONObject {
        val threadId = input.optString("threadId").trim()
        val turnId = input.optString("turnId").trim()
        if (threadId.isEmpty() || turnId.isEmpty()) throw IOException("INVALID_ARGUMENT")
        activeTurns[threadId] = turnId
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
                matches.add(projectSummary(rev))
            }
        }
        matches.sortByDescending { it.optLong("createdAt", 0L) }
        val page = matches.drop(offset).take(limit)
        val arr = JSONArray()
        page.forEach { arr.put(it) }
        val out = JSONObject()
            .put("presentationRef", presentationRef)
            .put("projects", arr)
            .put("totalCount", matches.size)
        if (offset + page.size < matches.size) {
            out.put("nextCursor", (offset + page.size).toString())
        }
        return out
    }

    private fun projectsGet(ownerKey: String, input: JSONObject): JSONObject {
        val projectId = input.optString("projectId").trim()
        val projectRevision = input.optLong("projectRevision", -1L)
        if (projectId.isEmpty() || projectRevision <= 0L) throw IOException("INVALID_ARGUMENT")
        val rev = synchronized(lock) {
            val found = projects.optJSONObject(projectKey(projectId, projectRevision))
                ?: throw IOException("PROJECT_NOT_FOUND")
            if (found.optString("ownerKey") != ownerKey) throw IOException("PERMISSION_DENIED")
            JSONObject(found.toString())
        }
        return JSONObject()
            .put("projectId", rev.getString("projectId"))
            .put("projectRevision", rev.getLong("projectRevision"))
            .put("purpose", rev.optString("purpose"))
            .put("entry", rev.optString("entry", "App.tsx"))
            .put("files", rev.optJSONObject("files") ?: JSONObject())
            .put("assets", rev.optJSONObject("assets") ?: JSONObject())
            .put("inputContract", rev.optJSONObject("inputContract") ?: JSONObject())
            .put("operationContract", rev.optJSONArray("operationContract") ?: JSONArray())
            .put("requiredCapabilities", rev.optJSONObject("requiredCapabilities") ?: JSONObject())
            .put("reusable", rev.optBoolean("reusable", false))
            .put("mountVerified", rev.optBoolean("mountVerified", false))
            .put("takuUiVersion", rev.optString("takuUiVersion", TAKU_UI_VERSION))
            .put("nshVersion", rev.optString("nshVersion", NSH_VERSION))
            .put("derivedFrom", rev.optJSONObject("derivedFrom") ?: JSONObject.NULL)
            .put("artifactKey", rev.optString("artifactKey"))
    }

    private fun canonicalPresentationRef(rawRef: String): String {
        val trimmed = rawRef.trim()
        if (trimmed.startsWith("panel:")) {
            val rawPanelId = trimmed.removePrefix("panel:").trim()
            if (rawPanelId.isNotEmpty()) {
                return "panel:" + PanelRegistry.nshPanelUuid(rawPanelId)
            }
        }
        return trimmed
    }

    private fun buildsSubmit(ownerKey: String, input: JSONObject): JSONObject {
        val requestId = input.optString("requestId").trim()
        val rawPresentationRef = input.optString("presentationRef").trim()
        val presentationRef = canonicalPresentationRef(rawPresentationRef)
        if (requestId.isEmpty() || presentationRef.isEmpty()) throw IOException("INVALID_ARGUMENT")
        if (!input.has("expectedProjectRevision")) throw IOException("INVALID_ARGUMENT")
        val expectedRevision = input.optLong("expectedProjectRevision", -1L)
        if (expectedRevision < 0L) throw IOException("INVALID_ARGUMENT")
        val projectInput = input.optJSONObject("project") ?: throw IOException("INVALID_ARGUMENT")
        val derivedFrom = input.optJSONObject("derivedFrom")
        val params = input.optJSONObject("params")
        val fallbackText = input.optString("fallbackText", "")
        val minify = input.optBoolean("minify", false)

        val requestHash = sha256Hex(canonicalJson(input))

        // 1. Check idempotency and revision fence under lock.
        val existingReplay = synchronized(lock) {
            val reqMap = builds.optJSONObject("_requests") ?: JSONObject()
            val prior = reqMap.optJSONObject(requestId)
            if (prior != null) {
                if (prior.optString("ownerKey") != ownerKey || prior.optString("hash") != requestHash) {
                    throw IOException("IDEMPOTENCY_CONFLICT")
                }
                val bId = prior.getString("buildId")
                val bRec = builds.optJSONObject(bId) ?: throw IOException("BUILD_NOT_FOUND")
                JSONObject(bRec.toString()).put("replayed", true)
            } else null
        }
        if (existingReplay != null) return existingReplay

        // Determine whether this is a reuse-by-reference or a new/derived source submission.
        val isReuseRef = !projectInput.has("files") &&
            projectInput.has("projectId") &&
            projectInput.has("projectRevision")

        val resolvedSource: JSONObject
        val projectId: String
        val projectRevision: Long
        val entry: String
        val files: JSONObject
        val assets: JSONObject
        val purpose: String
        val inputContract: JSONObject
        val operationContract: JSONArray
        val requiredCaps: JSONObject
        val reusable: Boolean
        val sourceIndependent: Boolean
        var verifiedDerivedFrom: JSONObject? = null

        synchronized(lock) {
            val currentBinding = bindings.optJSONObject(presentationRef)
            if (currentBinding != null && currentBinding.optString("ownerKey") != ownerKey) {
                throw IOException("PERMISSION_DENIED")
            }
            val currentRevision = currentBinding?.optLong("projectRevision", 0L) ?: 0L
            if (currentRevision != expectedRevision) {
                throw IOException("VERSION_CONFLICT")
            }

            if (isReuseRef) {
                val refPid = projectInput.optString("projectId").trim()
                val refRev = projectInput.optLong("projectRevision", -1L)
                val stored = projects.optJSONObject(projectKey(refPid, refRev))
                    ?: throw IOException("PROJECT_NOT_FOUND")
                if (stored.optString("ownerKey") != ownerKey) throw IOException("PERMISSION_DENIED")
                projectId = refPid
                projectRevision = refRev
                entry = stored.optString("entry", "App.tsx")
                files = JSONObject(stored.optJSONObject("files")?.toString() ?: "{}")
                assets = JSONObject(stored.optJSONObject("assets")?.toString() ?: "{}")
                purpose = stored.optString("purpose")
                inputContract = stored.optJSONObject("inputContract") ?: JSONObject()
                operationContract = stored.optJSONArray("operationContract") ?: JSONArray()
                requiredCaps = stored.optJSONObject("requiredCapabilities") ?: JSONObject()
                reusable = stored.optBoolean("reusable", false)
                sourceIndependent = stored.optBoolean("sourceIndependentOfConversation", true)
                verifiedDerivedFrom = stored.optJSONObject("derivedFrom")
                resolvedSource = JSONObject(stored.toString())
            } else {
                if (derivedFrom != null) {
                    val dPid = derivedFrom.optString("projectId").trim()
                    val dRev = derivedFrom.optLong("projectRevision", -1L)
                    val origin = projects.optJSONObject(projectKey(dPid, dRev))
                        ?: throw IOException("PROJECT_NOT_FOUND")
                    if (origin.optString("ownerKey") != ownerKey) throw IOException("PERMISSION_DENIED")
                    verifiedDerivedFrom = JSONObject().put("projectId", dPid).put("projectRevision", dRev)
                }
                val suppliedPid = projectInput.optString("projectId").trim()
                projectId = if (suppliedPid.isNotEmpty() && !isProjectOwnedByOther(suppliedPid, ownerKey)) {
                    suppliedPid
                } else {
                    "proj-" + UUID.randomUUID().toString().take(12)
                }
                projectRevision = nextRevisionForProject(projectId)
                entry = projectInput.optString("entry").ifBlank { "App.tsx" }
                files = projectInput.optJSONObject("files") ?: throw IOException("INVALID_PROJECT")
                assets = projectInput.optJSONObject("assets") ?: JSONObject()
                purpose = projectInput.optString("purpose").trim()
                inputContract = projectInput.optJSONObject("inputContract") ?: JSONObject()
                operationContract = projectInput.optJSONArray("operationContract") ?: JSONArray()
                requiredCaps = projectInput.optJSONObject("requiredCapabilities") ?: JSONObject()
                reusable = projectInput.optBoolean("reusable", false)
                sourceIndependent = projectInput.optBoolean("sourceIndependentOfConversation", true)
                resolvedSource = JSONObject()
            }
        }

        // Compute deterministic artifact key over owner, source & asset digests, settings, deps, compiler, ABI, runtime, host.
        val artifactKey = computeArtifactKey(ownerKey, entry, files, assets, minify)
        val requestedBuildId = input.optString("buildId").trim()
        val buildId = synchronized(lock) {
            if (requestedBuildId.matches(Regex("^bld-[A-Za-z0-9_-]{8,32}$")) && !builds.has(requestedBuildId)) {
                requestedBuildId
            } else {
                "bld-" + UUID.randomUUID().toString().take(12)
            }
        }
        val now = System.currentTimeMillis()

        // Mark any previously queued/compiling build on this presentationRef as superseded.
        synchronized(lock) {
            val bKeys = builds.keys()
            while (bKeys.hasNext()) {
                val k = bKeys.next()
                if (k == "_requests") continue
                val b = builds.optJSONObject(k) ?: continue
                if (b.optString("presentationRef") == presentationRef &&
                    b.optString("state") in setOf("queued", "compiling")
                ) {
                    b.put("state", "superseded").put("updatedAt", now)
                }
            }
            val initialBuild = JSONObject()
                .put("buildId", buildId)
                .put("requestId", requestId)
                .put("ownerKey", ownerKey)
                .put("presentationRef", presentationRef)
                .put("projectId", projectId)
                .put("projectRevision", projectRevision)
                .put("derivedFrom", verifiedDerivedFrom ?: JSONObject.NULL)
                .put("artifactKey", artifactKey)
                .put("reused", false)
                .put("state", "compiling")
                .put("diagnostics", JSONObject.NULL)
                .put("createdAt", now)
                .put("updatedAt", now)
            builds.put(buildId, initialBuild)
            val reqMap = builds.optJSONObject("_requests") ?: JSONObject().also { builds.put("_requests", it) }
            reqMap.put(requestId, JSONObject().put("ownerKey", ownerKey).put("hash", requestHash).put("buildId", buildId))
            saveJson(buildsFile, builds)
        }

        // Invoke isolated on-device NSH compiler worker.
        val compileReq = JSONObject()
            .put("buildId", buildId)
            .put("projectId", projectId)
            .put("projectRevision", projectRevision)
            .put("artifactKey", artifactKey)
            .put("entry", entry)
            .put("files", files)
            .put("assets", assets)
            .put("minify", minify)
            .put("grantedCapabilities", requiredCaps)

        val compileEnvelope = callRenderHostEnvelope(COMPILER_AUTHORITY, "bundle", compileReq)
        val finishedAt = System.currentTimeMillis()

        return synchronized(lock) {
            val record = builds.optJSONObject(buildId) ?: JSONObject().put("buildId", buildId)
            val currentState = record.optString("state")
            if (currentState == "cancelled" || currentState == "superseded") {
                saveJson(buildsFile, builds)
                return@synchronized JSONObject(record.toString())
            }

            if (compileEnvelope.optBoolean("ok", false)) {
                val res = compileEnvelope.getJSONObject("result")
                val reused = res.optBoolean("reused", false)
                record
                    .put("state", "compiled")
                    .put("reused", reused)
                    .put("bundleBytes", res.optInt("bundleBytes", 0))
                    .put("bundleSha256", res.optString("bundleSha256"))
                    .put("compileMs", res.optDouble("compileMs", 0.0))
                    .put("assets", res.optJSONArray("assets") ?: JSONArray())
                    .put("natives", res.optJSONArray("natives") ?: JSONArray())
                    .put("diagnostics", JSONObject.NULL)
                    .put("updatedAt", finishedAt)

                // Store immutable project revision if newly submitted.
                if (!isReuseRef) {
                    val projRecord = JSONObject()
                        .put("ownerKey", ownerKey)
                        .put("projectId", projectId)
                        .put("projectRevision", projectRevision)
                        .put("purpose", purpose)
                        .put("entry", entry)
                        .put("files", files)
                        .put("assets", assets)
                        .put("inputContract", inputContract)
                        .put("operationContract", operationContract)
                        .put("requiredCapabilities", requiredCaps)
                        .put("reusable", reusable)
                        .put("sourceIndependentOfConversation", sourceIndependent)
                        .put("mountVerified", false)
                        .put("derivedFrom", verifiedDerivedFrom ?: JSONObject.NULL)
                        .put("takuUiVersion", TAKU_UI_VERSION)
                        .put("nshVersion", NSH_VERSION)
                        .put("artifactKey", artifactKey)
                        .put("natives", res.optJSONArray("natives") ?: JSONArray())
                        .put("createdAt", finishedAt)
                    projects.put(projectKey(projectId, projectRevision), projRecord)
                    saveJson(projectsFile, projects)
                }

                // Update presentation binding while preserving last usable revision.
                val prevBinding = bindings.optJSONObject(presentationRef)
                val nextBinding = JSONObject()
                    .put("presentationRef", presentationRef)
                    .put("ownerKey", ownerKey)
                    .put("projectId", projectId)
                    .put("projectRevision", projectRevision)
                    .put("artifactKey", artifactKey)
                    .put("buildId", buildId)
                    .put("reused", reused)
                    .put("derivedFrom", verifiedDerivedFrom ?: JSONObject.NULL)
                    .put("lastUsableProjectId", projectId)
                    .put("lastUsableProjectRevision", projectRevision)
                    .put("lastUsableArtifactKey", artifactKey)
                    .put("dataRevision", prevBinding?.optLong("dataRevision", 0L) ?: 0L)
                    .put("params", params ?: prevBinding?.optJSONObject("params") ?: JSONObject())
                    .put("fallbackText", fallbackText.ifEmpty { prevBinding?.optString("fallbackText", "").orEmpty() })
                    .put("updatedAt", finishedAt)
                bindings.put(presentationRef, nextBinding)
                saveJson(bindingsFile, bindings)
            } else {
                val diagCode = compileEnvelope.optString("code", "COMPILE_FAILED")
                val diagMsg = compileEnvelope.optString("message", "Compilation failed")
                record
                    .put("state", if (diagCode == "CANCELLED") "cancelled" else "failed")
                    .put("reused", false)
                    .put("diagnostics", JSONObject().put("code", diagCode).put("message", diagMsg))
                    .put("updatedAt", finishedAt)
                // Retain last usable NSH project revision or fallbackText in binding untouched!
            }
            builds.put(buildId, record)
            saveJson(buildsFile, builds)
            JSONObject(record.toString())
        }.also { out ->
            if (out.optString("state") == "compiled") {
                val originThread = input.optString("threadId", "").trim()
                val originTurn = input.optString("turnId", "").trim()
                if (rawPresentationRef.startsWith("chat:")) {
                    val parts = rawPresentationRef.removePrefix("chat:").split(":")
                    val inferredThread = originThread.ifEmpty { parts.firstOrNull().orEmpty().trim() }
                    val effectiveTurn = originTurn.ifEmpty {
                        if (inferredThread.isNotEmpty()) activeTurns[inferredThread].orEmpty() else ""
                    }
                    if (inferredThread.isNotEmpty() && effectiveTurn.isNotEmpty()) {
                        val targetRef = "chat:$inferredThread:$effectiveTurn"
                        synchronized(lock) {
                            val srcBinding = bindings.optJSONObject(presentationRef)
                            if (srcBinding != null && targetRef != presentationRef) {
                                bindings.put(
                                    targetRef,
                                    JSONObject(srcBinding.toString()).put("presentationRef", targetRef),
                                )
                                saveJson(bindingsFile, bindings)
                            }
                        }
                        out.put("presentationRef", targetRef)
                    }
                    out.put("surface", "chat")
                } else if (rawPresentationRef.startsWith("panel:")) {
                    val rawPanelId = rawPresentationRef.removePrefix("panel:").trim()
                    if (rawPanelId.isNotEmpty()) {
                        runCatching {
                            val title = purpose.ifBlank { fallbackText.ifBlank { rawPanelId } }
                            val panelRes = PanelRegistry.get(context).upsertNshPanel(
                                rawPanelId = rawPanelId,
                                rawTitle = title,
                                originThreadId = originThread,
                                projectId = projectId,
                                projectRevision = projectRevision,
                                artifactKey = artifactKey,
                            )
                            out.put("panelId", panelRes.getJSONObject("panel").getString("panelId"))
                            out.put("surface", "panels")
                        }
                    }
                } else if (rawPresentationRef.startsWith("feed:") && !input.optBoolean("skipAutoPublish", false)) {
                    val cardId = rawPresentationRef.removePrefix("feed:").trim()
                    if (cardId.isNotEmpty()) {
                        runCatching {
                            publishFeedCard(
                                cardId = cardId,
                                title = purpose.ifBlank { cardId },
                                summary = fallbackText.ifBlank { purpose.ifBlank { cardId } },
                                presentationRef = presentationRef,
                                projectId = projectId,
                                projectRevision = projectRevision,
                                artifactKey = artifactKey,
                                params = params ?: JSONObject(),
                            )
                            out.put("feedCardId", cardId)
                            out.put("surface", "feed")
                        }
                    }
                }
            }
        }
    }

    private fun publishFeedCard(
        cardId: String,
        title: String,
        summary: String,
        presentationRef: String,
        projectId: String,
        projectRevision: Long,
        artifactKey: String,
        params: JSONObject,
    ) {
        val safeId = cardId.replace(Regex("[^A-Za-z0-9._:-]"), "-").take(96).ifBlank { "genui-card" }
        val now = System.currentTimeMillis()
        val pinLabel = title.trim().take(24).ifBlank { "GenUI" }
        val card = JSONObject()
            .put("schema", "taku.feed-card/1")
            .put("id", safeId)
            .put("source", JSONObject().put("id", "agent").put("app", "Taku"))
            .put("layout", JSONObject().put("span", "full").put("surface", "card"))
            .put("rank", 1.5 + now * 1e-14)
            .put("createdAt", now)
            .put("pinned", false)
            .put("summary", summary.trim().take(200).ifBlank { pinLabel })
            .put(
                "pin",
                JSONObject()
                    .put("label", pinLabel)
                    .put("icon", JSONObject().put("kind", "pixel").put("glyph", "sun")),
            )
            .put(
                "ui",
                JSONObject()
                    .put("catalog", "taku-nsh-1")
                    .put(
                        "project",
                        JSONObject()
                            .put("presentationRef", presentationRef)
                            .put("projectId", projectId)
                            .put("projectRevision", projectRevision)
                            .put("artifactKey", artifactKey)
                            .put("params", params),
                    ),
            )
            .put("actions", JSONObject())
        context.contentResolver.call(
            Uri.parse("content://org.agentos.agent.home-feed"),
            "feed/publish",
            JSONObject().put("card", card).toString(),
            null,
        )
    }

    private fun buildsList(ownerKey: String, input: JSONObject): JSONObject {
        val rawRef = input.optString("presentationRef").trim()
        val presentationRef = if (rawRef.isNotEmpty()) canonicalPresentationRef(rawRef) else ""
        val offset = input.optString("cursor").toIntOrNull()?.coerceAtLeast(0) ?: 0
        val limit = input.optInt("limit", 20).coerceIn(1, 50)
        val rows = ArrayList<JSONObject>()
        synchronized(lock) {
            val keys = builds.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (k == "_requests") continue
                val b = builds.optJSONObject(k) ?: continue
                if (b.optString("ownerKey") != ownerKey) continue
                if (presentationRef.isNotEmpty() && b.optString("presentationRef") != presentationRef) continue
                rows.add(JSONObject(b.toString()))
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
            JSONObject(b.toString())
        }
    }

    private fun buildsCancel(ownerKey: String, input: JSONObject): JSONObject {
        val buildId = input.optString("buildId").trim()
        val requestId = input.optString("requestId").trim()
        if (buildId.isEmpty() || requestId.isEmpty()) throw IOException("INVALID_ARGUMENT")
        val shouldForward = synchronized(lock) {
            val b = builds.optJSONObject(buildId) ?: throw IOException("BUILD_NOT_FOUND")
            if (b.optString("ownerKey") != ownerKey) throw IOException("PERMISSION_DENIED")
            val state = b.optString("state")
            if (state in setOf("queued", "compiling")) {
                b.put("state", "cancelled").put("updatedAt", System.currentTimeMillis())
                saveJson(buildsFile, builds)
                true
            } else {
                false
            }
        }
        if (shouldForward) {
            runCatching {
                callRenderHostEnvelope(COMPILER_AUTHORITY, "cancel", JSONObject().put("buildId", buildId))
            }
        }
        return synchronized(lock) {
            JSONObject(builds.getJSONObject(buildId).toString())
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
        val ref = canonicalPresentationRef(input.optString("presentationRef"))
        if (ref.isEmpty()) throw IOException("INVALID_ARGUMENT")
        val binding = synchronized(lock) {
            val b = bindings.optJSONObject(ref)
            if (b != null && b.optString("ownerKey") != ownerKey) throw IOException("PERMISSION_DENIED")
            b?.let { JSONObject(it.toString()) }
        }
        val liveEnv = callRenderHostEnvelope(HOST_AUTHORITY, "view/get", JSONObject().put("presentationRef", ref))
        val live = liveEnv.optJSONObject("result") ?: JSONObject()
        val mountOutcome = live.optString("mountOutcome", "unmounted")

        // Once a live NshView confirms an actual rendered interactive frame, mark its project revision
        // as mountVerified so eligible reusable projects become discoverable in genui/projects/find.
        if (mountOutcome == "mounted" && binding != null) {
            synchronized(lock) {
                val pk = projectKey(binding.getString("projectId"), binding.getLong("projectRevision"))
                val proj = projects.optJSONObject(pk)
                if (proj != null && !proj.optBoolean("mountVerified", false)) {
                    proj.put("mountVerified", true)
                    saveJson(projectsFile, projects)
                }
            }
        }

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
            .put("error", live.opt("error") ?: JSONObject.NULL)
    }

    private fun viewsPushData(ownerKey: String, input: JSONObject): JSONObject {
        val ref = canonicalPresentationRef(input.optString("presentationRef"))
        val data = input.optJSONObject("data") ?: throw IOException("INVALID_ARGUMENT")
        if (ref.isEmpty()) throw IOException("INVALID_ARGUMENT")
        val nextRev = synchronized(lock) {
            val b = bindings.optJSONObject(ref) ?: throw IOException("VIEW_NOT_FOUND")
            if (b.optString("ownerKey") != ownerKey) throw IOException("PERMISSION_DENIED")
            val r = b.optLong("dataRevision", 0L) + 1L
            b.put("dataRevision", r).put("updatedAt", System.currentTimeMillis())
            saveJson(bindingsFile, bindings)
            r
        }
        val pushEnv = callRenderHostEnvelope(
            HOST_AUTHORITY,
            "view/pushData",
            JSONObject().put("presentationRef", ref).put("dataRevision", nextRev).put("data", data),
        )
        return JSONObject()
            .put("presentationRef", ref)
            .put("dataRevision", nextRev)
            .put("delivered", pushEnv.optBoolean("ok", false))
    }

    private fun viewsDispatch(ownerKey: String, input: JSONObject): JSONObject {
        val ref = canonicalPresentationRef(input.optString("presentationRef"))
        val requestId = input.optString("requestId").trim()
        val operationId = input.optString("operationId").trim()
        val expectedProjectRev = input.optLong("projectRevision", -1L)
        val args = input.optJSONObject("args") ?: JSONObject()
        if (ref.isEmpty() || requestId.isEmpty() || operationId.isEmpty() || expectedProjectRev <= 0L) {
            throw IOException("INVALID_ARGUMENT")
        }

        val binding = synchronized(lock) {
            val b = bindings.optJSONObject(ref) ?: throw IOException("VIEW_NOT_FOUND")
            if (b.optString("ownerKey") != ownerKey) throw IOException("PERMISSION_DENIED")
            if (b.optLong("projectRevision", 0L) != expectedProjectRev) throw IOException("VERSION_CONFLICT")
            if (input.has("expectedDataRevision")) {
                val expectedData = input.optLong("expectedDataRevision", -1L)
                if (expectedData != b.optLong("dataRevision", 0L)) throw IOException("DATA_REVISION_CONFLICT")
            }
            // Check receipt idempotency.
            val rKeys = receipts.keys()
            while (rKeys.hasNext()) {
                val rk = rKeys.next()
                val rec = receipts.optJSONObject(rk) ?: continue
                if (rec.optString("ownerKey") == ownerKey && rec.optString("requestId") == requestId) {
                    return JSONObject(rec.toString()).put("replayed", true)
                }
            }
            JSONObject(b.toString())
        }

        val dispatchEnv = callRenderHostEnvelope(
            HOST_AUTHORITY,
            "view/dispatch",
            JSONObject()
                .put("presentationRef", ref)
                .put("requestId", requestId)
                .put("operationId", operationId)
                .put("args", args),
        )
        if (!dispatchEnv.optBoolean("ok", false)) {
            throw IOException(dispatchEnv.optString("code", "DISPATCH_FAILED"))
        }

        val receiptId = "rcpt-" + UUID.randomUUID().toString().take(12)
        val opResult = dispatchEnv.optJSONObject("result") ?: JSONObject()
        val receipt = JSONObject()
            .put("receiptId", receiptId)
            .put("ownerKey", ownerKey)
            .put("presentationRef", ref)
            .put("projectId", binding.getString("projectId"))
            .put("projectRevision", expectedProjectRev)
            .put("operationId", operationId)
            .put("requestId", requestId)
            .put("status", if (opResult.optBoolean("pendingConfirmation", false)) "pending_confirmation" else "completed")
            .put("result", opResult)
            .put("createdAt", System.currentTimeMillis())

        synchronized(lock) {
            receipts.put(receiptId, receipt)
            saveJson(receiptsFile, receipts)
        }
        return JSONObject(receipt.toString())
    }

    private fun viewsReceiptsGet(ownerKey: String, input: JSONObject): JSONObject {
        val receiptId = input.optString("receiptId").trim()
        if (receiptId.isEmpty()) throw IOException("INVALID_ARGUMENT")
        return synchronized(lock) {
            val rec = receipts.optJSONObject(receiptId) ?: throw IOException("RECEIPT_NOT_FOUND")
            if (rec.optString("ownerKey") != ownerKey) throw IOException("PERMISSION_DENIED")
            JSONObject(rec.toString())
        }
    }

    private fun projectSummary(rev: JSONObject): JSONObject = JSONObject()
        .put("projectId", rev.getString("projectId"))
        .put("projectRevision", rev.getLong("projectRevision"))
        .put("purpose", rev.optString("purpose"))
        .put("inputContract", rev.optJSONObject("inputContract") ?: JSONObject())
        .put("operationContract", rev.optJSONArray("operationContract") ?: JSONArray())
        .put("requiredCapabilities", rev.optJSONObject("requiredCapabilities") ?: JSONObject())
        .put("natives", rev.optJSONArray("natives") ?: JSONArray())
        .put("takuUiVersion", rev.optString("takuUiVersion", TAKU_UI_VERSION))
        .put("nshVersion", rev.optString("nshVersion", NSH_VERSION))
        .put("artifactKey", rev.optString("artifactKey"))
        .put("derivedFrom", rev.opt("derivedFrom") ?: JSONObject.NULL)
        .put("createdAt", rev.optLong("createdAt", 0L))

    private fun isProjectOwnedByOther(projectId: String, ownerKey: String): Boolean {
        val prefix = "$projectId@"
        val keys = projects.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k.startsWith(prefix)) {
                val p = projects.optJSONObject(k)
                if (p != null && p.optString("ownerKey") != ownerKey) return true
            }
        }
        return false
    }

    private fun nextRevisionForProject(projectId: String): Long {
        val prefix = "$projectId@"
        var max = 0L
        val keys = projects.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k.startsWith(prefix)) {
                val r = k.substring(prefix.length).toLongOrNull() ?: 0L
                if (r > max) max = r
            }
        }
        return max + 1L
    }

    private fun callRenderHost(authority: String, method: String, args: JSONObject): JSONObject {
        val env = callRenderHostEnvelope(authority, method, args)
        if (!env.optBoolean("ok", false)) {
            throw IOException(env.optString("code", "RENDER_HOST_UNAVAILABLE"))
        }
        return env.getJSONObject("result")
    }

    private fun callRenderHostEnvelope(authority: String, method: String, args: JSONObject): JSONObject {
        // Use an unstable ContentProviderClient so terminating the isolated :compiler worker on
        // timeout or cancellation never tears down TakuAssistant (the caller).
        val client = context.contentResolver.acquireUnstableContentProviderClient(authority)
            ?: return JSONObject()
                .put("ok", false)
                .put("code", "RENDER_HOST_UNAVAILABLE")
                .put("message", "TakuNshGenUi provider unreachable")
        return try {
            val reply = client.call(method, args.toString(), null)
                ?: return JSONObject()
                    .put("ok", false)
                    .put("code", "RENDER_HOST_UNAVAILABLE")
                    .put("message", "Empty reply from $authority")
            val raw = reply.getString("result")
                ?: return JSONObject()
                    .put("ok", false)
                    .put("code", "RENDER_HOST_UNAVAILABLE")
                    .put("message", "Empty reply from $authority")
            JSONObject(raw)
        } catch (e: android.os.DeadObjectException) {
            JSONObject()
                .put("ok", false)
                .put("code", if (authority == COMPILER_AUTHORITY) "COMPILER_TIMEOUT" else "RENDER_HOST_DIED")
                .put("message", "Isolated $authority worker terminated: ${e.message ?: "dead"}")
        } catch (e: Exception) {
            JSONObject()
                .put("ok", false)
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
            .put("takuUi", TAKU_UI_VERSION)
            .put("nsh", NSH_VERSION)
            .put("abi", TARGET_ABI)
            .put("hostInterface", HOST_INTERFACE)
        return "art-" + sha256Hex(canonical.toString()).take(32)
    }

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

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(StandardCharsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append(String.format("%02x", b))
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
        const val RENDER_HOST_PACKAGE = "org.agentos.nshgenui"
        const val COMPILER_AUTHORITY = "org.agentos.nshgenui.compiler"
        const val HOST_AUTHORITY = "org.agentos.nshgenui.host"
        const val NSH_VERSION = "0.10.1"
        const val TAKU_UI_VERSION = "1.0.0"
        const val TARGET_ABI = "arm64-v8a"
        const val HOST_INTERFACE = "taku.genui/1"

        @Volatile
        private var instance: GenUiCoordinator? = null

        @JvmStatic
        fun get(context: Context): GenUiCoordinator =
            instance ?: synchronized(this) {
                instance ?: GenUiCoordinator(context.applicationContext).also { instance = it }
            }
    }
}

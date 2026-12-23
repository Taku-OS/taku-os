package org.taku.surf

import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.Display
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal data class SurfLease(
    val threadId: String, val turnId: String, val screenKey: String, val generation: String,
    val allocationId: String, val controlRevision: Long, val displayId: Int, val userId: Int,
) {
    val pageOwner: String get() = "$allocationId/$controlRevision/$turnId"

    fun sameAllocation(other: SurfLease): Boolean = allocationId == other.allocationId &&
        threadId == other.threadId && screenKey == other.screenKey && generation == other.generation &&
        displayId == other.displayId && userId == other.userId

    companion object {
        fun parse(json: JSONObject): SurfLease {
            json.fields("threadId", "turnId", "screenKey", "generation", "allocationId", "controlRevision", "displayId", "userId")
            return SurfLease(json.string("threadId"), json.string("turnId"), json.string("screenKey"),
                json.string("generation"), json.string("allocationId"), json.natural("controlRevision"),
                json.idNumber("displayId"), json.idNumber("userId"))
        }

        private fun JSONObject.idNumber(key: String): Int = natural(key).also {
            if (it > Int.MAX_VALUE) surfInvalid("$key is out of range")
        }.toInt()
    }
}

private const val TAKU_ASSISTANT = "org.agentos.assistant"

internal class SurfBrowser private constructor(private val context: Context) {
    private data class Binding(val lease: SurfLease, val host: SurfActivity)
    private data class Access(val host: SurfActivity?, val lease: SurfLease?, val appUid: Int?, val guard: () -> Unit)
    private data class Launch(val sessionId: String, val guard: () -> Unit, val reply: SurfReply)

    private val main = Handler(Looper.getMainLooper())
    private val store = SurfStore(context)
    private val tabCache = SurfTabCache(context)
    private val targets = mutableMapOf<String, SurfTarget>()
    private val apps = mutableMapOf<String, SurfWebApp>()
    private val hosts = linkedSetOf<SurfActivity>()
    private val lost = mutableSetOf<String>()
    private val launches = mutableMapOf<String, Launch>()
    private val bindings = mutableMapOf<String, Binding>()
    private val admissions = mutableMapOf<String, Binding>()
    /** Allocations admitted to each display, whose sessions a Surf window there reaches. */
    private val displayAllocations = mutableMapOf<Int, MutableSet<String>>()
    private val revoked = mutableMapOf<String, Long>()
    private val pageOwners = mutableMapOf<String, MutableSet<SurfLease>>()
    private val cancelledTurns = mutableSetOf<Pair<String, String>>()
    private val initial = mutableListOf<() -> Unit>()
    private var loaded = false
    private var storageFailure = false
    private var state = SurfState()
    private val webApps by lazy { surfWebApps(context) }
    private val defaultUserAgent get() = WebSettings.getDefaultUserAgent(context)
    private val effectiveUserAgent: String
        get() = state.override ?: if (state.desktopMode) DESKTOP_USER_AGENT else defaultUserAgent

    init {
        store.read { result ->
            result.onSuccess { loadedState ->
                state = loadedState
                tabCache.pruneExcept(loadedState.sessions.mapTo(HashSet()) { it.id })
            }.onFailure { storageFailure = true }
            loaded = true
            val waiting = initial.toList()
            initial.clear()
            waiting.forEach { it() }
        }
    }

    fun call(method: String, args: JSONObject, host: SurfActivity? = null, lease: SurfLease? = null,
             appUid: Int? = null, live: () -> Unit = {}, reply: SurfReply) {
        ready {
            deliver(reply) {
                live()
                requireStorage()
                val admitted = lease?.let { admit(it) }
                val access = Access(admitted?.host ?: host, lease, appUid) {
                    live()
                    if (admitted != null) requireAdmission(admitted)
                }
                val guardedReply: SurfReply = { result ->
                    deliver(reply) {
                        access.guard()
                        reply(result)
                    }
                }
                execute(method, args, access, guardedReply)
            }
        }
    }

    fun revoke(allocation: String, revision: Long?, turn: String?, displayId: Int? = null) {
        if (turn != null) {
            cancelledTurns.add(allocation to turn)
        } else {
            revoked[allocation] = maxOf(revoked[allocation] ?: -1L, revision ?: Long.MAX_VALUE)
            bindings.values.removeAll { it.lease.allocationId == allocation && it.lease.controlRevision <= revoked.getValue(allocation) }
            admissions[allocation]?.let {
                if (it.lease.controlRevision <= revoked.getValue(allocation)) admissions.remove(allocation)
            }
            if (revision == null) {
                cancelledTurns.removeAll { it.first == allocation }
                displayAllocations.values.forEach { it.remove(allocation) }
                ready { endAllocation(allocation, displayId) }
            }
        }
        pageOwners[allocation]?.let { owners ->
            val matching = owners.filter {
                if (turn != null) it.turnId == turn else it.controlRevision <= revoked.getValue(allocation)
            }
            for (owner in matching) {
                targets.values.toList().forEach { it.page.revoke(owner.pageOwner) }
                owners.remove(owner)
            }
            if (owners.isEmpty()) pageOwners.remove(allocation)
        }
    }

    fun attach(host: SurfActivity, launchToken: String?, externalUrl: String?, restoreId: String?) {
        hosts.add(host)
        ready {
            if (host !in hosts) return@ready
            val launch = launchToken?.let { launches.remove(it) }
            val reply = launch?.reply ?: host::onCommand
            deliver(reply) {
                requireStorage()
                if (launch != null) {
                    launch.guard()
                    showHere(launch.sessionId, host, launch.guard, reply)
                } else if (externalUrl != null) {
                    openNew(surfUrl(externalUrl, allowBareHost = false), null, Access(host, null, null) {}, reply)
                } else if (host.selectedId == null) {
                    val selected = restoreId ?: state.activeId.takeIf { host.displayId == Display.DEFAULT_DISPLAY }
                    if (selected != null && state.sessions.any { it.id == selected && reaches(it, null, host) } &&
                        hosts.none { it !== host && it.selectedId == selected }) {
                        showHere(selected, host, {}, reply)
                    } else {
                        host.refreshChrome()
                    }
                } else {
                    host.refreshChrome()
                }
            }
        }
    }

    fun detach(host: SurfActivity) {
        val closingDisplay = host.displayId
        val changingConfig = host.isChangingConfigurations
        hosts.remove(host)
        bindings.values.removeAll { it.host === host }
        admissions.values.filter { it.host === host }.forEach { releaseAdmission(it.lease) }
        targets.values.filter { it.host === host }.forEach { destroy(it) }
        if (!changingConfig && closingDisplay != Display.DEFAULT_DISPLAY && closingDisplay != Display.INVALID_DISPLAY &&
            hosts.none { it.displayId == closingDisplay }) {
            displayAllocations.remove(closingDisplay)
            ready { closeEphemeralDisplay(closingDisplay) }
        }
    }

    private fun releaseAdmission(lease: SurfLease) {
        admissions.remove(lease.allocationId)
        pageOwners[lease.allocationId]?.let { owners ->
            owners.filter { it.controlRevision <= lease.controlRevision }.forEach { owner ->
                targets.values.toList().forEach { it.page.revoke(owner.pageOwner) }
                owners.remove(owner)
            }
            if (owners.isEmpty()) pageOwners.remove(lease.allocationId)
        }
    }

    private fun endAllocation(allocation: String, displayId: Int? = null) {
        val matchDisplay = displayId?.takeIf { it != Display.DEFAULT_DISPLAY && it != Display.INVALID_DISPLAY }
        val owned = state.sessions.filter {
            it.agentAllocation == allocation || (matchDisplay != null && it.ephemeralDisplayId == matchDisplay)
        }
        if (owned.isEmpty()) return
        closeEphemeralSet(owned)
    }

    private fun closeEphemeralDisplay(displayId: Int) {
        val owned = state.sessions.filter { it.ephemeralDisplayId == displayId }
        if (owned.isEmpty()) return
        closeEphemeralSet(owned)
    }

    private fun closeEphemeralSet(owned: List<SurfSession>) {
        val viewed = owned.filter { session ->
            hosts.any { it.displayId == Display.DEFAULT_DISPLAY && it.selectedId == session.id }
        }.mapTo(HashSet()) { it.id }
        val closed = owned.map { it.id }.filterNot(viewed::contains).toSet()
        val remaining = state.sessions.mapNotNull { session ->
            when {
                session.id in closed -> null
                session.id in viewed -> session.copy(agentAllocation = null, ephemeralDisplayId = null)
                else -> session
            }
        }
        val active = if (state.activeId in closed) {
            hosts.firstOrNull { it.displayId == Display.DEFAULT_DISPLAY && it.selectedId != null && it.selectedId !in closed }
                ?.selectedId
                ?: remaining.filter { it.ephemeralDisplayId == null }.maxByOrNull { it.usedAt }?.id
                ?: remaining.maxByOrNull { it.usedAt }?.id
        } else state.activeId
        commit(state.copy(sessions = remaining, activeId = active)) { }
        closed.forEach(::discardSession)
        hosts.forEach { host ->
            if (host.selectedId in closed) host.select(null, null)
            host.refreshTabs()
            host.refreshChrome()
        }
    }

    private fun rebind(admitted: Binding) {
        for (session in state.sessions) {
            if (session.agentAllocation != admitted.lease.allocationId) continue
            val current = bindings[session.id]
            if (current == null || current.lease != admitted.lease || current.host !== admitted.host)
                bindings[session.id] = admitted
        }
    }

    fun currentTarget(host: SurfActivity): SurfTarget? = targets[host.selectedId]

    fun webAppChrome(host: SurfActivity): SurfWebApp? {
        val session = state.sessions.find { it.id == host.selectedId } ?: return null
        return if (!session.browserChrome) apps[session.webAppId]?.takeIf { it.kind == "pwa" } else null
    }

    fun searchEngineId(): String = state.searchEngine
    fun desktopModeEnabled(): Boolean = state.desktopMode
    fun currentTextZoom(): Int = state.textZoom

    /**
     * Whether [host] shows the owner's bookmarks, history and site data. A window on any other
     * display, such as an Agent's BScreen, does not: its frames and UI tree reach a model.
     */
    fun showsOwnerData(host: SurfActivity): Boolean = host.displayId == Display.DEFAULT_DISPLAY
    fun bookmarksFor(host: SurfActivity): List<SurfBookmark> = if (showsOwnerData(host)) state.bookmarks else emptyList()
    fun historyFor(host: SurfActivity): List<SurfHistoryEntry> = if (showsOwnerData(host)) state.history else emptyList()
    fun sessionsFor(host: SurfActivity): List<SurfSession> = state.sessions.filter { reaches(it, null, host) }
    fun previewFor(sessionId: String, host: SurfActivity): Bitmap? =
        state.sessions.find { it.id == sessionId }?.takeIf { reaches(it, null, host) }?.let { tabCache.getPreview(it.id) }

    fun liveTargetCount(): Int = targets.size
    fun maxLiveTargetCount(): Int = computeMaxLiveTargets()
    fun isLive(sessionId: String): Boolean = targets.containsKey(sessionId)
    fun isHibernated(sessionId: String): Boolean = !targets.containsKey(sessionId) && tabCache.hasSavedState(sessionId)

    fun isBookmarked(url: String?, host: SurfActivity): Boolean {
        val normalized = httpSurfUrl(url) ?: return false
        return bookmarksFor(host).any { it.url == normalized }
    }

    fun capturePreview(target: SurfTarget) {
        if (targets[target.sessionId] !== target) return
        val bitmap = target.capturePreview() ?: return
        tabCache.putPreview(target.sessionId, bitmap)
    }

    fun onTrimMemory(level: Int) {
        @Suppress("DEPRECATION")
        val critical = level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        if (!critical) return
        tabCache.clearRamCache()
        @Suppress("DEPRECATION")
        val keepLimit = if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) 2 else 3
        while (targets.size > keepLimit) {
            val evict = targets.values.filterNot { it.host.shown && it.host.selectedId == it.sessionId }
                .minByOrNull { it.lastUsed } ?: break
            hibernateAndDestroy(evict)
        }
    }

    private fun clearCacheAndCookies(done: () -> Unit) {
        // The cache belongs to the app, not to a tab, but only a WebView can clear it.
        val live = targets.values.firstOrNull()?.view
        if (live != null) live.clearCache(true) else WebView(context).run { clearCache(true); destroy() }
        // Many sites keep their sign-in in Web Storage or IndexedDB rather than in a cookie.
        WebStorage.getInstance().deleteAllData()
        SurfFavicons.get(context).clear()
        tabCache.clearAll()
        val cookies = CookieManager.getInstance()
        cookies.removeAllCookies {
            cookies.flush()
            done()
        }
    }

    /** Whether [id] is attached to a Surf window other than [host]. */
    fun attachedElsewhere(id: String, host: SurfActivity): Boolean = targets[id]?.host.let { it != null && it !== host }

    fun targetChanged(target: SurfTarget) {
        if (target.host.selectedId == target.sessionId) target.host.refreshChrome()
    }

    fun pageUpdated(target: SurfTarget, title: String?, recoverable: String? = null) {
        if (targets[target.sessionId] !== target) return
        val old = session(target.sessionId)
        val cleanTitle = title?.trim()?.takeIf { it.isNotEmpty() }
        val next = old.copy(
            title = cleanTitle ?: old.title,
            recoverableUrl = recoverable ?: old.recoverableUrl,
            initialUrl = old.initialUrl.takeIf { recoverable == null },
        )
        val committedUrl = target.url
        val updatedHistory = if (committedUrl != null && old.agentAllocation == null && old.ephemeralDisplayId == null) {
            recordHistory(state.history, committedUrl, cleanTitle ?: next.title ?: committedUrl)
        } else {
            state.history
        }
        if (old != next || updatedHistory !== state.history) {
            commit(state.copy(
                sessions = state.sessions.map { if (it.id == next.id) next else it },
                history = updatedHistory,
            )) {}
        }
        targetChanged(target)
    }

    private fun recordHistory(existing: List<SurfHistoryEntry>, url: String, title: String): List<SurfHistoryEntry> {
        val now = System.currentTimeMillis()
        val first = existing.firstOrNull()
        if (first != null && first.url == url) {
            if (first.title == title && now - first.visitedAt < 10_000L) return existing
            return listOf(first.copy(title = title, visitedAt = now)) + existing.drop(1)
        }
        val filtered = existing.filterNot { it.url == url && now - it.visitedAt < 60_000L }
        val entry = SurfHistoryEntry(newSurfId(), url, title.take(256), now)
        return (listOf(entry) + filtered).take(MAX_HISTORY)
    }

    /**
     * A page navigated to something that is not a web page. Taku's own return links are handed to
     * the assistant app, and to it alone, so a sign-in that began in Taku ends back in Taku; the
     * link carries no authority of its own (the receiver checks what it claims). It is taken only
     * from [from], the page or redirect that led to it, when that is one of Taku's own services:
     * any other site's link stays ignored, like every other non-web link.
     */
    fun returnToTaku(url: String, from: String?) {
        if (!takuReturnLink(url) || !takuServicePage(from)) return
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(TAKU_ASSISTANT)
                .addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: RuntimeException) {
            // No receiver on this build: the page simply stays where it is.
        }
    }

    fun checkAppScope(target: SurfTarget, url: String) {
        val session = session(target.sessionId)
        val app = apps[session.webAppId] ?: return
        if (app.kind == "pwa" && !session.browserChrome && !app.contains(url)) {
            replace(session.copy(browserChrome = true))
            targetChanged(target)
        }
    }

    fun rendererGone(target: SurfTarget) {
        if (targets[target.sessionId] !== target) return
        lost.add(target.sessionId)
        destroy(target, rendererGone = true)
        target.host.refreshChrome()
    }

    private fun execute(method: String, args: JSONObject, access: Access, reply: SurfReply) {
        if (access.lease != null && method !in scopedMethods) surfFail("UNKNOWN_METHOD", "Unknown scoped method")
        if (access.host != null && !showsOwnerData(access.host) && surfOwnerDataMethod(method)) {
            surfFail("PERMISSION_DENIED", "Browsing data is not available on this display")
        }
        when (method) {
            "capabilities" -> {
                args.fields()
                val webView = WebView.getCurrentWebViewPackage()
                val methods = JSONArray(cdpMethods.toList())
                reply.ok(JSONObject().put("protocol", "taku.surf.cdp/1").put("methods", methods)
                    .putNullable("webViewPackage", webView?.packageName).putNullable("webViewVersion", webView?.versionName)
                    .put("runtimeEvaluate", SurfPage.evaluationSupported())
                    .put("documentStartScripts", SurfPage.documentStartSupported())
                    .put("webAppMetadata", SurfPage.metadataSupported())
                    .put("maxOwnerSessions", MAX_OWNER_SESSIONS)
                    .put("maxAgentSessionsPerAllocation", MAX_AGENT_SESSIONS_PER_ALLOCATION)
                    .put("maxLiveTargets", computeMaxLiveTargets())
                    .put("tabHibernation", true)
                    .put("tabGroups", true)
                    .put("webAuthentication", SurfTarget.webAuthenticationSupported()))
            }
            "settings/read" -> { args.fields(); reply.ok(settings()) }
            "settings/set" -> {
                args.fields("userAgentOverride", "searchEngine", "desktopMode", "textZoom")
                if (args.length() == 0) surfInvalid("Specify at least one setting to update")
                val nextOverride = if (args.has("userAgentOverride")) validateUserAgent(args.opt("userAgentOverride")) else state.override
                val nextEngine = if (args.has("searchEngine")) validateSearchEngine(args.opt("searchEngine")) else state.searchEngine
                val nextDesktop = if (args.has("desktopMode")) validateDesktopMode(args.opt("desktopMode")) else state.desktopMode
                val nextZoom = if (args.has("textZoom")) validateTextZoom(args.opt("textZoom")) else state.textZoom
                val zoomChanged = nextZoom != state.textZoom
                commit(state.copy(
                    override = nextOverride,
                    searchEngine = nextEngine,
                    desktopMode = nextDesktop,
                    textZoom = nextZoom,
                )) { result ->
                    reply(result.map { settings() })
                }
                if (zoomChanged) {
                    targets.values.forEach { it.applyTextZoom(nextZoom) }
                }
                hosts.forEach {
                    it.refreshSettings()
                    it.refreshChrome()
                }
            }
            "bookmarks/list" -> {
                args.fields()
                val arr = JSONArray()
                state.bookmarks.forEach { arr.put(it.json()) }
                reply.ok(JSONObject().put("bookmarks", arr))
            }
            "bookmarks/add" -> {
                args.fields("url", "title")
                val url = surfUrl(args.string("url"))
                val rawTitle = (args.opt("title") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                val title = (rawTitle ?: url).take(256)
                val existing = state.bookmarks.firstOrNull { it.url == url }
                val bookmark = existing?.copy(title = title)
                    ?: SurfBookmark(newSurfId(), url, title, System.currentTimeMillis())
                val next = if (existing != null) {
                    state.bookmarks.map { if (it.id == existing.id) bookmark else it }
                } else {
                    if (state.bookmarks.size >= MAX_BOOKMARKS) surfFail("BOOKMARK_LIMIT", "Remove a bookmark before adding another")
                    listOf(bookmark) + state.bookmarks
                }
                commit(state.copy(bookmarks = next)) { result ->
                    reply(result.map { JSONObject().put("bookmark", bookmark.json()) })
                }
                hosts.forEach { it.refreshChrome() }
            }
            "bookmarks/remove" -> {
                args.fields("bookmarkId", "url")
                if (!args.has("bookmarkId") && !args.has("url")) {
                    surfInvalid("Specify bookmarkId or url")
                }
                val targetId = if (args.has("bookmarkId")) args.string("bookmarkId") else null
                val targetUrl = if (args.has("url")) surfUrl(args.string("url")) else null
                val next = state.bookmarks.filterNot {
                    (targetId != null && it.id == targetId) || (targetUrl != null && it.url == targetUrl)
                }
                val removed = state.bookmarks.size - next.size
                commit(state.copy(bookmarks = next)) { result ->
                    reply(result.map { JSONObject().put("status", "removed").put("removedCount", removed) })
                }
                hosts.forEach { it.refreshChrome() }
            }
            "history/list" -> {
                args.fields("query", "limit")
                val query = (args.opt("query") as? String)?.trim()?.lowercase(Locale.ROOT).orEmpty()
                val limit = if (args.has("limit")) args.natural("limit").toInt().coerceIn(1, MAX_HISTORY) else MAX_HISTORY
                val filtered = state.history.asSequence()
                    .filter { query.isEmpty() || it.title.lowercase(Locale.ROOT).contains(query) || it.url.lowercase(Locale.ROOT).contains(query) }
                    .take(limit)
                    .toList()
                val arr = JSONArray()
                filtered.forEach { arr.put(it.json()) }
                reply.ok(JSONObject().put("entries", arr))
            }
            "history/clear" -> {
                args.fields()
                val cleared = state.history.size
                SurfFavicons.get(context).clear()
                commit(state.copy(history = emptyList())) { result ->
                    reply(result.map { JSONObject().put("status", "cleared").put("clearedCount", cleared) })
                }
                hosts.forEach { it.refreshChrome() }
            }
            "data/clear" -> {
                args.fields()
                clearCacheAndCookies { reply.ok(JSONObject().put("status", "cleared")) }
            }
            "sessions/list" -> {
                args.fields("limit", "offset", "query", "group", "pinnedOnly")
                reply.ok(sessionList(access, args))
            }
            "sessions/create" -> {
                args.fields("url", "group", "pinned")
                val group = if (args.has("group")) validateGroupName(args.opt("group")) else null
                val pinned = if (args.has("pinned")) {
                    (args.opt("pinned") as? Boolean) ?: surfInvalid("pinned must be a boolean")
                } else false
                create(if (args.has("url")) surfUrl(args.string("url")) else null, null, access, group = group, pinned = pinned, reply = reply)
            }
            "sessions/update" -> {
                args.fields("sessionId", "group", "pinned")
                if (!args.has("group") && !args.has("pinned")) surfInvalid("Specify group or pinned to update")
                val session = scopedSession(args.string("sessionId"), access)
                val nextGroup = if (args.has("group")) validateGroupName(args.opt("group")) else session.group
                val nextPinned = if (args.has("pinned")) {
                    (args.opt("pinned") as? Boolean) ?: surfInvalid("pinned must be a boolean")
                } else session.pinned
                val updated = session.copy(group = nextGroup, pinned = nextPinned)
                replace(updated) { result ->
                    reply(result.map {
                        JSONObject().put("sessionId", updated.id)
                            .putNullable("group", updated.group)
                            .put("pinned", updated.pinned)
                    })
                }
                hosts.forEach { it.refreshTabs(); it.refreshChrome() }
            }
            "sessions/groups" -> {
                args.fields()
                reply.ok(JSONObject().put("groups", sessionGroupsSummary(access)))
            }
            "sessions/deduplicate" -> {
                args.fields("group")
                val filterGroup = if (args.has("group")) validateGroupName(args.opt("group")) else null
                deduplicateSessions(filterGroup, access, reply)
            }
            "sessions/closeGroup" -> {
                args.fields("group", "includePinned")
                val groupName = validateGroupName(args.opt("group")) ?: surfInvalid("group must be a nonempty string")
                val includePinned = if (args.has("includePinned")) {
                    (args.opt("includePinned") as? Boolean) ?: surfInvalid("includePinned must be a boolean")
                } else false
                closeByFilter(access, reply, label = groupName) { s ->
                    s.group.equals(groupName, ignoreCase = true) && (includePinned || !s.pinned)
                }
            }
            "sessions/closeInactive" -> {
                args.fields("olderThanMs", "includePinned")
                val olderThanMs = args.natural("olderThanMs")
                val includePinned = if (args.has("includePinned")) {
                    (args.opt("includePinned") as? Boolean) ?: surfInvalid("includePinned must be a boolean")
                } else false
                val cutoff = System.currentTimeMillis() - olderThanMs
                closeByFilter(access, reply) { s ->
                    val isActiveOnAnyHost = hosts.any { it.shown && it.selectedId == s.id }
                    !isActiveOnAnyHost && s.usedAt < cutoff && (includePinned || !s.pinned)
                }
            }
            "sessions/show" -> {
                args.fields("sessionId")
                show(scopedSession(args.string("sessionId"), access).id, access, reply)
            }
            "sessions/close" -> {
                args.fields("sessionId")
                close(scopedSession(args.string("sessionId"), access), access, reply)
            }
            "sessions/closeAll" -> {
                args.fields("includePinned")
                val includePinned = if (args.has("includePinned")) {
                    (args.opt("includePinned") as? Boolean) ?: surfInvalid("includePinned must be a boolean")
                } else true
                closeAll(access, reply, includePinned = includePinned)
            }
            "sessions/navigate", "sessions/back", "sessions/forward", "sessions/reload", "sessions/stop" -> {
                if (method == "sessions/navigate") args.fields("sessionId", "url") else args.fields("sessionId")
                val session = scopedSession(args.string("sessionId"), access)
                val target = targets[session.id]
                val url = if (method == "sessions/navigate") surfUrl(args.string("url")) else null
                if (method == "sessions/reload" && target == null && session.id in lost) {
                    show(session.id, access, reply)
                } else {
                    navigation(target ?: surfFail("DISPLAY_REQUIRED", "Show the session first"), method, url)
                    reply.ok(accepted(session.id))
                }
            }
            "sessions/showBrowserChrome" -> {
                args.fields("sessionId")
                val session = scopedSession(args.string("sessionId"), access)
                replace(session.copy(browserChrome = true)) { result ->
                    reply(result.map { accepted(session.id) })
                }
                targets[session.id]?.let { targetChanged(it) }
            }
            "cdp/send" -> cdp(args, access, reply)
            "scripts/list" -> {
                args.fields("targetId")
                reply.ok(target(args.string("targetId"), access).page.scripts())
            }
            "webapps/inspect" -> {
                args.fields("sessionId", "documentId")
                val session = scopedSession(args.string("sessionId"), access)
                val document = args.string("documentId")
                val target = targets[session.id] ?: surfFail("TARGET_GONE", "Page target is gone")
                requireDocument(target, document)
                val url = target.url ?: surfFail("DOCUMENT_NOT_READY", "Open a website first")
                webApps.inspect(session.id, document, url, session.title, target.page, access.lease?.allocationId,
                    registerPageOwner(access.lease), {
                    access.guard()
                    requireDocument(target, document)
                }, reply)
            }
            "webapps/install" -> {
                args.fields("candidateId")
                webApps.install(args.string("candidateId"), access.lease?.allocationId, { id, document, origin ->
                    isScoped(id, access) && targets[id]?.let {
                        it.documentId == document && it.url?.let(::surfOrigin) == origin
                    } == true
                }, access.guard, reply)
            }
            "webapps/list" -> { args.fields(); webApps.list(reply) }
            "webapps/remove" -> { args.fields("webAppId"); webApps.remove(args.string("webAppId"), reply) }
            "webapps/open" -> {
                args.fields("webAppId")
                webApps.lookup(args.string("webAppId")) { result ->
                    deliver(reply) {
                        access.guard()
                        val app = result.getOrThrow()
                        apps[app.id] = app
                        openNew(app.startUrl, app, access, reply)
                    }
                }
            }
            "vault/pageInfo" -> {
                if (access.lease == null) surfFail("PERMISSION_DENIED", "Broker lease required")
                args.fields("sessionId", "documentId")
                val sid = args.string("sessionId")
                scopedSession(sid, access)
                val target = targets[sid] ?: surfFail("TARGET_GONE", "Page target is gone")
                val requestedDoc = if (args.has("documentId")) args.string("documentId") else target.documentId
                if (requestedDoc != null) requireDocument(target, requestedDoc)
                val origin = target.url?.let(::surfOrigin)
                reply.ok(JSONObject()
                    .put("sessionId", sid)
                    .put("targetId", target.id)
                    .putNullable("documentId", target.documentId)
                    .putNullable("url", target.url)
                    .putNullable("origin", origin)
                    .put("status", target.status)
                    .put("secretTainted", target.page.isSecretTainted(target.documentId)))
            }
            "vault/fill" -> {
                if (access.lease == null) surfFail("PERMISSION_DENIED", "Broker lease required")
                args.fields("sessionId", "documentId", "expectedOrigin", "entries", "submit", "maskVisual")
                val sid = args.string("sessionId")
                scopedSession(sid, access)
                val target = targets[sid] ?: surfFail("TARGET_GONE", "Page target is gone")
                val docId = args.string("documentId")
                requireDocument(target, docId)
                val expectedOrigin = args.string("expectedOrigin")
                val liveOrigin = target.url?.let(::surfOrigin)
                if (liveOrigin == null || liveOrigin != expectedOrigin) {
                    surfFail("ORIGIN_MISMATCH", "Live document origin does not match expected origin")
                }
                val entries = args.optJSONArray("entries") ?: surfInvalid("entries array is required")
                val submit = args.optBoolean("submit", false)
                val maskVisual = args.optBoolean("maskVisual", true)
                target.page.vaultFill(
                    documentId = docId,
                    expectedOrigin = expectedOrigin,
                    entries = entries,
                    submit = submit,
                    maskVisual = maskVisual,
                    allocationId = registerPageOwner(access.lease),
                    guard = {
                        access.guard()
                        requireDocument(target, docId)
                    },
                    callback = reply,
                )
            }
            else -> surfFail("UNKNOWN_METHOD", "Unknown Surf method")
        }
    }

    private fun cdp(args: JSONObject, access: Access, reply: SurfReply) {
        args.fields("targetId", "documentId", "request")
        val request = args.objectArg("request")
        request.fields("id", "method", "params")
        val id = request.opt("id")
        if (id !is Int && id !is Long) surfInvalid("CDP id must be an integer")
        val method = request.string("method")
        val cdpReply: SurfReply = { result ->
            val response = JSONObject().put("id", id)
            result.fold({ response.put("result", it) }, { error ->
                val failure = error as? SurfError ?: SurfError("INTERNAL_ERROR", "Page operation failed")
                val code = when (failure.code) {
                    "UNKNOWN_METHOD" -> -32601
                    "INVALID_ARGUMENT" -> -32602
                    else -> -32000
                }
                response.put("error", JSONObject().put("code", code).put("message", failure.message)
                    .put("data", JSONObject().put("code", failure.code)))
            })
            reply.ok(response)
        }
        deliver(cdpReply) {
            if (method !in cdpMethods) surfFail("UNKNOWN_METHOD", "Unsupported CDP method")
            val params = if (request.has("params")) request.objectArg("params") else JSONObject()
            if (method == "Target.getTargets") {
                args.fields("request")
                params.fields()
                val list = JSONArray()
                state.sessions.forEach { session ->
                    val target = targets[session.id]
                    if (target != null && isScoped(session.id, access)) {
                        list.put(JSONObject().put("targetId", target.id).put("type", "page")
                            .put("url", target.url.orEmpty()).put("title", session.title.orEmpty()))
                    }
                }
                cdpReply.ok(JSONObject().put("targetInfos", list))
            } else {
                val target = target(args.string("targetId"), access)
                val document = if (args.has("documentId")) args.string("documentId") else null
                if (document != null) requireDocument(target, document)
                when (method) {
                    "Page.navigate" -> {
                        params.fields("url")
                        navigation(target, "sessions/navigate", surfUrl(params.string("url")))
                        cdpReply.ok(JSONObject().put("frameId", target.id))
                    }
                    "Page.reload" -> {
                        params.fields()
                        navigation(target, "sessions/reload", null)
                        cdpReply.ok(JSONObject())
                    }
                    "Page.getNavigationHistory" -> { params.fields(); cdpReply.ok(target.history()) }
                    else -> {
                        if (method == "Runtime.evaluate" || method == "Page.addScriptToEvaluateOnNewDocument") {
                            requireDocument(target, document ?: surfInvalid("documentId is required"))
                        }
                        target.page.send(method, document, params, registerPageOwner(access.lease), {
                            access.guard()
                            if (targets[target.sessionId] !== target) surfFail("TARGET_GONE", "Page target is gone")
                            if (document != null) requireDocument(target, document)
                        }, cdpReply)
                    }
                }
            }
        }
    }

    private fun registerPageOwner(lease: SurfLease?): String? = lease?.let {
        pageOwners.getOrPut(it.allocationId) { mutableSetOf() }.add(it)
        it.pageOwner
    }

    private fun ready(block: () -> Unit) {
        if (loaded) block() else initial.add(block)
    }

    private fun requireStorage() {
        if (storageFailure) surfFail("STORAGE_UNAVAILABLE", "Surf storage could not be read")
    }

    private fun settings(): JSONObject {
        val default = defaultUserAgent
        return JSONObject()
            .putNullable("userAgentOverride", state.override)
            .put("effectiveUserAgent", effectiveUserAgent)
            .put("defaultUserAgent", default)
            .put("searchEngine", state.searchEngine)
            .put("desktopMode", state.desktopMode)
            .put("textZoom", state.textZoom)
    }

    private fun session(id: String): SurfSession = state.sessions.find { it.id == id }
        ?: surfFail("SESSION_NOT_FOUND", "Session does not exist")

    private fun scopedSession(id: String, access: Access): SurfSession {
        if (!isScoped(id, access)) {
            surfFail("SESSION_NOT_FOUND", if (access.lease != null) "Session does not exist in this allocation" else "Session does not exist")
        }
        return session(id)
    }

    private fun isScoped(id: String, access: Access): Boolean {
        val lease = access.lease ?: return state.sessions.find { it.id == id }?.let { reaches(it, access.appUid, access.host) } == true
        val binding = bindings[id] ?: return false
        return binding.host === access.host && binding.lease.sameAllocation(lease) &&
            binding.lease.controlRevision == lease.controlRevision &&
            (targets[id]?.host?.let { it === binding.host } ?: true)
    }

    private fun reaches(session: SurfSession, appUid: Int?, host: SurfActivity?): Boolean {
        val display = host?.takeUnless(::showsOwnerData)?.displayId
        return reachesSession(session, appUid, display, display?.let { displayAllocations[it] }.orEmpty())
    }

    private fun target(id: String, access: Access): SurfTarget = targets.values.find {
        it.id == id && isScoped(it.sessionId, access)
    } ?: surfFail("TARGET_GONE", "Page target is gone")

    private fun requireDocument(target: SurfTarget, document: String) {
        if (targets[target.sessionId] !== target) surfFail("TARGET_GONE", "Page target is gone")
        if (target.documentId != document) surfFail("STALE_DOCUMENT", "Document changed")
        if (target.status != "ready") surfFail("DOCUMENT_NOT_READY", "Document is not ready")
    }

    private fun admit(lease: SurfLease): Binding {
        if (lease.userId != Process.myUid() / 100_000) surfFail("PERMISSION_DENIED", "Android user mismatch")
        if (lease.displayId == Display.DEFAULT_DISPLAY) surfFail("DISPLAY_REQUIRED", "A dedicated Surf display is required")
        requireLeaseFence(lease)
        val previous = admissions[lease.allocationId]
        if (previous != null) {
            if (!previous.lease.sameAllocation(lease) || lease.controlRevision < previous.lease.controlRevision) {
                surfFail("SCREEN_CHANGED", "Screen allocation changed")
            }
            if (lease.controlRevision > previous.lease.controlRevision) {
                revoke(lease.allocationId, previous.lease.controlRevision, null)
            }
        }
        val host = hosts.lastOrNull { it.displayId == lease.displayId && it.shown }
            ?: surfFail("DISPLAY_REQUIRED", "Open Surf on the allocated display first")
        if (previous != null && previous.host !== host) surfFail("SCREEN_CHANGED", "Surf Activity changed")
        displayAllocations.getOrPut(lease.displayId) { mutableSetOf() }.add(lease.allocationId)
        return Binding(lease, host).also {
            admissions[lease.allocationId] = it
            rebind(it)
        }
    }

    private fun requireLeaseFence(lease: SurfLease) {
        if (lease.controlRevision <= (revoked[lease.allocationId] ?: -1L) ||
            (lease.allocationId to lease.turnId) in cancelledTurns) {
            surfFail("SCREEN_AGENT_PAUSED", "Screen execution was revoked")
        }
    }

    private fun requireAdmission(binding: Binding) {
        val lease = binding.lease
        requireLeaseFence(lease)
        val current = admissions[lease.allocationId]
        if (current == null || current.lease != lease || current.host !== binding.host ||
            binding.host !in hosts || !binding.host.shown || binding.host.displayId != lease.displayId) {
            surfFail("SCREEN_CHANGED", "Surf Activity or screen allocation changed")
        }
    }

    private fun sessionGroupsSummary(access: Access): JSONArray {
        val counts = LinkedHashMap<String, Pair<Int, Int>>()
        state.sessions.forEach { s ->
            if (!isScoped(s.id, access)) return@forEach
            val g = s.group ?: return@forEach
            val prev = counts[g] ?: (0 to 0)
            counts[g] = (prev.first + 1) to (prev.second + if (s.pinned) 1 else 0)
        }
        val arr = JSONArray()
        counts.forEach { (name, pair) ->
            arr.put(JSONObject().put("name", name).put("count", pair.first).put("pinnedCount", pair.second))
        }
        return arr
    }

    private fun sessionList(access: Access, args: JSONObject = JSONObject()): JSONObject {
        val query = (args.opt("query") as? String)?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val groupFilter = if (args.has("group")) validateGroupName(args.opt("group")) else null
        val pinnedOnly = if (args.has("pinnedOnly")) {
            (args.opt("pinnedOnly") as? Boolean) ?: surfInvalid("pinnedOnly must be a boolean")
        } else false
        val offset = if (args.has("offset")) args.natural("offset").toInt() else 0
        val requestedLimit = if (args.has("limit")) args.natural("limit").toInt().coerceIn(1, MAX_OWNER_SESSIONS) else null

        // A window off the phone's own display, like a leased Agent, has its own current tab.
        val active = (if (access.lease == null && access.host?.let(::showsOwnerData) != false) state.activeId
            else access.host?.selectedId)?.takeIf { isScoped(it, access) }

        val scoped = state.sessions.filter { session ->
            if (!isScoped(session.id, access)) return@filter false
            if (pinnedOnly && !session.pinned) return@filter false
            if (groupFilter != null && !session.group.equals(groupFilter, ignoreCase = true)) return@filter false
            if (query.isNotEmpty()) {
                val target = targets[session.id]
                val effectiveUrl = (if (target == null) session.recoverableUrl ?: session.initialUrl else target.url).orEmpty()
                val title = session.title.orEmpty()
                val grp = session.group.orEmpty()
                if (!title.lowercase(Locale.ROOT).contains(query) &&
                    !effectiveUrl.lowercase(Locale.ROOT).contains(query) &&
                    !grp.lowercase(Locale.ROOT).contains(query)
                ) return@filter false
            }
            true
        }

        val totalCount = scoped.size
        val slice = if (offset >= totalCount) emptyList() else {
            val sub = scoped.drop(offset)
            if (requestedLimit != null) sub.take(requestedLimit) else sub
        }

        val list = JSONArray()
        var approxChars = 512
        var truncatedByWire = false
        for (session in slice) {
            val target = targets[session.id]
            val history = target?.view?.copyBackForwardList()
            val item = JSONObject().put("sessionId", session.id).putNullable("webAppId", session.webAppId)
                .putNullable("url", if (target == null) session.recoverableUrl ?: session.initialUrl else target.url)
                .putNullable("recoverableUrl", session.recoverableUrl).putNullable("title", session.title)
                .put("lastUsedAt", session.usedAt).put("browserChrome", session.browserChrome)
                .putNullable("group", session.group).put("pinned", session.pinned)
                .putNullable("targetId", target?.id).putNullable("documentId", target?.documentId)
                .putNullable("displayId", target?.host?.displayId).putNullable("appliedUserAgent", target?.appliedUserAgent)
                .put("status", target?.status ?: if (session.id in lost) "failed" else "dormant")
                .put("hibernated", target == null && tabCache.hasSavedState(session.id))
                .putNullable("error", target?.failure ?: "Renderer exited".takeIf { session.id in lost })
                .put("canGoBack", history != null && history.currentIndex > 0)
                .put("canGoForward", history != null && history.currentIndex + 1 < history.size)
            val len = item.toString().length + 2
            if (approxChars + len > MAX_WIRE_CHARS - 8192) {
                truncatedByWire = true
                break
            }
            approxChars += len
            list.put(item)
        }
        val hasMore = truncatedByWire || (offset + list.length() < totalCount)
        return JSONObject()
            .putNullable("activeSessionId", active)
            .put("sessions", list)
            .put("totalCount", totalCount)
            .put("offset", offset)
            .put("hasMore", hasMore)
            .put("liveTargetCount", targets.size)
            .put("maxLiveTargets", computeMaxLiveTargets())
            .put("groups", sessionGroupsSummary(access))
    }

    private fun create(
        url: String?,
        app: SurfWebApp?,
        access: Access,
        group: String? = null,
        pinned: Boolean = false,
        reply: SurfReply,
    ) {
        val ephemeralDisplay = if (access.lease == null) {
            access.host?.displayId?.takeIf { it != Display.DEFAULT_DISPLAY && it != Display.INVALID_DISPLAY }
        } else null
        // Isolated session quotas: owner tabs, agent BScreen allocations, and ephemeral displays
        // never starve each other.
        when {
            access.lease != null -> {
                val agentCount = state.sessions.count { it.agentAllocation == access.lease.allocationId }
                if (agentCount >= MAX_AGENT_SESSIONS_PER_ALLOCATION) {
                    surfFail("SESSION_LIMIT", "Agent allocation reached $MAX_AGENT_SESSIONS_PER_ALLOCATION open sessions")
                }
            }
            ephemeralDisplay != null -> {
                val dispCount = state.sessions.count { it.ephemeralDisplayId == ephemeralDisplay }
                if (dispCount >= MAX_EPHEMERAL_SESSIONS_PER_DISPLAY) {
                    surfFail("SESSION_LIMIT", "Display reached $MAX_EPHEMERAL_SESSIONS_PER_DISPLAY open sessions")
                }
            }
            else -> {
                val ownerCount = state.sessions.count { it.agentAllocation == null && it.ephemeralDisplayId == null }
                if (ownerCount >= MAX_OWNER_SESSIONS) {
                    surfFail("SESSION_LIMIT", "Close or deduplicate tabs before creating more than $MAX_OWNER_SESSIONS tabs")
                }
            }
        }
        val session = SurfSession(
            id = newSurfId(),
            recoverableUrl = null,
            initialUrl = url,
            title = null,
            usedAt = System.currentTimeMillis(),
            webAppId = app?.id,
            browserChrome = app?.kind != "pwa",
            agentAllocation = access.lease?.allocationId,
            ephemeralDisplayId = ephemeralDisplay,
            creatorUid = access.appUid,
            group = group,
            pinned = pinned,
        )
        access.lease?.let { bindings[session.id] = Binding(it, checkNotNull(access.host)) }
        commit(state.copy(sessions = state.sessions + session)) { result ->
            reply(result.map {
                JSONObject().put("sessionId", session.id)
                    .putNullable("group", session.group)
                    .put("pinned", session.pinned)
            })
        }
        hosts.forEach { it.refreshChrome() }
    }

    private fun openNew(url: String?, app: SurfWebApp?, access: Access, reply: SurfReply) {
        create(url, app, access) { result ->
            deliver(reply) {
                access.guard()
                show(result.getOrThrow().getString("sessionId"), access, reply,
                    separateTask = app?.kind == "pwa" && access.lease == null)
            }
        }
    }

    private fun show(id: String, access: Access, reply: SurfReply, separateTask: Boolean = false) {
        access.guard()
        val host = access.host ?: targets[id]?.host?.takeIf { it.shown } ?:
            hosts.lastOrNull { it.displayId == Display.DEFAULT_DISPLAY && it.shown }
        if (host != null && !separateTask) {
            showHere(id, host, access.guard, reply)
            return
        }
        val launchId = newSurfId()
        val display = host?.displayId ?: Display.DEFAULT_DISPLAY
        val launchMode = if (separateTask) Intent.FLAG_ACTIVITY_MULTIPLE_TASK else Intent.FLAG_ACTIVITY_SINGLE_TOP
        val intent = Intent(context, SurfActivity::class.java).setAction(SurfActivity.SHOW_SESSION)
            .putExtra(SurfActivity.LAUNCH_TOKEN, launchId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or launchMode)
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(display)
        if (!context.getSystemService(ActivityManager::class.java)
                .isActivityStartAllowedOnDisplay(context, display, intent)) {
            surfFail("DISPLAY_REQUIRED", "Android cannot launch Surf on the display")
        }
        launches[launchId] = Launch(id, access.guard, reply)
        try {
            context.startActivity(intent, options.toBundle())
        } catch (_: SecurityException) {
            launches.remove(launchId)
            surfFail("DISPLAY_REQUIRED", "Android disallowed the Surf launch")
        }
        main.postDelayed({
            launches.remove(launchId)?.reply?.invoke(Result.failure(SurfError("TIMEOUT", "Surf did not confirm visibility")))
        }, 5000)
    }

    private fun showHere(id: String, host: SurfActivity, guard: () -> Unit, reply: SurfReply) {
        val session = session(id)
        val other = targets[id]?.host
        if (other != null && other !== host && other.shown && other.selectedId == id) {
            surfFail("DISPLAY_REQUIRED", "Session is shown on another display")
        }
        if (session.webAppId != null && session.webAppId !in apps && !session.browserChrome) {
            webApps.lookup(session.webAppId) { result ->
                deliver(reply) {
                    guard()
                    result.onSuccess { apps[it.id] = it }
                    select(id, host, guard, reply)
                }
            }
        } else {
            select(id, host, guard, reply)
        }
    }

    private fun select(id: String, host: SurfActivity, guard: () -> Unit, reply: SurfReply) {
        guard()
        if (host !in hosts) surfFail("DISPLAY_REQUIRED", "Surf Activity is unavailable")
        val session = session(id)
        // Moving the owner's tab, or another allocation's, onto a window off the phone's own
        // display would hand it to whoever drives that screen.
        if (!reaches(session, null, host)) surfFail("SESSION_NOT_FOUND", "Session does not exist")
        currentTarget(host)?.let { previous ->
            if (previous.sessionId != id) capturePreview(previous)
        }
        var target = targets[id]
        if (target?.host != null && target.host !== host) {
            destroy(target)
            target = null
        }
        val isNew = target == null
        if (target == null) target = newTarget(session.id, host)
        target.lastUsed = android.os.SystemClock.elapsedRealtime()
        lost.remove(id)
        host.showBrowser()
        host.select(id, target)
        val onMainDisplay = host.displayId == Display.DEFAULT_DISPLAY
        val updatedSession = if (onMainDisplay && session.ephemeralDisplayId != null) {
            session.copy(usedAt = System.currentTimeMillis(), ephemeralDisplayId = null)
        } else {
            session.copy(usedAt = System.currentTimeMillis())
        }
        val nextActiveId = if (onMainDisplay) id else state.activeId
        replace(updatedSession, activeId = nextActiveId) { result ->
            deliver(reply) {
                result.getOrThrow()
                host.confirmShown(id, guard, reply)
            }
        }
        if (isNew) target.restoreOrLoad(tabCache, session.recoverableUrl ?: session.initialUrl)
    }

    private fun computeMaxLiveTargets(): Int = try {
        val am = context.getSystemService(ActivityManager::class.java)
        val info = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(info)
        when {
            info.lowMemory -> 3
            info.availMem >= 1_500L * 1024L * 1024L -> 8
            info.availMem >= 768L * 1024L * 1024L -> 6
            else -> 4
        }
    } catch (_: Exception) {
        4
    }

    private fun hibernateAndDestroy(target: SurfTarget) {
        capturePreview(target)
        tabCache.saveWebViewState(target.sessionId, target.view)
        destroy(target)
    }

    private fun newTarget(id: String, host: SurfActivity): SurfTarget {
        val cap = computeMaxLiveTargets()
        while (targets.size >= cap) {
            val evict = targets.values.filterNot { it.host.shown && it.host.selectedId == it.sessionId }
                .minByOrNull { it.lastUsed } ?: surfFail("TARGET_LIMIT", "Every browser target is in the foreground")
            hibernateAndDestroy(evict)
        }
        return SurfTarget(id, host, effectiveUserAgent, state.desktopMode, state.textZoom, this).also { targets[id] = it }
    }

    private fun destroy(target: SurfTarget, rendererGone: Boolean = false) {
        targets.remove(target.sessionId)
        target.destroy(rendererGone)
    }

    private fun discardSession(id: String) {
        targets[id]?.let { destroy(it) }
        tabCache.delete(id)
        bindings.remove(id)
        lost.remove(id)
    }

    private fun deduplicateSessions(filterGroup: String?, access: Access, reply: SurfReply) {
        val scoped = state.sessions.filter { s ->
            isScoped(s.id, access) && (filterGroup == null || s.group.equals(filterGroup, ignoreCase = true))
        }
        val activeIds = hosts.mapNotNullTo(HashSet()) { it.selectedId }.apply { state.activeId?.let(::add) }
        val byUrl = LinkedHashMap<String, MutableList<SurfSession>>()
        for (s in scoped) {
            val url = (targets[s.id]?.url ?: s.recoverableUrl ?: s.initialUrl)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            byUrl.getOrPut(url) { ArrayList() }.add(s)
        }
        val toClose = HashSet<String>()
        for (dups in byUrl.values) {
            if (dups.size <= 1) continue
            val keeper = dups.sortedWith(
                compareByDescending<SurfSession> { it.id in activeIds }
                    .thenByDescending { it.pinned }
                    .thenByDescending { it.usedAt },
            ).first()
            dups.forEach { if (it.id != keeper.id && !it.pinned) toClose.add(it.id) }
        }
        if (toClose.isEmpty()) {
            reply.ok(JSONObject().put("status", "deduplicated").put("closedCount", 0).put("remainingCount", scoped.size))
            return
        }
        val remaining = state.sessions.filterNot { it.id in toClose }
        val active = if (state.activeId in toClose) remaining.maxByOrNull { it.usedAt }?.id else state.activeId
        commit(state.copy(sessions = remaining, activeId = active)) { result ->
            reply(result.map {
                JSONObject().put("status", "deduplicated")
                    .put("closedCount", toClose.size)
                    .put("remainingCount", remaining.count { isScoped(it.id, access) })
            })
        }
        toClose.forEach(::discardSession)
        hosts.forEach { host ->
            if (host.selectedId in toClose) host.select(null, null)
            host.refreshTabs()
            host.refreshChrome()
        }
    }

    private fun closeByFilter(
        access: Access,
        reply: SurfReply,
        label: String? = null,
        predicate: (SurfSession) -> Boolean,
    ) {
        val (closed, remaining) = state.sessions.partition { isScoped(it.id, access) && predicate(it) }
        val ids = closed.mapTo(HashSet(closed.size)) { it.id }
        val receipt = JSONObject().put("status", "closed").put("closedCount", ids.size)
        if (label != null) receipt.put("group", label)
        if (ids.isEmpty()) {
            reply.ok(receipt)
            return
        }
        val active = if (state.activeId in ids) remaining.maxByOrNull { it.usedAt }?.id else state.activeId
        commit(state.copy(sessions = remaining, activeId = active)) { result -> reply(result.map { receipt }) }
        ids.forEach(::discardSession)
        hosts.forEach { host ->
            if (host.selectedId in ids) host.select(null, null)
            host.refreshTabs()
            host.refreshChrome()
        }
    }

    private fun closeAll(access: Access, reply: SurfReply, includePinned: Boolean = true) {
        val (closed, remaining) = state.sessions.partition { isScoped(it.id, access) && (includePinned || !it.pinned) }
        val ids = closed.mapTo(HashSet(closed.size)) { it.id }
        val receipt = JSONObject().put("status", "closed").put("closedCount", ids.size)
        if (ids.isEmpty()) {
            reply.ok(receipt)
            return
        }
        val active = if (state.activeId in ids) remaining.maxByOrNull { it.usedAt }?.id else state.activeId
        commit(state.copy(sessions = remaining, activeId = active)) { result -> reply(result.map { receipt }) }
        ids.forEach(::discardSession)
        hosts.forEach { host ->
            if (host.selectedId in ids) host.select(null, null)
            host.refreshTabs()
            host.refreshChrome()
        }
    }

    private fun close(session: SurfSession, access: Access, reply: SurfReply) {
        val id = session.id
        val affected = hosts.filter { it.selectedId == id }
        discardSession(id)
        affected.forEach { it.select(null, null) }
        val remaining = state.sessions.filterNot { it.id == id }
        val next = if (state.activeId == id) affected.firstOrNull()?.let { host ->
            remaining.lastOrNull { candidate ->
                hosts.none { it.selectedId == candidate.id } &&
                    (bindings[candidate.id]?.host?.let { it === host } ?: (host.displayId == Display.DEFAULT_DISPLAY))
            }
        } else null
        val active = if (state.activeId == id) next?.id ?: remaining.maxByOrNull { it.usedAt }?.id else state.activeId
        commit(state.copy(sessions = remaining, activeId = active)) { result ->
            if (result.isSuccess && next != null) {
                affected.firstOrNull()?.let { host ->
                    deliver(host::onCommand) {
                        access.guard()
                        if (host.selectedId == null) showHere(next.id, host, access.guard, host::onCommand)
                    }
                }
            }
            reply(result.map { JSONObject().put("sessionId", id).put("status", "closed") })
        }
        hosts.forEach { it.refreshChrome() }
    }

    private fun navigation(target: SurfTarget, method: String, url: String?) {
        target.lastUsed = android.os.SystemClock.elapsedRealtime()
        when (method) {
            "sessions/navigate" -> {
                checkAppScope(target, checkNotNull(url))
                target.load(url)
            }
            "sessions/back" -> target.go(-1)
            "sessions/forward" -> target.go(1)
            "sessions/stop" -> target.stopLoading()
            "sessions/reload" -> {
                if (target.appliedUserAgent == effectiveUserAgent && target.appliedDesktopMode == state.desktopMode) {
                    target.reload()
                } else {
                    val session = session(target.sessionId)
                    val host = target.host
                    val targetUrl = target.url ?: session.recoverableUrl ?: session.initialUrl
                    destroy(target)
                    val replacement = newTarget(session.id, host)
                    replacement.lastUsed = android.os.SystemClock.elapsedRealtime()
                    if (host.selectedId == session.id) host.select(session.id, replacement)
                    replacement.load(targetUrl)
                }
            }
        }
    }

    private fun accepted(id: String) = JSONObject().put("sessionId", id).put("status", "accepted")

    private fun replace(session: SurfSession, activeId: String? = state.activeId, complete: (Result<Unit>) -> Unit = {}) {
        commit(state.copy(sessions = state.sessions.map { if (it.id == session.id) session else it }, activeId = activeId), complete)
    }

    private fun commit(next: SurfState, complete: (Result<Unit>) -> Unit) {
        state = next
        store.write(next) { result ->
            complete(result.fold({ Result.success(Unit) }, {
                Result.failure(SurfError("STORAGE_UNAVAILABLE", "Surf changes could not be saved"))
            }))
        }
    }

    companion object {
        private const val MAX_OWNER_SESSIONS = 500
        private const val MAX_AGENT_SESSIONS_PER_ALLOCATION = 32
        private const val MAX_EPHEMERAL_SESSIONS_PER_DISPLAY = 32
        private const val MAX_BOOKMARKS = 200
        private const val MAX_HISTORY = 200
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val cdpMethods = setOf("Target.getTargets", "Page.navigate", "Page.reload", "Page.getNavigationHistory",
            "Runtime.evaluate", "Page.addScriptToEvaluateOnNewDocument", "Page.removeScriptToEvaluateOnNewDocument")
        private val scopedMethods = setOf("sessions/list", "sessions/create", "sessions/update", "sessions/groups",
            "sessions/deduplicate", "sessions/closeGroup", "sessions/closeInactive",
            "sessions/show", "sessions/close", "sessions/closeAll",
            "sessions/navigate", "sessions/back", "sessions/forward", "sessions/reload", "sessions/stop",
            "sessions/showBrowserChrome", "cdp/send", "scripts/list", "webapps/inspect", "webapps/install", "webapps/open",
            "vault/pageInfo", "vault/fill")
        private var instance: SurfBrowser? = null

        fun get(context: Context): SurfBrowser {
            check(Looper.myLooper() == Looper.getMainLooper())
            return instance ?: SurfBrowser(context.applicationContext).also {
                WebView.setWebContentsDebuggingEnabled(false)
                instance = it
            }
        }
    }
}

internal fun SurfReply.ok(value: JSONObject) = invoke(Result.success(value))

internal inline fun deliver(reply: SurfReply, run: () -> Unit) {
    try {
        run()
    } catch (error: Exception) {
        reply(Result.failure(error))
    }
}

package org.taku.surf

import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor

/** The tab rules of SurfTabs.kt: what hundreds of tabs, several callers and hibernation may and may not do. */
object SurfTabsTest {
    private var checks = 0

    @JvmStatic
    fun main(args: Array<String>) {
        coldGridDecodesOnlyVisiblePreviews()
        olderSnapshotNeverReplacesNewerNavigation()
        restoredFormResultIsNotAConfirmedGet()
        deduplicationKeepsEveryShownTab()
        groupIdentityIsOneKey()
        everySessionFitsSomePage()
        appsHaveTheirOwnCapacity()
        allocationsAndAppsCleanUpOnlyTheirOwn()
        passkeysPerDisplay()
        searchStaysWhileFiltering()
        println("SurfTabsTest: $checks checks passed")
    }

    private fun session(id: String = newSurfId(), url: String? = "https://example.org/", usedAt: Long = 0, group: String? = null,
                        pinned: Boolean = false, allocation: String? = null, display: Int? = null, creator: Int? = null,
                        appCreated: Boolean = creator != null) =
        SurfSession(id, url, url, null, usedAt, null, true, allocation, display, creator, group, pinned, null, appCreated)

    /** A queued executor: work runs only when the test says, to see what a read finds while a write is pending. */
    private class Queue : Executor {
        val work = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { work.addLast(command) }
        fun drain() { while (work.isNotEmpty()) work.removeFirst().run() }
    }

    private fun coldGridDecodesOnlyVisiblePreviews() {
        // 500 tabs, every one with a saved preview, the grid's first page showing 40 cards in rows of two.
        val ids = List(500) { "tab-$it" }
        val rowHeight = 200
        val pageRows = ids.take(40).chunked(2)
        val rows = pageRows.indices.map { (it * rowHeight) until (it + 1) * rowHeight }
        val planner = SurfPreviewPlanner(SurfTabCacheLimit)
        val decoded = mutableListOf<String>()
        fun scrollTo(top: Int, height: Int = 800) {
            val visible = surfVisibleRows(rows, top, top + height).flatMap { pageRows[it] }
            val plan = planner.update(visible)
            decoded += plan.load
            check(planner.boundIds.size <= SurfTabCacheLimit, "bound previews stay within the RAM cache")
            check(plan.release.none { it in planner.boundIds }, "released previews are no longer bound")
        }
        scrollTo(0)
        // Four rows on screen plus one row of margin: ten previews, not 500 and not 40.
        check(decoded.size == 10, "cold grid decodes only the cards on screen: ${decoded.size}")
        check(decoded.toSet() == ids.take(10).toSet(), "the first cards are decoded: $decoded")
        scrollTo(2000)
        check(planner.boundIds == ids.subList(18, 30).toSet(), "scrolling binds the cards now on screen: ${planner.boundIds}")
        check("tab-0" !in planner.boundIds, "cards that left the screen are released")
        scrollTo(2000)
        val before = decoded.size
        scrollTo(2000)
        check(decoded.size == before, "a scroll within the same rows decodes nothing again")
        // A tall screen never binds more than the cache holds.
        scrollTo(0, height = 100_000)
        check(planner.boundIds.size == SurfTabCacheLimit, "a tall viewport is capped at the cache size")
        check(planner.clear().size == SurfTabCacheLimit && planner.boundIds.isEmpty(), "closing the sheet drops every preview")
        check(surfVisibleRows(emptyList(), 0, 100).isEmpty(), "an empty grid binds nothing")
        check(surfVisibleRows(rows, 0, 0).isEmpty(), "an unmeasured grid binds nothing")
    }

    private const val SurfTabCacheLimit = 16

    private fun olderSnapshotNeverReplacesNewerNavigation() {
        val dir = Files.createTempDirectory("surf-snapshots").toFile()
        val io = Queue()
        val store = SurfSnapshotStore(dir, io)
        val a = ByteArray(1000) { 1 }
        val b = ByteArray(2000) { 2 }

        // Hibernate at A; an immediate reopen finds A while its file is still being written.
        check(store.save("s", "t1", SurfConfirmedGet("https://a.example/", 0), a, "owner"), "A is kept")
        check(store.read("s", "t1")?.state?.contentEquals(a) == true, "immediate reopen reads the pending A")
        io.drain()
        check(File(dir, "s.bin").isFile, "A was written")
        check(store.read("s", "t1")?.confirmedGet == SurfConfirmedGet("https://a.example/", 0), "A restores from disk with its GET")

        // Restored (consumed), navigated to B, evicted again: the second save is over 256 KiB.
        store.delete("s")
        val oversized = ByteArray(SurfSnapshotStore.MAX_SNAPSHOT_STATE_BYTES + 1)
        check(!store.save("s", "t2", null, oversized, "owner"), "a snapshot over 256 KiB is not kept")
        // The session records no token; neither the old nor the new generation restores, even before the deletion ran.
        check(store.read("s", null) == null && store.read("s", "t1") == null && store.read("s", "t2") == null,
            "no snapshot restores after an oversized save")
        io.drain()
        check(!File(dir, "s.bin").exists(), "the older snapshot is deleted")
        val session = session(url = "https://b.example/")
        val reopen = store.read(session.id, session.snapshot)?.let { "snapshot" } ?: session.recoverableUrl
        check(reopen == "https://b.example/", "the tab falls back to B, its last confirmed GET")

        // A later save of B reopens immediately at B, never at an earlier generation.
        check(store.save("s", "t3", null, b, "owner"), "B is kept")
        check(store.read("s", "t3")?.state?.contentEquals(b) == true, "immediate reopen reads B")
        check(store.read("s", "t1") == null, "A's token reads nothing")
        io.drain()
        check(store.read("s", "t3")?.state?.contentEquals(b) == true, "B restores from disk")

        // A save over a queued one: the queued older write never counts.
        check(store.save("s", "t4", null, a, "owner"), "C is kept")
        check(store.save("s", "t5", null, b, "owner"), "D is kept")
        check(store.read("s", "t4") == null && store.read("s", "t5") != null, "only the newest pending generation reads")
        io.drain()
        check(store.read("s", "t5") != null && store.read("s", "t4") == null, "after both writes only the newest reads")

        // A write that fails (here: its directory is a file) leaves nothing restorable.
        val blocked = Files.createTempFile("surf-blocked", ".dir").toFile()
        val broken = SurfSnapshotStore(blocked, io)
        check(broken.save("s", "t1", null, a, "owner"), "kept while pending")
        io.drain()
        check(broken.read("s", "t1") == null, "a failed write leaves no snapshot")

        // Another process instance (after a restart) finds only the generation the session recorded.
        val restarted = SurfSnapshotStore(dir, io)
        check(restarted.read("s", "t5") != null && restarted.read("s", "t3") == null, "the file carries its generation")

        // An app's snapshots count against its own allowance.
        val budget = SurfStorageBudget(perAppBytes = 3000, allAppsBytes = 5000, totalBytes = 100_000)
        val budgeted = SurfSnapshotStore(dir, io, budget)
        check(budgeted.save("x1", "t", null, b, "app:10123"), "within the app's allowance")
        check(!budgeted.save("x2", "t", null, b, "app:10123"), "beyond the app's allowance")
        check(budgeted.save("x3", "t", null, b, "app:10124"), "another app has its own allowance")
        check(budgeted.save("x4", "t", null, b, "owner"), "the owner is not limited by apps")
        budgeted.delete("x1")
        check(budgeted.save("x2", "t", null, b, "app:10123"), "closing a tab releases its bytes")
        io.drain()
        dir.deleteRecursively()
        blocked.delete()
    }

    private fun restoredFormResultIsNotAConfirmedGet() {
        // GET A at index 0: confirmed, and the session's recovery address.
        var recoverable: String? = null
        var current = surfConfirmedGet("https://a.example/", "https://a.example/")
        recoverable = current ?: recoverable
        check(recoverable == "https://a.example/", "a GET is recoverable")
        // A form submission commits R at index 1: no pending GET, so nothing is confirmed.
        current = surfConfirmedGet(null, "https://a.example/result")
        recoverable = current ?: recoverable
        check(recoverable == "https://a.example/", "a form result does not replace the recovery address")
        // Hibernate: the snapshot records no confirmed GET for the entry shown.
        val dir = Files.createTempDirectory("surf-restore").toFile()
        val store = SurfSnapshotStore(dir, Executor { it.run() })
        store.save("s", "t", current?.let { SurfConfirmedGet(it, 1) }, ByteArray(10), "owner")
        val restored = store.read("s", "t")
        // Restore: the entry is R at index 1, not known as a GET.
        val pending = surfRestoredPendingGet("https://a.example/result", 1, restored?.confirmedGet)
        check(pending == null, "a restored form result is not seeded as a GET")
        recoverable = surfConfirmedGet(pending, "https://a.example/result") ?: recoverable
        check(recoverable == "https://a.example/", "URL-only recovery still opens A")

        // A restored entry recorded as the confirmed GET stays one; the same URL at another index does not.
        val get = SurfConfirmedGet("https://a.example/", 0)
        check(surfRestoredPendingGet("https://a.example/", 0, get) == "https://a.example/", "the recorded GET is seeded")
        check(surfRestoredPendingGet("https://a.example/", 2, get) == null, "another entry with that URL is not")
        check(surfRestoredPendingGet(null, 0, get) == null, "no restored URL, no GET")
        dir.deleteRecursively()
    }

    private fun deduplicationKeepsEveryShownTab() {
        val url: (SurfSession) -> String? = { it.recoverableUrl }
        // Two windows show the same address (each with its own form contents); a background copy is the newest.
        val left = session(id = "left", usedAt = 1)
        val right = session(id = "right", usedAt = 2)
        val background = session(id = "background", usedAt = 3)
        val closed = surfDuplicatesToClose(listOf(left, right, background), url, setOf("left", "right"))
        check(closed == setOf("background"), "both shown tabs stay and only the background duplicate closes: $closed")
        // A pinned copy is protected like a shown one.
        val pinned = session(id = "pinned", usedAt = 0, pinned = true)
        check(surfDuplicatesToClose(listOf(pinned, background, left), url, emptySet()) == setOf("background", "left"),
            "a pinned copy keeps its address")
        // No protected copy: recency picks the one kept.
        val old = session(id = "old", usedAt = 1)
        val new = session(id = "new", usedAt = 9)
        check(surfDuplicatesToClose(listOf(old, new), url, emptySet()) == setOf("old"), "the most recent unprotected copy stays")
        // Distinct addresses and tabs without an address are never duplicates.
        val other = session(id = "other", url = "https://other.example/")
        val blank = session(id = "blank", url = null)
        val blank2 = session(id = "blank2", url = null)
        check(surfDuplicatesToClose(listOf(other, old, blank, blank2), url, emptySet()).isEmpty(), "nothing to close")
    }

    private fun groupIdentityIsOneKey() {
        val sessions = listOf(
            session(id = "1", group = "Research"),
            session(id = "2", group = "research", pinned = true),
            session(id = "3", group = "RESEARCH"),
            session(id = "4", group = "__pinned__"),
            session(id = "5", group = "Shopping"),
            session(id = "6", pinned = true),
        )
        // Creation adopts the existing spelling.
        check(canonicalSurfGroup("research", sessions.map { it.group }) == "Research", "a new tab joins Research")
        check(canonicalSurfGroup("Travel", sessions.map { it.group }) == "Travel", "a new group keeps its spelling")
        check(canonicalSurfGroup(null, sessions.map { it.group }) == null, "no group stays none")
        // Counts: one group per identity, named by its first spelling.
        val counts = surfGroupCounts(sessions.map { it.group to it.pinned })
        check(counts.map { it.name } == listOf("Research", "__pinned__", "Shopping"), "groups: $counts")
        check(counts.first().count == 3 && counts.first().pinnedCount == 1, "Research counts its case variants: ${counts.first()}")
        val json = surfGroupsJson(counts)
        check(json.length() == 3 && json.getJSONObject(0).getString("name") == "Research", "sessions/groups lists one Research")
        // Filters and closing agree with the counts.
        val research = SurfTabFilter.Group(surfGroupKey("rEsEaRcH"))
        val inResearch = sessions.filter { surfTabMatches(research, "", it.group, it.pinned, it.title, null) }.map { it.id }
        check(inResearch == listOf("1", "2", "3"), "the Research chip shows its three tabs: $inResearch")
        val closing = surfCloseGroupSelection(sessions, { true }, "research", includePinned = false).map { it.id }
        check(closing == listOf("1", "3"), "closeGroup closes what the chip counted, pinned excepted: $closing")
        check(surfCloseGroupSelection(sessions, { true }, "Research", includePinned = true).size == counts.first().count,
            "closeGroup with pinned closes exactly the counted tabs")
        val listed = surfListSelection(sessions, { true }, "", "RESEARCH", false) { it.recoverableUrl }.map { it.id }
        check(listed == listOf("1", "2", "3"), "sessions/list group filter uses the same identity: $listed")
        // The Pinned filter is not the group named __pinned__.
        val pinnedTabs = sessions.filter { surfTabMatches(SurfTabFilter.Pinned, "", it.group, it.pinned, it.title, null) }.map { it.id }
        check(pinnedTabs == listOf("2", "6"), "Pinned shows pinned tabs only: $pinnedTabs")
        val namedPinned = SurfTabFilter.Group(surfGroupKey("__pinned__"))
        val inNamed = sessions.filter { surfTabMatches(namedPinned, "", it.group, it.pinned, it.title, null) }.map { it.id }
        check(inNamed == listOf("4"), "a group named __pinned__ shows its own tab: $inNamed")
        check(surfListSelection(sessions, { true }, "", null, true) { it.recoverableUrl }.map { it.id } == listOf("2", "6"),
            "pinnedOnly is the Pinned filter")
    }

    private fun everySessionFitsSomePage() {
        // 500 sessions, each with two 8000-character URLs, a long title and a group of its own.
        val sessions = List(500) { index ->
            val url = "https://example.org/" + "p".repeat(7970) + index.toString().padStart(4, '0')
            SurfSession("session-$index", url, url, "T".repeat(256), index.toLong(), null, true,
                group = "g${index.toString().padStart(3, '0')}" + "x".repeat(36), pinned = false)
        }
        val groups = surfGroupsJson(surfGroupCounts(sessions.map { it.group to it.pinned }))
        check(groups.toString().length > 30_000, "the groups array alone is large")
        fun item(session: SurfSession) = JSONObject().put("sessionId", session.id).put("webAppId", JSONObject.NULL)
            .put("url", session.recoverableUrl).put("recoverableUrl", session.recoverableUrl).put("title", session.title)
            .put("lastUsedAt", session.usedAt).put("browserChrome", true).put("group", session.group).put("pinned", false)
            .put("targetId", "t".repeat(36)).put("documentId", "d".repeat(36)).put("displayId", 0)
            .put("appliedUserAgent", "U".repeat(512)).put("status", "dormant").put("hibernated", true)
            .put("error", JSONObject.NULL).put("canGoBack", false).put("canGoForward", false)
        val seen = mutableListOf<String>()
        var offset = 0
        var pages = 0
        while (true) {
            val meta = JSONObject().put("activeSessionId", "session-0").put("totalCount", sessions.size)
                .put("liveTargetCount", 8).put("maxLiveTargets", 8).put("groups", groups)
            val page = surfSessionsPage(meta, sessions.size, offset, null) { item(sessions[it]) }
            val wire = JSONObject().put("ok", true).put("result", page).toString()
            check(wire.length <= MAX_WIRE_CHARS, "page $pages fits the provider: ${wire.length}")
            check(page.getJSONArray("groups").length() == 500, "every page carries the groups")
            val list = page.getJSONArray("sessions")
            check(list.length() > 0, "every page makes progress")
            for (i in 0 until list.length()) seen += list.getJSONObject(i).getString("sessionId")
            pages++
            if (!page.getBoolean("hasMore")) {
                check(page.isNull("nextOffset"), "the last page has no next offset")
                break
            }
            offset = page.getInt("nextOffset")
        }
        check(seen == sessions.map { it.id }, "all 500 sessions are read once, in order, across $pages pages")
        check(pages > 1, "long sessions need several pages")
        // A limit bounds the page; an offset past the end returns an empty last page.
        val limited = surfSessionsPage(JSONObject(), sessions.size, 10, 3) { item(sessions[it]) }
        check(limited.getJSONArray("sessions").length() == 3 && limited.getInt("nextOffset") == 13, "limit 3 from 10")
        val past = surfSessionsPage(JSONObject(), sessions.size, 900, null) { item(sessions[it]) }
        check(past.getJSONArray("sessions").length() == 0 && !past.getBoolean("hasMore"), "past the end")
    }

    private fun appsHaveTheirOwnCapacity() {
        val sessions = mutableListOf<SurfSession>()
        repeat(MAX_APP_SESSIONS_PER_UID) { sessions += session(creator = 10_123) }
        expectFailure("SESSION_LIMIT") { surfRequireSessionCapacity(sessions, "app:10123") }
        // Another app and the owner still have their capacity.
        surfRequireSessionCapacity(sessions, "app:10124")
        surfRequireSessionCapacity(sessions, "owner")
        repeat(MAX_APP_SESSIONS_PER_UID) { sessions += session(creator = 10_124) }
        expectFailure("SESSION_LIMIT") { surfRequireSessionCapacity(sessions, "app:10124") }
        // The owner's 500 never count app sessions.
        repeat(MAX_OWNER_SESSIONS - 1) { sessions += session() }
        surfRequireSessionCapacity(sessions, "owner")
        sessions += session()
        expectFailure("SESSION_LIMIT") { surfRequireSessionCapacity(sessions, "owner") }
        // Closing releases the capacity.
        sessions.remove(sessions.first { it.creatorUid == 10_123 })
        surfRequireSessionCapacity(sessions, "app:10123")
        sessions.remove(sessions.first { surfSessionPool(it) == "owner" })
        surfRequireSessionCapacity(sessions, "owner")
        // After a restart Surf forgets the app but the sessions stay in the apps' pool, under the apps' total.
        val forgotten = List(MAX_APP_SESSIONS_TOTAL - 1) { session(appCreated = true) }
        check(surfSessionPool(forgotten.first()) == "app:forgotten", "a forgotten app session stays an app session")
        surfRequireSessionCapacity(forgotten, "app:10125")
        expectFailure("SESSION_LIMIT") { surfRequireSessionCapacity(forgotten + session(creator = 10_126), "app:10125") }
        surfRequireSessionCapacity(forgotten + session(creator = 10_126), "owner")
        // Agent allocations and displays keep their own pools.
        val agents = List(MAX_AGENT_SESSIONS_PER_ALLOCATION) { session(allocation = "a1") }
        expectFailure("SESSION_LIMIT") { surfRequireSessionCapacity(agents, "allocation:a1") }
        surfRequireSessionCapacity(agents, "allocation:a2")
        check(surfSessionPool(session(display = 7)) == "display:7", "ephemeral display pool")

        // Bytes: each app its own allowance, all apps another, everything the aggregate.
        val budget = SurfStorageBudget(perAppBytes = 100, allAppsBytes = 150, totalBytes = 300)
        check(budget.reserve("a", "preview", "app:1", 100), "app 1 fills its allowance")
        check(!budget.reserve("b", "preview", "app:1", 1), "app 1 is over its allowance")
        check(budget.reserve("c", "preview", "app:2", 50), "app 2 has its own")
        check(!budget.reserve("d", "preview", "app:3", 1), "all apps together are capped")
        check(budget.reserve("e", "preview", "owner", 150), "the owner keeps the rest of the aggregate")
        check(!budget.reserve("f", "preview", "owner", 1), "the aggregate caps everyone")
        check(budget.reserve("a", "preview", "app:1", 90), "rewriting a file replaces its bytes")
        budget.releaseSession("a")
        check(budget.used("app:1") == 0L && budget.reserve("b", "preview", "app:1", 100), "closing releases an app's bytes")
        budget.release("e", "preview")
        check(budget.reserve("f", "preview", "owner", 100), "released aggregate bytes are reusable")
    }

    private fun allocationsAndAppsCleanUpOnlyTheirOwn() {
        val a1 = listOf(session(id = "a1-r", group = "Research", allocation = "a1", usedAt = 0),
            session(id = "a1-s", group = "Shopping", allocation = "a1", usedAt = 0))
        val a2 = listOf(session(id = "a2-r", group = "research", allocation = "a2", usedAt = 0),
            session(id = "a2-p", group = "Research", allocation = "a2", pinned = true, usedAt = 0))
        val app = listOf(session(id = "app-r", group = "Research", creator = 10_123, usedAt = 0))
        val owner = listOf(session(id = "owner-r", group = "Research", usedAt = 0))
        val all = a1 + a2 + app + owner
        val scopeA1: (SurfSession) -> Boolean = { it.agentAllocation == "a1" }
        val scopeA2: (SurfSession) -> Boolean = { it.agentAllocation == "a2" }
        val scopeApp: (SurfSession) -> Boolean = { reachesSession(it, 10_123, null, emptySet()) }
        val url: (SurfSession) -> String? = { it.recoverableUrl }
        // List: each caller sees only its own sessions, with its own groups.
        check(surfListSelection(all, scopeA1, "", null, false, url).map { it.id } == listOf("a1-r", "a1-s"), "a1 lists its own")
        check(surfListSelection(all, scopeA2, "", "RESEARCH", false, url).map { it.id } == listOf("a2-r", "a2-p"), "a2 lists its group")
        check(surfListSelection(all, scopeApp, "", null, false, url).map { it.id } == listOf("app-r"), "the app lists its own")
        check(surfGroupCounts(all.filter(scopeA1).map { it.group to it.pinned }).map { it.name } == listOf("Research", "Shopping"),
            "a1's groups")
        // Update: a group name takes the caller's own spelling, never another caller's.
        check(canonicalSurfGroup("RESEARCH", all.filter(scopeA2).map { it.group }) == "research", "a2 keeps its spelling")
        check(canonicalSurfGroup("Shopping", all.filter(scopeA2).map { it.group }) == "Shopping",
            "a1's Shopping group is invisible to a2")
        // Cleanup: closing a group or inactive tabs never reaches another caller's sessions.
        check(surfCloseGroupSelection(all, scopeA1, "research", false).map { it.id } == listOf("a1-r"), "a1 closes only its Research")
        check(surfCloseGroupSelection(all, scopeA2, "research", false).map { it.id } == listOf("a2-r"), "a2 keeps its pinned tab")
        check(surfCloseGroupSelection(all, scopeApp, "research", true).map { it.id } == listOf("app-r"), "the app closes only its own")
        check(surfCloseInactiveSelection(all, scopeA1, 10, setOf("a1-s"), false).map { it.id } == listOf("a1-r"),
            "inactive cleanup skips the tab shown on a1's screen")
        check(surfCloseInactiveSelection(all, scopeA2, 10, emptySet(), true).map { it.id } == listOf("a2-r", "a2-p"),
            "a2 includes its pinned tab only when asked")
        check(surfDuplicatesToClose(all.filter(scopeA1), url, emptySet()) == setOf("a1-s"),
            "a1 deduplicates its own copies only")
        check(surfCloseGroupSelection(all, { true }, "Research", true).size == 5, "the owner reaches every Research tab")
    }

    private fun passkeysPerDisplay() {
        // The phone's own display with a provider: served.
        val served = SurfWebAuthnStatus(engine = true, provider = true, defaultDisplay = true, setupFailed = false)
        check(served.serves && served.available && served.reason == "AVAILABLE", "default display with a provider")
        // Without a provider the engine's support alone is not availability.
        val noProvider = served.copy(provider = false)
        check(!noProvider.serves && !noProvider.available && noProvider.reason == "NO_CREDENTIAL_PROVIDER", "no provider")
        // A leased display never serves passkeys, with or without a provider.
        for (provider in listOf(true, false)) {
            val leased = served.copy(provider = provider, defaultDisplay = false)
            check(!leased.serves && !leased.available && leased.reason == "DISPLAY_UNSUPPORTED", "leased display, provider=$provider")
        }
        // A WebView that refused the setting reports it.
        val refused = served.copy(setupFailed = true)
        check(refused.serves && !refused.available && refused.reason == "SETUP_FAILED", "setup failed")
        check(served.copy(engine = false).reason == "ENGINE_UNSUPPORTED", "no engine support")
        val json = noProvider.json(0)
        check(!json.getBoolean("available") && json.getBoolean("engineSupported") && !json.getBoolean("credentialProvider") &&
            json.getInt("displayId") == 0, "capabilities detail: $json")
    }

    private fun searchStaysWhileFiltering() {
        check(surfTabSearchVisible(4, ""), "search shows from four tabs")
        check(!surfTabSearchVisible(3, ""), "no search below four tabs")
        // Four tabs, a search matching one, that one closed: three tabs and the query still active.
        check(surfTabSearchVisible(3, "match"), "the active search stays removable at three tabs")
        check(surfTabSearchVisible(0, "x"), "even with no tabs left")
        check(!surfTabSearchVisible(3, "  "), "a blank query is no search")
        check(!surfTabMatches(SurfTabFilter.All, "match", null, false, "Other", "https://other.example/"), "filter hides the rest")
        check(surfTabMatches(SurfTabFilter.All, "", null, false, "Other", "https://other.example/"), "a cleared search shows every tab")
    }

    private fun check(condition: Boolean, message: String) {
        checks++
        if (!condition) throw AssertionError(message)
    }

    private fun expectFailure(code: String, block: () -> Unit) {
        try {
            block()
        } catch (error: SurfError) {
            check(error.code == code, "expected $code, got ${error.code}: ${error.message}")
            return
        }
        throw AssertionError("expected $code")
    }
}

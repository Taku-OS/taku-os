package org.taku.surf

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.Executor

// Tab rules for hundreds of tabs: groups, cleanup, quotas, the sessions/list page budget,
// hibernation snapshots, the previews a tab grid decodes, and passkey availability. Kept free of
// Android so the host tests check the rules themselves (system/taku-surf/test-host.sh).

internal const val MAX_OWNER_SESSIONS = 500
internal const val MAX_AGENT_SESSIONS_PER_ALLOCATION = 32
internal const val MAX_EPHEMERAL_SESSIONS_PER_DISPLAY = 32
/** Sessions one ordinary app may hold open; apps never draw on the owner's 500. */
internal const val MAX_APP_SESSIONS_PER_UID = 32
/** Sessions every ordinary app together may hold open, including those whose app Surf forgot on restart. */
internal const val MAX_APP_SESSIONS_TOTAL = 128

// ---- Group identity ------------------------------------------------------------------------

/** The one identity of a group: names that differ only in case are the same group everywhere. */
internal fun surfGroupKey(name: String): String = name.lowercase(Locale.ROOT)

internal fun sameSurfGroup(group: String?, other: String?): Boolean =
    group != null && other != null && surfGroupKey(group) == surfGroupKey(other)

/** The spelling a group assignment takes: that of an existing group with the same identity, if any. */
internal fun canonicalSurfGroup(requested: String?, existing: Iterable<String?>): String? =
    requested?.let { name -> existing.firstOrNull { sameSurfGroup(it, name) } ?: name }

internal data class SurfGroupCount(val key: String, val name: String, val count: Int, val pinnedCount: Int)

/** Groups by identity, in first-seen order, named by their first-seen spelling. */
internal fun surfGroupCounts(tabs: Iterable<Pair<String?, Boolean>>): List<SurfGroupCount> {
    val counts = LinkedHashMap<String, SurfGroupCount>()
    for ((group, pinned) in tabs) {
        val name = group ?: continue
        val key = surfGroupKey(name)
        val previous = counts[key] ?: SurfGroupCount(key, name, 0, 0)
        counts[key] = previous.copy(count = previous.count + 1, pinnedCount = previous.pinnedCount + if (pinned) 1 else 0)
    }
    return counts.values.toList()
}

internal fun surfGroupsJson(counts: List<SurfGroupCount>): JSONArray = JSONArray().also { array ->
    counts.forEach { array.put(JSONObject().put("name", it.name).put("count", it.count).put("pinnedCount", it.pinnedCount)) }
}

/** The Tabs sheet's filter. Pinned is its own filter, never a group, whatever a group is named. */
internal sealed interface SurfTabFilter {
    object All : SurfTabFilter
    object Pinned : SurfTabFilter
    data class Group(val key: String) : SurfTabFilter
}

internal fun surfTabMatches(filter: SurfTabFilter, query: String, group: String?, pinned: Boolean, title: String?, url: String?): Boolean {
    val inFilter = when (filter) {
        SurfTabFilter.All -> true
        SurfTabFilter.Pinned -> pinned
        is SurfTabFilter.Group -> group != null && surfGroupKey(group) == filter.key
    }
    if (!inFilter) return false
    val needle = query.trim().lowercase(Locale.ROOT)
    if (needle.isEmpty()) return true
    return listOf(title, url, group).any { it.orEmpty().lowercase(Locale.ROOT).contains(needle) }
}

/** The Tabs sheet's search field: shown from four tabs, and always while a search is active so it can be cleared. */
internal fun surfTabSearchVisible(tabCount: Int, query: String): Boolean = tabCount >= 4 || query.isNotBlank()

// ---- Cleanup -------------------------------------------------------------------------------

/**
 * The duplicates `sessions/deduplicate` closes among [sessions] (already scoped). Tabs shown in
 * any window, the main display's current tab and pinned tabs ([protectedIds], [SurfSession.pinned])
 * are never closed: two windows on one address can hold different unsaved form contents. Recency
 * picks the one copy to keep only when no copy of that address is protected.
 */
internal fun surfDuplicatesToClose(sessions: List<SurfSession>, urlOf: (SurfSession) -> String?, protectedIds: Set<String>): Set<String> {
    val byUrl = LinkedHashMap<String, MutableList<SurfSession>>()
    for (session in sessions) {
        val url = urlOf(session)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
        byUrl.getOrPut(url) { ArrayList() }.add(session)
    }
    val close = LinkedHashSet<String>()
    for (copies in byUrl.values) {
        if (copies.size < 2) continue
        val (kept, open) = copies.partition { it.id in protectedIds || it.pinned }
        val fallback = if (kept.isEmpty()) open.maxByOrNull { it.usedAt } else null
        open.forEach { if (it !== fallback) close.add(it.id) }
    }
    return close
}

/** The sessions `sessions/closeGroup` closes: those of the group's identity, pinned ones only when asked. */
internal fun surfCloseGroupSelection(sessions: List<SurfSession>, scoped: (SurfSession) -> Boolean, group: String,
                                     includePinned: Boolean): List<SurfSession> =
    sessions.filter { scoped(it) && sameSurfGroup(it.group, group) && (includePinned || !it.pinned) }

/** The sessions `sessions/closeInactive` closes: unused since [cutoff] and shown in no window. */
internal fun surfCloseInactiveSelection(sessions: List<SurfSession>, scoped: (SurfSession) -> Boolean, cutoff: Long,
                                        shownIds: Set<String>, includePinned: Boolean): List<SurfSession> =
    sessions.filter { scoped(it) && it.id !in shownIds && it.usedAt < cutoff && (includePinned || !it.pinned) }

/** The sessions `sessions/list` returns before paging, in order. */
internal fun surfListSelection(sessions: List<SurfSession>, scoped: (SurfSession) -> Boolean, query: String, group: String?,
                               pinnedOnly: Boolean, urlOf: (SurfSession) -> String?): List<SurfSession> {
    val filter = if (pinnedOnly) SurfTabFilter.Pinned else SurfTabFilter.All
    return sessions.filter {
        scoped(it) && (group == null || sameSurfGroup(it.group, group)) &&
            surfTabMatches(filter, query, it.group, it.pinned, it.title, urlOf(it))
    }
}

// ---- Quotas --------------------------------------------------------------------------------

/** Whose capacity a session uses. Pools never draw on one another. */
internal fun surfSessionPool(session: SurfSession): String = when {
    session.agentAllocation != null -> "allocation:${session.agentAllocation}"
    session.ephemeralDisplayId != null -> "display:${session.ephemeralDisplayId}"
    session.creatorUid != null -> "app:${session.creatorUid}"
    // Surf forgets which app created a session when it restarts; it stays an app session.
    session.appCreated -> "app:forgotten"
    else -> "owner"
}

internal fun surfAppPool(pool: String): Boolean = pool.startsWith("app:")

/** Fails with SESSION_LIMIT when a new session in [pool] would exceed its capacity among [sessions]. */
internal fun surfRequireSessionCapacity(sessions: List<SurfSession>, pool: String) {
    val pools = sessions.map(::surfSessionPool)
    val inPool = pools.count { it == pool }
    when {
        pool == "owner" -> if (inPool >= MAX_OWNER_SESSIONS)
            surfFail("SESSION_LIMIT", "Close or deduplicate tabs before creating more than $MAX_OWNER_SESSIONS tabs")
        pool.startsWith("allocation:") -> if (inPool >= MAX_AGENT_SESSIONS_PER_ALLOCATION)
            surfFail("SESSION_LIMIT", "Agent allocation reached $MAX_AGENT_SESSIONS_PER_ALLOCATION open sessions")
        pool.startsWith("display:") -> if (inPool >= MAX_EPHEMERAL_SESSIONS_PER_DISPLAY)
            surfFail("SESSION_LIMIT", "Display reached $MAX_EPHEMERAL_SESSIONS_PER_DISPLAY open sessions")
        surfAppPool(pool) -> {
            if (inPool >= MAX_APP_SESSIONS_PER_UID) surfFail("SESSION_LIMIT", "This app reached $MAX_APP_SESSIONS_PER_UID open sessions")
            if (pools.count(::surfAppPool) >= MAX_APP_SESSIONS_TOTAL) {
                surfFail("SESSION_LIMIT", "Apps reached $MAX_APP_SESSIONS_TOTAL open sessions")
            }
        }
        else -> surfInvalid("Unknown session pool")
    }
}

/**
 * Disk bytes for tab previews and hibernation snapshots. Each ordinary app has its own allowance,
 * all apps together another, and everything an aggregate budget, so no caller's tabs can use up
 * the owner's storage. A write that does not fit is skipped: the tab keeps no preview, or reopens
 * from its last confirmed address instead of its saved history.
 */
internal class SurfStorageBudget(
    private val perAppBytes: Long = 24L * 1024 * 1024,
    private val allAppsBytes: Long = 64L * 1024 * 1024,
    private val totalBytes: Long = 384L * 1024 * 1024,
) {
    private data class Entry(val pool: String, val bytes: Long)
    private val entries = HashMap<String, Entry>()

    /** Reserves [bytes] for [file] of [sessionId] in [pool], replacing what that file held. */
    @Synchronized
    fun reserve(sessionId: String, file: String, pool: String, bytes: Long): Boolean {
        val key = "$sessionId/$file"
        val others = entries.filterKeys { it != key }.values
        if (others.sumOf { it.bytes } + bytes > totalBytes) return false
        if (surfAppPool(pool)) {
            if (others.filter { it.pool == pool }.sumOf { it.bytes } + bytes > perAppBytes) return false
            if (others.filter { surfAppPool(it.pool) }.sumOf { it.bytes } + bytes > allAppsBytes) return false
        }
        entries[key] = Entry(pool, bytes)
        return true
    }

    /** Records a file found on disk, whatever the limits, so later writes see the real usage. */
    @Synchronized
    fun record(sessionId: String, file: String, pool: String, bytes: Long) {
        entries["$sessionId/$file"] = Entry(pool, bytes)
    }

    @Synchronized
    fun release(sessionId: String, file: String) {
        entries.remove("$sessionId/$file")
    }

    @Synchronized
    fun releaseSession(sessionId: String) {
        entries.keys.removeAll { it.startsWith("$sessionId/") }
    }

    @Synchronized
    fun clear() = entries.clear()

    @Synchronized
    fun used(pool: String? = null): Long = entries.values.filter { pool == null || it.pool == pool }.sumOf { it.bytes }
}

// ---- sessions/list page --------------------------------------------------------------------

/** What SurfProvider adds around a result: `{"ok":true,"result":…}`. */
private const val SURF_ENVELOPE_CHARS = 32

/**
 * One page of `sessions/list`: [meta] (every field but the page itself, groups included) plus as
 * many of the [total] items from [offset] (at most [limit]) as fit under the provider's
 * [MAX_WIRE_CHARS] with the envelope. `hasMore` and `nextOffset` say where the next page starts,
 * so every session can be read whatever its URLs and groups.
 */
internal fun surfSessionsPage(meta: JSONObject, total: Int, offset: Int, limit: Int?, item: (Int) -> JSONObject): JSONObject {
    val end = if (limit == null) total else minOf(total.toLong(), offset.toLong() + limit).toInt()
    // Measured with the widest values the page fields take.
    meta.put("offset", offset).put("hasMore", false).put("nextOffset", Int.MAX_VALUE).put("sessions", JSONArray())
    var used = meta.toString().length + SURF_ENVELOPE_CHARS
    val page = JSONArray()
    var index = offset
    while (index < end) {
        val next = item(index)
        val cost = next.toString().length + 1
        if (used + cost > MAX_WIRE_CHARS) break
        page.put(next)
        used += cost
        index++
    }
    if (page.length() == 0 && index < end) surfFail("RESULT_TOO_LARGE", "A session does not fit in a Surf response")
    val hasMore = index < total
    return meta.put("sessions", page).put("hasMore", hasMore).putNullable("nextOffset", index.takeIf { hasMore })
}

// ---- Hibernation snapshots -----------------------------------------------------------------

/** The page a hibernated tab last loaded with a confirmed GET: its address and history index. */
internal data class SurfConfirmedGet(val url: String, val index: Int)

/** The confirmed GET of a settled load: the address it asked for with GET, if that is what committed. */
internal fun surfConfirmedGet(pendingGet: String?, committed: String?): String? = pendingGet?.takeIf { it == committed }

/**
 * What a restored tab may treat as a GET: the restored entry, only when the snapshot recorded that
 * very entry as the confirmed GET. A restored entry reached by a form submission stays unconfirmed,
 * so the session's recovery address remains the last confirmed GET.
 */
internal fun surfRestoredPendingGet(restoredUrl: String?, restoredIndex: Int, confirmed: SurfConfirmedGet?): String? =
    restoredUrl?.takeIf { confirmed != null && confirmed.url == it && confirmed.index == restoredIndex }

/**
 * Hibernation snapshots on disk, one file per session. Each carries the token of the generation it
 * belongs to; the session records the token of its one valid snapshot (`SurfSession.snapshot`) and
 * a read for any other token finds nothing, so an older snapshot never replaces newer navigation,
 * whether a later save failed, was too large, lost a rename or is still being written. A snapshot
 * is readable from the moment [save] returns: until its file is written, reads use the pending copy.
 */
internal class SurfSnapshotStore(
    private val dir: File,
    private val io: Executor,
    private val budget: SurfStorageBudget? = null,
    private val maxStateBytes: Int = MAX_SNAPSHOT_STATE_BYTES,
) {
    class Snapshot(val token: String, val confirmedGet: SurfConfirmedGet?, val state: ByteArray)

    private val pending = HashMap<String, Snapshot>()
    /** The current generation of each session this process saved or dropped; "" once dropped. */
    private val generations = HashMap<String, String>()

    /**
     * Invalidates every earlier snapshot of [key], then keeps [state] under [token] when it is
     * nonempty, at most [maxStateBytes] and fits [pool]'s budget. Returns whether it was kept: the
     * session records [token] only then.
     */
    fun save(key: String, token: String, confirmedGet: SurfConfirmedGet?, state: ByteArray?, pool: String): Boolean {
        val kept = state != null && state.isNotEmpty() && state.size <= maxStateBytes &&
            budget?.reserve(key, FILE, pool, state.size.toLong()) != false
        val snapshot = if (kept) Snapshot(token, confirmedGet, checkNotNull(state)) else null
        synchronized(pending) {
            generations[key] = token
            if (snapshot != null) pending[key] = snapshot else pending.remove(key)
        }
        if (!kept) budget?.release(key, FILE)
        io.execute {
            val target = File(dir, "$key.bin")
            val tmp = File(dir, "$key.bin.tmp")
            target.delete()
            if (snapshot != null) {
                val written = runCatching {
                    dir.mkdirs()
                    FileOutputStream(tmp).use { it.write(encode(snapshot)) }
                    if (!tmp.renameTo(target)) error("rename failed")
                }.isSuccess
                if (!written) {
                    tmp.delete()
                    target.delete()
                }
                synchronized(pending) { if (pending[key] === snapshot) pending.remove(key) }
            }
        }
        return kept
    }

    /** The snapshot of [key] saved under [token], or null when there is none for that generation. */
    fun read(key: String, token: String?): Snapshot? {
        if (token == null) return null
        synchronized(pending) {
            // A file of an earlier generation may still be waiting for deletion: it never counts.
            if (generations[key]?.let { it != token } == true) return null
            pending[key]
        }?.let { return it.takeIf { snapshot -> snapshot.token == token } }
        val file = File(dir, "$key.bin")
        if (!file.isFile || file.length() <= 0L || file.length() > maxStateBytes + MAX_HEADER_BYTES) return null
        val snapshot = runCatching { decode(file.readBytes()) }.getOrNull() ?: return null
        return snapshot.takeIf { it.token == token }
    }

    fun delete(key: String) {
        synchronized(pending) {
            pending.remove(key)
            generations[key] = ""
        }
        budget?.release(key, FILE)
        io.execute { File(dir, "$key.bin").delete(); File(dir, "$key.bin.tmp").delete() }
    }

    fun clear() {
        synchronized(pending) {
            pending.clear()
            generations.replaceAll { _, _ -> "" }
        }
        io.execute { dir.listFiles()?.forEach { it.delete() } }
    }

    private fun encode(snapshot: Snapshot): ByteArray = ByteArrayOutputStream(snapshot.state.size + 256).also { bytes ->
        DataOutputStream(bytes).use { out ->
            out.writeInt(MAGIC)
            out.writeUTF(snapshot.token)
            out.writeUTF(snapshot.confirmedGet?.url.orEmpty())
            out.writeInt(snapshot.confirmedGet?.index ?: -1)
            out.writeInt(snapshot.state.size)
            out.write(snapshot.state)
        }
    }.toByteArray()

    private fun decode(bytes: ByteArray): Snapshot? = DataInputStream(bytes.inputStream()).use { input ->
        if (input.readInt() != MAGIC) return null
        val token = input.readUTF()
        val url = input.readUTF()
        val index = input.readInt()
        val size = input.readInt()
        if (size <= 0 || size > maxStateBytes) return null
        val state = ByteArray(size).also(input::readFully)
        if (input.read() != -1) return null
        Snapshot(token, if (url.isEmpty() || index < 0) null else SurfConfirmedGet(url, index), state)
    }

    companion object {
        const val FILE = "state"
        const val MAX_SNAPSHOT_STATE_BYTES = 256 * 1024
        private const val MAX_HEADER_BYTES = 32 * 1024
        private const val MAGIC = 0x54535331 // "TSS1"
    }
}

// ---- Tab grid previews ---------------------------------------------------------------------

/**
 * Which previews the Tabs grid holds. The list carries no images; the grid binds a decoded preview
 * only to cards on screen (at most [maxBound], the size of the RAM cache) and releases it when the
 * card leaves the screen, so hundreds of saved previews never load at once.
 */
internal class SurfPreviewPlanner(private val maxBound: Int) {
    data class Plan(val load: List<String>, val release: List<String>)

    private val bound = LinkedHashSet<String>()

    val boundIds: Set<String> get() = bound.toSet()

    /** The cards now on screen, in order: which previews to decode and which to drop. */
    fun update(visible: List<String>): Plan {
        val wanted = LinkedHashSet<String>()
        for (id in visible) {
            if (wanted.size >= maxBound) break
            wanted.add(id)
        }
        val release = bound.filter { it !in wanted }
        val load = wanted.filter { it !in bound }
        bound.clear()
        bound.addAll(wanted)
        return Plan(load, release)
    }

    /** The grid was rebuilt or closed: every bound preview is dropped. */
    fun clear(): List<String> = bound.toList().also { bound.clear() }
}

/**
 * The rows of a grid whose vertical bounds are [rows] (top inclusive, bottom exclusive) that show
 * in the viewport [top]..[bottom], plus [margin] rows on each side so a short scroll finds them ready.
 */
internal fun surfVisibleRows(rows: List<IntRange>, top: Int, bottom: Int, margin: Int = 1): IntRange {
    val first = rows.indexOfFirst { it.last >= top }
    val last = rows.indexOfLast { it.first < bottom }
    if (first < 0 || last < first || bottom <= top) return IntRange.EMPTY
    return maxOf(0, first - margin)..minOf(rows.size - 1, last + margin)
}

// ---- Passkeys ------------------------------------------------------------------------------

/**
 * Passkeys (WebAuthn) for a display. Surf serves them, as a browser, only on the phone's own
 * display, where this WebView passes WebAuthn to Credential Manager ([engine]) and a credential
 * provider is installed ([provider]), and only once a WebView there accepted the setting
 * ([setupFailed] false). Everywhere else it hides WebAuthn from pages so they offer their other
 * sign-in methods instead of a passkey step that cannot succeed.
 */
internal data class SurfWebAuthnStatus(val engine: Boolean, val provider: Boolean, val defaultDisplay: Boolean, val setupFailed: Boolean) {
    /** Whether a new WebView on the display should be set up to serve passkeys. */
    val serves: Boolean get() = engine && provider && defaultDisplay

    val available: Boolean get() = serves && !setupFailed

    val reason: String get() = when {
        !engine -> "ENGINE_UNSUPPORTED"
        !defaultDisplay -> "DISPLAY_UNSUPPORTED"
        !provider -> "NO_CREDENTIAL_PROVIDER"
        setupFailed -> "SETUP_FAILED"
        else -> "AVAILABLE"
    }

    fun json(displayId: Int): JSONObject = JSONObject().put("available", available).put("engineSupported", engine)
        .put("credentialProvider", provider).put("displayId", displayId).put("reason", reason)
}

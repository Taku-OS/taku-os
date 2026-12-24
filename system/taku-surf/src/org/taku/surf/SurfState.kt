package org.taku.surf

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.FileNotFoundException
import java.net.IDN
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

internal class SurfError(val code: String, message: String) : RuntimeException(message)
internal typealias SurfReply = (Result<JSONObject>) -> Unit

internal fun surfFail(code: String, message: String): Nothing = throw SurfError(code, message)
internal fun surfInvalid(message: String): Nothing = surfFail("INVALID_ARGUMENT", message)
internal fun newSurfId(): String = UUID.randomUUID().toString()

/** The largest argument or reply text the provider carries. */
internal const val MAX_WIRE_CHARS = 384 * 1024

internal fun JSONObject.fields(vararg allowed: String) {
    if (keys().asSequence().any { it !in allowed }) surfInvalid("Unexpected argument")
}

internal fun JSONObject.string(key: String): String = (opt(key) as? String)
    ?.takeIf { it.isNotEmpty() } ?: surfInvalid("$key must be a nonempty string")

internal fun JSONObject.objectArg(key: String): JSONObject =
    optJSONObject(key) ?: surfInvalid("$key must be an object")

internal fun JSONObject.natural(key: String): Long {
    val value = opt(key)
    if (value !is Int && value !is Long) surfInvalid("$key must be a nonnegative integer")
    return (value as Number).toLong().also {
        if (it < 0) surfInvalid("$key must be a nonnegative integer")
    }
}

internal fun JSONObject.putNullable(key: String, value: Any?): JSONObject =
    put(key, value ?: JSONObject.NULL)

internal fun parseSurfArgs(text: String?): JSONObject {
    if (text == null) return JSONObject()
    if (text.length > MAX_WIRE_CHARS) surfInvalid("Arguments are too large")
    return try {
        val tokens = JSONTokener(text)
        val value = tokens.nextValue() as? JSONObject ?: surfInvalid("Arguments must be an object")
        if (tokens.nextClean() != '\u0000') surfInvalid("Unexpected text after arguments")
        value
    } catch (_: org.json.JSONException) {
        surfInvalid("Arguments must be a JSON object")
    }
}

private val explicitWebScheme = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")
private const val URI_TAIL_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~:/?#@!$&'()*+,;="
private val registryHost = Regex("^[a-z0-9_-]+(\\.[a-z0-9_-]+)*\\.?$")
private val bracketedHost = Regex("^\\[[0-9a-fA-F:.]+](:\\d{1,5})?$")
private val localName = Regex("^[a-zA-Z][a-zA-Z0-9-]*$")
private val portSuffix = Regex("^:\\d{1,5}$")
private val ipv4Prefix = Regex("^\\d{1,3}(\\.\\d{1,3}){3}(:\\d+)?(/.*)?$")

/**
 * Percent-encodes what browsers accept after the authority but java.net.URI rejects (`|`, `{`,
 * `}`, `^`, `` ` ``, `"`, `<`, `>`, `[`, `]`, non-ASCII, a second `#`, a `%` not starting an escape), so such
 * links stay navigable instead of being dropped.
 */
private fun escapeUriTail(value: String): String {
    val authority = value.indexOf("://").takeIf { it >= 0 }?.plus(3) ?: return value
    val tail = value.indexOfAny(charArrayOf('/', '?', '#'), authority).takeIf { it >= 0 } ?: return value
    val out = StringBuilder(value.length + 16).append(value, 0, tail)
    var index = tail
    var fragment = false
    while (index < value.length) {
        val point = value.codePointAt(index)
        val width = Character.charCount(point)
        val c = value[index]
        when {
            c == '#' && fragment -> out.append("%23")
            c == '#' -> { fragment = true; out.append(c) }
            c == '%' && index + 2 < value.length && value[index + 1].digitToIntOrNull(16) != null &&
                value[index + 2].digitToIntOrNull(16) != null -> out.append(c)
            width == 1 && c in URI_TAIL_CHARS -> out.append(c)
            else -> String(Character.toChars(point)).toByteArray(Charsets.UTF_8).forEach {
                out.append('%').append("0123456789ABCDEF"[(it.toInt() shr 4) and 0xf]).append("0123456789ABCDEF"[it.toInt() and 0xf])
            }
        }
        index += width
    }
    return out.toString()
}

internal fun surfUrl(input: String, allowBareHost: Boolean = true): String {
    val value = input.trim()
    if (value.isEmpty() || value.length > 8192 || value.any { it <= ' ' || it == '\u007f' || it == '\\' }) {
        surfInvalid("Enter a valid HTTP or HTTPS URL")
    }
    val withScheme = escapeUriTail(if (allowBareHost && !explicitWebScheme.containsMatchIn(value)) "https://$value" else value)
    val urlError = "Enter a valid HTTP or HTTPS URL"
    val uri = try { URI(withScheme) } catch (_: java.net.URISyntaxException) { surfInvalid(urlError) }
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    if (scheme != "https" && scheme != "http") surfInvalid(urlError)
    val authority = uri.rawAuthority ?: surfInvalid(urlError)
    if (authority.contains('@') || authority.contains('%')) surfInvalid(urlError)
    val host: String
    val rawPort: Int
    if (uri.host != null) {
        host = uri.host.lowercase(Locale.ROOT)
        rawPort = uri.port
    } else {
        // A registry-based authority: an IDN or a name java.net.URI won't treat as a server, such
        // as one with `_` (my_host.example.com), which browsers open.
        val name = authority.substringBefore(':')
        val portText = authority.substring(name.length).removePrefix(":")
        val ascii = try { IDN.toASCII(name).lowercase(Locale.ROOT) } catch (_: IllegalArgumentException) {
            surfInvalid(urlError)
        }
        if (ascii.isEmpty() || ascii.length > 253 || !registryHost.matches(ascii)) surfInvalid(urlError)
        if (portText.isNotEmpty() && !portText.all { it in '0'..'9' } || portText.length > 5) surfInvalid(urlError)
        host = ascii
        rawPort = portText.toIntOrNull() ?: -1
    }
    if (rawPort == 0 || rawPort > 65535) surfInvalid(urlError)
    val port = rawPort.takeUnless { it == -1 || scheme == "https" && it == 443 || scheme == "http" && it == 80 }
    val normalized = buildString {
        append(scheme).append("://").append(host)
        if (port != null) append(':').append(port)
        append(uri.rawPath.ifEmpty { "/" })
        uri.rawQuery?.let { append('?').append(it) }
        uri.rawFragment?.let { append('#').append(it) }
    }
    return URI(normalized).toASCIIString()
}

internal fun httpSurfUrl(input: String?): String? = if (input == null) null else try {
    surfUrl(input, allowBareHost = false)
} catch (_: SurfError) {
    null
}

internal enum class SurfSearchEngine(val id: String, val label: String, val template: String) {
    GOOGLE("google", "Google", "https://www.google.com/search?q=%s"),
    DUCKDUCKGO("duckduckgo", "DuckDuckGo", "https://duckduckgo.com/?q=%s"),
    BING("bing", "Bing", "https://www.bing.com/search?q=%s"),
    KAGI("kagi", "Kagi", "https://kagi.com/search?q=%s");

    fun searchUrl(query: String): String =
        template.replace("%s", URLEncoder.encode(query.trim(), "UTF-8"))

    companion object {
        fun fromId(id: String?): SurfSearchEngine =
            entries.firstOrNull { it.id == id?.lowercase(Locale.ROOT) } ?: GOOGLE
    }
}

internal fun looksLikeUrlInput(raw: String): Boolean {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed.any { it <= ' ' }) return false
    if (explicitWebScheme.containsMatchIn(trimmed)) return true
    val lower = trimmed.lowercase(Locale.ROOT)
    if (lower == "localhost" || lower.startsWith("localhost:") || lower.startsWith("localhost/")) return true
    if (ipv4Prefix.matches(trimmed)) return true
    val authority = trimmed.substringBefore('/').substringBefore('?').substringBefore('#')
    if (bracketedHost.matches(authority)) return true
    val hostOnly = authority.substringBefore(':')
    // A port or a path marks an address even for a one-word name on the local network, such as
    // nas:8080 or intranet/wiki. Searching for those would send the name to the search engine.
    if (localName.matches(hostOnly) && (portSuffix.matches(authority.substring(hostOnly.length)) || '/' in trimmed)) return true
    val last = hostOnly.substringAfterLast('.')
    // No top-level domain is all digits, so 3.14 is a query.
    return '.' in hostOnly && !hostOnly.startsWith('.') && !hostOnly.endsWith('.') &&
        last.length >= 2 && last.any { it.isLetter() }
}

internal fun resolveOmniboxInput(raw: String, engineId: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) surfInvalid("Enter a search query or website address")
    if (looksLikeUrlInput(trimmed)) {
        try {
            return surfUrl(trimmed, allowBareHost = true)
        } catch (_: SurfError) {
            if (explicitWebScheme.containsMatchIn(trimmed)) throw SurfError("INVALID_ARGUMENT", "Enter a valid HTTP or HTTPS URL")
        }
    }
    return SurfSearchEngine.fromId(engineId).searchUrl(trimmed)
}

internal fun validateUserAgent(value: Any?): String? {
    if (value == JSONObject.NULL) return null
    val override = (value as? String)?.trim(' ')
    if (override == null || override.length !in 1..512 || override.any { it !in ' '..'~' }) {
        surfInvalid("User-Agent must be 1 to 512 printable ASCII characters")
    }
    return override
}

internal fun validateSearchEngine(value: Any?): String {
    if (value == JSONObject.NULL) return SurfSearchEngine.GOOGLE.id
    val id = (value as? String)?.trim()?.lowercase(Locale.ROOT)
    val engine = SurfSearchEngine.entries.firstOrNull { it.id == id }
        ?: surfInvalid("searchEngine must be one of: google, duckduckgo, bing, kagi")
    return engine.id
}

internal fun validateDesktopMode(value: Any?): Boolean {
    if (value !is Boolean) surfInvalid("desktopMode must be a boolean")
    return value
}

internal fun validateTextZoom(value: Any?): Int {
    if (value !is Int && value !is Long) surfInvalid("textZoom must be an integer between 75 and 175")
    val zoom = (value as Number).toInt()
    if (zoom !in 75..175) surfInvalid("textZoom must be an integer between 75 and 175")
    return zoom
}

internal fun validateGroupName(value: Any?): String? {
    if (value == null || value == JSONObject.NULL) return null
    val raw = (value as? String)?.trim() ?: surfInvalid("group must be a string or null")
    if (raw.isEmpty()) return null
    if (raw.length > 40 || raw.any { it < ' ' }) surfInvalid("group must be 1 to 40 printable characters")
    return raw
}

internal data class SurfBookmark(
    val id: String,
    val url: String,
    val title: String,
    val createdAt: Long,
) {
    fun json(): JSONObject = JSONObject()
        .put("bookmarkId", id)
        .put("url", url)
        .put("title", title)
        .put("createdAt", createdAt)
}

internal data class SurfHistoryEntry(
    val id: String,
    val url: String,
    val title: String,
    val visitedAt: Long,
) {
    fun json(): JSONObject = JSONObject()
        .put("historyId", id)
        .put("url", url)
        .put("title", title)
        .put("visitedAt", visitedAt)
}

internal data class SurfSession(
    val id: String,
    val recoverableUrl: String?,
    val initialUrl: String?,
    val title: String?,
    val usedAt: Long,
    val webAppId: String?,
    val browserChrome: Boolean,
    /** The BScreen allocation whose agent created this session, until that allocation ends. */
    val agentAllocation: String? = null,
    /** Non-default display ID for ephemeral BScreen UI sessions (e.g. standalone Shortcuts). */
    val ephemeralDisplayId: Int? = null,
    /**
     * The ordinary app that created this session, the only app that reaches it. Not saved: Android
     * can give a removed app's UID to another app, so after a restart only trusted callers reach it.
     */
    val creatorUid: Int? = null,
    /** Optional workspace/tab group name (e.g., "Research", "Shopping"). */
    val group: String? = null,
    /** Whether this tab is pinned (protected from accidental bulk cleanup). */
    val pinned: Boolean = false,
    /**
     * The token of the one hibernation snapshot this session may restore ([SurfSnapshotStore]).
     * Cleared when the tab goes live again, so a snapshot never outlives the navigation after it.
     */
    val snapshot: String? = null,
    /** Created by an ordinary app: it keeps using the apps' capacity after Surf forgets [creatorUid]. */
    val appCreated: Boolean = creatorUid != null,
)

internal data class SurfState(
    val override: String? = null,
    val sessions: List<SurfSession> = emptyList(),
    val activeId: String? = null,
    val searchEngine: String = SurfSearchEngine.GOOGLE.id,
    val desktopMode: Boolean = false,
    val textZoom: Int = 100,
    val bookmarks: List<SurfBookmark> = emptyList(),
    val history: List<SurfHistoryEntry> = emptyList(),
)

internal class SurfStore(context: Context, private val main: Handler = Handler(Looper.getMainLooper())) {
    private val file by lazy { AtomicFile(File(context.filesDir, "surf-state.json")) }
    private val worker = Executors.newSingleThreadExecutor()

    fun read(callback: (Result<SurfState>) -> Unit) {
        worker.execute {
            val result = runCatching {
                val root = try {
                    JSONObject(file.readFully().toString(Charsets.UTF_8))
                } catch (_: FileNotFoundException) {
                    return@runCatching SurfState()
                }
                val sessions = root.optJSONArray("sessions") ?: JSONArray()
                val parsed = List(sessions.length()) { index ->
                    val value = sessions.getJSONObject(index)
                    if (value.optBoolean("ephemeral", false)) return@List null
                    SurfSession(
                        value.getString("sessionId"), value.nullableString("recoverableUrl"),
                        value.nullableString("initialUrl"),
                        value.nullableString("title"), value.getLong("usedAt"),
                        value.nullableString("webAppId"), value.optBoolean("browserChrome"),
                        value.nullableString("agentAllocationId"),
                        group = value.nullableString("group")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 40 },
                        pinned = value.optBoolean("pinned", false),
                        snapshot = value.nullableString("webStateToken"),
                        appCreated = value.optBoolean("appCreated", false),
                    )
                }.filterNotNull()
                val rawActive = root.nullableString("activeSessionId")
                val active = rawActive?.takeIf { id -> parsed.any { it.id == id } }
                    ?: parsed.maxByOrNull { it.usedAt }?.id
                val searchEngine = SurfSearchEngine.fromId(root.nullableString("searchEngine")).id
                val desktopMode = root.optBoolean("desktopMode", false)
                val textZoom = root.optInt("textZoom", 100).coerceIn(75, 175)
                val bookmarksArr = root.optJSONArray("bookmarks") ?: JSONArray()
                val bookmarks = List(bookmarksArr.length()) { index ->
                    val item = bookmarksArr.optJSONObject(index) ?: return@List null
                    val id = item.nullableString("bookmarkId") ?: return@List null
                    val url = item.nullableString("url") ?: return@List null
                    val title = item.nullableString("title") ?: url
                    SurfBookmark(id, url, title, item.optLong("createdAt", 0L))
                }.filterNotNull()
                val historyArr = root.optJSONArray("history") ?: JSONArray()
                val history = List(historyArr.length()) { index ->
                    val item = historyArr.optJSONObject(index) ?: return@List null
                    val id = item.nullableString("historyId") ?: return@List null
                    val url = item.nullableString("url") ?: return@List null
                    val title = item.nullableString("title") ?: url
                    SurfHistoryEntry(id, url, title, item.optLong("visitedAt", 0L))
                }.filterNotNull()
                SurfState(
                    override = root.nullableString("userAgentOverride"),
                    sessions = parsed,
                    activeId = active,
                    searchEngine = searchEngine,
                    desktopMode = desktopMode,
                    textZoom = textZoom,
                    bookmarks = bookmarks,
                    history = history,
                )
            }
            main.post { callback(result) }
        }
    }

    fun write(state: SurfState, callback: (Result<Unit>) -> Unit) {
        worker.execute {
            val result = runCatching {
                val sessions = JSONArray()
                state.sessions.forEach {
                    sessions.put(JSONObject().put("sessionId", it.id)
                        .putNullable("recoverableUrl", it.recoverableUrl).putNullable("initialUrl", it.initialUrl)
                        .putNullable("title", it.title)
                        .put("usedAt", it.usedAt).putNullable("webAppId", it.webAppId)
                        .put("browserChrome", it.browserChrome).putNullable("agentAllocationId", it.agentAllocation)
                        .put("ephemeral", it.ephemeralDisplayId != null)
                        .putNullable("group", it.group)
                        .put("pinned", it.pinned)
                        .putNullable("webStateToken", it.snapshot)
                        .put("appCreated", it.appCreated || it.creatorUid != null))
                }
                val bookmarks = JSONArray()
                state.bookmarks.forEach { bookmarks.put(it.json()) }
                val history = JSONArray()
                state.history.forEach { history.put(it.json()) }
                val bytes = JSONObject()
                    .putNullable("userAgentOverride", state.override)
                    .putNullable("activeSessionId", state.activeId)
                    .put("searchEngine", state.searchEngine)
                    .put("desktopMode", state.desktopMode)
                    .put("textZoom", state.textZoom)
                    .put("sessions", sessions)
                    .put("bookmarks", bookmarks)
                    .put("history", history)
                    .toString().toByteArray(Charsets.UTF_8)
                val stream = file.startWrite()
                try {
                    stream.write(bytes)
                    file.finishWrite(stream)
                } catch (error: Exception) {
                    file.failWrite(stream)
                    throw error
                }
            }
            main.post { callback(result) }
        }
    }

    private fun JSONObject.nullableString(key: String): String? = opt(key) as? String
}

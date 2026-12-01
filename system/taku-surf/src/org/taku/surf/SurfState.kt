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
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

internal class SurfError(val code: String, message: String) : RuntimeException(message)
internal typealias SurfReply = (Result<JSONObject>) -> Unit

internal fun surfFail(code: String, message: String): Nothing = throw SurfError(code, message)
internal fun surfInvalid(message: String): Nothing = surfFail("INVALID_ARGUMENT", message)
internal fun newSurfId(): String = UUID.randomUUID().toString()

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
    if (text.length > SurfProvider.MAX_WIRE_CHARS) surfInvalid("Arguments are too large")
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

internal fun surfUrl(input: String, allowBareHost: Boolean = true): String {
    val value = input.trim()
    if (value.isEmpty() || value.length > 8192 || value.any { it <= ' ' || it == '\u007f' || it == '\\' }) {
        surfInvalid("Enter a valid HTTP or HTTPS URL")
    }
    val withScheme = if (allowBareHost && !explicitWebScheme.containsMatchIn(value)) "https://$value" else value
    val urlError = "Enter a valid HTTP or HTTPS URL"
    val uri = try { URI(withScheme) } catch (_: java.net.URISyntaxException) { surfInvalid(urlError) }
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    if (scheme != "https" && scheme != "http") surfInvalid(urlError)
    val authority = uri.rawAuthority ?: surfInvalid(urlError)
    if (authority.contains('@') || authority.contains('%')) surfInvalid(urlError)
    val parsed = if (uri.host != null) uri else {
        val name = authority.substringBefore(':')
        val ascii = try { IDN.toASCII(name, IDN.USE_STD3_ASCII_RULES) } catch (_: IllegalArgumentException) {
            surfInvalid(urlError)
        }
        try { URI("$scheme://$ascii${authority.substring(name.length)}") } catch (_: java.net.URISyntaxException) {
            surfInvalid(urlError)
        }
    }
    val host = parsed.host?.lowercase(Locale.ROOT) ?: surfInvalid(urlError)
    if (parsed.port == 0 || parsed.port > 65535) surfInvalid(urlError)
    val port = parsed.port.takeUnless { it == -1 || scheme == "https" && it == 443 || scheme == "http" && it == 80 }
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

internal fun validateUserAgent(value: Any?): String? {
    if (value == JSONObject.NULL) return null
    val override = (value as? String)?.trim(' ')
    if (override == null || override.length !in 1..512 || override.any { it !in ' '..'~' }) {
        surfInvalid("User-Agent must be 1 to 512 printable ASCII characters")
    }
    return override
}

internal data class SurfSession(
    val id: String,
    val recoverableUrl: String?,
    val initialUrl: String?,
    val title: String?,
    val usedAt: Long,
    val webAppId: String?,
    val browserChrome: Boolean,
)

internal data class SurfState(
    val override: String? = null,
    val sessions: List<SurfSession> = emptyList(),
    val activeId: String? = null,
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
                val sessions = root.getJSONArray("sessions")
                SurfState(
                    root.nullableString("userAgentOverride"),
                    List(sessions.length()) { index ->
                        val value = sessions.getJSONObject(index)
                        SurfSession(
                            value.getString("sessionId"), value.nullableString("recoverableUrl"),
                            value.nullableString("initialUrl"),
                            value.nullableString("title"), value.getLong("usedAt"),
                            value.nullableString("webAppId"), value.optBoolean("browserChrome"),
                        )
                    },
                    root.nullableString("activeSessionId"),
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
                        .put("browserChrome", it.browserChrome))
                }
                val bytes = JSONObject().putNullable("userAgentOverride", state.override)
                    .putNullable("activeSessionId", state.activeId).put("sessions", sessions)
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

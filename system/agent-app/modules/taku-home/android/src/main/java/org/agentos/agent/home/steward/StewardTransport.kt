package org.agentos.agent.home.steward

import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.TimeUnit

internal interface StewardTransport {
  val identity: String
  fun request(method: String, path: String, body: String?, timeoutMs: Long, authenticated: Boolean = true): String
  fun events(lastEventId: String?, run: StewardCall, onOpen: () -> Unit, onChunk: (String) -> Unit)
  fun media(path: String, output: OutputStream)
}

/** Cancels a stream even while account/session setup is in flight. */
internal class StewardCall {
  private var call: Call? = null
  private var cancelled = false
  @Synchronized fun bind(call: Call) {
    if (cancelled) call.cancel()
    this.call = call
  }
  @Synchronized fun cancel() { cancelled = true; call?.cancel() }
}

internal object StewardHttp {
  val client = OkHttpClient.Builder().cookieJar(CookieJar.NO_COOKIES)
    .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
    .connectTimeout(4, TimeUnit.SECONDS).readTimeout(35, TimeUnit.SECONDS).build()
  private val json = "application/json; charset=utf-8".toMediaType()

  fun oneShotJson(data: String): RequestBody = object : RequestBody() {
    private val bytes = data.toByteArray(Charsets.UTF_8)
    override fun contentType() = json
    override fun contentLength() = bytes.size.toLong()
    override fun isOneShot() = true
    override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
  }
  private const val maxPayload = 8L * 1024 * 1024

  fun bytes(response: Response): ByteArray {
    val source = response.body?.source() ?: return ByteArray(0)
    if (source.request(maxPayload + 1)) throw StewardBridge.BridgeException("RESPONSE_TOO_LARGE")
    return source.readByteArray()
  }

  fun objectBody(response: Response): String = bytes(response).toString(Charsets.UTF_8).ifBlank { "{}" }

  fun requireSuccess(response: Response, fallback: String) {
    if (response.isSuccessful) return
    val json = runCatching { JSONObject(objectBody(response)) }.getOrElse { JSONObject() }
    val raw = json.opt("error")
    val gate = raw is String && raw in RelaySessionStore.gateErrors
    val code = (raw as? JSONObject)?.optString("code") ?: if (gate) raw as String else json.optString("code")
    val safe = code.takeIf { Regex("[A-Z][A-Z0-9_]{1,79}").matches(it) }
      ?: if (response.code in 401..403) "UNAUTHORIZED" else "HTTP_${response.code}"
    val message = if (!gate && fallback == "steward") {
      ((raw as? JSONObject)?.opt("message") as? String ?: raw as? String)
        ?.takeIf { it.length <= 320 && it.none(Char::isISOControl) }
    } else null
    throw StewardBridge.BridgeException(safe, response.code, if (gate) "gate" else fallback, publicMessage = message ?: safe)
  }

  fun target(url: HttpUrl): String = url.encodedPath + (url.encodedQuery?.let { "?$it" } ?: "")
}

internal abstract class HttpBridgeTransport(
  final override val identity: String,
  private val origin: HttpUrl,
  private val token: String?,
  private val authHeader: String,
) : StewardTransport {
  protected open fun authorize(builder: Request.Builder, method: String, url: HttpUrl) {}
  protected open fun <T> execute(call: Call, consume: (Response) -> T): T = call.execute().use(consume)
  protected open fun renewStream(call: Call): AutoCloseable = AutoCloseable {}

  // The Go Gate reconstructs HTU from the decoded path. Steward IDs use a constrained
  // ASCII alphabet. Keep ':' and '@' literal so Gate and the Bridge see the signed path.
  private fun requestFor(method: String, path: String, body: String?, authenticated: Boolean): Request.Builder {
    val canonical = path.replace("%3A", ":", ignoreCase = true).replace("%40", "@", ignoreCase = true)
    require(canonical.startsWith("/api/"))
    val url = (origin.toString().trimEnd('/') + canonical).toHttpUrl()
    require(StewardHttp.target(url) == canonical && url.fragment == null)
    val payload = body ?: if (method == "DELETE") "" else null
    val builder = Request.Builder().url(url).method(method, payload?.let(StewardHttp::oneShotJson))
    if (authenticated) {
      val secret = token ?: throw StewardBridge.BridgeException("NOT_PAIRED")
      builder.header(authHeader, BridgeAuth.authorization(secret, method, StewardHttp.target(url), body.orEmpty()))
    }
    authorize(builder, method, url)
    return builder
  }

  override fun request(method: String, path: String, body: String?, timeoutMs: Long, authenticated: Boolean): String {
    val request = requestFor(method, path, body, authenticated).header("Accept", "application/json").build()
    val call = StewardHttp.client.newCall(request)
    call.timeout().timeout(timeoutMs.coerceIn(1000, 30_000), TimeUnit.MILLISECONDS)
    return execute(call) {
      StewardHttp.requireSuccess(it, "steward")
      StewardHttp.objectBody(it)
    }
  }

  override fun events(lastEventId: String?, run: StewardCall, onOpen: () -> Unit, onChunk: (String) -> Unit) {
    val request = requestFor("GET", "/api/events", null, true)
      .header("Accept", "text/event-stream").header("Cache-Control", "no-cache")
    if (!lastEventId.isNullOrEmpty() && lastEventId.length <= 320 && lastEventId.all { it in ' '..'~' }) {
      request.header("Last-Event-ID", lastEventId)
    }
    val call = StewardHttp.client.newCall(request.build())
    run.bind(call)
    execute(call) { response ->
      StewardHttp.requireSuccess(response, "steward")
      if (!response.header("Content-Type").orEmpty().startsWith("text/event-stream")) {
        throw StewardBridge.BridgeException("INVALID_RESPONSE")
      }
      val reader = response.body?.charStream() ?: throw IOException("MISSING_STREAM")
      val chars = CharArray(4096)
      renewStream(call).use {
        onOpen()
        while (true) {
          val n = reader.read(chars)
          if (n < 0) break
          onChunk(String(chars, 0, n))
        }
      }
    }
  }

  override fun media(path: String, output: OutputStream) {
    val call = StewardHttp.client.newCall(requestFor("GET", path, null, true).build())
    call.timeout().timeout(15, TimeUnit.SECONDS)
    execute(call) { response ->
      StewardHttp.requireSuccess(response, "steward")
      if (response.body?.contentType()?.type != "image") throw IOException("INVALID_MEDIA")
      output.write(StewardHttp.bytes(response))
    }
  }
}

internal class DirectBridgeTransport(origin: HttpUrl, token: String?) :
  HttpBridgeTransport(origin.toString(), origin, token, "Authorization")

internal class RelayBridgeTransport(
  private val sessions: RelaySessionStore,
  private val route: RelaySessionStore.Route,
  token: String?,
) : HttpBridgeTransport(route.identity, route.origin, token, "Steward-Authorization") {
  override fun authorize(builder: Request.Builder, method: String, url: HttpUrl) =
    sessions.authorize(route, builder, method, url)

  override fun <T> execute(call: Call, consume: (Response) -> T): T {
    try { return sessions.execute(route, call, consume) }
    catch (failure: StewardBridge.BridgeException) {
      if (failure.source == "gate" && failure.code == "ERR_UNAUTHORIZED") sessions.rejectSession(route)
      throw failure
    }
  }

  override fun renewStream(call: Call): AutoCloseable = sessions.rotateOnRenewal(route, call)
}

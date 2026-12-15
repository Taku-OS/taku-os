package org.agentos.agent.home.steward

import android.content.Context
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.agentos.agent.home.assistant.AgentGateway
import org.agentos.agent.home.assistant.GatewayException
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** A synchronized cache with one producer per key. Network work never holds the cache lock. */
internal class RelayFlights<K, V> {
  private val cache = mutableMapOf<K, V>()
  private val flights = mutableMapOf<K, CompletableFuture<V>>()

  fun obtain(key: K, usable: (V) -> Boolean, load: (V?) -> V): V {
    val (existing, pending, owner) = synchronized(this) {
      val value = cache[key]
      if (value != null && usable(value)) return value
      val flight = flights[key]
      if (flight != null) Triple(value, flight, false)
      else Triple(value, CompletableFuture<V>().also { flights[key] = it }, true)
    }
    if (owner) {
      try {
        val value = load(existing)
        synchronized(this) {
          if (flights[key] === pending) {
            cache[key] = value
            flights.remove(key)
            pending.complete(value)
          }
        }
      } catch (e: Exception) {
        synchronized(this) {
          if (flights[key] === pending) flights.remove(key)
          pending.completeExceptionally(e)
        }
      }
    }
    return try { pending.get() } catch (e: ExecutionException) { throw e.cause ?: e }
  }

  @Synchronized fun get(key: K): V? = cache[key]

  @Synchronized fun removeWhere(predicate: (K) -> Boolean) {
    cache.keys.removeAll(predicate)
    val stale = flights.keys.filter(predicate)
    for (key in stale) flights.remove(key)?.completeExceptionally(StewardBridge.BridgeException("ERR_SESSION_REPLACED"))
  }
}

internal class RelaySessionStore(
  private val context: Context,
  private val invalidate: (Account?) -> Unit,
  private val elapsed: () -> Long = SystemClock::elapsedRealtime,
) {
  data class Account(val scope: String, val generation: String, val environment: String)
  data class Route(val account: Account, val machineId: String, val target: String, val origin: HttpUrl) {
    val identity: String get() = "relay:${account.generation}:$machineId:$target:$origin"
  }
  private data class Registration(val id: String, val key: RelayDpop)
  private data class Topology(val account: Account, val machineId: String, val region: String, val slug: String, val target: String)
  private data class Discovered(val origin: HttpUrl, val expiresAt: Long)
  private data class SessionKey(val route: Route, val keyId: String)
  internal data class Session(val token: String, val expiresAt: Long) {
    fun renewable(now: Long) = expiresAt - now <= RENEW_WINDOW
    fun alive(now: Long) = expiresAt > now
  }
  private data class Bootstrap(val origin: HttpUrl, val code: String)
  data class Ticket(val value: String, val expiresAt: Long)

  private val gateway = AgentGateway(context.contentResolver)
  private val prefs = context.getSharedPreferences("steward-relay-keys", Context.MODE_PRIVATE)
  private val lock = Any()
  private val registered = RelayFlights<Account, Registration>()
  private val cached = RelayFlights<SessionKey, Session>()
  private val discovered = RelayFlights<Topology, Discovered>()
  private val calls = mutableMapOf<Call, Route>()
  private val sockets = mutableMapOf<WebSocket, Route>()
  private val timer = Executors.newScheduledThreadPool(2) { Thread(it, "steward-relay-renewal") }
  @Volatile private var current: Account? = null
  private val blocked = mutableSetOf<String>()

  init {
    context.contentResolver.registerContentObserver(Settings.Global.getUriFor(ACCOUNT_SETTING), false,
      object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
          val observed = publishedGeneration(context)
          val retired = synchronized(lock) {
            val active = current
            if (active != null && observed != active.generation) clearLocked(active) else null
          }
          if (retired != null) invalidate(retired)
          else if (current == null) invalidate(null)
        }
      })
  }

  private fun alias(account: Account) = "steward-relay-${Process.myUserHandle().hashCode()}-${account.scope}-${account.generation}"

  private fun clearLocked(account: Account): Account {
    current = null
    registered.removeWhere { true }
    cached.removeWhere { true }
    discovered.removeWhere { true }
    blocked.clear()
    calls.keys.forEach(Call::cancel)
    sockets.keys.forEach(WebSocket::cancel)
    runCatching { RelayDpop.delete(alias(account)) }.onSuccess {
      if (prefs.getString("alias", null) == alias(account)) prefs.edit().clear().commit()
    }
    return account
  }

  fun status(): JSONObject = gatewayCall("status", JSONObject())
  fun account(): Account? {
    val status = status()
    val next = if (status.optBoolean("signedIn")) Account(
      status.getString("scope"), status.getString("generation"), status.getString("environment"),
    ) else null
    val retired = synchronized(lock) {
      // A sign-out or newer sign-in can arrive while the Binder reply is in flight.
      if (publishedGeneration(context) != next?.generation) fail("ERR_SESSION_REPLACED")
      val old = current?.takeIf { it != next }?.let(::clearLocked)
      val saved = prefs.getString("alias", null)
      if (saved != null && saved != next?.let(::alias)) {
        RelayDpop.delete(saved)
        prefs.edit().clear().commit()
      }
      current = next
      old
    }
    if (retired != null) invalidate(retired)
    return next
  }

  fun requireAccount(): Account = account() ?: fail("ERR_NOT_SIGNED_IN")

  /** Read the last verified account only while Android still publishes its generation. */
  fun publishedAccount(): Account? = current?.takeIf { it.generation == publishedGeneration(context) }

  private fun ensure(account: Account, machineId: String? = null) {
    synchronized(lock) {
      if (current != account || publishedGeneration(context) != account.generation) fail("ERR_SESSION_REPLACED")
      if (machineId in blocked) fail("MACHINE_REVOKED")
    }
  }

  fun control(operation: String, args: JSONObject = JSONObject(), account: Account? = null): JSONObject {
    account?.let { ensure(it); args.put("generation", it.generation) }
    return gatewayCall(operation, args).also { if (account != null) ensure(account) }
  }

  private fun gatewayCall(operation: String, args: JSONObject): JSONObject {
    val result = try {
      gateway.call("relayControl", JSONObject().put("operation", operation).put("args", args))
    } catch (failure: GatewayException) {
      throw StewardBridge.BridgeException(failure.code, source = "worker")
    }
    if (result.has("error")) {
      throw StewardBridge.BridgeException(result.getString("error"), result.optInt("httpStatus"), "worker", result)
    }
    return result
  }

  private fun registration(account: Account): Registration = registered.obtain(account, { true }) {
    val key = synchronized(lock) {
      ensure(account)
      val alias = alias(account)
      if (!prefs.edit().putString("alias", alias).commit()) fail("STORAGE_ERROR")
      RelayDpop.open(alias)
    }
    val existing = prefs.getString("keyId", null)?.takeIf { prefs.getString("thumbprint", null) == key.thumbprint }
    val id = existing ?: control("client-keys/register", JSONObject().put("publicKeyJwk", key.jwk())
      .put("deviceLabel", Build.MODEL.take(120).ifBlank { "Taku OS" }), account).getJSONObject("clientKey").let {
      if (it.optString("dpopJkt") != key.thumbprint || it.optString("status") != "active") fail("INVALID_RELAY_KEY")
      it.getString("id").also { id -> if (!machineIdPattern.matches(id)) fail("INVALID_RELAY_KEY") }
    }
    synchronized(lock) {
      ensure(account)
      if (!prefs.edit().putString("keyId", id).putString("thumbprint", key.thumbprint).commit()) fail("STORAGE_ERROR")
    }
    Registration(id, key)
  }.also { ensure(account) }

  fun route(account: Account, machine: JSONObject, target: String): Route {
    val id = machine.getString("id")
    if (!machineIdPattern.matches(id)) fail("INVALID_RELAY_ORIGIN")
    ensure(account, id)
    if (machine.optString("status") != "active") fail("MACHINE_REVOKED")
    if (!machine.optBoolean("online")) fail("MACHINE_OFFLINE")
    val slug = machine.getString("slug")
    val region = machine.getString("relayRegion")
    trustedOrigin(account.environment, region, slug, "default", machine.getString("tunnelOrigin"))
    val targets = machine.optJSONArray("targets") ?: fail("TARGET_NOT_FOUND")
    val row = (0 until targets.length()).asSequence().mapNotNull(targets::optJSONObject)
      .firstOrNull { it.optString("name") == target } ?: fail("TARGET_NOT_FOUND")
    val raw = if (target == "default") machine.getString("tunnelOrigin") else row.optString("origin")
    if (raw.isNotBlank()) return Route(account, id, target, trustedOrigin(account.environment, region, slug, target, raw))
    val topology = Topology(account, id, region, slug, target)
    val address = discovered.obtain(topology, { it.expiresAt > elapsed() }) {
      val key = registration(account)
      val next = mint(account, id, target, key)
      val origin = trustedOrigin(account.environment, region, slug, target, next.origin.toString())
      val route = Route(account, id, target, origin)
      cached.obtain(SessionKey(route, key.id), { !it.renewable(elapsed()) }) { exchange(route, key, next.code) }
      Discovered(origin, elapsed() + 15_000)
    }.origin
    return Route(account, id, target, address)
  }

  private fun mint(account: Account, id: String, target: String, key: Registration): Bootstrap {
    val payload = JSONObject().put("machineId", id).put("target", target).put("clientKeyId", key.id)
    val json = control("session-bootstrap", payload, account)
    val raw = json.getString("tunnelOrigin")
    val parsed = origin(raw)
    val lifetime = json.optInt("expiresIn")
    if (json.optString("target") != target || lifetime !in 1..60) fail("INVALID_RELAY_BOOTSTRAP")
    return Bootstrap(parsed, opaque(json, "bootstrapCode"))
  }

  private fun exchange(route: Route, key: Registration, code: String): Session =
    sessionReply(route, gate(route, key, "exchange", null, JSONObject().put("bootstrapCode", code)))

  private fun sessionReply(route: Route, reply: TimedReply): Session {
    val json = reply.json
    val seconds = json.optInt("expiresIn")
    if (seconds !in 1..900 || json.optString("target") != route.target) fail("INVALID_RELAY_SESSION")
    return Session(opaque(json, "machineSessionToken"), reply.started + seconds * 1000L)
  }

  private fun session(route: Route, key: Registration): Session = cached.obtain(
    SessionKey(route, key.id), { !it.renewable(elapsed()) },
  ) { existing ->
    ensure(route.account, route.machineId)
    if (existing?.alive(elapsed()) == true) {
      try {
        return@obtain sessionReply(route, gate(route, key, "refresh", existing.token))
      } catch (error: StewardBridge.BridgeException) {
        if (error.code != "ERR_UNAUTHORIZED") throw error
      }
    }
    val next = mint(route.account, route.machineId, route.target, key)
    if (next.origin != route.origin) fail("INVALID_RELAY_ORIGIN")
    exchange(route, key, next.code)
  }.also { ensure(route.account, route.machineId) }

  fun authorize(route: Route, builder: Request.Builder, method: String, url: HttpUrl) {
    val key = registration(route.account)
    val token = session(route, key).token
    addProof(builder, key, method, url, token)
  }

  private fun addProof(builder: Request.Builder, key: Registration, method: String, url: HttpUrl, token: String?) {
    if (token != null) builder.header("Authorization", "DPoP $token")
    builder.header("DPoP", key.key.proof(method, url.toString(), token))
  }

  private data class TimedReply(val json: JSONObject, val started: Long)
  private fun gate(route: Route, key: Registration, op: String, token: String?, body: JSONObject = JSONObject()): TimedReply {
    val url = route.origin.newBuilder().encodedPath("/_taku/session/$op").build()
    val builder = Request.Builder().url(url).post(StewardHttp.oneShotJson(body.toString()))
    addProof(builder, key, "POST", url, token)
    val call = StewardHttp.client.newCall(builder.build())
    call.timeout().timeout(15, TimeUnit.SECONDS)
    val started = elapsed()
    return execute(route, call) {
      StewardHttp.requireSuccess(it, "gate")
      TimedReply(JSONObject(StewardHttp.objectBody(it)), started)
    }
  }

  fun verifyPreviewPolicy(route: Route, path: String) {
    check(route.target == "preview")
    val url = route.origin.resolve(path) ?: fail("INVALID_PREVIEW_PATH")
    if (url.host != route.origin.host || url.port != route.origin.port || url.scheme != "https") fail("INVALID_PREVIEW_PATH")
    val builder = Request.Builder().url(url).get()
    authorize(route, builder, "GET", url)
    val call = StewardHttp.client.newCall(builder.build())
    call.timeout().timeout(10, TimeUnit.SECONDS)
    execute(route, call) { response ->
      StewardHttp.requireSuccess(response, "gate")
      if (!previewPolicies(response.headers("Content-Security-Policy"), route.origin.host)) {
        fail("PREVIEW_POLICY_REQUIRED")
      }
    }
  }

  fun cookieTicket(route: Route) = ticket(route, "cookie-ticket", "cookieTicket", 30)
  /** A native consumer binds a WebSocket to a validated preview route and requests a fresh ticket per connection. */
  fun openPreviewSocket(route: Route, path: String, protocols: List<String>, consumer: WebSocketListener): WebSocket {
    if (route.target != "preview" || !RelayPreviewProvider.previewPath(path) || protocols.size > 8 ||
      protocols.any { !Regex("[a-zA-Z0-9!#$%&*+.^_~|-]{1,80}").matches(it) || it.startsWith("taku-ws-ticket.") }) {
      fail("INVALID_PREVIEW_PATH")
    }
    val url = route.origin.resolve(path)?.takeIf { it.scheme == "https" && it.host == route.origin.host &&
      it.port == route.origin.port } ?: fail("INVALID_RELAY_ORIGIN")
    val ticket = ticket(route, "ws-ticket", "wsTicket", 15)
    val request = Request.Builder().url(url)
      .header("Sec-WebSocket-Protocol", (protocols + "taku-ws-ticket.${ticket.value}").joinToString(", ")).build()
    return synchronized(lock) {
      ensure(route.account, route.machineId)
      if (ticket.expiresAt <= elapsed()) fail("INVALID_RELAY_TICKET")
      StewardHttp.client.newWebSocket(request, object : WebSocketListener() {
        private fun current(socket: WebSocket, act: () -> Unit) {
          if (runCatching { ensure(route.account, route.machineId) }.isSuccess) act() else socket.cancel()
        }
        override fun onOpen(webSocket: WebSocket, response: Response) = current(webSocket) {
          // The Gate can echo the ticket as a subprotocol. Keep that wire response native.
          consumer.onOpen(webSocket, response.newBuilder().removeHeader("Sec-WebSocket-Protocol").build())
        }
        override fun onMessage(webSocket: WebSocket, text: String) = current(webSocket) { consumer.onMessage(webSocket, text) }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = current(webSocket) { consumer.onMessage(webSocket, bytes) }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) =
          current(webSocket) { consumer.onClosing(webSocket, code, reason) }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
          synchronized(lock) { sockets.remove(webSocket) }
          consumer.onClosed(webSocket, code, reason)
        }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
          synchronized(lock) { sockets.remove(webSocket) }
          consumer.onFailure(webSocket, StewardBridge.BridgeException("PREVIEW_SOCKET_UNAVAILABLE"), null)
        }
      }).also { sockets[it] = route }
    }
  }

  private fun ticket(route: Route, op: String, field: String, cap: Int): Ticket {
    val key = registration(route.account)
    val reply = gate(route, key, op, session(route, key).token)
    val expiresIn = reply.json.optInt("expiresIn")
    if (expiresIn !in 1..cap) fail("INVALID_RELAY_TICKET")
    return Ticket(opaque(reply.json, field), reply.started + expiresIn * 1000L)
  }

  fun <T> execute(route: Route, call: Call, consume: (Response) -> T): T {
    synchronized(lock) {
      ensure(route.account, route.machineId)
      calls[call] = route
    }
    try {
      return call.execute().use { response ->
        ensure(route.account, route.machineId)
        consume(response).also { ensure(route.account, route.machineId) }
      }
    } finally { synchronized(lock) { calls.remove(call) } }
  }

  fun rotateOnRenewal(route: Route, call: Call): AutoCloseable {
    val key = registration(route.account)
    val authorized = call.request().header("Authorization")
    val active = cached.get(SessionKey(route, key.id))
    val delay = active?.takeIf { authorized == "DPoP ${it.token}" }
      ?.let { it.expiresAt - RENEW_WINDOW - elapsed() }?.coerceAtLeast(1) ?: 1
    val rotation = timer.schedule({
      // Either the new token is cached for the resumed stream, or reconnect reports the
      // failure. The stream never continues under an expired authorization.
      try { session(route, key) } finally { call.cancel() }
    }, delay, TimeUnit.MILLISECONDS)
    return AutoCloseable { rotation.cancel(false) }
  }

  fun rejectSession(route: Route) { cached.removeWhere { it.route == route } }

  fun revoke(machineId: String) {
    synchronized(lock) {
      blocked.add(machineId)
      cached.removeWhere { it.route.machineId == machineId }
      discovered.removeWhere { it.machineId == machineId }
      for ((call, route) in calls) if (route.machineId == machineId) call.cancel()
      for ((socket, route) in sockets) if (route.machineId == machineId) socket.cancel()
    }
  }

  companion object {
    const val ACCOUNT_SETTING = "taku_account_state"
    fun publishedGeneration(context: Context): String? = runCatching {
      Settings.Global.getString(context.contentResolver, ACCOUNT_SETTING)?.let {
        JSONObject(it).opt("relayGeneration") as? String
      }
    }.getOrNull()

    private const val RENEW_WINDOW = 120_000L
    private val machineIdPattern = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    val gateErrors = setOf("ERR_INVALID_REQUEST", "ERR_UNAUTHORIZED", "ERR_CLOCK_SKEW", "ERR_REPLAY_DETECTED",
      "ERR_FORBIDDEN_TARGET", "TARGET_NOT_FOUND", "MACHINE_OFFLINE")

    fun previewPolicies(headers: List<String>, host: String): Boolean {
      if (headers.isEmpty()) return false
      val policies = headers.flatMap { it.split(',') }
      return policies.isNotEmpty() && policies.all { previewPolicy(it, host) }
    }

    fun previewPolicy(policy: String, host: String): Boolean {
      if (policy.contains(',')) return false
      val directives = policy.split(';').mapNotNull {
        val parts = it.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
        parts.takeIf { it.isNotEmpty() }
      }
      val names = directives.map { it.first().lowercase() }
      if (names.size != names.distinct().size) return false
      val rules = directives.associate { it.first().lowercase() to it.drop(1) }
      if (rules["default-src"] != listOf("'self'") && rules["default-src"] != listOf("'none'")) return false
      if (rules["object-src"] != listOf("'none'") || rules["base-uri"] != listOf("'none'") ||
        rules["form-action"] !in listOf(listOf("'self'"), listOf("'none'"))) return false
      val local = setOf("'self'", "'none'", "'unsafe-inline'", "data:", "blob:")
      return rules.filterKeys {
        it.endsWith("-src") || it.endsWith("-src-elem") || it.endsWith("-src-attr") ||
          it in setOf("base-uri", "form-action", "navigate-to")
      }.all { (name, values) ->
        when (name) {
          "connect-src" -> values.isNotEmpty() && values.all { it in setOf("'self'", "'none'", "wss://$host") }
          "frame-src", "worker-src", "child-src", "fenced-frame-src" -> values == listOf("'none'")
          "navigate-to" -> values in listOf(listOf("'self'"), listOf("'none'"))
          else -> values.isNotEmpty() && values.all { it in local || (it.startsWith("'nonce-") && it.endsWith("'") && it.length > 8) }
        }
      } && !rules.containsKey("report-uri") && !rules.containsKey("report-to")
    }

    private fun opaque(json: JSONObject, field: String): String = json.getString(field).also {
      if (!Regex("[A-Za-z0-9._~-]{1,8192}").matches(it)) fail("INVALID_RELAY_RESPONSE")
    }
    private fun fail(code: String): Nothing = throw StewardBridge.BridgeException(code, source = "gate")
    private fun origin(raw: String): HttpUrl {
      val uri = runCatching { URI(raw) }.getOrNull() ?: fail("INVALID_RELAY_ORIGIN")
      if (uri.scheme != "https" || uri.host == null || uri.port !in setOf(-1, 443) ||
        uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null || uri.rawPath !in setOf("", "/")) {
        fail("INVALID_RELAY_ORIGIN")
      }
      return raw.toHttpUrlOrNull() ?: fail("INVALID_RELAY_ORIGIN")
    }

    fun trustedOrigin(environment: String, region: String, slug: String, target: String, raw: String): HttpUrl {
      val allowed = when (environment) {
        "production" -> region in setOf("sg", "us")
        "staging" -> region == "staging"
        else -> false
      }
      if (!allowed || !Regex("[a-z0-9](?:[a-z0-9-]{0,40}[a-z0-9])?").matches(slug) ||
        !Regex("[a-z0-9]{1,16}").matches(target)) fail("INVALID_RELAY_ORIGIN")
      val label = if (target == "default") slug else "$target--$slug"
      val address = origin(raw)
      if (address.host != "$label.$region.relay.taku.ai") fail("INVALID_RELAY_ORIGIN")
      return address
    }
  }
}

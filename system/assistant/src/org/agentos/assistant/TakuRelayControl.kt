package org.agentos.assistant

import android.content.Context
import android.content.SharedPreferences
import java.io.IOException
import java.security.MessageDigest
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

/** The account credential stays behind this fixed Worker operation table. */
internal class TakuRelayControl(
    private val auth: TakuAuthManager,
    private val client: TakuAccountClient.HttpClient,
    private val staging: Boolean,
    private val journal: SharedPreferences,
) {
    private val origin = if (staging) TakuAccountClient.RELAY_STAGING_WORKER_URL else TakuAccountClient.DEFAULT_WORKER_URL
    private val revocations = Executors.newSingleThreadExecutor { Thread(it, "taku-relay-revocations") }
    private val jobs = NativeProviderJobs("taku-relay", 4, 2)

    init { auth.setRelayLifecycle(::retire, ::activate) }

    private fun index(session: TakuAccountStore.Session) = "$origin|${scope(session)}|"
    private fun scope(session: TakuAccountStore.Session) = MessageDigest.getInstance("SHA-256")
        .digest(session.userId.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun retire(session: TakuAccountStore.Session) {
        scheduleRevocations(session, session.accessToken) { it == session.relayGeneration }
    }

    private fun activate(session: TakuAccountStore.Session) {
        scheduleRevocations(session, session.accessToken) { it != session.relayGeneration }
    }

    private fun scheduleRevocations(session: TakuAccountStore.Session, token: String, eligible: (String) -> Boolean) {
        if (session.expiresAtMs <= System.currentTimeMillis()) return
        val prefix = index(session)
        // Snapshot now so a queued drain cannot collect a new sign-in's registered key.
        val pending = journal.all.mapNotNull { (key, value) ->
            (value as? String)?.takeIf { key.startsWith(prefix) && eligible(it) }?.let { key to it }
        }
        if (pending.isEmpty()) return
        revocations.execute {
            for ((key, generation) in pending) {
                if (journal.getString(key, null) != generation) continue
                val id = key.removePrefix(prefix)
                val reply = runCatching { client.relay(origin, "DELETE", "/relay/v1/client-keys/$id", null, token) }.getOrNull()
                if (reply?.status == 200 || reply?.status == 404) synchronized(journal) {
                    if (journal.getString(key, null) == generation) journal.edit().remove(key).commit()
                }
            }
        }
    }

    /** A checked operation, bound to the account signed in when it was requested. */
    private class Request(val operation: String, val route: Route, val args: JSONObject, val account: TakuAccountStore.Session?)

    /** Checks everything that needs no network, so a caller hears about it at once. */
    private fun admit(operation: String, args: JSONObject, internal: Boolean): Request {
        if (!internal && operation in privateOperations) throw IOException("UNSUPPORTED_ACTION")
        val route = route(operation, args)
        val account = auth.relaySession()
        if (operation !in accountFree) {
            val lease = account ?: throw IOException("ERR_NOT_SIGNED_IN")
            if ((route.method != "GET" || operation == "pairing/inspect" || args.has("generation")) && args.opt("generation") != lease.relayGeneration) {
                throw IOException("ERR_SESSION_REPLACED")
            }
        }
        return Request(operation, route, args, account)
    }

    private fun status(account: TakuAccountStore.Session?) = JSONObject().put("signedIn", account != null)
        .put("environment", if (staging) "staging" else "production")

    private fun gateway(operation: String, args: JSONObject): JSONObject {
        val request = admit(operation, args, internal = true)
        if (operation != "status") return send(request)
        return status(request.account).apply {
            request.account?.let { put("generation", it.relayGeneration).put("scope", scope(it)) }
        }
    }

    /**
     * Runs on the provider's Binder threads, so it never waits for the network: choosing the phone's
     * route, refreshing the token and the request itself run on a worker, and [uid] polls its ticket.
     */
    internal fun openAccess(uid: Int, method: String, input: JSONObject): JSONObject {
        if (NativeProviderJobs.handles(method)) return delivered(jobs.call(uid, method, input, null, false, null))
        val operation = method.removePrefix("taku_relay/")
        // Open-access calls bind to the account active when this operation starts.
        val generation = auth.relaySession()?.relayGeneration
        if (input.has("generation")) throw IOException("UNSUPPORTED_PARAMETER")
        if (operation.startsWith("pairing/") || operations[operation]?.method in setOf("POST", "PATCH", "DELETE")) {
            input.put("generation", generation ?: throw IOException("ERR_NOT_SIGNED_IN"))
        }
        val request = admit(operation, input, internal = false)
        if (operation == "status") return status(request.account)
        return jobs.call(uid, method, input, null, false) {
            JSONObject().put("result", send(request)).apply {
                if (operation !in accountFree) put("generation", request.account?.relayGeneration)
            }
        }
    }

    /** A finished result outlives its request by minutes, but not the account it was read from. */
    private fun delivered(ticket: JSONObject): JSONObject {
        val result = ticket.optJSONObject("result") ?: return ticket
        if (ticket.has("generation") && ticket.getString("generation") != auth.relaySession()?.relayGeneration) {
            throw IOException("ERR_SESSION_REPLACED")
        }
        return result
    }

    private fun send(request: Request): JSONObject {
        val operation = request.operation
        val route = request.route
        val args = request.args
        if (operation == "regions") return response(operation, client.relay(origin, route.method, route.path, null, null))
        val lease = request.account ?: throw IOException("ERR_NOT_SIGNED_IN")
        fun current() = auth.relaySession()?.relayGeneration
        val credentials = mutableListOf<String>()
        val reply = authorized(lease.relayGeneration, ::current, auth::getValidAccessToken) { bearer ->
            credentials.add(bearer)
            if (operation in setOf("machines", "quota")) {
                auth.relaySession()?.takeIf { it.relayGeneration == lease.relayGeneration }?.let(::activate)
                if (current() != lease.relayGeneration) throw IOException("ERR_SESSION_REPLACED")
            }
            client.relay(origin, route.method, route.path, route.body, bearer)
        }
        val projected = response(operation, reply)
        val encoded = projected.toString()
        if (credentials.any(encoded::contains)) throw IOException("INVALID_RELAY_RESPONSE")
        if (operation == "client-keys/register" && reply.status == 200) {
            val id = id(projected.getJSONObject("clientKey"), "id")
            synchronized(journal) {
                if (!journal.edit().putString(index(lease) + id, lease.relayGeneration).commit()) {
                    throw IOException("STORAGE_ERROR")
                }
            }
            if (auth.relaySession()?.relayGeneration != lease.relayGeneration) retire(lease)
        }
        if (current() != lease.relayGeneration) throw IOException("ERR_SESSION_REPLACED")
        if (operation == "client-keys/revoke" && reply.status == 200) {
            synchronized(journal) { journal.edit().remove(index(lease) + id(args, "clientKeyId")).commit() }
        }
        return projected
    }

    internal data class Route(val method: String, val path: String, val body: JSONObject? = null)
    private data class Operation(val method: String, val path: String, val fields: Set<String> = emptySet())

    companion object {
        private val uuid = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        private val base64url = Regex("[A-Za-z0-9_-]{43}")
        private val accountFree = setOf("status", "regions")
        private val privateOperations = setOf("client-keys/register", "session-bootstrap")
        private val operations = mapOf(
            "status" to Operation("GET", ""),
            "regions" to Operation("GET", "regions"),
            "quota" to Operation("GET", "quota"),
            "pairing/inspect" to Operation("GET", "pairing/inspect", setOf("code", "generation")),
            "pairing/approve" to Operation("POST", "pairing/approve", setOf("code", "displayName", "relayRegion")),
            "pairing/deny" to Operation("POST", "pairing/deny", setOf("code")),
            "machines" to Operation("GET", "machines"),
            "machines/update" to Operation("PATCH", "machines", setOf("machineId", "displayName", "relayRegion")),
            "machines/revoke" to Operation("DELETE", "machines", setOf("machineId")),
            "client-keys" to Operation("GET", "client-keys"),
            "client-keys/register" to Operation("POST", "client-keys", setOf("deviceLabel", "publicKeyJwk")),
            "client-keys/revoke" to Operation("DELETE", "client-keys", setOf("clientKeyId")),
            "session-bootstrap" to Operation("POST", "machines", setOf("machineId", "clientKeyId", "target")),
        )
        @Volatile private var instance: TakuRelayControl? = null
        private fun get(context: Context) = instance ?: synchronized(this) {
            instance ?: context.applicationContext.let {
                TakuRelayControl(TakuAuthManager.get(it), TakuAccountClient.HttpClient(),
                    it.resources.getBoolean(R.bool.taku_relay_staging),
                    it.getSharedPreferences("relay-client-keys", Context.MODE_PRIVATE))
            }.also { instance = it }
        }
        fun install(context: Context) { get(context) }

        fun gateway(context: Context, input: JSONObject): JSONObject {
            if (input.keys().asSequence().any { it != "operation" && it != "args" }) throw IOException("UNSUPPORTED_PARAMETER")
            return get(context).gateway(input.getString("operation"), input.getJSONObject("args"))
        }

        @JvmStatic
        fun openAccess(context: Context, uid: Int, method: String, input: JSONObject): JSONObject =
            get(context).openAccess(uid, method, input)

        internal fun authorized(
            generation: String,
            current: () -> String?,
            accessToken: (Boolean) -> String,
            send: (String) -> TakuAccountClient.HttpClient.HttpResult,
        ): TakuAccountClient.HttpClient.HttpResult {
            fun attempt(force: Boolean): TakuAccountClient.HttpClient.HttpResult {
                if (current() != generation) throw IOException("ERR_SESSION_REPLACED")
                val bearer = accessToken(force)
                if (current() != generation) throw IOException("ERR_SESSION_REPLACED")
                return send(bearer)
            }
            val first = attempt(false)
            return if (first.status == 401) attempt(true) else first
        }

        private fun invalid(): Nothing = throw IOException("ERR_INVALID_REQUEST")
        private fun id(input: JSONObject, field: String) = string(input, field, 36).also { if (!uuid.matches(it)) invalid() }
        private fun string(input: JSONObject, field: String, max: Int): String =
            (input.opt(field) as? String)?.takeIf { it.isNotBlank() && it.length <= max && it.none(Char::isISOControl) }
                ?: invalid()

        internal fun route(operation: String, input: JSONObject): Route {
            val spec = operations[operation] ?: throw IOException("UNSUPPORTED_ACTION")
            val fields = spec.fields + if (operation !in accountFree) setOf("generation") else emptySet()
            if (input.keys().asSequence().any { it !in fields }) throw IOException("UNSUPPORTED_PARAMETER")
            var path = "/relay/v1/${spec.path}"
            val body = JSONObject()
            if ("machineId" in fields) path += "/${id(input, "machineId")}"
            if (operation == "client-keys/revoke") path += "/${id(input, "clientKeyId")}"
            if (operation.startsWith("pairing/")) {
                val code = string(input, "code", 9)
                if (!Regex("[A-Z0-9]{4}-[A-Z0-9]{4}").matches(code)) invalid()
                if (operation == "pairing/inspect") path += "?code=$code" else body.put("userCode", code)
            }
            for (field in listOf("displayName", "relayRegion")) if (input.has(field)) {
                body.put(field, string(input, field, if (field == "displayName") 120 else 16))
            }
            if (operation == "machines/update" && body.length() == 0) invalid()
            if (operation == "client-keys/register") {
                val jwk = input.optJSONObject("publicKeyJwk") ?: invalid()
                if (jwk.keys().asSequence().toSet() != setOf("kty", "crv", "x", "y") ||
                    jwk.opt("kty") != "EC" || jwk.opt("crv") != "P-256" ||
                    listOf("x", "y").any { !base64url.matches(jwk.optString(it)) }) invalid()
                body.put("platform", "taku-os").put("deviceLabel", string(input, "deviceLabel", 120)).put("publicKeyJwk", jwk)
            }
            if (operation == "session-bootstrap") {
                path += "/session-bootstrap"
                val target = if (input.has("target")) string(input, "target", 16) else "default"
                if (!Regex("[a-z0-9]{1,16}").matches(target)) invalid()
                body.put("clientKeyId", id(input, "clientKeyId")).put("target", target)
            }
            return Route(spec.method, path, body.takeIf { spec.method in setOf("POST", "PATCH") })
        }

        private fun scalars(source: JSONObject, vararg fields: String) = JSONObject().apply {
            for (field in fields) when (val value = source.opt(field)) {
                is String, is Number, is Boolean, JSONObject.NULL -> put(field, value)
            }
        }
        private fun list(source: JSONObject, field: String, project: (JSONObject) -> JSONObject) = JSONArray().apply {
            val rows = source.optJSONArray(field) ?: return@apply
            for (i in 0 until rows.length()) rows.optJSONObject(i)?.let { put(project(it)) }
        }
        private fun quota(source: JSONObject) = scalars(source, "used", "limit", "effectivePlan", "overLimit", "upgradeRequired")
        private fun machine(source: JSONObject) = scalars(source, "id", "slug", "displayName", "hostname", "os", "arch",
            "cliVersion", "status", "relayRegion", "tunnelOrigin", "online", "lastSeenAt", "createdAt")
            .put("targets", list(source, "targets") { scalars(it, "name", "origin") })
        private fun key(source: JSONObject) = scalars(source, "id", "deviceLabel", "platform", "dpopJkt", "status", "lastUsedAt", "createdAt")
        private fun JSONObject.nested(field: String) = optJSONObject(field) ?: JSONObject()

        private val workerErrors = setOf("ERR_INVALID_REQUEST", "MACHINE_LIMIT_REACHED", "MACHINE_REVOKED",
            "MACHINE_SUSPENDED", "PAIRING_NOT_FOUND", "MACHINE_NOT_FOUND", "CLIENT_KEY_NOT_FOUND", "TARGET_NOT_FOUND",
            "RATE_LIMITED", "SLOW_DOWN", "MACHINE_OFFLINE", "MACHINE_SIGNATURE_MISSING", "MACHINE_SIGNATURE_INVALID",
            "RELAY_NOT_CONFIGURED", "RELAY_UNAVAILABLE")
        internal fun response(operation: String, reply: TakuAccountClient.HttpClient.HttpResult): JSONObject {
            val json = reply.json
            if (reply.status != 200) {
                val code = when (reply.status) {
                    401 -> "ERR_RELAY_SIGN_IN"
                    else -> json.optString("error").takeIf { it in workerErrors } ?: "RELAY_UNAVAILABLE"
                }
                val retry = reply.retryAfter?.let { header ->
                    header.toLongOrNull() ?: runCatching {
                        ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond() -
                            System.currentTimeMillis() / 1000
                    }.getOrNull()
                }
                return quota(json).put("error", code).put("httpStatus", reply.status).apply {
                    if (retry != null && retry > 0) put("retryAfter", retry)
                }
            }
            return when (operation) {
                "regions" -> JSONObject().put("regions", list(json, "regions") {
                    scalars(it, "id", "label", "edgeHost", "baseDomain", "probeUrl", "wssUrl", "internalOrigin", "scheme")
                })
                "quota" -> quota(json)
                "pairing/inspect" -> scalars(json, "userCode", "hostname", "displayName", "os", "arch", "keyThumbprint", "preferredRegion")
                    .put("quota", quota(json.nested("quota")))
                "pairing/approve", "machines/update" -> JSONObject().put("machine", machine(json.nested("machine")))
                "pairing/deny" -> scalars(json, "status")
                "machines" -> JSONObject().put("machines", list(json, "machines", ::machine)).put("quota", quota(json.nested("quota")))
                "machines/revoke" -> scalars(json, "revoked", "kicked")
                "client-keys" -> JSONObject().put("clientKeys", list(json, "clientKeys", ::key))
                "client-keys/register" -> JSONObject().put("clientKey", key(json.nested("clientKey")))
                "client-keys/revoke" -> scalars(json, "revoked")
                "session-bootstrap" -> scalars(json, "tunnelOrigin", "bootstrapCode", "machineThumbprint", "target", "expiresIn")
                else -> throw IOException("UNSUPPORTED_ACTION")
            }
        }
    }
}

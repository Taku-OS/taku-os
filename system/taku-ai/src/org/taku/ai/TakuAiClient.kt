package org.taku.ai

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import org.json.JSONArray
import org.json.JSONObject

internal data class AiModel(
    val id: String,
    val name: String,
    val kind: String,
    val textInput: Boolean,
    val imageInput: Boolean,
)

internal data class AiGroup(
    val id: String,
    val name: String,
    val members: List<String>,
)

internal data class AiAppEntry(
    val id: String,
    val name: String,
    val enabled: Boolean,
)

internal data class AiUsageRecord(
    val consumer: String,
    val model: String,
    val at: Long,
    val elapsedMs: Long,
    val status: String,
    val code: String,
)

internal data class AiProviderEntry(
    val name: String,
    val configured: Boolean,
)

internal data class TakuAccountState(
    val authState: String,
    val email: String,
    val providerRegistered: Boolean,
    val transientOffline: Boolean,
    val creditsBalance: Double?,
)

internal data class SystemAiState(
    val enabled: Boolean,
    val assistScreenshotsEnabled: Boolean,
    val assistantMode: String,
    val jevEnabled: Boolean,
    val models: List<AiModel>,
    val groups: List<AiGroup>,
    val bindings: Map<String, String>,
    val assistantModel: String,
    val connected: Boolean,
    val apps: List<AiAppEntry>,
    val usage: List<AiUsageRecord>,
    val audioAvailable: Boolean,
    val providers: List<AiProviderEntry>,
    val takuAccount: TakuAccountState?,
)

internal data class ConnectionDetails(
    val mode: String,
    val model: String,
    val models: List<AiModel>,
    val running: Boolean,
    val message: String,
    val version: String,
)

internal data class ChatGptAccountState(
    val connected: Boolean,
    val phase: String,
    val kind: String,
    val plan: String,
    val code: String,
    val url: String,
)

internal data class SavedApiKey(
    val id: String,
    val ref: String,
    val name: String,
    val masked: String,
    val provider: String,
)

internal data class AgyGeminiState(
    val installed: Boolean,
    val connected: Boolean,
    val checking: Boolean,
    val email: String,
    val selectedModel: String,
    val models: List<AiModel>,
    val signInPhase: String,
    val signInUrl: String,
    val error: String,
)

internal data class LimitMetric(
    val key: String,
    val label: String,
    val value: String,
)

internal data class LimitsSnapshot(
    val limits: List<LimitMetric>,
    val usage: List<LimitMetric>,
    val limitsError: String,
    val usageError: String,
)

internal data class JevDetails(
    val enabled: Boolean,
    val selected: String,
    val models: List<AiModel>,
)

internal data class ExternalAppPermission(
    val packageName: String,
    val label: String,
    val scopes: Map<String, Boolean>,
)

internal data class AppPermissionsSnapshot(
    val mode: String,
    val allowRootInYolo: Boolean,
    val apps: List<ExternalAppPermission>,
    val scopes: List<String>,
)

internal data class RuntimeAccountStatus(
    val id: String,
    val provider: String,
    val connectionMode: String,
    val authMode: String,
    val authKind: String,
    val configured: Boolean,
    val magpieModel: String,
    val magpieOnly: Boolean,
    val keyMasked: String,
    val baseUrl: String,
    val supportsSubscription: Boolean,
    val subscriptionLabel: String,
    val subscriptionConnected: Boolean,
    val subscriptionPhase: String,
    val subscriptionPlan: String,
    val subscriptionCode: String,
    val subscriptionUrl: String,
) {
    val needsMagpieSetup: Boolean get() = magpieOnly && !configured
}

internal data class RuntimeDownload(
    val state: String, val total: Long, val received: Long, val remaining: Long, val error: String, val busy: Boolean,
    /** False while local files are still being checked: [remaining] may drop once they verify. */
    val costConfirmed: Boolean,
)

internal data class AgentRuntimeInfo(
    val id: String,
    val name: String,
    val transport: String,
    val command: String,
    val endpoint: String,
    val useMagpie: Boolean,
    val builtIn: Boolean,
    val installed: Boolean,
    val running: Boolean,
    val ready: Boolean,
    val version: String,
    val hasToken: Boolean,
    val capabilities: List<String>,
    val account: RuntimeAccountStatus,
    val download: RuntimeDownload?,
)

internal data class AgentRuntimesSnapshot(
    val active: String,
    val runtimes: List<AgentRuntimeInfo>,
)

internal data class RuntimeTestInfo(
    val ok: Boolean,
    val version: String,
    val latencyMs: Long,
    val message: String,
)

internal class GatewayException(val code: String) : IOException(code)

internal class TakuAiClient(private val context: Context) {

    fun callRaw(method: String, params: JSONObject = JSONObject(), extras: Bundle? = null): JSONObject {
        val resolver = context.contentResolver
        val responseBundle = resolver.call(GATEWAY_URI, method, params.toString(), extras)
            ?: throw GatewayException("RUNTIME_UNAVAILABLE")
        val raw = responseBundle.getString("result")
            ?: throw GatewayException("RUNTIME_UNAVAILABLE")
        val envelope = JSONObject(raw)
        if (!envelope.optBoolean("ok", false)) {
            throw GatewayException(envelope.optString("code", "RUNTIME_UNAVAILABLE"))
        }
        val resultUri = envelope.optString("resultUri", "")
        if (resultUri.isNotEmpty()) {
            val stream = resolver.openInputStream(Uri.parse(resultUri))
                ?: throw GatewayException("RESULT_EXPIRED")
            val text = stream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
            val fullEnvelope = JSONObject(text)
            if (!fullEnvelope.optBoolean("ok", false)) {
                throw GatewayException(fullEnvelope.optString("code", "RUNTIME_UNAVAILABLE"))
            }
            return fullEnvelope.optJSONObject("result") ?: JSONObject()
        }
        return envelope.optJSONObject("result") ?: JSONObject()
    }

    /**
     * Delivers a secret (password, API key, or OAuth code) via a temporary read-only regular file
     * descriptor in `extras["credential"]`, then unlinks and zeroes the backing file immediately.
     */
    private fun callWithCredential(method: String, params: JSONObject, secret: String): JSONObject {
        val bytes = secret.toByteArray(StandardCharsets.UTF_8)
        val file = File.createTempFile("taku-cred-", ".tmp", context.cacheDir)
        try {
            FileOutputStream(file).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                val extras = Bundle().apply { putParcelable("credential", pfd) }
                return callRaw(method, params, extras)
            }
        } finally {
            bytes.fill(0)
            runCatching {
                if (file.exists()) {
                    FileOutputStream(file).use { it.write(ByteArray(file.length().toInt().coerceAtLeast(1))) }
                    file.delete()
                }
            }
        }
    }

    fun readSystemAi(): SystemAiState = parseSystemAi(callRaw("readSystemAi"))

    fun setSystemAi(enabled: Boolean): SystemAiState =
        parseSystemAi(callRaw("setSystemAi", JSONObject().put("enabled", enabled)))

    fun setAssistScreenshots(enabled: Boolean): SystemAiState =
        parseSystemAi(callRaw("manageSystemAi", JSONObject().put("operation", "setAssistScreenshots").put("enabled", enabled)))

    fun bindSceneGroup(scene: String, groupId: String): Pair<SystemAiState, JSONObject?> {
        val res = callRaw("bindSystemAi", JSONObject().put("scene", scene).put("group", groupId))
        return parseSystemAi(res) to res.optJSONObject("undo")
    }

    fun bindSceneModel(scene: String, modelId: String): Pair<SystemAiState, JSONObject?> {
        val res = callRaw("bindSystemAiModel", JSONObject().put("scene", scene).put("model", modelId))
        return parseSystemAi(res) to res.optJSONObject("undo")
    }

    fun saveGroup(id: String, name: String, members: List<String>): SystemAiState {
        val arr = JSONArray()
        members.forEach { arr.put(it) }
        val payload = JSONObject()
            .put("operation", "saveGroup")
            .put("name", name)
            .put("members", arr)
        if (id.isNotEmpty()) payload.put("id", id)
        return parseSystemAi(callRaw("manageSystemAi", payload))
    }

    fun reorderGroup(groupId: String, members: List<String>): SystemAiState {
        val arr = JSONArray()
        members.forEach { arr.put(it) }
        return parseSystemAi(callRaw("reorderSystemAi", JSONObject().put("group", groupId).put("members", arr)))
    }

    fun deleteGroup(groupId: String): Pair<SystemAiState, JSONObject?> {
        val res = callRaw("deleteSystemAiGroup", JSONObject().put("group", groupId))
        return parseSystemAi(res) to res.optJSONObject("undo")
    }

    fun restoreUndo(undo: JSONObject): SystemAiState =
        parseSystemAi(callRaw("restoreSystemAi", JSONObject().put("undo", undo)))

    fun setAppEnabled(appId: String, enabled: Boolean): SystemAiState =
        parseSystemAi(callRaw("manageSystemAi", JSONObject().put("operation", "setApp").put("app", appId).put("enabled", enabled)))

    fun openFeature(feature: String) {
        callRaw("manageSystemAi", JSONObject().put("operation", "openFeature").put("feature", feature))
    }

    fun readConnection(): ConnectionDetails {
        val j = callRaw("manageSystemAi", JSONObject().put("operation", "readConnection"))
        return ConnectionDetails(
            mode = j.optString("mode"),
            model = j.optString("model"),
            models = parseModels(j.optJSONArray("models")),
            running = j.optBoolean("running"),
            message = j.optString("message"),
            version = j.optString("version"),
        )
    }

    fun selectConnection(mode: String, model: String) {
        callRaw("manageSystemAi", JSONObject().put("operation", "selectConnection").put("mode", mode).put("model", model))
    }

    fun readJev(): JevDetails {
        val j = callRaw("manageSystemAi", JSONObject().put("operation", "readJev"))
        return JevDetails(
            enabled = j.optBoolean("enabled"),
            selected = j.optString("selected"),
            models = parseModels(j.optJSONArray("models")),
        )
    }

    fun setJev(enabled: Boolean) {
        callRaw("manageSystemAi", JSONObject().put("operation", "setJev").put("enabled", enabled))
    }

    fun testJev() {
        callRaw("manageSystemAi", JSONObject().put("operation", "testJev"))
    }

    fun readLimits(): LimitsSnapshot {
        val j = callRaw("manageSystemAi", JSONObject().put("operation", "readLimits"))
        return LimitsSnapshot(
            limits = parseMetrics(j.optJSONArray("limits")),
            usage = parseMetrics(j.optJSONArray("usage")),
            limitsError = j.optString("limitsError"),
            usageError = j.optString("usageError"),
        )
    }

    fun openMagpie() {
        callRaw("accounts/openMagpie")
    }

    fun readChatGpt(): ChatGptAccountState = parseChatGpt(callRaw("accounts/read"))
    fun refreshChatGpt(): ChatGptAccountState = parseChatGpt(callRaw("accounts/refresh"))
    fun loginChatGpt(type: String = "chatgptDeviceCode"): ChatGptAccountState =
        parseChatGpt(callRaw("accounts/login", JSONObject().put("type", type)))
    fun cancelChatGpt(): ChatGptAccountState = parseChatGpt(callRaw("accounts/cancel"))

    fun readKeys(): List<SavedApiKey> {
        val arr = callRaw("accounts/keys").optJSONArray("keys") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(SavedApiKey(
                    id = o.optString("id"),
                    ref = o.optString("ref"),
                    name = o.optString("name"),
                    masked = o.optString("masked"),
                    provider = o.optString("provider"),
                ))
            }
        }
    }

    fun saveKey(secretKey: String, id: String = "", ref: String = "") {
        val params = JSONObject()
        if (id.isNotEmpty()) params.put("id", id)
        if (ref.isNotEmpty()) params.put("ref", ref)
        callWithCredential("accounts/saveKey", params, secretKey)
    }

    fun removeKey(id: String, ref: String) {
        callRaw("accounts/removeKey", JSONObject().put("id", id).put("ref", ref))
    }

    fun readAgy(): AgyGeminiState = parseAgy(callRaw("accounts/agyRead"))
    fun refreshAgy(): AgyGeminiState = parseAgy(callRaw("accounts/agyRefresh"))
    fun signInAgy(): AgyGeminiState = parseAgy(callRaw("accounts/agySignIn"))
    fun cancelAgy(): AgyGeminiState = parseAgy(callRaw("accounts/agyCancel"))
    fun submitAgyCode(code: String): AgyGeminiState = parseAgy(callWithCredential("accounts/agyCode", JSONObject(), code))
    fun useAgyModel(model: String): AgyGeminiState = parseAgy(callRaw("accounts/agyUse", JSONObject().put("model", model)))

    fun readTakuAccount(): TakuAccountState = parseTakuAccount(callRaw("takuAccountRead"))
    fun refreshTakuAccount(): TakuAccountState = parseTakuAccount(callRaw("takuAccountRefresh"))
    fun loginTakuGoogle(): TakuAccountState = parseTakuAccount(callRaw("takuAccountGoogle"))
    fun cancelTakuOAuth(): TakuAccountState = parseTakuAccount(callRaw("takuAccountCancel"))
    fun logoutTakuAccount(): TakuAccountState = parseTakuAccount(callRaw("takuAccountLogout"))
    fun clearTakuExpired(): TakuAccountState = parseTakuAccount(callRaw("takuAccountClearExpired"))
    fun loginTakuPassword(email: String, password: String): TakuAccountState =
        parseTakuAccount(callWithCredential("takuAccountLogin", JSONObject().put("email", email), password))

    fun readAppPermissions(query: String = ""): AppPermissionsSnapshot {
        val params = JSONObject()
        if (query.isNotEmpty()) params.put("query", query)
        return parseAppPermissions(callRaw("readAppPermissions", params))
    }

    fun setAppPermissionMode(mode: String, allowRootInYolo: Boolean? = null): AppPermissionsSnapshot {
        val params = JSONObject().put("mode", mode)
        if (allowRootInYolo != null) params.put("allowRootInYolo", allowRootInYolo)
        return parseAppPermissions(callRaw("setAppPermissionMode", params))
    }

    fun setAppPermissionScope(packageName: String, scope: String, allowed: Boolean): AppPermissionsSnapshot =
        parseAppPermissions(
            callRaw(
                "setAppPermissionScope",
                JSONObject().put("packageName", packageName).put("scope", scope).put("allowed", allowed)
            )
        )

    fun resetAppPermission(packageName: String): AppPermissionsSnapshot =
        parseAppPermissions(callRaw("resetAppPermission", JSONObject().put("packageName", packageName)))

    fun listRuntimes(): AgentRuntimesSnapshot = parseRuntimes(callRaw("runtime/list"))

    fun changeDownload(action: String, id: String) {
        callRaw("runtime/$action", JSONObject().put("id", id))
    }

    fun selectRuntime(id: String): AgentRuntimesSnapshot =
        parseRuntimes(callRaw("runtime/select", JSONObject().put("id", id)))

    fun configureRuntime(
        id: String,
        name: String,
        transport: String,
        command: String,
        endpoint: String,
        useMagpie: Boolean,
        tlsPin: String,
        token: String?,
    ): AgentRuntimeInfo {
        val params = JSONObject()
            .put("id", id)
            .put("name", name)
            .put("transport", transport)
            .put("command", command)
            .put("endpoint", endpoint)
            .put("useMagpie", useMagpie)
            .put("tlsPin", tlsPin)
        val res = if (!token.isNullOrEmpty()) callWithCredential("runtime/configure", params, token)
        else callRaw("runtime/configure", params)
        return parseRuntime(res)
    }

    fun testRuntime(id: String): RuntimeTestInfo {
        val j = callRaw("runtime/test", JSONObject().put("id", id))
        return RuntimeTestInfo(
            ok = j.optBoolean("ok"),
            version = j.optString("version"),
            latencyMs = j.optLong("latencyMs"),
            message = j.optString("message"),
        )
    }

    fun removeRuntime(id: String): AgentRuntimesSnapshot =
        parseRuntimes(callRaw("runtime/remove", JSONObject().put("id", id)))

    fun saveRuntimeConnection(
        id: String,
        connectionMode: String,
        authKind: String = "",
        magpieModel: String = "",
        baseUrl: String = "",
        apiKey: String? = null,
    ): RuntimeAccountStatus {
        val params = JSONObject()
            .put("id", id)
            .put("connectionMode", connectionMode)
            .put("authKind", authKind)
            .put("magpieModel", magpieModel)
            .put("baseUrl", baseUrl)
        val res = if (!apiKey.isNullOrEmpty()) callWithCredential("runtime/account/save", params, apiKey)
        else callRaw("runtime/account/save", params)
        return parseRuntimeAccount(res, id)
    }

    fun loginRuntimeSubscription(id: String, methodId: String = ""): RuntimeAccountStatus {
        val params = JSONObject().put("id", id)
        if (methodId.isNotEmpty()) params.put("methodId", methodId)
        return parseRuntimeAccount(callRaw("runtime/account/login", params), id)
    }

    fun cancelRuntimeSubscription(id: String): RuntimeAccountStatus =
        parseRuntimeAccount(callRaw("runtime/account/cancel", JSONObject().put("id", id)), id)

    fun submitRuntimeAuthCode(id: String, code: String): RuntimeAccountStatus =
        parseRuntimeAccount(callWithCredential("runtime/account/auth", JSONObject().put("id", id), code), id)

    fun clearRuntimeAccount(id: String): RuntimeAccountStatus =
        parseRuntimeAccount(callRaw("runtime/account/clear", JSONObject().put("id", id)), id)

    private fun parseSystemAi(j: JSONObject): SystemAiState {
        val bindingsObj = j.optJSONObject("bindings")
        val bindings = LinkedHashMap<String, String>()
        if (bindingsObj != null) {
            val keys = bindingsObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = bindingsObj.optString(k)
                if (v.isNotEmpty()) bindings[k] = v
            }
        }
        val groupsArr = j.optJSONArray("groups")
        val groups = buildList {
            if (groupsArr != null) {
                for (i in 0 until groupsArr.length()) {
                    val g = groupsArr.optJSONObject(i) ?: continue
                    val memArr = g.optJSONArray("members")
                    val members = buildList {
                        if (memArr != null) {
                            for (m in 0 until memArr.length()) {
                                val mid = memArr.optString(m)
                                if (mid.isNotEmpty()) add(mid)
                            }
                        }
                    }
                    add(AiGroup(g.optString("id"), g.optString("name"), members))
                }
            }
        }
        val appsArr = j.optJSONArray("apps")
        val apps = buildList {
            if (appsArr != null) {
                for (i in 0 until appsArr.length()) {
                    val a = appsArr.optJSONObject(i) ?: continue
                    add(AiAppEntry(a.optString("id"), a.optString("name"), a.optBoolean("enabled")))
                }
            }
        }
        val usageArr = j.optJSONArray("usage")
        val usage = buildList {
            if (usageArr != null) {
                for (i in 0 until usageArr.length()) {
                    val u = usageArr.optJSONObject(i) ?: continue
                    add(AiUsageRecord(
                        consumer = u.optString("consumer"),
                        model = u.optString("model"),
                        at = u.optLong("at"),
                        elapsedMs = u.optLong("elapsedMs"),
                        status = u.optString("status"),
                        code = u.optString("code"),
                    ))
                }
            }
        }
        val providersArr = j.optJSONArray("providers")
        val providers = buildList {
            if (providersArr != null) {
                for (i in 0 until providersArr.length()) {
                    val p = providersArr.optJSONObject(i) ?: continue
                    add(AiProviderEntry(p.optString("name"), p.optBoolean("configured")))
                }
            }
        }
        return SystemAiState(
            enabled = j.optBoolean("enabled"),
            assistScreenshotsEnabled = j.optBoolean("assistScreenshotsEnabled"),
            assistantMode = j.optString("assistantMode"),
            jevEnabled = j.optBoolean("jevEnabled"),
            models = parseModels(j.optJSONArray("models")),
            groups = groups,
            bindings = bindings,
            assistantModel = j.optString("assistantModel"),
            connected = j.optBoolean("connected"),
            apps = apps,
            usage = usage,
            audioAvailable = j.optBoolean("audioAvailable"),
            providers = providers,
            takuAccount = j.optJSONObject("takuAccount")?.let(::parseTakuAccount),
        )
    }

    private fun parseModels(arr: JSONArray?): List<AiModel> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                add(AiModel(
                    id = m.optString("id"),
                    name = m.optString("name"),
                    kind = m.optString("kind"),
                    textInput = m.optBoolean("textInput", true),
                    imageInput = m.optBoolean("imageInput", false),
                ))
            }
        }
    }

    private fun parseChatGpt(j: JSONObject): ChatGptAccountState = ChatGptAccountState(
        connected = j.optBoolean("connected"),
        phase = j.optString("phase"),
        kind = j.optString("kind"),
        plan = j.optString("plan"),
        code = j.optString("code"),
        url = j.optString("url"),
    )

    private fun parseAgy(j: JSONObject): AgyGeminiState {
        val signIn = j.optJSONObject("signIn")
        val status = j.optString("status")
        return AgyGeminiState(
            installed = j.optBoolean("installed", status != "not_installed"),
            connected = j.optBoolean("connected", status == "signed_in" || status == "ready"),
            checking = status == "checking" || j.optBoolean("checking"),
            email = j.optString("email"),
            selectedModel = j.optString("selectedModel", j.optString("model")),
            models = parseModels(j.optJSONArray("models")),
            signInPhase = signIn?.optString("phase").orEmpty(),
            signInUrl = signIn?.optString("url").orEmpty(),
            error = j.optString("error"),
        )
    }

    private fun parseTakuAccount(j: JSONObject): TakuAccountState = TakuAccountState(
        authState = j.optString("authState", "signed_out"),
        email = if (j.isNull("email")) "" else j.optString("email"),
        providerRegistered = j.optBoolean("providerRegistered"),
        transientOffline = j.optBoolean("transientOffline"),
        creditsBalance = if (j.has("creditsBalance") && !j.isNull("creditsBalance")) j.optDouble("creditsBalance") else null,
    )

    private fun parseMetrics(arr: JSONArray?): List<LimitMetric> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val key = o.optString("key")
                val label = o.optString("label")
                val rawVal = o.opt("value")
                val formatted = when {
                    key == "resetsAt" && rawVal is Number ->
                        android.text.format.DateFormat.format("MMM d, HH:mm", rawVal.toLong() * 1000L).toString()
                    key == "usedPercent" && rawVal is Number -> "${rawVal}% used"
                    key == "windowDurationMins" && rawVal is Number -> "${rawVal} min"
                    rawVal is Boolean -> if (rawVal) "Yes" else "No"
                    else -> rawVal?.toString().orEmpty()
                }
                add(LimitMetric(key, label, formatted))
            }
        }
    }

    private fun parseAppPermissions(j: JSONObject): AppPermissionsSnapshot {
        val policy = j.optJSONObject("policy") ?: j
        val mode = policy.optString("mode", j.optString("mode", "deny"))
        val allowRoot = policy.optBoolean("allowRootInYolo", j.optBoolean("allowRootInYolo", false))
        val scopesArr = j.optJSONArray("scopes")
        val scopes = buildList {
            if (scopesArr != null) {
                for (i in 0 until scopesArr.length()) {
                    val s = scopesArr.optString(i)
                    if (s.isNotEmpty()) add(s)
                }
            }
        }.ifEmpty { listOf("memory.read", "memory.write", "taku.control", "taku.agent.invoke", "taku.root") }
        val appsArr = j.optJSONArray("apps")
        val apps = buildList {
            if (appsArr != null) {
                for (i in 0 until appsArr.length()) {
                    val a = appsArr.optJSONObject(i) ?: continue
                    val scopeMap = LinkedHashMap<String, Boolean>()
                    val grants = a.optJSONObject("scopes") ?: a.optJSONObject("grants")
                    if (grants != null) {
                        val keys = grants.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            scopeMap[k] = grants.optBoolean(k)
                        }
                    }
                    add(ExternalAppPermission(
                        packageName = a.optString("packageName"),
                        label = a.optString("label", a.optString("packageName")),
                        scopes = scopeMap,
                    ))
                }
            }
        }
        return AppPermissionsSnapshot(mode, allowRoot, apps, scopes)
    }

    private fun parseRuntimes(j: JSONObject): AgentRuntimesSnapshot {
        val arr = j.optJSONArray("runtimes")
        val list = buildList {
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(parseRuntime(o))
                }
            }
        }
        return AgentRuntimesSnapshot(j.optString("active", "codex"), list)
    }

    private fun parseRuntime(o: JSONObject): AgentRuntimeInfo {
        val capsObj = o.optJSONObject("capabilities") ?: JSONObject()
        val caps = buildList {
            if (capsObj.optBoolean("mcpTools")) add("MCP")
            if (capsObj.optBoolean("streamingText")) add("Stream")
            if (capsObj.optBoolean("steerInFlight")) add("Steer")
            if (capsObj.optBoolean("compaction")) add("Compact")
            if (capsObj.optBoolean("subagents")) add("Subagents")
        }
        return AgentRuntimeInfo(
            id = o.optString("id"),
            name = o.optString("name", o.optString("id")),
            transport = o.optString("transport"),
            command = o.optString("command"),
            endpoint = o.optString("endpoint"),
            useMagpie = o.optBoolean("useMagpie"),
            builtIn = o.optBoolean("builtIn"),
            installed = o.optBoolean("installed"),
            running = o.optBoolean("running"),
            ready = o.optBoolean("ready"),
            version = o.optString("version"),
            hasToken = o.optBoolean("hasToken"),
            capabilities = caps,
            download = o.optJSONObject("download")?.let {
                RuntimeDownload(it.optString("state"), it.optLong("totalBytes"), it.optLong("downloadedBytes"),
                    it.optLong("remainingBytes"), it.optString("error"), it.optBoolean("busy"), it.optBoolean("costConfirmed", true))
            },
            account = parseRuntimeAccount(o.optJSONObject("account") ?: JSONObject(), o.optString("id")),
        )
    }

    private fun parseRuntimeAccount(j: JSONObject, fallbackId: String): RuntimeAccountStatus {
        val sub = j.optJSONObject("subscription") ?: JSONObject()
        val authMode = j.optString("authMode", "none")
        val connMode = j.optString("connectionMode", if (authMode == "magpie") "magpie" else "direct")
        val authKind = j.optString(
            "authKind",
            when (authMode) {
                "api_key" -> "api_key"
                "subscription", "acp_oauth" -> "subscription"
                else -> "none"
            },
        )
        return RuntimeAccountStatus(
            id = j.optString("id", fallbackId),
            provider = j.optString("provider"),
            connectionMode = connMode,
            authMode = authMode,
            authKind = authKind,
            configured = j.optBoolean("configured"),
            magpieModel = j.optString("magpieModel"),
            magpieOnly = j.optBoolean("magpieOnly"),
            keyMasked = j.optString("keyMasked"),
            baseUrl = j.optString("baseUrl"),
            supportsSubscription = j.optBoolean("supportsSubscription", sub.optBoolean("supported", false)),
            subscriptionLabel = j.optString("subscriptionLabel"),
            subscriptionConnected = sub.optBoolean("connected", false),
            subscriptionPhase = sub.optString("phase", "idle"),
            subscriptionPlan = sub.optString("plan"),
            subscriptionCode = sub.optString("code"),
            subscriptionUrl = sub.optString("url"),
        )
    }

    companion object {
        private val GATEWAY_URI: Uri = Uri.parse("content://org.agentos.assistant.agent-gateway")
    }
}

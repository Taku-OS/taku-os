package org.agentos.lab

import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import org.json.JSONArray
import org.json.JSONObject

/**
 * Authoritative registry for agent runtime profiles, active default selection, secret bridge
 * tokens, and per-thread runtime affinity metadata.
 */
internal class RuntimeRegistry(
    private val runtimeRoot: File = TaskBroker.ROOT,
    private val secretRoot: File = File("/data/local/agentos/private/runtimes"),
    private val hosted: Boolean = RuntimeHostClient.enabled,
    /** Whether the on-demand host owns [RuntimeProfile]'s files, and whether they are installed (host tests replace both). */
    internal val managed: (RuntimeProfile) -> Boolean = RuntimeHostClient::manages,
    private val hostInstalled: (String) -> Boolean = RuntimeHostClient::installed,
    private val hasOpenCodeLauncher: Boolean = File(HOSTED_OPENCODE_COMMAND).canExecute(),
    private val agyHosted: Boolean = RuntimeHostClient.agyAvailable && File(AGY_COMMAND).canExecute(),
    private val openCodeHosted: Boolean = hosted || RuntimeHostClient.openCodeOnly,
) {
    private fun hostedLogin(id: String) = if (id == HOSTED_OPENCODE_ID) openCodeHosted else hosted

    private val configFile = File(runtimeRoot, "agent-runtime.json")
    private val threadsDir = File(runtimeRoot, "threads")

    @Synchronized
    fun decisionRevision(): Long = readState().optLong("decisionRevision", 0)

    // Keep a generation for the selected destination, never export endpoints or account material.
    private fun advanceDecisionRoute(state: JSONObject) {
        state.put("decisionRevision", state.optLong("decisionRevision", 0) + 1)
    }

    private fun accountChanged(id: String) {
        val state = readState()
        if (id == state.optString("active", CODEX_ID)) {
            advanceDecisionRoute(state)
            writeState(state)
        }
    }

    @Synchronized
    fun activeRuntimeId(): String {
        val state = readState()
        val active = state.optString("active", CODEX_ID)
        // The user's choice stands while its files are missing or the host does not answer: a new
        // task then fails with a runtime error the user can repair or switch from, and is never sent
        // to Codex, another provider and account, in its place.
        return if (active == AGY_ID || active == HOSTED_OPENCODE_ID || profile(active) != null) active else CODEX_ID
    }

    @Synchronized
    fun profiles(): List<RuntimeProfile> {
        val state = readState()
        val overrides = state.optJSONObject("overrides") ?: JSONObject()
        val custom = state.optJSONObject("custom") ?: JSONObject()
        val result = ArrayList<RuntimeProfile>()
        for (base in builtInProfiles()) {
            val ov = overrides.optJSONObject(base.id)
            if (ov != null && base.id != CODEX_ID) {
                result.add(
                    base.copy(
                        transport = ov.optString("transport", base.transport),
                        command = ov.optString("command", base.command),
                        args = RuntimeProfile.arguments(ov, base.args),
                        endpoint = ov.optString("endpoint", base.endpoint),
                        useMagpie = ov.optBoolean("useMagpie", base.useMagpie),
                        tlsPin = ov.optString("tlsPin", base.tlsPin),
                    )
                )
            } else {
                result.add(base)
            }
        }
        // A separate id preserves existing acp:opencode TCP profiles, credentials and threads.
        // A device restored or updated onto an image without the launcher keeps the user's
        // OpenCode choice (activeRuntimeId), so keep listing it, as not installed, instead of
        // reporting an active runtime that no row represents.
        val chosen = state.optString("active") == HOSTED_OPENCODE_ID
        if ((openCodeHosted && hasOpenCodeLauncher) || chosen) {
            result.add(RuntimeProfile(
                id = HOSTED_OPENCODE_ID,
                name = if (custom.has(OPENCODE_ID)) "OpenCode (Nightly)" else "OpenCode",
                transport = RuntimeProfile.TRANSPORT_ACP_STDIO,
                command = HOSTED_OPENCODE_COMMAND,
                args = emptyList(),
                useMagpie = true,
                builtIn = true,
            ))
        }
        // The legacy Gemini connection is a Codex model. Never migrate it or its credentials.
        if (agyHosted || state.optString("active") == AGY_ID) {
            result.add(RuntimeProfile(id = AGY_ID, name = "agy (Google Antigravity)",
                transport = RuntimeProfile.TRANSPORT_ACP_STDIO, command = AGY_COMMAND,
                args = emptyList(), useMagpie = false, builtIn = true))
        }
        val customKeys = custom.keys()
        val sortedCustom = ArrayList<String>()
        while (customKeys.hasNext()) sortedCustom.add(customKeys.next())
        sortedCustom.sort()
        for (id in sortedCustom) {
            val item = custom.optJSONObject(id) ?: continue
            runCatching { RuntimeProfile.fromJson(item, builtIn = false) }.getOrNull()?.let(result::add)
        }
        return result
    }

    @Synchronized
    fun profile(id: String): RuntimeProfile? = profiles().firstOrNull { it.id == id }

    @Synchronized
    fun isInstalled(profile: RuntimeProfile): Boolean = when (profile.transport) {
        RuntimeProfile.TRANSPORT_CODEX -> File(profile.command).let { it.isFile && it.canExecute() }
        RuntimeProfile.TRANSPORT_ACP_STDIO -> if (profile.id == AGY_ID) {
            // agyHosted includes the ROM launcher check even on preinstalled images.
            agyHosted && managed(profile) && hostInstalled(profile.id)
        } else (!managed(profile) || hostInstalled(profile.id)) &&
            profile.command.isNotEmpty() && File(profile.command).let { it.isFile && it.canExecute() }
        RuntimeProfile.TRANSPORT_ACP_TCP -> profile.endpoint.isNotEmpty()
        else -> false
    }

    @Synchronized
    internal fun requireSelectable(target: RuntimeProfile) {
        if (!isInstalled(target)) throw IOException("RUNTIME_NOT_INSTALLED")
        if (target.id == AGY_ID) {
            val account = accountStatus(AGY_ID)
            if (!account.optBoolean("configured")) throw IOException("AGY_SIGN_IN_REQUIRED")
            if (account.optString("directModel").isEmpty()) throw IOException("AGY_MODEL_UNAVAILABLE")
        }
        if (target.isLocalOpenCode) {
            if (!target.useMagpie || !target.validOpenCodeArgs) throw IOException("INVALID_RUNTIME_CONFIG")
            if (!accountStatus(target.id).optBoolean("configured")) throw IOException("UNSUPPORTED_RUNTIME_CAPABILITY")
        }
    }

    @Synchronized
    fun setActive(id: String): RuntimeProfile {
        val target = profile(id) ?: throw IOException("RUNTIME_NOT_FOUND")
        requireSelectable(target)
        val state = readState()
        if (target.id != state.optString("active", CODEX_ID)) advanceDecisionRoute(state)
        state.put("active", target.id).put("updatedAt", System.currentTimeMillis())
        writeState(state)
        return target
    }

    @Synchronized
    fun configure(input: JSONObject, token: String?): RuntimeProfile {
        val id = input.optString("id").trim()
        val isBuiltInEditable = id == CLAUDE_ID || id == DSH_ID
        if (!isBuiltInEditable && !CUSTOM_ID_PATTERN.matches(id)) {
            throw IOException("INVALID_RUNTIME_CONFIG")
        }
        val transport = input.optString("transport").trim()
        if (transport != RuntimeProfile.TRANSPORT_ACP_STDIO && transport != RuntimeProfile.TRANSPORT_ACP_TCP) {
            throw IOException("INVALID_RUNTIME_CONFIG")
        }
        val name = input.optString("name", if (isBuiltInEditable) builtInName(id) else id).trim()
        if (name.isEmpty() || name.length > 64 || name.any(Char::isISOControl)) {
            throw IOException("INVALID_RUNTIME_CONFIG")
        }
        val command = input.optString("command").trim()
        val endpoint = input.optString("endpoint").trim()
        val tlsPin = input.optString("tlsPin").trim()
        val useMagpie = input.optBoolean("useMagpie", false)
        val args = RuntimeProfile.arguments(input)

        // Do not let the bridge editor replace the installed local adapter in place.
        // Existing custom TCP bridges with the same id retain their own settings.
        // The phone tool allowlist is keyed by runtime ID. Never register the same
        // launcher under another name, including a path with redundant separators.
        if (isAgyLauncher(command)) throw IOException("INVALID_RUNTIME_CONFIG")
        if (transport == RuntimeProfile.TRANSPORT_ACP_STDIO && isOpenCodeLauncher(command) &&
            (id != OPENCODE_ID || command != OPENCODE_COMMAND)) {
            throw IOException("INVALID_RUNTIME_CONFIG")
        }
        if (id == OPENCODE_ID && (profile(id)?.isLocalOpenCode == true || command == OPENCODE_COMMAND) &&
            (transport != RuntimeProfile.TRANSPORT_ACP_STDIO || command != OPENCODE_COMMAND ||
                args != listOf("acp") || !useMagpie || !token.isNullOrBlank())) {
            throw IOException("INVALID_RUNTIME_CONFIG")
        }

        if (transport == RuntimeProfile.TRANSPORT_ACP_STDIO) {
            if (!ALLOWED_BINARY_PREFIXES.any { command.startsWith(it) } || command.contains("..") || command.any(Char::isWhitespace)) {
                throw IOException("INVALID_RUNTIME_CONFIG")
            }
        } else {
            validateTcpEndpoint(endpoint, tlsPin)
        }

        val state = readState()
        if (state.optString("active") == id) advanceDecisionRoute(state)
        if (isBuiltInEditable) {
            val overrides = state.optJSONObject("overrides") ?: JSONObject().also { state.put("overrides", it) }
            overrides.put(
                id,
                JSONObject()
                    .put("transport", transport)
                    .put("command", command)
                    .put("args", JSONArray(args))
                    .put("endpoint", endpoint)
                    .put("useMagpie", useMagpie)
                    .put("tlsPin", tlsPin),
            )
        } else {
            val custom = state.optJSONObject("custom") ?: JSONObject().also { state.put("custom", it) }
            val profile = RuntimeProfile(
                id = id,
                name = name,
                transport = transport,
                command = command,
                args = args,
                endpoint = endpoint,
                useMagpie = useMagpie,
                builtIn = false,
                tlsPin = tlsPin,
            )
            custom.put(id, profile.toJson())
        }
        state.put("updatedAt", System.currentTimeMillis())
        writeState(state)

        if (token != null) {
            saveToken(id, token)
        }
        return profile(id)!!
    }

    @Synchronized
    fun remove(id: String) {
        if (id == CODEX_ID || id == CLAUDE_ID || id == DSH_ID || id == AGY_ID || id == HOSTED_OPENCODE_ID) {
            throw IOException("INVALID_RUNTIME_CONFIG")
        }
        if (id == activeRuntimeId()) {
            throw IOException("INVALID_RUNTIME_CONFIG")
        }
        val state = readState()
        val custom = state.optJSONObject("custom")
        if (custom == null || !custom.has(id)) throw IOException("RUNTIME_NOT_FOUND")
        custom.remove(id)
        state.put("updatedAt", System.currentTimeMillis())
        writeState(state)
        deleteToken(id)
    }

    @Synchronized
    fun readToken(id: String): String {
        val file = tokenFile(id)
        if (!file.isFile) return ""
        return runCatching { file.readText(StandardCharsets.UTF_8).trim() }.getOrDefault("")
    }

    @Synchronized
    fun hasToken(id: String): Boolean = readToken(id).isNotEmpty()

    @Synchronized
    fun threadRuntimeId(threadId: String): String {
        val meta = readThreadMeta(threadId) ?: return CODEX_ID
        return meta.optString("runtimeId", CODEX_ID).ifEmpty { CODEX_ID }
    }

    @Synchronized
    fun threadRemoteSessionId(threadId: String): String {
        val meta = readThreadMeta(threadId) ?: return ""
        return meta.optString("remoteSessionId")
    }

    @Synchronized
    fun saveThreadMeta(threadId: String, runtimeId: String, remoteSessionId: String) {
        if (!THREAD_UUID.matches(threadId)) return
        threadsDir.mkdirs()
        val meta = JSONObject()
            .put("threadId", threadId)
            .put("runtimeId", runtimeId)
            .put("remoteSessionId", remoteSessionId)
            .put("createdAt", System.currentTimeMillis())
        writeFile(File(threadsDir, "$threadId.meta.json"), meta.toString())
    }

    fun savedAcpThreads(archived: Boolean = false): List<String> = threadsDir.list().orEmpty().mapNotNull { name ->
        if (!name.endsWith(".meta.json")) return@mapNotNull null
        val id = name.removeSuffix(".meta.json")
        val state = if (archived) SessionRemovals.State.ARCHIVED else SessionRemovals.State.ACTIVE
        if (threadRuntimeId(id) != CODEX_ID && removalState(id) == state) id else null
    }

    fun available(id: String): Boolean = removalState(id) == SessionRemovals.State.ACTIVE

    /** Archived and deleted threads of these runtimes are only marked so: no runtime holds that state for the phone, as Codex does for its own. */
    fun removalState(id: String): SessionRemovals.State {
        if (!THREAD_UUID.matches(id)) return SessionRemovals.State.ABSENT
        val marker = File(runtimeRoot, "thread-availability/$id.json")
        if (!marker.isFile) return SessionRemovals.State.ACTIVE
        val record = runCatching { JSONObject(marker.readText()) }.getOrNull()?.takeIf { it.optString("threadId") == id }
        return when (record?.optString("state")) {
            "current" -> SessionRemovals.State.ACTIVE
            "archived" -> SessionRemovals.State.ARCHIVED
            else -> SessionRemovals.State.ABSENT
        }
    }

    private fun readThreadMeta(threadId: String): JSONObject? {
        if (!THREAD_UUID.matches(threadId)) return null
        val file = File(threadsDir, "$threadId.meta.json")
        if (!file.isFile) return null
        return runCatching { JSONObject(file.readText(StandardCharsets.UTF_8)) }.getOrNull()?.takeIf { it.optString("threadId") == threadId }
    }

    private fun saveToken(id: String, token: String) {
        val trimmed = token.trim()
        if (trimmed.isEmpty()) {
            deleteToken(id)
            return
        }
        if (trimmed.length > 4096 || trimmed.any(Char::isISOControl)) {
            throw IOException("INVALID_CREDENTIAL")
        }
        secretRoot.mkdirs()
        val file = tokenFile(id)
        val tmp = File(secretRoot, "${file.name}.tmp")
        tmp.writeText(trimmed, StandardCharsets.UTF_8)
        tmp.setReadable(false, false)
        tmp.setWritable(false, false)
        tmp.setReadable(true, true)
        tmp.setWritable(true, true)
        if (!tmp.renameTo(file)) {
            tmp.delete()
            throw IOException("RUNTIME_CONFIG_SAVE_FAILED")
        }
    }

    private fun deleteToken(id: String) {
        val file = tokenFile(id)
        if (file.exists()) file.delete()
    }

    // ---- Per-runtime provider account & API key store (isolated under secretRoot, 0600) ----

    @Synchronized
    fun accountStatus(id: String): JSONObject {
        val target = profile(id) ?: throw IOException("RUNTIME_NOT_FOUND")
        if (id == AGY_ID) return agyStatus()
        val subSupported = target.isLocalOpenCode || supportsSubscription(target.id)
        if (target.id == CODEX_ID) {
            return JSONObject()
                .put("id", CODEX_ID)
                .put("provider", "openai")
                .put("connectionMode", "direct")
                .put("authMode", "subscription")
                .put("authKind", "subscription")
                .put("configured", true)
                .put("magpieModel", "")
                .put("keyMasked", "")
                .put("baseUrl", "")
                .put("supportsSubscription", true)
                .put("subscriptionLabel", "ChatGPT subscription")
                .put("subscription", JSONObject().put("supported", true).put("connected", false).put("phase", "idle").put("plan", "").put("code", "").put("url", ""))
                .put("updatedAt", 0L)
        }
        val metaFile = accountMetaFile(id)
        val meta = if (metaFile.isFile) {
            runCatching { JSONObject(metaFile.readText(StandardCharsets.UTF_8)) }.getOrDefault(JSONObject())
        } else JSONObject()

        val legacyAuthMode = meta.optString("authMode", "")
        val connectionMode = meta.optString(
            "connectionMode",
            if (legacyAuthMode == "magpie" || target.useMagpie) "magpie" else "direct",
        )
        val hasKey = apiKeyFile(id).isFile && readApiKey(id).isNotEmpty()
        val authKind = when {
            connectionMode == "magpie" -> "none"
            meta.has("authKind") -> meta.optString("authKind", "none")
            legacyAuthMode == "api_key" && hasKey -> "api_key"
            legacyAuthMode == "acp_oauth" || legacyAuthMode == "subscription" -> "subscription"
            else -> "none"
        }
        // A CLI login is bound to its Unix home. Never import the broker's private
        // credentials into the downloaded runtime or advertise a stale login.
        val staleLogin = ((id == CLAUDE_ID && authKind == "subscription") ||
            (target.isLocalOpenCode && meta.optString("subscriptionPhase") == "connected")) &&
            meta.optBoolean("hostedLogin", false) != hostedLogin(id)
        val subPhase = if (staleLogin) "reauth_required" else
            meta.optString("subscriptionPhase", if (authKind == "subscription") "connected" else "idle")
        val goModels = if (target.isLocalOpenCode && !staleLogin) meta.optJSONArray("goModels") ?: JSONArray() else JSONArray()
        val goModel = meta.optString("goModel")
        val goConnected = target.isLocalOpenCode && subPhase == "connected" && goModel.isNotBlank() &&
            (0 until goModels.length()).any { goModels.optString(it) == goModel }
        val subConnected = if (target.isLocalOpenCode) goConnected else authKind == "subscription" && subPhase == "connected"
        val model = meta.optString("magpieModel")
        val configured = when {
            target.isLocalOpenCode && connectionMode == "magpie" -> OPENCODE_MODEL.matches(model)
            target.isLocalOpenCode && authKind == "api_key" -> connectionMode == "direct" && hasKey &&
                validDirectModel(meta.optString("directModel")) && validDirectUrl(meta.optString("baseUrl"))
            target.isLocalOpenCode -> connectionMode == "direct" && authKind == "subscription" && goConnected
            connectionMode == "magpie" -> true
            connectionMode == "direct" -> (authKind == "api_key" && hasKey) || subConnected
            else -> false
        }
        val compatAuthMode = when {
            connectionMode == "magpie" -> "magpie"
            authKind == "api_key" && hasKey -> "api_key"
            subConnected -> "subscription"
            else -> "none"
        }
        return JSONObject()
            .put("id", id)
            .put("provider", providerForRuntime(id))
            .put("connectionMode", connectionMode)
            .put("authMode", compatAuthMode)
            .put("authKind", if (configured || subPhase == "pending") authKind else "none")
            .put("configured", configured)
            .put("openCode", target.isLocalOpenCode)
            .put("directModel", meta.optString("directModel"))
            .put("goModel", if (goConnected) goModel else "")
            .put("goModels", goModels)
            .put("magpieModel", model)
            .put("keyMasked", if ((target.isLocalOpenCode || authKind == "api_key") && hasKey) meta.optString("keyMasked", "Configured") else "")
            .put("baseUrl", meta.optString("baseUrl"))
            .put("supportsSubscription", subSupported)
            .put("subscriptionLabel", if (target.isLocalOpenCode) "OpenCode Go" else subscriptionLabelForRuntime(id))
            .put(
                "subscription",
                JSONObject()
                    .put("supported", subSupported)
                    .put("connected", subConnected)
                    .put("phase", subPhase)
                    .put("plan", if (staleLogin) "" else meta.optString("subscriptionPlan"))
                    .put("code", if (staleLogin) "" else meta.optString("subscriptionCode"))
                    .put("url", if (staleLogin) "" else meta.optString("subscriptionUrl")),
            )
            .put("updatedAt", meta.optLong("updatedAt", 0L))
    }

    @Synchronized
    fun allAccountStatuses(): JSONArray {
        val arr = JSONArray()
        for (p in profiles()) {
            arr.put(accountStatus(p.id))
        }
        return arr
    }

    /** Keep all supplied fields until the local OpenCode policy has validated the route. */
    @Synchronized
    fun saveAccount(id: String, input: JSONObject): JSONObject {
        if (id == AGY_ID) {
            if (input.optString("connectionMode") != "direct" || input.optString("authKind") != "subscription" ||
                listOf("authMode", "apiKey", "magpieModel", "goModel", "baseUrl").any(input::has))
                throw IOException("UNSUPPORTED_RUNTIME_CAPABILITY")
            val state = agyStatus()
            if (!state.getBoolean("configured")) throw IOException("AGY_SIGN_IN_REQUIRED")
            val model = input.opt("directModel") as? String ?: throw IOException("INVALID_ARGUMENT")
            val available = state.getJSONArray("models")
            val choices = (0 until available.length()).map { available.getString(it) }
            if (model !in choices) throw IOException("AGY_MODEL_UNAVAILABLE")
            return connectAgy(choices, model)
        }
        val baseUrl = input.optString("baseUrl")
        val apiKey = if (input.has("apiKey")) input.optString("apiKey") else null
        val legacy = !input.has("connectionMode")
        if (legacy || input.has("authMode")) {
            val mode = input.getString("authMode")
            if (profile(id)?.isLocalOpenCode == true) {
                if (legacy && mode == "api_key" && !input.has("goModel") && !input.has("magpieModel") &&
                    input.optString("authKind", "api_key") == "api_key")
                    return saveAccount(id, "direct", "api_key", "", baseUrl, apiKey, input.optString("directModel"))
                if (mode.trim() != "magpie" || input.optString("connectionMode", "magpie") != "magpie")
                    throw IOException("UNSUPPORTED_RUNTIME_CAPABILITY")
            } else if (legacy) {
                return saveAccount(id, mode, baseUrl, apiKey)
            }
        }
        return saveAccount(id, if (legacy) "magpie" else input.getString("connectionMode"),
            input.optString("authKind"), input.optString("magpieModel"), baseUrl, apiKey,
            input.optString("directModel"), input.optString("goModel"))
    }

    @Synchronized
    fun saveAccount(
        id: String,
        connectionMode: String,
        authKind: String,
        magpieModel: String,
        baseUrl: String,
        apiKey: String?,
        directModel: String = "",
        goModel: String = "",
    ): JSONObject {
        val target = profile(id) ?: throw IOException("RUNTIME_NOT_FOUND")
        if (target.id == CODEX_ID || id == AGY_ID) throw IOException("INVALID_RUNTIME_CONFIG")
        val connMode = connectionMode.trim()
        if (connMode !in setOf("direct", "magpie")) throw IOException("INVALID_ARGUMENT")
        val cleanBase = baseUrl.trim()
        if (cleanBase.isNotEmpty() && !VALID_BASE_URL.matches(cleanBase)) throw IOException("INVALID_ARGUMENT")
        val cleanModel = magpieModel.trim()
        if (cleanModel.length > 160 || cleanModel.any(Char::isISOControl)) throw IOException("INVALID_ARGUMENT")
        val existingMeta = if (accountMetaFile(id).isFile) {
            runCatching { JSONObject(accountMetaFile(id).readText(StandardCharsets.UTF_8)) }.getOrDefault(JSONObject())
        } else JSONObject()

        val oc = target.isLocalOpenCode
        if ((!oc || connMode != "direct") && (directModel.isNotEmpty() || goModel.isNotEmpty()))
            throw IOException("INVALID_ARGUMENT")
        val directKey = connMode == "direct" && (authKind.trim() == "api_key" || (authKind.isBlank() && apiKey != null))
        val savedBase = existingMeta.optString("baseUrl")
        val keyModel = directModel.ifBlank { existingMeta.optString("directModel").ifBlank { "gpt-4.1-mini" } }
        val requestedGo = goModel.ifBlank { existingMeta.optString("goModel") }
        if (oc) {
            when {
                connMode == "magpie" -> {
                    if (authKind.trim() !in setOf("", "none") || apiKey != null || cleanBase.isNotEmpty())
                        throw IOException("UNSUPPORTED_RUNTIME_CAPABILITY")
                    if (!OPENCODE_MODEL.matches(cleanModel)) throw IOException("INVALID_ARGUMENT")
                }
                directKey -> {
                    if (goModel.isNotEmpty() || !validDirectUrl(cleanBase) || !validDirectModel(keyModel) || cleanModel.isNotEmpty())
                        throw IOException("INVALID_ARGUMENT")
                    // A new origin requires a new explicit credential.
                    if (apiKey == null && cleanBase != savedBase) throw IOException("INVALID_CREDENTIAL")
                }
                authKind == "subscription" -> {
                    val models = accountStatus(id).getJSONArray("goModels")
                    if (apiKey != null || directModel.isNotEmpty() || cleanBase.isNotEmpty() || cleanModel.isNotEmpty() ||
                        existingMeta.optString("subscriptionPhase") != "connected" ||
                        (0 until models.length()).none { models.optString(it) == requestedGo })
                        throw IOException("INVALID_CREDENTIAL")
                }
                else -> throw IOException("INVALID_ARGUMENT")
            }
        }
        val resolvedAuthKind: String
        var masked = existingMeta.optString("keyMasked")
        var subPhase = existingMeta.optString("subscriptionPhase", "idle")

        if (connMode == "magpie") {
            resolvedAuthKind = "none"
        } else {
            val kind = authKind.trim().ifEmpty { if (apiKey != null) "api_key" else "subscription" }
            if (kind !in setOf("api_key", "subscription", "none")) throw IOException("INVALID_ARGUMENT")
            if (kind == "subscription" && !oc && !supportsSubscription(id)) throw IOException("UNSUPPORTED_RUNTIME_CAPABILITY")
            resolvedAuthKind = kind
            if (kind == "api_key") {
                val raw = (apiKey ?: readApiKey(id)).trim()
                if (raw.isEmpty() || raw.length > 4096 || raw.any { it.isWhitespace() || it.isISOControl() }) {
                    throw IOException("INVALID_CREDENTIAL")
                }
                writeSecretFile(apiKeyFile(id), raw)
                masked = maskSecret(raw)
                if (!oc) subPhase = "idle"
            } else if (kind == "subscription") {
                subPhase = if (subPhase == "connected") "connected" else "idle"
            }
        }

        val compatAuthMode = when {
            connMode == "magpie" -> "magpie"
            resolvedAuthKind == "api_key" -> "api_key"
            resolvedAuthKind == "subscription" && subPhase == "connected" -> "subscription"
            else -> "none"
        }

        secretRoot.mkdirs()
        val meta = JSONObject()
            .put("id", id)
            .put("connectionMode", connMode)
            .put("authMode", compatAuthMode)
            .put("authKind", resolvedAuthKind)
            .put("magpieModel", cleanModel)
            .put("keyMasked", if (resolvedAuthKind == "api_key") masked else existingMeta.optString("keyMasked"))
            .put("baseUrl", if (oc && !directKey) savedBase else cleanBase)
            .put("directModel", if (oc && directKey) keyModel else existingMeta.optString("directModel"))
            .put("goModel", if (oc && resolvedAuthKind == "subscription") requestedGo else existingMeta.optString("goModel"))
            .put("goModels", existingMeta.optJSONArray("goModels"))
            .put("hostedLogin", existingMeta.optBoolean("hostedLogin", false))
            .put("subscriptionPhase", subPhase)
            .put("subscriptionPlan", existingMeta.optString("subscriptionPlan"))
            .put("updatedAt", System.currentTimeMillis())
        accountChanged(id)
        writeSecretFile(accountMetaFile(id), meta.toString())
        return accountStatus(id)
    }

    /** Convenience overload supporting legacy `authMode` (`api_key` | `magpie` | `acp_oauth` | `subscription`). */
    @Synchronized
    fun saveAccount(id: String, authMode: String, baseUrl: String, apiKey: String?): JSONObject {
        val m = authMode.trim()
        return when (m) {
            "magpie" -> saveAccount(id, "magpie", "none", "", baseUrl, apiKey)
            "api_key" -> saveAccount(id, "direct", "api_key", "", baseUrl, apiKey)
            "acp_oauth", "subscription" -> saveAccount(id, "direct", "subscription", "", baseUrl, null)
            else -> throw IOException("INVALID_ARGUMENT")
        }
    }

    // Only catalog ids and a choice are broker-owned. The CLI's credentials stay in the host.
    private fun agyStatus(): JSONObject {
        val path = accountMetaFile(AGY_ID)
        val saved = if (path.isFile) runCatching { JSONObject(path.readText()) }.getOrNull() else null
        val models = saved?.optJSONArray("models") ?: JSONArray()
        val connected = models.length() > 0
        val choice = saved?.optString("directModel").orEmpty()
        val current = choice.takeIf { id -> (0 until models.length()).any { models.optString(it) == id } }.orEmpty()
        return JSONObject().put("id", AGY_ID).put("provider", "google").put("connectionMode", "direct")
            .put("supportsSubscription", true).put("subscriptionLabel", "Google")
            .put("authMode", if (connected) "subscription" else "none")
            .put("authKind", if (connected) "subscription" else "none")
            .put("configured", connected).put("directModel", current).put("models", models)
            .put("updatedAt", saved?.optLong("updatedAt") ?: 0L)
            .put("subscription", JSONObject().put("supported", true).put("connected", connected)
                .put("phase", if (connected) "connected" else "idle")
                .put("error", if (connected && current.isEmpty()) "AGY_MODEL_UNAVAILABLE" else ""))
    }

    @Synchronized
    fun connectAgy(models: List<String>, selected: String? = null): JSONObject {
        if (models.isEmpty() || models.size > 256 || models.any { !AgyProtocol.modelId(it) })
            throw IOException("AGY_MODEL_LIST_UNAVAILABLE")
        val old = agyStatus()
        // A retired model needs explicit reselection. Do not silently change a user's choice.
        val chosen = selected ?: if (old.getBoolean("configured")) old.getString("directModel") else models.first()
        if (selected != null && chosen !in models) throw IOException("AGY_MODEL_UNAVAILABLE")
        val meta = JSONObject().put("models", JSONArray(models.distinct())).put("directModel", chosen)
            .put("updatedAt", System.currentTimeMillis())
        writeSecretFile(accountMetaFile(AGY_ID), meta.toString())
        if (old.getString("directModel") != agyStatus().getString("directModel")) accountChanged(AGY_ID)
        return agyStatus()
    }

    @Synchronized
    fun connectGo(id: String, models: List<String>): JSONObject {
        if (profile(id)?.isLocalOpenCode != true || models.isEmpty() || models.any { !validDirectModel(it) })
            throw IOException("ACCOUNT_LOGIN_FAILED")
        val file = accountMetaFile(id)
        val meta = if (file.isFile) JSONObject(file.readText()) else JSONObject()
        val chosen = meta.optString("goModel").takeIf { it in models } ?: "kimi-k3".takeIf { it in models } ?: models.first()
        secretRoot.mkdirs()
        writeSecretFile(file, meta.put("id", id).put("connectionMode", "direct").put("authKind", "subscription")
            .put("authMode", "subscription").put("hostedLogin", hostedLogin(id)).put("subscriptionPhase", "connected")
            .put("subscriptionPlan", "OpenCode Go").put("goModels", JSONArray(models)).put("goModel", chosen)
            .put("updatedAt", System.currentTimeMillis()).toString())
        return accountStatus(id)
    }

    /** Refresh the signed-in Go catalog. Keeps the selected route, auth kind and any direct key. */
    @Synchronized
    fun refreshGoModels(id: String, models: List<String>): JSONObject {
        if (profile(id)?.isLocalOpenCode != true || models.isEmpty() || models.any { !validDirectModel(it) })
            throw IOException("ACCOUNT_LOGIN_FAILED")
        val file = accountMetaFile(id)
        if (!file.isFile) throw IOException("ACCOUNT_LOGIN_FAILED")
        val meta = JSONObject(file.readText())
        val chosen = meta.optString("goModel").takeIf { it in models } ?: "kimi-k3".takeIf { it in models } ?: models.first()
        writeSecretFile(file, meta.put("goModels", JSONArray(models)).put("goModel", chosen)
            .put("updatedAt", System.currentTimeMillis()).toString())
        return accountStatus(id)
    }

    @Synchronized
    fun updateSubscriptionState(id: String, phase: String, plan: String = "", code: String = "", url: String = ""): JSONObject {
        val target = profile(id) ?: throw IOException("RUNTIME_NOT_FOUND")
        if (id == AGY_ID || !supportsSubscription(target.id)) throw IOException("UNSUPPORTED_RUNTIME_CAPABILITY")
        val meta = if (accountMetaFile(id).isFile) {
            runCatching { JSONObject(accountMetaFile(id).readText(StandardCharsets.UTF_8)) }.getOrDefault(JSONObject())
        } else JSONObject()
        meta.put("id", id)
            .put("connectionMode", "direct")
            .put("authKind", if (phase == "idle") meta.optString("authKind", "none") else "subscription")
            .put("authMode", if (phase == "connected") "subscription" else "none")
            .put("hostedLogin", hostedLogin(id))
            .put("subscriptionPhase", phase)
            .put("subscriptionPlan", plan)
            .put("subscriptionCode", code)
            .put("subscriptionUrl", url)
            .put("updatedAt", System.currentTimeMillis())
        accountChanged(id)
        writeSecretFile(accountMetaFile(id), meta.toString())
        return accountStatus(id)
    }

    @Synchronized
    fun clearAccount(id: String): JSONObject {
        val target = profile(id) ?: throw IOException("RUNTIME_NOT_FOUND")
        if (target.id == CODEX_ID) throw IOException("INVALID_RUNTIME_CONFIG")
        accountChanged(id)
        apiKeyFile(id).let { if (it.exists()) it.delete() }
        accountMetaFile(id).let { if (it.exists()) it.delete() }
        return accountStatus(id)
    }

    @Synchronized
    fun readApiKey(id: String): String {
        val file = apiKeyFile(id)
        if (!file.isFile) return ""
        return runCatching { file.readText(StandardCharsets.UTF_8).trim() }.getOrDefault("")
    }

    private fun writeSecretFile(file: File, content: String) {
        secretRoot.mkdirs()
        val tmp = File(secretRoot, "${file.name}.tmp")
        tmp.writeText(content, StandardCharsets.UTF_8)
        tmp.setReadable(false, false)
        tmp.setWritable(false, false)
        tmp.setReadable(true, true)
        tmp.setWritable(true, true)
        if (!tmp.renameTo(file)) {
            tmp.delete()
            throw IOException("RUNTIME_CONFIG_SAVE_FAILED")
        }
    }

    private fun apiKeyFile(id: String): File =
        File(secretRoot, id.replace(':', '_') + ".apikey")

    private fun accountMetaFile(id: String): File =
        File(secretRoot, id.replace(':', '_') + ".account.json")

    private fun tokenFile(id: String): File =
        File(secretRoot, id.replace(':', '_') + ".token")

    private fun readState(): JSONObject {
        if (!configFile.isFile) return JSONObject().put("active", CODEX_ID)
        return runCatching { JSONObject(configFile.readText(StandardCharsets.UTF_8)) }
            .getOrElse { JSONObject().put("active", CODEX_ID) }
    }

    private fun writeState(state: JSONObject) {
        runtimeRoot.mkdirs()
        writeFile(configFile, state.toString())
    }

    private fun writeFile(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content, StandardCharsets.UTF_8)
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw IOException("RUNTIME_CONFIG_SAVE_FAILED")
        }
    }

    companion object {
        const val CODEX_ID = "codex"
        const val CLAUDE_ID = "claude"
        const val DSH_ID = "dsh"
        const val AGY_ID = "agy"
        const val AGY_COMMAND = "/system_ext/bin/agy-acp"
        fun isAgyLauncher(command: String) = command.isNotEmpty() && File(command).normalize().path == AGY_COMMAND
        const val HOSTED_OPENCODE_ID = "opencode"
        private const val HOSTED_OPENCODE_COMMAND = "/system_ext/bin/opencode-acp"
        private const val OPENCODE_ID = "acp:opencode"
        private const val OPENCODE_COMMAND = "/data/local/agentos/bin/opencode"
        // Match the launcher's model alphabet. An empty model uses Magpie's default.
        private val OPENCODE_MODEL = Regex("[A-Za-z0-9._/-]{0,160}")
        internal fun validDirectModel(id: String) = id.isNotEmpty() && OPENCODE_MODEL.matches(id) &&
            id.split('/').none { it.isBlank() || it == "." || it == ".." }
        internal fun validDirectUrl(url: String): Boolean {
            if (url.isEmpty()) return true
            if (url.length > 512 || !Regex("https://[A-Za-z0-9.-]+(:[0-9]{1,5})?(/[a-zA-Z0-9._~/-]*)?").matches(url)) return false
            return runCatching {
                val uri = java.net.URI(url)
                !uri.host.isNullOrEmpty() && uri.host.contains('.') && uri.port != 0 && uri.port <= 65535 &&
                    uri.normalize() == uri && !localHost(uri.host)
            }.getOrDefault(false)
        }

        /**
         * A key and prompts must never go to a listener on this phone. Besides 127.x, URL parsers
         * (OpenCode's included) reach this host through 0.x, link-local and shorthand forms such as
         * 0x7f.1 or 2130706433, and through localhost names. Names that merely resolve here are
         * left to the network guard.
         */
        internal fun localHost(raw: String): Boolean {
            val host = raw.lowercase().removeSuffix(".")
            if (host == "localhost" || host.endsWith(".localhost")) return true
            val address = looseIpv4(host) ?: return false
            val first = (address ushr 24).toInt()
            val second = ((address ushr 16) and 0xff).toInt()
            return first == 127 || first == 0 || (first == 169 && second == 254)
        }

        /** WHATWG IPv4 parsing: 1–4 parts, each decimal, 0x hex or 0-prefixed octal. */
        internal fun looseIpv4(host: String): Long? {
            val parts = host.split('.')
            if (parts.isEmpty() || parts.size > 4 || parts.any { it.isEmpty() }) return null
            val values = parts.map { part ->
                when {
                    part.startsWith("0x") -> if (part.length == 2) 0L else part.substring(2).toLongOrNull(16)
                    part.length > 1 && part.startsWith("0") -> part.substring(1).toLongOrNull(8)
                    else -> part.toLongOrNull(10)
                } ?: return null
            }
            if (values.dropLast(1).any { it > 255 }) return null
            val last = values.last()
            if (last >= 1L shl (8 * (5 - values.size))) return null
            var address = 0L
            values.dropLast(1).forEachIndexed { index, value -> address = address or (value shl (24 - 8 * index)) }
            return address or last
        }
        internal fun isOpenCode(id: String) = id == OPENCODE_ID || id == HOSTED_OPENCODE_ID
        internal fun isOpenCodeLauncher(command: String) =
            File(command).normalize().path in setOf(OPENCODE_COMMAND, HOSTED_OPENCODE_COMMAND)
        internal val RuntimeProfile.isLocalOpenCode: Boolean
            get() = transport == RuntimeProfile.TRANSPORT_ACP_STDIO &&
                ((id == OPENCODE_ID && command == OPENCODE_COMMAND) ||
                    (builtIn && id == HOSTED_OPENCODE_ID && command == HOSTED_OPENCODE_COMMAND))
        internal val RuntimeProfile.validOpenCodeArgs: Boolean
            get() = if (id == HOSTED_OPENCODE_ID) args.isEmpty() else args == listOf("acp")

        private val CUSTOM_ID_PATTERN = Regex("acp:[a-z0-9][a-z0-9_-]{0,31}")
        private val THREAD_UUID = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
        private val LOOPBACK_ENDPOINT = Regex("^(127\\.0\\.0\\.1|localhost):([1-9][0-9]{0,4})$")
        private val TLS_ENDPOINT = Regex("^tls://([A-Za-z0-9.-]+):([1-9][0-9]{0,4})$")
        private val SPKI_PIN = Regex("^sha256/[A-Za-z0-9+/=]{32,64}$")
        private val VALID_BASE_URL = Regex("^(https://[^\\s/$.?#].[^\\s]*|http://(127\\.0\\.0\\.1|localhost)(:[0-9]{1,5})?(/.*)?)$")
        private val ALLOWED_BINARY_PREFIXES = listOf("/system_ext/bin/", "/data/local/agentos/bin/", "/data/local/agentos/runtimes/")

        fun providerForRuntime(id: String): String = when (id) {
            AGY_ID -> "google"
            CODEX_ID -> "openai"
            CLAUDE_ID -> "anthropic"
            DSH_ID -> "deepseek"
            else -> "custom"
        }

        fun supportsSubscription(id: String): Boolean = when (id) {
            CODEX_ID, CLAUDE_ID, AGY_ID -> true
            else -> false
        }

        fun subscriptionLabelForRuntime(id: String): String = when (id) {
            AGY_ID -> "Google"
            CODEX_ID -> "ChatGPT subscription"
            CLAUDE_ID -> "Claude Pro / Max subscription"
            else -> ""
        }

        fun maskSecret(secret: String): String = when {
            secret.length <= 8 -> "••••"
            secret.length <= 14 -> "${secret.take(3)}…${secret.takeLast(3)}"
            else -> "${secret.take(7)}…${secret.takeLast(4)}"
        }

        fun validateTcpEndpoint(endpoint: String, tlsPin: String) {
            val loopback = LOOPBACK_ENDPOINT.matchEntire(endpoint)
            if (loopback != null) {
                val port = loopback.groupValues[2].toIntOrNull() ?: throw IOException("INVALID_RUNTIME_CONFIG")
                if (port !in 1..65535) throw IOException("INVALID_RUNTIME_CONFIG")
                return
            }
            val tls = TLS_ENDPOINT.matchEntire(endpoint) ?: throw IOException("INVALID_RUNTIME_CONFIG")
            val port = tls.groupValues[2].toIntOrNull() ?: throw IOException("INVALID_RUNTIME_CONFIG")
            if (port !in 1..65535 || !SPKI_PIN.matches(tlsPin)) throw IOException("INVALID_RUNTIME_CONFIG")
        }

        private fun builtInName(id: String): String = when (id) {
            CODEX_ID -> "Codex"
            CLAUDE_ID -> "Claude Code"
            DSH_ID -> "DeepSeek Harness"
            else -> id
        }

        private fun resolveBuiltInBinary(name: String): String {
            if (RuntimeHostClient.enabled) return "/system_ext/bin/$name"
            val local = File("/data/local/agentos/bin/$name")
            if (local.isFile && local.canExecute()) return local.path
            return "/system_ext/bin/$name"
        }

        fun builtInProfiles(): List<RuntimeProfile> = listOf(
            RuntimeProfile(
                id = CODEX_ID,
                name = "Codex",
                transport = RuntimeProfile.TRANSPORT_CODEX,
                command = "/system_ext/bin/codex",
                args = listOf("app-server"),
                builtIn = true,
            ),
            RuntimeProfile(
                id = CLAUDE_ID,
                name = "Claude Code",
                transport = RuntimeProfile.TRANSPORT_ACP_STDIO,
                command = resolveBuiltInBinary("claude-acp"),
                args = emptyList(),
                useMagpie = false,
                builtIn = true,
            ),
            RuntimeProfile(
                id = DSH_ID,
                name = "DeepSeek Harness",
                transport = RuntimeProfile.TRANSPORT_ACP_STDIO,
                command = resolveBuiltInBinary("dsh-acp"),
                args = emptyList(),
                useMagpie = false,
                builtIn = true,
            ),
        )
    }
}

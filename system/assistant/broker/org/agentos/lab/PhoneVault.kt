package org.agentos.lab

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Locale

/**
 * Broker-side orchestrator for Taku Agent Vault (`vault_list`, `vault_fill`, `vault_generate_login`,
 * and Shortcut Engine v2 HTTPS `{{vault:...}}` resolution).
 *
 * Plaintext secrets never enter tool inputs, tool outputs, logs, transcripts, or argv.
 */
object PhoneVault {
    data class Mapping(
        val field: String,
        val selector: String?,
        val nodeId: Int?,
        val resourceId: String?,
    )

    data class PreparedFill(
        val threadId: String,
        val turnId: String,
        val userId: Int,
        val vaultId: String,
        val targetType: String, // "web" | "native"
        val sessionId: String?,
        val documentId: String?,
        val targetKey: String,
        val originOrPkg: String,
        val frameOrigin: String?,
        val mappings: List<Mapping>,
        val submit: Boolean,
        val displayId: Int,
        val allocationId: String,
        val controlRevision: Long,
        val surfLeaseJson: JSONObject?,
        val label: String,
        val maskedHint: String,
        val requiresConfirmation: Boolean,
        val requireBiometric: Boolean,
        val canAlwaysAllow: Boolean,
        val originMismatchWarning: Boolean,
        val maskScreenshots: Boolean,
        val grantNonce: String?,
        /** Native fills: the action target bound at preparation, checked again right before typing. */
        val screenTarget: JSONObject? = null,
    ) {
        fun approvalReason(): String {
            val fieldsList = mappings.joinToString(", ") { it.field }
            val warn = if (originMismatchWarning) " [WARNING: destination does not match saved site/app]" else ""
            return "Allow Taku Agent to blindly fill $label ($maskedHint) into $originOrPkg? Fields: $fieldsList.$warn"
        }

        fun approvalDetails(): JSONObject = JSONObject()
            .put("vaultId", vaultId)
            .put("label", label)
            .put("maskedHint", maskedHint)
            .put("destination", originOrPkg)
            .put("fields", JSONArray(mappings.map { it.field }))
            .put("requireBiometric", requireBiometric)
            .put("canAlwaysAllow", canAlwaysAllow)
            .put("originMismatchWarning", originMismatchWarning)
    }

    @JvmStatic
    fun definitions(): List<JSONObject> {
        val listProps = JSONObject()
            .put("kind", JSONObject().put("type", "string").put("enum", JSONArray()
                .put("login").put("card").put("totp").put("api_key").put("identity").put("ephemeral_otp")))
            .put("domain", PhoneNativeTools.string(256))
            .put("packageName", PhoneNativeTools.string(200))
            .put("query", PhoneNativeTools.string(160))

        val mappingItem = JSONObject()
            .put("type", "object")
            .put("additionalProperties", false)
            .put("required", JSONArray().put("field"))
            .put("properties", JSONObject()
                .put("field", PhoneNativeTools.string(64))
                .put("selector", PhoneNativeTools.string(512))
                .put("nodeId", JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 5000))
                .put("resourceId", PhoneNativeTools.string(200)))

        val fillProps = JSONObject()
            .put("vaultId", PhoneNativeTools.string(80))
            .put("target", JSONObject().put("type", "string").put("enum", JSONArray().put("web").put("native")))
            .put("sessionId", PhoneNativeTools.string(120))
            .put("documentId", PhoneNativeTools.string(120))
            .put("mappings", JSONObject().put("type", "array").put("minItems", 1).put("maxItems", 12).put("items", mappingItem))
            .put("submit", JSONObject().put("type", "boolean"))

        val genProps = JSONObject()
            .put("label", PhoneNativeTools.string(120))
            .put("username", PhoneNativeTools.string(160))
            .put("origin", PhoneNativeTools.string(512))
            .put("length", JSONObject().put("type", "integer").put("minimum", 14).put("maximum", 64))

        return listOf(
            JSONObject()
                .put("type", "function")
                .put("name", "vault_list")
                .put("description", "Read-only discovery of safe metadata in Taku Agent Vault (opaque vaultId, label, maskedHint such as 'Visa •••• 4242', username, and available field names). Never returns plaintext secrets.")
                .put("inputSchema", JSONObject().put("type", "object").put("properties", listProps)
                    .put("required", JSONArray()).put("additionalProperties", false)),
            JSONObject()
                .put("type", "function")
                .put("name", "vault_fill")
                .put("description", "Blindly fill saved credentials, credit cards, TOTP 2FA codes, or ephemeral SMS OTPs from Taku Vault into a verified Taku Surf webpage (target='web') or native Android app on your BScreen (target='native'). Secrets are injected directly by the OS without entering your context. For target='web', provide sessionId and documentId from surf; selector is optional (Surf matches fields automatically if omitted). Web pages must be HTTPS. After a web fill, the filled origin is secret-tainted for the rest of that Surf session (back/forward included), so Runtime.evaluate and document-start scripts there fail with DOCUMENT_SECRET_TAINTED; use submit=true, BScreen taps or inspect_ui instead. A native fill types only while you still control the screen in this turn.")
                .put("inputSchema", JSONObject().put("type", "object").put("properties", fillProps)
                    .put("required", JSONArray().put("vaultId").put("target").put("mappings")).put("additionalProperties", false)),
            JSONObject()
                .put("type", "function")
                .put("name", "vault_generate_login")
                .put("description", "Create a new login entry in Taku Vault with a cryptographically strong random password generated inside the Vault, bound to an HTTPS origin. Returns only the new vaultId and metadata (never the password), which you can then fill into a signup form with vault_fill.")
                .put("inputSchema", JSONObject().put("type", "object").put("properties", genProps)
                    .put("required", JSONArray().put("label").put("username").put("origin")).put("additionalProperties", false)),
        )
    }

    @JvmStatic
    fun executeList(call: JSONObject): JSONObject {
        val args = call.optJSONObject("arguments") ?: JSONObject()
        val query = JSONObject()
        for (k in listOf("kind", "domain", "packageName", "query")) {
            val v = args.optString(k, "").trim()
            if (v.isNotEmpty()) query.put(k, v)
        }
        val user = PhoneSurf.currentUser()
        val env = PhoneVaultProvider.call(user, "items/list", query, null)
        return toolEnvelope(env)
    }

    @JvmStatic
    fun executeGenerateLogin(call: JSONObject): JSONObject {
        val args = call.optJSONObject("arguments") ?: throw IOException("INVALID_ARGUMENT")
        val label = args.optString("label", "").trim()
        val username = args.optString("username", "").trim()
        val origin = args.optString("origin", "").trim()
        if (label.isEmpty() || username.isEmpty() || origin.isEmpty()) throw IOException("INVALID_ARGUMENT")
        val payload = JSONObject()
            .put("label", label)
            .put("username", username)
            .put("origins", JSONArray().put(origin))
        if (args.has("length")) payload.put("length", args.getInt("length"))
        val user = PhoneSurf.currentUser()
        val env = PhoneVaultProvider.call(user, "items/generate", payload, null)
        return toolEnvelope(env)
    }

    @JvmStatic
    fun prepareFill(call: JSONObject): PreparedFill {
        val threadId = call.optString("threadId", "").trim()
        val turnId = call.optString("turnId", "").trim()
        val args = call.optJSONObject("arguments") ?: throw IOException("INVALID_ARGUMENT")
        val vaultId = args.optString("vaultId", "").trim()
        val target = args.optString("target", "").trim()
        val submit = args.optBoolean("submit", false)
        val rawMappings = args.optJSONArray("mappings") ?: throw IOException("INVALID_ARGUMENT")
        if (vaultId.isEmpty() || target !in setOf("web", "native") || rawMappings.length() == 0) {
            throw IOException("INVALID_ARGUMENT")
        }

        val mappings = ArrayList<Mapping>(rawMappings.length())
        for (i in 0 until rawMappings.length()) {
            val m = rawMappings.optJSONObject(i) ?: throw IOException("INVALID_ARGUMENT")
            val field = m.optString("field", "").trim()
            if (field.isEmpty()) throw IOException("INVALID_ARGUMENT")
            val selector = m.optString("selector", "").trim().takeIf { it.isNotEmpty() }
            val nodeId = if (m.has("nodeId")) m.getInt("nodeId") else null
            val resourceId = m.optString("resourceId", "").trim().takeIf { it.isNotEmpty() }
            mappings.add(Mapping(field, selector, nodeId, resourceId))
        }

        val userId = PhoneSurf.currentUser()
        val displayId: Int
        val allocationId: String
        val controlRevision: Long
        val targetKey: String
        val originOrPkg: String
        var surfLeaseJson: JSONObject? = null
        var sessionId: String? = null
        var documentId: String? = null
        var screenTarget: JSONObject? = null

        if (target == "web") {
            sessionId = args.optString("sessionId", "").trim()
            documentId = args.optString("documentId", "").trim()
            if (sessionId.isEmpty() || documentId.isEmpty()) throw IOException("INVALID_ARGUMENT")
            val lease = DedicatedScreensOnDevice.shared().browserLease(threadId, turnId)
            displayId = lease.getInt("displayId")
            allocationId = lease.getString("allocationId")
            controlRevision = lease.getLong("controlRevision")
            surfLeaseJson = JSONObject()
                .put("threadId", threadId)
                .put("turnId", turnId)
                .put("screenKey", lease.getString("screenKey"))
                .put("generation", lease.getString("generation"))
                .put("allocationId", allocationId)
                .put("controlRevision", controlRevision)
                .put("displayId", displayId)
                .put("userId", lease.getInt("userId"))

            // Query authoritative committed origin directly from Taku Surf
            val pageInfoReq = JSONObject()
                .put("method", "vault/pageInfo")
                .put("args", JSONObject().put("sessionId", sessionId).put("documentId", documentId))
                .put("lease", surfLeaseJson)
            val pageInfoEnv = PhoneSurfProvider.call(userId, PhoneSurf.AUTHORITY, "agent/execute", pageInfoReq) {}
            if (!pageInfoEnv.optBoolean("ok", false)) {
                throw IOException(pageInfoEnv.optString("code", "STALE_TARGET"))
            }
            val pageInfo = pageInfoEnv.getJSONObject("result")
            originOrPkg = pageInfo.optString("origin", "").trim()
            if (originOrPkg.isEmpty()) throw IOException("ORIGIN_MISMATCH")
            targetKey = documentId
        } else {
            val screens = DedicatedScreensOnDevice.shared()
            val described = screens.describe(threadId)
            displayId = described.optInt("displayId", -1)
            // The same check every input tool makes: this turn, the agent in control, an App held.
            // The ledger description alone would accept a paused screen or an ended turn.
            val target = screens.actionTarget(threadId, turnId)
            allocationId = target.getString("allocationId")
            controlRevision = target.getLong("controlRevision")
            if (displayId <= 0 || allocationId.isEmpty()) throw IOException("APPS_NOT_REQUESTED")
            if (allocationId != described.optString("allocationId") ||
                target.getString("generation") != described.optString("generation")
            ) throw IOException("STALE_TARGET")
            screenTarget = target
            originOrPkg = topPackageOnDisplay(displayId) ?: throw IOException("STALE_TARGET")
            WorkspacePolicy.requireAppAllowed(originOrPkg)
            targetKey = originOrPkg
        }

        val prepArgs = JSONObject()
            .put("vaultId", vaultId)
            .put("targetType", target)
            .put("targetKey", targetKey)
            .put("originOrPkg", originOrPkg)
            .put("threadId", threadId)
            .put("turnId", turnId)
            .put("allocationId", allocationId)
            .put("controlRevision", controlRevision)
            .put("fields", JSONArray(mappings.map { it.field }))

        val prepEnv = PhoneVaultProvider.call(userId, "internal/prepareFill", prepArgs, null)
        if (!prepEnv.optBoolean("ok", false)) {
            throw IOException(prepEnv.optString("code", "VAULT_UNAVAILABLE"))
        }
        val prep = prepEnv.getJSONObject("result")
        val decision = prep.optString("decision", "confirm")
        return PreparedFill(
            threadId = threadId,
            turnId = turnId,
            userId = userId,
            vaultId = vaultId,
            targetType = target,
            sessionId = sessionId,
            documentId = documentId,
            targetKey = targetKey,
            originOrPkg = prep.optString("targetOriginOrPkg", originOrPkg),
            frameOrigin = null,
            mappings = mappings,
            submit = submit,
            displayId = displayId,
            allocationId = allocationId,
            controlRevision = controlRevision,
            surfLeaseJson = surfLeaseJson,
            label = prep.optString("label", vaultId),
            maskedHint = prep.optString("maskedHint", ""),
            requiresConfirmation = decision != "allow",
            requireBiometric = prep.optBoolean("requireBiometric", false),
            canAlwaysAllow = prep.optBoolean("canAlwaysAllow", false),
            originMismatchWarning = prep.optBoolean("originMismatchWarning", false),
            maskScreenshots = prep.optBoolean("maskFilledFieldsInScreenshots", true),
            grantNonce = prep.optString("grantNonce", "").takeIf { it.isNotEmpty() },
            screenTarget = screenTarget,
        )
    }

    @JvmStatic
    fun executeFill(prepared: PreparedFill, approved: Boolean, alwaysAllow: Boolean = false): JSONObject {
        val owner = VaultSecretScrubber.ownerKey(prepared.threadId, prepared.turnId)
        var grantNonce = prepared.grantNonce
        if (grantNonce == null) {
            if (!approved) return errorToolResult("USER_DENIED", "User confirmation is required for this Vault fill")
            val authArgs = JSONObject()
                .put("vaultId", prepared.vaultId)
                .put("targetType", prepared.targetType)
                .put("targetKey", prepared.targetKey)
                .put("originOrPkg", prepared.originOrPkg)
                .put("threadId", prepared.threadId)
                .put("turnId", prepared.turnId)
                .put("allocationId", prepared.allocationId)
                .put("controlRevision", prepared.controlRevision)
                .put("fields", JSONArray(prepared.mappings.map { it.field }))
                .put("approved", true)
                .put("alwaysAllowForOrigin", alwaysAllow && prepared.canAlwaysAllow)
            val authEnv = PhoneVaultProvider.call(prepared.userId, "internal/authorizeFill", authArgs, null)
            if (!authEnv.optBoolean("ok", false)) {
                return errorToolResult(authEnv.optString("code", "USER_DENIED"), authEnv.optString("message", "Authorization failed"))
            }
            val auth = authEnv.getJSONObject("result")
            grantNonce = auth.optString("grantNonce", "").takeIf { it.isNotEmpty() }
                ?: awaitVaultConfirmation(prepared.userId, auth.optString("confirmationId", ""))
                    .getJSONObject("result").getString("grantNonce")
        }

        return if (prepared.targetType == "web") fillWeb(prepared, grantNonce, owner)
        else fillNative(prepared, grantNonce, owner)
    }

    /** Values a resolved grant carries, already registered with the scrubber. */
    private class ResolvedFill(val entries: JSONArray)

    /**
     * Consumes the single-use grant against the lease as it is now. The Vault compares
     * [allocationId] and [controlRevision] with the values the grant was issued for, so they must be
     * read live: passing the prepared ones would compare them with themselves.
     */
    @Throws(IOException::class)
    private fun resolve(
        prepared: PreparedFill,
        grantNonce: String,
        owner: String,
        allocationId: String,
        controlRevision: Long,
        liveOriginOrPkg: String,
    ): ResolvedFill {
        val resolveArgs = JSONObject()
            .put("grantNonce", grantNonce)
            .put("threadId", prepared.threadId)
            .put("turnId", prepared.turnId)
            .put("allocationId", allocationId)
            .put("controlRevision", controlRevision)
            .put("targetKey", prepared.targetKey)
            .put("originOrPkg", liveOriginOrPkg)

        val resolvedEnv = PhoneVaultProvider.call(prepared.userId, "internal/resolveFill", resolveArgs, null)
        if (!resolvedEnv.optBoolean("ok", false)) {
            throw IOException(resolvedEnv.optString("code", "APPROVAL_EXPIRED"))
        }
        val resolved = resolvedEnv.getJSONObject("result")
        val valuesObj = resolved.getJSONObject("values")
        val secretFieldsArr = resolved.optJSONArray("secretFields") ?: JSONArray()
        val secretFieldSet = HashSet<String>()
        val secretValuesForScrubber = ArrayList<String>()
        for (i in 0 until secretFieldsArr.length()) {
            val f = secretFieldsArr.optString(i, "")
            if (f.isNotEmpty()) {
                secretFieldSet.add(f)
                val v = valuesObj.optString(f, "")
                if (v.isNotEmpty()) secretValuesForScrubber.add(v)
            }
        }
        // Register secrets with the scrubber BEFORE injection so no readback can ever leak
        VaultSecretScrubber.registerSecrets(owner, secretValuesForScrubber)

        val entries = JSONArray()
        for (m in prepared.mappings) {
            val value = valuesObj.optString(m.field, "")
            val entry = JSONObject()
                .put("field", m.field)
                .put("value", value)
                .put("isSecret", m.field in secretFieldSet)
            if (m.selector != null) entry.put("selector", m.selector)
            if (m.nodeId != null) entry.put("nodeId", m.nodeId)
            if (m.resourceId != null) entry.put("resourceId", m.resourceId)
            entries.put(entry)
        }
        return ResolvedFill(entries)
    }

    private fun fillWeb(prepared: PreparedFill, grantNonce: String, owner: String): JSONObject {
        // The browser lease as it is now: a paused screen or an ended turn refuses here.
        val lease = try {
            DedicatedScreensOnDevice.shared().browserLease(prepared.threadId, prepared.turnId)
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            return failure(e)
        }
        val pageInfoReq = JSONObject()
            .put("method", "vault/pageInfo")
            .put("args", JSONObject().put("sessionId", prepared.sessionId).put("documentId", prepared.documentId))
            .put("lease", prepared.surfLeaseJson)
        val pageEnv = PhoneSurfProvider.call(prepared.userId, PhoneSurf.AUTHORITY, "agent/execute", pageInfoReq) {}
        if (!pageEnv.optBoolean("ok", false)) {
            return errorToolResult("STALE_TARGET", "Target web page changed before fill")
        }
        val liveOrigin = pageEnv.getJSONObject("result").optString("origin", "")
        val resolved = try {
            resolve(prepared, grantNonce, owner, lease.getString("allocationId"), lease.getLong("controlRevision"), liveOrigin)
        } catch (e: IOException) {
            return failure(e)
        }

        val fillReq = JSONObject()
            .put("method", "vault/fill")
            .put("args", JSONObject()
                .put("sessionId", prepared.sessionId)
                .put("documentId", prepared.documentId)
                .put("expectedOrigin", prepared.originOrPkg)
                .put("entries", resolved.entries)
                .put("submit", prepared.submit)
                .put("maskVisual", prepared.maskScreenshots))
            .put("lease", prepared.surfLeaseJson)
        val fillEnv = PhoneSurfProvider.call(prepared.userId, PhoneSurf.AUTHORITY, "agent/execute", fillReq) {}
        if (!fillEnv.optBoolean("ok", false)) {
            return errorToolResult(fillEnv.optString("code", "INTERNAL_ERROR"), fillEnv.optString("message", "Web vault fill failed"))
        }
        val fillRes = fillEnv.getJSONObject("result")
        val rects = VaultSecretScrubber.parseRedactionRects(fillRes.optJSONArray("redactedRects"))
        if (prepared.maskScreenshots && rects.isNotEmpty()) {
            VaultSecretScrubber.registerDisplayMask(prepared.displayId, owner, rects)
        }
        val receipt = JSONObject()
            .put("ok", true)
            .put("vaultId", prepared.vaultId)
            .put("targetOriginOrPackage", prepared.originOrPkg)
            .put("filledFields", fillRes.optJSONArray("filledFields") ?: JSONArray())
            .put("missingFields", fillRes.optJSONArray("missingFields") ?: JSONArray())
            .put("submitted", fillRes.optBoolean("submitted", false))
            .put("redactedRegionsCount", rects.size)
            .put("taintedDocument", fillRes.optBoolean("taintedDocument", true))
        return PhoneNativeTools.text(receipt.toString())
    }

    /**
     * Types into the App on the agent's screen with the same guard every input tool runs under:
     * the screen's input lock, this turn, the agent in control and the App held. The approval card
     * or BiometricPrompt can stay up for minutes; if the user took the screen over, paused the
     * agent or the turn ended meanwhile, the grant is left unused and nothing is typed.
     */
    private fun fillNative(prepared: PreparedFill, grantNonce: String, owner: String): JSONObject {
        val target = prepared.screenTarget ?: return errorToolResult("STALE_TARGET", "No screen was bound for this fill")
        val screens = DedicatedScreensOnDevice.shared()
        return try {
            screens.withScreen(prepared.threadId, prepared.turnId, DedicatedScreens.Use.ACT, prepared.originOrPkg) { screen ->
                if (screen.displayId != prepared.displayId || screen.generation != target.getString("generation")) {
                    throw IOException("STALE_TARGET")
                }
                val live = screens.actionTarget(prepared.threadId, prepared.turnId)
                val inControl = screens.requireActionControl(prepared.threadId, prepared.turnId, screen, live)
                val top = topPackageOnDisplay(screen.displayId) ?: throw IOException("STALE_TARGET")
                val resolved = resolve(
                    prepared, grantNonce, owner, live.getString("allocationId"), live.getLong("controlRevision"), top,
                )
                // Resolving asks the Vault; the user may have taken the screen in that time.
                if (!inControl.asBoolean) throw IOException("ACTION_CONTROL_CHANGED")
                val fillRes = PhoneVaultNativeFill.fill(screen.displayId, prepared.originOrPkg, resolved.entries)
                if (!fillRes.optBoolean("ok", false)) {
                    return@withScreen errorToolResult(fillRes.optString("code", "NATIVE_FILL_FAILED"), "Native vault fill failed")
                }
                val rects = VaultSecretScrubber.parseRedactionRects(fillRes.optJSONArray("redactedRects"))
                if (prepared.maskScreenshots && rects.isNotEmpty()) {
                    VaultSecretScrubber.registerDisplayMask(screen.displayId, owner, rects)
                }
                val receipt = JSONObject()
                    .put("ok", true)
                    .put("vaultId", prepared.vaultId)
                    .put("targetOriginOrPackage", prepared.originOrPkg)
                    .put("filledFields", fillRes.optJSONArray("filledFields") ?: JSONArray())
                    .put("missingFields", fillRes.optJSONArray("missingFields") ?: JSONArray())
                    .put("submitted", false)
                    .put("redactedRegionsCount", rects.size)
                    .put("taintedDocument", false)
                PhoneNativeTools.text(receipt.toString())
            }
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            failure(e)
        }
    }

    /**
     * Waits for the user's answer on Taku Vault's own confirmation screen (biometric fills).
     * Each provider call waits at most 10 s, so turn cancellation interrupts this between calls.
     */
    @Throws(Exception::class)
    private fun awaitVaultConfirmation(userId: Int, confirmationId: String): JSONObject {
        if (confirmationId.isEmpty()) throw IOException("VAULT_UNAVAILABLE")
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(CONFIRMATION_WAIT_SECONDS)
        while (System.nanoTime() < deadline) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val env = PhoneVaultProvider.call(
                userId, "confirmations/await",
                JSONObject().put("confirmationId", confirmationId).put("waitMs", 10_000), null,
            )
            if (!env.optBoolean("ok", false)) throw IOException(env.optString("code", "USER_DENIED"))
            val res = env.getJSONObject("result")
            if (res.optString("status") == "approved") return res
        }
        throw IOException("APPROVAL_EXPIRED")
    }

    private const val CONFIRMATION_WAIT_SECONDS = 130L

    /** Record explicit user denial in Vault's immutable audit log. */
    @JvmStatic
    fun recordDenied(prepared: PreparedFill) {
        runCatching {
            val authArgs = JSONObject()
                .put("vaultId", prepared.vaultId)
                .put("targetType", prepared.targetType)
                .put("targetKey", prepared.targetKey)
                .put("originOrPkg", prepared.originOrPkg)
                .put("threadId", prepared.threadId)
                .put("turnId", prepared.turnId)
                .put("allocationId", prepared.allocationId)
                .put("controlRevision", prepared.controlRevision)
                .put("fields", JSONArray(prepared.mappings.map { it.field }))
                .put("approved", false)
            PhoneVaultProvider.call(prepared.userId, "internal/authorizeFill", authArgs, null)
        }
    }

    /** Resolves one `{{vault:<vaultId>.<field>}}` placeholder for Shortcut Engine v2 HTTPS requests. */
    data class ResolvedHttpSecret(val value: String, val allowedHosts: Set<String>)

    /** [user] is the Android user that owns the Shortcut run, never whoever is in the foreground. */
    @JvmStatic
    @Throws(IOException::class)
    fun resolveHttpSecret(user: Int, url: String, vaultId: String, field: String, caller: String = "shortcut"): ResolvedHttpSecret {
        val args = JSONObject()
            .put("url", url)
            .put("vaultId", vaultId)
            .put("field", field)
            .put("caller", caller)
        val env = try {
            PhoneVaultProvider.call(user, "internal/resolveHttpVault", args, null)
        } catch (e: Exception) {
            throw IOException(e.message ?: "VAULT_UNAVAILABLE")
        }
        if (!env.optBoolean("ok", false)) {
            throw IOException(env.optString("code", "VAULT_UNAVAILABLE"))
        }
        val res = env.getJSONObject("result")
        val value = res.getString("value")
        val hostsArr = res.optJSONArray("allowedHosts") ?: JSONArray()
        val hosts = HashSet<String>()
        for (i in 0 until hostsArr.length()) {
            val h = hostsArr.optString(i, "").trim().lowercase(Locale.ROOT)
            if (h.isNotEmpty()) hosts.add(h)
        }
        return ResolvedHttpSecret(value, hosts)
    }

    @JvmStatic
    fun errorToolResult(code: String, message: String): JSONObject =
        PhoneNativeTools.failure(JSONObject().put("ok", false).put("code", code).put("message", message).toString())

    @JvmStatic
    fun failure(error: Exception): JSONObject {
        // Screen refusals read "SCREEN_AGENT_PAUSED: <advice>"; only the code goes back.
        val msg = error.message.orEmpty().substringBefore(':').trim()
        val code = if (msg.matches(Regex("[A-Z_]{3,64}"))) msg else "VAULT_UNAVAILABLE"
        return errorToolResult(code, code)
    }

    private fun toolEnvelope(env: JSONObject): JSONObject =
        if (env.optBoolean("ok", false)) PhoneNativeTools.text(env.toString())
        else PhoneNativeTools.failure(env.toString())

    private val DISPLAY_HEADER = Regex("Display #(\\d+)\\b")
    private val DISPLAY_ID = Regex("\\bdisplayId=(\\d+)\\b")

    /** The resumed app on exactly [displayId]; `displayId=1` must not match display 10 or 12. */
    @JvmStatic
    fun topPackageOnDisplay(displayId: Int): String? = try {
        topPackageIn(TaskBroker.command("/system/bin/dumpsys", "activity", "activities"), displayId)
    } catch (_: Exception) {
        null
    }

    @JvmStatic
    fun topPackageIn(dump: String, displayId: Int): String? {
        var inDisplay = false
        for (line in dump.lineSequence()) {
            val header = DISPLAY_HEADER.find(line)
            if (header != null) {
                inDisplay = header.groupValues[1] == displayId.toString()
            } else {
                DISPLAY_ID.find(line)?.let { inDisplay = it.groupValues[1] == displayId.toString() }
            }
            if (inDisplay && line.contains("topResumedActivity=")) {
                val m = Regex("([a-zA-Z0-9_.]+)/[a-zA-Z0-9_.$]+").find(line.substringAfter("topResumedActivity="))
                if (m != null) return m.groupValues[1]
            }
            if (inDisplay && line.contains("topActivity=ComponentInfo{")) {
                val m = Regex("ComponentInfo\\{([^/]+)/").find(line)
                if (m != null) return m.groupValues[1]
            }
        }
        return null
    }
}

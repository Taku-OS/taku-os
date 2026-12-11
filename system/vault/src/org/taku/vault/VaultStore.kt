package org.taku.vault

import android.content.Context
import android.system.Os
import android.view.autofill.AutofillManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.regex.Pattern

internal class VaultStore private constructor(private val context: Context) {
    private val lock = Any()
    private val crypto = VaultCrypto(context)
    private val rootDir = File(context.filesDir, "vault").apply {
        mkdirs()
        runCatching { Os.chmod(absolutePath, 448) } // 0700
    }
    private val secretsDir = File(rootDir, "secrets").apply {
        mkdirs()
        runCatching { Os.chmod(absolutePath, 448) } // 0700
    }
    private val metaFile = File(rootDir, "meta.json")
    private val settingsFile = File(rootDir, "settings.json")
    private val auditFile = File(rootDir, "audit.jsonl")

    private val items = LinkedHashMap<String, VaultMeta>()
    private var settings = VaultSettings()
    private val audit = ArrayList<VaultAuditEntry>()

    // RAM-only ephemeral SMS OTP slots (never written to disk, 120s TTL, single-use)
    private data class EphemeralOtpSlot(
        val vaultId: String,
        val sender: String,
        val receivedAtMs: Long,
        val expiresAtMs: Long,
        val inferredDomains: List<String>,
        var codeChars: CharArray,
        var consumed: Boolean = false,
    ) {
        fun zeroize() {
            codeChars.fill('\u0000')
            consumed = true
        }

        fun toMeta(): VaultMeta = VaultMeta(
            vaultId = vaultId,
            kind = VaultKind.EPHEMERAL_OTP,
            label = "SMS code from $sender",
            maskedHint = "One-time code · expires in ${((expiresAtMs - System.currentTimeMillis()).coerceAtLeast(0L) / 1000L)}s",
            agentVisible = true,
            policy = VaultPolicy(mode = VaultPolicyMode.CONFIRM_ALWAYS, requireBiometric = false, maxUsesPerTurn = 1),
            bindings = VaultBindings(origins = inferredDomains.mapNotNull(::normalizeOrigin)),
            fields = listOf(VaultFieldSpec("code", "secret")),
            publicFields = mapOf(
                "sender" to sender,
                "receivedAtMs" to receivedAtMs.toString(),
                "expiresAtMs" to expiresAtMs.toString(),
            ),
            version = 1,
            createdAtMs = receivedAtMs,
            updatedAtMs = receivedAtMs,
            lastUsedAtMs = null,
        )
    }

    // RAM-only single-use approval grants (60s TTL, bound to exact target + turn + lease)
    private data class FillGrant(
        val nonce: String,
        val vaultId: String,
        val threadId: String,
        val turnId: String,
        val allocationId: String,
        val controlRevision: Long,
        val targetType: String, // "web" | "native"
        val targetKey: String,  // documentId (web) or packageName (native)
        val originOrPkg: String,
        val frameOrigin: String?,
        val fields: List<String>,
        val approvalMethod: String,
        val expiresAtMs: Long,
    )

    private val ephemeralOtps = LinkedHashMap<String, EphemeralOtpSlot>()
    private val grants = LinkedHashMap<String, FillGrant>()
    private val turnUseCounts = HashMap<String, Int>()
    private val listeners = mutableSetOf<() -> Unit>()

    init {
        synchronized(lock) {
            loadSettingsLocked()
            loadMetaLocked()
            loadAuditLocked()
        }
    }

    fun addChangeListener(listener: () -> Unit) {
        synchronized(lock) { listeners.add(listener) }
    }

    fun removeChangeListener(listener: () -> Unit) {
        synchronized(lock) { listeners.remove(listener) }
    }

    private fun notifyChanged() {
        val snapshot = synchronized(lock) { listeners.toList() }
        snapshot.forEach { runCatching { it() } }
    }

    fun capabilities(): JSONObject = synchronized(lock) {
        val afm = context.getSystemService(AutofillManager::class.java)
        JSONObject()
            .put("protocol", "taku.vault/1")
            .put("keystoreBackend", crypto.keystoreBackend())
            .put("biometricEnrolled", crypto.isDeviceSecure())
            .put("autofillEnabled", afm?.hasEnabledAutofillServices() == true)
            .put("kinds", JSONArray(VaultKind.ALL))
            .put("itemCount", items.size)
            .put("agentAccessEnabled", settings.agentAccessEnabled)
    }

    fun readSettings(): VaultSettings = synchronized(lock) { settings }

    fun updateSettings(patch: JSONObject, caller: String): VaultSettings = synchronized(lock) {
        val next = VaultSettings(
            agentAccessEnabled = if (patch.has("agentAccessEnabled")) patch.getBoolean("agentAccessEnabled") else settings.agentAccessEnabled,
            defaultCardPolicy = if (patch.has("defaultCardPolicy")) {
                val p = patch.getString("defaultCardPolicy")
                if (p != VaultPolicyMode.CONFIRM_ALWAYS && p != VaultPolicyMode.NEVER_AGENT) {
                    vaultFail("INVALID_ARGUMENT", "Card default policy must be confirm_always or never_agent")
                }
                p
            } else settings.defaultCardPolicy,
            defaultLoginPolicy = if (patch.has("defaultLoginPolicy")) {
                val p = patch.getString("defaultLoginPolicy")
                if (p !in VaultPolicyMode.ALL) vaultFail("INVALID_ARGUMENT", "Unsupported login policy")
                p
            } else settings.defaultLoginPolicy,
            captureSmsOtp = if (patch.has("captureSmsOtp")) patch.getBoolean("captureSmsOtp") else settings.captureSmsOtp,
            maskFilledFieldsInScreenshots = if (patch.has("maskFilledFieldsInScreenshots")) {
                patch.getBoolean("maskFilledFieldsInScreenshots")
            } else settings.maskFilledFieldsInScreenshots,
            autoLockTimeoutSec = if (patch.has("autoLockTimeoutSec")) {
                patch.getInt("autoLockTimeoutSec").coerceIn(30, 3600)
            } else settings.autoLockTimeoutSec,
        )
        settings = next
        if (!next.agentAccessEnabled) {
            grants.clear()
        }
        saveSettingsLocked()
        appendAuditLocked(
            vaultId = "_settings",
            label = "Vault Settings",
            action = "settings/set",
            caller = caller,
            targetOriginOrPkg = "",
            fieldsUsed = emptyList(),
            outcome = "updated",
            approvalMethod = if (caller == "gui") "gui" else "none",
        )
        notifyChanged()
        next
    }

    fun listItems(
        kind: String? = null,
        domain: String? = null,
        packageName: String? = null,
        query: String? = null,
        includeHidden: Boolean = false,
    ): List<VaultMeta> = synchronized(lock) {
        purgeExpiredOtpsLocked()
        val normDomain = domain?.trim()?.takeIf { it.isNotEmpty() }?.let(::extractHost)
        val normPkg = packageName?.trim()?.takeIf { it.isNotEmpty() }
        val normQuery = query?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

        val all = ArrayList<VaultMeta>(items.size + ephemeralOtps.size)
        all.addAll(items.values)
        ephemeralOtps.values.forEach { if (!it.consumed) all.add(it.toMeta()) }

        all.filter { meta ->
            if (!includeHidden && (!meta.agentVisible || meta.policy.mode == VaultPolicyMode.NEVER_AGENT)) {
                return@filter false
            }
            if (!kind.isNullOrEmpty() && meta.kind != kind) return@filter false
            if (normDomain != null) {
                val domainMatch = meta.bindings.origins.any { bound ->
                    val boundHost = extractHost(bound) ?: return@any false
                    boundHost == normDomain || normDomain.endsWith(".$boundHost") || boundHost.endsWith(".$normDomain")
                } || meta.bindings.allowedHttpHosts.any { h ->
                    h == normDomain || normDomain.endsWith(".$h")
                } || meta.kind == VaultKind.CARD || meta.kind == VaultKind.IDENTITY || meta.kind == VaultKind.EPHEMERAL_OTP
                if (!domainMatch) return@filter false
            }
            if (normPkg != null) {
                val pkgMatch = meta.bindings.packages.any { it.equals(normPkg, ignoreCase = false) } ||
                    meta.kind == VaultKind.CARD || meta.kind == VaultKind.IDENTITY || meta.kind == VaultKind.EPHEMERAL_OTP
                if (!pkgMatch) return@filter false
            }
            if (normQuery != null) {
                val hay = buildString {
                    append(meta.label.lowercase(Locale.ROOT)).append(' ')
                    append(meta.maskedHint.lowercase(Locale.ROOT)).append(' ')
                    append(meta.kind).append(' ')
                    meta.bindings.origins.forEach { append(it.lowercase(Locale.ROOT)).append(' ') }
                    meta.bindings.packages.forEach { append(it.lowercase(Locale.ROOT)).append(' ') }
                    meta.bindings.allowedHttpHosts.forEach { append(it.lowercase(Locale.ROOT)).append(' ') }
                    meta.publicFields.values.forEach { append(it.lowercase(Locale.ROOT)).append(' ') }
                }
                if (normQuery !in hay) return@filter false
            }
            true
        }.sortedByDescending { it.updatedAtMs }
    }

    fun getItem(vaultId: String, includeHidden: Boolean = false): VaultMeta = synchronized(lock) {
        purgeExpiredOtpsLocked()
        ephemeralOtps[vaultId]?.takeIf { !it.consumed }?.let { return it.toMeta() }
        val meta = items[vaultId] ?: vaultFail("VAULT_ITEM_NOT_FOUND", "Vault item not found")
        if (!includeHidden && (!meta.agentVisible || meta.policy.mode == VaultPolicyMode.NEVER_AGENT)) {
            vaultFail("VAULT_ITEM_NOT_FOUND", "Vault item not found")
        }
        meta
    }

    fun saveItemFromGui(
        existingId: String?,
        kind: String,
        label: String,
        publicFields: Map<String, String>,
        secretFields: Map<String, String>,
        origins: List<String>,
        packages: List<String>,
        allowedHttpHosts: List<String>,
        policy: VaultPolicy,
        agentVisible: Boolean = policy.mode != VaultPolicyMode.NEVER_AGENT,
        caller: String = "gui",
    ): VaultMeta = synchronized(lock) {
        if (!VaultKind.isPersistent(kind)) vaultFail("INVALID_ARGUMENT", "Unsupported vault item kind")
        val cleanLabel = label.trim().take(120)
        if (cleanLabel.isEmpty()) vaultFail("INVALID_ARGUMENT", "Label is required")

        val now = System.currentTimeMillis()
        val prev = existingId?.let { items[it] }
        val vaultId = prev?.vaultId ?: ("vlt_" + UUID.randomUUID().toString().replace("-", "").take(16))
        val version = (prev?.version ?: 0) + 1

        val normalizedPub = LinkedHashMap<String, String>()
        publicFields.forEach { (k, v) ->
            val trimmed = v.trim()
            if (trimmed.isNotEmpty()) normalizedPub[k] = trimmed
        }
        val normalizedSecrets = LinkedHashMap<String, String>()
        secretFields.forEach { (k, v) ->
            if (v.isNotEmpty()) normalizedSecrets[k] = v
        }
        if (prev != null && normalizedSecrets.isEmpty()) {
            // Preserve existing encrypted secrets if user only edited metadata in GUI
            val prevSecrets = loadSecretsLocked(prev)
            normalizedSecrets.putAll(prevSecrets)
        }

        // Normalize card metadata safely (extract last4 + brand from card number without leaking PAN)
        if (kind == VaultKind.CARD) {
            val rawPan = normalizedSecrets["number"]?.replace(Regex("[^0-9]"), "").orEmpty()
            if (rawPan.length >= 12) {
                normalizedSecrets["number"] = rawPan
                normalizedPub["last4"] = rawPan.takeLast(4)
                if (normalizedPub["brand"].isNullOrEmpty()) {
                    normalizedPub["brand"] = detectCardBrand(rawPan)
                }
            }
            val expM = normalizedPub["expMonth"]?.replace(Regex("[^0-9]"), "")?.padStart(2, '0')?.take(2).orEmpty()
            val expY = normalizedPub["expYear"]?.replace(Regex("[^0-9]"), "").orEmpty()
            if (expM.isNotEmpty()) normalizedPub["expMonth"] = expM
            if (expY.isNotEmpty()) normalizedPub["expYear"] = if (expY.length == 2) "20$expY" else expY.take(4)
        } else if (kind == VaultKind.TOTP) {
            val seed = normalizedSecrets["secretSeed"].orEmpty()
            if (seed.isEmpty()) vaultFail("INVALID_ARGUMENT", "TOTP secret seed is required")
            // Validate Base32 immediately
            VaultTotp.generate(seed, digits = normalizedPub["digits"]?.toIntOrNull() ?: 6)
        } else if (kind == VaultKind.API_KEY) {
            val tok = normalizedSecrets["token"].orEmpty()
            if (tok.isNotEmpty() && normalizedPub["keyPrefix"].isNullOrEmpty()) {
                normalizedPub["keyPrefix"] = if (tok.length > 8) tok.take(6) + "…" else "••••"
            }
        }

        val maskedHint = buildMaskedHint(kind, normalizedPub, origins)
        val fieldSpecs = buildFieldSpecs(kind, normalizedPub, normalizedSecrets)
        val effectivePolicy = if (kind == VaultKind.CARD && policy.mode == VaultPolicyMode.AUTO_FOR_BOUND_ORIGIN) {
            policy.copy(mode = VaultPolicyMode.CONFIRM_ALWAYS)
        } else policy

        val bindings = VaultBindings(
            origins = origins.mapNotNull(::normalizeOrigin).distinct(),
            packages = packages.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
            approvedOrigins = prev?.bindings?.approvedOrigins ?: emptyList(),
            allowedHttpHosts = allowedHttpHosts.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }.distinct(),
        )

        val meta = VaultMeta(
            vaultId = vaultId,
            kind = kind,
            label = cleanLabel,
            maskedHint = maskedHint,
            agentVisible = agentVisible && effectivePolicy.mode != VaultPolicyMode.NEVER_AGENT,
            policy = effectivePolicy,
            bindings = bindings,
            fields = fieldSpecs,
            publicFields = normalizedPub,
            version = version,
            createdAtMs = prev?.createdAtMs ?: now,
            updatedAtMs = now,
            lastUsedAtMs = prev?.lastUsedAtMs,
        )

        val encrypted = crypto.encryptSecrets(vaultId, kind, version, normalizedSecrets)
        writeSecretEnvelopeLocked(vaultId, encrypted)
        items[vaultId] = meta
        saveMetaLocked()
        appendAuditLocked(
            vaultId = vaultId,
            label = cleanLabel,
            action = if (prev == null) "items/create" else "items/update",
            caller = caller,
            targetOriginOrPkg = bindings.origins.firstOrNull() ?: bindings.packages.firstOrNull().orEmpty(),
            fieldsUsed = emptyList(),
            outcome = if (prev == null) "created" else "updated",
            approvalMethod = if (caller == "gui") "gui" else "none",
        )
        notifyChanged()
        meta
    }

    /** Agent-safe blind password generation (`items/generate`). Password never leaves Vault! */
    fun generateLogin(args: JSONObject, caller: String): VaultMeta = synchronized(lock) {
        crypto.ensureDeviceUnlocked()
        val label = args.optString("label", "").trim().take(120)
        val username = args.optString("username", "").trim().take(160)
        if (label.isEmpty() || username.isEmpty()) {
            vaultFail("INVALID_ARGUMENT", "label and username are required")
        }
        val origins = stringList(args.optJSONArray("origins")).mapNotNull(::normalizeOrigin)
        if (origins.isEmpty()) {
            val single = normalizeOrigin(args.optString("origin", ""))
            if (single == null) vaultFail("INVALID_ARGUMENT", "At least one valid origin is required")
        }
        val allOrigins = (origins + listOfNotNull(normalizeOrigin(args.optString("origin", "")))).distinct()
        if (allOrigins.any { !isSecureOriginOrLoopback(it) }) {
            vaultFail("HTTPS_REQUIRED", "Login origins must use HTTPS")
        }
        val length = args.optInt("length", 20).coerceIn(14, 64)
        val generatedPassword = VaultPasswordGenerator.generate(length)
        val policy = VaultPolicy.fromJson(
            args.optJSONObject("policy"),
            settings.defaultLoginPolicy,
            fallbackBiometric = false,
        )
        saveItemFromGui(
            existingId = null,
            kind = VaultKind.LOGIN,
            label = label,
            publicFields = mapOf("username" to username),
            secretFields = mapOf("password" to generatedPassword),
            origins = allOrigins,
            packages = stringList(args.optJSONArray("packages")),
            allowedHttpHosts = emptyList(),
            policy = policy,
            agentVisible = policy.mode != VaultPolicyMode.NEVER_AGENT,
            caller = caller,
        )
    }

    fun updatePolicy(args: JSONObject, caller: String): VaultMeta = synchronized(lock) {
        val vaultId = args.optString("vaultId", "").trim()
        val prev = items[vaultId] ?: vaultFail("VAULT_ITEM_NOT_FOUND", "Vault item not found")
        val nextPolicy = if (args.has("policy")) {
            val parsed = VaultPolicy.fromJson(args.optJSONObject("policy"), prev.policy.mode, prev.policy.requireBiometric)
            if (prev.kind == VaultKind.CARD && parsed.mode == VaultPolicyMode.AUTO_FOR_BOUND_ORIGIN) {
                vaultFail("INVALID_ARGUMENT", "Cards cannot use auto_for_bound_origin")
            }
            // Non-GUI callers cannot weaken policy from confirm_always to auto_for_bound_origin
            if (caller != "gui" && prev.policy.mode == VaultPolicyMode.CONFIRM_ALWAYS && parsed.mode == VaultPolicyMode.AUTO_FOR_BOUND_ORIGIN) {
                vaultFail("USER_CONFIRMATION_REQUIRED", "Relaxing policy requires interactive user confirmation in Taku Vault")
            }
            parsed
        } else prev.policy

        val nextBindings = if (args.has("bindings")) {
            VaultBindings.fromJson(args.optJSONObject("bindings"))
        } else prev.bindings

        val nextVisible = if (args.has("agentVisible")) {
            args.getBoolean("agentVisible") && nextPolicy.mode != VaultPolicyMode.NEVER_AGENT
        } else {
            nextPolicy.mode != VaultPolicyMode.NEVER_AGENT
        }

        val updated = prev.copy(
            agentVisible = nextVisible,
            policy = nextPolicy,
            bindings = nextBindings,
            updatedAtMs = System.currentTimeMillis(),
        )
        items[vaultId] = updated
        saveMetaLocked()
        appendAuditLocked(
            vaultId = vaultId,
            label = updated.label,
            action = "items/updatePolicy",
            caller = caller,
            targetOriginOrPkg = "",
            fieldsUsed = emptyList(),
            outcome = "updated",
            approvalMethod = if (caller == "gui") "gui" else "none",
        )
        notifyChanged()
        updated
    }

    fun deleteItem(vaultId: String, caller: String): Boolean = synchronized(lock) {
        val prev = items.remove(vaultId) ?: vaultFail("VAULT_ITEM_NOT_FOUND", "Vault item not found")
        File(secretsDir, "$vaultId.enc").delete()
        grants.values.removeAll { it.vaultId == vaultId }
        saveMetaLocked()
        appendAuditLocked(
            vaultId = vaultId,
            label = prev.label,
            action = "items/delete",
            caller = caller,
            targetOriginOrPkg = "",
            fieldsUsed = emptyList(),
            outcome = "deleted",
            approvalMethod = if (caller == "gui") "gui" else "none",
        )
        notifyChanged()
        true
    }

    /** Strictly GUI-only interactive reveal (never exposed over ContentProvider). */
    fun revealSecretsForGui(vaultId: String): LinkedHashMap<String, String> = synchronized(lock) {
        val meta = items[vaultId] ?: vaultFail("VAULT_ITEM_NOT_FOUND", "Vault item not found")
        val secrets = loadSecretsLocked(meta)
        if (meta.kind == VaultKind.TOTP) {
            val seed = secrets["secretSeed"].orEmpty()
            if (seed.isNotEmpty()) {
                val totp = VaultTotp.generate(
                    seed,
                    digits = meta.publicFields["digits"]?.toIntOrNull() ?: 6,
                    periodSec = meta.publicFields["periodSec"]?.toIntOrNull() ?: 30,
                )
                secrets["code"] = totp.code
                secrets["remainingSec"] = totp.remainingSec.toString()
            }
        }
        secrets
    }

    fun listAudit(vaultId: String? = null, limit: Int = 50): List<VaultAuditEntry> = synchronized(lock) {
        val bounded = limit.coerceIn(1, 200)
        audit.asReversed()
            .filter { vaultId.isNullOrEmpty() || it.vaultId == vaultId }
            .take(bounded)
    }

    fun revokeApprovedOrigin(vaultId: String, origin: String, caller: String): VaultMeta = synchronized(lock) {
        val prev = items[vaultId] ?: vaultFail("VAULT_ITEM_NOT_FOUND", "Vault item not found")
        val nextApproved = prev.bindings.approvedOrigins.filterNot { it.origin == origin }
        val updated = prev.copy(
            bindings = prev.bindings.copy(approvedOrigins = nextApproved),
            updatedAtMs = System.currentTimeMillis(),
        )
        items[vaultId] = updated
        grants.values.removeAll { it.vaultId == vaultId && it.originOrPkg == origin }
        saveMetaLocked()
        appendAuditLocked(
            vaultId = vaultId,
            label = updated.label,
            action = "items/revokeOrigin",
            caller = caller,
            targetOriginOrPkg = origin,
            fieldsUsed = emptyList(),
            outcome = "updated",
            approvalMethod = if (caller == "gui") "gui" else "none",
        )
        notifyChanged()
        updated
    }

    fun activeEphemeralOtps(): List<VaultMeta> = synchronized(lock) {
        purgeExpiredOtpsLocked()
        ephemeralOtps.values.filter { !it.consumed }.map { it.toMeta() }
    }

    fun burnEphemeralOtp(vaultId: String): Boolean = synchronized(lock) {
        val slot = ephemeralOtps.remove(vaultId) ?: return false
        slot.zeroize()
        grants.values.removeAll { it.vaultId == vaultId }
        notifyChanged()
        true
    }

    /** Zero-disclosure Vault Health Check computed inside VaultStore (never exposes secrets). */
    fun healthSummary(includeHidden: Boolean = false): JSONObject = synchronized(lock) {
        val weakItems = JSONArray()
        val reusedItems = JSONArray()
        val expiringCards = JSONArray()
        val unboundLogins = JSONArray()
        val pwBuckets = HashMap<String, MutableList<VaultMeta>>()
        val salt = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val md = java.security.MessageDigest.getInstance("SHA-256")

        val cal = java.util.Calendar.getInstance()
        val curYm = cal.get(java.util.Calendar.YEAR) * 100 + (cal.get(java.util.Calendar.MONTH) + 1)
        cal.add(java.util.Calendar.MONTH, 2)
        val soonYm = cal.get(java.util.Calendar.YEAR) * 100 + (cal.get(java.util.Calendar.MONTH) + 1)

        var totalChecked = 0
        var visibleCount = 0
        val unlocked = runCatching { crypto.ensureDeviceUnlocked() }.isSuccess

        for (meta in items.values) {
            if (!includeHidden && (!meta.agentVisible || meta.policy.mode == VaultPolicyMode.NEVER_AGENT)) {
                continue
            }
            visibleCount++
            when (meta.kind) {
                VaultKind.LOGIN -> {
                    totalChecked++
                    if (meta.bindings.origins.isEmpty() && meta.bindings.packages.isEmpty()) {
                        unboundLogins.put(JSONObject().put("vaultId", meta.vaultId).put("label", meta.label))
                    }
                    if (unlocked) {
                        runCatching {
                            val sec = loadSecretsLocked(meta)
                            val pw = sec["password"].orEmpty()
                            if (pw.isNotEmpty()) {
                                val strength = evaluatePasswordStrength(pw)
                                if (strength.score <= 2) {
                                    weakItems.put(JSONObject()
                                        .put("vaultId", meta.vaultId)
                                        .put("label", meta.label)
                                        .put("strength", strength.label))
                                }
                                md.reset()
                                md.update(salt)
                                val digest = md.digest(pw.toByteArray(StandardCharsets.UTF_8))
                                    .joinToString("") { "%02x".format(it) }
                                pwBuckets.getOrPut(digest) { ArrayList() }.add(meta)
                            }
                        }
                    }
                }
                VaultKind.CARD -> {
                    totalChecked++
                    val m = meta.publicFields["expMonth"]?.toIntOrNull()
                    val y = meta.publicFields["expYear"]?.toIntOrNull()
                    if (m != null && y != null && m in 1..12) {
                        val ym = y * 100 + m
                        if (ym <= soonYm) {
                            expiringCards.put(JSONObject()
                                .put("vaultId", meta.vaultId)
                                .put("label", meta.label)
                                .put("maskedHint", meta.maskedHint)
                                .put("expired", ym < curYm))
                        }
                    }
                }
            }
        }

        val reusedSeen = HashSet<String>()
        for (group in pwBuckets.values) {
            if (group.size >= 2) {
                for (meta in group) {
                    if (reusedSeen.add(meta.vaultId)) {
                        reusedItems.put(JSONObject().put("vaultId", meta.vaultId).put("label", meta.label))
                    }
                }
            }
        }

        val penalty = (weakItems.length() * 14) + (reusedItems.length() * 16) +
            (expiringCards.length() * 10) + (unboundLogins.length() * 4)
        val score = (100 - penalty).coerceIn(20, 100)
        JSONObject()
            .put("score", score)
            .put("totalItems", visibleCount)
            .put("checkedItems", totalChecked)
            .put("weakCount", weakItems.length())
            .put("reusedCount", reusedItems.length())
            .put("expiringCardsCount", expiringCards.length())
            .put("unboundLoginsCount", unboundLogins.length())
            .put("weakItems", weakItems)
            .put("reusedItems", reusedItems)
            .put("expiringCards", expiringCards)
            .put("unboundLogins", unboundLogins)
    }

    // -------------------------------------------------------------------------
    // Broker-only Blind Execution Protocol
    // -------------------------------------------------------------------------

    fun prepareFill(args: JSONObject): JSONObject = synchronized(lock) {
        crypto.ensureDeviceUnlocked()
        if (!settings.agentAccessEnabled) {
            vaultFail("VAULT_DISABLED", "Agent access to Taku Vault is disabled in settings")
        }
        purgeExpiredOtpsLocked()
        purgeExpiredGrantsLocked()

        val vaultId = args.optString("vaultId", "").trim()
        val targetType = args.optString("targetType", "").trim()
        val targetKey = args.optString("targetKey", "").trim()
        val originOrPkg = args.optString("originOrPkg", "").trim()
        val frameOrigin = args.optString("frameOrigin", "").trim().takeIf { it.isNotEmpty() }
        val threadId = args.optString("threadId", "").trim()
        val turnId = args.optString("turnId", "").trim()
        val allocationId = args.optString("allocationId", "").trim()
        val controlRevision = args.optLong("controlRevision", -1L)
        val requestedFields = stringList(args.optJSONArray("fields"))

        if (vaultId.isEmpty() || targetType !in setOf("web", "native") || originOrPkg.isEmpty() || requestedFields.isEmpty()) {
            vaultFail("INVALID_ARGUMENT", "Missing required fill target parameters")
        }

        val meta = lookupAgentItemLocked(vaultId)

        // Validate requested fields exist on this item
        val supportedNames = meta.fields.map { it.name }.toSet()
        for (f in requestedFields) {
            if (f !in supportedNames) {
                vaultFail("VAULT_FIELD_NOT_FOUND", "Field '$f' does not exist on vault item $vaultId")
            }
        }

        // Enforce per-turn usage quota
        val turnKey = "$threadId|$turnId|$vaultId"
        val usedThisTurn = turnUseCounts[turnKey] ?: 0
        if (usedThisTurn >= meta.policy.maxUsesPerTurn) {
            appendAuditLocked(vaultId, meta.label, "vault_fill", "agent", originOrPkg, requestedFields, "blocked", "none", "MAX_USES_EXCEEDED")
            vaultFail("PERMISSION_DENIED", "Maximum Vault uses per turn reached for this item")
        }

        // Verify target transport security & origin/frame rules
        val normalizedTarget = if (targetType == "web") {
            val normOrigin = normalizeOrigin(originOrPkg) ?: vaultFail("ORIGIN_MISMATCH", "Invalid target web origin")
            if (!isSecureOriginOrLoopback(normOrigin)) {
                appendAuditLocked(vaultId, meta.label, "vault_fill", "agent", normOrigin, requestedFields, "blocked", "none", "HTTPS_REQUIRED")
                vaultFail("HTTPS_REQUIRED", "Vault refuses to fill credentials over cleartext HTTP")
            }
            if (frameOrigin != null && normalizeOrigin(frameOrigin) != normOrigin) {
                if (!meta.policy.allowPaymentIframes || !VaultPaymentIframes.isTrustedPaymentFrame(frameOrigin)) {
                    appendAuditLocked(vaultId, meta.label, "vault_fill", "agent", "$normOrigin (frame: $frameOrigin)", requestedFields, "blocked", "none", "UNTRUSTED_FRAME_ORIGIN")
                    vaultFail("UNTRUSTED_FRAME_ORIGIN", "Target input is inside an untrusted cross-origin iframe")
                }
            }
            normOrigin
        } else {
            originOrPkg
        }

        val isBound = isTargetBoundLocked(meta, targetType, normalizedTarget)
        val isApprovedOrigin = isTargetApprovedLocked(meta, normalizedTarget)

        // If item has explicit bindings and policy is auto_for_bound_origin, mismatch is a hard error
        val hasExplicitBindings = if (targetType == "web") meta.bindings.origins.isNotEmpty() else meta.bindings.packages.isNotEmpty()
        if (meta.policy.mode == VaultPolicyMode.AUTO_FOR_BOUND_ORIGIN && !isBound) {
            appendAuditLocked(vaultId, meta.label, "vault_fill", "agent", normalizedTarget, requestedFields, "blocked", "none", "ORIGIN_MISMATCH")
            vaultFail("ORIGIN_MISMATCH", "Target '$normalizedTarget' does not match bound origin/package for '${meta.label}'")
        }
        // For login/totp with explicit bindings on a mismatched domain, warn clearly (or block if strict mismatch)
        val originMismatchWarning = hasExplicitBindings && !isBound && !isApprovedOrigin

        val autoAllowed = when (meta.policy.mode) {
            VaultPolicyMode.NEVER_AGENT -> vaultFail("VAULT_ITEM_NOT_FOUND", "Vault item not found")
            VaultPolicyMode.CONFIRM_ALWAYS -> false
            VaultPolicyMode.CONFIRM_PER_ORIGIN -> isApprovedOrigin && !meta.policy.requireBiometric
            VaultPolicyMode.AUTO_FOR_BOUND_ORIGIN -> isBound && !meta.policy.requireBiometric
            else -> false
        }

        val response = JSONObject()
            .put("vaultId", vaultId)
            .put("kind", meta.kind)
            .put("label", meta.label)
            .put("maskedHint", meta.maskedHint)
            .put("targetType", targetType)
            .put("targetOriginOrPkg", normalizedTarget)
            .put("frameOrigin", frameOrigin ?: JSONObject.NULL)
            .put("fields", JSONArray(requestedFields))
            .put("requireBiometric", meta.policy.requireBiometric)
            .put("canAlwaysAllow", meta.kind != VaultKind.CARD && meta.kind != VaultKind.EPHEMERAL_OTP && meta.kind != VaultKind.IDENTITY)
            .put("originMismatchWarning", originMismatchWarning)
            .put("maskFilledFieldsInScreenshots", settings.maskFilledFieldsInScreenshots)

        if (autoAllowed) {
            val nonce = issueGrantLocked(
                vaultId = vaultId,
                threadId = threadId,
                turnId = turnId,
                allocationId = allocationId,
                controlRevision = controlRevision,
                targetType = targetType,
                targetKey = targetKey,
                originOrPkg = normalizedTarget,
                frameOrigin = frameOrigin,
                fields = requestedFields,
                approvalMethod = "auto_bound",
            )
            response.put("decision", "allow").put("grantNonce", nonce)
        } else {
            response.put("decision", "confirm")
        }
        response
    }

    fun authorizeFill(args: JSONObject): JSONObject = synchronized(lock) {
        crypto.ensureDeviceUnlocked()
        purgeExpiredOtpsLocked()
        purgeExpiredGrantsLocked()

        val vaultId = args.optString("vaultId", "").trim()
        val targetType = args.optString("targetType", "").trim()
        val targetKey = args.optString("targetKey", "").trim()
        val originOrPkg = args.optString("originOrPkg", "").trim()
        val frameOrigin = args.optString("frameOrigin", "").trim().takeIf { it.isNotEmpty() }
        val threadId = args.optString("threadId", "").trim()
        val turnId = args.optString("turnId", "").trim()
        val allocationId = args.optString("allocationId", "").trim()
        val controlRevision = args.optLong("controlRevision", -1L)
        val requestedFields = stringList(args.optJSONArray("fields"))
        val approved = args.optBoolean("approved", false)
        val alwaysAllow = args.optBoolean("alwaysAllowForOrigin", false)
        val approvalMethod = args.optString("approvalMethod", "surface_confirm")

        val meta = lookupAgentItemLocked(vaultId)
        val normalizedTarget = if (targetType == "web") {
            normalizeOrigin(originOrPkg) ?: vaultFail("ORIGIN_MISMATCH", "Invalid target web origin")
        } else originOrPkg

        if (!approved) {
            appendAuditLocked(vaultId, meta.label, "vault_fill", "agent", normalizedTarget, requestedFields, "denied", approvalMethod, "USER_DENIED")
            vaultFail("USER_DENIED", "User declined Vault fill request")
        }

        if (alwaysAllow && meta.kind != VaultKind.CARD && meta.kind != VaultKind.EPHEMERAL_OTP && meta.kind != VaultKind.IDENTITY) {
            val existing = items[vaultId]
            if (existing != null) {
                val updatedApproved = (existing.bindings.approvedOrigins.filterNot { it.origin == normalizedTarget }) +
                    VaultApprovedOrigin(normalizedTarget, System.currentTimeMillis(), null)
                items[vaultId] = existing.copy(
                    bindings = existing.bindings.copy(approvedOrigins = updatedApproved),
                    updatedAtMs = System.currentTimeMillis(),
                )
                saveMetaLocked()
            }
        }

        val nonce = issueGrantLocked(
            vaultId = vaultId,
            threadId = threadId,
            turnId = turnId,
            allocationId = allocationId,
            controlRevision = controlRevision,
            targetType = targetType,
            targetKey = targetKey,
            originOrPkg = normalizedTarget,
            frameOrigin = frameOrigin,
            fields = requestedFields,
            approvalMethod = approvalMethod,
        )
        JSONObject().put("grantNonce", nonce).put("expiresInSec", GRANT_TTL_MS / 1000L)
    }

    fun resolveFill(args: JSONObject): JSONObject = synchronized(lock) {
        crypto.ensureDeviceUnlocked()
        purgeExpiredOtpsLocked()
        purgeExpiredGrantsLocked()

        val nonce = args.optString("grantNonce", "").trim()
        val grant = grants.remove(nonce) ?: vaultFail("APPROVAL_EXPIRED", "Vault fill approval expired or was already consumed")
        if (System.currentTimeMillis() > grant.expiresAtMs) {
            vaultFail("APPROVAL_EXPIRED", "Vault fill approval expired")
        }

        // Strict TOCTOU verification against bound turn/lease/target
        val threadId = args.optString("threadId", "").trim()
        val turnId = args.optString("turnId", "").trim()
        val allocationId = args.optString("allocationId", "").trim()
        val controlRevision = args.optLong("controlRevision", -1L)
        val targetKey = args.optString("targetKey", "").trim()
        val originOrPkg = args.optString("originOrPkg", "").trim()
        val normalizedTarget = if (grant.targetType == "web") {
            normalizeOrigin(originOrPkg) ?: vaultFail("STALE_TARGET", "Target origin changed")
        } else originOrPkg

        if (threadId != grant.threadId || turnId != grant.turnId ||
            allocationId != grant.allocationId || controlRevision != grant.controlRevision ||
            targetKey != grant.targetKey || normalizedTarget != grant.originOrPkg
        ) {
            appendAuditLocked(grant.vaultId, grant.vaultId, "vault_fill", "agent", normalizedTarget, grant.fields, "blocked", grant.approvalMethod, "STALE_TARGET")
            vaultFail("STALE_TARGET", "Target document, window, or control lease changed before injection")
        }

        val values = JSONObject()
        val secretFields = JSONArray()
        val now = System.currentTimeMillis()
        val label: String

        val otpSlot = ephemeralOtps[grant.vaultId]
        if (otpSlot != null) {
            if (otpSlot.consumed || now > otpSlot.expiresAtMs) {
                otpSlot.zeroize()
                ephemeralOtps.remove(grant.vaultId)
                vaultFail("OTP_EXPIRED", "Ephemeral SMS OTP expired or was already consumed")
            }
            label = "SMS code from ${otpSlot.sender}"
            val code = String(otpSlot.codeChars)
            otpSlot.zeroize()
            ephemeralOtps.remove(grant.vaultId)
            values.put("code", code)
            secretFields.put("code")
        } else {
            val meta = items[grant.vaultId] ?: vaultFail("VAULT_ITEM_NOT_FOUND", "Vault item not found")
            label = meta.label
            val decrypted = loadSecretsLocked(meta)
            val resolvedMap = resolveFieldsForItem(meta, decrypted)
            for (field in grant.fields) {
                val value = resolvedMap[field] ?: vaultFail("VAULT_FIELD_NOT_FOUND", "Field '$field' has no value")
                values.put(field, value)
                val spec = meta.fields.find { it.name == field }
                if (spec == null || spec.sensitivity == "secret") {
                    secretFields.put(field)
                }
            }
            items[meta.vaultId] = meta.copy(lastUsedAtMs = now)
            saveMetaLocked()
        }

        val turnKey = "${grant.threadId}|${grant.turnId}|${grant.vaultId}"
        turnUseCounts[turnKey] = (turnUseCounts[turnKey] ?: 0) + 1

        appendAuditLocked(
            vaultId = grant.vaultId,
            label = label,
            action = "vault_fill",
            caller = "agent",
            targetOriginOrPkg = grant.originOrPkg,
            fieldsUsed = grant.fields,
            outcome = if (grant.approvalMethod == "auto_bound") "auto_allowed" else "approved",
            approvalMethod = grant.approvalMethod,
        )
        notifyChanged()

        JSONObject()
            .put("vaultId", grant.vaultId)
            .put("targetOriginOrPkg", grant.originOrPkg)
            .put("values", values)
            .put("secretFields", secretFields)
            .put("maskFilledFieldsInScreenshots", settings.maskFilledFieldsInScreenshots)
    }

    /** Captures a OneTimeCodeFilter-matched SMS into a RAM-only 120s ephemeral Vault slot (opt-in). */
    fun captureSmsOtp(args: JSONObject): JSONObject = synchronized(lock) {
        if (!settings.captureSmsOtp) {
            return JSONObject().put("captured", false).put("reason", "DISABLED")
        }
        val sender = args.optString("sender", "").trim().take(64)
        val body = args.optString("body", "")
        val receivedAt = args.optLong("receivedAt", System.currentTimeMillis())
        if (sender.isEmpty() || body.isEmpty()) {
            return JSONObject().put("captured", false).put("reason", "EMPTY")
        }
        val code = extractOtpCode(body) ?: return JSONObject().put("captured", false).put("reason", "NO_CODE")
        purgeExpiredOtpsLocked()
        while (ephemeralOtps.size >= MAX_EPHEMERAL_OTPS) {
            val oldestKey = ephemeralOtps.keys.firstOrNull() ?: break
            ephemeralOtps.remove(oldestKey)?.zeroize()
        }
        val now = System.currentTimeMillis()
        val id = "otp_ephemeral_" + UUID.randomUUID().toString().replace("-", "").take(8)
        val slot = EphemeralOtpSlot(
            vaultId = id,
            sender = sender,
            receivedAtMs = receivedAt,
            expiresAtMs = now + EPHEMERAL_OTP_TTL_MS,
            inferredDomains = extractDomains(body),
            codeChars = code.toCharArray(),
        )
        ephemeralOtps[id] = slot
        appendAuditLocked(
            vaultId = id,
            label = "SMS code from $sender",
            action = "ephemeral_otp/capture",
            caller = "sms_source",
            targetOriginOrPkg = sender,
            fieldsUsed = emptyList(),
            outcome = "created",
            approvalMethod = "none",
        )
        JSONObject().put("captured", true).put("vaultId", id).put("expiresAtMs", slot.expiresAtMs)
    }

    /** Resolves `{{vault:<vaultId>.<field>}}` for Shortcut Engine v2 HTTPS requests. */
    fun resolveHttpVault(args: JSONObject): JSONObject = synchronized(lock) {
        crypto.ensureDeviceUnlocked()
        if (!settings.agentAccessEnabled) {
            vaultFail("VAULT_DISABLED", "Agent access to Taku Vault is disabled")
        }
        val url = args.optString("url", "").trim()
        val vaultId = args.optString("vaultId", "").trim()
        val field = args.optString("field", "").trim()
        val caller = args.optString("caller", "shortcut").trim()
        if (url.isEmpty() || vaultId.isEmpty() || field.isEmpty()) {
            vaultFail("INVALID_ARGUMENT", "url, vaultId, and field are required")
        }
        val uri = try { java.net.URI(url) } catch (_: Exception) { vaultFail("INVALID_ARGUMENT", "Malformed URL") }
        val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        if (scheme != "https" && !(scheme == "http" && (host == "127.0.0.1" || host == "localhost"))) {
            appendAuditLocked(vaultId, vaultId, "shortcut_http", caller, url, listOf(field), "blocked", "none", "HTTPS_REQUIRED")
            vaultFail("HTTPS_REQUIRED", "Vault HTTP credentials require HTTPS")
        }
        val meta = lookupAgentItemLocked(vaultId)
        val allowedHosts = meta.bindings.allowedHttpHosts
        if (allowedHosts.isEmpty() || !allowedHosts.any { it.equals(host, ignoreCase = true) }) {
            appendAuditLocked(vaultId, meta.label, "shortcut_http", caller, host, listOf(field), "blocked", "none", "HOST_NOT_ALLOWED")
            vaultFail("HOST_NOT_ALLOWED", "Host '$host' is not in allowedHttpHosts for '${meta.label}'")
        }
        val decrypted = loadSecretsLocked(meta)
        val resolved = resolveFieldsForItem(meta, decrypted)
        val value = resolved[field] ?: vaultFail("VAULT_FIELD_NOT_FOUND", "Field '$field' not found")
        items[meta.vaultId] = meta.copy(lastUsedAtMs = System.currentTimeMillis())
        saveMetaLocked()
        appendAuditLocked(
            vaultId = meta.vaultId,
            label = meta.label,
            action = "shortcut_http",
            caller = caller,
            targetOriginOrPkg = host,
            fieldsUsed = listOf(field),
            outcome = "auto_allowed",
            approvalMethod = "auto_bound",
        )
        JSONObject()
            .put("value", value)
            .put("allowedHosts", JSONArray(allowedHosts))
    }

    /** Autofill lookup for Android AutofillService (human typing). */
    fun findForAutofill(webDomain: String?, packageName: String?, wantCard: Boolean): List<Pair<VaultMeta, Map<String, String>>> =
        synchronized(lock) {
            if (!runCatching { crypto.ensureDeviceUnlocked() }.isSuccess) return emptyList()
            val out = ArrayList<Pair<VaultMeta, Map<String, String>>>()
            for (meta in items.values) {
                val matches = if (wantCard) {
                    meta.kind == VaultKind.CARD
                } else {
                    if (meta.kind != VaultKind.LOGIN) false
                    else {
                        val domainOk = !webDomain.isNullOrEmpty() && meta.bindings.origins.any {
                            val h = extractHost(it) ?: return@any false
                            h.equals(webDomain, ignoreCase = true) || webDomain.endsWith(".$h", ignoreCase = true)
                        }
                        val pkgOk = !packageName.isNullOrEmpty() && meta.bindings.packages.contains(packageName)
                        domainOk || pkgOk
                    }
                }
                if (matches) {
                    runCatching {
                        val decrypted = loadSecretsLocked(meta)
                        out.add(meta to resolveFieldsForItem(meta, decrypted))
                    }
                }
            }
            out
        }

    // -------------------------------------------------------------------------
    // Internal Helpers
    // -------------------------------------------------------------------------

    private fun lookupAgentItemLocked(vaultId: String): VaultMeta {
        ephemeralOtps[vaultId]?.let { slot ->
            if (slot.consumed || System.currentTimeMillis() > slot.expiresAtMs) {
                slot.zeroize()
                ephemeralOtps.remove(vaultId)
                vaultFail("OTP_EXPIRED", "Ephemeral SMS OTP expired")
            }
            return slot.toMeta()
        }
        val meta = items[vaultId] ?: vaultFail("VAULT_ITEM_NOT_FOUND", "Vault item not found")
        if (!meta.agentVisible || meta.policy.mode == VaultPolicyMode.NEVER_AGENT) {
            vaultFail("VAULT_ITEM_NOT_FOUND", "Vault item not found")
        }
        return meta
    }

    private fun isTargetBoundLocked(meta: VaultMeta, targetType: String, target: String): Boolean = when (targetType) {
        "web" -> meta.bindings.origins.any { originMatches(target, it, meta.policy.allowSubdomains) }
        "native" -> meta.bindings.packages.any { it == target }
        else -> false
    }

    private fun isTargetApprovedLocked(meta: VaultMeta, target: String): Boolean {
        val now = System.currentTimeMillis()
        return meta.bindings.approvedOrigins.any {
            it.origin == target && (it.expiresAtMs == null || it.expiresAtMs > now)
        }
    }

    private fun issueGrantLocked(
        vaultId: String,
        threadId: String,
        turnId: String,
        allocationId: String,
        controlRevision: Long,
        targetType: String,
        targetKey: String,
        originOrPkg: String,
        frameOrigin: String?,
        fields: List<String>,
        approvalMethod: String,
    ): String {
        val nonce = "vgrant_" + UUID.randomUUID().toString().replace("-", "")
        grants[nonce] = FillGrant(
            nonce = nonce,
            vaultId = vaultId,
            threadId = threadId,
            turnId = turnId,
            allocationId = allocationId,
            controlRevision = controlRevision,
            targetType = targetType,
            targetKey = targetKey,
            originOrPkg = originOrPkg,
            frameOrigin = frameOrigin,
            fields = fields,
            approvalMethod = approvalMethod,
            expiresAtMs = System.currentTimeMillis() + GRANT_TTL_MS,
        )
        return nonce
    }

    private fun resolveFieldsForItem(meta: VaultMeta, decrypted: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        out.putAll(meta.publicFields)
        out.putAll(decrypted)
        if (meta.kind == VaultKind.CARD) {
            val m = meta.publicFields["expMonth"].orEmpty()
            val y = meta.publicFields["expYear"].orEmpty()
            if (m.isNotEmpty()) out["exp_month"] = m
            if (y.isNotEmpty()) out["exp_year"] = y
            if (m.isNotEmpty() && y.isNotEmpty()) {
                val yy = if (y.length >= 2) y.takeLast(2) else y
                out["exp_mmyy"] = "$m/$yy"
                out["exp_mmyyyy"] = "$m/$y"
            }
            meta.publicFields["holderName"]?.let { out["holder"] = it }
            meta.publicFields["billingZip"]?.let { out["billing_zip"] = it }
        } else if (meta.kind == VaultKind.TOTP) {
            val seed = decrypted["secretSeed"].orEmpty()
            if (seed.isNotEmpty()) {
                val digits = meta.publicFields["digits"]?.toIntOrNull() ?: 6
                val period = meta.publicFields["periodSec"]?.toIntOrNull() ?: 30
                var code = VaultTotp.generate(seed, digits = digits, periodSec = period)
                if (code.remainingSec <= 2) {
                    // Wait briefly for next TOTP window so the code doesn't expire mid-submit
                    runCatching { Thread.sleep((code.remainingSec + 1) * 1000L) }
                    code = VaultTotp.generate(seed, digits = digits, periodSec = period)
                }
                out["code"] = code.code
            }
        }
        return out
    }

    private fun buildMaskedHint(kind: String, pub: Map<String, String>, origins: List<String>): String = when (kind) {
        VaultKind.LOGIN -> {
            val host = origins.firstOrNull()?.let(::extractHost).orEmpty()
            val user = pub["username"].orEmpty()
            listOf(host, user).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { "Saved login" }
        }
        VaultKind.CARD -> {
            val brand = pub["brand"]?.replaceFirstChar { it.uppercase(Locale.ROOT) } ?: "Card"
            val last4 = pub["last4"]?.takeLast(4).orEmpty()
            val exp = listOf(pub["expMonth"].orEmpty(), pub["expYear"]?.takeLast(2).orEmpty())
                .filter { it.isNotEmpty() }.joinToString("/")
            buildString {
                append(brand)
                if (last4.isNotEmpty()) append(" •••• ").append(last4)
                if (exp.isNotEmpty()) append(" · ").append(exp)
            }
        }
        VaultKind.TOTP -> {
            listOf(pub["issuer"].orEmpty(), pub["account"].orEmpty()).filter { it.isNotEmpty() }
                .joinToString(" · ").ifEmpty { "2FA Authenticator" }
        }
        VaultKind.API_KEY -> {
            listOf(pub["service"].orEmpty(), pub["keyPrefix"].orEmpty()).filter { it.isNotEmpty() }
                .joinToString(" · ").ifEmpty { "API Key" }
        }
        VaultKind.IDENTITY -> {
            listOf(pub["fullName"].orEmpty(), pub["email"].orEmpty()).filter { it.isNotEmpty() }
                .joinToString(" · ").ifEmpty { "Identity Profile" }
        }
        else -> "Protected item"
    }

    private fun buildFieldSpecs(kind: String, pub: Map<String, String>, secrets: Map<String, String>): List<VaultFieldSpec> {
        val specs = ArrayList<VaultFieldSpec>()
        when (kind) {
            VaultKind.LOGIN -> {
                if (!pub["username"].isNullOrEmpty()) specs.add(VaultFieldSpec("username", "low"))
                if (!secrets["password"].isNullOrEmpty()) specs.add(VaultFieldSpec("password", "secret"))
            }
            VaultKind.CARD -> {
                if (!pub["holderName"].isNullOrEmpty()) specs.add(VaultFieldSpec("holder", "low"))
                if (!secrets["number"].isNullOrEmpty()) specs.add(VaultFieldSpec("number", "secret"))
                if (!pub["expMonth"].isNullOrEmpty()) specs.add(VaultFieldSpec("exp_month", "low"))
                if (!pub["expYear"].isNullOrEmpty()) specs.add(VaultFieldSpec("exp_year", "low"))
                if (!pub["expMonth"].isNullOrEmpty() && !pub["expYear"].isNullOrEmpty()) {
                    specs.add(VaultFieldSpec("exp_mmyy", "low"))
                    specs.add(VaultFieldSpec("exp_mmyyyy", "low"))
                }
                if (!secrets["cvv"].isNullOrEmpty()) specs.add(VaultFieldSpec("cvv", "secret"))
                if (!secrets["pin"].isNullOrEmpty()) specs.add(VaultFieldSpec("pin", "secret"))
                if (!pub["billingZip"].isNullOrEmpty()) specs.add(VaultFieldSpec("billing_zip", "low"))
            }
            VaultKind.TOTP -> {
                specs.add(VaultFieldSpec("code", "secret"))
            }
            VaultKind.API_KEY -> {
                if (!secrets["token"].isNullOrEmpty()) specs.add(VaultFieldSpec("token", "secret"))
                if (!secrets["clientSecret"].isNullOrEmpty()) specs.add(VaultFieldSpec("clientSecret", "secret"))
            }
            VaultKind.IDENTITY -> {
                for (k in listOf("fullName", "email", "phone", "shippingAddress")) {
                    if (!pub[k].isNullOrEmpty()) specs.add(VaultFieldSpec(k, "low"))
                }
                for (k in listOf("nationalId", "passportNumber", "dob", "taxId")) {
                    if (!secrets[k].isNullOrEmpty()) specs.add(VaultFieldSpec(k, "secret"))
                }
            }
        }
        return specs
    }

    private fun purgeExpiredOtpsLocked() {
        val now = System.currentTimeMillis()
        val iter = ephemeralOtps.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.value.consumed || now > entry.value.expiresAtMs) {
                entry.value.zeroize()
                iter.remove()
            }
        }
    }

    private fun purgeExpiredGrantsLocked() {
        val now = System.currentTimeMillis()
        grants.values.removeAll { now > it.expiresAtMs }
    }

    private fun loadSecretsLocked(meta: VaultMeta): LinkedHashMap<String, String> {
        val file = File(secretsDir, "${meta.vaultId}.enc")
        if (!file.isFile) vaultFail("VAULT_ITEM_NOT_FOUND", "Encrypted secret payload missing")
        val envelope = JSONObject(file.readText(StandardCharsets.UTF_8))
        return crypto.decryptSecrets(meta.vaultId, meta.kind, meta.version, envelope)
    }

    private fun writeSecretEnvelopeLocked(vaultId: String, envelope: JSONObject) {
        atomicWrite(File(secretsDir, "$vaultId.enc"), envelope.toString())
    }

    private fun loadMetaLocked() {
        items.clear()
        if (!metaFile.isFile) return
        runCatching {
            val root = JSONObject(metaFile.readText(StandardCharsets.UTF_8))
            val arr = root.optJSONArray("items") ?: return
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val meta = VaultMeta.fromJson(obj)
                items[meta.vaultId] = meta
            }
        }
    }

    private fun saveMetaLocked() {
        val arr = JSONArray()
        items.values.forEach { arr.put(it.toJson()) }
        atomicWrite(metaFile, JSONObject().put("version", 1).put("items", arr).toString())
    }

    private fun loadSettingsLocked() {
        if (!settingsFile.isFile) {
            settings = VaultSettings()
            return
        }
        runCatching {
            settings = VaultSettings.fromJson(JSONObject(settingsFile.readText(StandardCharsets.UTF_8)))
        }
    }

    private fun saveSettingsLocked() {
        atomicWrite(settingsFile, settings.toJson().toString())
    }

    private fun loadAuditLocked() {
        audit.clear()
        if (!auditFile.isFile) return
        runCatching {
            auditFile.readLines(StandardCharsets.UTF_8).forEach { line ->
                if (line.isNotBlank()) {
                    runCatching { audit.add(VaultAuditEntry.fromJson(JSONObject(line))) }
                }
            }
            if (audit.size > MAX_AUDIT_ENTRIES) {
                val trim = audit.takeLast(MAX_AUDIT_ENTRIES)
                audit.clear()
                audit.addAll(trim)
            }
        }
    }

    private fun appendAuditLocked(
        vaultId: String,
        label: String,
        action: String,
        caller: String,
        targetOriginOrPkg: String,
        fieldsUsed: List<String>,
        outcome: String,
        approvalMethod: String,
        reason: String? = null,
    ) {
        val entry = VaultAuditEntry(
            eventId = "evt_" + UUID.randomUUID().toString().replace("-", "").take(12),
            timestampMs = System.currentTimeMillis(),
            vaultId = vaultId,
            label = label,
            action = action,
            caller = caller,
            targetOriginOrPkg = targetOriginOrPkg,
            fieldsUsed = fieldsUsed,
            outcome = outcome,
            approvalMethod = approvalMethod,
            reason = reason,
        )
        audit.add(entry)
        while (audit.size > MAX_AUDIT_ENTRIES) audit.removeAt(0)
        val text = audit.joinToString("\n") { it.toJson().toString() } + "\n"
        atomicWrite(auditFile, text)
    }

    private fun atomicWrite(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp.${UUID.randomUUID().toString().take(8)}")
        tmp.writeText(content, StandardCharsets.UTF_8)
        runCatching { Os.chmod(tmp.absolutePath, 384) } // 0600
        if (!tmp.renameTo(target)) {
            target.writeText(content, StandardCharsets.UTF_8)
            tmp.delete()
        }
        runCatching { Os.chmod(target.absolutePath, 384) } // 0600
    }

    private fun extractOtpCode(body: String): String? {
        val m = OTP_CODE_PATTERN.matcher(body)
        return if (m.find()) m.group(1) else null
    }

    private fun extractDomains(body: String): List<String> {
        val out = ArrayList<String>()
        val m = DOMAIN_PATTERN.matcher(body)
        while (m.find()) {
            val raw = m.group(1)?.lowercase(Locale.ROOT) ?: continue
            if (raw.length in 4..80) out.add(raw)
        }
        return out.distinct().take(3)
    }

    companion object {
        private const val GRANT_TTL_MS = 60_000L
        private const val EPHEMERAL_OTP_TTL_MS = 120_000L
        private const val MAX_EPHEMERAL_OTPS = 8
        private const val MAX_AUDIT_ENTRIES = 500
        private val OTP_CODE_PATTERN = Pattern.compile("(?<!\\d)(\\d{4,8})(?!\\d)")
        private val DOMAIN_PATTERN = Pattern.compile("\\b([a-zA-Z0-9-]+\\.(?:com|org|net|io|ai|co|dev|app|gov|edu|cn))\\b")

        @Volatile
        private var instance: VaultStore? = null

        fun get(context: Context): VaultStore =
            instance ?: synchronized(this) {
                instance ?: VaultStore(context.applicationContext).also { instance = it }
            }
    }
}

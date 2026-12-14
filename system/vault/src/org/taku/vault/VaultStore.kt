package org.taku.vault

import android.content.Context
import android.system.Os
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

internal class VaultStore internal constructor(private val host: VaultHost) {
    private val lock = Any()
    private val crypto = host.cipher
    private val rootDir = File(host.filesDir, "vault").apply {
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

    /**
     * A change only the user can approve, in [VaultConfirmActivity] (FLAG_SECURE, with
     * BiometricPrompt when [requireBiometric]). [apply] runs under the store lock after approval
     * and must re-check everything it depends on, because the item may have changed meanwhile.
     */
    internal class Confirmation(
        val id: String,
        val ownerUid: Int,
        val title: String,
        val lines: List<Pair<String, String>>,
        val requireBiometric: Boolean,
        val expiresAtMs: Long,
        var apply: (() -> JSONObject)?,
    ) {
        val done = CountDownLatch(1)
        var state: String = "pending" // pending | approved | denied | expired | failed
        var result: JSONObject? = null
        var errorCode: String = ""
        var errorMessage: String = ""
    }

    private class TurnUse(var used: Int, var touchedAtMs: Long)

    private val ephemeralOtps = LinkedHashMap<String, EphemeralOtpSlot>()
    private val grants = LinkedHashMap<String, FillGrant>()
    private val turnUses = LinkedHashMap<String, TurnUse>()
    private val confirmations = LinkedHashMap<String, Confirmation>()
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

    /**
     * [ownerPackages] is null for a trusted caller. An app learns only how many items are bound to
     * its own packages, as `items/list` would show it, not how many the whole Vault holds.
     */
    fun capabilities(ownerPackages: Set<String>? = null): JSONObject = synchronized(lock) {
        val count = if (ownerPackages == null) items.size else items.values.count { meta ->
            meta.agentVisible && meta.policy.mode != VaultPolicyMode.NEVER_AGENT && ownedBy(meta, ownerPackages)
        }
        JSONObject()
            .put("protocol", "taku.vault/1")
            .put("keystoreBackend", crypto.keystoreBackend())
            .put("biometricEnrolled", crypto.isDeviceSecure())
            .put("autofillEnabled", host.autofillEnabled())
            .put("kinds", JSONArray(VaultKind.ALL))
            .put("itemCount", count)
            .put("agentAccessEnabled", settings.agentAccessEnabled)
    }

    fun readSettings(): VaultSettings = synchronized(lock) { settings }

    /** GUI path: the user is changing settings in the Vault window itself. */
    fun updateSettings(patch: JSONObject, caller: String): VaultSettings = synchronized(lock) {
        commitSettingsLocked(parseSettingsLocked(patch), caller, if (caller == "gui") "gui" else "none")
    }

    /**
     * Provider path for every caller other than the Vault window: a tightening applies at once,
     * anything that loosens protection waits for the user in [VaultConfirmActivity].
     */
    fun requestSettingsUpdate(patch: JSONObject, caller: String, ownerUid: Int): JSONObject {
        var launch: Confirmation? = null
        val out = synchronized(lock) {
            val before = settings
            val next = parseSettingsLocked(patch)
            if (!settingsRelaxed(before, next)) return@synchronized commitSettingsLocked(next, caller, "none").toJson()
            val c = requestConfirmationLocked(
                ownerUid, "Loosen Taku Vault settings?", settingsChanges(before, next), crypto.isDeviceSecure(),
            ) {
                if (settings != before) vaultFail("STALE_TARGET", "Vault settings changed since this request")
                commitSettingsLocked(next, caller, "user_confirm").toJson()
            }
            launch = c
            pendingJson(c)
        }
        launch?.let(::launchConfirmation)
        return out
    }

    private fun parseSettingsLocked(patch: JSONObject): VaultSettings {
        for (key in patch.keys()) {
            if (key !in VaultSettings.KEYS) vaultFail("INVALID_ARGUMENT", "Unknown Vault setting: $key")
        }
        return VaultSettings(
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
            allowLoopbackWebFills = if (patch.has("allowLoopbackWebFills")) {
                patch.getBoolean("allowLoopbackWebFills")
            } else settings.allowLoopbackWebFills,
        )
    }

    private fun commitSettingsLocked(next: VaultSettings, caller: String, approvalMethod: String): VaultSettings {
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
            approvalMethod = approvalMethod,
        )
        notifyChanged()
        return next
    }

    private fun settingsRelaxed(before: VaultSettings, next: VaultSettings): Boolean =
        (!before.agentAccessEnabled && next.agentAccessEnabled) ||
            strictness(next.defaultCardPolicy) < strictness(before.defaultCardPolicy) ||
            strictness(next.defaultLoginPolicy) < strictness(before.defaultLoginPolicy) ||
            (!before.captureSmsOtp && next.captureSmsOtp) ||
            (before.maskFilledFieldsInScreenshots && !next.maskFilledFieldsInScreenshots) ||
            (!before.allowLoopbackWebFills && next.allowLoopbackWebFills)

    private fun settingsChanges(before: VaultSettings, next: VaultSettings): List<Pair<String, String>> {
        val a = before.toJson()
        val b = next.toJson()
        val out = ArrayList<Pair<String, String>>()
        for (key in b.keys()) {
            if (a.opt(key)?.toString() != b.opt(key)?.toString()) out.add(key to "${a.opt(key)} → ${b.opt(key)}")
        }
        return out
    }

    fun listItems(
        kind: String? = null,
        domain: String? = null,
        packageName: String? = null,
        query: String? = null,
        includeHidden: Boolean = false,
        ownerPackages: Set<String>? = null,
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
            if (ownerPackages != null && !ownedBy(meta, ownerPackages)) return@filter false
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

    fun getItem(vaultId: String, includeHidden: Boolean = false, ownerPackages: Set<String>? = null): VaultMeta = synchronized(lock) {
        purgeExpiredOtpsLocked()
        if (ownerPackages == null) ephemeralOtps[vaultId]?.takeIf { !it.consumed }?.let { return it.toMeta() }
        val meta = items[vaultId] ?: vaultFail("VAULT_ITEM_NOT_FOUND", "Vault item not found")
        if (!includeHidden && (!meta.agentVisible || meta.policy.mode == VaultPolicyMode.NEVER_AGENT)) {
            vaultFail("VAULT_ITEM_NOT_FOUND", "Vault item not found")
        }
        if (ownerPackages != null && !ownedBy(meta, ownerPackages)) vaultFail("VAULT_ITEM_NOT_FOUND", "Vault item not found")
        meta
    }

    /** Whether [current] is still [snapshot], ignoring the last-used time a fill updates. */
    private fun sameItem(current: VaultMeta?, snapshot: VaultMeta): Boolean =
        current != null && current.copy(lastUsedAtMs = null) == snapshot.copy(lastUsedAtMs = null)

    /** An ordinary app owns exactly the items bound to one of its packages. */
    fun ownedBy(meta: VaultMeta, ownerPackages: Set<String>): Boolean =
        meta.bindings.packages.any { it in ownerPackages }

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

        val bindings = withRecordedSigners(prev?.bindings, VaultBindings(
            origins = origins.mapNotNull(::normalizeOrigin).distinct(),
            packages = packages.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
            approvedOrigins = prev?.bindings?.approvedOrigins ?: emptyList(),
            allowedHttpHosts = allowedHttpHosts.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }.distinct(),
        ))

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

        // The envelope's AAD names the version, so each version gets its own file and the old one
        // stays until meta.json names the new version. A crash in between leaves the item as it
        // was (the stray new file is removed on the next start) instead of undecryptable.
        val encrypted = crypto.encryptSecrets(vaultId, kind, version, normalizedSecrets)
        writeSecretEnvelopeLocked(vaultId, version, encrypted)
        items[vaultId] = meta
        try {
            saveMetaLocked()
        } catch (error: Exception) {
            if (prev != null) items[vaultId] = prev else items.remove(vaultId)
            secretFile(vaultId, version).delete()
            throw error
        }
        deleteSecretVersionsLocked(vaultId, keep = version)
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
        // A generated password is remembered for good, so it is never bound to a loopback page,
        // whatever the developer setting says.
        if (allOrigins.any { !isHttpsOrigin(it) }) {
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

    /** Provisioning path (`internal/upsertItem`, root and the Vault itself): saves at once. */
    fun upsertFromArgs(args: JSONObject, caller: String): VaultMeta = synchronized(lock) {
        val u = parseUpsertLocked(args)
        saveItemFromGui(
            existingId = u.existingId, kind = u.kind, label = u.label, publicFields = u.publicFields,
            secretFields = u.secretFields, origins = u.origins, packages = u.packages,
            allowedHttpHosts = u.allowedHttpHosts, policy = u.policy, agentVisible = u.agentVisible, caller = caller,
        )
    }

    /**
     * `items/upsert` for trusted callers: the same create/edit the Vault window performs, applied
     * only after the user approves it in [VaultConfirmActivity]. Secret values wait in memory
     * until then and are dropped when the request is denied or expires.
     */
    fun requestUpsert(args: JSONObject, caller: String, ownerUid: Int): JSONObject {
        var launch: Confirmation? = null
        val out = synchronized(lock) {
            val u = parseUpsertLocked(args)
            if (!VaultKind.isPersistent(u.kind)) vaultFail("INVALID_ARGUMENT", "Unsupported vault item kind")
            if (u.label.isEmpty()) vaultFail("INVALID_ARGUMENT", "Label is required")
            val prev = u.existingId?.let { items[it] ?: vaultFail("VAULT_ITEM_NOT_FOUND", "Vault item not found") }
            val lines = listOfNotNull(
                "Item" to (if (prev == null) "New ${u.kind}: ${u.label}" else "Edit ${prev.label} → ${u.label}"),
                u.origins.takeIf { it.isNotEmpty() }?.let { "Sites" to it.joinToString(", ") },
                u.packages.takeIf { it.isNotEmpty() }?.let { "Apps" to it.joinToString(", ") },
                u.allowedHttpHosts.takeIf { it.isNotEmpty() }?.let { "Shortcut HTTPS hosts" to it.joinToString(", ") },
                "Agent policy" to (if (u.agentVisible) u.policy.mode else VaultPolicyMode.NEVER_AGENT) +
                    (if (u.policy.requireBiometric) " · biometric" else ""),
                u.secretFields.keys.takeIf { it.isNotEmpty() }?.let { "Secret fields" to it.joinToString(", ") },
            )
            val c = requestConfirmationLocked(
                ownerUid, if (prev == null) "Save a new Vault item?" else "Change this Vault item?", lines, crypto.isDeviceSecure(),
            ) {
                if (prev != null && !sameItem(items[prev.vaultId], prev)) vaultFail("STALE_TARGET", "The item changed since this request")
                saveItemFromGui(
                    existingId = u.existingId, kind = u.kind, label = u.label, publicFields = u.publicFields,
                    secretFields = u.secretFields, origins = u.origins, packages = u.packages,
                    allowedHttpHosts = u.allowedHttpHosts, policy = u.policy, agentVisible = u.agentVisible,
                    caller = caller,
                ).toJson()
            }
            launch = c
            pendingJson(c)
        }
        launch?.let(::launchConfirmation)
        return out
    }

    private class Upsert(
        val existingId: String?,
        val kind: String,
        val label: String,
        val publicFields: Map<String, String>,
        val secretFields: Map<String, String>,
        val origins: List<String>,
        val packages: List<String>,
        val allowedHttpHosts: List<String>,
        val policy: VaultPolicy,
        val agentVisible: Boolean,
    )

    private fun parseUpsertLocked(args: JSONObject): Upsert {
        val kind = args.optString("kind", "").trim()
        val policy = VaultPolicy.fromJson(
            args.optJSONObject("policy"), VaultPolicyMode.defaultFor(kind, settings), kind == VaultKind.CARD,
        )
        return Upsert(
            existingId = args.optString("vaultId", "").trim().takeIf { it.isNotEmpty() },
            kind = kind,
            label = args.optString("label", "").trim(),
            publicFields = jsonStringMap(args.optJSONObject("publicFields")),
            secretFields = jsonStringMap(args.optJSONObject("secretFields")),
            origins = stringList(args.optJSONArray("origins")),
            packages = stringList(args.optJSONArray("packages")),
            allowedHttpHosts = stringList(args.optJSONArray("allowedHttpHosts")),
            policy = policy,
            agentVisible = args.optBoolean("agentVisible", policy.mode != VaultPolicyMode.NEVER_AGENT),
        )
    }

    /** GUI path: the user is editing the policy in the Vault window itself. */
    fun updatePolicy(args: JSONObject, caller: String): VaultMeta = synchronized(lock) {
        commitPolicyLocked(nextPolicyLocked(args), caller, if (caller == "gui") "gui" else "none")
    }

    /**
     * Provider path for every caller other than the Vault window. Removing a binding or making
     * the policy stricter applies at once; adding a site, app, approved origin or HTTPS host,
     * or loosening the policy, waits for the user in [VaultConfirmActivity].
     */
    fun requestPolicyUpdate(args: JSONObject, caller: String, ownerUid: Int): JSONObject {
        var launch: Confirmation? = null
        val out = synchronized(lock) {
            val next = nextPolicyLocked(args)
            val prev = items.getValue(next.vaultId)
            val changes = policyRelaxations(prev, next)
            if (changes.isEmpty()) return@synchronized commitPolicyLocked(next, caller, "none").toJson()
            val c = requestConfirmationLocked(
                ownerUid, "Loosen protection for ${prev.label}?", changes, crypto.isDeviceSecure(),
            ) {
                if (!sameItem(items[prev.vaultId], prev)) vaultFail("STALE_TARGET", "The item changed since this request")
                commitPolicyLocked(next, caller, "user_confirm").toJson()
            }
            launch = c
            pendingJson(c)
        }
        launch?.let(::launchConfirmation)
        return out
    }

    private fun nextPolicyLocked(args: JSONObject): VaultMeta {
        val vaultId = args.optString("vaultId", "").trim()
        val prev = items[vaultId] ?: vaultFail("VAULT_ITEM_NOT_FOUND", "Vault item not found")
        val nextPolicy = if (args.has("policy")) {
            val parsed = VaultPolicy.merge(args.optJSONObject("policy"), prev.policy)
            if (prev.kind == VaultKind.CARD && parsed.mode == VaultPolicyMode.AUTO_FOR_BOUND_ORIGIN) {
                vaultFail("INVALID_ARGUMENT", "Cards cannot use auto_for_bound_origin")
            }
            parsed
        } else prev.policy

        val nextBindings = if (args.has("bindings")) {
            withRecordedSigners(prev.bindings, VaultBindings.fromJson(args.optJSONObject("bindings")))
        } else prev.bindings

        // Omitting agentVisible keeps it; leaving never_agent makes the item visible again.
        val nextVisible = nextPolicy.mode != VaultPolicyMode.NEVER_AGENT && when {
            args.has("agentVisible") -> args.getBoolean("agentVisible")
            prev.policy.mode == VaultPolicyMode.NEVER_AGENT -> true
            else -> prev.agentVisible
        }
        return prev.copy(
            agentVisible = nextVisible,
            policy = nextPolicy,
            bindings = nextBindings,
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    private fun commitPolicyLocked(updated: VaultMeta, caller: String, approvalMethod: String): VaultMeta {
        val vaultId = updated.vaultId
        items[vaultId] = updated
        // Grants issued under the old bindings must not outlive them.
        grants.values.removeAll { it.vaultId == vaultId }
        saveMetaLocked()
        appendAuditLocked(
            vaultId = vaultId,
            label = updated.label,
            action = "items/updatePolicy",
            caller = caller,
            targetOriginOrPkg = "",
            fieldsUsed = emptyList(),
            outcome = "updated",
            approvalMethod = approvalMethod,
        )
        notifyChanged()
        return updated
    }

    /** Each way [next] protects the item less than [prev], as label/value lines for the user. */
    private fun policyRelaxations(prev: VaultMeta, next: VaultMeta): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val a = prev.policy
        val b = next.policy
        if (strictness(b.mode) < strictness(a.mode)) out.add("Agent policy" to "${a.mode} → ${b.mode}")
        if (a.requireBiometric && !b.requireBiometric) out.add("Biometric" to "required → not required")
        if (b.maxUsesPerTurn > a.maxUsesPerTurn) out.add("Uses per turn" to "${a.maxUsesPerTurn} → ${b.maxUsesPerTurn}")
        if (!a.allowSubdomains && b.allowSubdomains) out.add("Subdomains" to "allowed")
        if (!a.allowPaymentIframes && b.allowPaymentIframes) out.add("Payment frames" to "allowed")
        if (!prev.agentVisible && next.agentVisible) out.add("Agent access" to "hidden → visible")
        fun added(label: String, before: List<String>, after: List<String>) {
            val extra = after.filter { it !in before }
            if (extra.isNotEmpty()) out.add(label to "+ " + extra.joinToString(", "))
        }
        added("Sites", prev.bindings.origins, next.bindings.origins)
        added("Apps", prev.bindings.packages, next.bindings.packages)
        added("Shortcut HTTPS hosts", prev.bindings.allowedHttpHosts, next.bindings.allowedHttpHosts)
        val approvedBefore = prev.bindings.approvedOrigins.associateBy { it.origin }
        val approvedExtra = next.bindings.approvedOrigins.filter { n ->
            val old = approvedBefore[n.origin]
            old == null || (old.expiresAtMs != null && (n.expiresAtMs == null || n.expiresAtMs > old.expiresAtMs))
        }
        if (approvedExtra.isNotEmpty()) out.add("Always-allowed sites" to "+ " + approvedExtra.joinToString(", ") { it.origin })
        return out
    }

    /** GUI path: the user tapped Delete in the Vault window. */
    fun deleteItem(vaultId: String, caller: String): Boolean = synchronized(lock) {
        deleteItemLocked(vaultId, caller, if (caller == "gui") "gui" else "none")
    }

    /** `items/delete` for every caller other than the Vault window: the user confirms in Vault. */
    fun requestDelete(vaultId: String, caller: String, ownerUid: Int): JSONObject {
        var launch: Confirmation? = null
        val out = synchronized(lock) {
            val prev = items[vaultId] ?: vaultFail("VAULT_ITEM_NOT_FOUND", "Vault item not found")
            val c = requestConfirmationLocked(
                ownerUid, "Delete ${prev.label}?", listOf("Item" to "${prev.label} · ${prev.maskedHint}"), crypto.isDeviceSecure(),
            ) {
                if (!sameItem(items[vaultId], prev)) vaultFail("STALE_TARGET", "The item changed since this request")
                JSONObject().put("deleted", deleteItemLocked(vaultId, caller, "user_confirm")).put("vaultId", vaultId)
            }
            launch = c
            pendingJson(c)
        }
        launch?.let(::launchConfirmation)
        return out
    }

    private fun deleteItemLocked(vaultId: String, caller: String, approvalMethod: String): Boolean {
        val prev = items.remove(vaultId) ?: vaultFail("VAULT_ITEM_NOT_FOUND", "Vault item not found")
        grants.values.removeAll { it.vaultId == vaultId }
        saveMetaLocked()
        deleteSecretVersionsLocked(vaultId, keep = null)
        appendAuditLocked(
            vaultId = vaultId,
            label = prev.label,
            action = "items/delete",
            caller = caller,
            targetOriginOrPkg = "",
            fieldsUsed = emptyList(),
            outcome = "deleted",
            approvalMethod = approvalMethod,
        )
        notifyChanged()
        return true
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

    fun listAudit(vaultId: String? = null, limit: Int = 50, ownerPackages: Set<String>? = null): List<VaultAuditEntry> = synchronized(lock) {
        val bounded = limit.coerceIn(1, 200)
        // An ordinary app sees only the entries of visible items bound to its own packages.
        val owned = ownerPackages?.let { pkgs ->
            items.values.filter { it.agentVisible && it.policy.mode != VaultPolicyMode.NEVER_AGENT && ownedBy(it, pkgs) }
                .map { it.vaultId }.toSet()
        }
        audit.asReversed()
            .filter { vaultId.isNullOrEmpty() || it.vaultId == vaultId }
            .filter { owned == null || it.vaultId in owned }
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
    fun healthSummary(includeHidden: Boolean = false, ownerPackages: Set<String>? = null): JSONObject {
        // Decrypt outside the store lock so fills and GUI edits are not held up by a full scan.
        val snapshot = synchronized(lock) {
            items.values.filter { meta ->
                (includeHidden || (meta.agentVisible && meta.policy.mode != VaultPolicyMode.NEVER_AGENT)) &&
                    (ownerPackages == null || ownedBy(meta, ownerPackages))
            }
        }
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
        val visibleCount = snapshot.size
        val unlocked = runCatching { crypto.ensureDeviceUnlocked() }.isSuccess

        for (meta in snapshot) {
            when (meta.kind) {
                VaultKind.LOGIN -> {
                    totalChecked++
                    if (meta.bindings.origins.isEmpty() && meta.bindings.packages.isEmpty()) {
                        unboundLogins.put(JSONObject().put("vaultId", meta.vaultId).put("label", meta.label))
                    }
                    if (unlocked) {
                        runCatching {
                            val sec = readSecrets(meta)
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
        return JSONObject()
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

    private class FillTarget(
        val vaultId: String,
        val targetType: String,
        val targetKey: String,
        val originOrPkg: String,
        val frameOrigin: String?,
        val threadId: String,
        val turnId: String,
        val allocationId: String,
        val controlRevision: Long,
        val fields: List<String>,
    )

    private fun parseFillTarget(args: JSONObject): FillTarget {
        val t = FillTarget(
            vaultId = args.optString("vaultId", "").trim(),
            targetType = args.optString("targetType", "").trim(),
            targetKey = args.optString("targetKey", "").trim(),
            originOrPkg = args.optString("originOrPkg", "").trim(),
            frameOrigin = args.optString("frameOrigin", "").trim().takeIf { it.isNotEmpty() },
            threadId = args.optString("threadId", "").trim(),
            turnId = args.optString("turnId", "").trim(),
            allocationId = args.optString("allocationId", "").trim(),
            controlRevision = args.optLong("controlRevision", -1L),
            fields = stringList(args.optJSONArray("fields")).distinct(),
        )
        if (t.vaultId.isEmpty() || t.targetType !in setOf("web", "native") || t.originOrPkg.isEmpty() ||
            t.fields.isEmpty() || t.threadId.isEmpty() || t.turnId.isEmpty()
        ) {
            vaultFail("INVALID_ARGUMENT", "Missing required fill target parameters")
        }
        return t
    }

    /**
     * Every check a fill must pass. It runs again at each step (prepare, approval, biometric
     * confirmation) because settings, the item and the per-turn quota can change in between.
     * Outstanding grants count against the quota, so parallel fills cannot overrun it.
     * Returns the normalized destination.
     */
    private fun checkFillLocked(meta: VaultMeta, t: FillTarget): String {
        crypto.ensureDeviceUnlocked()
        if (!settings.agentAccessEnabled) {
            vaultFail("VAULT_DISABLED", "Agent access to Taku Vault is disabled in settings")
        }
        val supportedNames = meta.fields.map { it.name }.toSet()
        for (f in t.fields) {
            if (f !in supportedNames) {
                vaultFail("VAULT_FIELD_NOT_FOUND", "Field '$f' does not exist on vault item ${meta.vaultId}")
            }
        }
        val key = turnKey(t.threadId, t.turnId, meta.vaultId)
        val reserved = (turnUses[key]?.used ?: 0) +
            grants.values.count { turnKey(it.threadId, it.turnId, it.vaultId) == key }
        if (reserved >= meta.policy.maxUsesPerTurn) {
            appendAuditLocked(meta.vaultId, meta.label, "vault_fill", "agent", t.originOrPkg, t.fields, "blocked", "none", "MAX_USES_EXCEEDED")
            vaultFail("PERMISSION_DENIED", "Maximum Vault uses per turn reached for this item")
        }
        val normalizedTarget = if (t.targetType == "web") {
            val normOrigin = normalizeOrigin(t.originOrPkg) ?: vaultFail("ORIGIN_MISMATCH", "Invalid target web origin")
            if (!isHttpsOrigin(normOrigin) && !(settings.allowLoopbackWebFills && isHttpLoopbackOrigin(normOrigin))) {
                appendAuditLocked(meta.vaultId, meta.label, "vault_fill", "agent", normOrigin, t.fields, "blocked", "none", "HTTPS_REQUIRED")
                vaultFail("HTTPS_REQUIRED", "Vault refuses to fill credentials over cleartext HTTP")
            }
            val frameOrigin = t.frameOrigin
            if (frameOrigin != null && normalizeOrigin(frameOrigin) != normOrigin) {
                if (!meta.policy.allowPaymentIframes || !VaultPaymentIframes.isTrustedPaymentFrame(frameOrigin)) {
                    appendAuditLocked(meta.vaultId, meta.label, "vault_fill", "agent", "$normOrigin (frame: $frameOrigin)", t.fields, "blocked", "none", "UNTRUSTED_FRAME_ORIGIN")
                    vaultFail("UNTRUSTED_FRAME_ORIGIN", "Target input is inside an untrusted cross-origin iframe")
                }
            }
            normOrigin
        } else {
            t.originOrPkg
        }
        if (meta.policy.mode == VaultPolicyMode.AUTO_FOR_BOUND_ORIGIN && !isTargetBoundLocked(meta, t.targetType, normalizedTarget)) {
            appendAuditLocked(meta.vaultId, meta.label, "vault_fill", "agent", normalizedTarget, t.fields, "blocked", "none", "ORIGIN_MISMATCH")
            vaultFail("ORIGIN_MISMATCH", "Target '$normalizedTarget' does not match bound origin/package for '${meta.label}'")
        }
        return normalizedTarget
    }

    /** "Always allow" is never offered for cards, codes, identities, or a loopback page. */
    private fun canAlwaysAllow(meta: VaultMeta, target: String): Boolean =
        meta.kind != VaultKind.CARD && meta.kind != VaultKind.EPHEMERAL_OTP && meta.kind != VaultKind.IDENTITY &&
            !isHttpLoopbackOrigin(target)

    fun prepareFill(args: JSONObject): JSONObject = synchronized(lock) {
        purgeExpiredOtpsLocked()
        purgeExpiredGrantsLocked()
        val t = parseFillTarget(args)
        val meta = lookupAgentItemLocked(t.vaultId)
        val normalizedTarget = checkFillLocked(meta, t)

        val isBound = isTargetBoundLocked(meta, t.targetType, normalizedTarget)
        val isApprovedOrigin = isTargetApprovedLocked(meta, normalizedTarget)
        val hasExplicitBindings = if (t.targetType == "web") meta.bindings.origins.isNotEmpty() else meta.bindings.packages.isNotEmpty()
        val originMismatchWarning = hasExplicitBindings && !isBound && !isApprovedOrigin

        val autoAllowed = when (meta.policy.mode) {
            VaultPolicyMode.NEVER_AGENT -> vaultFail("VAULT_ITEM_NOT_FOUND", "Vault item not found")
            VaultPolicyMode.CONFIRM_ALWAYS -> false
            VaultPolicyMode.CONFIRM_PER_ORIGIN -> isApprovedOrigin && !meta.policy.requireBiometric
            VaultPolicyMode.AUTO_FOR_BOUND_ORIGIN -> isBound && !meta.policy.requireBiometric
            else -> false
        }

        val response = JSONObject()
            .put("vaultId", t.vaultId)
            .put("kind", meta.kind)
            .put("label", meta.label)
            .put("maskedHint", meta.maskedHint)
            .put("targetType", t.targetType)
            .put("targetOriginOrPkg", normalizedTarget)
            .put("frameOrigin", t.frameOrigin ?: JSONObject.NULL)
            .put("fields", JSONArray(t.fields))
            .put("requireBiometric", meta.policy.requireBiometric)
            .put("canAlwaysAllow", canAlwaysAllow(meta, normalizedTarget))
            .put("originMismatchWarning", originMismatchWarning)
            .put("maskFilledFieldsInScreenshots", settings.maskFilledFieldsInScreenshots)

        if (autoAllowed) {
            response.put("decision", "allow").put("grantNonce", issueGrantLocked(t, normalizedTarget, "auto_bound"))
        } else {
            response.put("decision", "confirm")
        }
        response
    }

    /**
     * Records the user's answer to the broker's approval card. Items that require biometric
     * verification get no grant here: the Vault shows its own confirmation with BiometricPrompt
     * and issues the grant itself, so `approvalMethod: biometric` only ever means the Vault saw a
     * successful biometric or device-credential check. The caller polls `confirmations/await`.
     */
    fun authorizeFill(args: JSONObject, ownerUid: Int): JSONObject {
        var launch: Confirmation? = null
        val out = synchronized(lock) {
            purgeExpiredOtpsLocked()
            purgeExpiredGrantsLocked()
            val t = parseFillTarget(args)
            val meta = lookupAgentItemLocked(t.vaultId)
            if (!args.optBoolean("approved", false)) {
                val shown = if (t.targetType == "web") normalizeOrigin(t.originOrPkg) ?: t.originOrPkg else t.originOrPkg
                appendAuditLocked(t.vaultId, meta.label, "vault_fill", "agent", shown, t.fields, "denied", "surface_confirm", "USER_DENIED")
                vaultFail("USER_DENIED", "User declined Vault fill request")
            }
            val normalizedTarget = checkFillLocked(meta, t)
            val alwaysAllow = args.optBoolean("alwaysAllowForOrigin", false) && canAlwaysAllow(meta, normalizedTarget)
            if (meta.policy.requireBiometric) {
                if (!crypto.isDeviceSecure()) {
                    appendAuditLocked(t.vaultId, meta.label, "vault_fill", "agent", normalizedTarget, t.fields, "blocked", "none", "BIOMETRIC_UNAVAILABLE")
                    vaultFail("BIOMETRIC_UNAVAILABLE", "This item requires biometric verification, but the device has no screen lock")
                }
                val c = requestConfirmationLocked(
                    ownerUid,
                    "Verify to fill ${meta.label}",
                    listOf(
                        "Destination" to normalizedTarget,
                        "Credential" to listOf(meta.label, meta.maskedHint).filter { it.isNotEmpty() }.joinToString(" · "),
                        "Fields" to t.fields.joinToString(", "),
                    ),
                    requireBiometric = true,
                ) {
                    val current = lookupAgentItemLocked(t.vaultId)
                    if (checkFillLocked(current, t) != normalizedTarget) {
                        vaultFail("STALE_TARGET", "Target changed before verification")
                    }
                    if (alwaysAllow) rememberApprovedOriginLocked(t.vaultId, normalizedTarget)
                    grantJson(issueGrantLocked(t, normalizedTarget, "biometric"))
                }
                launch = c
                return@synchronized pendingJson(c)
            }
            if (alwaysAllow) rememberApprovedOriginLocked(t.vaultId, normalizedTarget)
            grantJson(issueGrantLocked(t, normalizedTarget, "surface_confirm")).put("status", "approved")
        }
        launch?.let(::launchConfirmation)
        return out
    }

    private fun rememberApprovedOriginLocked(vaultId: String, target: String) {
        val existing = items[vaultId] ?: return
        val updatedApproved = existing.bindings.approvedOrigins.filterNot { it.origin == target } +
            VaultApprovedOrigin(target, System.currentTimeMillis(), null)
        items[vaultId] = existing.copy(
            bindings = existing.bindings.copy(approvedOrigins = updatedApproved),
            updatedAtMs = System.currentTimeMillis(),
        )
        saveMetaLocked()
    }

    private fun grantJson(nonce: String): JSONObject =
        JSONObject().put("grantNonce", nonce).put("expiresInSec", GRANT_TTL_MS / 1000L)

    fun resolveFill(args: JSONObject): JSONObject = synchronized(lock) {
        crypto.ensureDeviceUnlocked()
        purgeExpiredOtpsLocked()
        purgeExpiredGrantsLocked()

        val nonce = args.optString("grantNonce", "").trim()
        val grant = grants.remove(nonce) ?: vaultFail("APPROVAL_EXPIRED", "Vault fill approval expired or was already consumed")
        if (System.currentTimeMillis() > grant.expiresAtMs) {
            vaultFail("APPROVAL_EXPIRED", "Vault fill approval expired")
        }
        if (!settings.agentAccessEnabled) {
            vaultFail("VAULT_DISABLED", "Agent access to Taku Vault is disabled in settings")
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
            if (!meta.agentVisible || meta.policy.mode == VaultPolicyMode.NEVER_AGENT) {
                vaultFail("VAULT_ITEM_NOT_FOUND", "Vault item not found")
            }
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

        purgeTurnUsesLocked(now)
        val use = turnUses.getOrPut(turnKey(grant.threadId, grant.turnId, grant.vaultId)) { TurnUse(0, now) }
        use.used++
        use.touchedAtMs = now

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

    /**
     * Resolves `{{vault:<vaultId>.<field>}}` for Shortcut Engine HTTPS requests. A Shortcut runs
     * unattended, so it may only send items the user set to `auto_for_bound_origin` without
     * biometric, and only to hosts in `bindings.allowedHttpHosts`. Loopback is refused: any app
     * on the device can listen there.
     */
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
        if (scheme != "https" || host.isEmpty() || host == "localhost" || host.endsWith(".localhost") ||
            host.startsWith("127.") || host == "[::1]" || host == "::1"
        ) {
            appendAuditLocked(vaultId, vaultId, "shortcut_http", caller, host.ifEmpty { url.take(120) }, listOf(field), "blocked", "none", "HTTPS_REQUIRED")
            vaultFail("HTTPS_REQUIRED", "Vault HTTP credentials require HTTPS to a non-loopback host")
        }
        if (ephemeralOtps.containsKey(vaultId)) vaultFail("VAULT_ITEM_NOT_FOUND", "Vault item not found")
        val meta = lookupAgentItemLocked(vaultId)
        if (meta.policy.mode != VaultPolicyMode.AUTO_FOR_BOUND_ORIGIN || meta.policy.requireBiometric) {
            appendAuditLocked(vaultId, meta.label, "shortcut_http", caller, host, listOf(field), "blocked", "none", "USER_CONFIRMATION_REQUIRED")
            vaultFail(
                "USER_CONFIRMATION_REQUIRED",
                "Shortcut HTTP use needs '${meta.label}' set to auto_for_bound_origin without biometric in Taku Vault",
            )
        }
        if (meta.fields.none { it.name == field }) vaultFail("VAULT_FIELD_NOT_FOUND", "Field '$field' not found")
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

    // -------------------------------------------------------------------------
    // Android Autofill (the user filling another app or a Surf page by hand)
    // -------------------------------------------------------------------------

    /** What one Autofill suggestion may release, kept here so nothing in an Intent decides it. */
    private class AutofillAuth(
        val nonce: String,
        val vaultId: String,
        val version: Int,
        val caller: VaultAutofillCaller,
        val wantCard: Boolean,
        val fields: List<String>,
        val targets: Map<String, Any>,
        val expiresAtMs: Long,
    )

    /** The request [VaultAutofillAuthActivity] shows: what goes where, and whether to verify. */
    internal class AutofillRequest(
        val label: String,
        val maskedHint: String,
        val destination: String,
        val requireVerification: Boolean,
        val targets: Map<String, Any>,
    )

    private val autofillAuths = LinkedHashMap<String, AutofillAuth>()

    /**
     * Suggestions for an Android Autofill request. They carry labels only: each one is a nonce
     * for [VaultAutofillAuthActivity], which releases the values after the user picks it (and
     * passes BiometricPrompt for cards and `requireBiometric` items). [targets] maps the Vault
     * field names to the requesting app's views (AutofillId on the device).
     */
    fun offerAutofill(caller: VaultAutofillCaller, wantCard: Boolean, targets: Map<String, Any>): List<VaultAutofillOffer> =
        synchronized(lock) {
            if (!runCatching { crypto.ensureDeviceUnlocked() }.isSuccess) return emptyList()
            purgeAutofillAuthsLocked()
            val wanted = if (wantCard) VaultAutofillMatcher.CARD_FIELDS else VaultAutofillMatcher.LOGIN_FIELDS
            val out = ArrayList<VaultAutofillOffer>()
            for (meta in items.values) {
                if (!VaultAutofillMatcher.matches(meta, caller, wantCard)) continue
                val available = autofillFieldNames(meta)
                val fields = wanted.filter { it in targets && it in available }
                if (fields.isEmpty()) continue
                val nonce = "vfill_" + UUID.randomUUID().toString().replace("-", "")
                autofillAuths[nonce] = AutofillAuth(
                    nonce, meta.vaultId, meta.version, caller, wantCard, fields,
                    fields.associateWith { targets.getValue(it) }, System.currentTimeMillis() + AUTOFILL_AUTH_TTL_MS,
                )
                out.add(VaultAutofillOffer(
                    nonce = nonce,
                    vaultId = meta.vaultId,
                    presentation = listOf(meta.label, meta.maskedHint).filter { it.isNotEmpty() }.joinToString(" · "),
                    fields = fields,
                    requireVerification = VaultAutofillMatcher.requiresVerification(meta),
                ))
            }
            while (autofillAuths.size > MAX_AUTOFILL_AUTHS) autofillAuths.remove(autofillAuths.keys.first())
            out
        }

    /** For [VaultAutofillAuthActivity]: the pending suggestion, or null once used, expired or stale. */
    fun autofillRequest(nonce: String): AutofillRequest? = synchronized(lock) {
        purgeAutofillAuthsLocked()
        val auth = autofillAuths[nonce] ?: return null
        val meta = currentAutofillItemLocked(auth) ?: return null
        AutofillRequest(
            meta.label, meta.maskedHint, auth.caller.destination(),
            VaultAutofillMatcher.requiresVerification(meta), auth.targets,
        )
    }

    /**
     * Releases a suggestion's values once. [verified] says the activity saw BiometricPrompt or the
     * screen lock succeed; an item that needs it gets nothing without. The item must still be the
     * version that was offered and still match the same caller.
     */
    fun completeAutofill(nonce: String, verified: Boolean): Map<String, String> = synchronized(lock) {
        crypto.ensureDeviceUnlocked()
        purgeAutofillAuthsLocked()
        val auth = autofillAuths.remove(nonce) ?: vaultFail("APPROVAL_EXPIRED", "This Autofill suggestion expired")
        val meta = currentAutofillItemLocked(auth) ?: vaultFail("STALE_TARGET", "The item changed since it was suggested")
        val needsVerification = VaultAutofillMatcher.requiresVerification(meta)
        if (needsVerification && !verified) {
            appendAuditLocked(meta.vaultId, meta.label, "autofill", "autofill", auth.caller.destination(), auth.fields, "blocked", "none", "VERIFICATION_REQUIRED")
            vaultFail("VERIFICATION_REQUIRED", "Verify with biometrics or the screen lock to fill this item")
        }
        val resolved = resolveFieldsForItem(meta, loadSecretsLocked(meta))
        val out = LinkedHashMap<String, String>()
        for (field in auth.fields) resolved[field]?.let { out[field] = it }
        items[meta.vaultId] = meta.copy(lastUsedAtMs = System.currentTimeMillis())
        saveMetaLocked()
        appendAuditLocked(
            vaultId = meta.vaultId,
            label = meta.label,
            action = "autofill",
            caller = "autofill",
            targetOriginOrPkg = auth.caller.destination(),
            fieldsUsed = out.keys.toList(),
            outcome = "approved",
            approvalMethod = if (needsVerification) "biometric" else "user_tap",
        )
        notifyChanged()
        out
    }

    /** The user dismissed the verification: the suggestion is spent. */
    fun cancelAutofill(nonce: String) {
        synchronized(lock) { autofillAuths.remove(nonce) }
    }

    private fun currentAutofillItemLocked(auth: AutofillAuth): VaultMeta? {
        val meta = items[auth.vaultId] ?: return null
        if (meta.version != auth.version || !VaultAutofillMatcher.matches(meta, auth.caller, auth.wantCard)) return null
        return meta
    }

    /** Field names Autofill can fill for [meta], from metadata alone (nothing is decrypted). */
    private fun autofillFieldNames(meta: VaultMeta): Set<String> = meta.fields.map { it.name }.toSet()

    private fun purgeAutofillAuthsLocked() {
        val now = System.currentTimeMillis()
        autofillAuths.values.removeAll { now > it.expiresAtMs }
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

    private fun issueGrantLocked(t: FillTarget, normalizedTarget: String, approvalMethod: String): String {
        val nonce = "vgrant_" + UUID.randomUUID().toString().replace("-", "")
        grants[nonce] = FillGrant(
            nonce = nonce,
            vaultId = t.vaultId,
            threadId = t.threadId,
            turnId = t.turnId,
            allocationId = t.allocationId,
            controlRevision = t.controlRevision,
            targetType = t.targetType,
            targetKey = t.targetKey,
            originOrPkg = normalizedTarget,
            frameOrigin = t.frameOrigin,
            fields = t.fields,
            approvalMethod = approvalMethod,
            expiresAtMs = System.currentTimeMillis() + GRANT_TTL_MS,
        )
        return nonce
    }

    private fun turnKey(threadId: String, turnId: String, vaultId: String) = "$threadId|$turnId|$vaultId"

    /** Turns end without telling the Vault, so use counts expire instead of piling up. */
    private fun purgeTurnUsesLocked(now: Long) {
        turnUses.values.removeAll { now - it.touchedAtMs > TURN_USE_TTL_MS }
        while (turnUses.size > MAX_TURN_USES) turnUses.remove(turnUses.keys.first())
    }

    // -------------------------------------------------------------------------
    // User confirmations (VaultConfirmActivity)
    // -------------------------------------------------------------------------

    private fun requestConfirmationLocked(
        ownerUid: Int,
        title: String,
        lines: List<Pair<String, String>>,
        requireBiometric: Boolean,
        apply: () -> JSONObject,
    ): Confirmation {
        purgeConfirmationsLocked()
        if (confirmations.values.count { it.ownerUid == ownerUid && it.state == "pending" } >= MAX_PENDING_CONFIRMATIONS_PER_CALLER) {
            vaultFail("RATE_LIMITED", "Too many Vault requests are already waiting for the user")
        }
        val c = Confirmation(
            id = "vconf_" + UUID.randomUUID().toString().replace("-", ""),
            ownerUid = ownerUid,
            title = title.take(120),
            lines = lines.take(12).map { it.first.take(40) to it.second.take(300) },
            requireBiometric = requireBiometric,
            expiresAtMs = System.currentTimeMillis() + CONFIRMATION_TTL_MS,
            apply = apply,
        )
        confirmations[c.id] = c
        return c
    }

    /** Shows the confirmation; call without the lock held. */
    private fun launchConfirmation(c: Confirmation) {
        if (!host.showConfirmation(c.id)) {
            synchronized(lock) {
                if (c.state == "pending") {
                    finishConfirmationLocked(c, "failed", "CONFIRMATION_UNAVAILABLE", "Taku Vault could not show the confirmation")
                }
            }
        }
    }

    private fun pendingJson(c: Confirmation): JSONObject = JSONObject()
        .put("status", "pending_user_confirmation")
        .put("confirmationId", c.id)
        .put("expiresInSec", ((c.expiresAtMs - System.currentTimeMillis()).coerceAtLeast(0L) / 1000L))

    /** For [VaultConfirmActivity] in this process only; null once decided or expired. */
    fun pendingConfirmation(id: String): Confirmation? = synchronized(lock) {
        purgeConfirmationsLocked()
        confirmations[id]?.takeIf { it.state == "pending" }
    }

    /** Called by [VaultConfirmActivity] after the user answers (and passed BiometricPrompt if required). */
    fun decideConfirmation(id: String, approved: Boolean) {
        synchronized(lock) {
            purgeConfirmationsLocked()
            val c = confirmations[id]?.takeIf { it.state == "pending" } ?: return
            if (!approved) {
                finishConfirmationLocked(c, "denied", "USER_DENIED", "The user declined in Taku Vault")
                return
            }
            try {
                c.result = (c.apply ?: vaultFail("APPROVAL_EXPIRED", "Confirmation expired")).invoke()
                finishConfirmationLocked(c, "approved", "", "")
            } catch (e: VaultError) {
                finishConfirmationLocked(c, "failed", e.code, e.message)
            } catch (_: Exception) {
                finishConfirmationLocked(c, "failed", "INTERNAL_ERROR", "Vault operation failed")
            }
        }
    }

    /**
     * `confirmations/await`: waits up to [waitMs] for the user's answer to a request this caller
     * made. Returns the pending state again on timeout, the approved result once, or the failure.
     * Waits on the confirmation itself, never while holding the store lock.
     */
    fun awaitConfirmation(id: String, ownerUid: Int, waitMs: Long): JSONObject {
        val c = synchronized(lock) {
            purgeConfirmationsLocked()
            confirmations[id]?.takeIf { it.ownerUid == ownerUid }
        } ?: vaultFail("CONFIRMATION_NOT_FOUND", "No such Vault confirmation for this caller")
        val left = (c.expiresAtMs - System.currentTimeMillis()).coerceAtLeast(0L)
        val wait = waitMs.coerceIn(0L, MAX_CONFIRMATION_WAIT_MS).coerceAtMost(left)
        if (wait > 0) c.done.await(wait, TimeUnit.MILLISECONDS)
        synchronized(lock) {
            purgeConfirmationsLocked()
            return when (c.state) {
                "pending" -> pendingJson(c)
                "approved" -> {
                    confirmations.remove(id)
                    JSONObject().put("status", "approved").put("confirmationId", id).put("result", c.result ?: JSONObject())
                }
                else -> {
                    confirmations.remove(id)
                    vaultFail(c.errorCode, c.errorMessage)
                }
            }
        }
    }

    private fun finishConfirmationLocked(c: Confirmation, state: String, code: String, message: String) {
        c.state = state
        c.errorCode = code
        c.errorMessage = message
        c.apply = null // drop captured values (e.g. secrets waiting in an upsert)
        c.done.countDown()
        if (state != "approved") {
            appendAuditLocked("_confirmation", c.title, "confirmation", "uid:${c.ownerUid}", "", emptyList(), state, "none", code)
        }
    }

    private fun purgeConfirmationsLocked() {
        val now = System.currentTimeMillis()
        for (c in confirmations.values.toList()) {
            if (c.state == "pending" && now > c.expiresAtMs) {
                finishConfirmationLocked(c, "expired", "APPROVAL_EXPIRED", "The user did not answer in time")
            }
        }
        // A caller that never collects its answer leaves the entry behind for one more minute.
        confirmations.values.removeAll { it.state != "pending" && now > it.expiresAtMs + 60_000L }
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
                val now = System.currentTimeMillis()
                var code = VaultTotp.generate(seed, timeMs = now, digits = digits, periodSec = period)
                if (code.remainingSec <= 2) {
                    // About to roll over: use the next window's code (valid in ≤2 s) instead of
                    // sleeping while the store lock is held.
                    code = VaultTotp.generate(seed, timeMs = now + code.remainingSec * 1000L, digits = digits, periodSec = period)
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

    /** File read and Keystore decrypt only; safe without the lock for a metadata snapshot. */
    private fun readSecrets(meta: VaultMeta): LinkedHashMap<String, String> = loadSecretsLocked(meta)

    private fun loadSecretsLocked(meta: VaultMeta): LinkedHashMap<String, String> {
        val file = secretFile(meta.vaultId, meta.version)
        if (!file.isFile) vaultFail("VAULT_ITEM_NOT_FOUND", "Encrypted secret payload missing")
        val envelope = JSONObject(file.readText(StandardCharsets.UTF_8))
        return crypto.decryptSecrets(meta.vaultId, meta.kind, meta.version, envelope)
    }

    /** `secrets/<vaultId>.v<version>.enc`: the envelope for exactly the version meta.json names. */
    private fun secretFile(vaultId: String, version: Int): File = File(secretsDir, "$vaultId.v$version.enc")

    private fun writeSecretEnvelopeLocked(vaultId: String, version: Int, envelope: JSONObject) {
        atomicWrite(secretFile(vaultId, version), envelope.toString())
    }

    /** Removes [vaultId]'s envelopes other than version [keep] (all of them when null). */
    private fun deleteSecretVersionsLocked(vaultId: String, keep: Int?) {
        val prefix = "$vaultId.v"
        secretsDir.listFiles()?.forEach { file ->
            val name = file.name
            if (name.startsWith(prefix) && name.endsWith(".enc") && (keep == null || name != secretFile(vaultId, keep).name)) {
                file.delete()
            }
        }
    }

    /**
     * Drops envelopes meta.json does not name: a version written just before a crash, the version
     * an edit replaced, or an item deleted before its files were. Leftover temporary files go too.
     */
    private fun pruneSecretFilesLocked() {
        val wanted = items.values.map { secretFile(it.vaultId, it.version).name }.toSet()
        secretsDir.listFiles()?.forEach { file ->
            if (file.name !in wanted) file.delete()
        }
    }

    /**
     * The signing certificate each bound package had when it was bound. A package kept from
     * [prev] keeps its recorded certificate, so a later re-install signed by someone else does not
     * inherit the binding; a package that is new, or was not installed before, is recorded now.
     */
    private fun withRecordedSigners(prev: VaultBindings?, next: VaultBindings): VaultBindings {
        val signers = LinkedHashMap<String, String>()
        for (pkg in next.packages) {
            val recorded = prev?.packageSigners?.get(pkg)?.takeIf { pkg in prev.packages }
            val signer = recorded ?: host.packageSigners(pkg)?.lastOrNull()
            if (signer != null) signers[pkg] = signer
        }
        return next.copy(packageSigners = signers)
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
            pruneSecretFilesLocked()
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
        host.beforeWrite(target)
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
        private const val CONFIRMATION_TTL_MS = 120_000L
        private const val MAX_CONFIRMATION_WAIT_MS = 10_000L
        private const val MAX_PENDING_CONFIRMATIONS_PER_CALLER = 4
        private const val TURN_USE_TTL_MS = 6 * 60 * 60 * 1000L
        private const val MAX_TURN_USES = 1024
        private const val AUTOFILL_AUTH_TTL_MS = 5 * 60_000L
        private const val MAX_AUTOFILL_AUTHS = 64

        /** never_agent is the strictest mode, auto_for_bound_origin the loosest. */
        fun strictness(mode: String): Int = when (mode) {
            VaultPolicyMode.AUTO_FOR_BOUND_ORIGIN -> 0
            VaultPolicyMode.CONFIRM_PER_ORIGIN -> 1
            VaultPolicyMode.CONFIRM_ALWAYS -> 2
            else -> 3
        }

        fun jsonStringMap(obj: JSONObject?): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            if (obj == null) return out
            for (k in obj.keys()) {
                val v = obj.optString(k, "")
                if (v.isNotEmpty()) out[k] = v
            }
            return out
        }
        private val OTP_CODE_PATTERN = Pattern.compile("(?<!\\d)(\\d{4,8})(?!\\d)")
        private val DOMAIN_PATTERN = Pattern.compile("\\b([a-zA-Z0-9-]+\\.(?:com|org|net|io|ai|co|dev|app|gov|edu|cn))\\b")

        @Volatile
        private var instance: VaultStore? = null

        fun get(context: Context): VaultStore =
            instance ?: synchronized(this) {
                instance ?: VaultStore(AndroidVaultHost(context.applicationContext)).also { instance = it }
            }
    }
}

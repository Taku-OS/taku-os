package org.taku.vault

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Locale

internal class VaultError(val code: String, override val message: String) : Exception(message)

internal fun vaultFail(code: String, message: String): Nothing = throw VaultError(code, message)

internal object VaultKind {
    const val LOGIN = "login"
    const val CARD = "card"
    const val TOTP = "totp"
    const val API_KEY = "api_key"
    const val IDENTITY = "identity"
    const val EPHEMERAL_OTP = "ephemeral_otp"

    val ALL = listOf(LOGIN, CARD, TOTP, API_KEY, IDENTITY, EPHEMERAL_OTP)
    val PERSISTENT = listOf(LOGIN, CARD, TOTP, API_KEY, IDENTITY)

    fun isPersistent(kind: String): Boolean = kind in PERSISTENT
    fun isValid(kind: String): Boolean = kind in ALL
}

internal object VaultPolicyMode {
    const val NEVER_AGENT = "never_agent"
    const val CONFIRM_ALWAYS = "confirm_always"
    const val CONFIRM_PER_ORIGIN = "confirm_per_origin"
    const val AUTO_FOR_BOUND_ORIGIN = "auto_for_bound_origin"

    val ALL = setOf(NEVER_AGENT, CONFIRM_ALWAYS, CONFIRM_PER_ORIGIN, AUTO_FOR_BOUND_ORIGIN)

    fun defaultFor(kind: String, settings: VaultSettings): String = when (kind) {
        VaultKind.CARD -> settings.defaultCardPolicy
        VaultKind.LOGIN -> settings.defaultLoginPolicy
        VaultKind.TOTP, VaultKind.API_KEY -> CONFIRM_PER_ORIGIN
        VaultKind.IDENTITY, VaultKind.EPHEMERAL_OTP -> CONFIRM_ALWAYS
        else -> CONFIRM_ALWAYS
    }
}

internal object VaultPaymentIframes {
    val TRUSTED_ORIGINS = setOf(
        "https://js.stripe.com",
        "https://checkout.stripe.com",
        "https://elements.stripe.com",
        "https://checkoutshopper-live.adyen.com",
        "https://checkoutshopper-test.adyen.com",
        "https://assets.braintreegateway.com",
        "https://www.paypal.com",
        "https://www.sandbox.paypal.com",
        "https://checkout.shopifycs.com",
        "https://pay.shopify.com",
        "https://web.squarecdn.com",
        "https://pci-connect.squareup.com",
    )

    fun isTrustedPaymentFrame(origin: String): Boolean =
        normalizeOrigin(origin)?.let { it in TRUSTED_ORIGINS } == true
}

internal data class VaultFieldSpec(
    val name: String,
    val sensitivity: String, // "low" | "secret"
) {
    fun toJson(): JSONObject = JSONObject().put("name", name).put("sensitivity", sensitivity)

    companion object {
        fun fromJson(obj: JSONObject): VaultFieldSpec =
            VaultFieldSpec(obj.getString("name"), obj.optString("sensitivity", "secret"))
    }
}

internal data class VaultApprovedOrigin(
    val origin: String,
    val approvedAtMs: Long,
    val expiresAtMs: Long? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("origin", origin)
        .put("approvedAtMs", approvedAtMs)
        .put("expiresAtMs", expiresAtMs ?: JSONObject.NULL)

    companion object {
        fun fromJson(obj: JSONObject): VaultApprovedOrigin = VaultApprovedOrigin(
            origin = obj.getString("origin"),
            approvedAtMs = obj.optLong("approvedAtMs", 0L),
            expiresAtMs = if (obj.isNull("expiresAtMs")) null else obj.optLong("expiresAtMs"),
        )
    }
}

internal data class VaultPolicy(
    val mode: String,
    val requireBiometric: Boolean = false,
    val allowSubdomains: Boolean = false,
    val allowPaymentIframes: Boolean = true,
    val maxUsesPerTurn: Int = 2,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("mode", mode)
        .put("requireBiometric", requireBiometric)
        .put("allowSubdomains", allowSubdomains)
        .put("allowPaymentIframes", allowPaymentIframes)
        .put("maxUsesPerTurn", maxUsesPerTurn)

    companion object {
        fun fromJson(obj: JSONObject?, fallbackMode: String, fallbackBiometric: Boolean): VaultPolicy {
            if (obj == null) return VaultPolicy(mode = fallbackMode, requireBiometric = fallbackBiometric)
            val mode = obj.optString("mode", fallbackMode).takeIf { it in VaultPolicyMode.ALL } ?: fallbackMode
            return VaultPolicy(
                mode = mode,
                requireBiometric = obj.optBoolean("requireBiometric", fallbackBiometric),
                allowSubdomains = obj.optBoolean("allowSubdomains", false),
                allowPaymentIframes = obj.optBoolean("allowPaymentIframes", true),
                maxUsesPerTurn = obj.optInt("maxUsesPerTurn", 2).coerceIn(1, 10),
            )
        }

        /** A partial policy update: omitted keys keep [prev]'s values. */
        fun merge(obj: JSONObject?, prev: VaultPolicy): VaultPolicy {
            if (obj == null) return prev
            return VaultPolicy(
                mode = obj.optString("mode", prev.mode).takeIf { it in VaultPolicyMode.ALL } ?: prev.mode,
                requireBiometric = obj.optBoolean("requireBiometric", prev.requireBiometric),
                allowSubdomains = obj.optBoolean("allowSubdomains", prev.allowSubdomains),
                allowPaymentIframes = obj.optBoolean("allowPaymentIframes", prev.allowPaymentIframes),
                maxUsesPerTurn = obj.optInt("maxUsesPerTurn", prev.maxUsesPerTurn).coerceIn(1, 10),
            )
        }
    }
}

/**
 * Where an item may be used. [packageSigners] maps a bound package to the SHA-256 digest of the
 * signing certificate it had when the binding was made. The Vault records it from the package
 * manager; a caller's value is never taken, so Autofill offers the login only to that same app.
 */
internal data class VaultBindings(
    val origins: List<String> = emptyList(),
    val packages: List<String> = emptyList(),
    val approvedOrigins: List<VaultApprovedOrigin> = emptyList(),
    val allowedHttpHosts: List<String> = emptyList(),
    val packageSigners: Map<String, String> = emptyMap(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("origins", JSONArray(origins))
        .put("packages", JSONArray(packages))
        .put("approvedOrigins", JSONArray().apply { approvedOrigins.forEach { put(it.toJson()) } })
        .put("allowedHttpHosts", JSONArray(allowedHttpHosts))
        .put("packageSigners", JSONObject().apply { packageSigners.forEach { (k, v) -> put(k, v) } })

    companion object {
        fun fromJson(obj: JSONObject?): VaultBindings {
            if (obj == null) return VaultBindings()
            val origins = stringList(obj.optJSONArray("origins")).mapNotNull(::normalizeOrigin).distinct()
            val packages = stringList(obj.optJSONArray("packages")).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val approved = mutableListOf<VaultApprovedOrigin>()
            val arr = obj.optJSONArray("approvedOrigins")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { approved.add(VaultApprovedOrigin.fromJson(it)) }
                }
            }
            val hosts = stringList(obj.optJSONArray("allowedHttpHosts"))
                .map { it.trim().lowercase(Locale.ROOT) }
                .filter { it.isNotEmpty() && !it.contains('/') && !it.contains(' ') }
                .distinct()
            val signers = LinkedHashMap<String, String>()
            obj.optJSONObject("packageSigners")?.let { map ->
                for (k in map.keys()) {
                    val v = map.optString(k, "")
                    if (k in packages && v.isNotEmpty()) signers[k] = v
                }
            }
            return VaultBindings(origins, packages, approved, hosts, signers)
        }
    }
}

internal data class VaultMeta(
    val vaultId: String,
    val kind: String,
    val label: String,
    val maskedHint: String,
    val agentVisible: Boolean,
    val policy: VaultPolicy,
    val bindings: VaultBindings,
    val fields: List<VaultFieldSpec>,
    val publicFields: Map<String, String>, // Safe non-secret metadata fields (username, brand, last4, expMonth, expYear, holder, issuer, email, etc.)
    val version: Int = 1,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val lastUsedAtMs: Long? = null,
) {
    fun toJson(): JSONObject {
        val obj = JSONObject()
            .put("vaultId", vaultId)
            .put("kind", kind)
            .put("label", label)
            .put("maskedHint", maskedHint)
            .put("agentVisible", agentVisible)
            .put("policy", policy.toJson())
            .put("bindings", bindings.toJson())
            .put("fields", JSONArray().apply { fields.forEach { put(it.toJson()) } })
            .put("version", version)
            .put("createdAtMs", createdAtMs)
            .put("updatedAtMs", updatedAtMs)
            .put("lastUsedAtMs", lastUsedAtMs ?: JSONObject.NULL)
        val pub = JSONObject()
        for ((k, v) in publicFields) pub.put(k, v)
        obj.put("publicFields", pub)
        // Convenience top-level safe hints matching the spec
        publicFields["username"]?.takeIf { it.isNotEmpty() }?.let { obj.put("username", it) }
        publicFields["brand"]?.takeIf { it.isNotEmpty() }?.let { obj.put("brand", it) }
        publicFields["last4"]?.takeIf { it.isNotEmpty() }?.let { obj.put("last4", it) }
        publicFields["expMonth"]?.takeIf { it.isNotEmpty() }?.let { obj.put("expMonth", it) }
        publicFields["expYear"]?.takeIf { it.isNotEmpty() }?.let { obj.put("expYear", it) }
        publicFields["issuer"]?.takeIf { it.isNotEmpty() }?.let { obj.put("issuer", it) }
        publicFields["service"]?.takeIf { it.isNotEmpty() }?.let { obj.put("service", it) }
        publicFields["keyPrefix"]?.takeIf { it.isNotEmpty() }?.let { obj.put("keyPrefix", it) }
        publicFields["sender"]?.takeIf { it.isNotEmpty() }?.let { obj.put("sender", it) }
        return obj
    }

    companion object {
        fun fromJson(obj: JSONObject): VaultMeta {
            val kind = obj.getString("kind")
            val fieldsArr = obj.optJSONArray("fields")
            val fields = mutableListOf<VaultFieldSpec>()
            if (fieldsArr != null) {
                for (i in 0 until fieldsArr.length()) {
                    fieldsArr.optJSONObject(i)?.let { fields.add(VaultFieldSpec.fromJson(it)) }
                }
            }
            val pubMap = LinkedHashMap<String, String>()
            val pubObj = obj.optJSONObject("publicFields")
            if (pubObj != null) {
                val keys = pubObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = pubObj.optString(k, "")
                    if (v.isNotEmpty()) pubMap[k] = v
                }
            }
            return VaultMeta(
                vaultId = obj.getString("vaultId"),
                kind = kind,
                label = obj.getString("label"),
                maskedHint = obj.optString("maskedHint", ""),
                agentVisible = obj.optBoolean("agentVisible", true),
                policy = VaultPolicy.fromJson(
                    obj.optJSONObject("policy"),
                    if (kind == VaultKind.CARD) VaultPolicyMode.CONFIRM_ALWAYS else VaultPolicyMode.CONFIRM_PER_ORIGIN,
                    kind == VaultKind.CARD,
                ),
                bindings = VaultBindings.fromJson(obj.optJSONObject("bindings")),
                fields = fields,
                publicFields = pubMap,
                version = obj.optInt("version", 1),
                createdAtMs = obj.optLong("createdAtMs", 0L),
                updatedAtMs = obj.optLong("updatedAtMs", 0L),
                lastUsedAtMs = if (obj.isNull("lastUsedAtMs")) null else obj.optLong("lastUsedAtMs"),
            )
        }
    }
}

internal data class VaultSettings(
    val agentAccessEnabled: Boolean = true,
    val defaultCardPolicy: String = VaultPolicyMode.CONFIRM_ALWAYS,
    val defaultLoginPolicy: String = VaultPolicyMode.CONFIRM_PER_ORIGIN,
    val captureSmsOtp: Boolean = false,
    val maskFilledFieldsInScreenshots: Boolean = true,
    /**
     * Developer setting: web fills may target `http://localhost` and `http://127.0.0.1`. Any app
     * can serve a page there, so it is off by default, turning it on needs the user, and such an
     * origin is never remembered with "Always allow".
     */
    val allowLoopbackWebFills: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("agentAccessEnabled", agentAccessEnabled)
        .put("defaultCardPolicy", defaultCardPolicy)
        .put("defaultLoginPolicy", defaultLoginPolicy)
        .put("captureSmsOtp", captureSmsOtp)
        .put("maskFilledFieldsInScreenshots", maskFilledFieldsInScreenshots)
        .put("allowLoopbackWebFills", allowLoopbackWebFills)

    companion object {
        fun fromJson(obj: JSONObject?): VaultSettings {
            if (obj == null) return VaultSettings()
            val cardPol = obj.optString("defaultCardPolicy", VaultPolicyMode.CONFIRM_ALWAYS)
                .takeIf { it == VaultPolicyMode.CONFIRM_ALWAYS || it == VaultPolicyMode.NEVER_AGENT }
                ?: VaultPolicyMode.CONFIRM_ALWAYS
            val loginPol = obj.optString("defaultLoginPolicy", VaultPolicyMode.CONFIRM_PER_ORIGIN)
                .takeIf { it in VaultPolicyMode.ALL }
                ?: VaultPolicyMode.CONFIRM_PER_ORIGIN
            return VaultSettings(
                agentAccessEnabled = obj.optBoolean("agentAccessEnabled", true),
                defaultCardPolicy = cardPol,
                defaultLoginPolicy = loginPol,
                captureSmsOtp = obj.optBoolean("captureSmsOtp", false),
                maskFilledFieldsInScreenshots = obj.optBoolean("maskFilledFieldsInScreenshots", true),
                allowLoopbackWebFills = obj.optBoolean("allowLoopbackWebFills", false),
            )
        }

        val KEYS = setOf(
            "agentAccessEnabled", "defaultCardPolicy", "defaultLoginPolicy", "captureSmsOtp",
            "maskFilledFieldsInScreenshots", "allowLoopbackWebFills",
        )
    }
}

internal data class VaultAuditEntry(
    val eventId: String,
    val timestampMs: Long,
    val vaultId: String,
    val label: String,
    val action: String,
    val caller: String,
    val targetOriginOrPkg: String,
    val fieldsUsed: List<String>,
    val outcome: String, // "approved" | "auto_allowed" | "denied" | "blocked" | "created" | "updated" | "deleted"
    val approvalMethod: String, // "biometric" | "surface_confirm" | "auto_bound" | "gui" | "none"
    val reason: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("eventId", eventId)
        .put("timestampMs", timestampMs)
        .put("vaultId", vaultId)
        .put("label", label)
        .put("action", action)
        .put("caller", caller)
        .put("targetOriginOrPkg", targetOriginOrPkg)
        .put("fieldsUsed", JSONArray(fieldsUsed))
        .put("outcome", outcome)
        .put("approvalMethod", approvalMethod)
        .apply { if (!reason.isNullOrEmpty()) put("reason", reason) }

    companion object {
        fun fromJson(obj: JSONObject): VaultAuditEntry = VaultAuditEntry(
            eventId = obj.getString("eventId"),
            timestampMs = obj.getLong("timestampMs"),
            vaultId = obj.optString("vaultId", ""),
            label = obj.optString("label", ""),
            action = obj.optString("action", ""),
            caller = obj.optString("caller", ""),
            targetOriginOrPkg = obj.optString("targetOriginOrPkg", ""),
            fieldsUsed = stringList(obj.optJSONArray("fieldsUsed")),
            outcome = obj.optString("outcome", ""),
            approvalMethod = obj.optString("approvalMethod", "none"),
            reason = obj.optString("reason", "").takeIf { it.isNotEmpty() },
        )
    }
}

internal fun stringList(arr: JSONArray?): List<String> {
    if (arr == null) return emptyList()
    val out = ArrayList<String>(arr.length())
    for (i in 0 until arr.length()) {
        val v = arr.optString(i, "").trim()
        if (v.isNotEmpty()) out.add(v)
    }
    return out
}

internal fun normalizeOrigin(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
    val uri = try { URI(withScheme) } catch (_: Exception) { return null }
    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
    if (scheme != "https" && scheme != "http") return null
    val host = uri.host?.lowercase(Locale.ROOT) ?: return null
    if (uri.rawUserInfo != null || uri.port == 0 || uri.port !in -1..65535) return null
    val defaultPort = if (scheme == "https") 443 else 80
    val port = if (uri.port == -1 || uri.port == defaultPort) "" else ":${uri.port}"
    return "$scheme://$host$port"
}

internal fun isHttpsOrigin(origin: String): Boolean = normalizeOrigin(origin)?.startsWith("https://") == true

/** `http://localhost` or `http://127.0.0.1` on any port: served by whichever app listens there. */
internal fun isHttpLoopbackOrigin(origin: String): Boolean {
    val norm = normalizeOrigin(origin) ?: return false
    if (!norm.startsWith("http://")) return false
    val host = try { URI(norm).host?.lowercase(Locale.ROOT) } catch (_: Exception) { null } ?: return false
    return host == "127.0.0.1" || host == "localhost"
}

internal fun extractHost(originOrDomain: String?): String? {
    val trimmed = originOrDomain?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    val norm = normalizeOrigin(trimmed) ?: return null
    return try { URI(norm).host?.lowercase(Locale.ROOT) } catch (_: Exception) { null }
}

internal fun originMatches(targetOrigin: String, boundOrigin: String, allowSubdomains: Boolean): Boolean {
    val normTarget = normalizeOrigin(targetOrigin) ?: return false
    val normBound = normalizeOrigin(boundOrigin) ?: return false
    if (normTarget == normBound) return true
    if (!allowSubdomains) return false
    val tUri = try { URI(normTarget) } catch (_: Exception) { return false }
    val bUri = try { URI(normBound) } catch (_: Exception) { return false }
    if (tUri.scheme != bUri.scheme) return false
    val tHost = tUri.host?.lowercase(Locale.ROOT) ?: return false
    val bHost = bUri.host?.lowercase(Locale.ROOT) ?: return false
    val tPort = if (tUri.port == -1) (if (tUri.scheme == "https") 443 else 80) else tUri.port
    val bPort = if (bUri.port == -1) (if (bUri.scheme == "https") 443 else 80) else bUri.port
    return tPort == bPort && (tHost == bHost || tHost.endsWith(".$bHost"))
}

internal fun detectCardBrand(digits: String): String = when {
    digits.startsWith("4") -> "visa"
    digits.startsWith("34") || digits.startsWith("37") -> "amex"
    digits.startsWith("51") || digits.startsWith("52") || digits.startsWith("53") ||
        digits.startsWith("54") || digits.startsWith("55") ||
        (digits.length >= 4 && (digits.substring(0, 4).toIntOrNull() ?: 0) in 2221..2720) -> "mastercard"
    digits.startsWith("6011") || digits.startsWith("65") -> "discover"
    digits.startsWith("62") -> "unionpay"
    digits.startsWith("35") -> "jcb"
    else -> "card"
}

internal fun isValidLuhn(raw: String): Boolean {
    val digits = raw.filter { it.isDigit() }
    if (digits.length !in 12..19) return false
    var sum = 0
    var alt = false
    for (i in digits.length - 1 downTo 0) {
        var n = digits[i] - '0'
        if (alt) {
            n *= 2
            if (n > 9) n -= 9
        }
        sum += n
        alt = !alt
    }
    return sum % 10 == 0
}

internal fun formatCardNumberGrouped(raw: String): String {
    val digits = raw.filter { it.isDigit() }.take(19)
    return if (digits.startsWith("34") || digits.startsWith("37")) {
        // Amex 4-6-5
        buildString {
            digits.forEachIndexed { idx, c ->
                if (idx == 4 || idx == 10) append(' ')
                append(c)
            }
        }
    } else {
        digits.chunked(4).joinToString(" ")
    }
}

internal data class PasswordStrength(val score: Int, val label: String) // score 0..4

private val COMMON_WEAK_TOKENS = listOf("password", "123456", "qwerty", "letmein", "admin", "welcome", "abc123", "passw0rd", "iloveyou")

internal fun evaluatePasswordStrength(pw: String): PasswordStrength {
    if (pw.isEmpty()) return PasswordStrength(0, "Empty")
    val lower = pw.lowercase(Locale.ROOT)
    if (COMMON_WEAK_TOKENS.any { lower.contains(it) }) {
        return PasswordStrength(1, "Weak")
    }
    var pool = 0
    var classes = 0
    if (pw.any { it.isLowerCase() }) { pool += 26; classes++ }
    if (pw.any { it.isUpperCase() }) { pool += 26; classes++ }
    if (pw.any { it.isDigit() }) { pool += 10; classes++ }
    if (pw.any { !it.isLetterOrDigit() }) { pool += 32; classes++ }
    val entropy = if (pool > 0) pw.length * (kotlin.math.ln(pool.toDouble()) / kotlin.math.ln(2.0)) else 0.0
    val score = when {
        pw.length < 8 || entropy < 40 -> 1
        pw.length < 11 || classes < 2 || entropy < 60 -> 2
        entropy < 82 -> 3
        else -> 4
    }
    val label = when (score) {
        1 -> "Weak"
        2 -> "Fair"
        3 -> "Strong"
        else -> "Vault-Grade"
    }
    return PasswordStrength(score, label)
}

internal data class ParsedOtpAuth(
    val issuer: String,
    val account: String,
    val secret: String,
    val digits: Int = 6,
    val periodSec: Int = 30,
)

internal fun parseOtpAuthUri(raw: String): ParsedOtpAuth? {
    val trimmed = raw.trim()
    if (!trimmed.startsWith("otpauth://totp/", ignoreCase = true)) return null
    val uri = try { URI(trimmed) } catch (_: Exception) { return null }
    val rawLabel = uri.path?.removePrefix("/").orEmpty()
    val decodedLabel = try { java.net.URLDecoder.decode(rawLabel, "UTF-8") } catch (_: Exception) { rawLabel }
    val queryMap = HashMap<String, String>()
    uri.rawQuery?.split("&")?.forEach { pair ->
        val idx = pair.indexOf('=')
        if (idx > 0) {
            val k = pair.substring(0, idx).lowercase(Locale.ROOT)
            val v = try { java.net.URLDecoder.decode(pair.substring(idx + 1), "UTF-8") } catch (_: Exception) { pair.substring(idx + 1) }
            queryMap[k] = v
        }
    }
    val secret = queryMap["secret"]?.trim().orEmpty()
    if (secret.isEmpty()) return null
    val colonIdx = decodedLabel.indexOf(':')
    val labelIssuer = if (colonIdx > 0) decodedLabel.substring(0, colonIdx).trim() else ""
    val account = if (colonIdx > 0) decodedLabel.substring(colonIdx + 1).trim() else decodedLabel.trim()
    val issuer = queryMap["issuer"]?.trim()?.takeIf { it.isNotEmpty() } ?: labelIssuer
    val digits = queryMap["digits"]?.toIntOrNull()?.takeIf { it == 6 || it == 8 } ?: 6
    val period = queryMap["period"]?.toIntOrNull()?.coerceIn(15, 120) ?: 30
    return ParsedOtpAuth(issuer = issuer, account = account, secret = secret, digits = digits, periodSec = period)
}

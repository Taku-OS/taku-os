// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager

// Families follow the platform's profile keys: PSK/SAE, EAP/WPA3-Enterprise and Open/OWE are each
// one saved network, so a network of another family with the same name is a different profile.
internal enum class WifiFamily { OPEN, WEP, PSK, EAP, SUITE_B, OTHER }

internal enum class WifiSecurity(val family: WifiFamily) {
    OPEN(WifiFamily.OPEN), OWE(WifiFamily.OPEN), WEP(WifiFamily.WEP), PSK(WifiFamily.PSK), SAE(WifiFamily.PSK),
    EAP(WifiFamily.EAP), EAP_WPA3(WifiFamily.EAP), EAP_SUITE_B(WifiFamily.SUITE_B), UNSUPPORTED(WifiFamily.OTHER);

    /** A network with a single passphrase or key, entered in the protected dialog. */
    val personal get() = this == WEP || this == PSK || this == SAE
    /** No credential at all. */
    val open get() = family == WifiFamily.OPEN
}

internal data class AccessPoint(val ssid: String, val security: WifiSecurity, val hidden: Boolean = false)

/** What the radio and the Wi-Fi service accept. WEP needs both support and the platform's WEP switch. */
internal data class WifiSupport(
    val sae: Boolean,
    val owe: Boolean,
    val wep: Boolean,
    val wepAllowed: Boolean,
    val tofu: Boolean,
)

// COMPLETED only means the supplicant handshake has finished. DHCP may still fail.
// Captive portals are connected networks even before Internet validation.
internal fun connectedWifiSsid(raw: String?, handshakeComplete: Boolean, hasNetwork: Boolean): String? {
    if (!handshakeComplete || !hasNetwork || raw == null || raw == WifiManager.UNKNOWN_SSID) return null
    return raw.removeSurrounding("\"").takeIf { it.isNotEmpty() }
}

// The row, title and CTA share the same IP-ready Wi-Fi link. Only a validated
// default network can promise access to online setup (including over cellular).
internal enum class NetworkAccess { DISCONNECTED, WIFI_ONLY, INTERNET }

internal fun networkAccess(validated: Boolean, connectedSsid: String?): NetworkAccess = when {
    validated -> NetworkAccess.INTERNET
    connectedSsid != null -> NetworkAccess.WIFI_ONLY
    else -> NetworkAccess.DISCONNECTED
}

// The wizard saves a network it joins, but removes one it created if the join is cancelled or
// fails. A failed Binder call can still have run, so read again before retrying, never remove a
// profile another app created or saved, and do nothing if the service can't answer.
// [owned]: true = present and created by us, false = absent or someone else's, null = unknown.
internal fun removeOwnNetwork(id: Int, owned: (Int) -> Boolean?, remove: (Int) -> Boolean) {
    if (id < 0) return
    repeat(2) {
        when (runCatching { owned(id) }.getOrNull()) {
            false -> return
            true -> if (runCatching { remove(id) }.getOrDefault(false)) return
            null -> Unit
        }
    }
}

internal enum class JoinFailure { WRONG_PASSWORD, AUTHENTICATION, NO_RESPONSE, REJECTED }

/**
 * WifiConfigManager marks a network that was rejected during authentication in its selection
 * status. A network that never connected and is disabled for a wrong password, or has counted
 * one, failed because of the password; other authentication failures still end the attempt.
 * Enabling a saved profile clears its counters, and the platform reports a wrong password on a
 * profile that connected before as an authentication failure, so for [saved] profiles both count.
 */
internal fun authenticationFailure(
    disableReason: Int?,
    wrongPasswordCount: Int,
    authFailureCount: Int,
    wrongPassword: Int?,
    authFailure: Int?,
    everConnected: Boolean,
    saved: Boolean = false,
): JoinFailure? = when {
    everConnected && !saved -> null
    wrongPassword != null && (disableReason == wrongPassword || wrongPasswordCount > 0) -> JoinFailure.WRONG_PASSWORD
    authFailure != null && (disableReason == authFailure || authFailureCount > 0) -> JoinFailure.AUTHENTICATION
    else -> null
}

/** One advertised security type of a radio, grouped the way the platform keys saved profiles. */
internal fun scanFamily(type: Int): WifiFamily = when (type) {
    WifiInfo.SECURITY_TYPE_OPEN, WifiInfo.SECURITY_TYPE_OWE -> WifiFamily.OPEN
    WifiInfo.SECURITY_TYPE_WEP -> WifiFamily.WEP
    WifiInfo.SECURITY_TYPE_PSK, WifiInfo.SECURITY_TYPE_SAE -> WifiFamily.PSK
    WifiInfo.SECURITY_TYPE_EAP, WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE -> WifiFamily.EAP
    WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE_192_BIT -> WifiFamily.SUITE_B
    else -> WifiFamily.OTHER
}

/**
 * The security to join with, for the types of one family merged across radios. An open radio
 * stays Open: the platform upgrades a transition network to OWE itself. Never guess a weaker type.
 */
internal fun wifiSecurity(types: Set<Int>, sae: Boolean, owe: Boolean): WifiSecurity {
    val family = types.map(::scanFamily).distinct().singleOrNull() ?: return WifiSecurity.UNSUPPORTED
    return when (family) {
        WifiFamily.OPEN -> when {
            WifiInfo.SECURITY_TYPE_OPEN in types -> WifiSecurity.OPEN
            owe -> WifiSecurity.OWE
            else -> WifiSecurity.UNSUPPORTED
        }
        WifiFamily.WEP -> WifiSecurity.WEP
        WifiFamily.PSK -> when {
            sae && WifiInfo.SECURITY_TYPE_SAE in types -> WifiSecurity.SAE
            WifiInfo.SECURITY_TYPE_PSK in types -> WifiSecurity.PSK
            else -> WifiSecurity.UNSUPPORTED
        }
        WifiFamily.EAP -> if (WifiInfo.SECURITY_TYPE_EAP in types) WifiSecurity.EAP else WifiSecurity.EAP_WPA3
        WifiFamily.SUITE_B -> WifiSecurity.EAP_SUITE_B
        WifiFamily.OTHER -> WifiSecurity.UNSUPPORTED
    }
}

// Request a fresh scan on entry and periodically while the picker is visible. Keep the
// last good results through one missed scan, but don't list old radios indefinitely.
internal const val WIFI_SCAN_INTERVAL_MS = 35_000L

internal fun recentWifiScan(nowMs: Long, timestampUs: Long): Boolean =
    nowMs - timestampUs / 1_000L in 0L..(2 * WIFI_SCAN_INTERVAL_MS)

/** Ask the platform to resume automatic selection once per radio session. A manual join,
 * a link already in progress or a later disconnect must not trigger another request. */
internal class WifiDiscovery {
    private var started = false
    private var nextScan = 0L

    enum class Request { SCAN, SCAN_AND_RECONNECT }

    fun refresh(now: Long, radio: Int, visible: Boolean, joining: Boolean, disconnected: Boolean): Request? {
        if (radio == WifiManager.WIFI_STATE_DISABLED || radio == WifiManager.WIFI_STATE_DISABLING) {
            started = false
            nextScan = 0L
        }
        if (radio != WifiManager.WIFI_STATE_ENABLED) return null
        val reconnect = !started && disconnected && !joining
        if (joining || !disconnected) started = true
        if (!visible || joining || now < nextScan) return null
        started = true
        nextScan = now + WIFI_SCAN_INTERVAL_MS
        return if (reconnect) Request.SCAN_AND_RECONNECT else Request.SCAN
    }
}

/**
 * Nearby networks in the order given (strongest first): one row per name and family, like the
 * platform's Wi-Fi picker, so an open and a secured network with the same name stay apart.
 */
internal fun accessPoints(radios: List<Pair<String, Collection<Int>>>, sae: Boolean, owe: Boolean): List<AccessPoint> {
    val groups = LinkedHashMap<Pair<String, WifiFamily>, MutableSet<Int>>()
    for ((ssid, types) in radios) {
        if (types.isEmpty()) groups.getOrPut(ssid to WifiFamily.OTHER) { mutableSetOf() }
        for (type in types) groups.getOrPut(ssid to scanFamily(type)) { mutableSetOf() } += type
    }
    return groups.map { (key, types) -> AccessPoint(key.first, wifiSecurity(types, sae, owe)) }
}

/** Why the wizard can't join this network itself. The page explains it; nothing opens Settings. */
internal enum class JoinBlock { WEP_UNSUPPORTED, WEP_OFF, CERTIFICATE, UNSUPPORTED }

internal fun joinBlock(security: WifiSecurity, support: WifiSupport): JoinBlock? = when (security) {
    WifiSecurity.WEP -> when {
        !support.wep -> JoinBlock.WEP_UNSUPPORTED
        !support.wepAllowed -> JoinBlock.WEP_OFF
        else -> null
    }
    WifiSecurity.SAE -> if (support.sae) null else JoinBlock.UNSUPPORTED
    WifiSecurity.OWE -> if (support.owe) null else JoinBlock.UNSUPPORTED
    // WPA3-Enterprise 192-bit requires EAP-TLS with a client certificate, which setup can't install.
    WifiSecurity.EAP_SUITE_B -> JoinBlock.CERTIFICATE
    WifiSecurity.UNSUPPORTED -> JoinBlock.UNSUPPORTED
    else -> null
}

/** A saved profile as listed by the Wi-Fi service. [family] is OTHER if its key management is unknown. */
internal data class SavedProfile(val id: Int, val ssid: String?, val family: WifiFamily)

// WifiConfiguration.KeyMgmt values. Unknown sets stay OTHER, which matches any family below.
internal fun savedFamily(keyMgmt: Set<Int>, wepKey: Boolean): WifiFamily = when {
    10 in keyMgmt -> WifiFamily.SUITE_B // SUITE_B_192
    keyMgmt.any { it == 2 || it == 3 || it == 7 || it == 12 } -> WifiFamily.EAP // WPA_EAP, IEEE8021X, FT_EAP, WPA_EAP_SHA256
    keyMgmt.any { it == 1 || it == 4 || it == 6 || it == 8 || it == 11 } -> WifiFamily.PSK // WPA_PSK, WPA2_PSK, FT_PSK, SAE, WPA_PSK_SHA256
    9 in keyMgmt -> WifiFamily.OPEN // OWE
    0 in keyMgmt -> if (wepKey) WifiFamily.WEP else WifiFamily.OPEN // NONE
    else -> WifiFamily.OTHER
}

/**
 * The saved profile a tap on [ap] would reach. The platform would update a profile of the same
 * family instead of adding one, so a match is connected to, never overwritten. A profile of
 * unknown type also counts: adding next to it could silently replace it.
 */
internal fun savedProfileFor(ap: AccessPoint, saved: List<SavedProfile>): SavedProfile? = saved.firstOrNull {
    it.id >= 0 && it.ssid == ap.ssid && (it.family == ap.security.family || it.family == WifiFamily.OTHER)
}

private fun CharSequence.utf8Bytes(limit: Int): Int? {
    var bytes = 0
    var pos = 0
    while (pos < length) {
        val code = Character.codePointAt(this, pos)
        bytes += when {
            Character.isISOControl(code) || code in 0xd800..0xdfff -> return null
            code < 0x80 -> 1
            code < 0x800 -> 2
            code < 0x10000 -> 3
            else -> 4
        }
        if (bytes > limit) return null
        pos += Character.charCount(code)
    }
    return bytes
}

private fun CharSequence.isHex() = all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

/** A network name typed for "Add network": 1 to 32 UTF-8 bytes without control characters. */
internal fun validSsid(input: CharSequence): Boolean = input.isNotEmpty() && (input.utf8Bytes(32) ?: 0) > 0

// Work directly on the editable. Don't trim spaces or create intermediate password strings.
internal fun validWifiPassword(security: WifiSecurity, input: CharSequence): Boolean = when (security) {
    WifiSecurity.PSK -> if (input.length == 64) input.isHex() else input.length in 8..63 && input.utf8Bytes(63) != null
    WifiSecurity.SAE -> input.length in 1..63 && input.utf8Bytes(63) != null
    // WEP-40, WEP-104 and 128-bit keys as ASCII, or as hex like the Settings dialog (also WEP-232).
    WifiSecurity.WEP -> if (input.length in WEP_HEX && input.isHex()) true
        else input.length in WEP_ASCII && input.all { it in ' '..'~' }
    else -> false
}

private val WEP_HEX = setOf(10, 26, 32, 58)
private val WEP_ASCII = setOf(5, 13, 16, 29)

/** The supplicant value for a valid key: raw hex, otherwise quoted. */
internal fun wifiKeyValue(security: WifiSecurity, input: CharSequence): String = when {
    security == WifiSecurity.PSK && input.length == 64 -> input.toString()
    security == WifiSecurity.WEP && input.length in WEP_HEX && input.isHex() -> input.toString()
    else -> "\"$input\""
}

// --- Enterprise (EAP) --------------------------------------------------------------------------
// The options match the pinned Settings Wi-Fi dialog (WifiConfigController2). Server validation is
// mandatory there: "Use system certificates" needs a domain, and "Trust on first use" appears only
// where the device supports it. Settings has no "Don't validate" option, so neither does setup.

internal enum class EapMethod { PEAP, TTLS, TLS, SIM }
internal enum class Phase2 { MSCHAPV2, GTC, PAP, MSCHAP }
internal enum class CaChoice { SYSTEM, TRUST_ON_FIRST_USE }

internal fun phase2Options(method: EapMethod): List<Phase2> = when (method) {
    EapMethod.PEAP -> listOf(Phase2.MSCHAPV2, Phase2.GTC)
    EapMethod.TTLS -> listOf(Phase2.PAP, Phase2.MSCHAP, Phase2.MSCHAPV2, Phase2.GTC)
    else -> emptyList()
}

internal fun caOptions(tofu: Boolean): List<CaChoice> =
    if (tofu) listOf(CaChoice.SYSTEM, CaChoice.TRUST_ON_FIRST_USE) else listOf(CaChoice.SYSTEM)

/** Domain suffix match: one or more names separated by semicolons, as wpa_supplicant accepts. */
internal fun validDomain(input: CharSequence): Boolean {
    if (input.isEmpty() || input.length > 253 || input.first() == ';' || input.last() == ';') return false
    return input.split(';').all { name ->
        name.isNotEmpty() && name.first() != '.' && name.last() != '.' && !name.contains("..") &&
            name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '.' }
    }
}

internal enum class EapProblem { CERTIFICATE, SIM, PHASE2, CA, DOMAIN, IDENTITY, PASSWORD }

/**
 * The first reason the enterprise form can't be joined, or null. Fails closed: no method joins
 * without a CA choice, and "Use system certificates" without a domain is rejected.
 */
internal fun eapProblem(
    method: EapMethod,
    phase2: Phase2?,
    ca: CaChoice?,
    tofuSupported: Boolean,
    domain: CharSequence,
    identity: CharSequence,
    password: CharSequence,
): EapProblem? = when {
    method == EapMethod.TLS -> EapProblem.CERTIFICATE
    method == EapMethod.SIM -> EapProblem.SIM
    phase2 == null || phase2 !in phase2Options(method) -> EapProblem.PHASE2
    ca == null || ca !in caOptions(tofuSupported) -> EapProblem.CA
    ca == CaChoice.SYSTEM && !validDomain(domain) -> EapProblem.DOMAIN
    identity.isEmpty() || identity.utf8Bytes(253) == null -> EapProblem.IDENTITY
    !validEapPassword(password) -> EapProblem.PASSWORD
    else -> null
}

/** An EAP password is free text, but never empty and never a line break the supplicant would split on. */
internal fun validEapPassword(input: CharSequence): Boolean =
    input.isNotEmpty() && input.length <= 1024 && input.none { it == '\n' || it == '\r' || it == '\u0000' }

// The main thread owns the current attempt. The Binder worker may return an ID after Cancel,
// in which case only the cleanup task sees it. A retry always has a fresh identity.
internal class WifiJoinState {
    /** [saved]: joins a profile that already existed. Cancel or failure never removes it. */
    class Attempt(val ap: AccessPoint, val saved: Boolean) {
        @Volatile var cancelled = false
        @Volatile var networkId = -1
    }

    var current: Attempt? = null
        private set

    fun begin(ap: AccessPoint, saved: Boolean = false): Attempt {
        check(current == null)
        return Attempt(ap, saved).also { current = it }
    }

    fun cancel(): Attempt? {
        val request = current ?: return null
        current = null
        request.cancelled = true
        return request
    }

    fun cancelWhenRadioOff(wifiState: Int): Attempt? =
        if (wifiState == WifiManager.WIFI_STATE_DISABLING || wifiState == WifiManager.WIFI_STATE_DISABLED) cancel() else null

    fun connected(id: Int?, ssid: String?): Boolean {
        val request = current ?: return false
        if (id == null || id < 0 || id != request.networkId || ssid != request.ap.ssid) return false
        current = null
        return true
    }
}

// O06 is an edge in a visible page's connection state, independent of validation or scan updates.
internal fun fadeWifiMark(previous: String?, current: String?, motionEnabled: Boolean) =
    motionEnabled && current != null && current != previous

internal const val WIFI_MARK_MS = 570L

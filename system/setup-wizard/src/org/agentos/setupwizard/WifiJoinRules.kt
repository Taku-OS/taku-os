// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager

internal enum class WifiSecurity { OPEN, PSK, SAE, SETTINGS }
internal data class AccessPoint(val ssid: String, val security: WifiSecurity)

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
 */
internal fun authenticationFailure(
    disableReason: Int?,
    wrongPasswordCount: Int,
    authFailureCount: Int,
    wrongPassword: Int?,
    authFailure: Int?,
    everConnected: Boolean,
): JoinFailure? = when {
    everConnected -> null
    wrongPassword != null && (disableReason == wrongPassword || wrongPasswordCount > 0) -> JoinFailure.WRONG_PASSWORD
    authFailure != null && (disableReason == authFailure || authFailureCount > 0) -> JoinFailure.AUTHENTICATION
    else -> null
}

// Merge all radios with this SSID. Never treat a mixed or unknown advertisement as open.
internal fun wifiSecurity(types: Set<Int>, supportsSae: Boolean): WifiSecurity = when {
    types == setOf(WifiInfo.SECURITY_TYPE_OPEN) -> WifiSecurity.OPEN
    types.any { it != WifiInfo.SECURITY_TYPE_PSK && it != WifiInfo.SECURITY_TYPE_SAE } -> WifiSecurity.SETTINGS
    supportsSae && WifiInfo.SECURITY_TYPE_SAE in types -> WifiSecurity.SAE
    WifiInfo.SECURITY_TYPE_PSK in types -> WifiSecurity.PSK
    else -> WifiSecurity.SETTINGS
}

// Work directly on the editable. Don't trim spaces or create intermediate password strings.
internal fun validWifiPassword(security: WifiSecurity, input: CharSequence): Boolean {
    if (security == WifiSecurity.PSK && input.length == 64) {
        return input.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    }
    if (security != WifiSecurity.PSK && security != WifiSecurity.SAE) return false
    val minimum = if (security == WifiSecurity.SAE) 1 else 8
    if (input.length !in minimum..63) return false
    var bytes = 0
    var pos = 0
    while (pos < input.length) {
        val code = Character.codePointAt(input, pos)
        bytes += when {
            Character.isISOControl(code) || code in 0xd800..0xdfff -> return false
            code < 0x80 -> 1
            code < 0x800 -> 2
            code < 0x10000 -> 3
            else -> 4
        }
        if (bytes > 63) return false
        pos += Character.charCount(code)
    }
    return true
}

// The main thread owns the current attempt. The Binder worker may return an ID after Cancel,
// in which case only the cleanup task sees it. A retry always has a fresh identity.
internal class WifiJoinState {
    class Attempt(val ap: AccessPoint) {
        @Volatile var cancelled = false
        @Volatile var networkId = -1
    }

    var current: Attempt? = null
        private set

    fun begin(ap: AccessPoint): Attempt {
        check(current == null)
        return Attempt(ap).also { current = it }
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

// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager

internal fun testWifiJoinRules() {
    val wifi = connectedWifiSsid("Studio", handshakeComplete = true, hasNetwork = true)
    check(networkAccess(false, wifi) == NetworkAccess.WIFI_ONLY)
    check(networkAccess(true, wifi) == NetworkAccess.INTERNET)
    check(networkAccess(true, null) == NetworkAccess.INTERNET)
    check(networkAccess(false, connectedWifiSsid("Studio", true, false)) == NetworkAccess.DISCONNECTED)
    check(networkAccess(false, connectedWifiSsid("Studio", false, true)) == NetworkAccess.DISCONNECTED)
    check(networkAccess(false, null) == NetworkAccess.DISCONNECTED)
    testAuthenticationFailure()
    testWifiCancellation()
    testRadioLossDuringJoin()
    val psk = WifiInfo.SECURITY_TYPE_PSK
    val sae = WifiInfo.SECURITY_TYPE_SAE
    val open = WifiInfo.SECURITY_TYPE_OPEN
    check(wifiSecurity(setOf(open), true) == WifiSecurity.OPEN)
    check(wifiSecurity(setOf(psk), true) == WifiSecurity.PSK)
    check(wifiSecurity(setOf(psk, sae), true) == WifiSecurity.SAE)
    check(wifiSecurity(setOf(psk, sae), false) == WifiSecurity.PSK)
    check(wifiSecurity(setOf(sae), false) == WifiSecurity.SETTINGS)
    check(wifiSecurity(setOf(sae), true) == WifiSecurity.SAE)
    for (types in listOf(emptySet(), setOf(open, psk), setOf(WifiInfo.SECURITY_TYPE_EAP),
        setOf(psk, WifiInfo.SECURITY_TYPE_EAP), setOf(WifiInfo.SECURITY_TYPE_WEP),
        setOf(WifiInfo.SECURITY_TYPE_OWE, open), setOf(-100))) {
        check(wifiSecurity(types, true) == WifiSecurity.SETTINGS)
    }

    check(!validWifiPassword(WifiSecurity.PSK, "x".repeat(7)))
    check(validWifiPassword(WifiSecurity.PSK, " " + "x".repeat(6) + " "))
    check(validWifiPassword(WifiSecurity.PSK, "x".repeat(63)))
    check(validWifiPassword(WifiSecurity.PSK, "fA".repeat(32)))
    check(!validWifiPassword(WifiSecurity.PSK, "g".repeat(64)))
    check(!validWifiPassword(WifiSecurity.SAE, "fA".repeat(32)))
    check(!validWifiPassword(WifiSecurity.SAE, ""))
    check(validWifiPassword(WifiSecurity.SAE, "x"))
    check(validWifiPassword(WifiSecurity.SAE, "云".repeat(21)))
    check(!validWifiPassword(WifiSecurity.SAE, "云".repeat(22)))
    check(!validWifiPassword(WifiSecurity.SAE, "x\n"))
    check(!validWifiPassword(WifiSecurity.PSK, "\ud800".repeat(8)))

    val join = WifiJoinState()
    val ap = AccessPoint("a", WifiSecurity.PSK)
    val cancelled = join.begin(ap)
    check(!join.connected(-1, "a"))
    check(!join.connected(null, null))
    check(join.cancel() === cancelled && cancelled.cancelled)
    check(join.cancel() == null)
    val retry = join.begin(ap)
    // An earlier request returns from Binder after cancellation and a new attempt has started.
    cancelled.networkId = 12
    check(!join.connected(12, "a") && join.current === retry)
    retry.networkId = 14
    check(!join.connected(14, "b"))
    check(!join.connected(12, "a"))
    check(!join.connected(14, connectedWifiSsid("\"a\"", true, false))) // DHCP still pending
    check(!join.connected(14, connectedWifiSsid("\"a\"", false, true)))
    check(!join.connected(14, connectedWifiSsid(WifiManager.UNKNOWN_SSID, true, true)))
    check(join.current === retry)
    check(join.connected(14, connectedWifiSsid("\"a\"", true, true)) && !retry.cancelled)
    check(!join.connected(14, "a"))
    check(join.cancel() == null)
    check(!fadeWifiMark("a", "a", true))
    check(fadeWifiMark("a", "b", true))
    check(!fadeWifiMark("a", null, true))
    check(fadeWifiMark(null, "a", true))
    check(!fadeWifiMark(null, "a", false))
    check(WIFI_MARK_MS == 570L)
}

private fun testAuthenticationFailure() {
    val wrong = 13
    val auth = 3
    check(authenticationFailure(null, 0, 0, wrong, auth, false) == null)
    check(authenticationFailure(wrong, 0, 0, wrong, auth, false) == JoinFailure.WRONG_PASSWORD)
    check(authenticationFailure(0, 1, 0, wrong, auth, false) == JoinFailure.WRONG_PASSWORD)
    check(authenticationFailure(auth, 0, 0, wrong, auth, false) == JoinFailure.AUTHENTICATION)
    check(authenticationFailure(0, 0, 2, wrong, auth, false) == JoinFailure.AUTHENTICATION)
    check(authenticationFailure(wrong, 1, 0, wrong, auth, true) == null) // worked before
    // Unknown constants (a changed platform) fall back to the timeout, never a false error.
    check(authenticationFailure(wrong, 1, 1, null, null, false) == null)
}

private fun testWifiCancellation() {
    val removals = mutableListOf<Int>()
    val remove: (Int) -> Boolean = { removals.add(it) }
    removeOwnNetwork(-1, { error("No assigned ID") }, remove)
    removeOwnNetwork(2, { false }, remove) // gone, or saved by another app
    removeOwnNetwork(3, { null }, remove)
    removeOwnNetwork(4, { throw SecurityException() }, remove)
    check(removals.isEmpty())
    removeOwnNetwork(5, { true }, remove)
    check(removals == listOf(5))
    var reads = 0
    removeOwnNetwork(6, { ++reads == 1 }) { removals.add(it); false }
    check(reads == 2 && removals == listOf(5, 6)) // gone before retry
    removeOwnNetwork(7, { true }) { removals.add(it); false }
    check(removals == listOf(5, 6, 7, 7)) // bounded retry
    removeOwnNetwork(8, { true }) {
        removals.add(it)
        if (removals.count { id -> id == 8 } == 1) throw IllegalStateException()
        true
    }
    check(removals == listOf(5, 6, 7, 7, 8, 8))
}

private fun testRadioLossDuringJoin() {
    val join = WifiJoinState()
    val ap = AccessPoint("Studio", WifiSecurity.OPEN)
    for (radio in listOf(WifiManager.WIFI_STATE_DISABLING, WifiManager.WIFI_STATE_DISABLED)) {
        val attempt = join.begin(ap)
        check(join.cancelWhenRadioOff(WifiManager.WIFI_STATE_ENABLED) == null)
        check(join.current === attempt)
        check(join.cancelWhenRadioOff(radio) === attempt)
        check(attempt.cancelled && join.current == null)
        check(join.cancelWhenRadioOff(WifiManager.WIFI_STATE_DISABLED) == null)
        // Binder may return the new profile after the radio callback. The cancelled
        // attempt still carries its ID for serialized cleanup without completing a retry.
        attempt.networkId = 12
        val retry = join.begin(ap)
        check(!join.connected(attempt.networkId, ap.ssid) && join.current === retry)
        retry.networkId = 13
        check(join.connected(retry.networkId, ap.ssid) && !retry.cancelled)
    }
}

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
    testWifiDiscovery()
    testAuthenticationFailure()
    testWifiCancellation()
    testRadioLossDuringJoin()
    testSecurityMapping()
    testSavedProfiles()
    testEnterpriseRules()
    testCaptivePortalRules()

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
    check(validWifiPassword(WifiSecurity.WEP, "abcde") && validWifiPassword(WifiSecurity.WEP, "0123456789"))
    check(validWifiPassword(WifiSecurity.WEP, "a".repeat(13)) && validWifiPassword(WifiSecurity.WEP, "Ab".repeat(13)))
    check(!validWifiPassword(WifiSecurity.WEP, "abcdef") && !validWifiPassword(WifiSecurity.WEP, "云云云云云"))
    check(!validWifiPassword(WifiSecurity.WEP, "g".repeat(10)) && validWifiPassword(WifiSecurity.WEP, "g".repeat(13)))
    for (other in listOf(WifiSecurity.OPEN, WifiSecurity.OWE, WifiSecurity.EAP, WifiSecurity.UNSUPPORTED)) {
        check(!validWifiPassword(other, "password"))
    }
    check(wifiKeyValue(WifiSecurity.PSK, "fA".repeat(32)) == "fA".repeat(32))
    check(wifiKeyValue(WifiSecurity.PSK, "secret12") == "\"secret12\"")
    check(wifiKeyValue(WifiSecurity.WEP, "0123456789") == "0123456789")
    check(wifiKeyValue(WifiSecurity.WEP, "abcde") == "\"abcde\"")
    check(wifiKeyValue(WifiSecurity.SAE, "fA".repeat(30)) == "\"${"fA".repeat(30)}\"")
    check(validSsid("Studio") && validSsid("云".repeat(10)) && validSsid("x".repeat(32)))
    check(!validSsid("") && !validSsid("x".repeat(33)) && !validSsid("云".repeat(11)) && !validSsid("a\nb"))

    val join = WifiJoinState()
    val ap = AccessPoint("a", WifiSecurity.PSK)
    check(join.begin(ap, saved = true).saved)
    check(join.cancel()!!.saved)
    val cancelled = join.begin(ap)
    check(!cancelled.saved)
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
    // A saved profile that connected before: enabling it cleared its counters, so a new count is this attempt.
    check(authenticationFailure(0, 0, 1, wrong, auth, true, saved = true) == JoinFailure.AUTHENTICATION)
    check(authenticationFailure(wrong, 1, 0, wrong, auth, true, saved = true) == JoinFailure.WRONG_PASSWORD)
    check(authenticationFailure(0, 0, 0, wrong, auth, true, saved = true) == null)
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

private fun testSecurityMapping() {
    val open = WifiInfo.SECURITY_TYPE_OPEN
    val owe = WifiInfo.SECURITY_TYPE_OWE
    val wep = WifiInfo.SECURITY_TYPE_WEP
    val psk = WifiInfo.SECURITY_TYPE_PSK
    val sae = WifiInfo.SECURITY_TYPE_SAE
    val eap = WifiInfo.SECURITY_TYPE_EAP
    val eap3 = WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE
    val suiteB = WifiInfo.SECURITY_TYPE_EAP_WPA3_ENTERPRISE_192_BIT
    fun sec(vararg types: Int, sae: Boolean = true, owe: Boolean = true) = wifiSecurity(types.toSet(), sae, owe)
    check(sec(open) == WifiSecurity.OPEN)
    check(sec(open, owe) == WifiSecurity.OPEN) // transition: the platform upgrades an open profile
    check(sec(owe) == WifiSecurity.OWE)
    check(sec(owe, owe = false) == WifiSecurity.UNSUPPORTED)
    check(sec(wep) == WifiSecurity.WEP)
    check(sec(psk) == WifiSecurity.PSK)
    check(sec(psk, sae) == WifiSecurity.SAE)
    check(sec(psk, sae, sae = false) == WifiSecurity.PSK)
    check(sec(sae, sae = false) == WifiSecurity.UNSUPPORTED)
    check(sec(sae) == WifiSecurity.SAE)
    check(sec(eap) == WifiSecurity.EAP && sec(eap, eap3) == WifiSecurity.EAP)
    check(sec(eap3) == WifiSecurity.EAP_WPA3)
    check(sec(suiteB) == WifiSecurity.EAP_SUITE_B)
    // Mixed families, nothing, or unknown types are never guessed down to a weaker one.
    for (types in listOf(intArrayOf(), intArrayOf(open, psk), intArrayOf(psk, eap), intArrayOf(-100),
        intArrayOf(WifiInfo.SECURITY_TYPE_PASSPOINT_R1_R2), intArrayOf(WifiInfo.SECURITY_TYPE_WAPI_PSK))) {
        check(sec(*types) == WifiSecurity.UNSUPPORTED)
    }
    // One row per name and family, strongest radio first, like the platform's picker.
    val rows = accessPoints(listOf("Cafe" to listOf(open), "Home" to listOf(psk, sae), "Cafe" to listOf(psk),
        "Home" to listOf(psk), "Lab" to emptyList(), "Corp" to listOf(eap3), "Corp" to listOf(eap)), sae = true, owe = true)
    check(rows == listOf(AccessPoint("Cafe", WifiSecurity.OPEN), AccessPoint("Home", WifiSecurity.SAE),
        AccessPoint("Cafe", WifiSecurity.PSK), AccessPoint("Lab", WifiSecurity.UNSUPPORTED),
        AccessPoint("Corp", WifiSecurity.EAP)))

    val all = WifiSupport(sae = true, owe = true, wep = true, wepAllowed = true, tofu = true)
    check(joinBlock(WifiSecurity.WEP, all) == null)
    check(joinBlock(WifiSecurity.WEP, all.copy(wepAllowed = false)) == JoinBlock.WEP_OFF)
    check(joinBlock(WifiSecurity.WEP, all.copy(wep = false)) == JoinBlock.WEP_UNSUPPORTED)
    check(joinBlock(WifiSecurity.SAE, all.copy(sae = false)) == JoinBlock.UNSUPPORTED)
    check(joinBlock(WifiSecurity.OWE, all.copy(owe = false)) == JoinBlock.UNSUPPORTED)
    check(joinBlock(WifiSecurity.EAP_SUITE_B, all) == JoinBlock.CERTIFICATE)
    check(joinBlock(WifiSecurity.UNSUPPORTED, all) == JoinBlock.UNSUPPORTED)
    for (ok in listOf(WifiSecurity.OPEN, WifiSecurity.PSK, WifiSecurity.EAP, WifiSecurity.EAP_WPA3)) {
        check(joinBlock(ok, all.copy(sae = false, owe = false, wep = false)) == null)
    }
    check(WifiSecurity.WEP.personal && WifiSecurity.SAE.personal && !WifiSecurity.EAP.personal && !WifiSecurity.OWE.personal)
    check(WifiSecurity.OWE.open && !WifiSecurity.WEP.open)
}

private fun testSavedProfiles() {
    check(savedFamily(setOf(1), false) == WifiFamily.PSK && savedFamily(setOf(8), false) == WifiFamily.PSK)
    check(savedFamily(setOf(2, 3), false) == WifiFamily.EAP && savedFamily(setOf(10), false) == WifiFamily.SUITE_B)
    check(savedFamily(setOf(9), false) == WifiFamily.OPEN && savedFamily(setOf(0), false) == WifiFamily.OPEN)
    check(savedFamily(setOf(0), true) == WifiFamily.WEP)
    check(savedFamily(emptySet(), false) == WifiFamily.OTHER && savedFamily(setOf(13), false) == WifiFamily.OTHER)
    val saved = listOf(SavedProfile(4, "Home", WifiFamily.PSK), SavedProfile(5, "Cafe", WifiFamily.OPEN),
        SavedProfile(6, "Odd", WifiFamily.OTHER), SavedProfile(-1, "Gone", WifiFamily.PSK))
    check(savedProfileFor(AccessPoint("Home", WifiSecurity.SAE), saved)?.id == 4) // PSK and SAE share a profile
    check(savedProfileFor(AccessPoint("Home", WifiSecurity.OPEN), saved) == null) // another family is another profile
    check(savedProfileFor(AccessPoint("Cafe", WifiSecurity.OWE), saved)?.id == 5)
    check(savedProfileFor(AccessPoint("Odd", WifiSecurity.EAP), saved)?.id == 6) // unknown type: never add beside it
    check(savedProfileFor(AccessPoint("Gone", WifiSecurity.PSK), saved) == null)
    check(savedProfileFor(AccessPoint("home", WifiSecurity.PSK), saved) == null)
}

private fun testEnterpriseRules() {
    check(phase2Options(EapMethod.PEAP) == listOf(Phase2.MSCHAPV2, Phase2.GTC))
    check(phase2Options(EapMethod.TTLS) == listOf(Phase2.PAP, Phase2.MSCHAP, Phase2.MSCHAPV2, Phase2.GTC))
    check(phase2Options(EapMethod.TLS).isEmpty() && phase2Options(EapMethod.SIM).isEmpty())
    // Settings offers no "Don't validate"; Trust on first use only where the device supports it.
    check(caOptions(false) == listOf(CaChoice.SYSTEM))
    check(caOptions(true) == listOf(CaChoice.SYSTEM, CaChoice.TRUST_ON_FIRST_USE))
    check(validDomain("example.com") && validDomain("radius.example.com;backup.example.org") && validDomain("corp"))
    check(!validDomain("") && !validDomain("exa mple.com") && !validDomain(".example.com") && !validDomain("a..b"))
    check(!validDomain("example.com;") && !validDomain("ex\nample") && !validDomain("x".repeat(254)))
    fun problem(method: EapMethod = EapMethod.PEAP, phase2: Phase2? = Phase2.MSCHAPV2, ca: CaChoice? = CaChoice.SYSTEM,
                tofu: Boolean = false, domain: String = "example.com", identity: String = "ada", password: String = "pw") =
        eapProblem(method, phase2, ca, tofu, domain, identity, password)
    check(problem() == null)
    check(problem(EapMethod.TTLS, Phase2.PAP) == null)
    check(problem(EapMethod.TTLS, Phase2.GTC) == null)
    check(problem(EapMethod.TLS) == EapProblem.CERTIFICATE)
    check(problem(EapMethod.SIM) == EapProblem.SIM)
    check(problem(phase2 = Phase2.PAP) == EapProblem.PHASE2) // PAP is TTLS only
    check(problem(phase2 = null) == EapProblem.PHASE2)
    check(problem(ca = null) == EapProblem.CA) // fail closed: no server validation, no join
    check(problem(ca = CaChoice.TRUST_ON_FIRST_USE) == EapProblem.CA) // unsupported here
    check(problem(ca = CaChoice.TRUST_ON_FIRST_USE, tofu = true, domain = "") == null)
    check(problem(domain = "") == EapProblem.DOMAIN)
    check(problem(domain = "bad domain") == EapProblem.DOMAIN)
    check(problem(identity = "") == EapProblem.IDENTITY)
    check(problem(password = "") == EapProblem.PASSWORD)
    check(problem(password = "a\nb") == EapProblem.PASSWORD)
    check(validEapPassword(" spaced ") && !validEapPassword(""))
}

private fun testCaptivePortalRules() {
    check(needsSignIn(captive = true, validated = false))
    check(!needsSignIn(captive = true, validated = true) && !needsSignIn(captive = false, validated = false))
    check(portalUrl(null) == DEFAULT_PORTAL_PROBE)
    check(portalUrl("") == DEFAULT_PORTAL_PROBE)
    check(portalUrl("https://probe.example.com/204") == "https://probe.example.com/204")
    check(portalUrl("file:///sdcard/x.html") == DEFAULT_PORTAL_PROBE)
    check(portalUrl("http:/no-host") == DEFAULT_PORTAL_PROBE)
    check(portalUrl("not a url") == DEFAULT_PORTAL_PROBE)
    check(portalPage("http://portal.example/login") && portalPage("HTTPS://portal.example/"))
    for (blocked in listOf(null, "", "intent://x#Intent;end", "tel:123", "sms:1", "file:///data", "content://x",
        "javascript:alert(1)", "about:blank", "market://details?id=x")) {
        check(!portalPage(blocked))
    }
    check(portalBlock(userUnlocked = true, webViewInstalled = true, networkPresent = true) == null)
    check(portalBlock(false, true, true) == PortalBlock.LOCKED)
    check(portalBlock(true, false, true) == PortalBlock.NO_WEBVIEW)
    check(portalBlock(true, true, false) == PortalBlock.NO_NETWORK)
    check(shouldReevaluate(1_000, null))
    check(!shouldReevaluate(1_000 + PORTAL_REEVALUATE_MS - 1, 1_000))
    check(shouldReevaluate(1_000 + PORTAL_REEVALUATE_MS, 1_000))
}

private fun testWifiDiscovery() {
    val enabled = WifiManager.WIFI_STATE_ENABLED
    val scan = WifiDiscovery.Request.SCAN
    val reconnect = WifiDiscovery.Request.SCAN_AND_RECONNECT
    val interval = WIFI_SCAN_INTERVAL_MS
    val picker = WifiDiscovery()
    fun refresh(now: Long, visible: Boolean = true, joining: Boolean = false, disconnected: Boolean = true) =
        picker.refresh(now, enabled, visible, joining, disconnected)

    check(refresh(0, visible = false) == null)
    check(refresh(1) == reconnect)
    check(refresh(2) == null) // scan result broadcasts don't start another scan
    check(refresh(interval + 1, disconnected = false) == scan)
    check(refresh(2 * interval + 1) == scan) // no reconnect after a manual disconnect
    check(refresh(3 * interval + 1, joining = true) == null)
    check(refresh(3 * interval + 2) == scan)
    check(picker.refresh(4 * interval, WifiManager.WIFI_STATE_DISABLED, true, false, true) == null)
    check(refresh(4 * interval + 1) == reconnect)

    val restored = WifiDiscovery()
    check(restored.refresh(1, enabled, true, true, true) == null)
    check(restored.refresh(2, enabled, true, false, true) == scan)
    check(WifiDiscovery().refresh(1, enabled, true, false, false) == scan)
    check(recentWifiScan(3 * interval, interval * 1000))
    check(!recentWifiScan(3 * interval + 1, interval * 1000))
}

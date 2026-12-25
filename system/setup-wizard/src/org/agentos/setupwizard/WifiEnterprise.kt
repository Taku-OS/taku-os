// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiEnterpriseConfig

// Settings' "Use system certificates" (WifiConfigController2.SYSTEM_CA_STORE_PATH at the pinned revision).
private const val SYSTEM_CA_STORE_PATH = "/system/etc/security/cacerts"

// setCaPath is a system API; the development APK builds against the public android.jar.
private val setCaPath = runCatching {
    WifiEnterpriseConfig::class.java.getMethod("setCaPath", String::class.java)
}.getOrNull()

internal class EapSettings(
    val method: EapMethod,
    val phase2: Phase2,
    val ca: CaChoice,
    val domain: String,
    val identity: String,
    val anonymous: String,
)

/**
 * PEAP or TTLS with server validation, as the Settings dialog builds it. Returns false, and the
 * caller doesn't join, if the platform can't take the CA choice: never connect unvalidated.
 */
internal fun WifiConfiguration.applyEap(settings: EapSettings, password: String): Boolean {
    val config = WifiEnterpriseConfig()
    config.eapMethod = when (settings.method) {
        EapMethod.PEAP -> WifiEnterpriseConfig.Eap.PEAP
        EapMethod.TTLS -> WifiEnterpriseConfig.Eap.TTLS
        EapMethod.TLS, EapMethod.SIM -> return false
    }
    config.phase2Method = when (settings.phase2) {
        Phase2.MSCHAPV2 -> WifiEnterpriseConfig.Phase2.MSCHAPV2
        Phase2.GTC -> WifiEnterpriseConfig.Phase2.GTC
        Phase2.PAP -> WifiEnterpriseConfig.Phase2.PAP
        Phase2.MSCHAP -> WifiEnterpriseConfig.Phase2.MSCHAP
    }
    if (settings.phase2 !in phase2Options(settings.method)) return false
    when (settings.ca) {
        CaChoice.SYSTEM -> {
            if (!validDomain(settings.domain)) return false
            val path = setCaPath ?: return false
            if (runCatching { path.invoke(config, SYSTEM_CA_STORE_PATH) }.isFailure) return false
            config.domainSuffixMatch = settings.domain
        }
        CaChoice.TRUST_ON_FIRST_USE -> config.enableTrustOnFirstUse(true)
    }
    config.identity = settings.identity
    config.anonymousIdentity = settings.anonymous
    config.password = password
    enterpriseConfig = config
    return true
}

internal fun WizardUi.securityLabel(security: WifiSecurity): String = text(when (security) {
    WifiSecurity.OPEN -> R.string.network_security_none
    WifiSecurity.OWE -> R.string.network_security_owe
    WifiSecurity.WEP -> R.string.network_security_wep
    WifiSecurity.PSK -> R.string.network_security_wpa2
    WifiSecurity.SAE -> R.string.network_security_wpa3
    WifiSecurity.EAP_WPA3 -> R.string.network_security_wpa3_eap
    else -> R.string.network_security_eap
})

internal fun WizardUi.methodLabel(method: EapMethod): String = text(when (method) {
    EapMethod.PEAP -> R.string.network_eap_peap
    EapMethod.TTLS -> R.string.network_eap_ttls
    EapMethod.TLS -> R.string.network_eap_tls
    EapMethod.SIM -> R.string.network_eap_sim
})

internal fun WizardUi.phase2Label(phase2: Phase2): String = text(when (phase2) {
    Phase2.MSCHAPV2 -> R.string.network_phase2_mschapv2
    Phase2.GTC -> R.string.network_phase2_gtc
    Phase2.PAP -> R.string.network_phase2_pap
    Phase2.MSCHAP -> R.string.network_phase2_mschap
})

internal fun WizardUi.caLabel(ca: CaChoice): String = text(when (ca) {
    CaChoice.SYSTEM -> R.string.network_ca_system
    CaChoice.TRUST_ON_FIRST_USE -> R.string.network_ca_tofu
})

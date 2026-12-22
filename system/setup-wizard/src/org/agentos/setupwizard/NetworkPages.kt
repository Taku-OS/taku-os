// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.SupplicantState
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.telephony.TelephonyManager
import android.telephony.euicc.EuiccManager
import android.view.ViewTreeObserver

// The same local profile assistant action used by Lineage's SimMissingActivity.
private const val ESIM_SETUP = "android.service.euicc.action.PROVISION_EMBEDDED_SUBSCRIPTION"
private const val SIM_CHANGED = "android.intent.action.SIM_STATE_CHANGED"

// These protected broadcasts are hints only. Always query the service for current state.
private fun WizardUi.observe(vararg actions: String, changed: () -> Unit) {
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (active) changed()
        }
    }
    val filter = IntentFilter().apply { actions.forEach(::addAction) }
    context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
    // Changes behind a confirmation dialog must not dismiss it or be lost on cancel.
    val observer = activity.window.decorView.viewTreeObserver
    val focus = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        if (focused && active) changed()
    }
    observer.addOnWindowFocusChangeListener(focus)
    onDispose {
        context.unregisterReceiver(receiver)
        if (observer.isAlive) observer.removeOnWindowFocusChangeListener(focus)
    }
}

private data class AccessPoint(val ssid: String, val open: Boolean)

private data class Connections(
    val online: Boolean,
    val wifiState: Int,
    val connected: String?,
    val nearby: List<AccessPoint>?,
)

private fun ConnectivityManager?.online(): Boolean = this != null &&
    getNetworkCapabilities(activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true

private fun WizardUi.continueFromNetwork(cm: ConnectivityManager?, online: Boolean) {
    action(text(if (online) R.string.setup_continue else R.string.network_offline)) {
        if (cm.online()) next()
        else confirm(text(R.string.network_offline_title), text(R.string.network_offline_hint),
            text(R.string.setup_continue)) { next() }
    }
}

// The platform-signed setup app can read scans without requesting location from the user.
// A denied scan is different from a successful scan that found no access points.
@Suppress("DEPRECATION")
private fun WifiManager.connections(cm: ConnectivityManager): Connections {
    val online = cm.online()
    val state = runCatching { wifiState }.getOrDefault(WifiManager.WIFI_STATE_UNKNOWN)
    if (state != WifiManager.WIFI_STATE_ENABLED) return Connections(online, state, null, null)
    val current = runCatching { connectionInfo }.getOrNull()
        ?.takeIf { it.supplicantState == SupplicantState.COMPLETED }
        ?.ssid?.takeUnless { it == WifiManager.UNKNOWN_SSID }?.removeSurrounding("\"")
    val nearby = runCatching {
        scanResults.sortedByDescending { it.level }.mapNotNull { result ->
            val name = runCatching {
                result.wifiSsid?.bytes?.decodeToString(throwOnInvalidSequence = true)
            }.getOrNull()?.takeIf { it.isNotBlank() && it != current } ?: return@mapNotNull null
            AccessPoint(name, WifiInfo.SECURITY_TYPE_OPEN in result.securityTypes)
        }.distinctBy { it.ssid }
    }.getOrNull()
    return Connections(online, state, current, nearby)
}

// On the Taku Android 17 image NETWORK_PROVIDER_SETUP crashes in showPinnedHeader.
// Use the working platform Wi-Fi screen. It owns credentials, enterprise settings,
// validation and retries. An SSID hint is optional and never includes a password.
private fun WizardUi.openNetworks(ssid: String? = null) {
    val intent = Intent(Settings.ACTION_WIFI_SETTINGS).setPackage("com.android.settings")
    if (ssid != null) intent.putExtra("wifi_start_connect_ssid", ssid)
    if (!launch(intent)) {
        message(text(R.string.network_settings_missing))
        refresh()
    }
}

@Suppress("DEPRECATION") // WifiManager still permits these operations for system applications.
internal fun WizardUi.wifiPage() {
    val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    val cm = context.getSystemService(ConnectivityManager::class.java)
    if (wifi == null || cm == null || !context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI)) {
        header(text(R.string.network_wifi), text(R.string.network_unavailable))
        continueFromNetwork(cm, cm.online())
        return
    }
    val state = wifi.connections(cm)
    val handler = Handler(Looper.getMainLooper())
    val update = Runnable {
        if (active && activity.hasWindowFocus() && state != wifi.connections(cm)) refresh()
    }
    fun changed() {
        handler.removeCallbacks(update)
        handler.postDelayed(update, 150)
    }
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = changed()
        override fun onLost(network: Network) = changed()
    }
    cm.registerDefaultNetworkCallback(callback, handler)
    onDispose {
        cm.unregisterNetworkCallback(callback)
        handler.removeCallbacks(update)
    }
    observe(WifiManager.WIFI_STATE_CHANGED_ACTION, WifiManager.NETWORK_STATE_CHANGED_ACTION,
        WifiManager.SCAN_RESULTS_AVAILABLE_ACTION) { changed() }
    if (state.nearby?.isEmpty() == true) runCatching { wifi.startScan() }

    if (state.online) {
        header(text(R.string.network_online), text(R.string.network_online_hint))
    } else {
        header(text(R.string.network_connect), text(R.string.network_connect_hint))
    }
    val enabled = state.wifiState == WifiManager.WIFI_STATE_ENABLED
    val disabled = state.wifiState == WifiManager.WIFI_STATE_DISABLED
    group {
        toggle(text(R.string.network_wifi), enabled || state.wifiState == WifiManager.WIFI_STATE_ENABLING,
            enabled = enabled || disabled) { checked ->
            if (runCatching { wifi.setWifiEnabled(checked) }.getOrDefault(false)) {
                changed()
            } else {
                message(text(R.string.network_toggle_failed))
                openNetworks()
            }
        }
    }
    gap()
    when {
        disabled -> note(text(R.string.network_wifi_off))
        enabled -> {
            note(text(R.string.network_nearby))
            group {
                state.connected?.let { ssid ->
                    row(ssid, text(R.string.network_connected), selected = true) {
                        confirm(ssid, text(R.string.network_disconnect_hint), text(R.string.network_disconnect)) {
                            if (ssid == wifi.connections(cm).connected &&
                                !runCatching { wifi.disconnect() }.getOrDefault(false)) openNetworks()
                            changed()
                        }
                    }
                }
                state.nearby?.forEach { ap ->
                    row(ap.ssid, text(if (ap.open) R.string.network_open else R.string.network_secure)) {
                        openNetworks(ap.ssid)
                    }
                }
                if (state.connected == null && state.nearby.isNullOrEmpty()) {
                    row(text(if (state.nearby == null) R.string.network_no_scan else R.string.network_empty),
                        text(R.string.network_scan)) {
                        if (state.nearby == null || !runCatching { wifi.startScan() }.getOrDefault(false)) {
                            openNetworks()
                        } else {
                            message(text(R.string.network_scanning))
                        }
                    }
                }
                row(text(R.string.network_all)) { openNetworks() }
            }
            if (state.connected != null && !state.online) {
                gap()
                note(text(R.string.network_no_internet))
                secondary(text(R.string.setup_retry_button)) { openNetworks(state.connected) }
            }
        }
        state.wifiState == WifiManager.WIFI_STATE_UNKNOWN -> {
            group { row(text(R.string.network_all)) { openNetworks() } }
        }
        else -> note(text(R.string.network_changing))
    }
    continueFromNetwork(cm, state.online)
}

private enum class Sim { READY, ABSENT, CHECKING, LOCKED, ERROR }

private fun simState(context: Context): Sim {
    val manager = context.getSystemService(TelephonyManager::class.java) ?: return Sim.ERROR
    val states = runCatching {
        List(manager.activeModemCount) { manager.getSimState(it) }
    }.getOrElse { return Sim.ERROR }
    return classifySims(states)
}

private fun classifySims(states: List<Int>): Sim {
    return when {
        TelephonyManager.SIM_STATE_READY in states -> Sim.READY
        states.any { it == TelephonyManager.SIM_STATE_PIN_REQUIRED ||
            it == TelephonyManager.SIM_STATE_PUK_REQUIRED ||
            it == TelephonyManager.SIM_STATE_NETWORK_LOCKED } -> Sim.LOCKED
        states.isNotEmpty() && states.all { it == TelephonyManager.SIM_STATE_ABSENT } -> Sim.ABSENT
        states.any { it == TelephonyManager.SIM_STATE_UNKNOWN ||
            it == TelephonyManager.SIM_STATE_NOT_READY } -> Sim.CHECKING
        else -> Sim.ERROR
    }
}

internal fun shouldShowSim(context: Context): Boolean =
    context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION) &&
        simState(context) != Sim.READY

private fun canProvision(context: Context): Boolean {
    val pm = context.packageManager
    if (!pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_EUICC)) return false
    val euicc = context.getSystemService(EuiccManager::class.java) ?: return false
    return runCatching {
        if (!euicc.isEnabled) return false
        val flags = PackageManager.MATCH_SYSTEM_ONLY or PackageManager.MATCH_DEFAULT_ONLY
        val target = pm.resolveActivity(Intent(ESIM_SETUP), flags)?.activityInfo ?: return false
        target.packageName != "android" && target.exported && target.enabled &&
            (target.permission == null || context.checkSelfPermission(target.permission) ==
                PackageManager.PERMISSION_GRANTED)
    }.getOrDefault(false)
}

internal fun WizardUi.simPage() {
    val state = simState(context)
    observe(SIM_CHANGED, TelephonyManager.ACTION_MULTI_SIM_CONFIG_CHANGED) {
        if (state != simState(context) && activity.hasWindowFocus()) refresh()
    }
    when (state) {
        Sim.READY -> header(text(R.string.network_sim_ready), text(R.string.network_sim_ready_hint))
        Sim.ABSENT -> header(text(R.string.network_sim_missing), text(R.string.network_sim_hint))
        Sim.CHECKING -> header(text(R.string.network_sim_checking), text(R.string.network_sim_hint))
        Sim.LOCKED -> header(text(R.string.network_sim_locked), text(R.string.network_sim_locked_hint))
        Sim.ERROR -> header(text(R.string.network_sim_error), text(R.string.network_sim_hint))
    }
    gap(36)
    body.addView(dots("signal"))
    if (state == Sim.READY || state == Sim.LOCKED) {
        action(text(R.string.setup_continue)) { next() }
        return
    }
    if (canProvision(context)) {
        gap(36)
        group {
            row(text(R.string.network_esim), text(R.string.network_esim_hint)) {
                val intent = Intent(ESIM_SETUP).putExtra("android.telephony.euicc.extra.FORCE_PROVISION", true)
                val launched = launch(intent) { code ->
                    if (code != Activity.RESULT_CANCELED && simState(context) != Sim.READY) {
                        message(text(R.string.network_esim_pending))
                    }
                    refresh()
                }
                if (!launched) message(text(R.string.network_esim_failed))
            }
        }
    }
    action(text(R.string.network_check)) {
        when (simState(context)) {
            Sim.ABSENT -> confirm(text(R.string.network_still_missing), text(R.string.network_still_hint),
                text(R.string.setup_skip)) { next() }
            else -> refresh()
        }
    }
    secondary(text(R.string.network_skip)) {
        confirm(text(R.string.network_skip_title), text(R.string.network_skip_hint),
            text(R.string.setup_skip)) { next() }
    }
}

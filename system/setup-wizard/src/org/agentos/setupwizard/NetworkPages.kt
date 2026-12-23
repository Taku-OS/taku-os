// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.animation.ValueAnimator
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
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.telephony.euicc.EuiccManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.view.ViewTreeObserver
import android.view.animation.PathInterpolator
import org.agentos.design.*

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

private data class Connections(
    val online: Boolean,
    val wifiState: Int,
    val connected: String?,
    val nearby: List<AccessPoint>?,
    val networkId: Int? = null,
)

private fun ConnectivityManager?.online(): Boolean = this != null &&
    getNetworkCapabilities(activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true

private fun WizardUi.continueFromNetwork(cm: ConnectivityManager?, connected: Boolean) {
    action(text(if (connected) R.string.setup_continue else R.string.network_offline)) {
        if (cm.online()) next()
        else confirm(text(R.string.network_offline_title), text(R.string.network_offline_hint),
            text(R.string.setup_continue), negative = text(R.string.setup_go_back)) { next() }
    }
}

// On Lineage 24 the primary Wi-Fi Network becomes current in ClientModeImpl.registerConnected
// after IP provisioning. Checking the default network would miss Wi-Fi behind cellular or a VPN.
@Suppress("DEPRECATION")
private fun WifiManager.hasIpConnection(cm: ConnectivityManager): Boolean = runCatching {
    WifiManager::class.java.getMethod("getCurrentNetwork").invoke(this) is Network
}.getOrElse {
    runCatching { cm.getNetworkInfo(ConnectivityManager.TYPE_WIFI)?.isConnected == true }.getOrDefault(false)
}

// The platform-signed setup app can read scans without requesting location from the user.
// A denied scan is different from a successful scan that found no access points.
@Suppress("DEPRECATION")
private fun WifiManager.connections(cm: ConnectivityManager): Connections {
    val online = cm.online()
    val state = runCatching { wifiState }.getOrDefault(WifiManager.WIFI_STATE_UNKNOWN)
    if (state != WifiManager.WIFI_STATE_ENABLED) return Connections(online, state, null, null)
    val info = runCatching { connectionInfo }.getOrNull()
    val current = connectedWifiSsid(info?.ssid, info?.supplicantState == SupplicantState.COMPLETED,
        hasIpConnection(cm))
    val sae = runCatching { isWpa3SaeSupported }.getOrDefault(false)
    val nearby = runCatching {
        scanResults.sortedByDescending { it.level }.mapNotNull { result ->
            val name = runCatching {
                result.wifiSsid?.bytes?.decodeToString(throwOnInvalidSequence = true)
            }.getOrNull()?.takeIf { it.isNotBlank() && it != current } ?: return@mapNotNull null
            name to result.securityTypes
        }.groupBy({ it.first }, { it.second }).map { (name, radios) ->
            AccessPoint(name, wifiSecurity(radios.flatMap { it.toList() }.toSet(), sae))
        }
    }.getOrNull()
    return Connections(online, state, current, nearby, info?.networkId)
}

// On the Taku Android 17 image NETWORK_PROVIDER_SETUP crashes in showPinnedHeader.
// Use the platform Wi-Fi screen for complex profiles. Returning focus triggers the same
// state comparison as a service callback, so a successful handoff can also play O06.
private fun WizardUi.openNetworks(ssid: String? = null) {
    val intent = Intent(Settings.ACTION_WIFI_SETTINGS).setPackage("com.android.settings")
    if (ssid != null) intent.putExtra("wifi_start_connect_ssid", ssid)
    if (!launch(intent) {}) message(text(R.string.network_settings_missing))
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
    var state = wifi.connections(cm)
    var pending: AccessPoint? = null
    var checkmark: ImageView? = null
    val fade = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = WIFI_MARK_MS
        interpolator = PathInterpolator(.2f, .78f, .15f, 1f)
        addUpdateListener { checkmark?.alpha = it.animatedFraction }
    }
    val handler = Handler(Looper.getMainLooper())
    lateinit var join: WifiJoin
    lateinit var update: Runnable
    fun changed() {
        if (!active) return
        handler.removeCallbacks(update)
        handler.postDelayed(update, 150)
    }
    fun render(initial: Boolean = false) {
        if (!active) return
        val latest = if (initial) state else wifi.connections(cm)
        join.observe(latest.wifiState, latest.networkId, latest.connected)
        val connecting = join.pending
        if (!initial && pending == connecting && (connecting != null || state == latest)) return
        val animate = fadeWifiMark(state.connected, latest.connected, motionEnabled)
        if (state.connected != latest.connected || connecting != null) fade.cancel()
        state = latest
        pending = connecting
        body.removeAllViews()
        footer.removeAllViews()
        checkmark = networkRows(wifi, cm, state, join, connecting, ::changed)
        // A scan or validation update may replace the row midway through O06. Transfer the
        // current frame to the new glyph without restarting the animation or fading the label.
        if (animate) fade.start()
        else if (fade.isRunning) checkmark?.alpha = fade.animatedFraction
        if (state.nearby?.isEmpty() == true) runCatching { wifi.startScan() }
    }
    update = Runnable { if (activity.hasWindowFocus()) render() }
    join = WifiJoin(this, wifi, { render() }, ::openNetworks)
    render(initial = true)
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = changed()
        override fun onLost(network: Network) = changed()
    }
    cm.registerDefaultNetworkCallback(callback, handler)
    onDispose {
        fade.cancel()
        cm.unregisterNetworkCallback(callback)
        handler.removeCallbacks(update)
    }
    observe(WifiManager.WIFI_STATE_CHANGED_ACTION, WifiManager.NETWORK_STATE_CHANGED_ACTION,
        WifiManager.SCAN_RESULTS_AVAILABLE_ACTION) { changed() }
}

@Suppress("DEPRECATION")
private fun WizardUi.networkRows(
    wifi: WifiManager,
    cm: ConnectivityManager,
    state: Connections,
    join: WifiJoin,
    pending: AccessPoint?,
    changed: () -> Unit,
): ImageView? {
    var checkmark: ImageView? = null
    val access = networkAccess(state.online, state.connected)
    val connected = access != NetworkAccess.DISCONNECTED
    val hint = when (access) {
        NetworkAccess.INTERNET -> R.string.network_online_hint
        NetworkAccess.WIFI_ONLY -> R.string.network_no_internet
        NetworkAccess.DISCONNECTED -> R.string.network_connect_hint
    }
    header(text(if (connected) R.string.network_online else R.string.network_connect), text(hint))
    val enabled = state.wifiState == WifiManager.WIFI_STATE_ENABLED
    val disabled = state.wifiState == WifiManager.WIFI_STATE_DISABLED
    val empty = enabled && state.connected == null && state.nearby.isNullOrEmpty() && pending == null
    val spacing = when {
        disabled -> 96
        empty -> 65
        enabled -> 30
        else -> 36
    }
    group(bottomGap = if (tallScreen) spacing else minOf(spacing, 28)) {
        toggle(text(R.string.network_wifi), enabled || state.wifiState == WifiManager.WIFI_STATE_ENABLING,
            enabled = pending == null && (enabled || disabled)) { checked ->
            if (runCatching { wifi.setWifiEnabled(checked) }.getOrDefault(false)) {
                changed()
            } else {
                message(text(R.string.network_toggle_failed))
                openNetworks()
            }
        }
    }
    when {
        disabled -> wifiEmptyState(R.string.network_wifi_off, R.string.network_wifi_off_hint)
        empty -> {
            wifiEmptyState(if (state.nearby == null) R.string.network_no_scan else R.string.network_empty,
                R.string.network_scan_hint) {
                if (state.nearby == null || !runCatching { wifi.startScan() }.getOrDefault(false)) {
                    openNetworks()
                } else message(text(R.string.network_scanning))
            }
        }
        enabled -> {
            caption(text(R.string.network_nearby), after = 10)
            group(bottomGap = 8) {
                state.connected?.let { ssid ->
                    val row = WifiRow(this@networkRows, ssid, R.string.network_connected,
                        TakuIcon.CHECK, selected = true, enabled = pending == null) {
                        confirm(ssid, text(R.string.network_disconnect_hint), text(R.string.network_disconnect),
                            negative = text(R.string.setup_close), adaptiveActions = true) {
                            if (ssid == wifi.connections(cm).connected &&
                                !runCatching { wifi.disconnect() }.getOrDefault(false)) openNetworks()
                            changed()
                        }
                    }
                    checkmark = row.icon
                    custom(row)
                }
                val nearby = state.nearby.orEmpty()
                val shown = if (pending != null && nearby.none { it.ssid == pending.ssid } &&
                    pending.ssid != state.connected) listOf(pending) + nearby else nearby
                shown.forEach { ap ->
                    val open = ap.security == WifiSecurity.OPEN
                    val status = when {
                        ap.ssid == pending?.ssid -> R.string.network_connecting
                        open -> R.string.network_open
                        else -> R.string.network_secure
                    }
                    custom(WifiRow(this@networkRows, ap.ssid, status,
                        if (open) TakuIcon.CHEVRON_RIGHT else TakuIcon.LOCK,
                        enabled = pending == null) { join.join(ap) })
                }
            }
        }
        state.wifiState == WifiManager.WIFI_STATE_UNKNOWN -> Unit
        else -> note(text(R.string.network_changing))
    }
    if (pending != null) {
        action(text(R.string.setup_cancel)) { join.cancel() }
    } else {
        if (enabled || state.wifiState == WifiManager.WIFI_STATE_UNKNOWN) {
            body.addView(TakuButton(context).apply {
                hierarchy = TakuButtonHierarchy.TERTIARY
                size = TakuButtonSize.COMFORTABLE
                text = this@networkRows.text(R.string.network_all)
                setOnClickListener { openNetworks() }
            }, MATCH_PARENT, WRAP_CONTENT)
        }
        continueFromNetwork(cm, connected)
    }
    return checkmark
}

private fun Context.airplaneMode() =
    Settings.Global.getInt(contentResolver, Settings.Global.AIRPLANE_MODE_ON, 1) != 0

// The basic phone-state permission exposes port topology, not profile identifiers.
// An inactive port can be "available" even with a profile, so require the active
// port mapped to this logical slot and ask the modem about that port only.
private fun TelephonyManager.emptyEuicc(context: Context, slot: Int): Boolean = runCatching {
    if (context.airplaneMode() ||
        !context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_EUICC)) return false
    val euicc = context.getSystemService(EuiccManager::class.java) ?: return false
    val card = uiccCardsInfo.singleOrNull { it.isEuicc } ?: return false
    val port = card.ports.singleOrNull { it.isActive && it.logicalSlotIndex == slot } ?: return false
    val id = cardIdForDefaultEuicc
    id >= 0 && euicc.createForCardId(id).isSimPortAvailable(port.portIndex) &&
        SubscriptionManager.getSubscriptionId(slot) == SubscriptionManager.INVALID_SUBSCRIPTION_ID &&
        getSimState(slot) == TelephonyManager.SIM_STATE_NOT_READY
}.getOrDefault(false)

private fun simState(context: Context): Sim {
    val manager = context.getSystemService(TelephonyManager::class.java) ?: return Sim.ERROR
    val states = runCatching {
        List(manager.activeModemCount) { manager.getSimState(it) }
    }.getOrElse { return Sim.ERROR }
    return classifySims(states, emptyEuicc = { manager.emptyEuicc(context, it) }) {
        // Read the latest protected system broadcast again on each check. A missing
        // report or an unavailable secondary query must leave the page in CHECKING.
        runCatching {
            val report = context.registerReceiver(null, IntentFilter(SIM_CHANGED), Context.RECEIVER_EXPORTED)
                ?: return@runCatching false
            confirmsEmptySlot(
                supportedModems = manager.supportedModemCount,
                airplaneMode = context.airplaneMode(),
                hasCard = manager.hasIccCard(),
                slot = report.getIntExtra(SubscriptionManager.EXTRA_SLOT_INDEX, -1),
                reportedState = report.getStringExtra("ss"),
            )
        }.getOrDefault(false)
    }
}

internal fun shouldShowSim(context: Context): Boolean =
    context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_SUBSCRIPTION) &&
        simState(context) != Sim.READY

private fun canProvision(context: Context): Boolean {
    // Match Settings' MobileNetworkUtils policy before offering a device-wide plan change.
    val users = context.getSystemService(UserManager::class.java) ?: return false
    if (!users.isAdminUser || users.hasUserRestriction(UserManager.DISALLOW_CONFIG_MOBILE_NETWORKS)) return false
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
    observe(SIM_CHANGED, SubscriptionManager.ACTION_DEFAULT_SUBSCRIPTION_CHANGED,
        TelephonyManager.ACTION_MULTI_SIM_CONFIG_CHANGED, Intent.ACTION_AIRPLANE_MODE_CHANGED) {
        if (state != simState(context) && activity.hasWindowFocus()) refresh()
    }
    when (state) {
        Sim.READY -> header(text(R.string.network_sim_ready), text(R.string.network_sim_ready_hint), firstContentY = 391)
        Sim.ABSENT -> header(text(R.string.network_sim_missing), text(R.string.network_sim_hint), firstContentY = 391)
        Sim.CHECKING -> header(text(R.string.network_sim_checking), text(R.string.network_sim_hint), firstContentY = 391)
        Sim.LOCKED -> header(text(R.string.network_sim_locked), text(R.string.network_sim_locked_hint), firstContentY = 391)
        Sim.ERROR -> header(text(R.string.network_sim_error), text(R.string.network_sim_hint), firstContentY = 391)
    }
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
        if (state == Sim.ABSENT && simState(context) == Sim.ABSENT) {
            confirm(text(R.string.network_still_missing), text(R.string.network_still_hint),
                text(R.string.setup_skip), negative = text(R.string.setup_go_back)) {
                if (simState(context) == Sim.ABSENT) next() else refresh()
            }
        } else refresh()
    }
    secondary(text(R.string.network_skip)) {
        confirm(text(R.string.network_skip_title), text(R.string.network_skip_hint),
            text(R.string.setup_skip), negative = text(R.string.setup_go_back)) { next() }
    }
}

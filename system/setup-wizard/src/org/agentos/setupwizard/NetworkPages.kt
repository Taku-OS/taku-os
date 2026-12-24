// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.animation.ValueAnimator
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
import android.provider.Settings
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.view.ViewTreeObserver
import android.view.animation.PathInterpolator
import org.agentos.design.*

// These protected broadcasts are hints only. Always query the service for current state.
internal fun WizardUi.observe(vararg actions: String, changed: () -> Unit) {
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (active) changed()
        }
    }
    val filter = IntentFilter().apply { actions.forEach(::addAction) }
    context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
    // Changes behind a confirmation dialog must not dismiss it or be lost on cancel.
    val focus = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        if (focused && active) changed()
    }
    activity.window.decorView.viewTreeObserver.addOnWindowFocusChangeListener(focus)
    onDispose {
        context.unregisterReceiver(receiver)
        // Before the window attaches, the observer is a temporary one that merges into the live
        // observer. Remove the listener from whichever observer is live now.
        val observer = activity.window.decorView.viewTreeObserver
        if (observer.isAlive) observer.removeOnWindowFocusChangeListener(focus)
    }
}

private data class Connections(
    val online: Boolean,
    val wifiState: Int,
    val connected: String?,
    val nearby: List<AccessPoint>?,
    val networkId: Int? = null,
    /** The first background read hasn't returned yet. */
    val loading: Boolean = false,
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
    // Only cheap reads on the main thread. Scan results, connection info and saved networks can
    // each wait seconds on the Wi-Fi thread, so they come from wifiReads.
    var state = Connections(cm.online(), runCatching { wifi.wifiState }.getOrDefault(WifiManager.WIFI_STATE_UNKNOWN),
        null, null, loading = true)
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
    lateinit var render: (Connections, Boolean) -> Unit
    var reading = false
    var again = false
    fun read() {
        if (!active) return
        if (reading) { again = true; return }
        reading = true
        wifiReads.execute {
            val latest = runCatching { wifi.connections(cm) }.getOrNull()
            handler.post {
                reading = false
                if (!active) return@post
                if (latest != null) render(latest, false)
                if (again) { again = false; read() }
            }
        }
    }
    render = render@{ latest, initial ->
        if (!active) return@render
        join.observe(latest.wifiState, latest.networkId, latest.connected)
        val connecting = join.pending
        if (!initial && pending == connecting && (connecting != null || state == latest)) return@render
        val animate = fadeWifiMark(state.connected, latest.connected, motionEnabled)
        if (state.connected != latest.connected || connecting != null) fade.cancel()
        state = latest
        pending = connecting
        body.removeAllViews()
        footer.removeAllViews()
        checkmark = networkRows(wifi, cm, state, join, connecting, ::changed, ::openNetworks)
        // A scan or validation update may replace the row midway through O06. Transfer the
        // current frame to the new glyph without restarting the animation or fading the label.
        if (animate) fade.start()
        else if (fade.isRunning) checkmark?.alpha = fade.animatedFraction
        if (state.nearby?.isEmpty() == true) wifiReads.execute { runCatching { wifi.startScan() } }
    }
    update = Runnable { if (activity.hasWindowFocus()) read() }
    // A new pending state (Connecting…, Cancel) draws at once; the service state follows.
    join = WifiJoin(this, wifi, { render(state, true); read() }, ::openNetworks)
    render(state, true)
    read()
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
    // Supplicant changes report an authentication failure sooner than the network state does.
    observe(WifiManager.WIFI_STATE_CHANGED_ACTION, WifiManager.NETWORK_STATE_CHANGED_ACTION,
        WifiManager.SCAN_RESULTS_AVAILABLE_ACTION, WifiManager.SUPPLICANT_STATE_CHANGED_ACTION) { changed() }
}

@Suppress("DEPRECATION")
private fun WizardUi.networkRows(
    wifi: WifiManager,
    cm: ConnectivityManager,
    state: Connections,
    join: WifiJoin,
    pending: AccessPoint?,
    changed: () -> Unit,
    openNetworks: () -> Unit,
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
    val empty = enabled && !state.loading && state.connected == null && state.nearby.isNullOrEmpty() && pending == null
    val spacing = when {
        disabled -> 96
        empty -> 65
        enabled -> 30
        else -> 36
    }
    group(bottomGap = if (tallScreen) spacing else minOf(spacing, 28)) {
        toggle(text(R.string.network_wifi), enabled || state.wifiState == WifiManager.WIFI_STATE_ENABLING,
            enabled = pending == null && (enabled || disabled)) { checked ->
            wifiWrites.execute {
                val switched = runCatching { wifi.setWifiEnabled(checked) }.getOrDefault(false)
                activity.runOnUiThread {
                    if (!active) return@runOnUiThread
                    if (switched) changed() else {
                        message(text(R.string.network_toggle_failed))
                        openNetworks()
                    }
                }
            }
        }
    }
    when {
        disabled -> wifiEmptyState(R.string.network_wifi_off, R.string.network_wifi_off_hint)
        empty -> {
            wifiEmptyState(if (state.nearby == null) R.string.network_no_scan else R.string.network_empty,
                R.string.network_scan_hint) {
                if (state.nearby == null) return@wifiEmptyState openNetworks()
                wifiReads.execute {
                    val started = runCatching { wifi.startScan() }.getOrDefault(false)
                    activity.runOnUiThread {
                        if (!active) return@runOnUiThread
                        if (started) message(text(R.string.network_scanning)) else openNetworks()
                    }
                }
            }
        }
        enabled && state.loading && state.connected == null && pending == null -> {
            caption(text(R.string.network_nearby), after = 10)
            note(text(R.string.network_scanning))
        }
        enabled -> {
            caption(text(R.string.network_nearby), after = 10)
            group(bottomGap = 8) {
                state.connected?.let { ssid ->
                    val row = WifiRow(this@networkRows, ssid, R.string.network_connected,
                        TakuIcon.CHECK, selected = true, enabled = pending == null) {
                        confirm(ssid, text(R.string.network_disconnect_hint), text(R.string.network_disconnect),
                            negative = text(R.string.setup_close), adaptiveActions = true) {
                            wifiReads.execute {
                                val current = runCatching { wifi.connections(cm).connected }.getOrNull()
                                val done = current != ssid || runCatching { wifi.disconnect() }.getOrDefault(false)
                                activity.runOnUiThread {
                                    if (!active) return@runOnUiThread
                                    if (!done) openNetworks()
                                    changed()
                                }
                            }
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

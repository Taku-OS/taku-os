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
import android.net.NetworkRequest
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.view.ViewTreeObserver
import android.view.animation.PathInterpolator
import org.agentos.design.*
import java.util.concurrent.atomic.AtomicBoolean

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
    /** The connected Wi-Fi network while it waits for sign-in (a captive portal). */
    val portal: Network? = null,
)

private fun ConnectivityManager?.online(): Boolean = this != null &&
    getNetworkCapabilities(activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true

// Seedvault borrows this page. Skip returns to the backup choices, Continue reopens
// the picker. Neither path should replay the SIM and time steps.
private fun WizardUi.leaveNetwork(returningToBackup: Boolean, skip: Boolean) {
    if (returningToBackup) activity.move(forward = false, reopenBackup = !skip) else next()
}

private fun WizardUi.continueFromNetwork(cm: ConnectivityManager?, returningToBackup: Boolean) {
    fun proceed() = leaveNetwork(returningToBackup, skip = false)
    if (cm.online()) proceed()
    else confirm(text(R.string.network_offline_title), text(R.string.network_offline_hint),
        text(R.string.setup_continue), negative = text(R.string.setup_go_back)) { proceed() }
}

/** Install once, outside the scroll view. Scan and connection updates only replace the body. */
private fun WizardUi.networkFooter(cm: ConnectivityManager?, returningToBackup: Boolean) {
    footer.orientation = LinearLayout.HORIZONTAL
    footer.isBaselineAligned = false
    fun button(skip: Boolean) = TakuButton(context).apply {
        id = if (skip) R.id.setup_secondary else R.id.setup_primary
        hierarchy = if (skip) TakuButtonHierarchy.TERTIARY else TakuButtonHierarchy.PRIMARY
        size = TakuButtonSize.COMFORTABLE
        text = this@networkFooter.text(if (skip) R.string.setup_skip else R.string.setup_continue)
        if (skip) foreground = TakuShapes.fill(context, 0, TakuRadius.FULL, colors.separatorsDefault, 1f)
        filterTouchesWhenObscured = true
        setOnClickListener {
            if (!active) return@setOnClickListener
            if (skip) leaveNetwork(returningToBackup, skip = true)
            else continueFromNetwork(cm, returningToBackup)
        }
    }
    footer.addView(button(skip = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    footer.addView(button(skip = false), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(8) })
}

private class WifiLink(val ip: Boolean, val network: Network?)

// On Lineage 24 the primary Wi-Fi Network becomes current in ClientModeImpl.registerConnected
// after IP provisioning. Checking the default network would miss Wi-Fi behind cellular or a VPN.
@Suppress("DEPRECATION")
private fun WifiManager.link(cm: ConnectivityManager): WifiLink = runCatching {
    val network = WifiManager::class.java.getMethod("getCurrentNetwork").invoke(this) as? Network
    WifiLink(network != null, network)
}.getOrElse {
    WifiLink(runCatching { cm.getNetworkInfo(ConnectivityManager.TYPE_WIFI)?.isConnected == true }.getOrDefault(false), null)
}

// The platform-signed setup app can read scans without requesting location from the user.
// A denied scan is different from a successful scan that found no access points.
@Suppress("DEPRECATION")
private fun WifiManager.connections(cm: ConnectivityManager): Connections {
    val online = cm.online()
    val state = runCatching { wifiState }.getOrDefault(WifiManager.WIFI_STATE_UNKNOWN)
    if (state != WifiManager.WIFI_STATE_ENABLED) return Connections(online, state, null, null)
    val info = runCatching { connectionInfo }.getOrNull()
    val link = link(cm)
    val current = connectedWifiSsid(info?.ssid, info?.supplicantState == SupplicantState.COMPLETED, link.ip)
    val portal = link.network?.takeIf { current != null }?.let { network ->
        val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
        network.takeIf {
            needsSignIn(caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) == true,
                caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
        }
    }
    val sae = runCatching { isWpa3SaeSupported }.getOrDefault(false)
    val owe = runCatching { isEnhancedOpenSupported }.getOrDefault(false)
    val nearby = runCatching {
        val results = scanResults
        val now = SystemClock.elapsedRealtime()
        val family = info?.let { scanFamily(it.currentSecurityType) }
        accessPoints(results.sortedByDescending { it.level }.mapNotNull { result ->
            if (!recentWifiScan(now, result.timestamp)) return@mapNotNull null
            val name = runCatching {
                result.wifiSsid?.bytes?.decodeToString(throwOnInvalidSequence = true)
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            name to result.securityTypes.toList()
        }, sae, owe).filterNot { ap ->
            ap.ssid == current && (family == WifiFamily.OTHER || ap.security.family == family)
        }
    }.getOrNull()
    return Connections(online, state, current, nearby, info?.networkId, portal = portal)
}

private fun sameNetwork(a: AccessPoint, b: AccessPoint?) =
    b != null && a.ssid == b.ssid && a.security.family == b.security.family

@Suppress("DEPRECATION") // WifiManager still permits these operations for system applications.
internal fun WizardUi.wifiPage(returningToBackup: Boolean) {
    val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    val cm = context.getSystemService(ConnectivityManager::class.java)
    networkFooter(cm, returningToBackup)
    if (wifi == null || cm == null || !context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI)) {
        header(text(R.string.network_wifi), text(R.string.network_unavailable))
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
    val discovery = WifiDiscovery()
    val disposed = AtomicBoolean(false)
    var waitingForScan = false
    val scanTimeout = Runnable { waitingForScan = false; changed() }
    val rescan = Runnable { if (active && activity.hasWindowFocus()) changed() }
    fun refreshNearby(latest: Connections, joining: Boolean) {
        if (latest.loading) return
        val request = discovery.refresh(SystemClock.elapsedRealtime(), latest.wifiState,
            activity.hasWindowFocus(), joining, latest.connected == null && (latest.networkId ?: -1) < 0) ?: return
        handler.removeCallbacks(rescan)
        handler.postDelayed(rescan, WIFI_SCAN_INTERVAL_MS)
        if (request == WifiDiscovery.Request.SCAN_AND_RECONNECT && latest.nearby.isNullOrEmpty()) {
            // Don't flash "No networks found" before the first fresh scan. A throttled
            // or failed scan may never deliver a broadcast, so always offer retry after 5 s.
            waitingForScan = true
            handler.postDelayed(scanTimeout, 5_000L)
        }
        wifiWrites.execute {
            if (disposed.get()) return@execute
            // Only Android chooses eligible saved networks. Never force-enable a profile
            // or create one for an unfamiliar open network during discovery.
            if (request == WifiDiscovery.Request.SCAN_AND_RECONNECT) runCatching {
                if (wifi.savedNetworks()?.any { it.allowAutojoin } == true && !disposed.get()) wifi.reconnect()
            }
            if (!disposed.get()) runCatching { wifi.startScan() }
        }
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
        refreshNearby(latest, connecting != null)
        if (waitingForScan && (latest.wifiState != WifiManager.WIFI_STATE_ENABLED ||
                latest.connected != null || !latest.nearby.isNullOrEmpty() || connecting != null)) {
            waitingForScan = false
            handler.removeCallbacks(scanTimeout)
        }
        val display = if (waitingForScan) latest.copy(loading = true) else latest
        if (!initial && pending == connecting && (connecting != null || state == display)) return@render
        val animate = fadeWifiMark(state.connected, latest.connected, motionEnabled)
        if (state.connected != latest.connected || connecting != null) fade.cancel()
        state = display
        pending = connecting
        body.removeAllViews()
        checkmark = networkRows(wifi, cm, state, join, connecting, returningToBackup, ::changed, ::read)
        // A scan or validation update may replace the row midway through O06. Transfer the
        // current frame to the new glyph without restarting the animation or fading the label.
        if (animate) fade.start()
        else if (fade.isRunning) checkmark?.alpha = fade.animatedFraction
    }
    update = Runnable { if (activity.hasWindowFocus()) read() }
    // A new pending state (Connecting…, Cancel) draws at once; the service state follows.
    join = WifiJoin(this, wifi) { render(state, true); read() }
    render(state, true)
    read()
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = changed()
        override fun onLost(network: Network) = changed()
    }
    // Wi-Fi behind cellular isn't the default network: watch it too, for portal sign-in and validation.
    val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = changed()
        override fun onLost(network: Network) = changed()
    }
    cm.registerDefaultNetworkCallback(callback, handler)
    val watchingWifi = runCatching {
        cm.registerNetworkCallback(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
            wifiCallback, handler)
    }.isSuccess
    onDispose {
        disposed.set(true)
        fade.cancel()
        cm.unregisterNetworkCallback(callback)
        if (watchingWifi) runCatching { cm.unregisterNetworkCallback(wifiCallback) }
        handler.removeCallbacks(update)
        handler.removeCallbacks(rescan)
        handler.removeCallbacks(scanTimeout)
    }
    // Supplicant changes report an authentication failure sooner than the network state does.
    observe(WifiManager.WIFI_STATE_CHANGED_ACTION, WifiManager.NETWORK_STATE_CHANGED_ACTION,
        WifiManager.SCAN_RESULTS_AVAILABLE_ACTION, WifiManager.SUPPLICANT_STATE_CHANGED_ACTION) { changed() }
}

/** Runs a Wi-Fi service write off the main thread; [failed] explains a refusal in the wizard. */
private fun WizardUi.wifiWrite(write: () -> Boolean, failed: () -> Unit, done: () -> Unit) {
    wifiWrites.execute {
        val ok = runCatching(write).getOrDefault(false)
        activity.runOnUiThread {
            if (!active) return@runOnUiThread
            if (ok) done() else failed()
        }
    }
}

/** The last row of Available networks: unobtrusive, like a nearby network (no full-width button). */
private fun WizardGroup.addNetworkRow(label: String, join: WifiJoin) {
    row(label) { join.add() }
}

@Suppress("DEPRECATION")
private fun WizardUi.networkRows(
    wifi: WifiManager,
    cm: ConnectivityManager,
    state: Connections,
    join: WifiJoin,
    pending: AccessPoint?,
    returningToBackup: Boolean,
    changed: () -> Unit,
    read: () -> Unit,
): ImageView? {
    var checkmark: ImageView? = null
    val access = networkAccess(state.online, state.connected)
    val connected = access != NetworkAccess.DISCONNECTED
    val hint = when {
        access == NetworkAccess.INTERNET -> R.string.network_online_hint
        state.portal != null -> R.string.network_sign_in_hint
        access == NetworkAccess.WIFI_ONLY -> R.string.network_no_internet
        else -> R.string.network_connect_hint
    }
    // 03.8: a pending join owns the header until it connects, fails or is cancelled.
    if (pending != null) header(text(R.string.network_connecting), text(R.string.network_connecting_hint, pending.ssid))
    else header(text(if (connected) R.string.network_online else R.string.network_connect), text(hint))
    val enabled = state.wifiState == WifiManager.WIFI_STATE_ENABLED
    val disabled = state.wifiState == WifiManager.WIFI_STATE_DISABLED
    val empty = enabled && !state.loading && state.connected == null && state.nearby.isNullOrEmpty() && pending == null
    val spacing = when {
        disabled -> 96
        empty -> 65
        enabled -> 30
        else -> 36
    }
    fun switchWifi(on: Boolean) {
        wifiWrite({ wifi.setWifiEnabled(on) }, failed = {
            wifiNotice(text(R.string.network_toggle_failed), text(R.string.network_try_later)) { switchWifi(on) }
            changed()
        }, done = changed)
    }
    fun scan() {
        // A scan that can't start, or results the service won't return, is explained here.
        wifiWrite({ wifi.startScan() }, failed = {
            wifiNotice(text(R.string.network_scan_failed), text(R.string.network_scan_failed_hint)) { scan() }
        }, done = {
            message(text(R.string.network_scanning))
            read()
        })
    }
    group(bottomGap = if (tallScreen) spacing else minOf(spacing, 28)) {
        toggle(text(R.string.network_wifi), enabled || state.wifiState == WifiManager.WIFI_STATE_ENABLING,
            enabled = pending == null && (enabled || disabled)) { checked -> switchWifi(checked) }
    }
    when {
        disabled -> wifiEmptyState(R.string.network_wifi_off, R.string.network_wifi_off_hint)
        empty -> {
            wifiEmptyState(if (state.nearby == null) R.string.network_no_scan else R.string.network_empty,
                R.string.network_scan_hint) { scan() }
            group(bottomGap = 8) { addNetworkRow(text(R.string.network_add), join) }
        }
        enabled && state.loading && state.connected == null && pending == null -> {
            caption(text(R.string.network_nearby), after = 10)
            note(text(R.string.network_scanning))
        }
        enabled -> {
            caption(text(R.string.network_nearby), after = 10)
            group(bottomGap = 8) {
                state.connected?.let { ssid ->
                    val status = if (state.portal != null) R.string.network_sign_in_required else R.string.network_connected
                    val row = WifiRow(this@networkRows, ssid, status,
                        TakuIcon.CHECK, selected = true, enabled = pending == null) {
                        confirm(ssid, text(R.string.network_disconnect_hint, ssid), text(R.string.network_disconnect),
                            negative = text(R.string.setup_close), adaptiveActions = true) {
                            fun disconnect() {
                                wifiWrite({
                                    val current = runCatching { wifi.connections(cm).connected }.getOrNull()
                                    current != ssid || wifi.disconnect()
                                }, failed = {
                                    wifiNotice(text(R.string.network_disconnect_failed), text(R.string.network_try_later)) {
                                        disconnect()
                                    }
                                    changed()
                                }, done = changed)
                            }
                            disconnect()
                        }
                    }
                    checkmark = row.icon
                    custom(row)
                }
                val nearby = state.nearby.orEmpty()
                val shown = if (pending != null && nearby.none { sameNetwork(it, pending) } &&
                    pending.ssid != state.connected) listOf(pending) + nearby else nearby
                shown.forEach { ap ->
                    val open = ap.security.open
                    val status = when {
                        sameNetwork(ap, pending) -> R.string.network_connecting
                        open -> R.string.network_open
                        else -> R.string.network_secure
                    }
                    custom(WifiRow(this@networkRows, ap.ssid, status,
                        if (open) TakuIcon.CHEVRON_RIGHT else TakuIcon.LOCK,
                        enabled = pending == null) { join.join(ap) })
                }
                // Hidden, enterprise and any other network; replaces the old Wi-Fi settings button.
                if (pending == null) addNetworkRow(text(R.string.network_add), join)
            }
        }
        state.wifiState == WifiManager.WIFI_STATE_UNKNOWN -> Unit
        else -> note(text(R.string.network_changing))
    }
    if (pending != null) {
        body.addView(TakuButton(context).apply {
            hierarchy = TakuButtonHierarchy.SECONDARY
            size = TakuButtonSize.COMFORTABLE
            text = this@networkRows.text(R.string.setup_cancel)
            filterTouchesWhenObscured = true
            setOnClickListener { if (active) join.cancel() }
        }, MATCH_PARENT, WRAP_CONTENT)
    } else {
        val portal = state.portal
        if (portal != null && state.connected != null) {
            body.addView(TakuButton(context).apply {
                hierarchy = TakuButtonHierarchy.SECONDARY
                size = TakuButtonSize.COMFORTABLE
                text = this@networkRows.text(R.string.network_sign_in)
                setOnClickListener {
                    if (active) signInToNetwork(portal, state.connected,
                        { continueFromNetwork(cm, returningToBackup) }) { if (active) read() }
                }
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
        }
    }
    return checkmark
}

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

internal fun canProvision(context: Context): Boolean {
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
            row(text(R.string.network_esim), text(R.string.network_esim_hint)) { activity.show(Page.ESIM) }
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

// --- eSIM detour (D.4–D.7) -----------------------------------------------------------------
// Android's local profile assistant owns the carrier download and its own consent screens. The
// wizard frames it: D.4 before, D.5 while the carrier activates the downloaded plan, D.6 when the
// SIM reports ready, D.7 when it can't. Telephony reads run off the main thread.

private const val ESIM_ACTIVATION_TIMEOUT_MS = 120_000L
private const val ESIM_POLL_MS = 3_000L
private val simReads = java.util.concurrent.ThreadPoolExecutor(0, 1, 5, java.util.concurrent.TimeUnit.SECONDS,
    java.util.concurrent.LinkedBlockingQueue())

internal fun WizardUi.esimPage() {
    header(text(R.string.esim_title), text(R.string.esim_hint), firstContentY = 391)
    body.addView(dots("signal"))
    gap(36)
    group { row(text(R.string.esim_carrier), text(R.string.esim_carrier_hint)) }
    action(text(R.string.esim_add)) { startEsim() }
    secondary(text(R.string.esim_later)) { next() }
}

private fun WizardUi.startEsim() {
    val intent = Intent(ESIM_SETUP).putExtra("android.telephony.euicc.extra.FORCE_PROVISION", true)
    val launched = launch(intent) { code ->
        when (code) {
            // The user backed out of the carrier flow: stay on D.4.
            Activity.RESULT_CANCELED -> refresh()
            Activity.RESULT_OK -> activity.show(Page.ESIM_ACTIVATING)
            else -> esimFailed()
        }
    }
    if (!launched) esimFailed()
}

/** D.7. Set up later continues to date and time; Try again returns to D.4. */
private fun WizardUi.esimFailed() {
    if (!active) return
    val prompt = newDialog()
    prompt.setContent(text(R.string.esim_failed), text(R.string.esim_failed_hint), text(R.string.esim_later),
        text(R.string.esim_retry), Runnable {
            prompt.dismiss()
            if (active) activity.show(Page.ESIM)
        })
    prompt.cancelButton.setOnClickListener {
        prompt.dismiss()
        if (active) next()
    }
    dialog(prompt)
}

internal fun WizardUi.esimActivatingPage() {
    header(text(R.string.esim_activating), text(R.string.esim_activating_hint), firstContentY = 391)
    body.addView(dots("signal"))
    gap(36)
    group { row(text(R.string.esim_plan), text(R.string.esim_connecting)) }
    body.addView(android.widget.ProgressBar(context).apply {
        isIndeterminate = true
        indeterminateTintList = android.content.res.ColorStateList.valueOf(colors.accentsBrand)
        contentDescription = text(R.string.esim_connecting)
    }, LinearLayout.LayoutParams(dp(32), dp(32)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(16) })
    secondary(text(R.string.setup_cancel)) { activity.show(Page.ESIM) }

    val handler = Handler(Looper.getMainLooper())
    var finished = false
    fun check() {
        if (!active || finished) return
        simReads.execute {
            val ready = runCatching { simState(context) == Sim.READY }.getOrDefault(false)
            handler.post {
                if (!active || finished || !ready) return@post
                finished = true
                activity.show(Page.ESIM_READY)
            }
        }
    }
    val poll = object : Runnable {
        override fun run() {
            check()
            handler.postDelayed(this, ESIM_POLL_MS)
        }
    }
    // A restart during activation starts a fresh wait: the plan may still arrive.
    handler.postDelayed({
        if (!active || finished) return@postDelayed
        finished = true
        esimFailed()
    }, ESIM_ACTIVATION_TIMEOUT_MS)
    poll.run()
    observe(SIM_CHANGED, SubscriptionManager.ACTION_DEFAULT_SUBSCRIPTION_CHANGED,
        TelephonyManager.ACTION_MULTI_SIM_CONFIG_CHANGED) { check() }
    onDispose { handler.removeCallbacksAndMessages(null) }
}

internal fun WizardUi.esimReadyPage() {
    header(text(R.string.esim_ready), text(R.string.esim_ready_hint), firstContentY = 391)
    body.addView(dots("signal"))
    gap(36)
    group { row(text(R.string.esim_plan), text(R.string.esim_active), selected = true) }
    action(text(R.string.setup_continue)) { next() }
}


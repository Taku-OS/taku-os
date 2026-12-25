// SPDX-License-Identifier: Apache-2.0
@file:Suppress("DEPRECATION") // System app exemptions for configuredNetworks, enable/update/removeNetwork.
package org.agentos.setupwizard

import android.app.Dialog
import android.content.pm.PackageManager
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiEnterpriseConfig
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import org.agentos.design.TakuTextField
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.function.Consumer

private const val JOIN_TIMEOUT_MS = 30_000L
private const val AUTH_POLL_MS = 1_000L
private const val WIFI_SERVICE_TIMEOUT_MS = 4_000L

// Wi-Fi service calls can wait seconds on the Wi-Fi thread, especially on first boot. None of
// them run on the main thread. Writes and cleanup are serialized even across Activity recreation:
// cleanup of a cancelled profile must finish before a retry can reuse its ID. Reads have their
// own thread so a slow connect can't hold up the list. No thread is kept when idle.
internal val wifiWrites = ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue())
internal val wifiReads = ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue())

// Lineage 24 WifiThreadRunner returns an empty configuredNetworks list on timeout.
// Treat a slow read as indeterminate, especially before removing a profile by ID.
internal fun WifiManager.savedNetworks(): List<WifiConfiguration>? {
    val start = SystemClock.elapsedRealtime()
    return configuredNetworks.takeIf { SystemClock.elapsedRealtime() - start < WIFI_SERVICE_TIMEOUT_MS }
}

private fun WifiConfiguration.family(): WifiFamily {
    val bits = allowedKeyManagement ?: return WifiFamily.OTHER
    val keyMgmt = buildSet {
        var bit = bits.nextSetBit(0)
        while (bit >= 0) { add(bit); bit = bits.nextSetBit(bit + 1) }
    }
    return savedFamily(keyMgmt, wepKeys?.any { it != null } == true)
}

private fun WifiConfiguration.profile() = SavedProfile(networkId, SSID?.removeSurrounding("\""), family())

/** Saved profiles, or null if the service didn't answer in time. */
private fun WifiManager.profiles(): List<SavedProfile>? = savedNetworks()?.map { it.profile() }

// WEP connections need the platform's "Allow WEP networks" switch (Android 15+). Reading it is a
// system API with a callback. If it can't be read, try: the platform still enforces the switch.
private fun WifiManager.wepAllowed(): Boolean = runCatching {
    val method = WifiManager::class.java.getMethod("queryWepAllowed",
        java.util.concurrent.Executor::class.java, Consumer::class.java)
    val latch = CountDownLatch(1)
    var allowed = true
    method.invoke(this, java.util.concurrent.Executor { it.run() }, Consumer<Boolean> { allowed = it; latch.countDown() })
    if (latch.await(1, TimeUnit.SECONDS)) allowed else true
}.getOrDefault(true)

internal fun WifiManager.support() = WifiSupport(
    sae = runCatching { isWpa3SaeSupported }.getOrDefault(false),
    owe = runCatching { isEnhancedOpenSupported }.getOrDefault(false),
    wep = runCatching { isWepSupported }.getOrDefault(false),
    wepAllowed = wepAllowed(),
    tofu = runCatching { isTrustOnFirstUseSupported }.getOrDefault(false),
)

// Hidden field; the development APK builds against the public android.jar.
private val creatorField = runCatching { WifiConfiguration::class.java.getField("creatorUid") }.getOrNull()
private fun WifiConfiguration.creator(): Int? = runCatching { creatorField?.getInt(this) }.getOrNull()

/** A normal saved network, like one added in Settings, so the phone reconnects after a reboot. */
internal fun newNetwork(ap: AccessPoint): WifiConfiguration? {
    val type = when (ap.security) {
        WifiSecurity.OPEN -> WifiConfiguration.SECURITY_TYPE_OPEN
        WifiSecurity.OWE -> WifiConfiguration.SECURITY_TYPE_OWE
        WifiSecurity.WEP -> WifiConfiguration.SECURITY_TYPE_WEP
        WifiSecurity.PSK -> WifiConfiguration.SECURITY_TYPE_PSK
        WifiSecurity.SAE -> WifiConfiguration.SECURITY_TYPE_SAE
        WifiSecurity.EAP -> WifiConfiguration.SECURITY_TYPE_EAP
        WifiSecurity.EAP_WPA3 -> WifiConfiguration.SECURITY_TYPE_EAP_WPA3_ENTERPRISE
        WifiSecurity.EAP_SUITE_B, WifiSecurity.UNSUPPORTED -> return null
    }
    return runCatching {
        WifiConfiguration().apply {
            SSID = "\"${ap.ssid}\""
            hiddenSSID = ap.hidden
            setSecurityParams(type)
        }
    }.getOrNull()
}

/** Stores an already formatted personal key (see [wifiKeyValue]). */
internal fun WifiConfiguration.setKey(security: WifiSecurity, value: String) {
    if (security == WifiSecurity.WEP) {
        wepKeys[0] = value
        wepTxKeyIndex = 0
    } else preSharedKey = value
}

/** Drops the credential references this object holds once the service has its copy. */
internal fun WifiConfiguration.clearSecrets() {
    preSharedKey = null
    wepKeys?.fill(null)
    runCatching { enterpriseConfig?.password = "" }
}

private val passwordMethods = setOf(WifiEnterpriseConfig.Eap.PEAP, WifiEnterpriseConfig.Eap.TTLS, WifiEnterpriseConfig.Eap.PWD)

/** New credentials for an existing profile of the same family. Nothing else on it changes. */
private fun WifiConfiguration.replaceSecret(security: WifiSecurity, value: String): Boolean = when {
    family() != security.family -> false
    security.personal -> { setKey(security, value); true }
    security.family == WifiFamily.EAP && enterpriseConfig?.eapMethod in passwordMethods -> {
        enterpriseConfig.password = value
        true
    }
    else -> false
}

/** Everything the user entered in "Add network", applied to the saved profile they chose to update. */
private fun WifiConfiguration.replaceSettings(security: WifiSecurity, entered: WifiConfiguration): Boolean {
    if (family() != security.family) return false
    when {
        security == WifiSecurity.WEP -> setKey(security, entered.wepKeys[0] ?: return false)
        security.personal -> setKey(security, entered.preSharedKey ?: return false)
        security.family == WifiFamily.EAP -> enterpriseConfig = WifiEnterpriseConfig(entered.enterpriseConfig)
    }
    if (entered.hiddenSSID) hiddenSSID = true
    return true
}

// NetworkSelectionStatus is a system API. Resolve it once; a changed platform leaves only the timeout.
private object SelectionStatus {
    private val type = runCatching { Class.forName("android.net.wifi.WifiConfiguration\$NetworkSelectionStatus") }.getOrNull()
    private fun constant(name: String) = runCatching { type?.getField(name)?.getInt(null) }.getOrNull()
    val wrongPassword = constant("DISABLED_BY_WRONG_PASSWORD")
    val authFailure = constant("DISABLED_AUTHENTICATION_FAILURE")
    private val status = runCatching { WifiConfiguration::class.java.getMethod("getNetworkSelectionStatus") }.getOrNull()
    private val reason = runCatching { type?.getMethod("getNetworkSelectionDisableReason") }.getOrNull()
    private val counter = runCatching { type?.getMethod("getDisableReasonCounter", Int::class.javaPrimitiveType) }.getOrNull()
    private val connected = runCatching { type?.getMethod("hasEverConnected") }.getOrNull()

    fun failure(config: WifiConfiguration, saved: Boolean): JoinFailure? = runCatching {
        val value = status?.invoke(config) ?: return null
        fun count(code: Int?) = if (code == null) 0 else (counter?.invoke(value, code) as? Int ?: 0)
        authenticationFailure(
            disableReason = reason?.invoke(value) as? Int,
            wrongPasswordCount = count(wrongPassword),
            authFailureCount = count(authFailure),
            wrongPassword = wrongPassword,
            authFailure = authFailure,
            everConnected = connected?.invoke(value) as? Boolean ?: false,
            saved = saved,
        )
    }.getOrNull()
}

/**
 * The join in progress belongs to the process, not to a page: rotating or recreating the
 * Activity while "Connecting…" keeps it, and the new page picks it up. Leaving the page,
 * Cancel, a failure or turning Wi-Fi off ends it. Main thread only.
 */
private object JoinSession {
    val state = WifiJoinState()
    val main = Handler(Looper.getMainLooper())
    var owner: WifiJoin? = null
    var deadline = 0L
}

/** Runs [block] once the dialog's window goes away: dismissed, cancelled or torn down with the page. */
internal fun Dialog.onClosed(block: () -> Unit) {
    val decor = window?.decorView ?: return
    decor.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) = Unit
        override fun onViewDetachedFromWindow(view: View) {
            decor.removeOnAttachStateChangeListener(this)
            block()
        }
    })
}

/**
 * One request at a time. Binder writes and cleanup are serialized, even across a quick retry.
 * Every network type is handled here or explained here; nothing opens Android's Wi-Fi Settings.
 */
internal class WifiJoin(
    private val ui: WizardUi,
    private val wifi: WifiManager,
    private val redraw: () -> Unit,
) {
    private val state = JoinSession.state
    private var checking = false
    val pending get() = state.current?.ap

    init {
        JoinSession.owner = this
        state.current?.let { resume(it) }
        ui.onDispose {
            if (JoinSession.owner === this) JoinSession.owner = null
            // A configuration change hands the attempt to the recreated page.
            if (!ui.activity.isChangingConfigurations) stop()
        }
    }

    private val permitted get() =
        ui.context.checkSelfPermission("android.permission.NETWORK_SETTINGS") == PackageManager.PERMISSION_GRANTED

    /** Reads what the service supports and has saved, off the main thread, then continues. */
    private fun preflight(next: (WifiSupport, List<SavedProfile>) -> Unit): Unit = with(ui) {
        if (!active || state.current != null || checking) return
        // The ROM grants this to the platform-signed wizard. Without it nothing here can work.
        if (!permitted) return wifiNotice(text(R.string.network_setup_unavailable), text(R.string.network_setup_unavailable_hint))
        checking = true
        wifiReads.execute {
            val support = wifi.support()
            val saved = runCatching { wifi.profiles() }.getOrNull()
            JoinSession.main.post {
                checking = false
                if (!active || state.current != null) return@post
                if (saved == null) wifiNotice(text(R.string.network_saved_read_failed), text(R.string.network_try_later)) {
                    preflight(next)
                } else next(support, saved)
            }
        }
    }

    /** A tap on a nearby network: its saved profile if there is one, otherwise a new one. */
    fun join(ap: AccessPoint) = preflight { support, saved ->
        val block = joinBlock(ap.security, support)
        val profile = savedProfileFor(ap, saved)
        // A saved profile is joined as saved: the platform may hold a certificate setup can't add.
        if (profile != null && block != JoinBlock.WEP_OFF && block != JoinBlock.WEP_UNSUPPORTED) {
            return@preflight submitSaved(ap, profile.id)
        }
        if (block != null) return@preflight explain(ap.ssid, block)
        when {
            ap.security.open -> newNetwork(ap)?.let { submitNew(ap, it) } ?: explain(ap.ssid, JoinBlock.UNSUPPORTED)
            ap.security.personal -> askPassword(ap, ui.text(R.string.network_join_title, ap.ssid)) { value ->
                val config = newNetwork(ap) ?: return@askPassword explain(ap.ssid, JoinBlock.UNSUPPORTED)
                config.setKey(ap.security, value)
                submitNew(ap, config)
            }
            else -> ui.showWifiForm(ap, support, ::submitNew)
        }
    }

    /** "Add network": any name and security, including hidden networks. */
    fun add() = preflight { support, _ -> ui.showWifiForm(null, support, ::submitNew) }

    private fun explain(ssid: String, block: JoinBlock) = with(ui) {
        val hint = when (block) {
            JoinBlock.WEP_UNSUPPORTED -> R.string.network_wep_unsupported_hint
            JoinBlock.WEP_OFF -> R.string.network_wep_off_hint
            JoinBlock.CERTIFICATE -> R.string.network_certificate_hint
            JoinBlock.UNSUPPORTED -> R.string.network_unsupported_hint
        }
        wifiNotice(text(R.string.network_cant_join, ssid), text(hint))
    }

    /** The protected one-field dialog (03.3). [done] receives the formatted key or EAP password. */
    private fun askPassword(ap: AccessPoint, title: String, done: (String) -> Unit): Unit = with(ui) {
        val enterprise = ap.security.family == WifiFamily.EAP
        val prompt = newDialog()
        prompt.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val field = privateField(dialogContext, secure = true).apply {
            editText.hint = text(R.string.network_password)
            editText.imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            editText.setOnEditorActionListener { _, action, _ ->
                action == EditorInfo.IME_ACTION_DONE && prompt.confirmButton.performClick()
            }
        }
        prompt.confirmButton.filterTouchesWhenObscured = true
        prompt.setContent(title, null, text(R.string.setup_cancel), text(R.string.network_join), Runnable {
            if (!active || !prompt.isShowing || state.current != null || checking) return@Runnable
            val input = field.editText.text
            val valid = if (enterprise) validEapPassword(input) else validWifiPassword(ap.security, input)
            if (!valid) {
                field.setError(text(R.string.network_password_invalid))
                return@Runnable
            }
            val value = if (enterprise) input.toString() else wifiKeyValue(ap.security, input)
            field.editText.setText("")
            prompt.dismiss()
            done(value)
        }, body = field)
        dialog(prompt) // Common O01 scrim / O02 centered pop.
        field.editText.requestFocus()
    }

    /** Adds a profile the user just entered, unless one with this name and family is saved meanwhile. */
    private fun submitNew(ap: AccessPoint, config: WifiConfiguration) {
        if (!ui.active || state.current != null || checking) return config.clearSecrets()
        checking = true
        wifiReads.execute {
            val saved = runCatching { wifi.profiles() }.getOrNull()
            JoinSession.main.post {
                checking = false
                val profile = saved?.let { savedProfileFor(ap, it) }
                when {
                    !ui.active || state.current != null -> config.clearSecrets()
                    saved == null -> {
                        config.clearSecrets()
                        ui.wifiNotice(ui.text(R.string.network_saved_read_failed), ui.text(R.string.network_try_later))
                    }
                    profile != null -> alreadySaved(ap, profile.id, config)
                    else -> start(ap, saved = false, secrets = config) { request -> addAndEnable(request, config) }
                }
            }
        }
    }

    /** Never overwrite silently: the user picks the saved settings or explicitly updates them. */
    private fun alreadySaved(ap: AccessPoint, id: Int, entered: WifiConfiguration) = with(ui) {
        var used = false
        val prompt = newDialog()
        prompt.setAdaptiveActions(true)
        prompt.setContent(text(R.string.network_saved_title, ap.ssid), text(R.string.network_saved_hint),
            text(R.string.network_use_saved), text(R.string.network_update), Runnable {
                used = true
                prompt.dismiss()
                submitSaved(ap, id, entered) { it.replaceSettings(ap.security, entered) }
            })
        prompt.cancelButton.setOnClickListener {
            prompt.dismiss()
            submitSaved(ap, id)
        }
        prompt.onClosed { if (!used) entered.clearSecrets() }
        dialog(prompt)
    }

    /** Connects to a saved profile by ID, after optionally changing its credentials in place. */
    private fun submitSaved(ap: AccessPoint, id: Int, secrets: WifiConfiguration? = null,
                            patch: ((WifiConfiguration) -> Boolean)? = null) {
        if (!ui.active || state.current != null) return
        start(ap, saved = true, secrets = secrets) { request ->
            if (patch != null) {
                val config = wifi.savedNetworks()?.firstOrNull { it.networkId == id } ?: return@start null
                val updated = try {
                    patch(config) && !request.cancelled && wifi.updateNetwork(config) == id
                } finally {
                    config.clearSecrets()
                }
                if (!updated) return@start null
            }
            if (request.cancelled) return@start null
            // Enabling clears the profile's old failure counters; only then watch them.
            wifi.enableNetwork(id, true).also { if (it) request.networkId = id }
        }
    }

    private fun addAndEnable(request: WifiJoinState.Attempt, config: WifiConfiguration): Boolean? {
        val ap = request.ap
        if (request.cancelled) return null
        // Unknown counts as saved: adding could replace a profile the read missed.
        val saved = wifi.profiles() ?: return null
        if (savedProfileFor(ap, saved) != null || request.cancelled) return null
        val result = wifi.addNetworkPrivileged(config)
        if (result.statusCode == WifiManager.AddNetworkResult.STATUS_SUCCESS) request.networkId = result.networkId
        return if (request.networkId >= 0 && !request.cancelled) wifi.enableNetwork(request.networkId, true) else null
    }

    private fun start(ap: AccessPoint, saved: Boolean, secrets: WifiConfiguration?,
                      work: (WifiJoinState.Attempt) -> Boolean?) {
        val request = state.begin(ap, saved)
        JoinSession.deadline = SystemClock.elapsedRealtime() + JOIN_TIMEOUT_MS
        schedule(request)
        redraw()
        wifiWrites.execute {
            // Network selection can wait for WifiService's connect callback. Keep Cancel responsive.
            val accepted = try {
                if (request.cancelled) null else work(request)
            } catch (_: RuntimeException) {
                null
            } finally {
                secrets?.clearSecrets()
            }
            // Cancelled meanwhile: the queued cleanup runs after this task and sees the new ID.
            if (request.cancelled) return@execute
            JoinSession.main.post {
                if (state.current !== request) return@post
                val owner = JoinSession.owner
                // Selection acknowledged: only a real connection completes it.
                if (accepted == true) owner?.redraw?.invoke()
                else owner?.failed(request, JoinFailure.REJECTED) ?: abandon(request)
            }
        }
    }

    // The timeout and the authentication check outlive any one page; they act on the live owner.
    private fun schedule(request: WifiJoinState.Attempt) {
        val main = JoinSession.main
        main.removeCallbacksAndMessages(null)
        val left = (JoinSession.deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)
        main.postDelayed({
            if (state.current !== request) return@postDelayed
            JoinSession.owner?.failed(request, JoinFailure.NO_RESPONSE) ?: abandon(request)
        }, left)
        val poll = object : Runnable {
            override fun run() {
                if (state.current !== request) return
                checkAuthentication(request)
                main.postDelayed(this, AUTH_POLL_MS)
            }
        }
        main.postDelayed(poll, AUTH_POLL_MS)
    }

    private fun resume(request: WifiJoinState.Attempt) = schedule(request)

    private fun checkAuthentication(request: WifiJoinState.Attempt) {
        val id = request.networkId
        if (id < 0) return
        wifiReads.execute {
            val config = runCatching { wifi.savedNetworks()?.firstOrNull { it.networkId == id } }.getOrNull()
                ?: return@execute
            val failure = SelectionStatus.failure(config, request.saved) ?: return@execute
            JoinSession.main.post {
                if (state.current === request) JoinSession.owner?.failed(request, failure) ?: abandon(request)
            }
        }
    }

    fun observe(wifiState: Int, id: Int?, ssid: String?) {
        val cancelled = state.cancelWhenRadioOff(wifiState)
        if (cancelled != null) cleanup(cancelled)
        else if (state.connected(id, ssid)) JoinSession.main.removeCallbacksAndMessages(null)
        else state.current?.let(::checkAuthentication)
    }

    private fun stop() {
        state.cancel()?.let(::cleanup)
    }

    private fun abandon(request: WifiJoinState.Attempt) {
        if (state.current === request) state.cancel()?.let(::cleanup)
    }

    private fun cleanup(request: WifiJoinState.Attempt) {
        JoinSession.main.removeCallbacksAndMessages(null)
        // A profile that existed before this attempt stays, whoever created it.
        if (request.saved) return
        val uid = Process.myUid()
        // Serialized after the add, so the ID is read once the service has assigned it.
        wifiWrites.execute {
            removeOwnNetwork(request.networkId,
                owned = { networkId ->
                    wifi.savedNetworks()?.let { saved -> saved.any { it.networkId == networkId && it.creator() == uid } }
                },
                remove = wifi::removeNetwork)
        }
    }

    fun cancel() {
        stop()
        redraw()
    }

    private fun failed(request: WifiJoinState.Attempt, failure: JoinFailure) {
        if (state.current !== request) return
        val ap = request.ap
        val id = request.networkId
        cancel()
        if (!ui.active) return
        val credentials = failure == JoinFailure.WRONG_PASSWORD || failure == JoinFailure.AUTHENTICATION
        val prompt = ui.newDialog()
        prompt.setAdaptiveActions(true)
        if (request.saved && credentials && id >= 0 && (ap.security.personal || ap.security.family == WifiFamily.EAP)) {
            // The saved credentials no longer work. New ones replace them in the same profile.
            prompt.setContent(ui.text(R.string.network_wrong_password, ap.ssid), ui.text(R.string.network_saved_wrong_hint),
                ui.text(R.string.network_list), ui.text(R.string.network_reenter), Runnable {
                    prompt.dismiss()
                    if (ui.active) askPassword(ap, ui.text(R.string.network_join_title, ap.ssid)) { value ->
                        submitSaved(ap, id) { it.replaceSecret(ap.security, value) }
                    }
                })
            return ui.dialog(prompt)
        }
        val hint = when {
            failure == JoinFailure.WRONG_PASSWORD -> ui.text(R.string.network_wrong_password_hint)
            ap.security.open -> null
            else -> ui.text(R.string.network_join_failed_hint)
        }
        val title = if (failure == JoinFailure.WRONG_PASSWORD) ui.text(R.string.network_wrong_password, ap.ssid)
            else ui.text(R.string.network_join_failed, ap.ssid)
        prompt.setContent(title, hint, ui.text(R.string.network_list),
            ui.text(R.string.network_try_again), Runnable {
                prompt.dismiss()
                join(ap)
            })
        ui.dialog(prompt)
    }
}

/**
 * A text field that keeps its content out of saved state, autofill, content capture and the
 * keyboard's learning, ignores obscured touches, and empties itself when its window goes away.
 */
internal fun privateField(context: android.content.Context, secure: Boolean) = TakuTextField(context).apply {
    this.secure = secure
    editText.isSaveEnabled = false
    editText.filterTouchesWhenObscured = true
    editText.defaultFocusHighlightEnabled = false
    editText.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
    editText.importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO
    editText.imeOptions = EditorInfo.IME_ACTION_NEXT or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) = Unit
        override fun onViewDetachedFromWindow(view: View) { editText.setText("") }
    })
}

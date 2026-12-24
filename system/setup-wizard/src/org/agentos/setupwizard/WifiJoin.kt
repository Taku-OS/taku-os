// SPDX-License-Identifier: Apache-2.0
@file:Suppress("DEPRECATION") // System app exemptions for configuredNetworks, enable/removeNetwork.
package org.agentos.setupwizard

import android.content.pm.PackageManager
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import org.agentos.design.TakuTextField
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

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

private fun WifiManager.hasSavedNetwork(ssid: String) = savedNetworks()?.any {
    it.SSID?.removeSurrounding("\"") == ssid
} != false

// Hidden field; the development APK builds against the public android.jar.
private val creatorField = runCatching { WifiConfiguration::class.java.getField("creatorUid") }.getOrNull()
private fun WifiConfiguration.creator(): Int? = runCatching { creatorField?.getInt(this) }.getOrNull()

/** A normal saved network, like one added in Settings, so the phone reconnects after a reboot. */
private fun savedNetwork(ap: AccessPoint): WifiConfiguration = WifiConfiguration().apply {
    SSID = "\"${ap.ssid}\""
    setSecurityParams(when (ap.security) {
        WifiSecurity.OPEN -> WifiConfiguration.SECURITY_TYPE_OPEN
        WifiSecurity.PSK -> WifiConfiguration.SECURITY_TYPE_PSK
        WifiSecurity.SAE -> WifiConfiguration.SECURITY_TYPE_SAE
        WifiSecurity.SETTINGS -> error("Requires Settings")
    })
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

    fun failure(config: WifiConfiguration): JoinFailure? = runCatching {
        val value = status?.invoke(config) ?: return null
        fun count(code: Int?) = if (code == null) 0 else (counter?.invoke(value, code) as? Int ?: 0)
        authenticationFailure(
            disableReason = reason?.invoke(value) as? Int,
            wrongPasswordCount = count(wrongPassword),
            authFailureCount = count(authFailure),
            wrongPassword = wrongPassword,
            authFailure = authFailure,
            everConnected = connected?.invoke(value) as? Boolean ?: false,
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

/** One request at a time. Binder writes and cleanup are serialized, even across a quick retry. */
internal class WifiJoin(
    private val ui: WizardUi,
    private val wifi: WifiManager,
    private val redraw: () -> Unit,
    private val settings: (String) -> Unit,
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

    fun join(ap: AccessPoint): Unit = with(ui) {
        if (!active || state.current != null || checking) return
        if (ap.security == WifiSecurity.SETTINGS ||
            context.checkSelfPermission("android.permission.NETWORK_SETTINGS") != PackageManager.PERMISSION_GRANTED) {
            return settings(ap.ssid)
        }
        // An existing profile (restored or saved in Settings) is never overwritten here.
        checking = true
        wifiReads.execute {
            val saved = runCatching { wifi.hasSavedNetwork(ap.ssid) }.getOrDefault(true)
            JoinSession.main.post {
                checking = false
                if (!active) return@post
                if (saved) settings(ap.ssid) else ask(ap)
            }
        }
    }

    private fun ask(ap: AccessPoint): Unit = with(ui) {
        val config = runCatching { savedNetwork(ap) }.getOrNull() ?: return settings(ap.ssid)
        if (ap.security == WifiSecurity.OPEN) return submit(ap, config)

        val prompt = newDialog()
        prompt.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val field = TakuTextField(dialogContext).apply {
            secure = true
            editText.hint = text(R.string.network_password)
            editText.isSaveEnabled = false
            editText.filterTouchesWhenObscured = true
            editText.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            editText.importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO
            editText.imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            editText.setOnEditorActionListener { _, action, _ ->
                action == EditorInfo.IME_ACTION_DONE && prompt.confirmButton.performClick()
            }
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) = Unit
                override fun onViewDetachedFromWindow(view: View) { editText.setText("") }
            })
        }
        prompt.confirmButton.filterTouchesWhenObscured = true
        prompt.setContent(text(R.string.network_join_title, ap.ssid), null, text(R.string.setup_cancel),
            text(R.string.network_join), Runnable {
                if (!active || !prompt.isShowing || state.current != null) return@Runnable
                val input = field.editText.text
                if (!validWifiPassword(ap.security, input)) {
                    field.setError(text(R.string.network_password_invalid))
                    return@Runnable
                }
                config.preSharedKey = if (input.length == 64) input.toString() else "\"$input\""
                field.editText.setText("")
                prompt.dismiss()
                submit(ap, config)
            }, body = field)
        dialog(prompt) // Common O01 scrim / O02 centered pop.
        field.editText.requestFocus()
    }

    private fun submit(ap: AccessPoint, config: WifiConfiguration) {
        val request = state.begin(ap)
        JoinSession.deadline = SystemClock.elapsedRealtime() + JOIN_TIMEOUT_MS
        schedule(request)
        redraw()
        wifiWrites.execute {
            // Network selection can wait for WifiService's connect callback. Keep Cancel responsive.
            val result = try {
                if (request.cancelled || wifi.hasSavedNetwork(ap.ssid) || request.cancelled) null
                else wifi.addNetworkPrivileged(config)
            } catch (_: RuntimeException) {
                null
            } finally {
                config.preSharedKey = null
            }
            if (result?.statusCode == WifiManager.AddNetworkResult.STATUS_SUCCESS) {
                request.networkId = result.networkId
            }
            val accepted = if (request.networkId >= 0 && !request.cancelled) {
                runCatching { wifi.enableNetwork(request.networkId, true) }.getOrNull()
            } else null
            // Cancelled meanwhile: the queued cleanup runs after this task and sees the new ID.
            if (request.cancelled) return@execute
            JoinSession.main.post {
                if (state.current !== request) return@post
                val owner = JoinSession.owner
                when {
                    accepted == null -> { owner?.end(request) ?: abandon(request); owner?.settings?.invoke(ap.ssid) }
                    !accepted -> owner?.failed(request, JoinFailure.REJECTED) ?: abandon(request)
                    else -> owner?.redraw?.invoke() // Selection acknowledged. Only a real connection completes it.
                }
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
            val failure = SelectionStatus.failure(config) ?: return@execute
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

    private fun end(request: WifiJoinState.Attempt) {
        if (state.current === request) stop()
    }

    private fun abandon(request: WifiJoinState.Attempt) {
        if (state.current === request) state.cancel()?.let(::cleanup)
    }

    private fun cleanup(request: WifiJoinState.Attempt) {
        JoinSession.main.removeCallbacksAndMessages(null)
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
        cancel()
        if (!ui.active) return
        val prompt = ui.newDialog()
        val hint = when {
            failure == JoinFailure.WRONG_PASSWORD -> ui.text(R.string.network_wrong_password_hint)
            ap.security == WifiSecurity.OPEN -> null
            else -> ui.text(R.string.network_join_failed_hint)
        }
        val title = if (failure == JoinFailure.WRONG_PASSWORD) ui.text(R.string.network_wrong_password, ap.ssid)
            else ui.text(R.string.network_join_failed, ap.ssid)
        prompt.setContent(title, hint, ui.text(R.string.network_list),
            ui.text(R.string.setup_retry_button), Runnable {
                prompt.dismiss()
                join(ap)
            })
        ui.dialog(prompt)
    }
}

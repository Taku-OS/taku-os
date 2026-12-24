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
private const val WIFI_SERVICE_TIMEOUT_MS = 4_000L

// Serialize even across Activity recreation: cleanup of a cancelled profile must finish before
// a retry can reuse its ID. No thread is kept when idle.
private val wifiWrites = ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue())

// Lineage 24 WifiThreadRunner returns an empty configuredNetworks list on timeout.
// Treat a slow read as indeterminate, especially before removing a profile by ID.
private fun WifiManager.savedNetworks(): List<WifiConfiguration>? {
    val start = SystemClock.elapsedRealtime()
    return configuredNetworks.takeIf { SystemClock.elapsedRealtime() - start < WIFI_SERVICE_TIMEOUT_MS }
}

private fun WifiManager.hasSavedNetwork(ssid: String) = savedNetworks()?.any {
    it.SSID?.removeSurrounding("\"") == ssid
} != false

private fun temporaryNetwork(ap: AccessPoint, owner: String): WifiConfiguration = WifiConfiguration().apply {
    SSID = "\"${ap.ssid}\""
    setSecurityParams(when (ap.security) {
        WifiSecurity.OPEN -> WifiConfiguration.SECURITY_TYPE_OPEN
        WifiSecurity.PSK -> WifiConfiguration.SECURITY_TYPE_PSK
        WifiSecurity.SAE -> WifiConfiguration.SECURITY_TYPE_SAE
        WifiSecurity.SETTINGS -> error("Requires Settings")
    })
    // addNetworkPrivileged is an upsert. WifiConfigManager ignores a new ephemeral bit on
    // update, so checking saved SSIDs alone cannot protect against a concurrent save.
    // Use the platform's per-package profile key without registering a persistent suggestion.
    // Verify it before requesting a password. Missing or changed platform APIs go to Settings.
    val type = WifiConfiguration::class.java
    type.getField("ephemeral").setBoolean(this, true)
    type.getField("shared").setBoolean(this, false)
    type.getField("creatorUid").setInt(this, Process.myUid())
    type.getField("creatorName").set(this, owner)
    val profileKey = type.getMethod("getProfileKey")
    val privateKey = profileKey.invoke(this) as String
    type.getField("fromWifiNetworkSuggestion").setBoolean(this, true)
    check(isolatedWifiProfile(privateKey, profileKey.invoke(this) as String, owner))
}

/** One request at a time. Binder writes and cleanup are serialized, even across a quick retry. */
internal class WifiJoin(
    private val ui: WizardUi,
    private val wifi: WifiManager,
    private val redraw: () -> Unit,
    private val settings: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val state = WifiJoinState()
    val pending get() = state.current?.ap

    init { ui.onDispose { stop() } }

    fun join(ap: AccessPoint): Unit = with(ui) {
        if (!active || state.current != null) return
        if (ap.security == WifiSecurity.SETTINGS ||
            context.checkSelfPermission("android.permission.NETWORK_SETTINGS") != PackageManager.PERMISSION_GRANTED ||
            runCatching { wifi.hasSavedNetwork(ap.ssid) }.getOrDefault(true)) {
            return settings(ap.ssid)
        }
        val config = runCatching { temporaryNetwork(ap, context.packageName) }.getOrNull()
            ?: return settings(ap.ssid)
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
        redraw()
        main.postDelayed({
            // A final service read covers a lost or coalesced broadcast near the deadline.
            if (state.current === request) redraw()
            if (state.current === request) failed(ap)
        }, JOIN_TIMEOUT_MS)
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
            if (!request.cancelled) main.post {
                if (!ui.active || state.current !== request) return@post
                when {
                    accepted == null -> { cancel(); settings(ap.ssid) }
                    !accepted -> failed(ap)
                    else -> redraw() // Selection acknowledged. Only a real connection completes it.
                }
            }
        }
    }

    fun observe(wifiState: Int, id: Int?, ssid: String?) {
        val cancelled = state.cancelWhenRadioOff(wifiState)
        if (cancelled != null) cleanup(cancelled)
        else if (state.connected(id, ssid)) main.removeCallbacksAndMessages(null)
    }

    private fun stop() {
        state.cancel()?.let(::cleanup)
    }

    private fun cleanup(request: WifiJoinState.Attempt) {
        main.removeCallbacksAndMessages(null)
        wifiWrites.execute {
            removeTemporaryNetwork(request.networkId,
                isSaved = { id -> wifi.savedNetworks()?.any { it.networkId == id } },
                remove = wifi::removeNetwork)
        }
    }

    fun cancel() {
        stop()
        redraw()
    }

    private fun failed(ap: AccessPoint) {
        cancel()
        if (!ui.active) return
        val prompt = ui.newDialog()
        val hint = if (ap.security == WifiSecurity.OPEN) null else ui.text(R.string.network_join_failed_hint)
        prompt.setContent(ui.text(R.string.network_join_failed, ap.ssid), hint, ui.text(R.string.network_list),
            ui.text(R.string.setup_retry_button), Runnable {
                prompt.dismiss()
                join(ap)
            })
        ui.dialog(prompt)
    }
}

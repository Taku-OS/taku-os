// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.telephony.euicc.EuiccManager
import android.view.Gravity
import android.widget.LinearLayout

// The same local profile assistant action used by Lineage's SimMissingActivity.
private const val ESIM_SETUP = "android.service.euicc.action.PROVISION_EMBEDDED_SUBSCRIPTION"
private const val SIM_CHANGED = "android.intent.action.SIM_STATE_CHANGED"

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


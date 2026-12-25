// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.telephony.euicc.DownloadableSubscription
import android.telephony.euicc.EuiccManager
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import org.agentos.design.TakuButtonHierarchy
import org.agentos.design.TakuPalette
import org.agentos.design.TakuTextField
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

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

/** How D.4 adds a plan, or null when this user can't add one. */
private enum class EsimMode {
    /** EuiccManager.downloadSubscription from the wizard: the code, progress and errors stay in Taku pages. */
    DIRECT,
    /** The platform eSIM provisioning screen of the local profile assistant (fallback). */
    PROVISIONING_SCREEN,
}

private fun esimMode(context: Context): EsimMode? {
    // Match Settings' MobileNetworkUtils policy before offering a device-wide plan change.
    val users = context.getSystemService(UserManager::class.java) ?: return null
    if (!users.isAdminUser || users.hasUserRestriction(UserManager.DISALLOW_CONFIG_MOBILE_NETWORKS)) return null
    val pm = context.packageManager
    if (!pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_EUICC)) return null
    val euicc = context.getSystemService(EuiccManager::class.java) ?: return null
    return runCatching {
        // False without a bound EuiccService (no local profile assistant on this build).
        if (!euicc.isEnabled) return null
        if (context.checkSelfPermission(WRITE_EMBEDDED_SUBSCRIPTIONS) == PackageManager.PERMISSION_GRANTED) {
            return EsimMode.DIRECT
        }
        val flags = PackageManager.MATCH_SYSTEM_ONLY or PackageManager.MATCH_DEFAULT_ONLY
        val target = pm.resolveActivity(Intent(ESIM_SETUP), flags)?.activityInfo ?: return null
        val usable = target.packageName != "android" && target.exported && target.enabled &&
            (target.permission == null || context.checkSelfPermission(target.permission) ==
                PackageManager.PERMISSION_GRANTED)
        if (usable) EsimMode.PROVISIONING_SCREEN else null
    }.getOrNull()
}

internal fun canProvision(context: Context): Boolean = esimMode(context) != null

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
// The wizard holds WRITE_EMBEDDED_SUBSCRIPTIONS, so EuiccManager.downloadSubscription runs without
// the local profile assistant's (LPA) consent screens: D.4 takes the carrier's activation code (or a
// plan the carrier assigned to this phone's EID), D.5 waits for the download and then for the SIM
// to report ready, D.6 confirms, D.7 explains a failure. A confirmation code is asked for in D.4.
// The LPA's own resolution activity appears only for consent the wizard can't give on the user's
// behalf (profile policy rules, switching off another SIM). Without the permission or the direct
// API, D.4 falls back to the LPA's provisioning screen (ESIM_SETUP) as before.
// Activation and confirmation codes stay in memory: never logged, saved or put in the progress.

private const val WRITE_EMBEDDED_SUBSCRIPTIONS = "android.permission.WRITE_EMBEDDED_SUBSCRIPTIONS"
// SM-DP+ downloads over slow Wi-Fi can take minutes. After the download, the modem still needs
// to load and register the new profile.
private const val ESIM_DOWNLOAD_TIMEOUT_MS = 300_000L
private const val ESIM_ACTIVATION_TIMEOUT_MS = 120_000L
private const val ESIM_FIND_TIMEOUT_MS = 60_000L
private const val ESIM_POLL_MS = 3_000L
private const val ESIM_RESULT = "org.agentos.setupwizard.action.ESIM_RESULT"
private const val EXTRA_REQUEST = "org.agentos.setupwizard.extra.ESIM_REQUEST"
private const val EXTRA_FIND = "org.agentos.setupwizard.extra.ESIM_FIND"
// Hidden EuiccManager and EuiccService extras; the development APK builds against android.jar.
private const val EXTRA_RESOLUTION_INTENT = "android.telephony.euicc.extra.EMBEDDED_SUBSCRIPTION_RESOLUTION_INTENT"
private const val EXTRA_RESOLUTION_ACTION = "android.telephony.euicc.extra.EMBEDDED_SUBSCRIPTION_RESOLUTION_ACTION"
private const val EXTRA_RESOLUTION_CALLBACK =
    "android.telephony.euicc.extra.EMBEDDED_SUBSCRIPTION_RESOLUTION_CALLBACK_INTENT"
private const val EXTRA_DOWNLOADABLE_SUBSCRIPTIONS =
    "android.telephony.euicc.extra.EMBEDDED_SUBSCRIPTION_DOWNLOADABLE_SUBSCRIPTIONS"
private const val EXTRA_RESOLVABLE_ERRORS = "android.service.euicc.extra.RESOLVABLE_ERRORS"
private const val EXTRA_CONFIRMATION_RETRIED = "android.service.euicc.extra.RESOLUTION_CONFIRMATION_CODE_RETRIED"

private val simReads = ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue())
// eUICC binder calls and PendingIntent reads. One at a time; no thread is kept when idle.
private val esimWork = ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue())

// System APIs, resolved once. Missing methods only remove the optional parts that need them.
private val defaultListMethod = runCatching {
    EuiccManager::class.java.getMethod("getDefaultDownloadableSubscriptionList", PendingIntent::class.java)
}.getOrNull()
private val carrierNameMethod = runCatching { DownloadableSubscription::class.java.getMethod("getCarrierName") }.getOrNull()
// Needs GET_INTENT_SENDER_INTENT (signature): the platform certificate grants it.
private val wrappedIntentMethod = runCatching { PendingIntent::class.java.getMethod("getIntent") }.getOrNull()

private class EsimOffer(val carrier: String?, val subscription: DownloadableSubscription)

/** One download from D.4 until D.6, Stop waiting or leaving D.5. */
private class EsimDownload(val id: Int, var started: Long) {
    var step: EsimStep? = null
    /** OK arrived: the profile is downloaded and switched on; only the SIM wait remains. */
    var accepted: Long? = null
    var resolution: PendingIntent? = null
}

/**
 * The detour's state belongs to the process, not to a page, so rotation or recreating the Activity
 * keeps the typed code and an in-flight download. A process death loses both (the codes are never
 * stored); D.5 then falls back to waiting for the SIM. Main thread only.
 */
private object EsimSession {
    val main = Handler(Looper.getMainLooper())
    var code = ""
    var address = ""
    var confirmation = ""
    var askConfirmation = false
    var codeError: Int? = null
    var addressError: Int? = null
    var confirmationError: Int? = null
    var download: EsimDownload? = null
    var finding: Int? = null
    var offers: List<EsimOffer>? = null
    var notice: Int? = null
    /** D.7 is up: a recreated D.5 shows it again instead of a fresh wait. */
    var failed = false
    /** The visible D.4 or D.5 page redraws or advances when a result arrives. */
    var listener: (() -> Unit)? = null
    var owner: WizardUi? = null
    private var requests = 0
    private var receiver: BroadcastReceiver? = null

    fun request() = ++requests

    fun clear() {
        code = ""; address = ""; confirmation = ""
        askConfirmation = false
        codeError = null; addressError = null; confirmationError = null
        download = null; finding = null; offers = null; notice = null
        failed = false
    }

    fun changed() = listener?.invoke()

    // Mutable because EuiccController fills in the result (error code, resolution intent, profiles);
    // an immutable PendingIntent would drop them. It is explicit to this package and reaches only the
    // RECEIVER_NOT_EXPORTED receiver below, which ignores ids it didn't issue.
    fun callback(context: Context, id: Int, find: Boolean = false): PendingIntent {
        val app = context.applicationContext
        if (receiver == null) {
            receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = received(resultCode, intent)
            }
            app.registerReceiver(receiver, IntentFilter(ESIM_RESULT), Context.RECEIVER_NOT_EXPORTED)
        }
        val intent = Intent(ESIM_RESULT).setPackage(app.packageName)
            .putExtra(EXTRA_REQUEST, id).putExtra(EXTRA_FIND, find)
        return PendingIntent.getBroadcast(app, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
    }

    private fun received(code: Int, intent: Intent) {
        val id = intent.getIntExtra(EXTRA_REQUEST, -1)
        if (intent.getBooleanExtra(EXTRA_FIND, false)) {
            if (finding != id) return
            val plans = if (code != EuiccManager.EMBEDDED_SUBSCRIPTION_RESULT_OK) null else runCatching {
                intent.getParcelableArrayExtra(EXTRA_DOWNLOADABLE_SUBSCRIPTIONS, DownloadableSubscription::class.java)
                    ?.map { EsimOffer(runCatching { carrierNameMethod?.invoke(it) as? String }.getOrNull(), it) }
            }.getOrNull()
            return found(id, plans)
        }
        val current = download?.takeIf { it.id == id } ?: return // Stopped: a late result changes nothing.
        val error = intent.getIntExtra(EuiccManager.EXTRA_EMBEDDED_SUBSCRIPTION_ERROR_CODE, -1)
        if (code != EuiccManager.EMBEDDED_SUBSCRIPTION_RESULT_RESOLVABLE_ERROR) return finish(current, code, error, null, null)
        val resolution = runCatching {
            intent.getParcelableExtra(EXTRA_RESOLUTION_INTENT, PendingIntent::class.java)
        }.getOrNull() ?: return finish(current, code, error, null, null)
        // Reading the wrapped intent is a binder call. Unreadable means the LPA has to resolve it.
        esimWork.execute {
            val wrapped = runCatching { wrappedIntentMethod?.invoke(resolution) as? Intent }.getOrNull()
            val details = runCatching {
                EsimResolution(wrapped?.getStringExtra(EXTRA_RESOLUTION_ACTION),
                    wrapped?.getIntExtra(EXTRA_RESOLVABLE_ERRORS, 0) ?: 0,
                    wrapped?.getBooleanExtra(EXTRA_CONFIRMATION_RETRIED, false) ?: false)
            }.getOrElse { EsimResolution(null) }
            main.post { finish(current, code, error, details, resolution) }
        }
    }

    private fun finish(current: EsimDownload, code: Int, error: Int, details: EsimResolution?, resolution: PendingIntent?) {
        if (download !== current) return
        val step = esimStep(code, error, details)
        current.step = step
        when (step) {
            EsimStep.WAIT_FOR_SIM -> current.accepted = SystemClock.elapsedRealtime()
            EsimStep.PLATFORM_RESOLUTION -> current.resolution = resolution
            // Nothing was installed: D.4 asks again with the field that needs attention.
            EsimStep.ASK_CONFIRMATION, EsimStep.WRONG_CONFIRMATION -> {
                askConfirmation = true
                confirmationError = if (step == EsimStep.ASK_CONFIRMATION) R.string.esim_confirmation_needed
                    else R.string.esim_confirmation_invalid
            }
            EsimStep.WRONG_CODE -> codeError = R.string.esim_code_invalid
            EsimStep.FAILED -> Unit
        }
        changed()
    }

    fun found(id: Int, found: List<EsimOffer>?) {
        if (finding != id) return
        finding = null
        offers = found?.takeIf { it.isNotEmpty() }
        if (offers == null) notice = R.string.esim_none
        changed()
    }
}

/** Typed text survives a page rebuild; errors clear as soon as the user edits the field. */
private fun WizardUi.esimField(label: Int, value: String, error: Int?, type: Int, secure: Boolean = false,
                               onChange: (String) -> Unit) = TakuTextField(context).apply {
    if (secure) this.secure = true
    setLabel(text(label))
    editText.inputType = type or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    editText.isSaveEnabled = false
    editText.filterTouchesWhenObscured = true
    editText.defaultFocusHighlightEnabled = false
    editText.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
    editText.importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO
    editText.imeOptions = EditorInfo.IME_ACTION_NEXT or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    editText.setText(value)
    setError(error?.let { text(it) })
    editText.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) {
            setError(null)
            onChange(s?.toString().orEmpty())
        }
    })
}

/** D.4. Back returns to 04; Set up later continues to 05. */
internal fun WizardUi.esimPage() {
    header(text(R.string.esim_title), text(R.string.esim_hint), firstContentY = 288)
    EsimSession.failed = false
    if (esimMode(context) != EsimMode.DIRECT) {
        group { row(text(R.string.esim_carrier), text(R.string.esim_carrier_hint)) }
        action(text(R.string.esim_add)) { startEsim() }
        secondary(text(R.string.esim_later), TakuButtonHierarchy.SECONDARY) { next() }
        return
    }
    val session = EsimSession
    // The codes are credentials: keep them out of screenshots and the recents thumbnail.
    activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    val redraw = { refresh() }
    session.listener = redraw
    onDispose {
        if (session.listener === redraw) session.listener = null
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
    session.notice?.let { message(text(it)); session.notice = null }

    group {
        val finding = session.finding != null
        // SM-DS discovery: a plan the carrier already assigned to this phone, no code needed.
        row(text(R.string.esim_carrier), text(if (finding) R.string.esim_finding else R.string.esim_carrier_hint),
            enabled = !finding, onClick = if (defaultListMethod == null) null else ({ findPlans() }))
        session.offers?.forEach { offer ->
            row(offer.carrier?.takeIf { it.isNotBlank() } ?: text(R.string.esim_plan), text(R.string.esim_offer)) {
                session.offers = null
                startDownload(offer.subscription)
            }
        }
    }
    lateinit var address: View
    lateinit var confirmation: View
    fun showFields() {
        val parsed = parseActivationCode(session.code, session.address) as? ActivationCode.Valid
        address.visibility = if (session.code.isNotBlank() && !isFullActivationCode(session.code)) View.VISIBLE else View.GONE
        confirmation.visibility = if (session.askConfirmation || parsed?.confirmationRequired == true) View.VISIBLE else View.GONE
    }
    val code = esimField(R.string.esim_code, session.code, session.codeError,
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD) {
        session.code = it
        session.codeError = null
        showFields()
    }
    code.editText.hint = text(R.string.esim_code_hint)
    body.addView(code, MATCH_PARENT, WRAP_CONTENT)
    address = esimField(R.string.esim_address, session.address, session.addressError,
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI) {
        session.address = it
        session.addressError = null
        showFields()
    }
    body.addView(address, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
    confirmation = esimField(R.string.esim_confirmation, session.confirmation, session.confirmationError,
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, secure = true) {
        session.confirmation = it
        session.confirmationError = null
    }
    body.addView(confirmation, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
    showFields()
    gap(12)
    // No in-tree QR decoder or setup-safe camera path: manual entry only (see README).
    note(text(R.string.esim_code_note))
    action(text(R.string.esim_add), enabled = session.finding == null) { submitCode() }
    secondary(text(R.string.esim_later), TakuButtonHierarchy.SECONDARY) {
        session.clear()
        next()
    }
}

private fun WizardUi.submitCode() {
    val session = EsimSession
    when (val parsed = parseActivationCode(session.code, session.address)) {
        is ActivationCode.Invalid -> {
            if (parsed.problem == CodeProblem.ADDRESS && !isFullActivationCode(session.code)) {
                session.addressError = R.string.esim_address_invalid
            } else session.codeError = R.string.esim_code_invalid
            refresh()
        }
        is ActivationCode.Valid -> {
            val needed = parsed.confirmationRequired || session.askConfirmation
            val confirmation = session.confirmation.trim()
            if (needed && !validConfirmationCode(confirmation)) {
                session.askConfirmation = true
                session.confirmationError = if (confirmation.isEmpty()) R.string.esim_confirmation_needed
                    else R.string.esim_confirmation_invalid
                return refresh()
            }
            val subscription = runCatching {
                DownloadableSubscription.Builder(parsed.encoded).apply {
                    if (needed) setConfirmationCode(confirmation)
                }.build()
            }.getOrElse {
                session.codeError = R.string.esim_code_invalid
                return refresh()
            }
            startDownload(subscription)
        }
    }
}

private fun WizardUi.startDownload(subscription: DownloadableSubscription) {
    val session = EsimSession
    val euicc = context.getSystemService(EuiccManager::class.java) ?: return esimFailed()
    val download = EsimDownload(session.request(), SystemClock.elapsedRealtime())
    session.download = download
    session.codeError = null; session.addressError = null; session.confirmationError = null
    val callback = runCatching { session.callback(context, download.id) }.getOrElse { return esimFailed() }
    esimWork.execute {
        // switchAfterDownload: the new profile becomes the active subscription without the LPA.
        val sent = runCatching { euicc.downloadSubscription(subscription, true, callback) }.isSuccess
        if (!sent) session.main.post {
            if (session.download !== download) return@post
            download.step = EsimStep.FAILED
            session.changed()
        }
    }
    activity.show(Page.ESIM_ACTIVATING)
}

private fun WizardUi.findPlans() {
    val session = EsimSession
    val method = defaultListMethod ?: return
    val euicc = context.getSystemService(EuiccManager::class.java) ?: return
    if (session.finding != null) return
    val id = session.request()
    session.finding = id
    session.offers = null
    val callback = runCatching { session.callback(context, id, find = true) }.getOrNull() ?: return session.found(id, null)
    esimWork.execute {
        val sent = runCatching { method.invoke(euicc, callback) }.isSuccess
        if (!sent) session.main.post { session.found(id, null) }
    }
    session.main.postDelayed({ session.found(id, null) }, ESIM_FIND_TIMEOUT_MS)
    refresh()
}

/** Fallback without the direct API: the LPA's own provisioning screen, as Lineage's wizard does. */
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

/** D.7. Set up later (or a tap outside) continues to date and time; Try again returns to D.4. */
private fun WizardUi.esimFailed() {
    if (!active) return
    EsimSession.failed = true
    val prompt = newDialog()
    prompt.setContent(text(R.string.esim_failed), text(R.string.esim_failed_hint), text(R.string.esim_later),
        text(R.string.esim_retry), Runnable {
            prompt.dismiss()
            if (active) activity.show(Page.ESIM)
        })
    fun later() {
        EsimSession.clear()
        if (active) next()
    }
    prompt.cancelButton.setOnClickListener {
        prompt.dismiss()
        later()
    }
    prompt.setCanceledOnTouchOutside(true)
    prompt.setOnCancelListener { later() }
    dialog(prompt)
}

/** The Figma D.5 bar: brand fill sweeping a gray track. There is no real progress to show. */
private class EsimProgress(context: Context, private val track: Int, private val fill: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clip = Path()
    var phase = REST
        set(value) { field = value; invalidate() }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val radius = h / 2
        clip.reset()
        clip.addRoundRect(0f, 0f, w, h, radius, radius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clip)
        paint.color = track
        canvas.drawRect(0f, 0f, w, h, paint)
        val part = w * PART
        val left = (w + part) * phase - part
        paint.color = fill
        canvas.drawRoundRect(left, 0f, left + part, h, radius, radius, paint)
        canvas.restore()
    }

    companion object {
        const val SWEEP_MS = 1_580L
        // Figma: 186 of 340dp. At rest the fill starts at the left edge.
        const val PART = 186f / 340f
        const val REST = PART / (1 + PART)
    }
}

/** D.5. Waits for the download result, then for the SIM; Cancel stops waiting and returns to D.4. */
internal fun WizardUi.esimActivatingPage() {
    val session = EsimSession
    header(text(R.string.esim_activating), text(R.string.esim_activating_hint), firstContentY = 288)
    group(bottomGap = 0) { row(text(R.string.esim_plan), text(R.string.esim_connecting)) }
    val bar = EsimProgress(context, TakuPalette.BLACK_A12, colors.accentsBrand).apply {
        contentDescription = text(R.string.esim_connecting)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    }
    body.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, dp(8)).apply {
        topMargin = dp(if (tallScreen) 110 else 40)
        marginStart = dp(12)
        marginEnd = dp(12)
    })
    motion.loop({ bar.phase = (it % EsimProgress.SWEEP_MS) / EsimProgress.SWEEP_MS.toFloat() }) {
        bar.phase = EsimProgress.REST
    }
    // An LPA download that was accepted can't be aborted through any platform API. Stop waiting
    // only stops the wizard from following it; if the carrier finishes, the plan shows up in
    // Settings and on 04.
    action(text(R.string.setup_cancel)) {
        confirm(text(R.string.esim_stop_title), text(R.string.esim_stop_hint), text(R.string.esim_stop),
            negative = text(R.string.esim_keep)) {
            session.download = null
            activity.show(Page.ESIM)
        }
    }

    val handler = Handler(Looper.getMainLooper())
    val opened = SystemClock.elapsedRealtime()
    var finished = false
    fun done(page: Page) {
        if (finished) return
        finished = true
        if (page == Page.ESIM_READY) session.clear()
        activity.show(page)
    }
    fun fail() {
        if (finished) return
        finished = true
        handler.removeCallbacksAndMessages(null)
        esimFailed()
    }
    fun deadline(): Long {
        val current = session.download
        // Without a download of ours (LPA fallback, or the process restarted) wait for the SIM only.
        return current?.accepted?.plus(ESIM_ACTIVATION_TIMEOUT_MS)
            ?: current?.started?.plus(ESIM_DOWNLOAD_TIMEOUT_MS)
            ?: (opened + ESIM_ACTIVATION_TIMEOUT_MS)
    }
    lateinit var timeout: Runnable
    fun schedule() {
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, maxOf(0L, deadline() - SystemClock.elapsedRealtime()))
    }
    timeout = Runnable { if (active && !finished) fail() }
    fun resolve(current: EsimDownload) {
        val sender = current.resolution?.intentSender
        current.resolution = null
        current.step = null
        // Last resort: the LPA asks for consent the wizard can't give for the user. Its result
        // still arrives through our callback; Back in the LPA returns to D.4.
        val callback = runCatching { session.callback(context, current.id) }.getOrNull()
        val fill = Intent().putExtra(EXTRA_RESOLUTION_CALLBACK, callback)
        current.started = SystemClock.elapsedRealtime()
        val started = sender != null && callback != null && activity.openSender(sender, fill) { code ->
            if (!active || session.download !== current) return@openSender
            if (code == Activity.RESULT_CANCELED && current.step == null) {
                session.download = null
                done(Page.ESIM)
            } else {
                current.started = SystemClock.elapsedRealtime()
                schedule()
            }
        }
        if (!started) fail()
    }
    fun follow() {
        if (!active || finished) return
        if (session.failed) return fail()
        val current = session.download ?: return
        when (current.step) {
            null, EsimStep.WAIT_FOR_SIM -> schedule()
            EsimStep.ASK_CONFIRMATION, EsimStep.WRONG_CONFIRMATION, EsimStep.WRONG_CODE -> {
                session.download = null
                done(Page.ESIM)
            }
            EsimStep.PLATFORM_RESOLUTION -> resolve(current)
            EsimStep.FAILED -> fail()
        }
    }
    fun check() {
        if (!active || finished) return
        simReads.execute {
            val ready = runCatching { simState(context) == Sim.READY }.getOrDefault(false)
            handler.post { if (active && ready) done(Page.ESIM_READY) }
        }
    }
    val poll = object : Runnable {
        override fun run() {
            check()
            handler.postDelayed(this, ESIM_POLL_MS)
        }
    }
    session.owner = this
    session.listener = ::follow
    onDispose {
        handler.removeCallbacksAndMessages(null)
        if (session.owner === this) {
            session.owner = null
            session.listener = null
        }
        // Leaving D.5 (Back, Set up later) stops following the download; recreation keeps it.
        val recreating = activity.isChangingConfigurations
        session.main.post { if (!recreating && session.owner == null) session.download = null }
    }
    schedule()
    // Not while Activity.show is still building this page: follow can navigate.
    handler.post(::follow)
    poll.run()
    observe(SIM_CHANGED, SubscriptionManager.ACTION_DEFAULT_SUBSCRIPTION_CHANGED,
        TelephonyManager.ACTION_MULTI_SIM_CONFIG_CHANGED) { check() }
}

/** D.6. */
internal fun WizardUi.esimReadyPage() {
    EsimSession.clear()
    header(text(R.string.esim_ready), text(R.string.esim_ready_hint), firstContentY = 288)
    group { row(text(R.string.esim_plan), text(R.string.esim_active)) }
    action(text(R.string.setup_continue)) { next() }
}

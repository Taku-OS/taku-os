// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.animation.ValueAnimator
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher

class SetupWizardActivity : Activity() {
    private var ui: WizardUi? = null
    private var leaving = false
    private var verifying = false
    private var result: ((Int) -> Unit)? = null

    private var resumed = false
    private var waitingForUnlock = false
    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // HOME can stay resumed under the keyguard. Recheck the real user state.
            if (intent.action == Intent.ACTION_USER_UNLOCKED && waitingForUnlock && resumed) advance(false)
        }
    }
    private var restored = false
    private var safeMode = false
    private var retainedOpening: Long? = null
    private val scaleListener = ValueAnimator.DurationScaleChangeListener { scale ->
        runOnUiThread { ui?.setMotionEnabled(scale > 0f && ValueAnimator.areAnimatorsEnabled()) }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean =
        ui?.finishGesture?.touch(event) == true || super.dispatchTouchEvent(event)

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
        ui?.finishGesture?.motion(event) == true || super.dispatchGenericMotionEvent(event)

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        ui?.finishGesture?.key(event) == true || super.dispatchKeyEvent(event)

    override fun onCreate(savedInstanceState: Bundle?) {
        installCrashRecorder()
        super.onCreate(savedInstanceState)
        restored = savedInstanceState != null
        // Android releases non-configuration instances before our first onResume.
        retainedOpening = lastNonConfigurationInstance as? Long
        // Register before the first read in onResume to avoid losing a concurrent unlock.
        registerReceiver(unlockReceiver, IntentFilter(Intent.ACTION_USER_UNLOCKED), RECEIVER_NOT_EXPORTED)
        ValueAnimator.registerDurationScaleChangeListener(scaleListener)
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) {
            ui?.back()
        }
    }

    // The first boot can refresh resource overlays after HOME gains focus. Carry only
    // the in-flight frame across that Activity replacement, never across a reboot.
    override fun onRetainNonConfigurationInstance(): Any? = ui?.welcome?.openingTime

    override fun onResume() {
        super.onResume()
        resumed = true
        advance(false)
        ui?.setMotionEnabled(ValueAnimator.areAnimatorsEnabled())
        ui?.visible(hasWindowFocus())
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        ui?.visible(resumed && hasFocus)
    }

    override fun onPause() {
        resumed = false
        ui?.visible(false)
        super.onPause()
    }

    override fun onDestroy() {
        unregisterReceiver(unlockReceiver)
        ValueAnimator.unregisterDurationScaleChangeListener(scaleListener)
        ui?.dispose()
        ui = null
        result = null
        // A recreated Activity keeps an unused credential handle for 11. Leaving setup revokes it.
        if (!isChangingConfigurations) releaseCredentialHandle(this)
        super.onDestroy()
    }

    internal fun complete(): Boolean {
        if (ui?.page == Page.READY) advance(true)
        return leaving
    }

    private fun advance(confirmed: Boolean) {
        if (leaving) return
        try {
            val system = AndroidSetup(this)
            val step = system.advance(confirmed)
            waitingForUnlock = step == SetupStep.WAIT_UNLOCK
            when (step) {
                SetupStep.WAIT_UNLOCK -> return
                SetupStep.FINISH -> {
                    verifying = false
                    if (ui == null && !safeMode) {
                        val saved = Settings.Secure.getString(contentResolver, PROGRESS)
                        val openingTime = when {
                            saved == Page.WELCOME.id -> retainedOpening
                            saved == null && !restored -> WelcomeFrame.BOOT_HANDOFF
                            else -> null
                        }
                        retainedOpening = null
                        when (val resume = resumeAfterFailures(Page.restore(saved, ::available), failures(), ::available)) {
                            is Resume.Show -> show(resume.page, openingTime.takeIf { resume.page.id == saved || saved == null })
                            Resume.Safe -> safeScreen(null)
                        }
                    }
                }
                SetupStep.VERIFY -> {
                    // Never accept a result code as proof or loop automatically on cancellation.
                    if (!system.canVerify()) {
                        // Only the Google verifier can lift factory reset protection. Without it,
                        // explain the state instead of offering a retry that can never succeed.
                        protectedScreen()
                        return
                    }
                    fallback(R.string.verification_required)
                    if (!verifying) {
                        verifying = true
                        system.openVerifier()
                    }
                }
                SetupStep.HOME -> {
                    leaving = true
                    runCatching { Settings.Secure.putString(contentResolver, PROGRESS, null) }
                    runCatching { Settings.Secure.putString(contentResolver, FAILURES, null) }
                    runCatching { Settings.Secure.putString(contentResolver, HISTORY, null) }
                    // Before unlock only the system FallbackHome may be visible to this process.
                    finishAndRemoveTask()
                    if (AndroidSetup.navigationStuck) {
                        android.os.Handler(mainLooper).postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 1500)
                    }
                }
                SetupStep.RETRY -> Toast.makeText(this, R.string.setup_retry, Toast.LENGTH_LONG).show()
            }
        } catch (failure: Throwable) {
            Log.e(TAG, "Could not advance setup", failure)
            leaving = false
            recordFailure(currentPage())
            fallback(R.string.setup_unavailable)
        }
    }

    // A broken layout or temporary service failure must not put the HOME process in a crash loop.
    private fun fallback(reason: Int) {
        ui?.dispose()
        ui = null
        if (verifying || reason == R.string.verification_required) {
            plainScreen(getString(reason), null, listOf(R.string.setup_retry_button to { verifying = false; advance(false) }))
            return
        }
        safeScreen(reason)
    }

    /**
     * The last-resort screen: framework widgets only, no motion, no design-system views, so it still
     * works when a page cannot. Finish setup goes through the normal completion checks (including
     * factory reset protection); everything skipped can be set later in Settings.
     */
    private fun safeScreen(reason: Int?) {
        ui?.dispose()
        ui = null
        safeMode = true
        val page = currentPage()
        val actions = mutableListOf<Pair<Int, () -> Unit>>()
        actions += R.string.setup_finish_now to { finishFromSafeScreen() }
        if (page != null && page != Page.READY) {
            val next = page.move(true, ::available)
            if (next != page) actions += R.string.setup_skip_step to { safeMode = false; show(next) }
        }
        actions += R.string.setup_retry_button to {
            safeMode = false
            runCatching { Settings.Secure.putString(contentResolver, FAILURES, null) }
            advance(false)
        }
        emergencyAction()?.let { actions += it }
        plainScreen(getString(R.string.setup_problem_title),
            getString(reason ?: R.string.setup_problem_body).let {
                if (reason == null) it else it + "\n\n" + getString(R.string.setup_problem_body)
            }, actions)
    }

    // Same path as the final page: both flags, then HOME is released. FRP and unlock still apply,
    // and a failure lands back here through advance's own fallback.
    private fun finishFromSafeScreen() = advance(true)

    private fun protectedScreen() {
        ui?.dispose()
        ui = null
        val actions = mutableListOf<Pair<Int, () -> Unit>>(R.string.setup_check_again to { advance(false) })
        emergencyAction()?.let { actions += it }
        plainScreen(getString(R.string.frp_title), getString(R.string.frp_body), actions)
    }

    private fun emergencyAction(): Pair<Int, () -> Unit>? {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_CALLING)) return null
        return R.string.setup_emergency to {
            if (!openSystem(Intent("com.android.phone.EmergencyDialer.DIAL")) { }) {
                Toast.makeText(this, R.string.setup_unavailable_action, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun plainScreen(title: String, body: String?, actions: List<Pair<Int, () -> Unit>>) {
        val pad = (24 * resources.displayMetrics.density).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad * 3, pad, pad)
        }
        column.addView(TextView(this).apply {
            text = title
            textSize = 24f
            isFocusable = true
            isAccessibilityHeading = true
        })
        if (body != null) column.addView(TextView(this).apply {
            text = body
            textSize = 16f
            setPadding(0, pad / 2, 0, pad)
        })
        actions.forEach { (label, action) ->
            column.addView(Button(this).apply {
                text = getString(label)
                filterTouchesWhenObscured = true
                setOnClickListener { action() }
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = pad / 3 })
        }
        setContentView(ScrollView(this).apply {
            // SetupTheme provides dark text over a dark launch drawable until a page paints.
            // Keep the recovery and protected-device screens independent of wizard artwork.
            setBackgroundResource(android.R.color.background_light)
            isFillViewport = true
            fitsSystemWindows = true
            addView(column)
        })
    }

    private fun currentPage(): Page? =
        ui?.page ?: runCatching { Settings.Secure.getString(contentResolver, PROGRESS) }.getOrNull()
            ?.let { id -> Page.entries.find { it.id == id } }

    private fun failures() =
        SetupFailures.decode(runCatching { Settings.Secure.getString(contentResolver, FAILURES) }.getOrNull())

    private fun recordFailure(page: Page?) {
        runCatching { Settings.Secure.putString(contentResolver, FAILURES, failures().record(page?.id ?: "").encode()) }
    }

    /** A crash outside the guarded paths (drawing, a click, an animator) still counts against its page. */
    private fun installCrashRecorder() {
        if (crashRecorderInstalled) return
        crashRecorderInstalled = true
        val app = applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, failure ->
            try {
                val resolver = app.contentResolver
                val saved = Settings.Secure.getString(resolver, PROGRESS)
                val recorded = SetupFailures.decode(Settings.Secure.getString(resolver, FAILURES)).record(saved ?: "")
                Settings.Secure.putString(resolver, FAILURES, recorded.encode())
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(thread, failure)
        }
    }

    private fun available(page: Page) = when (page) {
        Page.SIM -> shouldShowSim(this)
        Page.ESIM, Page.ESIM_ACTIVATING, Page.ESIM_READY -> canProvision(this)
        Page.RECOVERY_UPDATES -> supportsRecoveryUpdates()
        Page.NO_BIOMETRIC -> shouldConfirmLock(this)
        Page.BIOMETRIC -> shouldShowBiometrics(this)
        else -> true
    }

    internal fun move(forward: Boolean, reopenBackup: Boolean = false) {
        val page = ui?.page ?: return
        if (!forward) {
            // 08D: Back returns to the page the user actually came from.
            val history = history()
            val target = history.back(page, ::available)
            saveHistory(history)
            if (page != target) show(target, back = true, reopenBackup = reopenBackup)
            return
        }
        val target = page.move(true, ::available)
        if (page != target) show(target)
    }

    private fun history() =
        SetupHistory.decode(runCatching { Settings.Secure.getString(contentResolver, HISTORY) }.getOrNull())

    private fun saveHistory(history: SetupHistory) {
        runCatching { Settings.Secure.putString(contentResolver, HISTORY, history.encode()) }
    }

    internal fun show(page: Page, openingTime: Long? = null, back: Boolean = false,
                      reopenBackup: Boolean = false) {
        if (leaving || verifying) return
        safeMode = false
        val from = ui?.page
        if (!back && from != null && from != page) saveHistory(history().apply { forward(from, page) })
        try {
            val old = ui
            old?.dispose()
            val screen = WizardUi(this, page, old?.page, openingTime)
            ui = screen
            with(screen) {
                when (page) {
                    Page.WELCOME -> welcomePage()
                    Page.INFO -> infoPage()
                    Page.ACCESS -> accessPage()
                    Page.LANGUAGE -> languagePage()
                    Page.WIFI -> wifiPage(history().returningToBackup)
                    Page.SIM -> simPage()
                    Page.ESIM -> esimPage()
                    Page.ESIM_ACTIVATING -> esimActivatingPage()
                    Page.ESIM_READY -> esimReadyPage()
                    Page.TIME -> timePage()
                    Page.RESTORE -> restorePage(reopenBackup)
                    Page.LOCATION -> locationPage()
                    Page.DIAGNOSTICS -> diagnosticsPage()
                    Page.RECOVERY_UPDATES -> recoveryUpdatesPage()
                    Page.LOCK -> lockPage()
                    Page.NO_BIOMETRIC -> lockConfirmationPage()
                    Page.BIOMETRIC -> biometricPage()
                    Page.THEME -> themePage()
                    Page.NAVIGATION -> navigationPage()
                    Page.READY -> readyPage()
                }
            }
            screen.prepareMotion(old)
            setContentView(screen.root)
            screen.visible(resumed && hasWindowFocus())
            if (Settings.Secure.getString(contentResolver, PROGRESS) != page.id &&
                !Settings.Secure.putString(contentResolver, PROGRESS, page.id)) {
                screen.message(getString(R.string.setup_save_failed))
            }
            // A page that drew its first frame ends any failure streak of an earlier page.
            screen.root.post {
                val recorded = failures()
                if (recorded.page != null && recorded.page != page.id) {
                    runCatching { Settings.Secure.putString(contentResolver, FAILURES, recorded.cleared(recorded.page).encode()) }
                }
            }
        } catch (failure: Throwable) {
            Log.e(TAG, "Cannot render " + page.name, failure)
            recordFailure(page)
            fallback(R.string.setup_unavailable)
        }
    }

    @Suppress("DEPRECATION")
    internal fun openSystem(intent: Intent, callback: (Int) -> Unit): Boolean {
        if (result != null || leaving) return false
        val flags = PackageManager.MATCH_SYSTEM_ONLY or PackageManager.MATCH_DEFAULT_ONLY
        return try {
            val info = packageManager.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(flags.toLong()))
                ?.activityInfo ?: return false
            if (!info.exported || info.packageName == "android") return false
            val explicit = Intent(intent).setComponent(ComponentName(info.packageName, info.name))
            result = callback
            startActivityForResult(explicit, REQUEST)
            true
        } catch (failure: RuntimeException) {
            result = null
            Log.w(TAG, "System screen unavailable: " + failure.javaClass.simpleName)
            false
        }
    }

    /** A platform screen behind a PendingIntent (the eUICC resolution), with openSystem's single-result rule. */
    internal fun openSender(sender: IntentSender, fillIn: Intent, callback: (Int) -> Unit): Boolean {
        if (result != null || leaving) return false
        return try {
            result = callback
            startIntentSenderForResult(sender, REQUEST, fillIn, 0, 0, 0)
            true
        } catch (failure: Exception) {
            result = null
            Log.w(TAG, "System screen unavailable: " + failure.javaClass.simpleName)
            false
        }
    }

    @Deprecated("Activity result for a platform activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != REQUEST) return
        // Keep only the handle this wizard asked for and revoke any other, even without a callback.
        receiveCredentialHandle(this, data)
        val callback = result
        result = null
        callback?.invoke(resultCode)
    }

    private companion object {
        const val TAG = "TakuSetupWizard"
        const val PROGRESS = "taku_setup_step"
        const val FAILURES = "taku_setup_failures"
        const val HISTORY = "taku_setup_history"
        const val REQUEST = 591
        var crashRecorderInstalled = false
    }
}

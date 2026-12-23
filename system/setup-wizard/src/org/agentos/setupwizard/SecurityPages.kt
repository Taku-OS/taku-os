// SPDX-License-Identifier: Apache-2.0
// The pinned Settings picker still consumes DevicePolicyManager quality values.
// Only FingerprintManager exposes per-fingerprint status in the public SDK.
@file:Suppress("DEPRECATION")

package org.agentos.setupwizard

import android.app.Activity
import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.hardware.biometrics.BiometricManager
import android.hardware.fingerprint.FingerprintManager
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import org.agentos.design.TakuText

private const val SETTINGS_PACKAGE = "com.android.settings"
private const val RESTORE_BACKUP = "com.stevesoltys.seedvault.RESTORE_BACKUP"
private const val SETUP_LOCK = "com.android.settings.SETUP_LOCK_SCREEN"

private fun Context.canOpen(intent: Intent): Boolean {
    val flags = PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY
    val target = packageManager.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(flags.toLong()))
        ?.activityInfo ?: return false
    return target.exported && target.packageName == intent.`package` &&
        (target.permission == null || checkSelfPermission(target.permission) == PackageManager.PERMISSION_GRANTED)
}

internal fun WizardUi.restorePage() {
    val intent = Intent(RESTORE_BACKUP).setPackage("com.stevesoltys.seedvault")
    val available = context.canOpen(intent)
    header(text(R.string.security_data), text(if (available) R.string.security_restore_hint
        else R.string.security_restore_unavailable), firstContentY = 384)
    body.addView(dots("restore"))
    if (!available) {
        action(text(R.string.security_new)) { next() }
        return
    }
    action(text(R.string.security_restore)) {
        val opened = launch(intent) { result ->
            // Seedvault owns source selection, recovery codes, progress and errors.
            // RESULT_OK can also be a provisioning result. Never claim a backup was restored.
            if (result == Activity.RESULT_OK) next() else message(text(R.string.security_restore_return))
        }
        if (!opened) message(text(R.string.security_restore_unavailable))
    }
    secondary(text(R.string.security_new)) { next() }
}

private fun Context.hasScreenLock() = getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true

// Settings still takes LockPatternUtils.PASSWORD_TYPE_KEY in SetupChooseLockGeneric.
// The quality selects the UI. Settings handles policy, credential entry, confirmation and storage.
private fun Context.lockQuality() = getSystemService(DevicePolicyManager::class.java)
    ?.getPasswordQuality(null) ?: DevicePolicyManager.PASSWORD_QUALITY_UNSPECIFIED

private fun settingsIntent(action: String) = Intent(action).setPackage(SETTINGS_PACKAGE)
    .putExtra("firstRun", true)
    .putExtra("isSetupFlow", true)

private fun WizardUi.chooseLock(quality: Int) {
    val intent = settingsIntent(SETUP_LOCK).putExtra("lockscreen.password_type", quality)
    val target = if (context.canOpen(intent)) intent else settingsIntent(DevicePolicyManager.ACTION_SET_NEW_PASSWORD)
    val opened = launch(target) {
        // Settings has several non-standard return codes, including for skipping.
        if (context.hasScreenLock()) {
            next()
        } else {
            message(text(R.string.security_lock_incomplete))
            refresh()
        }
    }
    if (!opened) message(text(R.string.security_lock_unavailable))
}

internal fun WizardUi.lockPage() {
    if (context.hasScreenLock()) {
        header(text(R.string.security_locked), text(R.string.security_locked_hint))
        action(text(R.string.setup_continue)) { if (context.hasScreenLock()) next() else refresh() }
        return
    }

    lockChoices()
}

private fun WizardUi.lockChoices() {
    val minimum = context.lockQuality()
    val optional = minimum == DevicePolicyManager.PASSWORD_QUALITY_UNSPECIFIED
    val supported = context.packageManager.hasSystemFeature(PackageManager.FEATURE_SECURE_LOCK_SCREEN)
    header(text(R.string.security_protect), text(if (supported) R.string.security_lock_hint
        else R.string.security_lock_unavailable))
    if (supported) {
        group {
            row(text(R.string.security_pin), text(R.string.security_pin_hint),
                enabled = minimum <= DevicePolicyManager.PASSWORD_QUALITY_NUMERIC_COMPLEX) {
                chooseLock(DevicePolicyManager.PASSWORD_QUALITY_NUMERIC)
            }
            row(text(R.string.security_pattern), text(R.string.security_pattern_hint),
                enabled = minimum <= DevicePolicyManager.PASSWORD_QUALITY_SOMETHING) {
                chooseLock(DevicePolicyManager.PASSWORD_QUALITY_SOMETHING)
            }
            row(text(R.string.security_password), text(R.string.security_password_hint)) {
                chooseLock(DevicePolicyManager.PASSWORD_QUALITY_ALPHABETIC)
            }
        }
    }
    if (optional) {
        action(text(R.string.security_later)) {
            confirm(text(R.string.security_skip_lock), text(R.string.security_skip_warning),
                text(R.string.setup_skip), negative = text(R.string.setup_go_back)) {
                if (context.lockQuality() == DevicePolicyManager.PASSWORD_QUALITY_UNSPECIFIED) next()
                else refresh()
            }
        }
    } else {
        note(text(R.string.security_lock_required))
        if (!supported) action(text(R.string.setup_retry_button)) { refresh() }
    }
}

// Transient service failures retain the retry screen. Only a real device lock
// without an eligible sensor can produce the confirmation.
internal fun shouldConfirmLock(context: Context) =
    context.hasScreenLock() && context.biometrics() == null

internal fun WizardUi.lockConfirmationPage() {
    lockChoices()
    // The underlying lock picker is visual context only, including during dismissal.
    content.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    fun proceed() {
        if (!active) return
        if (context.hasScreenLock()) next() else activity.show(Page.LOCK)
    }
    val present = Runnable {
        if (!active) return@Runnable
        if (!shouldConfirmLock(context)) return@Runnable proceed()
        val prompt = newDialog()
        prompt.setContent(text(R.string.lock_confirmed), text(R.string.lock_without_biometrics),
            "", text(R.string.setup_continue), Runnable {
                prompt.dismiss()
                proceed()
            })
        prompt.cancelButton.visibility = View.GONE
        prompt.setOnCancelListener { proceed() }
        dialog(prompt)
    }
    root.post(present)
    onDispose { root.removeCallbacks(present) }
}

private fun Context.biometrics(): Biometrics? = try {
    readBiometrics()
} catch (error: RuntimeException) {
    // Page availability is queried outside rendering as well, e.g. from the Home back handler.
    Log.w("TakuSetupWizard", "Biometric service unavailable: " + error.javaClass.simpleName)
    Biometrics.Unavailable
}

private fun Context.readBiometrics(): Biometrics? {
    val keyguard = getSystemService(KeyguardManager::class.java) ?: return Biometrics.Unavailable
    if (!keyguard.isDeviceSecure) return null
    val disabled = getSystemService(DevicePolicyManager::class.java)?.getKeyguardDisabledFeatures(null) ?: 0
    val fingerprint = packageManager.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT) &&
        disabled and DevicePolicyManager.KEYGUARD_DISABLE_FINGERPRINT == 0
    val face = packageManager.hasSystemFeature(PackageManager.FEATURE_FACE) &&
        disabled and DevicePolicyManager.KEYGUARD_DISABLE_FACE == 0
    if (!fingerprint && !face) return null
    val status = getSystemService(BiometricManager::class.java)
        ?.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK)
    val step = biometricStep(fingerprint, face, status)
    if (step is Biometrics.Sensors && fingerprint &&
        getSystemService(FingerprintManager::class.java)?.isHardwareDetected != true) {
        return if (face) step.copy(fingerprint = false) else Biometrics.Unavailable
    }
    return step
}

internal fun shouldShowBiometrics(context: Context): Boolean = context.biometrics() != null

private fun Context.hasFingerprint(): Boolean = runCatching {
    getSystemService(FingerprintManager::class.java)?.hasEnrolledFingerprints() == true
}.getOrDefault(false)

private fun WizardUi.enroll(intent: Intent, initialFingerprint: Boolean = false) {
    val opened = launch(intent) { result ->
        // Settings already displayed 11.4. Avoid a second confirmation on returning to the wizard.
        val state = context.biometrics()
        if (initialFingerprint && canLeaveFingerprintSetup(result, state, context.hasFingerprint())) {
            next()
        } else {
            if ((state as? Biometrics.Sensors)?.ready != true) message(text(R.string.security_enrollment_incomplete))
            refresh()
        }
    }
    if (!opened) message(text(R.string.security_enrollment_unavailable))
}

internal fun WizardUi.biometricPage() {
    val state = context.biometrics()
    if (state !is Biometrics.Sensors) {
        header(text(R.string.security_biometric), text(R.string.security_enrollment_unavailable))
        if (state == Biometrics.Unavailable) {
            action(text(R.string.setup_retry_button)) { refresh() }
            secondary(text(R.string.security_no_thanks)) { next() }
        } else {
            action(text(R.string.setup_continue)) { next() }
        }
        return
    }
    if (state.ready) {
        val fingerprintReady = state.fingerprint && context.hasFingerprint()
        // On multi-sensor devices the public SDK cannot confirm face enrollment independently.
        val title = when {
            fingerprintReady -> R.string.security_fingerprint_added
            state.face && !context.packageManager.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT) ->
                R.string.security_face_added
            else -> R.string.security_biometric_ready
        }
        header(text(title), text(R.string.security_ready_hint))
        gap(24)
        body.addView(ImageView(context).apply { setImageResource(R.drawable.security_done) },
            LinearLayout.LayoutParams(dp(204), dp(204)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        action(text(R.string.setup_continue)) { next() }
        if (fingerprintReady) {
            val more = settingsIntent(Settings.ACTION_FINGERPRINT_ENROLL)
            if (context.canOpen(more)) secondary(text(R.string.security_another)) { enroll(more) }
        }
        return
    }

    val title = when {
        state.fingerprint && state.face -> R.string.security_biometric
        state.fingerprint -> R.string.security_fingerprint
        else -> R.string.security_face
    }
    val fingerprintOnly = state.fingerprint && !state.face
    header(text(title), text(R.string.security_enrollment_hint), firstContentY = if (fingerprintOnly) 324 else 302)
    if (!tallScreen) gap(24)
    val diameter = dp(if (state.fingerprint) 196 else 246)
    val track = FrameLayout(context).apply {
        setBackgroundResource(R.drawable.security_track)
        if (state.fingerprint) {
            addView(dots("fingerprint"), FrameLayout.LayoutParams(dp(96), dp(96), Gravity.CENTER))
        } else {
            addView(FacePortrait(context),
                FrameLayout.LayoutParams(dp(180), dp(180), Gravity.CENTER))
        }
    }
    body.addView(track, LinearLayout.LayoutParams(diameter, diameter).apply { gravity = Gravity.CENTER_HORIZONTAL })
    if (fingerprintOnly) {
        gap(if (tallScreen) 70 else 24)
        body.addView(label(text(R.string.security_fingerprint_local), TakuText.LABEL_16_TALL))
        gap(12)
        note(text(R.string.security_fingerprint_privacy))
    } else {
        gap(24)
        note(text(R.string.security_biometric_privacy))
    }
    // Fingerprint consent is collected once by the Settings introduction, after lock verification.
    action(text(if (state.fingerprint) R.string.setup_continue else R.string.security_agree)) {
        // Settings confirms the existing credential and obtains the enrollment token itself.
        // On dual-sensor devices it owns the ordering and the vendor face-during-setup policy.
        val intent = if (!state.fingerprint && context.packageManager.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT)) {
            settingsIntent("android.settings.FACE_ENROLL")
        } else {
            settingsIntent(Settings.ACTION_BIOMETRIC_ENROLL)
                .putExtra("fingerprint_enrollment_only", !state.face)
        }
        enroll(intent, initialFingerprint = state.fingerprint)
    }
    secondary(text(R.string.security_no_thanks)) { next() }
}

// The handoff’s face.json consists of 17 centered rows on a 7-unit grid.
private class FacePortrait(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff191b1e.toInt() }
    private val counts = intArrayOf(5, 7, 9, 9, 9, 9, 9, 7, 7, 3, 9, 13, 15, 17, 17, 17, 17)
    private val lowerRadii = floatArrayOf(2.94f, 2.94f, 2.59f, 2.19f, 1.79f, 1.38f, 0.98f)

    override fun onDraw(canvas: Canvas) {
        canvas.scale(width / 180f, height / 180f)
        counts.forEachIndexed { row, count ->
            val y = (if (row < 10) 27f else 41f) + 7 * row
            val radius = if (row < 10) 2.88f else lowerRadii[row - 10]
            repeat(count) { index ->
                canvas.drawCircle(90f + (index - count / 2) * 7, y, radius, paint)
            }
        }
    }
}

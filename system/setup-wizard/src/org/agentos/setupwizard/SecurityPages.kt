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
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import org.agentos.design.TakuButtonHierarchy
import org.agentos.design.TakuText

private const val SETTINGS_PACKAGE = "com.android.settings"
private const val RESTORE_BACKUP = "com.stevesoltys.seedvault.RESTORE_BACKUP"
private const val SETUP_LOCK = "com.android.settings.SETUP_LOCK_SCREEN"
private const val FACE_ENROLL = "android.settings.FACE_ENROLL"
// ChooseLockSettingsHelper.EXTRA_KEY_REQUEST_GK_PW_HANDLE and EXTRA_KEY_GK_PW_HANDLE in Settings.
private const val EXTRA_REQUEST_GK_PW_HANDLE = "request_gk_pw_handle"
private const val EXTRA_GK_PW_HANDLE = "gk_pw_handle"
// TakuFingerprintGate honors these only after it verified this platform-signed wizard as the
// caller of BiometricEnrollActivity during initial setup. They never grant enrollment.
private const val FINGERPRINT_CONSENT = "org.agentos.setupwizard.extra.FINGERPRINT_CONSENT"
private const val FACE_CONSENT = "org.agentos.setupwizard.extra.FACE_CONSENT"
// face.json track.color. The design system has no token for this gray.
private const val FACE_TRACK = 0xffa8b3c0.toInt()

// One lock step per wizard process. It survives Activity recreation, never process death.
private val credentialHandle = CredentialHandle(SystemClock::elapsedRealtime)

private fun Context.revokeHandle(value: Long) {
    try {
        // Hidden API: the development APK builds against the public android.jar.
        val utils = Class.forName("com.android.internal.widget.LockPatternUtils")
        utils.getMethod("removeGatekeeperPasswordHandle", Long::class.javaPrimitiveType)
            .invoke(utils.getConstructor(Context::class.java).newInstance(this), value)
    } catch (error: ReflectiveOperationException) {
        Log.w("TakuSetupWizard", "Credential handle not revoked: " + error.javaClass.simpleName)
    } catch (error: RuntimeException) {
        // LockSettingsService also drops the handle 10 minutes after it was created.
        Log.w("TakuSetupWizard", "Credential handle not revoked: " + error.javaClass.simpleName)
    }
}

/** Every system screen result passes here first, also after the Activity was recreated. */
internal fun receiveCredentialHandle(context: Context, data: Intent?) {
    val value = runCatching {
        data?.takeIf { it.hasExtra(EXTRA_GK_PW_HANDLE) }?.getLongExtra(EXTRA_GK_PW_HANDLE, 0L)
    }.getOrNull()
    credentialHandle.receive(value, context.hasScreenLock()) { context.revokeHandle(it) }
}

/** Skip, completion or leaving setup: revoke a handle that no enrollment consumed. */
internal fun releaseCredentialHandle(context: Context) =
    credentialHandle.release { context.revokeHandle(it) }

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
    fun restore() {
        val opened = launch(intent) { result ->
            // Seedvault owns source selection, recovery codes, progress and errors.
            // RESULT_OK can also be a provisioning result. Never claim a backup was restored.
            // A plain Back from Seedvault just returns to 06; only a failed attempt says so.
            when (result) {
                Activity.RESULT_OK -> next()
                Activity.RESULT_CANCELED -> Unit
                // 06.3: the chosen source needs Wi-Fi. Show 03 with "Return to backup".
                SEEDVAULT_NEEDS_WIFI -> {
                    BackupWifi.active = true
                    activity.show(Page.WIFI)
                }
                else -> message(text(R.string.security_restore_return))
            }
        }
        if (!opened) message(text(R.string.security_restore_unavailable))
    }
    // Coming back from 03 in backup mode reopens Seedvault directly (design "returnBackup").
    BackupWifi.active = false
    if (BackupWifi.reopen) {
        BackupWifi.reopen = false
        root.post { if (active) restore() }
    }
    action(text(R.string.security_restore)) { restore() }
    secondary(text(R.string.security_new)) { next() }
}

// system/seedvault README: RESTORE_BACKUP finishes with RESULT_FIRST_USER + 100 and
// org.agentos.setupwizard.extra.NEEDS_WIFI when the chosen source needs a network.
private const val SEEDVAULT_NEEDS_WIFI = Activity.RESULT_FIRST_USER + 100

/** 06.3: Wi-Fi opened from the backup page, in this process only. */
internal object BackupWifi {
    var active = false
    var reopen = false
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
    val native = context.canOpen(intent)
    val target = if (native) intent else settingsIntent(DevicePolicyManager.ACTION_SET_NEW_PASSWORD)
    // As BiometricEnrollActivity does, ask the lock picker for the gatekeeper password handle of
    // the credential it just verified, so 11 and D.8 need no second entry. Settings creates it
    // only after saving the lock. The ACTION_SET_NEW_PASSWORD fallback would start its own
    // enrollment with a handle, so it never asks.
    val withHandle = native && context.mayEnrollBiometrics()
    if (withHandle) {
        target.putExtra(EXTRA_REQUEST_GK_PW_HANDLE, true)
        credentialHandle.expect()
    }
    val opened = launch(target) {
        // Settings has several non-standard return codes, including for skipping.
        if (context.hasScreenLock()) {
            next()
        } else {
            message(text(R.string.security_lock_incomplete))
            refresh()
        }
    }
    if (!opened) {
        credentialHandle.cancelRequest()
        message(text(R.string.security_lock_unavailable))
    }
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
    // 09: the design asks for a lock "before you add a fingerprint"; without a sensor that would be untrue.
    val lockHint = when {
        !supported -> R.string.security_lock_unavailable
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT) -> R.string.security_lock_hint
        else -> R.string.security_lock_hint_plain
    }
    header(text(R.string.security_protect), text(lockHint))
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
            // 09.1 names the biometric this phone actually has.
            val warning = if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_FACE))
                R.string.security_skip_warning_face else R.string.security_skip_warning
            confirm(text(R.string.security_skip_lock), text(warning),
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
        // No biometric step follows D.3.
        releaseCredentialHandle(context)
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

// Before a lock exists, readBiometrics() can't tell. Only the hardware and admin policy decide
// whether a credential handle could be used after 09.
private fun Context.mayEnrollBiometrics(): Boolean = runCatching {
    val disabled = getSystemService(DevicePolicyManager::class.java)?.getKeyguardDisabledFeatures(null) ?: 0
    packageManager.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT) &&
        disabled and DevicePolicyManager.KEYGUARD_DISABLE_FINGERPRINT == 0 ||
        packageManager.hasSystemFeature(PackageManager.FEATURE_FACE) &&
        disabled and DevicePolicyManager.KEYGUARD_DISABLE_FACE == 0
}.getOrDefault(false)

private fun Context.hasFingerprint(): Boolean = runCatching {
    getSystemService(FingerprintManager::class.java)?.hasEnrolledFingerprints() == true
}.getOrDefault(false)

private fun WizardUi.leaveBiometrics() {
    releaseCredentialHandle(context)
    next()
}

private fun WizardUi.enroll(intent: Intent) {
    val opened = launch(intent) {
        if ((context.biometrics() as? Biometrics.Sensors)?.ready != true) {
            message(text(R.string.security_enrollment_incomplete))
        }
        refresh()
    }
    if (!opened) message(text(R.string.security_enrollment_unavailable))
}

/**
 * Starts enrollment after the consent on 11 or D.8. BiometricEnrollActivity takes ownership of
 * the handle and removes it when it finishes. FACE_ENROLL leaves removal to its caller, so that
 * route only borrows it and this wizard revokes it when leaving the step.
 */
private fun WizardUi.enrollAfterConsent(intent: Intent, fingerprint: Boolean, borrow: Boolean) {
    val remove = { value: Long -> context.revokeHandle(value) }
    val handle = if (borrow) credentialHandle.peek(remove) else credentialHandle.take(remove)
    // Without a fresh handle Settings asks for the screen lock first, the native fallback.
    if (handle != null) intent.putExtra(EXTRA_GK_PW_HANDLE, handle)
    val opened = launch(intent) { result ->
        // Settings already displayed 11.4 or D.10. Avoid a second confirmation on returning.
        val state = context.biometrics()
        val done = if (fingerprint) {
            canLeaveFingerprintSetup(result, state, context.hasFingerprint())
        } else {
            result == RESULT_SKIP || result == RESULT_FINISHED && state is Biometrics.Sensors &&
                state.ready && state.face && !state.fingerprint
        }
        if (done) {
            leaveBiometrics()
        } else {
            if ((state as? Biometrics.Sensors)?.ready != true) message(text(R.string.security_enrollment_incomplete))
            refresh()
        }
    }
    if (!opened) {
        if (handle != null && !borrow) remove(handle)
        message(text(R.string.security_enrollment_unavailable))
    }
}

internal fun WizardUi.biometricPage() {
    val state = context.biometrics()
    if (state !is Biometrics.Sensors) {
        header(text(R.string.security_biometric), text(R.string.security_enrollment_unavailable))
        if (state == Biometrics.Unavailable) {
            action(text(R.string.setup_retry_button)) { refresh() }
            secondary(text(R.string.security_no_thanks)) { leaveBiometrics() }
        } else {
            action(text(R.string.setup_continue)) { leaveBiometrics() }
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
        header(text(title), text(if (fingerprintReady) R.string.security_fingerprint_ready_hint else R.string.security_ready_hint))
        gap(24)
        body.addView(ImageView(context).apply { setImageResource(R.drawable.security_done) },
            LinearLayout.LayoutParams(dp(204), dp(204)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        action(text(R.string.setup_continue)) { leaveBiometrics() }
        if (fingerprintReady) {
            // 11.4 Add another: the same Taku enrollment path as the first fingerprint (consent was given on 11).
            val more = settingsIntent(Settings.ACTION_BIOMETRIC_ENROLL)
                .putExtra("fingerprint_enrollment_only", true)
                .putExtra(FINGERPRINT_CONSENT, true)
            if (context.canOpen(more)) secondary(text(R.string.security_another)) {
                enrollAfterConsent(more, fingerprint = true, borrow = false)
            }
        }
        return
    }
    if (state.fingerprint) fingerprintConsent(state.face) else faceConsent()
}

// 11. Consent is collected here, once. Settings then skips its own introduction for this
// verified wizard if, and only if, it holds the native handle and no consent rule needs its page.
private fun WizardUi.fingerprintConsent(face: Boolean) {
    header(text(R.string.security_fingerprint), text(R.string.security_fingerprint_hint), firstContentY = 324)
    if (!tallScreen) gap(24)
    val track = FrameLayout(context).apply {
        setBackgroundResource(R.drawable.security_track)
        addView(dots("fingerprint"), FrameLayout.LayoutParams(dp(96), dp(96), Gravity.CENTER))
    }
    body.addView(track, LinearLayout.LayoutParams(dp(196), dp(196)).apply { gravity = Gravity.CENTER_HORIZONTAL })
    gap(if (tallScreen) 70 else 24)
    body.addView(label(text(R.string.security_fingerprint_local), TakuText.LABEL_16_TALL))
    gap(12)
    note(text(R.string.security_fingerprint_privacy))
    action(text(R.string.security_agree)) {
        // On two-sensor devices Settings continues with face (D.8 to D.11) in the same session.
        val intent = settingsIntent(Settings.ACTION_BIOMETRIC_ENROLL)
            .putExtra("fingerprint_enrollment_only", !face)
            .putExtra(FINGERPRINT_CONSENT, true)
        enrollAfterConsent(intent, fingerprint = true, borrow = false)
    }
    secondary(text(R.string.security_no_thanks)) { leaveBiometrics() }
}

// D.8 on a device whose only usable biometric is face. Settings shows D.9 to D.11.
private fun WizardUi.faceConsent() {
    header(text(R.string.security_face), text(R.string.security_face_hint), firstContentY = 302)
    if (!tallScreen) gap(24)
    body.addView(FacePortrait(context, colors.labelsSolid),
        LinearLayout.LayoutParams(dp(246), dp(246)).apply { gravity = Gravity.CENTER_HORIZONTAL })
    gap(24)
    note(text(R.string.security_face_privacy))
    action(text(R.string.security_face_setup)) {
        // An unusable fingerprint sensor (admin policy, no hardware) would come first in the
        // biometric dispatcher. FACE_ENROLL goes straight to face with the stock screens.
        if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT)) {
            enrollAfterConsent(settingsIntent(FACE_ENROLL), fingerprint = false, borrow = true)
        } else {
            enrollAfterConsent(settingsIntent(Settings.ACTION_BIOMETRIC_ENROLL).putExtra(FACE_CONSENT, true),
                fingerprint = false, borrow = false)
        }
    }
    secondary(text(R.string.security_no_thanks), TakuButtonHierarchy.SECONDARY) { leaveBiometrics() }
}

// BiometricEnrollBase.RESULT_FINISHED and RESULT_SKIP in the pinned Settings.
private const val RESULT_FINISHED = Activity.RESULT_FIRST_USER
private const val RESULT_SKIP = Activity.RESULT_FIRST_USER + 1

// face.json: 17 centered rows on a 7-unit grid in a 180-unit portrait, inside a 246-unit frame
// with a 121.5-unit track. The handoff ink #191B1E is drawn with the solid label token.
private class FacePortrait(context: Context, private val ink: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val counts = intArrayOf(5, 7, 9, 9, 9, 9, 9, 7, 7, 3, 9, 13, 15, 17, 17, 17, 17)
    private val lowerRadii = floatArrayOf(2.94f, 2.94f, 2.59f, 2.19f, 1.79f, 1.38f, 0.98f)

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: Canvas) {
        canvas.scale(width / 246f, height / 246f)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3f
        paint.color = FACE_TRACK
        canvas.drawCircle(123f, 123f, 121.5f, paint)
        paint.style = Paint.Style.FILL
        paint.color = ink
        canvas.translate(33f, 33f)
        counts.forEachIndexed { row, count ->
            val y = (if (row < 10) 27f else 41f) + 7 * row
            val radius = if (row < 10) 2.88f else lowerRadii[row - 10]
            repeat(count) { index ->
                canvas.drawCircle(90f + (index - count / 2) * 7, y, radius, paint)
            }
        }
    }
}

package org.taku.vault

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Bundle
import android.os.CancellationSignal
import android.service.autofill.Dataset
import android.view.WindowManager
import android.view.autofill.AutofillId
import android.view.autofill.AutofillManager
import android.view.autofill.AutofillValue

/**
 * Opens when the user picks a Taku Vault suggestion in the Autofill dropdown. The suggestion
 * itself held no values: this FLAG_SECURE screen asks [VaultStore] for them and hands them back to
 * Android Autofill. Cards and items with "Require Biometric" are released only after
 * BiometricPrompt (strong biometric or the screen lock) succeeds; without a screen lock they are
 * not filled at all. Only the nonce comes from the Intent; the item, its fields and the
 * destination are the ones the Vault recorded when it made the suggestion.
 */
class VaultAutofillAuthActivity : Activity() {
    private var nonce = ""
    private var done = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setHideOverlayWindows(true)
        nonce = intent.getStringExtra(EXTRA_NONCE).orEmpty()
        val store = VaultStore.get(this)
        val request = store.autofillRequest(nonce) ?: return finishWith(null)
        if (!request.requireVerification) return release(store, request, verified = false)
        if (getSystemService(KeyguardManager::class.java)?.isDeviceSecure != true) {
            // Fail closed: a check that cannot run is not a passed check.
            return finishWith(null)
        }
        BiometricPrompt.Builder(this)
            .setTitle(getString(R.string.vault_autofill_verify_title, listOf(request.label, request.maskedHint).filter { it.isNotEmpty() }.joinToString(" · ")))
            .setSubtitle(getString(R.string.vault_autofill_verify_subtitle, request.destination))
            .setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
            .build()
            .authenticate(
                CancellationSignal(),
                mainExecutor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        release(store, request, verified = true)
                    }
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        finishWith(null)
                    }
                },
            )
    }

    private fun release(store: VaultStore, request: VaultStore.AutofillRequest, verified: Boolean) {
        val values = runCatching { store.completeAutofill(nonce, verified) }.getOrNull() ?: return finishWith(null)
        val dataset = Dataset.Builder()
        var any = false
        for ((field, target) in request.targets) {
            val value = values[field] ?: continue
            dataset.setValue(target as AutofillId, AutofillValue.forText(value))
            any = true
        }
        finishWith(if (any) dataset.build() else null)
    }

    private fun finishWith(dataset: Dataset?) {
        if (done) return
        done = true
        if (dataset == null) {
            VaultStore.get(this).cancelAutofill(nonce)
            setResult(RESULT_CANCELED)
        } else {
            setResult(RESULT_OK, Intent().putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT, dataset))
        }
        finish()
    }

    override fun onDestroy() {
        // Leaving the screen any other way spends the suggestion without filling anything.
        if (!done && isFinishing) finishWith(null)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_NONCE = "nonce"
    }
}

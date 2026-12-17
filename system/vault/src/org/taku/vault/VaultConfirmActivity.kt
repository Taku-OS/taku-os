package org.taku.vault

import android.app.Activity
import android.app.KeyguardManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Bundle
import android.os.CancellationSignal
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import org.agentos.design.TakuButtonHierarchy
import org.agentos.design.TakuButtonSize
import org.agentos.design.TakuRadius
import org.agentos.design.TakuShapes
import org.agentos.design.TakuSpace
import org.agentos.design.TakuText

/**
 * FLAG_SECURE confirmation for requests only the user may approve: fills of items that require
 * biometric verification, and agent or shell requests that loosen protection, add an item or
 * delete one. It shows only what [VaultStore] holds for the confirmation id, so nothing the
 * caller puts in an Intent can change what the user sees. With `requireBiometric` it approves
 * only after BiometricPrompt (strong biometric or device credential) succeeds; leaving the
 * screen without approving declines.
 */
class VaultConfirmActivity : Activity() {
    private var decided = false
    private var confirmationId: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        // Another app's overlay could cover the title and lines with its own text and steer the
        // tap onto Approve: hide overlays while this screen is up, and refuse covered touches.
        window.setHideOverlayWindows(true)

        val store = VaultStore.get(this)
        confirmationId = intent.getStringExtra(EXTRA_CONFIRMATION_ID).orEmpty()
        val pending = store.pendingConfirmation(confirmationId)
        if (pending == null) {
            decided = true
            finish()
            return
        }
        val style = VaultStyle(this)
        val colors = style.colors

        val backdrop = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM
            val margin = style.dp(TakuSpace.STANDARD)
            setPadding(margin, margin, margin, style.dp(TakuSpace.SECTION))
        }

        // Drawn like the design system's dialog card (TakuDialog), kept in this activity so the
        // confirmation's window, overlay and touch protections stay as they are.
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = TakuShapes.fill(
                this@VaultConfirmActivity,
                style.overlaySurface(),
                TakuRadius.SHEETS,
            )
            val pad = style.dp(TakuSpace.SECTION)
            setPadding(pad, pad, pad, pad)
        }
        card.addView(style.text(pending.title, TakuText.LABEL_18_TALL).apply {
            isAccessibilityHeading = true
            setPadding(0, 0, 0, style.dp(TakuSpace.REGULAR))
        })
        for ((label, value) in pending.lines) {
            card.addView(style.text(label, TakuText.CAPTION_12_COMPACT, colors.labelsSecondary))
            card.addView(style.text(value, TakuText.BODY_16_24).apply {
                setPadding(0, style.dp(TakuSpace.EXTRA_TIGHT), 0, style.dp(TakuSpace.SMALL))
            })
        }

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, style.dp(TakuSpace.STANDARD), 0, 0)
        }
        val deny = style.button(getString(R.string.vault_confirm_deny), TakuButtonHierarchy.SECONDARY, TakuButtonSize.COMFORTABLE).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = style.dp(TakuSpace.SMALL)
            }
            setOnClickListener { decide(false) }
        }.also(::refuseObscuredTouches)
        val approve = style.button(getString(R.string.vault_confirm_approve), TakuButtonHierarchy.PRIMARY, TakuButtonSize.COMFORTABLE).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f)
            setOnClickListener {
                if (!pending.requireBiometric) {
                    decide(true)
                    return@setOnClickListener
                }
                val km = getSystemService(KeyguardManager::class.java)
                if (km?.isDeviceSecure != true) {
                    // Fail closed: a check that cannot run is not a passed check.
                    decide(false)
                    return@setOnClickListener
                }
                BiometricPrompt.Builder(this@VaultConfirmActivity)
                    .setTitle(pending.title)
                    .setAllowedAuthenticators(
                        BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
                    )
                    .build()
                    .authenticate(
                        CancellationSignal(),
                        mainExecutor,
                        object : BiometricPrompt.AuthenticationCallback() {
                            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                                decide(true)
                            }
                            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                                decide(false)
                            }
                        },
                    )
            }
        }.also(::refuseObscuredTouches)
        actions.addView(deny)
        actions.addView(approve)
        card.addView(actions)
        backdrop.addView(card)
        setContentView(backdrop)
    }

    /** Drops touches that reach [button] through or beside another window drawn over this one. */
    private fun refuseObscuredTouches(button: View) {
        button.filterTouchesWhenObscured = true
        button.setOnTouchListener { _, event ->
            event.flags and (MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED) != 0
        }
    }

    private fun decide(approved: Boolean) {
        if (decided) return
        decided = true
        VaultStore.get(this).decideConfirmation(confirmationId, approved)
        finish()
    }

    override fun onDestroy() {
        // Leaving the screen any other way is a refusal.
        if (!decided && isFinishing) decide(false)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_CONFIRMATION_ID = "confirmationId"
    }
}

package org.taku.vault

import android.app.Activity
import android.app.KeyguardManager
import android.graphics.Color
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Bundle
import android.os.CancellationSignal
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView

/**
 * FLAG_SECURE native bottom-card confirmation + BiometricPrompt activity for high-trust
 * Vault fills (`requireBiometric = true`).
 */
class VaultConfirmActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

        val style = VaultStyle(this)
        val label = intent.getStringExtra("label").orEmpty()
        val hint = intent.getStringExtra("maskedHint").orEmpty()
        val target = intent.getStringExtra("targetOriginOrPkg").orEmpty()
        val fields = intent.getStringArrayExtra("fields")?.toList().orEmpty()
        val requireBiometric = intent.getBooleanExtra("requireBiometric", false)
        val canAlwaysAllow = intent.getBooleanExtra("canAlwaysAllow", false)

        val backdrop = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM
            setPadding(style.dp(16), style.dp(16), style.dp(16), style.dp(24))
        }

        val card = style.cardContainer(20)
        card.addView(TextView(this).apply {
            text = getString(R.string.vault_confirm_title)
            setTextColor(style.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = style.headingFont
        })
        card.addView(TextView(this).apply {
            text = "Destination: $target"
            setTextColor(style.accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = style.mediumFont
            setPadding(0, style.dp(6), 0, style.dp(10))
        })
        card.addView(TextView(this).apply {
            text = "$label · $hint"
            setTextColor(style.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = style.mediumFont
        })
        card.addView(TextView(this).apply {
            text = "Fields: ${fields.joinToString(", ")}"
            setTextColor(style.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, style.dp(4), 0, style.dp(12))
        })

        var alwaysAllowCheck: CheckBox? = null
        if (canAlwaysAllow) {
            alwaysAllowCheck = CheckBox(this).apply {
                text = getString(R.string.vault_confirm_always_site)
                setTextColor(style.ink)
            }
            card.addView(alwaysAllowCheck)
        }

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, style.dp(14), 0, 0)
        }
        val deny = style.pill(getString(R.string.vault_confirm_deny), style.chipBg, style.ink, textSizeSp = 14f, padH = 16, padV = 11).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = style.dp(10)
            }
            setOnClickListener {
                setResult(RESULT_CANCELED)
                finish()
            }
        }
        val approve = style.pill(getString(R.string.vault_confirm_approve), style.accent, Color.WHITE, textSizeSp = 14f, padH = 16, padV = 11).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f)
            setOnClickListener {
                val finishApproved = {
                    val data = android.content.Intent()
                        .putExtra("approved", true)
                        .putExtra("alwaysAllowForOrigin", alwaysAllowCheck?.isChecked == true)
                        .putExtra("approvalMethod", if (requireBiometric) "biometric" else "surface_confirm")
                    setResult(RESULT_OK, data)
                    finish()
                }
                val km = getSystemService(KeyguardManager::class.java)
                if (requireBiometric && km?.isDeviceSecure == true) {
                    val prompt = BiometricPrompt.Builder(this@VaultConfirmActivity)
                        .setTitle("Verify to fill $label")
                        .setSubtitle("Into $target")
                        .setAllowedAuthenticators(
                            BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
                        )
                        .build()
                    prompt.authenticate(
                        CancellationSignal(),
                        mainExecutor,
                        object : BiometricPrompt.AuthenticationCallback() {
                            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                                finishApproved()
                            }
                            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                                setResult(RESULT_CANCELED)
                                finish()
                            }
                        },
                    )
                } else {
                    finishApproved()
                }
            }
        }
        actions.addView(deny)
        actions.addView(approve)
        card.addView(actions)
        backdrop.addView(card)
        setContentView(backdrop)
    }
}

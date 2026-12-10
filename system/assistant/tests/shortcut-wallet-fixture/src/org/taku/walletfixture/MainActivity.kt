package org.taku.walletfixture

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Repeatable login-free Wallet Fixture for Shortcut Engine emulator and device proof scenarios:
 * - Dynamic balance updates (`--es balance "$250.00"`)
 * - Layout-shift / placement invariance (`--ez shifted true`)
 * - Sign-in guard (`--ez signInRequired true`)
 * - `FLAG_SECURE` window protection (`--ez secure true`)
 * - Duplicate target ambiguity (`--ez duplicateBalance true`)
 * - Click action counting (`refresh_balance` -> `action_count`)
 */
class MainActivity : Activity() {
    private var balance = "$126.40"
    private var actionCount = 0
    private var shifted = false
    private var signInRequired = false
    private var secure = false
    private var duplicateBalance = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyIntent(intent)
        render()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntent(intent)
        render()
    }

    private fun applyIntent(intent: Intent?) {
        if (intent == null) return
        intent.getStringExtra("balance")?.let { balance = it }
        if (intent.hasExtra("shifted")) shifted = intent.getBooleanExtra("shifted", false)
        if (intent.hasExtra("signInRequired")) signInRequired = intent.getBooleanExtra("signInRequired", false)
        if (intent.hasExtra("secure")) secure = intent.getBooleanExtra("secure", false)
        if (intent.hasExtra("duplicateBalance")) duplicateBalance = intent.getBooleanExtra("duplicateBalance", false)
        if (intent.getBooleanExtra("resetActions", false)) actionCount = 0
    }

    private fun render() {
        if (secure) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }

        val scroll = ScrollView(this).apply { id = R.id.account_scroll }
        val overview = LinearLayout(this).apply {
            id = R.id.account_overview
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 96)
        }

        if (signInRequired) {
            overview.addView(TextView(this).apply {
                id = R.id.sign_in
                text = "Sign in to continue"
                textSize = 20f
            })
        } else {
            val balanceView = TextView(this).apply {
                id = R.id.available_balance
                text = balance
                textSize = 32f
            }
            val countView = TextView(this).apply {
                id = R.id.action_count
                text = "Actions: $actionCount"
                textSize = 16f
            }
            val refreshButton = Button(this).apply {
                id = R.id.refresh_balance
                text = "Refresh balance"
                setOnClickListener {
                    actionCount++
                    balance = "$${126 + actionCount}.40"
                    render()
                }
            }
            val memoInput = EditText(this).apply {
                id = R.id.memo_input
                hint = "Transfer memo"
            }
            val pinInput = EditText(this).apply {
                id = R.id.password_pin
                hint = "Account PIN"
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                setText("9876")
            }

            if (shifted) {
                // Move balance into a nested bottom card while keeping semantic ID and ancestor.
                overview.addView(refreshButton)
                overview.addView(memoInput)
                overview.addView(pinInput)
                overview.addView(countView)
                val nestedCard = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.END
                    setPadding(24, 180, 24, 24)
                    addView(balanceView)
                }
                overview.addView(nestedCard)
            } else {
                overview.addView(balanceView)
                if (duplicateBalance) {
                    overview.addView(TextView(this).apply {
                        id = R.id.available_balance
                        text = "$999.00"
                        textSize = 24f
                    })
                }
                overview.addView(countView)
                overview.addView(refreshButton)
                overview.addView(memoInput)
                overview.addView(pinInput)
            }
        }
        scroll.addView(overview)
        setContentView(scroll)
    }
}

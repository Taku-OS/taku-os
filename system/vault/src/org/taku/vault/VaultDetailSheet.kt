package org.taku.vault

import android.app.Activity
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal object VaultDetailSheet {
    fun show(
        activity: Activity,
        style: VaultStyle,
        store: VaultStore,
        initialMeta: VaultMeta,
        authenticate: (title: String, onSuccess: () -> Unit) -> Unit,
        copySensitive: (label: String, secret: String) -> Unit,
    ) {
        var meta = initialMeta
        var revealedSecrets: Map<String, String>? = null
        val handler = Handler(Looper.getMainLooper())
        var totpTicker: Runnable? = null

        val sheetDialog = TakuSheet.show(
            activity = activity,
            style = style,
            title = meta.label,
            subtitle = meta.maskedHint,
        ) { dialog ->
            val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            var renderContent: (() -> Unit)? = null

            renderContent = {
                totpTicker?.let { handler.removeCallbacks(it) }
                totpTicker = null
                root.removeAllViews()

                // 1. Hero Visual for Card or Live TOTP
                if (meta.kind == VaultKind.CARD) {
                    val cardVisual = TakuCardVisualView(activity, style).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = style.dp(12) }
                    }
                    val pan = revealedSecrets?.get("number")
                    val cvv = revealedSecrets?.get("cvv")
                    val exp = listOf(meta.publicFields["expMonth"].orEmpty(), meta.publicFields["expYear"]?.takeLast(2).orEmpty())
                        .filter { it.isNotEmpty() }.joinToString("/")
                    cardVisual.bind(
                        brand = meta.publicFields["brand"] ?: "card",
                        displayNumber = if (!pan.isNullOrEmpty()) formatCardNumberGrouped(pan)
                        else "••••  ••••  ••••  ${meta.publicFields["last4"].orEmpty().ifEmpty { "••••" }}",
                        holder = meta.publicFields["holderName"].orEmpty(),
                        expiry = exp,
                        cvvDisplay = cvv ?: "•••",
                    )
                    root.addView(cardVisual)
                } else if (meta.kind == VaultKind.TOTP) {
                    val totpCard = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        background = style.rounded(style.ink, 18f)
                        setPadding(style.dp(18), style.dp(16), style.dp(18), style.dp(16))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = style.dp(12) }
                    }
                    val codeText = TextView(activity).apply {
                        text = "••• •••"
                        setTextColor(Color.WHITE)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
                        typeface = style.headingFont
                        letterSpacing = 0.14f
                        setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
                    }
                    val timerText = TextView(activity).apply {
                        text = "Tap Reveal to view live 2FA code"
                        setTextColor(Color.parseColor("#A5A5B2"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        setPadding(0, style.dp(4), 0, style.dp(10))
                    }
                    val progressBg = LinearLayout(activity).apply {
                        background = style.rounded(Color.parseColor("#2E2E35"), 999f)
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, style.dp(6))
                    }
                    val progressFill = View(activity).apply {
                        background = style.rounded(style.accent, 999f)
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                    }
                    val progressRest = View(activity).apply {
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0f)
                    }
                    progressBg.addView(progressFill)
                    progressBg.addView(progressRest)

                    totpCard.addView(codeText)
                    totpCard.addView(timerText)
                    totpCard.addView(progressBg)

                    val seed = revealedSecrets?.get("secretSeed")
                    if (!seed.isNullOrEmpty()) {
                        val digits = meta.publicFields["digits"]?.toIntOrNull() ?: 6
                        val period = meta.publicFields["periodSec"]?.toIntOrNull() ?: 30
                        val tick = object : Runnable {
                            override fun run() {
                                if (!dialog.isShowing) return
                                val live = runCatching { VaultTotp.generate(seed, digits = digits, periodSec = period) }.getOrNull()
                                if (live != null) {
                                    codeText.text = live.code.chunked(3).joinToString(" ")
                                    timerText.text = "Refreshes in ${live.remainingSec}s · Tap code to copy"
                                    val frac = (live.remainingSec.toFloat() / live.periodSec.toFloat()).coerceIn(0.02f, 1f)
                                    (progressFill.layoutParams as LinearLayout.LayoutParams).weight = frac
                                    (progressRest.layoutParams as LinearLayout.LayoutParams).weight = 1f - frac
                                    progressFill.background = style.rounded(
                                        if (live.remainingSec <= 5) style.accent else style.success,
                                        999f,
                                    )
                                    progressBg.requestLayout()
                                    codeText.setOnClickListener { copySensitive("2FA Code", live.code) }
                                }
                                handler.postDelayed(this, 1000L)
                            }
                        }
                        totpTicker = tick
                        tick.run()
                    }
                    root.addView(totpCard)
                }

                // 2. Quick Policy Switcher Card
                val (polBg, polFg) = style.policyColors(meta.policy.mode)
                val policyCard = style.cardContainer(14).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = style.dp(12) }
                }
                val polHeader = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                polHeader.addView(TextView(activity).apply {
                    text = "Agent Policy"
                    setTextColor(style.ink)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    typeface = style.headingFont
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                polHeader.addView(style.pill(style.policyLabel(meta.policy.mode), polBg, polFg, textSizeSp = 11f, padH = 9, padV = 4))
                policyCard.addView(polHeader)
                policyCard.addView(TextView(activity).apply {
                    text = style.policyDescription(meta.policy.mode)
                    setTextColor(style.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(0, style.dp(6), 0, style.dp(10))
                })

                if (VaultKind.isPersistent(meta.kind)) {
                    val modes = if (meta.kind == VaultKind.CARD) {
                        listOf(VaultPolicyMode.CONFIRM_ALWAYS, VaultPolicyMode.NEVER_AGENT)
                    } else {
                        listOf(
                            VaultPolicyMode.CONFIRM_ALWAYS,
                            VaultPolicyMode.CONFIRM_PER_ORIGIN,
                            VaultPolicyMode.AUTO_FOR_BOUND_ORIGIN,
                            VaultPolicyMode.NEVER_AGENT,
                        )
                    }
                    val chipScroll = HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false }
                    val chipRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                    modes.forEach { m ->
                        val active = m == meta.policy.mode
                        chipRow.addView(style.pill(
                            label = style.policyLabel(m),
                            bgColor = if (active) style.ink else style.wall,
                            textColor = if (active) Color.WHITE else style.muted,
                            strokeColor = if (active) null else style.border,
                            textSizeSp = 11.5f,
                            padH = 11,
                            padV = 6,
                        ).apply {
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            ).apply { marginEnd = style.dp(6) }
                            setOnClickListener {
                                if (!active) {
                                    runCatching {
                                        val nextPolicy = meta.policy.copy(mode = m)
                                        meta = store.updatePolicy(
                                            JSONObject().put("vaultId", meta.vaultId).put("policy", nextPolicy.toJson()),
                                            "gui",
                                        )
                                        renderContent?.invoke()
                                    }.onFailure { Toast.makeText(activity, it.message ?: "Could not update policy", Toast.LENGTH_SHORT).show() }
                                }
                            }
                        })
                    }
                    chipScroll.addView(chipRow)
                    policyCard.addView(chipScroll)
                }
                root.addView(policyCard)

                // 3. Fields & Secret Reveal Card
                val fieldsCard = style.cardContainer(14).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = style.dp(12) }
                }
                val fHeader = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, 0, 0, style.dp(8))
                }
                fHeader.addView(TextView(activity).apply {
                    text = "Fields"
                    setTextColor(style.ink)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    typeface = style.headingFont
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                if (VaultKind.isPersistent(meta.kind)) {
                    val isRevealed = revealedSecrets != null
                    fHeader.addView(style.pill(
                        label = if (isRevealed) "Hide Secrets" else "Reveal Secrets",
                        bgColor = if (isRevealed) style.chipBg else style.accent,
                        textColor = if (isRevealed) style.ink else Color.WHITE,
                        textSizeSp = 11.5f,
                        padH = 11,
                        padV = 6,
                    ).apply {
                        setOnClickListener {
                            if (revealedSecrets != null) {
                                revealedSecrets = null
                                renderContent?.invoke()
                            } else {
                                authenticate("Reveal ${meta.label}") {
                                    runCatching {
                                        revealedSecrets = store.revealSecretsForGui(meta.vaultId)
                                        renderContent?.invoke()
                                    }.onFailure { Toast.makeText(activity, it.message ?: "Failed", Toast.LENGTH_SHORT).show() }
                                }
                            }
                        }
                    })
                }
                fieldsCard.addView(fHeader)

                // Public metadata rows
                meta.publicFields.forEach { (k, v) ->
                    fieldsCard.addView(fieldRow(activity, style, prettyFieldName(k), v, isSecret = false) {
                        copySensitive(k, v)
                    })
                    fieldsCard.addView(style.divider())
                }

                // Secret rows
                val secretSpecs = meta.fields.filter { it.sensitivity == "secret" }
                secretSpecs.forEachIndexed { idx, spec ->
                    val secretVal = revealedSecrets?.get(spec.name)
                    val shown = if (!secretVal.isNullOrEmpty()) {
                        if (spec.name == "number") formatCardNumberGrouped(secretVal) else secretVal
                    } else "••••••••••••"
                    fieldsCard.addView(fieldRow(activity, style, prettyFieldName(spec.name), shown, isSecret = true) {
                        if (!secretVal.isNullOrEmpty()) {
                            copySensitive(spec.name, secretVal)
                        } else {
                            authenticate("Copy ${prettyFieldName(spec.name)}") {
                                runCatching {
                                    val dec = store.revealSecretsForGui(meta.vaultId)
                                    val actual = dec[spec.name].orEmpty()
                                    if (actual.isNotEmpty()) copySensitive(spec.name, actual)
                                }
                            }
                        }
                    })
                    if (idx < secretSpecs.lastIndex) fieldsCard.addView(style.divider())
                }
                root.addView(fieldsCard)

                // 4. Shortcut Engine v2 Template Helper (for API Keys)
                if (meta.kind == VaultKind.API_KEY) {
                    val snippet = "{{vault:${meta.vaultId}.token}}"
                    val apiCard = style.cardContainer(14).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = style.dp(12) }
                    }
                    apiCard.addView(TextView(activity).apply {
                        text = "Shortcut Engine v2 Template"
                        setTextColor(style.ink)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        typeface = style.headingFont
                    })
                    val snipRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, style.dp(8), 0, 0)
                    }
                    snipRow.addView(TextView(activity).apply {
                        text = snippet
                        setTextColor(style.accent)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        typeface = style.mediumFont
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    snipRow.addView(style.pill("Copy", style.ink, Color.WHITE, textSizeSp = 11f, padH = 10, padV = 5).apply {
                        setOnClickListener { copySensitive("Vault template", snippet) }
                    })
                    apiCard.addView(snipRow)
                    root.addView(apiCard)
                }

                // 5. Bound & Approved Sites/Apps (with 1-tap Revoke!)
                val hasBindings = meta.bindings.origins.isNotEmpty() || meta.bindings.packages.isNotEmpty() ||
                    meta.bindings.allowedHttpHosts.isNotEmpty() || meta.bindings.approvedOrigins.isNotEmpty()
                if (hasBindings) {
                    val bindCard = style.cardContainer(14).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = style.dp(12) }
                    }
                    bindCard.addView(TextView(activity).apply {
                        text = "Bound & Approved Destinations"
                        setTextColor(style.ink)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        typeface = style.headingFont
                        setPadding(0, 0, 0, style.dp(6))
                    })
                    (meta.bindings.origins + meta.bindings.packages + meta.bindings.allowedHttpHosts).forEach { dest ->
                        bindCard.addView(TextView(activity).apply {
                            text = "• $dest"
                            setTextColor(style.muted)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                            setPadding(0, style.dp(2), 0, style.dp(2))
                        })
                    }
                    meta.bindings.approvedOrigins.forEach { app ->
                        val row = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(0, style.dp(6), 0, style.dp(2))
                        }
                        row.addView(TextView(activity).apply {
                            text = "✓ Always allowed: ${app.origin}"
                            setTextColor(style.success)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        row.addView(style.pill("Revoke", style.dangerSoft, style.danger, textSizeSp = 11f, padH = 9, padV = 4).apply {
                            setOnClickListener {
                                meta = store.revokeApprovedOrigin(meta.vaultId, app.origin, "gui")
                                Toast.makeText(activity, "Revoked ${app.origin}", Toast.LENGTH_SHORT).show()
                                renderContent?.invoke()
                            }
                        })
                        bindCard.addView(row)
                    }
                    root.addView(bindCard)
                }

                // 6. Per-item Recent Activity
                val recent = store.listAudit(meta.vaultId, limit = 4)
                if (recent.isNotEmpty()) {
                    val actCard = style.cardContainer(14).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = style.dp(12) }
                    }
                    actCard.addView(TextView(activity).apply {
                        text = "Recent Activity"
                        setTextColor(style.ink)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        typeface = style.headingFont
                        setPadding(0, 0, 0, style.dp(6))
                    })
                    val fmt = SimpleDateFormat("MMM d · HH:mm", Locale.getDefault())
                    recent.forEach { ev ->
                        val dest = ev.targetOriginOrPkg.takeIf { it.isNotEmpty() }?.let { " · $it" }.orEmpty()
                        actCard.addView(TextView(activity).apply {
                            text = "${fmt.format(Date(ev.timestampMs))} · ${ev.action} (${ev.outcome})$dest"
                            setTextColor(style.muted)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                            setPadding(0, style.dp(3), 0, style.dp(3))
                        })
                    }
                    root.addView(actCard)
                }

                // 7. Bottom Actions Row
                if (VaultKind.isPersistent(meta.kind)) {
                    val actions = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, style.dp(4), 0, style.dp(4))
                    }
                    actions.addView(style.pill("Edit Item", style.ink, Color.WHITE, textSizeSp = 13.5f, padH = 16, padV = 12).apply {
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f).apply {
                            marginEnd = style.dp(10)
                        }
                        setOnClickListener {
                            dialog.dismiss()
                            VaultEditorSheet.show(activity, style, store, existing = meta)
                        }
                    })
                    actions.addView(style.pill("Delete", style.dangerSoft, style.danger, textSizeSp = 13.5f, padH = 16, padV = 12).apply {
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        setOnClickListener {
                            store.deleteItem(meta.vaultId, "gui")
                            Toast.makeText(activity, "Deleted ${meta.label}", Toast.LENGTH_SHORT).show()
                            dialog.dismiss()
                        }
                    })
                    root.addView(actions)
                }
            }

            renderContent.invoke()
            root
        }
        sheetDialog.setOnDismissListener {
            totpTicker?.let { handler.removeCallbacks(it) }
            totpTicker = null
            revealedSecrets = null
        }
    }

    private fun fieldRow(
        activity: Activity,
        style: VaultStyle,
        label: String,
        value: String,
        isSecret: Boolean,
        onCopy: () -> Unit,
    ): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, style.dp(9), 0, style.dp(9))
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = style.dp(10)
            }
        }
        col.addView(TextView(activity).apply {
            text = label
            setTextColor(style.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = style.mediumFont
        })
        col.addView(TextView(activity).apply {
            text = value
            setTextColor(if (isSecret && value.startsWith("••")) style.muted else style.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = if (isSecret) style.mediumFont else style.bodyFont
            setPadding(0, style.dp(2), 0, 0)
            if (isSecret) {
                setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
            }
        })
        addView(col)
        addView(style.pill("Copy", style.chipBg, style.ink, textSizeSp = 11.5f, padH = 11, padV = 6).apply {
            setOnClickListener { onCopy() }
        })
    }

    private fun prettyFieldName(name: String): String = when (name) {
        "username" -> "Username"
        "password" -> "Password"
        "number" -> "Card Number"
        "cvv" -> "CVV / Security Code"
        "pin" -> "PIN"
        "holderName", "holder" -> "Cardholder"
        "expMonth", "exp_month" -> "Expiry Month"
        "expYear", "exp_year" -> "Expiry Year"
        "billingZip", "billing_zip" -> "Billing ZIP"
        "secretSeed" -> "TOTP Secret Seed"
        "code" -> "2FA Code"
        "token" -> "API Token"
        "clientSecret" -> "Client Secret"
        "keyPrefix" -> "Key Prefix"
        "fullName" -> "Full Name"
        "shippingAddress" -> "Shipping Address"
        "nationalId" -> "National ID"
        "passportNumber" -> "Passport Number"
        else -> name.replaceFirstChar { it.uppercase(Locale.ROOT) }
    }
}

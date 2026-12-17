package org.taku.vault

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import org.agentos.design.TakuButtonHierarchy
import org.agentos.design.TakuButtonSize
import org.agentos.design.TakuIcon
import org.agentos.design.TakuListRow
import org.agentos.design.TakuListRowType
import org.agentos.design.TakuRadius
import org.agentos.design.TakuShapes
import org.agentos.design.TakuSpace
import org.agentos.design.TakuText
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
            val colors = style.colors
            val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            var renderContent: (() -> Unit)? = null

            renderContent = {
                totpTicker?.let { handler.removeCallbacks(it) }
                totpTicker = null
                root.removeAllViews()

                // 1. Hero Visual for Card or Live TOTP
                if (meta.kind == VaultKind.CARD) {
                    val cardVisual = TakuCardVisualView(activity, style).apply {
                        layoutParams = sectionParams(style)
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
                    val totpCard = style.card().apply { layoutParams = sectionParams(style) }
                    val codeText = style.text("••• •••", TakuText.EMPHASIS_32).apply {
                        setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
                    }
                    val timerText = style.text("Tap Reveal to view live 2FA code", TakuText.CAPTION_12_COMPACT, colors.labelsSecondary).apply {
                        setPadding(0, style.dp(TakuSpace.TIGHT), 0, style.dp(TakuSpace.REGULAR))
                    }
                    val progressBg = LinearLayout(activity).apply {
                        background = TakuShapes.fill(activity, colors.separatorsDefault, TakuRadius.FULL)
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, style.dp(TakuSpace.COMPACT))
                    }
                    val progressFill = View(activity).apply {
                        background = TakuShapes.fill(activity, colors.accentsBrand, TakuRadius.FULL)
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
                                    progressFill.background = TakuShapes.fill(
                                        activity,
                                        if (live.remainingSec <= 5) colors.accentsBrand else colors.accentsGreen,
                                        TakuRadius.FULL,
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

                // 2. Quick Policy Switcher: one select row per mode.
                val policyGroup = style.group("Agent Policy").apply { layoutParams = sectionParams(style) }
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
                    modes.forEach { m ->
                        val active = m == meta.policy.mode
                        policyGroup.addRow(TakuListRow(activity).apply {
                            type = TakuListRowType.SELECT
                            setLabel(style.policyLabel(m))
                            setNote(style.policyDescription(m))
                            checked = active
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
                } else {
                    policyGroup.addRow(TakuListRow(activity).apply {
                        type = TakuListRowType.INFO
                        setLabel(style.policyLabel(meta.policy.mode))
                        setNote(style.policyDescription(meta.policy.mode))
                        isClickable = false
                    })
                }
                root.addView(policyGroup)

                // 3. Fields & Secret Reveal
                val revealButton = if (VaultKind.isPersistent(meta.kind)) {
                    val isRevealed = revealedSecrets != null
                    style.button(
                        if (isRevealed) "Hide Secrets" else "Reveal Secrets",
                        if (isRevealed) TakuButtonHierarchy.SECONDARY else TakuButtonHierarchy.ATTENTION,
                        icon = if (isRevealed) TakuIcon.EYE_OFF else TakuIcon.EYE_ON,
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
                    }
                } else null
                root.addView(style.groupHeader("Fields", revealButton))
                val fieldsGroup = style.group().apply { layoutParams = sectionParams(style) }

                // Public metadata rows
                meta.publicFields.forEach { (k, v) ->
                    fieldsGroup.addRow(fieldRow(activity, style, prettyFieldName(k), v, isSecret = false) {
                        copySensitive(k, v)
                    })
                }

                // Secret rows
                val secretSpecs = meta.fields.filter { it.sensitivity == "secret" }
                secretSpecs.forEach { spec ->
                    val secretVal = revealedSecrets?.get(spec.name)
                    val shown = if (!secretVal.isNullOrEmpty()) {
                        if (spec.name == "number") formatCardNumberGrouped(secretVal) else secretVal
                    } else "••••••••••••"
                    fieldsGroup.addRow(fieldRow(activity, style, prettyFieldName(spec.name), shown, isSecret = true) {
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
                }
                root.addView(fieldsGroup)

                // 4. Shortcut Engine v2 Template Helper (for API Keys)
                if (meta.kind == VaultKind.API_KEY) {
                    val snippet = "{{vault:${meta.vaultId}.token}}"
                    val apiGroup = style.group("Shortcut Engine v2 Template").apply { layoutParams = sectionParams(style) }
                    val snipRow = style.row()
                    snipRow.addView(style.text(snippet, TakuText.BODY_14).apply {
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = style.dp(TakuSpace.SMALL)
                        }
                    })
                    snipRow.addView(style.button("Copy", TakuButtonHierarchy.PRIMARY, icon = TakuIcon.COPY).apply {
                        setOnClickListener { copySensitive("Vault template", snippet) }
                    })
                    apiGroup.addRow(snipRow)
                    root.addView(apiGroup)
                }

                // 5. Bound & Approved Sites/Apps (with 1-tap Revoke!)
                val hasBindings = meta.bindings.origins.isNotEmpty() || meta.bindings.packages.isNotEmpty() ||
                    meta.bindings.allowedHttpHosts.isNotEmpty() || meta.bindings.approvedOrigins.isNotEmpty()
                if (hasBindings) {
                    val bindGroup = style.group("Bound & Approved Destinations").apply { layoutParams = sectionParams(style) }
                    (meta.bindings.origins + meta.bindings.packages + meta.bindings.allowedHttpHosts).forEach { dest ->
                        bindGroup.addRow(style.row().apply {
                            addView(style.text("• $dest", TakuText.BODY_14, colors.labelsSecondary))
                        })
                    }
                    meta.bindings.approvedOrigins.forEach { app ->
                        val row = style.row()
                        row.addView(style.text("✓ Always allowed: ${app.origin}", TakuText.BODY_14).apply {
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                                marginEnd = style.dp(TakuSpace.SMALL)
                            }
                        })
                        row.addView(style.button("Revoke", TakuButtonHierarchy.DESTRUCTIVE).apply {
                            setOnClickListener {
                                meta = store.revokeApprovedOrigin(meta.vaultId, app.origin, "gui")
                                Toast.makeText(activity, "Revoked ${app.origin}", Toast.LENGTH_SHORT).show()
                                renderContent?.invoke()
                            }
                        })
                        bindGroup.addRow(row)
                    }
                    root.addView(bindGroup)
                }

                // 6. Per-item Recent Activity
                val recent = store.listAudit(meta.vaultId, limit = 4)
                if (recent.isNotEmpty()) {
                    val actGroup = style.group("Recent Activity").apply { layoutParams = sectionParams(style) }
                    val fmt = SimpleDateFormat("MMM d · HH:mm", Locale.getDefault())
                    recent.forEach { ev ->
                        val dest = ev.targetOriginOrPkg.takeIf { it.isNotEmpty() }?.let { " · $it" }.orEmpty()
                        actGroup.addRow(style.row().apply {
                            addView(style.text("${fmt.format(Date(ev.timestampMs))} · ${ev.action} (${ev.outcome})$dest", TakuText.BODY_14, colors.labelsSecondary))
                        })
                    }
                    root.addView(actGroup)
                }

                // 7. Bottom Actions Row
                if (VaultKind.isPersistent(meta.kind)) {
                    val actions = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, 0, 0, style.dp(TakuSpace.TIGHT))
                    }
                    actions.addView(style.button("Edit Item", TakuButtonHierarchy.PRIMARY, TakuButtonSize.COMFORTABLE, TakuIcon.EDIT).apply {
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f).apply {
                            marginEnd = style.dp(TakuSpace.SMALL)
                        }
                        setOnClickListener {
                            dialog.dismiss()
                            VaultEditorSheet.show(activity, style, store, existing = meta)
                        }
                    })
                    actions.addView(style.button("Delete", TakuButtonHierarchy.DESTRUCTIVE, TakuButtonSize.COMFORTABLE, TakuIcon.TRASH).apply {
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

    private fun sectionParams(style: VaultStyle): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { bottomMargin = style.dp(TakuSpace.SECTION) }

    private fun fieldRow(
        activity: Activity,
        style: VaultStyle,
        label: String,
        value: String,
        isSecret: Boolean,
        onCopy: () -> Unit,
    ): LinearLayout = style.row().apply {
        val colors = style.colors
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = style.dp(TakuSpace.SMALL)
            }
        }
        col.addView(style.text(label, TakuText.CAPTION_12_COMPACT, colors.labelsSecondary))
        col.addView(style.text(value, TakuText.BODY_16_24, if (isSecret && value.startsWith("••")) colors.labelsTertiary else colors.labelsPrimary).apply {
            setPadding(0, style.dp(TakuSpace.EXTRA_TIGHT), 0, 0)
            if (isSecret) {
                setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
            }
        })
        addView(col)
        addView(style.button("Copy", TakuButtonHierarchy.SECONDARY, icon = TakuIcon.COPY).apply {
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

package org.taku.vault

import android.app.Activity
import android.graphics.Color
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

internal object VaultEditorSheet {
    fun show(
        activity: Activity,
        style: VaultStyle,
        store: VaultStore,
        existing: VaultMeta? = null,
        initialKind: String = existing?.kind ?: VaultKind.LOGIN,
    ) {
        var selectedKind = if (VaultKind.isPersistent(initialKind)) initialKind else VaultKind.LOGIN
        val settings = store.readSettings()
        var selectedPolicy = existing?.policy?.mode ?: VaultPolicyMode.defaultFor(selectedKind, settings)
        var requireBiometric = existing?.policy?.requireBiometric ?: (selectedKind == VaultKind.CARD)

        TakuSheet.show(
            activity = activity,
            style = style,
            title = if (existing == null) "Add to Vault" else "Edit ${existing.label}",
            subtitle = "Encrypted with Android Keystore · Agents never see plaintext",
        ) { dialog ->
            val container = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }

            // Category Pills (locked when editing an existing item)
            val catHolder = HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = style.dp(12) }
            }
            val catRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            catHolder.addView(catRow)
            if (existing == null) container.addView(catHolder)

            val dynamicForm = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            container.addView(dynamicForm)

            // Policy Section
            val policySection = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = style.dp(14) }
            }
            container.addView(policySection)

            // Save action ref populated by renderForm()
            var collectAndSave: (() -> Unit)? = null

            fun renderPolicySelector() {
                policySection.removeAllViews()
                policySection.addView(sectionHeading(activity, style, "Agent Blind-Fill Policy"))

                val modes = if (selectedKind == VaultKind.CARD) {
                    listOf(VaultPolicyMode.CONFIRM_ALWAYS, VaultPolicyMode.NEVER_AGENT)
                } else {
                    listOf(
                        VaultPolicyMode.CONFIRM_PER_ORIGIN,
                        VaultPolicyMode.CONFIRM_ALWAYS,
                        VaultPolicyMode.AUTO_FOR_BOUND_ORIGIN,
                        VaultPolicyMode.NEVER_AGENT,
                    )
                }
                if (selectedPolicy !in modes) selectedPolicy = modes.first()

                modes.forEach { mode ->
                    val chosen = selectedPolicy == mode
                    val (badgeBg, badgeFg) = style.policyColors(mode)
                    val optionCard = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        background = style.rounded(
                            fill = if (chosen) Color.WHITE else style.card,
                            radiusDp = 14f,
                            strokeColor = if (chosen) style.accent else style.border,
                            strokeWidthDp = if (chosen) 2f else 1f,
                        )
                        setPadding(style.dp(13), style.dp(11), style.dp(13), style.dp(11))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = style.dp(8) }
                        setOnClickListener {
                            selectedPolicy = mode
                            renderPolicySelector()
                        }
                    }
                    val top = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    top.addView(style.pill(style.policyLabel(mode), badgeBg, badgeFg, textSizeSp = 11.5f, padH = 9, padV = 4))
                    val sp = View(activity).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }
                    top.addView(sp)
                    if (chosen) {
                        top.addView(TextView(activity).apply {
                            text = "● Selected"
                            setTextColor(style.accent)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                            typeface = style.mediumFont
                        })
                    }
                    optionCard.addView(top)
                    optionCard.addView(TextView(activity).apply {
                        text = style.policyDescription(mode)
                        setTextColor(style.muted)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        typeface = style.bodyFont
                        setPadding(0, style.dp(5), 0, 0)
                    })
                    policySection.addView(optionCard)
                }

                // Biometric Verification Row
                val bioRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = style.rounded(style.card, 14f, style.border, 1f)
                    setPadding(style.dp(14), style.dp(11), style.dp(14), style.dp(11))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = style.dp(4); bottomMargin = style.dp(14) }
                }
                val bioText = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = style.dp(10)
                    }
                }
                bioText.addView(TextView(activity).apply {
                    text = "Require Biometric / Screen Lock"
                    setTextColor(style.ink)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    typeface = style.mediumFont
                })
                bioText.addView(TextView(activity).apply {
                    text = "Verify identity before approving agent blind-fills"
                    setTextColor(style.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                })
                bioRow.addView(bioText)
                bioRow.addView(TakuSwitchView(activity, style, requireBiometric) { requireBiometric = it })
                policySection.addView(bioRow)

                // Primary Save CTA
                val saveBtn = TextView(activity).apply {
                    text = if (existing == null) "Save to Taku Vault" else "Save Changes"
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    typeface = style.mediumFont
                    gravity = Gravity.CENTER
                    background = style.rounded(style.accent, 14f)
                    setPadding(style.dp(16), style.dp(14), style.dp(16), style.dp(14))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    )
                    setOnClickListener { collectAndSave?.invoke() }
                }
                policySection.addView(saveBtn)
            }

            fun renderForm() {
                dynamicForm.removeAllViews()
                when (selectedKind) {
                    VaultKind.LOGIN -> {
                        val originInput = styledField(activity, style, "https://github.com", existing?.bindings?.origins?.joinToString(", ").orEmpty())
                        val labelInput = styledField(activity, style, "GitHub", existing?.label.orEmpty())
                        val userInput = styledField(activity, style, "alice@example.com", existing?.publicFields?.get("username").orEmpty())
                        val (pwWrap, pwInput) = secretField(activity, style, if (existing != null) "Leave blank to keep existing password" else "Password")
                        val strengthBar = PasswordStrengthView(activity, style).apply {
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            ).apply { topMargin = style.dp(6) }
                        }
                        val pkgInput = styledField(activity, style, "com.github.android (optional)", existing?.bindings?.packages?.joinToString(", ").orEmpty())

                        // Auto-populate label from domain when creating new login
                        var labelEditedManually = existing != null
                        labelInput.addTextChangedListener(simpleWatcher { if (labelInput.hasFocus()) labelEditedManually = true })
                        originInput.addTextChangedListener(simpleWatcher { s ->
                            if (!labelEditedManually) {
                                val host = extractHost(s.split(",").firstOrNull())
                                if (!host.isNullOrEmpty()) {
                                    val pretty = host.removePrefix("www.").substringBefore('.').replaceFirstChar { it.uppercase(Locale.ROOT) }
                                    labelInput.setText(pretty)
                                }
                            }
                        })
                        pwInput.addTextChangedListener(simpleWatcher { strengthBar.update(it) })

                        val genRow = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(0, style.dp(8), 0, style.dp(4))
                        }
                        genRow.addView(style.pill("⚡ Generate 20-char Strong Password", style.ink, Color.WHITE, textSizeSp = 12f, padH = 12, padV = 7).apply {
                            setOnClickListener {
                                val pw = VaultPasswordGenerator.generate(20)
                                pwInput.setText(pw)
                                strengthBar.update(pw)
                                Toast.makeText(activity, "Strong password generated", Toast.LENGTH_SHORT).show()
                            }
                        })

                        dynamicForm.addView(fieldBlock(activity, style, "Website URL / Origin", originInput))
                        dynamicForm.addView(fieldBlock(activity, style, "Label", labelInput))
                        dynamicForm.addView(fieldBlock(activity, style, "Username or Email", userInput))
                        dynamicForm.addView(fieldBlock(activity, style, "Password", pwWrap))
                        dynamicForm.addView(strengthBar)
                        dynamicForm.addView(genRow)
                        dynamicForm.addView(fieldBlock(activity, style, "Android App Package (optional)", pkgInput))

                        collectAndSave = {
                            runCatching {
                                val pub = LinkedHashMap<String, String>()
                                val sec = LinkedHashMap<String, String>()
                                userInput.text.toString().trim().takeIf { it.isNotEmpty() }?.let { pub["username"] = it }
                                pwInput.text.toString().takeIf { it.isNotEmpty() }?.let { sec["password"] = it }
                                if (existing == null && sec.isEmpty()) vaultFail("INVALID_ARGUMENT", "Password is required")
                                val origins = originInput.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() }
                                val pkgs = pkgInput.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() }
                                store.saveItemFromGui(
                                    existingId = existing?.vaultId,
                                    kind = VaultKind.LOGIN,
                                    label = labelInput.text.toString().trim().ifEmpty { extractHost(origins.firstOrNull()) ?: "Saved Login" },
                                    publicFields = pub,
                                    secretFields = sec,
                                    origins = origins,
                                    packages = pkgs,
                                    allowedHttpHosts = emptyList(),
                                    policy = VaultPolicy(mode = selectedPolicy, requireBiometric = requireBiometric),
                                    caller = "gui",
                                )
                                Toast.makeText(activity, "Saved login to Vault", Toast.LENGTH_SHORT).show()
                                dialog.dismiss()
                            }.onFailure { Toast.makeText(activity, it.message ?: "Could not save", Toast.LENGTH_LONG).show() }
                        }
                    }

                    VaultKind.CARD -> {
                        val cardPreview = TakuCardVisualView(activity, style).apply {
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            ).apply { bottomMargin = style.dp(12) }
                        }
                        val labelInput = styledField(activity, style, "Personal Chase Visa", existing?.label.orEmpty())
                        val holderInput = styledField(activity, style, "ALICE TAKU", existing?.publicFields?.get("holderName").orEmpty())
                        val numInput = styledField(activity, style, if (existing != null) "Leave blank to keep •••• ${existing.publicFields["last4"].orEmpty()}" else "4111 1111 1111 4242", "").apply {
                            inputType = InputType.TYPE_CLASS_NUMBER
                            setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
                        }
                        val luhnBadge = TextView(activity).apply {
                            text = if (existing != null) "Encrypted card on file" else "Enter 12–19 card digits (Luhn checked)"
                            setTextColor(style.muted)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                            setPadding(0, style.dp(4), 0, 0)
                        }
                        val expInit = listOf(existing?.publicFields?.get("expMonth").orEmpty(), existing?.publicFields?.get("expYear")?.takeLast(2).orEmpty())
                            .filter { it.isNotEmpty() }.joinToString("/")
                        val expInput = styledField(activity, style, "MM/YY", expInit)
                        val (cvvWrap, cvvInput) = secretField(activity, style, if (existing != null) "•••" else "CVV", numeric = true)
                        val zipInput = styledField(activity, style, "94105 (optional)", existing?.publicFields?.get("billingZip").orEmpty())

                        fun refreshCardPreview() {
                            val digits = numInput.text.toString().filter { it.isDigit() }
                            val brand = if (digits.isNotEmpty()) detectCardBrand(digits) else (existing?.publicFields?.get("brand") ?: "card")
                            val displayNum = when {
                                digits.isNotEmpty() -> formatCardNumberGrouped(digits)
                                existing?.publicFields?.get("last4") != null -> "••••  ••••  ••••  ${existing.publicFields["last4"]}"
                                else -> "••••  ••••  ••••  ••••"
                            }
                            cardPreview.bind(
                                brand = brand,
                                displayNumber = displayNum,
                                holder = holderInput.text.toString().trim(),
                                expiry = expInput.text.toString().trim(),
                                cvvDisplay = if (cvvInput.text.isNotEmpty()) "•••" else "•••",
                            )
                            if (digits.length >= 12) {
                                val ok = isValidLuhn(digits)
                                luhnBadge.text = if (ok) "✓ Valid ${brand.uppercase(Locale.ROOT)} card number" else "⚠ Check card digits (Luhn check)"
                                luhnBadge.setTextColor(if (ok) style.success else style.warn)
                            } else if (digits.isNotEmpty()) {
                                luhnBadge.text = "${brand.uppercase(Locale.ROOT)} · ${digits.length} digits"
                                luhnBadge.setTextColor(style.muted)
                            }
                        }
                        refreshCardPreview()
                        numInput.addTextChangedListener(simpleWatcher { refreshCardPreview() })
                        holderInput.addTextChangedListener(simpleWatcher { refreshCardPreview() })
                        expInput.addTextChangedListener(simpleWatcher { refreshCardPreview() })
                        cvvInput.addTextChangedListener(simpleWatcher { refreshCardPreview() })

                        dynamicForm.addView(cardPreview)
                        dynamicForm.addView(fieldBlock(activity, style, "Card Label", labelInput))
                        dynamicForm.addView(fieldBlock(activity, style, "Cardholder Name", holderInput))
                        dynamicForm.addView(fieldBlock(activity, style, "Card Number", numInput))
                        dynamicForm.addView(luhnBadge)

                        val sideRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                        sideRow.addView(fieldBlock(activity, style, "Expiry (MM/YY)", expInput).apply {
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = style.dp(10) }
                        })
                        sideRow.addView(fieldBlock(activity, style, "CVV / CVC", cvvWrap).apply {
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        dynamicForm.addView(sideRow)
                        dynamicForm.addView(fieldBlock(activity, style, "Billing ZIP (optional)", zipInput))

                        collectAndSave = {
                            runCatching {
                                val pub = LinkedHashMap<String, String>()
                                val sec = LinkedHashMap<String, String>()
                                holderInput.text.toString().trim().takeIf { it.isNotEmpty() }?.let { pub["holderName"] = it }
                                zipInput.text.toString().trim().takeIf { it.isNotEmpty() }?.let { pub["billingZip"] = it }
                                val parts = expInput.text.toString().trim().split("/", "-")
                                if (parts.size >= 2) {
                                    pub["expMonth"] = parts[0].trim()
                                    pub["expYear"] = parts[1].trim()
                                }
                                val digits = numInput.text.toString().filter { it.isDigit() }
                                if (digits.isNotEmpty()) sec["number"] = digits
                                cvvInput.text.toString().trim().takeIf { it.isNotEmpty() }?.let { sec["cvv"] = it }
                                if (existing == null && digits.length < 12) vaultFail("INVALID_ARGUMENT", "Enter a valid card number")
                                val autoLabel = if (digits.length >= 4) {
                                    "${detectCardBrand(digits).replaceFirstChar { it.uppercase(Locale.ROOT) }} •••• ${digits.takeLast(4)}"
                                } else "Saved Card"
                                store.saveItemFromGui(
                                    existingId = existing?.vaultId,
                                    kind = VaultKind.CARD,
                                    label = labelInput.text.toString().trim().ifEmpty { autoLabel },
                                    publicFields = pub,
                                    secretFields = sec,
                                    origins = emptyList(),
                                    packages = emptyList(),
                                    allowedHttpHosts = emptyList(),
                                    policy = VaultPolicy(mode = selectedPolicy, requireBiometric = requireBiometric),
                                    caller = "gui",
                                )
                                Toast.makeText(activity, "Saved card to Vault", Toast.LENGTH_SHORT).show()
                                dialog.dismiss()
                            }.onFailure { Toast.makeText(activity, it.message ?: "Could not save card", Toast.LENGTH_LONG).show() }
                        }
                    }

                    VaultKind.TOTP -> {
                        val otpUriInput = styledField(activity, style, "Paste otpauth://totp/... URI (optional)", "")
                        val issuerInput = styledField(activity, style, "GitHub", existing?.publicFields?.get("issuer").orEmpty())
                        val accountInput = styledField(activity, style, "alice@example.com", existing?.publicFields?.get("account").orEmpty())
                        val (seedWrap, seedInput) = secretField(activity, style, if (existing != null) "Leave blank to keep existing Base32 seed" else "Base32 Secret Seed (e.g. JBSWY3DPEHPK3PXP)")
                        val livePreview = TextView(activity).apply {
                            text = "Live 2FA code preview appears here once seed is entered"
                            setTextColor(style.muted)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                            typeface = style.mediumFont
                            setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
                            background = style.rounded(style.card, 12f, style.border, 1f)
                            setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            ).apply { topMargin = style.dp(8) }
                        }
                        val originInput = styledField(activity, style, "https://github.com", existing?.bindings?.origins?.joinToString(", ").orEmpty())

                        otpUriInput.addTextChangedListener(simpleWatcher { uriText ->
                            val parsed = parseOtpAuthUri(uriText) ?: return@simpleWatcher
                            if (parsed.issuer.isNotEmpty()) issuerInput.setText(parsed.issuer)
                            if (parsed.account.isNotEmpty()) accountInput.setText(parsed.account)
                            seedInput.setText(parsed.secret)
                        })
                        seedInput.addTextChangedListener(simpleWatcher { seed ->
                            val cleaned = seed.trim()
                            if (cleaned.isEmpty()) {
                                livePreview.text = "Live 2FA code preview appears here"
                                livePreview.setTextColor(style.muted)
                                return@simpleWatcher
                            }
                            runCatching { VaultTotp.generate(cleaned) }.onSuccess { code ->
                                val spaced = code.code.chunked(3).joinToString(" ")
                                livePreview.text = "✓ Valid TOTP seed · Live code: $spaced (${code.remainingSec}s)"
                                livePreview.setTextColor(style.success)
                            }.onFailure {
                                livePreview.text = "⚠ Invalid Base32 seed"
                                livePreview.setTextColor(style.danger)
                            }
                        })

                        if (existing == null) dynamicForm.addView(fieldBlock(activity, style, "Quick Paste otpauth:// URI", otpUriInput))
                        dynamicForm.addView(fieldBlock(activity, style, "Issuer / Service", issuerInput))
                        dynamicForm.addView(fieldBlock(activity, style, "Account", accountInput))
                        dynamicForm.addView(fieldBlock(activity, style, "Base32 Secret Seed", seedWrap))
                        dynamicForm.addView(livePreview)
                        dynamicForm.addView(fieldBlock(activity, style, "Bound Website Origin(s)", originInput))

                        collectAndSave = {
                            runCatching {
                                val pub = LinkedHashMap<String, String>()
                                val sec = LinkedHashMap<String, String>()
                                issuerInput.text.toString().trim().takeIf { it.isNotEmpty() }?.let { pub["issuer"] = it }
                                accountInput.text.toString().trim().takeIf { it.isNotEmpty() }?.let { pub["account"] = it }
                                seedInput.text.toString().trim().takeIf { it.isNotEmpty() }?.let { sec["secretSeed"] = it }
                                val origins = originInput.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() }
                                val label = listOf(pub["issuer"].orEmpty(), "2FA").filter { it.isNotEmpty() }.joinToString(" ")
                                store.saveItemFromGui(
                                    existingId = existing?.vaultId,
                                    kind = VaultKind.TOTP,
                                    label = existing?.label ?: label.ifEmpty { "2FA Authenticator" },
                                    publicFields = pub,
                                    secretFields = sec,
                                    origins = origins,
                                    packages = emptyList(),
                                    allowedHttpHosts = emptyList(),
                                    policy = VaultPolicy(mode = selectedPolicy, requireBiometric = requireBiometric),
                                    caller = "gui",
                                )
                                Toast.makeText(activity, "Saved 2FA authenticator to Vault", Toast.LENGTH_SHORT).show()
                                dialog.dismiss()
                            }.onFailure { Toast.makeText(activity, it.message ?: "Invalid TOTP seed", Toast.LENGTH_LONG).show() }
                        }
                    }

                    VaultKind.API_KEY -> {
                        val serviceInput = styledField(activity, style, "OpenAI / GitHub / Stripe", existing?.publicFields?.get("service").orEmpty())
                        val labelInput = styledField(activity, style, "Production API Key", existing?.label.orEmpty())
                        val (tokWrap, tokInput) = secretField(activity, style, if (existing != null) "Leave blank to keep existing token" else "sk-...")
                        val (csWrap, csInput) = secretField(activity, style, "Client Secret (optional)")
                        val hostsInput = styledField(activity, style, "api.openai.com, api.github.com", existing?.bindings?.allowedHttpHosts?.joinToString(", ").orEmpty())

                        dynamicForm.addView(fieldBlock(activity, style, "Service Name", serviceInput))
                        dynamicForm.addView(fieldBlock(activity, style, "Label", labelInput))
                        dynamicForm.addView(fieldBlock(activity, style, "API Token", tokWrap))
                        dynamicForm.addView(fieldBlock(activity, style, "Client Secret (optional)", csWrap))
                        dynamicForm.addView(fieldBlock(activity, style, "Allowed HTTPS Hosts (for Shortcut Engine v2)", hostsInput))

                        collectAndSave = {
                            runCatching {
                                val pub = LinkedHashMap<String, String>()
                                val sec = LinkedHashMap<String, String>()
                                serviceInput.text.toString().trim().takeIf { it.isNotEmpty() }?.let { pub["service"] = it }
                                tokInput.text.toString().trim().takeIf { it.isNotEmpty() }?.let { sec["token"] = it }
                                csInput.text.toString().trim().takeIf { it.isNotEmpty() }?.let { sec["clientSecret"] = it }
                                val hosts = hostsInput.text.toString().split(",")
                                    .mapNotNull { extractHost(it) }
                                    .distinct()
                                if (existing == null && sec.isEmpty()) vaultFail("INVALID_ARGUMENT", "API token is required")
                                store.saveItemFromGui(
                                    existingId = existing?.vaultId,
                                    kind = VaultKind.API_KEY,
                                    label = labelInput.text.toString().trim().ifEmpty { pub["service"] ?: "API Key" },
                                    publicFields = pub,
                                    secretFields = sec,
                                    origins = emptyList(),
                                    packages = emptyList(),
                                    allowedHttpHosts = hosts,
                                    policy = VaultPolicy(mode = selectedPolicy, requireBiometric = requireBiometric),
                                    caller = "gui",
                                )
                                Toast.makeText(activity, "Saved API key to Vault", Toast.LENGTH_SHORT).show()
                                dialog.dismiss()
                            }.onFailure { Toast.makeText(activity, it.message ?: "Could not save API key", Toast.LENGTH_LONG).show() }
                        }
                    }

                    VaultKind.IDENTITY -> {
                        val labelInput = styledField(activity, style, "Personal Profile", existing?.label.orEmpty())
                        val nameInput = styledField(activity, style, "Full Name", existing?.publicFields?.get("fullName").orEmpty())
                        val emailInput = styledField(activity, style, "Email", existing?.publicFields?.get("email").orEmpty())
                        val phoneInput = styledField(activity, style, "Phone", existing?.publicFields?.get("phone").orEmpty())
                        val addrInput = styledField(activity, style, "Shipping Address", existing?.publicFields?.get("shippingAddress").orEmpty())
                        val (idWrap, idInput) = secretField(activity, style, "National ID / SSN (encrypted)")
                        val (passWrap, passInput) = secretField(activity, style, "Passport Number (encrypted)")

                        dynamicForm.addView(fieldBlock(activity, style, "Profile Label", labelInput))
                        dynamicForm.addView(fieldBlock(activity, style, "Full Name", nameInput))
                        dynamicForm.addView(fieldBlock(activity, style, "Email", emailInput))
                        dynamicForm.addView(fieldBlock(activity, style, "Phone", phoneInput))
                        dynamicForm.addView(fieldBlock(activity, style, "Shipping Address", addrInput))
                        dynamicForm.addView(fieldBlock(activity, style, "National ID (Secret)", idWrap))
                        dynamicForm.addView(fieldBlock(activity, style, "Passport Number (Secret)", passWrap))

                        collectAndSave = {
                            runCatching {
                                val pub = LinkedHashMap<String, String>()
                                val sec = LinkedHashMap<String, String>()
                                nameInput.text.toString().trim().takeIf { it.isNotEmpty() }?.let { pub["fullName"] = it }
                                emailInput.text.toString().trim().takeIf { it.isNotEmpty() }?.let { pub["email"] = it }
                                phoneInput.text.toString().trim().takeIf { it.isNotEmpty() }?.let { pub["phone"] = it }
                                addrInput.text.toString().trim().takeIf { it.isNotEmpty() }?.let { pub["shippingAddress"] = it }
                                idInput.text.toString().trim().takeIf { it.isNotEmpty() }?.let { sec["nationalId"] = it }
                                passInput.text.toString().trim().takeIf { it.isNotEmpty() }?.let { sec["passportNumber"] = it }
                                store.saveItemFromGui(
                                    existingId = existing?.vaultId,
                                    kind = VaultKind.IDENTITY,
                                    label = labelInput.text.toString().trim().ifEmpty { pub["fullName"] ?: "Identity" },
                                    publicFields = pub,
                                    secretFields = sec,
                                    origins = emptyList(),
                                    packages = emptyList(),
                                    allowedHttpHosts = emptyList(),
                                    policy = VaultPolicy(mode = selectedPolicy, requireBiometric = requireBiometric),
                                    caller = "gui",
                                )
                                Toast.makeText(activity, "Saved identity to Vault", Toast.LENGTH_SHORT).show()
                                dialog.dismiss()
                            }.onFailure { Toast.makeText(activity, it.message ?: "Could not save identity", Toast.LENGTH_LONG).show() }
                        }
                    }
                }
            }

            fun renderCategoryPills() {
                catRow.removeAllViews()
                val choices = listOf(
                    VaultKind.LOGIN to "Login",
                    VaultKind.CARD to "Card",
                    VaultKind.TOTP to "2FA",
                    VaultKind.API_KEY to "API Key",
                    VaultKind.IDENTITY to "Identity",
                )
                choices.forEach { (kind, label) ->
                    val active = selectedKind == kind
                    catRow.addView(style.pill(
                        label = label,
                        bgColor = if (active) style.ink else style.card,
                        textColor = if (active) Color.WHITE else style.muted,
                        strokeColor = if (active) null else style.border,
                        textSizeSp = 12.5f,
                        padH = 14,
                        padV = 8,
                    ).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { marginEnd = style.dp(8) }
                        setOnClickListener {
                            if (selectedKind != kind) {
                                selectedKind = kind
                                selectedPolicy = VaultPolicyMode.defaultFor(kind, settings)
                                requireBiometric = (kind == VaultKind.CARD)
                                renderCategoryPills()
                                renderForm()
                                renderPolicySelector()
                            }
                        }
                    })
                }
            }

            renderCategoryPills()
            renderForm()
            renderPolicySelector()
            container
        }
    }

    private fun sectionHeading(activity: Activity, style: VaultStyle, text: String): TextView = TextView(activity).apply {
        this.text = text
        setTextColor(style.ink)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        typeface = style.headingFont
        setPadding(0, style.dp(4), 0, style.dp(8))
    }

    private fun fieldBlock(activity: Activity, style: VaultStyle, label: String, input: View): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = style.dp(10) }
            addView(TextView(activity).apply {
                text = label
                setTextColor(style.muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = style.mediumFont
                setPadding(style.dp(2), 0, 0, style.dp(4))
            })
            addView(input)
        }

    private fun styledField(activity: Activity, style: VaultStyle, hintText: String, initial: String): EditText =
        EditText(activity).apply {
            hint = hintText
            setText(initial)
            setTextColor(style.ink)
            setHintTextColor(Color.parseColor("#9B9BA6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = style.bodyFont
            isSingleLine = true
            background = style.rounded(style.card, 12f, style.border, 1f)
            setPadding(style.dp(13), style.dp(11), style.dp(13), style.dp(11))
        }

    private fun secretField(
        activity: Activity,
        style: VaultStyle,
        hintText: String,
        numeric: Boolean = false,
    ): Pair<LinearLayout, EditText> {
        var visible = false
        val hiddenType = if (numeric) {
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        } else {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val plainType = if (numeric) {
            InputType.TYPE_CLASS_NUMBER
        } else {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        val wrap = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = style.rounded(style.card, 12f, style.border, 1f)
            setPadding(style.dp(13), style.dp(4), style.dp(8), style.dp(4))
        }
        val input = EditText(activity).apply {
            hint = hintText
            setTextColor(style.ink)
            setHintTextColor(Color.parseColor("#9B9BA6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = style.bodyFont
            isSingleLine = true
            background = null
            inputType = hiddenType
            setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
            setPadding(0, style.dp(7), style.dp(8), style.dp(7))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val toggle = style.pill("Show", style.chipBg, style.ink, textSizeSp = 11f, padH = 9, padV = 5).apply {
            setOnClickListener {
                visible = !visible
                input.inputType = if (visible) plainType else hiddenType
                input.setSelection(input.text.length)
                text = if (visible) "Hide" else "Show"
            }
        }
        wrap.addView(input)
        wrap.addView(toggle)
        return wrap to input
    }

    private fun simpleWatcher(onChanged: (String) -> Unit): TextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) { onChanged(s?.toString().orEmpty()) }
    }
}

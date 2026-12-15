package org.taku.vault

import android.app.Activity
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class VaultActivity : Activity() {
    private lateinit var style: VaultStyle
    private lateinit var store: VaultStore
    private val mainHandler = Handler(Looper.getMainLooper())

    private var activeTab = 0 // 0 = Vault, 1 = Audit, 2 = Settings
    private var selectedCategory: String? = null
    private var selectedAuditFilter: String? = null // null=all, "filled", "blocked", "denied"
    private var searchQuery: String = ""

    private lateinit var tabBarContainer: LinearLayout
    private lateinit var bodyContainer: LinearLayout
    private var clipboardClearTask: Runnable? = null

    private val storeListener: () -> Unit = {
        mainHandler.post { renderBody() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Hard security requirement: prevent screenshots / recents thumbnails of Vault secrets
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        style = VaultStyle(this)
        store = VaultStore.get(this)
        setContentView(buildRoot())
        store.addChangeListener(storeListener)
        renderTabs()
        renderBody()
    }

    override fun onDestroy() {
        store.removeChangeListener(storeListener)
        clipboardClearTask?.let { mainHandler.removeCallbacks(it) }
        super.onDestroy()
    }

    private fun buildRoot(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(style.wall)
            fitsSystemWindows = true
        }

        // Top Bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(20), style.dp(16), style.dp(20), style.dp(10))
        }

        header.addView(ImageView(this).apply {
            setImageResource(R.drawable.vault_icon)
            layoutParams = LinearLayout.LayoutParams(style.dp(36), style.dp(36)).apply {
                marginEnd = style.dp(12)
            }
        })

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            setTextColor(style.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = style.headingFont
        })
        val backend = store.capabilities().optString("keystoreBackend", "tee").uppercase(Locale.ROOT)
        titleRow.addView(style.pill(
            label = if (backend == "STRONGBOX") "StrongBox" else "Keystore TEE",
            bgColor = style.successSoft,
            textColor = style.success,
            textSizeSp = 10.5f,
            padH = 8,
            padV = 3,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = style.dp(8) }
        })
        titleCol.addView(titleRow)
        titleCol.addView(TextView(this).apply {
            text = getString(R.string.vault_subtitle)
            setTextColor(style.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = style.bodyFont
        })
        header.addView(titleCol)

        header.addView(style.pill(
            label = getString(R.string.vault_add),
            bgColor = style.accent,
            textColor = Color.WHITE,
            textSizeSp = 13f,
            padH = 14,
            padV = 8,
        ).apply {
            setOnClickListener { VaultEditorSheet.show(this@VaultActivity, style, store) }
        })
        root.addView(header)

        // Segmented Tabs
        tabBarContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(style.dp(20), style.dp(2), style.dp(20), style.dp(10))
        }
        root.addView(tabBarContainer)

        // Dynamic Scroll Body
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        bodyContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(20), style.dp(2), style.dp(20), style.dp(36))
        }
        scroll.addView(bodyContainer)
        root.addView(scroll)
        return root
    }

    private fun renderTabs() {
        tabBarContainer.removeAllViews()
        val tabs = listOf(
            getString(R.string.vault_tab_items),
            getString(R.string.vault_tab_audit),
            getString(R.string.vault_tab_settings),
        )
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = style.rounded(style.chipBg, 14f)
            setPadding(style.dp(4), style.dp(4), style.dp(4), style.dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        tabs.forEachIndexed { idx, label ->
            val selected = idx == activeTab
            wrapper.addView(TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = if (selected) style.mediumFont else style.bodyFont
                setTextColor(if (selected) style.ink else style.muted)
                background = if (selected) style.rounded(style.card, 11f, style.border, 1f) else null
                setPadding(style.dp(12), style.dp(9), style.dp(12), style.dp(9))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    if (activeTab != idx) {
                        activeTab = idx
                        renderTabs()
                        renderBody()
                    }
                }
            })
        }
        tabBarContainer.addView(wrapper)
    }

    private fun renderBody() {
        bodyContainer.removeAllViews()
        when (activeTab) {
            0 -> renderVaultTab()
            1 -> renderAuditTab()
            2 -> renderSettingsTab()
        }
    }

    // -------------------------------------------------------------------------
    // Vault Dashboard Tab
    // -------------------------------------------------------------------------

    private fun renderVaultTab() {
        val settings = store.readSettings()
        val allItems = store.listItems(includeHidden = true)
        val health = store.healthSummary(includeHidden = true)
        val liveOtps = store.activeEphemeralOtps()

        // 1. Live Ephemeral SMS OTP Banner (if any active in RAM)
        if (liveOtps.isNotEmpty()) {
            liveOtps.forEach { otp ->
                val banner = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = style.rounded(style.accentSoft, 16f, style.accent, 1.5f)
                    setPadding(style.dp(14), style.dp(11), style.dp(14), style.dp(11))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = style.dp(10) }
                }
                val col = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(TextView(this).apply {
                    text = "● ${otp.label} (RAM-only)"
                    setTextColor(style.accent)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    typeface = style.mediumFont
                })
                col.addView(TextView(this).apply {
                    text = "${otp.maskedHint} · Ready for blind fill"
                    setTextColor(style.ink)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                })
                banner.addView(col)
                banner.addView(style.pill("Burn", style.accent, Color.WHITE, textSizeSp = 11.5f, padH = 11, padV = 5).apply {
                    setOnClickListener {
                        store.burnEphemeralOtp(otp.vaultId)
                        Toast.makeText(this@VaultActivity, "Ephemeral OTP wiped from RAM", Toast.LENGTH_SHORT).show()
                    }
                })
                bodyContainer.addView(banner)
            }
        }

        // 2. Studio Obsidian Hero Card
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#232327"), Color.parseColor("#161619")),
            ).apply {
                cornerRadius = style.dp(20).toFloat()
                setStroke(style.dp(1).coerceAtLeast(1), Color.parseColor("#323239"))
            }
            setPadding(style.dp(18), style.dp(16), style.dp(18), style.dp(16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = style.dp(12) }
        }

        // Hero top row: Blind-fill kill switch pill + Security Health pill
        val heroTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val blindFillPill = style.pill(
            label = if (settings.agentAccessEnabled) "● Blind-Fill Ready" else "● Agent Paused",
            bgColor = if (settings.agentAccessEnabled) Color.parseColor("#233D2E") else Color.parseColor("#3D2323"),
            textColor = if (settings.agentAccessEnabled) Color.parseColor("#75E2A3") else Color.parseColor("#FF9B9B"),
            textSizeSp = 11.5f,
            padH = 10,
            padV = 5,
        ).apply {
            setOnClickListener {
                val next = !settings.agentAccessEnabled
                store.updateSettings(JSONObject().put("agentAccessEnabled", next), "gui")
                Toast.makeText(
                    this@VaultActivity,
                    if (next) "Agent blind-fill enabled" else "Agent blind-fill paused & active grants revoked",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
        heroTop.addView(blindFillPill)
        heroTop.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })

        val score = health.optInt("score", 100)
        val alertCount = health.optInt("weakCount", 0) + health.optInt("reusedCount", 0) + health.optInt("expiringCardsCount", 0)
        val healthPill = style.pill(
            label = if (alertCount == 0) "Health $score%" else "Health $score% · $alertCount alert${if (alertCount == 1) "" else "s"}",
            bgColor = if (alertCount == 0) Color.parseColor("#2A2A32") else Color.parseColor("#3D2B1D"),
            textColor = if (alertCount == 0) Color.parseColor("#E8E8EE") else Color.parseColor("#FFB478"),
            textSizeSp = 11.5f,
            padH = 10,
            padV = 5,
        ).apply {
            setOnClickListener { showHealthSheet(health) }
        }
        heroTop.addView(healthPill)
        hero.addView(heroTop)

        // Hero 4-metric telemetry strip
        val statsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, style.dp(14), 0, style.dp(14))
        }
        val counts = listOf(
            "LOGINS" to allItems.count { it.kind == VaultKind.LOGIN },
            "CARDS" to allItems.count { it.kind == VaultKind.CARD },
            "2FA" to allItems.count { it.kind == VaultKind.TOTP },
            "API KEYS" to allItems.count { it.kind == VaultKind.API_KEY },
        )
        counts.forEachIndexed { idx, (label, count) ->
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = style.rounded(Color.parseColor("#24242B"), 12f)
                setPadding(style.dp(10), style.dp(8), style.dp(10), style.dp(8))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < counts.lastIndex) marginEnd = style.dp(7)
                }
            }
            cell.addView(TextView(this).apply {
                text = count.toString()
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                typeface = style.headingFont
            })
            cell.addView(TextView(this).apply {
                text = label
                setTextColor(Color.parseColor("#9494A3"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                typeface = style.mediumFont
                letterSpacing = 0.06f
            })
            statsRow.addView(cell)
        }
        hero.addView(statsRow)

        // Hero Quick-Add Bar
        hero.addView(TextView(this).apply {
            text = "QUICK ADD"
            setTextColor(Color.parseColor("#8A8A98"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = style.mediumFont
            letterSpacing = 0.08f
            setPadding(style.dp(2), 0, 0, style.dp(6))
        })
        val quickRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val quickAdds = listOf(
            VaultKind.LOGIN to "Login",
            VaultKind.CARD to "Card",
            VaultKind.TOTP to "2FA",
            VaultKind.API_KEY to "API Key",
        )
        quickAdds.forEachIndexed { idx, (kind, label) ->
            quickRow.addView(style.pill(
                label = label,
                bgColor = Color.parseColor("#2C2C34"),
                textColor = Color.WHITE,
                strokeColor = Color.parseColor("#3B3B45"),
                textSizeSp = 12f,
                padH = 10,
                padV = 7,
            ).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < quickAdds.lastIndex) marginEnd = style.dp(6)
                }
                setOnClickListener { VaultEditorSheet.show(this@VaultActivity, style, store, initialKind = kind) }
            })
        }
        hero.addView(quickRow)
        bodyContainer.addView(hero)

        // 3. Search Bar
        val searchBox = EditText(this).apply {
            hint = getString(R.string.vault_search_hint)
            setText(searchQuery)
            setSelection(searchQuery.length)
            setTextColor(style.ink)
            setHintTextColor(style.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = style.bodyFont
            isSingleLine = true
            background = style.rounded(style.card, 14f, style.border, 1f)
            setPadding(style.dp(14), style.dp(11), style.dp(14), style.dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = style.dp(10) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    searchQuery = s?.toString().orEmpty()
                    renderItemListOnly()
                }
            })
        }
        bodyContainer.addView(searchBox)

        // 4. Category Filter Pills
        val catScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = style.dp(12) }
        }
        val catRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val categories = listOf(
            null to getString(R.string.vault_cat_all),
            VaultKind.LOGIN to getString(R.string.vault_cat_login),
            VaultKind.CARD to getString(R.string.vault_cat_card),
            VaultKind.TOTP to getString(R.string.vault_cat_totp),
            VaultKind.API_KEY to getString(R.string.vault_cat_api_key),
            VaultKind.IDENTITY to getString(R.string.vault_cat_identity),
        )
        categories.forEach { (kind, label) ->
            val active = selectedCategory == kind
            catRow.addView(style.pill(
                label = label,
                bgColor = if (active) style.ink else style.card,
                textColor = if (active) Color.WHITE else style.muted,
                strokeColor = if (active) null else style.border,
                textSizeSp = 12.5f,
                padH = 13,
                padV = 7,
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = style.dp(8) }
                setOnClickListener {
                    selectedCategory = kind
                    renderBody()
                }
            })
        }
        catScroll.addView(catRow)
        bodyContainer.addView(catScroll)

        val listHolder = LinearLayout(this).apply {
            tag = "items_list_holder"
            orientation = LinearLayout.VERTICAL
        }
        bodyContainer.addView(listHolder)
        renderItemListOnly()
    }

    private fun renderItemListOnly() {
        val listHolder = bodyContainer.findViewWithTag<LinearLayout>("items_list_holder") ?: return
        listHolder.removeAllViews()
        val items = store.listItems(
            kind = selectedCategory,
            query = searchQuery.takeIf { it.isNotBlank() },
            includeHidden = true,
        ).filter { it.kind != VaultKind.EPHEMERAL_OTP }

        if (items.isEmpty()) {
            val emptyGhost = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setColor(Color.TRANSPARENT)
                    cornerRadius = style.dp(18).toFloat()
                    setStroke(
                        style.dp(1).coerceAtLeast(1),
                        Color.parseColor("#D6D6DC"),
                        style.dp(6).toFloat(),
                        style.dp(5).toFloat(),
                    )
                }
                setPadding(style.dp(24), style.dp(28), style.dp(24), style.dp(28))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = style.dp(4) }
                addView(TextView(this@VaultActivity).apply {
                    text = getString(R.string.vault_empty_title)
                    setTextColor(Color.parseColor("#6E6E77"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    typeface = style.headingFont
                    gravity = Gravity.CENTER
                })
                addView(TextView(this@VaultActivity).apply {
                    text = getString(R.string.vault_empty_desc)
                    setTextColor(Color.parseColor("#8F8F99"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = style.bodyFont
                    gravity = Gravity.CENTER
                    setPadding(0, style.dp(6), 0, 0)
                })
            }
            listHolder.addView(emptyGhost)
            return
        }

        items.forEach { item ->
            val card = style.cardContainer(14).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = style.dp(10) }
                setOnClickListener {
                    VaultDetailSheet.show(
                        activity = this@VaultActivity,
                        style = style,
                        store = store,
                        initialMeta = item,
                        authenticate = ::authenticateUser,
                        copySensitive = ::copySensitiveWithAutoClear,
                    )
                }
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            // Rich Kind Emblem (Mini Credit Card chip for cards, crisp badge for others)
            val badge = if (item.kind == VaultKind.CARD) {
                val brand = item.publicFields["brand"]?.uppercase(Locale.ROOT)?.take(4) ?: "CARD"
                TextView(this).apply {
                    text = brand
                    setTextColor(Color.parseColor("#FFF3EFE4"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    typeface = style.headingFont
                    gravity = Gravity.CENTER
                    background = GradientDrawable(
                        GradientDrawable.Orientation.TL_BR,
                        intArrayOf(Color.parseColor("#2A2A32"), Color.parseColor("#141418")),
                    ).apply {
                        cornerRadius = style.dp(9).toFloat()
                        setStroke(style.dp(1).coerceAtLeast(1), style.accent)
                    }
                    layoutParams = LinearLayout.LayoutParams(style.dp(48), style.dp(34)).apply {
                        marginEnd = style.dp(12)
                    }
                }
            } else {
                val (badgeText, badgeColor) = style.kindBadge(item.kind)
                TextView(this).apply {
                    text = badgeText
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    typeface = style.headingFont
                    gravity = Gravity.CENTER
                    background = style.rounded(badgeColor, 10f)
                    layoutParams = LinearLayout.LayoutParams(style.dp(48), style.dp(34)).apply {
                        marginEnd = style.dp(12)
                    }
                }
            }
            topRow.addView(badge)

            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = style.dp(8)
                }
            }
            infoCol.addView(TextView(this).apply {
                text = item.label
                setTextColor(style.ink)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                typeface = style.mediumFont
            })
            infoCol.addView(TextView(this).apply {
                text = item.maskedHint
                setTextColor(style.muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = style.bodyFont
            })
            topRow.addView(infoCol)

            val (polBg, polFg) = style.policyColors(item.policy.mode)
            topRow.addView(style.pill(
                label = style.policyLabel(item.policy.mode),
                bgColor = polBg,
                textColor = polFg,
                textSizeSp = 11f,
                padH = 9,
                padV = 4,
            ))
            card.addView(topRow)

            // Bound targets + biometric indicator strip
            val targets = (item.bindings.origins.mapNotNull(::extractHost) + item.bindings.packages + item.bindings.allowedHttpHosts).distinct()
            val footerParts = ArrayList<String>()
            if (targets.isNotEmpty()) footerParts.add(targets.take(2).joinToString(" · "))
            if (item.policy.requireBiometric) footerParts.add("Biometric")
            if (item.bindings.approvedOrigins.isNotEmpty()) footerParts.add("${item.bindings.approvedOrigins.size} approved site(s)")
            if (footerParts.isNotEmpty()) {
                card.addView(TextView(this).apply {
                    text = footerParts.joinToString("  ·  ")
                    setTextColor(style.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = style.bodyFont
                    setPadding(style.dp(60), style.dp(7), 0, 0)
                })
            }

            listHolder.addView(card)
        }
    }

    private fun showHealthSheet(health: JSONObject) {
        val score = health.optInt("score", 100)
        TakuSheet.show(
            activity = this,
            style = style,
            title = "Vault Security Health",
            subtitle = "Computed locally inside Vault · Zero secrets exposed",
        ) { dialog ->
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

            val scoreCard = style.cardContainer(16).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = style.dp(12) }
            }
            val scoreColor = when {
                score >= 85 -> style.success
                score >= 60 -> style.warn
                else -> style.danger
            }
            scoreCard.addView(TextView(this).apply {
                text = "$score / 100"
                setTextColor(scoreColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
                typeface = style.headingFont
            })
            scoreCard.addView(TextView(this).apply {
                text = when {
                    score >= 90 -> "Excellent posture — your Vault credentials are strong and well-bound."
                    score >= 70 -> "Good posture — review the items below to strengthen your Vault."
                    else -> "Action recommended — rotate weak or reused passwords below."
                }
                setTextColor(style.muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(0, style.dp(4), 0, 0)
            })
            col.addView(scoreCard)

            fun addAlertGroup(title: String, arr: JSONArray?, badgeColor: Int, bgColor: Int, hintKey: String? = null) {
                if (arr == null || arr.length() == 0) return
                val groupCard = style.cardContainer(14).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = style.dp(10) }
                }
                groupCard.addView(style.pill("$title (${arr.length()})", bgColor, badgeColor, textSizeSp = 11.5f, padH = 10, padV = 4).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = style.dp(8) }
                })
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val vid = obj.optString("vaultId")
                    val lbl = obj.optString("label")
                    val extra = hintKey?.let { obj.optString(it, "") }.orEmpty()
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, style.dp(6), 0, style.dp(6))
                    }
                    row.addView(TextView(this).apply {
                        text = if (extra.isNotEmpty()) "$lbl · $extra" else lbl
                        setTextColor(style.ink)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        typeface = style.mediumFont
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    row.addView(style.pill("Fix", style.ink, Color.WHITE, textSizeSp = 11f, padH = 10, padV = 5).apply {
                        setOnClickListener {
                            dialog.dismiss()
                            runCatching { store.getItem(vid, includeHidden = true) }.getOrNull()?.let { target ->
                                VaultEditorSheet.show(this@VaultActivity, style, store, existing = target)
                            }
                        }
                    })
                    groupCard.addView(row)
                }
                col.addView(groupCard)
            }

            addAlertGroup("Weak Passwords", health.optJSONArray("weakItems"), style.danger, style.dangerSoft, "strength")
            addAlertGroup("Reused Passwords", health.optJSONArray("reusedItems"), style.danger, style.dangerSoft)
            addAlertGroup("Expiring / Expired Cards", health.optJSONArray("expiringCards"), style.warn, style.warnSoft, "maskedHint")
            addAlertGroup("Unbound Logins (Add Website Origin)", health.optJSONArray("unboundLogins"), style.muted, style.chipBg)

            col
        }
    }

    // -------------------------------------------------------------------------
    // Audit Tab
    // -------------------------------------------------------------------------

    private fun renderAuditTab() {
        val allEntries = store.listAudit(limit = 100)
        val approvedCount = allEntries.count { it.outcome == "approved" || it.outcome == "auto_allowed" }
        val blockedCount = allEntries.count { it.outcome == "blocked" || it.outcome == "denied" }

        // Summary Telemetry Row
        val summaryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = style.dp(10) }
        }
        listOf(
            Triple("TOTAL", allEntries.size.toString(), style.ink),
            Triple("BLIND FILLS", approvedCount.toString(), style.success),
            Triple("BLOCKED / DENIED", blockedCount.toString(), style.danger),
        ).forEachIndexed { idx, (label, count, color) ->
            val tile = style.cardContainer(12).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < 2) marginEnd = style.dp(8)
                }
            }
            tile.addView(TextView(this).apply {
                text = count
                setTextColor(color)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                typeface = style.headingFont
            })
            tile.addView(TextView(this).apply {
                text = label
                setTextColor(style.muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                typeface = style.mediumFont
                letterSpacing = 0.05f
            })
            summaryRow.addView(tile)
        }
        bodyContainer.addView(summaryRow)

        // Filter Pills
        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = style.dp(12) }
        }
        listOf(
            null to "All",
            "filled" to "Blind Fills",
            "blocked" to "Blocked",
            "denied" to "Denied",
        ).forEach { (key, label) ->
            val active = selectedAuditFilter == key
            filterRow.addView(style.pill(
                label = label,
                bgColor = if (active) style.ink else style.card,
                textColor = if (active) Color.WHITE else style.muted,
                strokeColor = if (active) null else style.border,
                textSizeSp = 12f,
                padH = 12,
                padV = 6,
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = style.dp(7) }
                setOnClickListener {
                    selectedAuditFilter = key
                    renderBody()
                }
            })
        }
        bodyContainer.addView(filterRow)

        val entries = allEntries.filter { e ->
            when (selectedAuditFilter) {
                "filled" -> e.outcome == "approved" || e.outcome == "auto_allowed"
                "blocked" -> e.outcome == "blocked"
                "denied" -> e.outcome == "denied"
                else -> true
            }
        }
        if (entries.isEmpty()) {
            bodyContainer.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setColor(Color.TRANSPARENT)
                    cornerRadius = style.dp(18).toFloat()
                    setStroke(
                        style.dp(1).coerceAtLeast(1),
                        Color.parseColor("#D6D6DC"),
                        style.dp(6).toFloat(),
                        style.dp(5).toFloat(),
                    )
                }
                setPadding(style.dp(24), style.dp(26), style.dp(24), style.dp(26))
                addView(TextView(this@VaultActivity).apply {
                    text = getString(R.string.vault_audit_empty)
                    setTextColor(Color.parseColor("#8F8F99"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = style.bodyFont
                    gravity = Gravity.CENTER
                })
            })
            return
        }

        val fmt = SimpleDateFormat("MMM d · HH:mm:ss", Locale.getDefault())
        entries.forEach { entry ->
            val card = style.cardContainer(13).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = style.dp(8) }
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = style.dp(8)
                }
            }
            col.addView(TextView(this).apply {
                text = "${entry.label} · ${entry.action}"
                setTextColor(style.ink)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = style.mediumFont
            })
            val details = buildString {
                append(fmt.format(Date(entry.timestampMs)))
                if (entry.targetOriginOrPkg.isNotEmpty()) append(" · ").append(entry.targetOriginOrPkg)
                if (entry.fieldsUsed.isNotEmpty()) append(" · [").append(entry.fieldsUsed.joinToString(", ")).append("]")
                if (!entry.reason.isNullOrEmpty()) append(" · ").append(entry.reason)
            }
            col.addView(TextView(this).apply {
                text = details
                setTextColor(style.muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = style.bodyFont
                setPadding(0, style.dp(3), 0, 0)
            })
            row.addView(col)

            val (bg, fg) = when (entry.outcome) {
                "approved", "auto_allowed", "created", "updated" -> style.successSoft to style.success
                "denied", "blocked" -> style.dangerSoft to style.danger
                else -> style.chipBg to style.muted
            }
            row.addView(style.pill(entry.outcome, bg, fg, textSizeSp = 11f, padH = 9, padV = 4))
            card.addView(row)
            bodyContainer.addView(card)
        }
    }

    // -------------------------------------------------------------------------
    // Settings Tab
    // -------------------------------------------------------------------------

    private fun renderSettingsTab() {
        val current = store.readSettings()
        val card = style.cardContainer(16)

        fun addToggle(title: String, desc: String, checked: Boolean, onChange: (Boolean) -> Unit) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, style.dp(10), 0, style.dp(10))
            }
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = style.dp(12)
                }
            }
            textCol.addView(TextView(this).apply {
                text = title
                setTextColor(style.ink)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                typeface = style.mediumFont
            })
            textCol.addView(TextView(this).apply {
                text = desc
                setTextColor(style.muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = style.bodyFont
            })
            row.addView(textCol)
            row.addView(TakuSwitchView(this, style, checked, onChange))
            card.addView(row)
            card.addView(style.divider())
        }

        addToggle(
            "Agent Blind-Fill Access",
            "Allow Taku Agent to discover safe hints and blindly fill credentials under your policies. Turning off revokes all active grants immediately.",
            current.agentAccessEnabled,
        ) { enabled ->
            store.updateSettings(JSONObject().put("agentAccessEnabled", enabled), "gui")
        }

        addToggle(
            "Mask Filled Fields in Screenshots",
            "Redact filled credit card and input bounding boxes before BScreen frames reach the agent.",
            current.maskFilledFieldsInScreenshots,
        ) { enabled ->
            store.updateSettings(JSONObject().put("maskFilledFieldsInScreenshots", enabled), "gui")
        }

        addToggle(
            "Capture SMS Verification Codes",
            "Opt-in: route blocked SMS OTPs into a 120-second RAM-only Vault slot for blind 2FA fill.",
            current.captureSmsOtp,
        ) { enabled ->
            store.updateSettings(JSONObject().put("captureSmsOtp", enabled), "gui")
        }

        addToggle(
            "Developer: Fill Loopback Test Pages",
            "Let agent fills target http://localhost and http://127.0.0.1 pages. Any app can serve those, so leave this off outside testing. Such pages are never remembered with Always allow.",
            current.allowLoopbackWebFills,
        ) { enabled ->
            store.updateSettings(JSONObject().put("allowLoopbackWebFills", enabled), "gui")
        }

        // Android AutofillService link
        val autofillRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, style.dp(12), 0, style.dp(4))
        }
        val afCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        afCol.addView(TextView(this).apply {
            text = "Android Autofill Service"
            setTextColor(style.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = style.mediumFont
        })
        val enabled = store.capabilities().optBoolean("autofillEnabled", false)
        afCol.addView(TextView(this).apply {
            text = if (enabled) "Taku Vault is active for system autofill" else "Enable Taku Vault for manual app & web autofill"
            setTextColor(style.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = style.bodyFont
        })
        autofillRow.addView(afCol)
        autofillRow.addView(style.pill(
            label = if (enabled) "Active" else "Configure",
            bgColor = if (enabled) style.successSoft else style.ink,
            textColor = if (enabled) style.success else Color.WHITE,
            textSizeSp = 12f,
            padH = 12,
            padV = 7,
        ).apply {
            setOnClickListener {
                runCatching {
                    val intent = Intent(Settings.ACTION_REQUEST_SET_AUTOFILL_SERVICE).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                }
            }
        })
        card.addView(autofillRow)
        bodyContainer.addView(card)

        // How Agent Policies Work Guide Card
        val guideCard = style.cardContainer(16).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = style.dp(12) }
        }
        guideCard.addView(TextView(this).apply {
            text = getString(R.string.vault_policy_guide_title)
            setTextColor(style.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = style.headingFont
        })
        guideCard.addView(TextView(this).apply {
            text = getString(R.string.vault_policy_guide_intro)
            setTextColor(style.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = style.bodyFont
            setPadding(0, style.dp(4), 0, style.dp(10))
        })
        val allModes = listOf(
            VaultPolicyMode.CONFIRM_ALWAYS,
            VaultPolicyMode.CONFIRM_PER_ORIGIN,
            VaultPolicyMode.AUTO_FOR_BOUND_ORIGIN,
            VaultPolicyMode.NEVER_AGENT,
        )
        allModes.forEachIndexed { idx, mode ->
            val (bg, fg) = style.policyColors(mode)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, style.dp(8), 0, style.dp(8))
            }
            row.addView(style.pill(style.policyLabel(mode), bg, fg, textSizeSp = 11.5f, padH = 10, padV = 4).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            })
            row.addView(TextView(this).apply {
                text = style.policyDescription(mode)
                setTextColor(style.ink)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = style.bodyFont
                setPadding(0, style.dp(5), 0, 0)
            })
            guideCard.addView(row)
            if (idx < allModes.lastIndex) guideCard.addView(style.divider())
        }
        bodyContainer.addView(guideCard)
    }

    // -------------------------------------------------------------------------
    // Sensitive Clipboard & Biometric Auth
    // -------------------------------------------------------------------------

    private fun copySensitiveWithAutoClear(label: String, secret: String) {
        val cm = getSystemService(ClipboardManager::class.java) ?: return
        val clip = ClipData.newPlainText(label, secret).apply {
            description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        cm.setPrimaryClip(clip)
        Toast.makeText(this, "Copied $label (auto-clears in 30s)", Toast.LENGTH_SHORT).show()
        clipboardClearTask?.let { mainHandler.removeCallbacks(it) }
        val task = Runnable { runCatching { cm.clearPrimaryClip() } }
        clipboardClearTask = task
        mainHandler.postDelayed(task, 30_000L)
    }

    private fun authenticateUser(title: String, onSuccess: () -> Unit) {
        val km = getSystemService(KeyguardManager::class.java)
        if (km?.isDeviceSecure != true) {
            onSuccess()
            return
        }
        val prompt = BiometricPrompt.Builder(this)
            .setTitle(title)
            .setSubtitle("Verify identity to access Taku Vault")
            .setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
            .build()
        prompt.authenticate(
            CancellationSignal(),
            mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onSuccess()
                }
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    Toast.makeText(this@VaultActivity, errString, Toast.LENGTH_SHORT).show()
                }
            },
        )
    }
}

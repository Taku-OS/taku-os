package org.taku.vault

import android.app.Activity
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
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
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import org.agentos.design.TakuButtonHierarchy
import org.agentos.design.TakuHeader
import org.agentos.design.TakuIcon
import org.agentos.design.TakuListRow
import org.agentos.design.TakuListRowType
import org.agentos.design.TakuRadius
import org.agentos.design.TakuSearchField
import org.agentos.design.TakuShapes
import org.agentos.design.TakuSize
import org.agentos.design.TakuSpace
import org.agentos.design.TakuText
import org.agentos.design.TakuToggle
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
        val colors = style.colors
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(colors.backgroundsPrimary)
            fitsSystemWindows = true
        }

        // Top Bar: the design system's header, with Add as its trailing control.
        root.addView(TakuHeader(this).apply {
            setTitle(getString(R.string.app_name))
            setAction(true, TakuIcon.PLUS, getString(R.string.vault_add)) {
                VaultEditorSheet.show(this@VaultActivity, style, store)
            }
        })

        val intro = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(style.dp(TakuSpace.STANDARD), 0, style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.REGULAR))
        }
        intro.addView(style.text(getString(R.string.vault_subtitle), TakuText.CAPTION_12_COMPACT, colors.labelsSecondary).apply {
            gravity = Gravity.CENTER
        })
        val backend = store.capabilities().optString("keystoreBackend", "tee").uppercase(Locale.ROOT)
        intro.addView(style.tag(
            if (backend == "STRONGBOX") "StrongBox" else "Keystore TEE",
            VaultStyle.Tone.POSITIVE,
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = style.dp(TakuSpace.SMALL) }
        })
        root.addView(intro)

        // Segmented Tabs
        tabBarContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(style.dp(TakuSpace.STANDARD), 0, style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.REGULAR))
        }
        root.addView(tabBarContainer)

        // Dynamic Scroll Body
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        bodyContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.EXTRA_TIGHT), style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.LARGE))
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
        // The design system has no segmented control (spec/controls-navigation.md §10): the
        // selected tab is a Primary button and the others Tertiary, on the tag fill.
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = TakuShapes.fill(this@VaultActivity, style.colors.fillsTagBackground, TakuRadius.FULL)
            val pad = style.dp(TakuSpace.TIGHT)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        tabs.forEachIndexed { idx, label ->
            val selected = idx == activeTab
            wrapper.addView(style.button(label, if (selected) TakuButtonHierarchy.PRIMARY else TakuButtonHierarchy.TERTIARY).apply {
                isSelected = selected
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

    private fun fullWidth(bottomMarginDp: Float = TakuSpace.STANDARD): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = style.dp(bottomMarginDp) }

    /** The empty state of a list: app-local, the design system has none. */
    private fun emptyState(title: String?, description: String): View = style.card(TakuSpace.SECTION).apply {
        gravity = Gravity.CENTER_HORIZONTAL
        if (title != null) {
            addView(style.text(title, TakuText.LABEL_16).apply { gravity = Gravity.CENTER })
        }
        addView(style.text(description, TakuText.BODY_14, style.colors.labelsSecondary).apply {
            gravity = Gravity.CENTER
            if (title != null) setPadding(0, style.dp(TakuSpace.SMALL), 0, 0)
        })
    }

    // -------------------------------------------------------------------------
    // Vault Dashboard Tab
    // -------------------------------------------------------------------------

    private fun renderVaultTab() {
        val colors = style.colors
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
                    background = TakuShapes.fill(this@VaultActivity, colors.fillsTagBackground, TakuRadius.COMPACT_CARDS, colors.accentsBrand, TakuSize.DIVIDER)
                    setPadding(style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.REGULAR))
                    layoutParams = fullWidth(TakuSpace.SMALL)
                }
                val col = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = style.dp(TakuSpace.SMALL)
                    }
                }
                col.addView(style.text("● ${otp.label} (RAM-only)", TakuText.LABEL_14))
                col.addView(style.text("${otp.maskedHint} · Ready for blind fill", TakuText.CAPTION_12_COMPACT, colors.labelsSecondary).apply {
                    setPadding(0, style.dp(TakuSpace.EXTRA_TIGHT), 0, 0)
                })
                banner.addView(col)
                banner.addView(style.button("Burn", TakuButtonHierarchy.ATTENTION).apply {
                    setOnClickListener {
                        store.burnEphemeralOtp(otp.vaultId)
                        Toast.makeText(this@VaultActivity, "Ephemeral OTP wiped from RAM", Toast.LENGTH_SHORT).show()
                    }
                })
                bodyContainer.addView(banner)
            }
        }

        // 2. Summary Card
        val hero = style.card().apply { layoutParams = fullWidth(TakuSpace.REGULAR) }

        // Summary top row: Blind-fill kill switch + Security Health
        val heroTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val blindFillPill = style.button(
            if (settings.agentAccessEnabled) "● Blind-Fill Ready" else "● Agent Paused",
            if (settings.agentAccessEnabled) TakuButtonHierarchy.SECONDARY else TakuButtonHierarchy.ATTENTION,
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
        val healthPill = style.button(
            if (alertCount == 0) "Health $score%" else "Health $score% · $alertCount alert${if (alertCount == 1) "" else "s"}",
            if (alertCount == 0) TakuButtonHierarchy.SECONDARY else TakuButtonHierarchy.ATTENTION,
        ).apply {
            setOnClickListener { showHealthSheet(health) }
        }
        heroTop.addView(healthPill)
        hero.addView(heroTop)

        // 4-metric telemetry strip
        val statsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, style.dp(TakuSpace.STANDARD), 0, style.dp(TakuSpace.STANDARD))
        }
        val counts = listOf(
            "LOGINS" to allItems.count { it.kind == VaultKind.LOGIN },
            "CARDS" to allItems.count { it.kind == VaultKind.CARD },
            "2FA" to allItems.count { it.kind == VaultKind.TOTP },
            "API KEYS" to allItems.count { it.kind == VaultKind.API_KEY },
        )
        counts.forEachIndexed { idx, (label, count) ->
            statsRow.addView(style.statTile(count.toString(), label).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < counts.lastIndex) marginEnd = style.dp(TakuSpace.SMALL)
                }
            })
        }
        hero.addView(statsRow)

        // Quick-Add Bar
        hero.addView(style.text("QUICK ADD", TakuText.LABEL_12, colors.labelsTertiary).apply {
            setPadding(0, 0, 0, style.dp(TakuSpace.SMALL))
        })
        val quickRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val quickAdds = listOf(
            VaultKind.LOGIN to "Login",
            VaultKind.CARD to "Card",
            VaultKind.TOTP to "2FA",
            VaultKind.API_KEY to "API Key",
        )
        quickAdds.forEachIndexed { idx, (kind, label) ->
            quickRow.addView(style.button(label, TakuButtonHierarchy.SECONDARY).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < quickAdds.lastIndex) marginEnd = style.dp(TakuSpace.COMPACT)
                }
                setOnClickListener { VaultEditorSheet.show(this@VaultActivity, style, store, initialKind = kind) }
            })
        }
        hero.addView(quickRow)
        bodyContainer.addView(hero)

        // 3. Search Bar
        val searchField = TakuSearchField(this).apply { layoutParams = fullWidth(TakuSpace.REGULAR) }
        searchField.editText.apply {
            hint = getString(R.string.vault_search_hint)
            setText(searchQuery)
            setSelection(searchQuery.length)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    searchQuery = s?.toString().orEmpty()
                    renderItemListOnly()
                }
            })
        }
        bodyContainer.addView(searchField)

        // 4. Category Filter Chips
        val catScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = fullWidth(TakuSpace.REGULAR)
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
            catRow.addView(style.chip(label, selectedCategory == kind).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = style.dp(TakuSpace.SMALL) }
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
        val colors = style.colors
        val items = store.listItems(
            kind = selectedCategory,
            query = searchQuery.takeIf { it.isNotBlank() },
            includeHidden = true,
        ).filter { it.kind != VaultKind.EPHEMERAL_OTP }

        if (items.isEmpty()) {
            listHolder.addView(emptyState(getString(R.string.vault_empty_title), getString(R.string.vault_empty_desc)).apply {
                layoutParams = fullWidth(TakuSpace.NONE)
            })
            return
        }

        val group = style.group()
        items.forEach { item ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                isClickable = true
                isFocusable = true
                val vertical = style.dp(TakuSpace.REGULAR)
                setPadding(0, vertical, 0, vertical)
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

            // Kind emblem: the card brand for cards, the kind's short name for others.
            val badgeText = if (item.kind == VaultKind.CARD) {
                item.publicFields["brand"]?.uppercase(Locale.ROOT)?.take(4) ?: "CARD"
            } else {
                style.kindBadge(item.kind)
            }
            topRow.addView(style.text(badgeText, TakuText.EMPHASIS_12).apply {
                gravity = Gravity.CENTER
                background = TakuShapes.fill(this@VaultActivity, colors.fillsControlBackground, TakuRadius.MEDIUM_ELEMENTS)
                layoutParams = LinearLayout.LayoutParams(style.dp(TakuSpace.SPACIOUS), style.dp(TakuSpace.LARGE)).apply {
                    marginEnd = style.dp(TakuSpace.REGULAR)
                }
            })

            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = style.dp(TakuSpace.SMALL)
                }
            }
            infoCol.addView(style.text(item.label, TakuText.BODY_16_24))
            infoCol.addView(style.text(item.maskedHint, TakuText.CAPTION_12_COMPACT, colors.labelsSecondary))
            topRow.addView(infoCol)
            topRow.addView(style.policyTag(item.policy.mode))
            card.addView(topRow)

            // Bound targets + biometric indicator strip
            val targets = (item.bindings.origins.mapNotNull(::extractHost) + item.bindings.packages + item.bindings.allowedHttpHosts).distinct()
            val footerParts = ArrayList<String>()
            if (targets.isNotEmpty()) footerParts.add(targets.take(2).joinToString(" · "))
            if (item.policy.requireBiometric) footerParts.add("Biometric")
            if (item.bindings.approvedOrigins.isNotEmpty()) footerParts.add("${item.bindings.approvedOrigins.size} approved site(s)")
            if (footerParts.isNotEmpty()) {
                card.addView(style.text(footerParts.joinToString("  ·  "), TakuText.CAPTION_12_COMPACT, colors.labelsTertiary).apply {
                    setPadding(style.dp(TakuSpace.SPACIOUS + TakuSpace.REGULAR), style.dp(TakuSpace.SMALL), 0, 0)
                })
            }

            group.addRow(card)
        }
        listHolder.addView(group)
    }

    private fun showHealthSheet(health: JSONObject) {
        val score = health.optInt("score", 100)
        val colors = style.colors
        TakuSheet.show(
            activity = this,
            style = style,
            title = "Vault Security Health",
            subtitle = "Computed locally inside Vault · Zero secrets exposed",
        ) { dialog ->
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

            val scoreCard = style.card().apply { layoutParams = fullWidth(TakuSpace.SECTION) }
            scoreCard.addView(style.text("$score / 100", TakuText.EMPHASIS_40, if (score >= 60) colors.labelsPrimary else colors.labelsDestructive))
            scoreCard.addView(style.text(
                when {
                    score >= 90 -> "Excellent posture — your Vault credentials are strong and well-bound."
                    score >= 70 -> "Good posture — review the items below to strengthen your Vault."
                    else -> "Action recommended — rotate weak or reused passwords below."
                },
                TakuText.BODY_14,
                colors.labelsSecondary,
            ).apply { setPadding(0, style.dp(TakuSpace.SMALL), 0, 0) })
            col.addView(scoreCard)

            fun addAlertGroup(title: String, arr: JSONArray?, hintKey: String? = null) {
                if (arr == null || arr.length() == 0) return
                val group = style.group("$title (${arr.length()})").apply { layoutParams = fullWidth(TakuSpace.SECTION) }
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val vid = obj.optString("vaultId")
                    val lbl = obj.optString("label")
                    val extra = hintKey?.let { obj.optString(it, "") }.orEmpty()
                    val row = style.row()
                    row.addView(style.text(if (extra.isNotEmpty()) "$lbl · $extra" else lbl, TakuText.BODY_16_24).apply {
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = style.dp(TakuSpace.SMALL)
                        }
                    })
                    row.addView(style.button("Fix", TakuButtonHierarchy.PRIMARY).apply {
                        setOnClickListener {
                            dialog.dismiss()
                            runCatching { store.getItem(vid, includeHidden = true) }.getOrNull()?.let { target ->
                                VaultEditorSheet.show(this@VaultActivity, style, store, existing = target)
                            }
                        }
                    })
                    group.addRow(row)
                }
                col.addView(group)
            }

            addAlertGroup("Weak Passwords", health.optJSONArray("weakItems"), "strength")
            addAlertGroup("Reused Passwords", health.optJSONArray("reusedItems"))
            addAlertGroup("Expiring / Expired Cards", health.optJSONArray("expiringCards"), "maskedHint")
            addAlertGroup("Unbound Logins (Add Website Origin)", health.optJSONArray("unboundLogins"))

            col
        }
    }

    // -------------------------------------------------------------------------
    // Audit Tab
    // -------------------------------------------------------------------------

    private fun renderAuditTab() {
        val colors = style.colors
        val allEntries = store.listAudit(limit = 100)
        val approvedCount = allEntries.count { it.outcome == "approved" || it.outcome == "auto_allowed" }
        val blockedCount = allEntries.count { it.outcome == "blocked" || it.outcome == "denied" }

        // Summary Telemetry Row
        val summaryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = fullWidth(TakuSpace.REGULAR)
        }
        listOf(
            Triple("TOTAL", allEntries.size.toString(), colors.labelsPrimary),
            Triple("BLIND FILLS", approvedCount.toString(), colors.labelsPrimary),
            Triple("BLOCKED / DENIED", blockedCount.toString(), if (blockedCount > 0) colors.labelsDestructive else colors.labelsPrimary),
        ).forEachIndexed { idx, (label, count, color) ->
            summaryRow.addView(style.statTile(count, label, color).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < 2) marginEnd = style.dp(TakuSpace.SMALL)
                }
            })
        }
        bodyContainer.addView(summaryRow)

        // Filter Chips
        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = fullWidth(TakuSpace.REGULAR)
        }
        listOf(
            null to "All",
            "filled" to "Blind Fills",
            "blocked" to "Blocked",
            "denied" to "Denied",
        ).forEach { (key, label) ->
            filterRow.addView(style.chip(label, selectedAuditFilter == key).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = style.dp(TakuSpace.SMALL) }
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
            bodyContainer.addView(emptyState(null, getString(R.string.vault_audit_empty)))
            return
        }

        val fmt = SimpleDateFormat("MMM d · HH:mm:ss", Locale.getDefault())
        val group = style.group()
        entries.forEach { entry ->
            val row = style.row()
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = style.dp(TakuSpace.SMALL)
                }
            }
            col.addView(style.text("${entry.label} · ${entry.action}", TakuText.BODY_16_24))
            val details = buildString {
                append(fmt.format(Date(entry.timestampMs)))
                if (entry.targetOriginOrPkg.isNotEmpty()) append(" · ").append(entry.targetOriginOrPkg)
                if (entry.fieldsUsed.isNotEmpty()) append(" · [").append(entry.fieldsUsed.joinToString(", ")).append("]")
                if (!entry.reason.isNullOrEmpty()) append(" · ").append(entry.reason)
            }
            col.addView(style.text(details, TakuText.CAPTION_12_COMPACT, colors.labelsSecondary).apply {
                setPadding(0, style.dp(TakuSpace.TIGHT), 0, 0)
            })
            row.addView(col)

            val tone = when (entry.outcome) {
                "approved", "auto_allowed", "created", "updated" -> VaultStyle.Tone.POSITIVE
                "denied", "blocked" -> VaultStyle.Tone.CRITICAL
                else -> VaultStyle.Tone.NEUTRAL
            }
            row.addView(style.tag(entry.outcome, tone))
            group.addRow(row)
        }
        bodyContainer.addView(group)
    }

    // -------------------------------------------------------------------------
    // Settings Tab
    // -------------------------------------------------------------------------

    private fun renderSettingsTab() {
        val current = store.readSettings()
        val group = style.group().apply { layoutParams = fullWidth(TakuSpace.SECTION) }

        fun addToggle(title: String, desc: String, checked: Boolean, onChange: (Boolean) -> Unit) {
            group.addRow(TakuListRow(this).apply {
                type = TakuListRowType.TOGGLE
                setLabel(title)
                setNote(desc)
                this.checked = checked
                toggle.onCheckedChangeListener = TakuToggle.OnCheckedChangeListener { _, value -> onChange(value) }
            })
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
        val enabled = store.capabilities().optBoolean("autofillEnabled", false)
        group.addRow(TakuListRow(this).apply {
            type = TakuListRowType.NAV
            setLabel("Android Autofill Service")
            setNote(if (enabled) "Taku Vault is active for system autofill" else "Enable Taku Vault for manual app & web autofill")
            setValue(if (enabled) "Active" else "Configure")
            setOnClickListener {
                runCatching {
                    val intent = Intent(Settings.ACTION_REQUEST_SET_AUTOFILL_SERVICE).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                }
            }
        })
        bodyContainer.addView(group)

        // How Agent Policies Work Guide
        val guide = style.group(getString(R.string.vault_policy_guide_title))
        guide.addRow(style.text(getString(R.string.vault_policy_guide_intro), TakuText.BODY_14, style.colors.labelsSecondary).apply {
            val vertical = style.dp(TakuSpace.STANDARD)
            setPadding(0, vertical, 0, vertical)
        })
        val allModes = listOf(
            VaultPolicyMode.CONFIRM_ALWAYS,
            VaultPolicyMode.CONFIRM_PER_ORIGIN,
            VaultPolicyMode.AUTO_FOR_BOUND_ORIGIN,
            VaultPolicyMode.NEVER_AGENT,
        )
        allModes.forEach { mode ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                val vertical = style.dp(TakuSpace.STANDARD)
                setPadding(0, vertical, 0, vertical)
            }
            row.addView(style.policyTag(mode).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            })
            row.addView(style.text(style.policyDescription(mode), TakuText.BODY_14).apply {
                setPadding(0, style.dp(TakuSpace.SMALL), 0, 0)
            })
            guide.addRow(row)
        }
        bodyContainer.addView(guide)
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

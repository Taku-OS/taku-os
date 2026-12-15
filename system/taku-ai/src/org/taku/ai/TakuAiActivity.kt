package org.taku.ai

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import java.util.concurrent.Executors
import org.json.JSONObject

class TakuAiActivity : Activity() {
    private enum class Tab { OVERVIEW, ROUTING, ACCOUNTS, ACCESS }

    private lateinit var style: TakuAiStyle
    private lateinit var client: TakuAiClient
    private val io = Executors.newFixedThreadPool(3) { r -> Thread(r, "taku-ai-io").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())

    private var activeTab: Tab = Tab.OVERVIEW
    private var busy = false
    private var bannerMessage: String = ""
    private var bannerIsError = false
    private var pendingUndo: JSONObject? = null

    private var state: SystemAiState? = null
    private var connection: ConnectionDetails? = null
    private var jevDetails: JevDetails? = null
    private var chatGpt: ChatGptAccountState? = null
    private var agy: AgyGeminiState? = null
    private var keys: List<SavedApiKey> = emptyList()
    private var takuAccount: TakuAccountState? = null
    private var limits: LimitsSnapshot? = null
    private var appPermissions: AppPermissionsSnapshot? = null

    private lateinit var tabBar: LinearLayout
    private lateinit var scrollView: ScrollView
    private lateinit var contentHost: LinearLayout
    private lateinit var statusBanner: LinearLayout
    private lateinit var statusBannerText: TextView
    private lateinit var undoBar: LinearLayout
    private lateinit var refreshPill: TextView

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            val signInActive = chatGpt?.phase in setOf("starting", "pending", "verifying") ||
                takuAccount?.authState in setOf("oauth_pending", "refreshing") ||
                agy?.signInPhase == "pending"
            if (signInActive && activeTab == Tab.ACCOUNTS) {
                refreshAccountsOnly()
                main.postDelayed(this, 2000L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        style = TakuAiStyle(this)
        client = TakuAiClient(this)
        applySectionIntent(intent)
        buildRootLayout()
        applyWindowSecurity()
        render()
        loadAll()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            applySectionIntent(intent)
            applyWindowSecurity()
            render()
            loadAll()
        }
    }

    override fun onResume() {
        super.onResume()
        loadAll(silent = true)
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        io.shutdownNow()
        super.onDestroy()
    }

    private fun applySectionIntent(intent: Intent?) {
        val section = intent?.getStringExtra("section") ?: return
        activeTab = when (section) {
            "account" -> Tab.ACCOUNTS
            "routing" -> Tab.ROUTING
            "usage" -> Tab.ACCESS
            "connection", "jev" -> Tab.OVERVIEW
            else -> activeTab
        }
    }

    private fun applyWindowSecurity() {
        val secure = activeTab == Tab.ACCOUNTS
        if (secure) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    private fun buildRootLayout() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(style.wall)
            fitsSystemWindows = true
        }

        // Top studio header bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(20), style.dp(14), style.dp(20), style.dp(10))
        }
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.taku_ai_icon)
            layoutParams = LinearLayout.LayoutParams(style.dp(34), style.dp(34)).apply {
                marginEnd = style.dp(12)
            }
        }
        header.addView(logo)

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = getString(R.string.taku_ai_app_name)
            setTextColor(style.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = style.headingFont
        })
        titleCol.addView(TextView(this).apply {
            text = getString(R.string.taku_ai_subtitle)
            setTextColor(style.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = style.bodyFont
        })
        header.addView(titleCol)

        refreshPill = style.pill(
            getString(R.string.taku_ai_refresh),
            style.card,
            style.ink,
            style.border,
            textSizeSp = 12f,
            padH = 12,
            padV = 6,
        ).apply {
            setOnClickListener { loadAll() }
        }
        header.addView(refreshPill)
        root.addView(header)

        // Segmented tab bar
        tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = style.rounded(Color.parseColor("#E6E6EB"), 16f)
            setPadding(style.dp(4), style.dp(4), style.dp(4), style.dp(4))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = style.dp(20)
                marginEnd = style.dp(20)
                bottomMargin = style.dp(10)
            }
        }
        root.addView(tabBar)

        // Inline status banner (errors / confirmations)
        statusBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(style.dp(14), style.dp(10), style.dp(14), style.dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = style.dp(20)
                marginEnd = style.dp(20)
                bottomMargin = style.dp(10)
            }
        }
        statusBannerText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = style.mediumFont
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        statusBanner.addView(statusBannerText)
        statusBanner.addView(TextView(this).apply {
            text = "×"
            setTextColor(style.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(style.dp(8), 0, 0, 0)
            setOnClickListener { clearBanner() }
        })
        root.addView(statusBanner)

        // Undo bar for routing mutations
        undoBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = style.rounded(style.obsidian, 16f)
            visibility = View.GONE
            setPadding(style.dp(16), style.dp(11), style.dp(12), style.dp(11))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = style.dp(20)
                marginEnd = style.dp(20)
                bottomMargin = style.dp(10)
            }
        }
        undoBar.addView(TextView(this).apply {
            text = "Routing updated"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = style.mediumFont
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        undoBar.addView(style.pill(getString(R.string.taku_ai_undo), style.accent, Color.WHITE, textSizeSp = 12f, padH = 12, padV = 5).apply {
            setOnClickListener {
                val undo = pendingUndo ?: return@setOnClickListener
                pendingUndo = null
                runMutation("Restored previous routing") {
                    state = client.restoreUndo(undo)
                }
            }
        })
        root.addView(undoBar)

        scrollView = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        contentHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(20), style.dp(4), style.dp(20), style.dp(28))
        }
        scrollView.addView(contentHost)
        root.addView(scrollView)

        setContentView(root)
    }

    private fun showBanner(message: String, isError: Boolean) {
        bannerMessage = message
        bannerIsError = isError
        statusBanner.background = style.rounded(
            if (isError) style.dangerSoft else style.successSoft,
            14f,
            if (isError) style.danger else style.success,
            1f,
        )
        statusBannerText.setTextColor(if (isError) style.danger else style.success)
        statusBannerText.text = message
        statusBanner.visibility = View.VISIBLE
    }

    private fun clearBanner() {
        bannerMessage = ""
        statusBanner.visibility = View.GONE
    }

    private fun loadAll(silent: Boolean = false) {
        if (!silent) {
            busy = true
            refreshPill.text = "…"
        }
        // Stage 1: Core System AI state — renders hero card & controls immediately.
        io.execute {
            val sResult = runCatching { client.readSystemAi() }
            main.post {
                if (isFinishing || isDestroyed) return@post
                busy = false
                refreshPill.text = getString(R.string.taku_ai_refresh)
                sResult.onSuccess { state = it }
                if (sResult.isFailure && !silent) {
                    val code = (sResult.exceptionOrNull() as? GatewayException)?.code ?: "RUNTIME_UNAVAILABLE"
                    showBanner(TakuAiLabels.friendlyError(code), isError = true)
                }
                render()
            }
        }
        // Stage 2: Connection & Jev details in parallel.
        io.execute {
            val cResult = runCatching { client.readConnection() }
            val jResult = runCatching { client.readJev() }
            main.post {
                if (isFinishing || isDestroyed) return@post
                cResult.onSuccess { connection = it }
                jResult.onSuccess { jevDetails = it }
                if (activeTab == Tab.OVERVIEW) render()
            }
        }
        // Stage 3: Accounts, keys, limits, and third-party app permissions in parallel.
        io.execute {
            val cgResult = runCatching { client.readChatGpt() }
            val tkResult = runCatching { client.readTakuAccount() }
            val keyResult = runCatching { client.readKeys() }
            val agyResult = runCatching { client.readAgy() }
            val permResult = runCatching { client.readAppPermissions() }
            val limResult = runCatching { client.readLimits() }
            main.post {
                if (isFinishing || isDestroyed) return@post
                cgResult.onSuccess { chatGpt = it }
                tkResult.onSuccess { takuAccount = it }
                keyResult.onSuccess { keys = it }
                agyResult.onSuccess { agy = it }
                permResult.onSuccess { appPermissions = it }
                limResult.onSuccess { limits = it }
                schedulePollingIfNeeded()
                render()
            }
        }
    }

    private fun refreshAccountsOnly() {
        io.execute {
            val cgResult = runCatching { client.readChatGpt() }
            val tkResult = runCatching { client.readTakuAccount() }
            val agyResult = runCatching { client.readAgy() }
            main.post {
                if (isFinishing || isDestroyed) return@post
                cgResult.onSuccess { chatGpt = it }
                tkResult.onSuccess { takuAccount = it }
                agyResult.onSuccess { agy = it }
                render()
            }
        }
    }

    private fun schedulePollingIfNeeded() {
        main.removeCallbacks(pollRunnable)
        val active = chatGpt?.phase in setOf("starting", "pending", "verifying") ||
            takuAccount?.authState in setOf("oauth_pending", "refreshing") ||
            agy?.signInPhase == "pending"
        if (active) main.postDelayed(pollRunnable, 2000L)
    }

    private fun runMutation(successMessage: String? = null, block: () -> Unit) {
        if (busy) return
        busy = true
        refreshPill.text = "…"
        io.execute {
            val res = runCatching { block() }
            main.post {
                if (isFinishing || isDestroyed) return@post
                busy = false
                refreshPill.text = getString(R.string.taku_ai_refresh)
                res.onSuccess {
                    if (!successMessage.isNullOrEmpty()) showBanner(successMessage, isError = false)
                    render()
                    loadAll(silent = true)
                }.onFailure { err ->
                    val code = (err as? GatewayException)?.code ?: err.message ?: "RUNTIME_UNAVAILABLE"
                    showBanner(TakuAiLabels.friendlyError(code), isError = true)
                    render()
                }
            }
        }
    }

    private fun render() {
        renderTabs()
        undoBar.visibility = if (pendingUndo != null) View.VISIBLE else View.GONE
        contentHost.removeAllViews()

        val s = state
        if (s == null) {
            val card = style.cardContainer(20)
            card.addView(TextView(this).apply {
                text = if (busy) getString(R.string.taku_ai_loading) else getString(R.string.taku_ai_unavailable)
                setTextColor(style.muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                typeface = style.bodyFont
            })
            contentHost.addView(card)
            return
        }

        when (activeTab) {
            Tab.OVERVIEW -> renderOverviewTab(s)
            Tab.ROUTING -> renderRoutingTab(s)
            Tab.ACCOUNTS -> renderAccountsTab(s)
            Tab.ACCESS -> renderAccessTab(s)
        }
    }

    private fun renderTabs() {
        tabBar.removeAllViews()
        val tabs = listOf(
            Tab.OVERVIEW to getString(R.string.taku_ai_tab_overview),
            Tab.ROUTING to getString(R.string.taku_ai_tab_routing),
            Tab.ACCOUNTS to getString(R.string.taku_ai_tab_accounts),
            Tab.ACCESS to getString(R.string.taku_ai_tab_access),
        )
        tabs.forEach { (tab, label) ->
            val selected = tab == activeTab
            val tv = TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = if (selected) style.mediumFont else style.bodyFont
                setTextColor(if (selected) style.ink else style.muted)
                background = if (selected) style.rounded(style.card, 12f) else null
                setPadding(style.dp(6), style.dp(9), style.dp(6), style.dp(9))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    if (activeTab != tab) {
                        activeTab = tab
                        applyWindowSecurity()
                        schedulePollingIfNeeded()
                        scrollView.scrollTo(0, 0)
                        render()
                    }
                }
            }
            tabBar.addView(tv)
        }
    }

    // =========================================================================
    // TAB 1: OVERVIEW
    // =========================================================================
    private fun renderOverviewTab(s: SystemAiState) {
        // Studio Obsidian Hero Card
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = style.rounded(style.obsidian, 24f, style.obsidianStroke, 1f)
            setPadding(style.dp(20), style.dp(18), style.dp(20), style.dp(18))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = style.dp(14)
            }
        }
        val heroTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val statusColor = if (s.connected) style.successBright else style.accent
        heroTop.addView(style.pill(
            if (s.connected) "●  ${getString(R.string.taku_ai_connected)}" else "○  ${getString(R.string.taku_ai_disconnected)}",
            style.obsidianElevated,
            statusColor,
            style.obsidianStroke,
            textSizeSp = 11.5f,
            padH = 11,
            padV = 5,
        ))
        heroTop.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        val modeLabel = if (s.assistantMode == "magpie") "Magpie" else "ChatGPT"
        heroTop.addView(style.pill(modeLabel, style.obsidianElevated, Color.parseColor("#E4E4EA"), style.obsidianStroke, 11.5f, 10, 5))
        hero.addView(heroTop)

        val effectiveModel = connection?.model?.takeIf { it.isNotEmpty() } ?: s.assistantModel
        val activeModelTitle = if (effectiveModel.isNotEmpty()) {
            TakuAiLabels.modelDisplayName(effectiveModel, connection?.models.orEmpty() + s.models)
        } else if (s.assistantMode == "magpie") "Select a Magpie model" else "ChatGPT / Codex"
        hero.addView(TextView(this).apply {
            text = activeModelTitle
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 23f)
            typeface = style.headingFont
            setPadding(0, style.dp(14), 0, style.dp(4))
        })

        val configuredProviders = s.providers.count { it.configured }
        val nonGroupModels = s.models.count { !it.id.startsWith("group/") }
        hero.addView(TextView(this).apply {
            text = "$nonGroupModels models · $configuredProviders providers · ${s.groups.size} routing groups"
            setTextColor(Color.parseColor("#A1A1AA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = style.bodyFont
        })

        val heroStats = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = style.dp(14)
            }
        }
        heroStats.addView(heroBadge("System AI", if (s.enabled) "Active" else "Paused"))
        heroStats.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(style.dp(8), 1) })
        heroStats.addView(heroBadge("Jev", if (s.jevEnabled) "On" else "Off"))
        heroStats.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(style.dp(8), 1) })
        heroStats.addView(heroBadge("Credits", takuCreditsShort(takuAccount ?: s.takuAccount)))
        hero.addView(heroStats)
        contentHost.addView(hero)

        // Core Controls Card
        contentHost.addView(style.sectionLabel("Runtime controls"))
        val controlsCard = style.cardContainer(16)
        controlsCard.addView(switchRow(
            title = getString(R.string.taku_ai_system_ai_title),
            subtitle = getString(R.string.taku_ai_system_ai_sub),
            checked = s.enabled,
            onToggle = { enabled ->
                runMutation(if (enabled) "System AI enabled" else "System AI paused") {
                    state = client.setSystemAi(enabled)
                }
            },
        ))
        controlsCard.addView(style.divider())
        controlsCard.addView(switchRow(
            title = getString(R.string.taku_ai_screenshots_title),
            subtitle = getString(R.string.taku_ai_screenshots_sub),
            checked = s.assistScreenshotsEnabled,
            onToggle = { enabled ->
                runMutation("Updated assist screenshots") {
                    state = client.setAssistScreenshots(enabled)
                }
            },
        ))
        controlsCard.addView(style.divider())
        controlsCard.addView(switchRow(
            title = getString(R.string.taku_ai_jev_title),
            subtitle = jevDetails?.selected?.takeIf { it.isNotEmpty() }?.let { "Model · ${TakuAiLabels.modelDisplayName(it, s.models)}" }
                ?: getString(R.string.taku_ai_jev_sub),
            checked = jevDetails?.enabled ?: s.jevEnabled,
            onToggle = { enabled ->
                runMutation(if (enabled) "Jev enabled" else "Jev disabled") {
                    client.setJev(enabled)
                }
            },
        ))
        val jevActionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = style.dp(10)
            }
        }
        jevActionRow.addView(style.button(getString(R.string.taku_ai_test_jev), compact = true) {
            TakuAiSheets.openTestJevSheet(this, style) {
                runMutation("Jev synthetic test succeeded") { client.testJev() }
            }
        })
        jevActionRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(style.dp(8), 1) })
        jevActionRow.addView(style.button("Select Jev model", compact = true) {
            openSceneSheet("jev", s)
        })
        controlsCard.addView(jevActionRow)
        contentHost.addView(controlsCard)

        // Main Assistant Connection Card
        contentHost.addView(style.sectionLabel(getString(R.string.taku_ai_connection_section)))
        val connCard = style.cardContainer(16)
        val conn = connection
        if (conn != null) {
            connCard.addView(TextView(this).apply {
                text = "Magpie ${conn.version.ifEmpty { "runtime" }} · ${if (conn.running) "Available" else "Unavailable"}"
                setTextColor(if (conn.running) style.success else style.muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = style.mediumFont
                setPadding(0, 0, 0, style.dp(10))
            })
        }
        val activeMode = conn?.mode ?: s.assistantMode
        val activeModel = conn?.model ?: s.assistantModel
        connCard.addView(selectableRow(
            title = getString(R.string.taku_ai_chatgpt_sub),
            subtitle = getString(R.string.taku_ai_chatgpt_sub_desc),
            selected = activeMode == "openai" || activeMode.isEmpty(),
            onClick = {
                runMutation("Switched assistant to ChatGPT") { client.selectConnection("openai", "") }
            },
        ))
        val connModels = conn?.models ?: emptyList()
        connModels.forEach { m ->
            connCard.addView(style.divider())
            connCard.addView(selectableRow(
                title = m.name.ifEmpty { m.id },
                subtitle = "Magpie model service",
                selected = activeMode == "magpie" && activeModel == m.id,
                onClick = {
                    runMutation("Switched assistant to ${m.name.ifEmpty { m.id }}") {
                        client.selectConnection("magpie", m.id)
                    }
                },
            ))
        }
        connCard.addView(style.divider())
        connCard.addView(navRow(
            title = getString(R.string.taku_ai_magpie_console),
            subtitle = getString(R.string.taku_ai_magpie_console_sub),
            trailing = "Open ›",
            onClick = { runMutation { client.openMagpie() } },
        ))
        contentHost.addView(connCard)
    }

    private fun heroBadge(label: String, value: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = style.rounded(style.obsidianElevated, 14f, style.obsidianStroke, 1f)
        setPadding(style.dp(12), style.dp(9), style.dp(12), style.dp(9))
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        addView(TextView(context).apply {
            text = label.uppercase()
            setTextColor(Color.parseColor("#8A8A94"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            letterSpacing = 0.06f
            typeface = style.mediumFont
        })
        addView(TextView(context).apply {
            text = value
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = style.mediumFont
            setPadding(0, style.dp(3), 0, 0)
            maxLines = 1
        })
    }

    // =========================================================================
    // TAB 2: ROUTING
    // =========================================================================
    private fun renderRoutingTab(s: SystemAiState) {
        contentHost.addView(style.sectionLabel(getString(R.string.taku_ai_scenes_section)))
        val sceneCard = style.cardContainer(16)
        TakuAiLabels.FEATURE_SCENES.forEachIndexed { idx, (sceneId, title) ->
            val bound = s.bindings[sceneId].orEmpty()
            val sub = when {
                bound.isEmpty() -> "No model selected"
                bound.startsWith("group/") -> {
                    val gid = bound.removePrefix("group/")
                    val grp = s.groups.firstOrNull { it.id == gid }
                    grp?.let { "${TakuAiLabels.groupDisplayName(it)} (${it.members.size})" } ?: "Unavailable group"
                }
                else -> TakuAiLabels.modelDisplayName(bound, s.models)
            }
            sceneCard.addView(navRow(
                title = title,
                subtitle = sub,
                trailing = "Edit ›",
                onClick = { openSceneSheet(sceneId, s) },
            ))
            if (idx < TakuAiLabels.FEATURE_SCENES.lastIndex) sceneCard.addView(style.divider())
        }
        contentHost.addView(sceneCard)

        val groupHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(4), style.dp(14), style.dp(4), style.dp(8))
        }
        groupHeader.addView(TextView(this).apply {
            text = getString(R.string.taku_ai_groups_section).uppercase()
            setTextColor(style.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            letterSpacing = 0.08f
            typeface = style.mediumFont
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        groupHeader.addView(style.pill(getString(R.string.taku_ai_new_group), style.accentSoft, style.accent, textSizeSp = 12f, padH = 11, padV = 5).apply {
            setOnClickListener {
                TakuAiSheets.openGroupEditorSheet(
                    context = this@TakuAiActivity,
                    style = style,
                    existing = null,
                    models = s.models,
                    onSave = { id, name, members ->
                        runMutation("Saved group $name") { state = client.saveGroup(id, name, members) }
                    },
                )
            }
        })
        contentHost.addView(groupHeader)

        val groupCard = style.cardContainer(16)
        if (s.groups.isEmpty()) {
            groupCard.addView(TextView(this).apply {
                text = "No model groups configured yet."
                setTextColor(style.muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = style.bodyFont
            })
        } else {
            s.groups.forEachIndexed { idx, group ->
                val membersLine = group.members.joinToString(" → ") { TakuAiLabels.modelDisplayName(it, s.models) }
                    .ifEmpty { "Empty group" }
                groupCard.addView(navRow(
                    title = TakuAiLabels.groupDisplayName(group),
                    subtitle = membersLine,
                    trailing = "Edit ›",
                    onClick = {
                        TakuAiSheets.openGroupEditorSheet(
                            context = this@TakuAiActivity,
                            style = style,
                            existing = group,
                            models = s.models,
                            onSave = { id, name, members ->
                                runMutation("Updated ${TakuAiLabels.groupDisplayName(group)}") {
                                    state = if (id.startsWith("default-")) {
                                        client.reorderGroup(id, members)
                                    } else {
                                        client.saveGroup(id, name, members)
                                    }
                                }
                            },
                            onDelete = { gid ->
                                runMutation("Deleted group") {
                                    val (next, undo) = client.deleteGroup(gid)
                                    state = next
                                    pendingUndo = undo
                                }
                            },
                        )
                    },
                ))
                if (idx < s.groups.lastIndex) groupCard.addView(style.divider())
            }
        }
        contentHost.addView(groupCard)
    }

    private fun openSceneSheet(sceneId: String, s: SystemAiState) {
        TakuAiSheets.openSceneBindingSheet(
            context = this,
            style = style,
            scene = sceneId,
            state = s,
            onSelectGroup = { gid ->
                runMutation("Bound ${TakuAiLabels.sceneTitle(sceneId)}") {
                    val (next, undo) = client.bindSceneGroup(sceneId, gid)
                    state = next
                    pendingUndo = undo
                }
            },
            onSelectModel = { mid ->
                runMutation("Bound ${TakuAiLabels.sceneTitle(sceneId)}") {
                    val (next, undo) = client.bindSceneModel(sceneId, mid)
                    state = next
                    pendingUndo = undo
                }
            },
        )
    }

    // =========================================================================
    // TAB 3: ACCOUNTS (FLAG_SECURE active)
    // =========================================================================
    private fun renderAccountsTab(s: SystemAiState) {
        // Security badge banner
        val secBadge = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = style.rounded(style.obsidian, 16f)
            setPadding(style.dp(14), style.dp(10), style.dp(14), style.dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = style.dp(8)
            }
        }
        secBadge.addView(TextView(this).apply {
            text = "Protected screen · Credentials and device codes are hidden from capture."
            setTextColor(Color.parseColor("#D4D4DC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = style.bodyFont
        })
        contentHost.addView(secBadge)

        // 1. Taku Credits
        contentHost.addView(style.sectionLabel("Taku Credits"))
        val tk = takuAccount ?: s.takuAccount
        val tkCard = style.cardContainer(16)
        val tkSignedIn = tk?.authState == "signed_in" || tk?.authState == "refreshing"
        tkCard.addView(accountHeader(
            title = "Taku Account",
            badge = when (tk?.authState) {
                "signed_in", "refreshing" -> "Signed in"
                "oauth_pending" -> "Signing in…"
                "expired" -> "Expired"
                "locked_boot" -> "Locked"
                else -> "Signed out"
            },
            positive = tkSignedIn,
        ))
        val tkDetail = when (tk?.authState) {
            "signed_in", "refreshing" -> {
                val bal = tk.creditsBalance?.let { String.format(Locale.US, "$%.2f", it) } ?: "Balance pending"
                val avail = if (tk.transientOffline) "Offline" else if (tk.providerRegistered) "Provider ready" else "Connecting…"
                "${tk.email.ifEmpty { "Active account" }} · $bal · $avail"
            }
            "oauth_pending" -> "Finish sign-in in your browser, then return here."
            "expired" -> "Session expired. Sign in again to restore Taku Credits."
            "locked_boot" -> "Unlock the device to access Taku Credits."
            else -> "Sign in with Google or email to use Taku Credits across models."
        }
        tkCard.addView(bodyNote(tkDetail))
        val tkActions = actionRow()
        when {
            tkSignedIn -> {
                tkActions.addView(style.button("Refresh", compact = true) {
                    runMutation("Refreshed Taku Credits") { takuAccount = client.refreshTakuAccount() }
                })
                tkActions.addView(spacer(8))
                tkActions.addView(style.button("Sign out", destructive = true, compact = true) {
                    runMutation("Signed out of Taku Credits") { takuAccount = client.logoutTakuAccount() }
                })
            }
            tk?.authState == "oauth_pending" -> {
                tkActions.addView(style.button("Cancel sign-in", destructive = true, compact = true) {
                    runMutation("Canceled sign-in") { takuAccount = client.cancelTakuOAuth() }
                })
            }
            tk?.authState == "expired" -> {
                tkActions.addView(style.button("Continue with Google", primary = true, compact = true) {
                    runMutation { takuAccount = client.loginTakuGoogle() }
                })
                tkActions.addView(spacer(8))
                tkActions.addView(style.button("Clear", compact = true) {
                    runMutation { takuAccount = client.clearTakuExpired() }
                })
            }
            else -> {
                tkActions.addView(style.button("Continue with Google", primary = true, compact = true) {
                    runMutation { takuAccount = client.loginTakuGoogle() }
                })
                tkActions.addView(spacer(8))
                tkActions.addView(style.button("Email & password", compact = true) {
                    TakuAiSheets.openTakuPasswordSheet(this, style) { email, pass ->
                        runMutation("Signed in to Taku Credits") {
                            takuAccount = client.loginTakuPassword(email, pass)
                        }
                    }
                })
            }
        }
        tkCard.addView(tkActions)
        contentHost.addView(tkCard)

        // 2. ChatGPT / Codex
        contentHost.addView(style.sectionLabel("ChatGPT / Codex"))
        val cg = chatGpt
        val cgCard = style.cardContainer(16)
        cgCard.addView(accountHeader(
            title = "ChatGPT Subscription",
            badge = when {
                cg?.connected == true -> cg.plan.ifEmpty { "Connected" }
                cg?.phase in setOf("starting", "pending", "verifying") -> "Waiting for code"
                else -> "Not connected"
            },
            positive = cg?.connected == true,
        ))
        if (cg?.phase == "pending" && cg.code.isNotEmpty()) {
            val codeBox = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = style.rounded(style.accentSoft, 14f, style.accent, 1f)
                setPadding(style.dp(14), style.dp(12), style.dp(14), style.dp(12))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = style.dp(8)
                    bottomMargin = style.dp(8)
                }
            }
            codeBox.addView(TextView(this).apply {
                text = cg.code
                setTextColor(style.ink)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                letterSpacing = 0.14f
                typeface = style.headingFont
                setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            codeBox.addView(style.pill("Copy", style.card, style.ink, style.border, 12f, 10, 5).apply {
                setOnClickListener {
                    val cm = getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("Device code", cg.code))
                    Toast.makeText(this@TakuAiActivity, "Code copied", Toast.LENGTH_SHORT).show()
                }
            })
            cgCard.addView(codeBox)
        } else {
            cgCard.addView(bodyNote(
                if (cg?.connected == true) "Connected (${cg.kind.ifEmpty { "chatgpt" }}). Available for Main Assistant and routing."
                else "Connect your ChatGPT account using one-time device sign-in."
            ))
        }
        val cgActions = actionRow()
        when {
            cg?.phase in setOf("starting", "pending", "verifying") -> {
                if (cg?.url?.startsWith("https://") == true) {
                    cgActions.addView(style.button("Open sign-in page", primary = true, compact = true) {
                        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(cg.url))) }
                    })
                    cgActions.addView(spacer(8))
                }
                cgActions.addView(style.button("Cancel", destructive = true, compact = true) {
                    runMutation("Canceled ChatGPT sign-in") { chatGpt = client.cancelChatGpt() }
                })
            }
            cg?.connected == true -> {
                cgActions.addView(style.button("Refresh status", compact = true) {
                    runMutation("Refreshed ChatGPT status") { chatGpt = client.refreshChatGpt() }
                })
            }
            else -> {
                cgActions.addView(style.button("Connect ChatGPT", primary = true, compact = true) {
                    runMutation("Started device sign-in") { chatGpt = client.loginChatGpt("chatgptDeviceCode") }
                })
            }
        }
        cgCard.addView(cgActions)
        contentHost.addView(cgCard)

        // 3. Agy Gemini
        contentHost.addView(style.sectionLabel("Gemini (Agy)"))
        val a = agy
        val agyCard = style.cardContainer(16)
        agyCard.addView(accountHeader(
            title = "Google Gemini via Agy",
            badge = when {
                a == null -> "Unavailable"
                !a.installed -> "Not installed"
                a.connected -> "Connected"
                a.signInPhase == "pending" -> "Pending code"
                a.checking -> "Checking…"
                else -> "Signed out"
            },
            positive = a?.connected == true,
        ))
        agyCard.addView(bodyNote(
            when {
                a == null -> "Agy provider status is currently unavailable."
                !a.installed -> "Agy Gemini runtime is not installed on this device."
                a.connected -> buildString {
                    append(a.email.ifEmpty { "Connected" })
                    if (a.selectedModel.isNotEmpty()) append(" · Active: ${a.selectedModel}")
                }
                a.signInPhase == "pending" -> "Open Google sign-in and paste the verification code below."
                else -> "Sign in with Google to use Gemini models through Magpie."
            }
        ))
        val agyActions = actionRow()
        if (a != null && a.installed) {
            when {
                a.signInPhase == "pending" -> {
                    if (a.signInUrl.startsWith("https://")) {
                        agyActions.addView(style.button("Open Google", primary = true, compact = true) {
                            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(a.signInUrl))) }
                        })
                        agyActions.addView(spacer(8))
                    }
                    agyActions.addView(style.button("Enter code", compact = true) {
                        TakuAiSheets.openAgyCodeSheet(this, style) { code ->
                            runMutation("Verified Gemini sign-in") { agy = client.submitAgyCode(code) }
                        }
                    })
                    agyActions.addView(spacer(8))
                    agyActions.addView(style.button("Cancel", destructive = true, compact = true) {
                        runMutation { agy = client.cancelAgy() }
                    })
                }
                a.connected -> {
                    agyActions.addView(style.button("Refresh", compact = true) {
                        runMutation("Refreshed Gemini") { agy = client.refreshAgy() }
                    })
                }
                else -> {
                    agyActions.addView(style.button("Sign in with Google", primary = true, compact = true) {
                        runMutation("Started Gemini sign-in") { agy = client.signInAgy() }
                    })
                }
            }
        }
        agyCard.addView(agyActions)
        contentHost.addView(agyCard)

        // 4. OpenRouter / BYOK API Keys + Magpie Console
        val keyHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(4), style.dp(14), style.dp(4), style.dp(8))
        }
        keyHeader.addView(TextView(this).apply {
            text = "API KEYS & BYOK"
            setTextColor(style.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            letterSpacing = 0.08f
            typeface = style.mediumFont
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        keyHeader.addView(style.pill("+ Add key", style.accentSoft, style.accent, textSizeSp = 12f, padH = 11, padV = 5).apply {
            setOnClickListener {
                TakuAiSheets.openSaveKeySheet(this@TakuAiActivity, style, null) { secret, id, ref ->
                    runMutation("Saved API key") { client.saveKey(secret, id, ref) }
                }
            }
        })
        contentHost.addView(keyHeader)

        val keysCard = style.cardContainer(16)
        if (keys.isEmpty()) {
            keysCard.addView(bodyNote("No custom API keys saved. Add an OpenRouter key or manage providers in Magpie."))
        } else {
            keys.forEachIndexed { idx, key ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, style.dp(8), 0, style.dp(8))
                }
                val col = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(TextView(this).apply {
                    text = key.name.ifEmpty { key.provider.ifEmpty { "API Key" } }
                    setTextColor(style.ink)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    typeface = style.mediumFont
                })
                col.addView(TextView(this).apply {
                    text = key.masked.ifEmpty { "Configured" }
                    setTextColor(style.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = style.bodyFont
                })
                row.addView(col)
                row.addView(style.pill("Update", style.chipBg, style.ink, textSizeSp = 11.5f, padH = 10, padV = 4).apply {
                    setOnClickListener {
                        TakuAiSheets.openSaveKeySheet(this@TakuAiActivity, style, key) { secret, id, ref ->
                            runMutation("Updated API key") { client.saveKey(secret, id, ref) }
                        }
                    }
                })
                row.addView(spacer(6))
                row.addView(style.pill("Remove", style.dangerSoft, style.danger, textSizeSp = 11.5f, padH = 10, padV = 4).apply {
                    setOnClickListener {
                        runMutation("Removed API key") { client.removeKey(key.id, key.ref) }
                    }
                })
                keysCard.addView(row)
                if (idx < keys.lastIndex) keysCard.addView(style.divider())
            }
        }
        keysCard.addView(style.divider())
        keysCard.addView(navRow(
            title = getString(R.string.taku_ai_magpie_console),
            subtitle = getString(R.string.taku_ai_magpie_console_sub),
            trailing = "Open ›",
            onClick = { runMutation { client.openMagpie() } },
        ))
        contentHost.addView(keysCard)
    }

    // =========================================================================
    // TAB 4: ACCESS & USAGE
    // =========================================================================
    private fun renderAccessTab(s: SystemAiState) {
        // 1. Built-in Taku System AI Apps
        contentHost.addView(style.sectionLabel("System AI apps"))
        val appsCard = style.cardContainer(16)
        if (s.apps.isEmpty()) {
            appsCard.addView(bodyNote("No built-in System AI consumers registered."))
        } else {
            s.apps.forEachIndexed { idx, app ->
                appsCard.addView(switchRow(
                    title = app.name.ifEmpty { TakuAiLabels.consumerName(app.id) },
                    subtitle = app.id,
                    checked = app.enabled,
                    onToggle = { enabled ->
                        runMutation("Updated ${app.name.ifEmpty { app.id }}") {
                            state = client.setAppEnabled(app.id, enabled)
                        }
                    },
                ))
                if (idx < s.apps.lastIndex) appsCard.addView(style.divider())
            }
        }
        contentHost.addView(appsCard)

        // 2. Third-Party App Permission Center
        contentHost.addView(style.sectionLabel("Third-party app permission center"))
        val permCard = style.cardContainer(16)
        val perms = appPermissions
        if (perms == null) {
            permCard.addView(bodyNote("Permission center snapshot unavailable."))
        } else {
            permCard.addView(bodyNote("Default policy for ordinary third-party Android apps (UID >= 10000)."))
            val modeRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = style.dp(6)
                    bottomMargin = style.dp(10)
                }
            }
            listOf("deny" to "Deny", "manual" to "Manual", "auto" to "Auto", "yolo" to "YOLO").forEachIndexed { idx, (modeId, label) ->
                val selected = perms.mode == modeId
                modeRow.addView(TextView(this).apply {
                    text = label
                    gravity = Gravity.CENTER
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = style.mediumFont
                    setTextColor(if (selected) Color.WHITE else style.ink)
                    background = style.rounded(if (selected) style.accent else style.wall, 12f, if (selected) null else style.border, 1f)
                    setPadding(style.dp(6), style.dp(9), style.dp(6), style.dp(9))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx > 0) marginStart = style.dp(6)
                    }
                    setOnClickListener {
                        if (!selected) {
                            runMutation("Permission mode set to $label") {
                                appPermissions = client.setAppPermissionMode(modeId, allowRootInYolo = false)
                            }
                        }
                    }
                })
            }
            permCard.addView(modeRow)
            if (perms.apps.isEmpty()) {
                permCard.addView(bodyNote("No third-party apps installed."))
            } else {
                perms.apps.take(12).forEachIndexed { idx, extApp ->
                    val grantsCount = extApp.scopes.count { it.value }
                    permCard.addView(style.divider())
                    permCard.addView(navRow(
                        title = extApp.label,
                        subtitle = "${extApp.packageName} · $grantsCount granted",
                        trailing = "Scopes ›",
                        onClick = {
                            TakuAiSheets.openAppPermissionSheet(
                                context = this,
                                style = style,
                                app = extApp,
                                allScopes = perms.scopes,
                                onToggleScope = { scope, allowed ->
                                    runMutation("Updated ${extApp.label}") {
                                        appPermissions = client.setAppPermissionScope(extApp.packageName, scope, allowed)
                                    }
                                },
                                onReset = {
                                    runMutation("Reset ${extApp.label}") {
                                        appPermissions = client.resetAppPermission(extApp.packageName)
                                    }
                                },
                            )
                        },
                    ))
                }
            }
        }
        contentHost.addView(permCard)

        // 3. Limits & Recent Usage
        contentHost.addView(style.sectionLabel("Limits & recent usage"))
        val usageCard = style.cardContainer(16)
        val lim = limits
        if (lim != null && (lim.limits.isNotEmpty() || lim.usage.isNotEmpty())) {
            (lim.limits + lim.usage).forEachIndexed { idx, m ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, style.dp(7), 0, style.dp(7))
                }
                row.addView(TextView(this).apply {
                    text = m.label.ifEmpty { m.key }
                    setTextColor(style.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    typeface = style.bodyFont
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                row.addView(TextView(this).apply {
                    text = m.value
                    setTextColor(style.ink)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    typeface = style.mediumFont
                })
                usageCard.addView(row)
                if (idx < (lim.limits.size + lim.usage.size) - 1) usageCard.addView(style.divider())
            }
            if (s.usage.isNotEmpty()) usageCard.addView(style.divider())
        }
        if (s.usage.isEmpty()) {
            usageCard.addView(bodyNote("No recent System AI calls recorded yet."))
        } else {
            s.usage.take(10).forEachIndexed { idx, rec ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, style.dp(9), 0, style.dp(9))
                }
                val col = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(TextView(this).apply {
                    text = TakuAiLabels.consumerName(rec.consumer)
                    setTextColor(style.ink)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                    typeface = style.mediumFont
                })
                col.addView(TextView(this).apply {
                    text = "${TakuAiLabels.modelDisplayName(rec.model, s.models)} · ${rec.elapsedMs}ms"
                    setTextColor(style.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = style.bodyFont
                })
                row.addView(col)
                val ok = rec.status == "completed"
                row.addView(style.pill(
                    if (ok) "OK" else rec.code.ifEmpty { rec.status },
                    if (ok) style.successSoft else style.dangerSoft,
                    if (ok) style.success else style.danger,
                    textSizeSp = 11f,
                    padH = 9,
                    padV = 4,
                ))
                usageCard.addView(row)
                if (idx < minOf(s.usage.size, 10) - 1) usageCard.addView(style.divider())
            }
        }
        contentHost.addView(usageCard)
    }

    // =========================================================================
    // REUSABLE ROW BUILDERS
    // =========================================================================
    private fun switchRow(
        title: String,
        subtitle: String,
        checked: Boolean,
        onToggle: (Boolean) -> Unit,
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, style.dp(10), 0, style.dp(10))
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = style.dp(12)
            }
        }
        col.addView(TextView(this).apply {
            text = title
            setTextColor(style.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = style.mediumFont
        })
        if (subtitle.isNotEmpty()) {
            col.addView(TextView(this).apply {
                text = subtitle
                setTextColor(style.muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = style.bodyFont
                setPadding(0, style.dp(2), 0, 0)
            })
        }
        row.addView(col)
        row.addView(TakuSwitchView(this, style).apply {
            setChecked(checked, animate = false)
            onCheckedChanged = onToggle
        })
        return row
    }

    private fun selectableRow(
        title: String,
        subtitle: String,
        selected: Boolean,
        onClick: () -> Unit,
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, style.dp(11), 0, style.dp(11))
            setOnClickListener { onClick() }
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = style.dp(10)
            }
        }
        col.addView(TextView(this).apply {
            text = title
            setTextColor(style.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = style.mediumFont
        })
        if (subtitle.isNotEmpty()) {
            col.addView(TextView(this).apply {
                text = subtitle
                setTextColor(style.muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = style.bodyFont
                setPadding(0, style.dp(2), 0, 0)
            })
        }
        row.addView(col)
        if (selected) {
            row.addView(style.pill("Active", style.accentSoft, style.accent, textSizeSp = 11.5f, padH = 10, padV = 4))
        }
        return row
    }

    private fun navRow(
        title: String,
        subtitle: String,
        trailing: String,
        onClick: () -> Unit,
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, style.dp(11), 0, style.dp(11))
            setOnClickListener { onClick() }
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = style.dp(10)
            }
        }
        col.addView(TextView(this).apply {
            text = title
            setTextColor(style.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = style.mediumFont
        })
        if (subtitle.isNotEmpty()) {
            col.addView(TextView(this).apply {
                text = subtitle
                setTextColor(style.muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = style.bodyFont
                setPadding(0, style.dp(2), 0, 0)
            })
        }
        row.addView(col)
        row.addView(TextView(this).apply {
            text = trailing
            setTextColor(style.accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = style.mediumFont
        })
        return row
    }

    private fun accountHeader(title: String, badge: String, positive: Boolean): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = style.dp(6)
        }
        addView(TextView(context).apply {
            text = title
            setTextColor(style.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = style.headingFont
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        addView(style.pill(
            badge,
            if (positive) style.successSoft else style.chipBg,
            if (positive) style.success else style.muted,
            textSizeSp = 11.5f,
            padH = 10,
            padV = 4,
        ))
    }

    private fun bodyNote(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(style.muted)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        typeface = style.bodyFont
        setPadding(0, style.dp(2), 0, style.dp(8))
    }

    private fun actionRow(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.START
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = style.dp(6)
        }
    }

    private fun spacer(dp: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(style.dp(dp), 1)
    }

    private fun takuCreditsShort(acc: TakuAccountState?): String = when (acc?.authState) {
        "signed_in", "refreshing" -> acc.creditsBalance?.let { String.format(Locale.US, "$%.2f", it) } ?: "Active"
        "oauth_pending" -> "Pending"
        "expired" -> "Expired"
        else -> "Off"
    }
}

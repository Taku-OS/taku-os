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
    private enum class Tab { RUNTIMES, PROVIDERS, SYSTEM_AI, PERMISSIONS }

    private lateinit var style: TakuAiStyle
    private lateinit var client: TakuAiClient
    private val io = Executors.newFixedThreadPool(3) { r -> Thread(r, "taku-ai-io").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())

    private var activeTab: Tab = Tab.RUNTIMES
    private var busy = false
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
    private var runtimes: AgentRuntimesSnapshot? = null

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
            val runtimeSignInActive = hasPendingRuntimeSignIn() || downloading()
            val providerSignInActive = takuAccount?.authState in setOf("oauth_pending", "refreshing") ||
                agy?.signInPhase == "pending"
            if ((runtimeSignInActive && activeTab == Tab.RUNTIMES) ||
                (providerSignInActive && activeTab == Tab.PROVIDERS)
            ) {
                refreshLiveAuth()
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
            "account", "connection", "runtimes" -> Tab.RUNTIMES
            "providers", "keys", "magpie" -> Tab.PROVIDERS
            "routing", "jev", "system" -> Tab.SYSTEM_AI
            "usage", "permissions", "access" -> Tab.PERMISSIONS
            else -> activeTab
        }
    }

    private fun hasPendingRuntimeSignIn(): Boolean =
        chatGpt?.phase in setOf("starting", "pending", "verifying") ||
            runtimes?.runtimes?.any { it.account.subscriptionPhase in setOf("starting", "pending", "verifying") } == true

    private fun applyWindowSecurity() {
        val secure = activeTab == Tab.PROVIDERS || (activeTab == Tab.RUNTIMES && hasPendingRuntimeSignIn())
        if (secure) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    private fun buildRootLayout() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(style.wall)
            fitsSystemWindows = true
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(20), style.dp(14), style.dp(20), style.dp(10))
        }
        header.addView(ImageView(this).apply {
            setImageResource(R.drawable.taku_ai_icon)
            layoutParams = LinearLayout.LayoutParams(style.dp(34), style.dp(34)).apply {
                marginEnd = style.dp(12)
            }
        })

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

        tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = style.rounded(style.tabTrack, 16f)
            setPadding(style.dp(4), style.dp(4), style.dp(4), style.dp(4))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = style.dp(20)
                marginEnd = style.dp(20)
                bottomMargin = style.dp(10)
            }
        }
        root.addView(tabBar)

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
            setOnClickListener { statusBanner.visibility = View.GONE }
        })
        root.addView(statusBanner)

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
            setPadding(style.dp(20), style.dp(4), style.dp(20), style.dp(32))
        }
        scrollView.addView(contentHost)
        root.addView(scrollView)

        setContentView(root)
    }

    private fun showBanner(message: String, isError: Boolean) {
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

    private fun loadAll(silent: Boolean = false) {
        if (!silent) {
            busy = true
            refreshPill.text = "…"
        }
        // Stage 1: Runtimes + System AI core state — renders home tab immediately.
        io.execute {
            val sResult = runCatching { client.readSystemAi() }
            val rtResult = runCatching { client.listRuntimes() }
            main.post {
                if (isFinishing || isDestroyed) return@post
                busy = false
                refreshPill.text = getString(R.string.taku_ai_refresh)
                sResult.onSuccess { state = it }
                rtResult.onSuccess { runtimes = it }
                if (sResult.isFailure && rtResult.isFailure && !silent) {
                    val code = (sResult.exceptionOrNull() as? GatewayException)?.code ?: "RUNTIME_UNAVAILABLE"
                    showBanner(TakuAiLabels.friendlyError(code), isError = true)
                }
                applyWindowSecurity()
                schedulePollingIfNeeded()
                render()
            }
        }
        // Stage 2: Magpie connection + Jev details.
        io.execute {
            val cResult = runCatching { client.readConnection() }
            val jResult = runCatching { client.readJev() }
            main.post {
                if (isFinishing || isDestroyed) return@post
                cResult.onSuccess { connection = it }
                jResult.onSuccess { jevDetails = it }
                render()
            }
        }
        // Stage 3: Providers, keys, permissions & limits.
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
                applyWindowSecurity()
                schedulePollingIfNeeded()
                render()
            }
        }
    }

    private fun refreshLiveAuth() {
        io.execute {
            val cgResult = runCatching { client.readChatGpt() }
            val tkResult = runCatching { client.readTakuAccount() }
            val agyResult = runCatching { client.readAgy() }
            val rtResult = runCatching { client.listRuntimes() }
            main.post {
                if (isFinishing || isDestroyed) return@post
                cgResult.onSuccess { chatGpt = it }
                tkResult.onSuccess { takuAccount = it }
                agyResult.onSuccess { agy = it }
                rtResult.onSuccess { runtimes = it }
                applyWindowSecurity()
                render()
            }
        }
    }

    private fun downloading() = runtimes?.runtimes?.any { it.download?.busy == true || it.download?.costConfirmed == false } == true

    private fun schedulePollingIfNeeded() {
        main.removeCallbacks(pollRunnable)
        val active = hasPendingRuntimeSignIn() || downloading() ||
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
                    applyWindowSecurity()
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
        undoBar.visibility = if (pendingUndo != null && activeTab == Tab.SYSTEM_AI) View.VISIBLE else View.GONE
        contentHost.removeAllViews()

        val s = state
        if (s == null && runtimes == null) {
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
            Tab.RUNTIMES -> renderRuntimesTab(s)
            Tab.PROVIDERS -> renderProvidersTab(s)
            Tab.SYSTEM_AI -> renderSystemAiTab(s)
            Tab.PERMISSIONS -> renderPermissionsTab(s)
        }
    }

    private fun renderTabs() {
        tabBar.removeAllViews()
        val tabs = listOf(
            Tab.RUNTIMES to getString(R.string.taku_ai_tab_runtimes),
            Tab.PROVIDERS to getString(R.string.taku_ai_tab_providers),
            Tab.SYSTEM_AI to getString(R.string.taku_ai_tab_system_ai),
            Tab.PERMISSIONS to getString(R.string.taku_ai_tab_permissions),
        )
        tabs.forEach { (tab, label) ->
            val selected = tab == activeTab
            tabBar.addView(TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                maxLines = 1
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = if (selected) style.mediumFont else style.bodyFont
                setTextColor(if (selected) style.ink else style.muted)
                background = if (selected) style.rounded(style.card, 12f) else null
                setPadding(style.dp(4), style.dp(9), style.dp(4), style.dp(9))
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
            })
        }
    }

    // =========================================================================
    // TAB 1: RUNTIMES (Active Agent + Unified Direct/Via Magpie Connections)
    // =========================================================================
    private fun renderRuntimesTab(s: SystemAiState?) {
        val rtSnap = runtimes
        val allRuntimes = rtSnap?.runtimes.orEmpty()
        val activeRt = allRuntimes.firstOrNull { it.id == rtSnap?.active }
        val allModels = availableMagpieModels(s)

        // Studio Obsidian Hero Card — single source of truth for the active agent runtime
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = style.rounded(style.obsidian, 24f, style.obsidianStroke, 1f)
            setPadding(style.dp(20), style.dp(18), style.dp(20), style.dp(18))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = style.dp(8)
            }
        }
        val activeAcc = activeRt?.account
        val isConnected = when {
            activeAcc == null -> s?.connected == true
            activeAcc.needsMagpieSetup -> false
            activeAcc.connectionMode == "magpie" -> connection?.running != false
            activeAcc.authKind == "subscription" -> activeAcc.subscriptionConnected
            else -> activeAcc.configured
        }
        val heroTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        heroTop.addView(style.pill(
            if (isConnected) "●  ${getString(R.string.taku_ai_connected)}" else "○  ${getString(R.string.taku_ai_disconnected)}",
            style.obsidianElevated,
            if (isConnected) style.successBright else style.accent,
            style.obsidianStroke,
            textSizeSp = 11.5f,
            padH = 11,
            padV = 5,
        ))
        heroTop.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        val modeChip = if (activeAcc != null) runtimeModeChip(activeAcc, allModels) else "Direct"
        heroTop.addView(style.pill(modeChip, style.obsidianElevated, Color.parseColor("#E4E4EA"), style.obsidianStroke, 11.5f, 10, 5))
        hero.addView(heroTop)

        hero.addView(TextView(this).apply {
            text = activeRt?.name ?: "Codex"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            typeface = style.headingFont
            setPadding(0, style.dp(14), 0, style.dp(3))
        })

        val heroSub = if (activeRt != null && activeAcc != null) {
            runtimeDetailLine(activeRt, allModels)
        } else {
            "Active on-device agent runtime"
        }
        hero.addView(TextView(this).apply {
            text = heroSub
            setTextColor(Color.parseColor("#A4A29D"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = style.bodyFont
        })

        val installedCount = allRuntimes.count { it.installed }
        val heroStats = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = style.dp(14)
            }
        }
        heroStats.addView(heroBadge("Runtimes", "$installedCount ready"))
        heroStats.addView(spacer(8))
        heroStats.addView(heroBadge("System AI", if (s?.enabled == true) "Active" else "Paused"))
        heroStats.addView(spacer(8))
        heroStats.addView(heroBadge("Credits", takuCreditsShort(takuAccount ?: s?.takuAccount)))
        hero.addView(heroStats)
        contentHost.addView(hero)

        // Agent Runtimes Header + "+ Add bridge"
        val rtHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(4), style.dp(14), style.dp(4), style.dp(8))
        }
        rtHeader.addView(TextView(this).apply {
            text = "AGENT RUNTIMES"
            setTextColor(style.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            letterSpacing = 0.08f
            typeface = style.mediumFont
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        rtHeader.addView(style.pill("+ Add bridge", style.accentSoft, style.accent, textSizeSp = 12f, padH = 11, padV = 5).apply {
            setOnClickListener {
                TakuAiSheets.openRuntimeSheet(
                    context = this@TakuAiActivity,
                    style = style,
                    existing = null,
                    isActive = false,
                    onSave = { id, name, transport, command, endpoint, useMagpie, tlsPin, token ->
                        runMutation("Saved ACP runtime $name") {
                            client.configureRuntime(id, name, transport, command, endpoint, useMagpie, tlsPin, token)
                            runtimes = client.listRuntimes()
                        }
                    },
                )
            }
        })
        contentHost.addView(rtHeader)

        if (allRuntimes.isEmpty()) {
            val emptyCard = style.cardContainer(16)
            emptyCard.addView(bodyNote("Loading agent runtimes…"))
            contentHost.addView(emptyCard)
            return
        }

        allRuntimes.forEachIndexed { idx, rt ->
            val isActive = rt.id == rtSnap?.active
            val card = buildRuntimeCard(rt, isActive, allModels)
            card.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (idx < allRuntimes.lastIndex) bottomMargin = style.dp(12)
            }
            contentHost.addView(card)
        }
    }

    private fun buildRuntimeCard(
        rt: AgentRuntimeInfo,
        isActive: Boolean,
        allModels: List<AiModel>,
    ): LinearLayout {
        val acc = rt.account
        val isCodex = rt.id == "codex"
        val subPending = acc.subscriptionPhase in setOf("starting", "pending", "verifying")
        val connected = !acc.needsMagpieSetup && (acc.configured || acc.connectionMode == "magpie" || acc.subscriptionConnected)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = style.rounded(
                style.card,
                20f,
                if (isActive) style.accent else style.border,
                if (isActive) 1.5f else 1f,
            )
            setPadding(style.dp(16), style.dp(15), style.dp(16), style.dp(15))
        }

        // Row 1: Title + Active pill + Connection pill
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = style.dp(4)
            }
        }
        topRow.addView(TextView(this).apply {
            text = rt.name
            setTextColor(style.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            typeface = style.headingFont
        })
        if (isActive) {
            topRow.addView(spacer(8))
            topRow.addView(style.pill("Active", style.accentSoft, style.accent, textSizeSp = 11f, padH = 9, padV = 3))
        }
        topRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        val badgeText = when {
            acc.needsMagpieSetup -> getString(R.string.taku_ai_disconnected)
            subPending -> "Signing in…"
            acc.connectionMode == "magpie" -> "Via Magpie"
            acc.authKind == "subscription" && acc.subscriptionConnected ->
                "Direct · ${acc.subscriptionPlan.replaceFirstChar { it.uppercaseChar() }.ifEmpty { "Sub" }}"
            acc.authKind == "api_key" && acc.configured -> "Direct · Key"
            !rt.installed -> "Not installed"
            else -> "Not connected"
        }
        topRow.addView(style.pill(
            badgeText,
            when {
                subPending -> style.warnSoft
                connected -> style.successSoft
                else -> style.chipBg
            },
            when {
                subPending -> style.warn
                connected -> style.success
                else -> style.muted
            },
            textSizeSp = 11f,
            padH = 9,
            padV = 4,
        ))
        card.addView(topRow)

        // Row 2: Crisp 1-line summary
        card.addView(bodyNote(runtimeDetailLine(rt, allModels)))

        if (acc.subscriptionPhase == "reauth_required") {
            card.addView(bodyNote(if (rt.installed) "Sign in again to use your subscription after the system update."
                else "Install the runtime, then sign in again to use your subscription."))
        }

        // Optional Row 3: Pending sign-in box (device code OR browser OAuth guidance)
        if (acc.subscriptionPhase == "pending" && acc.subscriptionCode.isNotEmpty()) {
            val codeBox = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = style.rounded(style.accentSoft, 14f, style.accent, 1f)
                setPadding(style.dp(14), style.dp(11), style.dp(14), style.dp(11))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = style.dp(8)
                }
            }
            codeBox.addView(TextView(this).apply {
                text = acc.subscriptionCode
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
                    cm?.setPrimaryClip(ClipData.newPlainText("Device code", acc.subscriptionCode))
                    Toast.makeText(this@TakuAiActivity, "Code copied", Toast.LENGTH_SHORT).show()
                }
            })
            card.addView(codeBox)
        }

        // Row 4: Clean action row
        val acts = actionRow()
        if (subPending) {
            if (acc.subscriptionUrl.startsWith("https://")) {
                acts.addView(style.button("Open page", primary = true, compact = true) {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(acc.subscriptionUrl))) }
                })
                acts.addView(spacer(8))
            }
            if (!isCodex && acc.subscriptionCode.isEmpty() && acc.subscriptionUrl.startsWith("https://")) {
                acts.addView(style.button("Enter code", compact = true) {
                    TakuAiSheets.openRuntimeAuthCodeSheet(this@TakuAiActivity, style, rt.name) { code ->
                        runMutation("Verified ${rt.name} sign-in") {
                            client.submitRuntimeAuthCode(rt.id, code)
                            runtimes = client.listRuntimes()
                        }
                    }
                })
                acts.addView(spacer(8))
            }
            acts.addView(style.button("Cancel", destructive = true, compact = true) {
                runMutation("Canceled ${rt.name} sign-in") {
                    client.cancelRuntimeSubscription(rt.id)
                    if (isCodex) chatGpt = client.readChatGpt()
                    runtimes = client.listRuntimes()
                }
            })
        } else {
            if (!isActive && rt.installed && !acc.needsMagpieSetup) {
                acts.addView(style.button("Use", primary = connected, compact = true) {
                    runMutation("Switched runtime to ${rt.name}") {
                        runtimes = client.selectRuntime(rt.id)
                    }
                })
                acts.addView(spacer(8))
            }
            acts.addView(style.button(if (connected) "Connection" else "Connect", primary = !connected, compact = true) {
                openUnifiedRuntimeAccountSheet(rt, allModels, acc.connectionMode)
            })
            if (rt.installed && acc.supportsSubscription && !acc.subscriptionConnected && acc.connectionMode == "direct") {
                acts.addView(spacer(8))
                acts.addView(style.button("Sign in", compact = true) {
                    startRuntimeSubscriptionLogin(rt)
                })
            }
            if (!isCodex) {
                acts.addView(spacer(8))
                acts.addView(style.button("Bridge", compact = true) {
                    openRuntimeBridgeSheet(rt, isActive)
                })
            }
        }
        card.addView(acts)
        if (rt.download != null && !subPending) addDownload(card, rt, isActive)
        return card
    }

    /**
     * The runtime's download: its cost, progress and actions. The selected runtime keeps its card
     * actions when its files are missing (an update changed them, or the host did not answer):
     * new tasks fail with a runtime error until it is installed or the user switches to Codex.
     */
    private fun addDownload(card: LinearLayout, rt: AgentRuntimeInfo, isActive: Boolean) {
        val d = rt.download ?: return
        fun size(bytes: Long) = android.text.format.Formatter.formatFileSize(this, bytes)
        fun change(action: String) = runMutation {
            client.changeDownload(action, rt.id)
            runtimes = client.listRuntimes()
        }
        val summary = when (d.state) {
            "downloading" -> if (d.remaining == 0L) "Verifying and installing…"
                else "Downloading · ${size(d.received)} / ${size(d.total)}"
            "removing" -> "Removing…"
            "pausing" -> "Pausing…"
            "failed", "unavailable" -> TakuAiLabels.friendlyError(d.error)
            "checking" -> "Checking files on this device…"
            "paused" -> if (d.error == "RUNTIME_COST_CHANGED") "Paused · needs ${size(d.remaining)}, more than shown before"
                else "Paused · ${size(d.remaining)} left"
            "installed" -> ""
            else -> if (d.remaining == 0L) "Shared files ready" else "${size(d.remaining)} to download · Wi-Fi recommended"
        }
        if (summary.isNotEmpty()) card.addView(bodyNote(summary))
        if (isActive && !rt.installed && d.state != "downloading" && d.state != "removing") {
            card.addView(bodyNote("New tasks cannot start until ${rt.name} is installed. Install it, or use Codex instead."))
            card.addView(style.button("Use Codex", compact = true) {
                runMutation("Switched runtime to Codex") { runtimes = client.selectRuntime("codex") }
            })
        }
        if (d.state == "unavailable" || d.state == "pausing" || !d.costConfirmed) return
        if (d.state == "downloading") {
            if (d.remaining == 0L) return
            card.addView(style.button("Pause", compact = true) { change("install/cancel") })
            return
        }
        if (d.busy) return
        if (!rt.installed) {
            val label = when (d.state) {
                "paused" -> "Resume"
                "failed" -> "Retry"
                else -> if (d.remaining == 0L) "Install" else "Download"
            }
            card.addView(style.button(label, primary = true, compact = true) {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Install ${rt.name}?")
                    .setMessage(if (d.remaining == 0L) "Use the verified files already on this device."
                        else "Download ${size(d.remaining)}. Wi-Fi is recommended. You can pause and resume later.")
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(label) { _, _ -> change("install") }.show()
            })
        }
        if (!isActive && (rt.installed || d.state in setOf("paused", "failed"))) {
            card.addView(style.button("Remove download", destructive = true, compact = true) {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Remove ${rt.name}?")
                    .setMessage("Accounts, chats and files used by other runtimes will be kept.")
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton("Remove") { _, _ -> change("uninstall") }.show()
            })
        }
    }

    // =========================================================================
    // TAB 2: PROVIDERS (FLAG_SECURE — Magpie Gateway & Shared Upstream Supply)
    // =========================================================================
    private fun renderProvidersTab(s: SystemAiState?) {
        // Security notice
        val secBadge = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = style.rounded(style.obsidian, 14f)
            setPadding(style.dp(14), style.dp(9), style.dp(14), style.dp(9))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = style.dp(6)
            }
        }
        secBadge.addView(TextView(this).apply {
            text = "Protected screen · Credentials are hidden from capture."
            setTextColor(Color.parseColor("#D4D4DC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = style.bodyFont
        })
        contentHost.addView(secBadge)

        // 1. Magpie Local Gateway
        contentHost.addView(style.sectionLabel("Magpie gateway"))
        val conn = connection
        val magpieCard = style.cardContainer(16)
        val running = conn?.running == true
        magpieCard.addView(accountHeader(
            title = "Local Magpie ${conn?.version?.takeIf { it.isNotEmpty() } ?: ""}".trim(),
            badge = if (running) "Running" else "Offline",
            positive = running,
        ))
        val nonGroupModels = s?.models?.count { !it.id.startsWith("group/") } ?: conn?.models?.size ?: 0
        val configuredProviders = s?.providers?.count { it.configured } ?: 0
        magpieCard.addView(bodyNote(
            "Shared model gateway for any runtime set to Via Magpie and all System AI scenes · $nonGroupModels models · $configuredProviders providers"
        ))
        magpieCard.addView(style.divider())
        magpieCard.addView(navRow(
            title = getString(R.string.taku_ai_magpie_console),
            subtitle = getString(R.string.taku_ai_magpie_console_sub),
            trailing = "Open ›",
            onClick = { runMutation { client.openMagpie() } },
        ))
        contentHost.addView(magpieCard)

        // 2. Taku Credits
        contentHost.addView(style.sectionLabel("Taku Credits"))
        val tk = takuAccount ?: s?.takuAccount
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
                val avail = if (tk.transientOffline) "Offline" else if (tk.providerRegistered) "Ready" else "Connecting…"
                "${tk.email.ifEmpty { "Active account" }} · $bal · $avail"
            }
            "oauth_pending" -> "Finish sign-in in your browser, then return here."
            "expired" -> "Session expired. Sign in again to restore Taku Credits."
            "locked_boot" -> "Unlock the device to access Taku Credits."
            else -> "Sign in with Google or email to share Taku Credits across Magpie models."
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

        // 3. API Keys (BYOK)
        val keyHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(4), style.dp(14), style.dp(4), style.dp(8))
        }
        keyHeader.addView(TextView(this).apply {
            text = "API KEYS (BYOK)"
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
            keysCard.addView(bodyNote("No shared BYOK API keys saved yet. Add an OpenRouter key here or configure providers in Magpie Console."))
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
        contentHost.addView(keysCard)

        // 4. Gemini (Agy) — only displayed when actually installed on device
        val a = agy
        if (a != null && a.installed) {
            contentHost.addView(style.sectionLabel("Gemini (Agy)"))
            val agyCard = style.cardContainer(16)
            agyCard.addView(accountHeader(
                title = "Google Gemini",
                badge = when {
                    a.connected -> "Connected"
                    a.signInPhase == "pending" -> "Pending code"
                    a.checking -> "Checking…"
                    else -> "Signed out"
                },
                positive = a.connected,
            ))
            agyCard.addView(bodyNote(
                when {
                    a.connected -> buildString {
                        append(a.email.ifEmpty { "Connected" })
                        if (a.selectedModel.isNotEmpty()) append(" · ${a.selectedModel}")
                    }
                    a.signInPhase == "pending" -> "Open Google sign-in and paste the verification code below."
                    else -> "Sign in with Google to use Gemini models through Magpie."
                }
            ))
            val agyActions = actionRow()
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
            agyCard.addView(agyActions)
            contentHost.addView(agyCard)
        }
    }

    // =========================================================================
    // TAB 3: SYSTEM AI (Core Switches, Built-In Apps, Scene Routing & Groups)
    // =========================================================================
    private fun renderSystemAiTab(s: SystemAiState?) {
        if (s == null) {
            val card = style.cardContainer(16)
            card.addView(bodyNote("Loading System AI configuration…"))
            contentHost.addView(card)
            return
        }

        // 1. Core Controls
        contentHost.addView(style.sectionLabel("Core controls"))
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
        val jevRow = actionRow()
        jevRow.addView(style.button(getString(R.string.taku_ai_test_jev), compact = true) {
            TakuAiSheets.openTestJevSheet(this, style) {
                runMutation("Jev synthetic test succeeded") { client.testJev() }
            }
        })
        jevRow.addView(spacer(8))
        jevRow.addView(style.button("Select Jev model", compact = true) {
            openSceneSheet("jev", s)
        })
        controlsCard.addView(jevRow)
        contentHost.addView(controlsCard)

        // 2. Built-in Taku System AI Apps
        if (s.apps.isNotEmpty()) {
            contentHost.addView(style.sectionLabel("Built-in Taku apps"))
            val appsCard = style.cardContainer(16)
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
            contentHost.addView(appsCard)
        }

        // 3. Scene Routing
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

        // 4. Fallback Model Groups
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
            groupCard.addView(bodyNote("No model groups configured yet."))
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

    // =========================================================================
    // TAB 4: PERMISSIONS (Third-Party Policy + Limits & Activity)
    // =========================================================================
    private fun renderPermissionsTab(s: SystemAiState?) {
        // 1. Third-Party App Permission Center
        contentHost.addView(style.sectionLabel("App permission center"))
        val permCard = style.cardContainer(16)
        val perms = appPermissions
        if (perms == null) {
            permCard.addView(bodyNote("Permission center snapshot unavailable."))
        } else {
            permCard.addView(bodyNote("Default access policy for third-party Android apps (UID ≥ 10000)."))
            val modeRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = style.dp(4)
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
                perms.apps.take(12).forEachIndexed { _, extApp ->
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

        // 2. Limits & Recent Activity
        contentHost.addView(style.sectionLabel("Limits & recent activity"))
        val usageCard = style.cardContainer(16)
        val lim = limits
        val metrics = if (lim != null) TakuAiLabels.formatLimitMetrics(lim.limits + lim.usage) else emptyList()
        if (metrics.isNotEmpty()) {
            metrics.forEachIndexed { idx, (label, value) ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, style.dp(8), 0, style.dp(8))
                }
                row.addView(TextView(this).apply {
                    text = label
                    setTextColor(style.muted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    typeface = style.bodyFont
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                row.addView(TextView(this).apply {
                    text = value
                    setTextColor(style.ink)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = style.mediumFont
                })
                usageCard.addView(row)
                if (idx < metrics.lastIndex) usageCard.addView(style.divider())
            }
            if (!s?.usage.isNullOrEmpty()) usageCard.addView(style.divider())
        }
        val usage = s?.usage.orEmpty()
        if (usage.isEmpty()) {
            usageCard.addView(bodyNote("No recent System AI calls recorded yet."))
        } else {
            usage.take(10).forEachIndexed { idx, rec ->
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
                    text = "${TakuAiLabels.modelDisplayName(rec.model, s?.models.orEmpty())} · ${rec.elapsedMs}ms"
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
                if (idx < minOf(usage.size, 10) - 1) usageCard.addView(style.divider())
            }
        }
        contentHost.addView(usageCard)
    }

    // =========================================================================
    // RUNTIME SHEETS & HELPERS
    // =========================================================================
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

    private fun startRuntimeSubscriptionLogin(rt: AgentRuntimeInfo) {
        val label = rt.account.subscriptionLabel.ifEmpty { rt.name }
        runMutation("Started $label sign-in") {
            val status = client.loginRuntimeSubscription(rt.id)
            if (rt.id == "codex") chatGpt = client.readChatGpt()
            runtimes = client.listRuntimes()
            if (status.subscriptionUrl.startsWith("https://") && status.subscriptionCode.isEmpty()) {
                main.post {
                    runCatching {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(status.subscriptionUrl)))
                    }
                }
            }
        }
    }

    private fun openUnifiedRuntimeAccountSheet(
        rt: AgentRuntimeInfo,
        magpieModels: List<AiModel>,
        initialMode: String,
    ) {
        TakuAiSheets.openRuntimeAccountSheet(
            context = this,
            style = style,
            runtime = rt,
            magpieModels = magpieModels,
            initialMode = initialMode,
            onSaveConnection = { connMode, authKind, magpieModel, baseUrl, key ->
                runMutation("Updated ${rt.name} connection") {
                    client.saveRuntimeConnection(rt.id, connMode, authKind, magpieModel, baseUrl, key)
                    if (rt.id == "codex") connection = client.readConnection()
                    runtimes = client.listRuntimes()
                }
            },
            onStartSubscription = { startRuntimeSubscriptionLogin(rt) },
            onCancelSubscription = {
                runMutation("Canceled ${rt.name} sign-in") {
                    client.cancelRuntimeSubscription(rt.id)
                    if (rt.id == "codex") chatGpt = client.readChatGpt()
                    runtimes = client.listRuntimes()
                }
            },
            onClear = {
                val message = if (rt.account.magpieOnly) getString(R.string.taku_ai_connection_reset) else "Signed out of ${rt.name}"
                runMutation(message) {
                    client.clearRuntimeAccount(rt.id)
                    runtimes = client.listRuntimes()
                }
            },
        )
    }

    private fun openRuntimeBridgeSheet(rt: AgentRuntimeInfo, isActive: Boolean) {
        TakuAiSheets.openRuntimeSheet(
            context = this,
            style = style,
            existing = rt,
            isActive = isActive,
            onSave = { id, name, transport, command, endpoint, useMagpie, tlsPin, token ->
                runMutation("Updated ${rt.name}") {
                    client.configureRuntime(id, name, transport, command, endpoint, useMagpie, tlsPin, token)
                    runtimes = client.listRuntimes()
                }
            },
            onSelect = { id ->
                runMutation("Switched runtime to ${rt.name}") {
                    runtimes = client.selectRuntime(id)
                }
            },
            onTest = { id ->
                runMutation("Tested ${rt.name}") {
                    val probe = client.testRuntime(id)
                    main.post {
                        showBanner("${rt.name} OK (${probe.version}, ${probe.latencyMs}ms)", isError = false)
                    }
                }
            },
            onRemove = { id ->
                runMutation("Removed ${rt.name}") {
                    runtimes = client.removeRuntime(id)
                }
            },
        )
    }

    private fun availableMagpieModels(s: SystemAiState?): List<AiModel> =
        connection?.models.orEmpty().ifEmpty { s?.models.orEmpty().filter { !it.id.startsWith("group/") } }

    private fun runtimeModeChip(acc: RuntimeAccountStatus, models: List<AiModel>): String = when {
        acc.needsMagpieSetup -> getString(R.string.taku_ai_magpie_required)
        acc.connectionMode == "magpie" ->
            if (acc.magpieModel.isNotEmpty()) "Via Magpie · ${TakuAiLabels.modelDisplayName(acc.magpieModel, models)}"
            else "Via Magpie"
        acc.authKind == "subscription" && acc.subscriptionConnected ->
            "Direct · ${acc.subscriptionPlan.replaceFirstChar { it.uppercaseChar() }.ifEmpty { "Subscription" }}"
        acc.authKind == "api_key" && acc.configured -> "Direct · API key"
        else -> "Direct"
    }

    private fun runtimeDetailLine(rt: AgentRuntimeInfo, models: List<AiModel>): String {
        val acc = rt.account
        val loc = when {
            rt.transport == "acp_tcp" && rt.endpoint.isNotEmpty() -> "Bridge ${rt.endpoint}"
            rt.installed -> "On-device"
            else -> "Not installed"
        }
        val conn = when {
            acc.needsMagpieSetup -> getString(R.string.taku_ai_magpie_required)
            acc.subscriptionPhase in setOf("starting", "pending", "verifying") ->
                "Finish sign-in in your browser; status updates automatically"
            acc.connectionMode == "magpie" -> {
                val m = if (acc.magpieModel.isNotEmpty()) TakuAiLabels.modelDisplayName(acc.magpieModel, models) else "Magpie default"
                "Via Magpie ($m)"
            }
            acc.authKind == "subscription" && acc.subscriptionConnected ->
                "${acc.subscriptionLabel.ifEmpty { "Subscription" }} connected"
            acc.authKind == "api_key" && acc.configured ->
                "API key ${acc.keyMasked.ifEmpty { "saved" }}"
            acc.supportsSubscription ->
                "${acc.subscriptionLabel.ifEmpty { "Subscription" }}, API key, or Via Magpie"
            else ->
                "Direct API key or Via Magpie"
        }
        return "$loc · $conn"
    }

    // =========================================================================
    // REUSABLE UI PRIMITIVES
    // =========================================================================
    private fun heroBadge(label: String, value: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = style.rounded(style.obsidianElevated, 14f, style.obsidianStroke, 1f)
        setPadding(style.dp(12), style.dp(9), style.dp(12), style.dp(9))
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        addView(TextView(context).apply {
            text = label.uppercase()
            setTextColor(Color.parseColor("#8D8B86"))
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
            topMargin = style.dp(4)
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

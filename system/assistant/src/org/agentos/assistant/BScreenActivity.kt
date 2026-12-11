package org.agentos.assistant

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.os.Process
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedDispatcher
import java.io.IOException
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

class BScreenActivity : Activity() {
    private lateinit var workspace: WorkspaceUi
    private lateinit var style: BScreenStyle
    private lateinit var rootFrame: FrameLayout
    private lateinit var mainColumn: LinearLayout
    private lateinit var topBarHost: FrameLayout
    private lateinit var scroll: ScrollView
    private lateinit var content: LinearLayout
    private var activeSheet: View? = null

    private var catalog: Catalog? = null
    private var selected: Lease? = null
    private var listOffset = 0
    private var readError: String? = null
    private var limitNeedsRefresh = false
    private var feedback: Feedback? = null
    private var pending: FeedbackArea? = null
    private var resumed = false
    private var reading = false
    private var refreshButton: View? = null
    private val changing get() = pending != null
    private val canEditLimit get() = !changing && readError == null && !limitNeedsRefresh
    private var readVersion = 0
    private val appIconCache = mutableMapOf<String, Drawable?>()
    private val poll = Runnable { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(android.R.style.Theme_Material_Light_NoActionBar)
        super.onCreate(savedInstanceState)
        workspace = WorkspaceUi(this)
        style = BScreenStyle(this)
        selected = savedInstanceState?.getBundle("lease")?.let { Lease.restore(it) }
        listOffset = savedInstanceState?.getInt("listOffset") ?: 0

        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR

        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(style.wall)
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
                )
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                WindowInsets.CONSUMED
            }
        }

        mainColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(style.wall)
        }
        topBarHost = FrameLayout(this).apply {
            setBackgroundColor(style.surface)
        }
        mainColumn.addView(topBarHost, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        mainColumn.addView(View(this).apply { setBackgroundColor(style.border) }, LinearLayout.LayoutParams(MATCH_PARENT, style.dp(1)))

        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(style.dp(16), style.dp(16), style.dp(16), style.dp(32))
        }
        scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(content, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        mainColumn.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        rootFrame.addView(mainColumn, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        setContentView(rootFrame)
        rootFrame.requestApplyInsets()
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::back)
        render(offset = if (selected == null) listOffset else 0)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        dismissSheet()
        selected = null
        listOffset = 0
        feedback = null
        render(offset = 0)
        refresh()
    }

    override fun onResume() {
        super.onResume()
        if (display?.displayId != Display.DEFAULT_DISPLAY) {
            finish()
            return
        }
        resumed = true
        refresh()
    }

    override fun onPause() {
        resumed = false
        readVersion++
        NativeClient.main.removeCallbacks(poll)
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        selected?.let { outState.putBundle("lease", it.save()) }
        outState.putInt("listOffset", if (selected == null) scroll.scrollY else listOffset)
    }

    private fun back() {
        if (dismissSheet()) return
        if (selected == null) {
            finish()
        } else {
            selected = null
            feedback = null
            render(offset = listOffset)
        }
    }

    private fun active() = resumed && !isFinishing && !isDestroyed && display?.displayId == Display.DEFAULT_DISPLAY

    private fun refresh() {
        if (!active() || reading || changing) return
        NativeClient.main.removeCallbacks(poll)
        reading = true
        syncRefreshButton()
        val version = readVersion
        NativeClient.io.execute {
            val result = attempt { readCatalog(call("list")) }
            NativeClient.main.post {
                reading = false
                if (!active()) return@post
                if (version != readVersion) {
                    refresh()
                    return@post
                }
                val updated = result.getOrNull()
                val error = result.exceptionOrNull()?.let { failure ->
                    ownerError(failure) ?: getString(R.string.workspace_unavailable_copy)
                }
                if ((updated != null && (updated != catalog || limitNeedsRefresh)) || error != readError) {
                    val offset = if (catalog == null && selected == null) listOffset else scroll.scrollY
                    if (updated != null) {
                        catalog = updated
                        limitNeedsRefresh = false
                    }
                    readError = error
                    render(offset)
                } else {
                    syncRefreshButton()
                }
                NativeClient.main.postDelayed(poll, 4_000)
            }
        }
    }

    private fun <T> perform(
        operation: () -> T,
        area: FeedbackArea = FeedbackArea.Page,
        onSuccess: (T) -> Unit = {},
    ) {
        if (!active() || changing) return
        pending = area
        readVersion++
        NativeClient.main.removeCallbacks(poll)
        feedback = null
        render()
        NativeClient.io.execute {
            val result = attempt(operation)
            NativeClient.main.post {
                if (isFinishing || isDestroyed) return@post
                pending = null
                val previousSelection = selected
                result.onSuccess(onSuccess).onFailure { failure ->
                    val message = if (area == FeedbackArea.Limit) {
                        limitNeedsRefresh = true
                        limitError(failure)
                    } else errorText(failure)
                    feedback = Feedback(area, message, isError = true)
                }
                render(if (previousSelection != null && selected == null) listOffset else scroll.scrollY)
                refresh()
            }
        }
    }

    private fun call(action: String, input: JSONObject = JSONObject()): JSONObject =
        WorkspaceCommands.call(applicationContext, "workspaces/$action", input, Process.myUid())

    private fun configure(change: PolicyChange) {
        val area = if (change is PolicyChange.Limit) FeedbackArea.Limit else FeedbackArea.Page
        perform({ writePolicy(change) }, area) { policySaved(it, area) }
    }

    private fun writePolicy(change: PolicyChange): Policy =
        readPolicy(call("configure", JSONObject().put("patch", change.json())).getJSONObject("policy"))

    private fun policySaved(policy: Policy, area: FeedbackArea) {
        catalog = catalog?.copy(policy = policy)
        val message = if (area == FeedbackArea.Limit) R.string.workspace_limit_saved else R.string.workspace_saved
        feedback = Feedback(area, getString(message), isError = false)
    }

    // A read starts and ends every few seconds. Only the refresh button depends on it, so the bar
    // itself stays in place: rebuilding it would drop a tap or the accessibility focus on it.
    private fun syncRefreshButton() {
        refreshButton?.apply {
            isEnabled = !changing && !reading
            alpha = if (isEnabled) 1f else 0.4f
        }
    }

    private fun renderTopBar() {
        topBarHost.removeAllViews()
        val lease = selected
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(style.dp(if (lease == null) 16 else 6), style.dp(10), style.dp(12), style.dp(10))
        }

        if (lease == null) {
            val emblem = FrameLayout(this).apply {
                background = style.shape(style.ink, 10)
                clipToOutline = true
                val iv = ImageView(this@BScreenActivity).apply {
                    setImageResource(R.mipmap.ic_bscreen)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                addView(iv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
            bar.addView(emblem, LinearLayout.LayoutParams(style.dp(34), style.dp(34)).apply { marginEnd = style.dp(10) })

            val titles = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(style.text(getString(R.string.bscreen_title), 19f, style.ink, style.heading).apply {
                    isAccessibilityHeading = true
                })
                addView(style.text(getString(R.string.workspace_title), 12f, style.muted))
            }
            bar.addView(titles, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

            val refreshIcon = style.iconButton(R.drawable.ic_taku_refresh, getString(R.string.workspace_refresh)) {
                refresh()
            }
            refreshButton = refreshIcon
            syncRefreshButton()
            bar.addView(refreshIcon, LinearLayout.LayoutParams(style.dp(40), style.dp(40)).apply { marginEnd = style.dp(6) })

            val launchEnabled = !changing && readError == null && catalog?.policy?.allowBackground == true
            val launchPill = style.iconPill(R.drawable.ic_taku_plus, getString(R.string.bscreen_launch_action), primary = true) {
                openLaunchSheet()
            }.apply {
                isEnabled = launchEnabled
                alpha = if (launchEnabled) 1f else 0.4f
            }
            bar.addView(launchPill, LinearLayout.LayoutParams(WRAP_CONTENT, style.dp(38)))
        } else {
            val backBtn = style.iconButton(R.drawable.ic_taku_arrow_left, getString(R.string.workspace_back)) {
                back()
            }
            bar.addView(backBtn, LinearLayout.LayoutParams(style.dp(44), style.dp(44)))
            bar.addView(style.text(getString(R.string.workspace_detail_back), 19f, style.ink, style.heading).apply {
                isAccessibilityHeading = true
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = style.dp(4) })

            val refreshIcon = style.iconButton(R.drawable.ic_taku_refresh, getString(R.string.workspace_refresh)) {
                refresh()
            }
            refreshButton = refreshIcon
            syncRefreshButton()
            bar.addView(refreshIcon, LinearLayout.LayoutParams(style.dp(40), style.dp(40)))
        }

        topBarHost.addView(bar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun render(offset: Int = scroll.scrollY) {
        renderTopBar()
        content.removeAllViews()
        val lease = selected
        val snapshot = catalog

        // Feedback / error banner
        val banner = feedbackBannerData()
        if (banner != null) {
            content.addView(createBanner(banner.first, banner.second),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = style.dp(12) })
        }

        when {
            lease != null && snapshot != null -> {
                val screen = snapshot.screens.firstOrNull { it.lease == lease }
                if (screen == null) {
                    content.addView(createMessageCard(getString(R.string.workspace_error_changed), isError = true))
                } else {
                    renderDetails(screen)
                }
            }
            snapshot != null -> renderDashboard(snapshot)
            readError != null -> content.addView(createMessageCard(checkNotNull(readError), isError = true))
            else -> content.addView(createMessageCard(getString(R.string.workspace_loading), isError = false))
        }

        scroll.post { scroll.scrollTo(0, offset) }
    }

    private fun feedbackBannerData(): Pair<String, Int>? {
        readError?.let { if (catalog != null) return it to style.error }
        val activePending = pending
        if (activePending != null) {
            val msg = getString(if (activePending == FeedbackArea.Limit) R.string.workspace_limit_saving else R.string.workspace_action_pending)
            return msg to style.orange
        }
        val fb = feedback ?: return null
        return fb.message to if (fb.isError) style.error else style.success
    }

    private fun createBanner(message: String, dotColor: Int) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = style.card(14)
        setPaddingRelative(style.dp(14), style.dp(10), style.dp(14), style.dp(10))
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        addView(View(this@BScreenActivity).apply { background = style.shape(dotColor, 4) },
            LinearLayout.LayoutParams(style.dp(8), style.dp(8)).apply { marginEnd = style.dp(10) })
        addView(style.text(message, 13.5f, style.ink, style.medium), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    }

    private fun createMessageCard(message: String, isError: Boolean) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = style.card(18)
        setPaddingRelative(style.dp(16), style.dp(18), style.dp(16), style.dp(18))
        val dot = FrameLayout(this@BScreenActivity).apply {
            background = style.shape(if (isError) style.errorSoft else style.wall, 12)
            val iv = ImageView(this@BScreenActivity).apply {
                setImageResource(if (isError) R.drawable.ic_taku_info else R.drawable.ic_taku_window)
                imageTintList = ColorStateList.valueOf(if (isError) style.error else style.muted)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(iv, FrameLayout.LayoutParams(style.dp(20), style.dp(20), Gravity.CENTER))
        }
        addView(dot, LinearLayout.LayoutParams(style.dp(40), style.dp(40)).apply { marginEnd = style.dp(12) })
        addView(style.text(message, 14.5f, if (isError) style.error else style.muted, style.body),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    }

    private fun renderDashboard(snapshot: Catalog) {
        val policy = snapshot.policy
        val activeScreens = snapshot.screens
        val taskCount = activeScreens.mapTo(HashSet()) { it.lease.threadId }.size
        val blockedCount = policy.blockedPackages.size
        val canEdit = !changing && readError == null

        // 1. Live Status & Capacity Hero Card
        val heroCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = style.card(20)
            setPaddingRelative(style.dp(18), style.dp(16), style.dp(18), style.dp(16))
        }

        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val (statusText, statusDotColor, statusBgColor, statusFgColor) = when {
            !policy.allowBackground -> Quad(getString(R.string.bscreen_status_off), style.muted, style.wall, style.muted)
            activeScreens.isNotEmpty() -> Quad(getString(R.string.bscreen_status_active), style.success, style.successSoft, style.success)
            else -> Quad(getString(R.string.bscreen_status_ready), style.orange, style.orangeSoft, style.orange)
        }
        val statusPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = style.shape(statusBgColor, 14)
            setPaddingRelative(style.dp(10), style.dp(5), style.dp(12), style.dp(5))
            addView(View(this@BScreenActivity).apply { background = style.shape(statusDotColor, 4) },
                LinearLayout.LayoutParams(style.dp(7), style.dp(7)).apply { marginEnd = style.dp(6) })
            addView(style.text(statusText, 12.5f, statusFgColor, style.medium))
        }
        statusRow.addView(statusPill, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        statusRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        val capacityText = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            addView(style.text(activeScreens.size.toString(), 24f, style.ink, style.heading))
            addView(style.text(" / ${policy.maxActiveScreens}", 14f, style.muted, style.medium).apply {
                setPaddingRelative(style.dp(2), 0, 0, style.dp(2))
            })
        }
        statusRow.addView(capacityText, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        heroCard.addView(statusRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Segmented Capacity Bar
        val segments = policy.maxActiveScreens.coerceIn(1, 12)
        val gauge = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = segments.toFloat()
        }
        for (i in 0 until segments) {
            val filled = i < activeScreens.size
            val cell = View(this).apply {
                background = style.shape(if (filled) style.orange else style.controlSoft, 4)
            }
            gauge.addView(cell, LinearLayout.LayoutParams(0, style.dp(7), 1f).apply {
                if (i > 0) marginStart = style.dp(4)
            })
        }
        heroCard.addView(gauge, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = style.dp(14)
            bottomMargin = style.dp(14)
        })

        // 3-Column Metrics Strip
        val metrics = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 3f
        }
        metrics.addView(metricTile(activeScreens.size.toString(), getString(R.string.bscreen_metric_screens)),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = style.dp(6) })
        metrics.addView(metricTile(taskCount.toString(), getString(R.string.bscreen_metric_tasks)),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = style.dp(3); marginEnd = style.dp(3) })
        metrics.addView(metricTile(blockedCount.toString(), getString(R.string.bscreen_metric_blocked)) {
            if (canEdit) chooseApps()
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = style.dp(6) })
        heroCard.addView(metrics, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        content.addView(heroCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // 2. Active Workspaces Section
        if (readError == null) {
            val countCaption = if (activeScreens.isEmpty()) null else
                resources.getQuantityString(R.plurals.workspace_spaces, activeScreens.size, activeScreens.size)
            addSectionHeader(getString(R.string.workspace_active), countCaption)

            if (activeScreens.isEmpty()) {
                val emptyCard = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    background = style.card(18)
                    setPaddingRelative(style.dp(20), style.dp(22), style.dp(20), style.dp(20))
                    val iconBadge = FrameLayout(this@BScreenActivity).apply {
                        background = style.shape(style.wall, 16)
                        val iv = ImageView(this@BScreenActivity).apply {
                            setImageResource(R.drawable.ic_taku_window)
                            imageTintList = ColorStateList.valueOf(style.ink)
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        }
                        addView(iv, FrameLayout.LayoutParams(style.dp(24), style.dp(24), Gravity.CENTER))
                    }
                    addView(iconBadge, LinearLayout.LayoutParams(style.dp(48), style.dp(48)))
                    addView(style.text(getString(R.string.workspace_empty_title), 16f, style.ink, style.medium).apply {
                        gravity = Gravity.CENTER
                    }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(12) })
                    addView(style.text(getString(R.string.workspace_empty_copy), 13.5f, style.muted).apply {
                        gravity = Gravity.CENTER
                    }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(4) })

                    val cta = style.iconPill(R.drawable.ic_taku_plus, getString(R.string.bscreen_launch_cta), primary = true) {
                        openLaunchSheet()
                    }.apply {
                        isEnabled = canEdit && policy.allowBackground
                        alpha = if (isEnabled) 1f else 0.45f
                    }
                    addView(cta, LinearLayout.LayoutParams(WRAP_CONTENT, style.dp(42)).apply { topMargin = style.dp(16) })
                }
                content.addView(emptyCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            } else {
                activeScreens.forEachIndexed { idx, screen ->
                    content.addView(createWorkspaceCard(screen), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        if (idx > 0) topMargin = style.dp(10)
                    })
                }
            }
        }

        // 3. Workspace Settings Section
        addSectionHeader(getString(R.string.workspace_settings))
        val settingsCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = style.card(18)
            setPaddingRelative(style.dp(16), style.dp(6), style.dp(16), style.dp(14))
        }

        val bgCopy = getString(if (policy.allowBackground) R.string.workspace_allow_copy else R.string.workspace_background_off_copy)
        settingsCard.addView(createToggleRow(
            title = getString(R.string.workspace_allow),
            subtitle = bgCopy,
            checked = policy.allowBackground,
            enabled = canEdit,
        ) { next ->
            if (next != policy.allowBackground) configure(PolicyChange.Background(next))
        })

        settingsCard.addView(hairlineDivider())

        settingsCard.addView(createToggleRow(
            title = getString(R.string.workspace_jev_close),
            subtitle = getString(R.string.workspace_jev_close_copy),
            checked = policy.jevCloseEnabled,
            enabled = canEdit,
        ) { next ->
            if (next != policy.jevCloseEnabled) configure(PolicyChange.JevClose(next))
        })

        settingsCard.addView(hairlineDivider())

        // Limit Stepper Row
        val range = snapshot.limitRange
        val currentLimit = policy.maxActiveScreens
        val limitRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(0, style.dp(12), 0, style.dp(2))
            val top = LinearLayout(this@BScreenActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val labelCol = LinearLayout(this@BScreenActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(style.text(getString(R.string.workspace_limit), 15f, style.ink, style.medium))
                    addView(style.text(getString(R.string.workspace_limit_range, range.first, range.last), 12.5f, style.muted),
                        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(2) })
                }
                addView(labelCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = style.dp(12) })

                val stepper = LinearLayout(this@BScreenActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = style.shape(style.wall, 14, style.border)
                    setPadding(style.dp(4), style.dp(4), style.dp(4), style.dp(4))
                    val dec = stepperButton(R.drawable.ic_taku_minus, getString(R.string.workspace_limit_decrease),
                        enabled = canEditLimit && currentLimit - 1 in range) {
                        configure(PolicyChange.Limit(currentLimit - 1))
                    }
                    val countTv = style.text(currentLimit.toString(), 16f, style.ink, style.heading).apply {
                        gravity = Gravity.CENTER
                        minWidth = style.dp(34)
                        contentDescription = getString(R.string.workspace_limit_current, currentLimit)
                    }
                    val inc = stepperButton(R.drawable.ic_taku_plus, getString(R.string.workspace_limit_increase),
                        enabled = canEditLimit && currentLimit + 1 in range) {
                        configure(PolicyChange.Limit(currentLimit + 1))
                    }
                    addView(dec, LinearLayout.LayoutParams(style.dp(34), style.dp(34)))
                    addView(countTv, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                    addView(inc, LinearLayout.LayoutParams(style.dp(34), style.dp(34)))
                }
                addView(stepper, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            }
            addView(top, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(style.text(getString(R.string.workspace_limit_copy), 12.5f, style.muted),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(8) })
        }
        settingsCard.addView(limitRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        content.addView(settingsCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // 4. App Permissions Section
        addSectionHeader(getString(R.string.workspace_permissions))
        val permsCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = style.card(18)
            clipToOutline = true
        }
        val appsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = style.ripple(Color.TRANSPARENT, 0)
            setPaddingRelative(style.dp(16), style.dp(14), style.dp(14), style.dp(14))
            isEnabled = canEdit
            isClickable = canEdit
            isFocusable = canEdit
            alpha = if (canEdit) 1f else 0.45f
            setOnClickListener { chooseApps() }

            val badge = FrameLayout(this@BScreenActivity).apply {
                background = style.shape(style.wall, 12)
                val iv = ImageView(this@BScreenActivity).apply {
                    setImageResource(R.drawable.ic_taku_apps)
                    imageTintList = ColorStateList.valueOf(style.ink)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                addView(iv, FrameLayout.LayoutParams(style.dp(20), style.dp(20), Gravity.CENTER))
            }
            addView(badge, LinearLayout.LayoutParams(style.dp(40), style.dp(40)).apply { marginEnd = style.dp(12) })

            val col = LinearLayout(this@BScreenActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(style.text(getString(R.string.workspace_allowed_apps), 15f, style.ink, style.medium))
                addView(style.text(getString(R.string.workspace_apps_note), 12.5f, style.muted),
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(2) })
            }
            addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = style.dp(8) })

            val summaryText = if (blockedCount == 0) getString(R.string.bscreen_all_allowed)
                else getString(R.string.bscreen_blocked_summary, blockedCount)
            val summaryPill = style.text(summaryText, 11.5f,
                if (blockedCount == 0) style.success else style.orange, style.medium).apply {
                background = style.shape(if (blockedCount == 0) style.successSoft else style.orangeSoft, 10)
                setPaddingRelative(style.dp(8), style.dp(4), style.dp(8), style.dp(4))
            }
            addView(summaryPill, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(6) })

            val chev = ImageView(this@BScreenActivity).apply {
                setImageResource(R.drawable.ic_taku_chevron_right)
                imageTintList = ColorStateList.valueOf(style.muted)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(chev, LinearLayout.LayoutParams(style.dp(16), style.dp(16)))
        }
        permsCard.addView(appsRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        if (snapshot.revocations.isNotEmpty()) {
            permsCard.addView(View(this).apply { setBackgroundColor(style.border) }, LinearLayout.LayoutParams(MATCH_PARENT, style.dp(1)))
            val revBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPaddingRelative(style.dp(16), style.dp(12), style.dp(16), style.dp(14))
                addView(style.sectionLabel(getString(R.string.bscreen_access_changes)))
                snapshot.revocations.forEachIndexed { idx, receipt ->
                    if (idx > 0) {
                        addView(View(this@BScreenActivity).apply { setBackgroundColor(style.border) },
                            LinearLayout.LayoutParams(MATCH_PARENT, style.dp(1)).apply {
                                topMargin = style.dp(10)
                                bottomMargin = style.dp(10)
                            })
                    }
                    val row = LinearLayout(this@BScreenActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        val head = LinearLayout(this@BScreenActivity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            addView(style.text(receipt.task, 14f, style.ink, style.medium),
                                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = style.dp(8) })
                            val pill = style.text(getString(receipt.status), 11.5f, style.orange, style.medium).apply {
                                background = style.shape(style.orangeSoft, 10)
                                setPaddingRelative(style.dp(8), style.dp(3), style.dp(8), style.dp(3))
                            }
                            addView(pill, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                        }
                        addView(head, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                        if (receipt.packages.isNotEmpty()) {
                            addView(style.text(receipt.packages.joinToString(", "), 12.5f, style.muted),
                                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(3) })
                        }
                        if (receipt.error.isNotEmpty()) {
                            addView(style.text(receipt.error, 12.5f, style.error),
                                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(3) })
                        }
                    }
                    addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(8) })
                }
            }
            permsCard.addView(revBox, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        content.addView(permsCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun createWorkspaceCard(screen: ManagedWorkspace): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = style.ripple(style.surface, 18, style.border)
            setPaddingRelative(style.dp(14), style.dp(14), style.dp(14), style.dp(12))
            isClickable = true
            isFocusable = true
            isScreenReaderFocusable = true
            setOnClickListener {
                listOffset = scroll.scrollY
                selected = screen.lease
                feedback = null
                render(offset = 0)
            }
        }

        // Top Row: App Icon + Title/Task + Status Badge
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(appIconBadge(screen.pkg, screen.app, 44, 13),
            LinearLayout.LayoutParams(style.dp(44), style.dp(44)).apply { marginEnd = style.dp(12) })

        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(style.text(screen.app, 15.5f, style.ink, style.medium).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            if (screen.task != screen.app) {
                addView(style.text(screen.task, 13f, style.muted).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(2) })
            }
        }
        head.addView(info, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = style.dp(8) })
        head.addView(statusBadge(screen), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        card.addView(head, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Metadata Chips Row
        val meta = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (screen.displayId > 0) {
            meta.addView(microChip(getString(R.string.bscreen_display_badge, screen.displayId)),
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(6) })
        }
        meta.addView(microChip("${getString(R.string.workspace_detail_input)}: ${getString(screen.inputOwner)}"),
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        card.addView(meta, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(10) })

        // Quick Actions Row
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (screen.canPreview) {
            val viewBtn = style.iconPill(R.drawable.ic_taku_eye, getString(R.string.workspace_view_live), primary = true) {
                screenAction("preview", screen)
            }.apply {
                isEnabled = !changing
                alpha = if (isEnabled) 1f else 0.45f
            }
            actions.addView(viewBtn, LinearLayout.LayoutParams(WRAP_CONTENT, style.dp(36)).apply { marginEnd = style.dp(8) })
        }
        if (screen.canPreview && screen.inputOwner != R.string.workspace_input_paused) {
            val pauseBtn = style.iconPill(R.drawable.ic_taku_pause, getString(R.string.workspace_pause), primary = false) {
                screenAction("pause", screen)
            }.apply {
                isEnabled = !changing
                alpha = if (isEnabled) 1f else 0.45f
            }
            actions.addView(pauseBtn, LinearLayout.LayoutParams(WRAP_CONTENT, style.dp(36)).apply { marginEnd = style.dp(8) })
        }
        actions.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val detailsHint = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(style.text(getString(R.string.bscreen_details_label), 13f, style.muted, style.medium))
            val chev = ImageView(this@BScreenActivity).apply {
                setImageResource(R.drawable.ic_taku_chevron_right)
                imageTintList = ColorStateList.valueOf(style.muted)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(chev, LinearLayout.LayoutParams(style.dp(15), style.dp(15)).apply { marginStart = style.dp(2) })
        }
        actions.addView(detailsHint, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        card.addView(actions, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(12) })

        return card
    }

    private fun renderDetails(screen: ManagedWorkspace) {
        // 1. Hero App Card
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = style.card(20)
            setPaddingRelative(style.dp(16), style.dp(16), style.dp(16), style.dp(16))
            addView(appIconBadge(screen.pkg, screen.app, 52, 15),
                LinearLayout.LayoutParams(style.dp(52), style.dp(52)).apply { marginEnd = style.dp(14) })
            val col = LinearLayout(this@BScreenActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(style.text(screen.app, 19f, style.ink, style.heading))
                if (screen.task != screen.app) {
                    addView(style.text(screen.task, 13.5f, style.muted),
                        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(2) })
                }
                addView(statusBadge(screen), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = style.dp(8) })
            }
            addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        content.addView(hero, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // 2. 2×2 Telemetry Grid
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 2f
            addView(telemetryCard(getString(R.string.workspace_detail_state), screen.status),
                LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginEnd = style.dp(5) })
            addView(telemetryCard(getString(R.string.workspace_detail_input), getString(screen.inputOwner)),
                LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginStart = style.dp(5) })
        }
        val displayLabel = if (screen.displayId > 0) getString(R.string.bscreen_display_badge, screen.displayId)
            else getString(R.string.bscreen_display_pending)
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 2f
            addView(telemetryCard("BScreen", displayLabel),
                LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginEnd = style.dp(5) })
            addView(telemetryCard(getString(R.string.workspace_detail_account), getString(R.string.workspace_detail_account_copy)),
                LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginStart = style.dp(5) })
        }
        content.addView(row1, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(10) })
        content.addView(row2, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(10) })

        // 3. Alerts (if any)
        val notices = buildList {
            if (screen.cleanupFailed) add(getString(R.string.workspace_cleanup_retry) to true)
            if (!screen.agentAllowed) add(getString(R.string.workspace_agent_blocked_copy) to false)
            if (screen.lastError.isNotEmpty()) add(screen.lastError to true)
        }
        notices.forEach { (msg, severe) ->
            val alert = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = style.shape(if (severe) style.errorSoft else style.orangeSoft, 14)
                setPaddingRelative(style.dp(14), style.dp(12), style.dp(14), style.dp(12))
                addView(style.text(msg, 13.5f, if (severe) style.error else style.ink),
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
            content.addView(alert, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(10) })
        }

        // 4. Controls Card
        addSectionHeader(getString(R.string.workspace_actions))
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = style.card(18)
            setPaddingRelative(style.dp(16), style.dp(16), style.dp(16), style.dp(16))
        }

        val liveBtn = style.fullButton(R.drawable.ic_taku_eye, getString(R.string.workspace_view_live),
            primary = true, enabled = screen.canPreview && !changing) {
            screenAction("preview", screen)
        }
        controls.addView(liveBtn, LinearLayout.LayoutParams(MATCH_PARENT, style.dp(48)))
        controls.addView(style.text(getString(R.string.workspace_detail_hint), 12.5f, style.muted),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(8) })

        val secondaryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 2f
            val pauseEnabled = screen.canPreview && screen.inputOwner != R.string.workspace_input_paused && !changing
            addView(style.fullButton(R.drawable.ic_taku_pause, getString(R.string.workspace_pause),
                primary = false, enabled = pauseEnabled) { screenAction("pause", screen) },
                LinearLayout.LayoutParams(0, style.dp(44), 1f).apply { marginEnd = style.dp(5) })
            addView(style.fullButton(R.drawable.ic_taku_chat, getString(R.string.workspace_open_task),
                primary = false, enabled = !changing) { screenAction("open", screen) },
                LinearLayout.LayoutParams(0, style.dp(44), 1f).apply { marginStart = style.dp(5) })
        }
        controls.addView(secondaryRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(12) })

        val closeBtn = style.fullButton(R.drawable.ic_taku_trash, getString(R.string.workspace_close),
            primary = false, destructive = true, enabled = !screen.cleanupFailed && !changing) {
            confirmClose(screen)
        }
        controls.addView(closeBtn, LinearLayout.LayoutParams(MATCH_PARENT, style.dp(44)).apply { topMargin = style.dp(10) })

        content.addView(controls, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun screenAction(action: String, screen: ManagedWorkspace) {
        perform({ call(action, screen.lease.json()) })
    }

    private fun confirmClose(screen: ManagedWorkspace) {
        val lease = screen.lease
        val request = lease.json().put("returnToThread", true)
        if (screen.allocationId.isNotEmpty()) request.put("allocationId", screen.allocationId)
        AlertDialog.Builder(this)
            .setTitle(R.string.workspace_close_title)
            .setMessage(R.string.workspace_close_copy)
            .setNegativeButton(R.string.workspace_cancel, null)
            .setPositiveButton(R.string.workspace_close) { _, _ ->
                perform({ call("release", request).has("returnError") }) { returnFailed ->
                    if (selected == lease) selected = null
                    feedback = Feedback(
                        FeedbackArea.Page,
                        getString(if (returnFailed) R.string.bscreen_return_failed else R.string.bscreen_closed),
                        isError = returnFailed,
                    )
                }
            }.show()
    }

    // --- Flagship Searchable App Access Manager Sheet ---
    private fun chooseApps() {
        perform({ readApps(call("apps")) }) { apps -> if (active()) showAppsSheet(apps) }
    }

    private fun showAppsSheet(apps: List<AppAccess>) {
        dismissSheet()
        val changes = mutableMapOf<String, Boolean>()
        var filterMode = 0 // 0 = All, 1 = Allowed, 2 = Blocked
        var queryText = ""

        val listHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val filterStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val saveBar = FrameLayout(this).apply { visibility = View.GONE }

        val sheet = createBottomSheet(getString(R.string.workspace_allowed_apps), getString(R.string.workspace_apps_note))

        val searchBox = createSearchBox(getString(R.string.bscreen_search_apps))
        sheet.body.addView(searchBox, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = style.dp(10) })
        sheet.body.addView(filterStrip, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = style.dp(10) })
        sheet.body.addView(listHost, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        sheet.column.addView(saveBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(10) })

        fun effectiveAllowed(app: AppAccess): Boolean = changes[app.pkg] ?: app.allowed

        fun renderSaveBar() {
            saveBar.removeAllViews()
            if (changes.isEmpty()) {
                saveBar.visibility = View.GONE
                return
            }
            saveBar.visibility = View.VISIBLE
            val saveBtn = style.fullButton(R.drawable.ic_taku_check, getString(R.string.bscreen_save_changes, changes.size),
                primary = true, accent = true) {
                val snapshotChanges = changes.toMap()
                dismissSheet()
                perform({
                    val blocked = readPolicy(call("list").getJSONObject("policy")).blockedPackages.toMutableSet()
                    for ((pkg, allowedNow) in snapshotChanges) {
                        if (allowedNow) blocked.remove(pkg) else blocked.add(pkg)
                    }
                    writePolicy(PolicyChange.BlockedApps(blocked))
                }) { policySaved(it, FeedbackArea.Page) }
            }
            saveBar.addView(saveBtn, FrameLayout.LayoutParams(MATCH_PARENT, style.dp(46)))
        }

        lateinit var renderList: () -> Unit

        fun renderFilters() {
            filterStrip.removeAllViews()
            val allowedCount = apps.count { effectiveAllowed(it) }
            val blockedCount = apps.size - allowedCount
            val tabs = listOf(
                0 to "${getString(R.string.bscreen_filter_all)} (${apps.size})",
                1 to "${getString(R.string.bscreen_filter_allowed)} ($allowedCount)",
                2 to "${getString(R.string.bscreen_filter_blocked)} ($blockedCount)",
            )
            tabs.forEachIndexed { idx, (mode, label) ->
                val selectedTab = filterMode == mode
                filterStrip.addView(style.filterPill(label, selectedTab) {
                    filterMode = mode
                    renderFilters()
                    renderList()
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    if (idx > 0) marginStart = style.dp(6)
                })
            }
        }

        renderList = {
            listHost.removeAllViews()
            val q = queryText.trim().lowercase(Locale.ROOT)
            val filtered = apps.filter { app ->
                val allowedNow = effectiveAllowed(app)
                val matchesFilter = when (filterMode) {
                    1 -> allowedNow
                    2 -> !allowedNow
                    else -> true
                }
                val matchesQuery = q.isEmpty() ||
                    app.label.lowercase(Locale.ROOT).contains(q) ||
                    app.pkg.lowercase(Locale.ROOT).contains(q)
                matchesFilter && matchesQuery
            }
            if (filtered.isEmpty()) {
                val empty = style.text(
                    getString(if (apps.isEmpty()) R.string.workspace_apps_empty else R.string.bscreen_no_matching_apps),
                    14f, style.muted, style.medium
                ).apply {
                    gravity = Gravity.CENTER
                    setPadding(style.dp(16), style.dp(24), style.dp(16), style.dp(24))
                    background = style.card(16)
                }
                listHost.addView(empty, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            } else {
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = style.card(16)
                    clipToOutline = true
                }
                filtered.forEachIndexed { idx, app ->
                    if (idx > 0) {
                        card.addView(View(this).apply { setBackgroundColor(style.border) },
                            LinearLayout.LayoutParams(MATCH_PARENT, style.dp(1)).apply { marginStart = style.dp(64) })
                    }
                    val allowedNow = effectiveAllowed(app)
                    val toggleView = createTakuSwitch(allowedNow, enabled = true)
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = style.ripple(Color.TRANSPARENT, 0)
                        setPaddingRelative(style.dp(12), style.dp(10), style.dp(14), style.dp(10))
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            val next = !effectiveAllowed(app)
                            if (next == app.allowed) changes.remove(app.pkg) else changes[app.pkg] = next
                            updateTakuSwitch(toggleView, next, true)
                            renderFilters()
                            renderSaveBar()
                        }

                        addView(appIconBadge(app.pkg, app.label, 38, 11),
                            LinearLayout.LayoutParams(style.dp(38), style.dp(38)).apply { marginEnd = style.dp(12) })
                        val col = LinearLayout(this@BScreenActivity).apply {
                            orientation = LinearLayout.VERTICAL
                            addView(style.text(app.label, 14.5f, style.ink, style.medium).apply {
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                            })
                            val sub = if (app.installed) app.pkg else "${app.pkg} · ${getString(R.string.bscreen_not_installed)}"
                            addView(style.text(sub, 12f, style.muted).apply {
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(1) })
                        }
                        addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = style.dp(10) })
                        addView(toggleView, LinearLayout.LayoutParams(style.dp(46), style.dp(26)))
                    }
                    card.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                }
                listHost.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
        }

        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                queryText = s?.toString().orEmpty()
                renderList()
            }
        })

        renderFilters()
        renderList()
        showBottomSheet(sheet.overlay, sheet.column)
    }

    // --- Launch App Directly on BScreen Sheet ---
    private fun openLaunchSheet() {
        val snapshot = catalog
        if (snapshot == null || !snapshot.policy.allowBackground) {
            feedback = Feedback(FeedbackArea.Page, getString(R.string.bscreen_launch_disabled), isError = true)
            render()
            return
        }
        perform({ readApps(call("apps")) }) { apps ->
            if (active()) {
                val launchable = apps.filter { it.installed && it.allowed && it.appIds.isNotEmpty() && it.pkg != packageName }
                showLaunchSheet(launchable)
            }
        }
    }

    private fun showLaunchSheet(apps: List<AppAccess>) {
        dismissSheet()
        val sheet = createBottomSheet(getString(R.string.bscreen_launch_title), getString(R.string.bscreen_launch_hint))
        val searchBox = createSearchBox(getString(R.string.bscreen_search_apps))
        val listHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sheet.body.addView(searchBox, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = style.dp(10) })
        sheet.body.addView(listHost, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        fun renderLaunchList(query: String) {
            listHost.removeAllViews()
            val q = query.trim().lowercase(Locale.ROOT)
            val filtered = apps.filter {
                q.isEmpty() || it.label.lowercase(Locale.ROOT).contains(q) || it.pkg.lowercase(Locale.ROOT).contains(q)
            }
            if (filtered.isEmpty()) {
                listHost.addView(style.text(getString(R.string.bscreen_no_matching_apps), 14f, style.muted, style.medium).apply {
                    gravity = Gravity.CENTER
                    setPadding(style.dp(16), style.dp(24), style.dp(16), style.dp(24))
                    background = style.card(16)
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                return
            }
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = style.card(16)
                clipToOutline = true
            }
            filtered.forEachIndexed { idx, app ->
                if (idx > 0) {
                    card.addView(View(this).apply { setBackgroundColor(style.border) },
                        LinearLayout.LayoutParams(MATCH_PARENT, style.dp(1)).apply { marginStart = style.dp(64) })
                }
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = style.ripple(Color.TRANSPARENT, 0)
                    setPaddingRelative(style.dp(12), style.dp(10), style.dp(14), style.dp(10))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        val appId = app.appIds.firstOrNull() ?: return@setOnClickListener
                        dismissSheet()
                        perform({ call("launch", JSONObject().put("appId", appId)) }) {
                            feedback = Feedback(FeedbackArea.Page, getString(R.string.bscreen_launch_started, app.label), isError = false)
                        }
                    }
                    addView(appIconBadge(app.pkg, app.label, 38, 11),
                        LinearLayout.LayoutParams(style.dp(38), style.dp(38)).apply { marginEnd = style.dp(12) })
                    val col = LinearLayout(this@BScreenActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(style.text(app.label, 14.5f, style.ink, style.medium).apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        })
                        addView(style.text(app.pkg, 12f, style.muted).apply {
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(1) })
                    }
                    addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = style.dp(8) })
                    val launchChip = style.text(getString(R.string.bscreen_launch_action), 12f, style.surface, style.medium).apply {
                        background = style.shape(style.ink, 12)
                        setPaddingRelative(style.dp(10), style.dp(5), style.dp(10), style.dp(5))
                    }
                    addView(launchChip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                }
                card.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
            listHost.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = renderLaunchList(s?.toString().orEmpty())
        })
        renderLaunchList("")
        showBottomSheet(sheet.overlay, sheet.column)
    }

    // --- Shared UI Building Blocks ---
    private data class SheetParts(val overlay: FrameLayout, val column: LinearLayout, val body: LinearLayout)

    private fun createBottomSheet(title: String, subtitle: String?): SheetParts {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = style.topSheetShape(style.wall, 24)
            clipToOutline = true
            setPaddingRelative(style.dp(16), style.dp(10), style.dp(16), style.dp(18))
            isClickable = true
        }
        column.addView(View(this).apply { background = style.shape(style.borderStrong, 2) },
            LinearLayout.LayoutParams(style.dp(36), style.dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = style.dp(10)
            })
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val col = LinearLayout(this@BScreenActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(style.text(title, 20f, style.ink, style.heading).apply { isAccessibilityHeading = true })
                if (!subtitle.isNullOrBlank()) {
                    addView(style.text(subtitle, 12.5f, style.muted),
                        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(2) })
                }
            }
            addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = style.dp(8) })
            addView(style.iconButton(R.drawable.ic_taku_close, getString(R.string.workspace_done)) { dismissSheet() },
                LinearLayout.LayoutParams(style.dp(40), style.dp(40)))
        }
        column.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = style.dp(12) })

        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scrollBox = ScrollView(this).apply {
            addView(body, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        column.addView(scrollBox, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        val overlay = object : FrameLayout(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                val maxH = (View.MeasureSpec.getSize(heightMeasureSpec) * 0.86f).toInt()
                if (column.measuredHeight > maxH && maxH > 0) {
                    column.measure(
                        View.MeasureSpec.makeMeasureSpec(column.measuredWidth, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST),
                    )
                }
            }
        }.apply {
            setBackgroundColor(0x66000000)
            setOnClickListener { dismissSheet() }
            isFocusableInTouchMode = true
            addView(column, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        }
        return SheetParts(overlay, column, body)
    }

    private fun showBottomSheet(overlay: FrameLayout, column: LinearLayout) {
        activeSheet = overlay
        rootFrame.addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        overlay.alpha = 0f
        column.translationY = style.dp(48).toFloat()
        overlay.animate().alpha(1f).setDuration(160L).start()
        column.animate().translationY(0f).setDuration(200L).setInterpolator(DecelerateInterpolator()).start()
        overlay.requestFocus()
    }

    private fun dismissSheet(): Boolean {
        val current = activeSheet ?: return false
        rootFrame.removeView(current)
        activeSheet = null
        return true
    }

    private fun createSearchBox(hintText: String) = EditText(this).apply {
        hint = hintText
        textSize = 14.5f
        typeface = style.body
        setTextColor(style.ink)
        setHintTextColor(style.muted)
        setSingleLine(true)
        background = style.card(14)
        setPaddingRelative(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
        val searchIcon = getDrawable(R.drawable.ic_taku_search)?.mutate()?.apply {
            setBounds(0, 0, style.dp(16), style.dp(16))
            setTint(style.muted)
        }
        setCompoundDrawablesRelative(searchIcon, null, null, null)
        compoundDrawablePadding = style.dp(8)
    }

    private fun metricTile(value: String, label: String, onClick: (() -> Unit)? = null) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = if (onClick != null) style.ripple(style.wall, 12) else style.shape(style.wall, 12)
        setPaddingRelative(style.dp(12), style.dp(10), style.dp(10), style.dp(10))
        if (onClick != null) {
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        addView(style.text(value, 18f, style.ink, style.heading))
        addView(style.text(label, 11.5f, style.muted).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(2) })
    }

    private fun telemetryCard(label: String, value: String) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = style.card(16)
        setPaddingRelative(style.dp(14), style.dp(12), style.dp(14), style.dp(12))
        addView(style.sectionLabel(label))
        addView(style.text(value, 14f, style.ink, style.medium).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(4) })
    }

    private fun microChip(label: String) = style.text(label, 11.5f, style.muted, style.medium).apply {
        background = style.shape(style.wall, 8)
        setPaddingRelative(style.dp(8), style.dp(3), style.dp(8), style.dp(3))
    }

    private fun statusBadge(screen: ManagedWorkspace): LinearLayout {
        val (bg, fg, dot) = when {
            screen.cleanupFailed -> Triple(style.errorSoft, style.error, style.error)
            screen.inputOwner == R.string.workspace_input_you -> Triple(style.successSoft, style.success, style.success)
            screen.inputOwner == R.string.workspace_input_paused -> Triple(style.wall, style.muted, style.muted)
            else -> Triple(style.orangeSoft, style.orange, style.orange)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = style.shape(bg, 12)
            setPaddingRelative(style.dp(8), style.dp(4), style.dp(9), style.dp(4))
            addView(View(this@BScreenActivity).apply { background = style.shape(dot, 3) },
                LinearLayout.LayoutParams(style.dp(6), style.dp(6)).apply { marginEnd = style.dp(5) })
            addView(style.text(screen.status, 11.5f, fg, style.medium).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
        }
    }

    private fun createToggleRow(
        title: String,
        subtitle: String,
        checked: Boolean,
        enabled: Boolean,
        onToggle: (Boolean) -> Unit,
    ): LinearLayout {
        val toggle = createTakuSwitch(checked, enabled)
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(0, style.dp(12), 0, style.dp(12))
            isEnabled = enabled
            isClickable = enabled
            isFocusable = enabled
            alpha = if (enabled) 1f else 0.5f
            setOnClickListener {
                if (enabled) onToggle(!checked)
            }
            val labels = LinearLayout(this@BScreenActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(style.text(title, 15f, style.ink, style.medium))
                addView(style.text(subtitle, 12.5f, style.muted),
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(3) })
            }
            addView(labels, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = style.dp(14) })
            addView(toggle, LinearLayout.LayoutParams(style.dp(46), style.dp(26)))
        }
    }

    private fun createTakuSwitch(checked: Boolean, enabled: Boolean): FrameLayout {
        val thumb = View(this).apply {
            background = style.shape(style.surface, 11)
        }
        return FrameLayout(this).apply {
            setPadding(style.dp(3), style.dp(3), style.dp(3), style.dp(3))
            addView(thumb, FrameLayout.LayoutParams(style.dp(20), style.dp(20), if (checked) Gravity.END else Gravity.START))
            updateTakuSwitch(this, checked, enabled)
        }
    }

    private fun updateTakuSwitch(container: FrameLayout, checked: Boolean, enabled: Boolean) {
        container.background = style.shape(if (checked) style.orange else style.switchOffTrack, 13)
        val thumb = container.getChildAt(0)
        val lp = thumb.layoutParams as FrameLayout.LayoutParams
        lp.gravity = if (checked) Gravity.END else Gravity.START
        thumb.layoutParams = lp
        container.alpha = if (enabled) 1f else 0.45f
    }

    private fun stepperButton(iconRes: Int, desc: String, enabled: Boolean, onClick: () -> Unit) = ImageButton(this).apply {
        setImageResource(iconRes)
        imageTintList = ColorStateList.valueOf(style.ink)
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(style.dp(9), style.dp(9), style.dp(9), style.dp(9))
        background = style.ripple(style.surface, 10, style.border)
        contentDescription = desc
        tooltipText = desc
        isEnabled = enabled
        alpha = if (enabled) 1f else 0.35f
        setOnClickListener { onClick() }
    }

    private fun addSectionHeader(title: String, trailing: String? = null) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(style.dp(4), 0, style.dp(4), 0)
            addView(style.sectionLabel(title), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            if (!trailing.isNullOrBlank()) {
                addView(style.text(trailing, 12f, style.muted, style.medium))
            }
        }
        content.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = style.dp(20)
            bottomMargin = style.dp(8)
        })
    }

    private fun hairlineDivider() = View(this).apply {
        setBackgroundColor(style.border)
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, style.dp(1))
    }

    private fun appIconBadge(pkg: String, label: String, sizeDp: Int, radiusDp: Int): FrameLayout {
        val icon = if (pkg.isNotEmpty()) {
            appIconCache.getOrPut(pkg) {
                runCatching { packageManager.getApplicationIcon(pkg) }.getOrNull()
            }
        } else null
        return FrameLayout(this).apply {
            clipToOutline = true
            if (icon != null) {
                background = style.shape(style.surface, radiusDp)
                foreground = style.shape(Color.TRANSPARENT, radiusDp, style.border)
                val iv = ImageView(this@BScreenActivity).apply {
                    setImageDrawable(icon)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                addView(iv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            } else {
                background = style.shape(style.pastelFor(label), radiusDp)
                val letter = label.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "•"
                addView(style.text(letter, if (sizeDp >= 44) 17f else 14f, style.ink, style.heading).apply {
                    gravity = Gravity.CENTER
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
        }
    }

    private fun ownerError(failure: Throwable): String? = when (failure.message) {
        "USER_UNAVAILABLE", "USER_LOCKED" -> getString(R.string.bscreen_user_unavailable)
        else -> null
    }

    private fun errorText(failure: Throwable): String = ownerError(failure) ?: when (failure.message) {
        "THREAD_UNAVAILABLE" -> getString(R.string.bscreen_thread_unavailable)
        "AGENT_FRONTEND_UNAVAILABLE" -> getString(R.string.bscreen_frontend_unavailable)
        else -> if (failure is IOException) workspace.error(failure.message) else getString(R.string.workspace_unavailable_copy)
    }

    private fun limitError(failure: Throwable): String = ownerError(failure) ?: getString(
        if (failure.message == "INVALID_WORKSPACE_LIMIT") R.string.workspace_limit_invalid else R.string.workspace_limit_failed,
    )

    private fun readCatalog(result: JSONObject): Catalog {
        val limits = result.getJSONObject("limits").getJSONObject("maxActiveScreens")
        return Catalog(
            policy = readPolicy(result.getJSONObject("policy")),
            limitRange = limits.getInt("min")..limits.getInt("max"),
            screens = result.getJSONArray("screens").read(::readScreen),
            revocations = result.getJSONArray("revocations").read { receipts, index ->
                val receipt = receipts.getJSONObject(index)
                Revocation(
                    workspace.taskLabel(receipt),
                    receipt.getJSONArray("packageNames").read(JSONArray::getString),
                    when (receipt.getString("status")) {
                        "pending" -> R.string.bscreen_access_pending
                        "released" -> R.string.bscreen_access_released
                        "retained" -> R.string.bscreen_access_retained
                        "superseded" -> R.string.bscreen_access_superseded
                        else -> R.string.workspace_cleanup_failed
                    },
                    receipt.optString("error", ""),
                )
            },
        )
    }

    private fun readScreen(screens: JSONArray, index: Int): ManagedWorkspace {
        val screen = screens.getJSONObject(index)
        val status = screen.getString("status")
        val owner = screen.getString("controlOwner")
        val stopping = screen.optBoolean("stopping")
        val pkg = screen.optString("packageName")
        val displayId = screen.optInt("displayId", -1)
        return ManagedWorkspace(
            Lease(screen.getString("threadId"), screen.getString("screenKey"), screen.getString("generation")),
            pkg,
            screen.optString("appLabel").ifBlank { pkg.ifBlank { getString(R.string.workspace_task_fallback) } },
            workspace.taskLabel(screen),
            if (stopping && status !in unavailable) getString(R.string.workspace_status_stopping) else workspace.status(screen),
            when {
                status == "cleanup_failed" || owner == "paused" -> R.string.workspace_input_paused
                owner == "user" -> R.string.workspace_input_you
                else -> R.string.workspace_input_agent
            },
            screen.getBoolean("admitted") && displayId > 0 && !stopping && status !in unavailable,
            status == "cleanup_failed",
            screen.optBoolean("agentAllowed", true),
            screen.optString("lastError", ""),
            screen.optString("allocationId", ""),
            displayId,
        )
    }

    private fun readApps(result: JSONObject): List<AppAccess> = result.getJSONArray("apps").read { apps, index ->
        val app = apps.getJSONObject(index)
        val appIdsArr = app.optJSONArray("appIds") ?: JSONArray()
        AppAccess(
            app.getString("packageName"),
            app.getString("label"),
            app.getBoolean("installed"),
            app.getBoolean("allowed"),
            appIdsArr.read(JSONArray::getString),
        )
    }

    private fun readPolicy(policy: JSONObject) = Policy(
        policy.getBoolean("allowBackground"),
        policy.getInt("maxActiveScreens"),
        policy.getJSONArray("blockedPackages").read(JSONArray::getString).toSet(),
        policy.getBoolean("jevCloseEnabled"),
    )

    private fun <T> attempt(operation: () -> T): Result<T> = try {
        Result.success(operation())
    } catch (failure: Exception) {
        Result.failure(failure)
    }

    private inline fun <T> JSONArray.read(item: (JSONArray, Int) -> T): List<T> = List(length()) { item(this, it) }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
    private enum class FeedbackArea { Page, Limit }
    private data class Feedback(val area: FeedbackArea, val message: String, val isError: Boolean)
    private data class Catalog(val policy: Policy, val limitRange: IntRange, val screens: List<ManagedWorkspace>, val revocations: List<Revocation>)
    private data class Policy(val allowBackground: Boolean, val maxActiveScreens: Int,
        val blockedPackages: Set<String>, val jevCloseEnabled: Boolean)
    private data class AppAccess(val pkg: String, val label: String, val installed: Boolean, val allowed: Boolean, val appIds: List<String>)
    private data class Revocation(val task: String, val packages: List<String>, val status: Int, val error: String)
    private data class ManagedWorkspace(
        val lease: Lease, val pkg: String, val app: String, val task: String, val status: String, val inputOwner: Int,
        val canPreview: Boolean, val cleanupFailed: Boolean, val agentAllowed: Boolean, val lastError: String,
        val allocationId: String, val displayId: Int,
    )

    private data class Lease(val threadId: String, val screenKey: String, val generation: String) {
        fun json(): JSONObject = JSONObject().put("threadId", threadId).put("screenKey", screenKey).put("generation", generation)
        fun save() = Bundle().apply {
            putString("threadId", threadId)
            putString("screenKey", screenKey)
            putString("generation", generation)
        }

        companion object {
            fun restore(bundle: Bundle): Lease? {
                val threadId = bundle.getString("threadId") ?: return null
                val screenKey = bundle.getString("screenKey") ?: return null
                val generation = bundle.getString("generation") ?: return null
                return Lease(threadId, screenKey, generation)
            }
        }
    }

    private sealed interface PolicyChange {
        data class Background(val allowed: Boolean) : PolicyChange
        data class JevClose(val enabled: Boolean) : PolicyChange
        data class Limit(val value: Int) : PolicyChange
        data class BlockedApps(val packages: Set<String>) : PolicyChange

        fun json(): JSONObject = when (this) {
            is Background -> JSONObject().put("allowBackground", allowed)
            is JevClose -> JSONObject().put("jevCloseEnabled", enabled)
            is Limit -> JSONObject().put("maxActiveScreens", value)
            is BlockedApps -> JSONObject().put("blockedPackages", JSONArray(packages))
        }
    }

    private class BScreenStyle(private val activity: Activity) {
        val ink = activity.getColor(R.color.taku_text_primary)
        val muted = activity.getColor(R.color.taku_text_secondary)
        val wall = activity.getColor(R.color.taku_surface_page)
        val surface = activity.getColor(R.color.taku_surface_card)
        val controlSoft = activity.getColor(R.color.taku_content_100)
        val switchOffTrack = 0xFFD2D2D8.toInt()
        val border = activity.getColor(R.color.taku_border)
        val borderStrong = activity.getColor(R.color.taku_content_300)
        val orange = activity.getColor(R.color.taku_status_attention)
        val orangeSoft = 0x1AFF5A1F
        val success = activity.getColor(R.color.taku_status_success_strong)
        val successSoft = 0x2236A246
        val error = activity.getColor(R.color.taku_status_error)
        val errorSoft = activity.getColor(R.color.taku_status_error_surface)
        val heading = activity.resources.getFont(R.font.space_grotesk_regular)
        val body = activity.resources.getFont(R.font.hanken_grotesk_regular)
        val medium = activity.resources.getFont(R.font.hanken_grotesk_medium)

        private val pastels = intArrayOf(
            activity.getColor(R.color.taku_sage),
            activity.getColor(R.color.taku_peach),
            activity.getColor(R.color.taku_sand),
            activity.getColor(R.color.taku_lavender),
            activity.getColor(R.color.taku_rose),
            activity.getColor(R.color.taku_mist),
        )

        fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).roundToInt()

        fun shape(color: Int, radius: Int, stroke: Int? = null, strokeWidthDp: Int = 1) = GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            if (stroke != null) setStroke(dp(strokeWidthDp), stroke)
        }

        fun topSheetShape(color: Int, radius: Int = 24) = GradientDrawable().apply {
            setColor(color)
            val r = dp(radius).toFloat()
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }

        fun card(radius: Int = 18) = shape(surface, radius, border)

        fun ripple(color: Int, radius: Int, stroke: Int? = null): RippleDrawable {
            val highlight = if (color == ink || color == orange) 0x33FFFFFF else border
            return RippleDrawable(ColorStateList.valueOf(highlight), shape(color, radius, stroke), shape(Color.WHITE, radius))
        }

        fun text(value: CharSequence, size: Float = 15f, color: Int = ink, face: Typeface = body) =
            TextView(activity).apply {
                text = value
                textSize = size
                typeface = face
                setTextColor(color)
            }

        fun sectionLabel(value: CharSequence) = text(value.toString().uppercase(Locale.getDefault()), 11.5f, muted, medium).apply {
            letterSpacing = 0.08f
        }

        fun pastelFor(key: String): Int = pastels[abs(key.lowercase(Locale.ROOT).hashCode()) % pastels.size]

        fun iconButton(iconRes: Int, label: CharSequence, onClick: () -> Unit) = ImageButton(activity).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(ink)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = ripple(Color.TRANSPARENT, 12)
            contentDescription = label
            tooltipText = label
            setOnClickListener { onClick() }
        }

        fun filterPill(label: CharSequence, active: Boolean, onClick: () -> Unit) = TextView(activity).apply {
            text = label
            textSize = 12.5f
            typeface = medium
            setTextColor(if (active) surface else ink)
            background = ripple(if (active) ink else surface, 16, if (active) null else border)
            setPaddingRelative(dp(12), dp(6), dp(12), dp(6))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

        fun iconPill(iconRes: Int, label: CharSequence, primary: Boolean, onClick: () -> Unit) = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = ripple(if (primary) ink else wall, 18, if (primary) null else border)
            setPaddingRelative(dp(12), dp(6), dp(14), dp(6))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            val iv = ImageView(activity).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(if (primary) surface else ink)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(iv, LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(6) })
            addView(text(label, 13f, if (primary) surface else ink, medium))
        }

        fun fullButton(
            iconRes: Int,
            label: CharSequence,
            primary: Boolean,
            accent: Boolean = false,
            destructive: Boolean = false,
            enabled: Boolean = true,
            onClick: () -> Unit,
        ) = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val bg = when {
                primary && accent -> orange
                primary -> ink
                destructive -> errorSoft
                else -> wall
            }
            val fg = when {
                primary -> surface
                destructive -> error
                else -> ink
            }
            val stroke = when {
                primary -> null
                destructive -> null
                else -> border
            }
            background = ripple(bg, 14, stroke)
            setPaddingRelative(dp(14), dp(10), dp(14), dp(10))
            isEnabled = enabled
            isClickable = enabled
            isFocusable = enabled
            alpha = if (enabled) 1f else 0.42f
            setOnClickListener { onClick() }
            val iv = ImageView(activity).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(fg)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(iv, LinearLayout.LayoutParams(dp(17), dp(17)).apply { marginEnd = dp(8) })
            addView(text(label, 14.5f, fg, medium).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
        }
    }

    private companion object {
        val unavailable = setOf("stale", "disconnected", "unavailable", "rebind_required", "cleanup_failed", "stopping")
    }
}

package org.agentos.assistant

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Process
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedDispatcher
import java.io.IOException
import java.util.Locale
import org.agentos.design.TakuBottomSheet
import org.agentos.design.TakuButton
import org.agentos.design.TakuButtonHierarchy
import org.agentos.design.TakuButtonPaint
import org.agentos.design.TakuButtonSize
import org.agentos.design.TakuColors
import org.agentos.design.TakuDialog
import org.agentos.design.TakuDivider
import org.agentos.design.TakuIcon
import org.agentos.design.TakuIconButton
import org.agentos.design.TakuIcons
import org.agentos.design.TakuListGroup
import org.agentos.design.TakuListRow
import org.agentos.design.TakuListRowType
import org.agentos.design.TakuOpacity
import org.agentos.design.TakuRadius
import org.agentos.design.TakuSearchField
import org.agentos.design.TakuShapes
import org.agentos.design.TakuSize
import org.agentos.design.TakuSpace
import org.agentos.design.TakuStatusIndicator
import org.agentos.design.TakuStatusTone
import org.agentos.design.TakuText
import org.agentos.design.TakuTextStyle
import org.agentos.design.TakuTheme
import org.agentos.design.TakuViews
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
    private var activeSheet: Dialog? = null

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
        // Light or dark with the system, like the design system's colors (TakuTheme.colors).
        val dark = TakuTheme.isDark(this)
        setTheme(if (dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar)
        super.onCreate(savedInstanceState)
        workspace = WorkspaceUi(this)
        style = BScreenStyle(this)
        selected = savedInstanceState?.getBundle("lease")?.let { Lease.restore(it) }
        listOffset = savedInstanceState?.getInt("listOffset") ?: 0

        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            if (dark) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR

        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(style.colors.backgroundsPrimary)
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
        }
        topBarHost = FrameLayout(this)
        mainColumn.addView(topBarHost, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        mainColumn.addView(TakuDivider(this), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val side = style.dp(TakuSpace.STANDARD)
            setPaddingRelative(side, side, side, style.dp(TakuSpace.LARGE))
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

    // The app sheets are TakuBottomSheet dialogs, their own windows: close them with the activity.
    override fun onDestroy() {
        dismissSheet()
        super.onDestroy()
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
        }
    }

    private fun renderTopBar() {
        topBarHost.removeAllViews()
        val lease = selected
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val side = style.dp(TakuSpace.STANDARD)
            setPaddingRelative(if (lease == null) side else style.dp(TakuSpace.SMALL), style.dp(TakuSpace.REGULAR),
                side, style.dp(TakuSpace.REGULAR))
        }

        if (lease == null) {
            val emblem = FrameLayout(this).apply {
                background = style.shape(style.colors.fillsControlBackground, TakuRadius.MEDIUM_ELEMENTS)
                clipToOutline = true
                val iv = ImageView(this@BScreenActivity).apply {
                    setImageResource(R.mipmap.ic_bscreen)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                addView(iv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
            bar.addView(emblem, LinearLayout.LayoutParams(style.dp(TakuSize.ICON_BUTTON_DEFAULT), style.dp(TakuSize.ICON_BUTTON_DEFAULT))
                .apply { marginEnd = style.dp(TakuSpace.REGULAR) })

            val titles = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(style.text(getString(R.string.bscreen_title), TakuText.TITLE_20_COMPACT).apply {
                    isAccessibilityHeading = true
                })
                addView(style.text(getString(R.string.workspace_title), TakuText.CAPTION_12_COMPACT, style.colors.labelsSecondary),
                    LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.TIGHT) })
            }
            bar.addView(titles, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

            val refreshIcon = GlyphButton(this, R.drawable.ic_taku_refresh, getString(R.string.workspace_refresh)) {
                refresh()
            }
            refreshButton = refreshIcon
            syncRefreshButton()
            bar.addView(refreshIcon, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(TakuSpace.SMALL) })

            val launchPill = style.button(getString(R.string.bscreen_launch_action), TakuButtonHierarchy.PRIMARY,
                TakuButtonSize.COMPACT, TakuIcon.PLUS) {
                openLaunchSheet()
            }.apply {
                isEnabled = !changing && readError == null && catalog?.policy?.allowBackground == true
            }
            bar.addView(launchPill, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        } else {
            val backBtn = TakuIconButton(this).apply {
                icon = TakuIcon.ARROW_LEFT
                hierarchy = TakuButtonHierarchy.TERTIARY
                contentDescription = getString(R.string.workspace_back)
                tooltipText = contentDescription
                setOnClickListener { back() }
            }
            bar.addView(backBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            bar.addView(style.text(getString(R.string.workspace_detail_back), TakuText.LABEL_18_TALL).apply {
                isAccessibilityHeading = true
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                marginStart = style.dp(TakuSpace.SMALL)
                marginEnd = style.dp(TakuSpace.SMALL)
            })

            val refreshIcon = GlyphButton(this, R.drawable.ic_taku_refresh, getString(R.string.workspace_refresh)) {
                refresh()
            }
            refreshButton = refreshIcon
            syncRefreshButton()
            bar.addView(refreshIcon, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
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
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = style.dp(TakuSpace.REGULAR) })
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
        readError?.let { if (catalog != null) return it to style.colors.accentsRed }
        val activePending = pending
        if (activePending != null) {
            val msg = getString(if (activePending == FeedbackArea.Limit) R.string.workspace_limit_saving else R.string.workspace_action_pending)
            return msg to style.colors.accentsBrand
        }
        val fb = feedback ?: return null
        return fb.message to if (fb.isError) style.colors.accentsRed else style.colors.accentsGreen
    }

    // TakuToast's tone dot and message, kept inline and wrapping: TakuToast is a one-line popup that
    // hides itself, while these banners stay until the state changes.
    private fun createBanner(message: String, dotColor: Int, live: Boolean = true) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = style.card(TakuRadius.COMPACT_CARDS)
        setPaddingRelative(style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.REGULAR))
        if (live) accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        addView(View(this@BScreenActivity).apply { background = style.shape(dotColor, TakuRadius.FULL) },
            LinearLayout.LayoutParams(style.dp(TakuSize.STATUS_DOT), style.dp(TakuSize.STATUS_DOT)).apply { marginEnd = style.dp(TakuSpace.SMALL) })
        addView(style.text(message, TakuText.BODY_14), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    }

    private fun createMessageCard(message: String, isError: Boolean) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = style.card()
        val side = style.dp(TakuSpace.STANDARD)
        setPaddingRelative(side, side, side, side)
        // The library has no info or window glyph; these two stay app glyphs.
        addView(style.badge(if (isError) R.drawable.ic_taku_info else R.drawable.ic_taku_window,
            if (isError) style.colors.iconsDestructive else style.colors.iconsSecondary),
            LinearLayout.LayoutParams(style.dp(TakuSize.ICON_BUTTON_DEFAULT), style.dp(TakuSize.ICON_BUTTON_DEFAULT))
                .apply { marginEnd = style.dp(TakuSpace.REGULAR) })
        addView(style.text(message, TakuText.BODY_14, if (isError) style.colors.labelsDestructive else style.colors.labelsSecondary),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    }

    private fun renderDashboard(snapshot: Catalog) {
        val policy = snapshot.policy
        val activeScreens = snapshot.screens
        val taskCount = activeScreens.mapTo(HashSet()) { it.lease.threadId }.size
        val blockedCount = policy.blockedPackages.size
        val canEdit = !changing && readError == null

        // 1. Live status and capacity: no library equivalent, built from tokens.
        val heroCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = style.card()
            val side = style.dp(TakuSpace.STANDARD)
            setPaddingRelative(side, side, side, side)
        }

        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val (statusText, statusTone) = when {
            !policy.allowBackground -> getString(R.string.bscreen_status_off) to TakuStatusTone.IDLE
            activeScreens.isNotEmpty() -> getString(R.string.bscreen_status_active) to TakuStatusTone.ACTIVE
            else -> getString(R.string.bscreen_status_ready) to TakuStatusTone.IDLE
        }
        statusRow.addView(TakuStatusIndicator(this).apply {
            tone = statusTone
            setText(statusText)
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        statusRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        val capacityText = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            addView(style.text(activeScreens.size.toString(), TakuText.EMPHASIS_24))
            addView(style.text(" / ${policy.maxActiveScreens}", TakuText.LABEL_14, style.colors.labelsTertiary).apply {
                setPaddingRelative(style.dp(TakuSpace.EXTRA_TIGHT), 0, 0, style.dp(TakuSpace.EXTRA_TIGHT))
            })
        }
        statusRow.addView(capacityText, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        heroCard.addView(statusRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Segmented capacity bar
        val segments = policy.maxActiveScreens.coerceIn(1, 12)
        val gauge = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = segments.toFloat()
        }
        for (i in 0 until segments) {
            val filled = i < activeScreens.size
            val cell = View(this).apply {
                background = style.shape(if (filled) style.colors.accentsBrand else style.colors.fillsControlBackground, TakuRadius.FULL)
            }
            gauge.addView(cell, LinearLayout.LayoutParams(0, style.dp(TakuSpace.COMPACT), 1f).apply {
                if (i > 0) marginStart = style.dp(TakuSpace.TIGHT)
            })
        }
        heroCard.addView(gauge, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = style.dp(TakuSpace.STANDARD)
            bottomMargin = style.dp(TakuSpace.STANDARD)
        })

        // 3-column metrics strip
        val metrics = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 3f
        }
        val gap = style.dp(TakuSpace.SMALL)
        metrics.addView(metricTile(activeScreens.size.toString(), getString(R.string.bscreen_metric_screens)),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = gap / 2 })
        metrics.addView(metricTile(taskCount.toString(), getString(R.string.bscreen_metric_tasks)),
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = gap / 2; marginEnd = gap / 2 })
        metrics.addView(metricTile(blockedCount.toString(), getString(R.string.bscreen_metric_blocked)) {
            if (canEdit) chooseApps()
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = gap / 2 })
        heroCard.addView(metrics, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        content.addView(heroCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // 2. Active workspaces
        if (readError == null) {
            val countCaption = if (activeScreens.isEmpty()) null else
                resources.getQuantityString(R.plurals.workspace_spaces, activeScreens.size, activeScreens.size)
            addSectionHeader(getString(R.string.workspace_active), countCaption)

            if (activeScreens.isEmpty()) {
                val emptyCard = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    background = style.card()
                    setPaddingRelative(style.dp(TakuSpace.RELAXED), style.dp(TakuSpace.SECTION), style.dp(TakuSpace.RELAXED), style.dp(TakuSpace.RELAXED))
                    addView(style.badge(R.drawable.ic_taku_window, style.colors.iconsPrimary),
                        LinearLayout.LayoutParams(style.dp(TakuSize.ICON_BUTTON_COMFORTABLE), style.dp(TakuSize.ICON_BUTTON_COMFORTABLE)))
                    addView(style.text(getString(R.string.workspace_empty_title), TakuText.LABEL_16).apply {
                        gravity = Gravity.CENTER
                    }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.REGULAR) })
                    addView(style.text(getString(R.string.workspace_empty_copy), TakuText.BODY_14, style.colors.labelsSecondary).apply {
                        gravity = Gravity.CENTER
                    }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.TIGHT) })

                    val cta = style.button(getString(R.string.bscreen_launch_cta), TakuButtonHierarchy.PRIMARY,
                        TakuButtonSize.DEFAULT, TakuIcon.PLUS) {
                        openLaunchSheet()
                    }.apply {
                        isEnabled = canEdit && policy.allowBackground
                    }
                    addView(cta, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.STANDARD) })
                }
                content.addView(emptyCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            } else {
                activeScreens.forEachIndexed { idx, screen ->
                    content.addView(createWorkspaceCard(screen), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        if (idx > 0) topMargin = style.dp(TakuSpace.REGULAR)
                    })
                }
            }
        }

        // 3. Workspace settings
        val settings = addGroup(getString(R.string.workspace_settings))
        val bgCopy = getString(if (policy.allowBackground) R.string.workspace_allow_copy else R.string.workspace_background_off_copy)
        settings.addRow(createToggleRow(
            title = getString(R.string.workspace_allow),
            subtitle = bgCopy,
            checked = policy.allowBackground,
            enabled = canEdit,
        ) { next ->
            if (next != policy.allowBackground) configure(PolicyChange.Background(next))
        })

        settings.addRow(createToggleRow(
            title = getString(R.string.workspace_jev_close),
            subtitle = getString(R.string.workspace_jev_close_copy),
            checked = policy.jevCloseEnabled,
            enabled = canEdit,
        ) { next ->
            if (next != policy.jevCloseEnabled) configure(PolicyChange.JevClose(next))
        })

        // Limit stepper row: a settings row with a stepper, which the library's row types do not have.
        val range = snapshot.limitRange
        val currentLimit = policy.maxActiveScreens
        val limitRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(0, style.dp(TakuSpace.STANDARD), 0, style.dp(TakuSpace.STANDARD))
            val top = LinearLayout(this@BScreenActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val labelCol = LinearLayout(this@BScreenActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(style.text(getString(R.string.workspace_limit), TakuText.BODY_16_24))
                    addView(style.text(getString(R.string.workspace_limit_range, range.first, range.last), TakuText.CAPTION_12_COMPACT,
                        style.colors.labelsSecondary),
                        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.TIGHT) })
                }
                addView(labelCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = style.dp(TakuSpace.REGULAR) })

                val stepper = LinearLayout(this@BScreenActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    val dec = stepperButton(TakuIcon.MINUS, getString(R.string.workspace_limit_decrease),
                        enabled = canEditLimit && currentLimit - 1 in range) {
                        configure(PolicyChange.Limit(currentLimit - 1))
                    }
                    val countTv = style.text(currentLimit.toString(), TakuText.LABEL_16).apply {
                        gravity = Gravity.CENTER
                        minWidth = style.dp(TakuSize.ICON_BUTTON_DEFAULT)
                        contentDescription = getString(R.string.workspace_limit_current, currentLimit)
                    }
                    addView(dec, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                    addView(countTv, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                    addView(stepperButton(TakuIcon.PLUS, getString(R.string.workspace_limit_increase),
                        enabled = canEditLimit && currentLimit + 1 in range) {
                        configure(PolicyChange.Limit(currentLimit + 1))
                    }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                }
                addView(stepper, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            }
            addView(top, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(style.text(getString(R.string.workspace_limit_copy), TakuText.CAPTION_12_COMPACT, style.colors.labelsSecondary),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.SMALL) })
        }
        settings.addRow(limitRow)

        // 4. App permissions
        val permissions = addGroup(getString(R.string.workspace_permissions))
        permissions.addRow(TakuListRow(this).apply {
            type = TakuListRowType.NAV
            setLabel(getString(R.string.workspace_allowed_apps))
            setNote(getString(R.string.workspace_apps_note))
            setValue(if (blockedCount == 0) getString(R.string.bscreen_all_allowed)
                else getString(R.string.bscreen_blocked_summary, blockedCount))
            isEnabled = canEdit
            setOnClickListener { chooseApps() }
        })

        if (snapshot.revocations.isNotEmpty()) {
            val revBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPaddingRelative(0, style.dp(TakuSpace.STANDARD), 0, style.dp(TakuSpace.STANDARD))
                addView(style.text(getString(R.string.bscreen_access_changes), TakuText.LABEL_12, style.colors.labelsSecondary))
                snapshot.revocations.forEachIndexed { idx, receipt ->
                    if (idx > 0) {
                        addView(TakuDivider(this@BScreenActivity), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                            topMargin = style.dp(TakuSpace.REGULAR)
                        })
                    }
                    val row = LinearLayout(this@BScreenActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        val head = LinearLayout(this@BScreenActivity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            addView(style.text(receipt.task, TakuText.LABEL_14),
                                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = style.dp(TakuSpace.SMALL) })
                            addView(style.tag(getString(receipt.status)), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                        }
                        addView(head, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                        if (receipt.packages.isNotEmpty()) {
                            addView(style.text(receipt.packages.joinToString(", "), TakuText.CAPTION_12_COMPACT, style.colors.labelsSecondary),
                                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.TIGHT) })
                        }
                        if (receipt.error.isNotEmpty()) {
                            addView(style.text(receipt.error, TakuText.CAPTION_12_COMPACT, style.colors.labelsDestructive),
                                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.TIGHT) })
                        }
                    }
                    addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.REGULAR) })
                }
            }
            permissions.addRow(revBox)
        }
    }

    private fun createWorkspaceCard(screen: ManagedWorkspace): LinearLayout {
        val card = PressableLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = style.card()
            val side = style.dp(TakuSpace.STANDARD)
            setPaddingRelative(side, side, side, side)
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

        // Top row: app icon, title and task, status
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(appIconBadge(screen.pkg, screen.app, TakuSize.ICON_BUTTON_COMFORTABLE),
            LinearLayout.LayoutParams(style.dp(TakuSize.ICON_BUTTON_COMFORTABLE), style.dp(TakuSize.ICON_BUTTON_COMFORTABLE))
                .apply { marginEnd = style.dp(TakuSpace.REGULAR) })

        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(style.text(screen.app, TakuText.LABEL_16).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            if (screen.task != screen.app) {
                addView(style.text(screen.task, TakuText.BODY_14, style.colors.labelsSecondary).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.EXTRA_TIGHT) })
            }
        }
        head.addView(info, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = style.dp(TakuSpace.SMALL) })
        head.addView(statusBadge(screen), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        card.addView(head, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Metadata tags
        val meta = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (screen.displayId > 0) {
            meta.addView(style.tag(getString(R.string.bscreen_display_badge, screen.displayId)),
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(TakuSpace.COMPACT) })
        }
        meta.addView(style.tag("${getString(R.string.workspace_detail_input)}: ${getString(screen.inputOwner)}"),
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        card.addView(meta, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.REGULAR) })

        // Quick actions
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (screen.canPreview) {
            val viewBtn = style.button(getString(R.string.workspace_view_live), TakuButtonHierarchy.PRIMARY,
                TakuButtonSize.COMPACT, TakuIcon.EYE_ON) {
                screenAction("preview", screen)
            }.apply {
                isEnabled = !changing
            }
            actions.addView(viewBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(TakuSpace.SMALL) })
        }
        if (screen.canPreview && screen.inputOwner != R.string.workspace_input_paused) {
            val pauseBtn = style.button(getString(R.string.workspace_pause), TakuButtonHierarchy.SECONDARY,
                TakuButtonSize.COMPACT, TakuIcon.PAUSE) {
                screenAction("pause", screen)
            }.apply {
                isEnabled = !changing
            }
            actions.addView(pauseBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = style.dp(TakuSpace.SMALL) })
        }
        actions.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val detailsHint = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(style.text(getString(R.string.bscreen_details_label), TakuText.LABEL_14, style.colors.labelsSecondary))
            addView(style.glyph(TakuIcon.CHEVRON_RIGHT, style.colors.iconsSecondary, TakuSize.LIST_ROW_NAV_ICON),
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = style.dp(TakuSpace.EXTRA_TIGHT) })
        }
        actions.addView(detailsHint, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        card.addView(actions, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.REGULAR) })

        return card
    }

    private fun renderDetails(screen: ManagedWorkspace) {
        // 1. App card
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = style.card()
            val side = style.dp(TakuSpace.STANDARD)
            setPaddingRelative(side, side, side, side)
            addView(appIconBadge(screen.pkg, screen.app, TakuSize.LIST_ROW_MIN_HEIGHT),
                LinearLayout.LayoutParams(style.dp(TakuSize.LIST_ROW_MIN_HEIGHT), style.dp(TakuSize.LIST_ROW_MIN_HEIGHT))
                    .apply { marginEnd = style.dp(TakuSpace.STANDARD) })
            val col = LinearLayout(this@BScreenActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(style.text(screen.app, TakuText.TITLE_20_COMPACT))
                if (screen.task != screen.app) {
                    addView(style.text(screen.task, TakuText.BODY_14, style.colors.labelsSecondary),
                        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.TIGHT) })
                }
                addView(statusBadge(screen), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.SMALL) })
            }
            addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        content.addView(hero, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // 2. 2×2 telemetry grid
        val half = style.dp(TakuSpace.SMALL) / 2
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 2f
            addView(telemetryCard(getString(R.string.workspace_detail_state), screen.status),
                LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginEnd = half })
            addView(telemetryCard(getString(R.string.workspace_detail_input), getString(screen.inputOwner)),
                LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginStart = half })
        }
        val displayLabel = if (screen.displayId > 0) getString(R.string.bscreen_display_badge, screen.displayId)
            else getString(R.string.bscreen_display_pending)
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 2f
            addView(telemetryCard("BScreen", displayLabel),
                LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginEnd = half })
            addView(telemetryCard(getString(R.string.workspace_detail_account), getString(R.string.workspace_detail_account_copy)),
                LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginStart = half })
        }
        content.addView(row1, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.SMALL) })
        content.addView(row2, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.SMALL) })

        // 3. Alerts (if any)
        val notices = buildList {
            if (screen.cleanupFailed) add(getString(R.string.workspace_cleanup_retry) to true)
            if (!screen.agentAllowed) add(getString(R.string.workspace_agent_blocked_copy) to false)
            if (screen.lastError.isNotEmpty()) add(screen.lastError to true)
        }
        notices.forEach { (msg, severe) ->
            content.addView(createBanner(msg, if (severe) style.colors.accentsRed else style.colors.accentsYellow, live = false),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.SMALL) })
        }

        // 4. Controls
        addSectionHeader(getString(R.string.workspace_actions))
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = style.card()
            val side = style.dp(TakuSpace.STANDARD)
            setPaddingRelative(side, side, side, side)
        }

        val liveBtn = style.button(getString(R.string.workspace_view_live), TakuButtonHierarchy.PRIMARY,
            TakuButtonSize.COMFORTABLE, TakuIcon.EYE_ON) {
            screenAction("preview", screen)
        }.apply { isEnabled = screen.canPreview && !changing }
        controls.addView(liveBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        controls.addView(style.text(getString(R.string.workspace_detail_hint), TakuText.CAPTION_12_COMPACT, style.colors.labelsSecondary),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.SMALL) })

        val secondaryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 2f
            val pauseEnabled = screen.canPreview && screen.inputOwner != R.string.workspace_input_paused && !changing
            addView(style.button(getString(R.string.workspace_pause), TakuButtonHierarchy.SECONDARY,
                TakuButtonSize.DEFAULT, TakuIcon.PAUSE) { screenAction("pause", screen) }.apply { isEnabled = pauseEnabled },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = half })
            // TakuIcon has no chat glyph (the app's ic_taku_chat); the open-elsewhere arrow stands in.
            addView(style.button(getString(R.string.workspace_open_task), TakuButtonHierarchy.SECONDARY,
                TakuButtonSize.DEFAULT, TakuIcon.ARROW_TOP_RIGHT) { screenAction("open", screen) }.apply { isEnabled = !changing },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = half })
        }
        controls.addView(secondaryRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.REGULAR) })

        val closeBtn = style.button(getString(R.string.workspace_close), TakuButtonHierarchy.DESTRUCTIVE,
            TakuButtonSize.DEFAULT, TakuIcon.TRASH) {
            confirmClose(screen)
        }.apply { isEnabled = !screen.cleanupFailed && !changing }
        controls.addView(closeBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.SMALL) })

        content.addView(controls, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun screenAction(action: String, screen: ManagedWorkspace) {
        perform({ call(action, screen.lease.json()) })
    }

    private fun confirmClose(screen: ManagedWorkspace) {
        val lease = screen.lease
        val request = lease.json().put("returnToThread", true)
        if (screen.allocationId.isNotEmpty()) request.put("allocationId", screen.allocationId)
        val dialog = TakuDialog(this)
        dialog.setContent(
            getString(R.string.workspace_close_title),
            getString(R.string.workspace_close_copy),
            getString(R.string.workspace_cancel),
            getString(R.string.workspace_close),
            {
                dialog.dismiss()
                perform({ call("release", request).has("returnError") }) { returnFailed ->
                    if (selected == lease) selected = null
                    feedback = Feedback(
                        FeedbackArea.Page,
                        getString(if (returnFailed) R.string.bscreen_return_failed else R.string.bscreen_closed),
                        isError = returnFailed,
                    )
                }
            },
            destructive = true,
        )
        dialog.show()
    }

    // --- Searchable app access sheet ---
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

        val sheet = createSheetBody(getString(R.string.workspace_apps_note))
        val searchBox = createSearchBox(getString(R.string.bscreen_search_apps))
        sheet.header.addView(searchBox, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.REGULAR) })
        sheet.header.addView(filterStrip, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.REGULAR) })
        sheet.list.addView(listHost, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        sheet.footer.addView(saveBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.REGULAR) })

        fun effectiveAllowed(app: AppAccess): Boolean = changes[app.pkg] ?: app.allowed

        fun renderSaveBar() {
            saveBar.removeAllViews()
            if (changes.isEmpty()) {
                saveBar.visibility = View.GONE
                return
            }
            saveBar.visibility = View.VISIBLE
            val saveBtn = style.button(getString(R.string.bscreen_save_changes, changes.size), TakuButtonHierarchy.ATTENTION,
                TakuButtonSize.DEFAULT, TakuIcon.CHECK) {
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
            saveBar.addView(saveBtn, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        lateinit var renderList: () -> Unit

        // A filter strip of compact buttons (selected: Primary, others: Secondary); the library has
        // no segmented control or filter chip.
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
                filterStrip.addView(style.button(label, if (selectedTab) TakuButtonHierarchy.PRIMARY else TakuButtonHierarchy.SECONDARY,
                    TakuButtonSize.COMPACT) {
                    filterMode = mode
                    renderFilters()
                    renderList()
                }.apply { isSelected = selectedTab }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    if (idx > 0) marginStart = style.dp(TakuSpace.COMPACT)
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
                listHost.addView(emptyListMessage(getString(if (apps.isEmpty()) R.string.workspace_apps_empty else R.string.bscreen_no_matching_apps)),
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            } else {
                val group = TakuListGroup(this)
                filtered.forEach { app ->
                    val sub = if (app.installed) app.pkg else "${app.pkg} · ${getString(R.string.bscreen_not_installed)}"
                    val row = appRow(app, TakuListRowType.TOGGLE, sub)
                    row.checked = effectiveAllowed(app)
                    // The row has already switched its toggle; record the change it now shows.
                    row.setOnClickListener {
                        val next = row.checked
                        if (next == app.allowed) changes.remove(app.pkg) else changes[app.pkg] = next
                        renderFilters()
                        renderSaveBar()
                    }
                    group.addRow(row)
                }
                listHost.addView(group, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
        }

        searchBox.editText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                queryText = s?.toString().orEmpty()
                renderList()
            }
        })

        renderFilters()
        renderList()
        showSheet(getString(R.string.workspace_allowed_apps), sheet)
    }

    // --- Launch an app directly on a BScreen ---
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
        val sheet = createSheetBody(getString(R.string.bscreen_launch_hint))
        val searchBox = createSearchBox(getString(R.string.bscreen_search_apps))
        val listHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sheet.header.addView(searchBox, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.REGULAR) })
        sheet.list.addView(listHost, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        fun renderLaunchList(query: String) {
            listHost.removeAllViews()
            val q = query.trim().lowercase(Locale.ROOT)
            val filtered = apps.filter {
                q.isEmpty() || it.label.lowercase(Locale.ROOT).contains(q) || it.pkg.lowercase(Locale.ROOT).contains(q)
            }
            if (filtered.isEmpty()) {
                listHost.addView(emptyListMessage(getString(R.string.bscreen_no_matching_apps)), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                return
            }
            val group = TakuListGroup(this)
            filtered.forEach { app ->
                group.addRow(appRow(app, TakuListRowType.NAV, app.pkg).apply {
                    setValue(getString(R.string.bscreen_launch_action))
                    setOnClickListener {
                        val appId = app.appIds.firstOrNull() ?: return@setOnClickListener
                        dismissSheet()
                        perform({ call("launch", JSONObject().put("appId", appId)) }) {
                            feedback = Feedback(FeedbackArea.Page, getString(R.string.bscreen_launch_started, app.label), isError = false)
                        }
                    }
                })
            }
            listHost.addView(group, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        searchBox.editText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = renderLaunchList(s?.toString().orEmpty())
        })
        renderLaunchList("")
        showSheet(getString(R.string.bscreen_launch_title), sheet)
    }

    // --- Shared UI building blocks ---
    private class SheetBody(val root: LinearLayout, val header: LinearLayout, val list: LinearLayout, val footer: LinearLayout)

    /** The content of a TakuBottomSheet: [subtitle], then fixed controls, a scrolling list and a footer. */
    private fun createSheetBody(subtitle: String?): SheetBody {
        val header = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (!subtitle.isNullOrBlank()) {
            header.addView(style.text(subtitle, TakuText.CAPTION_12_COMPACT, style.colors.labelsSecondary).apply {
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val footer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(SheetScroll(this@BScreenActivity).apply {
                addView(list, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.REGULAR) })
            addView(footer, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        return SheetBody(root, header, list, footer)
    }

    private fun showSheet(title: String, body: SheetBody) {
        val sheet = TakuBottomSheet(this).apply {
            setContent(title, body.root, getString(R.string.workspace_done))
            setCanceledOnTouchOutside(true)
            window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        sheet.setOnDismissListener { if (activeSheet === sheet) activeSheet = null }
        activeSheet = sheet
        sheet.show()
    }

    private fun dismissSheet(): Boolean {
        val current = activeSheet ?: return false
        activeSheet = null
        current.dismiss()
        return true
    }

    private fun createSearchBox(hintText: String) = TakuSearchField(this).apply {
        editText.hint = hintText
    }

    private fun emptyListMessage(message: String) = style.text(message, TakuText.BODY_14, style.colors.labelsSecondary).apply {
        gravity = Gravity.CENTER
        val side = style.dp(TakuSpace.STANDARD)
        val vertical = style.dp(TakuSpace.SECTION)
        setPadding(side, vertical, side, vertical)
        background = style.card()
    }

    // A settings row led by the app's icon: TakuListRow has no leading slot, so the icon is added in front of its texts.
    private fun appRow(app: AppAccess, rowType: TakuListRowType, note: String) = TakuListRow(this).apply {
        type = rowType
        setLabel(app.label)
        setNote(note)
        addView(appIconBadge(app.pkg, app.label, TakuSize.ICON_BUTTON_DEFAULT), 0,
            LinearLayout.LayoutParams(style.dp(TakuSize.ICON_BUTTON_DEFAULT), style.dp(TakuSize.ICON_BUTTON_DEFAULT))
                .apply { marginEnd = style.dp(TakuSpace.REGULAR) })
    }

    private fun metricTile(value: String, label: String, onClick: (() -> Unit)? = null) = PressableLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = style.shape(style.colors.fillsInsetContentBackground, TakuRadius.MEDIUM_ELEMENTS)
        setPaddingRelative(style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.INTERMEDIATE), style.dp(TakuSpace.INTERMEDIATE), style.dp(TakuSpace.INTERMEDIATE))
        if (onClick != null) {
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        addView(style.text(value, TakuText.TITLE_20_COMPACT))
        addView(style.text(label, TakuText.CAPTION_12_COMPACT, style.colors.labelsSecondary).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.TIGHT) })
    }

    private fun telemetryCard(label: String, value: String) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = style.card(TakuRadius.COMPACT_CARDS)
        setPaddingRelative(style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.REGULAR))
        addView(style.text(label, TakuText.CAPTION_12_COMPACT, style.colors.labelsSecondary))
        addView(style.text(value, TakuText.LABEL_14).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.TIGHT) })
    }

    private fun statusBadge(screen: ManagedWorkspace) = TakuStatusIndicator(this).apply {
        tone = when {
            screen.cleanupFailed -> TakuStatusTone.ERROR
            screen.inputOwner == R.string.workspace_input_paused -> TakuStatusTone.IDLE
            else -> TakuStatusTone.ACTIVE
        }
        setText(screen.status)
    }

    private fun createToggleRow(
        title: String,
        subtitle: String,
        checked: Boolean,
        enabled: Boolean,
        onToggle: (Boolean) -> Unit,
    ) = TakuListRow(this).apply {
        type = TakuListRowType.TOGGLE
        setLabel(title)
        setNote(subtitle)
        this.checked = checked
        isEnabled = enabled
        // The row switches its toggle before this runs; the change is the state it now shows.
        setOnClickListener { if (enabled) onToggle(!checked) }
    }

    private fun stepperButton(icon: TakuIcon, desc: String, enabled: Boolean, onClick: () -> Unit) = TakuIconButton(this).apply {
        this.icon = icon
        hierarchy = TakuButtonHierarchy.SECONDARY
        size = TakuButtonSize.COMPACT
        contentDescription = desc
        tooltipText = desc
        isEnabled = enabled
        setOnClickListener { onClick() }
    }

    private fun addSectionHeader(title: String, trailing: String? = null) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // TakuListGroup's title style, so these headers match the settings groups below.
            addView(style.text(title, TakuText.LABEL_16).apply { isAccessibilityHeading = true },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            if (!trailing.isNullOrBlank()) {
                addView(style.text(trailing, TakuText.CAPTION_12_COMPACT, style.colors.labelsTertiary))
            }
        }
        content.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = style.dp(TakuSpace.SECTION)
            bottomMargin = style.dp(TakuSpace.STANDARD)
        })
    }

    private fun addGroup(title: String): TakuListGroup {
        val group = TakuListGroup(this).apply { setTitle(title) }
        content.addView(group, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = style.dp(TakuSpace.SECTION) })
        return group
    }

    private fun appIconBadge(pkg: String, label: String, sizeDp: Float): FrameLayout {
        val icon = if (pkg.isNotEmpty()) {
            appIconCache.getOrPut(pkg) {
                runCatching { packageManager.getApplicationIcon(pkg) }.getOrNull()
            }
        } else null
        val radius = if (sizeDp > TakuSize.ICON_BUTTON_COMFORTABLE) TakuRadius.COMPACT_CARDS else TakuRadius.MEDIUM_ELEMENTS
        return FrameLayout(this).apply {
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            if (icon != null) {
                background = style.shape(style.colors.backgroundsPrimary, radius)
                foreground = TakuShapes.fill(context, 0, radius, style.colors.separatorsDefault, TakuSize.DIVIDER)
                val iv = ImageView(this@BScreenActivity).apply {
                    setImageDrawable(icon)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                addView(iv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            } else {
                background = style.shape(style.colors.fillsControlBackground, radius)
                val letter = label.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "•"
                addView(style.text(letter, if (sizeDp >= TakuSize.ICON_BUTTON_COMFORTABLE) TakuText.LABEL_18 else TakuText.LABEL_14).apply {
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

    /**
     * BScreen's presentation helpers over the design system: every color, text style, size and
     * radius comes from its tokens (TakuTheme.colors follows light and dark).
     */
    private class BScreenStyle(private val activity: Activity) {
        val colors: TakuColors = TakuTheme.colors(activity)

        fun dp(value: Float): Int = TakuTheme.dpInt(activity, value)

        fun shape(color: Int, radius: Float) = TakuShapes.fill(activity, color, radius)

        /** A content card, filled like TakuListGroup's card. */
        fun card(radius: Float = TakuRadius.CARDS_AND_MENUS) = shape(colors.fillsTagBackground, radius)

        fun text(value: CharSequence, textStyle: TakuTextStyle, color: Int = colors.labelsPrimary) =
            TextView(activity).apply {
                text = value
                TakuTheme.text(this, textStyle, color)
            }

        fun glyph(icon: TakuIcon, color: Int, sizeDp: Float) = ImageView(activity).apply {
            TakuIcons.apply(this, icon, color, sizeDp)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        /** A round badge holding an app glyph the library lacks (info, window). */
        fun badge(glyphRes: Int, color: Int) = FrameLayout(activity).apply {
            background = shape(colors.fillsControlBackground, TakuRadius.FULL)
            val iv = ImageView(activity).apply {
                setImageDrawable(activity.getDrawable(glyphRes)?.mutate()?.apply { setTint(color) })
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(iv, FrameLayout.LayoutParams(dp(TakuSize.ICON_BUTTON_ICON_COMFORTABLE), dp(TakuSize.ICON_BUTTON_ICON_COMFORTABLE), Gravity.CENTER))
        }

        /** A small caption pill for metadata and receipt states; the library has no tag or chip component. */
        fun tag(label: CharSequence) = text(label, TakuText.CAPTION_12_COMPACT, colors.labelsSecondary).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            background = shape(colors.fillsControlBackground, TakuRadius.FULL)
            setPaddingRelative(dp(TakuSpace.SMALL), dp(TakuSpace.TIGHT), dp(TakuSpace.SMALL), dp(TakuSpace.TIGHT))
        }

        fun button(
            label: CharSequence,
            hierarchy: TakuButtonHierarchy,
            size: TakuButtonSize,
            icon: TakuIcon? = null,
            onClick: () -> Unit,
        ) = TakuButton(activity).apply {
            text = label
            this.hierarchy = hierarchy
            this.size = size
            this.icon = icon
            ellipsize = TextUtils.TruncateAt.END
            setOnClickListener { onClick() }
        }
    }

    /** A tappable card with the design system's pressed (0.8) and disabled (0.4) opacity. */
    private class PressableLayout(context: Context) : LinearLayout(context) {
        override fun drawableStateChanged() {
            super.drawableStateChanged()
            TakuViews.stateAlpha(this)
        }
    }

    /**
     * TakuIconButton (Tertiary, 40dp) for a glyph TakuIcon does not have: refresh. TakuIconButton
     * only shows TakuIcon glyphs, so this paints the same fill and icon colors from TakuButtonPaint.
     */
    private class GlyphButton(context: Context, private val glyphRes: Int, label: CharSequence, onClick: () -> Unit) :
        ImageButton(context) {
        init {
            contentDescription = label
            tooltipText = label
            scaleType = ImageView.ScaleType.FIT_CENTER
            setOnClickListener { onClick() }
            refresh()
        }

        fun refresh() {
            val paint = TakuButtonPaint.of(TakuTheme.colors(this), TakuButtonHierarchy.TERTIARY, isEnabled, iconButton = true)
            background = TakuShapes.fill(context, paint.fill, TakuRadius.FULL)
            setImageDrawable(context.getDrawable(glyphRes)?.mutate()?.apply { setTint(paint.icon) })
            val inset = TakuTheme.dpInt(context, (TakuSize.ICON_BUTTON_DEFAULT - TakuSize.ICON_BUTTON_ICON_DEFAULT) / 2)
            setPadding(inset, inset, inset, inset)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val extent = MeasureSpec.makeMeasureSpec(TakuTheme.dpInt(context, TakuSize.ICON_BUTTON_DEFAULT), MeasureSpec.EXACTLY)
            super.onMeasure(extent, extent)
        }

        override fun setEnabled(enabled: Boolean) { super.setEnabled(enabled); refresh() }
        override fun drawableStateChanged() { super.drawableStateChanged(); alpha = if (isPressed) TakuOpacity.PRESSED else 1f }
        override fun onAttachedToWindow() { super.onAttachedToWindow(); refresh(); TakuViews.expandTouchTarget(this) }
    }

    /** A sheet's list scrolls within half the screen, so the sheet's buttons stay on screen. */
    private class SheetScroll(context: Context) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cap = resources.displayMetrics.heightPixels / 2
            val bound = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) cap
                else minOf(cap, MeasureSpec.getSize(heightMeasureSpec))
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(bound, MeasureSpec.AT_MOST))
        }
    }

    private companion object {
        val unavailable = setOf("stale", "disconnected", "unavailable", "rebind_required", "cleanup_failed", "stopping")
    }
}

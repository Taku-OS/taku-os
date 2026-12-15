package com.android.systemui.taku.lockscreen

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.View
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.keyguard.domain.interactor.KeyguardClockInteractor
import com.android.systemui.keyguard.domain.interactor.KeyguardInteractor
import com.android.systemui.keyguard.shared.model.KeyguardSection
import com.android.systemui.keyguard.shared.model.StatusBarState
import com.android.systemui.lifecycle.repeatWhenAttached
import com.android.systemui.plugins.FalsingManager
import com.android.systemui.plugins.keyguard.ui.clocks.ClockViewIds
import com.android.systemui.res.R
import com.android.systemui.statusbar.notification.stack.ui.view.SharedNotificationContainer
import com.android.systemui.statusbar.notification.stack.ui.viewmodel.SharedNotificationContainerViewModel
import com.android.systemui.taku.island.IslandLockScreenCard
import javax.inject.Inject
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Where the authenticated surface shows: the lock screen itself (no shade or QS pulled over it, not
 * dozing) after the user has authenticated. Shared by the cards and the Taku button.
 */
private fun authenticatedSurfaceShown(
    container: SharedNotificationContainerViewModel,
    keyguard: KeyguardInteractor,
): Flow<Boolean> =
    combine(container.isOnLockscreenWithoutShade, keyguard.isKeyguardDismissible, keyguard.isDozing) {
        onLockscreen, authenticated, dozing -> onLockscreen && authenticated && !dozing
    }.distinctUntilChanged()

/** Fades a surface in or out; a hidden surface is INVISIBLE so touches reach the lock screen below. */
internal fun View.fadeShown(shown: Boolean) {
    animate().cancel()
    if (shown) {
        if (visibility != View.VISIBLE) {
            alpha = 0f
            visibility = View.VISIBLE
        }
        animate().alpha(1f).setDuration(TakuLockscreenPolicy.FADE_MS).setListener(null).start()
    } else if (visibility == View.VISIBLE) {
        animate().alpha(0f).setDuration(TakuLockscreenPolicy.FADE_MS)
            .withEndAction { visibility = View.INVISIBLE }.start()
    }
}

private fun Context.dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()

/**
 * The lock screen's notifications (Figma 979:641), iPhone style. When the lock screen appears they are
 * collapsed: the tall clock, and the first item resting above the shortcuts. Dragging the notification
 * area up opens them into the full list under the compact clock ([TakuLockscreenExpansion]); dragging
 * down closes them. Swiping up from the gesture bar is the system unlock and never reaches the list.
 *
 * Authentication only decides the content: notification cards appear once the user has authenticated
 * (the keyguard-filtered pipeline is empty before), the Dynamic Island's card also while locked.
 *
 * While the lock screen shows without the shade, the stock notification stack is made INVISIBLE: the
 * cards present the same pipeline entries instead, and the stack would otherwise draw (and take
 * touches) over them. Pulling the shade down shows the stock stack again, unchanged. The section also
 * owns the clock size ([TakuLockscreenPolicy.clockSize], the same rule the panel's hook applies).
 *
 * The Dynamic Island's card is the list's first item ([TakuLockscreenIsland],
 * docs/dynamic-island-lock-screen-spec.md).
 */
@SysUISingleton
class TakuNotificationSection
@Inject
constructor(
    private val notifications: TakuLockscreenNotifications,
    private val keyguardInteractor: KeyguardInteractor,
    private val keyguardClockInteractor: KeyguardClockInteractor,
    private val sharedNotificationContainer: SharedNotificationContainer,
    private val containerViewModel: SharedNotificationContainerViewModel,
    private val falsingManager: FalsingManager,
    private val island: TakuLockscreenIsland,
    private val expansion: TakuLockscreenExpansion,
    private val ai: TakuLockscreenAi,
    private val shadeWindow: com.android.systemui.statusbar.NotificationShadeWindowController,
) : KeyguardSection() {
    private val viewId = View.generateViewId()
    private var binding: DisposableHandle? = null
    private var islandCard: IslandLockScreenCard? = null

    private fun list(): TakuNotificationListView? = root?.findViewById(viewId)

    /**
     * An AI shortcut was picked (menu chip or Agent): open the list, open the card where it can be
     * seen, and start the app's AI action on it. Main thread.
     */
    fun runAi(key: String, index: Int): TakuLockscreenNotifications.Result {
        val result = ai.run(key, index)
        if (!result.ok) return result
        expansion.expand()
        list()?.let { list ->
            list.setCardExpanded(key, true)
            list.reveal(key)
        }
        return result
    }

    /** The AI menu is open: the cards behind its veil are blurred (Figma 979:767). */
    fun setBehindMenu(open: Boolean) {
        val list = list() ?: return
        val radius = TakuAiMenuView.BEHIND_BLUR_DP * list.resources.displayMetrics.density
        list.setRenderEffect(if (open) android.graphics.RenderEffect.createBlurEffect(radius, radius,
            android.graphics.Shader.TileMode.CLAMP) else null)
    }

    /** For `cmd statusbar lockscreen state`: the pinned island card as drawn, or null. */
    fun islandCardJson(): JSONObject? = islandCard?.state()?.takeIf { it.optBoolean("visible") }

    private var root: ConstraintLayout? = null
    private var contentTopListener: android.view.ViewTreeObserver.OnGlobalLayoutListener? = null

    /** The open list's app groups, for `cmd statusbar lockscreen notifications`. Main thread. */
    fun groupsJson(): org.json.JSONArray =
        root?.findViewById<TakuNotificationListView>(viewId)?.groupsJson() ?: org.json.JSONArray()

    /** Opens or closes one card's expanded form, as a long press does. Main thread. */
    fun setCardExpanded(key: String, open: Boolean): Boolean =
        root?.findViewById<TakuNotificationListView>(viewId)?.setCardExpanded(key, open) ?: false

    fun isCardExpanded(key: String): Boolean =
        root?.findViewById<TakuNotificationListView>(viewId)?.isCardExpanded(key) ?: false

    /** Opens or closes an app group, as a tap on its stack does. Main thread. */
    fun setGroupExpanded(key: String, open: Boolean): Boolean =
        root?.findViewById<TakuNotificationListView>(viewId)?.setGroupExpanded(key, open) ?: false

    private fun smallClockFace(group: android.view.ViewGroup): TakuClockFaceView? {
        for (index in 0 until group.childCount) {
            when (val child = group.getChildAt(index)) {
                is TakuClockFaceView -> if (!child.isLarge) return child
                is android.view.ViewGroup -> smallClockFace(child)?.let { return it }
            }
        }
        return null
    }

    override fun addViews(constraintLayout: ConstraintLayout) {
        if (constraintLayout.findViewById<View>(viewId) != null) return
        val list = TakuNotificationListView(constraintLayout.context, expansion).apply {
            id = viewId
            visibility = View.INVISIBLE
        }
        constraintLayout.addView(list)
    }

    override fun bindData(constraintLayout: ConstraintLayout) {
        val list = constraintLayout.findViewById<TakuNotificationListView>(viewId) ?: return
        root = constraintLayout
        list.callbacks = object : TakuNotificationCardView.Callbacks {
            override fun onOpen(key: String) {
                if (falsingManager.isFalseTap(FalsingManager.LOW_PENALTY)) return
                notifications.open(key)
            }

            override fun onDismiss(key: String) {
                if (!notifications.dismiss(key).ok) list.restore(key)
            }

            override fun onAction(key: String, index: Int) {
                if (falsingManager.isFalseTap(FalsingManager.LOW_PENALTY)) return
                notifications.action(key, index)
            }

            override fun onToggleExpanded(key: String) = list.toggleCard(key)

            override fun onAiAction(key: String, index: Int) {
                if (falsingManager.isFalseTap(FalsingManager.LOW_PENALTY)) return
                runAi(key, index)
            }

            override fun onAiTone(key: String, tone: String, draft: String) {
                if (!falsingManager.isFalseTap(FalsingManager.LOW_PENALTY)) ai.rewrite(key, tone, draft)
            }

            override fun onAiSend(key: String, text: String) {
                if (falsingManager.isFalseTap(FalsingManager.LOW_PENALTY)) return
                shadeWindow.setKeyguardNeedsInput(false)
                ai.send(key, text)
            }

            override fun onAiCancel(key: String) {
                shadeWindow.setKeyguardNeedsInput(false)
                ai.cancel(key)
            }

            // Allow grants and runs, so a false tap does not count; Don't allow only ends the run.
            override fun onAiConsent(key: String, allow: Boolean) {
                if (allow && falsingManager.isFalseTap(FalsingManager.LOW_PENALTY)) return
                ai.consent(key, allow, fromUser = true)
            }

            // Typing a draft needs the keyboard, which the lock screen's window only takes on request.
            override fun onDraftFocus(focused: Boolean) = shadeWindow.setKeyguardNeedsInput(focused)

            override fun onAppIntent(key: String, intent: android.app.PendingIntent) {
                if (falsingManager.isFalseTap(FalsingManager.LOW_PENALTY)) return
                notifications.appIntent(key, intent)
            }
        }
        // Card controls are taps: the island checks them as taps.
        val pinned = IslandLockScreenCard(list.context, { method, key, extra -> island.run(method, key, extra) }, island::fold)
        islandCard = pinned
        list.header = pinned
        // Figma: 32 dp between the compact clock group and the first card.
        contentTopListener?.let(list.viewTreeObserver::removeOnGlobalLayoutListener)
        contentTopListener = android.view.ViewTreeObserver.OnGlobalLayoutListener {
            val clock = constraintLayout.findViewById<View>(ClockViewIds.LOCKSCREEN_CLOCK_VIEW_SMALL)
            if (clock != null && clock.bottom > 0) list.contentTop = clock.bottom + list.context.dp(CARDS_TOP_GAP_DP)
        }.also(list.viewTreeObserver::addOnGlobalLayoutListener)
        // Scrolling the open list carries the compact clock up and out, as on an iPhone.
        list.onScrolled = { offset -> smallClockFace(constraintLayout)?.scrollOffset = offset.toFloat() }
        binding?.dispose()
        // CREATED, not STARTED: the stock stack must become visible again even when the keyguard
        // root is hidden (unlocking), or the shade over apps would lose its notifications.
        binding = list.repeatWhenAttached {
            repeatOnLifecycle(Lifecycle.State.CREATED) {
                launch {
                    notifications.cards.collect { cards ->
                        list.submit(cards)
                        // A run ends with its card, or when the card's notification changes under it.
                        ai.retain(cards)
                    }
                }
                launch { ai.runs.collect { list.aiRuns = it } }
                launch {
                    island.state.collect { state ->
                        pinned.show(state.card)
                        // Whatever the island shows is not also a notification card.
                        notifications.represented = setOfNotNull(state.activity?.key, state.card?.key)
                        list.submit(notifications.cards.value)
                    }
                }
                launch { expansion.progress.collect(list::setProgress) }
                launch {
                    // The clock follows the drag, not authentication.
                    expansion.expanded.collect {
                        if (keyguardInteractor.isKeyguardShowing.value) {
                            keyguardClockInteractor.setClockSize(TakuLockscreenPolicy.clockSize())
                        }
                    }
                }
                launch {
                    // Every time the lock screen appears (wake, lock) it starts collapsed.
                    combine(keyguardInteractor.isKeyguardShowing, keyguardInteractor.isDozing) { showing, dozing ->
                        showing && !dozing
                    }.distinctUntilChanged().collect { awake ->
                        if (!awake) {
                            expansion.collapse(animate = false)
                            // Drafts and results do not outlive the lock screen.
                            ai.clear()
                            shadeWindow.setKeyguardNeedsInput(false)
                        }
                    }
                }
                launch {
                    // Whatever content the list has shows with the lock screen; authentication only
                    // decides that content.
                    combine(containerViewModel.isOnLockscreenWithoutShade, keyguardInteractor.isDozing) { onLockscreen, dozing ->
                        onLockscreen && !dozing
                    }.distinctUntilChanged().collect(list::fadeShown)
                }
                launch {
                    combine(containerViewModel.isOnLockscreenWithoutShade, keyguardInteractor.statusBarState) {
                        onLockscreen, state -> onLockscreen && state == StatusBarState.KEYGUARD
                    }.distinctUntilChanged().collect { cardsOwnLockscreen ->
                        sharedNotificationContainer.visibility = if (cardsOwnLockscreen) View.INVISIBLE else View.VISIBLE
                    }
                }
            }
        }
    }

    override fun applyConstraints(constraintSet: ConstraintSet) {
        val context = sharedNotificationContainer.context
        constraintSet.apply {
            constrainWidth(viewId, ConstraintSet.MATCH_CONSTRAINT)
            constrainHeight(viewId, ConstraintSet.MATCH_CONSTRAINT)
            connect(viewId, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            connect(viewId, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            // The whole screen: cards scroll up over the clock's place and under the status bar without
            // a clipped edge. The content starts under the compact clock (TakuNotificationListView.contentTop).
            connect(viewId, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
            connect(viewId, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)
            // Visibility follows authentication, not blueprint transitions.
            setVisibilityMode(viewId, ConstraintSet.VISIBILITY_MODE_IGNORE)
        }
    }

    override fun removeViews(constraintLayout: ConstraintLayout) {
        binding?.dispose()
        binding = null
        islandCard = null
        notifications.represented = emptySet()
        expansion.collapse(animate = false)
        sharedNotificationContainer.visibility = View.VISIBLE
        constraintLayout.findViewById<View>(viewId)?.let(constraintLayout::removeView)
    }

    private companion object {
        const val CARDS_TOP_GAP_DP = 32f
    }
}

/** The Taku button (Figma 979:739), centred in the shortcut row, for the authenticated lock screen. */
@SysUISingleton
class TakuAssistantSection
@Inject
constructor(
    private val notifications: TakuLockscreenNotifications,
    private val keyguardInteractor: KeyguardInteractor,
    private val containerViewModel: SharedNotificationContainerViewModel,
    private val falsingManager: FalsingManager,
    private val ai: TakuLockscreenAi,
    private val cards: TakuNotificationSection,
) : KeyguardSection() {
    private val viewId = View.generateViewId()
    private val menuId = View.generateViewId()
    private val consentId = View.generateViewId()
    private var binding: DisposableHandle? = null
    private var root: ConstraintLayout? = null

    /** The AI shortcuts menu is open (Figma 979:746). */
    val menuOpen: Boolean get() = root?.findViewById<View>(menuId)?.visibility == View.VISIBLE

    /**
     * The Taku button: with AI actions from the current notifications (apps allowed to invoke the
     * agent), the menu of them; without any, Taku as before. A second tap (the close button) closes it.
     */
    private fun toggleMenu() {
        if (menuOpen) return closeMenu()
        ai.loadMenu { items ->
            if (items.isEmpty()) notifications.openTaku() else openMenu(items)
        }
    }

    private fun openMenu(items: List<TakuLockscreenAi.MenuItem>) {
        val layout = root ?: return
        val button = layout.findViewById<TakuAssistantButton>(viewId) ?: return
        val menu = layout.findViewById<TakuAiMenuView>(menuId) ?: return
        menu.show(items, button.left + button.width / 2f + button.translationX,
            button.top + button.height / 2f + button.translationY, button.width / 2f)
        menu.visibility = View.VISIBLE
        button.closeMode = true
        cards.setBehindMenu(true)
    }

    fun closeMenu() {
        val layout = root ?: return
        layout.findViewById<TakuAiMenuView>(menuId)?.visibility = View.GONE
        layout.findViewById<TakuAssistantButton>(viewId)?.closeMode = false
        cards.setBehindMenu(false)
    }

    /**
     * The consent alert ([TakuAiConsentDialog]) for the first run waiting for the user's Allow or Don't
     * allow, centred over the lock screen; hidden when none waits. Main thread.
     */
    private fun showConsent(runs: Map<String, TakuAiRun>) {
        val dialog = root?.findViewById<TakuAiConsentDialog>(consentId) ?: return
        val run = runs.values.firstOrNull { it.state == TakuAiRun.State.CONSENT }
        val card = run?.let { pending -> notifications.cards.value.firstOrNull { it.key == pending.key } }
        if (run == null || card == null) return dialog.dismiss()
        closeMenu()
        dialog.show(run.key,
            TakuAiStrings.consentTitle(dialog.context, card.appLabel, run.needs),
            TakuAiStrings.consentBody(dialog.context, card.appLabel, run.needs),
        ) { allow ->
            if (!falsingManager.isFalseTap(FalsingManager.LOW_PENALTY)) ai.consent(run.key, allow, fromUser = true)
        }
    }

    /** For `cmd statusbar lockscreen ai`: the consent alert as shown. Main thread. */
    fun consentJson(): JSONObject {
        val dialog = root?.findViewById<TakuAiConsentDialog>(consentId)
        val key = dialog?.key?.takeIf { dialog.visibility == View.VISIBLE }
        return JSONObject().put("visible", key != null).put("key", key ?: JSONObject.NULL)
    }

    /** For `cmd statusbar lockscreen ai`: the menu's shortcuts now. Blocking (permission checks). */
    fun menuJson(): org.json.JSONArray = org.json.JSONArray().apply {
        ai.menuItems().forEach { item ->
            put(JSONObject().put("key", item.key).put("index", item.index).put("label", item.label.toString())
                .put("package", item.packageName))
        }
    }

    override fun addViews(constraintLayout: ConstraintLayout) {
        if (constraintLayout.findViewById<View>(viewId) != null) return
        // Under the button, over the cards and shortcuts.
        constraintLayout.addView(TakuAiMenuView(constraintLayout.context).apply {
            id = menuId
            visibility = View.GONE
        })
        // Over everything, the button included: the consent alert (brought to front when shown).
        constraintLayout.addView(TakuAiConsentDialog(constraintLayout.context).apply { id = consentId })
        constraintLayout.addView(TakuAssistantButton(constraintLayout.context).apply {
            id = viewId
            visibility = View.INVISIBLE
        })
    }

    override fun bindData(constraintLayout: ConstraintLayout) {
        val button = constraintLayout.findViewById<TakuAssistantButton>(viewId) ?: return
        root = constraintLayout
        button.setOnClickListener {
            if (!falsingManager.isFalseTap(FalsingManager.LOW_PENALTY)) toggleMenu()
        }
        constraintLayout.findViewById<TakuAiMenuView>(menuId)?.apply {
            onDismiss = ::closeMenu
            onPick = { item ->
                if (!falsingManager.isFalseTap(FalsingManager.LOW_PENALTY)) {
                    closeMenu()
                    cards.runAi(item.key, item.index)
                }
            }
        }
        binding?.dispose()
        binding = button.repeatWhenAttached {
            repeatOnLifecycle(Lifecycle.State.CREATED) {
                launch {
                    authenticatedSurfaceShown(containerViewModel, keyguardInteractor).collect { shown ->
                        button.fadeShown(shown)
                        if (!shown) closeMenu()
                    }
                }
                launch { ai.runs.collect(::showConsent) }
            }
        }
    }

    override fun applyConstraints(constraintSet: ConstraintSet) {
        constraintSet.apply {
            constrainWidth(menuId, ConstraintSet.MATCH_CONSTRAINT)
            constrainHeight(menuId, ConstraintSet.MATCH_CONSTRAINT)
            connect(menuId, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            connect(menuId, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            connect(menuId, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
            connect(menuId, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)
            setVisibilityMode(menuId, ConstraintSet.VISIBILITY_MODE_IGNORE)
            constrainWidth(consentId, ConstraintSet.MATCH_CONSTRAINT)
            constrainHeight(consentId, ConstraintSet.MATCH_CONSTRAINT)
            connect(consentId, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            connect(consentId, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            connect(consentId, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
            connect(consentId, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)
            setVisibilityMode(consentId, ConstraintSet.VISIBILITY_MODE_IGNORE)
            constrainWidth(viewId, ConstraintSet.WRAP_CONTENT)
            constrainHeight(viewId, ConstraintSet.WRAP_CONTENT)
            connect(viewId, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            connect(viewId, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            // Same baseline as the shortcuts, including their display-cutout inset.
            connect(viewId, ConstraintSet.BOTTOM, R.id.start_button, ConstraintSet.BOTTOM)
            setVisibilityMode(viewId, ConstraintSet.VISIBILITY_MODE_IGNORE)
        }
    }

    override fun removeViews(constraintLayout: ConstraintLayout) {
        binding?.dispose()
        binding = null
        constraintLayout.findViewById<View>(viewId)?.let(constraintLayout::removeView)
        constraintLayout.findViewById<View>(menuId)?.let(constraintLayout::removeView)
        constraintLayout.findViewById<View>(consentId)?.let(constraintLayout::removeView)
        root = null
    }
}

/** 56 dp `#1B1B1B` circle with Taku's eyes: two 6 × 16 dp white bars, 6 dp apart (Figma 979:740). */
class TakuAssistantButton(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val eyes = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

    init {
        val circle = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(FILL)
        }
        background = RippleDrawable(ColorStateList.valueOf(PRESSED), circle, null)
        isClickable = true
        isFocusable = true
        contentDescription = "Taku"
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = (SIZE_DP * density).toInt()
        setMeasuredDimension(size, size)
    }

    /** While the AI menu is open the button closes it: a white 24 dp close icon (Figma 979:773). */
    var closeMode = false
        set(value) {
            if (field == value) return
            field = value
            contentDescription = if (value) context.getString(android.R.string.cancel) else null
            invalidate()
        }
    private val iconPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    override fun onDraw(canvas: Canvas) {
        if (closeMode) {
            val size = 24f * density
            val left = (width - size) / 2f
            val top = (height - size) / 2f
            canvas.drawBitmap(TakuAiIconAssets.close, null, android.graphics.RectF(left, top, left + size, top + size), iconPaint)
            return
        }
        val bar = 6f * density
        val eyeHeight = 16f * density
        val gap = 6f * density
        // Figma centres the eyes 7 dp left of and 4 dp above the button's centre.
        val centerX = width / 2f - 7f * density
        val centerY = height / 2f - 4f * density
        val left = centerX - (bar * 2 + gap) / 2f
        val top = centerY - eyeHeight / 2f
        val radius = bar / 2f
        canvas.drawRoundRect(left, top, left + bar, top + eyeHeight, radius, radius, eyes)
        canvas.drawRoundRect(left + bar + gap, top, left + bar * 2 + gap, top + eyeHeight, radius, radius, eyes)
    }

    companion object {
        const val SIZE_DP = 56f
        private val FILL = Color.rgb(0x1B, 0x1B, 0x1B)
        private val PRESSED = Color.argb(0.24f, 1f, 1f, 1f)
    }
}

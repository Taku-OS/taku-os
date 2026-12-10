package com.android.systemui.taku.lockscreen

import android.content.Context
import android.view.View
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.keyguard.domain.interactor.KeyguardInteractor
import com.android.systemui.keyguard.shared.model.KeyguardSection
import com.android.systemui.lifecycle.repeatWhenAttached
import com.android.systemui.statusbar.notification.stack.ui.viewmodel.SharedNotificationContainerViewModel
import com.android.systemui.statusbar.policy.KeyguardStateController
import com.android.systemui.taku.island.IslandTakuAi
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * What the whole lock screen shows while an AI shortcut works (Figma 979:783), besides the card's own
 * glow box: an island activity, and the screen-edge glow ([TakuEdgeGlowSection]). Both follow
 * [TakuLockscreenAi.runs]: shown while any run is WORKING, gone once it is ready, failed or cancelled.
 *
 * The island activity is the Dynamic Island's own ([IslandTakuAi], key `taku:ai:working`, source
 * `taku-ai`): this class only reports the work. The island's store ranks it above every ordinary
 * activity, selects it, and draws it in the same capsule as any other activity, here on the lock
 * screen ([TakuLockStatusSection]: the padlock in the disc while there is one, the text in the pill)
 * and in `cmd statusbar island state` / `list`. Its text is "Drafting a reply…" while every working run
 * drafts a reply, else "Taku is working…" ([TakuAiStrings.working], English and Chinese in code: the
 * patch adds no SystemUI resources).
 *
 * Runs belong to the lock screen and are dropped when it goes away, so the activity is published only
 * while the keyguard shows. It is withdrawn in the keyguard's own callback, in the same main-thread
 * pass in which the status-bar island takes over, so it never appears there.
 */
@SysUISingleton
class TakuAiWorking
@Inject
constructor(
    private val context: Context,
    private val ai: TakuLockscreenAi,
    private val island: IslandTakuAi,
    private val keyguard: KeyguardStateController,
    @Application scope: CoroutineScope,
) {
    init {
        keyguard.addCallback(object : KeyguardStateController.Callback {
            override fun onKeyguardShowingChanged() = publish()
        })
        scope.launch { ai.runs.collect { publish() } }
    }

    /** Main thread. */
    private fun publish() {
        island.update(if (keyguard.isShowing) label(context, working(ai.runs.value)) else null)
    }

    /**
     * For `cmd statusbar lockscreen state` → `aiWorking`: the working runs, the island activity while it
     * is published, the capsule's text while the lock screen draws it ([capsule]), and the edge glow.
     */
    fun stateJson(capsule: String?, glow: TakuEdgeGlowSection): JSONObject = JSONObject()
        .put("keys", JSONArray(working(ai.runs.value).map { it.key }))
        .put("island", if (island.label != null) IslandTakuAi.KEY else JSONObject.NULL)
        .put("capsule", capsule ?: JSONObject.NULL)
        .put("edgeGlow", glow.shown)
        .put("edgeGlowLevel", glow.level.toDouble())

    companion object {
        /** The runs working now, in the order they started. */
        fun working(runs: Map<String, TakuAiRun>): List<TakuAiRun> = runs.values.filter { it.state == TakuAiRun.State.WORKING }

        /** The island activity's text, or null without a working run. */
        fun label(context: Context, working: List<TakuAiRun>): String? = when {
            working.isEmpty() -> null
            working.all { it.mode == TakuAgentAction.RESULT_REPLY } -> TakuAiStrings.working(context, TakuAgentAction.RESULT_REPLY)
            else -> TakuAiStrings.working(context, TakuAgentAction.RESULT_TASK)
        }
    }
}

/**
 * The screen-edge glow of Figma 979:783 while an AI shortcut works: Taku Home's agent working glow
 * ([TakuEdgeGlowView], ported), full screen in the keyguard root over the cards and stock views and
 * under the Taku button, its menu and the island strip. It takes no touches and is not announced.
 *
 * It fades in while any run is WORKING on the lock screen without the shade and not dozing, and out
 * with the same clock as Taku Home's. With animations off (animator duration scale 0) the light is
 * still, as in Taku Home. Faded out, the view is GONE, so it is no visible keyguard child while idle.
 */
@SysUISingleton
class TakuEdgeGlowSection
@Inject
constructor(
    private val ai: TakuLockscreenAi,
    private val keyguardInteractor: KeyguardInteractor,
    private val containerViewModel: SharedNotificationContainerViewModel,
) : KeyguardSection() {
    private val viewId = View.generateViewId()
    private var binding: DisposableHandle? = null
    private var glow: TakuEdgeGlowView? = null

    override fun addViews(constraintLayout: ConstraintLayout) {
        if (constraintLayout.findViewById<View>(viewId) != null) return
        constraintLayout.addView(TakuEdgeGlowView(constraintLayout.context, onHidden = { it.visibility = View.GONE }).apply {
            id = viewId
            visibility = View.GONE
        })
    }

    override fun bindData(constraintLayout: ConstraintLayout) {
        val view = constraintLayout.findViewById<TakuEdgeGlowView>(viewId) ?: return
        glow = view
        binding?.dispose()
        binding = view.repeatWhenAttached {
            repeatOnLifecycle(Lifecycle.State.CREATED) {
                combine(ai.runs, containerViewModel.isOnLockscreenWithoutShade, keyguardInteractor.isDozing) {
                    runs, onLockscreen, dozing -> onLockscreen && !dozing && TakuAiWorking.working(runs).isNotEmpty()
                }.distinctUntilChanged().collect { on ->
                    if (on) view.visibility = View.VISIBLE
                    view.setWorking(on)
                }
            }
        }
    }

    override fun applyConstraints(constraintSet: ConstraintSet) {
        constraintSet.apply {
            constrainWidth(viewId, ConstraintSet.MATCH_CONSTRAINT)
            constrainHeight(viewId, ConstraintSet.MATCH_CONSTRAINT)
            connect(viewId, ConstraintSet.TOP, ConstraintSet.PARENT_ID, ConstraintSet.TOP)
            connect(viewId, ConstraintSet.BOTTOM, ConstraintSet.PARENT_ID, ConstraintSet.BOTTOM)
            connect(viewId, ConstraintSet.START, ConstraintSet.PARENT_ID, ConstraintSet.START)
            connect(viewId, ConstraintSet.END, ConstraintSet.PARENT_ID, ConstraintSet.END)
            // Visibility follows the runs, not blueprint transitions.
            setVisibilityMode(viewId, ConstraintSet.VISIBILITY_MODE_IGNORE)
        }
    }

    override fun removeViews(constraintLayout: ConstraintLayout) {
        binding?.dispose()
        binding = null
        glow = null
        constraintLayout.findViewById<View>(viewId)?.let(constraintLayout::removeView)
    }

    /** Shown now: asked for and on screen (true from the first frame of the fade-in). Main thread. */
    val shown: Boolean get() = glow?.let { it.working && it.isShown } ?: false

    /** The fade's strength now, 0 to 1 (still above 0 while fading out). Main thread. */
    val level: Float get() = glow?.takeIf { it.isShown }?.level ?: 0f
}

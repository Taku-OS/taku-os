package com.android.systemui.taku.lockscreen

import android.content.Context
import android.os.Process
import android.view.View
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.keyguard.domain.interactor.KeyguardInteractor
import com.android.systemui.keyguard.shared.model.KeyguardSection
import com.android.systemui.lifecycle.repeatWhenAttached
import com.android.systemui.statusbar.notification.stack.ui.viewmodel.SharedNotificationContainerViewModel
import com.android.systemui.taku.island.IslandActivity
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import org.json.JSONArray
import org.json.JSONObject

/**
 * What the whole lock screen shows while an AI shortcut works (Figma 979:783), besides the card's own
 * glow box: the island capsule at the camera, with the thinking loader and "Drafting replies…"
 * ([TakuLockStatusSection]), and the screen-edge glow ([TakuEdgeGlowSection]). Both follow
 * [TakuLockscreenAi.runs]: shown while any run is WORKING, gone once it is ready, failed or cancelled.
 * Lock screen only: the status-bar island never shows them.
 */
object TakuAiWorking {
    /** The capsule's key in `cmd statusbar lockscreen state` → `island.capsule` (never an island activity). */
    const val KEY = "taku:lockscreen:ai-working"

    /** The runs working now, in the order they started. */
    fun working(runs: Map<String, TakuAiRun>): List<TakuAiRun> = runs.values.filter { it.state == TakuAiRun.State.WORKING }

    private fun zh(context: Context) = context.resources.configuration.locales[0]?.language == Locale.CHINESE.language

    /**
     * The capsule's text: "Drafting replies…" while every working run drafts a reply, else "Taku is
     * working…"; null without a working run. Kept here, in English and Chinese, because the patch adds
     * no SystemUI resources (as [TakuAiStrings]).
     */
    fun label(context: Context, working: List<TakuAiRun>): String? = when {
        working.isEmpty() -> null
        working.all { it.mode == TakuAgentAction.RESULT_REPLY } -> if (zh(context)) "正在起草回复…" else "Drafting replies…"
        else -> if (zh(context)) "Taku 正在处理…" else "Taku is working…"
    }

    /**
     * The capsule's content in the island's vocabulary: Taku's AI animation (the dot-matrix thinking
     * loader) as group A in the disc, [label] as group B's text in the pill. Display only
     * ([IslandActivity.SOURCE_LOCK_SCREEN]): no gestures, card or actions, and never in the store.
     */
    fun capsule(context: Context, label: String): IslandActivity = IslandActivity(KEY, context.packageName,
        Process.myUid(), 0,
        JSONObject().put("version", 2)
            .put("compact", JSONObject()
                .put("a", JSONObject().put("type", "animation").put("name", "ai-working"))
                .put("b", JSONObject().put("type", "text").put("text", label)))
            .put("expanded", JSONObject().put("template", "basic").put("title", label)),
        emptyMap(), emptyMap(), null, null, null, source = IslandActivity.SOURCE_LOCK_SCREEN)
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

    /** For `cmd statusbar lockscreen state` → `aiWorking`, with the capsule's text from [TakuLockStatusSection]. */
    fun stateJson(capsule: String?): JSONObject = JSONObject()
        .put("keys", JSONArray(TakuAiWorking.working(ai.runs.value).map { it.key }))
        .put("capsule", capsule ?: JSONObject.NULL)
        .put("edgeGlow", shown)
        .put("edgeGlowLevel", level.toDouble())
}

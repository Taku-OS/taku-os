/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island

import android.content.Context
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import org.json.JSONObject

/**
 * The island's expanded card as an ordinary view, for the lock screen's card column. It draws the
 * same native cards as [IslandCardWindow] ([IslandAssistantCard], [IslandProgressCard],
 * [IslandTemplateCard]) with the same fill and corners (a Live call instead looks like the lock
 * screen's notification cards, [IslandLiveCallCard]), but it is part of the page: no window, no
 * backdrop blur, never over the camera, and no remote surface from the publisher (an app's live
 * surface stays off the keyguard, so the native template always shows).
 *
 * [command] is the island operation a control asks for (`open`, `action`), as (method, key, extra);
 * the host decides how to run it on the lock screen. [fold] is the card's handle, swipe up or
 * Close button.
 */
class IslandLockScreenCard(context: Context, private val command: (String, String?, String?) -> Unit,
    private val fold: () -> Unit) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private var activity: IslandActivity? = null
    private var kind = ""
    private var assistant: IslandAssistantCard? = null
    private var liveCall: IslandLiveCallCard? = null
    private var progress: IslandProgressCard? = null
    private var template: IslandTemplateCard? = null
    /** The card's corners: the island's, or the lock screen notification card's for a Live call. */
    private var corner = IslandStyle.CORNER_DP * density
    private val fill = GradientDrawable().apply { cornerRadius = corner }

    init {
        background = fill
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, corner)
            }
        }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        visibility = View.GONE
    }

    /** Key of a payload the card could not draw; it stays folded rather than crashing the keyguard. */
    private var failedKey: String? = null

    /**
     * The activity whose card to draw, or null for none. A different kind of card rebuilds the
     * content. A payload the card cannot draw folds it (the capsule shows the activity instead), as
     * the status bar closes its card on `render_failed`.
     */
    fun show(next: IslandActivity?) {
        try { bind(next) } catch (failure: Exception) { fail(next, failure) }
    }

    private fun fail(next: IslandActivity?, failure: Exception) {
        android.util.Log.w(TAG, "island card cannot draw ${next?.key}", failure)
        failedKey = next?.key
        activity = null
        kind = ""
        removeAllViews()
        assistant = null
        liveCall = null
        progress = null
        template = null
        visibility = View.GONE
        post { fold() }
    }

    private fun bind(next: IslandActivity?) {
        if (next === activity) return
        activity = next
        if (next == null) {
            visibility = View.GONE
            return
        }
        val wanted = (if (next.nativeAssistant) "assistant" else if (next.nativeLiveCall) "call" else if (next.nativeProgressCard) "progress" else "template") + "|" + next.key
        if (wanted != kind) {
            kind = wanted
            removeAllViews()
            assistant = null
            liveCall = null
            progress = null
            template = null
            val collapse: (String) -> Unit = { fold() }
            val content: View = when {
                next.nativeAssistant -> IslandAssistantCard(context, command, collapse).also { assistant = it }
                next.nativeLiveCall -> IslandLiveCallCard(context, command, collapse, lockScreen = true).also { liveCall = it }
                next.nativeProgressCard -> IslandProgressCard(context, command, collapse).also { progress = it }
                else -> IslandTemplateCard(context, command, collapse).also { template = it }
            }
            addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        // A Live call sits among the lock screen's notifications and is drawn as one of them (Figma
        // 979:835): white at 64 % with 24 dp corners, instead of the island's black card.
        corner = (if (next.nativeLiveCall) IslandLiveCallCard.LOCK_CORNER_DP else IslandStyle.CORNER_DP) * density
        fill.cornerRadius = corner
        invalidateOutline()
        fill.setColor(if (next.nativeLiveCall) IslandLiveCallCard.LOCK_FILL else IslandStyle.cardFill(next))
        assistant?.update(next)
        liveCall?.update(next)
        progress?.update(next)
        template?.update(next)
        failedKey = null
        visibility = View.VISIBLE
        requestLayout()
    }

    /** As tall as the native card asks for at this width, at most a third of the screen, like the window. */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val current = activity
        val wanted = try {
            when {
                current == null -> 0
                assistant != null -> assistant!!.desiredHeight(current, width)
                liveCall != null -> liveCall!!.desiredHeight()
                progress != null -> progress!!.desiredHeight(current, width)
                else -> template!!.heightFor(width)
            }
        } catch (failure: Exception) {
            fail(current, failure)
            0
        }
        val height = minOf(wanted, resources.displayMetrics.heightPixels / 3)
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
    }

    fun state(): JSONObject = JSONObject().put("key", activity?.key ?: JSONObject.NULL)
        .put("renderFailed", failedKey ?: JSONObject.NULL)
        .put("visible", visibility == View.VISIBLE && isShown)
        .put("layout", kind.substringBefore('|')).put("renderer", "systemui-native")
        .put("width", width).put("height", height)
        .put("assistant", assistant?.state() ?: JSONObject.NULL)
        .put("call", liveCall?.state() ?: JSONObject.NULL)
        .put("template", template?.state() ?: JSONObject.NULL)
        .put("progress", progress?.state() ?: JSONObject.NULL)

    private companion object {
        const val TAG = "IslandLockScreenCard"
    }
}

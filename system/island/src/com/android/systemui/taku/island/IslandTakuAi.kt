/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island

import android.content.Context
import android.os.Process
import android.os.SystemClock
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.settings.UserTracker
import javax.inject.Inject
import org.json.JSONObject

/**
 * Taku AI working on something the user asked for, as one island activity ([KEY], source
 * [IslandActivity.SOURCE_TAKU_AI], tier [IslandStore.TIER_TAKU_AI]). SystemUI's own producer: no
 * notification, no app, no JSON from outside. The lock screen's AI shortcuts report their work here
 * (system/lockscreen `TakuAiWorking`); the island's store, order, selection and presentation do the rest,
 * as for any activity.
 *
 * One activity for all work in progress rather than one per run: the capsule says what Taku is doing
 * as a whole ("Drafting a reply…" / "Taku is working…"), and several runs would otherwise fill the
 * island with identical capsules. Its glyph is Taku's AI animation (the dot-matrix thinking loader)
 * and its pill the producer's text. It has a capsule only ([IslandActivity.capsuleOnly]): no card, no
 * app, no actions. It carries no notification content, so the lock screen shows it in full while
 * locked ([IslandLockScreenPolicy]).
 *
 * Main thread, like every engine mutation.
 */
@SysUISingleton
class IslandTakuAi @Inject constructor(
    private val context: Context,
    private val engine: IslandEngine,
    private val users: UserTracker,
) {
    /** The text shown now, or null while nothing works. */
    var label: String? = null
        private set

    /**
     * [text] while Taku AI works (the capsule's pill), null once nothing works. A new stretch of work
     * is a new activity: a swipe that hid the previous one does not hide it, and its lifetime starts
     * again. A changed text updates the activity in place without re-ranking it.
     */
    fun update(text: String?) {
        if (text == label) return
        val starting = label == null
        label = text
        if (text == null || starting) engine.removeSystem(KEY)
        if (text != null) engine.putSystem(activity(text), SystemClock.elapsedRealtime())
    }

    private fun activity(text: String) = IslandActivity(KEY, context.packageName, Process.myUid(), users.userId,
        JSONObject().put("version", 2)
            .put("compact", JSONObject()
                .put("a", JSONObject().put("type", "animation").put("name", "ai-working"))
                .put("b", JSONObject().put("type", "text").put("text", text)))
            // The title is what the capsule announces; there is no card to draw.
            .put("expanded", JSONObject().put("template", "basic").put("title", text)),
        emptyMap(), emptyMap(), null, null, null,
        source = IslandActivity.SOURCE_TAKU_AI, tier = IslandStore.TIER_TAKU_AI)

    companion object {
        /** The activity's key in `cmd statusbar island list` / `state`. */
        const val KEY = "taku:ai:working"
    }
}

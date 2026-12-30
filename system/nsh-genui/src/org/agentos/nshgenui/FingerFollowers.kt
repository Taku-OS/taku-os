package org.agentos.nshgenui

import android.view.View

/**
 * The views of a card that go with the finger by a script, as the track of a slider does. The runtime reports a touch to
 * the script, and only its answer claims the touch: a quick finger has set off by then. Which views it reports for is
 * known as the finger comes down.
 */
internal object FingerFollowers {
    /** The bit of `Box.events` the runtime's `TouchTracker` goes by. Neither is public, so `test-host.sh` looks for both in the pinned release. */
    const val TOUCH_EVENT = 39
    private val events by lazy {
        runCatching { Class.forName(ContentHeight.LAYOUT).getDeclaredField("events").apply { isAccessible = true } }.getOrNull()
    }

    fun has(view: View): Boolean = view.javaClass.name == ContentHeight.LAYOUT &&
        runCatching { events?.getLong(view) }.getOrNull()?.let { it ushr TOUCH_EVENT and 1L == 1L } == true
}

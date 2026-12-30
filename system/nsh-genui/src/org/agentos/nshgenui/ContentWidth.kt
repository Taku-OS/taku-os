package org.agentos.nshgenui

import android.view.View
import android.view.ViewGroup

/**
 * How wide a project is in a surface that leaves it more room than it takes: a capsule holds on to its words and
 * its frame closes around it, while its surface stays as wide as the row, where longer words find room again.
 */
internal object ContentWidth {
    /** One view as it is laid out, [left] and [right] within its parent. */
    class Frame(val left: Int, val right: Int, val children: List<Frame> = emptyList())

    fun frame(view: View): Frame {
        val children = if (view.javaClass.name == ContentHeight.LAYOUT && view is ViewGroup) (0 until view.childCount).map(view::getChildAt).filter { it.visibility != View.GONE && it.width > 0 } else emptyList()
        return Frame(view.left, view.right, children.map(::frame))
    }

    /** The right edge of the content of [screens] in a surface [hostWidth] pixels wide; 0 while there is none. */
    fun of(screens: List<Frame>, hostWidth: Int, density: Float): Int {
        if (hostWidth <= 0) return 0
        val maxPadding = (ContentHeight.MAX_PADDING_DP * density).toInt()
        return screens.maxOfOrNull { reach(it, 0, hostWidth, maxPadding) } ?: 0
    }

    /**
     * A box that goes on to the edge of the surface may only be stretched, so what is in it says how far it is filled.
     * One whose content keeps away from both its edges has padding, not always the same before and after, and is full
     * when no more than that is left.
     */
    private fun reach(frame: Frame, parentLeft: Int, hostWidth: Int, maxPadding: Int): Int {
        val right = parentLeft + frame.right
        if (right < hostWidth || frame.children.isEmpty()) return right.coerceAtMost(hostWidth)
        val left = parentLeft + frame.left
        val content = frame.children.maxOf { reach(it, left, hostWidth, maxPadding) }
        val padding = if (frame.children.any { left + it.right >= hostWidth }) 0 else frame.children.minOf { it.left }.coerceIn(0, maxPadding)
        return if (padding > 0 && hostWidth - content <= maxPadding) hostWidth else (content + padding).coerceAtMost(hostWidth)
    }
}

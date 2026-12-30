package org.agentos.nshgenui

import android.view.View
import android.view.ViewGroup
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * The height a project would take if its surface were as high as it likes. The runtime lays it out in the
 * height the surface has now, and nothing in it gives way: what does not fit reaches out of its parent.
 */
internal object ContentHeight {
    /** One view as it is laid out, [top] and [bottom] within its parent. */
    class Frame(
        val top: Int, val bottom: Int, val children: List<Frame> = emptyList(), val decoration: Boolean = false,
        /** It cuts off what reaches out of it, as `overflow-hidden` does. */
        val clips: Boolean = false,
        val text: Boolean = false,
    ) {
        val height get() = bottom - top
    }

    /**
     * The runtime's view that lays out what is in it. Every other one is as high as its own frame: a scroll
     * view moves the rest of its content, and text, inputs and drawings have no layout of the project inside.
     * The class is not public, so `test-host.sh` looks for it in the pinned release.
     */
    const val LAYOUT = "com.longbridge.nsh.Box"
    /** Its view for text, likewise. */
    const val TEXT = "com.longbridge.nsh.TextBox"

    fun frame(view: View): Frame {
        val layout = view.javaClass.name == LAYOUT
        val children = if (layout && view is ViewGroup) (0 until view.childCount).map(view::getChildAt).filter { it.visibility != View.GONE && it.height > 0 } else emptyList()
        return Frame(view.top, view.bottom, children.map(::frame), decoration = layout && children.isEmpty(), clips = view.clipToOutline, text = view.javaClass.name == TEXT)
    }

    /** What [screens], the runtime's own roots, need in a surface of [hostHeight] pixels; 0 while there is nothing to measure. */
    fun of(screens: List<Frame>, hostHeight: Int, density: Float): Int = if (hostHeight <= 0) 0 else Measurement(hostHeight, density).of(screens)

    /**
     * Whether a box is as high as it is because the surface ends there is told from the outside in: it stands on the
     * end of a box that itself does. Such a box is called held here.
     */
    private class Measurement(private val hostHeight: Int, density: Float) {
        private val maxPadding = (MAX_PADDING_DP * density).toInt()
        /** Keeps what has a height of its own from the end of the surface once that fits it, where it would be taken for held. */
        private val apart = ceil(APART_DP * density).toInt()

        fun of(screens: List<Frame>): Int = screens.maxOfOrNull { screen ->
            if (screen.children.isEmpty() || !same(screen.bottom, hostHeight)) screen.top + depth(screen, held = false) + apart
            else screen.children.maxOf { root -> screen.top + root.top + need(root, held = same(screen.top + root.bottom, hostHeight)) }
        } ?: 0

        private fun need(root: Frame, held: Boolean): Int {
            if (!held) return depth(root, held = false) + apart
            // It is as high as the surface whatever is in it, so its content says what it needs.
            val content = root.children.maxOfOrNull { bottom(it, root, held = true) } ?: 0
            if (content <= 0) return root.height
            val needed = root.children.maxOf { child ->
                val below = when {
                    grows(child, root) -> below(child, root)
                    cutsAtTheEnd(child) -> padding(root) + apart
                    else -> padding(root)
                }
                bottom(child, root, held = true) + below
            }
            // Content that fits may stand on the bottom edge and would move down with it, on and on.
            return if (content <= root.height && root.children.none { grows(it, root) }) min(needed, root.height) else needed
        }

        /**
         * From the top of [frame] to the bottom of the lowest thing to be seen in it. Its own height always counts: whether
         * it is stretched or has padding below its content cannot be told, and guessing would go back and forth. What it
         * cuts off is not seen, unless it is [held] and cuts off only what the surface has no room for yet.
         */
        private fun depth(frame: Frame, held: Boolean): Int {
            if (frame.clips && (!held || isOneLine(frame))) return frame.height
            val content = frame.children.maxOfOrNull { bottom(it, frame, held) + if (held && grows(it, frame)) below(it, frame) else 0 } ?: 0
            return max(frame.height, content)
        }

        /** An empty box is only a shape. It may bleed out of the card, even from its bottom edge, and adds no content there. */
        private fun bottom(child: Frame, parent: Frame, held: Boolean): Int =
            if (child.decoration) min(child.bottom, parent.height) else child.top + depth(child, held && standsOnTheEnd(child, parent))

        /** In a held [parent], [child] is held too, and gets higher with the surface until nothing in it is cut off. */
        private fun grows(child: Frame, parent: Frame) = standsOnTheEnd(child, parent) && cutsAtTheEnd(child)

        /** Whether [frame], once it is held, cuts something off at the end of the surface. */
        private fun cutsAtTheEnd(frame: Frame): Boolean {
            if (frame.clips && isOneLine(frame)) return false
            val cuts = frame.clips && frame.children.any { bottom(it, frame, held = false) > frame.height }
            return cuts || frame.children.any { standsOnTheEnd(it, frame) && cutsAtTheEnd(it) }
        }

        private fun standsOnTheEnd(child: Frame, parent: Frame) =
            same(child.bottom, parent.height) || same(child.bottom, parent.height - padding(parent))

        /** The room under a box that [grows], which stays under it. */
        private fun below(child: Frame, parent: Frame) = max(0, parent.height - child.bottom)

        /** The runtime keeps the padding to itself. The one above the content is taken for the one below. */
        private fun padding(frame: Frame) = (frame.children.minOfOrNull { it.top } ?: 0).coerceIn(0, maxPadding)

        /**
         * A window as high as a text in it is that high for the text, wherever it stands. The digits a counter turns
         * through stand below each other in one, and one line of them shows.
         */
        private fun isOneLine(window: Frame) = window.children.any { fills(it, it.top, window.height) }

        private fun fills(frame: Frame, top: Int, height: Int): Boolean =
            frame.text && same(top, 0) && same(top + frame.height, height) || frame.children.any { fills(it, top + it.top, height) }

        private fun same(one: Int, other: Int) = abs(one - other) <= 2
    }

    const val MAX_PADDING_DP = 24f
    private const val APART_DP = 2f
}

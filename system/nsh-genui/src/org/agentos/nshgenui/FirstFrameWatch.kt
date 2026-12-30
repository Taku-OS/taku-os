package org.agentos.nshgenui

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import kotlin.math.max

/**
 * Looks at [view], the project's, until [FirstFrameEvidence] says it has drawn, and then calls [onDrawn]
 * once. A project may draw late, when its data or an image arrives, so every frame can be the first; the
 * surface that asked for the mount decides how long that may take. [ground] is what stands behind the card.
 */
internal class FirstFrameWatch(
    private val view: ViewGroup,
    private val main: Handler,
    private val ground: () -> Int,
    private val onDrawn: () -> Unit,
) {
    private var stopped = false
    /** A look is planned or a copy is out; the next frame does not add another. */
    private var looking = false
    private var copies = 0
    private val onFrame = ViewTreeObserver.OnPreDrawListener {
        lookSoon(0L)
        true
    }
    private val look = Runnable { inspect() }

    fun start() = view.viewTreeObserver.addOnPreDrawListener(onFrame)

    fun stop() {
        if (stopped) return
        stopped = true
        main.removeCallbacks(look)
        if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnPreDrawListener(onFrame)
    }

    private fun lookSoon(delayMs: Long) {
        if (stopped || looking) return
        looking = true
        // After the frame that is being drawn, and never more often than this.
        main.postDelayed(look, max(delayMs, LOOK_MS))
    }

    private fun inspect() {
        val area = if (stopped || !view.isAttachedToWindow) null else contentArea()
        if (area == null) {
            looking = false
            return
        }
        // Whatever the content is made of, a copy of the window has it once its frame has been presented.
        val committed = view.isHardwareAccelerated && runCatching { view.viewTreeObserver.registerFrameCommitCallback { main.post { copy(area) } } }.isSuccess
        if (committed) view.invalidate() else copy(area)
    }

    private fun copy(area: Rect) {
        if (stopped) return
        copies++
        val scale = max(1, max(area.width(), area.height()) / SAMPLE_PX)
        val target = Bitmap.createBitmap(max(1, area.width() / scale), max(1, area.height() / scale), Bitmap.Config.ARGB_8888)
        val request = PixelCopy.Request.Builder.ofWindow(view).setSourceRect(area).setDestinationBitmap(target).build()
        try {
            PixelCopy.request(request, { main.post(it) }) { result -> judge(result.status == PixelCopy.SUCCESS, result.takeIf { it.status == PixelCopy.SUCCESS }?.bitmap) }
        } catch (_: IllegalArgumentException) {
            // The window has no surface at this moment.
            judge(false, null)
        }
    }

    private fun judge(copied: Boolean, bitmap: Bitmap?) {
        looking = false
        if (stopped) return
        if (copied && bitmap != null) {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            if (FirstFrameEvidence.paints(pixels, ground())) {
                stop()
                onDrawn()
                return
            }
        }
        // Text that is still transparent, or a copy the system could not make, may be better in a moment.
        // Once that is spent only another frame is worth another look.
        if (copies < MAX_COPIES) lookSoon(RETRY_MS)
    }

    /** What the content nodes cover, in the window; null while there are none. */
    private fun contentArea(): Rect? {
        val root = view.getChildAt(0) ?: return null
        var area: Rect? = null
        fun visit(node: View) {
            if (node.visibility != View.VISIBLE || node.alpha <= 0f) return
            val seen = Rect()
            if (node.getGlobalVisibleRect(seen) && node !== root) {
                val info = node.createAccessibilityNodeInfo()
                val described = FirstFrameEvidence.Node(node.javaClass.name, info?.text, info?.contentDescription, seen.width(), seen.height())
                if (FirstFrameEvidence.isContent(described)) area = area?.apply { union(seen) } ?: Rect(seen)
            }
            if (node is ViewGroup) for (i in 0 until node.childCount) visit(node.getChildAt(i))
        }
        visit(root)
        return area?.takeIf { !it.isEmpty }
    }

    private companion object {
        const val LOOK_MS = 50L
        const val RETRY_MS = 150L
        const val MAX_COPIES = 60
        /** The longer side of a copy. Enough to find text, little enough to look at often. */
        const val SAMPLE_PX = 160
    }
}

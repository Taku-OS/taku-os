package org.agentos.nshgenui

import android.graphics.Bitmap
import android.os.Handler
import android.view.PixelCopy
import android.view.View
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import org.agentos.genui.InlineRenderContract.PICTURE_MAX_PX

/**
 * A card as its window shows it now, for the app that embeds it: see `MSG_PICTURE`. The copy is of the frame
 * the window last presented, so it is what the user has before them, whatever the card is made of.
 */
internal object CardPicture {
    /** Calls [done] on [main] with the picture of [root]'s window, or with null when there is none to be had. */
    fun take(root: View, main: Handler, done: (Bitmap?) -> Unit) {
        if (!root.isAttachedToWindow || root.width <= 0 || root.height <= 0) return done(null)
        val (width, height) = PictureSize.of(root.width, root.height, PICTURE_MAX_PX)
        val target = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val request = PixelCopy.Request.Builder.ofWindow(root).setDestinationBitmap(target).build()
        try {
            PixelCopy.request(request, { main.post(it) }) { result ->
                if (result.status == PixelCopy.SUCCESS) done(shared(target)) else {
                    target.recycle()
                    done(null)
                }
            }
        } catch (_: IllegalArgumentException) {
            // The window has no surface at this moment.
            target.recycle()
            done(null)
        }
    }

    /** In shared memory, so the message that carries it holds a descriptor and not the pixels. */
    private fun shared(bitmap: Bitmap): Bitmap = bitmap.asShared().also { if (it !== bitmap) bitmap.recycle() }
}

internal object PictureSize {
    /**
     * The size of a picture of [width] by [height] pixels: the same, or as much smaller as keeps it within
     * [maxPixels]. Only the longest cards in a conversation are, and their picture is seen blurred or small.
     */
    fun of(width: Int, height: Int, maxPixels: Int): Pair<Int, Int> {
        val scale = min(1.0, sqrt(maxPixels.toDouble() / (width.toDouble() * height.toDouble())))
        return max(1, (width * scale).toInt()) to max(1, (height * scale).toInt())
    }
}

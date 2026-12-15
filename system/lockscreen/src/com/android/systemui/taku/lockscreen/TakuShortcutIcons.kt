package com.android.systemui.taku.lockscreen

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.widget.ImageView

/** Figma 979:456 / 979:464; only replaces the artwork, after the stock accessibility binding. */
object TakuShortcutIcons {
    fun bind(view: ImageView, configKey: String?) {
        // The upstream interactor encodes the selection as "slot::config"; never key off position.
        val key = configKey?.substringAfter("::")
        val bitmap = when (key) {
            "flashlight" -> TakuShortcutIconAssets.flashlight
            "camera" -> TakuShortcutIconAssets.camera
            else -> return
        }
        view.setImageDrawable(Artwork(bitmap, view.resources.displayMetrics.density))
    }

    private class Artwork(private val bitmap: Bitmap, density: Float) : Drawable() {
        private val size = (24f * density + 0.5f).toInt()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val destination = RectF()

        override fun getIntrinsicWidth() = size
        override fun getIntrinsicHeight() = size

        override fun draw(canvas: Canvas) {
            // The flashlight export is 24 x 26, extending 1 dp above/below its 24 dp design slot.
            // Preserve that overflow instead of squeezing the original asset into a square.
            val height = bounds.width().toFloat() * bitmap.height / bitmap.width
            val top = bounds.exactCenterY() - height / 2f
            destination.set(bounds.left.toFloat(), top, bounds.right.toFloat(), top + height)
            canvas.drawBitmap(bitmap, null, destination, paint)
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
            invalidateSelf()
        }
        override fun setTint(tintColor: Int) {
            colorFilter = PorterDuffColorFilter(tintColor, PorterDuff.Mode.SRC_IN)
        }
        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}

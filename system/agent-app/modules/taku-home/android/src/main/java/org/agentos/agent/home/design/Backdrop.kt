package org.agentos.agent.home.design

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt

/**
 * What Home stands on in one appearance, drawn inside the app (not the system wallpaper window) so every
 * glass surface can sample it. [blurred] is pre-blurred once with Backdrop Blur/lg
 * (σ 16 dp): cards and pills sit directly on the wallpaper, so their backdrop blur is that
 * bitmap at their screen position.
 */
@Immutable
class Backdrop(val sharp: ImageBitmap, val blurred: ImageBitmap, val screen: IntSize) {
  /** Draws the blurred wallpaper under an element whose top-left is at [origin] on screen. */
  fun DrawScope.drawBlurredAt(origin: Offset, size: Size = this.size) {
    val sx = blurred.width / screen.width.toFloat()
    val sy = blurred.height / screen.height.toFloat()
    drawImage(
      blurred,
      srcOffset = IntOffset((origin.x * sx).roundToInt().coerceIn(0, blurred.width - 1), (origin.y * sy).roundToInt().coerceIn(0, blurred.height - 1)),
      srcSize = IntSize((size.width * sx).roundToInt().coerceAtLeast(1), (size.height * sy).roundToInt().coerceAtLeast(1)),
      dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
    )
  }

  /** Paints the wallpaper as the window shows it on the canvas of a view whose top-left is at [origin] on screen. */
  fun paintSharpAt(origin: Offset, canvas: Canvas) = canvas.drawBitmap(sharp.asAndroidBitmap(), -origin.x, -origin.y, null)

  /** The mean color of the blurred wallpaper under [area] of the screen. */
  fun blurredAverage(area: Rect): Color {
    val sx = blurred.width / screen.width.toFloat()
    val sy = blurred.height / screen.height.toFloat()
    val left = (area.left * sx).roundToInt().coerceIn(0, blurred.width - 1)
    val top = (area.top * sy).roundToInt().coerceIn(0, blurred.height - 1)
    val width = (area.right * sx).roundToInt().coerceIn(left + 1, blurred.width) - left
    val height = (area.bottom * sy).roundToInt().coerceIn(top + 1, blurred.height) - top
    val pixels = IntArray(width * height)
    blurred.asAndroidBitmap().getPixels(pixels, 0, width, left, top, width, height)
    fun mean(shift: Int) = (pixels.sumOf { (it shr shift and 0xFF).toLong() } / pixels.size).toInt()
    return Color(mean(16), mean(8), mean(0))
  }

  companion object {
    private val NIGHT_CEILING = Color(0xFF000000)
    /** What the night ends in at the bottom of the screen, and so what the bottom edge fades into. */
    internal val NIGHT_FLOOR = Color(0xFF323236)

    /** By day the bundled wallpaper, by night the design's gradient: a photograph dimmed to the same depth is only gray. */
    fun load(context: Context, screen: IntSize, blurSigmaPx: Float, dark: Boolean): Backdrop {
      val sharp = if (dark) night(screen) else wallpaper(context, screen)
      // Blur at 1/8 scale: σ scales with it and the result is upsampled smoothly.
      val scale = 8
      val small = Bitmap.createScaledBitmap(sharp, (screen.width / scale).coerceAtLeast(1), (screen.height / scale).coerceAtLeast(1), true)
      val blurred = boxBlur3(small, (blurSigmaPx / scale).coerceAtLeast(0.5f))
      return Backdrop(sharp.asImageBitmap(), blurred.asImageBitmap(), screen)
    }

    /** Rises almost straight down the screen, and slightly to the right. */
    private fun night(screen: IntSize): Bitmap {
      val night = Bitmap.createBitmap(screen.width, screen.height, Bitmap.Config.ARGB_8888)
      val across = NIGHT_LEAN / screen.width
      val down = (1f - NIGHT_LEAN) / screen.height
      val length = across * across + down * down
      val paint = Paint(Paint.DITHER_FLAG).apply {
        shader = LinearGradient(0f, 0f, across / length, down / length, NIGHT_CEILING.toArgb(), NIGHT_FLOOR.toArgb(), Shader.TileMode.CLAMP)
      }
      Canvas(night).drawPaint(paint)
      return night
    }

    /** The share of the night's rise that is from left to right. */
    private const val NIGHT_LEAN = 0.15f

    /** The bundled Taku wallpaper, centre-cropped to the screen (Figma FILL). */
    private fun wallpaper(context: Context, screen: IntSize): Bitmap {
      val source = context.assets.open("feed/home/wallpaper.jpg").use { BitmapFactory.decodeStream(it) }
      val target = screen.width.toFloat() / screen.height
      val (cw, ch) = if (source.width.toFloat() / source.height > target) (source.height * target).roundToInt() to source.height
      else source.width to (source.width / target).roundToInt()
      val cropped = Bitmap.createBitmap(source, (source.width - cw) / 2, (source.height - ch) / 2, cw, ch)
      return Bitmap.createScaledBitmap(cropped, screen.width, screen.height, true)
    }

    /** Three box passes approximate a Gaussian of [sigma]. */
    private fun boxBlur3(src: Bitmap, sigma: Float): Bitmap {
      val w = src.width; val h = src.height
      val px = IntArray(w * h).also { src.getPixels(it, 0, w, 0, 0, w, h) }
      val tmp = IntArray(w * h)
      val r = ((kotlin.math.sqrt(12.0 * sigma * sigma / 3 + 1) - 1) / 2).roundToInt().coerceAtLeast(1)
      repeat(3) {
        pass(px, tmp, w, h, r, horizontal = true)
        pass(tmp, px, w, h, r, horizontal = false)
      }
      return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun pass(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
      val lines = if (horizontal) h else w
      val len = if (horizontal) w else h
      val div = 2 * r + 1
      for (line in 0 until lines) {
        fun at(i: Int): Int {
          val c = i.coerceIn(0, len - 1)
          return if (horizontal) src[line * w + c] else src[c * w + line]
        }
        var ra = 0; var rr = 0; var rg = 0; var rb = 0
        for (i in -r..r) { val c = at(i); ra += c ushr 24; rr += (c shr 16) and 255; rg += (c shr 8) and 255; rb += c and 255 }
        for (i in 0 until len) {
          val out = ((ra / div) shl 24) or ((rr / div) shl 16) or ((rg / div) shl 8) or (rb / div)
          if (horizontal) dst[line * w + i] = out else dst[i * w + line] = out
          val add = at(i + r + 1); val sub = at(i - r)
          ra += (add ushr 24) - (sub ushr 24); rr += ((add shr 16) and 255) - ((sub shr 16) and 255)
          rg += ((add shr 8) and 255) - ((sub shr 8) and 255); rb += (add and 255) - (sub and 255)
        }
      }
    }
  }
}

package org.agentos.nshgenui

import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import java.io.File
import java.io.IOException

/** A single tint for every crop of the same project photo. */
internal object CoverColors {
    private const val EDGE = 64
    private const val NEUTRAL = 12

    fun sample(file: File): String? {
        if (file.extension.lowercase() !in setOf("jpg", "jpeg", "png", "webp", "gif")) return null
        val bitmap = try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                val edge = maxOf(info.size.width, info.size.height)
                require(edge in 1..16384)
                decoder.setTargetSampleSize((edge + EDGE - 1) / EDGE)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            }
        } catch (_: IOException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        try {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            return representative(pixels, bitmap.width, bitmap.height)
        } finally {
            bitmap.recycle()
        }
    }

    // Keep complementary hues separate so they don't turn to gray. Weigh each hue
    // by both area and chroma, with a neutral vote for low-saturation photographs.
    fun representative(pixels: IntArray, width: Int, height: Int): String? {
        val bins = Array(NEUTRAL + 1) { Bin() }
        for (i in width * (height * 3 / 5) until pixels.size) {
            val pixel = pixels[i]
            if (pixel ushr 24 < 128) continue
            val r = pixel shr 16 and 255
            val g = pixel shr 8 and 255
            val b = pixel and 255
            val high = maxOf(r, g, b)
            val spread = high - minOf(r, g, b)
            val bin = if (spread < 18) NEUTRAL else {
                val hue = when (high) {
                    r -> (g - b).toDouble() / spread
                    g -> 2.0 + (b - r).toDouble() / spread
                    else -> 4.0 + (r - g).toDouble() / spread
                }
                ((hue * 2 + 12.5).toInt() % 12)
            }
            with(bins[bin]) {
                votes += if (bin == NEUTRAL) 12 else spread
                red += r
                green += g
                blue += b
                count++
            }
        }
        val best = bins.maxBy { it.votes }
        return with(best) {
            if (count == 0) null else "#%02x%02x%02x".format(red / count, green / count, blue / count)
        }
    }

    private class Bin {
        var votes = 0
        var red = 0
        var green = 0
        var blue = 0
        var count = 0
    }
}

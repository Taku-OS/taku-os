// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * A closer look for the model: the area around one point of its picture, enlarged in a framed box. The box
 * covers the half of the picture the point is not in, so what is looked at stays visible. It exists only in
 * the picture sent, never on the phone's screen.
 */
internal object SkydiveLens {
    private const val ZOOM = 2.5
    private const val HEIGHT = 0.4
    private const val MARGIN = 10
    private const val FRAME = 4

    fun over(picture: ScreenPicture, x: Int, y: Int): ScreenPicture {
        val boxWidth = picture.width - 2 * MARGIN
        val boxHeight = (picture.height * HEIGHT).toInt()
        if(boxWidth <= 2 * FRAME || boxHeight <= 2 * FRAME) return picture
        val boxTop = if(y < picture.height / 2) picture.height - MARGIN - boxHeight else MARGIN
        val left = from(x, boxWidth, picture.width)
        val top = from(y, boxHeight, picture.height)
        val rgba = picture.rgba.copyOf()
        for(row in 0 until boxHeight) for(column in 0 until boxWidth) {
            val at = ((boxTop + row) * picture.width + MARGIN + column) * 4
            if(row < FRAME || row >= boxHeight - FRAME || column < FRAME || column >= boxWidth - FRAME) rgba.fill(0, at, at + 3)
            else sample(picture, left + column / ZOOM, top + row / ZOOM, rgba, at)
        }
        return ScreenPicture(picture.width, picture.height, rgba, picture.takenAt)
    }

    /** Where the enlarged area begins, so that it stays inside the picture. */
    private fun from(center: Int, box: Int, size: Int): Double = (center - box / ZOOM / 2).coerceIn(0.0, size - box / ZOOM)

    /** Weighs the four pixels around a point: enlarged letters stay readable. */
    private fun sample(source: ScreenPicture, x: Double, y: Double, target: ByteArray, at: Int) {
        val left = x.toInt(); val top = y.toInt()
        val right = minOf(left + 1, source.width - 1); val bottom = minOf(top + 1, source.height - 1)
        val across = x - left; val down = y - top
        for(channel in 0 until 3) {
            fun value(column: Int, row: Int) = source.rgba[(row * source.width + column) * 4 + channel].toInt() and 255
            val upper = value(left, top) * (1 - across) + value(right, top) * across
            val lower = value(left, bottom) * (1 - across) + value(right, bottom) * across
            target[at + channel] = (upper * (1 - down) + lower * down).toInt().toByte()
        }
    }
}

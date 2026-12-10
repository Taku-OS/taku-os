// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * Orientation, sizing and pacing maths for the Live Talk camera, free of Android types so host tests
 * cover it. Angles are clockwise degrees in {0, 90, 180, 270}. A device orientation is how far the
 * phone is turned clockwise from its natural pose, as `OrientationEventListener` reports it: 0 upright,
 * 90 with its left edge up, 180 upside down, 270 with its right edge up.
 */
internal object LiveCameraPolicy {
    /** Past the 45 degree midpoint by this much before the snapped orientation changes. */
    const val SNAP_HYSTERESIS = 15
    /** A frame this close to its due time is encoded now; under half a 30 FPS camera period. */
    const val PACE_SLACK_NS = 12_000_000L
    private const val MIN_LONG_SIDE = 640

    /**
     * Clockwise rotation that makes a raw sensor image upright (`CameraCharacteristics.JPEG_ORIENTATION`
     * rule). A back camera looks the way the user does, so turning the phone clockwise turns the scene
     * counter-clockwise in the image and adds to the sensor's mounting angle; a front camera looks back
     * at the user and subtracts.
     */
    fun rotationDegrees(sensorOrientation: Int, deviceOrientation: Int, front: Boolean): Int =
        Math.floorMod(sensorOrientation + if(front) -deviceOrientation else deviceOrientation, 360)

    /**
     * The part of [rotationDegrees] left to apply while drawing. The camera service already writes the
     * sensor's mounting angle into the `SurfaceTexture` transform, so a frame sampled through that
     * matrix is upright for the natural pose and only the phone's own turn remains.
     */
    fun textureRotation(sensorOrientation: Int, deviceOrientation: Int, front: Boolean): Int =
        Math.floorMod(rotationDegrees(sensorOrientation, deviceOrientation, front) - sensorOrientation, 360)

    /** Device orientation implied by a display rotation (`Surface.ROTATION_*`, 0..3): the UI turns against the phone. */
    fun deviceOrientation(displayRotation: Int): Int = Math.floorMod(360 - displayRotation * 90, 360)

    /**
     * Snaps a sensor reading (0..359, anything else is "flat, unknown") to a quarter turn. The current
     * value is kept until the reading is [SNAP_HYSTERESIS] degrees past the midpoint to its neighbour,
     * so a phone held near 45 degrees does not rebuild the encoder back and forth.
     */
    fun snap(current: Int, degrees: Int): Int {
        if(degrees !in 0..359) return current
        val nearest = (degrees + 45) / 90 * 90 % 360
        if(current != 0 && current != 90 && current != 180 && current != 270) return nearest
        val away = Math.abs(Math.floorMod(degrees - current + 180, 360) - 180)
        return if(away > 45 + SNAP_HYSTERESIS) nearest else current
    }

    /**
     * Camera output size for a stream whose long side is at most [maxLongSide]: 16:9 before any other
     * shape; the largest size that fits (640x360 on most phones), else the smallest larger one, which
     * the renderer scales down. Null only when the camera lists no size at all.
     */
    fun chooseSize(sizes: List<Pair<Int, Int>>, maxLongSide: Int): Pair<Int, Int>? {
        fun area(size: Pair<Int, Int>) = size.first.toLong() * size.second
        fun long(size: Pair<Int, Int>) = maxOf(size.first, size.second)
        fun pick(from: List<Pair<Int, Int>>) = from.filter { long(it) in MIN_LONG_SIDE..maxLongSide }.maxByOrNull(::area)
            ?: from.filter { long(it) > maxLongSide }.minByOrNull(::area)
        val usable = sizes.filter { it.first > 0 && it.second > 0 }
        return pick(usable.filter { it.first * 9 == it.second * 16 }) ?: pick(usable) ?: usable.maxByOrNull(::area)
    }

    /** Encoded picture size for a [width] x [height] sensor image turned by [rotation]: long side capped, multiples of 16. */
    fun encodedSize(width: Int, height: Int, rotation: Int, maxLongSide: Int): Pair<Int, Int> {
        require(width > 0 && height > 0 && maxLongSide >= 16)
        val turned = rotation % 180 != 0
        val uprightWidth = if(turned) height else width
        val uprightHeight = if(turned) width else height
        val factor = minOf(1.0, maxLongSide.toDouble() / maxOf(width, height))
        fun align(value: Int) = maxOf(16, (value * factor).toInt() / 16 * 16)
        return align(uprightWidth) to align(uprightHeight)
    }

    /**
     * Centre-crop factors (x, y; at most 1) that fill a target of [targetWidth] x [targetHeight] from a
     * source of [sourceWidth] x [sourceHeight] without stretching it.
     */
    fun crop(sourceWidth: Int, sourceHeight: Int, targetWidth: Int, targetHeight: Int): Pair<Float, Float> {
        require(sourceWidth > 0 && sourceHeight > 0 && targetWidth > 0 && targetHeight > 0)
        val source = sourceWidth.toDouble() / sourceHeight
        val target = targetWidth.toDouble() / targetHeight
        return if(target > source) 1f to (source / target).toFloat() else (target / source).toFloat() to 1f
    }

    /**
     * Row-major 2x2 matrix from a centred output coordinate (x right, y up, each -0.5..0.5) to the
     * centred coordinate to sample in the natural-pose image, so the output shows that image turned
     * [rotation] degrees clockwise and cropped by ([cropX], [cropY]). A pixel of the output comes from
     * the source point that lands on it, hence the counter-clockwise matrix.
     */
    fun transform(rotation: Int, cropX: Float, cropY: Float): FloatArray = when(Math.floorMod(rotation, 360)) {
        0 -> floatArrayOf(cropX, 0f, 0f, cropY)
        90 -> floatArrayOf(0f, -cropY, cropX, 0f)
        180 -> floatArrayOf(-cropX, 0f, 0f, -cropY)
        270 -> floatArrayOf(0f, cropY, -cropX, 0f)
        else -> throw IllegalArgumentException("rotation")
    }

    /** Letterbox viewport (x, y, width, height) showing all of a [width] x [height] picture inside the target. */
    fun fit(width: Int, height: Int, targetWidth: Int, targetHeight: Int): IntArray {
        require(width > 0 && height > 0 && targetWidth > 0 && targetHeight > 0)
        val wide = width.toLong() * targetHeight >= height.toLong() * targetWidth
        val boxWidth = if(wide) targetWidth else maxOf(1, (width.toLong() * targetHeight / height).toInt())
        val boxHeight = if(wide) maxOf(1, (height.toLong() * targetWidth / width).toInt()) else targetHeight
        return intArrayOf((targetWidth - boxWidth) / 2, (targetHeight - boxHeight) / 2, boxWidth, boxHeight)
    }

    /**
     * Frame pacing for the encoder. [dueNs] is when the next frame is due (0 before the first); returns
     * the following due time when a camera frame arriving at [nowNs] is encoded, or -1 to drop it. Due
     * times advance on a fixed grid, so a 30 FPS camera averages exactly [fps] instead of rounding each
     * gap up to a whole camera period.
     */
    fun pace(dueNs: Long, nowNs: Long, fps: Int): Long {
        require(fps > 0)
        val interval = 1_000_000_000L / fps
        if(dueNs <= 0L) return nowNs + interval
        if(nowNs + PACE_SLACK_NS < dueNs) return -1L
        return if(nowNs - dueNs > interval) nowNs + interval else dueNs + interval
    }

    /**
     * Copies the picture out of an RGBA reader plane into [out], tightly packed ([width] x [height] x 4 bytes, ready to
     * read). A reader may pad every row to [rowStride] bytes, and the padding after the last row need not be in the
     * buffer at all, so only the first [width] pixels of each row are read. [plane] is read from its current position
     * and is not changed.
     */
    fun packRows(plane: java.nio.ByteBuffer, rowStride: Int, pixelStride: Int, width: Int, height: Int, out: java.nio.ByteBuffer) {
        val row = width * 4
        require(width > 0 && height > 0 && pixelStride == 4 && rowStride >= row) { "unexpected RGBA plane rowStride=$rowStride pixelStride=$pixelStride width=$width" }
        require(plane.remaining() >= rowStride.toLong() * (height - 1) + row) { "RGBA plane of ${plane.remaining()} bytes is too short for ${width}x$height at rowStride=$rowStride" }
        require(out.capacity() >= row * height) { "picture buffer too small" }
        out.clear()
        val source = plane.duplicate()
        val base = source.position()
        if(rowStride == row) { source.limit(base + row * height); out.put(source) }
        else for(y in 0 until height) {
            source.limit(base + y * rowStride + row).position(base + y * rowStride)
            out.put(source)
        }
        out.flip()
    }

    /**
     * How a JPEG picture is brought within a byte budget, tried in order until one fits: the picture's sides divided
     * by `first`, at quality `second`. Quality goes first, because a smaller picture costs the model more than a
     * softer one; the last step is the smallest picture ever sent.
     */
    val JPEG_STEPS: List<Pair<Int, Int>> = listOf(1 to 75, 1 to 55, 1 to 35, 2 to 55, 2 to 35, 4 to 40)
}

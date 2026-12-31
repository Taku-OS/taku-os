// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Mirrors the default display into memory. The mirror is not secure, so protected windows stay black.
 * The system draws a mirror only when something moves, so a still screen would leave a picture that grows old. One that
 * has is taken again through a new surface, which the system has to draw as a whole; until then the old one keeps its age.
 * Only the system build may mirror without asking; there is no other path here.
 */
internal class MirroredScreen(private val context: Context) : LiveScreenSource {
    private var metrics: LiveVideoIo.ScreenMetrics? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var newest: ScreenPicture? = null
    /** When the surface was last replaced. */
    private var renewedAt = 0L

    init {
        if(context.checkSelfPermission(LiveVideoIo.CAPTURE_VIDEO_OUTPUT) != PackageManager.PERMISSION_GRANTED)
            throw AudioFailure("PERMISSION_DENIED", "Sharing the screen needs the Taku OS system build")
        mirror(LiveVideoIo.screenMetrics(context))
    }

    private fun mirror(size: LiveVideoIo.ScreenMetrics) {
        close()
        metrics = size
        val images = images(size)
        reader = images
        renewedAt = SystemClock.elapsedRealtime()
        display = context.getSystemService(DisplayManager::class.java).createVirtualDisplay("taku-live-share", images.width, images.height, size.dpi, images.surface,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR) ?: throw AudioFailure("CAPTURE_FAILED", "Screen mirroring is unavailable")
    }

    private fun images(size: LiveVideoIo.ScreenMetrics): ImageReader {
        val (width, height) = LiveVideoIo.scaled(size.width, size.height, LiveVideoIo.SNAPSHOT_LONG_SIDE)
        return ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
    }

    override fun latest(): ScreenPicture? {
        val size = LiveVideoIo.screenMetrics(context)
        if(size != metrics) mirror(size)
        take()
        val now = SystemClock.elapsedRealtime()
        if(newest?.let { now - it.takenAt >= STILL_MS } == true && now - renewedAt >= STILL_MS) {
            renew(size)
            // A question comes with the picture of its moment: worth the few frames it takes.
            val until = now + RENEW_MS
            while(!take() && SystemClock.elapsedRealtime() < until) SystemClock.sleep(RENEW_STEP_MS)
        }
        return newest
    }

    private fun renew(size: LiveVideoIo.ScreenMetrics) {
        renewedAt = SystemClock.elapsedRealtime()
        val next = images(size)
        display?.surface = next.surface
        reader?.close()
        reader = next
    }

    /** Reads the newest image, if there is one. */
    private fun take(): Boolean {
        reader?.acquireLatestImage()?.use { image ->
            val takenAt = ScreenPicture.takenAt(image.timestamp, System.nanoTime(), SystemClock.elapsedRealtime())
            val plane = image.planes[0]
            val row = image.width * 4
            val pixels = ByteArray(row * image.height)
            for(y in 0 until image.height) { plane.buffer.position(y * plane.rowStride); plane.buffer.get(pixels, y * row, row) }
            newest = ScreenPicture(image.width, image.height, pixels, takenAt)
            return true
        }
        return false
    }

    override fun close() {
        display?.release(); display = null
        reader?.close(); reader = null
        newest = null
    }

    companion object {
        private const val STILL_MS = 1_000L
        private const val RENEW_MS = 60L
        private const val RENEW_STEP_MS = 5L

        /** At most [MAX_JPEG_BYTES], as a message with the picture must fit the services' limits. */
        fun jpeg(picture: ScreenPicture): ByteArray {
            val bitmap = Bitmap.createBitmap(picture.width, picture.height, Bitmap.Config.ARGB_8888)
            try {
                bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(picture.rgba))
                for(quality in JPEG_QUALITIES) {
                    val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()
                    if(bytes.size <= MAX_JPEG_BYTES) return bytes
                }
            } finally { bitmap.recycle() }
            throw AudioFailure("CAPTURE_FAILED", "The screen picture is too large")
        }
        private const val MAX_JPEG_BYTES = 190_000
        private val JPEG_QUALITIES = listOf(82, 65, 45, 25)
    }
}

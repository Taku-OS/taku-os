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
 * Only the system build may mirror without asking; there is no other path here.
 */
internal class MirroredScreen(private val context: Context) : LiveScreenSource {
    private var metrics: LiveVideoIo.ScreenMetrics? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var newest: ScreenPicture? = null

    init {
        if(context.checkSelfPermission(LiveVideoIo.CAPTURE_VIDEO_OUTPUT) != PackageManager.PERMISSION_GRANTED)
            throw AudioFailure("PERMISSION_DENIED", "Sharing the screen needs the Taku OS system build")
        mirror(LiveVideoIo.screenMetrics(context))
    }

    private fun mirror(size: LiveVideoIo.ScreenMetrics) {
        close()
        metrics = size
        val (width, height) = LiveVideoIo.scaled(size.width, size.height, LiveVideoIo.SNAPSHOT_LONG_SIDE)
        val images = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        reader = images
        display = context.getSystemService(DisplayManager::class.java).createVirtualDisplay("taku-live-share", width, height, size.dpi, images.surface,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR) ?: throw AudioFailure("CAPTURE_FAILED", "Screen mirroring is unavailable")
    }

    override fun latest(): ScreenPicture? {
        val size = LiveVideoIo.screenMetrics(context)
        if(size != metrics) mirror(size)
        reader?.acquireLatestImage()?.use { image ->
            val plane = image.planes[0]
            val row = image.width * 4
            val pixels = ByteArray(row * image.height)
            for(y in 0 until image.height) { plane.buffer.position(y * plane.rowStride); plane.buffer.get(pixels, y * row, row) }
            newest = ScreenPicture(image.width, image.height, pixels, SystemClock.elapsedRealtime())
        }
        return newest
    }

    override fun close() {
        display?.release(); display = null
        reader?.close(); reader = null
        newest = null
    }

    companion object {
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

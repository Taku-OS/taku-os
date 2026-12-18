package org.agentos.live.skydive

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.agentos.live.control.ScreenOutline
import org.agentos.live.handoff.AnchorLink
import org.agentos.live.handoff.BodyClient
import org.agentos.live.handoff.BodyHub
import org.agentos.live.log.SessionLog
import org.webrtc.JavaI420Buffer
import org.webrtc.VideoFrame
import org.webrtc.YuvHelper
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * The holder's one connection to the model, which another phone of the group can borrow: while it does, the
 * service's words go to that phone, that phone's pictures go to the service, and this phone only listens.
 */
internal class AnchorBackend(
    private val inner: ModelBackend,
    private val hub: BodyHub,
) : ModelBackend by inner {
    override fun link(
        listening: Boolean,
        log: SessionLog,
    ): ModelLink = SharedLink(inner.link(listening, log), hub)
}

internal class SharedLink(
    private val inner: ModelLink,
    private val hub: BodyHub,
) : ModelLink, AnchorLink {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var pump: Job? = null
    private val gate = Any()
    private var closed = false

    /** Who gets what the service says while this phone's screen is not the one in use. */
    @Volatile private var sink: ((String) -> Unit)? = null

    /** Nothing decided on a picture from before this may be carried out on this phone. */
    @Volatile private var mineSince = 0L
    @Volatile private var size: Pair<Int, Int>? = null
    private var relayed: Relayed? = null

    override val events = Channel<String>(Channel.UNLIMITED)
    override val connected get() = inner.connected
    override val mediaStats get() = inner.mediaStats
    override val wantsOutline get() = inner.wantsOutline
    override val view get() = size

    override suspend fun connect(
        goal: String,
        display: SkydiveDisplay,
        abilities: SkydiveAbilities,
    ) {
        inner.connect(goal, display, abilities)
        size = display.width to display.height
        pump =
            scope.launch {
                try {
                    for (event in inner.events) sink?.invoke(event) ?: events.trySend(event)
                    events.close()
                } catch (gone: Exception) {
                    events.close(gone)
                }
            }
        withContext(Dispatchers.Main.immediate) { hub.attach(this@SharedLink) }
    }

    override fun listen(enabled: Boolean) = inner.listen(enabled)

    override fun frame(
        frame: VideoFrame,
        image: Bitmap,
        takenAt: Long,
        closeUp: Boolean,
    ) {
        if (sink != null) return
        synchronized(gate) { if (!closed) inner.frame(frame, image, takenAt, closeUp) }
    }

    override fun scene(
        number: Long,
        outline: ScreenOutline?,
    ) = inner.scene(number, outline)

    override fun takenOver() = inner.takenOver()

    override fun send(event: String) = inner.send(event)

    override fun turned(display: SkydiveDisplay): String? {
        size = display.width to display.height
        return inner.turned(display)
    }

    override fun phoneTime(captured: Long): Long = inner.phoneTime(captured).let { if (it < mineSince) 0L else it }

    override fun sampleMedia() = inner.sampleMedia()

    override suspend fun beforeSpeech() = inner.beforeSpeech()

    override fun vibrating() = inner.vibrating()

    override fun note(text: String) = inner.note(text)

    override fun picture(
        jpeg: ByteArray,
        closeUp: Boolean,
    ): Long? {
        val image = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return null
        try {
            // The encoder needs even sides, and nothing larger than a phone sends itself.
            if (image.width % 2 != 0 || image.height % 2 != 0 || image.width > 1280 || image.height > 1280) return null
            synchronized(gate) {
                if (closed || sink == null) return null
                val video = relayed?.takeIf { it.fits(image) } ?: Relayed(image.width, image.height).also { relayed = it }
                val at = System.currentTimeMillis()
                video.send(image) { frame -> inner.frame(frame, image, at, closeUp) }
                return at
            }
        } finally {
            image.recycle()
        }
    }

    override fun lend(sink: (String) -> Unit) {
        this.sink = sink
    }

    override fun reclaim(at: Long) {
        mineSince = at
        sink = null
    }

    override fun close() {
        synchronized(gate) {
            if (closed) return
            closed = true
        }
        // Main, where the hub lives. A close from another thread must not wait for it.
        scope.launch(Dispatchers.Main.immediate) { hub.detach(this@SharedLink) }
        pump?.cancel()
        synchronized(gate) { inner.close() }
        events.close()
    }

    /** One buffer for the pictures of one size. */
    private class Relayed(
        private val width: Int,
        private val height: Int,
    ) {
        private val rgba = ByteBuffer.allocateDirect(width * height * 4)

        fun fits(image: Bitmap) = image.width == width && image.height == height

        fun send(
            image: Bitmap,
            deliver: (VideoFrame) -> Unit,
        ) {
            val source = if (image.config == Bitmap.Config.ARGB_8888) image else image.copy(Bitmap.Config.ARGB_8888, false)
            rgba.clear()
            source.copyPixelsToBuffer(rgba)
            rgba.rewind()
            val buffer = JavaI420Buffer.allocate(width, height)
            val frame = VideoFrame(buffer, 0, System.nanoTime())
            try {
                YuvHelper.ABGRToI420(
                    rgba,
                    source.rowBytes,
                    buffer.dataY,
                    buffer.strideY,
                    buffer.dataU,
                    buffer.strideU,
                    buffer.dataV,
                    buffer.strideV,
                    width,
                    height,
                )
                deliver(frame)
            } finally {
                frame.release()
                if (source !== image) source.recycle()
            }
        }
    }
}

/**
 * On a phone that the holder operates: no connection of its own. The pictures go to the holder, which shows them to
 * the model, and what the model decides comes back from there. The holder listens and speaks.
 */
internal class BodyBackend(
    private val client: BodyClient,
) : ModelBackend {
    override val level = MicrophoneLevel()
    override val gate = SpeechGate()
    override val microphoneFailed get() = false

    override fun link(
        listening: Boolean,
        log: SessionLog,
    ): ModelLink = RemoteLink(client)
}

internal class RemoteLink(
    private val client: BodyClient,
) : ModelLink {
    override val events get() = client.events
    override val connected get() = client.open
    override val mediaStats: SkydiveMediaStats? get() = null
    private val jpeg = ByteArrayOutputStream(160_000)

    override suspend fun connect(
        goal: String,
        display: SkydiveDisplay,
        abilities: SkydiveAbilities,
    ) {
        client.connect(display.width, display.height)?.let { throw SkydiveFailure("无法接入正在聆听的设备：$it") }
    }

    override fun listen(enabled: Boolean) = Unit

    override fun frame(
        frame: VideoFrame,
        image: Bitmap,
        takenAt: Long,
        closeUp: Boolean,
    ) {
        jpeg.reset()
        if (image.compress(Bitmap.CompressFormat.JPEG, QUALITY, jpeg)) client.picture(jpeg.toByteArray(), takenAt, closeUp)
    }

    override fun send(event: String) = client.send(event)

    /** The model was told the size of the anchor's screen at the start, and is told of every other size in words. */
    override fun turned(display: SkydiveDisplay) = SkydivePrompts.turned(display)

    override fun phoneTime(captured: Long) = client.phoneTime(captured)

    override fun sampleMedia() = Unit

    /** The stream outlives this link: a session connects again when the app in front has turned the screen. The group ends it. */
    override fun close() = Unit

    private companion object {
        /** The service gets it as H.264 at a low rate anyway. */
        const val QUALITY = 82
    }
}

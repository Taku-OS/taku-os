// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager

/** The audio host changes its foreground-service types as projection capture starts and stops. */
internal interface LiveVideoHost {
    fun videoForeground(projection: Boolean)
}

/**
 * Screen frames for one Live Talk lease, hardware encoded for the provider. All capture and codec work
 * runs serially on one video thread; restarting capture fully releases the previous pipeline first.
 *
 * Screen capture mirrors the default display into a non-secure virtual display, so SurfaceFlinger
 * leaves `FLAG_SECURE` windows (passwords, payments, DRM) black. The platform-signed system build holds
 * `CAPTURE_VIDEO_OUTPUT` and mirrors without a prompt; any other install falls back to the standard
 * MediaProjection consent. Rotation or display-size changes (e.g. entering a full-screen landscape game)
 * rebuild the encoder and resize the virtual display automatically, and protected black screens are
 * reported explicitly via [Listener.masked].
 */
internal class LiveVideoIo(private val context: Context, private val listener: Listener) {
    /**
     * Every callback carries the `capture` token its [start] was given, so the owner can tell one capture
     * instance from the next even when both share the same source and connection.
     */
    interface Listener {
        /** Capture pipeline is active and producing frames for [source]. Video thread. */
        fun started(capture: Long, source: String) {}
        /** One encoded frame (H.264 Annex B with SPS/PPS on key frames, or a raw VP8 frame). Video thread. */
        fun frame(capture: Long, source: String, monotonicUs: Long, keyFrame: Boolean, data: ByteArray)
        /** Privacy masking changed for [source] (e.g. `FLAG_SECURE`, `DISPLAY_PAUSED`). Video thread. */
        fun masked(capture: Long, source: String, masked: Boolean, reason: String) {}
        /** Capture ended without being asked (projection revoked, codec error). Video thread. */
        fun stopped(capture: Long, source: String, reason: String)
    }

    internal data class ScreenMetrics(val width: Int, val height: Int, val dpi: Int, val rotation: Int)

    private val thread = HandlerThread("audio-live-video").apply { start() }
    private val handler = Handler(thread.looper)
    private val displayManager by lazy { context.getSystemService(DisplayManager::class.java) }
    private val powerManager by lazy { context.getSystemService(PowerManager::class.java) }
    private val keyguardManager by lazy { context.getSystemService(android.app.KeyguardManager::class.java) }
    private var codec: MediaCodec? = null
    private var input: Surface? = null
    private var display: VirtualDisplay? = null
    private var projection: MediaProjection? = null
    private var config: ByteArray? = null
    private var mime = MediaFormat.MIMETYPE_VIDEO_AVC
    private var generation = 0L
    /** The owner's token for the running capture; 0 while stopped. Every callback is gated on [generation] first. */
    private var capture = 0L
    /** Foreground types this instance asked for; released even when capture failed before it had a handle. */
    private var declared = false
    private var screenWidth = 0
    private var screenHeight = 0
    private var screenRotation = -1
    private var displayListener: DisplayManager.DisplayListener? = null
    private var resizeTask: Runnable? = null
    private var secureRecheckTask: Runnable? = null
    private val secureMask = LiveSecureMask()
    private var secureProbeFailing = false
    @Volatile var source = "none"
        private set

    /**
     * Starts [source] (only `screen`) encoded as [codecName] (`h264` or `vp8`), replacing any current capture.
     * [capture] is the owner's token for this start; every callback of this capture instance carries it.
     */
    fun start(source: String, codecName: String, capture: Long) {
        require(source == "screen" && capture != 0L)
        handler.post {
            stopNow()
            val current = ++generation
            this.capture = capture
            this.source = source
            try {
                mime = if(codecName == "vp8") MediaFormat.MIMETYPE_VIDEO_VP8 else MediaFormat.MIMETYPE_VIDEO_AVC
                startScreen(current)
            } catch(error: Exception) {
                fail(current, (error as? AudioFailure)?.code ?: "CAPTURE_FAILED", error)
            }
        }
    }

    fun stop() { handler.post { stopNow() } }

    fun requestKeyframe() {
        handler.post { runCatching { codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) } }
    }

    /** Stops capture and waits (at most 1 s) until its resources and foreground types are released. */
    fun release() {
        val done = java.util.concurrent.CountDownLatch(1)
        if(!handler.post { try { stopNow() } finally { done.countDown() } }) done.countDown()
        runCatching { done.await(1, java.util.concurrent.TimeUnit.SECONDS) }
        thread.quitSafely()
    }

    private fun fail(current: Long, reason: String, error: Exception? = null) {
        if(current != generation) return
        Log.w("AudioLive", "video source=$source failure=$reason detail=${error?.javaClass?.simpleName ?: ""}")
        val stoppedSource = source
        val stoppedCapture = capture
        stopNow()
        listener.stopped(stoppedCapture, stoppedSource, reason)
    }

    private fun startScreen(current: Long) {
        val metrics = screenMetrics(context)
        val (width, height) = scaled(metrics.width, metrics.height)
        val dpi = metrics.dpi
        screenWidth = width; screenHeight = height; screenRotation = metrics.rotation
        val surface = encoder(current, width, height)
        val vdCallback = object : VirtualDisplay.Callback() {
            override fun onPaused() {
                if(current == generation && source == "screen") reportSecure(secureMask.platform(paused = true))
            }
            override fun onResumed() {
                if(current == generation && source == "screen") reportSecure(secureMask.platform(paused = false))
            }
        }
        if(context.checkSelfPermission(CAPTURE_VIDEO_OUTPUT) == PackageManager.PERMISSION_GRANTED) {
            // System build: mirror the default display directly, no consent prompt.
            display = displayManager.createVirtualDisplay("taku-live-screen", width, height, dpi, surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, vdCallback, handler)
                ?: throw AudioFailure("CAPTURE_FAILED", "Screen mirroring is unavailable")
            registerDisplayListener(current)
            Log.i("AudioLive", "video screen path=system size=${width}x$height rotation=${metrics.rotation}")
            listener.started(capture, "screen")
            scheduleSecureCheck(current)
            return
        }
        // Development install: ask once with the standard MediaProjection consent.
        LiveProjection.request(context) { grant ->
            handler.post {
                if(current != generation) return@post
                if(grant == null) { fail(current, "PERMISSION_DENIED"); return@post }
                try {
                    declare(projection = true)
                    val manager = context.getSystemService(MediaProjectionManager::class.java)
                    val granted = manager.getMediaProjection(grant.first, grant.second)
                        ?: throw AudioFailure("PERMISSION_DENIED", "Screen sharing was not allowed")
                    projection = granted
                    granted.registerCallback(object : MediaProjection.Callback() {
                        override fun onStop() { handler.post { fail(current, "PROJECTION_STOPPED") } }
                    }, handler)
                    display = granted.createVirtualDisplay("taku-live-screen", width, height, dpi, 0, surface, vdCallback, handler)
                        ?: throw AudioFailure("CAPTURE_FAILED", "Screen sharing is unavailable")
                    registerDisplayListener(current)
                    Log.i("AudioLive", "video screen path=projection size=${width}x$height rotation=${metrics.rotation}")
                    listener.started(capture, "screen")
                } catch(error: Exception) {
                    fail(current, (error as? AudioFailure)?.code ?: "CAPTURE_FAILED", error)
                }
            }
        }
    }

    private fun registerDisplayListener(current: Long) {
        unregisterDisplayListener()
        val watcher = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if(displayId != Display.DEFAULT_DISPLAY || current != generation || source != "screen") return
                resizeTask?.let(handler::removeCallbacks)
                val task = Runnable { rebuildScreenIfChanged(current) }
                resizeTask = task
                handler.postDelayed(task, RESIZE_DEBOUNCE_MS)
            }
        }
        displayListener = watcher
        displayManager.registerDisplayListener(watcher, handler)
    }

    private fun unregisterDisplayListener() {
        resizeTask?.let(handler::removeCallbacks); resizeTask = null
        displayListener?.let { runCatching { displayManager.unregisterDisplayListener(it) } }
        displayListener = null
    }

    /** Rebuilds the encoder and resizes the VirtualDisplay when Display 0 rotates or changes resolution. */
    private fun rebuildScreenIfChanged(current: Long) {
        if(current != generation || source != "screen") return
        val vd = display ?: return
        val metrics = screenMetrics(context)
        val (width, height) = scaled(metrics.width, metrics.height)
        if(width == screenWidth && height == screenHeight && metrics.rotation == screenRotation) return
        val oldCodec = codec
        val oldSurface = input
        try {
            vd.setSurface(null)
            runCatching { oldCodec?.stop() }; runCatching { oldCodec?.release() }
            runCatching { oldSurface?.release() }
            codec = null; input = null; config = null
            screenWidth = width; screenHeight = height; screenRotation = metrics.rotation
            val newSurface = encoder(current, width, height)
            vd.resize(width, height, metrics.dpi)
            vd.setSurface(newSurface)
            Log.i("AudioLive", "video screen resized size=${width}x$height rotation=${metrics.rotation}")
            // A protected window may survive the rotation: keep any mask until a probe of the new layout clears it.
            secureMask.restart(keepMask = true)
            scheduleSecureCheck(current)
            requestKeyframe()
        } catch(error: Exception) {
            fail(current, (error as? AudioFailure)?.code ?: "CAPTURE_FAILED", error)
        }
    }

    /** A surface-input hardware encoder whose output is delivered on the video thread. */
    private fun encoder(current: Long, width: Int, height: Int): Surface {
        val format = MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, MAX_FPS.toInt())
            setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, MAX_FPS)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, REPEAT_US)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEY_INTERVAL_S)
            if(mime == MediaFormat.MIMETYPE_VIDEO_AVC) {
                // Baseline has no B-frames, as the provider requires.
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31)
            }
        }
        val created = MediaCodec.createEncoderByType(mime)
        codec = created
        config = null
        created.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit
            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                if(current != generation) return
                val buffer = runCatching { codec.getOutputBuffer(index) }.getOrNull()
                val bytes = if(buffer != null && info.size > 0) ByteArray(info.size).also {
                    buffer.position(info.offset); buffer.limit(info.offset + info.size); buffer.get(it)
                } else null
                runCatching { codec.releaseOutputBuffer(index, false) }
                if(bytes == null) return
                if(info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) { config = bytes; return }
                val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                val data = if(key && mime == MediaFormat.MIMETYPE_VIDEO_AVC) config?.plus(bytes) ?: bytes else bytes
                if(source == "screen") inspectSecureFrame(current, key, data.size)
                listener.frame(capture, source, info.presentationTimeUs, key, data)
            }
            override fun onError(codec: MediaCodec, error: MediaCodec.CodecException) { fail(current, "CAPTURE_FAILED", error) }
            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = Unit
        }, handler)
        created.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = created.createInputSurface()
        input = surface
        created.start()
        return surface
    }

    /**
     * Detects `FLAG_SECURE` / protected windows whose content SurfaceFlinger blanks to exact `#000000`.
     * [LiveSecureMask] decides: frame sizes only bring the next content-region probe forward, the probe
     * also runs on its own bounded schedule ([scheduleSecureCheck]), and only probe results (or the
     * platform pausing the mirror) change the reported mask.
     */
    private fun inspectSecureFrame(current: Long, keyFrame: Boolean, size: Int) {
        if(!canProbeSecure()) return
        if(secureMask.frame(keyFrame, size, SystemClock.elapsedRealtime())) probeSecureState(current)
    }

    private fun canProbeSecure() = context.checkSelfPermission(CAPTURE_VIDEO_OUTPUT) == PackageManager.PERMISSION_GRANTED

    private fun probeSecureState(current: Long) {
        if(current != generation || source != "screen" || display == null) return
        if(keyguardManager.isKeyguardLocked || !powerManager.isInteractive) {
            // The lock screen path masks on its own; resume normal checks once the user is back.
            secureMask.skipped(SystemClock.elapsedRealtime())
            scheduleSecureCheck(current)
            return
        }
        val result = try {
            if(probeContentRegionBlack(context)) LiveSecureMask.Probe.BLACK else LiveSecureMask.Probe.CONTENT
        } catch(error: Exception) {
            if(!secureProbeFailing) Log.w("AudioLive", "video screen secure_probe=failed detail=${error.javaClass.simpleName}")
            LiveSecureMask.Probe.FAILED
        }
        if(current != generation || source != "screen") return
        secureProbeFailing = result == LiveSecureMask.Probe.FAILED
        reportSecure(secureMask.probed(result, SystemClock.elapsedRealtime()))
        scheduleSecureCheck(current)
    }

    private fun reportSecure(change: LiveSecureMask.Change?) {
        when(change) {
            LiveSecureMask.Change.MASK -> {
                Log.i("AudioLive", "video screen masked=true reason=FLAG_SECURE")
                listener.masked(capture, "screen", true, "FLAG_SECURE")
            }
            LiveSecureMask.Change.UNMASK -> {
                Log.i("AudioLive", "video screen masked=false")
                listener.masked(capture, "screen", false, "")
                requestKeyframe()
            }
            null -> Unit
        }
    }

    /** Keeps exactly one pending scheduled probe for capture [current]; system builds only. */
    private fun scheduleSecureCheck(current: Long) {
        secureRecheckTask?.let(handler::removeCallbacks); secureRecheckTask = null
        if(current != generation || source != "screen" || !canProbeSecure()) return
        val task = Runnable { secureRecheckTask = null; probeSecureState(current) }
        secureRecheckTask = task
        handler.postDelayed(task, secureMask.delayMs(SystemClock.elapsedRealtime()))
    }

    private fun declare(projection: Boolean) {
        declared = true
        (context as? LiveVideoHost)?.videoForeground(projection)
    }

    private fun stopNow() {
        generation++
        unregisterDisplayListener()
        secureRecheckTask?.let(handler::removeCallbacks); secureRecheckTask = null
        secureMask.restart(keepMask = false); secureProbeFailing = false
        screenWidth = 0; screenHeight = 0; screenRotation = -1
        runCatching { display?.release() }; display = null
        runCatching { projection?.stop() }; projection = null
        runCatching { codec?.stop() }; runCatching { codec?.release() }; codec = null
        runCatching { input?.release() }; input = null
        config = null
        source = "none"
        capture = 0L
        if(declared) { declared = false; runCatching { (context as? LiveVideoHost)?.videoForeground(projection = false) } }
    }

    companion object {
        const val CAPTURE_VIDEO_OUTPUT = "android.permission.CAPTURE_VIDEO_OUTPUT"
        const val MAX_LONG_SIDE = 720
        const val MAX_FPS = 2f
        const val REPEAT_US = 3_000_000L
        const val BIT_RATE = 400_000
        const val KEY_INTERVAL_S = 10
        const val SNAPSHOT_LONG_SIDE = 1280
        private const val RESIZE_DEBOUNCE_MS = 150L

        /** Live rotated pixel dimensions of Display 0 (accurate even from a non-visual Service context). */
        fun screenMetrics(context: Context): ScreenMetrics {
            val dm = context.getSystemService(DisplayManager::class.java)
            val disp = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            val dpi = context.resources.displayMetrics.densityDpi.coerceAtLeast(160)
            if(disp != null) {
                val mode = disp.mode
                val rot = disp.rotation
                val landscape = rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270
                val pw = mode.physicalWidth
                val ph = mode.physicalHeight
                if(pw > 0 && ph > 0) {
                    val w = if(landscape) maxOf(pw, ph) else minOf(pw, ph)
                    val h = if(landscape) minOf(pw, ph) else maxOf(pw, ph)
                    return ScreenMetrics(w, h, dpi, rot)
                }
            }
            val bounds = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
            return ScreenMetrics(bounds.width().coerceAtLeast(16), bounds.height().coerceAtLeast(16), dpi, Surface.ROTATION_0)
        }

        /**
         * One-shot mirror check at the screen's own aspect ratio ([LiveSecureMask.probeSize]), so the mirrored screen fills
         * the probe instead of being letterboxed into a narrow strip. Returns true only when >=99% of the
         * central content region ([LiveSecureMask.probeRegion]: status/navigation bars and the Live edge glow excluded) is
         * exact `#000000`, which is what SurfaceFlinger writes when mirroring a `FLAG_SECURE` / protected
         * window into a non-secure VirtualDisplay. Throws when
         * the check itself could not run (mirror unavailable, no frame in time), so a failed probe is never
         * mistaken for real content. Every resource acquired so far is released on every exit path.
         */
        private fun probeContentRegionBlack(context: Context): Boolean = StagedResources().use { held ->
            val metrics = screenMetrics(context)
            val (w, h) = LiveSecureMask.probeSize(metrics.width, metrics.height)
            val region = LiveSecureMask.probeRegion(w, h)
            val probeThread = held.own(HandlerThread("audio-live-secure-probe").apply { start() }) { it.quitSafely() }
            val reader = held.own(android.media.ImageReader.newInstance(w, h, android.graphics.PixelFormat.RGBA_8888, 2)) { it.close() }
            val result = java.util.concurrent.atomic.AtomicBoolean(false)
            val done = java.util.concurrent.CountDownLatch(1)
            val failed = java.util.concurrent.atomic.AtomicBoolean(false)
            // Guarded: an exception here would otherwise escape on the probe thread and crash the engine.
            reader.setOnImageAvailableListener({ source -> guardedCallback({ failed.set(true); done.countDown() }) {
                source.acquireLatestImage()?.use { image ->
                    if(done.count == 0L) return@use
                    val plane = image.planes[0]
                    val buf = plane.buffer
                    val rowStride = plane.rowStride
                    val pixelStride = plane.pixelStride
                    var total = 0; var black = 0
                    for(y in region.top until region.bottom) {
                        val rowOff = y * rowStride
                        for(x in region.left until region.right) {
                            val off = rowOff + x * pixelStride
                            val r = buf.get(off).toInt() and 0xff
                            val g = buf.get(off + 1).toInt() and 0xff
                            val b = buf.get(off + 2).toInt() and 0xff
                            total++
                            if(r == 0 && g == 0 && b == 0) black++
                        }
                    }
                    result.set(total > 0 && black * 100 >= total * 99)
                    done.countDown()
                }
            } }, Handler(probeThread.looper))
            held.own(context.getSystemService(DisplayManager::class.java).createVirtualDisplay(
                "taku-live-secure-probe", w, h, 160, reader.surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR)
                ?: throw AudioFailure("CAPTURE_FAILED", "Secure probe mirror is unavailable")) { it.release() }
            if(!done.await(400, java.util.concurrent.TimeUnit.MILLISECONDS) || failed.get())
                throw AudioFailure("CAPTURE_FAILED", "Secure probe produced no frame")
            result.get()
        }

        /**
         * One still image of the screen the user is sharing, as a PNG on the read end of a pipe. It
         * mirrors the default display through its own non-secure virtual display, so `FLAG_SECURE`
         * windows stay black. Requires the system build's `CAPTURE_VIDEO_OUTPUT`. Blocks up to 1.5 s.
         */
        fun snapshot(context: Context): android.os.ParcelFileDescriptor {
            if(context.checkSelfPermission(CAPTURE_VIDEO_OUTPUT) != PackageManager.PERMISSION_GRANTED)
                throw AudioFailure("SCREENSHOT_UNAVAILABLE", "Screen snapshots need the Taku OS system build")
            val metrics = screenMetrics(context)
            val (width, height) = scaled(metrics.width, metrics.height, SNAPSHOT_LONG_SIDE)
            // Every resource is released on every exit, including a virtual display that could not be created.
            val bitmap = StagedResources().use { held ->
                val thread = held.own(HandlerThread("audio-live-snapshot").apply { start() }) { it.quitSafely() }
                val reader = held.own(android.media.ImageReader.newInstance(width, height, android.graphics.PixelFormat.RGBA_8888, 2)) { it.close() }
                val captured = java.util.concurrent.atomic.AtomicReference<android.graphics.Bitmap?>()
                val failed = java.util.concurrent.atomic.AtomicBoolean(false)
                val ready = java.util.concurrent.CountDownLatch(1)
                // Guarded: an exception here would otherwise escape on the snapshot thread and crash the engine.
                reader.setOnImageAvailableListener({ source -> guardedCallback({ failed.set(true); ready.countDown() }) {
                    source.acquireLatestImage()?.use { image ->
                        if(captured.get() != null) return@use
                        val plane = image.planes[0]
                        val padded = plane.rowStride / plane.pixelStride
                        val full = android.graphics.Bitmap.createBitmap(padded, height, android.graphics.Bitmap.Config.ARGB_8888)
                        full.copyPixelsFromBuffer(plane.buffer)
                        captured.set(if(padded == width) full else android.graphics.Bitmap.createBitmap(full, 0, 0, width, height).also { full.recycle() })
                        ready.countDown()
                    }
                } }, Handler(thread.looper))
                held.own(context.getSystemService(DisplayManager::class.java).createVirtualDisplay("taku-live-snapshot", width, height,
                    metrics.dpi, reader.surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR)
                    ?: throw AudioFailure("SCREENSHOT_UNAVAILABLE", "The screen could not be captured")) { it.release() }
                if(!ready.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS) || failed.get())
                    throw AudioFailure("SCREENSHOT_UNAVAILABLE", "The screen could not be captured")
                captured.get() ?: throw AudioFailure("SCREENSHOT_UNAVAILABLE", "The screen could not be captured")
            }
            val (read, write) = try { android.os.ParcelFileDescriptor.createPipe() } catch(error: Exception) { bitmap.recycle(); throw error }
            Thread({
                // A reader that gave up closes its end; that EPIPE must not take the audio host down.
                try { android.os.ParcelFileDescriptor.AutoCloseOutputStream(write).use { output -> bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output) } }
                catch(_: Exception) { runCatching { write.close() } }
                finally { bitmap.recycle() }
            }, "audio-live-snapshot-png").start()
            return read
        }

        /** Scales to at most [longSide] on the long side, keeping the aspect ratio, in multiples of 16. */
        fun scaled(width: Int, height: Int, longSide: Int = MAX_LONG_SIDE): Pair<Int, Int> {
            require(width > 0 && height > 0)
            val factor = minOf(1.0, longSide.toDouble() / maxOf(width, height))
            fun align(value: Int) = maxOf(16, (value * factor).toInt() / 16 * 16)
            return align(width) to align(height)
        }
    }
}

/** Hands one MediaProjection consent result from [LiveProjectionActivity] to the waiting capture. */
internal object LiveProjection {
    private var pending: ((Pair<Int, Intent>?) -> Unit)? = null

    @Synchronized fun request(context: Context, result: (Pair<Int, Intent>?) -> Unit) {
        pending?.invoke(null)
        pending = result
        context.startActivity(Intent(context, LiveProjectionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    @Synchronized fun deliver(code: Int, data: Intent?) {
        val result = pending ?: return
        pending = null
        result(if(code == Activity.RESULT_OK && data != null) code to data else null)
    }
}

/** Transparent host for the system's screen-sharing consent; finishes as soon as the user answers. */
class LiveProjectionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if(savedInstanceState == null)
            startActivityForResult(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(), 1)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        LiveProjection.deliver(resultCode, data)
        finish()
    }

    override fun onDestroy() {
        if(isFinishing) LiveProjection.deliver(RESULT_CANCELED, null)
        super.onDestroy()
    }
}

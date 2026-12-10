// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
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
import android.view.OrientationEventListener
import android.view.Surface
import android.view.WindowManager
import java.util.concurrent.Executor

/** The audio host changes its foreground-service types as camera or projection capture starts and stops. */
internal interface LiveVideoHost {
    fun videoForeground(camera: Boolean, projection: Boolean)
}

/**
 * Screen or camera frames for one Live Talk lease, in the form the provider takes them ([Output]): a
 * hardware encoded H.264/VP8 stream, or single JPEG pictures. Capture, rotation, the viewfinder and the
 * privacy mask are the same for both; only the last step differs ([sink]). All capture and codec work
 * runs serially on one video thread; switching sources fully releases the previous one first.
 *
 * Screen capture mirrors the default display into a non-secure virtual display, so SurfaceFlinger
 * leaves `FLAG_SECURE` windows (passwords, payments, DRM) black. The platform-signed system build holds
 * `CAPTURE_VIDEO_OUTPUT` and mirrors without a prompt; any other install falls back to the standard
 * MediaProjection consent. Rotation or display-size changes (e.g. entering a full-screen landscape game)
 * rebuild the encoder and resize the virtual display automatically, and protected black screens are
 * reported explicitly via [Listener.masked].
 *
 * Camera capture goes through [LiveCameraGl]: the stream has no rotation flag, so every frame is drawn
 * upright (sensor mounting angle plus how the phone is held) before it is encoded, a few frames per
 * second. The same picture is drawn onto a viewfinder surface while one is attached ([attachPreview]).
 * A camera that is missing, lost or cannot be opened ends capture with `CAMERA_UNAVAILABLE`; no frame
 * is ever made up.
 */
internal class LiveVideoIo(private val context: Context, private val listener: Listener) {
    /**
     * What a capture hands to [Listener.frame]. [H264] and [VP8]: an encoded stream (codec config in front
     * of every H.264 key frame). [JPEG]: one complete picture per frame, each reported as a key frame, at
     * most [JPEG_LONG_SIDE] on its long side.
     */
    enum class Output(val mime: String?) {
        H264(MediaFormat.MIMETYPE_VIDEO_AVC), VP8(MediaFormat.MIMETYPE_VIDEO_VP8), JPEG(null);
        companion object {
            /** The encoded stream for a provider's negotiated codec name (`h264` or `vp8`). */
            fun encoded(codecName: String): Output = if(codecName == "vp8") VP8 else H264
        }
    }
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
        /** Capture ended without being asked (projection revoked, camera lost, codec error). Video thread. */
        fun stopped(capture: Long, source: String, reason: String)
    }

    internal data class ScreenMetrics(val width: Int, val height: Int, val dpi: Int, val rotation: Int)

    private val thread = HandlerThread("audio-live-video").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private val displayManager by lazy { context.getSystemService(DisplayManager::class.java) }
    private val powerManager by lazy { context.getSystemService(PowerManager::class.java) }
    private val keyguardManager by lazy { context.getSystemService(android.app.KeyguardManager::class.java) }
    private var codec: MediaCodec? = null
    private var input: Surface? = null
    private var display: VirtualDisplay? = null
    private var projection: MediaProjection? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var gl: LiveCameraGl? = null
    private var cameraWidth = 0
    private var cameraHeight = 0
    private var cameraFps = MossWireProtocol.CAMERA_FPS
    private var cameraFront = false
    private var sensorOrientation = 0
    /** How the phone is held (snapped quarter turns); decides the encoded picture. */
    private var deviceOrientation = 0
    /** How the UI is laid out; decides the viewfinder, which is looked at through that UI. */
    private var displayOrientation = 0
    private var orientationSensor: OrientationEventListener? = null
    private var cameraRotation = 0
    private var encodeWidth = 0
    private var encodeHeight = 0
    private var encodeTurn = FloatArray(4)
    private var encodeDueNs = 0L
    private var cameraStarted = false
    private var cameraWatchdog: Runnable? = null
    private var previewSurface: Surface? = null
    private var previewWidth = 0
    private var previewHeight = 0
    private var previewPictureWidth = 0
    private var previewPictureHeight = 0
    private var previewTurn = FloatArray(4)
    private var config: ByteArray? = null
    private var output = Output.H264
    /** [Output.JPEG] only: where the pictures are drawn, the pixels of the last one, and when the next screen picture is due. */
    private var reader: android.media.ImageReader? = null
    private var pixels: android.graphics.Bitmap? = null
    private var packed: java.nio.ByteBuffer? = null
    private var pictureDueNs = 0L
    /**
     * [Output.JPEG] only: the largest picture file, in bytes, the owner can send right now. A picture over it is
     * compressed harder and then made smaller ([LiveCameraPolicy.JPEG_STEPS]); the smallest attempt is delivered even
     * when it is still over, and the owner drops it. Any thread.
     */
    @Volatile var pictureBudget = Int.MAX_VALUE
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

    init { LiveViewfinder.bind(this) }

    /**
     * Starts [source] (`screen` or `camera`) delivered as [output], replacing any current capture.
     * [capture] is the owner's token for this start; every callback of this capture instance carries it.
     * [fps] applies to the camera only; the screen stays at [MAX_FPS] ([JPEG_SCREEN_FPS] as pictures).
     */
    fun start(source: String, output: Output, capture: Long, fps: Int = MossWireProtocol.CAMERA_FPS) {
        require((source == "screen" || source == "camera") && capture != 0L)
        handler.post {
            stopNow()
            val current = ++generation
            this.capture = capture
            this.source = source
            try {
                this.output = output
                cameraFps = fps.coerceIn(MossWireProtocol.CAMERA_FPS_RANGE)
                if(source == "screen") startScreen(current) else startCamera(current, bridged = false)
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
        LiveViewfinder.unbind(this)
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
        val (width, height) = scaled(metrics.width, metrics.height, longSide())
        val dpi = metrics.dpi
        screenWidth = width; screenHeight = height; screenRotation = metrics.rotation
        val surface = sink(current, width, height)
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
                    declare(camera = false, projection = true)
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
                if(displayId != Display.DEFAULT_DISPLAY || current != generation || source == "none") return
                resizeTask?.let(handler::removeCallbacks)
                val task = Runnable { if(source == "screen") rebuildScreenIfChanged(current) else rebuildCameraIfChanged(current) }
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
        val (width, height) = scaled(metrics.width, metrics.height, longSide())
        if(width == screenWidth && height == screenHeight && metrics.rotation == screenRotation) return
        try {
            vd.setSurface(null)
            closeSink()
            screenWidth = width; screenHeight = height; screenRotation = metrics.rotation
            val newSurface = sink(current, width, height)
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

    /**
     * Opens the back camera (any camera when there is none) into the renderer's texture. Without the
     * runtime permission, or when the camera foreground type is refused because another app is in
     * front, [LiveCameraBridgeActivity] asks once and promotes the service from the top state.
     */
    private fun startCamera(current: Long, bridged: Boolean) {
        if(context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            if(bridged) throw AudioFailure("PERMISSION_DENIED", "Allow Taku Audio to use the camera")
            requestCameraBridge(current, needPermission = true)
            return
        }
        try {
            declare(camera = true, projection = false)
        } catch(error: AudioFailure) {
            if(error.code == "PERMISSION_DENIED" && !bridged) {
                requestCameraBridge(current, needPermission = false)
                return
            }
            throw error
        }
        try {
            val manager = context.getSystemService(CameraManager::class.java) ?: throw AudioFailure("CAMERA_UNAVAILABLE", "No camera is available")
            val ids = manager.cameraIdList
            val id = ids.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
                ?: ids.firstOrNull() ?: throw AudioFailure("CAMERA_UNAVAILABLE", "No camera is available")
            val traits = manager.getCameraCharacteristics(id)
            val sizes = traits.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(android.graphics.SurfaceTexture::class.java).orEmpty().map { it.width to it.height }
            val size = LiveCameraPolicy.chooseSize(sizes, longSide()) ?: throw AudioFailure("CAMERA_UNAVAILABLE", "No camera size is available")
            cameraWidth = size.first; cameraHeight = size.second
            sensorOrientation = traits.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            cameraFront = traits.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            // Until the orientation sensor reports, the phone is taken to be held the way the UI is laid out.
            displayOrientation = LiveCameraPolicy.deviceOrientation(screenMetrics(context).rotation)
            deviceOrientation = displayOrientation
            cameraRotation = LiveCameraPolicy.rotationDegrees(sensorOrientation, deviceOrientation, cameraFront)
            val (width, height) = LiveCameraPolicy.encodedSize(cameraWidth, cameraHeight, cameraRotation, longSide())
            encodeWidth = width; encodeHeight = height
            updateCameraTurn()
            val renderer = LiveCameraGl().also { gl = it }
            val target = renderer.open(sink(current, width, height, cameraFps), cameraWidth, cameraHeight, handler) { cameraFrame(current) }
            previewSurface?.let { if(!renderer.attachPreview(it)) detachPreviewNow() }
            trackOrientation(current)
            val fpsRange = traits.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
                .filter { it.upper <= PREVIEW_FPS }.sortedWith(compareBy({ -it.upper }, { it.lower })).firstOrNull()
            manager.openCamera(id, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if(current != generation) { device.close(); return }
                    camera = device
                    try {
                        // Mirroring off: left and right in the picture stay those of the scene, for either lens.
                        val output = OutputConfiguration(target).apply { mirrorMode = OutputConfiguration.MIRROR_MODE_NONE }
                        device.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(output), executor,
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(configured: CameraCaptureSession) {
                                    if(current != generation) { configured.close(); return }
                                    session = configured
                                    try {
                                        val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                            addTarget(target)
                                            fpsRange?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                                        }.build()
                                        configured.setRepeatingRequest(request, null, handler)
                                        // Capture is reported started by its first real frame; none within the limit is a dead camera.
                                        val watchdog = Runnable { if(!cameraStarted) fail(current, "CAMERA_UNAVAILABLE") }
                                        cameraWatchdog = watchdog
                                        handler.postDelayed(watchdog, CAMERA_FIRST_FRAME_MS)
                                    } catch(error: Exception) { fail(current, "CAMERA_UNAVAILABLE", error) }
                                }
                                override fun onConfigureFailed(failed: CameraCaptureSession) { fail(current, "CAMERA_UNAVAILABLE") }
                            }))
                    } catch(error: Exception) { fail(current, "CAMERA_UNAVAILABLE", error) }
                }
                override fun onDisconnected(device: CameraDevice) { device.close(); fail(current, "CAMERA_UNAVAILABLE") }
                override fun onError(device: CameraDevice, error: Int) {
                    Log.w("AudioLive", "video camera error=$error")
                    device.close(); fail(current, "CAMERA_UNAVAILABLE")
                }
            })
        } catch(error: CameraAccessException) {
            throw AudioFailure("CAMERA_UNAVAILABLE", "The camera could not be opened")
        } catch(error: SecurityException) {
            throw AudioFailure("PERMISSION_DENIED", "Allow Taku Audio to use the camera")
        }
    }

    private fun requestCameraBridge(current: Long, needPermission: Boolean) {
        LiveCameraBridge.request(context, needPermission) { ok ->
            handler.post {
                if(current != generation) return@post
                if(!ok) { fail(current, "PERMISSION_DENIED"); return@post }
                try { startCamera(current, bridged = true) }
                catch(error: Exception) { fail(current, (error as? AudioFailure)?.code ?: "CAPTURE_FAILED", error) }
            }
        }
    }

    /**
     * Follows how the phone is physically held: the UI may be rotation-locked while the phone lies on
     * its side, and the encoded picture must still be upright. Sensor callbacks arrive on the main
     * thread; only a changed quarter turn is posted to the video thread. Without an orientation
     * sensor the display rotation is used instead.
     */
    private fun trackOrientation(current: Long) {
        registerDisplayListener(current)
        val start = deviceOrientation
        val sensor = object : OrientationEventListener(context) {
            private var snapped = start
            override fun onOrientationChanged(degrees: Int) {
                val next = LiveCameraPolicy.snap(snapped, degrees)
                if(next == snapped) return
                snapped = next
                handler.post {
                    if(current != generation || source != "camera") return@post
                    deviceOrientation = next
                    resizeTask?.let(handler::removeCallbacks)
                    val task = Runnable { rebuildCameraIfChanged(current) }
                    resizeTask = task
                    handler.postDelayed(task, RESIZE_DEBOUNCE_MS)
                }
            }
        }
        if(!sensor.canDetectOrientation()) return
        sensor.enable()
        orientationSensor = sensor
    }

    /** Rebuilds the encoder with swapped sides when the phone is turned a quarter; a half turn only redraws. */
    private fun rebuildCameraIfChanged(current: Long) {
        if(current != generation || source != "camera") return
        val renderer = gl ?: return
        displayOrientation = LiveCameraPolicy.deviceOrientation(screenMetrics(context).rotation)
        if(orientationSensor == null) deviceOrientation = displayOrientation
        val rotation = LiveCameraPolicy.rotationDegrees(sensorOrientation, deviceOrientation, cameraFront)
        val (width, height) = LiveCameraPolicy.encodedSize(cameraWidth, cameraHeight, rotation, longSide())
        try {
            if(width != encodeWidth || height != encodeHeight) {
                renderer.setEncoder(null)
                closeSink()
                renderer.setEncoder(sink(current, width, height, cameraFps))
                encodeWidth = width; encodeHeight = height
            }
            if(rotation != cameraRotation) Log.i("AudioLive", "video camera turned rotation=$rotation size=${width}x$height")
            cameraRotation = rotation
            encodeDueNs = 0L
            updateCameraTurn()
            requestKeyframe()
        } catch(error: Exception) {
            fail(current, (error as? AudioFailure)?.code ?: "CAPTURE_FAILED", error)
        }
    }

    /**
     * Texture transforms for the current orientation. The encoder gets the picture upright for how the
     * phone is held; the viewfinder gets the same picture upright for how the UI is laid out, which is
     * what a person looking at that UI sees upright.
     */
    private fun updateCameraTurn() {
        val turned = cameraRotation % 180 != 0
        val (cropX, cropY) = LiveCameraPolicy.crop(if(turned) cameraHeight else cameraWidth, if(turned) cameraWidth else cameraHeight, encodeWidth, encodeHeight)
        val encoded = LiveCameraPolicy.textureRotation(sensorOrientation, deviceOrientation, cameraFront)
        encodeTurn = LiveCameraPolicy.transform(encoded, cropX, cropY)
        val shown = LiveCameraPolicy.textureRotation(sensorOrientation, displayOrientation, cameraFront)
        val sideways = (shown - encoded) % 180 != 0
        previewTurn = LiveCameraPolicy.transform(shown, if(sideways) cropY else cropX, if(sideways) cropX else cropY)
        previewPictureWidth = if(sideways) encodeHeight else encodeWidth
        previewPictureHeight = if(sideways) encodeWidth else encodeHeight
    }

    /** One camera frame: always latched, encoded when its turn has come, and shown on the viewfinder. */
    private fun cameraFrame(current: Long) {
        if(current != generation) return
        val renderer = gl ?: return
        try {
            renderer.latch()
            val now = System.nanoTime()
            if(!cameraStarted) {
                cameraStarted = true
                cameraWatchdog?.let(handler::removeCallbacks); cameraWatchdog = null
                Log.i("AudioLive", "video camera size=${cameraWidth}x$cameraHeight encoded=${encodeWidth}x$encodeHeight sensor=$sensorOrientation " +
                    "device=$deviceOrientation front=$cameraFront fps=$cameraFps matrix=${renderer.matrixSummary()}")
                listener.started(capture, "camera")
            }
            val due = LiveCameraPolicy.pace(encodeDueNs, now, cameraFps)
            if(due >= 0L) {
                encodeDueNs = due
                // The same monotonic clock the microphone samples are stamped with.
                renderer.drawEncoder(encodeWidth, encodeHeight, encodeTurn, now)
            }
        } catch(error: Exception) {
            fail(current, "CAPTURE_FAILED", error)
            return
        }
        val target = previewSurface ?: return
        val drawn = runCatching { target.isValid && renderer.previewAttached &&
            renderer.drawPreview(previewPictureWidth, previewPictureHeight, previewTurn, previewWidth, previewHeight) }.getOrDefault(false)
        if(!drawn) {
            // The viewfinder's surface was destroyed or abandoned; encoding carries on.
            Log.i("AudioLive", "video camera viewfinder dropped")
            detachPreviewNow()
        }
    }

    /**
     * Shows the camera picture on [surface] (the viewfinder) while `camera` is the source. Any thread;
     * waits for the video thread and returns null, or `CAMERA_UNAVAILABLE` when the camera is not the
     * source or the surface cannot be drawn to. The surface is released when the viewfinder is
     * detached, the source changes or stops, or the surface itself goes away.
     */
    fun attachPreview(surface: Surface, width: Int, height: Int): String? {
        val result = java.util.concurrent.atomic.AtomicReference<String?>("CAMERA_UNAVAILABLE")
        // 0 waiting, 1 taken by the video thread, 2 given up by the caller.
        val state = java.util.concurrent.atomic.AtomicInteger(0)
        val done = java.util.concurrent.CountDownLatch(1)
        val posted = handler.post {
            try {
                if(!state.compareAndSet(0, 1)) { runCatching { surface.release() }; return@post }
                detachPreviewNow()
                if(source != "camera") { runCatching { surface.release() }; return@post }
                previewSurface = surface; previewWidth = width; previewHeight = height
                // Before the camera is open (permission prompt) the surface waits for the renderer.
                val renderer = gl
                if(renderer != null && !runCatching { renderer.attachPreview(surface) }.getOrDefault(false)) { detachPreviewNow(); return@post }
                result.set(null)
            } finally { done.countDown() }
        }
        if(!posted) { runCatching { surface.release() }; return "CAMERA_UNAVAILABLE" }
        if(!runCatching { done.await(PREVIEW_ATTACH_MS, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
            if(state.compareAndSet(0, 2)) return "CAMERA_UNAVAILABLE"
            runCatching { done.await(PREVIEW_ATTACH_MS, java.util.concurrent.TimeUnit.MILLISECONDS) }
        }
        return result.get()
    }

    fun detachPreview() { handler.post { detachPreviewNow() } }

    private fun detachPreviewNow() {
        runCatching { gl?.detachPreview() }
        previewSurface?.let { runCatching { it.release() } }
        previewSurface = null
    }

    /** The longest side of the picture the provider gets. */
    private fun longSide() = if(output == Output.JPEG) JPEG_LONG_SIDE else MAX_LONG_SIDE

    /**
     * The surface a capture draws into, [width] x [height]: a hardware encoder's input, or for
     * [Output.JPEG] the reader its pictures are compressed from. Either one delivers on the video thread.
     * [fps] above 0 is the camera: the renderer already paces its frames.
     */
    private fun sink(current: Long, width: Int, height: Int, fps: Int = 0): Surface =
        if(output == Output.JPEG) pictures(current, width, height, fps) else encoder(current, width, height, fps)

    /** Stops and releases the current [sink]; the capture that draws into it has let go of it first. */
    private fun closeSink() {
        runCatching { codec?.stop() }; runCatching { codec?.release() }; codec = null
        runCatching { reader?.close() }; reader = null
        runCatching { input?.release() }; input = null
        runCatching { pixels?.recycle() }; pixels = null
        packed = null
        config = null; pictureDueNs = 0L
    }

    /**
     * JPEG pictures: the capture draws RGBA frames into a reader, and every frame that is due leaves as
     * one compressed picture. The camera's frames arrive already paced by the renderer; the mirrored
     * screen draws whenever it changes, so it is paced here ([JPEG_SCREEN_FPS]) and a frame that is not
     * due is dropped unread. Only the newest frame is ever taken: one that waited behind it is skipped,
     * so a slow compression never builds a queue.
     */
    private fun pictures(current: Long, width: Int, height: Int, fps: Int): Surface {
        val created = android.media.ImageReader.newInstance(width, height, android.graphics.PixelFormat.RGBA_8888, 2)
        reader = created
        pictureDueNs = 0L
        created.setOnImageAvailableListener({ from ->
            val image = runCatching { from.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                if(current != generation || from !== reader) return@setOnImageAvailableListener
                if(fps <= 0) {
                    val due = LiveCameraPolicy.pace(pictureDueNs, System.nanoTime(), JPEG_SCREEN_FPS)
                    if(due < 0L) return@setOnImageAvailableListener
                    pictureDueNs = due
                }
                val data = jpeg(image, width, height)
                if(source == "screen") inspectSecureFrame(current, true, data.size)
                // The camera's time is the one the renderer stamped: the monotonic clock the microphone samples carry.
                listener.frame(capture, source, image.timestamp / 1000, true, data)
            } catch(error: Exception) {
                fail(current, "CAPTURE_FAILED", error)
            } finally {
                runCatching { image.close() }
            }
        }, handler)
        return created.surface.also { input = it }
    }

    /**
     * One RGBA frame as a JPEG within [pictureBudget]: [width] x [height] at [JPEG_QUALITY] when that fits, else softer
     * and then smaller ([LiveCameraPolicy.JPEG_STEPS]). The reader may pad its rows; only the picture's own pixels are
     * read ([LiveCameraPolicy.packRows]).
     */
    private fun jpeg(image: android.media.Image, width: Int, height: Int): ByteArray {
        val plane = image.planes[0]
        val tight = packed?.takeIf { it.capacity() == width * height * 4 } ?: java.nio.ByteBuffer.allocateDirect(width * height * 4).also { packed = it }
        LiveCameraPolicy.packRows(plane.buffer.apply { rewind() }, plane.rowStride, plane.pixelStride, width, height, tight)
        val bitmap = pixels?.takeIf { it.width == width && it.height == height }
            ?: android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888).also { pixels?.recycle(); pixels = it }
        bitmap.copyPixelsFromBuffer(tight)
        val budget = pictureBudget
        var smaller: android.graphics.Bitmap? = null
        var divisor = 1
        try {
            var data = ByteArray(0)
            for((divide, quality) in LiveCameraPolicy.JPEG_STEPS) {
                if(divide != divisor) {
                    smaller?.recycle()
                    smaller = android.graphics.Bitmap.createScaledBitmap(bitmap, maxOf(1, width / divide), maxOf(1, height / divide), true)
                    divisor = divide
                }
                val out = java.io.ByteArrayOutputStream(JPEG_INITIAL_BYTES)
                if(!(smaller ?: bitmap).compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, out)) throw IllegalStateException("jpeg")
                data = out.toByteArray()
                if(data.size <= budget) break
            }
            return data
        } finally {
            smaller?.recycle()
        }
    }

    /**
     * A surface-input hardware encoder whose output is delivered on the video thread. [fps] above 0 is
     * the camera: the renderer already paces its frames, and a stalled camera must not have its last
     * frame repeated as if it were new.
     */
    private fun encoder(current: Long, width: Int, height: Int, fps: Int = 0): Surface {
        val mime = output.mime ?: throw IllegalStateException("no encoder for $output")
        val format = MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, if(fps > 0) fps else MAX_FPS.toInt())
            if(fps <= 0) {
                setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, MAX_FPS)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, REPEAT_US)
            }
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

    private fun declare(camera: Boolean, projection: Boolean) {
        declared = true
        (context as? LiveVideoHost)?.videoForeground(camera, projection)
    }

    private fun stopNow() {
        generation++
        unregisterDisplayListener()
        secureRecheckTask?.let(handler::removeCallbacks); secureRecheckTask = null
        secureMask.restart(keepMask = false); secureProbeFailing = false
        screenWidth = 0; screenHeight = 0; screenRotation = -1
        runCatching { orientationSensor?.disable() }; orientationSensor = null
        cameraWatchdog?.let(handler::removeCallbacks); cameraWatchdog = null
        runCatching { session?.close() }; session = null
        runCatching { camera?.close() }; camera = null
        detachPreviewNow()
        // The renderer goes before the encoder: its window surface is the encoder's input.
        runCatching { gl?.release() }; gl = null
        cameraStarted = false; encodeDueNs = 0L; encodeWidth = 0; encodeHeight = 0
        runCatching { display?.release() }; display = null
        runCatching { projection?.stop() }; projection = null
        closeSink()
        source = "none"
        capture = 0L
        if(declared) { declared = false; runCatching { (context as? LiveVideoHost)?.videoForeground(camera = false, projection = false) } }
    }

    companion object {
        const val CAPTURE_VIDEO_OUTPUT = "android.permission.CAPTURE_VIDEO_OUTPUT"
        const val MAX_LONG_SIDE = 720
        /** [Output.JPEG]: a picture's long side, its quality, and how often a changing screen is sent. */
        const val JPEG_LONG_SIDE = 640
        const val JPEG_QUALITY = 75
        const val JPEG_SCREEN_FPS = 1
        private const val JPEG_INITIAL_BYTES = 96 * 1024
        const val MAX_FPS = 2f
        const val REPEAT_US = 3_000_000L
        const val BIT_RATE = 400_000
        const val KEY_INTERVAL_S = 10
        /** The camera runs no faster than this; the viewfinder shows every frame, the encoder a few. */
        const val PREVIEW_FPS = 30
        const val SNAPSHOT_LONG_SIDE = 1280
        private const val RESIZE_DEBOUNCE_MS = 150L
        private const val CAMERA_FIRST_FRAME_MS = 5_000L
        private const val PREVIEW_ATTACH_MS = 1_500L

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
            reader.setOnImageAvailableListener({ source ->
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
            }, Handler(probeThread.looper))
            held.own(context.getSystemService(DisplayManager::class.java).createVirtualDisplay(
                "taku-live-secure-probe", w, h, 160, reader.surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR)
                ?: throw AudioFailure("CAPTURE_FAILED", "Secure probe mirror is unavailable")) { it.release() }
            if(!done.await(400, java.util.concurrent.TimeUnit.MILLISECONDS))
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
            val thread = HandlerThread("audio-live-snapshot").apply { start() }
            val reader = android.media.ImageReader.newInstance(width, height, android.graphics.PixelFormat.RGBA_8888, 2)
            val captured = java.util.concurrent.atomic.AtomicReference<android.graphics.Bitmap?>()
            val ready = java.util.concurrent.CountDownLatch(1)
            reader.setOnImageAvailableListener({ source ->
                source.acquireLatestImage()?.use { image ->
                    if(captured.get() != null) return@use
                    val plane = image.planes[0]
                    val padded = plane.rowStride / plane.pixelStride
                    val full = android.graphics.Bitmap.createBitmap(padded, height, android.graphics.Bitmap.Config.ARGB_8888)
                    full.copyPixelsFromBuffer(plane.buffer)
                    captured.set(if(padded == width) full else android.graphics.Bitmap.createBitmap(full, 0, 0, width, height).also { full.recycle() })
                    ready.countDown()
                }
            }, Handler(thread.looper))
            val display = context.getSystemService(DisplayManager::class.java).createVirtualDisplay("taku-live-snapshot", width, height,
                metrics.dpi, reader.surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR)
            val bitmap = try {
                if(!ready.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)) throw AudioFailure("SCREENSHOT_UNAVAILABLE", "The screen could not be captured")
                captured.get()!!
            } finally {
                runCatching { display?.release() }; runCatching { reader.close() }; thread.quitSafely()
            }
            val (read, write) = android.os.ParcelFileDescriptor.createPipe()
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

/**
 * The viewfinder entry for the open-access provider: the one [LiveVideoIo] of the running Live Talk
 * lease, if any. A surface offered while no camera is running is refused, never parked.
 */
internal object LiveViewfinder {
    @Volatile private var io: LiveVideoIo? = null

    fun bind(video: LiveVideoIo) { io = video }
    fun unbind(video: LiveVideoIo) { if(io === video) io = null }

    /** Null when attached, else the error code. Takes ownership of [surface] either way. */
    fun attach(surface: Surface, width: Int, height: Int): String? {
        val video = io
        if(video == null) { runCatching { surface.release() }; return "CAMERA_UNAVAILABLE" }
        return video.attachPreview(surface, width, height)
    }

    fun detach() { io?.detachPreview() }
}

/**
 * Hands the runtime CAMERA permission and the top-state foreground promotion from
 * [LiveCameraBridgeActivity] back to [LiveVideoIo] when camera capture starts without the permission
 * or while another app is in front.
 */
internal object LiveCameraBridge {
    private var pending: ((Boolean) -> Unit)? = null

    @Synchronized fun request(context: Context, needPermission: Boolean, result: (Boolean) -> Unit) {
        pending?.invoke(false)
        pending = result
        val intent = Intent(context, LiveCameraBridgeActivity::class.java)
            .putExtra("needPermission", needPermission)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        runCatching { context.startActivity(intent) }.onFailure { deliver(false) }
    }

    @Synchronized fun deliver(granted: Boolean) {
        val result = pending ?: return
        pending = null
        result(granted)
    }
}

/**
 * Brief transparent Activity of `org.agentos.audio` that enters the top state to ask for `CAMERA`
 * when needed and to promote [AudioEngineService] with `FOREGROUND_SERVICE_TYPE_CAMERA`.
 */
class LiveCameraBridgeActivity : Activity() {
    private var settled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if(checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            promoteAndFinish(true)
        } else if(savedInstanceState == null) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 2)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        val granted = requestCode == 2 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        promoteAndFinish(granted)
    }

    private fun promoteAndFinish(granted: Boolean) {
        if(settled) return
        settled = true
        if(granted) {
            runCatching {
                startForegroundService(Intent().setComponent(ComponentName(this, AudioEngineService::class.java))
                    .setAction(AudioClient.ACTION_PROMOTE_LIVE).putExtra("camera", true))
            }
            // Keep this Activity in the top state briefly so onStartCommand runs startForeground with while-in-use allowed.
            android.os.Handler(mainLooper).postDelayed({
                LiveCameraBridge.deliver(true)
                finish()
                overridePendingTransition(0, 0)
            }, 150)
            return
        }
        LiveCameraBridge.deliver(false)
        finish()
        overridePendingTransition(0, 0)
    }

    override fun onDestroy() {
        if(isFinishing && !settled) { settled = true; LiveCameraBridge.deliver(false) }
        super.onDestroy()
    }
}

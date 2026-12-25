package org.agentos.assistant;

import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Size;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** One bounded Camera2 session. Late callbacks close their resources instead of resurrecting it. */
final class CameraPhotoCapture implements AutoCloseable {
    private final HandlerThread thread = new HandlerThread("camera-capture");
    private final CompletableFuture<CameraDevice> opened = new CompletableFuture<>();
    private final CompletableFuture<CameraCaptureSession> configured = new CompletableFuture<>();
    private final CompletableFuture<Void> previewFrames = new CompletableFuture<>();
    private final CompletableFuture<Void> warmed = new CompletableFuture<>();
    private final CompletableFuture<byte[]> jpeg = new CompletableFuture<>();
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private ImageReader preview;
    private boolean closed;

    byte[] capture(CameraManager manager, CameraLogic.LensInfo lens, String flashMode, long deadline) throws Exception {
        CameraCharacteristics characteristics = manager.getCameraCharacteristics(lens.cameraId());
        StreamConfigurationMap streams = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (streams == null || streams.getOutputSizes(ImageFormat.JPEG) == null) throw new IOException("CAMERA_OUTPUT_UNSUPPORTED");
        int[] size = CameraLogic.chooseJpegSize(Arrays.stream(streams.getOutputSizes(ImageFormat.JPEG))
                .map(s -> new int[]{s.getWidth(), s.getHeight()}).toList(), 4032);
        Size[] previews = streams.getOutputSizes(ImageFormat.YUV_420_888);
        if (previews == null) throw new IOException("CAMERA_OUTPUT_UNSUPPORTED");
        Size previewSize = Arrays.stream(previews).filter(s -> s.getWidth() > 0 && s.getHeight() > 0
                && Math.max(s.getWidth(), s.getHeight()) <= 1280)
                .min(Comparator.comparingDouble((Size s) -> Math.abs((double) s.getWidth() / s.getHeight() - (double) size[0] / size[1]))
                        .thenComparingLong(s -> (long) s.getWidth() * s.getHeight()))
                .orElseThrow(() -> new IOException("CAMERA_OUTPUT_UNSUPPORTED"));
        int af = afMode(characteristics);
        int ae = aeMode(characteristics, lens.flashAvailable(), flashMode);
        thread.start();
        Handler handler = new Handler(thread.getLooper());
        reader = ImageReader.newInstance(size[0], size[1], ImageFormat.JPEG, 2);
        reader.setOnImageAvailableListener(source -> {
            synchronized (CameraPhotoCapture.this) {
                if (closed) return;
                try (Image image = source.acquireNextImage()) {
                    if (image == null) return;
                    ByteBuffer buffer = image.getPlanes()[0].getBuffer();
                    if (buffer.remaining() < 2 || buffer.remaining() > CameraLogic.MAX_JPEG_BYTES)
                        throw new IOException("CAMERA_CAPTURE_FAILED");
                    byte[] bytes = new byte[buffer.remaining()]; buffer.get(bytes);
                    if ((bytes[0] & 255) != 255 || (bytes[1] & 255) != 216) throw new IOException("CAMERA_CAPTURE_FAILED");
                    jpeg.complete(bytes);
                } catch (Exception failure) { fail(failure); }
            }
        }, handler);
        // Drain the small preview stream so 3A keeps running without a visible preview or GL context.
        preview = ImageReader.newInstance(previewSize.getWidth(), previewSize.getHeight(), ImageFormat.YUV_420_888, 2);
        preview.setOnImageAvailableListener(source -> {
            synchronized (CameraPhotoCapture.this) {
                if (closed) return;
                try (Image ignored = source.acquireLatestImage()) { /* Discard preview pixels immediately. */ }
                catch (RuntimeException failure) { fail(failure); }
            }
        }, handler);
        remaining(deadline);
        // Lifecycle callbacks must still run after timeout quits our image/preview HandlerThread.
        manager.openCamera(lens.cameraId(), Runnable::run, new CameraDevice.StateCallback() {
            @Override public void onOpened(CameraDevice camera) {
                synchronized (CameraPhotoCapture.this) {
                    if (!closed) { device = camera; opened.complete(camera); return; }
                }
                camera.close();
            }
            @Override public void onDisconnected(CameraDevice camera) { camera.close(); fail(new IOException("CAMERA_DISCONNECTED")); }
            @Override public void onError(CameraDevice camera, int error) {
                camera.close();
                fail(new IOException(switch (error) {
                    case ERROR_CAMERA_IN_USE, ERROR_MAX_CAMERAS_IN_USE -> "CAMERA_IN_USE";
                    case ERROR_CAMERA_DISABLED -> "CAMERA_DISABLED";
                    default -> "CAMERA_CAPTURE_FAILED";
                }));
            }
        });
        CameraDevice camera = await(opened, deadline);
        camera.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                List.of(new OutputConfiguration(preview.getSurface()), new OutputConfiguration(reader.getSurface())),
                Runnable::run, new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession configuredSession) {
                synchronized (CameraPhotoCapture.this) {
                    if (!closed) { session = configuredSession; configured.complete(configuredSession); return; }
                }
                configuredSession.close();
            }
            @Override public void onConfigureFailed(CameraCaptureSession failed) { failed.close(); fail(new IOException("CAMERA_CAPTURE_FAILED")); }
        }));
        CameraCaptureSession captureSession = await(configured, deadline);
        CaptureRequest.Builder warmup = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
        warmup.addTarget(preview.getSurface()); controls(warmup, af, ae);
        CameraCaptureSession.CaptureCallback warmupResults = new CameraCaptureSession.CaptureCallback() {
            private int frames;
            @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest request, TotalCaptureResult result) {
                Integer exposure = result.get(CaptureResult.CONTROL_AE_STATE), focus = result.get(CaptureResult.CONTROL_AF_STATE);
                boolean exposed = exposure == null || exposure == CaptureResult.CONTROL_AE_STATE_CONVERGED
                        || exposure == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED || exposure == CaptureResult.CONTROL_AE_STATE_LOCKED;
                boolean focused = focus == null || focus != CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN
                        && focus != CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN;
                if (++frames >= 5) {
                    previewFrames.complete(null);
                    if (exposed && focused) warmed.complete(null);
                }
            }
            @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest r, CaptureFailure failure) { fail(new IOException("CAMERA_CAPTURE_FAILED")); }
        };
        captureSession.setRepeatingRequest(warmup.build(), warmupResults, handler);
        // Start autofocus where continuous-picture is unavailable, and let flash AE meter first.
        if (af == CaptureRequest.CONTROL_AF_MODE_AUTO) warmup.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
        if (ae != CaptureRequest.CONTROL_AE_MODE_ON) warmup.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START);
        captureSession.capture(warmup.build(), warmupResults, handler);
        await(previewFrames, deadline);
        try { await(warmed, Math.min(deadline, SystemClock.elapsedRealtime() + 2000)); }
        catch (TimeoutException convergenceTimeout) { remaining(deadline); } // Fixed-focus/slow AE may never report convergence.
        CaptureRequest.Builder still = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
        still.addTarget(reader.getSurface()); controls(still, af, ae);
        still.set(CaptureRequest.JPEG_ORIENTATION, CameraLogic.jpegOrientation(lens.sensorOrientation(), lens.facing()));
        still.set(CaptureRequest.JPEG_QUALITY, (byte) 95);
        remaining(deadline);
        captureSession.capture(still.build(), new CameraCaptureSession.CaptureCallback() {
            @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest r, CaptureFailure failure) { fail(new IOException("CAMERA_CAPTURE_FAILED")); }
        }, handler);
        return await(jpeg, deadline);
    }

    private static void controls(CaptureRequest.Builder request, int af, int ae) {
        request.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
        request.set(CaptureRequest.CONTROL_AF_MODE, af);
        request.set(CaptureRequest.CONTROL_AE_MODE, ae);
        request.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF);
    }
    private static int afMode(CameraCharacteristics characteristics) {
        int[] modes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        if (contains(modes, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) return CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE;
        if (contains(modes, CaptureRequest.CONTROL_AF_MODE_AUTO)) return CaptureRequest.CONTROL_AF_MODE_AUTO;
        return CaptureRequest.CONTROL_AF_MODE_OFF;
    }
    private static int aeMode(CameraCharacteristics characteristics, boolean flashAvailable, String flashMode) throws IOException {
        if (flashMode.equals("on") && !flashAvailable) throw new IOException("FLASH_UNAVAILABLE");
        int mode = !flashAvailable || flashMode.equals("off") ? CaptureRequest.CONTROL_AE_MODE_ON
                : flashMode.equals("on") ? CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH : CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH;
        if (!contains(characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES), mode)) throw new IOException("FLASH_UNAVAILABLE");
        return mode;
    }
    private static boolean contains(int[] modes, int mode) { return modes != null && Arrays.stream(modes).anyMatch(value -> value == mode); }
    private void fail(Exception failure) {
        opened.completeExceptionally(failure); configured.completeExceptionally(failure); previewFrames.completeExceptionally(failure);
        warmed.completeExceptionally(failure); jpeg.completeExceptionally(failure);
    }
    private static long remaining(long deadline) throws TimeoutException {
        if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException("OPERATION_CANCELLED");
        long remaining = deadline - SystemClock.elapsedRealtime();
        if (remaining <= 0) throw new TimeoutException("CAMERA_CAPTURE_TIMEOUT");
        return remaining;
    }
    private static <T> T await(CompletableFuture<T> result, long deadline) throws Exception {
        try { return result.get(remaining(deadline), TimeUnit.MILLISECONDS); }
        catch (ExecutionException failed) {
            if (failed.getCause() instanceof Exception cause) throw cause;
            throw new IOException("CAMERA_CAPTURE_FAILED", failed);
        }
    }
    static IOException accessFailure(CameraAccessException failure, boolean torch) {
        return new IOException(switch (failure.getReason()) {
            case CameraAccessException.CAMERA_IN_USE, CameraAccessException.MAX_CAMERAS_IN_USE -> "CAMERA_IN_USE";
            case CameraAccessException.CAMERA_DISABLED -> "CAMERA_DISABLED";
            case CameraAccessException.CAMERA_DISCONNECTED -> torch ? "TORCH_UNAVAILABLE" : "CAMERA_DISCONNECTED";
            default -> torch ? "TORCH_UNAVAILABLE" : "CAMERA_CAPTURE_FAILED";
        }, failure);
    }
    @Override public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
        }
        // Never hold our callback monitor across Camera2 calls (which have their own locks).
        // Each close is independent: a broken session cannot retain the device or buffers.
        cleanup(() -> { if (session != null) session.close(); });
        cleanup(() -> { if (device != null) device.close(); });
        cleanup(() -> { if (reader != null) reader.close(); });
        cleanup(() -> { if (preview != null) preview.close(); });
        thread.quitSafely();
        try { if (thread.isAlive()) thread.join(250); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }
    private static void cleanup(Runnable close) {
        try { close.run(); }
        catch (RuntimeException failure) { android.util.Log.w("TakuCamera", "Camera resource cleanup failed", failure); }
    }
}

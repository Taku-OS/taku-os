// SPDX-License-Identifier: Apache-2.0
package org.agentos.hardware;

import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Camera2 for {@link CameraHub}. Every call blocks (bounded) until the camera thread finishes it, so the
 * hub sees each step succeed or fail in order. Camera callbacks run on the camera thread and never take
 * the hub lock; loss is reported through {@link Lost} on a separate thread.
 */
final class Camera2Backend implements CameraHub.Backend {
    static final int MAX_LONG_SIDE = 1280;
    private static final long WAIT_MS = 4000;

    interface Surfaces {
        Surface surface(String consumerId);
    }

    interface Lost {
        void lost(String reason);
    }

    /** Camera2 could not deliver a buffer to this consumer's surface (it is not taking buffers). */
    interface BufferLost {
        void bufferLost(String consumerId);
    }

    private volatile BufferLost bufferLost = id -> {};

    void onBufferLost(BufferLost listener) {
        bufferLost = listener;
    }

    private final Context context;
    private final Surfaces surfaces;
    private final ImageReader.OnImageAvailableListener sink;
    private final Lost lost;
    final HandlerThread thread = new HandlerThread("hardware-camera");
    final Handler handler;
    private final Executor executor;
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private volatile Size size;
    private volatile String cameraId;
    private volatile int timestampSource = -1;
    private List<String> outputs = List.of();

    Camera2Backend(Context context, Surfaces surfaces, ImageReader.OnImageAvailableListener sink, Lost lost) {
        this.context = context;
        this.surfaces = surfaces;
        this.sink = sink;
        this.lost = lost;
        thread.start();
        handler = new Handler(thread.getLooper());
        executor = handler::post;
    }

    Size size() {
        return size;
    }

    String cameraId() {
        return cameraId;
    }

    /** CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE: 1 = REALTIME (elapsedRealtimeNanos), 0 = unknown base. */
    int timestampSource() {
        return timestampSource;
    }

    /** Sizes a consumer surface may use: exactly one of these, as Camera2 requires. */
    List<Size> consumerSizes() throws HardwareError {
        CameraManager manager = context.getSystemService(CameraManager.class);
        try {
            String id = pick(manager);
            StreamConfigurationMap map = manager.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            List<Size> out = new ArrayList<>();
            if (map != null) for (Size s : map.getOutputSizes(android.graphics.SurfaceTexture.class)) out.add(s);
            return out;
        } catch (Exception error) {
            throw unavailable(error);
        }
    }

    /** Clockwise degrees to rotate frames to the device's natural orientation. */
    int sensorOrientation() throws HardwareError {
        CameraManager manager = context.getSystemService(CameraManager.class);
        try {
            Integer value = manager.getCameraCharacteristics(pick(manager)).get(CameraCharacteristics.SENSOR_ORIENTATION);
            return value == null ? 0 : value;
        } catch (Exception error) {
            throw unavailable(error);
        }
    }

    @Override public void open() throws HardwareError {
        CameraManager manager = context.getSystemService(CameraManager.class);
        AtomicReference<String> failure = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean settled = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            String id = pick(manager);
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(id);
            StreamConfigurationMap map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size chosen = null;
            Size smallest = null;
            if (map != null) for (Size s : map.getOutputSizes(ImageFormat.YUV_420_888)) {
                if (smallest == null || s.getWidth() * s.getHeight() < smallest.getWidth() * smallest.getHeight()) smallest = s;
                if (Math.max(s.getWidth(), s.getHeight()) <= MAX_LONG_SIDE
                        && (chosen == null || s.getWidth() * s.getHeight() > chosen.getWidth() * chosen.getHeight())) chosen = s;
            }
            if (chosen == null) chosen = smallest;
            if (chosen == null) throw new HardwareError(HardwareError.CAMERA_UNAVAILABLE, "no YUV output size");
            Integer source = characteristics.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
            timestampSource = source == null ? -1 : source;
            size = chosen;
            cameraId = id;
            reader = ImageReader.newInstance(chosen.getWidth(), chosen.getHeight(), ImageFormat.YUV_420_888, 4);
            reader.setOnImageAvailableListener(sink, handler);
            manager.openCamera(id, executor, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice opened) {
                    // An open that already timed out must not take over: close the late device.
                    if (!settled.compareAndSet(false, true)) { opened.close(); return; }
                    device = opened;
                    done.countDown();
                }

                @Override public void onDisconnected(CameraDevice gone) {
                    gone.close();
                    if (settled.compareAndSet(false, true)) { failure.set("disconnected"); done.countDown(); }
                    else if (gone == device) report("CAMERA_UNAVAILABLE");
                }

                @Override public void onError(CameraDevice failed, int error) {
                    failed.close();
                    if (settled.compareAndSet(false, true)) { failure.set("error " + error); done.countDown(); }
                    // A device this backend already closed (e.g. during recovery) is not a loss.
                    else if (failed == device) report(error == ERROR_CAMERA_DISABLED ? "SENSOR_PRIVACY" : "CAMERA_UNAVAILABLE");
                }
            });
        } catch (HardwareError error) {
            closeQuietly();
            throw error;
        } catch (Exception error) {
            closeQuietly();
            throw unavailable(error);
        }
        try {
            if (!done.await(WAIT_MS, TimeUnit.MILLISECONDS) && settled.compareAndSet(false, true)) {
                throw new HardwareError(HardwareError.CAMERA_UNAVAILABLE, "open timed out");
            }
            done.await(WAIT_MS, TimeUnit.MILLISECONDS);
            if (failure.get() != null) throw new HardwareError(HardwareError.CAMERA_UNAVAILABLE, "open: " + failure.get());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            settled.set(true);
            close();
            throw new HardwareError(HardwareError.CAMERA_UNAVAILABLE, "open interrupted");
        } catch (HardwareError error) {
            close();
            throw error;
        }
    }

    @Override public boolean available(String consumerId) {
        Surface surface = surfaces.surface(consumerId);
        return surface != null && surface.isValid();
    }

    @Override public void configure(List<String> wanted) throws HardwareError {
        List<OutputConfiguration> configs = new ArrayList<>();
        for (String id : wanted) {
            Surface surface = CameraHub.READER.equals(id) ? reader.getSurface() : surfaces.surface(id);
            if (surface == null || !surface.isValid()) throw new HardwareError(HardwareError.CAMERA_UNAVAILABLE, "output " + id + " is gone");
            configs.add(new OutputConfiguration(surface));
        }
        AtomicReference<String> failure = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        handler.post(() -> {
            if (session != null) { session.close(); session = null; }
            try {
                device.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR, configs, executor,
                        new CameraCaptureSession.StateCallback() {
                            @Override public void onConfigured(CameraCaptureSession configured) {
                                // A late answer for a device closed during recovery is dropped.
                                if (configured.getDevice() != device || done.getCount() == 0) { configured.close(); return; }
                                session = configured;
                                done.countDown();
                            }

                            @Override public void onConfigureFailed(CameraCaptureSession failed) {
                                failure.set("configure failed");
                                done.countDown();
                            }
                        }));
            } catch (Exception error) {
                failure.set(String.valueOf(error.getMessage()));
                done.countDown();
            }
        });
        await(done, failure, "configure");
        outputs = List.copyOf(wanted);
    }

    @Override public void repeat(List<String> targets) throws HardwareError {
        AtomicReference<String> failure = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        handler.post(() -> {
            try {
                if (session == null) throw new IllegalStateException("no session");
                if (targets.isEmpty()) {
                    session.stopRepeating();
                } else {
                    boolean consumer = targets.stream().anyMatch(t -> !CameraHub.READER.equals(t));
                    CaptureRequest.Builder request = device.createCaptureRequest(consumer ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
                    for (String id : targets) request.addTarget(CameraHub.READER.equals(id) ? reader.getSurface() : surfaces.surface(id));
                    session.setRepeatingRequest(request.build(), new CameraCaptureSession.CaptureCallback() {
                        @Override public void onCaptureBufferLost(CameraCaptureSession s, CaptureRequest r, Surface target, long frame) {
                            for (String id : targets) {
                                if (!CameraHub.READER.equals(id) && surfaces.surface(id) == target) bufferLost.bufferLost(id);
                            }
                        }
                    }, handler);
                }
            } catch (Exception error) {
                failure.set(String.valueOf(error.getMessage()));
            }
            done.countDown();
        });
        await(done, failure, "repeat");
    }

    @Override public void close() {
        CountDownLatch done = new CountDownLatch(1);
        if (!handler.post(() -> { closeQuietly(); done.countDown(); })) return;
        try { done.await(WAIT_MS, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }

    private void closeQuietly() {
        if (session != null) { try { session.close(); } catch (Exception ignored) {} session = null; }
        if (device != null) { try { device.close(); } catch (Exception ignored) {} device = null; }
        if (reader != null) { try { reader.close(); } catch (Exception ignored) {} reader = null; }
        outputs = List.of();
    }

    private void report(String reason) {
        Log.w("TakuHardware", "camera lost: " + reason);
        new Thread(() -> lost.lost(reason), "hardware-camera-lost").start();
    }

    private static String pick(CameraManager manager) throws Exception {
        String fallback = null;
        for (String id : manager.getCameraIdList()) {
            Integer facing = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) return id;
            if (fallback == null) fallback = id;
        }
        if (fallback == null) throw new HardwareError(HardwareError.CAMERA_UNAVAILABLE, "no camera");
        return fallback;
    }

    private static void await(CountDownLatch done, AtomicReference<String> failure, String step) throws HardwareError {
        try {
            if (!done.await(WAIT_MS, TimeUnit.MILLISECONDS)) throw new HardwareError(HardwareError.CAMERA_UNAVAILABLE, step + " timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new HardwareError(HardwareError.CAMERA_UNAVAILABLE, step + " interrupted");
        }
        if (failure.get() != null) throw new HardwareError(HardwareError.CAMERA_UNAVAILABLE, step + ": " + failure.get());
    }

    private static HardwareError unavailable(Exception error) {
        if (error instanceof HardwareError) return (HardwareError) error;
        if (error instanceof SecurityException) return new HardwareError(HardwareError.PERMISSION_DENIED, "camera: " + error.getMessage());
        return new HardwareError(HardwareError.CAMERA_UNAVAILABLE, String.valueOf(error.getMessage()));
    }
}

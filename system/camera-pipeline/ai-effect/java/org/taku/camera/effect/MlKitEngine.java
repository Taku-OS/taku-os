// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.camera.effect;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.system.Os;
import android.util.Log;
import com.google.android.gms.tasks.Task;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.common.internal.MobileVisionBase;
import com.google.mlkit.vision.segmentation.Segmentation;
import com.google.mlkit.vision.segmentation.SegmentationMask;
import com.google.mlkit.vision.segmentation.Segmenter;
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.json.JSONObject;

/** Bundled ML Kit 16.0.0-beta6 STREAM_MODE/raw-mask implementation of Vela d075600.
 * Each result is composed with its own privately copied input. STREAM_MODE's internal
 * smoothing history is scoped to the caller's stream key; no application mask cache exists.
 */
public final class MlKitEngine implements FrameProcessor {
    private static final long MAX_HISTORY_GAP_MS = 1000;
    private final Object lock = new Object();
    // In the pinned SDK, SelfieSegmenterOptions (including executor identity) keys
    // a process-global strong LazyInstanceMap of MLTask/native graph resources.
    // One stable identity per reusable engine isolates stream histories without
    // adding a new cache entry on every reset. The service retains a bounded pool.
    private final ExecutorService inference = Executors.newSingleThreadExecutor(command -> {
        Thread thread = new Thread(command, "mlkit-portrait-inference");
        thread.setDaemon(true); return thread;
    });
    // Serial completion also protects engine-owned output while a callback copies it.
    private final ExecutorService completion = Executors.newSingleThreadExecutor(command -> {
        Thread thread = new Thread(command, "mlkit-portrait-result");
        thread.setDaemon(true); return thread;
    });
    private Segmenter segmenter;
    private Task<Void> detectorCloseTask;
    private boolean closed, detectorNeedsReset = true;
    private long streamKey, revision, lastTimestampMs = -1;
    private int rotation, width, height, deliveries;
    private Pending pending;
    private Background background = new Background(0xff2362b0, null);
    private Background rasterBackground;
    private Bitmap inputBitmap, outputBitmap, debugBitmap;
    private int[] sourcePixels, outputPixels, backgroundPixels, debugPixels;
    private float[] confidence;
    private byte[] quantized;
    private PortraitCompositor.SamplingPlan samplingPlan;
    private volatile String debugMaskPath;

    private static final class Background {
        final int color;
        final Bitmap image;
        Background(int color, Bitmap image) { this.color = color | 0xff000000; this.image = image; }
    }

    private static final class Pending {
        final long timestampMs, startedNs, revision, streamKey;
        final int rotation;
        final Callback callback;
        final Background background;
        final Bitmap input;
        final Segmenter detector;
        Pending(long timestamp, long started, long revision, long streamKey, int rotation,
                Callback callback, Background background, Bitmap input, Segmenter detector) {
            timestampMs = timestamp; startedNs = started; this.revision = revision;
            this.streamKey = streamKey; this.rotation = rotation; this.callback = callback;
            this.background = background; this.input = input; this.detector = detector;
        }
    }

    public MlKitEngine(Context context) {
        MlKitRuntime.initialize(context);
    }

    /** Compatibility with the service's old constructor shape; ML Kit uses bundled APK assets. */
    public MlKitEngine(Context context, String unusedTasksModelPath) { this(context); }

    @Override public void reset(long key, int rotationDegrees) {
        PortraitCompositor.requireRotation(rotationDegrees);
        synchronized (lock) {
            if (closed) throw new IllegalStateException("engine closed");
            if (streamKey != key || rotation != rotationDegrees) {
                streamKey = key; rotation = rotationDegrees;
                revision++; detectorNeedsReset = true; lastTimestampMs = -1;
            }
        }
    }

    @Override public void setBackground(int argb, Bitmap image) {
        Bitmap copy = image == null ? null : image.copy(Bitmap.Config.ARGB_8888, false);
        if (image != null && copy == null) throw new IllegalArgumentException("background copy failed");
        synchronized (lock) {
            if (closed) { if (copy != null) copy.recycle(); throw new IllegalStateException("engine closed"); }
            background = new Background(argb, copy);
        }
    }

    /** Explicit private self-test only; default null never saves camera pixels or masks. */
    @Override public void setDebugMaskPath(String path) { debugMaskPath = path; }

    @Override public void process(Bitmap input, long timestampMs, Callback callback) {
        if (callback == null) throw new IllegalArgumentException("callback required");
        long started = System.nanoTime();
        Pending work = null;
        try {
            synchronized (lock) {
                if (closed) throw new IllegalStateException("engine closed");
                if (pending != null) throw new RejectedExecutionException("engine busy");
                if (input == null || input.isRecycled() || input.getConfig() != Bitmap.Config.ARGB_8888)
                    throw new IllegalArgumentException("ARGB_8888 input required");
                int w = input.getWidth(), h = input.getHeight();
                if (w < 1 || h < 1 || w > 1280 || h > 720)
                    throw new IllegalArgumentException("input dimensions exceed shared pool");
                if (timestampMs < 0 || timestampMs <= lastTimestampMs)
                    throw new IllegalArgumentException("non-increasing input timestamp");
                if (lastTimestampMs >= 0 && timestampMs - lastTimestampMs > MAX_HISTORY_GAP_MS) {
                    revision++; detectorNeedsReset = true;
                }
                if (w != width || h != height) {
                    // Do not recycle a prior callback's borrowed output on a size change.
                    width = w; height = h; revision++; detectorNeedsReset = true;
                    sourcePixels = new int[w * h]; outputPixels = new int[w * h];
                    inputBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    inputBitmap.setHasAlpha(false);
                    outputBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    outputBitmap.setHasAlpha(false);
                    backgroundPixels = null; rasterBackground = null;
                    debugBitmap = null; debugPixels = null;
                }
                if (detectorNeedsReset) {
                    closeDetectorForReset();
                    segmenter = Segmentation.getClient(new SelfieSegmenterOptions.Builder()
                            .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
                            .enableRawSizeMask().setExecutor(inference).build());
                    detectorNeedsReset = false;
                }
                input.getPixels(sourcePixels, 0, w, 0, 0, w, h);
                // InputImage may retain its Bitmap until Task completion; the HAL/input slot
                // is never passed to SDK and cannot be modified underneath inference.
                inputBitmap.setPixels(sourcePixels, 0, w, 0, 0, w, h);
                work = new Pending(timestampMs, started, revision, streamKey, rotation,
                        callback, background, inputBitmap, segmenter);
                pending = work; lastTimestampMs = timestampMs;
            }
            final Pending submitted = work;
            submitted.detector.process(InputImage.fromBitmap(submitted.input, submitted.rotation))
                    .addOnCompleteListener(completion, task -> onCompleted(submitted, task));
        } catch (Throwable error) {
            if (work == null) callback.onError(error);
            else completeFailure(work, error);
        }
    }

    private void closeDetectorForReset() throws Exception {
        if (segmenter == null) return;
        if (detectorCloseTask == null) {
            // close() only queues an unpin. Re-pinning the same cached MLTask before
            // that unpin completes would keep the old STREAM_MODE native history.
            // This public method on the exact locked SDK implementation completes
            // after pin count reaches zero and the native graph is released.
            if (!(segmenter instanceof MobileVisionBase<?>))
                throw new IllegalStateException("locked ML Kit close contract changed");
            detectorCloseTask = ((MobileVisionBase<?>) segmenter).closeWithTask();
        }
        // The isolated worker (or standalone app_process self-test) waits here;
        // HAL keeps its own deadline. The SDK executor is separate from result
        // delivery, so release never waits on this engine's callback lock. Avoid
        // Tasks.await's UI-main-thread guard: app_process self-tests have a main
        // Looper but no Activity, and release progresses on the SDK executor.
        // Preserve this exact task on timeout/failure so retry cannot bypass release.
        CountDownLatch released = new CountDownLatch(1);
        detectorCloseTask.addOnCompleteListener(Runnable::run, task -> released.countDown());
        if (!released.await(5, TimeUnit.SECONDS)) throw new TimeoutException("ML Kit graph release timeout");
        if (!detectorCloseTask.isSuccessful())
            throw new IllegalStateException("ML Kit graph release failed", detectorCloseTask.getException());
        segmenter = null; detectorCloseTask = null;
    }

    private void onCompleted(Pending work, Task<SegmentationMask> task) {
        if (!task.isSuccessful()) {
            Throwable error = task.getException();
            completeFailure(work, error == null ? new IllegalStateException("segmentation cancelled") : error);
            return;
        }
        Bitmap result = null;
        PortraitCompositor.Stats stats = null;
        Throwable failure = null;
        int mw = 0, mh = 0;
        long inferenceNs = System.nanoTime() - work.startedNs, compositeNs = 0;
        synchronized (lock) {
            if (pending != work) return;
            try {
                if (closed || revision != work.revision)
                    throw new IllegalStateException("stream/config reset during segmentation");
                SegmentationMask mask = task.getResult();
                mw = mask.getWidth(); mh = mask.getHeight();
                long count = (long) mw * mh;
                if (mw < 1 || mh < 1 || count > 4194304)
                    throw new IllegalStateException("invalid raw mask dimensions");
                ByteBuffer data = mask.getBuffer().duplicate().order(ByteOrder.nativeOrder());
                data.rewind();
                if (data.remaining() != count * 4)
                    throw new IllegalStateException("raw mask buffer size differs from dimensions");
                long compositeStarted = System.nanoTime();
                if (confidence == null || confidence.length != count) {
                    confidence = new float[(int) count]; quantized = new byte[(int) count];
                }
                data.asFloatBuffer().get(confidence);
                stats = PortraitCompositor.analyzeMask(confidence, mw, mh);
                PortraitCompositor.quantizeMask(confidence, quantized);
                ensureBackground(work.background);
                if (samplingPlan == null || !samplingPlan.matches(width, height, mw, mh, work.rotation))
                    samplingPlan = new PortraitCompositor.SamplingPlan(width, height, mw, mh, work.rotation);
                PortraitCompositor.compositeQuantized(sourcePixels, backgroundPixels,
                        work.background.color, quantized, samplingPlan, stats.personPresent, outputPixels);
                outputBitmap.setPixels(outputPixels, 0, width, 0, 0, width, height);
                compositeNs = System.nanoTime() - compositeStarted;
                if (debugMaskPath != null) saveDebugMask(debugMaskPath, mw, mh, work.rotation);
                logSegmentation(work, mw, mh, stats);
                result = outputBitmap;
            } catch (Throwable error) { failure = error; detectorNeedsReset = true; }
            pending = null; deliveries++;
        }
        // Release this engine before notifying the asynchronously dispatching service.
        // A new input may start while this output is copied, but the dedicated serial
        // completion executor prevents its result overwriting this output callback.
        try {
            if (failure != null) work.callback.onError(failure);
            else work.callback.onResult(result, mw, mh, inferenceNs, compositeNs,
                    stats.min, stats.max, stats.mean, stats.foregroundRatio, stats.backgroundRatio);
        } finally { deliveryFinished(); }
    }

    private void completeFailure(Pending work, Throwable failure) {
        synchronized (lock) {
            if (pending != work) return;
            pending = null; detectorNeedsReset = true; deliveries++;
        }
        try { work.callback.onError(failure); } finally { deliveryFinished(); }
    }

    private void ensureBackground(Background value) {
        if (rasterBackground == value) return;
        backgroundPixels = null;
        if (value.image != null) {
            Bitmap raster = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(raster); canvas.drawColor(value.color);
            float scale = Math.max((float) width / value.image.getWidth(), (float) height / value.image.getHeight());
            float w = value.image.getWidth() * scale, h = value.image.getHeight() * scale;
            canvas.drawBitmap(value.image, new Rect(0, 0, value.image.getWidth(), value.image.getHeight()),
                    new RectF((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2),
                    new Paint(Paint.FILTER_BITMAP_FLAG));
            backgroundPixels = new int[width * height];
            raster.getPixels(backgroundPixels, 0, width, 0, 0, width, height); raster.recycle();
        }
        rasterBackground = value;
    }

    private void saveDebugMask(String path, int mw, int mh, int rotation) throws Exception {
        File target = new File(path);
        if (target.getParentFile() == null || !target.getParentFile().isDirectory())
            throw new IllegalArgumentException("debug directory must exist");
        if (debugPixels == null) debugPixels = new int[width * height];
        if (debugBitmap == null) debugBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        for (int y = 0, i = 0; y < height; y++) for (int x = 0; x < width; x++, i++) {
            int gray = Math.round(PortraitCompositor.sampleMask(confidence, mw, mh, x, y,
                    width, height, rotation) * 255);
            debugPixels[i] = 0xff000000 | gray << 16 | gray << 8 | gray;
        }
        debugBitmap.setPixels(debugPixels, 0, width, 0, 0, width, height);
        try (FileOutputStream output = new FileOutputStream(target)) {
            Os.chmod(path, 0600);
            if (!debugBitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                throw new IllegalStateException("mask PNG write failed");
        }
    }

    private static void logSegmentation(Pending work, int mw, int mh, PortraitCompositor.Stats stats) {
        try {
            Log.i("TakuAiSegmentation", new JSONObject().put("event", "segmentation")
                    .put("engine", "mlkit").put("person_present", stats.personPresent)
                    .put("person_ratio", stats.personRatio).put("rotation", work.rotation)
                    .put("stream_key", work.streamKey).put("timestamp_ms", work.timestampMs)
                    .put("raw_mask_width", mw).put("raw_mask_height", mh)
                    .put("alpha_curve", "vela-luminance8-linear-smoothstep-0.25-0.8").toString());
        } catch (Exception ignored) { }
    }

    private void deliveryFinished() {
        synchronized (lock) {
            deliveries--;
            if (closed && pending == null && deliveries == 0) releaseClosedResources();
        }
    }

    private void releaseClosedResources() {
        if (segmenter != null) { segmenter.close(); segmenter = null; }
        if (inputBitmap != null) { inputBitmap.recycle(); inputBitmap = null; }
        if (outputBitmap != null) { outputBitmap.recycle(); outputBitmap = null; }
        if (debugBitmap != null) { debugBitmap.recycle(); debugBitmap = null; }
        sourcePixels = outputPixels = backgroundPixels = debugPixels = null;
        confidence = null; quantized = null; samplingPlan = null; background = null; rasterBackground = null;
        completion.shutdown();
        inference.shutdown();
    }

    @Override public void close() {
        synchronized (lock) {
            if (closed) return;
            closed = true; revision++;
            // A pending SDK task still owns the private input Bitmap. Its completion
            // reports an error and releases resources; never recycle it on a HAL timeout.
            if (pending == null && deliveries == 0) releaseClosedResources();
        }
    }
}

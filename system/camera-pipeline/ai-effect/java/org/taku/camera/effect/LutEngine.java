// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.camera.effect;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import org.taku.camera.lut.CubeLut;
import org.taku.camera.lut.NativeLut;
import org.taku.camera.lut.NativeCrt;
import org.taku.camera.lut.CrtProfile;
import org.taku.camera.lut.FilmPreset;
import org.taku.camera.lut.NativeFilm;
import java.util.function.LongSupplier;

/** Synchronous native LUT pass, preserving raw frame dimensions and orientation.
 * One frame owns the buffers until its callback returns, including reentrant calls.
 */
public final class LutEngine implements FrameProcessor {
    /** A frame that expired between stages must never be delivered as output. */
    public static final class DeadlineExpired extends RuntimeException {
        private static final long serialVersionUID = 1L;
        public final String stage;
        private DeadlineExpired(String stage) {
            super("Frame deadline expired: " + stage, null, false, false);
            this.stage = stage;
        }
    }
    private static final long NO_DEADLINE = Long.MAX_VALUE;
    private static final LongSupplier MONOTONIC_CLOCK = System::nanoTime;
    private static final DeadlineExpired BEFORE_INPUT_COPY = new DeadlineExpired("before-input-copy");
    private static final DeadlineExpired AFTER_INPUT_COPY = new DeadlineExpired("after-input-copy");
    private static final DeadlineExpired AFTER_LUT = new DeadlineExpired("after-lut");
    private static final DeadlineExpired BEFORE_OUTPUT_COPY = new DeadlineExpired("before-output-copy");
    private static final DeadlineExpired BEFORE_DELIVERY = new DeadlineExpired("before-delivery");
    /** Optional clocks supplied by a diagnostic harness; normal frame processing leaves this unset. */
    public interface DiagnosticsClock {
        long wallTimeNanos();
        long threadCpuTimeNanos();
    }
    public static final int LEGACY_DIAGNOSTIC_FIELDS = 28;
    public static final int POOL_DIAGNOSTIC_FIELDS = NativeLut.POOL_DIAGNOSTIC_FIELDS;
    public static final int FILM_POOL_DIAGNOSTIC_OFFSET = LEGACY_DIAGNOSTIC_FIELDS;
    public static final int LUT_POOL_DIAGNOSTIC_OFFSET = FILM_POOL_DIAGNOSTIC_OFFSET + POOL_DIAGNOSTIC_FIELDS;
    /** The original 76 entries retain their names and positions. */
    public static final int FILM_SCHEDULING_DIAGNOSTIC_OFFSET = LUT_POOL_DIAGNOSTIC_OFFSET + POOL_DIAGNOSTIC_FIELDS;
    public static final int FILM_SCHEDULING_DIAGNOSTIC_FIELDS = NativeFilm.SCHEDULING_DIAGNOSTIC_FIELDS;
    public static final int DIAGNOSTIC_FIELDS = FILM_SCHEDULING_DIAGNOSTIC_OFFSET + FILM_SCHEDULING_DIAGNOSTIC_FIELDS;
    private static final String[] DIAGNOSTIC_NAMES = {"lockWallNs","lockCpuNs","copyInWallNs","copyInCpuNs",
        "lutWallNs","lutCpuNs","filmWallNs","filmCpuNs","copyOutWallNs","copyOutCpuNs",
        "callbackWallNs","callbackCpuNs","totalWallNs","totalCpuNs","filmJniPinWallNs","filmJniPinCpuNs",
        "filmJniCoreWallNs","filmJniCoreCpuNs","filmJniReleaseWallNs","filmJniReleaseCpuNs","filmJniCopyMask",
        "lutJniPinWallNs","lutJniPinCpuNs","lutJniCoreWallNs","lutJniCoreCpuNs",
        "lutJniReleaseWallNs","lutJniReleaseCpuNs","lutJniCopyMask",
        "filmPoolMode","filmPoolReason","filmPoolCallerWorkWallNs",
        "filmPoolCallerWorkCpuNs","filmPoolWorker0StartDelayWallNs","filmPoolWorker0WorkWallNs",
        "filmPoolWorker0WorkCpuNs","filmPoolWorker1StartDelayWallNs","filmPoolWorker1WorkWallNs",
        "filmPoolWorker1WorkCpuNs","filmPoolReclaimLockWallNs","filmPoolReclaimLockCpuNs",
        "filmPoolConditionWaitWallNs","filmPoolConditionWaitCpuNs","filmPoolJoinWallNs",
        "filmPoolJoinCpuNs","filmPoolDispatchWallNs","filmPoolRerenderWallNs",
        "filmPoolRerenderCpuNs","filmPoolWorkerCount","filmPoolPublishLockWallNs",
        "filmPoolPublishLockCpuNs","filmPoolTotalWallNs","filmPoolTotalCpuNs",
        "lutPoolMode","lutPoolReason","lutPoolCallerWorkWallNs",
        "lutPoolCallerWorkCpuNs","lutPoolWorker0StartDelayWallNs","lutPoolWorker0WorkWallNs",
        "lutPoolWorker0WorkCpuNs","lutPoolWorker1StartDelayWallNs","lutPoolWorker1WorkWallNs",
        "lutPoolWorker1WorkCpuNs","lutPoolReclaimLockWallNs","lutPoolReclaimLockCpuNs",
        "lutPoolConditionWaitWallNs","lutPoolConditionWaitCpuNs","lutPoolJoinWallNs",
        "lutPoolJoinCpuNs","lutPoolDispatchWallNs","lutPoolRerenderWallNs",
        "lutPoolRerenderCpuNs","lutPoolWorkerCount","lutPoolPublishLockWallNs",
        "lutPoolPublishLockCpuNs","lutPoolTotalWallNs","lutPoolTotalCpuNs",
        "filmScheduleValid","filmScheduleBeforeErrno","filmScheduleAfterErrno",
        "filmCallerVoluntarySwitches","filmCallerInvoluntarySwitches","filmCallerMinorFaults","filmCallerMajorFaults"};
    private static final int MAX_WIDTH = 1280;
    private static final int MAX_HEIGHT = 960;
    private final Object lock = new Object();
    private final LongSupplier deadlineClock;
    private float intensity;
    private CrtProfile effects = CrtProfile.OFF;
    private FilmPreset preset;
    private CubeLut lut;
    private float[] cubeSamples;
    private final int size;
    private boolean closed, pending;
    private int width, height, rotation;
    private int[] sourcePixels, outputPixels, spatialPixels;
    private Bitmap outputBitmap;
    private Canvas outputCanvas;
    private long streamKey = Long.MIN_VALUE, lastTimestampMs = -1;
    private volatile DiagnosticsClock diagnosticsClock;
    private final long[] diagnostics = new long[DIAGNOSTIC_FIELDS], nativeFilmDiagnostics = new long[NativeFilm.EXTENDED_DIAGNOSTIC_FIELDS],
        nativeLutDiagnostics = new long[NativeLut.DIAGNOSTIC_FIELDS];

    public static String[] diagnosticNames() { return DIAGNOSTIC_NAMES.clone(); }

    /** Retain the legacy JNI positions and append each pool block without per-frame allocation. */
    private void copyNativeDiagnostics(long[] source, int legacyOffset, int poolOffset) {
        System.arraycopy(source, 0, diagnostics, legacyOffset, NativeLut.LEGACY_DIAGNOSTIC_FIELDS);
        System.arraycopy(source, NativeLut.LEGACY_DIAGNOSTIC_FIELDS, diagnostics, poolOffset, POOL_DIAGNOSTIC_FIELDS);
    }

    private void clearDiagnostics() {
        java.util.Arrays.fill(diagnostics, 0);
        java.util.Arrays.fill(diagnostics, FILM_SCHEDULING_DIAGNOSTIC_OFFSET + 3, DIAGNOSTIC_FIELDS, -1);
    }

    /** Configure only between deliveries. No per-frame arrays, maps or logging are created. */
    public void setDiagnosticsClock(DiagnosticsClock clock) {
        synchronized (lock) {
            if (closed) throw new IllegalStateException("engine closed");
            if (pending) throw new IllegalStateException("engine busy");
            diagnosticsClock = clock;
            clearDiagnostics();
        }
    }

    /** Copy the completed frame's metrics into a caller-owned retained buffer. */
    public void getDiagnostics(long[] destination) {
        if (destination == null || destination.length != DIAGNOSTIC_FIELDS
                && destination.length != FILM_SCHEDULING_DIAGNOSTIC_OFFSET)
            throw new IllegalArgumentException("diagnostic buffer size");
        synchronized (lock) {
            if (pending) throw new IllegalStateException("engine busy");
            if (diagnosticsClock == null) throw new IllegalStateException("diagnostics disabled");
            System.arraycopy(diagnostics, 0, destination, 0, destination.length);
        }
    }

    private void diagnosticStart(DiagnosticsClock clock, int offset) {
        if (clock != null) {
            diagnostics[offset] = clock.wallTimeNanos();
            diagnostics[offset + 1] = clock.threadCpuTimeNanos();
        }
    }

    private void diagnosticEnd(DiagnosticsClock clock, int offset) {
        if (clock != null) {
            // Keep the CPU interval inside the wall interval, including any
            // interruption between the two non-atomic clock reads.
            diagnostics[offset + 1] = clock.threadCpuTimeNanos() - diagnostics[offset + 1];
            diagnostics[offset] = clock.wallTimeNanos() - diagnostics[offset];
        }
    }

    public LutEngine(CubeLut lut, float intensity) {
        this(lut, intensity, MONOTONIC_CLOCK);
    }

    /** Package-local clock seam for deterministic stage-boundary tests. */
    LutEngine(CubeLut lut, float intensity, LongSupplier deadlineClock) {
        if (lut == null) throw new IllegalArgumentException("lut required");
        if (deadlineClock == null) throw new IllegalArgumentException("deadline clock required");
        if (!Float.isFinite(intensity) || intensity < 0f || intensity > 1f)
            throw new IllegalArgumentException("intensity must be finite and 0...1");
        NativeLut.requireAvailable();
        this.deadlineClock = deadlineClock;
        this.lut = lut;
        size = lut.size();
        cubeSamples = lut.samplesForEngine();
        this.intensity = intensity;
    }

    public String title() {
        synchronized (lock) {
            if (closed) throw new IllegalStateException("engine closed");
            return lut.title();
        }
    }

    /** Updating mix never invalidates or reallocates the retained pixel buffers. */
    public void setIntensity(float value) {
        if (!Float.isFinite(value) || value < 0f || value > 1f)
            throw new IllegalArgumentException("intensity must be finite and 0...1");
        synchronized (lock) {
            if (closed) throw new IllegalStateException("engine closed");
            intensity = value;
        }
    }

    public boolean matchesDimensions(int w, int h) {
        synchronized (lock) { return !closed && outputBitmap != null && width == w && height == h; }
    }

    /** The config loader validated this immutable profile before publication. */
    public void setEffects(CrtProfile next) {
        if (next == null) throw new IllegalArgumentException("effects required");
        synchronized (lock) {
            if (closed) throw new IllegalStateException("engine closed");
            if (pending) throw new IllegalStateException("engine busy");
            effects = next;
        }
    }

    /** Immutable, fully validated film look; null retains the legacy LUT/CRT path. */
    public void setPreset(FilmPreset next) {
        synchronized (lock) {
            if (closed) throw new IllegalStateException("engine closed");
            if (pending) throw new IllegalStateException("engine busy");
            preset = next;
        }
    }

    /** Allocate/page-in before READY, outside a captured frame's deadline. */
    public void prepare(int w, int h) {
        synchronized (lock) {
            if (closed) throw new IllegalStateException("engine closed");
            if (pending) throw new IllegalStateException("engine busy");
            requireDimensions(w, h);
            ensureBuffers(w, h);
            NativeFilm.prepareWorkers();
        }
    }

    private static void requireDimensions(int w, int h) {
        if (w < 1 || h < 1 || w > MAX_WIDTH || h > MAX_HEIGHT)
            throw new IllegalArgumentException("input dimensions exceed shared pool");
    }

    private void ensureBuffers(int w, int h) {
        if (w == width && h == height) return;
        int[] source = new int[w * h], output = new int[w * h], spatial = new int[w * h];
        Bitmap next = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        next.setHasAlpha(false);
        Canvas nextCanvas = new Canvas(next);
        // Camera dimensions are pixels; bitmap density must never scale a copy.
        nextCanvas.setDensity(Bitmap.DENSITY_NONE);
        if (outputCanvas != null) outputCanvas.setBitmap(null);
        if (outputBitmap != null) outputBitmap.recycle();
        outputBitmap = next; outputCanvas = nextCanvas;
        sourcePixels = source; outputPixels = output; spatialPixels = spatial;
        width = w; height = h;
    }

    /** Replace a same-sized look only between deliveries. */
    public void setLut(CubeLut next) {
        if (next == null) throw new IllegalArgumentException("lut required");
        synchronized (lock) {
            if (closed) throw new IllegalStateException("engine closed");
            if (pending) throw new IllegalStateException("engine busy");
            if (next.size() != size) throw new IllegalArgumentException("cube size must stay " + size);
            lut = next;
            cubeSamples = next.samplesForEngine();
        }
    }

    @Override public void process(Bitmap input, long timestampMs, Callback callback) {
        process(input, timestampMs, NO_DEADLINE, callback);
    }

    private void requireBeforeDeadline(long deadlineNs, DeadlineExpired expired) {
        if (deadlineNs != NO_DEADLINE && deadlineClock.getAsLong() >= deadlineNs) throw expired;
    }

    /** Cooperative stage boundaries, using an absolute System.nanoTime deadline.
     * An in-flight native pass retains ownership until it returns; no JNI work is interrupted.
     */
    public void process(Bitmap input, long timestampMs, long deadlineNs, Callback callback) {
        if (callback == null) throw new IllegalArgumentException("callback required");
        long startedNs = System.nanoTime();
        DiagnosticsClock clock = diagnosticsClock;
        long diagnosticWallStart = clock == null ? 0 : clock.wallTimeNanos();
        long diagnosticCpuStart = clock == null ? 0 : clock.threadCpuTimeNanos();
        Bitmap result = null;
        Throwable failure = null;
        boolean ownsPending = false;
        try {
            synchronized (lock) {
                long acquiredCpu = clock == null ? 0 : clock.threadCpuTimeNanos();
                long acquiredWall = clock == null ? 0 : clock.wallTimeNanos();
                if (closed) throw new IllegalStateException("engine closed");
                if (pending) throw new IllegalStateException("engine busy");
                if (input == null || input.isRecycled() || input.getConfig() != Bitmap.Config.ARGB_8888)
                    throw new IllegalArgumentException("ARGB_8888 input required");
                int w = input.getWidth(), h = input.getHeight();
                requireDimensions(w, h);
                if (timestampMs < 0 || timestampMs <= lastTimestampMs)
                    throw new IllegalArgumentException("non-increasing input timestamp");
                // No prior callback can still borrow this output: pending
                // remains true throughout delivery, including reentrant calls.
                pending = true; ownsPending = true;
                if (clock != null) {
                    clearDiagnostics();
                    diagnostics[0] = acquiredWall - diagnosticWallStart;
                    diagnostics[1] = acquiredCpu - diagnosticCpuStart;
                }
                requireBeforeDeadline(deadlineNs, BEFORE_INPUT_COPY);
                ensureBuffers(w, h);
                lastTimestampMs = timestampMs;
                float mix = intensity;
                if (mix == 0f && !input.hasAlpha()) {
                    // Preserve the independent output: cloud composition may mutate it
                    // during the callback without touching this frame's local input.
                    requireBeforeDeadline(deadlineNs, BEFORE_OUTPUT_COPY);
                    diagnosticStart(clock, 8);
                    outputCanvas.drawBitmap(input, 0f, 0f, null);
                    diagnosticEnd(clock, 8);
                } else {
                    diagnosticStart(clock, 2);
                    input.getPixels(sourcePixels, 0, width, 0, 0, width, height);
                    diagnosticEnd(clock, 2);
                    requireBeforeDeadline(deadlineNs, AFTER_INPUT_COPY);
                    int[] pixels = outputPixels;
                    if (preset != null && mix > 0f) {
                        diagnosticStart(clock, 4);
                        if (clock == null) NativeLut.applyRaw(cubeSamples, size, sourcePixels, outputPixels, 1f);
                        else {
                            NativeLut.applyRaw(cubeSamples, size, sourcePixels, outputPixels, 1f, nativeLutDiagnostics);
                            copyNativeDiagnostics(nativeLutDiagnostics, 21, LUT_POOL_DIAGNOSTIC_OFFSET);
                        }
                        diagnosticEnd(clock, 4);
                        requireBeforeDeadline(deadlineNs, AFTER_LUT);
                        diagnosticStart(clock, 6);
                        if (clock == null) NativeFilm.apply(sourcePixels, outputPixels, spatialPixels, width, height,
                                rotation, preset, mix, timestampMs);
                        else {
                            NativeFilm.apply(sourcePixels, outputPixels, spatialPixels, width, height,
                                rotation, preset, mix, timestampMs, System.currentTimeMillis(), nativeFilmDiagnostics);
                            copyNativeDiagnostics(nativeFilmDiagnostics, 14, FILM_POOL_DIAGNOSTIC_OFFSET);
                            System.arraycopy(nativeFilmDiagnostics, NativeFilm.SCHEDULING_DIAGNOSTIC_OFFSET, diagnostics,
                                    FILM_SCHEDULING_DIAGNOSTIC_OFFSET, FILM_SCHEDULING_DIAGNOSTIC_FIELDS);
                        }
                        diagnosticEnd(clock, 6);
                        pixels = spatialPixels;
                    } else if (effects.active() && mix > 0f) {
                        diagnosticStart(clock, 4);
                        if (clock == null) NativeLut.applyRaw(cubeSamples, size, sourcePixels, outputPixels, 1f);
                        else {
                            NativeLut.applyRaw(cubeSamples, size, sourcePixels, outputPixels, 1f, nativeLutDiagnostics);
                            copyNativeDiagnostics(nativeLutDiagnostics, 21, LUT_POOL_DIAGNOSTIC_OFFSET);
                        }
                        diagnosticEnd(clock, 4);
                        requireBeforeDeadline(deadlineNs, AFTER_LUT);
                        diagnosticStart(clock, 6);
                        NativeCrt.apply(sourcePixels, outputPixels, spatialPixels, width, height,
                            rotation, effects, mix, timestampMs);
                        diagnosticEnd(clock, 6);
                        pixels = spatialPixels;
                    } else {
                        diagnosticStart(clock, 4);
                        if (clock == null) NativeLut.applyRaw(cubeSamples, size, sourcePixels, outputPixels, mix);
                        else {
                            NativeLut.applyRaw(cubeSamples, size, sourcePixels, outputPixels, mix, nativeLutDiagnostics);
                            copyNativeDiagnostics(nativeLutDiagnostics, 21, LUT_POOL_DIAGNOSTIC_OFFSET);
                        }
                        diagnosticEnd(clock, 4);
                        requireBeforeDeadline(deadlineNs, AFTER_LUT);
                    }
                    requireBeforeDeadline(deadlineNs, BEFORE_OUTPUT_COPY);
                    diagnosticStart(clock, 8);
                    outputBitmap.setPixels(pixels, 0, width, 0, 0, width, height);
                    diagnosticEnd(clock, 8);
                }
                requireBeforeDeadline(deadlineNs, BEFORE_DELIVERY);
                result = outputBitmap;
            }
        } catch (Throwable error) { failure = error; }
        if (ownsPending) diagnosticStart(clock, 10);
        try {
            if (failure != null) callback.onError(failure);
            else callback.onResult(result, 0, 0, 0L, System.nanoTime() - startedNs,
                    0f, 1f, 0f, 0f, 0f);
        } finally {
            // A rejected nested/concurrent call never clears another frame's ownership.
            if (ownsPending) synchronized (lock) {
                diagnosticEnd(clock, 10);
                pending = false;
                if (closed) releaseBuffers();
                if (clock != null) {
                    diagnostics[13] = clock.threadCpuTimeNanos() - diagnosticCpuStart;
                    diagnostics[12] = clock.wallTimeNanos() - diagnosticWallStart;
                }
            }
        }
    }

    /** An unchanged stream key preserves the timestamp guard on every frame. */
    @Override public void reset(long key, int rotationDegrees) {
        if (rotationDegrees != 0 && rotationDegrees != 90 && rotationDegrees != 180 && rotationDegrees != 270)
            throw new IllegalArgumentException("rotation must be 0/90/180/270");
        synchronized (lock) {
            if (closed) throw new IllegalStateException("engine closed");
            if (streamKey == key && rotation == rotationDegrees) return;
            if (pending) throw new IllegalStateException("engine busy");
            streamKey = key; rotation = rotationDegrees; lastTimestampMs = -1;
        }
    }

    @Override public void setBackground(int argb, Bitmap backgroundOrNull) { }
    @Override public void setDebugMaskPath(String path) { }

    private void releaseBuffers() {
        if (outputCanvas != null) { outputCanvas.setBitmap(null); outputCanvas = null; }
        if (outputBitmap != null) { outputBitmap.recycle(); outputBitmap = null; }
        sourcePixels = outputPixels = spatialPixels = null;
        cubeSamples = null; lut = null;
        preset = null;
    }

    @Override public void close() {
        synchronized (lock) {
            closed = true;
            // A callback may close its own engine and still copy its borrowed output.
            if (!pending) releaseBuffers();
        }
    }
}

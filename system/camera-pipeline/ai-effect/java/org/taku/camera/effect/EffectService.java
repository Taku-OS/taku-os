// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.camera.effect;

import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.os.Binder;
import android.os.Debug;
import android.os.IBinder;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.SharedMemory;
import android.os.SystemClock;
import android.util.Log;
import java.io.File;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;
import org.json.JSONArray;
import org.taku.camera.lut.CrtProfile;
import org.taku.camera.lut.FilmPreset;
import org.taku.camera.lut.NativeFilm;

/** Development-emulator-only isolated Android process; never loads model code in HAL.
 * Launch explicitly with app_process as UID 0 in the dedicated enforcing
 * taku_camera_effect SELinux domain. This is a P0
 * transport/engine harness, not a production system-service permission policy.
 * No socket, network API, or default camera-frame recording is used.
 */
public final class EffectService extends Binder {
    private static EffectBridgeProfile bridgeProfile = EffectBridgeProfile.select("");
    static final String BRIDGE = "org.taku.camera.effect.IBridge";
    static final String PROCESSOR = "org.taku.camera.effect.IProcessor";
    static final int CAPACITY = 1280 * 960 * 4;
    static final int SLOTS = 3, POOL_BYTES = SLOTS * CAPACITY * 2;
    private static final LutEngine.DiagnosticsClock TIMING_CLOCK = new LutEngine.DiagnosticsClock() {
        @Override public long wallTimeNanos() { return System.nanoTime(); }
        @Override public long threadCpuTimeNanos() { return Debug.threadCpuTimeNanos(); }
    };
    private static final String[] LUT_DIAGNOSTIC_NAMES = LutEngine.diagnosticNames();
    private final long[] lutDiagnosticScratch = new long[LutEngine.DIAGNOSTIC_FIELDS];
    final long epoch = (System.nanoTime() & Long.MAX_VALUE) | 1;
    final IBinder bridge;
    final SharedMemory pool;
    final ByteBuffer memory;
    // A video stream owns its ML Kit temporal state. Preview and analysis buffers
    // must not alternate through one detector's history.
    final LinkedHashMap<String, StreamEngine> engines = new LinkedHashMap<>(4, 0.75f, true);
    final ArrayDeque<FrameProcessor> idleProcessors = new ArrayDeque<>();
    final ArrayDeque<LutEngine> idleLutProcessors = new ArrayDeque<>();
    long nextStreamKey;
    final Context context;
    final String modelPath;
    final File configFile;
    final CloudFrameRelay cloudRelay;
    final AtomicBoolean[] occupied = {new AtomicBoolean(), new AtomicBoolean(), new AtomicBoolean()};
    final Bitmap[] inputs = new Bitmap[SLOTS];
    final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(SLOTS), command -> new Thread(command, "effect-frame"));
    volatile boolean closing;
    long lastTimestamp;
    long configModified = Long.MIN_VALUE;
    volatile long configGeneration = Long.MIN_VALUE;
    volatile Config config;
    volatile PreparedConfiguration preparedConfiguration;
    Config stagedConfig;
    String loadedConfigDigest = "", stagedConfigDigest = "";
    final java.util.concurrent.ScheduledExecutorService configLoader =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(command -> {
                Thread thread = new Thread(command, "effect-config-loader"); thread.setDaemon(true); return thread;
            });

    private EffectService(Context context, String model, String configPath, IBinder endpoint) throws Exception {
        attachInterface(null, PROCESSOR);
        bridge = endpoint;
        configFile = new File(configPath);
        this.context = context;
        modelPath = model;
        preloadConfiguration(configFile, false);
        configuration(-1); // No configuration I/O or LUT parsing runs in frame work.
        cloudRelay = new CloudFrameRelay(configFile.getParentFile(), bridgeProfile.framework);
        // Prepare on the same display-priority worker that owns frame work. Native
        // pthread workers inherit its nice value when the shared pool is created.
        int[] frameWorker = prepareFrameWorker();
        pool = SharedMemory.create("taku-camera-effect-v2", POOL_BYTES);
        memory = pool.mapReadWrite();
        bridge.linkToDeath(() -> {
            closing = true;
            worker.shutdownNow();
            Log.e("TakuAiService", "Provider disconnected; no automatic camera restart");
            System.exit(2);
        }, 0);
        Parcel request = Parcel.obtain(), reply = Parcel.obtain();
        try {
            request.writeInterfaceToken(BRIDGE);
            request.writeInt(2); // v2 adds the ordinary camera's 1280x960 still layout.
            request.writeLong(epoch);
            request.writeStrongBinder(this);
            request.writeInt(POOL_BYTES);
            // NDK ParcelFileDescriptor is a nullable typed PFD, not SharedMemory's
            // bare descriptor. Preserve both the presence and communication-FD tags.
            Parcel memoryParcel = Parcel.obtain();
            try {
                pool.writeToParcel(memoryParcel, 0); memoryParcel.setDataPosition(0);
                try (ParcelFileDescriptor descriptor = memoryParcel.readFileDescriptor()) {
                    request.writeTypedObject(descriptor, 0);
                }
            } finally { memoryParcel.recycle(); }
            if (!bridge.transact(1, request, reply, 0)) throw new IllegalStateException("HAL attach transaction rejected");
            int attachStatus = reply.readInt();
            if (attachStatus != 0) throw new IllegalStateException("HAL rejected shared-pool attachment status=" + attachStatus);
        } finally { request.recycle(); reply.recycle(); }
        Runtime.getRuntime().addShutdownHook(new Thread(this::detach, "effect-detach"));
        configLoader.scheduleWithFixedDelay(() -> {
            if (closing) return;
            // Apply priority inside the scheduled Future, not its thread factory:
            // failure completes that Future exceptionally before any preparation.
            requirePreparationPriority();
            try { preloadConfiguration(new File(configFile.getPath() + ".new"), true); }
            catch (Exception error) { Log.w("TakuAiService", "Configuration candidate rejected: " + error.getClass().getSimpleName()); }
            try {
                preloadConfiguration(configFile, false);
                PreparedConfiguration prepared = preparedConfiguration;
                if (prepared != null && "exit".equals(prepared.config.fault)) { detach(); System.exit(0); }
            } catch (Exception error) { Log.w("TakuAiService", "Configuration load rejected: " + error.getClass().getSimpleName()); }
        }, 100, 100, TimeUnit.MILLISECONDS);
        int filmWorkerCount = NativeFilm.preparedWorkerCount();
        Log.i("TakuAiService", "READY engine=" + engineName(config) + " compositor=" + compositorName(config) +
                " mode=" + config.mode + " intensity=" + config.intensity + " native=" + "lut".equals(config.mode) +
                " lut_sha256=" + config.asset.lutSha256 + " recipe_sha256=" + config.asset.recipeSha256 +
                " builder_version=" + config.asset.builderVersion +
                " preset_sha256=" + (config.preset == null ? "" : config.preset.sha256) +
                " preset_id=" + (config.preset == null ? "" : config.preset.id) +
                " poolPrepared=" + (filmWorkerCount == 2) + " workerCount=" + filmWorkerCount +
                " frameTid=" + frameWorker[0] + " frameNice=" + frameWorker[1] +
                " epoch=" + epoch + " slots=3 bytes=" + POOL_BYTES +
                " uid=" + android.os.Process.myUid() + " developmentEnforcingHarness=true");
    }

    private static void requireFramePriority() {
        int tid = android.os.Process.myTid();
        int target = android.os.Process.THREAD_PRIORITY_DISPLAY;
        // Only the dedicated frame worker calls this; preserve an already more
        // urgent nice value and verify the existing Android allowance took effect.
        if (android.os.Process.getThreadPriority(tid) > target)
            android.os.Process.setThreadPriority(target);
        if (android.os.Process.getThreadPriority(tid) > target)
            throw new IllegalStateException("Frame processing priority not applied");
    }

    private int[] prepareFrameWorker() throws Exception {
        Future<int[]> prepared = null;
        boolean ready = false;
        try {
            prepared = worker.submit(() -> {
                // Run inside the Future: a denied priority completes exceptionally,
                // rather than killing a thread factory and stranding this startup.
                requireFramePriority();
                if ("lut".equals(config.mode)) prepareLutPool();
                return new int[]{android.os.Process.myTid(),
                        android.os.Process.getThreadPriority(android.os.Process.myTid())};
            });
            int[] result = prepared.get(5, TimeUnit.SECONDS);
            ready = true;
            return result;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw error;
        } finally {
            if (!ready) {
                if (prepared != null) prepared.cancel(true);
                worker.shutdownNow();
                configLoader.shutdownNow();
                cloudRelay.close();
            }
        }
    }

    private static void requirePreparationPriority() {
        int tid = android.os.Process.myTid();
        int target = android.os.Process.THREAD_PRIORITY_BACKGROUND - 1;
        // Keep an already lower-priority thread unchanged. +9 avoids Android's
        // >=+10 task-profile branch; these dedicated threads are never restored.
        if (android.os.Process.getThreadPriority(tid) < target)
            android.os.Process.setThreadPriority(target);
        if (android.os.Process.getThreadPriority(tid) < target)
            throw new IllegalStateException("Configuration preparation priority not applied");
    }

    private void prepareLutPool() {
        // Retain the common preview/video/still buffers through ON/intensity
        // changes. First-photo allocation must not consume a captured deadline.
        int[][] sizes = {{640, 480}, {1280, 720}, {1280, 960}};
        for (int i = 0; i < SLOTS; i++) {
            LutEngine processor = new LutEngine(config.asset.cube, config.intensity);
            processor.setEffects(config.effects);
            processor.setPreset(config.preset);
            processor.setDiagnosticsClock(config.diagnosticTiming ? TIMING_CLOCK : null);
            processor.prepare(sizes[i][0], sizes[i][1]);
            idleLutProcessors.addLast(processor);
            inputs[i] = Bitmap.createBitmap(1280, 960, Bitmap.Config.ARGB_8888);
            inputs[i].setHasAlpha(false);
        }
    }

    private void detach() {
        closing = true;
        // Detached pools are never reused by a different connection. In-flight
        // Tasks own their Bitmap, never a mapper/native camera buffer pointer.
        Parcel request = Parcel.obtain(), reply = Parcel.obtain();
        try {
            request.writeInterfaceToken(BRIDGE); request.writeLong(epoch);
            bridge.transact(4, request, reply, 0);
        } catch (Exception ignored) { } finally { request.recycle(); reply.recycle(); }
        worker.shutdownNow();
        configLoader.shutdownNow();
        cloudRelay.close();
    }

    @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
        if (code == INTERFACE_TRANSACTION) { reply.writeString(PROCESSOR); return true; }
        if (code != 1) return false;
        // Legacy provider is AID_SYSTEM; the build-selected Pixel endpoint is
        // cameraserver (1047). An app cannot choose a different callback UID.
        if (Binder.getCallingUid() != bridgeProfile.callerUid) throw new SecurityException("Camera bridge UID required");
        data.enforceInterface(PROCESSOR);
        Frame frame = new Frame(data);
        if (frame.epoch != epoch || frame.slot < 0 || frame.slot >= SLOTS ||
                frame.format != 1 || frame.width < 1 || frame.height < 1 ||
                frame.width > 1280 || frame.height > 960 ||
                frame.stride != frame.width * 4 || frame.rotation != 0 || frame.mirror != 0 ||
                frame.width * (long) frame.height * 4 > CAPACITY || closing) return true;
        if (!occupied[frame.slot].compareAndSet(false, true)) return true;
        try { worker.execute(() -> process(frame)); }
        catch (RuntimeException error) { finish(frame, 2); }
        return true;
    }

    private void preloadConfiguration(File source, boolean staged) throws Exception {
        if (staged && !source.exists()) return;
        PreparedConfiguration previous = preparedConfiguration;
        Config diagnosticConfig = previous != null ? previous.config : config;
        PreloadTiming timing = diagnosticConfig != null && diagnosticConfig.diagnosticTiming
                ? new PreloadTiming(staged, TIMING_CLOCK) : null;
        String digest = "";
        boolean changed = false;
        try {
        if (Files.isSymbolicLink(source.toPath()) || !Files.isRegularFile(source.toPath(), LinkOption.NOFOLLOW_LINKS))
            throw new IllegalArgumentException("regular configuration required");
        byte[] bytes;
        try (InputStream input = Files.newInputStream(source.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] block = new byte[4096]; int count;
            while ((count = input.read(block)) != -1) {
                if (output.size() + count > 65536) throw new IllegalArgumentException("configuration exceeds bound");
                output.write(block, 0, count);
            }
            bytes = output.toByteArray();
        }
        if (timing != null) timing.next(1);
        digest = LutAsset.sha256(bytes);
        if (digest.equals(staged ? stagedConfigDigest : loadedConfigDigest)) return;
        changed = true;
        // Record failed digests too: one invalid candidate must not cause a parse/log loop.
        Config next = stagedConfig != null && digest.equals(stagedConfig.configSha256) ? stagedConfig : null;
        boolean stagedCommit = !staged && next != null;
        if (staged) stagedConfigDigest = digest;
        else {
            loadedConfigDigest = digest;
            // A direct legacy writer still fails closed while its unprepared
            // bytes are parsed. A validated staged commit never invalidates
            // the old generation or reconstructs its already prepared assets.
            if (!stagedCommit) preparedConfiguration = null;
        }
        if (timing != null) timing.next(2);
        Properties properties = new Properties();
        properties.load(new ByteArrayInputStream(bytes));
        if (next == null) {
            if (timing != null) timing.next(3);
            next = new Config(properties, digest, timing);
        } else if (timing != null) timing.reusedStaged = true;
        if (staged) stagedConfig = next;
        else preparedConfiguration = new PreparedConfiguration(next, stagedCommit);
        if (timing != null) timing.next(5);
        File receipt = new File(configFile.getParentFile(), staged ? "config-prepared.sha256" : "config-loaded.sha256");
        File temporary = new File(receipt.getPath() + ".tmp");
        try {
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                output.write((digest + "\n").getBytes(StandardCharsets.US_ASCII));
            }
            if (!temporary.renameTo(receipt)) throw new IllegalStateException("configuration receipt publish failed");
            // New broker requests wait for this version-specific acknowledgement.
            // Older runtimes ignore unknown Properties; their ordinary SHA receipt
            // must never be mistaken for support of the spatial rendering contract.
            if (properties.containsKey(CrtProfile.CONFIG_KEY)) {
                File spatial = new File(configFile.getParentFile(), staged ? "config-crt-prepared.sha256" : "config-crt-loaded.sha256");
                File spatialTemporary = new File(spatial.getPath() + ".tmp");
                try (FileOutputStream output = new FileOutputStream(spatialTemporary)) {
                    output.write((digest + "\n").getBytes(StandardCharsets.US_ASCII));
                }
                if (!spatialTemporary.renameTo(spatial)) throw new IllegalStateException("CRT receipt publish failed");
            }
            // This proof is separate from ordinary/CRT loading: an older runtime
            // may acknowledge the same Properties bytes while ignoring film_preset.
            if (properties.containsKey(FilmPreset.CONFIG_KEY)) {
                File film = new File(configFile.getParentFile(), staged ? "config-preset-prepared.sha256" : "config-preset-loaded.sha256");
                File filmTemporary = new File(film.getPath() + ".tmp");
                try (FileOutputStream output = new FileOutputStream(filmTemporary)) {
                    output.write((digest + "\n").getBytes(StandardCharsets.US_ASCII));
                }
                if (!filmTemporary.renameTo(film)) throw new IllegalStateException("film preset receipt publish failed");
            }
        } catch (Exception failure) {
            // A transient receipt write failure can retry identical valid bytes.
            if (staged) stagedConfigDigest = ""; else loadedConfigDigest = "";
            throw failure;
        }
        // Keep a valid object across receipt-write retries, then retire the
        // staging cache so a later direct legacy write is not a staged commit.
        if (!staged && stagedCommit) stagedConfig = null;
        Log.i("TakuAiService", (staged ? "PREPARED" : "LOADED") + " config_sha256=" + digest +
                " lut_sha256=" + next.asset.lutSha256 + " recipe_sha256=" + next.asset.recipeSha256 +
                " builder_version=" + next.asset.builderVersion +
                " preset_sha256=" + (next.preset == null ? "" : next.preset.sha256));
        } catch (Exception | Error failure) {
            if (timing != null) timing.failure = failure.getClass().getSimpleName();
            throw failure;
        } finally {
            if (timing != null && (changed || !timing.failure.isEmpty())) timing.log(digest);
        }
    }

    /** Loader-only diagnostics: no per-frame clocks, file reads, or logging. */
    private static final class PreloadTiming {
        static final String[] NAMES = {"read", "hash", "properties", "config", "asset", "receipt"};
        final boolean staged;
        final LutEngine.DiagnosticsClock clock;
        final long[] values = new long[NAMES.length * 2];
        long wallStart, cpuStart;
        int phase;
        boolean reusedStaged;
        String failure = "";
        PreloadTiming(boolean staged, LutEngine.DiagnosticsClock clock) {
            this.staged = staged; this.clock = clock;
            wallStart = clock.wallTimeNanos(); cpuStart = clock.threadCpuTimeNanos();
        }
        void end() {
            values[phase * 2 + 1] = clock.threadCpuTimeNanos() - cpuStart;
            values[phase * 2] = clock.wallTimeNanos() - wallStart;
        }
        void next(int next) {
            end(); phase = next;
            wallStart = clock.wallTimeNanos(); cpuStart = clock.threadCpuTimeNanos();
        }
        void log(String digest) {
            end();
            StringBuilder row = new StringBuilder(512).append("{\"event\":\"configuration_load\",\"staged\":")
                    .append(staged).append(",\"config_sha256\":\"").append(digest)
                    .append("\",\"reused_staged\":").append(reusedStaged)
                    .append(",\"outcome\":\"").append(failure.isEmpty() ? (staged ? "prepared" : "loaded") : "rejected")
                    .append("\",\"failure_stage\":\"").append(failure.isEmpty() ? "" : NAMES[phase])
                    .append("\",\"failure_class\":\"").append(failure).append('"');
            for (int i = 0; i < NAMES.length; i++)
                row.append(",\"").append(NAMES[i]).append("WallNs\":").append(values[i * 2])
                        .append(",\"").append(NAMES[i]).append("CpuNs\":").append(values[i * 2 + 1]);
            Log.i("TakuAiService", row.append('}').toString());
        }
    }

    private static final class PreparedConfiguration {
        final Config config;
        final boolean stagedCommit;
        PreparedConfiguration(Config config, boolean stagedCommit) {
            this.config = config; this.stagedCommit = stagedCommit;
        }
    }

    private Config configuration(long generation) throws Exception {
        // The loader has already performed all file reads, hashing and cube parsing.
        // Direct legacy configuration writers take effect after that bounded poll.
        PreparedConfiguration prepared = preparedConfiguration;
        if (prepared == null) throw new IllegalStateException("configuration not preloaded");
        Config next = prepared.config;
        // The broker publishes LOADED before changing the HAL property serial.
        // Keep the old generation bound to its old look through that interval.
        if (config != null && prepared.stagedCommit && next != config && generation == configGeneration)
            return config;
        if (config == null || next != config || generation != configGeneration) {
            for (StreamEngine value : engines.values()) {
                value.processor.reset(++nextStreamKey, next.rotationFor(value.cameraId));
                if (value.processor instanceof LutEngine) idleLutProcessors.addLast((LutEngine) value.processor);
                else idleProcessors.addLast(value.processor);
            }
            engines.clear();
            config = next; configGeneration = generation;
        }
        return config;
    }

    private FrameProcessor processor(Frame frame, Config current) throws Exception {
        String key = frame.cameraId + ":" + frame.streamId + ":" + frame.width + "x" + frame.height;
        StreamEngine value = engines.get(key);
        if (value == null) {
            FrameProcessor processor = null;
            boolean lut = "lut".equals(current.mode);
            if (engines.size() >= SLOTS) {
                Iterator<Map.Entry<String, StreamEngine>> oldest = engines.entrySet().iterator();
                Map.Entry<String, StreamEngine> entry = oldest.next();
                processor = entry.getValue().processor; oldest.remove();
                if (lut != (processor instanceof LutEngine)) {
                    if (processor instanceof LutEngine) idleLutProcessors.addLast((LutEngine) processor);
                    else idleProcessors.addLast(processor);
                    processor = null;
                }
            }
            if (processor == null && lut) {
                LutEngine cached = null;
                for (Iterator<LutEngine> candidates = idleLutProcessors.iterator(); candidates.hasNext();) {
                    LutEngine candidate = candidates.next();
                    if (candidate.matchesDimensions(frame.width, frame.height)) {
                        cached = candidate; candidates.remove(); break;
                    }
                }
                if (cached == null && !idleLutProcessors.isEmpty()) cached = idleLutProcessors.removeFirst();
                processor = cached != null ? cached : new LutEngine(current.asset.cube, current.intensity);
            }
            else if (processor == null && !idleProcessors.isEmpty()) processor = idleProcessors.removeFirst();
            else if (processor == null) processor = new MlKitEngine(context);
            if (lut) {
                ((LutEngine) processor).setLut(current.asset.cube);
                ((LutEngine) processor).setIntensity(current.intensity);
                ((LutEngine) processor).setEffects(current.effects);
                ((LutEngine) processor).setPreset(current.preset);
                ((LutEngine) processor).setDiagnosticsClock(current.diagnosticTiming ? TIMING_CLOCK : null);
            }
            // ML Kit caches tasks by options, including executor identity. Reuse
            // these three engine objects so config/stream churn cannot grow that
            // process-global SDK cache. reset releases the prior graph history.
            value = new StreamEngine(processor, frame.cameraId);
            value.processor.setBackground(current.color, current.background);
            value.key = ++nextStreamKey;
            engines.put(key, value);
        } else if (frame.frameNumber <= value.lastFrame || frame.copiedNs - value.lastCopiedNs > 1_000_000_000L) {
            // A reopened Camera2 session can reuse stream IDs. A frame-number
            // restart or a long capture gap starts fresh history. Keep the gap
            // consistent with MlKitEngine's accepted-input history limit: Vela's
            // 350ms stale-mask display cutoff is not a detector reset interval.
            value.key = ++nextStreamKey;
        }
        value.processor.reset(value.key, current.rotationFor(frame.cameraId));
        value.lastFrame = frame.frameNumber;
        value.lastCopiedNs = frame.copiedNs;
        return value.processor;
    }

    private static final class StreamEngine {
        final FrameProcessor processor;
        final int cameraId;
        long key, lastCopiedNs;
        int lastFrame = -1;
        StreamEngine(FrameProcessor processor, int cameraId) { this.processor = processor; this.cameraId = cameraId; }
    }

    private ByteBuffer pixels(Frame frame, boolean output) {
        int offset = frame.slot * CAPACITY * 2 + (output ? CAPACITY : 0);
        ByteBuffer view = memory.duplicate();
        view.position(offset); view.limit(offset + frame.width * frame.height * 4);
        return view.slice();
    }

    private void process(Frame frame) {
        long start = System.nanoTime();
        Config current = null;
        final AtomicBoolean finished = new AtomicBoolean();
        try {
            // Recheck inside the existing completion/error scope so a replacement
            // executor thread also gets the frame priority, or releases its slot.
            requireFramePriority();
            current = configuration(frame.generation);
            if ("exit".equals(current.fault)) { detach(); System.exit(0); return; }
            if ("crash".equals(current.fault)) {
                android.os.Process.killProcess(android.os.Process.myPid()); return;
            }
            if (start >= frame.deadlineNs) {
                finish(frame, 3);
                metric(frame, current, "expired", start, 0, 0, 0, 0, 0, 0, 0);
                return;
            }
            if ("delay".equals(current.fault)) Thread.sleep(current.delayMs);
            if (System.nanoTime() >= frame.deadlineNs) {
                finish(frame, 3);
                metric(frame, current, "expired", start, 0, 0, 0, 0, 0, 0, 0);
                return;
            }
            if ("model".equals(current.fault)) throw new IllegalStateException("Injected model failure");
            if ("fake".equals(current.mode)) {
                ByteBuffer source = pixels(frame, false), output = pixels(frame, true);
                while (source.hasRemaining()) {
                    output.put((byte) (255 - (source.get() & 255)));
                    output.put((byte) (255 - (source.get() & 255)));
                    output.put((byte) (255 - (source.get() & 255)));
                    source.get(); output.put((byte) 255);
                }
                finishInjected(frame, current, 0);
                metric(frame, current, "processed", start, 0, 0, 0, 0, 0, 0, 0);
                return;
            }
            Bitmap input = inputs[frame.slot];
            if (input == null || input.getWidth() != frame.width || input.getHeight() != frame.height) {
                if ("lut".equals(current.mode) && input != null
                        && input.getAllocationByteCount() >= frame.width * frame.height * 4) {
                    input.reconfigure(frame.width, frame.height, Bitmap.Config.ARGB_8888);
                } else {
                    if (input != null) input.recycle();
                    input = Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888);
                }
                input.setHasAlpha(false);
                inputs[frame.slot] = input;
            }
            input.copyPixelsFromBuffer(pixels(frame, false));
            long prepared = System.nanoTime();
            long timestampMs = Math.max(frame.copiedNs / 1000000, lastTimestamp + 1);
            lastTimestamp = timestampMs;
            final Config snapshot = current;
            FrameProcessor processor = processor(frame, current);
            class FrameDelivery implements FrameProcessor.Callback {
                boolean rendered, expired;
                LutEngine.DeadlineExpired deadlineExpired;
                @Override public void onResult(Bitmap output, int maskWidth, int maskHeight,
                        long inferenceNs, long compositeNs, float min, float max, float mean,
                        float foregroundRatio, float backgroundRatio) {
                    if (!finished.compareAndSet(false, true)) return;
                    rendered = true;
                    try {
                        // An asynchronous old-mode result must never write the
                        // output pool after a newer configuration was published.
                        boolean valid = !closing && config == snapshot && configGeneration == frame.generation
                                && System.nanoTime() < frame.deadlineNs;
                        expired = !valid;
                        long cloudValidUntilNs = 0;
                        if (valid) {
                            // Export only local effects, before applying any cloud return.
                            // The mailbox never sees its own generated output as input.
                            // All encode/decode/file/network work stays off this callback.
                            cloudRelay.offerSource(output, frame.cameraId, frame.streamId,
                                    snapshot.rotationFor(frame.cameraId), frame.generation, frame.copiedNs);
                            cloudValidUntilNs = cloudRelay.applyLatestValidUntilNs(output, frame.cameraId, frame.streamId,
                                    snapshot.rotationFor(frame.cameraId), frame.generation);
                            output.copyPixelsToBuffer(pixels(frame, true));
                        }
                        finishInjected(frame, snapshot, valid ? (cloudValidUntilNs > 0 ? 4 : 0) : 3, cloudValidUntilNs);
                        metric(frame, snapshot, valid ? "processed" : "expired", start,
                                prepared - start, inferenceNs, compositeNs, maskWidth, maskHeight,
                                foregroundRatio, backgroundRatio);
                    } catch (Throwable error) { finish(frame, 2); }
                }
                @Override public void onError(Throwable error) {
                    if (!finished.compareAndSet(false, true)) return;
                    if (error instanceof LutEngine.DeadlineExpired) {
                        deadlineExpired = (LutEngine.DeadlineExpired) error;
                        expired = true;
                        finish(frame, 3);
                        metric(frame, snapshot, "expired", start, prepared - start, 0, 0, 0, 0, 0, 0);
                        return;
                    }
                    finish(frame, 2);
                    metric(frame, snapshot, "error", start, prepared - start, 0, 0, 0, 0, 0, 0);
                    Log.e("TakuAiService", "Model frame failed: " + error.getClass().getSimpleName());
                }
            }
            FrameDelivery delivery = new FrameDelivery();
            // A live Pixel relay uses the original camera colors for its model.
            // The broker never opens or rewrites the private filter configuration.
            if (processor instanceof LutEngine && cloudRelay.wantsUnfilteredInput())
                delivery.onResult(input, 0, 0, 0, 0, 0, 0, 0, 0, 0);
            else if (processor instanceof LutEngine)
                ((LutEngine) processor).process(input, timestampMs, frame.deadlineNs, delivery);
            else processor.process(input, timestampMs, delivery);
            if (snapshot.diagnosticTiming)
                logEngineDiagnostics(frame, snapshot, processor, delivery.rendered, delivery.expired, delivery.deadlineExpired);
            // Dispatch only: other streams may prepare while this detector runs.
            // ML Kit owns a private input copy. Only this frame's callback/error
            // releases its occupied slot, even when the HAL deadline has passed.
            // A missing callback retains the slot until process death/detach.
        } catch (Throwable error) {
            if (finished.compareAndSet(false, true)) finish(frame, 2);
            if (current != null) metric(frame, current, "error", start, 0, 0, 0, 0, 0, 0, 0);
            Log.e("TakuAiService", "Frame rejected: " + error.getClass().getSimpleName());
        }
    }

    /** Synchronous LUT diagnostics are complete only after callback ownership ends. */
    private void logEngineDiagnostics(Frame frame, Config snapshot, FrameProcessor processor, boolean rendered,
            boolean expired, LutEngine.DeadlineExpired deadlineExpired) {
        if (!snapshot.diagnosticTiming || (!rendered && deadlineExpired == null) || !(processor instanceof LutEngine)) return;
        try {
            ((LutEngine) processor).getDiagnostics(lutDiagnosticScratch);
            JSONObject item = new JSONObject().put("event", "frame_timing")
                .put("epoch", frame.epoch).put("frame_id", frame.sequence).put("generation", frame.inputGeneration)
                .put("completion_generation", frame.generation)
                .put("camera_id", frame.cameraId).put("frame_number", frame.frameNumber).put("stream_id", frame.streamId)
                .put("width", frame.width).put("height", frame.height).put("timestamp_ns", frame.copiedNs)
                .put("deadline_ns", frame.deadlineNs).put("config_sha256", snapshot.configSha256)
                .put("preset_id", snapshot.preset == null ? "" : snapshot.preset.id)
                .put("preset_sha256", snapshot.preset == null ? "" : snapshot.preset.sha256)
                .put("rendered", rendered).put("expired", expired)
                .put("deadline_aborted", deadlineExpired != null)
                .put("deadline_stage", deadlineExpired == null ? "" : deadlineExpired.stage)
                .put("diagnostic_timing", true).put("clock", "monotonic-wall-and-current-thread-cpu");
            for (int index = 0; index < LutEngine.LEGACY_DIAGNOSTIC_FIELDS; index++)
                item.put(LUT_DIAGNOSTIC_NAMES[index], lutDiagnosticScratch[index]);
            // Keep the original named fields intact. Compact versioned pool arrays
            // leave headroom under logcat's per-record payload bound.
            JSONArray filmPool = new JSONArray(), lutPool = new JSONArray();
            for (int index = 0; index < LutEngine.POOL_DIAGNOSTIC_FIELDS; index++) {
                filmPool.put(lutDiagnosticScratch[LutEngine.FILM_POOL_DIAGNOSTIC_OFFSET + index]);
                lutPool.put(lutDiagnosticScratch[LutEngine.LUT_POOL_DIAGNOSTIC_OFFSET + index]);
            }
            item.put("pool_v", 1).put("film_pool", filmPool).put("lut_pool", lutPool);
            // Counts cover only this JNI caller and are not off-CPU durations.
            int scheduleOffset = LutEngine.FILM_SCHEDULING_DIAGNOSTIC_OFFSET;
            boolean scheduleValid = lutDiagnosticScratch[scheduleOffset] == 1;
            item.put("film_schedule_v1", new JSONObject().put("caller_thread_only", true).put("valid", scheduleValid)
                .put("before_errno", lutDiagnosticScratch[scheduleOffset + 1])
                .put("after_errno", lutDiagnosticScratch[scheduleOffset + 2])
                .put("delta_nvcsw", scheduleValid ? lutDiagnosticScratch[scheduleOffset + 3] : JSONObject.NULL)
                .put("delta_nivcsw", scheduleValid ? lutDiagnosticScratch[scheduleOffset + 4] : JSONObject.NULL)
                .put("delta_minflt", scheduleValid ? lutDiagnosticScratch[scheduleOffset + 5] : JSONObject.NULL)
                .put("delta_majflt", scheduleValid ? lutDiagnosticScratch[scheduleOffset + 6] : JSONObject.NULL));
            Log.i("TakuAiTiming", item.toString());
        } catch (Exception error) {
            Log.w("TakuAiTiming", "Frame timing unavailable: " + error.getClass().getSimpleName());
        }
    }

    private void finishInjected(Frame frame, Config current, int status) {
        finishInjected(frame, current, status, 0);
    }

    private void finishInjected(Frame frame, Config current, int status, long cloudValidUntilNs) {
        if ("wrong".equals(current.fault)) frame.sequence++;
        if ("stale".equals(current.fault)) frame.generation++;
        finish(frame, status, cloudValidUntilNs);
        // Invalid completion must not free/reuse the HAL slot. Restore identity
        // and acknowledge failure separately so fault injection cannot leak it.
        if ("wrong".equals(current.fault) || "stale".equals(current.fault)) {
            if ("wrong".equals(current.fault)) frame.sequence--;
            if ("stale".equals(current.fault)) frame.generation--;
            finish(frame, 2);
        }
    }

    private void finish(Frame frame, int status) {
        finish(frame, status, 0);
    }

    private void finish(Frame frame, int status, long cloudValidUntilNs) {
        // Publish service ownership release BEFORE the completion notification:
        // HAL can immediately reuse this slot when it receives that notification.
        // Never clear it again in an old task's finally block.
        occupied[frame.slot].set(false);
        Parcel result = Parcel.obtain();
        try {
            result.writeInterfaceToken(BRIDGE);
            result.writeLong(epoch); result.writeInt(frame.slot); result.writeLong(frame.sequence);
            result.writeLong(frame.generation); result.writeInt(frame.width); result.writeInt(frame.height);
            result.writeInt(frame.format); result.writeLong(frame.copiedNs); result.writeInt(status);
            // Only a verified cloud result may authorize bounded HAL gap filling. The original
            // monotonic expiry is forwarded unchanged; reusing a cloud frame cannot renew it.
            if (status == 4) result.writeLong(cloudValidUntilNs);
            bridge.transact(2, result, null, IBinder.FLAG_ONEWAY);
        } catch (Exception error) { Log.e("TakuAiService", "Completion IPC failed"); }
        finally { result.recycle(); }
    }

    private static void metric(Frame frame, Config config, String status, long start,
            long preprocess, long inference, long compose, int mw, int mh, float foreground, float background) {
        try {
            JSONObject item = new JSONObject();
            item.put("event", "frame").put("mode", config.mode).put("fault", config.fault)
                .put("engine", engineName(config)).put("intensity", config.intensity)
                .put("lut_sha256", config.asset.lutSha256).put("recipe_sha256", config.asset.recipeSha256)
                .put("builder_version", config.asset.builderVersion)
                .put("effects_sha256", config.effects.sha256).put("crt_active", "lut".equals(config.mode) && config.effects.active())
                .put("preset_sha256", config.preset == null ? "" : config.preset.sha256)
                .put("preset_id", config.preset == null ? "" : config.preset.id)
                .put("compositor", compositorName(config)).put("model_rotation", config.rotationFor(frame.cameraId))
                .put("status", status).put("frame_id", frame.sequence).put("epoch", frame.epoch)
                .put("generation", frame.inputGeneration).put("completion_generation", frame.generation)
                .put("config_sha256", config.configSha256)
                .put("timestamp_ns", frame.copiedNs).put("camera_id", frame.cameraId)
                .put("deadline_ns", frame.deadlineNs)
                .put("frame_number", frame.frameNumber).put("stream_id", frame.streamId)
                .put("width", frame.width).put("height", frame.height)
                .put("mask_width", mw).put("mask_height", mh)
                .put("foreground_ratio", foreground).put("background_ratio", background)
                .put("preprocess_ms", preprocess / 1e6).put("inference_ms", inference / 1e6)
                .put("compose_ms", compose / 1e6)
                .put("queue_ms", (start - frame.copiedNs) / 1e6)
                .put("hal_elapsed_ms", (System.nanoTime() - frame.copiedNs) / 1e6)
                .put("total_ms", (System.nanoTime() - start) / 1e6);
            Log.i("TakuAiMetric", item.toString());
        } catch (Exception ignored) { }
    }

    private static final class Frame {
        final long epoch, copiedNs, deadlineNs, inputGeneration;
        long sequence, generation;
        final int slot, cameraId, frameNumber, streamId, width, height, format, stride, rotation, mirror;
        Frame(Parcel data) {
            epoch = data.readLong(); slot = data.readInt(); sequence = data.readLong();
            generation = data.readLong(); inputGeneration = generation;
            cameraId = data.readInt(); frameNumber = data.readInt();
            streamId = data.readInt(); width = data.readInt(); height = data.readInt();
            format = data.readInt(); stride = data.readInt(); rotation = data.readInt(); mirror = data.readInt();
            copiedNs = data.readLong(); deadlineNs = data.readLong();
            data.enforceNoDataAvail();
        }
    }
    private static String engineName(Config config) {
        return "lut".equals(config.mode) ? (config.asset.builderVersion == 0 ? "native-lut-warm33" : "native-lut-recipe33")
                : "fake".equals(config.mode) ? "fake" : "mlkit-selfie-stream";
    }

    private static String compositorName(Config config) {
        return "lut".equals(config.mode) ? (config.preset != null ? "lut-trilinear-film-v1" :
                config.effects.active() ? "lut-trilinear-crt-v1" : "lut-trilinear") : "vela-smoothstep-025-080";
    }

    private static final class Config {
        final String mode, fault, configSha256;
        final int color, delayMs, modelRotation;
        final int[] cameraRotations;
        final float intensity;
        final Bitmap background;
        final LutAsset asset;
        final CrtProfile effects;
        final FilmPreset preset;
        final boolean diagnosticTiming;
        int rotationFor(int cameraId) {
            if (cameraRotations.length == 0) return modelRotation;
            if (cameraId < 0 || cameraId >= cameraRotations.length)
                throw new IllegalArgumentException("Uncalibrated Pixel camera ID");
            return cameraRotations[cameraId];
        }
        Config(Properties properties, String digest) throws Exception {
            this(properties, digest, null);
        }
        Config(Properties properties, String digest, PreloadTiming preloadTiming) throws Exception {
            configSha256 = digest;
            String timing = properties.getProperty("diagnostic_timing", "false");
            if (!"true".equals(timing) && !"false".equals(timing))
                throw new IllegalArgumentException("diagnostic_timing must be true or false");
            diagnosticTiming = "true".equals(timing);
            mode = properties.getProperty("mode", "solid");
            if (!Arrays.asList("solid", "image", "fake", "lut").contains(mode)) throw new IllegalArgumentException("mode");
            intensity = Float.parseFloat(properties.getProperty("intensity", "1.0"));
            if (!Float.isFinite(intensity) || intensity < 0f || intensity > 1f)
                throw new IllegalArgumentException("intensity must be finite and 0...1");
            effects = CrtProfile.from(properties);
            preset = FilmPreset.from(properties);
            if (preset != null && (!"lut".equals(mode) || effects.active()))
                throw new IllegalArgumentException("film preset requires LUT mode without active CRT effects");
            fault = properties.getProperty("fault", "none");
            if (!Arrays.asList("none", "delay", "wrong", "stale", "model", "exit", "crash").contains(fault))
                throw new IllegalArgumentException("fault");
            color = Color.parseColor(properties.getProperty("color", "#2362B0"));
            modelRotation = bridgeProfile.modelRotation(properties);
            cameraRotations = bridgeProfile.cameraRotations(properties);
            delayMs = Math.min(1000, Math.max(0, Integer.parseInt(properties.getProperty("delay_ms", "200"))));
            if ("image".equals(mode)) {
                String path = properties.getProperty("background", "");
                File image = new File(path);
                if (!path.startsWith(bridgeProfile.runtimeRoot + "/")
                        || !image.getCanonicalPath().equals(path)
                        || java.nio.file.Files.isSymbolicLink(image.toPath())
                        || !java.nio.file.Files.isRegularFile(image.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    throw new IllegalArgumentException("Background must be a regular file in the controlled camera directory");
                BitmapFactory.Options bounds = new BitmapFactory.Options(); bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(path, bounds);
                if (bounds.outWidth < 1 || bounds.outHeight < 1 || (long)bounds.outWidth * bounds.outHeight > 16777216)
                    throw new IllegalArgumentException("Invalid/oversized background");
                background = BitmapFactory.decodeFile(path);
                if (background == null) throw new IllegalArgumentException("Cannot decode background");
            } else background = null;
            if (preloadTiming != null) preloadTiming.next(4);
            asset = "lut".equals(mode) ? LutAsset.load(properties, bridgeProfile) : LutAsset.warm();
            if (preset != null && (asset.builderVersion != preset.recipe.builderVersion ||
                    !asset.recipeSha256.equals(preset.recipe.recipeSha256) ||
                    !asset.lutSha256.equals(LutAsset.sha256(preset.recipe.cubeText.getBytes(StandardCharsets.UTF_8)))))
                throw new IllegalArgumentException("film preset and LUT recipe identity mismatch");
        }
    }

    private static Context systemContext() throws Exception {
        Looper.prepareMainLooper();
        Class<?> threadClass = Class.forName("android.app.ActivityThread");
        Object thread = threadClass.getMethod("systemMain").invoke(null);
        Context base = (Context) threadClass.getMethod("getSystemContext").invoke(thread);
        File directory = new File(bridgeProfile.runtimeRoot, "cache");
        if (java.nio.file.Files.isSymbolicLink(directory.toPath())
                || !directory.getCanonicalPath().equals(directory.getPath()))
            throw new IllegalStateException("Private cache link refused");
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IllegalStateException("Private cache unavailable");
        return new ContextWrapper(base) {
            @Override public File getCacheDir() { return directory; }
            @Override public File getFilesDir() { return directory; }
            @Override public File getDataDir() { return directory; }
            @Override public Context getApplicationContext() { return this; }
        };
    }

    private static IBinder endpoint() throws Exception {
        Method check = Class.forName("android.os.ServiceManager").getMethod("checkService", String.class);
        IBinder provider = (IBinder) check.invoke(null, bridgeProfile.service);
        if (provider == null) throw new IllegalStateException("Configured camera bridge service is unavailable");
        Method extension = IBinder.class.getMethod("getExtension");
        IBinder endpoint = (IBinder) extension.invoke(provider);
        if (endpoint == null || !BRIDGE.equals(endpoint.getInterfaceDescriptor()))
            throw new IllegalStateException("AI bridge extension not installed");
        return endpoint;
    }

    private static void selfTest(Context context, String[] args) throws Exception {
        if (args.length != 5 && args.length != 6 && args.length != 8)
            throw new IllegalArgumentException("--self-test RUNTIME INPUT_DIRECTORY OUTPUT_DIRECTORY REPEATS [BACKGROUND_IMAGE|- COLOR MODEL_ROTATION]");
        File inputDirectory = new File(args[2]), outputDirectory = new File(args[3]);
        int repeats = Integer.parseInt(args[4]);
        if (!outputDirectory.isDirectory() && !outputDirectory.mkdirs()) throw new IllegalArgumentException("output directory");
        File[] frames = inputDirectory.listFiles((dir, name) -> name.endsWith(".jpg") || name.endsWith(".png"));
        if (frames == null || frames.length == 0 || repeats < 1 || repeats > 1000) throw new IllegalArgumentException("input frames/repeats");
        Arrays.sort(frames);
        FrameProcessor engine = new MlKitEngine(context);
        boolean hasBackground = args.length >= 6 && !"-".equals(args[5]);
        Bitmap background = hasBackground ? BitmapFactory.decodeFile(args[5]) : null;
        if (hasBackground && background == null) throw new IllegalArgumentException("Self-test background decode failed");
        int color = args.length == 8 ? Color.parseColor(args[6]) : Color.rgb(35, 98, 176);
        int rotation = args.length == 8 ? Integer.parseInt(args[7]) : 0;
        engine.reset(1, rotation);
        engine.setBackground(color, background);
        engine.setDebugMaskPath(new File(outputDirectory, "mask.png").getPath());
        long timestamp = SystemClock.elapsedRealtime();
        for (int index = 0; index < repeats; index++) {
            Bitmap input = BitmapFactory.decodeFile(frames[index % frames.length].getPath());
            if (input == null) throw new IllegalArgumentException("decode frame");
            CountDownLatch done = new CountDownLatch(1);
            final Throwable[] failure = new Throwable[1];
            final int frame = index;
            engine.process(input, ++timestamp, new FrameProcessor.Callback() {
                @Override public void onResult(Bitmap output, int mw, int mh, long inference, long compose,
                        float min, float max, float mean, float foreground, float background) {
                    try {
                        if (frame == 0 || frame == repeats - 1) {
                            try (FileOutputStream file = new FileOutputStream(new File(outputDirectory, "output-" + frame + ".png"))) {
                                output.compress(Bitmap.CompressFormat.PNG, 100, file);
                            }
                        }
                        Log.i("TakuAiSelfTest", new JSONObject().put("engine", "mlkit-selfie-stream")
                                .put("color", color).put("model_rotation", rotation).put("frame", frame).put("mask_width", mw)
                                .put("mask_height", mh).put("inference_ms", inference / 1e6)
                                .put("compose_ms", compose / 1e6).put("min", min).put("max", max)
                                .put("mean", mean).put("foreground_ratio", foreground).toString());
                    } catch (Throwable error) { failure[0] = error; } finally { done.countDown(); }
                }
                @Override public void onError(Throwable error) { failure[0] = error; done.countDown(); }
            });
            if (!done.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Self-test callback timeout");
            if (failure[0] != null) throw new IllegalStateException("Self-test model failure", failure[0]);
            input.recycle();
        }
        engine.close();
        Log.i("TakuAiSelfTest", "PASS frames=" + repeats);
    }

    private static void requireEffectDomain() throws Exception {
        String actual;
        try (FileInputStream context = new FileInputStream("/proc/self/attr/current")) {
            actual = new String(context.readAllBytes(), StandardCharsets.UTF_8).trim();
        }
        if (!"u:r:taku_camera_effect:s0".equals(actual))
            throw new SecurityException("Frame processing requires enforcing taku_camera_effect context; got " + actual);
    }

    public static void main(String[] args) throws Exception {
        if (android.os.Process.myUid() != 0) throw new SecurityException("Development harness requires explicit UID0 launch");
        Method getProperty = Class.forName("android.os.SystemProperties").getMethod("get", String.class);
        bridgeProfile = EffectBridgeProfile.select((String) getProperty.invoke(null, "ro.taku.camera.bridge"));
        if (args.length == 1 && "--status".equals(args[0])) {
            Parcel request = Parcel.obtain(), reply = Parcel.obtain();
            try {
                request.writeInterfaceToken(BRIDGE);
                endpoint().transact(3, request, reply, 0);
                if (reply.readInt() != 0) throw new IllegalStateException("status failed");
                JSONObject status = new JSONObject();
                for (String field : new String[]{"submitted", "applied", "busy", "timeout", "rejected", "failed",
                        "deaths", "attached", "copy_in_p50_us", "copy_in_p95_us", "dispatch_p50_us", "dispatch_p95_us",
                        "roundtrip_p50_us", "roundtrip_p95_us", "copy_out_p50_us", "copy_out_p95_us",
                        "no_service", "requests", "fallback", "stale"}) status.put(field, reply.readLong());
                System.out.println(status);
            } finally { request.recycle(); reply.recycle(); }
            return;
        }
        // --status is root control only. Every path that can own or process pixels
        // must pass this guard, including manual app_process and isolated self-tests.
        requireEffectDomain();
        if (bridgeProfile.framework && args.length == 2) {
            File root = new File(bridgeProfile.runtimeRoot);
            EffectConfigBootstrap.ensurePrivateDirectory(root.toPath());
            android.system.StructStat owner = android.system.Os.lstat(root.getPath());
            String label = (String) Class.forName("android.os.SELinux").getMethod("getFileContext", String.class)
                    .invoke(null, root.getPath());
            if (owner.st_uid != 0 || owner.st_gid != 0
                    || !"u:object_r:taku_camera_effect_data_file:s0".equals(label))
                throw new SecurityException("Pixel camera directory requires root ownership and its dedicated label");
            File target = new File(args[1]);
            if (!new File(root, "config.properties").getPath().equals(target.getCanonicalPath()))
                throw new IllegalArgumentException("Pixel camera requires the controlled configuration path");
            EffectConfigBootstrap.ensure(new File("/system_ext/etc/taku-camera-effect/config.properties").toPath(),
                    target.toPath(), bridgeProfile);
        }
        if (args.length > 0 && "--film-self-test".equals(args[0])) {
            if (args.length != 3) throw new IllegalArgumentException("--film-self-test RUNTIME OUTPUT_DIRECTORY");
            FilmDeviceCheck.run(args[2]);
            System.exit(0); return;
        }
        if (args.length > 0 && "--recipe-self-test".equals(args[0])) {
            if (args.length != 5) throw new IllegalArgumentException("--recipe-self-test RUNTIME RECIPE_A RECIPE_B OUTPUT_DIRECTORY");
            RecipeDeviceCheck.run(args[2], args[3], args[4]);
            System.exit(0); return;
        }
        if (args.length > 0 && "--lut-self-test".equals(args[0])) {
            if (args.length != 3) throw new IllegalArgumentException("--lut-self-test RUNTIME OUTPUT_DIRECTORY");
            LutEngineCheck.main(new String[]{args[2]});
            System.exit(0); return;
        }
        Context context = MlKitRuntime.createContext(systemContext());
        if (args.length > 0 && "--self-test".equals(args[0])) {
            selfTest(context, args);
            // ML Kit's shared executor threads are process scoped. This isolated
            // finite self-test owns no camera session and must exit when done.
            System.exit(0); return;
        }
        if (args.length != 2) throw new IllegalArgumentException("MODEL CONFIG_PROPERTIES");
        new EffectService(context, args[0], args[1], endpoint());
        Looper.loop();
    }
}

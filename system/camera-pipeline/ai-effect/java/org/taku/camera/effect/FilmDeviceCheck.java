// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.camera.effect;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Debug;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.Arrays;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.taku.camera.lut.FilmCatalog;
import org.taku.camera.lut.FilmPreset;
import org.taku.camera.lut.NativeFilm;
import org.taku.camera.lut.NativeLut;
import org.taku.camera.lut.RecipeLut;

/** Finite synthetic Bitmap/JNI check. Never connects to a camera or effect service. */
public final class FilmDeviceCheck {
    private FilmDeviceCheck() { }
    private static final long FIXED_WALL_MS = 1793075696000L; // 2026-10-27T04:34:56Z
    private static final long FIXED_FRAME_MS = 9900L;
    private static final int WARMUP = 3, SAMPLES = 20;
    private static final LutEngine.DiagnosticsClock DIAGNOSTICS_CLOCK = new LutEngine.DiagnosticsClock() {
        @Override public long wallTimeNanos() { return System.nanoTime(); }
        @Override public long threadCpuTimeNanos() { return Debug.threadCpuTimeNanos(); }
    };
    private static int checks;

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("FilmDeviceCheck OUTPUT_DIRECTORY");
        run(args[0]);
        System.exit(0);
    }

    public static void run(String outputPath) throws Exception {
        requireDomain();
        String backend = (String) Class.forName("android.os.SystemProperties").getMethod("get", String.class)
                .invoke(null, "ro.taku.camera.bridge");
        EffectBridgeProfile profile = EffectBridgeProfile.select(backend);
        File output = new File(outputPath);
        if (!outputPath.matches(java.util.regex.Pattern.quote(profile.runtimeRoot) + "/film-check-[a-z0-9-]{1,64}") ||
                !output.getCanonicalPath().equals(outputPath) || Files.isSymbolicLink(output.toPath()))
            throw new IllegalArgumentException("Fresh controlled film-check output directory required");
        File parent = output.getParentFile();
        if (!Files.isDirectory(parent.toPath(), LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(parent.toPath()) ||
                output.exists() || !output.mkdir()) throw new IllegalArgumentException("Output must be a fresh private directory");
        android.os.Looper.prepareMainLooper();
        Class.forName("android.app.ActivityThread").getMethod("systemMain").invoke(null);
        NativeLut.requireAvailable();

        Bitmap chart = LutEngineCheck.chart(640, 480);
        chart.setHasAlpha(false);
        int[] source = pixels(chart), graded = new int[source.length], reference = new int[source.length];
        JSONArray rows = new JSONArray();
        JSONArray catalog = new JSONObject(FilmCatalog.catalogJson()).getJSONArray("presets");
        if (catalog.length() < 10) throw new AssertionError("Expected at least ten builtin presets");
        JSONObject originalFiles = saveImages(output, "original", source, chart.getWidth(), chart.getHeight());
        try {
            for (int index = 0; index < catalog.length(); index++) {
                FilmPreset preset = FilmPreset.parse(FilmCatalog.json(catalog.getJSONObject(index).getString("id")));
                // The direct native oracle uses a fixed wall clock. Disable dates
                // only for engine bit comparisons because process() reads wall time.
                JSONObject numericJson = new JSONObject(preset.canonicalJson);
                numericJson.getJSONObject("dateStamp").put("enabled", false);
                FilmPreset numeric = FilmPreset.parse(numericJson.toString());
                NativeLut.applyRaw(preset.recipe.lut.samplesForEngine(), preset.recipe.lutSize, source, graded, 1f);
                JSONArray comparisons = new JSONArray();
                try (LutEngine engine = new LutEngine(preset.recipe.lut, 1f)) {
                    engine.setPreset(numeric); engine.prepare(chart.getWidth(), chart.getHeight());
                    long streamKey = 1;
                    for (int rotation : new int[]{0, 90, 180, 270}) {
                        engine.reset(streamKey++, rotation);
                        long timestamp = FIXED_FRAME_MS;
                        for (float mix : new float[]{0f, .5f, 1f}) {
                            engine.setIntensity(mix);
                            NativeFilm.apply(source, graded, reference, chart.getWidth(), chart.getHeight(), rotation,
                                    numeric, mix, timestamp, FIXED_WALL_MS);
                            FrameResult result = new FrameResult(source.length);
                            engine.process(chart, timestamp, result); result.requireSuccess();
                            check(Arrays.equals(reference, result.pixels), "Engine/direct-native mismatch: " + preset.id);
                            if (mix == 0) check(Arrays.equals(source, result.pixels), "Zero mix changed original");
                            comparisons.put(new JSONObject().put("rotation", rotation).put("mix", mix)
                                    .put("argbSha256", pixelHash(result.pixels)));
                            timestamp += 33;
                        }
                    }
                    engine.reset(streamKey, 0); engine.setPreset(preset); engine.setIntensity(1f);
                    FrameResult actual = new FrameResult(source.length);
                    long actualWallTime = System.currentTimeMillis();
                    engine.process(chart, FIXED_FRAME_MS, actual); actual.requireSuccess();
                    JSONObject engineFiles = saveImages(output, preset.id + "-engine", actual.pixels, 640, 480);
                    NativeFilm.apply(source, graded, reference, 640, 480, 0, preset, 1f, FIXED_FRAME_MS, FIXED_WALL_MS);
                    JSONObject fixedFiles = saveImages(output, preset.id + "-fixed", reference, 640, 480);
                    JSONArray assets = new JSONArray();
                    for (FilmPreset.Layer layer : preset.layers()) assets.put(new JSONObject()
                            .put("assetId", layer.assetId).put("sha256", layer.sha256));
                    JSONArray timings = new JSONArray();
                    for (int[] dimensions : new int[][]{{640, 480}, {1280, 720}, {1280, 960}})
                        timings.put(timing(preset, dimensions[0], dimensions[1]));
                    rows.put(new JSONObject().put("id", preset.id).put("title", preset.title)
                            .put("presetSha256", preset.sha256).put("numericPresetSha256", numeric.sha256)
                            .put("recipeSha256", preset.recipe.recipeSha256)
                            .put("lutSha256", RecipeLut.sha256(preset.recipe.cubeText.getBytes(StandardCharsets.UTF_8)))
                            .put("assets", assets).put("comparisons", comparisons)
                            .put("engineImages", engineFiles).put("engineWallClockMs", actualWallTime)
                            .put("fixedWallClockImages", fixedFiles).put("timings", timings));
                }
            }
            check(Arrays.equals(source, pixels(chart)), "Processing mutated the synthetic input");
        } finally { chart.recycle(); }
        JSONObject report = new JSONObject().put("schema", "taku.film-device-check.v1").put("status", "ok")
                .put("syntheticOnly", true).put("cameraOpened", false).put("effectServiceConnected", false)
                .put("effectServiceDeployed", false).put("checks", checks).put("presetCount", rows.length())
                .put("engineMatchesDirectNative", true).put("independentPixelOracle", false)
                .put("fixedWallClockMs", FIXED_WALL_MS).put("fixedFrameTimestampMs", FIXED_FRAME_MS)
                .put("numericComparisonsDisableDate", true).put("originalImages", originalFiles).put("presets", rows)
                .put("timingScope", "Synchronous synthetic Bitmap + full LUT + Film + output copy; excludes camera IPC, queueing, YUV/JPEG HAL and JPEG encoding")
                .put("deadlineAcceptance", false);
        write(new File(output, "film-device-report.json"), (report.toString(2) + "\n").getBytes(StandardCharsets.UTF_8));
        System.out.println(new JSONObject().put("status", "ok").put("checks", checks)
                .put("presets", rows.length()).put("report", new File(output, "film-device-report.json").getPath()));
    }

    private static JSONObject timing(FilmPreset preset, int width, int height) throws Exception {
        Bitmap input = LutEngineCheck.chart(width, height); input.setHasAlpha(false);
        long[] elapsed = new long[SAMPLES];
        long[] rawElapsed = new long[WARMUP + SAMPLES], rawCpu = new long[WARMUP + SAMPLES];
        long[][] stages = new long[WARMUP + SAMPLES][LutEngine.DIAGNOSTIC_FIELDS];
        Map<String,String> runtimeBefore, runtimeAfter;
        FrameResult sink = new FrameResult(0);
        try (LutEngine engine = new LutEngine(preset.recipe.lut, 1f)) {
            engine.setPreset(preset); engine.prepare(width, height); engine.reset(1, 90);
            engine.setDiagnosticsClock(DIAGNOSTICS_CLOCK);
            // These maps allocate only outside the measured frames. Do not query runtime
            // stats per frame, force a collection, or hide a frame that overlaps GC.
            runtimeBefore = Debug.getRuntimeStats();
            for (int index = 0; index < WARMUP + SAMPLES; index++) {
                sink.calls = 0; sink.failure = null;
                long start = System.nanoTime();
                long startCpu = Debug.threadCpuTimeNanos();
                engine.process(input, FIXED_FRAME_MS + index * 33L, sink);
                long cpuDuration = Debug.threadCpuTimeNanos() - startCpu;
                long duration = System.nanoTime() - start;
                rawCpu[index] = cpuDuration;
                rawElapsed[index] = duration;
                engine.getDiagnostics(stages[index]);
                sink.requireSuccess();
                if (index >= WARMUP) elapsed[index - WARMUP] = duration;
            }
            runtimeAfter = Debug.getRuntimeStats();
        } finally { input.recycle(); }
        String[] names = LutEngine.diagnosticNames();
        JSONArray frames = new JSONArray(); int misses = 0;
        for (int index = 0; index < rawElapsed.length; index++) {
            JSONObject values = new JSONObject();
            for (int field = 0; field < names.length; field++) values.put(names[field], stages[index][field]);
            boolean miss = rawElapsed[index] > 65_000_000L;
            if (index >= WARMUP && miss) misses++;
            frames.put(new JSONObject().put("index", index).put("warmup", index < WARMUP)
                    .put("wallNs", rawElapsed[index]).put("threadCpuNs", rawCpu[index])
                    .put("over65Ms", miss).put("stages", values));
        }
        Arrays.sort(elapsed);
        return new JSONObject().put("width", width).put("height", height).put("rotation", 90)
                .put("mix", 1).put("warmupFrames", WARMUP).put("samples", SAMPLES)
                .put("p50Ms", elapsed[(SAMPLES - 1) / 2] / 1e6)
                .put("p95Ms", elapsed[(int)Math.ceil(SAMPLES * .95) - 1] / 1e6)
                .put("maxMs", elapsed[SAMPLES - 1] / 1e6).put("over65Ms", misses)
                .put("frames", frames).put("runtimeStatsBefore", gcStats(runtimeBefore))
                .put("runtimeStatsAfter", gcStats(runtimeAfter)).put("runtimeStatsDelta", gcDelta(runtimeBefore, runtimeAfter))
                .put("diagnostics", "Opt-in retained stage buffers; wall/CPU clock reads included in measured frames. JNI copy mask: texture=1,original=2,graded=4,output=8. GC stats are process-wide before/after each size, not causal per-frame attribution.");
    }

    private static JSONObject gcStats(Map<String,String> stats) throws Exception {
        JSONObject result = new JSONObject(); int count = 0;
        for (Map.Entry<String,String> entry : stats.entrySet())
            if (entry.getKey().startsWith("art.gc.") && count++ < 64) result.put(entry.getKey(), entry.getValue());
        return result;
    }
    private static JSONObject gcDelta(Map<String,String> before, Map<String,String> after) throws Exception {
        JSONObject result = new JSONObject(); int count = 0;
        for (Map.Entry<String,String> entry : after.entrySet()) {
            String prior = before.get(entry.getKey());
            if (prior == null || !entry.getKey().startsWith("art.gc.") || count++ >= 64) continue;
            try { result.put(entry.getKey(), Long.parseLong(entry.getValue()) - Long.parseLong(prior)); }
            catch (NumberFormatException ignored) { /* Preserve nonnumeric platform stats in the snapshots. */ }
        }
        return result;
    }

    private static final class FrameResult implements FrameProcessor.Callback {
        final int[] pixels;
        int calls;
        Throwable failure;
        FrameResult(int count) { pixels = count == 0 ? null : new int[count]; }
        @Override public void onResult(Bitmap output, int mw, int mh, long inference, long composite,
                float min, float max, float mean, float foreground, float background) {
            calls++;
            if (pixels != null) output.getPixels(pixels, 0, output.getWidth(), 0, 0, output.getWidth(), output.getHeight());
        }
        @Override public void onError(Throwable error) { calls++; failure = error; }
        void requireSuccess() {
            check(calls == 1 && failure == null, "Synthetic Bitmap/JNI processing failed: " + failure);
        }
    }

    private static JSONObject saveImages(File output, String name, int[] values, int width, int height) throws Exception {
        Bitmap bitmap = Bitmap.createBitmap(values, width, height, Bitmap.Config.ARGB_8888); bitmap.setHasAlpha(false);
        File png = new File(output, name + ".png"), jpeg = new File(output, name + ".jpg");
        try {
            encode(bitmap, png, Bitmap.CompressFormat.PNG, 100);
            encode(bitmap, jpeg, Bitmap.CompressFormat.JPEG, 95);
        } finally { bitmap.recycle(); }
        Bitmap decodedPng = BitmapFactory.decodeFile(png.getPath()), decodedJpeg = BitmapFactory.decodeFile(jpeg.getPath());
        try {
            check(decodedPng != null && decodedJpeg != null && decodedPng.getWidth() == width && decodedPng.getHeight() == height
                    && decodedJpeg.getWidth() == width && decodedJpeg.getHeight() == height, "Saved images failed decode/dimensions");
            check(Arrays.equals(values, pixels(decodedPng)), "PNG round trip changed pixels");
            return new JSONObject().put("png", png.getName()).put("pngSha256", RecipeLut.sha256(Files.readAllBytes(png.toPath())))
                    .put("jpeg", jpeg.getName()).put("jpegSha256", RecipeLut.sha256(Files.readAllBytes(jpeg.toPath())))
                    .put("argbSha256", pixelHash(values)).put("width", width).put("height", height)
                    .put("pngRoundTripExact", true).put("jpegDecodedDimensionsMatch", true);
        } finally {
            if (decodedPng != null) decodedPng.recycle();
            if (decodedJpeg != null) decodedJpeg.recycle();
        }
    }

    private static void encode(Bitmap bitmap, File output, Bitmap.CompressFormat format, int quality) throws Exception {
        try (FileOutputStream stream = new FileOutputStream(output)) {
            if (!bitmap.compress(format, quality, stream)) throw new AssertionError("Image encoding failed");
            stream.getFD().sync();
        }
    }
    private static void write(File output, byte[] bytes) throws Exception {
        try (FileOutputStream stream = new FileOutputStream(output)) { stream.write(bytes); stream.getFD().sync(); }
    }
    private static int[] pixels(Bitmap input) {
        int[] result = new int[input.getWidth() * input.getHeight()];
        input.getPixels(result, 0, input.getWidth(), 0, 0, input.getWidth(), input.getHeight());
        return result;
    }
    private static String pixelHash(int[] pixels) {
        byte[] bytes = new byte[pixels.length * 4];
        for (int index = 0; index < pixels.length; index++) {
            int value = pixels[index];
            for (int channel = 0; channel < 4; channel++) bytes[index * 4 + channel] = (byte)(value >>> (24 - channel * 8));
        }
        return RecipeLut.sha256(bytes);
    }
    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }
    private static void requireDomain() throws Exception {
        if (android.os.Process.myUid() != 0) throw new SecurityException("Explicit UID0 required");
        String context;
        try (FileInputStream input = new FileInputStream("/proc/self/attr/current")) {
            context = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        if (context.endsWith("\0")) context = context.substring(0, context.length() - 1);
        if (!"u:r:taku_camera_effect:s0".equals(context)) throw new SecurityException("Dedicated effect domain required");
    }
}

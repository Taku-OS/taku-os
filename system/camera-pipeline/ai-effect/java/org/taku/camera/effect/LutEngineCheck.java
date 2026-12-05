// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.camera.effect;

import android.graphics.Bitmap;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.taku.camera.lut.CubeLut;
import org.taku.camera.lut.NativeLut;

/**
 * Drives {@link LutEngine} through its real Bitmap path on a device.
 *
 * <p>Checks the things bit-exactness cannot: that the engine reads and writes ARGB_8888
 * bitmaps correctly, honours its own contract (dimension reuse, timestamp ordering, busy
 * rejection, closed rejection), and that its output matches a direct call to the same
 * native path. Ends by writing PPMs so the result can be inspected by eye.
 */
public final class LutEngineCheck {
    private LutEngineCheck() { }

    static int checks;

    static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    static void invalid(LutEngine engine, Bitmap input, long timestamp, String message) {
        checks++;
        AtomicReference<Throwable> failure = new AtomicReference<>();
        engine.process(input, timestamp, new FrameProcessor.Callback() {
            @Override public void onResult(Bitmap output, int mw, int mh, long inferenceNs,
                    long compositeNs, float min, float max, float mean, float fg, float bg) {
                throw new AssertionError(message + ": accepted invalid input");
            }
            @Override public void onError(Throwable error) { failure.set(error); }
        });
        if (!(failure.get() instanceof IllegalArgumentException) && !(failure.get() instanceof IllegalStateException))
            throw new AssertionError(message + ": expected error callback, got " + failure.get());
    }

    public static void main(String[] args) throws Exception {
        if (android.os.Process.myUid() != 0) throw new SecurityException("Explicit UID0 required");
        String context;
        try (java.io.FileInputStream file = new java.io.FileInputStream("/proc/self/attr/current")) {
            context = new String(file.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
        }
        if (!"u:r:taku_camera_effect:s0".equals(context)) throw new SecurityException("Dedicated effect domain required");
        String dir = args.length > 0 ? args[0] : ".";
        java.io.File directory = new java.io.File(dir);
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IllegalArgumentException("output directory");
        // Bitmap needs the real Android graphics stack; dalvikvm alone cannot create one.
        // This mirrors EffectService.systemContext() and must run under app_process.
        android.os.Looper.prepareMainLooper();
        Class<?> threadClass = Class.forName("android.app.ActivityThread");
        threadClass.getMethod("systemMain").invoke(null);
        NativeLut.requireAvailable();

        CubeLut lut = WarmLut.cube();
        Bitmap chart = chart(320, 180);

        // 1. A full pass through the engine's Bitmap path.
        Bitmap graded = runOnce(lut, chart, 1.0f, 1L);
        check(graded.getWidth() == chart.getWidth() && graded.getHeight() == chart.getHeight(),
                "output dimensions must match input");
        check(graded.getConfig() == Bitmap.Config.ARGB_8888, "output must be ARGB_8888");

        // 2. Engine output must equal a direct native call on the same pixels.
        int[] srcPixels = pixels(chart), enginePixels = pixels(graded);
        int[] directPixels = new int[srcPixels.length];
        NativeLut.applyRaw(lut.samplesForEngine(), lut.size(), srcPixels, directPixels, 1.0f);
        int mismatches = 0;
        for (int i = 0; i < srcPixels.length; i++) if (enginePixels[i] != directPixels[i]) mismatches++;
        check(mismatches == 0, "engine must match a direct native call, got " + mismatches);

        // 3. The look must move the image in the direction it claims.
        long redRaised = 0, blueLowered = 0, greyWarmed = 0;
        for (int i = 0; i < srcPixels.length; i++) {
            int sr = (srcPixels[i] >> 16) & 255, sg = (srcPixels[i] >> 8) & 255, sb = srcPixels[i] & 255;
            int dr = (enginePixels[i] >> 16) & 255, dg = (enginePixels[i] >> 8) & 255, db = enginePixels[i] & 255;
            if (dr > sr) redRaised++;
            if (db < sb) blueLowered++;
            if (Math.abs(sr - sg) < 3 && Math.abs(sg - sb) < 3 && sr > 80 && sr < 200 && dr - db > sr - sb)
                greyWarmed++;
        }
        check(redRaised > srcPixels.length * 0.5, "reds must be raised: " + redRaised);
        check(blueLowered > srcPixels.length * 0.3, "blues must be lowered: " + blueLowered);
        check(greyWarmed > 100, "greys must warm: " + greyWarmed);

        // 4. Intensity 0 must pass the frame through untouched.
        Bitmap untouched = runOnce(lut, chart, 0.0f, 1L);
        int[] untouchedPixels = pixels(untouched);
        int changed = 0;
        for (int i = 0; i < srcPixels.length; i++)
            if ((untouchedPixels[i] & 0xffffff) != (srcPixels[i] & 0xffffff)) changed++;
        check(changed == 0, "intensity 0 must not change pixels, got " + changed);
        zeroIntensityCopy(lut);

        // 5. Contract enforcement.
        LutEngine contractEngine = new LutEngine(lut, 1f);
        try {
            contractEngine.process(chart, 10L, newSink(new AtomicReference<>()));
            invalid(contractEngine, chart, 10L, "non-increasing timestamp");
            invalid(contractEngine, chart, 5L, "timestamp rollback");
            contractEngine.reset(1L, 0);
            contractEngine.process(chart, 11L, newSink(new AtomicReference<>()));
            contractEngine.reset(1L, 0);
            invalid(contractEngine, chart, 11L, "unchanged reset preserves timestamp ordering");
        } finally {
            contractEngine.close();
        }
        invalid(contractEngine, chart, 12L, "closed engine");

        // 6. Dimension change must rebuild buffers without leaking the old output.
        Bitmap wide = chart(240, 160);
        try (LutEngine engine = new LutEngine(lut, 1f)) {
            Bitmap first = runOnce(engine, chart, 1L);
            Bitmap second = runOnce(engine, wide, 2L);
            check(first.getWidth() == 320 && second.getWidth() == 240, "engine must follow dimension changes");
            check(second.getHeight() == 160, "height must follow the new input");
            first.recycle(); second.recycle();
        }
        wide.recycle();

        // 7. Oversized input is rejected rather than silently downscaled.
        Bitmap huge = Bitmap.createBitmap(1281, 8, Bitmap.Config.ARGB_8888);
        try (LutEngine engine = new LutEngine(lut, 1f)) {
            invalid(engine, huge, 1L, "oversized input");
        } finally { huge.recycle(); }

        writePpm(dir + "/engine-original.ppm", chart);
        writePpm(dir + "/engine-graded.ppm", graded);

        String zeroCopyTiming = zeroCopyTiming(lut);
        String report = "{\"checks\":" + checks + ","
                + "\"redRaised\":" + redRaised + ",\"blueLowered\":" + blueLowered + ","
                + "\"greyWarmed\":" + greyWarmed + ","
                + "\"zeroCopyTiming\":" + zeroCopyTiming + ","
                + "\"engineMatchesNative\":true,\"status\":\"ok\"}";
        try (java.io.FileOutputStream file = new java.io.FileOutputStream(new java.io.File(directory, "engine-report.json"))) {
            file.write((report + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        System.out.println(report);

        chart.recycle(); graded.recycle(); untouched.recycle();
    }

    // ---- helpers -------------------------------------------------------------------

    /** Exercises the software-copy path with real Android pixels as well as host doubles. */
    static void zeroIntensityCopy(CubeLut lut) throws Exception {
        Bitmap input = chart(13, 9), smaller = chart(5, 3);
        input.setHasAlpha(false); smaller.setHasAlpha(false);
        input.setDensity(640); smaller.setDensity(120);
        int[] original = pixels(input);
        try (LutEngine engine = new LutEngine(lut, 0f)) {
            Bitmap first = checkZeroCopy(engine, input, 1, false);
            Bitmap second = checkZeroCopy(engine, input, 2, false);
            check(first == second, "zero copy reuses its independent output between callbacks");
            Bitmap resized = checkZeroCopy(engine, smaller, 3, false);
            check(first.isRecycled() && resized != first, "zero copy rebinds Canvas after resizing");
            engine.reset(2, 90);
            Bitmap closed = checkZeroCopy(engine, input, 1, true);
            check(resized.isRecycled() && closed.isRecycled(), "callback close releases only after delivery completes");
            invalid(engine, input, 2, "zero-copy closed engine");
            check(java.util.Arrays.equals(original, pixels(input)), "copy and cloud-style output edits leave local input intact");
        }
        Bitmap alpha = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888);
        alpha.setPixels(new int[]{0x40204060, 0x80406080, 0xff203040, 0x00102030}, 0, 2, 0, 0, 2, 2);
        check(alpha.hasAlpha(), "transparent fixture must use the alpha fallback");
        int[] raw = pixels(alpha), expected = new int[raw.length];
        NativeLut.applyRaw(lut.samplesForEngine(), lut.size(), raw, expected, 0f);
        Bitmap opaque = runOnce(lut, alpha, 0f, 1);
        check(java.util.Arrays.equals(expected, pixels(opaque)), "transparent zero-strength input retains native opaque semantics");
        check(!opaque.hasAlpha(), "zero-strength output remains opaque");
        opaque.recycle(); alpha.recycle(); input.recycle(); smaller.recycle();
    }

    private static Bitmap checkZeroCopy(LutEngine engine, Bitmap input, long timestamp, boolean closeInside) {
        int[] original = pixels(input);
        AtomicReference<Bitmap> delivered = new AtomicReference<>();
        engine.process(input, timestamp, new FrameProcessor.Callback() {
            @Override public void onResult(Bitmap output, int mw, int mh, long inferenceNs,
                    long compositeNs, float min, float max, float mean, float fg, float bg) {
                delivered.set(output);
                check(output != input, "zero-strength output never aliases camera input");
                check(java.util.Arrays.equals(original, pixels(output)), "density-independent copy preserves every pixel");
                output.setPixels(new int[]{0xfffa1234}, 0, 1, 0, 0, 1, 1);
                check(java.util.Arrays.equals(original, pixels(input)), "output mutation cannot contaminate next local/cloud source");
                invalid(engine, input, timestamp + 1, "zero-copy callback keeps pending ownership");
                if (closeInside) {
                    engine.close();
                    check(!output.isRecycled(), "close during zero-copy callback defers recycling");
                    pixels(output);
                }
            }
            @Override public void onError(Throwable failure) { throw new AssertionError("zero copy failed", failure); }
        });
        check(delivered.get() != null, "zero copy delivers an output");
        return delivered.get();
    }

    /** Diagnostic only: compare two paths on identical opaque 640x480 pixels, without a speed threshold. */
    static String zeroCopyTiming(CubeLut lut) throws Exception {
        Bitmap input = chart(640, 480);
        int[] expected = pixels(input);
        for (int pixel : expected) if ((pixel >>> 24) != 255) throw new AssertionError("opaque timing fixture required");
        try (LutEngine engine = new LutEngine(lut, 0f)) {
            input.setHasAlpha(false);
            double[] copy = timeZeroFrames(engine, input, 1);
            Bitmap copied = runOnce(engine, input, 41);
            check(java.util.Arrays.equals(expected, pixels(copied)), "timed software copy preserves opaque pixels");
            copied.recycle();
            // Pixels stay fully opaque; only the metadata selects the existing native path.
            input.setHasAlpha(true);
            double[] nativePath = timeZeroFrames(engine, input, 100);
            Bitmap original = runOnce(engine, input, 140);
            check(java.util.Arrays.equals(expected, pixels(original)), "timed original path has identical opaque pixels");
            original.recycle();
            return "{\"width\":640,\"height\":480,\"warmupFrames\":8,\"samples\":32,"
                    + "\"copyAverageMs\":" + copy[0] + ",\"copyP95Ms\":" + copy[1]
                    + ",\"originalAverageMs\":" + nativePath[0] + ",\"originalP95Ms\":" + nativePath[1] + "}";
        } finally { input.recycle(); }
    }

    private static double[] timeZeroFrames(LutEngine engine, Bitmap input, long timestamp) {
        FrameProcessor.Callback sink = newSink(new AtomicReference<>());
        for (int i = 0; i < 8; i++) engine.process(input, timestamp++, sink);
        long[] samples = new long[32];
        long sum = 0;
        for (int i = 0; i < samples.length; i++) {
            long start = System.nanoTime();
            engine.process(input, timestamp++, sink);
            samples[i] = System.nanoTime() - start; sum += samples[i];
        }
        java.util.Arrays.sort(samples);
        return new double[]{sum / (samples.length * 1_000_000d), samples[30] / 1_000_000d};
    }

    static Bitmap runOnce(CubeLut lut, Bitmap input, float intensity, long ts) throws Exception {
        try (LutEngine engine = new LutEngine(lut, intensity)) {
            return runOnce(engine, input, ts);
        }
    }

    static Bitmap runOnce(LutEngine engine, Bitmap input, long ts) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Bitmap> result = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        engine.process(input, ts, new FrameProcessor.Callback() {
            @Override public void onResult(Bitmap output, int mw, int mh, long inferenceNs,
                    long compositeNs, float min, float max, float mean, float fg, float bg) {
                // Engine-owned output is only valid inside the callback.
                result.set(output.copy(Bitmap.Config.ARGB_8888, false));
                done.countDown();
            }
            @Override public void onError(Throwable failure) {
                error.set(failure); done.countDown();
            }
        });
        check(done.await(10, TimeUnit.SECONDS), "engine did not complete");
        if (error.get() != null) throw new AssertionError("engine reported " + error.get());
        return result.get();
    }

    static FrameProcessor.Callback newSink(AtomicReference<Bitmap> ignored) {
        return new FrameProcessor.Callback() {
            @Override public void onResult(Bitmap output, int mw, int mh, long inferenceNs,
                    long compositeNs, float min, float max, float mean, float fg, float bg) { }
            @Override public void onError(Throwable failure) {
                throw new AssertionError("unexpected engine error", failure);
            }
        };
    }

    static int[] pixels(Bitmap bitmap) {
        int[] out = new int[bitmap.getWidth() * bitmap.getHeight()];
        bitmap.getPixels(out, 0, bitmap.getWidth(), 0, 0, bitmap.getWidth(), bitmap.getHeight());
        return out;
    }

    /** Colour chart with greys, primaries and a ramp strip. */
    static Bitmap chart(int width, int height) {
        int[] patches = {
            0x000000, 0x333333, 0x666666, 0x999999, 0xcccccc, 0xffffff, 0xff0000, 0x00ff00,
            0x0000ff, 0xffff00, 0x00ffff, 0xff00ff, 0xff8000, 0x8000ff, 0x008080, 0x808000,
            0xc04020, 0x2040c0, 0x20c040, 0xc020c0, 0xffe0b0, 0xb0e0ff, 0x3a2a1a, 0x1a2a3a,
            0x804020, 0x408020, 0x204080, 0x808080, 0xa0a0a0, 0x606060, 0xf0f0f0, 0x101010,
        };
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        int[] out = new int[width * height];
        int patchW = Math.max(1, width / 8);
        int stripH = Math.max(8, height / 6);
        int bodyH = height - stripH;
        int patchH = Math.max(1, bodyH / 4);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int value;
                if (y >= bodyH) {
                    int band = (y - bodyH) * 4 / Math.max(1, stripH);
                    int t = x * 255 / Math.max(1, width - 1);
                    value = band == 0 ? (t << 16 | t << 8 | t)
                          : band == 1 ? (t << 16)
                          : band == 2 ? (t << 8)
                          : t;
                } else {
                    int px = Math.min(7, x / patchW), py = Math.min(3, y / patchH);
                    value = patches[(py * 8 + px) % patches.length];
                }
                out[y * width + x] = 0xff000000 | value;
            }
        }
        bitmap.setPixels(out, 0, width, 0, 0, width, height);
        return bitmap;
    }

    static void writePpm(String path, Bitmap bitmap) {
        int w = bitmap.getWidth(), h = bitmap.getHeight();
        int[] p = pixels(bitmap);
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(path)) {
            out.write(("P6\n" + w + " " + h + "\n255\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            byte[] rgb = new byte[w * h * 3];
            for (int i = 0; i < p.length; i++) {
                rgb[i * 3] = (byte) ((p[i] >> 16) & 255);
                rgb[i * 3 + 1] = (byte) ((p[i] >> 8) & 255);
                rgb[i * 3 + 2] = (byte) (p[i] & 255);
            }
            out.write(rgb);
        } catch (java.io.IOException e) {
            throw new RuntimeException(e);
        }
    }
}

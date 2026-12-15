// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.camera.effect;

import android.graphics.Bitmap;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;
import org.taku.camera.lut.CubeLut;
import org.taku.camera.lut.NativeLut;
import org.taku.camera.lut.RecipeLut;

/** Camera-free real Bitmap/JNI checks, using a fixed generated colour chart only. */
public final class RecipeDeviceCheck {
    private RecipeDeviceCheck() { }

    /** Invoke before EffectService initializes ActivityThread or a main Looper. */
    public static void run(String recipePathA, String recipePathB, String outputPath) throws Exception {
        requireDomain();
        RecipeLut.Result a = RecipeLut.compile(readRecipe(recipePathA));
        RecipeLut.Result b = RecipeLut.compile(readRecipe(recipePathB));
        if (a.recipeSha256.equals(b.recipeSha256)) throw new IllegalArgumentException("Two distinct recipes required");
        File output = new File(outputPath);
        if (!output.isDirectory() && !output.mkdirs()) throw new IllegalArgumentException("output directory");
        File reportFile = new File(output, "recipe-device-report.json");
        if (reportFile.exists()) throw new IllegalArgumentException("Use a fresh recipe self-check output");
        android.os.Looper.prepareMainLooper();
        Class.forName("android.app.ActivityThread").getMethod("systemMain").invoke(null);
        NativeLut.requireAvailable();

        final int width = 128, height = 96;
        int[] source = syntheticPixels(width, height);
        Bitmap input = Bitmap.createBitmap(source, width, height, Bitmap.Config.ARGB_8888);
        JSONArray steps = new JSONArray();
        int[] first = null, second = null, repeated = null;
        try (LutEngine engine = new LutEngine(a.lut, 1f)) {
            engine.prepare(width, height);
            RecipeLut.Result[] sequence = {a, b, a};
            for (int index = 0; index < sequence.length; index++) {
                RecipeLut.Result recipe = sequence[index];
                engine.setLut(recipe.lut);
                int[] actual = process(engine, input, index + 1L);
                assertReference(recipe.lut, source, actual, 1f);
                if (index == 0) first = actual;
                else if (index == 1) second = actual;
                else repeated = actual;
                steps.put(step(recipe, actual, 1f));
            }
            if (!Arrays.equals(first, repeated)) throw new AssertionError("A-B-A did not restore exact A pixels");
            if (Arrays.equals(first, second)) throw new AssertionError("Recipes produced identical synthetic chart output");
            // Mixing is checked on both actual JNI/Bitmap results and CPU reference.
            for (RecipeLut.Result recipe : new RecipeLut.Result[]{a, b}) {
                engine.setLut(recipe.lut);
                for (float intensity : new float[]{0f, .5f}) {
                    engine.setIntensity(intensity);
                    int[] actual = process(engine, input, steps.length() + 1L);
                    assertReference(recipe.lut, source, actual, intensity);
                    if (intensity == 0f && !Arrays.equals(source, actual))
                        throw new AssertionError("Zero intensity changed synthetic pixels");
                    steps.put(step(recipe, actual, intensity));
                }
            }
        } finally { input.recycle(); }
        int different = 0;
        for (int index = 0; index < first.length; index++) if (first[index] != second[index]) different++;
        JSONObject report = new JSONObject().put("schema", "taku.recipe-device-check.v1")
                .put("status", "ok").put("syntheticOnly", true).put("cameraOpened", false)
                .put("savedImages", false).put("width", width).put("height", height)
                .put("nativeMatchesJavaReference", true).put("restoredAExactly", true)
                .put("differentRecipePixels", different).put("inputArgbSha256", pixelHash(source))
                .put("steps", steps);
        byte[] text = (report.toString(2) + "\n").getBytes(StandardCharsets.UTF_8);
        try (FileOutputStream file = new FileOutputStream(reportFile)) { file.write(text); file.getFD().sync(); }
        System.out.println(report.toString());
    }

    private static String readRecipe(String path) throws Exception {
        File file = new File(path);
        if (file.length() < 2 || file.length() > 65536) throw new IllegalArgumentException("bounded recipe JSON required");
        try (FileInputStream input = new FileInputStream(file)) {
            byte[] bytes = new byte[65537];
            int count = 0, read;
            while (count < bytes.length && (read = input.read(bytes, count, bytes.length - count)) != -1) count += read;
            if (count > 65536) throw new IllegalArgumentException("recipe grew beyond byte limit");
            return new String(bytes, 0, count, StandardCharsets.UTF_8);
        }
    }

    private static void requireDomain() throws Exception {
        if (android.os.Process.myUid() != 0) throw new SecurityException("Explicit UID0 required");
        String context;
        try (FileInputStream file = new FileInputStream("/proc/self/attr/current")) {
            context = new String(file.readAllBytes(), StandardCharsets.UTF_8);
        }
        if (context.endsWith("\0")) context = context.substring(0, context.length() - 1);
        if (!"u:r:taku_camera_effect:s0".equals(context)) throw new SecurityException("Dedicated effect domain required");
    }

    private static int[] process(LutEngine engine, Bitmap input, long timestamp) throws Exception {
        final int[][] pixels = new int[1][];
        final Throwable[] failure = new Throwable[1];
        engine.process(input, timestamp, new FrameProcessor.Callback() {
            @Override public void onResult(Bitmap result, int mw, int mh, long inference, long composite,
                    float min, float max, float mean, float foreground, float background) {
                pixels[0] = new int[result.getWidth() * result.getHeight()];
                result.getPixels(pixels[0], 0, result.getWidth(), 0, 0, result.getWidth(), result.getHeight());
            }
            @Override public void onError(Throwable error) { failure[0] = error; }
        });
        if (failure[0] != null) throw new AssertionError("Actual Bitmap/JNI processing failed", failure[0]);
        if (pixels[0] == null) throw new AssertionError("Synchronous LUT callback missing");
        return pixels[0];
    }

    private static void assertReference(CubeLut lut, int[] source, int[] actual, float intensity) {
        int[] expected = new int[source.length];
        lut.apply(source, expected, intensity, null);
        if (!Arrays.equals(expected, actual)) {
            int different = 0;
            for (int index = 0; index < expected.length; index++) if (expected[index] != actual[index]) different++;
            throw new AssertionError("Bitmap/JNI differs from Java CPU reference: " + different);
        }
    }

    private static JSONObject step(RecipeLut.Result recipe, int[] pixels, float intensity) throws Exception {
        return new JSONObject().put("recipe_sha256", recipe.recipeSha256)
                .put("lut_sha256", sha(recipe.cubeText.getBytes(StandardCharsets.UTF_8)))
                .put("builder_version", 1).put("intensity", intensity)
                .put("outputArgbSha256", pixelHash(pixels));
    }

    /** Stable chart for the independent host CPU oracle; no image input is accepted. */
    public static int[] syntheticPixels(int width, int height) {
        int[] output = new int[width * height];
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
            int r = x * 255 / (width - 1), g = y * 255 / (height - 1);
            int b = (x * 37 + y * 73) & 255;
            if (y < height / 4) { r = x * 255 / (width - 1); g = r; b = r; }
            output[y * width + x] = 0xff000000 | r << 16 | g << 8 | b;
        }
        return output;
    }

    private static String pixelHash(int[] pixels) throws Exception {
        byte[] bytes = new byte[pixels.length * 4];
        for (int index = 0; index < pixels.length; index++) {
            int value = pixels[index];
            bytes[index * 4] = (byte) (value >>> 24); bytes[index * 4 + 1] = (byte) (value >>> 16);
            bytes[index * 4 + 2] = (byte) (value >>> 8); bytes[index * 4 + 3] = (byte) value;
        }
        return sha(bytes);
    }

    private static String sha(byte[] bytes) throws Exception {
        StringBuilder output = new StringBuilder();
        for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes))
            output.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
        return output.toString();
    }
}

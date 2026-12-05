// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.camera.effect;

/** Android-free Vela d075600 portrait math. Coordinates use pixel centers and top-left rows.
 * Vela quantizes ML Kit floats to unsigned LUMINANCE8, samples with GL_LINEAR/clamp-to-edge,
 * then applies smoothstep(.25,.8). No timestamp/history or stale-mask reuse occurs here.
 */
public final class PortraitCompositor {
    private PortraitCompositor() { }

    public static final class Stats {
        public final float min, max, mean, foregroundRatio, backgroundRatio, personRatio;
        public final boolean personPresent;
        private Stats(float min, float max, float mean, float foreground, float person) {
            this.min = min; this.max = max; this.mean = mean;
            foregroundRatio = foreground; backgroundRatio = 1 - foreground;
            personRatio = person; personPresent = person >= .01f;
        }
    }

    public static void requireRotation(int rotation) {
        if (rotation != 0 && rotation != 90 && rotation != 180 && rotation != 270)
            throw new IllegalArgumentException("rotation must be 0/90/180/270");
    }

    /** Exactly Vela PortraitMask.confidenceByte, including its nonfinite-to-zero policy. */
    public static int confidenceByte(float value) {
        return (int) (clampConfidence(value) * 255f);
    }

    private static float clampConfidence(float value) {
        return Float.isFinite(value) ? Math.max(0f, Math.min(1f, value)) : 0f;
    }

    public static float smoothstep(float confidence) {
        float t = Math.max(0f, Math.min(1f, (confidence - .25f) / (.8f - .25f)));
        return t * t * (3f - 2f * t);
    }

    public static Stats analyzeMask(float[] mask, int maskWidth, int maskHeight) {
        requireMask(mask, maskWidth, maskHeight);
        float min = 1f, max = 0f;
        double sum = 0;
        int foreground = 0, person = 0;
        for (float raw : mask) {
            float confidence = clampConfidence(raw);
            min = Math.min(min, confidence); max = Math.max(max, confidence); sum += confidence;
            if (confidence > .5f) foreground++;
            if (confidence > .65f) person++;
        }
        return new Stats(min, max, (float) (sum / mask.length),
                foreground / (float) mask.length, person / (float) mask.length);
    }

    public static void quantizeMask(float[] mask, byte[] destination) {
        if (mask == null || destination == null || mask.length != destination.length)
            throw new IllegalArgumentException("mask storage size");
        for (int i = 0; i < mask.length; i++) destination[i] = (byte) confidenceByte(mask[i]);
    }

    /** rawX/rawY are zero-based pixel indices, not normalized coordinates. */
    public static float sampleMask(float[] mask, int mw, int mh, int rawX, int rawY,
            int rawWidth, int rawHeight, int rotation) {
        requireMask(mask, mw, mh); requireRotation(rotation);
        requirePoint(rawX, rawY, rawWidth, rawHeight);
        float u = (rawX + .5f) / rawWidth, v = (rawY + .5f) / rawHeight;
        float a = u, b = v;
        if (rotation == 90) { a = 1 - v; b = u; }
        else if (rotation == 180) { a = 1 - u; b = 1 - v; }
        else if (rotation == 270) { a = v; b = 1 - u; }
        float x = a * mw - .5f, y = b * mh - .5f;
        int x0 = (int) Math.floor(x), y0 = (int) Math.floor(y);
        float tx = x - x0, ty = y - y0;
        float top = lerp(confidenceByte(mask[index(x0, y0, mw, mh)]),
                confidenceByte(mask[index(x0 + 1, y0, mw, mh)]), tx);
        float bottom = lerp(confidenceByte(mask[index(x0, y0 + 1, mw, mh)]),
                confidenceByte(mask[index(x0 + 1, y0 + 1, mw, mh)]), tx);
        return lerp(top, bottom, ty) / 255f;
    }

    /** One immutable geometry plan: storage is O(width + height), never a full-frame table.
     * Pixel-center and float-operation order match compositeQuantized's reference path.
     * Owners retain only their current geometry and replace it when any dimension/rotation changes.
     */
    public static final class SamplingPlan {
        public final int width, height, maskWidth, maskHeight, rotation;
        private final Axis horizontal, vertical;
        private final boolean swapped;

        public SamplingPlan(int width, int height, int maskWidth, int maskHeight, int rotation) {
            pixels(width, height); pixels(maskWidth, maskHeight); requireRotation(rotation);
            this.width = width; this.height = height;
            this.maskWidth = maskWidth; this.maskHeight = maskHeight; this.rotation = rotation;
            swapped = rotation == 90 || rotation == 270;
            // For 90/270 the raw horizontal axis selects mask ROWS, and vice versa.
            horizontal = new Axis(width, swapped ? maskHeight : maskWidth,
                    rotation == 180 || rotation == 270, swapped ? maskWidth : 1);
            vertical = new Axis(height, swapped ? maskWidth : maskHeight,
                    rotation == 90 || rotation == 180, swapped ? 1 : maskWidth);
        }

        public boolean matches(int width, int height, int maskWidth, int maskHeight, int rotation) {
            return this.width == width && this.height == height && this.maskWidth == maskWidth &&
                    this.maskHeight == maskHeight && this.rotation == rotation;
        }
    }

    private static final class Axis {
        final int[] low, high;
        final float[] weight;
        Axis(int extent, int maskExtent, boolean flipped, int stride) {
            low = new int[extent]; high = new int[extent]; weight = new float[extent];
            float step = 1f / extent;
            for (int i = 0; i < extent; i++) {
                float coordinate = (i + .5f) * step;
                if (flipped) coordinate = 1 - coordinate;
                float sample = coordinate * maskExtent - .5f;
                int floor = (int) Math.floor(sample);
                weight[i] = sample - floor;
                low[i] = Math.max(0, Math.min(maskExtent - 1, floor)) * stride;
                high[i] = Math.max(0, Math.min(maskExtent - 1, floor + 1)) * stride;
            }
        }
    }

    /** Cached byte-mask path. Interpolation/alpha/RGB rounding retain the reference order. */
    public static void compositeQuantized(int[] source, int[] background, int color,
            byte[] mask, SamplingPlan plan, boolean personPresent, int[] output) {
        if (plan == null) throw new IllegalArgumentException("sampling plan required");
        int count = pixels(plan.width, plan.height);
        if (source == null || output == null || source.length != count || output.length != count ||
                (background != null && background.length != count) || mask == null ||
                mask.length != pixels(plan.maskWidth, plan.maskHeight))
            throw new IllegalArgumentException("composite storage size");
        if (!personPresent) {
            for (int i = 0; i < count; i++) output[i] = source[i] | 0xff000000;
            return;
        }
        int[] horizontalLow = plan.horizontal.low, horizontalHigh = plan.horizontal.high;
        int[] verticalLow = plan.vertical.low, verticalHigh = plan.vertical.high;
        float[] horizontalWeight = plan.horizontal.weight, verticalWeight = plan.vertical.weight;
        if (!plan.swapped) {
            for (int y = 0, i = 0; y < plan.height; y++) {
                int rowLow = verticalLow[y], rowHigh = verticalHigh[y];
                float ty = verticalWeight[y];
                for (int x = 0; x < plan.width; x++, i++) {
                    int colLow = horizontalLow[x], colHigh = horizontalHigh[x];
                    float tx = horizontalWeight[x];
                    float top = lerp(mask[rowLow + colLow] & 255, mask[rowLow + colHigh] & 255, tx);
                    float bottom = lerp(mask[rowHigh + colLow] & 255, mask[rowHigh + colHigh] & 255, tx);
                    float alpha = smoothstep(lerp(top, bottom, ty) / 255f);
                    int src = source[i], bg = background == null ? color : background[i];
                    if (alpha == 0f) { output[i] = bg | 0xff000000; continue; }
                    if (alpha == 1f) { output[i] = src | 0xff000000; continue; }
                    int r = Math.round(lerp((bg >>> 16) & 255, (src >>> 16) & 255, alpha));
                    int g = Math.round(lerp((bg >>> 8) & 255, (src >>> 8) & 255, alpha));
                    int blue = Math.round(lerp(bg & 255, src & 255, alpha));
                    output[i] = 0xff000000 | r << 16 | g << 8 | blue;
                }
            }
        } else {
            for (int y = 0, i = 0; y < plan.height; y++) {
                int colLow = verticalLow[y], colHigh = verticalHigh[y];
                float tx = verticalWeight[y];
                for (int x = 0; x < plan.width; x++, i++) {
                    int rowLow = horizontalLow[x], rowHigh = horizontalHigh[x];
                    float ty = horizontalWeight[x];
                    float top = lerp(mask[rowLow + colLow] & 255, mask[rowLow + colHigh] & 255, tx);
                    float bottom = lerp(mask[rowHigh + colLow] & 255, mask[rowHigh + colHigh] & 255, tx);
                    float alpha = smoothstep(lerp(top, bottom, ty) / 255f);
                    int src = source[i], bg = background == null ? color : background[i];
                    if (alpha == 0f) { output[i] = bg | 0xff000000; continue; }
                    if (alpha == 1f) { output[i] = src | 0xff000000; continue; }
                    int r = Math.round(lerp((bg >>> 16) & 255, (src >>> 16) & 255, alpha));
                    int g = Math.round(lerp((bg >>> 8) & 255, (src >>> 8) & 255, alpha));
                    int blue = Math.round(lerp(bg & 255, src & 255, alpha));
                    output[i] = 0xff000000 | r << 16 | g << 8 | blue;
                }
            }
        }
    }

    /** Original per-pixel path retained as a scalar reference and compatibility entry point. */
    public static void compositeQuantized(int[] source, int[] background, int color,
            int width, int height, byte[] mask, int mw, int mh, int rotation,
            boolean personPresent, int[] output) {
        requireRotation(rotation);
        int count = pixels(width, height);
        if (source == null || output == null || source.length != count || output.length != count ||
                (background != null && background.length != count) || mask == null ||
                mask.length != pixels(mw, mh)) throw new IllegalArgumentException("composite storage size");
        if (!personPresent) {
            for (int i = 0; i < count; i++) output[i] = source[i] | 0xff000000;
            return;
        }
        float du = 1f / width, dv = 1f / height;
        for (int y = 0, i = 0; y < height; y++) {
            float v = (y + .5f) * dv;
            for (int x = 0; x < width; x++, i++) {
                float u = (x + .5f) * du;
                float a = u, b = v;
                // Vela FilterProcessor maskRotation maps sensor UV into the upright model mask.
                if (rotation == 90) { a = 1 - v; b = u; }
                else if (rotation == 180) { a = 1 - u; b = 1 - v; }
                else if (rotation == 270) { a = v; b = 1 - u; }
                float alpha = smoothstep(sampleQuantized(mask, mw, mh, a, b));
                int src = source[i], bg = background == null ? color : background[i];
                int r = Math.round(lerp((bg >>> 16) & 255, (src >>> 16) & 255, alpha));
                int g = Math.round(lerp((bg >>> 8) & 255, (src >>> 8) & 255, alpha));
                int blue = Math.round(lerp(bg & 255, src & 255, alpha));
                output[i] = 0xff000000 | r << 16 | g << 8 | blue;
            }
        }
    }

    /** Convenience host-test entry; production reuses its quantized mask storage. */
    public static Stats composite(int[] source, int[] background, int color, int width, int height,
            float[] mask, int mw, int mh, int rotation, int[] output) {
        Stats stats = analyzeMask(mask, mw, mh);
        byte[] quantized = new byte[mask.length]; quantizeMask(mask, quantized);
        compositeQuantized(source, background, color, width, height, quantized, mw, mh,
                rotation, stats.personPresent, output);
        return stats;
    }

    private static float sampleQuantized(byte[] mask, int mw, int mh, float u, float v) {
        float x = u * mw - .5f, y = v * mh - .5f;
        int x0 = (int) Math.floor(x), y0 = (int) Math.floor(y);
        float tx = x - x0, ty = y - y0;
        float top = lerp(mask[index(x0, y0, mw, mh)] & 255,
                mask[index(x0 + 1, y0, mw, mh)] & 255, tx);
        float bottom = lerp(mask[index(x0, y0 + 1, mw, mh)] & 255,
                mask[index(x0 + 1, y0 + 1, mw, mh)] & 255, tx);
        return lerp(top, bottom, ty) / 255f;
    }

    private static float lerp(float a, float b, float t) { return a + (b - a) * t; }
    private static int index(int x, int y, int w, int h) {
        return Math.max(0, Math.min(h - 1, y)) * w + Math.max(0, Math.min(w - 1, x));
    }
    private static int pixels(int width, int height) {
        if (width <= 0 || height <= 0 || (long) width * height > 4194304)
            throw new IllegalArgumentException("invalid dimensions");
        return width * height;
    }
    private static void requireMask(float[] mask, int mw, int mh) {
        if (mask == null || mask.length != pixels(mw, mh)) throw new IllegalArgumentException("mask size");
    }
    private static void requirePoint(int x, int y, int w, int h) {
        pixels(w, h);
        if (x < 0 || y < 0 || x >= w || y >= h) throw new IllegalArgumentException("pixel outside input");
    }
}

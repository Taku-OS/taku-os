// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.camera.lut;

/** Allocation-free per-frame spatial pass, after full-strength colour grading. */
public final class NativeCrt {
    private NativeCrt() { }
    public static void apply(int[] original, int[] graded, int[] output, int width, int height,
            int rotation, CrtProfile effects, float mix, long timestampMs) {
        NativeLut.requireAvailable();
        if (effects == null || original == null || graded == null || output == null)
            throw new IllegalArgumentException("CRT profile and buffers required");
        if (width < 1 || height < 1 || width > 1280 || height > 960 ||
                original.length != width * height || graded.length != original.length || output.length != original.length)
            throw new IllegalArgumentException("CRT dimensions/buffer mismatch");
        if (output == original || output == graded) throw new IllegalArgumentException("CRT output must not alias input");
        if (rotation != 0 && rotation != 90 && rotation != 180 && rotation != 270)
            throw new IllegalArgumentException("CRT rotation must be 0/90/180/270");
        if (!Float.isFinite(mix) || mix < 0 || mix > 1 || timestampMs < 0)
            throw new IllegalArgumentException("CRT mix/timestamp outside range");
        if (mix == 0) { System.arraycopy(original, 0, output, 0, output.length); return; }
        int scale = Math.min(width, height);
        int pixel = effects.enabled && effects.pixelSize > 1 ? Math.max(1, (effects.pixelSize * scale + 240) / 480) : 1;
        int grain = effects.enabled && effects.noiseAmount > 0 ? (int)Math.rint(effects.grainSize) : 1;
        applyNative(original, graded, output, width, height, rotation, pixel, Math.max(2, (4 * scale + 240) / 480),
            effects.enabled ? (int)Math.round(effects.scanlineStrength * 65536) : 0,
            effects.enabled ? (int)Math.round(effects.noiseAmount * 255) : 0,
            grain, effects.enabled ? (int)Math.round(effects.grainRoughness * 255) : 0,
            effects.enabled ? effects.curvature : 0, effects.enabled ? effects.palette : NO_PALETTE,
            (int)Math.round((double)mix * 65536), (int)(timestampMs / 33));
    }
    private static final int[] NO_PALETTE = new int[0];
    private static native void applyNative(int[] original, int[] graded, int[] output, int width, int height,
        int rotation, int pixel, int period, int scan, int noise, int grainSize, int grainRoughness,
        double curvature, int[] palette, int mix, int seed);
}

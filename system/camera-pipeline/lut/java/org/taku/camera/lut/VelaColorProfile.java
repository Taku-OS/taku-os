// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.camera.lut;

/**
 * Pure-Java port of Vela's CameraProfile.matrix(), including float operation order.
 * Source: system/camera/src/main/java/ai/taku/camera/CameraProfile.kt
 * Commit: d075600fa6f6c8d656b729dbe040bc73df0d6f2f (dev/vela).
 * Source SHA256: ed9c83895a49fcdc90f6481b0d60adc62fbe40fa84275e56048197827425aadb.
 * Internal Taku source; this shares the primitives, not the CameraX/Compose UI.
 */
@SuppressWarnings("strictfp")
public strictfp final class VelaColorProfile {
    public static final String SOURCE_COMMIT = "d075600fa6f6c8d656b729dbe040bc73df0d6f2f";
    public static final String SOURCE_PATH = "system/camera/src/main/java/ai/taku/camera/CameraProfile.kt";
    public static final String SOURCE_SHA256 = "ed9c83895a49fcdc90f6481b0d60adc62fbe40fa84275e56048197827425aadb";
    public final String filter;
    public final float intensity, exposure, saturation;

    public VelaColorProfile(String filter, float intensity, float exposure, float saturation) {
        if (!("original".equals(filter) || "cool".equals(filter) || "warm".equals(filter) || "mono".equals(filter)))
            throw new IllegalArgumentException("basic.filter must be original, cool, warm or mono");
        require(intensity, 0f, 1f, "basic.intensity");
        require(exposure, -1f, 1f, "basic.exposure");
        require(saturation, 0f, 2f, "basic.saturation");
        this.filter = filter; this.intensity = intensity; this.exposure = exposure; this.saturation = saturation;
    }

    private static void require(float value, float min, float max, String field) {
        if (!Float.isFinite(value) || value < min || value > max)
            throw new IllegalArgumentException(field + " outside " + min + ".." + max);
    }

    public static float[] identity() {
        return new float[]{1f,0f,0f,0f,0f, 0f,1f,0f,0f,0f, 0f,0f,1f,0f,0f, 0f,0f,0f,1f,0f};
    }

    /** Row-major 4x5; offsets use 0..255, exactly as Vela GPU/JPEG callers expect. */
    public float[] matrix() {
        float[] identity = identity(), preset;
        switch (filter) {
            case "cool": preset = new float[]{.9f,0f,0f,0f,0f, 0f,1f,0f,0f,0f, 0f,0f,1.12f,0f,3f, 0f,0f,0f,1f,0f}; break;
            case "warm": preset = new float[]{1.12f,0f,0f,0f,3f, 0f,1.02f,0f,0f,0f, 0f,0f,.88f,0f,0f, 0f,0f,0f,1f,0f}; break;
            case "mono": preset = new float[]{.2126f,.7152f,.0722f,0f,0f, .2126f,.7152f,.0722f,0f,0f,
                    .2126f,.7152f,.0722f,0f,0f, 0f,0f,0f,1f,0f}; break;
            default: preset = identity;
        }
        float[] blended = new float[20];
        for (int i = 0; i < 20; i++) blended[i] = identity[i] + (preset[i] - identity[i]) * intensity;
        float s = saturation, r = .2126f * (1-s), g = .7152f * (1-s), b = .0722f * (1-s);
        float[] sat = {r+s,g,b,0f,0f, r,g+s,b,0f,0f, r,g,b+s,0f,0f, 0f,0f,0f,1f,0f};
        float[] result = multiply(sat, blended);
        float gain = (float) Math.pow(2.0, (double) exposure);
        for (int row = 0; row < 3; row++) for (int col = 0; col < 5; col++) result[row*5+col] *= gain;
        return result;
    }

    private static float[] multiply(float[] a, float[] b) {
        float[] result = new float[20];
        for (int index = 0; index < 20; index++) {
            int row = index/5, col = index%5;
            float value = col == 4 ? a[row*5+4] : 0f;
            for (int k = 0; k < 4; k++) value += a[row*5+k] * b[k*5+col];
            result[index] = value;
        }
        return result;
    }
}

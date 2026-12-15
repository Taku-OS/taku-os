// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.camera.lut;

/**
 * JNI binding for the native trilinear lookup. Loads the shared object named by the
 * {@code taku.lut.library} system property, or {@code libtakulut} from the default path.
 *
 * <p>Loading is explicit and failure is loud. A silent fall back to the Java path would
 * hide the exact thing this class exists to measure.
 */
public final class NativeLut {
    /** Pin wall/CPU, core wall/CPU, release wall/CPU, copied-array bitmask.
     * CPU intervals cover only the current calling thread. Copy bits are
     * source=1, destination=2, cube=4, optional identity=8. */
    public static final int LEGACY_DIAGNOSTIC_FIELDS = 7;
    public static final int POOL_DIAGNOSTIC_FIELDS = 24;
    /** The original seven JNI fields precede the optional fixed pool schema.
     * Worker work CPU is measured by that worker; caller CPU is not total CPU.
     * Dispatch-to-worker-start delay is wall time only, never cross-thread CPU. */
    public static final int DIAGNOSTIC_FIELDS = LEGACY_DIAGNOSTIC_FIELDS + POOL_DIAGNOSTIC_FIELDS;
    private NativeLut() { }

    private static final boolean LOADED;
    private static final String LOAD_ERROR;

    static {
        String requested = System.getProperty("taku.lut.library", "takulut");
        boolean loaded = false;
        String error = null;
        try {
            System.loadLibrary(requested);
            loaded = true;
        } catch (UnsatisfiedLinkError e) {
            error = e.getMessage();
        }
        LOADED = loaded;
        LOAD_ERROR = error;
    }

    public static boolean isAvailable() { return LOADED; }

    /** Null when the library loaded; otherwise the LinkageError message. */
    public static String loadError() { return LOAD_ERROR; }

    public static void requireAvailable() {
        if (!LOADED)
            throw new UnsatisfiedLinkError("native LUT library unavailable: " + LOAD_ERROR);
    }

    /** Same contract as {@link CubeLut#apply}. Bit-exact with it. */
    public static void apply(CubeLut lut, int[] source, int[] output, float intensity,
            int[] identity) {
        requireAvailable();
        if (source == null || output == null) throw new IllegalArgumentException("pixel buffers required");
        if (source.length != output.length) throw new IllegalArgumentException("pixel buffer length mismatch");
        if (identity != null && identity.length != source.length)
            throw new IllegalArgumentException("identity buffer length mismatch");
        if (!(intensity >= 0f && intensity <= 1f))
            throw new IllegalArgumentException("intensity must be 0...1");
        float[] cube = lut.samples();
        applyCritical(source, output, source.length, cube, lut.size(), intensity, identity);
    }

    /**
     * Per-frame entry for callers that hold the cube array themselves. Skips the
     * {@link CubeLut} lookups, which matter only when the same code runs many times per
     * frame; here it is once per frame at most.
     */
    public static void applyRaw(float[] cube, int size, int[] source, int[] output,
            float intensity) {
        requireAvailable();
        if (cube == null || source == null || output == null)
            throw new IllegalArgumentException("cube and pixel buffers required");
        if (source.length != output.length) throw new IllegalArgumentException("pixel buffer length mismatch");
        if (!(intensity >= 0f && intensity <= 1f))
            throw new IllegalArgumentException("intensity must be 0...1");
        applyCritical(source, output, source.length, cube, size, intensity, null);
    }

    /** Optional caller-owned diagnostics. Null retains the original uninstrumented entry. */
    public static void applyRaw(float[] cube, int size, int[] source, int[] output,
            float intensity, long[] diagnostics) {
        if (diagnostics == null) {
            applyRaw(cube, size, source, output, intensity);
            return;
        }
        requireAvailable();
        if (diagnostics.length != LEGACY_DIAGNOSTIC_FIELDS && diagnostics.length != DIAGNOSTIC_FIELDS)
            throw new IllegalArgumentException("LUT diagnostic buffer must have 7 or 31 entries");
        if (cube == null || source == null || output == null)
            throw new IllegalArgumentException("cube and pixel buffers required");
        if (source.length != output.length) throw new IllegalArgumentException("pixel buffer length mismatch");
        if (!(intensity >= 0f && intensity <= 1f))
            throw new IllegalArgumentException("intensity must be 0...1");
        java.util.Arrays.fill(diagnostics, 0);
        applyCriticalDiagnostic(source, output, source.length, cube, size, intensity, null, diagnostics);
    }

    /** Single-colour lookup, for the bit-exact comparison harness. */
    public static float[] lookup(CubeLut lut, float r, float g, float b) {
        requireAvailable();
        float[] out = new float[3];
        lookup(lut.samples(), lut.size(), r, g, b, out);
        return out;
    }

    private static native void applyCritical(int[] src, int[] dst, int n, float[] samples,
            int size, float intensity, int[] identity);

    private static native void applyCriticalDiagnostic(int[] src, int[] dst, int n, float[] samples,
            int size, float intensity, int[] identity, long[] diagnostics);

    private static native void lookup(float[] samples, int size, float r, float g, float b,
            float[] out);
}

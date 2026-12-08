// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.camera.lut;

/**
 * Android-free 3D LUT lookup over the Adobe/Blackmagic .cube text format.
 *
 * <p>Storage is a flat float cube ordered blue-fastest, matching .cube's line order:
 * red index slowest, then green, then blue. Application is trilinear over callers'
 * already-decoded 0...1 RGB. This class performs no transfer-function, primaries, or
 * gamut mapping: whatever space the LUT samples belong to is the caller's contract.
 *
 * <p>Not supported and rejected rather than approximated: 1D LUTs, {@code LUT_1D_*},
 * shaper notes, non-identity domains outside [0,1], and any size whose byte budget
 * exceeds {@link #MAX_ENTRIES}.
 */
public final class CubeLut {
    /** 65 cubed is the largest production size Taku plans for; 17.6M floats fits a 64MB budget. */
    public static final int MAX_SIZE = 65;
    public static final int MAX_ENTRIES = MAX_SIZE * MAX_SIZE * MAX_SIZE;
    private static final int MAX_TEXT_BYTES = 32 * 1024 * 1024;

    private final int size;
    private final int lastIndex;
    private final float[] samples;
    private final String title;

    private CubeLut(int size, float[] samples, String title) {
        this.size = size;
        this.lastIndex = size - 1;
        this.samples = samples;
        this.title = title;
    }

    /** First-party builder path; public text parsing keeps its independent validation.
     * Copy before validating values so callers cannot change this cube through
     * the input array, including during validation. No numeric conversion occurs.
     */
    static CubeLut fromBuilderSamples(int size, float[] samples, String title) {
        if (size < 2 || size > MAX_SIZE)
            throw new IllegalArgumentException("builder size must be 2..." + MAX_SIZE);
        int length = size * size * size * 3;
        if (samples == null || samples.length != length)
            throw new IllegalArgumentException("builder samples must match size^3*3");
        if (title == null || title.isEmpty() || title.length() > 256)
            throw new IllegalArgumentException("builder title must be 1...256 characters");
        for (int i = 0; i < title.length(); i++) {
            char value = title.charAt(i);
            if (value < 0x20 || value == 0x7f || value == '"')
                throw new IllegalArgumentException("builder title contains an unsupported character");
        }
        float[] owned = samples.clone();
        for (float value : owned) {
            if (!Float.isFinite(value) || value < 0f || value > 1f)
                throw new IllegalArgumentException("builder samples must be finite in 0...1");
        }
        return new CubeLut(size, owned, title);
    }

    public int size() { return size; }
    public int entryCount() { return samples.length / 3; }
    public String title() { return title; }

    /**
     * Raw cube storage, blue-fastest, {@code size^3*3} floats. Package-private and
     * returned without copying so the native binding can pin it directly; callers
     * outside this package must go through {@link #lookup} or {@link #apply}.
     */
    float[] samples() { return samples; }

    /**
     * Same storage for callers in other packages that drive the JNI binding once per frame
     * and must not pay for a defensive copy. The array is never mutated after parsing.
     */
    public float[] samplesForEngine() { return samples; }

    /** Parses UTF-8 .cube text. Throws IllegalArgumentException with a field-level reason. */
    public static CubeLut parse(String text) {
        if (text == null) throw new IllegalArgumentException("cube text required");
        if (text.length() == 0) throw new IllegalArgumentException("cube text is empty");
        String title = null;
        int declared = -1;
        float[] samples = null;
        int written = 0;
        boolean identityDomain = true;
        int lineNumber = 0;
        for (String raw : text.split("\n", -1)) {
            lineNumber++;
            String line = raw;
            int comment = line.indexOf('#');
            if (comment >= 0) line = line.substring(0, comment);
            line = line.trim();
            if (line.isEmpty()) continue;
            String upper = line.toUpperCase(java.util.Locale.ROOT);
            if (upper.startsWith("TITLE")) {
                title = parseTitle(line, lineNumber);
                continue;
            }
            if (upper.startsWith("LUT_3D_SIZE")) {
                if (declared >= 0)
                    throw new IllegalArgumentException("duplicate LUT_3D_SIZE at line " + lineNumber);
                declared = parseSize(line, lineNumber);
                if (declared * declared * declared > MAX_ENTRIES)
                    throw new IllegalArgumentException("LUT_3D_SIZE exceeds " + MAX_SIZE + " at line " + lineNumber);
                samples = new float[declared * declared * declared * 3];
                continue;
            }
            if (upper.startsWith("DOMAIN_MIN") || upper.startsWith("DOMAIN_MAX")) {
                if (declared >= 0)
                    throw new IllegalArgumentException("DOMAIN_* must precede LUT_3D_SIZE at line " + lineNumber);
                identityDomain &= isIdentityDomain(line, lineNumber);
                continue;
            }
            if (declared < 0) {
                if (upper.startsWith("LUT_1D") || upper.startsWith("LUT_1D_SIZE"))
                    throw new IllegalArgumentException("1D LUTs are unsupported at line " + lineNumber);
                throw new IllegalArgumentException("unsupported or missing header at line " + lineNumber + ": " + line);
            }
            if (written == samples.length)
                throw new IllegalArgumentException("sample rows exceed LUT_3D_SIZE^3*3 at line " + lineNumber);
            writeSample(line, lineNumber, samples, written);
            written += 3;
        }
        if (declared < 0) throw new IllegalArgumentException("LUT_3D_SIZE is required; 1D LUTs are unsupported");
        if (written != samples.length)
            throw new IllegalArgumentException("expected " + samples.length / 3 + " sample rows, found " + written / 3);
        if (!identityDomain)
            throw new IllegalArgumentException("only the identity DOMAIN_MIN 0/DOMAIN_MAX 1 is supported");
        return new CubeLut(declared, samples, title);
    }

    private static boolean isIdentityDomain(String line, int lineNumber) {
        String[] fields = line.trim().split("\\s+");
        if (fields.length != 4)
            throw new IllegalArgumentException("DOMAIN_* takes three values at line " + lineNumber);
        for (int i = 1; i < 4; i++) {
            try {
                if (Math.abs(Float.parseFloat(fields[i]) - (line.toUpperCase(java.util.Locale.ROOT)
                        .startsWith("DOMAIN_MIN") ? 0f : 1f)) > 1e-6f) return false;
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("DOMAIN_* is not numeric at line " + lineNumber);
            }
        }
        return true;
    }

    /** Rejects files larger than {@link #MAX_TEXT_BYTES} before decoding so a bad asset cannot exhaust the heap. */
    public static CubeLut parse(byte[] utf8) {
        if (utf8 == null) throw new IllegalArgumentException("cube bytes required");
        if (utf8.length > MAX_TEXT_BYTES) throw new IllegalArgumentException("cube text exceeds 32 MiB");
        return parse(new String(utf8, java.nio.charset.StandardCharsets.UTF_8));
    }

    private static String parseTitle(String line, int lineNumber) {
        int quote = line.indexOf('"');
        if (quote < 0) throw new IllegalArgumentException("TITLE requires a quoted string at line " + lineNumber);
        int close = line.lastIndexOf('"');
        if (close == quote) throw new IllegalArgumentException("unterminated TITLE at line " + lineNumber);
        return line.substring(quote + 1, close);
    }

    private static int parseSize(String line, int lineNumber) {
        String[] fields = line.trim().split("\\s+");
        if (fields.length != 2) throw new IllegalArgumentException("LUT_3D_SIZE takes one value at line " + lineNumber);
        int value;
        try {
            value = Integer.parseInt(fields[1]);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("LUT_3D_SIZE is not an integer at line " + lineNumber);
        }
        if (value < 2 || value > MAX_SIZE)
            throw new IllegalArgumentException("LUT_3D_SIZE must be 2..." + MAX_SIZE + " at line " + lineNumber);
        return value;
    }

    private static void writeSample(String line, int lineNumber, float[] samples, int offset) {
        int start = 0;
        for (int channel = 0; channel < 3; channel++) {
            while (start < line.length() && Character.isWhitespace(line.charAt(start))) start++;
            int end = start;
            while (end < line.length() && !Character.isWhitespace(line.charAt(end))) end++;
            if (start == end) throw new IllegalArgumentException("sample needs three values at line " + lineNumber);
            float value;
            try {
                value = Float.parseFloat(line.substring(start, end));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("sample is not a number at line " + lineNumber);
            }
            if (!Float.isFinite(value))
                throw new IllegalArgumentException("sample is not finite at line " + lineNumber);
            samples[offset + channel] = value;
            start = end;
        }
        while (start < line.length() && Character.isWhitespace(line.charAt(start))) start++;
        if (start != line.length())
            throw new IllegalArgumentException("sample row has extra values at line " + lineNumber);
    }

    /**
     * Trilinear lookup. Inputs outside 0...1 are clamped to the cube edge, matching
     * texture clamp-to-edge sampling rather than leaving the LUT undefined.
     */
    public void lookup(float r, float g, float b, float[] out) {
        if (out == null || out.length < 3) throw new IllegalArgumentException("output needs three slots");
        float x = clamp01(r) * lastIndex;
        float y = clamp01(g) * lastIndex;
        float z = clamp01(b) * lastIndex;
        int x0 = (int) x, y0 = (int) y, z0 = (int) z;
        if (x0 >= lastIndex) x0 = lastIndex - 1;
        if (y0 >= lastIndex) y0 = lastIndex - 1;
        if (z0 >= lastIndex) z0 = lastIndex - 1;
        float tx = x - x0, ty = y - y0, tz = z - z0;
        int s = size, s2 = size * size;
        int base = (x0 * s2 + y0 * s + z0) * 3;
        int dx = s2 * 3, dy = s * 3, dz = 3;
        for (int channel = 0; channel < 3; channel++) {
            float c000 = samples[base + channel];
            float c100 = samples[base + dx + channel];
            float c010 = samples[base + dy + channel];
            float c110 = samples[base + dx + dy + channel];
            float c001 = samples[base + dz + channel];
            float c101 = samples[base + dx + dz + channel];
            float c011 = samples[base + dy + dz + channel];
            float c111 = samples[base + dx + dy + dz + channel];
            float bottom = lerp(lerp(c000, c100, tx), lerp(c010, c110, tx), ty);
            float top = lerp(lerp(c001, c101, tx), lerp(c011, c111, tx), ty);
            out[channel] = lerp(bottom, top, tz);
        }
    }

    /**
     * Applies the LUT to ARGB pixels with a 0...1 intensity mix against the original,
     * writing opaque ARGB. identity is the LUT's Mix 0% endpoint: a caller that wants
     * a Neutral companion LUT supplies it instead of the source pixels.
     */
    public void apply(int[] source, int[] output, float intensity, int[] identity) {
        if (source == null || output == null) throw new IllegalArgumentException("pixel buffers required");
        if (source.length != output.length) throw new IllegalArgumentException("pixel buffer length mismatch");
        if (identity != null && identity.length != source.length)
            throw new IllegalArgumentException("identity buffer length mismatch");
        if (!(intensity >= 0f && intensity <= 1f))
            throw new IllegalArgumentException("intensity must be 0...1");
        float[] rgb = new float[3];
        for (int i = 0; i < source.length; i++) {
            int argb = source[i];
            lookup(((argb >>> 16) & 255) / 255f, ((argb >>> 8) & 255) / 255f, (argb & 255) / 255f, rgb);
            int graded = 0xff000000
                    | toByte(rgb[0]) << 16
                    | toByte(rgb[1]) << 8
                    | toByte(rgb[2]);
            if (intensity == 1f) {
                output[i] = graded;
            } else if (intensity == 0f) {
                output[i] = (identity != null ? identity[i] : source[i]) | 0xff000000;
            } else {
                int base = identity != null ? identity[i] : source[i];
                output[i] = 0xff000000
                        | mix((base >>> 16) & 255, (graded >>> 16) & 255, intensity) << 16
                        | mix((base >>> 8) & 255, (graded >>> 8) & 255, intensity) << 8
                        | mix(base & 255, graded & 255, intensity);
            }
        }
    }

    private static int toByte(float value) {
        float scaled = value * 255f + .5f;
        if (!(scaled > 0f)) return 0;
        if (scaled >= 255f) return 255;
        return (int) scaled;
    }

    private static int mix(int base, int graded, float intensity) {
        return Math.round(base + (graded - base) * intensity);
    }

    private static float clamp01(float value) {
        return value <= 0f ? 0f : (value >= 1f ? 1f : value);
    }

    private static float lerp(float a, float b, float t) { return a + (b - a) * t; }
}

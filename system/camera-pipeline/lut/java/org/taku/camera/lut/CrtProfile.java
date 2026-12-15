// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.camera.lut;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/** Spatial effects have their own identity; they never change the colour LUT contract. */
public final class CrtProfile {
    public static final String CONFIG_KEY = "crt_profile";
    public static final CrtProfile OFF = parse("{}");
    public final boolean enabled;
    public final int pixelSize;
    public final double scanlineStrength, noiseAmount, curvature, grainSize, grainRoughness;
    public final String canonicalJson, sha256;
    final int[] palette; // Package-private borrowed read-only by the JNI binding.

    private CrtProfile(boolean enabled, int pixels, double scan, double noise, double curve,
            double grain, double roughness, int[] colors) {
        this.enabled = enabled; pixelSize = pixels; scanlineStrength = scan;
        noiseAmount = noise; curvature = curve; grainSize = grain; grainRoughness = roughness;
        palette = colors;
        StringBuilder json = new StringBuilder("{\"effectVersion\":1,\"enabled\":").append(enabled)
            .append(",\"pixelSize\":").append(pixels).append(",\"scanlineStrength\":").append(scan)
            .append(",\"noiseAmount\":").append(noise).append(",\"curvature\":").append(curve)
            .append(",\"grainSize\":").append(grain).append(",\"grainRoughness\":").append(roughness)
            .append(",\"palette\":[");
        for (int i = 0; i < colors.length; i++) {
            if (i != 0) json.append(',');
            json.append(String.format(java.util.Locale.ROOT, "\"#%06X\"", colors[i]));
        }
        canonicalJson = json.append("]}").toString();
        sha256 = RecipeLut.sha256(canonicalJson.getBytes(StandardCharsets.UTF_8));
    }

    public boolean active() {
        return enabled && (pixelSize > 1 || scanlineStrength > 0 || noiseAmount > 0 || curvature > 0 || palette.length > 0);
    }
    public int[] palette() { return palette.clone(); }
    public static CrtProfile from(Properties properties) {
        return properties.containsKey(CONFIG_KEY) ? parse(properties.getProperty(CONFIG_KEY)) : OFF;
    }
    public static CrtProfile parse(String json) {
        if (json == null || json.length() > 4096) throw new IllegalArgumentException("effects JSON exceeds bound");
        Object parsed = new RecipeLut.Json(json).parse();
        if (!(parsed instanceof Map)) throw new IllegalArgumentException("effects must be an object");
        Map<?,?> values = (Map<?,?>)parsed;
        for (Object key : values.keySet()) {
            if (!List.of("effectVersion", "enabled", "pixelSize", "scanlineStrength", "noiseAmount",
                    "curvature", "grainSize", "grainRoughness", "palette").contains(key))
                throw new IllegalArgumentException("effects contains an unsupported field");
        }
        if (number(values, "effectVersion", 1, 1, 1) != 1) throw new IllegalArgumentException("effectVersion must be 1");
        Object on = values.containsKey("enabled") ? values.get("enabled") : Boolean.FALSE;
        if (!(on instanceof Boolean)) throw new IllegalArgumentException("effects.enabled must be boolean");
        double pixels = number(values, "pixelSize", 1, 1, 32);
        if (pixels != Math.rint(pixels)) throw new IllegalArgumentException("pixelSize must be an integer");
        double scan = number(values, "scanlineStrength", 0, 0, .6);
        double noise = number(values, "noiseAmount", 0, 0, .12);
        double curve = number(values, "curvature", 0, 0, .2);
        // A request for grain means film grain, not per-pixel sensor noise, unless the
        // caller says otherwise. Callers that omit both grain fields get the film defaults
        // so the same "add film grain" intent does not depend on every field being filled.
        boolean grainRequested = noise > 0;
        double grain = number(values, "grainSize", grainRequested ? 3 : 1, 1, 32);
        if (grain != Math.rint(grain)) throw new IllegalArgumentException("grainSize must be an integer");
        double roughness = number(values, "grainRoughness", grainRequested ? .55 : 0, 0, 1);
        Object supplied = values.containsKey("palette") ? values.get("palette") : List.of();
        if (!(supplied instanceof List)) throw new IllegalArgumentException("palette must be an array");
        List<?> colors = (List<?>)supplied;
        if (colors.size() == 1 || colors.size() > 8) throw new IllegalArgumentException("palette needs 0 or 2..8 colors");
        int[] palette = new int[colors.size()];
        for (int i = 0; i < colors.size(); i++) {
            if (!(colors.get(i) instanceof String) || !((String)colors.get(i)).matches("#[a-fA-F0-9]{6}"))
                throw new IllegalArgumentException("palette colors must be #RRGGBB");
            palette[i] = Integer.parseInt(((String)colors.get(i)).substring(1), 16);
            for (int j = 0; j < i; j++) if (palette[i] == palette[j])
                throw new IllegalArgumentException("palette colors must be distinct");
        }
        return new CrtProfile((Boolean)on, (int)pixels, scan, noise, curve, grain, roughness, palette);
    }
    private static double number(Map<?,?> values, String key, double fallback, double min, double max) {
        Object value = values.containsKey(key) ? values.get(key) : Double.valueOf(fallback);
        if (!(value instanceof Number)) throw new IllegalArgumentException("effects." + key + " must be numeric");
        double n = ((Number)value).doubleValue();
        if (!Double.isFinite(n) || n < min || n > max) throw new IllegalArgumentException("effects." + key + " outside range " + min + ".." + max);
        return n == 0 ? 0 : n;
    }
}

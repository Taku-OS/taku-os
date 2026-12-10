// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.camera.lut;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Taku SDR recipe v1: Vela matrix, encoded-sRGB channel curve, smooth split tint.
 * This is a Taku contract, not a Yellow recipe or an Apple Log display transform.
 * JSON parsing, scalar evaluation and baking have no Android dependencies.
 */
@SuppressWarnings("strictfp")
public strictfp final class RecipeLut {
    public static final int BUILDER_VERSION = 1;
    public static final int LUT_SIZE = 33;
    public static final String INPUT_COLOR_SPACE = "srgb";
    public static final int MAX_JSON_BYTES = 65536;
    private RecipeLut() { }

    public static final class Result {
        public final CubeLut lut;
        public final String recipeHash, recipeSha256, canonicalJson, cubeText, name;
        public final int builderVersion = BUILDER_VERSION, lutSize = LUT_SIZE;
        public final String inputColorSpace = INPUT_COLOR_SPACE;
        public final Quality quality;
        // Owned builder samples never escape. CubeLut owns a separate clone for
        // the JNI engine's existing mutable raw-array access.
        private final float[] validatedSamples;
        private Result(CubeLut lut, String hash, String canonical, String cube, String name, Quality quality, float[] validatedSamples) {
            this.lut = lut; recipeHash = hash; recipeSha256 = hash;
            canonicalJson = canonical; cubeText = cube; this.name = name; this.quality = quality;
            this.validatedSamples = validatedSamples;
        }
        /** Package-only safe reuse, independent of any exposed engine samples.
         * No evaluator, FloatToString pass or Quality check is repeated. */
        Result copyValidatedForReuse() {
            CubeLut copy = CubeLut.fromBuilderSamples(LUT_SIZE, validatedSamples, "Taku SDR Recipe v1 " + recipeSha256);
            return new Result(copy, recipeSha256, canonicalJson, cubeText, name, quality, validatedSamples);
        }
    }

    /** Strict validation precedes baking. All defaults are expanded before hashing. */
    public static Result compile(String json) {
        Plan plan = parse(json);
        String canonical = plan.canonical();
        String hash = sha256(canonical.getBytes(StandardCharsets.UTF_8));
        StringBuilder cube = new StringBuilder(1500000);
        float[] samples = new float[LUT_SIZE * LUT_SIZE * LUT_SIZE * 3];
        int written = 0;
        cube.append("TITLE \"Taku SDR Recipe v1 ").append(hash).append("\"\n")
                .append("DOMAIN_MIN 0.0 0.0 0.0\nDOMAIN_MAX 1.0 1.0 1.0\nLUT_3D_SIZE 33\n");
        for (int r = 0; r < LUT_SIZE; r++) for (int g = 0; g < LUT_SIZE; g++) for (int b = 0; b < LUT_SIZE; b++) {
            float[] value = plan.evaluate(r/32f, g/32f, b/32f);
            for (int c = 0; c < 3; c++) {
                if (!Float.isFinite(value[c]) || value[c] < 0f || value[c] > 1f)
                    throw new IllegalArgumentException("Builder produced invalid LUT sample");
                samples[written++] = value[c];
                if (c != 0) cube.append(' ');
                cube.append(Float.toString(value[c]));
            }
            cube.append('\n');
        }
        String cubeText = cube.toString();
        CubeLut lut = CubeLut.fromBuilderSamples(LUT_SIZE, samples, "Taku SDR Recipe v1 " + hash);
        Quality quality = Quality.check(plan, lut);
        return new Result(lut, hash, canonical, cubeText, plan.name, quality, samples);
    }

    /** Compile an immutable scalar evaluator once, for builder regression/oracle use. */
    public static Evaluator evaluator(String json) { return new Evaluator(parse(json)); }

    public static final class Evaluator {
        private final Plan plan;
        private Evaluator(Plan plan) { this.plan = plan; }
        public float[] evaluate(float r, float g, float b) {
            if (!Float.isFinite(r) || !Float.isFinite(g) || !Float.isFinite(b)
                    || r < 0 || r > 1 || g < 0 || g > 1 || b < 0 || b > 1)
                throw new IllegalArgumentException("Evaluator input must be finite encoded sRGB in 0..1");
            return plan.evaluate(r, g, b);
        }
    }

    public static String sha256(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder result = new StringBuilder(64);
            for (byte value : digest) result.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
            return result.toString();
        } catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }

    /** Technical numerical checks, not a claim of artistic quality or phone colour fidelity. */
    public static final class Quality {
        public final boolean passed = true;
        public final double grayMinimumStep, darkLumaSpan, maxInterpolationError, maxNearGrayJump;
        public final int interpolationProbes, grayProbes;
        private Quality(double step, double dark, double error, double jump, int probes) {
            grayMinimumStep = step; darkLumaSpan = dark; maxInterpolationError = error;
            maxNearGrayJump = jump; interpolationProbes = probes; grayProbes = 257;
        }
        public String toJson() {
            return "{\"passed\":true,\"grayProbes\":" + grayProbes + ",\"grayMinimumLumaStep\":" + grayMinimumStep
                    + ",\"darkLumaSpan0to0125\":" + darkLumaSpan + ",\"interpolationProbes\":" + interpolationProbes
                    + ",\"maxInterpolationError\":" + maxInterpolationError + ",\"maxNearGrayJump\":" + maxNearGrayJump
                    + ",\"scope\":\"Finite range, gray monotonicity, dark separation and bounded sampled interpolation; no aesthetic or device acceptance\"}";
        }
        private static Quality check(Plan plan, CubeLut lut) {
            float[] out = new float[3];
            double min = Double.POSITIVE_INFINITY, previous = -1, dark0 = 0, dark1 = 0, jump = 0, error = 0;
            for (int i = 0; i <= 256; i++) {
                float value = i/256f;
                lut.lookup(value, value, value, out);
                double y = luma(out);
                if (i == 0) dark0 = y;
                if (i == 32) dark1 = y;
                if (i > 0) min = Math.min(min, y - previous);
                previous = y;
                float[] grey = out.clone();
                for (int channel = 0; channel < 3; channel++) {
                    float[] near = {value, value, value};
                    near[channel] = unit(value + 1f/1024f);
                    lut.lookup(near[0], near[1], near[2], out);
                    for (int c = 0; c < 3; c++) jump = Math.max(jump, Math.abs(out[c] - grey[c]));
                }
            }
            int probes = 0;
            // Mid-cell samples plus an incommensurate deterministic colour grid.
            for (int r = 0; r < 9; r++) for (int g = 0; g < 9; g++) for (int b = 0; b < 9; b++) {
                float x = (r + .37f)/9f, y = (g + .53f)/9f, z = (b + .71f)/9f;
                float[] exact = plan.evaluate(x, y, z);
                lut.lookup(x, y, z, out);
                for (int c = 0; c < 3; c++) error = Math.max(error, Math.abs(exact[c] - out[c]));
                probes++;
            }
            if (min < -1e-5 || dark1 - dark0 < .001 || error > .04 || jump > .025)
                throw new IllegalArgumentException("Recipe failed numerical quality checks: grayStep=" + min
                        + " darkSpan=" + (dark1-dark0) + " interpolation=" + error + " nearGray=" + jump);
            return new Quality(min, dark1-dark0, error, jump, probes);
        }
    }

    private static final class Plan {
        final String name;
        final VelaColorProfile basic;
        final float[] matrix;
        final Curve curve;
        final Tint shadows, highlights;
        Plan(String name, VelaColorProfile basic, Curve curve, Tint shadows, Tint highlights) {
            this.name = name; this.basic = basic; matrix = basic.matrix(); this.curve = curve;
            this.shadows = shadows; this.highlights = highlights;
        }
        String canonical() {
            return "{\"recipeVersion\":1,\"inputColorSpace\":\"srgb\",\"basic\":{\"filter\":" + quote(basic.filter)
                    + ",\"intensity\":" + decimal(basic.intensity) + ",\"exposure\":" + decimal(basic.exposure)
                    + ",\"saturation\":" + decimal(basic.saturation) + "},\"toneCurve\":{\"points\":" + curve.json()
                    + "},\"splitToning\":{\"shadows\":" + shadows.json() + ",\"highlights\":" + highlights.json() + "}}";
        }
        float[] evaluate(float red, float green, float blue) {
            float[] input = {red, green, blue, 1f}, result = new float[3];
            for (int row = 0; row < 3; row++) {
                float value = 0;
                for (int c = 0; c < 4; c++) value += matrix[row*5+c] * input[c];
                value += matrix[row*5+4]/255f;
                result[row] = (float) curve.evaluate(unit(value));
            }
            double y = luma(result), envelope = 4*y*(1-y);
            double shadow = (1-smooth(.2, .65, y)) * envelope * shadows.amount;
            double highlight = smooth(.35, .8, y) * envelope * highlights.amount;
            for (int c = 0; c < 3; c++)
                result[c] = unit((float) (result[c] + shadow*shadows.axis[c] + highlight*highlights.axis[c]));
            return result;
        }
    }

    private static final class Tint {
        final double hue, amount;
        final double[] axis;
        Tint(double hue, double amount) {
            this.hue = amount == 0 ? 0 : hue == 360 ? 0 : hue;
            this.amount = amount;
            double h = this.hue/60, x = 1-Math.abs(h%2-1);
            double[][] rgb = {{1,x,0},{x,1,0},{0,1,x},{0,x,1},{x,0,1},{1,0,x}};
            double[] value = rgb[(int) h];
            double y = .2126*value[0]+.7152*value[1]+.0722*value[2];
            axis = new double[]{value[0]-y, value[1]-y, value[2]-y};
        }
        String json() { return "{\"hueDegrees\":" + decimal(hue) + ",\"amount\":" + decimal(amount) + "}"; }
    }

    /** Shape-preserving cubic Hermite (PCHIP), with strict spacing/slope guards. */
    private static final class Curve {
        final double[] x, y, derivative;
        final boolean identity;
        Curve(double[] x, double[] y) {
            this.x = x; this.y = y;
            int n = x.length;
            derivative = new double[n];
            double[] h = new double[n-1], delta = new double[n-1];
            boolean same = true;
            for (int i = 0; i < n; i++) same &= x[i] == y[i];
            identity = same;
            for (int i = 0; i < n-1; i++) {
                h[i] = x[i+1]-x[i];
                if (h[i] < 1.0/32) throw new IllegalArgumentException("toneCurve x spacing must be at least 1/32");
                delta[i] = (y[i+1]-y[i])/h[i];
                if (delta[i] < .25 || delta[i] > 2)
                    throw new IllegalArgumentException("toneCurve secant slopes must be 0.25..2; no flat/reversed segments");
            }
            if (n == 2) derivative[0] = derivative[1] = delta[0];
            else {
                derivative[0] = endpoint(h[0], h[1], delta[0], delta[1]);
                derivative[n-1] = endpoint(h[n-2], h[n-3], delta[n-2], delta[n-3]);
                for (int i = 1; i < n-1; i++) {
                    double w1 = 2*h[i]+h[i-1], w2 = h[i]+2*h[i-1];
                    derivative[i] = (w1+w2)/(w1/delta[i-1]+w2/delta[i]);
                }
            }
            double previous = 0;
            for (int i = 1; i <= 4096; i++) {
                double value = evaluate(i/4096.0), slope = (value-previous)*4096;
                if (slope < .05 || slope > 3)
                    throw new IllegalArgumentException("toneCurve smooth slope must remain 0.05..3");
                previous = value;
            }
        }
        private static double endpoint(double h0, double h1, double d0, double d1) {
            double result = ((2*h0+h1)*d0-h0*d1)/(h0+h1);
            return Math.max(.05, Math.min(3*d0, result));
        }
        double evaluate(double value) {
            if (identity) return value;
            if (value <= 0) return 0;
            if (value >= 1) return 1;
            int i = 0;
            while (i < x.length-2 && value > x[i+1]) i++;
            double h = x[i+1]-x[i], t = (value-x[i])/h, t2 = t*t, t3 = t2*t;
            return (2*t3-3*t2+1)*y[i] + (t3-2*t2+t)*h*derivative[i]
                    + (-2*t3+3*t2)*y[i+1] + (t3-t2)*h*derivative[i+1];
        }
        String json() {
            // Collinear diagonal points are neutral; share the default cache key.
            if (identity) return "[[0,0],[1,1]]";
            StringBuilder result = new StringBuilder("[");
            for (int i = 0; i < x.length; i++) {
                if (i > 0) result.append(',');
                result.append('[').append(decimal(x[i])).append(',').append(decimal(y[i])).append(']');
            }
            return result.append(']').toString();
        }
    }

    private static Plan parse(String json) {
        if (json == null || json.length() > MAX_JSON_BYTES
                || json.getBytes(StandardCharsets.UTF_8).length > MAX_JSON_BYTES)
            throw new IllegalArgumentException("Recipe must be UTF-8 JSON of at most 65536 bytes");
        Map<String,Object> root = object(new Json(json).parse(), "recipe");
        keys(root, "recipe", "recipeVersion", "inputColorSpace", "name", "basic", "toneCurve", "splitToning");
        if (!root.containsKey("recipeVersion") || number(root.get("recipeVersion"), "recipeVersion", 1, 1) != 1)
            throw new IllegalArgumentException("recipeVersion must be 1");
        if (!"srgb".equals(root.get("inputColorSpace"))) throw new IllegalArgumentException("inputColorSpace must be srgb");
        String name = "";
        if (root.containsKey("name")) {
            if (!(root.get("name") instanceof String)) throw new IllegalArgumentException("name must be a string");
            name = (String) root.get("name");
            if (name.isEmpty() || name.length() > 120 || name.chars().anyMatch(c -> c < 32 || c == 127))
                throw new IllegalArgumentException("name must be 1..120 characters without control characters");
        }
        Map<String,Object> basic = optionalObject(root, "basic");
        keys(basic, "basic", "filter", "intensity", "exposure", "saturation");
        Object style = basic.getOrDefault("filter", "original");
        if (!(style instanceof String)) throw new IllegalArgumentException("basic.filter must be a string");
        VelaColorProfile profile = new VelaColorProfile((String) style,
                (float) optionalNumber(basic, "intensity", .6f, 0, 1, "basic."),
                (float) optionalNumber(basic, "exposure", 0, -1, 1, "basic."),
                (float) optionalNumber(basic, "saturation", 1, 0, 2, "basic."));
        Map<String,Object> tone = optionalObject(root, "toneCurve");
        keys(tone, "toneCurve", "points");
        double[] x = {0,1}, y = {0,1};
        if (tone.containsKey("points")) {
            List<?> points = array(tone.get("points"), "toneCurve.points");
            if (points.size() < 2 || points.size() > 9) throw new IllegalArgumentException("toneCurve.points needs 2..9 points");
            x = new double[points.size()]; y = new double[points.size()];
            for (int i = 0; i < x.length; i++) {
                List<?> point = array(points.get(i), "toneCurve.points[" + i + "]");
                if (point.size() != 2) throw new IllegalArgumentException("toneCurve point must be [x,y]");
                x[i] = number(point.get(0), "toneCurve.x", 0, 1);
                y[i] = number(point.get(1), "toneCurve.y", 0, 1);
            }
            if (x[0] != 0 || y[0] != 0 || x[x.length-1] != 1 || y[y.length-1] != 1)
                throw new IllegalArgumentException("toneCurve endpoints must be exactly [0,0] and [1,1]");
        }
        Map<String,Object> split = optionalObject(root, "splitToning");
        keys(split, "splitToning", "shadows", "highlights");
        Tint shadows = tint(split, "shadows"), highlights = tint(split, "highlights");
        BigDecimal shadowAmount = (BigDecimal) optionalObject(split,"shadows").getOrDefault("amount",BigDecimal.ZERO);
        BigDecimal highlightAmount = (BigDecimal) optionalObject(split,"highlights").getOrDefault("amount",BigDecimal.ZERO);
        if (shadowAmount.add(highlightAmount).compareTo(new BigDecimal("0.12")) > 0)
            throw new IllegalArgumentException("splitToning combined amount must be <= 0.12");
        return new Plan(name, profile, new Curve(x,y), shadows, highlights);
    }

    private static Tint tint(Map<String,Object> split, String key) {
        Map<String,Object> value = optionalObject(split, key);
        keys(value, "splitToning." + key, "hueDegrees", "amount");
        return new Tint(optionalNumber(value,"hueDegrees",0,0,360,"splitToning."+key+"."),
                optionalNumber(value,"amount",0,0,.12,"splitToning."+key+"."));
    }
    @SuppressWarnings("unchecked")
    private static Map<String,Object> object(Object value, String path) {
        if (!(value instanceof Map)) throw new IllegalArgumentException(path + " must be an object");
        return (Map<String,Object>) value;
    }
    private static Map<String,Object> optionalObject(Map<String,Object> parent, String key) {
        return parent.containsKey(key) ? object(parent.get(key), key) : new LinkedHashMap<>();
    }
    private static List<?> array(Object value, String path) {
        if (!(value instanceof List)) throw new IllegalArgumentException(path + " must be an array");
        return (List<?>) value;
    }
    private static void keys(Map<String,Object> object, String path, String... allowed) {
        List<String> names = Arrays.asList(allowed);
        for (String name : object.keySet()) if (!names.contains(name))
            throw new IllegalArgumentException("Unknown field: " + path + "." + name);
    }
    private static double optionalNumber(Map<String,Object> object, String key, double fallback, double min, double max, String path) {
        return object.containsKey(key) ? number(object.get(key),path+key,min,max) : fallback;
    }
    private static double number(Object value, String path, double min, double max) {
        if (!(value instanceof BigDecimal)) throw new IllegalArgumentException(path + " must be a JSON number");
        BigDecimal number = (BigDecimal) value;
        double result = number.doubleValue();
        if (!Double.isFinite(result) || number.compareTo(BigDecimal.valueOf(min)) < 0
                || number.compareTo(BigDecimal.valueOf(max)) > 0 || result == 0 && number.signum() != 0)
            throw new IllegalArgumentException(path + " must be finite in " + min + ".." + max);
        return result == 0 ? 0 : result;
    }
    private static double luma(float[] value) { return .2126*value[0]+.7152*value[1]+.0722*value[2]; }
    private static float unit(float value) { return Math.max(0f, Math.min(1f, value)); }
    private static double smooth(double lo, double hi, double value) {
        double t = Math.max(0, Math.min(1,(value-lo)/(hi-lo)));
        return t*t*(3-2*t);
    }
    private static String decimal(float value) { return new BigDecimal(Float.toString(value == 0 ? 0 : value)).stripTrailingZeros().toPlainString(); }
    private static String decimal(double value) { return BigDecimal.valueOf(value == 0 ? 0 : value).stripTrailingZeros().toPlainString(); }
    static String quote(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < 32) out.append(String.format(java.util.Locale.ROOT,"\\u%04x",(int)c));
            else out.append(c);
        }
        return out.append('"').toString();
    }

    /** Bounded RFC-8259 syntax parser; duplicate keys (including escaped aliases) fail. */
    static final class Json {
        private final String text;
        private int at, nodes;
        Json(String text) { this.text = text; }
        Object parse() {
            Object result = value(0);
            whitespace();
            if (at != text.length()) throw error("Trailing JSON data");
            return result;
        }
        private Object value(int depth) {
            whitespace();
            if (++nodes > 1024 || depth > 16) throw error("JSON structure exceeds budget");
            if (at == text.length()) throw error("Missing JSON value");
            char c = text.charAt(at);
            if (c == '{') {
                at++; Map<String,Object> result = new LinkedHashMap<>(); whitespace();
                if (take('}')) return result;
                do {
                    whitespace();
                    if (at >= text.length() || text.charAt(at) != '"') throw error("Object key must be a string");
                    String key = string(); whitespace();
                    if (!take(':')) throw error("Missing colon");
                    if (result.containsKey(key)) throw error("Duplicate JSON key: " + key);
                    result.put(key, value(depth+1)); whitespace();
                    if (take('}')) return result;
                } while (take(','));
                throw error("Expected comma or closing brace");
            }
            if (c == '[') {
                at++; List<Object> result = new ArrayList<>(); whitespace();
                if (take(']')) return result;
                do {
                    result.add(value(depth+1)); whitespace();
                    if (take(']')) return result;
                } while (take(','));
                throw error("Expected comma or closing bracket");
            }
            if (c == '"') return string();
            for (String literal : new String[]{"true","false","null"}) {
                if (text.startsWith(literal,at)) { at += literal.length(); return literal.equals("null") ? null : Boolean.valueOf(literal); }
            }
            int start = at;
            if (c == '-') at++;
            if (take('0')) { /* A leading zero must be followed by fraction/exponent/end. */ }
            else {
                if (at >= text.length() || text.charAt(at) < '1' || text.charAt(at) > '9') throw error("Invalid JSON number");
                while (at < text.length() && digit(text.charAt(at))) at++;
            }
            if (take('.')) {
                int fraction = at;
                while (at < text.length() && digit(text.charAt(at))) at++;
                if (at == fraction) throw error("Missing fractional digits");
            }
            if (at < text.length() && (text.charAt(at) == 'e' || text.charAt(at) == 'E')) {
                at++;
                if (at < text.length() && (text.charAt(at) == '+' || text.charAt(at) == '-')) at++;
                int exponent = at;
                while (at < text.length() && digit(text.charAt(at))) at++;
                if (at == exponent) throw error("Missing exponent digits");
            }
            if (at-start > 128) throw error("Number exceeds budget");
            try { return new BigDecimal(text.substring(start,at)); }
            catch (NumberFormatException error) { throw error("Invalid JSON number"); }
        }
        private String string() {
            at++; StringBuilder result = new StringBuilder();
            boolean ended = false;
            while (at < text.length()) {
                char c = text.charAt(at++);
                if (c == '"') { ended = true; break; }
                if (c < 32) throw error("Unescaped control character");
                if (c == '\\') {
                    if (at == text.length()) throw error("Incomplete escape");
                    c = text.charAt(at++);
                    switch (c) {
                        case '"': case '\\': case '/': result.append(c); break;
                        case 'b': result.append('\b'); break;
                        case 'f': result.append('\f'); break;
                        case 'n': result.append('\n'); break;
                        case 'r': result.append('\r'); break;
                        case 't': result.append('\t'); break;
                        case 'u':
                            if (at+4 > text.length()) throw error("Incomplete unicode escape");
                            int value = 0;
                            for (int i = 0; i < 4; i++) {
                                char hex = text.charAt(at++);
                                int digit = hex >= '0' && hex <= '9' ? hex-'0'
                                        : hex >= 'a' && hex <= 'f' ? hex-'a'+10
                                        : hex >= 'A' && hex <= 'F' ? hex-'A'+10 : -1;
                                if (digit < 0) throw error("Invalid unicode escape");
                                value = value*16+digit;
                            }
                            result.append((char)value); break;
                        default: throw error("Invalid string escape");
                    }
                } else result.append(c);
            }
            if (!ended) throw error("Unterminated string");
            for (int i = 0; i < result.length(); i++) {
                char c = result.charAt(i);
                if (Character.isHighSurrogate(c)) {
                    if (++i >= result.length() || !Character.isLowSurrogate(result.charAt(i))) throw error("Unpaired unicode surrogate");
                } else if (Character.isLowSurrogate(c)) throw error("Unpaired unicode surrogate");
            }
            return result.toString();
        }
        private boolean take(char c) {
            if (at < text.length() && text.charAt(at) == c) { at++; return true; }
            return false;
        }
        private void whitespace() {
            while (at < text.length() && (text.charAt(at) == ' ' || text.charAt(at) == '\n'
                    || text.charAt(at) == '\r' || text.charAt(at) == '\t')) at++;
        }
        private static boolean digit(char c) { return c >= '0' && c <= '9'; }
        private IllegalArgumentException error(String message) { return new IllegalArgumentException(message + " at JSON offset " + at); }
    }
}

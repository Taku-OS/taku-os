package org.agentos.assistant;

import android.content.Context;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

/** Common caller boundary, bounded JSON and local-time inputs for native app providers. */
public final class NativeAppAccess {
    private static final int MAX_RESPONSE_BYTES = 450_000;
    private static final long MAX_WINDOW_MS = 366L * 86_400_000;

    public record TimeWindow(long from, long to) {}

    public static void enforceTrustedCaller(Context context, int callingUid, String deniedCode) {
        // Broad App Permission Center grants never confer ownership of shared native-app data.
        if (!AppPermissionCatalog.isSystemOrShellUid(callingUid)
                && !AppPermissionCatalog.isPlatformSignedUid(context, callingUid))
            throw new SecurityException(deniedCode);
    }

    public static JSONObject parseRequest(String arg, int maxChars) {
        if (arg == null) return new JSONObject();
        if (arg.length() > maxChars) throw new IllegalArgumentException("REQUEST_TOO_LARGE");
        try {
            JSONTokener tokens = new JSONTokener(arg);
            Object value = tokens.nextValue();
            if (!(value instanceof JSONObject object) || tokens.nextClean() != 0)
                throw new IllegalArgumentException("INVALID_JSON");
            return object;
        } catch (JSONException invalid) {
            throw new IllegalArgumentException("INVALID_JSON");
        }
    }

    public static JSONObject ok(JSONObject result) {
        try { return bounded(new JSONObject().put("ok", true).put("result", result)); }
        catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    public static JSONObject error(String code, String message) {
        try { return bounded(new JSONObject().put("ok", false).put("code", code).put("message", message)); }
        catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    private static JSONObject bounded(JSONObject envelope) {
        if (envelope.toString().getBytes(StandardCharsets.UTF_8).length > MAX_RESPONSE_BYTES)
            throw new IllegalArgumentException("RESULT_TOO_LARGE_NARROW_QUERY");
        return envelope;
    }

    /** Half-open local calendar days; last_7_days includes today and the preceding six dates. */
    public static TimeWindow resolveTimeWindow(JSONObject input, ZoneId zone, long nowMs, String defaultPreset) {
        boolean explicit = input.has("from") || input.has("to");
        if (explicit) {
            if (input.has("preset")) throw new IllegalArgumentException("INVALID_TIME_RANGE");
            long from = integer(input.opt("from"), "INVALID_TIME_RANGE");
            long to = integer(input.opt("to"), "INVALID_TIME_RANGE");
            try {
                if (from >= to || Math.subtractExact(to, from) > MAX_WINDOW_MS)
                    throw new IllegalArgumentException("INVALID_TIME_RANGE");
            } catch (ArithmeticException overflow) { throw new IllegalArgumentException("INVALID_TIME_RANGE"); }
            return new TimeWindow(from, to);
        }
        Object value = input.has("preset") ? input.opt("preset") : defaultPreset;
        if (!(value instanceof String preset)) throw new IllegalArgumentException("INVALID_PRESET");
        LocalDate today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate();
        LocalDate start = switch (preset) {
            case "today" -> today;
            case "yesterday" -> today.minusDays(1);
            case "last_7_days" -> today.minusDays(6);
            default -> throw new IllegalArgumentException("INVALID_PRESET");
        };
        LocalDate end = preset.equals("yesterday") ? today : today.plusDays(1);
        return new TimeWindow(start.atStartOfDay(zone).toInstant().toEpochMilli(),
                end.atStartOfDay(zone).toInstant().toEpochMilli());
    }

    public static int parseLimit(JSONObject input, int defaultLimit, int maxLimit) {
        long limit = input.has("limit") ? integer(input.opt("limit"), "INVALID_LIMIT") : defaultLimit;
        if (limit < 1 || limit > maxLimit) throw new IllegalArgumentException("INVALID_LIMIT");
        return (int) limit;
    }

    public static int parseOffset(JSONObject input) {
        long offset = input.has("offset") ? integer(input.opt("offset"), "INVALID_OFFSET") : 0;
        if (offset < 0 || offset > Integer.MAX_VALUE) throw new IllegalArgumentException("INVALID_OFFSET");
        return (int) offset;
    }

    static long integer(Object value, String code) {
        if (!(value instanceof Integer || value instanceof Long)) throw new IllegalArgumentException(code);
        return ((Number) value).longValue();
    }

    static boolean flag(JSONObject input, String key) {
        if (!input.has(key)) return false;
        if (!(input.opt(key) instanceof Boolean value)) throw new IllegalArgumentException("INVALID_ARGUMENT");
        return value;
    }

    public static String phoneSuffix(String raw) {
        String digits = raw == null ? "" : raw.replaceAll("[^0-9]", "");
        return digits.substring(Math.max(0, digits.length() - 4));
    }

    public static String maskPhoneNumber(String raw) {
        String digits = raw == null ? "" : raw.replaceAll("[^0-9]", "");
        return digits.length() <= 4 ? "*".repeat(digits.length()) : "****" + phoneSuffix(digits);
    }

    private NativeAppAccess() {}
}

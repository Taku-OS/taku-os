package org.agentos.lab;

import java.io.IOException;
import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.json.JSONException;
import org.json.JSONObject;

/** Only the public, indexed discussion search path. No Reddit account calls. */
final class RedditPhoneActions {
    @FunctionalInterface interface Lookup { JSONObject call(JSONObject arguments) throws Exception; }
    private RedditPhoneActions() {}

    static JSONObject publicDiscussion(JSONObject args, Lookup proxy) throws Exception {
        long start = System.nanoTime();
        try {
            JSONObject translated = legacyRead(args);
            JSONObject result = proxy.call(translated);
            result.put("elapsedMs", elapsed(start)).put("requiresScreen", false);
            if (!result.has("httpStatus")) result.put("httpStatus", 0);
            return result.put("readOnly", true);
        } catch (IOException invalid) {
            return failure(invalid.getMessage(), start).put("readOnly", true);
        }
    }

    private static JSONObject legacyRead(JSONObject args) throws Exception {
        String action = args.optString("action");
        if (Set.of("post", "comment", "vote", "save", "unsave", "submit", "delete", "post_draft", "comment_draft")
                .contains(action)) throw new IOException("READ_ONLY");
        if (!"search".equals(action) || !keys(args, Set.of("provider", "action", "community", "query", "limit")))
            throw invalid();
        if (args.has("provider") && !"reddit".equals(args.opt("provider"))) throw new IOException("UNSUPPORTED_PROVIDER");
        JSONObject out = new JSONObject().put("action", action);
        if (args.has("limit")) out.put("limit", args.get("limit"));
        if (args.has("community")) out.put("community", args.get("community"));
        if (args.has("query")) out.put("query", args.get("query"));
        if (!RedditSearchProxy.observation(out)) throw invalid();
        return out;
    }

    private static boolean keys(JSONObject args, Set<String> allowed) {
        for (Iterator<String> keys = args.keys(); keys.hasNext();) if (!allowed.contains(keys.next())) return false;
        return true;
    }

    private static IOException invalid() { return new IOException("REDDIT_INVALID_ARGUMENT"); }

    static JSONObject failure(String code, long start) throws JSONException {
        return new JSONObject().put("ok", false).put("code", code).put("httpStatus", 0)
                .put("requiresScreen", false).put("elapsedMs", elapsed(start));
    }

    private static long elapsed(long start) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start); }
}

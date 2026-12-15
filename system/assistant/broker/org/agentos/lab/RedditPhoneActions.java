package org.agentos.lab;

import java.io.IOException;
import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Only the public, indexed discussion search path. No Reddit account calls. */
final class RedditPhoneActions {
    @FunctionalInterface interface Lookup { JSONObject call(JSONObject arguments) throws Exception; }
    private RedditPhoneActions() {}

    static JSONObject publicDiscussion(JSONObject args, Lookup proxy) throws Exception {
        long start = System.nanoTime();
        try {
            JSONObject translated = searchArguments(args);
            JSONObject result = proxy.call(translated);
            result.put("elapsedMs", elapsed(start)).put("requiresScreen", false);
            if (!result.has("httpStatus")) result.put("httpStatus", 0);
            return result.put("readOnly", false);
        } catch (IOException invalid) {
            return failure(invalid.getMessage(), start);
        }
    }

    static JSONArray approvalDetails(JSONObject args) throws IOException, JSONException {
        JSONObject search = searchArguments(args);
        String community = search.getString("community");
        return new JSONArray().put("Query: " + search.getString("query"))
                .put("Community: " + (community.isEmpty() ? "All public subreddits" : "r/" + community));
    }

    private static JSONObject searchArguments(JSONObject args) throws IOException, JSONException {
        if (args == null) throw invalid();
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
        try {
            RedditSearchProxy.Request request = RedditSearchProxy.request(out);
            return out.put("query", request.query()).put("community", request.community());
        } catch (IllegalArgumentException invalid) {
            throw invalid();
        }
    }

    private static boolean keys(JSONObject args, Set<String> allowed) {
        for (Iterator<String> keys = args.keys(); keys.hasNext();) if (!allowed.contains(keys.next())) return false;
        return true;
    }

    private static IOException invalid() { return new IOException("REDDIT_INVALID_ARGUMENT"); }

    static JSONObject failure(String code, long start) throws JSONException {
        return new JSONObject().put("ok", false).put("code", code).put("httpStatus", 0)
                .put("readOnly", false).put("requiresScreen", false).put("elapsedMs", elapsed(start));
    }

    private static long elapsed(long start) { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start); }
}

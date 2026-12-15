package org.agentos.lab;

import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

public final class RedditSearchProxyTest {
    private static int assertions;
    private static final String PUBLIC = "https://www.reddit.com/r/Android/comments/abc124";
    private static final String FIXTURE_TOKEN = "fixtureProxyToken";

    private static void check(boolean yes, String explanation) {
        assertions++;
        if (!yes) throw new AssertionError(explanation);
    }

    private static JSONObject query() throws Exception {
        return new JSONObject().put("action", "search").put("query", "Pixel 电池 & Android")
                .put("community", "Android").put("limit", 5);
    }

    private static JSONObject entry(String link, String title) throws Exception {
        return new JSONObject().put("link", link).put("title", title).put("snippet", "Public claim " + FIXTURE_TOKEN);
    }

    private static String data() throws Exception {
        return new JSONObject().put("search_metadata", new JSONObject().put("status", "Success"))
                .put("organic_results", new JSONArray()
                        .put(entry("https://example.com/r/android/comments/xw12", "External"))
                        .put(entry("https://www.reddit.com/r/other/comments/wx12", "Other community"))
                        .put(entry("https://www.reddit.com.evil/r/android/comments/wx12", "Fake host"))
                        .put(entry("https://www.reddit.com@evil.test/r/android/comments/abc124", "User info"))
                        .put(entry("http://www.reddit.com/r/android/comments/abc123", "Insecure"))
                        .put(entry(PUBLIC + "/title/?tracked=secret#thread", "Public assertion"))
                        .put(entry("https://reddit.com/r/android/comments/abc124/repeated", "Duplicate"))
                        .put(entry("https://reddit.com/r/android/wiki/posts", "Non-thread")))
                .toString();
    }

    public static void main(String[] args) throws Exception {
        long started = System.nanoTime();
        List<Boolean> auth = new ArrayList<>();
        List<String> calls = new ArrayList<>();
        String data = data();
        RedditSearchProxy proxy = new RedditSearchProxy(force -> {
            auth.add(force);
            return TakuProxyRelay.TokenResult.ok(force ? FIXTURE_TOKEN : "stale-token");
        }, (uri, token) -> {
            calls.add(token);
            check(uri.getHost().equals("worker.taku.ai"), "same worker host");
            check(uri.getPath().equals("/service/serpapi/search"), "known service route");
            String query = URLDecoder.decode(uri.getRawQuery(), StandardCharsets.UTF_8);
            check(query.startsWith("engine=google&q=site:reddit.com/r/Android/comments/ Pixel 电池 & Android"),
                    "community filter and UTF-8 escaped Google query");
            check(!uri.toString().contains(token), "no token in query");
            return calls.size() == 1 ? new RedditSearchProxy.Response(401, "", "")
                    : new RedditSearchProxy.Response(200, data, "");
        });
        JSONObject result = proxy.lookup(query());
        check(result.getBoolean("ok") && result.getInt("httpStatus") == 200, "authenticated success");
        check(auth.equals(List.of(false, true)), "only one forced account refresh on 401");
        check(calls.equals(List.of("stale-token", FIXTURE_TOKEN)), "refreshed token bound to transport");
        check(result.getString("provider").equals("taku_proxy_serpapi") && result.getLong("elapsedMs") >= 0, "provider and elapsed");
        check(result.getBoolean("requiresTakuAccount") && !result.getBoolean("requiresScreen")
                && !result.getBoolean("readOnly"), "account-backed search is not a local observation");
        check(result.getInt("count") == 1 && result.getBoolean("partial"), "filter and deduplicate links");
        check(result.getJSONArray("posts").getJSONObject(0).getString("url").equals(PUBLIC), "canonical source without tracking");
        check(result.getJSONArray("posts").getJSONObject(0).getString("postId").equals("abc124"), "exact post identifier");
        check(!result.toString().contains(FIXTURE_TOKEN), "redact accidental bearer echo");
        check(!result.getBoolean("commentsRead") && !result.getBoolean("consensusVerified"), "no unsupported claims");
        check(result.getJSONObject("summaryInput").getJSONArray("comments").length() == 0, "no fabricated comments");
        check(RedditSearchProxy.request(query()).query().equals("Pixel 电池 & Android"), "search query validation");
        checkInvalid(query().put("authorization", "fixture"), "cannot inject headers");
        checkInvalid(query().put("limit", 1.1), "reject fraction");
        checkInvalid(query().put("action", "vote"), "no writes");
        checkInvalid(query().put("query", "line\nbreak"), "no controls");
        checkInvalid(query().put("community", "a/b"), "no path injection");
        checkInvalid(query().put("subreddit", "other"), "ambiguous community rejected");

        int[] networkCalls = {0};
        RedditSearchProxy noAccount = new RedditSearchProxy(force -> TakuProxyRelay.TokenResult.error("ERR_NOT_SIGNED_IN"),
                (u, t) -> { networkCalls[0]++; throw new AssertionError("unexpected network request"); });
        result = noAccount.lookup(query());
        check("TAKU_PROXY_AUTH_REQUIRED".equals(result.getString("code")) && networkCalls[0] == 0, "fail closed without a token");

        var alwaysToken = (TakuProxyRelay.TokenSupplier) force -> TakuProxyRelay.TokenResult.ok(FIXTURE_TOKEN);
        for (int[] status : new int[][] {{401, 2}, {403, 1}, {429, 1}, {302, 1}}) {
            networkCalls[0] = 0;
            var denied = new RedditSearchProxy(alwaysToken, (u, t) -> {
                networkCalls[0]++;
                return new RedditSearchProxy.Response(status[0], "must not leak " + FIXTURE_TOKEN, "15");
            }).lookup(query());
            check(!denied.getBoolean("ok") && denied.getInt("httpStatus") == status[0], "preserve upstream HTTP status");
            check(networkCalls[0] == status[1] && !denied.toString().contains(FIXTURE_TOKEN), "limited retry and redaction");
            if (status[0] == 429) check(denied.getInt("retryAfterSeconds") == 15, "bounded retry guidance");
        }
        result = new RedditSearchProxy(alwaysToken,
                (u, t) -> { throw new SocketTimeoutException(); }).lookup(query());
        check("REDDIT_PROXY_TIMEOUT".equals(result.getString("code")), "timeout is structured");
        result = new RedditSearchProxy(alwaysToken,
                (u, t) -> new RedditSearchProxy.Response(200, "<html>challenge</html>", "")).lookup(query());
        check("REDDIT_PROXY_INVALID_RESPONSE".equals(result.getString("code")), "HTML challenge cannot parse as results");
        JSONArray tools = PhoneNativeTools.definitions().getJSONObject(0).getJSONArray("tools");
        int registered = 0;
        for (int i=0; i<tools.length(); i++) {
            JSONObject item=tools.getJSONObject(i);
            if (!"public_discussion".equals(item.optString("name"))) continue;
            registered++;
            JSONObject schema=item.getJSONObject("inputSchema");
            check(!schema.getBoolean("additionalProperties"), "no extra tool fields");
            check(schema.getJSONObject("properties").getJSONObject("action").getJSONArray("enum").length()==1, "only search");
        }
        check(registered==1, "one discussion tool");
        JSONObject example = new JSONObject().put("provider","reddit").put("action","search")
                .put("query","coffee Berkeley").put("limit",10);
        JSONObject response = RedditPhoneActions.publicDiscussion(example, input -> {
            check(!input.has("provider") && input.getString("query").equals("coffee Berkeley"), "public tool translation");
            return new RedditSearchProxy(alwaysToken, (uri,token) -> {
                String q=URLDecoder.decode(uri.getRawQuery(),StandardCharsets.UTF_8);
                check(q.equals("engine=google&q=site:reddit.com coffee Berkeley&num=10"),"site-scoped query");
                return new RedditSearchProxy.Response(200,data,"");
            }).lookup(input);
        });
        check(response.getBoolean("ok") && !response.getBoolean("commentsRead") &&
                response.getBoolean("partial") && !response.getBoolean("consensusVerified"),"bounded summary evidence");
        for(String action : List.of("home","thread","post","save","vote","comment","history","top","hot","consensus")) {
            JSONObject blocked = RedditPhoneActions.publicDiscussion(new JSONObject(example.toString()).put("action",action),
                    input -> { throw new AssertionError("unexpected lookup"); });
            check(!blocked.getBoolean("ok") && blocked.getInt("httpStatus")==0,"not exposed: "+action);
        }
        System.out.printf("RedditSearchProxyTest: %d checks passed, %.6f ms%n",
                assertions, (System.nanoTime() - started) / 1_000_000.0);
    }

    private static void checkInvalid(JSONObject arguments, String explanation) {
        try {
            RedditSearchProxy.request(arguments);
        } catch (IllegalArgumentException expected) {
            assertions++;
            return;
        }
        throw new AssertionError(explanation);
    }
}

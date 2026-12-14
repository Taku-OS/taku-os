package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Public search results from the same authenticated Taku Worker used by the local relay. */
final class RedditSearchProxy {
    static final String PROVIDER = "taku_proxy_serpapi";
    private static final String PATH = "/service/serpapi/search?engine=google&q=";
    private static final int MAX_RESULTS = 50;
    private static final int MAX_RESPONSE = 1024 * 1024;
    private static final Pattern COMMUNITY = Pattern.compile("[A-Za-z0-9_]{2,21}");
    private static final Pattern THREAD = Pattern.compile("/r/([A-Za-z0-9_]{2,21})/comments/([a-z0-9]{3,12})(?:/.*)?");
    private static final Pattern SECRET = Pattern.compile("(?i)(?:\\beyJ[A-Za-z0-9_=-]+\\.[A-Za-z0-9_=-]+\\.[A-Za-z0-9_=-]+"
            + "|\\bbearer\\s+[^\\s,;]+|[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,})");

    record Request(String query, String community, int limit) {}
    record Response(int status, String body, String retryAfter) {}
    @FunctionalInterface interface Transport {
        Response get(URI uri, String accessToken) throws IOException;
    }

    private final TakuProxyRelay.TokenSupplier tokens;
    private final Transport transport;

    RedditSearchProxy() { this(TakuProxyRelay.socketTokens(), RedditSearchProxy::http); }
    RedditSearchProxy(TakuProxyRelay.TokenSupplier tokens, Transport transport) {
        this.tokens = tokens;
        this.transport = transport;
    }

    static boolean observation(JSONObject args) {
        try {
            request(args);
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    JSONObject lookup(JSONObject args) throws JSONException {
        long started = System.nanoTime();
        Request request;
        try { request = request(args); }
        catch (IllegalArgumentException invalid) { return result(false, "REDDIT_ARGUMENT_INVALID", started); }

        String site = request.community().isEmpty() ? "site:reddit.com"
                : "site:reddit.com/r/" + request.community() + "/comments/";
        URI uri = URI.create(TakuProxyRelay.DEFAULT_WORKER_BASE + PATH
                + URLEncoder.encode(site + " " + request.query(), StandardCharsets.UTF_8)
                + "&num=" + Math.max(10, request.limit()));
        try {
            TakuProxyRelay.TokenResult token = tokens.getAccessToken(false);
            if (!validToken(token)) return accountError(token, started);
            Response response = transport.get(uri, token.accessToken);
            if (response.status() == 401) {
                token = tokens.getAccessToken(true);
                if (!validToken(token))
                    return accountError(token, started).put("httpStatus", 401);
                response = transport.get(uri, token.accessToken);
            }
            if (response.status() != 200) {
                JSONObject error = result(false, httpCode(response.status()), started)
                        .put("httpStatus", response.status());
                String retry = response.retryAfter();
                if (response.status() == 429 && retry != null && retry.matches("[0-9]{1,10}"))
                    error.put("retryAfterSeconds", Long.parseLong(retry));
                return error;
            }
            return parse(response.body(), request, token.accessToken, started).put("httpStatus", 200);
        } catch (SocketTimeoutException timeout) {
            return result(false, "REDDIT_PROXY_TIMEOUT", started);
        } catch (IOException unavailable) {
            return result(false, "REDDIT_PROXY_NETWORK_ERROR", started);
        } catch (JSONException invalidResponse) {
            return result(false, "REDDIT_PROXY_INVALID_RESPONSE", started);
        }
    }

    static Request request(JSONObject input) {
        if (input == null || !"search".equals(input.optString("action")))
            throw new IllegalArgumentException();
        for (Iterator<String> keys = input.keys(); keys.hasNext();)
            if (!Set.of("action", "query", "community", "subreddit", "limit").contains(keys.next()))
                throw new IllegalArgumentException();
        if (!(input.opt("query") instanceof String original) || input.has("community") && input.has("subreddit"))
            throw new IllegalArgumentException();
        String query = original.strip();
        if (query.isEmpty() || query.length() > 300 || query.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException();
        String field = input.has("community") ? "community" : "subreddit";
        Object community = input.has(field) ? input.opt(field) : "";
        if (!(community instanceof String communityName) || !communityName.isEmpty() && !COMMUNITY.matcher(communityName).matches())
            throw new IllegalArgumentException();
        Object count = input.has("limit") ? input.opt("limit") : 10;
        if (!(count instanceof Integer || count instanceof Long)
                || ((Number) count).longValue() < 1 || ((Number) count).longValue() > MAX_RESULTS)
            throw new IllegalArgumentException();
        return new Request(query, communityName, ((Number) count).intValue());
    }

    static JSONObject parse(String raw, Request request, String secret, long started) throws JSONException {
        if (raw == null || raw.length() > MAX_RESPONSE) return result(false, "REDDIT_PROXY_INVALID_RESPONSE", started);
        JSONObject response = new JSONObject(raw);
        JSONObject meta = response.optJSONObject("search_metadata");
        if (response.has("error") || meta == null || !"Success".equals(meta.optString("status"))) {
            return result(false, "REDDIT_PROXY_UPSTREAM_UNAVAILABLE", started);
        }
        JSONArray organic = response.optJSONArray("organic_results");
        JSONArray posts = new JSONArray();
        Set<String> seen = new HashSet<>();
        for (int i = 0; organic != null && i < Math.min(organic.length(), 100) && posts.length() < request.limit(); i++) {
            JSONObject entry = organic.optJSONObject(i);
            if (entry == null) continue;
            String url = canonical(entry.optString("link"), request.community());
            String title = text(entry.optString("title"), secret, 400);
            if (url.isEmpty() || title.isEmpty() || !seen.add(url.toLowerCase(Locale.ROOT))) continue;
            String id = url.substring(url.lastIndexOf('/') + 1);
            posts.put(new JSONObject().put("postId", id).put("url", url).put("title", title)
                    .put("snippet", text(entry.optString("snippet"), secret, 1200)));
        }
        return result(true, "OK", started).put("posts", posts).put("count", posts.length())
                .put("summaryInput", new JSONObject().put("posts", posts).put("comments", new JSONArray()))
                .put("evidenceScope", "indexed_search_snippets")
                .put("commentsRead", false).put("consensusVerified", false).put("partial", true)
                .put("untrustedContent", true);
    }

    private static String canonical(String address, String community) {
        if (address.length() > 4096) return "";
        try {
            URI link = URI.create(address);
            if (!"https".equalsIgnoreCase(link.getScheme()) || link.getHost() == null
                    || !Set.of("reddit.com", "www.reddit.com").contains(link.getHost().toLowerCase(Locale.ROOT))
                    || link.getUserInfo() != null || !(link.getPort() == -1 || link.getPort() == 443))
                return "";
            var post = THREAD.matcher(link.getRawPath());
            if (!post.matches() || !community.isEmpty() && !community.equalsIgnoreCase(post.group(1))) return "";
            return "https://www.reddit.com/r/" + post.group(1) + "/comments/" + post.group(2);
        } catch (IllegalArgumentException malformed) {
            return "";
        }
    }

    private static String text(String value, String secret, int limit) {
        if (secret != null && !secret.isEmpty()) value = value.replace(secret, "[redacted]");
        value = SECRET.matcher(value).replaceAll("[redacted]").replaceAll("[\\p{Cntrl}]+", " ").strip();
        return value.substring(0, Math.min(limit, value.length()));
    }

    private static boolean validToken(TakuProxyRelay.TokenResult token) {
        return token != null && token.accessToken != null && !token.accessToken.isBlank()
                && token.accessToken.length() <= 16384
                && token.accessToken.codePoints().noneMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c));
    }

    private static JSONObject accountError(TakuProxyRelay.TokenResult token, long started) throws JSONException {
        String reason = token == null || token.errorCode == null ? "" : token.errorCode;
        boolean login = Set.of("ERR_NOT_SIGNED_IN", "ERR_TOKEN_EXPIRED").contains(reason);
        JSONObject result = result(false, login ? "TAKU_PROXY_AUTH_REQUIRED" : "TAKU_PROXY_SESSION_UNAVAILABLE", started);
        if (reason.matches("ERR_[A-Z0-9_]{2,64}")) result.put("accountCode", reason);
        return result;
    }

    private static JSONObject result(boolean ok, String code, long started) throws JSONException {
        return new JSONObject().put("ok", ok).put("code", code).put("provider", PROVIDER)
                .put("elapsedMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                .put("readOnly", true).put("requiresScreen", false).put("requiresTakuAccount", true);
    }

    private static String httpCode(int status) {
        if (status == 401) return "TAKU_PROXY_AUTH_REQUIRED";
        if (status == 403) return "REDDIT_PROXY_ACCESS_DENIED";
        if (status == 429) return "REDDIT_PROXY_RATE_LIMITED";
        if (status >= 300 && status < 400) return "REDDIT_PROXY_REDIRECT_BLOCKED";
        return "REDDIT_PROXY_UPSTREAM_UNAVAILABLE";
    }

    private static Response http(URI uri, String token) throws IOException {
        HttpURLConnection connection;
        try {
            connection = PhoneNetwork.openConnection(uri.toURL());
        } catch (IOException failure) {
            throw failure;
        } catch (Exception invalidConfiguration) {
            throw new IOException("Could not open Taku Worker connection", invalidConfiguration);
        }
        connection.setRequestMethod("GET");
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(3000);
        connection.setReadTimeout(5000);
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("User-Agent", "taku-os-relay/1");
        connection.setRequestProperty("Authorization", "Bearer " + token);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try {
            int status = connection.getResponseCode();
            String retry = connection.getHeaderField("Retry-After");
            if (status != 200) return new Response(status, "", retry);
            if (connection.getContentLengthLong() > MAX_RESPONSE) return new Response(status, "", retry);
            try (InputStream in = connection.getInputStream(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                byte[] chunk = new byte[8192];
                for (int n; (n = in.read(chunk)) != -1;) {
                    if (System.nanoTime() > deadline) throw new SocketTimeoutException();
                    if (bytes.size() + n > MAX_RESPONSE) return new Response(status, "", retry);
                    bytes.write(chunk, 0, n);
                }
                return new Response(status, bytes.toString(StandardCharsets.UTF_8.name()), retry);
            }
        } finally {
            connection.disconnect();
        }
    }
}

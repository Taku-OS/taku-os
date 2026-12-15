package org.agentos.lab;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

/** Single, bounded account-authenticated business request. Never retries a billed invocation. */
final class TakuBusinessProxy {
    static final int TIMEOUT_MS = 15000, MAX_BYTES = 768 * 1024;
    interface Transport {
        Response send(String method, URI uri, Map<String,String> headers, int timeout) throws Exception;
    }
    record Response(int status, String body) {}
    static final class Failure extends IOException {
        final int status;
        Failure(String code, int status) { super(code); this.status = status; }
    }
    private final TakuProxyRelay.TokenSupplier tokens;
    private final Transport transport;
    TakuBusinessProxy() { this(TakuProxyRelay.socketTokens(), TakuBusinessProxy::send); }
    TakuBusinessProxy(TakuProxyRelay.TokenSupplier tokens, Transport transport) { this.tokens = tokens; this.transport = transport; }

    JSONObject call(String path, String method) throws InterruptedException, Failure {
        if (!path.startsWith("/service/serpapi/search?") || !method.equals("GET"))
            throw new Failure("TAKU_PROXY_ARGUMENT_INVALID", 0);
        ExecutorService worker = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "business-proxy"); t.setDaemon(true); return t; });
        Future<JSONObject> pending = worker.submit(() -> {
            TakuProxyRelay.TokenResult token = tokens.getAccessToken(false);
            if (token == null || token.accessToken == null || token.accessToken.isBlank())
                throw new Failure("TAKU_PROXY_ACCOUNT_UNAVAILABLE", 0);
            Map<String,String> headers = new HashMap<>();
            headers.put("Authorization", "Bearer " + token.accessToken);
            headers.put("Content-Type", "application/json");
            Response response = transport.send(method, URI.create(TakuProxyRelay.DEFAULT_WORKER_BASE + path), headers, TIMEOUT_MS);
            int status = response.status();
            if (status != 200) throw new Failure(switch (status) {
                case 401, 403 -> "TAKU_PROXY_ACCESS_DENIED";
                case 402 -> "TAKU_PROXY_CREDITS_REQUIRED";
                case 429 -> "TAKU_PROXY_RATE_LIMITED";
                default -> "TAKU_PROXY_UPSTREAM_UNAVAILABLE";
            }, status);
            if (response.body() == null || response.body().length() > MAX_BYTES) throw new Failure("TAKU_PROXY_RESPONSE_INVALID", status);
            // Never return provider errors, arbitrary HTML, or the account secret to tools/model logs.
            JSONObject result;
            try { result = new JSONObject(response.body().replace(token.accessToken, "[redacted]")); }
            catch (JSONException invalid) { throw new Failure("TAKU_PROXY_RESPONSE_INVALID", status); }
            if (result.has("error") || result.opt("success") instanceof Boolean && !result.optBoolean("success"))
                throw new Failure("TAKU_PROXY_RESPONSE_INVALID", status);
            return result;
        });
        try { return pending.get(TIMEOUT_MS, TimeUnit.MILLISECONDS); }
        catch (InterruptedException stopped) { Thread.currentThread().interrupt(); throw stopped; }
        catch (TimeoutException timeout) { throw new Failure("TAKU_PROXY_TIMEOUT", 0); }
        catch (ExecutionException failed) {
            if (failed.getCause() instanceof Failure failure) throw failure;
            throw new Failure("TAKU_PROXY_NETWORK_UNAVAILABLE", 0);
        } finally { pending.cancel(true); worker.shutdownNow(); }
    }
    static String encode(String text) { return URLEncoder.encode(text, StandardCharsets.UTF_8); }
    private static Response send(String method, URI uri, Map<String,String> headers, int timeout) throws Exception {
        if (CookieHandler.getDefault() != null) throw new Failure("TAKU_PROXY_AMBIENT_AUTH_DISABLED", 0);
        HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        try {
            connection.setRequestMethod(method); connection.setConnectTimeout(timeout); connection.setReadTimeout(timeout);
            connection.setInstanceFollowRedirects(false); connection.setUseCaches(false);
            connection.setRequestProperty("Accept", "application/json");
            for (var header : headers.entrySet()) connection.setRequestProperty(header.getKey(), header.getValue());
            int status = connection.getResponseCode();
            if (status != 200) return new Response(status, "");
            try (InputStream in = connection.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                for (int n; (n = in.read(buffer)) != -1;) {
                    if (Thread.currentThread().isInterrupted() || System.nanoTime() > deadline) throw new SocketTimeoutException();
                    if (out.size() + n > MAX_BYTES) throw new Failure("TAKU_PROXY_RESPONSE_INVALID", status);
                    out.write(buffer, 0, n);
                }
                return new Response(status, out.toString(StandardCharsets.UTF_8));
            }
        } finally { connection.disconnect(); }
    }
}

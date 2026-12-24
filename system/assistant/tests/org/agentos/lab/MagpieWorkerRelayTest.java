package org.agentos.lab;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Host loopback tests for MagpieWorkerRelay: fail-closed worker bearer auth,
 * strict route/method allowlist, path traversal defense, server-side injection of
 * master Magpie key, chunked + SSE streaming, and multi-worker token revocation.
 */
public final class MagpieWorkerRelayTest {
    private static final String MASTER_KEY = "magpie-master-secret-key-0123456789abcdef";

    public static void main(String[] args) throws Exception {
        AtomicInteger upstreamCalls = new AtomicInteger();
        AtomicReference<String> lastMethod = new AtomicReference<>();
        AtomicReference<String> lastPath = new AtomicReference<>();
        AtomicReference<String> lastAuth = new AtomicReference<>();
        AtomicReference<String> lastApiKey = new AtomicReference<>();
        AtomicReference<String> lastProxyAuth = new AtomicReference<>();
        AtomicReference<String> lastLength = new AtomicReference<>();
        AtomicReference<String> lastTransfer = new AtomicReference<>();
        AtomicReference<String> lastBody = new AtomicReference<>();
        CountDownLatch releaseSecondSseChunk = new CountDownLatch(1);

        HttpServer upstream = HttpServer.create(
                new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), 0), 16);
        upstream.createContext("/", (HttpExchange ex) -> {
            upstreamCalls.incrementAndGet();
            lastMethod.set(ex.getRequestMethod());
            lastPath.set(ex.getRequestURI().toString());
            lastAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
            lastLength.set(ex.getRequestHeaders().getFirst("Content-Length"));
            lastTransfer.set(ex.getRequestHeaders().getFirst("Transfer-Encoding"));
            lastApiKey.set(ex.getRequestHeaders().getFirst("X-Api-Key"));
            lastProxyAuth.set(ex.getRequestHeaders().getFirst("Proxy-Authorization"));
            byte[] body = ex.getRequestBody().readAllBytes();
            lastBody.set(new String(body, StandardCharsets.UTF_8));

            String path = ex.getRequestURI().getPath();
            if ("/v1/responses".equals(path)) {
                ex.getResponseHeaders().set("Content-Type", "text/event-stream");
                ex.sendResponseHeaders(200, 0);
                try (OutputStream out = ex.getResponseBody()) {
                    out.write("data: {\"type\":\"delta\",\"text\":\"hi\"}\n\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    try {
                        releaseSecondSseChunk.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                    out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
                return;
            }
            byte[] resp = ("{\"ok\":true,\"path\":\"" + path + "\"}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(resp);
            }
        });
        upstream.start();

        int upstreamPort = upstream.getAddress().getPort();
        MagpieWorkerRelay relay = new MagpieWorkerRelay(0, upstreamPort, () -> "Bearer " + MASTER_KEY);
        relay.startServer();
        try {
            int port = relay.port();

            // 1. Missing or invalid worker tokens fail with 401 before touching upstream.
            checkStatus(rawRequest(port, "GET /v1/codex/models HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"), 401, "missing token");
            checkStatus(
                    rawRequest(port, "GET /v1/codex/models HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer " + MASTER_KEY + "\r\n\r\n"),
                    401,
                    "master key must not work as worker token");
            check(upstreamCalls.get() == 0, "unauthenticated requests must not reach upstream");

            String w1 = relay.issueWorkerToken("worker-1");
            String w2 = relay.issueWorkerToken("worker-2");
            check(w1.startsWith("taku-worker-") && w2.startsWith("taku-worker-") && !w1.equals(w2), "distinct worker tokens");

            // 2. Allowed GET /v1/codex/models passes and injects master key without exposing worker token.
            String modelsResp = rawRequest(
                    port,
                    "GET /v1/codex/models?client_version=1.0 HTTP/1.1\r\n"
                            + "Host: evil.example\r\n"
                            + "Authorization: Bearer " + w1 + "\r\n"
                            + "Proxy-Authorization: secret-leak\r\n\r\n");
            checkStatus(modelsResp, 200, "models route");
            check("GET".equals(lastMethod.get()) && "/v1/codex/models?client_version=1.0".equals(lastPath.get()), "forwarded models target");
            check(("Bearer " + MASTER_KEY).equals(lastAuth.get()), "upstream got master key");
            check(lastProxyAuth.get() == null, "Proxy-Authorization stripped");

            // 3. Disallowed endpoints and wrong methods return 403/400 without reaching upstream.
            int beforeDisallowed = upstreamCalls.get();
            for (String blocked : new String[]{
                    "GET /v1/providers HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer " + w1 + "\r\n\r\n",
                    "POST /v1/providers HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer " + w1 + "\r\nContent-Length: 2\r\n\r\n{}",
                    "GET /v1/settings HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer " + w1 + "\r\n\r\n",
                    "GET /v1/responses HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer " + w1 + "\r\n\r\n",
                    "POST /v1/responses/extra HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer " + w1 + "\r\nContent-Length: 2\r\n\r\n{}",
            }) {
                checkStatus(rawRequest(port, blocked), 403, "route allowlist enforcement");
            }
            for (String traversal : new String[]{
                    "GET /v1/responses/../providers HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer " + w1 + "\r\n\r\n",
                    "GET /v1/responses%2f..%2fproviders HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer " + w1 + "\r\n\r\n",
                    "POST /v1/responses HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer " + w1 + "\r\nContent-Length: 2\r\nTransfer-Encoding: chunked\r\n\r\n",
            }) {
                checkStatus(rawRequest(port, traversal), 400, "path traversal / smuggling rejection");
            }
            check(upstreamCalls.get() == beforeDisallowed, "blocked requests must never hit upstream");

            // 4. Chunked POST /v1/responses streams SSE incrementally before upstream closes.
            try (Socket sseSock = new Socket(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), port)) {
                sseSock.setSoTimeout(5_000);
                String chunk = "{\"input\":\"hello\"}";
                String req = "POST /v1/responses HTTP/1.1\r\n"
                        + "Host: 127.0.0.1:" + port + "\r\n"
                        + "Authorization: Bearer " + w1 + "\r\n"
                        + "Transfer-Encoding: chunked\r\n"
                        + "Content-Type: application/json\r\n\r\n"
                        + Integer.toHexString(chunk.length()) + "\r\n"
                        + chunk + "\r\n0\r\n\r\n";
                sseSock.getOutputStream().write(req.getBytes(StandardCharsets.UTF_8));
                sseSock.getOutputStream().flush();

                BufferedReader reader = new BufferedReader(new InputStreamReader(sseSock.getInputStream(), StandardCharsets.UTF_8));
                String statusLine = reader.readLine();
                check(statusLine != null && statusLine.startsWith("HTTP/1.1 200"), "SSE status 200");
                StringBuilder seen = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    seen.append(line).append('\n');
                    if (seen.toString().contains("data: {\"type\":\"delta\",\"text\":\"hi\"}")) {
                        releaseSecondSseChunk.countDown();
                        break;
                    }
                }
                check(seen.toString().contains("\"type\":\"delta\""), "received first SSE chunk immediately");
                StringBuilder rest = new StringBuilder();
                while ((line = reader.readLine()) != null) {
                    rest.append(line).append('\n');
                }
                check(rest.toString().contains("data: [DONE]"), "received final SSE chunk");
                check(chunk.equals(lastBody.get()), "chunked request body forwarded intact");
            }

            // 5. POST /v1/responses/compact succeeds with Content-Length.
            String compactResp = rawRequest(
                    port,
                    "POST /v1/responses/compact HTTP/1.1\r\n"
                            + "Host: 127.0.0.1\r\n"
                            + "Authorization: Bearer " + w2 + "\r\n"
                            + "Content-Length: 14\r\n\r\n"
                            + "{\"items\":true}");
            checkStatus(compactResp, 200, "compact route");
            check("/v1/responses/compact".equals(lastPath.get()), "compact path forwarded");

            // Real HTTP framing after a length-changing rewrite; preserve SSE and unrelated routes.
            String screenshots = ScreenScreenshotWindowTest.fixture(7).put("unicode", "中文").toString();
            String expected = ScreenScreenshotWindowTest.trim(screenshots);
            for (String route : new String[]{"/v1/responses", "/v1/responses?test=1", "/v1/responses/compact"}) {
                String response = rawRequest(port, "POST " + route + " HTTP/1.1\r\nHost: localhost\r\n"
                        + "Authorization: Bearer " + w2 + "\r\nContent-Type: application/json\r\n"
                        + "Content-Length: " + screenshots.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n" + screenshots);
                checkStatus(response, 200, "rewrite route " + route);
                String wanted = route.endsWith("/compact") ? screenshots : expected;
                check(wanted.equals(lastBody.get()), "correct forwarded image window " + route);
                check(Integer.parseInt(lastLength.get()) == wanted.getBytes(StandardCharsets.UTF_8).length, "recomputed content length");
                check(lastTransfer.get() == null, "no conflicting transfer encoding");
                if (!route.endsWith("/compact")) check(response.contains("data: [DONE]"), "SSE unaffected by rewrite");
            }
            // Content-Encoding, chunked framing and server-side continuation remain opaque.
            for (String extra : new String[]{"Content-Encoding: gzip\r\n", "Transfer-Encoding: chunked\r\n"}) {
                boolean chunkedRequest = extra.startsWith("Transfer");
                String wire = chunkedRequest ? Integer.toHexString(screenshots.getBytes(StandardCharsets.UTF_8).length) + "\r\n" + screenshots + "\r\n0\r\n\r\n" : screenshots;
                String response = rawRequest(port, "POST /v1/responses HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer " + w2 + "\r\n"
                        + extra + (chunkedRequest ? "" : "Content-Length: " + screenshots.getBytes(StandardCharsets.UTF_8).length + "\r\n") + "\r\n" + wire);
                checkStatus(response, 200, "opaque framing");
                check(screenshots.equals(lastBody.get()), "opaque body retained");
            }
            for (String body : new String[]{"{bad-json", ScreenScreenshotWindowTest.fixture(6).put("previous_response_id", "fixture-response").toString()}) {
                checkStatus(rawRequest(port, "POST /v1/responses HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer " + w2
                        + "\r\nContent-Length: " + body.length() + "\r\n\r\n" + body), 200, "fail-open body");
                check(body.equals(lastBody.get()), "fail-open exact bytes");
            }
            // A client waiting for 100 Continue must not deadlock while we buffer the body.
            try (Socket waiting = new Socket("127.0.0.1", port)) {
                waiting.setSoTimeout(5000);
                waiting.getOutputStream().write(("POST /v1/responses HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer " + w2
                        + "\r\nExpect: 100-continue\r\nContent-Length: " + screenshots.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                BufferedReader reader = new BufferedReader(new InputStreamReader(waiting.getInputStream(), StandardCharsets.UTF_8));
                check(reader.readLine().contains("100 Continue"), "continue before body read");
                check(reader.readLine().isEmpty(), "continue header end");
                waiting.getOutputStream().write(screenshots.getBytes(StandardCharsets.UTF_8));
                check(reader.readLine().contains("200"), "continued request response");
                while (reader.readLine() != null) { }
                check(expected.equals(lastBody.get()), "continued body rewritten");
            }

            // A slow near-limit request holds its budget after 100 Continue while another
            // worker's >16 MiB body is still trimmed through the same HTTP path.
            try (Socket holding = new Socket("127.0.0.1", port)) {
                holding.setSoTimeout(5000);
                String largeHeaders = responseHeaders(w1, ScreenScreenshotWindow.MAX_BYTES, true);
                holding.getOutputStream().write(largeHeaders.getBytes(StandardCharsets.US_ASCII));
                BufferedReader reader = new BufferedReader(new InputStreamReader(holding.getInputStream(), StandardCharsets.US_ASCII));
                check("HTTP/1.1 100 Continue".equals(reader.readLine()), "slow worker holds body budget");

                byte[] largeBody = ScreenScreenshotWindowTest.largeFixture();
                checkStatus(rawRequest(port, responseHeaders(w2, largeBody.length, false), largeBody), 200,
                        "concurrent screenshot body above original size cap");
                String largeTrimmed = new String(ScreenScreenshotWindow.trim(largeBody), StandardCharsets.UTF_8);
                check(largeTrimmed.length() < 16 * 1024, "large fixture shortened");
                check(largeTrimmed.equals(lastBody.get()), "concurrent body uses identical screenshot window");
                check(Integer.parseInt(lastLength.get()) == largeTrimmed.getBytes(StandardCharsets.UTF_8).length,
                        "large rewrite byte length matches");

                int beforeBusy = upstreamCalls.get();
                String busy = rawRequest(port, responseHeaders(w2, ScreenScreenshotWindow.MAX_BYTES, true));
                checkStatus(busy, 503, "saturated budget gives retryable error");
                check(busy.contains("\r\nRetry-After: 1\r\n"), "busy response supplies a retry delay");
                check(upstreamCalls.get() == beforeBusy, "busy request does not reach upstream untrimmed");
            }
            checkStatus(rawRequest(port, responseHeaders(w2, screenshots.getBytes(StandardCharsets.UTF_8).length, false)
                    + screenshots), 200, "screenshot routing recovers after slow worker closes");
            check(expected.equals(lastBody.get()), "recovered request rewritten");

            MagpieWorkerRelay oc = new MagpieWorkerRelay(0, upstreamPort, () -> "Bearer " + MASTER_KEY, true);
            oc.startServer();
            try {
                String token = oc.issueWorkerToken("oc-session");
                String headers = " HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer " + token
                        + "\r\nContent-Length: 2\r\n\r\n{}";
                String post = "POST /v1/responses" + headers;
                checkStatus(rawRequest(port, post), 401, "OpenCode cannot use Codex tokens or listener");
                checkStatus(rawRequest(oc.port(), post.replace(token, w1)), 401, "Codex token cannot use OpenCode");
                checkStatus(rawRequest(oc.port(), "POST /v1/responses/compact" + headers), 403, "no compact");
                checkStatus(rawRequest(oc.port(), "GET /v1/codex/models" + headers), 403, "no model list");
                checkStatus(rawRequest(oc.port(), post), 200, "OpenCode Responses");
                check("{}".equals(lastBody.get()) && ("Bearer " + MASTER_KEY).equals(lastAuth.get()), "relay auth and body");
                String key = oc.issueMessagesToken("claude", "fixture/selected");
                String body = "{\"model\": \"native\", \"messages\":[{\"model\":\"nested\",\"text\":\"你好\"}]}";
                String input = "POST /v1/messages?beta=true HTTP/1.1\r\nHost: localhost\r\nx-api-key: " + key
                        + "\r\nContent-Length: " + body.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n" + body;
                checkStatus(rawRequest(oc.port(), input), 200, "Claude Messages with beta query");
                check(lastPath.get().equals("/v1/messages?beta=true"), "preserve beta query");
                check(lastApiKey.get() == null && ("Bearer " + MASTER_KEY).equals(lastAuth.get()), "only gateway auth upstream");
                check(body.replace("native", "fixture/selected").equals(lastBody.get()), "only replace top-level model");
                check(Integer.parseInt(lastLength.get()) == lastBody.get().getBytes(StandardCharsets.UTF_8).length,
                        "model replacement updates byte length");
                String dsh = oc.issueMessagesToken("dsh", "group/route-assistant");
                String count = input.replace(key, dsh).replace("?beta=true", "/count_tokens");
                checkStatus(rawRequest(oc.port(), count), 200, "token counting");
                check(lastBody.get().contains("group/route-assistant"), "DSH model bound to own token");
                checkStatus(rawRequest(oc.port(), input.replace(key, dsh).replace("?beta=true", "")), 200, "DSH Messages");
                int beforeDenied = upstreamCalls.get();
                checkStatus(rawRequest(oc.port(), post.replace(token, key)), 403, "Messages token cannot use Responses");
                checkStatus(rawRequest(oc.port(), "POST /v1/messages" + headers), 403, "Responses token cannot use Messages");
                checkStatus(rawRequest(oc.port(), input.replace(key, token)), 401, "Responses requires bearer");
                checkStatus(rawRequest(oc.port(), input.replace("x-api-key:", "Authorization: Bearer " + key + "\r\nx-api-key:")), 401, "ambiguous auth");
                checkStatus(rawRequest(oc.port(), input.replace("x-api-key:", "X-Api-Key: dup\r\nx-api-key:")), 400, "duplicate key");
                checkStatus(rawRequest(oc.port(), input.replace("POST ", "GET ")), 403, "Messages requires POST");
                checkStatus(rawRequest(oc.port(), input.replace("/messages", "/providers")), 403, "no provider management");
                checkStatus(rawRequest(oc.port(), input.replace("\"model\"", "\"other\"")), 400, "missing model fails closed");
                checkStatus(rawRequest(port, input), 401, "no Codex listener access");
                oc.revokeWorkerToken("claude");
                checkStatus(rawRequest(oc.port(), input), 401, "revoked Claude token");
                check(upstreamCalls.get() == beforeDenied, "denied calls never reach Magpie");
                checkStatus(rawRequest(oc.port(), count), 200, "Claude revocation preserves DSH");
                oc.revokeWorkerToken("oc-session");
                checkStatus(rawRequest(oc.port(), post), 401, "closed OpenCode turn");
            } finally {
                oc.stopServer();
            }

            // 6. Per-worker revocation only invalidates the revoked worker.
            relay.revokeWorkerToken("worker-1");
            checkStatus(rawRequest(port, "GET /v1/codex/models HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer " + w1 + "\r\n\r\n"), 401, "revoked worker-1 rejected");
            checkStatus(rawRequest(port, "GET /v1/codex/models HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer " + w2 + "\r\n\r\n"), 200, "active worker-2 still authorized");
            relay.revokeWorkerToken("worker-2");
            checkStatus(rawRequest(port, "GET /v1/codex/models HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer " + w2 + "\r\n\r\n"), 401, "revoked worker-2 rejected");

            System.out.println("MagpieWorkerRelayTest: all assertions passed");
        } finally {
            relay.stopServer();
            upstream.stop(0);
        }
    }

    private static String rawRequest(int port, String request) throws IOException {
        return rawRequest(port, request, new byte[0]);
    }

    private static String responseHeaders(String token, int contentLength, boolean expectContinue) {
        return "POST /v1/responses HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer " + token
                + (expectContinue ? "\r\nExpect: 100-continue" : "")
                + "\r\nContent-Length: " + contentLength + "\r\n\r\n";
    }

    private static String rawRequest(int port, String request, byte[] body) throws IOException {
        try (Socket sock = new Socket(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), port)) {
            sock.setSoTimeout(5_000);
            OutputStream out = sock.getOutputStream();
            out.write(request.getBytes(StandardCharsets.UTF_8));
            out.write(body);
            out.flush();
            sock.shutdownOutput();
            InputStream in = sock.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] io = new byte[4096];
            int n;
            while ((n = in.read(io)) >= 0) {
                buf.write(io, 0, n);
            }
            return buf.toString(StandardCharsets.UTF_8);
        }
    }

    private static void checkStatus(String response, int expected, String label) {
        String prefix = "HTTP/1.1 " + expected + " ";
        if (!response.startsWith(prefix)) {
            throw new AssertionError(label + ": expected " + prefix + ", got:\n" + response);
        }
    }

    private static void check(boolean cond, String message) {
        if (!cond) {
            throw new AssertionError(message);
        }
    }
}

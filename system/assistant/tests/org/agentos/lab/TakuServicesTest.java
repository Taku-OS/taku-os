package org.agentos.lab;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import javax.net.SocketFactory;
import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.agentos.assistant.AgentOpenAccessPolicy;
import org.agentos.assistant.ClawJobs;
import org.agentos.assistant.PendingCardProjection;
import org.agentos.assistant.TakuServiceRequest;
import org.agentos.assistant.UiConfirmationVouchers;
import org.agentos.surfaces.SurfaceSpec;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Host-only regression suite for {@link TakuServices}, {@link TakuServiceTools},
 * {@link TakuServiceRequest}, {@link UiConfirmationVouchers}, and {@link AgentOpenAccessPolicy}.
 */
public final class TakuServicesTest {
    private static int checks;

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    private static String fakeJwt(String sub, String email) throws Exception {
        String header = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        JSONObject claims = new JSONObject();
        if (sub != null) claims.put("sub", sub);
        if (email != null) claims.put("email", email);
        String payload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(claims.toString().getBytes(StandardCharsets.UTF_8));
        return header + "." + payload + ".sig";
    }

    private static final class RecordedRequest {
        final String method;
        final String path;
        final String auth;
        final String contentType;
        final String requestId;
        final byte[] body;

        RecordedRequest(String method, String path, String auth, String contentType, String requestId, byte[] body) {
            this.method = method;
            this.path = path;
            this.auth = auth;
            this.contentType = contentType;
            this.requestId = requestId;
            this.body = body;
        }
    }

    private static final class FakeGateway {
        final HttpServer server;
        final ExecutorService executor;
        final List<RecordedRequest> requests = new ArrayList<>();
        volatile String expectedToken;
        volatile int rodinStatus = 201;
        volatile String queuedRodinType = "application/json";
        volatile int failRodinAt = -1;
        volatile boolean rodinUpstream401;
        volatile boolean rodinBusiness409;
        volatile boolean rodinAlreadyStarted409;
        volatile boolean rodinLongError;
        volatile boolean dropRodin;
        volatile boolean dropAudioMidStream;
        volatile boolean audioPartial206;
        volatile boolean audioContentRange200;
        volatile boolean rodinBinaryResponse;
        volatile byte[] customRodinRawBytes;
        volatile String audioDispositionFilename;
        volatile byte[] customAudioBytes;
        volatile String customRodinRawBody;
        final java.util.Queue<String> nextRodinBodies = new java.util.concurrent.ConcurrentLinkedQueue<>();
        volatile boolean getPaidAlreadyStarted409;
        volatile boolean failPreview500;
        volatile boolean trickleStatus;
        volatile boolean trickleFailImage;
        volatile boolean hugeRodinUuid;
        volatile String customRodinUuid;
        volatile String holdRequestId;
        volatile CountDownLatch holdEntered;
        volatile CountDownLatch holdRelease;
        volatile boolean dropGetPaid;
        volatile int getPaidStatus = 200;
        volatile boolean dropStatus;
        volatile int statusHttp = 201;
        volatile byte[] glbBytes = "glTF-BINARY-TEST-PAYLOAD-12345".getBytes(StandardCharsets.UTF_8);
        volatile byte[] previewBytes = "WEBP-PREVIEW-TEST-BYTES".getBytes(StandardCharsets.UTF_8);
        volatile boolean duplicateArtifactNames;
        volatile boolean emptyDownloadList;
        volatile boolean truncatedDownloadManifest;
        volatile boolean invalidDownloadManifest;
        volatile String customDownloadManifest;
        volatile long slowMs;
        volatile Runnable onDownloadArtifactHook;
        volatile PipelineFixture pipeline;

        FakeGateway(String token) throws Exception {
            this.expectedToken = token;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            executor = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "fake-gateway-worker");
                t.setDaemon(true);
                return t;
            });
            server.setExecutor(executor);
            server.createContext("/", this::handle);
            server.start();
        }

        String base() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        synchronized int countPath(String pathPrefix) {
            int n = 0;
            for (RecordedRequest r : requests) {
                if (r.path.startsWith(pathPrefix)) n++;
            }
            return n;
        }

        synchronized RecordedRequest last(String pathPrefix) {
            for (int i = requests.size() - 1; i >= 0; i--) {
                if (requests.get(i).path.startsWith(pathPrefix)) return requests.get(i);
            }
            return null;
        }

        private void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().toString();
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
            String requestId = exchange.getRequestHeaders().getFirst("X-Request-Id");
            byte[] body = exchange.getRequestBody().readAllBytes();
            synchronized (this) {
                requests.add(new RecordedRequest(method, path, auth, contentType, requestId, body));
            }
            try {
                if (pipeline != null) {
                    pipeline.respond(this, exchange, path, auth, body);
                    return;
                }
                if (slowMs > 0) {
                    Thread.sleep(slowMs);
                }
                if (path.equals("/service/catalog/v1")) {
                    // Mirrors real Go Proxy catalog returning FULL paths (/service/<id>/...) and >12 endpoints.
                    JSONArray h3dEps = new JSONArray()
                            .put(new JSONObject().put("id", "rodin").put("method", "POST").put("path", "/service/hyper3d/rodin").put("summary", "Generate 3D model"))
                            .put(new JSONObject().put("id", "status").put("method", "POST").put("path", "/service/hyper3d/status").put("summary", "Poll status"))
                            .put(new JSONObject().put("id", "download").put("method", "POST").put("path", "/service/hyper3d/download").put("summary", "Download artifacts"));
                    JSONArray bigEps = new JSONArray();
                    for (int i = 0; i < 14; i++) {
                        bigEps.put(new JSONObject().put("id", "ep" + i).put("method", "GET")
                                .put("path", "/service/airbnb/ep" + i).put("summary", "Regular endpoint " + i));
                    }
                    bigEps.put(new JSONObject().put("id", "autocomplete").put("method", "GET")
                            .put("path", "/service/airbnb/autocomplete").put("summary", "Special needle match autocomplete"));
                    JSONObject catalog = new JSONObject().put("services", new JSONArray()
                            .put(new JSONObject()
                                    .put("id", "hyper3d")
                                    .put("title", "Hyper3D Rodin v2")
                                    .put("description", "Text/image to 3D GLB mesh generation")
                                    .put("base_path", "/service/hyper3d")
                                    .put("docs_path", "/service/docs/hyper3d.md")
                                    .put("endpoints", h3dEps))
                            .put(new JSONObject()
                                    .put("id", "airbnb")
                                    .put("title", "Airbnb Search")
                                    .put("description", "Travel listings")
                                    .put("base_path", "/service/airbnb")
                                    .put("docs_path", "/service/docs/airbnb.md")
                                    .put("endpoints", bigEps)));
                    sendJson(exchange, 200, catalog);
                    return;
                }
                if (path.equals("/service/docs.md")) {
                    sendText(exchange, 200, "# Taku Services\n- hyper3d\n- airbnb\n");
                    return;
                }
                if (path.equals("/service/docs/hyper3d.md")) {
                    sendText(exchange, 200, "# Hyper3D Rodin v2\nPOST /service/hyper3d/rodin (108 credits)\n");
                    return;
                }
                if (path.startsWith("/service/docs/")) {
                    sendText(exchange, 404, "Not found");
                    return;
                }
                if (path.startsWith("/cdn/model")) {
                    Runnable hook = onDownloadArtifactHook;
                    if (hook != null) hook.run();
                    sendBytes(exchange, 200, "model/gltf-binary", glbBytes);
                    return;
                }
                if (path.startsWith("/cdn/preview")) {
                    if (failPreview500) {
                        sendText(exchange, 500, "cdn failed");
                        return;
                    }
                    sendBytes(exchange, 200, "image/webp", previewBytes);
                    return;
                }
                if (path.startsWith("/cdn/fail500")) {
                    sendText(exchange, 500, "cdn failed");
                    return;
                }
                if (path.startsWith("/cdn/partial206")) {
                    exchange.getResponseHeaders().set("Content-Range", "bytes 0-9/100");
                    sendBytes(exchange, 206, "application/octet-stream", "0123456789".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                if (path.startsWith("/cdn/trickle")) {
                    exchange.getResponseHeaders().set("Content-Type", "image/png");
                    exchange.sendResponseHeaders(200, 0);
                    try (var os = exchange.getResponseBody()) {
                        for (int i = 0; i < 30; i++) {
                            os.write("x".getBytes(StandardCharsets.UTF_8));
                            os.flush();
                            Thread.sleep(150);
                        }
                    } catch (Exception ignored) {
                    }
                    exchange.close();
                    return;
                }
                if (path.startsWith("/service/")) {
                    if (!("Bearer " + expectedToken).equals(auth)) {
                        // Exact taku-workers userAuth 401 response shape.
                        sendJson(exchange, 401, new JSONObject().put("error", "Unauthorized"));
                        return;
                    }
                    if (path.equals("/service/nano_banana_pro_edit/edit/generate")) {
                        JSONArray images = new JSONArray().put(new JSONObject()
                                .put("file_name", "signedsecret.png")
                                .put("url", base() + "/cdn/preview?ticket=secret"));
                        sendJson(exchange, 200, new JSONObject().put("images", images));
                        return;
                    }
                    if (path.startsWith("/service/hyper3d/rodin")) {
                        if (countPath("/service/hyper3d/rodin") == failRodinAt) {
                            sendJson(exchange, 502, new JSONObject().put("error", "status unknown"));
                            return;
                        }
                        if (dropRodin) {
                            exchange.close();
                            return;
                        }
                        if (rodinUpstream401) {
                            exchange.getResponseHeaders().set("X-Upstream-Status", "401");
                            sendJson(exchange, 401, new JSONObject().put("error", new JSONObject().put("message", "upstream provider key rejected")));
                            return;
                        }
                        if (rodinStatus == 402) {
                            sendJson(exchange, 402, new JSONObject().put("error", new JSONObject().put("message", "Insufficient credits (need 108)")));
                            return;
                        }
                        if (rodinStatus == 409) {
                            if (rodinBusiness409) {
                                sendJson(exchange, 409, new JSONObject().put("error", "media_asset_not_ready").put("message", "Asset still processing"));
                            } else if (rodinAlreadyStarted409) {
                                sendJson(exchange, 409, new JSONObject().put("error", "request_already_started"));
                            } else {
                                sendJson(exchange, 409, new JSONObject().put("error", "request_id_conflict"));
                            }
                            return;
                        }
                        if (rodinStatus >= 400) {
                            if (rodinLongError) {
                                String pad = "x".repeat(260);
                                sendJson(exchange, rodinStatus, new JSONObject().put("message",
                                        pad + " failed https://cdn.example/path/a.glb?ticket=lateSecret999&hdnts=exp=123~hmac=abc"));
                            } else {
                                sendJson(exchange, rodinStatus, new JSONObject().put("message",
                                        "upstream failed https://cdn.example/f?ticket=shortSecret777&hdnts=exp=999"));
                            }
                            return;
                        }
                        String held = holdRequestId;
                        if (held != null && held.equals(requestId)) {
                            CountDownLatch entered = holdEntered;
                            CountDownLatch release = holdRelease;
                            if (entered != null) entered.countDown();
                            if (release != null) release.await(10, TimeUnit.SECONDS);
                        }
                        if (rodinBinaryResponse) {
                            sendBytes(exchange, 200, "audio/mpeg", "NOT-RODIN-JSON".getBytes(StandardCharsets.UTF_8));
                            return;
                        }
                        if (customRodinRawBytes != null) {
                            sendBytes(exchange, rodinStatus, "application/json", customRodinRawBytes);
                            return;
                        }
                        String queued = nextRodinBodies.poll();
                        if (queued != null) {
                            sendBytes(exchange, rodinStatus, queuedRodinType, queued.getBytes(StandardCharsets.UTF_8));
                            return;
                        }
                        if (customRodinRawBody != null) {
                            sendBytes(exchange, rodinStatus, "application/json",
                                    customRodinRawBody.getBytes(StandardCharsets.UTF_8));
                            return;
                        }
                        String respUuid = customRodinUuid != null
                                ? customRodinUuid
                                : (hugeRodinUuid ? "u".repeat(200_000) : "task-uuid-42");
                        sendJson(exchange, rodinStatus, new JSONObject()
                                .put("uuid", respUuid)
                                .put("jobs", new JSONObject().put("subscription_key", "sub-key-99")));
                        return;
                    }
                    if (path.startsWith("/service/hyper3d/status")) {
                        if (dropStatus) {
                            exchange.close();
                            return;
                        }
                        if (trickleStatus) {
                            exchange.getResponseHeaders().set("Content-Type", "application/json");
                            exchange.sendResponseHeaders(201, 0);
                            try (var os = exchange.getResponseBody()) {
                                for (int i = 0; i < 30; i++) {
                                    os.write(" ".getBytes(StandardCharsets.UTF_8));
                                    os.flush();
                                    Thread.sleep(150);
                                }
                                os.write("{\"jobs\":[]}".getBytes(StandardCharsets.UTF_8));
                            } catch (Exception ignored) {
                            }
                            exchange.close();
                            return;
                        }
                        if (statusHttp != 201) {
                            sendJson(exchange, statusHttp, new JSONObject().put("message", "rate limited"));
                            return;
                        }
                        sendJson(exchange, 201, new JSONObject().put("jobs", new JSONArray()
                                .put(new JSONObject().put("uuid", "job-1").put("status", "Done"))));
                        return;
                    }
                    if (path.startsWith("/service/hyper3d/download")) {
                        if (customDownloadManifest != null) {
                            sendBytes(exchange, 201, "application/json", customDownloadManifest.getBytes(StandardCharsets.UTF_8));
                            return;
                        }
                        if (invalidDownloadManifest) {
                            sendText(exchange, 201, "not-json https://cdn.example/x?sig=mustnotleak");
                            return;
                        }
                        if (truncatedDownloadManifest) {
                            // > 256 KiB payload forces truncation
                            StringBuilder big = new StringBuilder("{\"list\":[{\"name\":\"a.glb\",\"url\":\"https://cdn.example/a?sig=mustnotleak\"}],\"pad\":\"");
                            for (int i = 0; i < 300_000; i++) big.append('x');
                            big.append("\"}");
                            sendBytes(exchange, 201, "application/json", big.toString().getBytes(StandardCharsets.UTF_8));
                            return;
                        }
                        if (emptyDownloadList) {
                            sendJson(exchange, 201, new JSONObject().put("list", new JSONArray()));
                            return;
                        }
                        JSONArray list = new JSONArray();
                        list.put(new JSONObject()
                                .put("name", "base_basic_pbr.glb")
                                .put("url", base() + "/cdn/model?sig=supersecret123"));
                        list.put(new JSONObject()
                                .put("name", duplicateArtifactNames ? "base_basic_pbr.glb" : "preview.webp")
                                .put("url", base() + "/cdn/preview?sig=anothersecret456"));
                        sendJson(exchange, 201, new JSONObject().put("list", list));
                        return;
                    }
                    if (path.startsWith("/service/airbnb/autocomplete")) {
                        if (dropGetPaid) {
                            exchange.close();
                            return;
                        }
                        if (getPaidAlreadyStarted409) {
                            sendJson(exchange, 409, new JSONObject().put("error", "request_already_started"));
                            return;
                        }
                        if (getPaidStatus >= 400) {
                            sendJson(exchange, getPaidStatus, new JSONObject().put("message", "backend down"));
                            return;
                        }
                        sendJson(exchange, 200, new JSONObject().put("suggestions", new JSONArray().put("Tokyo")));
                        return;
                    }
                    if (path.startsWith("/service/audio/raw")) {
                        String cdName = audioDispositionFilename != null ? audioDispositionFilename : "clip.mp3";
                        exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + cdName + "\"");
                        if (audioPartial206) {
                            exchange.getResponseHeaders().set("Content-Range", "bytes 0-9/100");
                            sendBytes(exchange, 206, "audio/mpeg", "0123456789".getBytes(StandardCharsets.UTF_8));
                            return;
                        }
                        if (audioContentRange200) {
                            exchange.getResponseHeaders().set("Content-Range", "bytes 0-9/100");
                            sendBytes(exchange, 200, "audio/mpeg", "0123456789".getBytes(StandardCharsets.UTF_8));
                            return;
                        }
                        if (dropAudioMidStream) {
                            exchange.getResponseHeaders().set("Content-Type", "audio/mpeg");
                            exchange.sendResponseHeaders(200, 10000);
                            exchange.getResponseBody().write("PARTIAL123".getBytes(StandardCharsets.UTF_8));
                            exchange.getResponseBody().flush();
                            exchange.close();
                            return;
                        }
                        byte[] payload = customAudioBytes != null
                                ? customAudioBytes
                                : "MP3-RAW-BYTES-OK".getBytes(StandardCharsets.UTF_8);
                        sendBytes(exchange, 200, "audio/mpeg", payload);
                        return;
                    }
                    if (path.startsWith("/service/images/multi")) {
                        JSONArray imgs = new JSONArray()
                                .put(new JSONObject().put("file_name", "img0.png").put("url", base() + "/cdn/model"))
                                .put(new JSONObject().put("file_name", "img1.png").put("url",
                                        base() + (trickleFailImage ? "/cdn/trickle" : "/cdn/fail500")));
                        sendJson(exchange, 200, new JSONObject().put("uuid", "img-job-9").put("images", imgs));
                        return;
                    }
                    if (path.startsWith("/service/images/eleven")) {
                        JSONArray imgs = new JSONArray();
                        for (int i = 0; i < 11; i++) {
                            imgs.put(new JSONObject().put("file_name", "img" + i + ".png").put("url", base() + "/cdn/model"));
                        }
                        sendJson(exchange, 200, new JSONObject().put("uuid", "img-job-11").put("images", imgs));
                        return;
                    }
                    if (path.startsWith("/service/images/huge")) {
                        StringBuilder big = new StringBuilder("{\"pad\":\"");
                        for (int i = 0; i < 280_000; i++) big.append('p');
                        big.append("\",\"images\":[{\"file_name\":\"late.png\",\"url\":\"")
                                .append(base()).append("/cdn/model\"}]}");
                        sendBytes(exchange, 200, "application/json", big.toString().getBytes(StandardCharsets.UTF_8));
                        return;
                    }
                    if (path.startsWith("/service/images/malformed")) {
                        sendBytes(exchange, 200, "application/json",
                                "{broken-json".getBytes(StandardCharsets.UTF_8));
                        return;
                    }
                    if (path.startsWith("/service/images/emptyjson")) {
                        sendBytes(exchange, 200, "application/json",
                                "   ".getBytes(StandardCharsets.UTF_8));
                        return;
                    }
                    if (path.startsWith("/service/images/trailingjson")) {
                        sendBytes(exchange, 200, "application/json",
                                "{}garbage".getBytes(StandardCharsets.UTF_8));
                        return;
                    }
                    if (path.startsWith("/service/images/signedname")) {
                        JSONArray imgs = new JSONArray()
                                .put(new JSONObject()
                                        .put("file_name", "https://example.invalid/dir/pic.png?sig=nameSecret321#frag")
                                        .put("url", base() + "/cdn/model"));
                        sendJson(exchange, 200, new JSONObject().put("uuid", "img-sig-1").put("images", imgs));
                        return;
                    }
                    if (path.startsWith("/service/images/partialmalformed")) {
                        JSONArray imgs = new JSONArray()
                                .put(new JSONObject().put("file_name", "good.png").put("url", base() + "/cdn/model"))
                                .put(new JSONObject().put("file_name", "bad.png"));
                        sendJson(exchange, 200, new JSONObject().put("uuid", "img-mal-1").put("images", imgs));
                        return;
                    }
                    if (path.startsWith("/service/images/emptylist-images")) {
                        JSONArray imgs = new JSONArray()
                                .put(new JSONObject().put("file_name", "fallback_pic.png").put("url", base() + "/cdn/model"));
                        sendJson(exchange, 200, new JSONObject().put("list", new JSONArray()).put("images", imgs));
                        return;
                    }
                    if (path.startsWith("/service/images/emptyimages-url")) {
                        sendJson(exchange, 200, new JSONObject()
                                .put("images", new JSONArray())
                                .put("url", base() + "/cdn/model?sig=urlFallbackSecret"));
                        return;
                    }
                    if (path.startsWith("/service/images/nuljson")) {
                        sendBytes(exchange, 200, "application/json",
                                "{}\u0000garbage".getBytes(StandardCharsets.UTF_8));
                        return;
                    }
                    if (path.startsWith("/service/images/singlequotejson")) {
                        sendBytes(exchange, 200, "application/json",
                                "{'images':[]}".getBytes(StandardCharsets.UTF_8));
                        return;
                    }
                    if (path.startsWith("/service/images/apostrophe-url")) {
                        sendJson(exchange, 200, new JSONObject()
                                .put("url", "https://example.invalid/jane's.png?sig=APOSTROPHE999&exp=1")
                                .put("note", "see 'https://example.invalid/jane's.png?sig=PROSE888'"));
                        return;
                    }
                    if (path.startsWith("/service/images/partial206-json")) {
                        exchange.getResponseHeaders().set("Content-Range", "bytes 0-1/100");
                        sendBytes(exchange, 206, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
                        return;
                    }
                    if (path.startsWith("/service/images/signed-keys")) {
                        sendJson(exchange, 200, new JSONObject()
                                .put("https://example.invalid/a?sig=KEYSECRET1", new JSONObject().put("status", "ok1"))
                                .put("https://example.invalid/a?sig=KEYSECRET2", new JSONObject().put("status", "ok2")));
                        return;
                    }
                    if (path.startsWith("/service/images/null-model-url")) {
                        sendJson(exchange, 200, new JSONObject()
                                .put("list", new JSONArray())
                                .put("images", new JSONArray())
                                .put("model_url", JSONObject.NULL)
                                .put("file_url", base() + "/cdn/model"));
                        return;
                    }
                    if (path.startsWith("/service/images/scalar-true")) {
                        sendBytes(exchange, 200, "application/json", "true".getBytes(StandardCharsets.UTF_8));
                        return;
                    }
                    if (path.startsWith("/service/images/scalar-null")) {
                        sendBytes(exchange, 200, "application/json", "null".getBytes(StandardCharsets.UTF_8));
                        return;
                    }
                    if (path.startsWith("/service/images/gzip-bin")) {
                        byte[] gzip20 = new byte[]{
                                0x1f, (byte) 0x8b, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x03,
                                0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
                        };
                        sendBytes(exchange, 200, "application/gzip", gzip20);
                        return;
                    }
                    if (path.startsWith("/service/images/text-bad-utf8")) {
                        sendBytes(exchange, 200, "text/plain; charset=utf-8",
                                new byte[]{(byte) 0xFF, (byte) 0xFE, (byte) 0x80});
                        return;
                    }
                    if (path.startsWith("/service/images/text-true")) {
                        sendBytes(exchange, 200, "text/plain", "true".getBytes(StandardCharsets.UTF_8));
                        return;
                    }
                    if (path.startsWith("/service/images/text-null")) {
                        sendBytes(exchange, 200, "text/plain", "null".getBytes(StandardCharsets.UTF_8));
                        return;
                    }
                    if (path.startsWith("/service/images/text-quoted")) {
                        sendBytes(exchange, 200, "text/plain", "\"hello\"".getBytes(StandardCharsets.UTF_8));
                        return;
                    }
                    if (path.startsWith("/service/images/chained-urls")) {
                        sendJson(exchange, 200, new JSONObject()
                                .put("https://a.example/x?sig=KEYONE#p|https://b.example/y?sig=KEYTWO",
                                        "https://a.example/x?sig=VALONE#p|https://b.example/y?sig=VALTWO"));
                        return;
                    }
                    if (path.startsWith("/service/images/bad-file-url")) {
                        sendJson(exchange, 200, new JSONObject()
                                .put("file_url", 1234)
                                .put("url", JSONObject.NULL));
                        return;
                    }
                    if (path.startsWith("/service/media/video-sync")) {
                        sendJson(exchange, 200, new JSONObject()
                                .put("schema_version", "taku.managed-media-result.v1")
                                .put("kind", "video")
                                .put("assets", new JSONArray().put(new JSONObject()
                                        .put("url", base() + "/cdn/model?sig=MEDIASECRET")
                                        .put("content_type", "video/mp4"))));
                        return;
                    }
                    if (path.startsWith("/service/media/job-done")) {
                        sendJson(exchange, 200, new JSONObject()
                                .put("schema_version", "taku.media-job.v1")
                                .put("status", "completed")
                                .put("result", new JSONObject()
                                        .put("schema_version", "taku.managed-media-result.v1")
                                        .put("kind", "image")
                                        .put("assets", new JSONArray().put(new JSONObject()
                                                .put("url", base() + "/cdn/preview?sig=JOBSECRET")
                                                .put("content_type", "image/webp")))));
                        return;
                    }
                    if (path.startsWith("/service/media/empty-assets")) {
                        sendJson(exchange, 200, new JSONObject()
                                .put("schema_version", "taku.managed-media-result.v1")
                                .put("kind", "video")
                                .put("assets", new JSONArray()));
                        return;
                    }
                    if (path.startsWith("/service/media/malformed-asset")) {
                        sendJson(exchange, 200, new JSONObject()
                                .put("schema_version", "taku.managed-media-result.v1")
                                .put("kind", "video")
                                .put("assets", new JSONArray()
                                        .put(new JSONObject().put("url", base() + "/cdn/model").put("content_type", "video/mp4"))
                                        .put(new JSONObject().put("url", 123))));
                        return;
                    }
                    sendJson(exchange, 404, new JSONObject().put("error", "not found"));
                    return;
                }
                sendText(exchange, 404, "unknown");
            } catch (Exception e) {
                throw new IOException(e);
            }
        }

        private static void sendJson(HttpExchange ex, int code, JSONObject obj) throws IOException {
            sendBytes(ex, code, "application/json", obj.toString().getBytes(StandardCharsets.UTF_8));
        }

        private static void sendText(HttpExchange ex, int code, String text) throws IOException {
            sendBytes(ex, code, "text/markdown; charset=utf-8", text.getBytes(StandardCharsets.UTF_8));
        }

        private static void sendBytes(HttpExchange ex, int code, String ct, byte[] data) throws IOException {
            ex.getResponseHeaders().set("Content-Type", ct);
            ex.sendResponseHeaders(code, data.length);
            ex.getResponseBody().write(data);
            ex.close();
        }

        void close() {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    private static TakuServices.Failure expectFailure(ThrowingRunnable fn, String expectedCode, String context) throws Exception {
        try {
            fn.run();
        } catch (TakuServices.Failure f) {
            check(expectedCode.equals(f.code), context + ": expected " + expectedCode + ", got " + f.code + " (" + f.getMessage() + ")");
            return f;
        }
        throw new AssertionError(context + ": expected Failure " + expectedCode + " but succeeded");
    }

    private static void expectIoError(ThrowingRunnable fn, String expectedMessage, String context) throws Exception {
        try {
            fn.run();
        } catch (IOException io) {
            check(expectedMessage.equals(io.getMessage()), context + ": expected " + expectedMessage + ", got " + io.getMessage());
            return;
        }
        throw new AssertionError(context + ": expected IOException " + expectedMessage + " but succeeded");
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static boolean containsSubarray(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return true;
        }
        return false;
    }

    private static void verifyVinylBatch(Path root) throws Exception {
        Path work = Files.createDirectories(root.resolve("work"));
        Path stage = Files.createDirectories(root.resolve("stage"));
        String user = fakeJwt("figure-owner", "figure@example.org");
        AtomicReference<String> token = new AtomicReference<>(user);
        String target = "/service/nano_banana_pro_edit/edit/generate";
        FakeGateway g = new FakeGateway(user);
        TakuServices svc = new TakuServices(g.base(), force -> TakuProxyRelay.TokenResult.ok(token.get()),
                Collections.singletonList(work.toFile()), stage.toFile(), true, InetAddress::getAllByName, null);
        try {
            ByteArrayOutputStream fixture = new ByteArrayOutputStream();
            javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(1024, 1024,
                    java.awt.image.BufferedImage.TYPE_INT_RGB), "png", fixture);
            g.previewBytes = fixture.toByteArray();
            JSONArray paths = new JSONArray();
            for (int i = 0; i < 4; i++) {
                Path path = work.resolve((i+1) + ".png");
                // Force the wire body far beyond the ordinary 32 KiB tool input budget.
                byte[] bytes = java.util.Arrays.copyOf(g.previewBytes, 185627);
                bytes[bytes.length - 1] = (byte) i;
                Files.write(path, bytes);
                paths.put(path.toString());
            }
            JSONObject args = new JSONObject().put("images_json", paths.toString());
            check(TakuServiceTools.definition().toString().contains("vinyl_batch"), "vinyl tool registered");
            check("vinyl_batch".equals(TakuServiceTools.name(new JSONObject().put("tool", "taku_service.vinyl_batch"))),
                    "qualified tool name");
            expectFailure(() -> svc.control(new JSONObject().put("action", "vinyl_batch")),
                    "UNSUPPORTED_SERVICE_ACTION", "no direct socket vinyl bypass");
            expectFailure(() -> TakuServiceTools.run(svc, "vinyl_batch", args, true, "fake", () -> false),
                    "UNKNOWN_TOOL", "no model-controlled confirmation");
            for (JSONArray bad : List.of(new JSONArray(), new JSONArray(paths.toString()).put("extra"),
                    new JSONArray().put(paths.get(0)).put(paths.get(0)))) {
                expectFailure(() -> TakuServiceTools.VinylBatch.prepare(svc,
                        new JSONObject().put("images_json", bad.toString()), () -> false),
                        "INVALID_ARGUMENT", "empty/oversize/duplicate list refused");
            }
            expectFailure(() -> TakuServiceTools.VinylBatch.prepare(svc,
                    new JSONObject(args.toString()).put("prompt","override"), () -> false),
                    "INVALID_ARGUMENT", "no arbitrary prompt or field");
            TakuServiceTools.VinylBatch batch = TakuServiceTools.VinylBatch.prepare(svc, args, () -> false);
            JSONObject card = batch.card();
            check(card.getJSONArray("fields").length() == 8 && !card.toString().contains("base64")
                    && card.toString().contains("pad-printed") && card.toString().contains("missing body")
                    && !card.toString().contains(user) && g.countPath(target) == 0, "full card, no upload before approval");
            byte[] original = Files.readAllBytes(Path.of(paths.getString(0)));
            Files.writeString(Path.of(paths.getString(0)), "changed");
            JSONObject result = batch.submitOnce(() -> false);
            Files.write(Path.of(paths.getString(0)), original);
            check(result.getInt("completed") == 4 && g.countPath(target) == 4, "four saved figures: " + result);
            check(!result.toString().contains("secret") && !result.toString().contains("base64"), "return local paths only");
            for (int i = 0; i < 4; i++) {
                JSONObject row = result.getJSONArray("items").getJSONObject(i);
                RecordedRequest r = g.requests.stream().filter(t -> row.optString("requestId").equals(t.requestId))
                        .findFirst().orElseThrow();
                JSONObject body = new JSONObject(new String(r.body, StandardCharsets.UTF_8));
                byte[] uploaded = Base64.getDecoder().decode(body.getJSONArray("image_urls").getString(0).split(",", 2)[1]);
                check(row.getInt("index") == i + 1 && r.contentType.startsWith("application/json")
                        && body.getJSONArray("image_urls").length() == 1 && body.getInt("num_images") == 1
                        && !body.getBoolean("sync_mode") && body.getBoolean("limit_generations")
                        && "1K".equals(body.getString("resolution")) && "png".equals(body.getString("output_format"))
                        && java.util.Arrays.equals(uploaded, Files.readAllBytes(Path.of(paths.getString(i)))),
                        "one pinned image and one output, stable index despite concurrent requests");
                Path saved = Path.of(row.getJSONArray("saved").getJSONObject(0).getString("path"));
                check(saved.equals(Path.of(paths.getString(i) + ".vinyl-v1/figure-"
                        + row.getString("source_sha256") + "-" + row.getString("sha256") + ".png"))
                        && java.util.Arrays.equals(Files.readAllBytes(saved), g.previewBytes), "PNG saved under its own source");
            }
            String figure = result.getJSONArray("items").getJSONObject(0).getJSONArray("saved").getJSONObject(0).getString("path");
            JSONObject next = new JSONObject().put("images_json", new JSONArray().put(figure).toString());
            TakuServiceTools.RodinBatch handoff = TakuServiceTools.RodinBatch.prepare(svc, next, () -> false);
            check(handoff.card().getJSONArray("fields").getJSONObject(2).getString("value").contains(" as \"figure.png\""), "Rodin accepts the staged reference without forwarding the source hash");
            handoff.release();
            Files.write(Path.of(figure), new byte[]{1}, java.nio.file.StandardOpenOption.APPEND);
            expectFailure(() -> TakuServiceTools.RodinBatch.prepare(svc, next, () -> false),
                    "INVALID_ARGUMENT", "reject a changed figure before confirmation");
            expectFailure(() -> batch.submitOnce(() -> false), "STALE_CONFIRMATION", "cannot replay paid batch");
            TakuServiceTools.VinylBatch cancelled = TakuServiceTools.VinylBatch.prepare(svc, args, () -> false);
            check(cancelled.submitOnce(() -> true).getInt("unstarted") == 4 && g.countPath(target) == 4,
                    "no upload on cancel");
            TakuServiceTools.VinylBatch switched = TakuServiceTools.VinylBatch.prepare(svc, args, () -> false);
            token.set(fakeJwt("switched", "switched@example.org"));
            check(switched.submitOnce(() -> false).getInt("completed") == 0 && g.countPath(target) == 4,
                    "account switch invalidates approval");
            token.set(user);
            g.failPreview500 = true;
            JSONObject failed = TakuServiceTools.VinylBatch.prepare(svc, args, () -> false).submitOnce(() -> false);
            check(failed.getInt("unstarted") == 2 && failed.getInt("completed") == 0 && g.countPath(target) == 6
                    && failed.toString().contains("PAID_SAVE_FAILED"), "failed downloads stop future wave, no retry");
            g.failPreview500 = false;
            g.previewBytes = "invalid PNG".getBytes(StandardCharsets.UTF_8);
            JSONObject bad = TakuServiceTools.VinylBatch.prepare(svc, args, () -> false).submitOnce(() -> false);
            check(bad.getInt("unstarted") == 2 && bad.getInt("completed") == 0 && g.countPath(target) == 8,
                    "malformed image does not become a model input");
            try (var files = Files.list(stage)) {
                check(files.findAny().isEmpty(), "all snapshots removed after completion and failure");
            }
        } finally {
            svc.releaseAllStages();
            g.close();
        }
    }

    private static String clawHash(byte[] bytes) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static String clawHash(String text) throws Exception {
        return clawHash(text.getBytes(StandardCharsets.UTF_8));
    }

    private static JSONObject oneClawImage(Path image) throws Exception {
        return new JSONObject().put("images_json", new JSONArray().put(image.toString()).toString());
    }

    private static Path clawSource(Path work, String id, String owner, byte[] bytes) throws Exception {
        Path project = work.resolve("claw." + id);
        Path input = Files.createDirectories(project.resolve("input"));
        Files.writeString(project.resolve("owner"), owner + "\n");
        Files.writeString(project.resolve("input.tsv"), "1\t" + clawHash(bytes) + "\n");
        return Files.write(input.resolve("1.png"), bytes);
    }

    private static void verifyClawBatches(Path root) throws Exception {
        // These are ClawJobs' recipe fingerprints. Parameter, prompt or stage changes must
        // invalidate old cache keys and require the planner and broker to agree on the new ones.
        String vinyl = "9c8636c549483dc4d6fd3ad3f3a4601a1ef5bf8bf7a42118b209e7cf16c932b9";
        String rodin = "5246778b36bf2c45ac1a8853d38ec1c0707fea37b77813cdf5956432860d5d7d";
        String edit = "/service/nano_banana_pro_edit/edit/generate", model = "/service/hyper3d/rodin";
        String user = fakeJwt("claw-one", "one@example.org"), other = fakeJwt("claw-two", "two@example.org");
        String owner = clawHash("claw-one"), owner2 = clawHash("claw-two");
        Path work = Files.createDirectories(root.resolve("work")), stage = Files.createDirectories(root.resolve("stage"));
        AtomicReference<String> token = new AtomicReference<>(user);
        FakeGateway g = new FakeGateway(user);
        TakuProxyRelay.TokenSupplier auth = force -> TakuProxyRelay.TokenResult.ok(token.get());
        List<File> roots = Collections.singletonList(work.toFile());
        TakuServices svc = new TakuServices(g.base(), auth, roots, stage.toFile(), true, InetAddress::getAllByName, null);
        try {
            ByteArrayOutputStream fixture = new ByteArrayOutputStream();
            javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(1024, 1024,
                    java.awt.image.BufferedImage.TYPE_INT_RGB), "png", fixture);
            g.previewBytes = fixture.toByteArray();
            fixture.reset();
            javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(48, 48,
                    java.awt.image.BufferedImage.TYPE_INT_RGB), "png", fixture);
            byte[] sticker = fixture.toByteArray();
            String sourceHash = clawHash(sticker), figureHash = clawHash(g.previewBytes);
            String vinylId = "taku-claw-" + clawHash(owner + "|" + vinyl + "|" + sourceHash);
            String rodinId = "taku-claw-" + clawHash(owner + "|" + rodin + "|" + figureHash);
            Path source = clawSource(work, "a1B2c3D4", owner, sticker);
            Path project = source.getParent().getParent();
            JSONObject args = oneClawImage(source);
            JSONObject again = oneClawImage(clawSource(work, "aaaabbbb", owner, sticker));
            JSONObject otherArgs = oneClawImage(clawSource(work, "cccceeee", owner2, sticker));
            expectFailure(() -> TakuServiceTools.VinylBatch.prepare(svc, otherArgs, () -> false),
                    "STALE_CONFIRMATION", "another account cannot upload this project's sticker");
            expectFailure(() -> TakuServiceTools.RodinBatch.prepare(svc, args, () -> false),
                    "INVALID_ARGUMENT", "do not bill the pre-vinyl Rodin recipe for a raw sticker");
            expectFailure(() -> svc.prepareCall(new JSONObject().put("service","hyper3d").put("path", "/rodin")
                    .put("requestId", vinylId)), "INVALID_ARGUMENT", "paid generic caller cannot inject a claw receipt");
            JSONObject generic = TakuServiceTools.RodinBatch.intentControl();
            generic.getJSONArray("files").getJSONObject(0).put("path", source.toString());
            expectFailure(() -> svc.prepareCall(generic), "INVALID_ARGUMENT", "paid generic call cannot bypass the planner");
            Files.writeString(project.resolve("input.tsv"), "1\t" + figureHash + "\n");
            expectFailure(() -> TakuServiceTools.VinylBatch.prepare(svc, args, () -> false),
                    "INVALID_ARGUMENT", "validate staged bytes against their own manifest row");
            Files.writeString(project.resolve("input.tsv"), "1\t" + sourceHash + "\n");
            TakuServiceTools.VinylBatch pending = TakuServiceTools.VinylBatch.prepare(svc, args, () -> false);
            Files.writeString(project.resolve("owner"), owner2);
            check(pending.submitOnce(() -> false).toString().contains("STALE_CONFIRMATION")
                    && g.countPath(edit) == 0, "owner is rechecked at submission");
            Files.writeString(project.resolve("owner"), owner);
            TakuServiceTools.VinylBatch first = TakuServiceTools.VinylBatch.prepare(svc, args, () -> false);
            TakuServiceTools.VinylBatch queued = TakuServiceTools.VinylBatch.prepare(svc, again, () -> false);
            check(first.card().toString().contains(vinylId) && queued.card().toString().contains(vinylId)
                    && g.countPath(edit) == 0, "same owner and sticker share an ID across workspaces before approval");
            JSONObject saved = first.submitOnce(() -> false).getJSONArray("items").getJSONObject(0);
            check(vinylId.equals(saved.getString("requestId")) && vinylId.equals(g.last(edit).requestId)
                    && figureHash.equals(saved.getString("sha256")), "card, request header, saved figure and receipt agree");
            check(queued.submitOnce(() -> false).toString().contains("REQUEST_CONFLICT") && g.countPath(edit) == 1,
                    "two already prepared cards can send only one billable edit");
            TakuServices.Failure conflict = expectFailure(
                    () -> TakuServiceTools.VinylBatch.prepare(svc, again, () -> false), "REQUEST_CONFLICT",
                    "a duplicate figure is stopped before a new paid card");
            check(conflict.getMessage().contains("request_id=" + vinylId), "conflict identifies the existing receipt");
            Path figure = Path.of(saved.getJSONArray("saved").getJSONObject(0).getString("path"));
            JSONObject receipt = svc.listReceipts(vinylId).getJSONArray("receipts").getJSONObject(0);
            check("succeeded".equals(receipt.getString("state")) && !receipt.has("duplicateAttempts")
                    && receipt.getJSONArray("saved").getJSONObject(0).getString("path").equals(figure.toString())
                    && !receipt.has("accountSub"), "local rejection cannot replace the original saved path or expose owner");
            JSONObject next = oneClawImage(figure);
            Path forged = Files.copy(figure, figure.resolveSibling("figure-" + owner + "-" + figureHash + ".png"));
            expectFailure(() -> TakuServiceTools.RodinBatch.prepare(svc, oneClawImage(forged), () -> false),
                    "INVALID_ARGUMENT", "reject a valid figure bound to the wrong source digest");
            expectFailure(() -> TakuServiceTools.VinylBatch.prepare(svc, next, () -> false),
                    "INVALID_ARGUMENT", "do not pass a figure back through the edit stage");
            TakuServiceTools.RodinBatch second = TakuServiceTools.RodinBatch.prepare(svc, next, () -> false);
            TakuServiceTools.RodinBatch held = TakuServiceTools.RodinBatch.prepare(svc, next, () -> false);
            check(second.card().toString().contains(rodinId) && second.card().toString().contains("108")
                    && !rodinId.equals(vinylId) && g.countPath(model) == 0, "Rodin card uses a separate figure-scoped ID");
            JSONObject accepted = second.submitOnce(() -> false).getJSONArray("items").getJSONObject(0);
            check(rodinId.equals(accepted.getString("requestId")) && rodinId.equals(g.last(model).requestId)
                    && held.submitOnce(() -> false).toString().contains("REQUEST_CONFLICT") && g.countPath(model) == 1,
                    "a second Rodin confirmation cannot re-bill the accepted job");
            String task = accepted.getJSONObject("data").getString("uuid");
            TakuServices restart = new TakuServices(g.base(), auth, roots, stage.toFile(), true, InetAddress::getAllByName, null);
            expectFailure(() -> TakuServiceTools.RodinBatch.prepare(restart, next, () -> false),
                    "REQUEST_CONFLICT", "Rodin card cannot be reopened after restart");
            check(task.equals(restart.listReceipts(rodinId).getJSONArray("receipts").getJSONObject(0)
                    .getString("taskUuid")), "restart recovers the task UUID");
            check(restart.mayResumeClaw(rodinId, task) && !restart.mayResumeClaw(vinylId, task)
                    && !restart.mayResumeClaw(rodinId, "wrong-task"), "resume only the successful matching model");
            JSONObject status = restart.control(new JSONObject().put("action", "call").put("service", "hyper3d")
                    .put("path", "/status").put("body", new JSONObject().put("subscription_key","sub-key-99")));
            JSONObject download = restart.control(new JSONObject().put("action", "call").put("service", "hyper3d")
                    .put("path", "/download").put("body", new JSONObject().put("task_uuid", task))
                    .put("saveDir", project.resolve("models/" + task).toString()));
            check(status.getInt("status") == 201 && download.getJSONArray("saved").length() > 0
                    && restart.listReceipts("").getJSONArray("receipts").length() == 2,
                    "existing receipts allow free polling and downloads");
            token.set(other);
            g.expectedToken = other;
            check(!restart.mayResumeClaw(rodinId, task), "model recovery cannot cross accounts");
            check(restart.listReceipts("").getJSONArray("receipts").length() == 0, "other owner sees no receipts");
            expectFailure(() -> TakuServiceTools.RodinBatch.prepare(restart, next, () -> false),
                    "STALE_CONFIRMATION", "different account cannot use first owner's figure");
            String edit2 = "taku-claw-" + clawHash(owner2 + "|" + vinyl + "|" + sourceHash);
            String model2 = "taku-claw-" + clawHash(owner2 + "|" + rodin + "|" + figureHash);
            JSONObject saved2 = TakuServiceTools.VinylBatch.prepare(restart, otherArgs, () -> false)
                    .submitOnce(() -> false).getJSONArray("items").getJSONObject(0);
            check(edit2.equals(saved2.getString("requestId")) && !edit2.equals(vinylId) && g.countPath(edit) == 2,
                    "another owner has an independent request for the same bytes");
            JSONObject next2 = oneClawImage(Path.of(saved2.getJSONArray("saved").getJSONObject(0).getString("path")));
            g.failRodinAt = 2;
            JSONObject uncertain = TakuServiceTools.RodinBatch.prepare(restart, next2, () -> false)
                    .submitOnce(() -> false).getJSONObject("failure");
            check(model2.equals(uncertain.getString("requestId")) && uncertain.getString("error").contains("OUTCOME_UNKNOWN"),
                    "network ambiguity keeps the exact second account request ID");
            TakuServices after502 = new TakuServices(g.base(), auth, roots, stage.toFile(), true, InetAddress::getAllByName, null);
            expectFailure(() -> TakuServiceTools.RodinBatch.prepare(after502, next2, () -> false),
                    "REQUEST_CONFLICT", "unknown paid result also prevents another confirmation after restart");
            check(g.countPath(model) == 2 && "outcome_unknown".equals(after502.listReceipts(model2)
                    .getJSONArray("receipts").getJSONObject(0).getString("state")),
                    "no retry or overwrite after uncertain charge");
            try (var files = Files.list(stage)) {
                check(files.findAny().isEmpty(), "claw checks release metadata and image snapshots");
            }
        } finally {
            svc.releaseAllStages();
            g.close();
        }
    }

    private static final String RODIN_NOTICE =
            "Submitted. Please check progress via /api/v2/status and get download link via /api/v2/download";
    private static final String LONG_POLL_KEY = "test-poll-key-" + "k".repeat(4097);

    private static JSONObject rodinSubmitted(String task, String job) throws Exception {
        return new JSONObject().put("message", RODIN_NOTICE).put("uuid", task)
                .put("consumed", 0.5).put("submit_time", "2026-12-16T11:03:21Z").put("prompt", "")
                .put("jobs", new JSONObject().put("subscription_key", LONG_POLL_KEY)
                        .put("uuids", new JSONArray().put(job)));
    }

    private static void verifyRodinSubmittedNotice(Path root) throws Exception {
        String task = "362ea405-9007-4476-acc5-d94fadd24900";
        String job = "34b626f5-1ff6-42e2-93ee-001bd951f5cf";
        String note = RODIN_NOTICE;
        String token = LONG_POLL_KEY;
        String accepted = rodinSubmitted(task, job).toString();
        Path work = Files.createDirectories(root.resolve("work"));
        Path stage = Files.createDirectories(root.resolve("stage"));
        Path png = Files.write(work.resolve("figure.png"), new byte[]{(byte)137,80,78,71,13,10,26,10,1});
        String owner = fakeJwt("notice-owner", "test@example.org");
        FakeGateway gateway = new FakeGateway(owner);
        TakuServices svc = new TakuServices(gateway.base(), force -> TakuProxyRelay.TokenResult.ok(owner),
                Collections.singletonList(work.toFile()), stage.toFile(), true, InetAddress::getAllByName, null);
        try {
            check(clawHash("notice-owner").equals(svc.clawOwnerHash()), "claw identity hashes the current subject");
            int sent = 0;
            for (String response : List.of(accepted, accepted.replace(note, note + " rejected"),
                    accepted.replace(job, "bad-id"), accepted.replace(job, job + "\",\"" + job),
                    accepted.replace(job, job + "\",\"" + job.toUpperCase(java.util.Locale.ROOT)),
                    accepted.replace(token, " " + token), accepted.replace(token, ""),
                    new JSONObject(accepted).put("consumed", "0.5").toString(),
                    new JSONObject(accepted).put("consumed", 0).toString(),
                    new JSONObject(accepted).put("prompt", new JSONObject()).toString(),
                    new JSONObject(accepted).put("submit_time", false).toString(),
                    new JSONObject(accepted).put("status", "pending").toString(),
                    new JSONObject(accepted).put("success", false).toString(),
                    new JSONObject(accepted).put("error", "failed").toString(),
                    accepted.replace("\"uuids\"", "\"message\":\"failed\",\"uuids\""))) {
                JSONObject control = new JSONObject().put("action", "call").put("service", "hyper3d")
                        .put("method", "POST").put("path", "/rodin")
                        .put("files", new JSONArray().put(new JSONObject().put("field", "images").put("path", png.toString())));
                TakuServices.PreparedCall p = svc.prepareBatchMember(control, () -> false);
                control.put("stageId", p.stageId).put("requestId", p.requestId);
                gateway.nextRodinBodies.add(response);
                TakuServices.Failure failure = expectFailure(
                        () -> svc.submitRodinMember(control, p.pin, p.stageId, () -> false),
                        "PAID_SAVE_FAILED", "paid receipt remains explicit when polling cannot continue");
                String recovered = svc.downloadOnlyRodinUuid(failure, p.accountSub, p.requestId);
                check((accepted.equals(response) ? task : "").equals(recovered),
                        "only a verified submitted notice with a clean oversized key can continue");
                check(svc.downloadOnlyRodinUuid(failure, "wrong-owner", p.requestId).isEmpty()
                        && svc.downloadOnlyRodinUuid(failure, p.accountSub, "wrong-request").isEmpty(),
                        "download recovery bound to exact owner and request");
                check(!failure.getMessage().contains(token) && !failure.getMessage().contains(note)
                        && !Files.readString(root.resolve("service-receipts.json")).contains(token),
                        "notice and polling token stay private");
                check(gateway.countPath("/service/hyper3d/rodin") == ++sent, "no automatic paid retry");
            }
            JSONObject generic = new JSONObject().put("action", "call").put("service", "hyper3d")
                    .put("method", "POST").put("path", "/rodin").put("requestId", "generic-rodin-notice")
                    .put("body", new JSONObject().put("prompt", "toy"));
            TakuServices.PreparedCall call = svc.prepareCall(generic);
            gateway.nextRodinBodies.add(accepted);
            TakuServices.Failure untyped = expectFailure(
                    () -> svc.control(generic.put("confirmed", true).put("pin", call.pin)),
                    "PAID_SAVE_FAILED", "untyped gateway path retains the original error classification");
            check(svc.downloadOnlyRodinUuid(untyped, call.accountSub, call.requestId).isEmpty(),
                    "generic response cannot authorize continuation of an unrelated batch");
        } finally {
            svc.releaseAllStages();
            gateway.close();
        }
    }

    // Delay one PNG until the first paid model request. A wave barrier between the two
    // services would deadlock, so the latch also has a finite host-test timeout.
    private static final class PipelineFixture {
        static final String EDIT = "/service/nano_banana_pro_edit/edit/generate";
        static final String MODEL = "/service/hyper3d/rodin";
        static final String DOWNLOAD = "/service/hyper3d/download";
        static final int SIZE = 8;
        private final byte[][] originals = new byte[SIZE][], figures = new byte[SIZE][], models = new byte[SIZE][];
        final CountDownLatch edits = new CountDownLatch(4), submissions = new CountDownLatch(3),
                downloads = new CountDownLatch(3), startModel = new CountDownLatch(1);
        final AtomicBoolean overlapped = new AtomicBoolean(), stalls = new AtomicBoolean();
        volatile int generation;
        volatile CountDownLatch holdModels;
        volatile boolean dropOneModel, previewFirst, rejectLastWave;
        volatile JSONObject balance;
        volatile int balanceStatus = 200;
        volatile ModelWindow window;
        final AtomicInteger modelOrdinal = new AtomicInteger();
        final CountDownLatch lastWave = new CountDownLatch(3);
        final Set<String> previews = java.util.concurrent.ConcurrentHashMap.newKeySet();
        volatile DownloadTime downloadTime;
        volatile JSONObject manifest;
        volatile DownloadGate gate;
        final java.util.Queue<String> downloadFaults = new java.util.concurrent.ConcurrentLinkedQueue<>();

        PipelineFixture(Path ws, String owner) throws Exception {
            Path input = Files.createDirectories(ws.resolve("input"));
            Files.createDirectories(ws.resolve("models"));
            Files.writeString(ws.resolve("owner"), owner + "\n");
            StringBuilder rows = new StringBuilder();
            for (int i = 0; i < originals.length; i++) {
                originals[i] = png(32, i);
                figures[i] = png(1024, i);
                models[i] = glb(i);
                Files.write(input.resolve((i + 1) + ".png"), originals[i]);
                rows.append(i + 1).append('\t').append(clawHash(originals[i])).append('\n');
            }
            Files.writeString(ws.resolve("input.tsv"), rows.toString());
        }

        private static byte[] png(int side, int pixel) throws Exception {
            var image = new java.awt.image.BufferedImage(side, side, java.awt.image.BufferedImage.TYPE_INT_RGB);
            image.setRGB(pixel + 1, 5, 0xff7733);
            var bytes = new ByteArrayOutputStream();
            javax.imageio.ImageIO.write(image, "png", bytes);
            return bytes.toByteArray();
        }

        private static byte[] glb(int index) {
            String json = "{\"asset\":{\"version\":\"2.0\",\"generator\":\"toy-" + index + "\"}}";
            byte[] chunk = (json + " ".repeat((-json.length()) & 3)).getBytes(StandardCharsets.UTF_8);
            return java.nio.ByteBuffer.allocate(chunk.length + 20).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .putInt(0x46546c67).putInt(2).putInt(20 + chunk.length)
                    .putInt(chunk.length).putInt(0x4e4f534a).put(chunk).array();
        }

        private String id(int i) { return "3c18a172-1b6c-47d6-b362-6722a13313" + generation + i; }

        private void enter(CountDownLatch latch) throws InterruptedException {
            latch.countDown();
            if (!latch.await(8, TimeUnit.SECONDS)) stalls.set(true);
        }

        void respond(FakeGateway gateway, HttpExchange ex, String path, String auth, byte[] body) throws Exception {
            if (path.equals("/payment/balance")) {
                if (!"GET".equals(ex.getRequestMethod()) || body.length!=0 || !("Bearer "+gateway.expectedToken).equals(auth))
                    throw new AssertionError("unexpected balance request");
                FakeGateway.sendJson(ex,balanceStatus,balance==null ? new JSONObject().put("available_credits",5000) : balance);
                return;
            }
            if (path.startsWith("/service/") && !("Bearer " + gateway.expectedToken).equals(auth)) {
                FakeGateway.sendText(ex, 401, "Invalid account");
                return;
            }
            // Each exchange represents an independent synthetic upstream request. We may
            // deliberately hold every handler behind latches or abort a single POST.
            ex.getResponseHeaders().set("Connection","close");
            if (path.equals(EDIT)) {
                enter(edits);
                if (window!=null && window.edits.incrementAndGet()>4) window.awaitRelease();
                String url = new JSONObject(new String(body, StandardCharsets.UTF_8))
                        .getJSONArray("image_urls").getString(0);
                byte[] src = Base64.getDecoder().decode(url.substring(url.indexOf(',') + 1));
                for (int i = 0; i < originals.length; i++) if (Arrays.equals(src, originals[i])) {
                    if (i == 3) overlapped.set(startModel.await(8, TimeUnit.SECONDS));
                    FakeGateway.sendJson(ex, 200, new JSONObject().put("images", new JSONArray().put(
                            new JSONObject().put("url", gateway.base() + "/figure/" + i))));
                    return;
                }
            } else if (path.equals(MODEL)) {
                startModel.countDown();
                enter(submissions);
                if (window!=null && window.reject(ex)) return;
                if (rejectLastWave && modelOrdinal.incrementAndGet() > 4) {
                    enter(lastWave);
                    FakeGateway.sendJson(ex,402,new JSONObject().put("error","Insufficient credits"));
                    return;
                }
                CountDownLatch hold = holdModels;
                if (hold != null && !hold.await(8, TimeUnit.SECONDS)) stalls.set(true);
                for (int i = 0; i < figures.length; i++) if (containsSubarray(body, figures[i])) {
                    if (dropOneModel && i == 0) {
                        ex.close(); // Lost response after the request body was received.
                        return;
                    }
                    JSONObject result = rodinSubmitted(id(i), "cc11b2f0-b17f-4c7e-af6c-248b9a79c4c" + i);
                    if (!previewFirst && i % 2 == 1) result.getJSONObject("jobs").put("subscription_key", "valid-" + i);
                    FakeGateway.sendJson(ex, 201, result);
                    return;
                }
            } else if (path.equals("/service/hyper3d/status")) {
                FakeGateway.sendJson(ex, 201, new JSONObject().put("jobs", new JSONArray().put(
                        new JSONObject().put("status", "Done"))));
                return;
            } else if (path.equals(DOWNLOAD)) {
                enter(downloads);
                if (gate != null && !gate.duringBody) gate.hold();
                if (manifest != null) {
                    FakeGateway.sendJson(ex, 201, manifest);
                    return;
                }
                String fault = downloadFaults.poll();
                if (fault != null) {
                    if (!"LONG".equals(fault)) downloadTime.elapsed = 601; // Simulate crossing the original deadline.
                    switch (fault) {
                        case "OFFLINE" -> ex.close();
                        case "TIMEOUT" -> FakeGateway.sendText(ex,504,"Timed out");
                        case "MALFORMED" -> FakeGateway.sendJson(ex,201,new JSONObject().put("bad",1));
                        case "PREVIEW_LIMIT" -> FakeGateway.sendJson(ex,201,new JSONObject().put("list",
                                new JSONArray().put(new JSONObject().put("name","Preview.WEBP")
                                        .put("url",gateway.base()+"/preview?view=raw"))));
                        case "CDN_TIMEOUT" -> FakeGateway.sendJson(ex,201,new JSONObject().put("list",
                                new JSONArray().put(new JSONObject().put("name","model.glb")
                                        .put("url",gateway.base()+"/timeout"))));
                        default -> FakeGateway.sendJson(ex,201,new JSONObject().put("list",new JSONArray()));
                    }
                    return;
                }
                String task = new JSONObject(new String(body, StandardCharsets.UTF_8)).getString("task_uuid");
                for (int i = 0; i < figures.length; i++) if (task.equals(id(i))) {
                    JSONArray files = new JSONArray();
                    if (previewFirst) files.put(new JSONObject().put("name","preview.webp")
                            .put("url",gateway.base() + "/preview"));
                    if (!previewFirst || !previews.add(task))
                        files.put(new JSONObject().put("name",previewFirst ? "base_basic_pbr.glb" : "model.glb")
                                .put("url",gateway.base() + "/model/" + i));
                    FakeGateway.sendJson(ex, 201, new JSONObject().put("list",files));
                    return;
                }
            } else if (path.equals("/timeout")) {
                FakeGateway.sendText(ex,504,"Timed out");
                return;
            } else if (path.startsWith("/assets/")) {
                FakeGateway.sendBytes(ex,200,"application/octet-stream",models[1]);
                return;
            } else if (path.equals("/preview")) {
                FakeGateway.sendBytes(ex, 200, "image/webp", new byte[]{1,2,3});
                return;
            } else if (path.startsWith("/figure/") || path.startsWith("/model/")) {
                int i = Integer.parseInt(path.substring(path.lastIndexOf('/') + 1));
                if (window!=null && path.startsWith("/model/")) {
                    int slot=window.reached.incrementAndGet();
                    window.held.countDown();
                    window.awaitRelease();
                    if (slot<=2 && !window.others.await(12,TimeUnit.SECONDS)) throw new AssertionError("retained slots");
                    window.live.decrementAndGet();
                }
                if (gate != null && gate.duringBody && path.equals("/model/1")) {
                    byte[] glb = models[i];
                    ex.getResponseHeaders().set("Content-Type","model/gltf-binary");
                    ex.sendResponseHeaders(200,glb.length);
                    try (var out = ex.getResponseBody()) {
                        out.write(glb,0,20);
                        out.flush();
                        gate.hold();
                        out.write(glb,20,glb.length-20);
                    }
                    return;
                }
                if (path.startsWith("/figure/")) FakeGateway.sendBytes(ex, 200, "image/png", figures[i]);
                else FakeGateway.sendBytes(ex, 200, "model/gltf-binary", models[i]);
                return;
            }
            FakeGateway.sendText(ex, 400, "Unknown stage or unpaired input");
        }
    }

    private static void verifyClawPipeline(Path root) throws Exception {
        Path work = Files.createDirectories(root.resolve("work")).toRealPath();
        Path stage = Files.createDirectories(root.resolve("stage"));
        Path ws = work.resolve("claw.AbcD1245");
        String owner = fakeJwt("pipeline", "pipeline@example.org");
        AtomicReference<String> token = new AtomicReference<>(owner);
        FakeGateway g = new FakeGateway(owner);
        TakuProxyRelay.TokenSupplier auth = force -> TakuProxyRelay.TokenResult.ok(token.get());
        List<File> roots = Collections.singletonList(work.toFile());
        TakuServices svc = new TakuServices(g.base(), auth, roots, stage.toFile(), true, InetAddress::getAllByName, null);
        try {
            PipelineFixture fx = g.pipeline = new PipelineFixture(ws, clawHash("pipeline"));
            int n = PipelineFixture.SIZE;
            JSONObject input = new JSONObject().put("workspace", ws.toString());
            expectFailure(() -> ClawPipeline.prepare(svc, work,
                    new JSONObject(input.toString()).put("confirmed", true), () -> false),
                    "INVALID_ARGUMENT", "a tool argument cannot bypass approval");
            var cancelled = ClawPipeline.prepare(svc, work, input, () -> false);
            try {
                JSONObject stopped = cancelled.submitOnce(() -> true);
                check(!"finish".equals(stopped.optString("stage")), "cancelled pipeline stops before charging");
            } catch (TakuServices.Failure e) {
                check("TURN_NOT_ACTIVE".equals(e.code), "pipeline cancellation returned " + e.code);
            } finally { cancelled.release(); }
            var stale = ClawPipeline.prepare(svc, work, input, () -> false);
            try {
                token.set(fakeJwt("other-pipeline", "other@example.org"));
                expectFailure(() -> stale.submitOnce(() -> false),
                        "STALE_CONFIRMATION", "changing the active account invalidates the card");
            } finally {
                token.set(owner);
                stale.release();
            }
            check(g.requests.isEmpty(), "preparation, cancellation and account changes do not contact the provider");

            var batch = ClawPipeline.prepare(svc, work, input, () -> false);
            try {
                check(batch.card() != null && g.requests.isEmpty(), "one review before the first paid item");
                JSONObject result = batch.submitOnce(() -> false);
                check("finish".equals(result.optString("stage")) && result.optInt("count") == n,
                        "mixed normal and download-only jobs complete: " + result);
                check(!result.toString().contains(LONG_POLL_KEY), "poll credential not returned by pipeline");
                expectFailure(() -> batch.submitOnce(() -> false), "STALE_CONFIRMATION", "pipeline cannot be replayed");
            } finally { batch.release(); }
            check(fx.overlapped.get() && !fx.stalls.get(), "four edits, three submissions and three downloads overlap");
            check(g.countPath(PipelineFixture.EDIT) == n && g.countPath(PipelineFixture.MODEL) == n
                    && g.countPath(PipelineFixture.DOWNLOAD) == n && g.countPath("/service/hyper3d/status") == 0,
                    "one request per input and stage, with no redundant status polling");
            for (int i = 0; i < n; i++) {
                String binding = Files.readString(ws.resolve("vinyl-" + (i + 1) + ".tsv")).trim();
                check(binding.equals(clawHash(fx.figures[i]) + "\t" + fx.id(i)),
                        "work index matches the original and its exact figure");
                try (var files = Files.list(ws.resolve("models").resolve(fx.id(i)))) {
                    List<Path> glbs = files.filter(p -> p.toString().endsWith(".glb")).toList();
                    check(glbs.size() == 1 && Arrays.equals(fx.models[i], Files.readAllBytes(glbs.get(0))),
                            "one matching model per job");
                }
            }
            int total = g.requests.size();
            TakuServices restart = new TakuServices(g.base(), auth, roots, stage.toFile(), true, InetAddress::getAllByName, null);
            String[] ids = new String[n];
            for (int i = 0; i < ids.length; i++) {
                ids[i] = org.agentos.assistant.ClawJobs.requestId(clawHash("pipeline"), true, clawHash(fx.figures[i]));
                check(restart.mayResumeClaw(ids[i], fx.id(i))
                        && !restart.mayResumeClaw(ids[i], fx.id((i + 1) % n)), "only a verified receipt restores its model");
            }
            check(!restart.listReceipts("").toString().contains("clawDownloadOnly"), "private recovery proof stays local");
            token.set(fakeJwt("other-pipeline", "other@example.org"));
            check(!restart.mayResumeClaw(ids[0], fx.id(0)), "recovery proof belongs to the current account");
            token.set(owner);
            // A pre-upgrade journal has no verification marker. Its completed workspace
            // remains playable, but a failed provider response on its own proves nothing.
            Path legacyStage = Files.createDirectories(root.resolve("legacy/stage"));
            JSONArray journal = new JSONArray(Files.readString(root.resolve("service-receipts.json")));
            for (int i = 0; i < journal.length(); i++) journal.getJSONObject(i).remove("clawDownloadOnly");
            Files.writeString(legacyStage.resolveSibling("service-receipts.json"), journal.toString());
            TakuServices legacy = new TakuServices(g.base(), auth, roots, legacyStage.toFile(), true, InetAddress::getAllByName, null);
            check(!legacy.mayResumeClaw(ids[0], fx.id(0)) && legacy.mayResumeClaw(ids[1], fx.id(1)),
                    "unverified failures cannot authorize a free resume, legacy successes remain valid");
            var cached = ClawPipeline.prepare(legacy, work, input, () -> false);
            try {
                JSONObject result = cached.submitOnce(() -> false);
                check("finish".equals(result.optString("stage")) && result.optInt("count") == n
                        && total == g.requests.size(), "reopen after restart without uploads or duplicate model files");
            } finally { cached.release(); }
            // A legacy save_failed UUID without the marker must block on its own.
            Files.move(ws.resolve("models/" + fx.id(0)), root.resolve("held-model"));
            expectFailure(() -> ClawPipeline.prepare(legacy, work, input, () -> false),
                    "REQUEST_CONFLICT", "do not trust an unverified failure when a GLB is missing");
            check(g.requests.size() == total, "unverified legacy receipt cannot cause new requests");
            // A second missing model has a verified receipt. Fetch it without waiting
            // for the unresolved item or submitting a new paid request for either.
            Files.move(ws.resolve("models/" + fx.id(1)), root.resolve("held-success"));
            var partial = ClawPipeline.prepare(legacy, work, input, () -> false);
            try {
                JSONObject result = partial.submitOnce(() -> false);
                JSONArray issues = result.getJSONArray("issues");
                check("blocked".equals(result.optString("stage")) && result.getInt("models") == n - 1
                        && issues.length() == 1 && issues.getJSONObject(0).getInt("index") == 1
                        && "CHECK_PAID_RECEIPT".equals(issues.getJSONObject(0).getString("error")),
                        "only the unresolved legacy receipt stays blocked");
                check(g.requests.size() == total + 2 && g.countPath(PipelineFixture.DOWNLOAD) == n + 1
                        && g.countPath("/model/1") == 2 && g.countPath("/model/0") == 1,
                        "only a manifest and the verified model are retrieved");
            } finally { partial.release(); }
            // Once the updated journal is available, only the unresolved UUID is left.
            var resume = ClawPipeline.prepare(restart, work, input, () -> false);
            try {
                JSONObject result = resume.submitOnce(() -> false);
                check("finish".equals(result.optString("stage")) && result.optInt("count") == n
                        && g.countPath(PipelineFixture.EDIT) == n && g.countPath(PipelineFixture.MODEL) == n
                        && g.countPath(PipelineFixture.DOWNLOAD) == n + 2 && g.countPath("/model/0") == 2,
                        "recover one lost model by UUID without duplicate charges or downloads");
            } finally { resume.release(); }
            try (var files = Files.list(stage)) {
                check(files.findAny().isEmpty(), "pipeline staging files are released");
            }
        } finally {
            svc.releaseAllStages();
            g.close();
        }
    }

    private static JSONObject poll(JSONObject job, int seconds) throws Exception {
        return new JSONObject().put("workspace",job.getString("workspace")).put("jobId",job.getString("jobId"))
                .put("wait_seconds",seconds);
    }

    // Pause a valid response before releasing its manifest or halfway through the GLB.
    private static final class DownloadGate {
        final boolean duringBody;
        final CountDownLatch held = new CountDownLatch(1), resume = new CountDownLatch(1);
        DownloadGate(boolean duringBody) { this.duringBody = duringBody; }
        void hold() throws InterruptedException {
            held.countDown();
            if (!resume.await(8,TimeUnit.SECONDS)) throw new AssertionError("manifest/artifact gate expired");
        }
    }

    // Bound to one missing model. Time only advances for this job, not the real HTTP client.
    private static final class DownloadTime extends ClawPipeline.DownloadClock {
        final CountDownLatch sleeping = new CountDownLatch(1), resume = new CountDownLatch(1);
        volatile int elapsed;
        int slept;
        @Override long now() { return TimeUnit.SECONDS.toNanos(elapsed); }
        @Override void sleepSecond() throws InterruptedException {
            sleeping.countDown();
            if (!resume.await(8,TimeUnit.SECONDS)) throw new AssertionError("retry clock not released");
            slept++;
            elapsed++;
        }
    }

    private static void verifyDownloadRetries(Path root, Path work, Path ws, Path stage,
            FakeGateway g, PipelineFixture fx, String user) throws Exception {
        String id = fx.id(1);
        Path dest = ws.resolve("models/" + id);
        JSONObject input = new JSONObject().put("workspace",ws.toString());
        int edits = g.countPath(PipelineFixture.EDIT), models = g.countPath(PipelineFixture.MODEL);
        String expectedJob = null;
        int before = g.requests.size();
        String other = fakeJwt("other-acct","other@example.org");
        for (String mode : List.of("MALFORMED","CANCEL","SWITCH","CANCEL_MANIFEST","SWITCH_MANIFEST",
                "CANCEL_BODY","SWITCH_BODY","LIMIT","PREVIEW_LIMIT","CDN_TIMEOUT","TIMEOUT","OFFLINE","MODEL_NOT_READY","LONG")) {
            AtomicBoolean stop = new AtomicBoolean(), switched = new AtomicBoolean();
            // First caller rejects the transfer, then the coordinator sees the change before reconciliation.
            CountDownLatch switchObserved = new CountDownLatch(2);
            TakuProxyRelay.TokenSupplier auth = force -> {
                if (switched.get()) {
                    switchObserved.countDown();
                    return TakuProxyRelay.TokenResult.ok(other);
                }
                return TakuProxyRelay.TokenResult.ok(user);
            };
            // Reload the real journal between attempts, including the alias to the original remake.
            var api = new TakuServices(g.base(),auth,List.of(work.toFile()),stage.toFile(),
                    true,InetAddress::getAllByName,null);
            DownloadTime time = fx.downloadTime = new DownloadTime();
            int initial = g.countPath(PipelineFixture.DOWNLOAD);
            boolean limit = mode.endsWith("LIMIT"), malformed = mode.equals("MALFORMED");
            boolean longPoll = mode.equals("LONG");
            boolean body = mode.endsWith("_BODY");
            boolean inFlight = body || mode.endsWith("_MANIFEST");
            int firstGet = g.countPath("/model/1");
            fx.gate = inFlight ? new DownloadGate(body) : null;
            if (!inFlight) for (int i=0;i<(longPoll ? 40 : limit ? 4 : 1);i++) fx.downloadFaults.add(mode);
            ClawPipeline batch = ClawPipeline.prepareAsync(api,work,input,stop::get,time);
            check(batch.canResumeWithoutCard("full") && !batch.canResumeWithoutCard("ask")
                    && !batch.canResumeWithoutCard("readOnly"),"free continuation honors the live permission policy");
            JSONObject handle = batch.submitOnce(stop::get);
            batch.release();
            if (expectedJob==null) expectedJob = handle.getString("jobId");
            check(expectedJob.equals(handle.getString("jobId")), "workspace jobId stable across restarts");
            if (inFlight) {
                try {
                    check(fx.gate.held.await(5,TimeUnit.SECONDS),"download reached real HTTP gate: "+mode);
                    if (mode.startsWith("SWITCH")) switched.set(true);
                    else stop.set(true);
                } finally { fx.gate.resume.countDown(); }
            } else if (!malformed) {
                try {
                    check(time.sleeping.await(5,TimeUnit.SECONDS),"worker reached retry wait: "+mode);
                    JSONObject running = ClawPipeline.status(api,work,poll(handle,0),()->false);
                    JSONObject retry = running.getJSONArray("retrying").getJSONObject(0);
                    String reason = mode.endsWith("TIMEOUT") ? "TIMEOUT" : "OFFLINE".equals(mode) ? mode : "MODEL_NOT_READY";
                    check("running".equals(running.getString("stage")) && running.getInt("models")==7
                            && retry.getInt("index")==2 && reason.equals(retry.getString("reason"))
                            && retry.getInt("extension")== (longPoll ? 0 : 1) && retry.getInt("after_seconds")==15,
                            "original running job reports a verified free backoff, not blocked: "+running);
                    expectFailure(()->ClawPipeline.prepareAsync(api,work,input,()->false),"BUSY",
                            "duplicate caller blocked while original job backs off");
                    if ("CANCEL".equals(mode)) stop.set(true);
                    if ("SWITCH".equals(mode)) switched.set(true);
                } finally { time.resume.countDown(); }
            }
            if (mode.startsWith("SWITCH")) {
                check(switchObserved.await(5,TimeUnit.SECONDS),"worker checked account after backoff");
                expectFailure(()->ClawPipeline.status(api,work,poll(handle,0),()->false),"STALE_CONFIRMATION",
                        "other account cannot access job");
                switched.set(false);
            }
            JSONObject outcome = ClawPipeline.status(api,work,poll(handle,10),()->false);
            int attempts = g.countPath(PipelineFixture.DOWNLOAD) - initial;
            String state = outcome.getString("stage");
            if (inFlight) {
                int gets = g.countPath("/model/1")-firstGet;
                check("paused".equals(state) && attempts==1 && gets==(body ? 1 : 0) && !Files.exists(dest),
                        "suspended transfer must not fetch another file or publish a model: "+outcome);
                try (var staged = Files.list(stage)) {
                    check(staged.findAny().isEmpty(),"private staging cleaned after interruption");
                }
                System.out.println("GUARD "+mode+" targetGETs="+gets+" no GLB, no staging files");
                fx.gate = null;
            } else if (malformed) {
                check(attempts==1 && "blocked".equals(state) && time.slept==0 && outcome.toString().contains("UPSTREAM_ERROR"),
                        "invalid download manifest cannot trigger retry: "+outcome);
            } else if (limit) {
                check(!Files.exists(dest) && g.countPath("/preview")==0, "no preview GETs or writes while polling");
                check(attempts==4 && "paused".equals(state) && time.slept==105
                        && "DOWNLOAD_RETRY_LIMIT".equals(outcome.getString("reason"))
                        && outcome.getJSONArray("issues").getJSONObject(0).getBoolean("accepted"),
                        "bounded 15/30/60 second extensions: "+outcome);
                check("paused".equals(ClawPipeline.status(api,work,poll(handle,0),()->false).getString("stage"))
                        && g.countPath(PipelineFixture.DOWNLOAD) == initial+4,"status never restarts exhausted downloads");
            } else if ("CANCEL".equals(mode) || "SWITCH".equals(mode)) {
                check(attempts==1 && "paused".equals(state) && !Files.exists(dest),
                        "cancel or account switch stops before next HTTP call: "+outcome);
            } else {
                check(attempts==(longPoll ? 41 : 2) && "finish".equals(state) && outcome.getInt("models")==8
                        && time.slept==(longPoll ? 615 : 15)
                        && Arrays.equals(Files.readAllBytes(ClawJobs.model(dest)),fx.models[1]),
                        "one start recovers exactly the missing model: "+outcome);
                Files.move(dest,root.resolve("recovered-"+mode));
            }
            check(g.countPath(PipelineFixture.EDIT)==edits && g.countPath(PipelineFixture.MODEL)==models
                    && fx.downloadFaults.isEmpty(),"download retries never reach paid stages");
            System.out.println("DOWNLOAD simulated "+mode+" original job, index=2, attempts="+attempts
                    +", backoffSeconds="+time.slept+", result="+state+", newEdits=0 newSubmissions=0");
        }
        for (RecordedRequest req : g.requests.subList(before,g.requests.size()))
            if (req.path.equals(PipelineFixture.DOWNLOAD))
                check(id.equals(new JSONObject(new String(req.body,StandardCharsets.UTF_8)).getString("task_uuid")),
                        "every retrieval pinned to the original task");
        // The local subject can stay unchanged while the authentication service switches the
        // actual bearer token. Neither this mismatch nor a guessed UUID may reach the gateway.
        TakuProxyRelay.TokenSupplier mismatch = new TakuProxyRelay.TokenSupplier() {
            public TakuProxyRelay.TokenResult getLocalAccountSubject(int ms) { return TakuProxyRelay.TokenResult.ok("async"); }
            public TakuProxyRelay.TokenResult getAccessToken(boolean refresh) { return TakuProxyRelay.TokenResult.ok(other); }
        };
        var api = new TakuServices(g.base(),mismatch,List.of(work.toFile()),stage.toFile(),true,InetAddress::getAllByName,null);
        String receipt = ClawJobs.generation(ws,clawHash("async"),ClawJobs.checkedText(ws.resolve("input.tsv")))
                .modelReceipt(work,clawHash(fx.figures[1]),id);
        int prior = g.requests.size();
        expectFailure(()->api.downloadClaw(clawHash("async"),receipt,fx.id(0),dest,5000,()->false),
                "REQUEST_CONFLICT","mismatched UUID refused");
        expectFailure(()->api.downloadClaw(clawHash("async"),receipt,id,dest,5000,()->false),
                "STALE_CONFIRMATION","actual token subject rechecked before download");
        check(g.requests.size()==prior,"identity and task mismatch did not contact gateway");
        System.out.println("DOWNLOAD verified UUID, changed bearer and mismatched UUID sent zero requests");
    }

    private static void verifyClawManifests(Path root, Path work, Path ws, Path stage,
            TakuServices api, FakeGateway g, PipelineFixture fx) throws Exception {
        int before = g.requests.size();
        Path dest = Files.createDirectory(ws.resolve("models/" + fx.id(1)));
        Path old = Files.writeString(dest.resolve("preview.webp"),"previous preview");
        JSONObject input = new JSONObject().put("workspace",ws.toString());
        JSONObject preview = new JSONObject().put("name","preview.webp").put("url",g.base()+"/preview");
        JSONObject glb = new JSONObject().put("name","base_basic_pbr.glb").put("url",g.base()+"/model/1");
        for (String mode : List.of("failure","mismatch","bad-url","invalid","ambiguous","denied",
                "label","long","opaque","identical")) {
            JSONArray list = new JSONArray().put(preview);
            fx.manifest = new JSONObject().put("list",list);
            String expected = switch (mode) {
                case "failure" -> {
                    fx.manifest.put("status","Failed");
                    yield "MODEL_FAILED";
                }
                case "mismatch" -> {
                    fx.manifest.put("task_uuid",fx.id(0));
                    list.put(glb);
                    yield "REQUEST_CONFLICT";
                }
                case "bad-url" -> {
                    list.put(new JSONObject().put("name","preview.png").put("url","file:///outside"));
                    yield "DOWNLOAD_BLOCKED";
                }
                case "invalid" -> {
                    list.put(new JSONObject().put("name","model.glb").put("url",g.base()+"/figure/1"));
                    yield "INVALID_GLB";
                }
                case "ambiguous" -> {
                    list.put(glb).put(new JSONObject().put("name","second.GLB").put("url",g.base()+"/model/2"));
                    yield "AMBIGUOUS_MODEL";
                }
                case "denied" -> {
                    list.put(new JSONObject().put("name","model.glb").put("url",g.base()+"/forbidden"));
                    yield "DOWNLOAD_FAILED";
                }
                case "label" -> {
                    list.put(new JSONObject().put("name","mesh").put("url",g.base()+"/assets/a%2EGLB?view=1"));
                    yield null;
                }
                case "long" -> {
                    list.put(new JSONObject().put("name","x".repeat(130)+".GLB").put("url",g.base()+"/model/1"));
                    yield null;
                }
                case "opaque" -> {
                    list.put(new JSONObject().put("url",g.base()+"/assets/blob"));
                    yield null;
                }
                default -> {
                    list.put(glb).put(new JSONObject().put("name","copy.glb").put("url",g.base()+"/assets/copy"));
                    yield null;
                }
            };
            int initial = g.countPath(PipelineFixture.DOWNLOAD);
            DownloadTime time = new DownloadTime();
            time.resume.countDown();
            var batch = ClawPipeline.prepareAsync(api,work,input,()->false,time);
            check(batch.canResumeWithoutCard("full"),"only the original verified download remains");
            JSONObject handle = batch.submitOnce(()->false);
            batch.release();
            JSONObject result = ClawPipeline.status(api,work,poll(handle,10),()->false);
            check(time.slept==0 && g.countPath(PipelineFixture.DOWNLOAD)==initial+1
                    && g.countPath("/preview")==0 && "previous preview".equals(Files.readString(old)),
                    "no unnecessary retries, sidecar GET or overwrite: "+mode);
            try (var files=Files.list(dest); var privateFiles=Files.list(stage)) {
                check(files.count()==(expected==null ? 2 : 1) && privateFiles.findAny().isEmpty(),
                        "no duplicate or invalid published artifacts, staging empty: "+mode);
            }
            if (expected!=null) {
                JSONObject issue = result.getJSONArray("issues").getJSONObject(0);
                check("blocked".equals(result.getString("stage")) && issue.getInt("index")==2
                        && issue.getBoolean("accepted") && expected.equals(issue.getString("error"))
                        && (!"denied".equals(mode) || issue.getInt("httpStatus")==400)
                        && !result.toString().contains(fx.id(1)) && !result.toString().contains(g.base()),
                        "terminal failure reports index and safe error code: "+mode);
            } else {
                check("finish".equals(result.getString("stage"))
                        && Arrays.equals(fx.models[1],Files.readAllBytes(ClawJobs.model(dest))),
                        "valid GLB normalized and bound: "+mode);
                Files.move(ClawJobs.model(dest),root.resolve("retrieved-"+mode));
            }
        }
        fx.manifest = null;
        for (RecordedRequest req : g.requests.subList(before,g.requests.size())) {
            if ("POST".equals(req.method)) check(PipelineFixture.DOWNLOAD.equals(req.path)
                    && fx.id(1).equals(new JSONObject(new String(req.body,StandardCharsets.UTF_8)).getString("task_uuid")),
                    "manifest cases never leave the original free task");
        }
        System.out.println("CLAW manifest validation: 6 terminal failures, 4 model variants, 0 new paid requests");
    }

    private static void verifyPreviewRestart(Path work, Path source, Path stage, TakuServices api,
            FakeGateway g, PipelineFixture fx, String owner, String user) throws Exception {
        Path ws = ClawJobs.fork(work,source,owner,"all");
        JSONObject input = new JSONObject().put("workspace",ws.toString());
        fx.generation++;
        fx.previewFirst = true;
        // Recreate a historic eight-acceptance workspace without letting the new
        // scheduler open eight unfinished provider slots. First save all models.
        for (int i=0;i<8;i++) fx.previews.add(fx.id(i));
        var initial = ClawPipeline.prepareAsync(api,work,input,()->false);
        JSONObject completed = initial.submitOnce(()->false);
        initial.release();
        check("finish".equals(ClawPipeline.status(api,work,poll(completed,20),()->false).getString("stage")),
                "eight accepted tasks seeded with a real completion");
        Path missing=Files.createTempDirectory(stage.getParent(),"old-glbs");
        for (int i=0;i<8;i++) Files.move(ws.resolve("models/"+fx.id(i)),missing.resolve("held-"+i));
        fx.manifest = new JSONObject().put("list",new JSONArray().put(
                new JSONObject().put("name","preview.webp").put("url",g.base()+"/preview")));
        var original = ClawPipeline.prepareAsync(api,work,input,()->false,new ClawPipeline.DownloadClock() {
            final ThreadLocal<Long> now = ThreadLocal.withInitial(()->0L);
            @Override long now() { return now.get(); }
            @Override void sleepSecond() { now.set(now()+TimeUnit.MINUTES.toNanos(1)); }
        });
        check(original.canResumeWithoutCard("full"),"all eight verified receipts can resume for free");
        JSONObject handle = original.submitOnce(()->false);
        original.release();
        JSONObject stopped = ClawPipeline.status(api,work,poll(handle,20),()->false);
        check("DOWNLOAD_RETRY_LIMIT".equals(stopped.optString("reason")) && stopped.getInt("submitted")==8
                && stopped.getInt("models")==0 && g.countPath("/preview")==0,"preview-only batch stops at limit");
        // Recreate the v125 workspace without editing the broker journal, bindings or model cache.
        for (int i=0;i<8;i++) {
            Path dir = Files.createDirectory(ws.resolve("models/"+fx.id(i)));
            Files.writeString(dir.resolve("preview.webp"),"existing-"+i);
            fx.previews.add(fx.id(i));
        }
        int before = g.requests.size();
        fx.manifest = null;
        var reopened = new TakuServices(g.base(),force->TakuProxyRelay.TokenResult.ok(user),
                List.of(work.toFile()),stage.toFile(),true,InetAddress::getAllByName,null);
        var resume = ClawPipeline.prepareAsync(reopened,work,input,()->false);
        check(resume.canResumeWithoutCard("full") && !resume.canResumeWithoutCard("ask")
                && !resume.canResumeWithoutCard("readOnly"),"verified free-only recovery respects permissions");
        JSONObject again = resume.submitOnce(()->false);
        resume.release();
        JSONObject result = ClawPipeline.status(reopened,work,poll(again,20),()->false);
        check(handle.getString("jobId").equals(again.getString("jobId")) && "finish".equals(result.getString("stage"))
                && result.getInt("models")==8,"same generation restored from the original receipts");
        Set<String> retrieved = new java.util.HashSet<>();
        for (RecordedRequest req : g.requests.subList(before,g.requests.size())) {
            if ("POST".equals(req.method))
                check(PipelineFixture.DOWNLOAD.equals(req.path)
                        && retrieved.add(new JSONObject(new String(req.body,StandardCharsets.UTF_8)).getString("task_uuid")),
                        "only one free manifest per original task after restart");
            else check(req.path.startsWith("/model/"),"no repeated sidecar GET");
        }
        for (int i=0;i<8;i++) {
            Path dir = ws.resolve("models/"+fx.id(i));
            try (var files = Files.list(dir)) {
                check(retrieved.contains(fx.id(i)) && files.count()==2
                        && Files.readString(dir.resolve("preview.webp")).equals("existing-"+i)
                        && Arrays.equals(Files.readAllBytes(ClawJobs.model(dir)),fx.models[i]),"original pair restored");
            }
        }
        System.out.println("CLAW reopen all: 8 original models, 8 existing previews preserved, 0 new paid requests");
    }

    private static final class ModelWindow {
        final String mode;
        final AtomicInteger edits=new AtomicInteger(), sent=new AtomicInteger(), live=new AtomicInteger(), peak=new AtomicInteger();
        final CountDownLatch held=new CountDownLatch(3), release=new CountDownLatch(1), fourth=new CountDownLatch(1);
        final Set<String> ids=java.util.concurrent.ConcurrentHashMap.newKeySet();
        final AtomicInteger reached=new AtomicInteger();
        final CountDownLatch others=new CountDownLatch(1), fifth=new CountDownLatch(1), sixth=new CountDownLatch(1);
        final Set<String> denied=java.util.concurrent.ConcurrentHashMap.newKeySet();
        ModelWindow(String mode) { this.mode=mode; }

        void awaitRelease() throws Exception {
            if (!release.await(12,TimeUnit.SECONDS)) throw new AssertionError("test gate timed out");
        }
        boolean reject(HttpExchange ex) throws Exception {
            String id=ex.getRequestHeaders().getFirst("X-Request-Id");
            if (!ids.add(id)) throw new AssertionError("duplicate request");
            int n=sent.incrementAndGet();
            int outstanding=live.incrementAndGet();
            peak.accumulateAndGet(outstanding,Math::max);
            if (n==4) fourth.countDown();
            if (n==5) fifth.countDown();
            if (n==6) sixth.countDown();
            if (outstanding<=3 && (n<4 || (n>4 && !mode.equals("repeated")) || mode.equals("normal"))) return false;
            if (mode.equals("charged")) ex.getResponseHeaders().set("X-Taku-Credits-Charged","108");
            live.decrementAndGet();
            denied.add(id);
            int status=switch (mode) {
                case "credits" -> 402;
                case "throttle" -> 429;
                case "unknown" -> 503;
                case "invalid" -> 422;
                default -> 400;
            };
            String reason=switch (mode) {
                case "image","repeated","contradictory","charged" -> "unsupported_image_format";
                case "incomplete" -> "Data is incomplete";
                case "payment" -> "API_INSUFFICIENT_FUNDS";
                case "header" -> "invalid_execution_header";
                case "key" -> "invalid_request_id";
                case "subscription" -> "API_NO_ACTIVE_SUBSCRIPTION";
                case "parallel" -> "API_PARALLELISM_LIMIT_REACHED";
                case "outage" -> "image_service_unavailable";
                case "capacity" -> "concurrency_limit_exceeded";
                case "conflict" -> "request_already_started";
                case "billing" -> "insufficient_credits";
                default -> "bad_request";
            };
            if (mode.equals("empty")) FakeGateway.sendText(ex,400,"");
            else {
                JSONObject reply=new JSONObject().put("error",reason);
                if (mode.equals("contradictory")) reply.put("code","API_INSUFFICIENT_FUNDS");
                if (mode.equals("opaque")) reply.put("message","provider-private-detail");
                FakeGateway.sendJson(ex,status,reply);
            }
            return true;
        }
    }

    // Add an inert PNG ancillary chunk. Match the observed byte counts with synthetic pixels.
    private static byte[] sizedFigure(byte[] png,int size) {
        var b=java.nio.ByteBuffer.allocate(size);
        int padding=size-png.length-12;
        b.put(png,0,png.length-12).putInt(padding);
        int start=b.position();
        b.putInt(0x72764e74).position(start+4+padding);
        var crc=new java.util.zip.CRC32();
        crc.update(b.array(),start,padding+4);
        b.putInt((int)crc.getValue()).put(png,png.length-12,12);
        return b.array();
    }

    private static void verifyModelWindow(Path root,String mode,boolean stock) throws Exception {
        Path work=Files.createDirectories(root.resolve("work")).toRealPath();
        Path stage=Files.createDirectories(root.resolve("stage"));
        String token=fakeJwt("window",""), owner=clawHash("window");
        FakeGateway g=new FakeGateway(token);
        ModelWindow gate=new ModelWindow(mode);
        try {
            TakuProxyRelay.TokenSupplier auth=force->TakuProxyRelay.TokenResult.ok(token);
            var svc=new TakuServices(g.base(),auth,List.of(work.toFile()),stage.toFile(),true,InetAddress::getAllByName,null);
            Path seed=work.resolve("claw.seedtest");
            PipelineFixture fx=g.pipeline=new PipelineFixture(seed,owner);
            fx.window=gate;
            fx.previewFirst=true;
            int[] sizes={1161405,1136630,1101820,1142523,1113060,1144428,973228,1197325};
            for (int i=0;i<8;i++) {
                if (mode.equals("normal") || mode.equals("image")) {
                    fx.figures[i]=sizedFigure(fx.figures[i],sizes[i]);
                    check(javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(fx.figures[i])).getWidth()==1024,
                            "synthetic 1K PNG with valid ancillary chunk");
                }
                fx.previews.add(fx.id(i));
            }
            Path ws=ClawJobs.fork(work,seed,owner,"all");
            JSONObject input=new JSONObject().put("workspace",ws.toString());
            AtomicBoolean stop=new AtomicBoolean();
            var job=ClawPipeline.prepareAsync(svc,work,input,stop::get);
            check(g.requests.isEmpty() && !job.canResumeWithoutCard("full"),"no traffic before explicit review");
            JSONObject handle=job.submitOnce(stop::get);
            job.release();
            try {
                check(gate.held.await(8,TimeUnit.SECONDS),"first three model downloads overlap");
                if (stock) {
                    check(gate.fourth.await(5,TimeUnit.SECONDS),"old pool releases before GLB");
                    long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                    while (!svc.listReceipts("").toString().contains("BAD_REQUEST") && System.nanoTime()<until) Thread.sleep(5);
                    check(svc.listReceipts("").toString().contains("BAD_REQUEST"),"old fourth denied");
                    Thread.sleep(100);
                } else {
                    check(!gate.fourth.await(150,TimeUnit.MILLISECONDS) && gate.sent.get()==3,
                            "fourth POST waits for a verified GLB");
                    if (mode.equals("cancel")) stop.set(true);
                }
                JSONObject status=ClawPipeline.status(svc,work,poll(handle,0),()->false);
                check("running".equals(status.getString("stage")) && status.getInt("models")==0
                        && status.getInt("submitted")==3,"nonblocking status while the three slots are occupied");
            } finally { gate.release.countDown(); }
            if (!stock && !List.of("normal","image","cancel").contains(mode)) {
                // Only one GLB returns. Keep the other two jobs occupied, so a fifth
                // POST after a system rejection cannot have been in flight already.
                check(gate.fourth.await(5,TimeUnit.SECONDS),"fourth request after first GLB");
                if (mode.equals("repeated")) check(gate.fifth.await(5,TimeUnit.SECONDS),"one isolated image failure");
                int failures=mode.equals("repeated")?2:1;
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                int failed=0;
                while (System.nanoTime()<deadline) {
                    JSONArray list=svc.listReceipts("").getJSONArray("receipts");
                    failed=0;
                    for (int i=0;i<list.length();i++)
                        if (list.getJSONObject(i).optInt("httpStatus")>=400) failed++;
                    if (failed==failures) break;
                    Thread.sleep(5);
                }
                check(failed==failures && !(failures==1?gate.fifth:gate.sixth).await(200,TimeUnit.MILLISECONDS),
                        "no subsequent paid member after rejection");
            }
            gate.others.countDown();
            JSONObject result=ClawPipeline.status(svc,work,poll(handle,15),()->false);
            check(!"running".equals(result.optString("stage")),"all work joined");
            int sent=gate.sent.get(), denied=gate.denied.size();
            System.out.println("WINDOW "+mode+" peak="+gate.peak.get()+" edits="+g.countPath(PipelineFixture.EDIT)
                    +" sent="+sent+" denied="+denied+" saved="+result.getInt("models")+" stage="+result.getString("stage"));
            check(gate.ids.size()==sent && !fx.stalls.get() && g.countPath(PipelineFixture.MODEL)==sent,
                    "one POST per ID, no stalled worker");
            if (stock) {
                check(sent==4 && denied==1 && result.getInt("models")==3 && g.countPath(PipelineFixture.EDIT)==8
                        && result.getJSONArray("issues").length()==5 && result.toString().contains("NOT_STARTED"),
                        "v127 originally loses four untouched jobs");
            } else if (mode.equals("cancel")) {
                check(sent==3 && "paused".equals(result.getString("stage")),"cancel does not admit a fourth model");
                return;
            } else if (mode.equals("normal")) {
                check(sent==8 && denied==0 && gate.peak.get()==3 && result.getInt("models")==8
                        && "finish".equals(result.getString("stage")),"all 8 under the provider window");
            } else {
                check(gate.peak.get()==3 && !result.toString().contains("provider-private-detail")
                        && "blocked".equals(result.getString("stage")) && result.getInt("models")==sent-denied
                        && !Files.exists(ws.resolve("tasks.tsv")),"no leak or false finish");
                if (mode.equals("image")) {
                    check(sent==8 && denied==1 && result.getJSONArray("issues").length()==1,"one 400 isolates one item");
                    JSONObject issue=result.getJSONArray("issues").getJSONObject(0);
                    check("BAD_REQUEST".equals(issue.getString("error")) && issue.getInt("httpStatus")==400
                            && !issue.getBoolean("accepted") && "rodin".equals(issue.getString("phase"))
                            && "IMAGE".equals(issue.getString("reason")),
                            "only safe typed diagnostics");
                    int i=issue.getInt("index")-1;
                    String key=ClawJobs.generation(ws,owner,ClawJobs.checkedText(ws.resolve("input.tsv")))
                            .requestId(true,clawHash(fx.figures[i]));
                    JSONObject receipt=svc.listReceipts(key).getJSONArray("receipts").getJSONObject(0);
                    check(gate.denied.contains(key) && receipt.getString("rodinReason").equals(issue.getString("reason"))
                            && !receipt.has("taskUuid") && !receipt.toString().contains("provider-private-detail"),
                            "failure index is the original figure, no raw error persisted");
                } else {
                    check(sent==(mode.equals("repeated")?5:4) && sent-denied==3,"systemic or repeated failures stop new paid work");
                    if (mode.equals("incomplete")) check(result.toString().contains("INCOMPLETE"),
                            "data incomplete alone never identifies a bad image");
                }
            }
            for (RecordedRequest req:g.requests) if (PipelineFixture.MODEL.equals(req.path)) {
                String body=new String(req.body,StandardCharsets.ISO_8859_1);
                check(req.contentType.startsWith("multipart/form-data; boundary=")
                        && body.contains("name=\"tier\"\r\n\r\nGen-2.5-High\r\n")
                        && body.contains("name=\"geometry_file_format\"\r\n\r\nglb\r\n")
                        && body.contains("name=\"material\"\r\n\r\nPBR\r\n")
                        && body.contains("name=\"mesh_mode\"\r\n\r\nRaw\r\n")
                        && body.contains("name=\"images\"; filename=\"figure.png\"\r\nContent-Type: image/png\r\n\r\n")
                        && body.endsWith("--"+req.contentType.split("boundary=")[1]+"--\r\n"),"fixed multipart recipe and image MIME");
            }
            var reload=new TakuServices(g.base(),auth,List.of(work.toFile()),stage.toFile(),true,InetAddress::getAllByName,null);
            int count=g.requests.size();
            if (denied>0) expectFailure(()->ClawPipeline.prepareAsync(reload,work,input,()->false),"REQUEST_CONFLICT",
                    "no resubmission from blocked selection after restart");
            else check(ClawPipeline.prepareAsync(reload,work,input,()->false).complete(),"all models usable after restart");
            check(g.requests.size()==count,"no replay or extra quote");
            for (int i=0;i<8;i++) {
                String id=ClawJobs.generation(ws,owner,ClawJobs.checkedText(ws.resolve("input.tsv")))
                        .requestId(true,clawHash(fx.figures[i]));
                if (gate.denied.contains(id) || !gate.ids.contains(id)) continue;
                check(reload.mayResumeClaw(id,fx.id(i))
                        && Arrays.equals(fx.models[i],Files.readAllBytes(ClawJobs.model(ws.resolve("models/"+fx.id(i)))))
                        && Files.readString(ws.resolve("vinyl-"+(i+1)+".tsv")).trim().equals(clawHash(fx.figures[i])+"\t"+fx.id(i)),
                        "every accepted model keeps its original receipt, index and bytes");
            }
        } finally { gate.release.countDown(); gate.others.countDown(); g.close(); }
    }

    private static void verifyPngIntegrity(Path root) throws Exception {
        byte[] valid=sizedFigure(PipelineFixture.png(1024,2),1101820);
        check(TakuServices.completeClawPng(valid),"representative PNG with ancillary data");
        var b=java.nio.ByteBuffer.wrap(valid);
        int pos=8;
        while (b.getInt(pos+4)!=0x49444154) pos+=b.getInt(pos)+12;
        byte[] damaged=valid.clone();
        damaged[pos+8]^=1;
        check(!TakuServices.completeClawPng(damaged),"bad IDAT CRC despite valid header and IEND");
        var crc=new java.util.zip.CRC32();
        int size=b.getInt(pos);
        crc.update(damaged,pos+4,size+4);
        java.nio.ByteBuffer.wrap(damaged).putInt(pos+8+size,(int)crc.getValue());
        check(!TakuServices.completeClawPng(damaged),"broken zlib stream with valid chunk CRC");
        check(!TakuServices.completeClawPng(Arrays.copyOf(valid,valid.length-1)),"truncated IEND");
        byte[] malicious=valid.clone();
        java.nio.ByteBuffer.wrap(malicious).putInt(pos,Integer.MAX_VALUE);
        check(!TakuServices.completeClawPng(malicious),"invalid chunk size cannot allocate");
        Path work=Files.createDirectories(root.resolve("work")).toRealPath();
        Path stage=Files.createDirectories(root.resolve("stage"));
        String token=fakeJwt("integrity",""),owner=clawHash("integrity");
        FakeGateway g=new FakeGateway(token);
        try {
            var svc=new TakuServices(g.base(),force->TakuProxyRelay.TokenResult.ok(token),
                    List.of(work.toFile()),stage.toFile(),true,InetAddress::getAllByName,null);
            Path seed=work.resolve("claw.seedtest");
            PipelineFixture fx=g.pipeline=new PipelineFixture(seed,owner);
            fx.figures[2]=damaged;
            Path ws=ClawJobs.fork(work,seed,owner,"all");
            var job=ClawPipeline.prepareAsync(svc,work,new JSONObject().put("workspace",ws.toString()),()->false);
            JSONObject handle=job.submitOnce(()->false);
            job.release();
            var done=ClawPipeline.status(svc,work,poll(handle,15),()->false);
            JSONObject issue=done.getJSONArray("issues").getJSONObject(0);
            check("blocked".equals(done.getString("stage")) && done.getInt("models")==7
                    && issue.getInt("index")==3 && "INVALID_FIGURE_DATA".equals(issue.getString("error"))
                    && !issue.has("httpStatus") && "before_rodin".equals(issue.getString("phase")),
                    "local corrupt input identified before any modeling payment");
            String key=ClawJobs.generation(ws,owner,ClawJobs.checkedText(ws.resolve("input.tsv")))
                    .requestId(true,clawHash(damaged));
            check(g.countPath(PipelineFixture.MODEL)==7 && g.countPath(PipelineFixture.EDIT)==8
                    && svc.listReceipts(key).getJSONArray("receipts").length()==0,"invalid item has no paid modeling receipt");
            for (RecordedRequest req:g.requests) if (PipelineFixture.MODEL.equals(req.path))
                check(!key.equals(req.requestId) && !containsSubarray(req.body,damaged),"never transmitted invalid bytes");
            System.out.println("PNG synthetic invalid stream, CRC correct: index 3 isolated before POST, 7/8 bound");
        } finally { g.close(); }
    }

    private static void verifyPendingWindow(Path root) throws Exception {
        Path work=Files.createDirectories(root.resolve("work")).toRealPath();
        Path stage=Files.createDirectories(root.resolve("stage"));
        String token=fakeJwt("waiting",""),owner=clawHash("waiting");
        FakeGateway g=new FakeGateway(token);
        try {
            TakuProxyRelay.TokenSupplier auth=force->TakuProxyRelay.TokenResult.ok(token);
            var svc=new TakuServices(g.base(),auth,List.of(work.toFile()),stage.toFile(),true,InetAddress::getAllByName,null);
            Path seed=work.resolve("claw.seedtest");
            PipelineFixture fx=g.pipeline=new PipelineFixture(seed,owner);
            Path ws=ClawJobs.fork(work,seed,owner,"all");
            JSONObject input=new JSONObject().put("workspace",ws.toString());
            fx.manifest=new JSONObject().put("list",new JSONArray());
            CountDownLatch sleeping=new CountDownLatch(3),release=new CountDownLatch(1);
            var job=ClawPipeline.prepareAsync(svc,work,input,()->false,new ClawPipeline.DownloadClock(){
                final ThreadLocal<Long> now=ThreadLocal.withInitial(()->0L);
                @Override long now() { return now.get(); }
                @Override void sleepSecond() throws InterruptedException {
                    sleeping.countDown();
                    if (!release.await(10,TimeUnit.SECONDS)) throw new AssertionError("backoff never released");
                    now.set(now()+TimeUnit.MINUTES.toNanos(1));
                }
            });
            JSONObject handle=job.submitOnce(()->false);
            job.release();
            try {
                check(sleeping.await(8,TimeUnit.SECONDS),"first three wait for GLBs");
                long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                JSONObject live;
                do {
                    live=ClawPipeline.status(svc,work,poll(handle,0),()->false);
                    if (live.getInt("figures")==8) break;
                    Thread.sleep(10);
                } while (System.nanoTime()<end);
                check(live.getInt("figures")==8 && live.getJSONArray("retrying").length()==3
                        && g.countPath(PipelineFixture.MODEL)==3,"edits proceed independently, sleep retains capacity");
                expectFailure(()->ClawPipeline.status(svc,work,poll(handle,46),()->false),"INVALID_ARGUMENT","45 second maximum");
                expectFailure(()->ClawPipeline.prepareAsync(svc,work,input,()->false),"BUSY","cannot oversubscribe waiting job");
            } finally { release.countDown(); }
            JSONObject stopped=ClawPipeline.status(svc,work,poll(handle,10),()->false);
            check(stopped.getString("stage").equals("blocked") && stopped.getInt("submitted")==3
                    && stopped.getInt("models")==0 && g.countPath(PipelineFixture.MODEL)==3,
                    "an exhausted window is not free capacity");
            var again=new TakuServices(g.base(),auth,List.of(work.toFile()),stage.toFile(),true,InetAddress::getAllByName,null);
            ModelWindow gate=fx.window=new ModelWindow("normal");
            gate.live.set(3);
            fx.manifest=null;
            var resume=ClawPipeline.prepareAsync(again,work,input,()->false);
            check(!resume.canResumeWithoutCard("full") && resume.card().getString("summary").contains("新增 3D 模型 5")
                    && resume.card().getString("summary").contains("新增公仔图 0"),"new approval only for five unissued items");
            JSONObject running=resume.submitOnce(()->false);
            resume.release();
            try {
                check(gate.held.await(8,TimeUnit.SECONDS) && gate.sent.get()==0,"old tasks occupy all three slots first");
            } finally { gate.release.countDown(); gate.others.countDown(); }
            JSONObject done=ClawPipeline.status(again,work,poll(running,15),()->false);
            Set<String> distinct=new java.util.HashSet<>();
            for (RecordedRequest r:g.requests) if (r.path.equals(PipelineFixture.MODEL)) distinct.add(r.requestId);
            check("finish".equals(done.getString("stage")) && done.getInt("models")==8
                    && g.countPath(PipelineFixture.MODEL)==8 && distinct.size()==8 && g.countPath(PipelineFixture.EDIT)==8
                    && gate.peak.get()==3 && gate.sent.get()==5,"after review original ID set completed exactly once");
            System.out.println("WINDOW exhausted 3/8 occupied, 5 never submitted; original 3 free first, 5 new after review, 8/8");
        } finally { g.close(); }
    }

    private static void verifyClawBudget(Path root) throws Exception {
        Path work = Files.createDirectories(root.resolve("work")).toRealPath();
        Path stage = Files.createDirectories(root.resolve("stage"));
        String user=fakeJwt("budget-test",""), owner=clawHash("budget-test");
        FakeGateway g = new FakeGateway(user);
        try {
            var svc = new TakuServices(g.base(),force->TakuProxyRelay.TokenResult.ok(user),
                    List.of(work.toFile()),stage.toFile(),true,InetAddress::getAllByName,null);
            Path ws = work.resolve("claw.budget12");
            PipelineFixture fx = g.pipeline = new PipelineFixture(ws,owner);
            JSONObject input = new JSONObject().put("workspace",ws.toString());
            fx.balance = new JSONObject().put("available_credits",863.99).put("credits_balance",9999)
                    .put("scheduled_credits",4000);
            var job = ClawPipeline.prepareAsync(svc,work,input,()->false);
            check(g.requests.isEmpty() && !job.canResumeWithoutCard("full"),"no network or money before card");
            try {
                expectFailure(()->job.submitOnce(()->false),"INSUFFICIENT_CREDITS","minimum excludes pending credits");
                expectFailure(()->job.submitOnce(()->false),"STALE_CONFIRMATION","a failed check consumes its card");
            } finally { job.release(); }
            check(g.requests.size()==1 && g.countPath("/payment/balance")==1
                    && svc.listReceipts("").getJSONArray("receipts").length()==0,"zero edits, submissions or receipts");
            try (var files=Files.list(stage)) { check(files.findAny().isEmpty(),"unused stages released"); }
            fx.balance = new JSONObject().put("available_credits",JSONObject.NULL).put("credits_balance",900);
            expectFailure(()->svc.requireClawCredits(owner,8,()->false),"BALANCE_UNAVAILABLE","malformed balance blocks");
            fx.balance = new JSONObject().put("credits_balance","432.00");
            svc.requireClawCredits(owner,4,()->false);
            expectFailure(()->svc.requireClawCredits(owner,5,()->false),"INSUFFICIENT_CREDITS","only new models counted");
            fx.balanceStatus = 503;
            expectFailure(()->svc.requireClawCredits(owner,4,()->false),"BALANCE_UNAVAILABLE","failed read is not a quote");
            int requests=g.requests.size();
            expectFailure(()->svc.requireClawCredits(owner,4,()->true),"TURN_NOT_ACTIVE","cancel before balance read");
            expectFailure(()->svc.requireClawCredits(clawHash("different"),4,()->false),"STALE_CONFIRMATION","wrong user");
            check(requests==g.requests.size() && g.requests.size()==g.countPath("/payment/balance"),
                    "no cross-account or paid traffic");
            fx.balanceStatus=401;
            String other=fakeJwt("different","");
            var swapped=new TakuServices(g.base(),refresh->TakuProxyRelay.TokenResult.ok(refresh ? other : user),
                    List.of(work.toFile()),stage.toFile(),true,InetAddress::getAllByName,null);
            expectFailure(()->swapped.requireClawCredits(owner,4,()->false),"STALE_CONFIRMATION","changed refresh subject");
            check(g.requests.size()==requests+1,"different account never queried after refresh");
            fx.balanceStatus=200;
            fx.balance=new JSONObject().put("available_credits",864);
            svc.requireClawCredits(owner,8,()->false);
            System.out.println("CREDITS preflight: insufficient, malformed, offline, cancelled, wrong account; no charges");
        } finally { g.close(); }
    }

    // The chat can run out of credits while all three parallel submissions are in flight.
    // Closing the turn prevents final reconciliation, but must preserve the four valid receipts.
    private static void verifyClawCredits(Path root, int saved) throws Exception {
        Path work = Files.createDirectories(root.resolve("work")).toRealPath();
        Path stage = Files.createDirectories(root.resolve("stage"));
        String user = fakeJwt("credit-test",""), owner = clawHash("credit-test");
        TakuProxyRelay.TokenSupplier auth = force -> TakuProxyRelay.TokenResult.ok(user);
        FakeGateway g = new FakeGateway(user);
        try {
            var svc = new TakuServices(g.base(),auth,List.of(work.toFile()),stage.toFile(),true,InetAddress::getAllByName,null);
            Path seed = work.resolve("claw.seedtest");
            PipelineFixture fx = g.pipeline = new PipelineFixture(seed,owner);
            Path ws = ClawJobs.fork(work,seed,owner,"all");
            JSONObject input = new JSONObject().put("workspace",ws.toString());
            fx.previewFirst = fx.rejectLastWave = true;
            for (int i=0;i<8;i++) fx.previews.add(fx.id(i));
            // A worker now holds capacity through download. Interrupt after the fourth
            // GLB and three denied submissions, but before the final binding pass.
            AtomicBoolean stopped=new AtomicBoolean();
            var sync=svc.directorySyncer;
            svc.directorySyncer=(dir,required)->{
                sync.sync(dir,required);
                if (!required && Files.readString(root.resolve("service-receipts.json"))
                        .split("INSUFFICIENT_CREDITS",-1).length==4) stopped.set(true);
            };
            var task = ClawPipeline.prepareAsync(svc,work,input,stopped::get);
            check(!task.canResumeWithoutCard("full") && g.requests.isEmpty(),"original approval remains mandatory");
            JSONObject handle = task.submitOnce(stopped::get);
            task.release();
            ClawPipeline.status(svc,work,poll(handle,15),()->false);
            check(stopped.get() && g.countPath(PipelineFixture.EDIT)==8 && g.countPath(PipelineFixture.MODEL)==7,
                    "three concurrent rejections stop the unsent model");
            // Reproduce a partial local loss with the real unmodified private journal.
            Files.move(ws.resolve("models"),root.resolve("previous-models"));
            Files.createDirectory(ws.resolve("models"));
            var restart = new TakuServices(g.base(),auth,List.of(work.toFile()),stage.toFile(),true,InetAddress::getAllByName,null);
            JSONObject paused = ClawPipeline.status(restart,work,poll(handle,10),()->false);
            check("paused".equals(paused.getString("stage")) && !Files.exists(ws.resolve("tasks.tsv"))
                    && paused.getInt("figures")==8 && paused.getInt("submitted")==0,
                    "interruption before reconciliation leaves no complete map; disk counters are not billing evidence");
            var generation = ClawJobs.generation(ws,owner,ClawJobs.checkedText(ws.resolve("input.tsv")));
            Set<String> accepted = new java.util.HashSet<>();
            int rejected=0, unsent=0;
            for (int i=0;i<8;i++) {
                String key=generation.requestId(true,clawHash(fx.figures[i]));
                JSONArray rows=restart.listReceipts(key).getJSONArray("receipts");
                if (rows.length()==0) { unsent++; continue; }
                JSONObject r=rows.getJSONObject(0);
                if (r.getInt("httpStatus")==402) {
                    rejected++;
                    check(!r.has("taskUuid") && "failed".equals(r.getString("state"))
                            && !restart.mayResumeClaw(key,fx.id(i)),"a 402 has no usable task");
                } else {
                    check(r.getInt("httpStatus")==201 && restart.mayResumeClaw(key,fx.id(i))
                            && "PAID_SAVE_FAILED".equals(r.getString("errorCode")),"typed recovery proof survives");
                    accepted.add(fx.id(i));
                }
            }
            check(accepted.size()==4 && rejected==3 && unsent==1,"distinct paid and rejected outcomes");
            JSONObject local=ClawJobs.reconcile(work,ws,owner,new String[0],restart::clawOwnerHash);
            check("rodin_batch".equals(local.getString("stage")) && local.getInt("models")==0,
                    "offline planner cannot infer the four private receipts");
            fx.manifest=null;
            fx.previews.addAll(accepted);
            fx.balance = new JSONObject().put("available_credits",0);
            int staged=0;
            for (int i=0;i<8 && staged<saved;i++) if (accepted.contains(fx.id(i))) {
                Path dir=Files.createDirectory(ws.resolve("models/"+fx.id(i)));
                Files.write(dir.resolve("base_basic_pbr.glb"),fx.models[i]);
                Files.writeString(dir.resolve("preview.webp"),"previous preview");
                accepted.remove(fx.id(i));
                staged++;
            }
            int before=g.requests.size();
            var recovery=ClawPipeline.prepareAsync(restart,work,input,()->false);
            check(!recovery.canResumeWithoutCard("full") && !recovery.canResumeWithoutCard("ask")
                    && !recovery.canResumeWithoutCard("readOnly") && g.requests.size()==before
                    && recovery.card().getString("summary").contains("新增 3D 模型 0")
                    && recovery.card().getString("summary").contains("新增公仔图 0")
                    && recovery.card().toString().contains("积分不足，无任务编号，不重投")
                    && recovery.card().toString().contains("未提交，本次跳过"),
                    "mixed recovery still requires a reviewed zero-charge card");
            JSONObject second=recovery.submitOnce(()->false);
            recovery.release();
            JSONObject result=ClawPipeline.status(restart,work,poll(second,10),()->false);
            check("blocked".equals(result.getString("stage")) && result.getInt("submitted")==4
                    && result.getInt("models")==4 && result.getJSONArray("issues").length()==4
                    && result.getString("jobId").equals(handle.getString("jobId")) && !Files.exists(ws.resolve("tasks.tsv")),
                    "four restored tasks never imply a complete game");
            Set<String> downloads=new java.util.HashSet<>();
            for (RecordedRequest req:g.requests.subList(before,g.requests.size())) {
                if ("POST".equals(req.method)) {
                    check(PipelineFixture.DOWNLOAD.equals(req.path)
                            && downloads.add(new JSONObject(new String(req.body,StandardCharsets.UTF_8)).getString("task_uuid")),
                            "only one free request per original accepted task");
                } else check(req.path.startsWith("/model/"),"no sidecars, preflight or unrelated service request");
            }
            check(downloads.equals(accepted) && restart.listReceipts("").getJSONArray("receipts").length()==15,
                    "zero new charges or extra attempts");
            int restored=0;
            for (int i=0;i<8;i++) if (Files.exists(ws.resolve("models/"+fx.id(i)))) {
                restored++;
                check(Arrays.equals(fx.models[i],Files.readAllBytes(ClawJobs.model(ws.resolve("models/"+fx.id(i)))))
                        && Files.readString(ws.resolve("vinyl-"+(i+1)+".tsv")).trim().equals(clawHash(fx.figures[i])+"\t"+fx.id(i)),
                        "original figure, receipt and model remain paired");
            }
            check(restored==4 && downloads.size()==4-saved,"exactly four verified models bound once");
            int credits=0, skipped=0;
            JSONArray issues=result.getJSONArray("issues");
            for (int i=0;i<issues.length();i++) {
                JSONObject issue=issues.getJSONObject(i);
                if ("INSUFFICIENT_CREDITS".equals(issue.getString("error"))) credits++;
                if ("NOT_STARTED".equals(issue.getString("error"))) skipped++;
                check(!issue.getBoolean("accepted"),"unaccepted slot reported accurately");
            }
            check(credits==3 && skipped==1,"credit denials distinguished from the untouched item");
            int prior=g.requests.size();
            expectFailure(()->ClawPipeline.prepareAsync(restart,work,input,()->false),"REQUEST_CONFLICT",
                    "402 cannot be retried as a new charge after restart");
            check(g.requests.size()==prior,"no traffic after all accepted tasks completed");
            if (saved==0) {
                // An ordinary new selection has a recoverable model plus a genuinely new item.
                // Insufficient balance blocks both new paid stages, not the original free task.
                int old=0;
                while (!accepted.contains(fx.id(old))) old++;
                Files.move(ws.resolve("models/"+fx.id(old)),root.resolve("held-model"));
                Path mix=Files.createDirectory(work.resolve("claw.mixcheck"));
                Files.createDirectory(mix.resolve("models"));
                Files.createDirectory(mix.resolve("input"));
                Files.writeString(mix.resolve("owner"),owner);
                Files.write(mix.resolve("input/1.png"),fx.originals[old]);
                byte[] fresh=PipelineFixture.png(32,12);
                Files.write(mix.resolve("input/2.png"),fresh);
                Files.writeString(mix.resolve("input.tsv"),"1\t"+clawHash(fx.originals[old])+"\n2\t"+clawHash(fresh));
                var partial=ClawPipeline.prepareAsync(restart,work,new JSONObject().put("workspace",mix.toString()),()->false);
                check(!partial.canResumeWithoutCard("full"),"new selection cannot skip confirmation");
                JSONObject started=partial.submitOnce(()->false);
                partial.release();
                JSONObject end=ClawPipeline.status(restart,work,poll(started,10),()->false);
                check("blocked".equals(end.getString("stage")) && end.getInt("models")==1
                        && end.getJSONArray("issues").getJSONObject(0).getString("error").equals("INSUFFICIENT_CREDITS")
                        && g.requests.size()==prior+3 && g.countPath(PipelineFixture.EDIT)==8
                        && g.countPath(PipelineFixture.MODEL)==7 && restart.listReceipts("").getJSONArray("receipts").length()==15,
                        "only balance, original manifest and original model permitted");
            }
            System.out.println("CREDITS mixed: 8 edits, 4 accepted, 3 rejected, 1 unsent; interrupted before mapping;"
                    +" reviewed recovery already saved="+saved+" downloads="+downloads.size()
                    +" new paid=0, blocked 4/8, replay rejected");
        } finally { g.close(); }
    }

    private static void verifyAsyncClaw(Path root) throws Exception {
        Path work = Files.createDirectories(root.resolve("work")).toRealPath();
        Path stage = Files.createDirectories(root.resolve("stage"));
        Path ws = work.resolve("claw.job12500");
        String owner = clawHash("async"), user = fakeJwt("async", "async@example.org");
        AtomicReference<String> token = new AtomicReference<>(user);
        FakeGateway g = new FakeGateway(user);
        TakuProxyRelay.TokenSupplier auth = force -> TakuProxyRelay.TokenResult.ok(token.get());
        List<File> roots = Collections.singletonList(work.toFile());
        TakuServices svc = new TakuServices(g.base(), auth, roots, stage.toFile(), true, InetAddress::getAllByName, null);
        try {
            PipelineFixture fx = g.pipeline = new PipelineFixture(ws,owner);
            String guidance = TakuServiceTools.definition().toString();
            check(guidance.contains("classic Claw Club by default") && guidance.contains("explicitly asked")
                            && guidance.contains("fresh models for each new game")
                            && guidance.contains("from-chat.sh finish") && guidance.contains("web.sh save")
                            && !guidance.contains("Legacy template only"),
                    "tool guidance distinguishes custom games from asset remakes");
            for (String name : List.of("claw_start","claw_status"))
                check(TakuServiceTools.definition().toString().contains(name) &&
                        name.equals(TakuServiceTools.name(new JSONObject().put("tool","taku_service."+name))),
                        "discovered native tool " + name);
            JSONObject input = new JSONObject().put("workspace",ws.toString());
            expectFailure(() -> ClawPipeline.prepareAsync(svc,work,
                    new JSONObject(input.toString()).put("jobId","a".repeat(64)),()->false),
                    "INVALID_ARGUMENT","caller cannot select a payment nonce");
            fx.holdModels = new CountDownLatch(1);
            ClawPipeline batch = ClawPipeline.prepareAsync(svc,work,input,()->false);
            check(!batch.canResumeWithoutCard("full") && g.requests.isEmpty() && batch.card().getString("title").contains("优先复用"),
                    "private plan only before first approval");
            JSONObject handle = batch.submitOnce(()->false);
            batch.release(); // The confirmation worker returns immediately and drops its reference.
            check("running".equals(handle.getString("stage")) && handle.getString("jobId").matches("[0-9a-f]{64}")
                    && fx.startModel.await(8,TimeUnit.SECONDS),"background work launches with a typed handle");
            try {
                expectFailure(() -> batch.submitOnce(()->false),"STALE_CONFIRMATION","second click consumed");
                expectFailure(() -> ClawPipeline.prepareAsync(svc,work,input,()->false),"BUSY","second active job blocked");
                expectFailure(() -> ClawPipeline.status(svc,work,poll(handle,46),()->false),
                        "INVALID_ARGUMENT","bounded waits");
                expectFailure(() -> ClawPipeline.status(svc,work,poll(handle,0).put("jobId","f".repeat(64)),()->false),
                        "STALE_CONFIRMATION","a different job handle cannot read counters");
                JSONObject running = ClawPipeline.status(svc,work,poll(handle,0),()->false);
                Files.writeString(work.resolve("concurrent-test.js"),"// synthetic caller continued while gateway held");
                check("running".equals(running.getString("stage")) && running.getInt("figures") >= 1
                        && running.getInt("models") == 0 && g.countPath(PipelineFixture.DOWNLOAD)==0,
                        "caller can write while models wait, counters track the same selection");
            } finally { fx.holdModels.countDown(); }
            JSONObject result = ClawPipeline.status(svc,work,poll(handle,20),()->false);
            check("finish".equals(result.getString("stage")) && result.getInt("submitted")==8
                    && result.getInt("models")==8 && fx.overlapped.get() && !fx.stalls.get(),
                    "long poll joins overlapped stages: " + result);
            String firstTask = fx.id(1), firstReceipt = ClawJobs.requestId(owner,true,clawHash(fx.figures[1]));
            String originalTasks = Files.readString(ws.resolve("tasks.tsv"));
            System.out.println("ASYNC host simulation: returned running, caller wrote JS while model POST held; "
                    + "finished 8/8, first model before final PNG; concurrency barriers 4/3/3");

            Path fresh = work.resolve("claw.fresh125");
            new PipelineFixture(fresh,owner);
            JSONObject selected = ClawJobs.reconcile(work,fresh,owner,new String[0],svc::clawOwnerHash);
            check(selected.getInt("restored")==8 && "finish".equals(selected.getString("stage"))
                    && !selected.getString("jobId").equals(handle.getString("jobId")),
                    "new ordinary selection reuses all eight files, never alias the job handle");
            int before = g.requests.size();
            var reuse = ClawPipeline.prepareAsync(svc,work,new JSONObject().put("workspace",fresh.toString()),()->false);
            check(reuse.complete() && "finish".equals(reuse.submitOnce(()->false).getString("stage"))
                    && g.requests.size()==before,"full cache hit bypasses any new generation");

            Path stale = ClawJobs.fork(work,ws,owner,"all");
            var staleJob = ClawPipeline.prepareAsync(svc,work,new JSONObject().put("workspace",stale.toString()),()->false);
            try {
                Files.writeString(stale.resolve("generation.tsv"),"all\t" + "f".repeat(32));
                expectFailure(() -> staleJob.submitOnce(()->false),"STALE_CONFIRMATION","nonce pinned on card");
            } finally { staleJob.release(); }
            expectFailure(() -> TakuServiceTools.VinylBatch.prepare(svc,oneClawImage(stale.resolve("input/1.png")),()->false),
                    "STALE_CONFIRMATION","standalone batch cannot use a remake nonce");
            check(g.requests.size()==before,"stale or untrusted generation never sends requests");
            java.util.Set<String> handles = new java.util.HashSet<>();
            Path previous = ws;
            int expectedEdits = 8, expectedModels = 8;
            for (String mode : List.of("all","models","all","all")) {
                fx.generation++;
                Path next = ClawJobs.fork(work, previous, owner, mode);
                JSONObject args = new JSONObject().put("workspace",next.toString());
                JSONObject plan = ClawJobs.reconcile(work,next,owner,new String[0],svc::clawOwnerHash);
                boolean all = "all".equals(mode);
                check((all ? "vinyl_batch" : "rodin_batch").equals(plan.getString("stage"))
                        && handles.add(plan.getString("jobId")) && plan.getInt("models")==0
                        && plan.getInt("figures")== (all ? 0 : 8),"remake intentionally skips the right cache");
                var remake = ClawPipeline.prepareAsync(svc,work,args,()->false);
                check(!remake.canResumeWithoutCard("full") && remake.card().toString().contains(plan.getString("jobId")) &&
                        remake.card().getString("title").contains(all ? "全部重做":"只重做模型"),
                        "unique generation and cost scope on one card");
                JSONObject started = remake.submitOnce(()->false);
                remake.release();
                JSONObject done = ClawPipeline.status(svc,work,poll(started,20),()->false);
                check("finish".equals(done.getString("stage")) && mode.equals(done.getString("mode"))
                        && done.getString("jobId").equals(plan.getString("jobId")),"remake joins its own results: " + done);
                expectedEdits += all ? 8 : 0;
                expectedModels += 8;
                check(g.countPath(PipelineFixture.EDIT)==expectedEdits && g.countPath(PipelineFixture.MODEL)==expectedModels
                        && Files.readString(ws.resolve("tasks.tsv")).equals(originalTasks),
                        "only approved stages billed; originals and old task map preserved");
                for (String row : Files.readString(next.resolve("tasks.tsv")).trim().split("\n")) {
                    String[] fields = row.split("\t");
                    check(fx.id(Integer.parseInt(fields[0])-1).equals(fields[1]),"no cross-generation task alias");
                }
                check(ClawPipeline.prepareAsync(svc,work,args,()->false).complete(),"repeat is a cache hit in this generation");
                previous = next;
            }
            java.util.Set<String> ids = new java.util.HashSet<>();
            for (RecordedRequest request : g.requests)
                if (request.path.equals(PipelineFixture.EDIT) || request.path.equals(PipelineFixture.MODEL))
                    check(request.requestId.matches("taku-claw-[0-9a-f]{64}") && ids.add(request.requestId),
                            "one distinct immutable request id per charged item");
            TakuServices restart = new TakuServices(g.base(),auth,roots,stage.toFile(),true,InetAddress::getAllByName,null);
            check(restart.listReceipts("").getJSONArray("receipts").length()==64 &&
                    restart.mayResumeClaw(firstReceipt,firstTask) &&
                    restart.listReceipts(firstReceipt).getJSONArray("receipts").length()==1,
                    "older receipt survives the recent-list cap and broker reopen");
            expectFailure(() -> TakuServiceTools.VinylBatch.prepare(restart,oneClawImage(ws.resolve("input/1.png")),()->false),
                    "REQUEST_CONFLICT","archived old receipt still forbids rebilling");
            token.set(fakeJwt("another","different@example.org"));
            expectFailure(() -> ClawPipeline.status(restart,work,poll(handle,0),()->false),
                    "STALE_CONFIRMATION","account switch cannot read counters");
            check(restart.listReceipts(firstReceipt).getJSONArray("receipts").length()==0,
                    "archive remains account scoped");
            token.set(user);
            System.out.println("REMAKE host simulation: reused 8/8, all + models + all + all, unique paid IDs="
                    + ids.size() + ", archived receipt readable after restart, stale nonce and account mismatch rejected");

            fx.generation++;
            fx.dropOneModel = true;
            Path lost = ClawJobs.fork(work,previous,owner,"models");
            JSONObject args = new JSONObject().put("workspace",lost.toString());
            var lostCall = ClawPipeline.prepareAsync(restart,work,args,()->false);
            JSONObject lostHandle = lostCall.submitOnce(()->false);
            lostCall.release();
            JSONObject failed = ClawPipeline.status(restart,work,poll(lostHandle,20),()->false);
            check("blocked".equals(failed.getString("stage")) && failed.toString().contains("OUTCOME_UNKNOWN"),
                    "lost POST response is ambiguous: " + failed);
            int paid = g.countPath(PipelineFixture.MODEL);
            TakuServices reopened = new TakuServices(g.base(),auth,roots,stage.toFile(),true,InetAddress::getAllByName,null);
            expectFailure(() -> ClawPipeline.prepareAsync(reopened,work,args,()->false),"REQUEST_CONFLICT",
                    "restart must never turn an unknown outcome into a fresh request");
            check(paid == g.countPath(PipelineFixture.MODEL),"no automatic paid retry");
            System.out.println("RECOVERY host simulation: interrupted model response blocked; zero resubmits after restart");

            // Fresh account storage: even if the very first request explicitly regenerates,
            // completed pairs must be discoverable by later ordinary workspaces.
            Path first = Files.createDirectories(root.resolve("first")).toRealPath();
            Path firstSource = first.resolve("claw.fresh001");
            PipelineFixture firstFx = g.pipeline = new PipelineFixture(firstSource,owner);
            firstFx.generation = 6;
            TakuServices newInstall = new TakuServices(g.base(),auth,List.of(first.toFile()),stage.toFile(),
                    true,InetAddress::getAllByName,null);
            try {
                ClawJobs.fork(first,firstSource,owner,"models");
                throw new AssertionError("missing figure must never silently widen paid scope");
            } catch (IllegalArgumentException e) {
                check("FIGURE_REQUIRED".equals(e.getMessage()), "model-only rejects missing figure");
            }
            Path initial = ClawJobs.fork(first,firstSource,owner,"all");
            firstFx.previewFirst = true;
            int editsBefore = g.countPath(PipelineFixture.EDIT), modelsBefore = g.countPath(PipelineFixture.MODEL);
            int downloadsBefore = g.countPath(PipelineFixture.DOWNLOAD);
            var initialBatch = ClawPipeline.prepareAsync(newInstall,first,
                    new JSONObject().put("workspace",initial.toString()),()->false,new ClawPipeline.DownloadClock() {
                        @Override void sleepSecond() {} // each task gets one preview before its model
                    });
            JSONObject initialHandle = initialBatch.submitOnce(()->false);
            initialBatch.release();
            JSONObject initialResult = ClawPipeline.status(newInstall,first,poll(initialHandle,20),()->false);
            check("finish".equals(initialResult.getString("stage")), "first request is all: " + initialResult);
            firstFx.previewFirst = false;
            check(firstFx.previews.size()==8 && g.countPath("/preview")==0
                    && g.countPath(PipelineFixture.DOWNLOAD)==downloadsBefore+16
                    && g.countPath(PipelineFixture.EDIT)==editsBefore+8
                    && g.countPath(PipelineFixture.MODEL)==modelsBefore+8,
                    "eight verified download-only receipts: one preview poll, one GLB, no sidecar requests or repeats");
            for (int i=0;i<8;i++) {
                Path dir = initial.resolve("models/"+firstFx.id(i));
                try (var files = Files.list(dir)) {
                    check(files.count()==1 && Arrays.equals(Files.readAllBytes(ClawJobs.model(dir)),firstFx.models[i]),
                            "only the matching GLB was published");
                }
            }
            System.out.println("CLAW preview-first all: 8 edits, 8 submissions, 16 manifests, 8 models, 0 sidecars");
            JSONObject inherited = ClawJobs.reconcile(first,firstSource,owner,new String[0],newInstall::clawOwnerHash);
            check("finish".equals(inherited.getString("stage")) && inherited.getInt("restored")==8,
                    "fresh selection reuses a forced first generation");
            int priorModels = g.countPath(PipelineFixture.MODEL),priorEdits = g.countPath(PipelineFixture.EDIT);
            Files.move(firstSource.resolve("models/" + firstFx.id(1)),root.resolve("lost-aliased-model"));
            JSONObject paused = ClawPipeline.status(newInstall,first,poll(inherited,0),()->false);
            check("paused".equals(paused.getString("stage")) && paused.getInt("models")==7,
                    "missing model overrides stale completion");
            verifyDownloadRetries(root,first,firstSource,stage,g,firstFx,user);
            verifyClawManifests(root,first,firstSource,stage,newInstall,g,firstFx);
            var recovery = ClawPipeline.prepareAsync(newInstall,first,
                    new JSONObject().put("workspace",firstSource.toString()),()->false);
            JSONObject recoveryHandle = recovery.submitOnce(()->false);
            recovery.release();
            check("finish".equals(ClawPipeline.status(newInstall,first,poll(recoveryHandle,20),()->false).getString("stage"))
                    && priorModels==g.countPath(PipelineFixture.MODEL) && priorEdits==g.countPath(PipelineFixture.EDIT),
                    "free recovery uses the original generation's receipt");
            System.out.println("FIRST host simulation: forced first request reused 8/8; 1 missing file restored by UUID, "
                    + "0 new edits or model submissions; no figure => FIGURE_REQUIRED");
            verifyPreviewRestart(first,firstSource,stage,newInstall,g,firstFx,owner,user);
        } finally {
            svc.releaseAllStages();
            g.close();
        }
    }

    private static void verifyRodinBatch(Path root) throws Exception {
        String endpoint = "/service/hyper3d/rodin";
        Path work = Files.createDirectories(root.resolve("work"));
        Path stage = Files.createDirectories(root.resolve("stage"));
        String owner = fakeJwt("batch-user", "batch@example.org");
        AtomicReference<String> token = new AtomicReference<>(owner);
        FakeGateway gateway = new FakeGateway(owner);
        TakuServices svc = new TakuServices(gateway.base(), force -> TakuProxyRelay.TokenResult.ok(token.get()),
                Collections.singletonList(work.toFile()), stage.toFile(), true, InetAddress::getAllByName, null);
        try {
            JSONArray paths = new JSONArray();
            for (int i = 0; i < 6; i++) {
                String suffix = i == 1 ? ".webp" : i == 2 ? ".jpg" : ".png";
                Path image = work.resolve("sticker" + i + suffix);
                byte[] signature = i == 1 ? "RIFF1234WEBP".getBytes(StandardCharsets.US_ASCII)
                        : i == 2 ? new byte[]{(byte) 0xff, (byte) 0xd8, (byte) 0xff}
                        : new byte[]{(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10};
                ByteArrayOutputStream sample = new ByteArrayOutputStream();
                sample.write(signature);
                sample.write(("original-sticker-bytes-" + i).getBytes(StandardCharsets.US_ASCII));
                Files.write(image, sample.toByteArray());
                paths.put(image.toString());
            }
            JSONObject input = new JSONObject().put("images_json", paths.toString());
            check(TakuServiceTools.definition().toString().contains("rodin_batch"), "batch tool exposed");
            expectFailure(() -> svc.control(new JSONObject().put("action", "rodin_batch")),
                    "UNSUPPORTED_SERVICE_ACTION", "no direct OpenAccess batch route");
            expectFailure(() -> TakuServiceTools.run(svc, "rodin_batch", input, true, "forged", () -> false),
                    "UNKNOWN_TOOL", "batch cannot run through generic service execution");
            expectFailure(() -> TakuServiceTools.RodinBatch.prepare(svc, new JSONObject(input.toString())
                            .put("confirmed", true), () -> false), "INVALID_ARGUMENT", "batch rejects hidden arguments");
            for (JSONArray bad : List.of(new JSONArray(), new JSONArray(paths.toString()).put("extra"),
                    new JSONArray().put(paths.getString(0)).put(paths.getString(0)))) {
                expectFailure(() -> TakuServiceTools.RodinBatch.prepare(svc,
                                new JSONObject().put("images_json", bad.toString()), () -> false),
                        "INVALID_ARGUMENT", "batch rejects empty/oversized/duplicate images");
            }
            try (var files = Files.list(stage)) {
                check(files.findAny().isEmpty(), "partial batch staging failure cleans up");
            }
            Path badImage = work.resolve("mismatch.png");
            for (byte[] bytes : List.of(new byte[]{1, 2}, "not an image".getBytes(StandardCharsets.US_ASCII),
                    Files.readAllBytes(Path.of(paths.getString(1))))) {
                Files.write(badImage, bytes);
                JSONObject bad = new JSONObject().put("images_json", new JSONArray()
                        .put(paths.getString(0)).put(badImage.toString()).toString());
                expectFailure(() -> TakuServiceTools.RodinBatch.prepare(svc, bad, () -> false),
                        "INVALID_ARGUMENT", "batch rejects invalid or mismatched image headers");
                try (var files = Files.list(stage)) {
                    check(files.findAny().isEmpty(), "all stages released after invalid image");
                }
            }
            TakuServiceTools.RodinBatch batch = TakuServiceTools.RodinBatch.prepare(svc, input, () -> false);
            JSONObject card = batch.card();
            check(card.getString("confirmLabel").contains("648") && card.getString("summary").contains("108")
                    && card.getJSONArray("fields").length() == 8, "six independent quotes shown as 648 total");
            check(gateway.countPath(endpoint) == 0, "preparation contacts no paid service");
            Path firstImage = work.resolve("sticker0.png");
            byte[] originalImage = Files.readAllBytes(firstImage);
            Files.writeString(firstImage, "changed-after-staging");
            JSONObject result = batch.submitOnce(() -> false);
            Files.write(firstImage, originalImage);
            check(result.getInt("submitted") == 6 && result.getInt("unsubmitted") == 0
                    && gateway.countPath(endpoint) == 6, "one image per request, all six submitted");
            java.util.Set<String> ids = new java.util.HashSet<>();
            for (int i = 0; i < 6; i++) {
                RecordedRequest request = gateway.requests.get(i);
                JSONObject item = result.getJSONArray("items").getJSONObject(i);
                String cardLine = card.getJSONArray("fields").getJSONObject(i + 2).getString("value");
                check(ids.add(request.requestId) && cardLine.contains(request.requestId)
                        && request.requestId.equals(item.getString("requestId")) && item.getInt("index") == i + 1
                        && item.getJSONObject("data").getJSONObject("jobs").has("subscription_key"),
                        "distinct approval-bound request ID and polling data for each member");
                String raw = new String(request.body, StandardCharsets.UTF_8);
                check(raw.contains("original-sticker-bytes-" + i) && !raw.contains("changed-after-staging")
                        && raw.indexOf("original-sticker-bytes-") == raw.lastIndexOf("original-sticker-bytes-")
                        && raw.contains("Gen-2.5-High") && raw.contains("glb") && raw.contains("PBR") && raw.contains("Raw"),
                        "one staged image per fixed-parameter GLB call in original order");
            }
            expectFailure(() -> batch.submitOnce(() -> false), "STALE_CONFIRMATION", "consumed batch refuses replay");
            TakuServiceTools.RodinBatch switched = TakuServiceTools.RodinBatch.prepare(svc, input, () -> false);
            token.set(fakeJwt("different-subject", "other@example.org"));
            JSONObject rejected = switched.submitOnce(() -> false);
            check(rejected.getJSONObject("failure").getString("error").contains("STALE_CONFIRMATION")
                    && gateway.countPath(endpoint) == 6, "changed account cannot reuse the batch");
            token.set(owner);
            JSONObject single = new JSONObject().put("images_json", new JSONArray().put(paths.getString(0)).toString());
            TakuServiceTools.RodinBatch tampered = TakuServiceTools.RodinBatch.prepare(svc, single, () -> false);
            try (var files = Files.list(stage)) {
                Files.writeString(files.findFirst().orElseThrow().resolve("upload_0.bin"), "tampered");
            }
            check(tampered.submitOnce(() -> false).getJSONObject("failure").getString("error").contains("STALE_CONFIRMATION")
                    && gateway.countPath(endpoint) == 6, "tampered stage never submitted");
            gateway.failRodinAt = 8;
            JSONObject partial = TakuServiceTools.RodinBatch.prepare(svc, input, () -> false).submitOnce(() -> false);
            JSONObject failed = partial.getJSONObject("failure");
            check(gateway.countPath(endpoint) == 8 && partial.getInt("submitted") == 1
                    && partial.getInt("unsubmitted") == 4 && failed.getInt("index") == 2
                    && failed.getString("error").contains("OUTCOME_UNKNOWN"), "stop on uncertain second request, never replay");
            check(svc.control(new JSONObject().put("action", "receipts").put("requestId", failed.getString("requestId")))
                    .getJSONArray("receipts").getJSONObject(0).getString("state").equals("outcome_unknown"),
                    "uncertain member receipt is retrievable by ID");
            gateway.expectedToken = "expired";
            JSONObject expired = TakuServiceTools.RodinBatch.prepare(svc, input, () -> false).submitOnce(() -> false);
            check(expired.has("failure") && gateway.countPath(endpoint) == 9, "no 401 retry even when gateway auth fails");
            gateway.expectedToken = owner;
            JSONObject cancelled = TakuServiceTools.RodinBatch.prepare(svc, input, () -> false).submitOnce(() -> true);
            check(cancelled.getInt("unsubmitted") == 6 && gateway.countPath(endpoint) == 9, "cancelled batch sends nothing");
            String id1 = "10000000-1111-4444-b111-111111111111";
            String id2 = "20000000-2222-4444-a222-222222222222";
            String oversized = "oversized-private-poll-key-" + "K".repeat(4097);
            String minimal = new JSONObject().put("uuid", id1).toString();
            String longKey = new JSONObject().put("uuid", id2)
                    .put("jobs", new JSONObject().put("subscription_key", oversized)).toString();
            gateway.nextRodinBodies.add(minimal);
            gateway.nextRodinBodies.add(longKey);
            JSONObject three = new JSONObject().put("images_json", new JSONArray()
                    .put(paths.getString(0)).put(paths.getString(1)).put(paths.getString(2)).toString());
            TakuServiceTools.RodinBatch recoverable = TakuServiceTools.RodinBatch.prepare(svc, three, () -> false);
            JSONObject recovered = recoverable.submitOnce(() -> false);
            check(recovered.getInt("submitted") == 3 && recovered.getInt("unsubmitted") == 0
                    && !recovered.has("failure") && gateway.countPath(endpoint) == 12,
                    "two download-only replies continue to the untouched third item exactly once");
            for (int i = 0; i < 2; i++) {
                JSONObject member = recovered.getJSONArray("items").getJSONObject(i);
                String req = gateway.requests.get(9 + i).requestId;
                String task = i == 0 ? id1 : id2;
                JSONObject data = member.getJSONObject("data");
                check(member.getInt("index") == i + 1 && req.equals(member.getString("requestId"))
                        && member.getBoolean("accepted") && member.getBoolean("download_only")
                        && (i == 0 ? "JOBS_MISSING" : "KEY_OVERSIZED").equals(member.getString("poll_key_shape"))
                        && task.equals(data.getString("uuid")) && data.length() == 1,
                        "verified 201 item keeps the exact index and task with no fabricated polling key");
                JSONObject rec = svc.listReceipts(req).getJSONArray("receipts").getJSONObject(0);
                check(task.equals(rec.getString("taskUuid")) && rec.getInt("httpStatus") == 201
                        && "save_failed".equals(rec.getString("state")) && "PAID_SAVE_FAILED".equals(rec.getString("errorCode")),
                        "download-only response preserves original receipt classification");
            }
            check(recovered.getJSONArray("items").getJSONObject(2).getJSONObject("data").has("jobs")
                    && !recovered.toString().contains(oversized) && !Files.readString(root.resolve("service-receipts.json")).contains(oversized),
                    "normal result unaffected and oversized key never escapes");
            expectFailure(() -> recoverable.submitOnce(() -> false), "STALE_CONFIRMATION", "no recovery replay");
            // Distinguish JSON null, absence and empty strings. No replay of any paid POST.
            String[] shapes = {"JOBS_NULL", "KEY_MISSING", "KEY_NULL", "KEY_EMPTY", "JOBS_MISSING"};
            for (int i = 0; i < shapes.length; i++) {
                JSONObject body = new JSONObject().put("uuid", id1.substring(0, 35) + i);
                if (i == 0) body.put("jobs", JSONObject.NULL);
                if (i == 1) body.put("jobs", new JSONObject());
                if (i == 2) body.put("jobs", new JSONObject().put("subscription_key", JSONObject.NULL));
                if (i == 3) body.put("jobs", new JSONObject().put("subscription_key", "")).put("success", true);
                gateway.nextRodinBodies.add(body.toString());
            }
            // Main accepts polling keys through 4096 characters. A key beyond the former
            // 256-character limit must stay usable even beside five UUID-only recoveries.
            String usableKey = "p".repeat(4096);
            JSONObject keyed = rodinSubmitted(id1.substring(0, 35) + 5, id2);
            keyed.getJSONObject("jobs").put("subscription_key", usableKey);
            gateway.nextRodinBodies.add(keyed.toString());
            int beforeSix = gateway.countPath(endpoint);
            TakuServiceTools.RodinBatch six = TakuServiceTools.RodinBatch.prepare(svc, input, () -> false);
            JSONObject mixed = six.submitOnce(() -> false);
            check(mixed.getInt("submitted") == 6 && mixed.getInt("unsubmitted") == 0 && !mixed.has("failure")
                    && gateway.countPath(endpoint) == beforeSix + 6, "five UUID-only jobs continue to sixth normal request");
            for (int i = 0; i < shapes.length; i++) {
                JSONObject item = mixed.getJSONArray("items").getJSONObject(i);
                String uuid = id1.substring(0, 35) + i;
                check(item.getInt("index") == i + 1 && item.getBoolean("accepted") && item.getBoolean("download_only")
                        && shapes[i].equals(item.getString("poll_key_shape")) && item.getJSONObject("data").length() == 1
                        && uuid.equals(item.getJSONObject("data").getString("uuid")), "download-only item " + shapes[i]);
                JSONObject receipt = svc.listReceipts(item.getString("requestId")).getJSONArray("receipts").getJSONObject(0);
                check("PAID_SAVE_FAILED".equals(receipt.getString("errorCode")) && receipt.getInt("httpStatus") == 201
                        && "save_failed".equals(receipt.getString("state")) && uuid.equals(receipt.getString("taskUuid")),
                        "paid failure classification remains intact for " + shapes[i]);
            }
            JSONObject normal = mixed.getJSONArray("items").getJSONObject(5);
            check(!normal.has("download_only") && !normal.has("poll_key_shape")
                    && normal.getJSONObject("data").getJSONObject("jobs").has("subscription_key"),
                    "normal polling response stays intact");
            check(usableKey.equals(normal.getJSONObject("data").getJSONObject("jobs").getString("subscription_key"))
                    && !Files.readString(root.resolve("service-receipts.json")).contains(usableKey),
                    "a 4096-character polling key stays usable without persisting it");
            expectFailure(() -> six.submitOnce(() -> false), "STALE_CONFIRMATION", "mixed batch cannot be replayed");
            check(gateway.countPath(endpoint) == beforeSix + 6, "no new request on replay");

            String empty = longKey.replace(oversized, "");
            String sentinel = "private-poll-value";
            for (String dirty : List.of(" ", " " + sentinel, sentinel + " ", sentinel + "\t", "\n" + sentinel,
                    sentinel + "\0", sentinel + "\u007f", sentinel + "\u0085", sentinel + "\u00a0",
                    sentinel + "\u200b", sentinel + "\u202f", oversized + " " + sentinel)) {
                gateway.nextRodinBodies.add(new JSONObject(minimal).put("jobs",
                        new JSONObject().put("subscription_key", dirty)).toString());
                int before = gateway.countPath(endpoint);
                JSONObject bad = TakuServiceTools.RodinBatch.prepare(svc, three, () -> false).submitOnce(() -> false);
                JSONObject failure = bad.getJSONObject("failure");
                check(bad.getInt("submitted") == 0 && bad.getInt("unsubmitted") == 2
                        && failure.getString("error").contains("PAID_SAVE_FAILED")
                        && failure.getString("error").contains("poll_key_shape=KEY_INVALID")
                        && !bad.toString().contains(sentinel) && !bad.toString().contains(oversized)
                        && gateway.countPath(endpoint) == before + 1, "dirty key stops the batch without leaking data");
                JSONObject rec = svc.listReceipts(failure.getString("requestId")).getJSONArray("receipts").getJSONObject(0);
                check(id1.equals(rec.getString("taskUuid")) && "save_failed".equals(rec.getString("state"))
                        && "PAID_SAVE_FAILED".equals(rec.getString("errorCode")), "dirty keys remain paid failures");
            }
            check(!Files.readString(root.resolve("service-receipts.json")).contains(sentinel), "no key in receipt journal");
            String nullJobs = new JSONObject(minimal).put("jobs", JSONObject.NULL).toString();
            for (String bad : List.of(minimal + "!", minimal.replace(id1, "unknown"),
                    minimal.replace(id1, "00000000-0000-0000-0000-000000000000"),
                    new JSONObject(minimal).put("error", "declined").toString(),
                    new JSONObject(minimal).put("jobs", new JSONArray()).toString(),
                    new JSONObject(nullJobs).put("errors", new JSONArray().put(sentinel)).toString(),
                    new JSONObject(nullJobs).put("success", false).toString(),
                    new JSONObject(nullJobs).put("message", sentinel).toString(),
                    new JSONObject(empty).put("status", "Failed").toString(),
                    new JSONObject(empty).put("jobs", new JSONObject().put("success", false)).toString(),
                    new JSONObject(empty).put("jobs", new JSONObject().put("error", sentinel)).toString(),
                    new JSONObject(empty).put("jobs", new JSONObject().put("message", sentinel)).toString(),
                    new JSONObject(empty).put("error", sentinel).toString(),
                    new JSONObject(minimal).put("error", "rejected").put("jobs",
                            new JSONObject().put("subscription_key", sentinel)).toString(),
                    new JSONObject(empty).put("padding", "a".repeat(262144)).toString(),
                    empty.substring(0, empty.length() - 1),
                    "{\"success\":false,\"success\":true,\"uuid\":\"" + id1 + "\"}",
                    "{\"uuid\":\"" + id1 + "\",\"jobs\":{\"subscription_key\":\"bad key\","
                            + "\"subscription_\\u006bey\":null}}",
                    new JSONObject(minimal).put("jobs", new JSONObject().put("subscription_key", 42)).toString())) {
                int before = gateway.countPath(endpoint);
                gateway.nextRodinBodies.add(bad);
                JSONObject halted = TakuServiceTools.RodinBatch.prepare(svc, three, () -> false).submitOnce(() -> false);
                check(halted.getInt("submitted") == 0 && halted.getInt("unsubmitted") == 2
                        && halted.getJSONObject("failure").getString("error").contains("PAID_SAVE_FAILED")
                        && !halted.toString().contains(sentinel)
                        && gateway.countPath(endpoint) == before + 1, "malformed or error reply stops before next paid item");
            }
            for (int status : new int[]{200, 202, 206}) {
                gateway.rodinStatus = status;
                gateway.nextRodinBodies.add(nullJobs);
                JSONObject stopped = TakuServiceTools.RodinBatch.prepare(svc, three, () -> false).submitOnce(() -> false);
                check(stopped.getInt("submitted") == 0 && stopped.getInt("unsubmitted") == 2
                        && stopped.getJSONObject("failure").getString("error").contains("PAID_SAVE_FAILED"),
                        "no download-only recovery for HTTP " + status);
            }
            gateway.rodinStatus = 201;
            gateway.queuedRodinType = "text/plain";
            gateway.nextRodinBodies.add(empty);
            check(TakuServiceTools.RodinBatch.prepare(svc, three, () -> false).submitOnce(() -> false)
                    .getInt("unsubmitted") == 2, "no recovery with wrong MIME type");
            gateway.queuedRodinType = "application/json";
            gateway.nextRodinBodies.add(minimal);
            gateway.nextRodinBodies.add(minimal);
            JSONObject duplicate = TakuServiceTools.RodinBatch.prepare(svc, three, () -> false).submitOnce(() -> false);
            check(duplicate.getInt("submitted") == 1 && duplicate.getInt("unsubmitted") == 1
                    && duplicate.getJSONObject("failure").getInt("index") == 2, "duplicate recovered UUID stops before third member");
            gateway.nextRodinBodies.add(minimal);
            svc.directorySyncer = (dir, durable) -> { if (!durable) throw new IOException("settlement fsync failure"); };
            check(TakuServiceTools.RodinBatch.prepare(svc, three, () -> false).submitOnce(() -> false)
                    .getInt("unsubmitted") == 2, "settlement persistence error blocks continuation");
            gateway.nextRodinBodies.add(minimal);
            String otherOwner = fakeJwt("different-subject", "other@example.org");
            svc.directorySyncer = (dir, durable) -> { if (!durable) token.set(otherOwner); };
            JSONObject changed = TakuServiceTools.RodinBatch.prepare(svc, three, () -> false).submitOnce(() -> false);
            check(changed.getInt("unsubmitted") == 2 && changed.getInt("submitted") == 0,
                    "account change during settlement rejects download-only reply");
            token.set(owner);
            try (var files = Files.list(stage)) {
                check(files.findAny().isEmpty(), "cancelled, failed, and skipped stages cleaned");
            }
        } finally {
            svc.releaseAllStages();
            gateway.close();
        }
    }

    private static String readRequestLine(Socket socket) throws IOException {
        BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
        String request = in.readLine();
        String header;
        while ((header = in.readLine()) != null && !header.isEmpty()) {
            if (header.regionMatches(true, 0, "Authorization:", 0, 14)) {
                throw new AssertionError("Gateway credentials leaked to proxy or CDN");
            }
        }
        return request;
    }

    /**
     * A loopback CONNECT proxy that also plays the DNS-over-HTTPS resolver and every HTTPS origin,
     * so the whole proxied route runs without external sockets. {@code connects} records every
     * CONNECT target on arrival; {@code log} records, per tunnel, the CONNECT target, the TLS server
     * name the client sent and the request line.
     */
    private static final class TunnelProxy implements AutoCloseable {
        final ServerSocket server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        final AtomicInteger accepted = new AtomicInteger();
        final List<String> connects = Collections.synchronizedList(new ArrayList<>());
        final List<String> log = Collections.synchronizedList(new ArrayList<>());
        /** By name, its addresses separated by commas; {@code dnsNext} is what the name turns into once it was asked for. */
        final Map<String, String> dns = new ConcurrentHashMap<>();
        final Map<String, String> dnsNext = new ConcurrentHashMap<>();
        final Map<String, String> origins = new ConcurrentHashMap<>();
        final Set<String> refused = ConcurrentHashMap.newKeySet();
        /**
         * CONNECT targets that get a reset, no reply at all, an open tunnel that then stays silent,
         * or non-TLS bytes after the tunnel opens.
         */
        final Set<String> reset = ConcurrentHashMap.newKeySet();
        final Set<String> stalled = ConcurrentHashMap.newKeySet();
        final Set<String> silent = ConcurrentHashMap.newKeySet();
        final Set<String> brokenTls = ConcurrentHashMap.newKeySet();
        /** null, or how the resolver misbehaves after TLS: "503" or "hang". */
        volatile String dnsFault;
        volatile Runnable onDnsHang;
        volatile Runnable onStall;

        TunnelProxy(ExecutorService executor) throws IOException {
            executor.submit(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket socket = server.accept();
                        accepted.incrementAndGet();
                        executor.submit(() -> serve(socket));
                    } catch (IOException closed) {
                        return;
                    }
                }
            });
        }

        int port() {
            return server.getLocalPort();
        }

        private Void serve(Socket socket) throws Exception {
            try (socket) {
                socket.setSoTimeout(5000);
                String connect = readRequestLine(socket);
                if (connect == null) return null;
                String target = connect.split(" ")[1];
                connects.add(target);
                if (reset.contains(target)) {
                    log.add(target + " reset");
                    socket.setSoLinger(true, 0);
                    return null;
                }
                if (stalled.contains(target)) {
                    awaitClientClose(socket, target);
                    return null;
                }
                if (refused.contains(target)) {
                    log.add(target + " refused");
                    socket.getOutputStream().write("HTTP/1.1 502 Bad Gateway\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    return null;
                }
                socket.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                boolean resolver = "1.1.1.1:443".equals(target);
                if (silent.contains(target)) {
                    awaitClientClose(socket, target);
                    return null;
                }
                if (brokenTls.contains(target)) {
                    log.add(target + " broken tls");
                    socket.getOutputStream().write("HTTP/1.1 400 Bad Request\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    return null;
                }
                SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                try (SSLSocket tls = (SSLSocket) factory.createSocket(socket, "localhost", socket.getPort(), false)) {
                    tls.setUseClientMode(false);
                    String request = readRequestLine(tls);
                    List<SNIServerName> names = ((ExtendedSSLSession) tls.getSession()).getRequestedServerNames();
                    String sni = names.isEmpty() ? "-" : ((SNIHostName) names.get(0)).getAsciiName();
                    log.add(target + " " + sni + " " + request);
                    if (resolver && "hang".equals(dnsFault)) {
                        Runnable hook = onDnsHang;
                        if (hook != null) hook.run();
                        awaitClientClose(tls, target);
                        return null;
                    }
                    String path = request.split(" ")[1];
                    String response = resolver && "503".equals(dnsFault)
                            ? "503 Service Unavailable\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"
                            : resolver
                            ? dnsAnswer(path.substring(path.indexOf("name=") + 5))
                            : origins.getOrDefault(sni + " " + path, "404 Not Found\r\nConnection: close\r\nContent-Length: 0\r\n\r\n");
                    tls.getOutputStream().write(("HTTP/1.1 " + response).getBytes(StandardCharsets.UTF_8));
                }
            }
            return null;
        }

        private String dnsAnswer(String name) throws Exception {
            String addresses = dns.get(name), next = dnsNext.remove(name);
            if (next != null) dns.put(name, next);
            JSONArray records = new JSONArray().put(new JSONObject().put("name", name).put("type", 5).put("data", "edge." + name + "."));
            for (String address : addresses == null ? new String[0] : addresses.split(","))
                records.put(new JSONObject().put("name", "edge." + name).put("type", 1).put("data", address));
            JSONObject answer = addresses == null ? new JSONObject().put("Status", 3) : new JSONObject().put("Status", 0).put("Answer", records);
            byte[] body = answer.toString().getBytes(StandardCharsets.UTF_8);
            return "200 OK\r\nConnection: close\r\nContent-Type: application/dns-json\r\nContent-Length: "
                    + body.length + "\r\n\r\n" + answer;
        }

        /** Holds a connection without answering until the client closes it or stays silent for 5s. */
        private void awaitClientClose(Socket socket, String target) throws IOException {
            Runnable hook = onStall;
            if (hook != null && !(socket instanceof SSLSocket)) hook.run();
            socket.setSoTimeout(5000);
            try {
                InputStream in = socket.getInputStream();
                while (in.read() >= 0) {
                    // Drain whatever the client sends until it closes the connection.
                }
                log.add(target + " closed by client");
            } catch (java.net.SocketTimeoutException open) {
                log.add(target + " still open");
            } catch (IOException closed) {
                log.add(target + " closed by client");
            }
        }

        /** Waits briefly for the client to close a held connection to {@code target}. */
        boolean closedWithin(String target, long millis) throws InterruptedException {
            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
            while (System.nanoTime() < until) {
                if (log.contains(target + " closed by client")) return true;
                Thread.sleep(20);
            }
            return false;
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }

    /**
     * Stands in for Android's pinned connector on the JVM: it connects a socket from {@code sockets}
     * to the first validated address and speaks HTTPS with the URL host as TLS server name. It sets
     * no read timeout, so only the download lease can end a stalled exchange. {@code beforeSocket}
     * runs between creating and connecting the raw socket.
     */
    private static final class SocketFactoryHttps extends HttpURLConnection {
        private final InetAddress address;
        private final SocketFactory sockets;
        private final Runnable beforeSocket;
        private final Map<String, String> headers = new HashMap<>();
        /** The headers the download asked to send. */
        Map<String, List<String>> told = Map.of();
        private SSLSocket tls;
        private InputStream body;
        private int status;

        SocketFactoryHttps(URI uri, List<InetAddress> addresses, SocketFactory sockets, Runnable beforeSocket)
                throws IOException {
            super(uri.toURL());
            this.address = addresses.get(0);
            this.sockets = sockets;
            this.beforeSocket = beforeSocket;
        }

        @Override
        public void connect() throws IOException {
            if (connected) return;
            told = Map.copyOf(getRequestProperties());
            Socket raw = sockets.createSocket();
            if (beforeSocket != null) beforeSocket.run();
            raw.connect(new InetSocketAddress(address, 443), getConnectTimeout());
            tls = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(raw, url.getHost(), 443, true);
            SSLParameters parameters = tls.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            tls.setSSLParameters(parameters);
            tls.getOutputStream().write(("GET " + url.getFile() + " HTTP/1.1\r\nHost: " + url.getHost()
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            body = new java.io.BufferedInputStream(tls.getInputStream());
            // Cancelling the lease can end the TLS stream before a status line arrives.
            String statusLine = readLine(body);
            if (statusLine.isEmpty()) throw new java.io.EOFException("Connection closed before HTTP status");
            status = Integer.parseInt(statusLine.split(" ")[1]);
            for (String header = readLine(body); !header.isEmpty(); header = readLine(body)) {
                int colon = header.indexOf(':');
                headers.put(header.substring(0, colon).trim().toLowerCase(Locale.ROOT), header.substring(colon + 1).trim());
            }
            connected = true;
        }

        private static String readLine(InputStream in) throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            for (int b = in.read(); b >= 0 && b != '\n'; b = in.read()) {
                if (b != '\r') line.write(b);
            }
            return line.toString(StandardCharsets.US_ASCII);
        }

        @Override
        public int getResponseCode() throws IOException {
            connect();
            return status;
        }

        @Override
        public String getHeaderField(String name) {
            return name == null ? null : headers.get(name.toLowerCase(Locale.ROOT));
        }

        @Override
        public InputStream getInputStream() throws IOException {
            connect();
            return body;
        }

        @Override
        public void disconnect() {
            try {
                if (tls != null) tls.close();
            } catch (IOException ignored) {
            }
        }

        @Override
        public boolean usingProxy() {
            return false;
        }
    }

    private static void testPhoneProxy(FakeGateway gateway, TakuProxyRelay.TokenSupplier supplier,
            Path work, Path temp) throws Exception {
        Path setting = temp.resolve("network-proxy");
        PhoneNetwork network = new PhoneNetwork(setting.toFile(), 7890);
        Path output = work.resolve("proxied");
        JSONObject request = new JSONObject().put("action", "call").put("service", "hyper3d")
                .put("method", "POST").put("path", "/download").put("saveDir", output.toString())
                .put("body", new JSONObject().put("task_uuid", "task-proxy")).put("deadlineMs", 5000);
        String closeOk = "200 OK\r\nConnection: close\r\nContent-Length: 4\r\n\r\n";
        try (TunnelProxy proxy = new TunnelProxy(gateway.executor)) {
            Files.writeString(setting, "http://127.0.0.1:" + proxy.port() + "\n");
            proxy.origins.put("worker.example.com /service/docs.md", closeOk + "docs");
            TakuServices remote = new TakuServices("https://worker.example.com", supplier, List.of(work.toFile()),
                    temp.resolve("remote-stage").toFile(), false, null, null, TakuServices.DEFAULT_STAGE_TTL_NANOS, network);
            check("docs".equals(remote.docs("").getString("markdown")), "gateway uses configured HTTPS tunnel");
            check(proxy.log.equals(List.of("worker.example.com:443 worker.example.com GET /service/docs.md HTTP/1.1")),
                    "the fixed gateway host is tunnelled by name");
            AtomicReference<Runnable> beforeConnect = new AtomicReference<>();
            TakuServices.DownloadConnector connector = (uri, addresses, sockets) ->
                    new SocketFactoryHttps(uri, addresses, sockets, beforeConnect.getAndSet(null));
            TakuServices local = new TakuServices(gateway.base(), supplier, List.of(work.toFile()),
                    temp.resolve("local-stage").toFile(), false, null, connector,
                    TakuServices.DEFAULT_STAGE_TTL_NANOS, network);
            check(local.docs("").getString("markdown").contains("hyper3d") && proxy.log.size() == 1,
                    "loopback gateway bypasses proxy");
            check("198.18.0.7".equals(InetAddress.getByName("cdn.example.com").getHostAddress()),
                    "host resolver supplies a FlClash fake IP");

            proxy.dns.put("cdn.example.com", "93.184.216.34");
            proxy.dns.put("models.example.net", "151.101.1.1");
            proxy.dns.put("vault.example.org", "10.0.0.8");
            proxy.dns.put("fake.example.com", "198.18.0.9");
            proxy.origins.put("cdn.example.com /start",
                    "302 Found\r\nConnection: close\r\nLocation: https://models.example.net/model.glb?sig=test\r\n\r\n");
            proxy.origins.put("models.example.net /model.glb?sig=test", closeOk + "glTF");
            proxy.origins.put("cdn.example.com /vault",
                    "302 Found\r\nConnection: close\r\nLocation: https://vault.example.org/file\r\n\r\n");
            String doh = "1.1.1.1:443 - GET /dns-query?type=A&name=";

            proxy.log.clear();
            gateway.customDownloadManifest = "{\"list\":[{\"url\":\"https://cdn.example.com/start\",\"name\":\"m.glb\"}]}";
            JSONObject result = local.control(request);
            check(result.getJSONArray("saved").length() == 1 && "glTF".equals(Files.readString(output.resolve("m.glb"))),
                    "proxied download follows a cross-domain redirect and publishes the artifact");
            check(proxy.log.equals(List.of(
                    doh + "cdn.example.com HTTP/1.1",
                    "93.184.216.34:443 cdn.example.com GET /start HTTP/1.1",
                    doh + "models.example.net HTTP/1.1",
                    "151.101.1.1:443 models.example.net GET /model.glb?sig=test HTTP/1.1")),
                    "first request and redirect each tunnel to the address validated for their own host: " + proxy.log);

            proxy.log.clear();
            gateway.customDownloadManifest = "{\"list\":[{\"url\":\"https://cdn.example.com/vault\"}]}";
            expectFailure(() -> local.control(request), "DOWNLOAD_BLOCKED", "redirect to a private answer is blocked");
            check(proxy.log.equals(List.of(
                    doh + "cdn.example.com HTTP/1.1",
                    "93.184.216.34:443 cdn.example.com GET /vault HTTP/1.1",
                    doh + "vault.example.org HTTP/1.1")),
                    "no tunnel is opened to a private redirect target: " + proxy.log);

            proxy.log.clear();
            gateway.customDownloadManifest = "{\"list\":[{\"url\":\"https://fake.example.com/file\"}]}";
            expectFailure(() -> local.control(request), "DOWNLOAD_BLOCKED", "a synthetic first answer is blocked");
            check(proxy.log.equals(List.of(doh + "fake.example.com HTTP/1.1")),
                    "no tunnel is opened to a synthetic first-request address: " + proxy.log);

            proxy.refused.add("93.184.216.34:443");
            gateway.customDownloadManifest = "{\"list\":[{\"url\":\"https://cdn.example.com/start\"}]}";
            TakuServices.Failure refused = expectFailure(() -> local.control(request), "DOWNLOAD_FAILED",
                    "a proxy that will not tunnel to the validated address fails the download");
            check(refused.getMessage().contains("Proxy refused the tunnel to validated artifact address 93.184.216.34:443"),
                    "the refusal names the validated address: " + refused.getMessage());
            proxy.refused.clear();

            proxy.refused.add("1.1.1.1:443");
            expectFailure(() -> local.control(request), "DOWNLOAD_FAILED", "a proxy refusing the resolver fails the download");
            proxy.refused.clear();
            proxy.dnsFault = "503";
            TakuServices.Failure unavailable = expectFailure(() -> local.control(request), "DOWNLOAD_FAILED",
                    "a resolver HTTP error fails the download");
            check(unavailable.getMessage().contains("HTTP 503"), "the resolver error names its status: " + unavailable.getMessage());
            proxy.dnsFault = null;
            proxy.brokenTls.add("1.1.1.1:443");
            expectFailure(() -> local.control(request), "DOWNLOAD_FAILED", "a resolver TLS failure fails the download");
            proxy.brokenTls.clear();

            // Once the gateway has returned the manifest, file-server faults are download failures, not OFFLINE.
            proxy.brokenTls.add("93.184.216.34:443");
            expectFailure(() -> local.control(request), "DOWNLOAD_FAILED", "a file-server TLS failure fails the download");
            proxy.brokenTls.clear();
            proxy.reset.add("93.184.216.34:443");
            expectFailure(() -> local.control(request), "DOWNLOAD_FAILED", "a reset during CONNECT fails the download");
            proxy.reset.clear();

            proxy.stalled.add("93.184.216.34:443");
            proxy.log.clear();
            long stallStart = System.nanoTime();
            expectFailure(() -> local.control(new JSONObject(request.toString()).put("deadlineMs", 1000)), "TIMEOUT",
                    "a CONNECT without a reply ends at deadlineMs");
            check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stallStart) < 1300,
                    "the stalled CONNECT ends near the deadline");
            check(proxy.closedWithin("93.184.216.34:443", 500), "the stalled tunnel socket is closed: " + proxy.log);
            proxy.log.clear();
            AtomicBoolean stopDuringConnect = new AtomicBoolean(false);
            proxy.onStall = () -> stopDuringConnect.set(true);
            long stallCancelStart = System.nanoTime();
            expectFailure(() -> local.control(request, stopDuringConnect::get), "TURN_NOT_ACTIVE",
                    "cancelling during CONNECT stops the download");
            check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stallCancelStart) < 1000,
                    "cancellation during CONNECT returns well before the 5s deadline");
            check(proxy.closedWithin("93.184.216.34:443", 500), "the cancelled tunnel socket is closed: " + proxy.log);
            proxy.onStall = null;
            proxy.stalled.clear();

            // The cancel lands after the resolver socket is created and the download continues at
            // once, before any watcher sample: the socket's registration must still refuse it.
            proxy.connects.clear();
            AtomicBoolean stopBeforeSocket = new AtomicBoolean(false);
            beforeConnect.set(() -> stopBeforeSocket.set(true));
            long raceStart = System.nanoTime();
            expectFailure(() -> local.control(request, stopBeforeSocket::get), "TURN_NOT_ACTIVE",
                    "a cancel right before the resolver socket connects stops the download");
            check(proxy.connects.isEmpty(), "no CONNECT reaches the proxy after that cancel: " + proxy.connects);
            check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - raceStart) < 500,
                    "the cancelled download returns without waiting on a connection");
            gateway.customDownloadManifest = "{\"list\":[{\"url\":\"https://cdn.example.com/start\",\"name\":\"m.glb\"}]}";
            check(local.control(new JSONObject(request.toString()).put("saveDir", output.resolve("after-race").toString()))
                    .getJSONArray("saved").length() == 1, "the next download right after that cancel succeeds");

            // The cancel lands after the TCP connection to the proxy is up but before CONNECT is sent.
            // Armed when the resolver socket is created; only the download's own checks see it.
            proxy.connects.clear();
            Thread downloadThread = Thread.currentThread();
            AtomicInteger acceptedBeforeSocket = new AtomicInteger(-1);
            beforeConnect.set(() -> acceptedBeforeSocket.set(proxy.accepted.get()));
            BooleanSupplier stopOnceProxyTcpIsUp = () -> {
                int baseline = acceptedBeforeSocket.get();
                if (baseline < 0 || Thread.currentThread() != downloadThread) return false;
                long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200);
                while (proxy.accepted.get() == baseline && System.nanoTime() < until) {
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return true;
                    }
                }
                return proxy.accepted.get() > baseline;
            };
            expectFailure(() -> local.control(request, stopOnceProxyTcpIsUp), "TURN_NOT_ACTIVE",
                    "a cancel after the proxy TCP connect stops the download");
            check(proxy.accepted.get() > acceptedBeforeSocket.get(), "the proxy accepted the TCP connection");
            check(proxy.connects.isEmpty(), "no CONNECT is sent after that cancel: " + proxy.connects);

            // Another download's cancel check blocks the shared cancel watcher; this deadline must not wait for it.
            proxy.dns.put("slow.example.com", "151.101.9.9");
            proxy.stalled.add("151.101.9.9:443");
            proxy.silent.add("93.184.216.34:443");
            proxy.connects.clear();
            AtomicReference<Thread> otherThread = new AtomicReference<>();
            AtomicBoolean deadlineChecked = new AtomicBoolean(false);
            BooleanSupplier blockingCancelCheck = () -> {
                while (Thread.currentThread() != otherThread.get() && !deadlineChecked.get()) {
                    try {
                        Thread.sleep(10);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                return deadlineChecked.get();
            };
            gateway.customDownloadManifest = "{\"list\":[{\"url\":\"https://slow.example.com/file\"}]}";
            Future<String> other = gateway.executor.submit(() -> {
                otherThread.set(Thread.currentThread());
                try {
                    local.control(new JSONObject(request.toString()).put("deadlineMs", 8000)
                            .put("saveDir", output.resolve("other").toString()), blockingCancelCheck);
                    return "succeeded";
                } catch (TakuServices.Failure failure) {
                    return failure.code;
                }
            });
            long connectWait = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!proxy.connects.contains("151.101.9.9:443") && System.nanoTime() < connectWait) Thread.sleep(10);
            check(proxy.connects.contains("151.101.9.9:443"), "the other download is waiting on its tunnel");
            Thread.sleep(2 * 100 + 50); // let the shared cancel watcher enter the blocking check
            gateway.customDownloadManifest = "{\"list\":[{\"url\":\"https://cdn.example.com/start\"}]}";
            long isolatedStart = System.nanoTime();
            expectFailure(() -> local.control(new JSONObject(request.toString()).put("deadlineMs", 1000)), "TIMEOUT",
                    "a silent tunnel ends at deadlineMs while another cancel check blocks");
            long isolatedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - isolatedStart);
            int queuedWhileBlocked = TakuServices.LEASE_WATCHER.getQueue().size();
            deadlineChecked.set(true);
            check(queuedWhileBlocked == 0, "a blocked cancel check queues no further samples (" + queuedWhileBlocked + ")");
            check(isolatedMs < 1300, "the deadline abort does not wait for another download's cancel check ("
                    + isolatedMs + " ms)");
            check("TURN_NOT_ACTIVE".equals(other.get(5, TimeUnit.SECONDS)), "the other download ends when cancelled");
            proxy.stalled.clear();
            proxy.silent.clear();

            // Closed leases leave nothing in either timer queue.
            int leaseRuns = "1".equals(System.getenv("TAKU_LEASE_STRESS")) ? 10 : 2;
            for (int i = 0; i < leaseRuns; i++) {
                check(local.control(new JSONObject(request.toString()).put("saveDir", output.resolve("lease-" + i).toString()),
                        () -> false).getJSONArray("saved").length() == 1, "lease download " + i + " succeeds");
            }
            check(TakuServices.DEADLINE_WATCHER.getQueue().isEmpty() && TakuServices.LEASE_WATCHER.getQueue().isEmpty(),
                    "closed leases leave both timer queues empty: deadline="
                            + TakuServices.DEADLINE_WATCHER.getQueue().size()
                            + " lease=" + TakuServices.LEASE_WATCHER.getQueue().size());

            // Direct downloads create their sockets through the same lease.
            TakuServices direct = new TakuServices(gateway.base(), supplier, List.of(work.toFile()),
                    temp.resolve("direct-stage").toFile(), true,
                    host -> new InetAddress[]{InetAddress.getByAddress(host, new byte[]{127, 0, 0, 1})},
                    connector, TakuServices.DEFAULT_STAGE_TTL_NANOS, new PhoneNetwork(temp.resolve("no-proxy").toFile(), 7890));
            gateway.customDownloadManifest = "{\"list\":[{\"url\":\"https://direct.example.com/file\"}]}";
            AtomicBoolean stopDirect = new AtomicBoolean(false);
            beforeConnect.set(() -> stopDirect.set(true));
            expectFailure(() -> direct.control(request, stopDirect::get), "TURN_NOT_ACTIVE",
                    "a cancel right before a direct socket connects stops the download");

            proxy.dnsFault = "hang";
            proxy.log.clear();
            JSONObject shortDeadline = new JSONObject(request.toString()).put("deadlineMs", 1000);
            long slowStart = System.nanoTime();
            expectFailure(() -> local.control(shortDeadline), "TIMEOUT", "a hanging resolver ends at deadlineMs");
            check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - slowStart) < 1800,
                    "the resolver timeout returns promptly");
            check(proxy.closedWithin("1.1.1.1:443", 1000), "the timed-out resolver connection is closed: " + proxy.log);

            proxy.log.clear();
            AtomicBoolean stopTurn = new AtomicBoolean(false);
            proxy.onDnsHang = () -> stopTurn.set(true);
            long cancelStart = System.nanoTime();
            expectFailure(() -> local.control(request, stopTurn::get), "TURN_NOT_ACTIVE",
                    "cancelling the turn stops a hanging resolver");
            check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStart) < 1500,
                    "cancellation returns well before the 5s deadline");
            check(proxy.closedWithin("1.1.1.1:443", 1000), "the cancelled resolver connection is closed: " + proxy.log);
            proxy.onDnsHang = null;
            proxy.dnsFault = null;
            gateway.customDownloadManifest = "{\"list\":[{\"url\":\"https://cdn.example.com/start\",\"name\":\"m.glb\"}]}";
            JSONObject afterCancel = local.control(new JSONObject(request.toString())
                    .put("saveDir", output.resolve("after-cancel").toString()));
            check(afterCancel.getJSONArray("saved").length() == 1, "the next download after a cancelled lookup succeeds");

            for (String url : List.of("http://cdn.example.com", "https://user@cdn.example.com",
                    "https://cdn.example.com:8443", "https://127.0.0.1", "https://198.18.0.7", "https://[::1]",
                    "https://localhost", "https://vault.internal")) {
                proxy.log.clear();
                gateway.customDownloadManifest = "{\"list\":[{\"url\":\"" + url + "/file\"}]}";
                expectFailure(() -> local.control(request), "DOWNLOAD_BLOCKED", "proxy blocks " + url);
                check(proxy.log.stream().allMatch(line -> line.startsWith(doh)), "proxy opens no tunnel for " + url);
            }
            gateway.customDownloadManifest = "{\"list\":[{\"url\":\"https://cdn.example.com/file\"}]}";
            Files.delete(setting);
            expectFailure(() -> local.control(request), "DOWNLOAD_BLOCKED", "removing proxy restores fake-IP rejection");
        } finally {
            gateway.customDownloadManifest = null;
        }
    }

    /** The way out for card pictures and the pages that show them: {@link TakuServices#downloadPublic}. */
    private static void testPublicPictures(FakeGateway gateway, Path temp) throws Exception {
        Path setting = temp.resolve("picture-proxy");
        List<SocketFactoryHttps> opened = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger systemLookups = new AtomicInteger();
        AtomicReference<TakuProxyRelay.TokenResult> account = new AtomicReference<>(TakuProxyRelay.TokenResult.ok("user-sub-1"));
        TakuProxyRelay.TokenSupplier accounts = new TakuProxyRelay.TokenSupplier() {
            public TakuProxyRelay.TokenResult getAccessToken(boolean refresh) { throw new AssertionError("a picture needs no token"); }
            public TakuProxyRelay.TokenResult getLocalAccountSubject(int timeoutMs) { return account.get(); }
        };
        TakuServices services = new TakuServices(gateway.base(), accounts, List.of(), temp.resolve("picture-stage").toFile(), false,
                host -> { systemLookups.incrementAndGet(); return new InetAddress[] {InetAddress.getByName("93.184.216.34")}; },
                (uri, addresses, sockets) -> { SocketFactoryHttps conn = new SocketFactoryHttps(uri, addresses, sockets, null); opened.add(conn); return conn; },
                TakuServices.DEFAULT_STAGE_TTL_NANOS, new PhoneNetwork(setting.toFile(), 7890));
        Set<String> images = CardMediaPolicy.IMAGE_TYPES;
        interface Picture { CardMediaPolicy.Fetched get(String url, int seconds, BooleanSupplier cancelled) throws Exception; }
        Picture picture = (url, seconds, cancelled) -> services.downloadPublic(url, images, 8, System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds), cancelled);
        String ok = "200 OK\r\nConnection: close\r\nContent-Type: image/png\r\n", doh = "1.1.1.1:443", cdn = "93.184.216.34:443", models = "151.101.1.1:443";
        String base = "https://cdn.example.com";
        try (TunnelProxy proxy = new TunnelProxy(gateway.executor)) {
            Files.writeString(setting, "http://127.0.0.1:" + proxy.port() + "\n");
            proxy.dns.put("cdn.example.com", "93.184.216.34");
            proxy.dns.put("models.example.net", "151.101.1.1");
            proxy.origins.put("cdn.example.com /a.png", ok + "Content-Length: 4\r\n\r\nlogo");
            proxy.origins.put("models.example.net /b.png?sig=1", ok + "Content-Length: 5\r\n\r\ncover");
            proxy.origins.put("cdn.example.com /moved", "302 Found\r\nConnection: close\r\nLocation: https://models.example.net/b.png?sig=1\r\n\r\n");
            CardMediaPolicy.Fetched moved = picture.get(base + "/moved", 5, () -> false);
            check(moved.type().equals("image/png") && "cover".equals(new String(moved.bytes(), StandardCharsets.US_ASCII)), "a picture is found behind a redirect to another host");
            check(proxy.connects.equals(List.of(doh, cdn, doh, models)), "each hop is looked up and tunnelled to its own checked address: " + proxy.connects);
            for (SocketFactoryHttps conn : opened) {
                boolean resolver = conn.getURL().getHost().equals("1.1.1.1");
                check(conn.told.equals(Map.of("User-Agent", List.of("TakuOS-CardImage/1.0"), "Accept", List.of(resolver ? "application/dns-json" : "image/jpeg, image/png, image/webp"))),
                        "the resolver and the host are told the same general name and nothing else: " + conn.told);
                check(conn.getConnectTimeout() == 2000 && conn.getReadTimeout() == 3000 && !conn.getInstanceFollowRedirects(), "short waits and no redirect of its own");
            }

            for (String address : List.of("10.0.0.8", "172.16.0.1", "192.168.1.1", "127.0.0.1", "169.254.169.254", "100.64.0.1", "198.18.0.9", "0.0.0.0", "93.184.216.34,10.0.0.8")) {
                proxy.connects.clear();
                proxy.dns.put("inside.example.com", address);
                expectIoError(() -> picture.get("https://inside.example.com/a.png", 5, () -> false), "IMAGE_HOST_REFUSED", "a name for " + address);
                check(proxy.connects.equals(List.of(doh)), "no tunnel is opened for " + address);
            }
            proxy.origins.put("cdn.example.com /again", "302 Found\r\nConnection: close\r\nLocation: /a.png\r\n\r\n");
            proxy.connects.clear();
            proxy.dnsNext.put("cdn.example.com", "10.0.0.8");
            expectIoError(() -> picture.get(base + "/again", 5, () -> false), "IMAGE_HOST_REFUSED", "a name that turns private between two hops");
            check(proxy.connects.equals(List.of(doh, cdn, doh)), "the first hop kept its checked address, the second got none: " + proxy.connects);
            proxy.dns.put("cdn.example.com", "93.184.216.34");

            proxy.connects.clear();
            for (String url : List.of("http://cdn.example.com/a.png", "https://user@cdn.example.com/a.png", base + ":8443/a.png", "https://localhost/a.png", "https://printer.local/a.png", "file:///a.png", base + "/" + "a".repeat(2048)))
                expectIoError(() -> picture.get(url, 5, () -> false), "IMAGE_HOST_REFUSED", url);
            check(proxy.connects.isEmpty(), "such an address is not even looked up");
            for (String target : List.of("http://cdn.example.com/a.png", "https://localhost/a.png", "https://cdn.example.com:444/a.png")) {
                proxy.connects.clear();
                proxy.origins.put("cdn.example.com /down", "301 Moved\r\nConnection: close\r\nLocation: " + target + "\r\n\r\n");
                expectIoError(() -> picture.get(base + "/down", 5, () -> false), "IMAGE_HOST_REFUSED", "a redirect to " + target);
                check(proxy.connects.equals(List.of(doh, cdn)), "is not followed: " + proxy.connects);
            }
            proxy.connects.clear();
            proxy.origins.put("cdn.example.com /round", "302 Found\r\nConnection: close\r\nLocation: /round\r\n\r\n");
            expectIoError(() -> picture.get(base + "/round", 5, () -> false), "IMAGE_HOST_UNAVAILABLE", "a redirect without end");
            check(Collections.frequency(proxy.connects, cdn) == 4, "three redirects are followed");

            proxy.origins.put("cdn.example.com /svg", "200 OK\r\nConnection: close\r\nContent-Type: image/svg+xml\r\n\r\n<svg/>");
            proxy.origins.put("cdn.example.com /large", ok + "Content-Length: 9\r\n\r\n123456789");
            proxy.origins.put("cdn.example.com /endless", ok + "\r\n123456789");
            proxy.origins.put("cdn.example.com /exact", ok + "\r\n12345678");
            proxy.origins.put("cdn.example.com /cut", ok + "Content-Length: 8\r\n\r\n1234");
            expectIoError(() -> picture.get(base + "/svg", 5, () -> false), "IMAGE_SOURCE_TYPE", "a type that is not asked for");
            expectIoError(() -> picture.get(base + "/large", 5, () -> false), "IMAGE_SOURCE_TOO_LARGE", "a stated length over the limit");
            expectIoError(() -> picture.get(base + "/endless", 5, () -> false), "IMAGE_SOURCE_TOO_LARGE", "an unstated length over the limit");
            check(picture.get(base + "/exact", 5, () -> false).bytes().length == 8, "the limit itself is allowed");
            expectIoError(() -> picture.get(base + "/cut", 5, () -> false), "IMAGE_HOST_UNAVAILABLE", "a body that ends early");
            expectIoError(() -> picture.get(base + "/absent", 5, () -> false), "IMAGE_SOURCE_HTTP_404", "a missing picture");

            proxy.silent.add(cdn);
            long started = System.nanoTime();
            expectIoError(() -> picture.get(base + "/a.png", 1, () -> false), "IMAGE_FETCH_TIMEOUT", "a server that says nothing");
            check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 1500, "the call ends with its time");
            expectIoError(() -> picture.get(base + "/a.png", 5, () -> true), "TURN_NOT_ACTIVE", "a turn that has stopped");
            proxy.silent.clear();
            proxy.refused.add(cdn);
            expectIoError(() -> picture.get(base + "/a.png", 5, () -> false), "IMAGE_HOST_UNAVAILABLE", "a proxy that refuses the address");
            proxy.refused.clear();

            // The setting goes while the first hop is under way: the rest does not leave by another way.
            proxy.connects.clear();
            proxy.stalled.clear();
            AtomicBoolean gone = new AtomicBoolean();
            picture.get(base + "/moved", 5, () -> {
                if (proxy.connects.contains(cdn) && gone.compareAndSet(false, true)) {
                    try { Files.delete(setting); } catch (IOException failure) { throw new java.io.UncheckedIOException(failure); }
                }
                return false;
            });
            check(gone.get() && proxy.connects.equals(List.of(doh, cdn, doh, models)), "every hop goes the way the first one went: " + proxy.connects);
            Files.writeString(setting, "http://127.0.0.1:" + proxy.port() + "\n");
        }
        expectIoError(() -> picture.get(base + "/a.png", 5, () -> false), "IMAGE_HOST_UNAVAILABLE", "a proxy that is not running");
        Files.writeString(setting, "http://192.168.1.2:8080\n");
        expectIoError(() -> picture.get(base + "/a.png", 5, () -> false), "IMAGE_HOST_REFUSED", "a proxy that is not this phone's");
        check(systemLookups.get() == 0, "with a proxy set, nothing is ever looked up or fetched around it");

        String owner = services.cardImageOwner();
        account.set(TakuProxyRelay.TokenResult.ok("user-sub-2"));
        check(owner.matches("[a-f0-9]{64}") && !owner.equals(services.cardImageOwner()), "each account has pictures of its own");
        account.set(TakuProxyRelay.TokenResult.error("ERR_NOT_SIGNED_IN"));
        check(services.cardImageOwner().isEmpty(), "nobody signed in");
        account.set(TakuProxyRelay.TokenResult.error("ERR_TRANSIENT_OFFLINE"));
        expectIoError(services::cardImageOwner, "IMAGE_OWNER_UNAVAILABLE", "an account that cannot be told is not nobody");
    }

    private static void testProxySetting(Path temp) throws Exception {
        Path setting = temp.resolve("network-proxy-setting");
        PhoneNetwork network = new PhoneNetwork(setting.toFile(), 7890);
        check(network.proxy() == null, "a missing proxy setting means a direct route");
        for (String host : List.of("127.0.0.1", "localhost", "LocalHost", "[::1]")) {
            Files.writeString(setting, "http://" + host + ":7890\n");
            InetSocketAddress address = (InetSocketAddress) network.proxy().address();
            check(!address.isUnresolved() && address.getAddress().isLoopbackAddress() && address.getPort() == 7890,
                    "proxy " + host + " maps to a fixed loopback address");
        }
        // Each of these would have needed a resolver lookup, or pointed outside the phone.
        for (String host : List.of("proxy.example.com", "192.0.2.1", "127.0.0.2", "0.0.0.0", "localhost.localdomain")) {
            Files.writeString(setting, "http://" + host + ":7890\n");
            long started = System.nanoTime();
            expectIoError(network::proxy, "Phone network proxy must be http://127.0.0.1, http://[::1] or http://localhost",
                    "proxy host " + host);
            check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 200,
                    "proxy host " + host + " is refused before any lookup");
        }
        for (String value : List.of("https://127.0.0.1:7890", "http://user@127.0.0.1:7890", "http://127.0.0.1", "127.0.0.1:7890")) {
            Files.writeString(setting, value);
            expectIoError(network::proxy, "Invalid phone network proxy configuration", "proxy setting " + value);
        }
    }

    /** The image points at its preinstalled FlClash before anyone has opened it. */
    private static void testAutomaticProxy(Path temp) throws Exception {
        Path setting = temp.resolve("network-proxy-automatic");
        int port;
        PhoneNetwork network;
        try (ServerSocket flClash = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))) {
            port = flClash.getLocalPort();
            network = new PhoneNetwork(setting.toFile(), port);
            Files.writeString(setting, "http://127.0.0.1:" + port + "\n");
            Files.createFile(temp.resolve("network-proxy-automatic.auto"));
            check(("http://127.0.0.1:" + port).equals(network.endpoint()) && network.proxy() != null,
                    "a listening FlClash carries the traffic");
        }
        check(network.endpoint() == null && network.proxy() == null, "an FlClash that is not running leaves the phone's own route");
        Files.writeString(setting, "http://localhost:" + port + "\n");
        check(network.proxy() != null, "a setting the user changed is kept even when nothing listens");
        Files.writeString(setting, "http://127.0.0.1:" + port + "\n");
        Files.delete(temp.resolve("network-proxy-automatic.auto"));
        check(network.proxy() != null, "a setting without the automatic marker is the user's and is never bypassed");
        PhoneNetwork behindAndroid = new PhoneNetwork(setting.toFile(), port, () -> "http://10.0.2.2:8888");
        check(("http://127.0.0.1:" + port).equals(behindAndroid.runtimeEndpoint()), "a setting wins over Android's proxy");
        Files.createFile(temp.resolve("network-proxy-automatic.auto"));
        check("http://10.0.2.2:8888".equals(behindAndroid.runtimeEndpoint()) && behindAndroid.proxy() == null,
                "Android's proxy replaces an FlClash that is not running, for native runtimes only");
        check("http://proxy.example:80".equals(PhoneNetwork.proxyUrl("proxy.example", 80))
                && "http://[fd00::1]:80".equals(PhoneNetwork.proxyUrl("fd00::1", 80)), "Android's proxy becomes a URL");
        for (String host : new String[] {null, "", "a b", "a@b", "a/b"})
            check(PhoneNetwork.proxyUrl(host, 80) == null, "unusable proxy host " + host);
        check(PhoneNetwork.proxyUrl("localhost", -1) == null, "a PAC proxy that is still starting has no port");
        check(PhoneNetwork.readAndroidProxy(() -> { throw new ClassNotFoundException("android.os.ServiceManager"); },
                ignored -> null, ignored -> null) == null,
                "absent ServiceManager class on host JVM resolves to direct");
        boolean initFailed = false;
        try {
            PhoneNetwork.readAndroidProxy(() -> { throw new ExceptionInInitializerError("ServiceManager init"); },
                    ignored -> null, ignored -> null);
        } catch (IOException expected) { initFailed = true; }
        check(initFailed, "ServiceManager LinkageError throws IOException instead of direct");
        check(PhoneNetwork.readAndroidProxy(() -> Object.class, ignored -> new Object(), ignored -> null) == null,
                "explicit null Android ProxyInfo resolves to direct");
        check(PhoneNetwork.readAndroidProxy(() -> Object.class, ignored -> new Object(),
                ignored -> new FakeAndroidProxyInfo(null, -1)) == null,
                "PAC Android ProxyInfo without host:port resolves to direct");
        check("http://10.0.2.2:8888".equals(
                PhoneNetwork.readAndroidProxy(() -> Object.class, ignored -> new Object(),
                        ignored -> new FakeAndroidProxyInfo("10.0.2.2", 8888))),
                "valid Android ProxyInfo resolves to proxy URL");
        boolean nullBinderFailed = false;
        try { PhoneNetwork.readAndroidProxy(() -> Object.class, ignored -> null, ignored -> null); }
        catch (IOException expected) { nullBinderFailed = true; }
        check(nullBinderFailed, "missing Android connectivity binder throws IOException");
        boolean queryFailed = false;
        try {
            PhoneNetwork.readAndroidProxy(() -> Object.class, ignored -> new Object(),
                    ignored -> { throw new SecurityException("denied"); });
        } catch (IOException expected) { queryFailed = true; }
        check(queryFailed, "Android connectivity lookup failure throws IOException instead of direct");
    }

    public static final class FakeAndroidProxyInfo {
        private final String host;
        private final int port;
        FakeAndroidProxyInfo(String host, int port) { this.host = host; this.port = port; }
        public String getHost() { return host; }
        public int getPort() { return port; }
    }

    private static JSONObject callRodinWithCredentials(TakuServices services, FakeGateway gateway,
            JSONObject input, String id, String uuid, Object key) throws Exception {
        JSONObject request = new JSONObject(input.toString()).put("requestId", "req-rodin-" + id);
        TakuServices.PreparedCall prepared = services.prepareCall(request, true, () -> false);
        gateway.customRodinRawBody = new JSONObject().put("uuid", uuid)
                .put("jobs", new JSONObject().put("subscription_key", key)).toString();
        try {
            return services.control(request.put("confirmed", true)
                    .put("pin", prepared.pin).put("stageId", prepared.stageId));
        } finally {
            gateway.customRodinRawBody = null;
        }
    }

    private static void testRodinCredentials(TakuServices services, FakeGateway gateway, JSONObject input) throws Exception {
        String uuid = "23c4809b-4a6e-4313-842e-85b1c11f41c6";
        JSONObject status = new JSONObject().put("action", "call").put("service", "hyper3d")
                .put("method", "POST").put("path", "/status");
        for (int length : List.of(512, 4096)) {
            String key = "aB9+/_-=".repeat(length / 8);
            JSONObject rodin = callRodinWithCredentials(services, gateway, input, "key-" + length, uuid, key);
            String returned = rodin.getJSONObject("data").getJSONObject("jobs").getString("subscription_key");
            check(rodin.getInt("status") == 201 && key.equals(returned), "/rodin preserves " + length + "-char key");
            JSONObject poll = services.control(status.put("body", new JSONObject().put("subscription_key", returned)));
            byte[] sent = gateway.last("/service/hyper3d/status").body;
            check(poll.getInt("status") == 201
                    && key.equals(new JSONObject(new String(sent, StandardCharsets.UTF_8)).getString("subscription_key")),
                    "/status sends the unmodified " + length + "-char key");
        }

        String secret = "private-key-marker";
        record BadUuid(String id, String value, String reason) {}
        for (BadUuid bad : List.of(
                new BadUuid("missing-uuid", null, "missing"),
                new BadUuid("257-uuid", "a".repeat(257), "invalid"),
                new BadUuid("ctrl-uuid", "\u0000job\n", "invalid"))) {
            TakuServices.Failure failure = expectFailure(
                    () -> callRodinWithCredentials(services, gateway, input, bad.id(), bad.value(), secret),
                    "PAID_SAVE_FAILED", bad.id());
            check(failure.getMessage().contains("uuid is " + bad.reason()) && !failure.getMessage().contains(secret),
                    "/rodin reports only the UUID error for " + bad.id());
        }

        record BadKey(String id, Object value, String reason) {}
        for (BadKey bad : List.of(
                new BadKey("missing-key", null, "is missing"),
                new BadKey("null-key", JSONObject.NULL, "is missing"),
                new BadKey("non-string-key", new JSONArray().put(secret), "must be a string"),
                new BadKey("empty-key", "", "is empty"),
                new BadKey("long-key", secret + "x".repeat(4097 - secret.length()), "has 4097 characters, maximum 4096"),
                new BadKey("blank-key", "  ", "contains whitespace"),
                new BadKey("padded-key", " " + secret + " ", "contains whitespace"),
                new BadKey("space-key", secret + "\u00a0x", "contains whitespace"),
                new BadKey("nul-key", secret + "\u0000", "contains a control character"),
                new BadKey("control-key", secret + "\u0085x", "contains a control character"))) {
            TakuServices.Failure rodin = expectFailure(
                    () -> callRodinWithCredentials(services, gateway, input, bad.id(), uuid, bad.value()),
                    "PAID_SAVE_FAILED", "/rodin " + bad.id());
            check(rodin.getMessage().contains("jobs.subscription_key " + bad.reason())
                    && !rodin.getMessage().contains(secret), "/rodin gives a safe diagnosis for " + bad.id());
            TakuServices.Failure poll = expectFailure(() -> services.prepareCall(
                    status.put("body", new JSONObject().put("subscription_key", bad.value()))),
                    "INVALID_ARGUMENT", "/status " + bad.id());
            check(!poll.getMessage().contains(secret), "/status does not echo " + bad.id());
        }
        JSONObject receipt = services.control(new JSONObject().put("action", "receipts")
                .put("requestId", "req-rodin-long-key")).getJSONArray("receipts").getJSONObject(0);
        check("save_failed".equals(receipt.getString("state")) && uuid.equals(receipt.getString("taskUuid"))
                && !receipt.toString().contains(secret), "a rejected key leaves only the recoverable task UUID in the receipt");
    }

    public static void main(String[] args) throws Exception {
        Path tempRoot = Files.createTempDirectory("taku-services-test-").toRealPath();
        Path allowedDir = Files.createDirectories(tempRoot.resolve("work"));
        Path outsideDir = Files.createDirectories(tempRoot.resolve("outside"));
        Path stagingDir = Files.createDirectories(tempRoot.resolve("broker-stage"));
        String jwt1 = fakeJwt("user-sub-1", "jacky@taku.ai");
        String jwt2 = fakeJwt("user-sub-1", "jacky@taku.ai") + "2";
        String jwtOtherAccount = fakeJwt("user-sub-2", "other@taku.ai");
        String jwtNoSub = fakeJwt(null, "nosub@taku.ai");
        String jwtNullSub = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"HS256\"}".getBytes(StandardCharsets.UTF_8))
                + "." + Base64.getUrlEncoder().withoutPadding().encodeToString("{\"sub\":null}".getBytes(StandardCharsets.UTF_8)) + ".sig";
        String jwtNumSub = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"HS256\"}".getBytes(StandardCharsets.UTF_8))
                + "." + Base64.getUrlEncoder().withoutPadding().encodeToString("{\"sub\":12345}".getBytes(StandardCharsets.UTF_8)) + ".sig";

        // Seed an orphaned staging dir before constructing TakuServices to verify startup cleanup.
        Path orphanDir = Files.createDirectories(stagingDir.resolve("orphan-from-prev-boot"));
        Files.writeString(orphanDir.resolve("upload_0.bin"), "stale");

        FakeGateway gateway = new FakeGateway(jwt1);
        AtomicReference<String> currentToken = new AtomicReference<>(jwt1);
        AtomicReference<String> refreshTargetToken = new AtomicReference<>(jwt2);
        AtomicInteger refreshCalls = new AtomicInteger();
        AtomicInteger tokenFetches = new AtomicInteger();
        AtomicInteger lastTokenTimeoutMs = new AtomicInteger(-1);

        TakuProxyRelay.TokenSupplier supplier = new TakuProxyRelay.TokenSupplier() {
            @Override
            public TakuProxyRelay.TokenResult getAccessToken(boolean forceRefresh) {
                return getAccessToken(forceRefresh, TakuProxyRelay.TOKEN_TIMEOUT_MS);
            }

            @Override
            public TakuProxyRelay.TokenResult getAccessToken(boolean forceRefresh, int timeoutMs) {
                lastTokenTimeoutMs.set(timeoutMs);
                tokenFetches.incrementAndGet();
                if (forceRefresh) {
                    refreshCalls.incrementAndGet();
                    currentToken.set(refreshTargetToken.get());
                }
                String tok = currentToken.get();
                return tok == null
                        ? TakuProxyRelay.TokenResult.error("ERR_NOT_SIGNED_IN")
                        : TakuProxyRelay.TokenResult.ok(tok);
            }
        };

        TakuServices services = new TakuServices(
                gateway.base(),
                supplier,
                Collections.singletonList(allowedDir.toFile()),
                stagingDir.toFile(),
                true,
                InetAddress::getAllByName,
                null);
        check(!Files.exists(orphanDir), "startup cleans orphaned broker staging directories");

        try {
            // 1. Public catalog normalizes Go Proxy full paths & prioritizes matching endpoints (#12)
            currentToken.set(null);
            JSONObject h3dCatalog = services.control(new JSONObject().put("action", "catalog").put("query", "hyper3d"));
            check(h3dCatalog.getInt("total") == 1, "catalog filters hyper3d");
            JSONArray h3dEps = h3dCatalog.getJSONArray("services").getJSONObject(0).getJSONArray("endpoints");
            check("/rodin".equals(h3dEps.getJSONObject(0).getString("path"))
                    && "/status".equals(h3dEps.getJSONObject(1).getString("path")),
                    "catalog normalizes full /service/<id>/... paths to callable relative paths");

            JSONObject needleCatalog = services.control(new JSONObject().put("action", "catalog").put("query", "autocomplete"));
            JSONArray airbnbEps = needleCatalog.getJSONArray("services").getJSONObject(0).getJSONArray("endpoints");
            check("/autocomplete".equals(airbnbEps.getJSONObject(0).getString("path")),
                    "matching endpoint past index 12 is surfaced first instead of dropped");

            JSONObject docsIdx = services.control(new JSONObject().put("action", "docs"));
            check(docsIdx.getString("markdown").contains("hyper3d"), "docs index markdown loads");
            JSONObject h3dDocs = services.control(new JSONObject().put("action", "docs").put("service", "hyper3d"));
            check(h3dDocs.getString("markdown").contains("108 credits"), "hyper3d docs markdown loads");
            expectFailure(() -> services.control(new JSONObject().put("action", "docs").put("service", "missing")),
                    "SERVICE_NOT_FOUND", "unknown service docs");

            // 2. Signed-out & missing JWT sub rejected (#6)
            expectFailure(() -> services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/status")
                    .put("body", new JSONObject().put("subscription_key", "k"))),
                    "SIGN_IN_REQUIRED", "free call requires sign-in");
            currentToken.set(jwtNoSub);
            expectFailure(() -> services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("fields", new JSONObject().put("tier", "Gen-2.5-High"))),
                    "SIGN_IN_REQUIRED", "JWT missing sub claim rejected");
            currentToken.set(jwtNullSub);
            expectFailure(() -> services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("fields", new JSONObject().put("tier", "Gen-2.5-High"))),
                    "SIGN_IN_REQUIRED", "JWT with JSON null sub rejected");
            currentToken.set(jwtNumSub);
            expectFailure(() -> services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("fields", new JSONObject().put("tier", "Gen-2.5-High"))),
                    "SIGN_IN_REQUIRED", "JWT with numeric sub rejected");
            currentToken.set(jwt1);

            // 3. Free /status strict schema + full-path round-trip (#2, #12)
            JSONObject statusRes = services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST")
                    .put("path", "/service/hyper3d/status")
                    .put("body", new JSONObject().put("subscription_key", "sub-key-99"))
                    .put("requestId", "req-status-1"));
            check(statusRes.getInt("status") == 201, "full-path free status accepted and normalized");
            check("Done".equals(statusRes.getJSONObject("data").getJSONArray("jobs").getJSONObject(0).getString("status")),
                    "free status returns job payload");
            expectFailure(() -> services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/service/other/status")
                    .put("body", new JSONObject().put("subscription_key", "k"))),
                    "INVALID_ARGUMENT", "mismatched /service/<other>/ prefix rejected");
            expectFailure(() -> services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/status")
                    .put("body", new JSONObject().put("subscription_key", "k").put("extra", 1))),
                    "INVALID_ARGUMENT", "free /status rejects extra JSON keys");
            expectFailure(() -> services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/status")
                    .put("body", new JSONObject().put("subscription_key", "k"))
                    .put("saveDir", allowedDir.resolve("bad").toString())),
                    "INVALID_ARGUMENT", "free /status rejects saveDir");
            expectFailure(() -> services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/status")
                    .put("fields", new JSONObject().put("subscription_key", "k"))),
                    "INVALID_ARGUMENT", "free /status rejects multipart fields");

            // 4. Free /download strict schema, signed URL protection, non-overwriting publish (#2, #5, #11)
            expectFailure(() -> services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/download")
                    .put("body", new JSONObject().put("task_uuid", "task-uuid-42"))),
                    "INVALID_ARGUMENT", "/download requires saveDir so signed URLs never leak");
            expectFailure(() -> services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/download")
                    .put("body", new JSONObject().put("task_uuid", "task-uuid-42"))
                    .put("saveTo", allowedDir.resolve("dump.json").toString())),
                    "UNSUPPORTED_PARAMETER", "saveTo rejected");

            Path downloadOut = allowedDir.resolve("3d/task-uuid-42");
            Files.createDirectories(downloadOut);
            Files.writeString(downloadOut.resolve("base_basic_pbr.glb"), "EXISTING-KEEP-ME");

            JSONObject dlRes = services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/download")
                    .put("body", new JSONObject().put("task_uuid", "task-uuid-42"))
                    .put("saveDir", downloadOut.toString()));
            check(!dlRes.toString().contains("supersecret123") && !dlRes.toString().contains("anothersecret456"),
                    "signed CDN URLs stripped from response");
            JSONArray saved = dlRes.getJSONArray("saved");
            check(saved.length() == 2, "both artifacts downloaded");
            check("EXISTING-KEEP-ME".equals(Files.readString(downloadOut.resolve("base_basic_pbr.glb"))),
                    "existing file on disk is NEVER overwritten");
            check("base_basic_pbr_1.glb".equals(saved.getJSONObject(0).getString("name")),
                    "colliding artifact atomically claimed _1 suffix");
            check(Arrays.equals(Files.readAllBytes(downloadOut.resolve("base_basic_pbr_1.glb")), gateway.glbBytes),
                    "new glb bytes written intact");
            check(Arrays.equals(Files.readAllBytes(downloadOut.resolve("preview.webp")), gateway.previewBytes),
                    "preview bytes written intact");

            // Truncated & invalid /download manifests fail closed without leaking signed URLs (#5)
            gateway.invalidDownloadManifest = true;
            TakuServices.Failure invMan = expectFailure(() -> services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/download")
                    .put("body", new JSONObject().put("task_uuid", "task-uuid-42"))
                    .put("saveDir", allowedDir.resolve("3d/inv").toString())),
                    "UPSTREAM_ERROR", "invalid /download manifest fails closed");
            check(!invMan.getMessage().contains("mustnotleak"), "invalid manifest error leaks no signed URL");
            gateway.invalidDownloadManifest = false;

            gateway.truncatedDownloadManifest = true;
            expectFailure(() -> services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/download")
                    .put("body", new JSONObject().put("task_uuid", "task-uuid-42"))
                    .put("saveDir", allowedDir.resolve("3d/trunc").toString())),
                    "UPSTREAM_ERROR", "truncated /download manifest fails closed");
            gateway.truncatedDownloadManifest = false;

            gateway.emptyDownloadList = true;
            JSONObject notReady = services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/download")
                    .put("body", new JSONObject().put("task_uuid", "task-uuid-42"))
                    .put("saveDir", allowedDir.resolve("3d/empty").toString()));
            check(notReady.getJSONArray("saved").length() == 0 && !notReady.getBoolean("ready"),
                    "empty /download list returns saved:[] ready:false");
            gateway.emptyDownloadList = false;

            // Strict /download manifest schema: {}, non-array list, missing url, >10 items MUST throw UPSTREAM_ERROR
            for (String badManifest : Arrays.asList(
                    "{}",
                    "{\"list\":\"bad\"}",
                    "{\"list\":[{\"name\":\"a.glb\"}]}",
                    "{\"list\":[{\"name\":\"a.glb\",\"url\":\"\"}]}",
                    "{\"list\":[" + "{\"url\":\"https://cdn.example/a\"},".repeat(10) + "{\"url\":\"https://cdn.example/b\"}]}")) {
                gateway.customDownloadManifest = badManifest;
                expectFailure(() -> services.control(new JSONObject()
                        .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/download")
                        .put("body", new JSONObject().put("task_uuid", "task-uuid-42"))
                        .put("saveDir", allowedDir.resolve("3d/strict-man").toString())),
                        "UPSTREAM_ERROR", "malformed /download manifest rejected: " + badManifest.substring(0, Math.min(30, badManifest.length())));
            }
            gateway.customDownloadManifest = null;

            // Raw binary response saved cleanly via unified saveDir (#15)
            Path audioDir = allowedDir.resolve("audio");
            TakuServices.PreparedCall audioPrep = services.prepareCall(new JSONObject()
                    .put("service", "audio").put("method", "POST").put("path", "/raw")
                    .put("saveDir", audioDir.toString()));
            JSONObject rawRes = services.control(new JSONObject()
                    .put("action", "call").put("service", "audio").put("method", "POST").put("path", "/raw")
                    .put("saveDir", audioDir.toString()).put("confirmed", true).put("pin", audioPrep.pin));
            JSONObject audioSaved = rawRes.getJSONArray("saved").getJSONObject(0);
            check("clip.mp3".equals(audioSaved.getString("name"))
                    && "MP3-RAW-BYTES-OK".equals(Files.readString(audioDir.resolve("clip.mp3"))),
                    "raw binary response saved via saveDir using Content-Disposition filename");

            // 5. Broker-exclusive upload staging + TOCTOU immunity (#3)
            Path samplePng = allowedDir.resolve("input.png");
            byte[] originalPng = new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3, 4, 5};
            byte[] tamperedSameLen = new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a, 9, 9, 9, 9, 9};
            Files.write(samplePng, originalPng);

            JSONObject rodinInput = new JSONObject()
                    .put("action", "call")
                    .put("service", "hyper3d")
                    .put("method", "POST")
                    .put("path", "/rodin")
                    .put("fields", new JSONObject()
                            .put("tier", "Gen-2.5-High")
                            .put("geometry_file_format", "glb")
                            .put("prompt", "A matte ceramic espresso cup\u202E"))
                    .put("files", new JSONArray()
                            .put(new JSONObject().put("field", "images").put("path", samplePng.toString())));

            // Unconfirmed paid call blocked BEFORE staging files or fetching tokens
            int fetchesBeforeUnconfirmed = tokenFetches.get();
            expectFailure(() -> services.control(new JSONObject(rodinInput.toString())),
                    "CONFIRMATION_REQUIRED", "unconfirmed paid call rejected");
            check(gateway.countPath("/service/hyper3d/rodin") == 0, "unconfirmed call made zero upstream requests");
            check(tokenFetches.get() == fetchesBeforeUnconfirmed, "unconfirmed paid call fetched zero tokens");
            check(Files.list(stagingDir).findAny().isEmpty(), "unconfirmed paid call staged zero files");

            // Retain broker-exclusive stage, then mutate source file in workspace with SAME length
            JSONObject rodinStagedInput = new JSONObject(rodinInput.toString()).put("requestId", "req-rodin-staged");
            TakuServices.PreparedCall stagedPrep = services.prepareCall(rodinStagedInput, true, () -> false);
            check(!stagedPrep.stageId.isEmpty(), "prepareCall retained broker stageId");
            check(Files.exists(stagingDir.resolve(stagedPrep.stageId)), "broker staging folder created");

            // Card shows full source path, contentType, full 64-char hash, explicit requestId, and escapes bidi override (#7, R3 #5, R4 #10)
            JSONObject card = PhoneConfirmation.validate(PhoneConfirmation.Origin.TAKU_SERVICE, TakuServiceTools.card(stagedPrep));
            check(card.toString().contains(samplePng.toString()), "card shows real canonical source path");
            check(card.toString().contains("sha256:" + stagedPrep.files.get(0).sha256)
                    && stagedPrep.files.get(0).sha256.length() == 64, "card shows full 64-char SHA-256 digest");
            check(card.toString().contains(originalPng.length + " B"), "card shows exact byte length");
            check(card.toString().contains("Request ID") && card.toString().contains("req-rodin-staged"),
                    "card displays explicit requestId");
            check(!card.toString().contains("\u202E"), "card escapes bidi override");

            // The Hyper3D case's seven details (five fields, the image, the save folder) each keep a row of their own.
            Path tempuraDir = Files.createDirectories(allowedDir.resolve("3d/tempura"));
            TakuServices.PreparedCall casePrep = services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("fields", new JSONObject().put("tier", "Gen-2.5-High").put("geometry_file_format", "glb")
                            .put("material", "PBR").put("mesh_mode", "Raw").put("prompt", "A tempura-shaped plush character"))
                    .put("files", new JSONArray().put(new JSONObject().put("field", "images").put("path", samplePng.toString())))
                    .put("saveDir", tempuraDir.toString()), true, () -> false);
            JSONArray caseRows = PhoneConfirmation.validate(PhoneConfirmation.Origin.TAKU_SERVICE, TakuServiceTools.card(casePrep)).getJSONArray("fields");
            List<String> caseLabels = new ArrayList<>();
            for (int i = 0; i < caseRows.length(); i++) caseLabels.add(caseRows.getJSONObject(i).getString("label"));
            check(caseLabels.size() == 10 && caseLabels.subList(0, 3).equals(List.of("Estimated cost", "Endpoint", "Account"))
                    && caseRows.getJSONObject(2).getString("value").equals("jacky@taku.ai")
                    && caseLabels.containsAll(List.of("Field.tier", "Field.geometry_file_format", "Field.material",
                            "Field.mesh_mode", "Field.prompt", "Files", "Save to"))
                    && !caseLabels.contains("Other details"),
                    "the paying account and seven request details each have their own card row: " + caseLabels);
            // The collapsed card's glance and estimate come from the same prepared call.
            JSONObject caseGlance = TakuServiceTools.glance(casePrep);
            check(caseGlance.getString("service").equals("Hyper3D") && caseGlance.getString("tier").equals("Gen-2.5-High")
                    && caseGlance.getString("effects").equals("Uploads 1 image · Saves to this phone"),
                    "glance names the service, tier, upload count and local save: " + caseGlance);
            JSONObject caseEstimate = caseGlance.getJSONObject("estimate");
            check(caseEstimate.getString("label").equals("Estimated cost") && caseEstimate.getString("credits").equals("108 credits")
                    && caseEstimate.getString("usd").equals("~$0.30"), "standard Gen-2.5-High Rodin estimates 108 credits (~$0.30)");
            check(caseRows.getJSONObject(0).getString("value").equals("108 credits (~$0.30)")
                    && caseRows.getJSONObject(0).getString("style").equals("notice"), "the card's notice row states the same estimate");
            services.releaseStage(casePrep.stageId);

            // The paying account keeps a full row of its own beside the longest endpoint, through the bottom surface.
            String longEmail = "billing." + "a".repeat(280) + "@taku.ai";
            String longEndpoint = "/rodin-" + "x".repeat(193);
            currentToken.set(fakeJwt("user-sub-1", longEmail));
            TakuServices.PreparedCall longAccountPrep = services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", longEndpoint)
                    .put("fields", new JSONObject().put("prompt", "lamp")));
            JSONObject longAccountCard = PhoneConfirmation.validate(PhoneConfirmation.Origin.TAKU_SERVICE, TakuServiceTools.card(longAccountPrep));
            check(longEndpoint.length() == 200 && !longAccountCard.getString("summary").contains(longEmail),
                    "the capped summary no longer carries the account");
            PendingCardProjection projection = PendingCardProjection.of("phone/confirmAction", new JSONObject()
                    .put("threadId", "thread-long-account").put("takuService", new JSONObject().put("confirmedByBroker", true))
                    .put("arguments", longAccountCard), Locale.ENGLISH);
            SurfaceSpec longAccountSurface = projection.surface("ask-long-account", 1);
            check(longAccountSurface.blocks().stream().anyMatch(block -> block.label().equals("Account") && block.text().equals(longEmail))
                    && longAccountSurface.blocks().stream().anyMatch(block -> block.text().equals("POST /service/hyper3d" + longEndpoint)),
                    "the bottom surface shows the full paying account and the full endpoint");
            check(longAccountSurface.actions().get(0).id().equals("answer-0")
                    && projection.response("answer-0", 1, 1).getString("decision").equals("confirm"),
                    "a card showing the whole account can be confirmed");

            // An account too long for the rows the request leaves is refused before any card, as an oversized request is.
            String prompt21Rows = "a".repeat(10_400); // quoted, 10,402 characters: 21 rows of 500
            JSONObject fullRequest = new JSONObject().put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("fields", new JSONObject().put("prompt", prompt21Rows));
            currentToken.set(jwt1);
            check(PhoneConfirmation.validate(PhoneConfirmation.Origin.TAKU_SERVICE, TakuServiceTools.card(services.prepareCall(fullRequest)))
                    .getJSONArray("fields").length() == 24, "a one-row account and a 21-row prompt fill the 24-row card");
            currentToken.set(fakeJwt("user-sub-1", "b".repeat(600) + "@taku.ai"));
            TakuServices.PreparedCall twoRowAccount = services.prepareCall(fullRequest);
            expectFailure(() -> TakuServiceTools.card(twoRowAccount), "TOO_LARGE_TO_CONFIRM",
                    "an account needing a second row counts against the same budget");
            currentToken.set(jwt1);

            // The glance names uploads by their staged bytes: an image name or a declared image type is not an image.
            JSONObject realPng = new JSONObject().put("field", "images").put("path", samplePng.toString());
            JSONObject namedPng = new JSONObject().put("field", "images")
                    .put("path", Files.write(allowedDir.resolve("photo.png"), "not a picture".getBytes(StandardCharsets.UTF_8)).toString());
            JSONObject declaredJpeg = new JSONObject().put("field", "images").put("contentType", "image/jpeg")
                    .put("path", Files.write(allowedDir.resolve("notes.txt"), "plain text".getBytes(StandardCharsets.UTF_8)).toString());
            JSONObject unnamedJpeg = new JSONObject().put("field", "images")
                    .put("path", Files.write(allowedDir.resolve("scan.bin"), new byte[]{(byte) 0xff, (byte) 0xd8, (byte) 0xff, (byte) 0xe0, 0, 16}).toString());
            JSONObject unnamedWebp = new JSONObject().put("field", "images")
                    .put("path", Files.write(allowedDir.resolve("frame.dat"), new byte[]{'R', 'I', 'F', 'F', 8, 0, 0, 0, 'W', 'E', 'B', 'P', 'V', 'P', '8', ' '}).toString());
            Object[][] uploads = {
                    {new JSONArray().put(namedPng), "Uploads 1 file"},
                    {new JSONArray().put(declaredJpeg), "Uploads 1 file"},
                    {new JSONArray().put(realPng).put(namedPng), "Uploads 2 files"},
                    {new JSONArray().put(unnamedJpeg).put(unnamedWebp), "Uploads 2 images"}};
            for (Object[] upload : uploads) {
                TakuServices.PreparedCall uploadPrep = services.prepareCall(new JSONObject()
                        .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                        .put("fields", new JSONObject().put("prompt", "lamp")).put("files", upload[0]), true, () -> false);
                String effects = TakuServiceTools.glance(uploadPrep).getString("effects");
                services.releaseStage(uploadPrep.stageId);
                check(effects.equals(upload[1]), "upload noun follows the staged bytes: " + effects + " for " + upload[0]);
            }

            TakuServices.PreparedCall textOnly = services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("fields", new JSONObject().put("prompt", "A tempura plush")));
            JSONObject textGlance = TakuServiceTools.glance(textOnly);
            check(textGlance.getString("tier").isEmpty() && textGlance.getString("effects").isEmpty()
                    && textGlance.getJSONObject("estimate").getString("credits").equals("Billed in Taku credits")
                    && textGlance.getJSONObject("estimate").getString("usd").isEmpty(),
                    "Rodin without the standard tier has no tier, no effects and no number in its estimate");
            for (JSONObject nonstandard : new JSONObject[]{
                    new JSONObject().put("tier", "Gen-2").put("prompt", "lamp"),
                    new JSONObject().put("tier", "Gen-2.5-High").put("addons", "HighPack").put("prompt", "lamp")}) {
                TakuServices.PreparedCall prep = services.prepareCall(new JSONObject()
                        .put("service", "hyper3d").put("method", "POST").put("path", "/rodin").put("fields", nonstandard));
                check(prep.estimate().credits().equals("Billed in Taku credits") && prep.estimate().usd().isEmpty(),
                        "other tiers and add-ons are billed without a number: " + nonstandard);
            }
            TakuServices.PreparedCall freeStatus = services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/status")
                    .put("body", new JSONObject().put("subscription_key", "sk-1")));
            check(freeStatus.estimate().credits().equals("Free (0 credits)") && freeStatus.estimate().usd().isEmpty()
                    && TakuServiceTools.card(freeStatus).getJSONArray("fields").getJSONObject(0).getString("value").equals("Free (0 credits)"),
                    "free endpoints are Free (0 credits)");

            // Mutating/injecting requestId after confirmation MUST fail with STALE_CONFIRMATION (R4 #10)
            expectFailure(() -> services.control(new JSONObject(rodinStagedInput.toString())
                    .put("requestId", "req-forged-different")
                    .put("confirmed", true)
                    .put("pin", stagedPrep.pin)),
                    "STALE_CONFIRMATION", "altered requestId invalidates confirmation pin");

            Files.write(samplePng, tamperedSameLen); // worker tampers with workspace file after confirm!

            // Confirmed execution with stageId STILL uploads original immutable staged bytes!
            JSONObject stagedRes = services.control(new JSONObject(rodinStagedInput.toString())
                    .put("confirmed", true)
                    .put("pin", stagedPrep.pin)
                    .put("stageId", stagedPrep.stageId));
            check(stagedRes.getInt("status") == 201, "confirmed staged rodin returns 201");
            RecordedRequest stagedReq = gateway.last("/service/hyper3d/rodin");
            check(containsSubarray(stagedReq.body, originalPng), "uploaded bytes match confirmed immutable snapshot");
            check(!containsSubarray(stagedReq.body, tamperedSameLen), "mutated workspace bytes never transmitted");
            check(!Files.exists(stagingDir.resolve(stagedPrep.stageId)), "broker staging directory cleaned up after execution");

            // Reusing consumed stageId fails with STALE_CONFIRMATION
            expectFailure(() -> services.control(new JSONObject(rodinInput.toString())
                    .put("confirmed", true).put("pin", stagedPrep.pin).put("stageId", stagedPrep.stageId)),
                    "STALE_CONFIRMATION", "reusing consumed stageId rejected");

            // Direct execution WITHOUT stageId after source mutation rejects with STALE_CONFIRMATION
            expectFailure(() -> services.control(new JSONObject(rodinInput.toString())
                    .put("confirmed", true).put("pin", stagedPrep.pin)),
                    "STALE_CONFIRMATION", "un-staged source mutation invalidates pin");

            // Restore samplePng for subsequent tests
            Files.write(samplePng, originalPng);

            // 6. 401 gateway refresh (deterministic multipart boundary) vs upstream vendor 401 vs account switch (#6, #13)
            gateway.expectedToken = jwt2;
            currentToken.set(jwt1); // stale token, same account sub
            refreshTargetToken.set(jwt2);
            int refreshesBefore = refreshCalls.get();
            TakuServices.PreparedCall refreshPrep = services.prepareCall(rodinInput, true, () -> false);
            int reqsBeforeRefresh = gateway.requests.size();
            JSONObject refreshedRes = services.control(new JSONObject(rodinInput.toString())
                    .put("confirmed", true).put("pin", refreshPrep.pin).put("stageId", refreshPrep.stageId));
            check(refreshedRes.getInt("status") == 201, "gateway 401 triggers single refresh and succeeds");
            check(refreshCalls.get() == refreshesBefore + 1, "token refreshed once");
            RecordedRequest firstAttempt = gateway.requests.get(reqsBeforeRefresh);
            RecordedRequest retryAttempt = gateway.requests.get(reqsBeforeRefresh + 1);
            check(firstAttempt.contentType.equals(retryAttempt.contentType)
                    && Arrays.equals(firstAttempt.body, retryAttempt.body),
                    "401 retry preserves deterministic multipart boundary and identical body bytes");

            // Account switch during 401 refresh -> STALE_CONFIRMATION, NO retry sent (#6)
            gateway.expectedToken = jwtOtherAccount;
            currentToken.set(jwt1);
            refreshTargetToken.set(jwtOtherAccount);
            TakuServices.PreparedCall switchPrep = services.prepareCall(rodinInput, true, () -> false);
            int rodinBeforeSwitch = gateway.countPath("/service/hyper3d/rodin");
            expectFailure(() -> services.control(new JSONObject(rodinInput.toString())
                    .put("confirmed", true).put("pin", switchPrep.pin).put("stageId", switchPrep.stageId)),
                    "STALE_CONFIRMATION", "account switch during 401 refresh rejected");
            check(gateway.countPath("/service/hyper3d/rodin") == rodinBeforeSwitch + 1,
                    "account switch during refresh never sends retry");
            gateway.expectedToken = jwt2;
            currentToken.set(jwt2);
            refreshTargetToken.set(jwt2);

            // Exact 401 classifier checks (Android ART body-based classification)
            check(TakuServices.isGatewayAuthUnauthorized(null, "{\"error\":\"Unauthorized\"}"),
                    "exact worker userAuth 401 recognized");
            check(!TakuServices.isGatewayAuthUnauthorized(null, "{\"error\":\"invalid_api_key\"}"),
                    "upstream vendor 401 error payload rejected");
            check(!TakuServices.isGatewayAuthUnauthorized(null, "{\"error\":\"Unauthorized\",\"detail\":\"vendor\"}"),
                    "multi-field 401 payload rejected");
            check(!TakuServices.isGatewayAuthUnauthorized(null, ""),
                    "empty body without streaming fallback rejected");

            // Upstream vendor 401 must NOT refresh or retry, and must return UPSTREAM_ERROR (#13)
            gateway.rodinUpstream401 = true;
            int refreshesBeforeVendor401 = refreshCalls.get();
            int rodinBeforeVendor401 = gateway.countPath("/service/hyper3d/rodin");
            TakuServices.PreparedCall vendor401Prep = services.prepareCall(rodinInput);
            expectFailure(() -> services.control(new JSONObject(rodinInput.toString())
                    .put("confirmed", true).put("pin", vendor401Prep.pin)),
                    "UPSTREAM_ERROR", "upstream vendor 401 maps to UPSTREAM_ERROR");
            check(refreshCalls.get() == refreshesBeforeVendor401, "upstream 401 triggers ZERO JWT refreshes");
            check(gateway.countPath("/service/hyper3d/rodin") == rodinBeforeVendor401 + 1, "upstream 401 never retries");
            gateway.rodinUpstream401 = false;

            // HTTP 409 idempotency conflict (including request_already_started) -> REQUEST_CONFLICT; business 409 -> CONFLICT
            gateway.rodinStatus = 409;
            JSONObject r409In = new JSONObject(rodinInput.toString()).put("requestId", "req-409");
            expectFailure(() -> services.control(new JSONObject(r409In.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(r409In).pin)),
                    "REQUEST_CONFLICT", "HTTP 409 idempotency conflict maps to REQUEST_CONFLICT");
            gateway.rodinAlreadyStarted409 = true;
            JSONObject r409StartIn = new JSONObject(rodinInput.toString()).put("requestId", "req-409-started");
            expectFailure(() -> services.control(new JSONObject(r409StartIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(r409StartIn).pin)),
                    "REQUEST_CONFLICT", "HTTP 409 request_already_started maps to REQUEST_CONFLICT");
            gateway.rodinAlreadyStarted409 = false;
            gateway.rodinBusiness409 = true;
            JSONObject r409BizIn = new JSONObject(rodinInput.toString()).put("requestId", "req-409-biz");
            expectFailure(() -> services.control(new JSONObject(r409BizIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(r409BizIn).pin)),
                    "CONFLICT", "HTTP 409 business conflict maps to CONFLICT");
            gateway.rodinBusiness409 = false;

            // HTTP 402 -> INSUFFICIENT_CREDITS; 400 error scrubs ANY URL query BEFORE 300-char truncation
            gateway.rodinStatus = 402;
            expectFailure(() -> services.control(new JSONObject(rodinInput.toString())
                    .put("confirmed", true).put("pin", vendor401Prep.pin)),
                    "INSUFFICIENT_CREDITS", "HTTP 402 maps to INSUFFICIENT_CREDITS");
            gateway.rodinStatus = 400;
            TakuServices.Failure badReq = expectFailure(() -> services.control(new JSONObject(rodinInput.toString())
                    .put("confirmed", true).put("pin", vendor401Prep.pin)),
                    "BAD_REQUEST", "HTTP 400 maps to BAD_REQUEST");
            check(!badReq.getMessage().contains("shortSecret777") && !badReq.getMessage().contains("exp=999"),
                    "error messages redact arbitrary query params on any URL");
            gateway.rodinLongError = true;
            TakuServices.Failure longBadReq = expectFailure(() -> services.control(new JSONObject(rodinInput.toString())
                    .put("confirmed", true).put("pin", vendor401Prep.pin)),
                    "BAD_REQUEST", "long HTTP 400 maps to BAD_REQUEST");
            check(!longBadReq.getMessage().contains("lateSecret999") && !longBadReq.getMessage().contains("hmac=abc"),
                    "URL query redaction runs BEFORE 300-char truncation");
            gateway.rodinLongError = false;
            gateway.rodinStatus = 201;

            // Paid POST /rodin dropped socket & 502 -> OUTCOME_UNKNOWN with single upstream hit + receipt
            gateway.dropRodin = true;
            int rodinBeforeDrop = gateway.countPath("/service/hyper3d/rodin");
            JSONObject rDropIn = new JSONObject(rodinInput.toString()).put("requestId", "req-rodin-drop");
            TakuServices.Failure rodinDropFail = expectFailure(() -> services.control(new JSONObject(rDropIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(rDropIn).pin)),
                    "OUTCOME_UNKNOWN", "paid POST dropped socket maps to OUTCOME_UNKNOWN");
            check(rodinDropFail.getMessage().contains("req-rodin-drop"), "paid POST drop includes requestId");
            check(gateway.countPath("/service/hyper3d/rodin") == rodinBeforeDrop + 1, "paid POST drop never retries");
            gateway.dropRodin = false;

            gateway.rodinStatus = 502;
            int rodinBefore502 = gateway.countPath("/service/hyper3d/rodin");
            JSONObject r502In = new JSONObject(rodinInput.toString()).put("requestId", "req-rodin-502");
            expectFailure(() -> services.control(new JSONObject(r502In.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(r502In).pin)),
                    "OUTCOME_UNKNOWN", "paid POST 502 maps to OUTCOME_UNKNOWN");
            check(gateway.countPath("/service/hyper3d/rodin") == rodinBefore502 + 1, "paid POST 502 never retries");
            gateway.rodinStatus = 201;

            // Paid POST HTTP 200 binary save failure -> PAID_SAVE_FAILED, zero partial files, recorded in receipts
            Path dropAudioDir = allowedDir.resolve("audio-drop");
            JSONObject dropAudioIn = new JSONObject()
                    .put("action", "call").put("service", "audio").put("method", "POST").put("path", "/raw")
                    .put("saveDir", dropAudioDir.toString()).put("requestId", "req-audio-save-fail");
            TakuServices.PreparedCall dropAudioPrep = services.prepareCall(dropAudioIn);
            gateway.dropAudioMidStream = true;
            int audioBeforeDrop = gateway.countPath("/service/audio/raw");
            TakuServices.Failure paidSaveFail = expectFailure(() -> services.control(new JSONObject(dropAudioIn.toString())
                    .put("confirmed", true).put("pin", dropAudioPrep.pin)),
                    "PAID_SAVE_FAILED", "post-200 paid binary drop returns PAID_SAVE_FAILED");
            check(paidSaveFail.getMessage().contains("req-audio-save-fail") && paidSaveFail.getMessage().contains("200"),
                    "PAID_SAVE_FAILED carries requestId and HTTP status");
            check(gateway.countPath("/service/audio/raw") == audioBeforeDrop + 1, "PAID_SAVE_FAILED never retries");
            check(!Files.exists(dropAudioDir) || Files.list(dropAudioDir).findAny().isEmpty(),
                    "failed paid binary save leaves ZERO partial files on disk");
            gateway.dropAudioMidStream = false;

            // Durable broker-local paid receipts survive restart and stay scoped by account sub
            JSONObject receiptsNow = services.control(new JSONObject().put("action", "receipts"));
            check(receiptsNow.toString().contains("req-rodin-staged")
                    && receiptsNow.toString().contains("req-rodin-drop")
                    && receiptsNow.toString().contains("req-audio-save-fail")
                    && receiptsNow.toString().contains("task-uuid-42"),
                    "broker records durable paid receipts with states and taskUuid");
            JSONObject filteredReceipt = TakuServiceTools.run(services, "list_receipts",
                    new JSONObject().put("request_id", "req-audio-save-fail"), false, "", () -> false);
            check(filteredReceipt.getJSONArray("receipts").length() == 1
                    && "save_failed".equals(filteredReceipt.getJSONArray("receipts").getJSONObject(0).getString("state")),
                    "list_receipts filters by request_id");
            // Duplicate requestId MUST NOT overwrite prior succeeded receipt, and cross-account reuse stays isolated (R3 #2)
            gateway.rodinStatus = 409;
            gateway.rodinAlreadyStarted409 = true;
            TakuServices.PreparedCall dupPrep = services.prepareCall(rodinStagedInput);
            expectFailure(() -> services.control(new JSONObject(rodinStagedInput.toString())
                    .put("confirmed", true).put("pin", dupPrep.pin)),
                    "REQUEST_CONFLICT", "duplicate submission of succeeded requestId gets REQUEST_CONFLICT");
            gateway.rodinAlreadyStarted409 = false;
            gateway.rodinStatus = 201;
            JSONObject preservedAfterDup = services.control(new JSONObject().put("action", "receipts").put("requestId", "req-rodin-staged"));
            JSONObject preservedRec = preservedAfterDup.getJSONArray("receipts").getJSONObject(0);
            check("succeeded".equals(preservedRec.getString("state"))
                    && "task-uuid-42".equals(preservedRec.getString("taskUuid"))
                    && preservedRec.getInt("duplicateAttempts") == 1
                    && "REQUEST_CONFLICT".equals(preservedRec.getString("lastDuplicateError")),
                    "duplicate requestId preserves original succeeded state and taskUuid");

            // Account 2 reusing the exact same requestId does NOT clobber Account 1's receipt
            currentToken.set(jwtOtherAccount);
            gateway.expectedToken = jwtOtherAccount;
            TakuServices.PreparedCall acct2Prep = services.prepareCall(rodinStagedInput);
            gateway.rodinStatus = 502;
            expectFailure(() -> services.control(new JSONObject(rodinStagedInput.toString())
                    .put("confirmed", true).put("pin", acct2Prep.pin)),
                    "OUTCOME_UNKNOWN", "account 2 paid call with same requestId fails independently");
            gateway.rodinStatus = 201;
            JSONObject acct2Receipts = services.control(new JSONObject().put("action", "receipts").put("requestId", "req-rodin-staged"));
            check(acct2Receipts.getJSONArray("receipts").length() == 1
                    && "outcome_unknown".equals(acct2Receipts.getJSONArray("receipts").getJSONObject(0).getString("state")),
                    "account 2 has its own receipt for req-rodin-staged");
            currentToken.set(jwt2);
            gateway.expectedToken = jwt2;
            TakuServices restarted = new TakuServices(
                    gateway.base(), supplier, Collections.singletonList(allowedDir.toFile()),
                    stagingDir.toFile(), true, InetAddress::getAllByName, null);
            JSONObject acct1AfterRestart = restarted.control(new JSONObject().put("action", "receipts").put("requestId", "req-rodin-staged"));
            check(acct1AfterRestart.getJSONArray("receipts").length() == 1
                    && "succeeded".equals(acct1AfterRestart.getJSONArray("receipts").getJSONObject(0).getString("state"))
                    && "task-uuid-42".equals(acct1AfterRestart.getJSONArray("receipts").getJSONObject(0).getString("taskUuid")),
                    "account 1 receipt survives duplicate submission, cross-account collision, and restart");
            currentToken.set(jwtOtherAccount);
            JSONObject acct2AfterRestart = restarted.control(new JSONObject().put("action", "receipts").put("requestId", "req-rodin-staged"));
            check(acct2AfterRestart.getJSONArray("receipts").length() == 1
                    && "outcome_unknown".equals(acct2AfterRestart.getJSONArray("receipts").getJSONObject(0).getString("state")),
                    "account 2 receipt survives restart independently");
            currentToken.set(jwt2);

            // Crash-leftover 'transmitted' receipt on disk is promoted to 'outcome_unknown' on restart
            // and CANNOT be downgraded to 'failed' by a subsequent 409 request_already_started (R4 #2)
            Path crashParent = Files.createDirectories(tempRoot.resolve("crash-receipts"));
            Path crashStage = Files.createDirectories(crashParent.resolve("stage"));
            Files.writeString(crashParent.resolve("service-receipts.json"), new JSONArray()
                    .put(new JSONObject()
                            .put("requestId", "req-crashed-inflight")
                            .put("accountSub", "user-sub-1")
                            .put("service", "hyper3d")
                            .put("method", "POST")
                            .put("path", "/rodin")
                            .put("state", "transmitted")
                            .put("updatedAtMs", System.currentTimeMillis()))
                    .toString());
            TakuServices afterCrash = new TakuServices(
                    gateway.base(), supplier, Collections.singletonList(allowedDir.toFile()),
                    crashStage.toFile(), true, InetAddress::getAllByName, null);
            JSONObject promotedList = afterCrash.control(new JSONObject().put("action", "receipts").put("requestId", "req-crashed-inflight"));
            check("outcome_unknown".equals(promotedList.getJSONArray("receipts").getJSONObject(0).getString("state")),
                    "restarted broker promotes leftover transmitted receipt to outcome_unknown");
            gateway.rodinStatus = 409;
            gateway.rodinAlreadyStarted409 = true;
            JSONObject crashRetryIn = new JSONObject(rodinInput.toString()).put("requestId", "req-crashed-inflight");
            expectFailure(() -> afterCrash.control(new JSONObject(crashRetryIn.toString())
                    .put("confirmed", true).put("pin", afterCrash.prepareCall(crashRetryIn).pin)),
                    "REQUEST_CONFLICT", "retrying crashed requestId returns REQUEST_CONFLICT");
            gateway.rodinAlreadyStarted409 = false;
            gateway.rodinStatus = 201;
            JSONObject afterCrashRetry = afterCrash.control(new JSONObject().put("action", "receipts").put("requestId", "req-crashed-inflight"))
                    .getJSONArray("receipts").getJSONObject(0);
            check("outcome_unknown".equals(afterCrashRetry.getString("state"))
                    && "REQUEST_CONFLICT".equals(afterCrashRetry.getString("lastDuplicateError")),
                    "409 retry after crash NEVER downgrades promoted outcome_unknown receipt to failed");

            // Huge upstream uuid (>200 KiB) & signed-URL uuid fail Rodin credential validation & are omitted from receipts (R4 #6, R5 #6, R8 #2)
            gateway.hugeRodinUuid = true;
            JSONObject hugeUuidIn = new JSONObject(rodinInput.toString()).put("requestId", "req-huge-uuid");
            expectFailure(() -> services.control(new JSONObject(hugeUuidIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(hugeUuidIn).pin)),
                    "PAID_SAVE_FAILED", "oversized Rodin uuid fails credential validation with PAID_SAVE_FAILED");
            gateway.hugeRodinUuid = false;
            JSONObject hugeRec = new TakuServices(
                    gateway.base(), supplier, Collections.singletonList(allowedDir.toFile()),
                    stagingDir.toFile(), true, InetAddress::getAllByName, null)
                    .control(new JSONObject().put("action", "receipts").put("requestId", "req-huge-uuid"))
                    .getJSONArray("receipts").getJSONObject(0);
            check("save_failed".equals(hugeRec.getString("state")) && !hugeRec.has("taskUuid"),
                    "oversized Rodin taskUuid records save_failed without taskUuid and journal survives restart");

            gateway.customRodinUuid = "https://cdn.example/job?sig=uuidSecret888&token=xyz";
            JSONObject urlUuidIn = new JSONObject(rodinInput.toString()).put("requestId", "req-url-uuid");
            expectFailure(() -> services.control(new JSONObject(urlUuidIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(urlUuidIn).pin)),
                    "PAID_SAVE_FAILED", "signed-URL Rodin uuid fails credential validation with PAID_SAVE_FAILED");
            gateway.customRodinUuid = null;
            JSONObject urlUuidList = services.control(new JSONObject().put("action", "receipts").put("requestId", "req-url-uuid"));
            JSONObject urlUuidRec = urlUuidList.getJSONArray("receipts").getJSONObject(0);
            check("save_failed".equals(urlUuidRec.getString("state"))
                    && !urlUuidRec.has("taskUuid")
                    && !urlUuidList.toString().contains("uuidSecret888"),
                    "signed-URL taskUuid records save_failed and is never stored or returned in receipts");
            String journalDiskText = Files.readString(stagingDir.getParent().resolve("service-receipts.json"));
            check(!journalDiskText.contains("uuidSecret888"),
                    "signed-URL taskUuid is never written to service-receipts.json");

            // Legacy disk receipt containing URL-like taskUuid is scrubbed on load & re-persisted (R5 #6)
            Path scrubParent = Files.createDirectories(tempRoot.resolve("scrub-receipts"));
            Path scrubStage = Files.createDirectories(scrubParent.resolve("stage"));
            Files.writeString(scrubParent.resolve("service-receipts.json"), new JSONArray()
                    .put(new JSONObject()
                            .put("requestId", "req-legacy-uuid")
                            .put("accountSub", "user-sub-1")
                            .put("service", "hyper3d")
                            .put("method", "POST")
                            .put("path", "/rodin")
                            .put("state", "succeeded")
                            .put("taskUuid", "https://cdn.example/legacy?sig=diskSecret999")
                            .put("updatedAtMs", System.currentTimeMillis()))
                    .toString());
            TakuServices scrubbedSvc = new TakuServices(
                    gateway.base(), supplier, Collections.singletonList(allowedDir.toFile()),
                    scrubStage.toFile(), true, InetAddress::getAllByName, null);
            JSONObject scrubbedList = scrubbedSvc.control(new JSONObject().put("action", "receipts").put("requestId", "req-legacy-uuid"));
            check(!scrubbedList.getJSONArray("receipts").getJSONObject(0).has("taskUuid")
                    && !scrubbedList.toString().contains("diskSecret999")
                    && !Files.readString(scrubParent.resolve("service-receipts.json")).contains("diskSecret999"),
                    "loadReceipts scrubs non-UUID/URL taskUuid on load and re-persists clean journal");

            // R5 #1: Concurrent duplicate paid requestId is rejected locally BEFORE any second network send
            CountDownLatch dupEntered = new CountDownLatch(1);
            CountDownLatch dupRelease = new CountDownLatch(1);
            gateway.holdRequestId = "req-concurrent-dup";
            gateway.holdEntered = dupEntered;
            gateway.holdRelease = dupRelease;
            JSONObject concIn = new JSONObject(rodinInput.toString()).put("requestId", "req-concurrent-dup");
            TakuServices.PreparedCall concPrep1 = services.prepareCall(concIn);
            TakuServices.PreparedCall concPrep2 = services.prepareCall(concIn);
            AtomicReference<JSONObject> concResult1 = new AtomicReference<>();
            AtomicReference<Throwable> concErr1 = new AtomicReference<>();
            Thread concThread1 = new Thread(() -> {
                try {
                    concResult1.set(services.control(new JSONObject(concIn.toString())
                            .put("confirmed", true).put("pin", concPrep1.pin)));
                } catch (Throwable t) {
                    concErr1.set(t);
                }
            });
            concThread1.start();
            check(dupEntered.await(5, TimeUnit.SECONDS), "first concurrent paid request reached gateway");
            int rodinBeforeConcDup = gateway.countPath("/service/hyper3d/rodin");
            expectFailure(() -> services.control(new JSONObject(concIn.toString())
                    .put("confirmed", true).put("pin", concPrep2.pin)),
                    "REQUEST_CONFLICT", "concurrent duplicate paid requestId rejected locally with REQUEST_CONFLICT");
            check(gateway.countPath("/service/hyper3d/rodin") == rodinBeforeConcDup,
                    "concurrent duplicate paid requestId sends ZERO extra upstream requests");
            dupRelease.countDown();
            concThread1.join(5000);
            gateway.holdRequestId = null;
            gateway.holdEntered = null;
            gateway.holdRelease = null;
            check(concErr1.get() == null && concResult1.get() != null,
                    "primary concurrent paid request completed cleanly: " + concErr1.get());
            JSONObject concRec = services.control(new JSONObject().put("action", "receipts").put("requestId", "req-concurrent-dup"))
                    .getJSONArray("receipts").getJSONObject(0);
            check("succeeded".equals(concRec.getString("state")) && "task-uuid-42".equals(concRec.getString("taskUuid")),
                    "primary concurrent paid receipt settles cleanly to succeeded");

            // R5 #3: Active in-flight paid receipt is protected from count eviction across 65+ completed paid calls
            Path pinParent = Files.createDirectories(tempRoot.resolve("pin-inflight"));
            Path pinStage = Files.createDirectories(pinParent.resolve("stage"));
            TakuServices pinSvc = new TakuServices(
                    gateway.base(), supplier, Collections.singletonList(allowedDir.toFile()),
                    pinStage.toFile(), true, InetAddress::getAllByName, null);
            CountDownLatch pinEntered = new CountDownLatch(1);
            CountDownLatch pinRelease = new CountDownLatch(1);
            gateway.holdRequestId = "req-inflight-pinned";
            gateway.holdEntered = pinEntered;
            gateway.holdRelease = pinRelease;
            JSONObject pinnedIn = new JSONObject(rodinInput.toString()).put("requestId", "req-inflight-pinned");
            TakuServices.PreparedCall pinnedPrep = pinSvc.prepareCall(pinnedIn);
            AtomicReference<Throwable> pinnedErr = new AtomicReference<>();
            Thread pinnedThread = new Thread(() -> {
                try {
                    pinSvc.control(new JSONObject(pinnedIn.toString())
                            .put("confirmed", true).put("pin", pinnedPrep.pin));
                } catch (Throwable t) {
                    pinnedErr.set(t);
                }
            });
            pinnedThread.start();
            check(pinEntered.await(5, TimeUnit.SECONDS), "pinned in-flight paid call reached gateway");
            for (int i = 0; i < 65; i++) {
                JSONObject fillIn = new JSONObject(rodinInput.toString()).put("requestId", "req-evict-" + i);
                pinSvc.control(new JSONObject(fillIn.toString())
                        .put("confirmed", true).put("pin", pinSvc.prepareCall(fillIn).pin));
            }
            JSONObject stillPresent = pinSvc.control(new JSONObject().put("action", "receipts").put("requestId", "req-inflight-pinned"));
            check(stillPresent.getJSONArray("receipts").length() == 1
                    && "transmitted".equals(stillPresent.getJSONArray("receipts").getJSONObject(0).getString("state")),
                    "active in-flight paid receipt survives 65+ newer completed paid calls without eviction");
            check(Files.readString(pinParent.resolve("service-receipts.json")).contains("req-inflight-pinned"),
                    "active in-flight paid receipt remains durably persisted on disk across evictions");
            pinRelease.countDown();
            pinnedThread.join(5000);
            gateway.holdRequestId = null;
            gateway.holdEntered = null;
            gateway.holdRelease = null;
            check(pinnedErr.get() == null, "pinned in-flight paid call finished cleanly: " + pinnedErr.get());
            JSONObject pinnedDone = pinSvc.control(new JSONObject().put("action", "receipts").put("requestId", "req-inflight-pinned"));
            check("succeeded".equals(pinnedDone.getJSONArray("receipts").getJSONObject(0).getString("state")),
                    "pinned in-flight paid receipt transitions cleanly to succeeded after release");

            // R5 #4: Gateway 401 refresh failures settle paid receipt as 'failed' (NEVER stuck in 'transmitted')
            Path authFailParent = Files.createDirectories(tempRoot.resolve("auth-fail-receipts"));
            Path authFailStage = Files.createDirectories(authFailParent.resolve("stage"));
            AtomicInteger cancelAfterRefreshChecks = new AtomicInteger(-1);
            AtomicReference<String> refreshBehavior = new AtomicReference<>("missing_sub");
            TakuProxyRelay.TokenSupplier authFailSupplier = forceRefresh -> {
                if (!forceRefresh) return TakuProxyRelay.TokenResult.ok(jwt1);
                if ("missing_sub".equals(refreshBehavior.get())) {
                    return TakuProxyRelay.TokenResult.ok(jwtNoSub);
                }
                // Let fetchTokenWithBudget's post-check pass once, then cancel right at attempt == 1 pre-send!
                cancelAfterRefreshChecks.set(1);
                return TakuProxyRelay.TokenResult.ok(jwt2);
            };
            TakuServices authFailSvc = new TakuServices(
                    gateway.base(), authFailSupplier, Collections.singletonList(allowedDir.toFile()),
                    authFailStage.toFile(), true, InetAddress::getAllByName, null);
            JSONObject badSubIn = new JSONObject(rodinInput.toString()).put("requestId", "req-401-bad-sub");
            TakuServices.PreparedCall badSubPrep = authFailSvc.prepareCall(badSubIn);
            expectFailure(() -> authFailSvc.control(new JSONObject(badSubIn.toString())
                    .put("confirmed", true).put("pin", badSubPrep.pin)),
                    "SIGN_IN_REQUIRED", "401 refresh returning JWT without sub fails with SIGN_IN_REQUIRED");
            JSONObject badSubRec = new TakuServices(
                    gateway.base(), supplier, Collections.singletonList(allowedDir.toFile()),
                    authFailStage.toFile(), true, InetAddress::getAllByName, null)
                    .control(new JSONObject().put("action", "receipts").put("requestId", "req-401-bad-sub"))
                    .getJSONArray("receipts").getJSONObject(0);
            check("failed".equals(badSubRec.getString("state"))
                    && "SIGN_IN_REQUIRED".equals(badSubRec.getString("errorCode")),
                    "401 refresh missing sub settles receipt as failed (not transmitted/outcome_unknown)");

            refreshBehavior.set("cancel_before_retry");
            cancelAfterRefreshChecks.set(-1);
            int rodinBeforeCancelRetry = gateway.countPath("/service/hyper3d/rodin");
            JSONObject cancelRetryIn = new JSONObject(rodinInput.toString()).put("requestId", "req-401-cancel-retry");
            TakuServices.PreparedCall cancelRetryPrep = authFailSvc.prepareCall(cancelRetryIn);
            expectFailure(() -> authFailSvc.control(new JSONObject(cancelRetryIn.toString())
                    .put("confirmed", true).put("pin", cancelRetryPrep.pin), () -> {
                int c = cancelAfterRefreshChecks.get();
                if (c < 0) return false;
                return cancelAfterRefreshChecks.getAndDecrement() == 0;
            }), "TURN_NOT_ACTIVE", "cancel right after 401 refresh aborts before retry with TURN_NOT_ACTIVE");
            check(gateway.countPath("/service/hyper3d/rodin") == rodinBeforeCancelRetry + 1,
                    "cancel after 401 refresh does not send 2nd upstream attempt");
            JSONObject cancelRetryRec = new TakuServices(
                    gateway.base(), supplier, Collections.singletonList(allowedDir.toFile()),
                    authFailStage.toFile(), true, InetAddress::getAllByName, null)
                    .control(new JSONObject().put("action", "receipts").put("requestId", "req-401-cancel-retry"))
                    .getJSONArray("receipts").getJSONObject(0);
            check("failed".equals(cancelRetryRec.getString("state"))
                    && "TURN_NOT_ACTIVE".equals(cancelRetryRec.getString("errorCode")),
                    "cancel before 401 retry settles receipt as failed (not transmitted/outcome_unknown)");

            // R5 #5: Paid JSON response exceeding 256 KiB or malformed JSON with saveDir fails as PAID_SAVE_FAILED (not succeeded)
            Path hugeJsonDir = allowedDir.resolve("images/huge-json");
            JSONObject hugeJsonIn = new JSONObject()
                    .put("action", "call").put("service", "images").put("method", "POST").put("path", "/huge")
                    .put("saveDir", hugeJsonDir.toString()).put("requestId", "req-paid-huge-json");
            TakuServices.PreparedCall hugeJsonPrep = services.prepareCall(hugeJsonIn);
            expectFailure(() -> services.control(new JSONObject(hugeJsonIn.toString())
                    .put("confirmed", true).put("pin", hugeJsonPrep.pin)),
                    "PAID_SAVE_FAILED", "truncated >256 KiB JSON response with saveDir returns PAID_SAVE_FAILED");
            JSONObject hugeJsonRec = services.control(new JSONObject().put("action", "receipts").put("requestId", "req-paid-huge-json"))
                    .getJSONArray("receipts").getJSONObject(0);
            check("save_failed".equals(hugeJsonRec.getString("state")),
                    "truncated >256 KiB paid JSON response records save_failed receipt instead of succeeded");

            Path badJsonDir = allowedDir.resolve("images/malformed-json");
            JSONObject badJsonIn = new JSONObject()
                    .put("action", "call").put("service", "images").put("method", "POST").put("path", "/malformed")
                    .put("saveDir", badJsonDir.toString()).put("requestId", "req-paid-malformed-json");
            TakuServices.PreparedCall badJsonPrep = services.prepareCall(badJsonIn);
            expectFailure(() -> services.control(new JSONObject(badJsonIn.toString())
                    .put("confirmed", true).put("pin", badJsonPrep.pin)),
                    "PAID_SAVE_FAILED", "malformed JSON response with saveDir returns PAID_SAVE_FAILED");
            JSONObject badJsonRec = services.control(new JSONObject().put("action", "receipts").put("requestId", "req-paid-malformed-json"))
                    .getJSONArray("receipts").getJSONObject(0);
            check("save_failed".equals(badJsonRec.getString("state")),
                    "malformed paid JSON response with saveDir records save_failed receipt");

            // R5 #2: Broker-staged non-overwriting publish creates zero .part files and preserves existing files in saveDir
            Path collisionDir = allowedDir.resolve("audio-collision");
            Files.createDirectories(collisionDir);
            Files.writeString(collisionDir.resolve("clip.mp3"), "EXISTING-USER-AUDIO");
            JSONObject audioCollIn = new JSONObject()
                    .put("action", "call").put("service", "audio").put("method", "POST").put("path", "/raw")
                    .put("saveDir", collisionDir.toString()).put("requestId", "req-audio-collision");
            TakuServices.PreparedCall audioCollPrep = services.prepareCall(audioCollIn);
            JSONObject audioCollRes = services.control(new JSONObject(audioCollIn.toString())
                    .put("confirmed", true).put("pin", audioCollPrep.pin));
            check("clip_1.mp3".equals(audioCollRes.getJSONArray("saved").getJSONObject(0).getString("name")),
                    "broker-staged binary publish picks non-overwriting clip_1.mp3 on collision");
            check("EXISTING-USER-AUDIO".equals(Files.readString(collisionDir.resolve("clip.mp3")))
                    && "MP3-RAW-BYTES-OK".equals(Files.readString(collisionDir.resolve("clip_1.mp3")))
                    && Files.list(collisionDir).noneMatch(p -> p.getFileName().toString().contains(".part-")),
                    "broker-staged binary publish preserves existing file and leaves zero .part files in saveDir");

            // R6 P2 #1: Settlement compaction NEVER evicts any protected in-flight receipt even near 256 KiB
            java.util.LinkedHashMap<String, JSONObject> protectedNearCap = new java.util.LinkedHashMap<>();
            java.util.Set<String> allProtected = new java.util.HashSet<>();
            String bigSavedPath = "/data/local/agentos/work/" + "s".repeat(1500) + ".glb";
            for (int i = 0; i < 16; i++) {
                JSONArray savedArr = new JSONArray();
                for (int j = 0; j < 10; j++) {
                    savedArr.put(new JSONObject().put("name", "m" + j + ".glb").put("path", bigSavedPath).put("bytes", 999));
                }
                String k = "10:user-sub-1:prot-retry-" + i;
                protectedNearCap.put(k, new JSONObject()
                        .put("requestId", "prot-retry-" + i).put("accountSub", "user-sub-1")
                        .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                        .put("state", "succeeded").put("taskUuid", "task-hist-" + i).put("saved", savedArr));
                allProtected.add(k);
            }
            String focusProtKey = "10:user-sub-1:prot-new-0";
            protectedNearCap.put(focusProtKey, new JSONObject()
                    .put("requestId", "prot-new-0").put("accountSub", "user-sub-1")
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("state", "succeeded").put("httpStatus", 201).put("taskUuid", "t".repeat(160)));
            allProtected.add(focusProtKey);
            String otherActiveKey = "10:user-sub-1:prot-new-1";
            protectedNearCap.put(otherActiveKey, new JSONObject()
                    .put("requestId", "prot-new-1").put("accountSub", "user-sub-1")
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("state", "transmitted"));
            allProtected.add(otherActiveKey);
            byte[] settledBytes = TakuServices.serializeReceiptsBoundedForTest(
                    protectedNearCap, allProtected, focusProtKey, TakuServices.MAX_RECEIPT_JOURNAL_BYTES, false);
            check(settledBytes.length <= TakuServices.MAX_RECEIPT_JOURNAL_BYTES,
                    "protected settlement serialization stays within 256 KiB (" + settledBytes.length + " B)");
            check(protectedNearCap.size() == 18 && protectedNearCap.keySet().containsAll(allProtected),
                    "settlement compaction preserves ALL 18 protected in-flight receipts with ZERO evictions");

            // R6 P2 #2: Directory fsync failure after renameTo rolls back unsent 'transmitted' receipt on disk
            Path dirSyncParent = Files.createDirectories(tempRoot.resolve("dirsync-fail"));
            Path dirSyncStage = Files.createDirectories(dirSyncParent.resolve("stage"));
            TakuServices dirSyncSvc = new TakuServices(
                    gateway.base(), supplier, Collections.singletonList(allowedDir.toFile()),
                    dirSyncStage.toFile(), true, InetAddress::getAllByName, null);
            dirSyncSvc.directorySyncer = (dir, reqDurable) -> {
                if (reqDurable) throw new IOException("simulated dir fsync failure");
            };
            int rodinBeforeDirSync = gateway.countPath("/service/hyper3d/rodin");
            JSONObject dirSyncIn = new JSONObject(rodinInput.toString()).put("requestId", "req-dirsync-fail");
            TakuServices.PreparedCall dirSyncPrep = dirSyncSvc.prepareCall(dirSyncIn);
            expectFailure(() -> dirSyncSvc.control(new JSONObject(dirSyncIn.toString())
                    .put("confirmed", true).put("pin", dirSyncPrep.pin)),
                    "STORAGE_ERROR", "post-rename directory fsync failure fails closed with STORAGE_ERROR");
            check(gateway.countPath("/service/hyper3d/rodin") == rodinBeforeDirSync,
                    "post-rename directory fsync failure sends ZERO upstream requests");
            String dirSyncDisk = Files.readString(dirSyncParent.resolve("service-receipts.json"));
            check(!dirSyncDisk.contains("req-dirsync-fail"),
                    "post-rename directory fsync failure rolls back unsent transmitted entry on disk");
            JSONObject afterDirSyncRestart = new TakuServices(
                    gateway.base(), supplier, Collections.singletonList(allowedDir.toFile()),
                    dirSyncStage.toFile(), true, InetAddress::getAllByName, null)
                    .control(new JSONObject().put("action", "receipts").put("requestId", "req-dirsync-fail"));
            check(afterDirSyncRestart.getJSONArray("receipts").length() == 0,
                    "restarted broker sees ZERO phantom outcome_unknown after dir fsync rollback");

            // R6 P2 #3: Empty/whitespace-only JSON and trailing-garbage JSON with saveDir fail as PAID_SAVE_FAILED
            for (String badEndpoint : Arrays.asList("/emptyjson", "/trailingjson")) {
                Path pDir = allowedDir.resolve("images/" + badEndpoint.substring(1));
                String reqId = "req-paid-" + badEndpoint.substring(1);
                JSONObject badIn = new JSONObject()
                        .put("action", "call").put("service", "images").put("method", "POST").put("path", badEndpoint)
                        .put("saveDir", pDir.toString()).put("requestId", reqId);
                TakuServices.PreparedCall badPrep = services.prepareCall(badIn);
                expectFailure(() -> services.control(new JSONObject(badIn.toString())
                        .put("confirmed", true).put("pin", badPrep.pin)),
                        "PAID_SAVE_FAILED", badEndpoint + " with saveDir fails as PAID_SAVE_FAILED");
                JSONObject badRec = services.control(new JSONObject().put("action", "receipts").put("requestId", reqId))
                        .getJSONArray("receipts").getJSONObject(0);
                check("save_failed".equals(badRec.getString("state")),
                        badEndpoint + " records save_failed receipt instead of succeeded");
            }

            // R6 P2 #4: Moving/renaming saveDir during publish copy is detected and never returns a stale path
            Path movedDir = allowedDir.resolve("audio-moved");
            Path movedAside = allowedDir.resolve("audio-moved-elsewhere");
            Files.createDirectories(movedDir);
            JSONObject movedIn = new JSONObject()
                    .put("action", "call").put("service", "audio").put("method", "POST").put("path", "/raw")
                    .put("saveDir", movedDir.toString()).put("requestId", "req-audio-moved");
            TakuServices.PreparedCall movedPrep = services.prepareCall(movedIn);
            services.testAfterPublishCopyHook = () -> {
                try {
                    Files.move(movedDir, movedAside);
                } catch (IOException ignored) {
                }
            };
            expectFailure(() -> services.control(new JSONObject(movedIn.toString())
                    .put("confirmed", true).put("pin", movedPrep.pin)),
                    "PAID_SAVE_FAILED", "directory moved during publish fails instead of returning stale path");
            services.testAfterPublishCopyHook = null;
            JSONObject movedRec = services.control(new JSONObject().put("action", "receipts").put("requestId", "req-audio-moved"))
                    .getJSONArray("receipts").getJSONObject(0);
            check("save_failed".equals(movedRec.getString("state"))
                    && (!movedRec.has("saved") || movedRec.getJSONArray("saved").length() == 0),
                    "moved saveDir during publish records save_failed with zero stale saved paths");

            // R6 P2 #5: Signed URLs inside file_name / Content-Disposition / legacy saved receipts never leak query tokens
            Path sigNameDir = allowedDir.resolve("images/signed-name");
            JSONObject sigNameIn = new JSONObject()
                    .put("action", "call").put("service", "images").put("method", "POST").put("path", "/signedname")
                    .put("saveDir", sigNameDir.toString()).put("requestId", "req-signed-filename");
            TakuServices.PreparedCall sigNamePrep = services.prepareCall(sigNameIn);
            JSONObject sigNameRes = services.control(new JSONObject(sigNameIn.toString())
                    .put("confirmed", true).put("pin", sigNamePrep.pin));
            check("pic.png".equals(sigNameRes.getJSONArray("saved").getJSONObject(0).getString("name"))
                    && Files.exists(sigNameDir.resolve("pic.png"))
                    && !sigNameRes.toString().contains("nameSecret321"),
                    "sanitizeFilename strips signed URL query/fragment from manifest file_name");
            check(!Files.readString(stagingDir.getParent().resolve("service-receipts.json")).contains("nameSecret321"),
                    "receipt journal contains ZERO query token from signed URL file_name");

            Path sigCdDir = allowedDir.resolve("audio-signed-cd");
            gateway.audioDispositionFilename = "https://example.invalid/voice/clip.mp3?sig=cdSecret654";
            JSONObject sigCdIn = new JSONObject()
                    .put("action", "call").put("service", "audio").put("method", "POST").put("path", "/raw")
                    .put("saveDir", sigCdDir.toString()).put("requestId", "req-signed-cd");
            TakuServices.PreparedCall sigCdPrep = services.prepareCall(sigCdIn);
            JSONObject sigCdRes = services.control(new JSONObject(sigCdIn.toString())
                    .put("confirmed", true).put("pin", sigCdPrep.pin));
            gateway.audioDispositionFilename = null;
            check("clip.mp3".equals(sigCdRes.getJSONArray("saved").getJSONObject(0).getString("name"))
                    && !sigCdRes.toString().contains("cdSecret654")
                    && !Files.readString(stagingDir.getParent().resolve("service-receipts.json")).contains("cdSecret654"),
                    "sanitizeFilename strips signed URL query from Content-Disposition filename");

            Path scrubSavedParent = Files.createDirectories(tempRoot.resolve("scrub-saved-receipts"));
            Path scrubSavedStage = Files.createDirectories(scrubSavedParent.resolve("stage"));
            Files.writeString(scrubSavedParent.resolve("service-receipts.json"), new JSONArray()
                    .put(new JSONObject()
                            .put("requestId", "req-legacy-saved")
                            .put("accountSub", "user-sub-1")
                            .put("service", "hyper3d")
                            .put("method", "POST")
                            .put("path", "/rodin")
                            .put("state", "succeeded")
                            .put("saved", new JSONArray().put(new JSONObject()
                                    .put("name", "https://cdn.example/a.glb?sig=legacySaved999")
                                    .put("path", "https://cdn.example/a.glb?sig=legacySaved999")
                                    .put("bytes", 10)))
                            .put("updatedAtMs", System.currentTimeMillis()))
                    .toString());
            TakuServices scrubSavedSvc = new TakuServices(
                    gateway.base(), supplier, Collections.singletonList(allowedDir.toFile()),
                    scrubSavedStage.toFile(), true, InetAddress::getAllByName, null);
            JSONObject scrubSavedOut = scrubSavedSvc.control(new JSONObject().put("action", "receipts").put("requestId", "req-legacy-saved"));
            check(!scrubSavedOut.toString().contains("legacySaved999")
                    && !Files.readString(scrubSavedParent.resolve("service-receipts.json")).contains("legacySaved999"),
                    "loadReceipts scrubs signed URL tokens from historical saved entries");

            // R6 P2 #6: Fresh paid GET/POST hitting 409 request_already_started settles as outcome_unknown (not failed)
            gateway.getPaidAlreadyStarted409 = true;
            JSONObject get409In = new JSONObject()
                    .put("action", "call").put("service", "airbnb").put("method", "GET").put("path", "/autocomplete")
                    .put("query", new JSONObject().put("q", "Tokyo"))
                    .put("requestId", "req-get-409-started");
            TakuServices.PreparedCall get409Prep = services.prepareCall(get409In);
            expectFailure(() -> services.control(new JSONObject(get409In.toString())
                    .put("confirmed", true).put("pin", get409Prep.pin)),
                    "REQUEST_CONFLICT", "fresh paid GET 409 request_already_started returns REQUEST_CONFLICT");
            gateway.getPaidAlreadyStarted409 = false;
            JSONObject get409Rec = services.control(new JSONObject().put("action", "receipts").put("requestId", "req-get-409-started"))
                    .getJSONArray("receipts").getJSONObject(0);
            check("outcome_unknown".equals(get409Rec.getString("state"))
                    && get409Rec.getInt("httpStatus") == 409
                    && "REQUEST_CONFLICT".equals(get409Rec.getString("errorCode")),
                    "fresh paid 409 request_already_started settles receipt as outcome_unknown (not failed)");

            // R6 P2 #7: Generic paid manifest with one valid entry and one missing-URL entry salvages valid file & fails PAID_SAVE_FAILED
            Path partialMalDir = allowedDir.resolve("images/partial-malformed");
            JSONObject partialMalIn = new JSONObject()
                    .put("action", "call").put("service", "images").put("method", "POST").put("path", "/partialmalformed")
                    .put("saveDir", partialMalDir.toString()).put("requestId", "req-paid-partial-malformed");
            TakuServices.PreparedCall partialMalPrep = services.prepareCall(partialMalIn);
            TakuServices.Failure partialMalFail = expectFailure(() -> services.control(new JSONObject(partialMalIn.toString())
                    .put("confirmed", true).put("pin", partialMalPrep.pin)),
                    "PAID_SAVE_FAILED", "manifest with malformed entry fails as PAID_SAVE_FAILED instead of silently succeeding");
            check(Files.exists(partialMalDir.resolve("good.png")) && partialMalFail.getMessage().contains("good.png"),
                    "paid manifest with malformed entry salvages & reports valid file before failing");
            JSONObject partialMalRec = services.control(new JSONObject().put("action", "receipts").put("requestId", "req-paid-partial-malformed"))
                    .getJSONArray("receipts").getJSONObject(0);
            check("save_failed".equals(partialMalRec.getString("state"))
                    && "img-mal-1".equals(partialMalRec.getString("taskUuid"))
                    && partialMalRec.getJSONArray("saved").length() == 1,
                    "malformed generic manifest records save_failed receipt with salvaged file and taskUuid");

            // R6 P2 #8: Non-canonical endpoint paths rejected consistently before billing classification
            for (String nonCanonical : Arrays.asList("/./status", "//status", "/status/", "/%73tatus", "/status;v=1", "/./rodin", "/")) {
                expectFailure(() -> TakuServices.inspectIntent(new JSONObject()
                        .put("service", "hyper3d").put("method", "POST").put("path", nonCanonical)),
                        "INVALID_ARGUMENT", "non-canonical endpoint path rejected: " + nonCanonical);
            }

            // R6 P3 #1: listReceipts uses local account subject without triggering network token refresh
            TakuProxyRelay.TokenSupplier offlineLocalSubSupplier = new TakuProxyRelay.TokenSupplier() {
                @Override
                public TakuProxyRelay.TokenResult getAccessToken(boolean forceRefresh) {
                    throw new AssertionError("listReceipts must not call getAccessToken when local subject is available");
                }

                @Override
                public TakuProxyRelay.TokenResult getLocalAccountSubject(int timeoutMs) {
                    return TakuProxyRelay.TokenResult.ok("user-sub-1");
                }
            };
            TakuServices offlineReceiptsSvc = new TakuServices(
                    gateway.base(), offlineLocalSubSupplier, Collections.singletonList(allowedDir.toFile()),
                    stagingDir.toFile(), true, InetAddress::getAllByName, null);
            JSONObject offlineReceipts = offlineReceiptsSvc.control(
                    new JSONObject().put("action", "receipts").put("requestId", "req-rodin-staged"));
            check(offlineReceipts.getJSONArray("receipts").length() == 1,
                    "listReceipts succeeds offline via local account subject without calling getAccessToken");

            // R6 P3 #2: Publish-stage cancellation preserves & reports incomplete file path outside safeDetail truncation
            Path pubCancelDir = allowedDir.resolve("audio-publish-cancel");
            Files.createDirectories(pubCancelDir);
            byte[] largeAudio = new byte[64 * 1024];
            Arrays.fill(largeAudio, (byte) 'A');
            gateway.customAudioBytes = largeAudio;
            JSONObject pubCancelIn = new JSONObject()
                    .put("action", "call").put("service", "audio").put("method", "POST").put("path", "/raw")
                    .put("saveDir", pubCancelDir.toString()).put("requestId", "req-audio-publish-cancel");
            TakuServices.PreparedCall pubCancelPrep = services.prepareCall(pubCancelIn);
            // Trigger cancel once the destination file has been created and copied partway (2nd chunk in copyChannelToChannel).
            AtomicInteger pubChecks = new AtomicInteger(0);
            TakuServices.Failure pubCancelFail = expectFailure(() -> services.control(
                    new JSONObject(pubCancelIn.toString()).put("confirmed", true).put("pin", pubCancelPrep.pin),
                    () -> {
                        if (Files.exists(pubCancelDir.resolve("clip.mp3"))) {
                            return pubChecks.incrementAndGet() >= 2;
                        }
                        return false;
                    }),
                    "PAID_SAVE_FAILED", "cancellation during final publish copy returns PAID_SAVE_FAILED");
            gateway.customAudioBytes = null;
            String expectedIncomplete = pubCancelDir.resolve("clip.mp3").toString();
            check(pubCancelFail.getMessage().contains(expectedIncomplete),
                    "publish-stage cancellation reports incomplete path in PAID_SAVE_FAILED message");
            JSONObject pubCancelRec = services.control(
                    new JSONObject().put("action", "receipts").put("requestId", "req-audio-publish-cancel"))
                    .getJSONArray("receipts").getJSONObject(0);
            check("save_failed".equals(pubCancelRec.getString("state"))
                    && pubCancelRec.has("incomplete")
                    && expectedIncomplete.equals(pubCancelRec.getJSONArray("incomplete").getString(0)),
                    "publish-stage cancellation records incomplete path in save_failed receipt");

            // R7 P2 #1: Replacing the published file with a different-length OR same-length file is detected by digest verification
            Path swapFileDir = allowedDir.resolve("audio-file-swap");
            Files.createDirectories(swapFileDir);
            JSONObject swapDiffLenIn = new JSONObject()
                    .put("action", "call").put("service", "audio").put("method", "POST").put("path", "/raw")
                    .put("saveDir", swapFileDir.toString()).put("requestId", "req-audio-swap-difflen");
            TakuServices.PreparedCall swapDiffLenPrep = services.prepareCall(swapDiffLenIn);
            services.testAfterPublishCopyHook = () -> {
                try {
                    Path tmpOther = allowedDir.resolve("attacker-other-16k.bin");
                    Files.write(tmpOther, new byte[16_137]);
                    Files.move(tmpOther, swapFileDir.resolve("clip.mp3"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException ignored) {
                }
            };
            expectFailure(() -> services.control(new JSONObject(swapDiffLenIn.toString())
                    .put("confirmed", true).put("pin", swapDiffLenPrep.pin)),
                    "PAID_SAVE_FAILED", "replacing published file with different-length file fails");
            services.testAfterPublishCopyHook = null;
            JSONObject swapDiffRec = services.control(new JSONObject().put("action", "receipts").put("requestId", "req-audio-swap-difflen"))
                    .getJSONArray("receipts").getJSONObject(0);
            check("save_failed".equals(swapDiffRec.getString("state"))
                    && (!swapDiffRec.has("saved") || swapDiffRec.getJSONArray("saved").length() == 0)
                    && (!swapDiffRec.has("incomplete") || swapDiffRec.getJSONArray("incomplete").length() == 0),
                    "replaced different-length published file records save_failed with zero saved and zero incomplete paths");

            Path swapSameLenDir = allowedDir.resolve("audio-file-swap-samelen");
            Files.createDirectories(swapSameLenDir);
            JSONObject swapSameLenIn = new JSONObject()
                    .put("action", "call").put("service", "audio").put("method", "POST").put("path", "/raw")
                    .put("saveDir", swapSameLenDir.toString()).put("requestId", "req-audio-swap-samelen");
            TakuServices.PreparedCall swapSameLenPrep = services.prepareCall(swapSameLenIn);
            services.testAfterPublishCopyHook = () -> {
                try {
                    Path tmpOther = allowedDir.resolve("attacker-samelen.bin");
                    // Exact same length as "MP3-RAW-BYTES-OK" (16 bytes), different content.
                    Files.writeString(tmpOther, "MP3-REPLACED-999");
                    Files.move(tmpOther, swapSameLenDir.resolve("clip.mp3"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException ignored) {
                }
            };
            expectFailure(() -> services.control(new JSONObject(swapSameLenIn.toString())
                    .put("confirmed", true).put("pin", swapSameLenPrep.pin)),
                    "PAID_SAVE_FAILED", "replacing published file with same-length different-content file fails SHA-256 verification");
            services.testAfterPublishCopyHook = null;

            // R7 P2 #2: Empty 'list' / 'images' arrays fall through to other supported artifact download formats
            Path fbImagesDir = allowedDir.resolve("images/empty-list-fallback");
            JSONObject fbImagesIn = new JSONObject()
                    .put("action", "call").put("service", "images").put("method", "POST").put("path", "/emptylist-images")
                    .put("saveDir", fbImagesDir.toString()).put("requestId", "req-emptylist-images");
            JSONObject fbImagesRes = services.control(new JSONObject(fbImagesIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(fbImagesIn).pin));
            check("fallback_pic.png".equals(fbImagesRes.getJSONArray("saved").getJSONObject(0).getString("name"))
                    && Files.exists(fbImagesDir.resolve("fallback_pic.png")),
                    "empty list:[] falls through to images array and downloads file");

            Path fbUrlDir = allowedDir.resolve("images/empty-images-url-fallback");
            JSONObject fbUrlIn = new JSONObject()
                    .put("action", "call").put("service", "images").put("method", "POST").put("path", "/emptyimages-url")
                    .put("saveDir", fbUrlDir.toString()).put("requestId", "req-emptyimages-url");
            JSONObject fbUrlRes = services.control(new JSONObject(fbUrlIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(fbUrlIn).pin));
            check(fbUrlRes.getJSONArray("saved").length() == 1
                    && !fbUrlRes.toString().contains("urlFallbackSecret"),
                    "empty images:[] falls through to top-level url and downloads file without leaking query");

            // R7 P2 #3: Default Hyper3D /rodin (no saveDir) validates strict JSON and required credentials
            for (String[] rodinBadCase : new String[][]{
                    {"req-rodin-empty-json", "   "},
                    {"req-rodin-trailing-json", "{}garbage"},
                    {"req-rodin-valid-id-no-key", "{\"uuid\":\"10000000-1111-4444-b111-111111111111\"}"},
                    {"req-rodin-null-jobs", "{\"uuid\":\"10000000-1111-4444-b111-111111111111\",\"jobs\":null}"},
                    {"req-rodin-null-key", "{\"uuid\":\"10000000-1111-4444-b111-111111111111\",\"jobs\":{\"subscription_key\":null}}"},
                    {"req-rodin-empty-key", "{\"uuid\":\"10000000-1111-4444-b111-111111111111\",\"jobs\":{\"subscription_key\":\"\"}}"},
                    {"req-rodin-missing-creds", "{\"uuid\":\"only-uuid\"}"}
            }) {
                gateway.customRodinRawBody = rodinBadCase[1];
                JSONObject badRodinIn = new JSONObject(rodinInput.toString()).put("requestId", rodinBadCase[0]);
                TakuServices.PreparedCall badRodinPrep = services.prepareCall(badRodinIn);
                expectFailure(() -> services.control(new JSONObject(badRodinIn.toString())
                        .put("confirmed", true).put("pin", badRodinPrep.pin)),
                        "PAID_SAVE_FAILED", "default /rodin rejects malformed/incomplete JSON: " + rodinBadCase[0]);
                gateway.customRodinRawBody = null;
                JSONObject badRodinRec = services.control(new JSONObject().put("action", "receipts").put("requestId", rodinBadCase[0]))
                        .getJSONArray("receipts").getJSONObject(0);
                check("save_failed".equals(badRodinRec.getString("state")),
                        "default /rodin malformed/incomplete JSON records save_failed: " + rodinBadCase[0]);
            }

            // R7 P2 #4: Strict RFC 8259 JSON validation rejects embedded NUL and loose single-quoted syntax
            for (String badRfcPath : Arrays.asList("/nuljson", "/singlequotejson")) {
                Path pDir = allowedDir.resolve("images/" + badRfcPath.substring(1));
                String reqId = "req-rfc-" + badRfcPath.substring(1);
                JSONObject rfcIn = new JSONObject()
                        .put("action", "call").put("service", "images").put("method", "POST").put("path", badRfcPath)
                        .put("saveDir", pDir.toString()).put("requestId", reqId);
                TakuServices.PreparedCall rfcPrep = services.prepareCall(rfcIn);
                expectFailure(() -> services.control(new JSONObject(rfcIn.toString())
                        .put("confirmed", true).put("pin", rfcPrep.pin)),
                        "PAID_SAVE_FAILED", "strict RFC 8259 JSON rejects " + badRfcPath);
                JSONObject rfcRec = services.control(new JSONObject().put("action", "receipts").put("requestId", reqId))
                        .getJSONArray("receipts").getJSONObject(0);
                check("save_failed".equals(rfcRec.getString("state")),
                        "strict RFC 8259 JSON rejection records save_failed for " + badRfcPath);
            }

            // R7 P2 #5: Apostrophe in URL paths and queries is redacted cleanly in standalone URLs and error prose
            check("https://example.invalid/jane's.png?[redacted]".equals(
                    TakuServices.redactSignedUrls("https://example.invalid/jane's.png?sig=TEST")),
                    "redactSignedUrls redacts standalone URL containing apostrophe in path");
            check("err 'https://example.invalid/jane's.png?[redacted]' done".equals(
                    TakuServices.redactSignedUrls("err 'https://example.invalid/jane's.png?sig=TEST' done")),
                    "redactSignedUrls redacts single-quoted prose URL with apostrophe in path");
            check(!TakuServices.redactSignedUrls("https://example.invalid/x?note=o'reilly&sig=SECRET").contains("SECRET"),
                    "redactSignedUrls redacts query containing apostrophe");
            JSONObject aposIn = new JSONObject()
                    .put("action", "call").put("service", "images").put("method", "POST").put("path", "/apostrophe-url")
                    .put("requestId", "req-apostrophe-url");
            JSONObject aposRes = services.control(new JSONObject(aposIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(aposIn).pin));
            check(!aposRes.toString().contains("APOSTROPHE999") && !aposRes.toString().contains("PROSE888"),
                    "scrubResponseValue redacts signed URLs containing apostrophes");

            // R7 P2 #6: HTTP 206 Partial Content is rejected for external artifact downloads and direct binary responses
            Path p206FreeDir = allowedDir.resolve("3d/partial-206");
            gateway.customDownloadManifest = new JSONObject()
                    .put("list", new JSONArray().put(new JSONObject()
                            .put("name", "part.glb").put("url", gateway.base() + "/cdn/partial206")))
                    .toString();
            expectFailure(() -> services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/download")
                    .put("body", new JSONObject().put("task_uuid", "task-uuid-42"))
                    .put("saveDir", p206FreeDir.toString())),
                    "DOWNLOAD_FAILED", "external HTTP 206 Partial Content is rejected");
            gateway.customDownloadManifest = null;
            check(!Files.exists(p206FreeDir), "rejected HTTP 206 external download leaves saveDir untouched");

            Path p206BinDir = allowedDir.resolve("audio-partial-206");
            gateway.audioPartial206 = true;
            JSONObject p206BinIn = new JSONObject()
                    .put("action", "call").put("service", "audio").put("method", "POST").put("path", "/raw")
                    .put("saveDir", p206BinDir.toString()).put("requestId", "req-audio-206");
            TakuServices.PreparedCall p206BinPrep = services.prepareCall(p206BinIn);
            expectFailure(() -> services.control(new JSONObject(p206BinIn.toString())
                    .put("confirmed", true).put("pin", p206BinPrep.pin)),
                    "PAID_SAVE_FAILED", "direct binary HTTP 206 Partial Content fails as PAID_SAVE_FAILED");
            gateway.audioPartial206 = false;
            check(!Files.exists(p206BinDir), "rejected HTTP 206 binary response leaves saveDir untouched");

            // R7 P3 #7: Free /download timeout during publish preserves both already-published and incomplete paths
            Path freeTimeoutPubDir = allowedDir.resolve("3d/free-timeout-publish");
            Files.createDirectories(freeTimeoutPubDir);
            byte[] origPreview = gateway.previewBytes;
            byte[] bigPreview = new byte[64 * 1024];
            Arrays.fill(bigPreview, (byte) 'B');
            gateway.previewBytes = bigPreview;
            // Artifact 0 publishes & verifies cleanly; on artifact 1 sleep past the 1s deadline so
            // deadlineExpired fires during publish verification of artifact 1!
            AtomicInteger pubHookCount = new AtomicInteger(0);
            services.testAfterPublishCopyHook = () -> {
                if (pubHookCount.incrementAndGet() == 2) {
                    try { Thread.sleep(1150); } catch (InterruptedException ignored) {}
                }
            };
            TakuServices.Failure freePubTimeout = expectFailure(() -> services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/download")
                    .put("body", new JSONObject().put("task_uuid", "task-uuid-42"))
                    .put("saveDir", freeTimeoutPubDir.toString())
                    .put("deadlineMs", 1000)),
                    "TIMEOUT", "free /download timing out during publish returns TIMEOUT");
            services.testAfterPublishCopyHook = null;
            gateway.previewBytes = origPreview;
            check(freePubTimeout.getMessage().contains("already published:")
                    && freePubTimeout.getMessage().contains("base_basic_pbr.glb")
                    && freePubTimeout.getMessage().contains("incomplete file(s):")
                    && freePubTimeout.getMessage().contains("preview.webp"),
                    "free /download timeout preserves both already-published and incomplete paths: "
                            + freePubTimeout.getMessage());
            // R8 P3 #8: Structured saved/incomplete arrays are attached to Failure so truncation never loses them
            check(freePubTimeout.saved != null && freePubTimeout.saved.length() == 1
                    && freePubTimeout.saved.getJSONObject(0).getString("name").equals("base_basic_pbr.glb")
                    && freePubTimeout.incomplete != null && freePubTimeout.incomplete.length() == 1
                    && freePubTimeout.incomplete.getString(0).endsWith("preview.webp"),
                    "free /download timeout attaches structured saved & incomplete arrays to Failure");

            // R8 P2 #1: Partial content (HTTP 206 / Content-Range) and binary responses without saveDir fail closed
            gateway.audioPartial206 = true;
            JSONObject noDir206In = new JSONObject()
                    .put("action", "call").put("service", "audio").put("method", "POST").put("path", "/raw")
                    .put("requestId", "req-audio-nodir-206");
            expectFailure(() -> services.control(new JSONObject(noDir206In.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(noDir206In).pin)),
                    "PAID_SAVE_FAILED", "HTTP 206 binary without saveDir returns PAID_SAVE_FAILED");
            gateway.audioPartial206 = false;

            gateway.audioContentRange200 = true;
            JSONObject noDirCrIn = new JSONObject()
                    .put("action", "call").put("service", "audio").put("method", "POST").put("path", "/raw")
                    .put("requestId", "req-audio-nodir-cr200");
            expectFailure(() -> services.control(new JSONObject(noDirCrIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(noDirCrIn).pin)),
                    "PAID_SAVE_FAILED", "HTTP 200 binary with Content-Range without saveDir returns PAID_SAVE_FAILED");
            gateway.audioContentRange200 = false;

            JSONObject noDirBinIn = new JSONObject()
                    .put("action", "call").put("service", "audio").put("method", "POST").put("path", "/raw")
                    .put("requestId", "req-audio-nodir-bin");
            expectFailure(() -> services.control(new JSONObject(noDirBinIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(noDirBinIn).pin)),
                    "PAID_SAVE_FAILED", "complete binary response without saveDir fails instead of UTF-8 corruption");

            JSONObject json206In = new JSONObject()
                    .put("action", "call").put("service", "images").put("method", "POST").put("path", "/partial206-json")
                    .put("requestId", "req-json-206");
            expectFailure(() -> services.control(new JSONObject(json206In.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(json206In).pin)),
                    "PAID_SAVE_FAILED", "HTTP 206 application/json without saveDir returns PAID_SAVE_FAILED");

            // R8 P2 #2: Rodin enforces credential length/format & rejects binary response even when saveDir is set
            testRodinCredentials(services, gateway, rodinInput);

            gateway.rodinBinaryResponse = true;
            Path rodinBinDir = allowedDir.resolve("3d/rodin-binary");
            JSONObject rodinBinIn = new JSONObject(rodinInput.toString())
                    .put("saveDir", rodinBinDir.toString()).put("requestId", "req-rodin-binary");
            expectFailure(() -> services.control(new JSONObject(rodinBinIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(rodinBinIn).pin)),
                    "PAID_SAVE_FAILED", "Rodin binary response with saveDir fails instead of bypassing credential validation");
            gateway.rodinBinaryResponse = false;
            check(!Files.exists(rodinBinDir), "rejected binary Rodin response leaves saveDir untouched");

            // R8 P2 #3: In-place truncation during digest verification (keeping same inode) is detected
            Path truncInPlaceDir = allowedDir.resolve("audio-truncate-inplace");
            Files.createDirectories(truncInPlaceDir);
            JSONObject truncInPlaceIn = new JSONObject()
                    .put("action", "call").put("service", "audio").put("method", "POST").put("path", "/raw")
                    .put("saveDir", truncInPlaceDir.toString()).put("requestId", "req-audio-trunc-inplace");
            TakuServices.PreparedCall truncInPlacePrep = services.prepareCall(truncInPlaceIn);
            services.testBeforeDigestFinalizeHook = () -> {
                try {
                    Files.write(truncInPlaceDir.resolve("clip.mp3"), new byte[0],
                            java.nio.file.StandardOpenOption.TRUNCATE_EXISTING);
                } catch (IOException ignored) {
                }
            };
            TakuServices.Failure truncInPlaceFail = expectFailure(() -> services.control(new JSONObject(truncInPlaceIn.toString())
                    .put("confirmed", true).put("pin", truncInPlacePrep.pin)),
                    "PAID_SAVE_FAILED", "in-place file truncation during digest verification fails");
            services.testBeforeDigestFinalizeHook = null;
            String expectedTruncIncomplete = truncInPlaceDir.resolve("clip.mp3").toString();
            check(truncInPlaceFail.incomplete != null && truncInPlaceFail.incomplete.length() == 1
                    && expectedTruncIncomplete.equals(truncInPlaceFail.incomplete.getString(0)),
                    "in-place truncation Failure attaches incomplete path for truncated file");
            JSONObject truncInPlaceRec = services.control(new JSONObject().put("action", "receipts").put("requestId", "req-audio-trunc-inplace"))
                    .getJSONArray("receipts").getJSONObject(0);
            check("save_failed".equals(truncInPlaceRec.getString("state"))
                    && (!truncInPlaceRec.has("saved") || truncInPlaceRec.getJSONArray("saved").length() == 0)
                    && truncInPlaceRec.has("incomplete")
                    && truncInPlaceRec.getJSONArray("incomplete").length() == 1
                    && expectedTruncIncomplete.equals(truncInPlaceRec.getJSONArray("incomplete").getString(0)),
                    "in-place truncation during publish verification records save_failed with incomplete path and zero saved paths");

            // R8 P2 #4: JSON object keys containing signed URLs are redacted with deterministic collision suffixing
            JSONObject sigKeyIn = new JSONObject()
                    .put("action", "call").put("service", "images").put("method", "POST").put("path", "/signed-keys")
                    .put("requestId", "req-signed-keys");
            JSONObject sigKeyRes = services.control(new JSONObject(sigKeyIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(sigKeyIn).pin));
            check(!sigKeyRes.toString().contains("KEYSECRET1") && !sigKeyRes.toString().contains("KEYSECRET2"),
                    "scrubResponseValue redacts signed URL query params inside JSON object keys");
            JSONObject sigKeyData = sigKeyRes.getJSONObject("data");
            check(sigKeyData.length() == 2
                    && sigKeyData.has("https://example.invalid/a?[redacted]")
                    && sigKeyData.has("https://example.invalid/a?[redacted]#2"),
                    "colliding redacted JSON object keys are preserved without overwriting");

            // R8 P2 #5: Explicit JSON null on model_url does not block fallback to file_url; null saveDir is not writesDisk
            Path nullFallbackDir = allowedDir.resolve("images/null-model-url");
            JSONObject nullFbIn = new JSONObject()
                    .put("action", "call").put("service", "images").put("method", "POST").put("path", "/null-model-url")
                    .put("saveDir", nullFallbackDir.toString()).put("requestId", "req-null-model-url");
            JSONObject nullFbRes = services.control(new JSONObject(nullFbIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(nullFbIn).pin));
            check(nullFbRes.getJSONArray("saved").length() == 1,
                    "explicit null model_url falls through to file_url cleanly");
            TakuServices.CallIntent nullSaveDirIntent = TakuServices.inspectIntent(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/status")
                    .put("saveDir", JSONObject.NULL));
            check(!nullSaveDirIntent.writesDisk, "JSONObject.NULL saveDir does not mark writesDisk=true");

            // R8 P2 #6: Invalid UTF-8 bytes in paid JSON response fail with PAID_SAVE_FAILED instead of U+FFFD
            ByteArrayOutputStream badUtf8Out = new ByteArrayOutputStream();
            badUtf8Out.write("{\"uuid\":\"bad".getBytes(StandardCharsets.UTF_8));
            badUtf8Out.write(new byte[]{(byte) 0xFF, (byte) 0xFE});
            badUtf8Out.write("\",\"jobs\":{\"subscription_key\":\"sub-key-99\"}}".getBytes(StandardCharsets.UTF_8));
            gateway.customRodinRawBytes = badUtf8Out.toByteArray();
            JSONObject badUtf8In = new JSONObject(rodinInput.toString()).put("requestId", "req-rodin-bad-utf8");
            expectFailure(() -> services.control(new JSONObject(badUtf8In.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(badUtf8In).pin)),
                    "PAID_SAVE_FAILED", "invalid UTF-8 bytes in paid JSON fail strict decoding with PAID_SAVE_FAILED");
            gateway.customRodinRawBytes = null;
            JSONObject badUtf8Rec = services.control(new JSONObject().put("action", "receipts").put("requestId", "req-rodin-bad-utf8"))
                    .getJSONArray("receipts").getJSONObject(0);
            check("save_failed".equals(badUtf8Rec.getString("state")),
                    "invalid UTF-8 paid JSON records save_failed receipt");

            // R8 P3 #7: TakuServiceTools.toCallControl enforces strict RFC 8259 JSON before parsing
            for (String badToolJson : Arrays.asList(
                    "{\"subscription_key\":\"k\"}\u0000",
                    "{\"subscription_key\":\"k\"}{\"other\":1}",
                    "{'subscription_key':'k'}")) {
                expectFailure(() -> TakuServiceTools.toCallControl(new JSONObject()
                        .put("service", "hyper3d").put("method", "POST").put("path", "/status")
                        .put("json_body", badToolJson)),
                        "INVALID_ARGUMENT", "TakuServiceTools rejects non-strict json_body: " + badToolJson);
            }

            // R8 P3 #9: Generic paid application/json endpoints accept RFC 8259 top-level JSON scalars (true, null)
            JSONObject scalarTrueIn = new JSONObject()
                    .put("action", "call").put("service", "images").put("method", "POST").put("path", "/scalar-true")
                    .put("requestId", "req-scalar-true");
            JSONObject scalarTrueRes = services.control(new JSONObject(scalarTrueIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(scalarTrueIn).pin));
            check(Boolean.TRUE.equals(scalarTrueRes.get("data")),
                    "generic paid application/json accepts top-level boolean true scalar");
            JSONObject scalarNullIn = new JSONObject()
                    .put("action", "call").put("service", "images").put("method", "POST").put("path", "/scalar-null")
                    .put("requestId", "req-scalar-null");
            JSONObject scalarNullRes = services.control(new JSONObject(scalarNullIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(scalarNullIn).pin));
            check(scalarNullRes.isNull("data"),
                    "generic paid application/json accepts top-level null scalar");

            // R7 P3 #8: Free endpoints reject concatenated/loose/NUL JSON strings and re-serialize canonical JSON
            for (String badFreeBody : Arrays.asList(
                    "{\"subscription_key\":\"test\"}{\"other\":1}",
                    "{'subscription_key':'test'}",
                    "{\"subscription_key\":\"test\"}\u0000")) {
                expectFailure(() -> services.prepareCall(new JSONObject()
                        .put("service", "hyper3d").put("method", "POST").put("path", "/status")
                        .put("body", badFreeBody)),
                        "INVALID_ARGUMENT", "free /status rejects non-strict JSON string: " + badFreeBody);
            }
            TakuServices.PreparedCall canonStatusPrep = services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/status")
                    .put("body", "  { \"subscription_key\" : \"sub-canon-1\" }  "));
            check("{\"subscription_key\":\"sub-canon-1\"}".equals(canonStatusPrep.jsonBody),
                    "free /status re-serializes validated canonical JSON object: " + canonStatusPrep.jsonBody);

            // R9 P2 #1: Unlisted binary MIME types (application/gzip) save verbatim with saveDir and fail without saveDir;
            // textual responses with invalid UTF-8 fail instead of lossy replacement.
            Path gzipDir = allowedDir.resolve("gzip-save");
            JSONObject gzipSaveIn = new JSONObject()
                    .put("action", "call").put("service", "images").put("method", "POST").put("path", "/gzip-bin")
                    .put("saveDir", gzipDir.toString()).put("requestId", "req-gzip-save");
            JSONObject gzipSaveRes = services.control(new JSONObject(gzipSaveIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(gzipSaveIn).pin));
            check(gzipSaveRes.getJSONArray("saved").length() == 1
                    && "output.gz".equals(gzipSaveRes.getJSONArray("saved").getJSONObject(0).getString("name"))
                    && Files.readAllBytes(gzipDir.resolve("output.gz")).length == 20
                    && Files.readAllBytes(gzipDir.resolve("output.gz"))[0] == 0x1f
                    && Files.readAllBytes(gzipDir.resolve("output.gz"))[1] == (byte) 0x8b,
                    "application/gzip with saveDir saves exact opaque bytes as output.gz");

            JSONObject gzipNoDirIn = new JSONObject()
                    .put("action", "call").put("service", "images").put("method", "POST").put("path", "/gzip-bin")
                    .put("requestId", "req-gzip-nodir");
            expectFailure(() -> services.control(new JSONObject(gzipNoDirIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(gzipNoDirIn).pin)),
                    "PAID_SAVE_FAILED", "application/gzip without saveDir fails with PAID_SAVE_FAILED");
            JSONObject gzipNoDirRec = services.control(new JSONObject().put("action", "receipts").put("requestId", "req-gzip-nodir"))
                    .getJSONArray("receipts").getJSONObject(0);
            check("save_failed".equals(gzipNoDirRec.getString("state")),
                    "application/gzip without saveDir records save_failed receipt");

            JSONObject badTextUtf8In = new JSONObject()
                    .put("action", "call").put("service", "images").put("method", "POST").put("path", "/text-bad-utf8")
                    .put("requestId", "req-text-bad-utf8");
            expectFailure(() -> services.control(new JSONObject(badTextUtf8In.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(badTextUtf8In).pin)),
                    "PAID_SAVE_FAILED", "text/plain with invalid UTF-8 fails instead of lossy decoding");

            // R9 P2 #2: Taku managed-media schema (taku.managed-media-result.v1 & completed taku.media-job.v1)
            Path mediaSyncDir = allowedDir.resolve("media/sync-video");
            JSONObject mediaSyncIn = new JSONObject()
                    .put("action", "call").put("service", "media").put("method", "POST").put("path", "/video-sync")
                    .put("saveDir", mediaSyncDir.toString()).put("requestId", "req-media-sync");
            JSONObject mediaSyncRes = services.control(new JSONObject(mediaSyncIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(mediaSyncIn).pin));
            check(mediaSyncRes.getJSONArray("saved").length() == 1
                    && "model.mp4".equals(mediaSyncRes.getJSONArray("saved").getJSONObject(0).getString("name"))
                    && Files.exists(mediaSyncDir.resolve("model.mp4"))
                    && !mediaSyncRes.toString().contains("MEDIASECRET"),
                    "taku.managed-media-result.v1 downloads assets[] into saveDir without leaking signed URL");

            Path mediaJobDir = allowedDir.resolve("media/job-done");
            JSONObject mediaJobIn = new JSONObject()
                    .put("action", "call").put("service", "media").put("method", "GET").put("path", "/job-done")
                    .put("saveDir", mediaJobDir.toString()).put("requestId", "req-media-job-done");
            JSONObject mediaJobRes = services.control(new JSONObject(mediaJobIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(mediaJobIn).pin));
            check(mediaJobRes.getJSONArray("saved").length() == 1
                    && "preview.webp".equals(mediaJobRes.getJSONArray("saved").getJSONObject(0).getString("name"))
                    && Files.exists(mediaJobDir.resolve("preview.webp"))
                    && !mediaJobRes.toString().contains("JOBSECRET"),
                    "completed taku.media-job.v1 envelope downloads result.assets[] into saveDir");

            Path mediaEmptyDir = allowedDir.resolve("media/empty-assets");
            JSONObject mediaEmptyIn = new JSONObject()
                    .put("action", "call").put("service", "media").put("method", "POST").put("path", "/empty-assets")
                    .put("saveDir", mediaEmptyDir.toString()).put("requestId", "req-media-empty-assets");
            expectFailure(() -> services.control(new JSONObject(mediaEmptyIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(mediaEmptyIn).pin)),
                    "PAID_SAVE_FAILED", "taku.managed-media-result.v1 with empty assets[] fails with PAID_SAVE_FAILED");
            JSONObject mediaEmptyRec = services.control(new JSONObject().put("action", "receipts").put("requestId", "req-media-empty-assets"))
                    .getJSONArray("receipts").getJSONObject(0);
            check("save_failed".equals(mediaEmptyRec.getString("state")),
                    "empty managed-media manifest records save_failed receipt");

            Path mediaMalDir = allowedDir.resolve("media/malformed-asset");
            JSONObject mediaMalIn = new JSONObject()
                    .put("action", "call").put("service", "media").put("method", "POST").put("path", "/malformed-asset")
                    .put("saveDir", mediaMalDir.toString()).put("requestId", "req-media-malformed-asset");
            TakuServices.Failure mediaMalFail = expectFailure(() -> services.control(new JSONObject(mediaMalIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(mediaMalIn).pin)),
                    "PAID_SAVE_FAILED", "malformed managed-media asset entry fails after salvaging valid asset");
            check(mediaMalFail.saved != null && mediaMalFail.saved.length() == 1
                    && Files.exists(mediaMalDir.resolve("model.mp4")),
                    "malformed managed-media manifest salvages valid asset on paid call");

            // R9 P2 #3: /download also validates the raw task UUID.
            expectFailure(() -> services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/download")
                    .put("body", new JSONObject().put("task_uuid", "\u0000job\n"))
                    .put("saveDir", allowedDir.resolve("3d/bad-uuid").toString())),
                    "INVALID_ARGUMENT", "free /download rejects task_uuid with control chars");

            // R9 P2 #4: Multiple URLs separated by fragment (#p|) redact EVERY URL in keys and values
            String chainedRedacted = TakuServices.redactSignedUrls("https://a.example/x?sig=ONE#p|https://b.example/y?sig=TWO");
            check("https://a.example/x?[redacted]#p|https://b.example/y?[redacted]".equals(chainedRedacted),
                    "redactSignedUrls redacts second URL after fragment separator: " + chainedRedacted);
            JSONObject chainedIn = new JSONObject()
                    .put("action", "call").put("service", "images").put("method", "POST").put("path", "/chained-urls")
                    .put("requestId", "req-chained-urls");
            JSONObject chainedRes = services.control(new JSONObject(chainedIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(chainedIn).pin));
            String chainedOut = chainedRes.toString();
            check(!chainedOut.contains("KEYONE") && !chainedOut.contains("KEYTWO")
                    && !chainedOut.contains("VALONE") && !chainedOut.contains("VALTWO"),
                    "scrubResponseValue redacts chained fragment URLs in both JSON keys and values");

            // R9 P3 #6: text/plain scalar literals remain strings (never coerced to boolean / JSON null / unquoted)
            JSONObject txtTrueIn = new JSONObject()
                    .put("action", "call").put("service", "images").put("method", "POST").put("path", "/text-true")
                    .put("requestId", "req-text-true");
            JSONObject txtTrueRes = services.control(new JSONObject(txtTrueIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(txtTrueIn).pin));
            check("true".equals(txtTrueRes.get("data")) && txtTrueRes.get("data") instanceof String,
                    "text/plain 'true' stays String rather than boolean");

            JSONObject txtNullIn = new JSONObject()
                    .put("action", "call").put("service", "images").put("method", "POST").put("path", "/text-null")
                    .put("requestId", "req-text-null");
            JSONObject txtNullRes = services.control(new JSONObject(txtNullIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(txtNullIn).pin));
            check("null".equals(txtNullRes.get("data")) && txtNullRes.get("data") instanceof String,
                    "text/plain 'null' stays String rather than JSON null");

            JSONObject txtQuotedIn = new JSONObject()
                    .put("action", "call").put("service", "images").put("method", "POST").put("path", "/text-quoted")
                    .put("requestId", "req-text-quoted");
            JSONObject txtQuotedRes = services.control(new JSONObject(txtQuotedIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(txtQuotedIn).pin));
            check("\"hello\"".equals(txtQuotedRes.get("data")),
                    "text/plain '\"hello\"' stays quoted String");

            // R9 P3 #7: Malformed non-null single-URL field fails when no valid alternative exists
            Path badFileUrlDir = allowedDir.resolve("images/bad-file-url");
            JSONObject badFileUrlIn = new JSONObject()
                    .put("action", "call").put("service", "images").put("method", "POST").put("path", "/bad-file-url")
                    .put("saveDir", badFileUrlDir.toString()).put("requestId", "req-bad-file-url");
            expectFailure(() -> services.control(new JSONObject(badFileUrlIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(badFileUrlIn).pin)),
                    "PAID_SAVE_FAILED", "malformed non-null file_url with null url fails with PAID_SAVE_FAILED");
            JSONObject badFileUrlRec = services.control(new JSONObject().put("action", "receipts").put("requestId", "req-bad-file-url"))
                    .getJSONArray("receipts").getJSONObject(0);
            check("save_failed".equals(badFileUrlRec.getString("state")),
                    "malformed single-URL manifest records save_failed receipt");
            expectIoError(() -> TakuServiceRequest.request("call", new JSONObject()
                    .put("service", "hyper3d").put("path", "/./status")),
                    "INVALID_ARGUMENT", "TakuServiceRequest rejects non-canonical /./status");
            expectIoError(() -> TakuServiceRequest.request("call", new JSONObject()
                    .put("service", "hyper3d").put("path", "/status/")),
                    "INVALID_ARGUMENT", "TakuServiceRequest rejects trailing-slash /status/");

            // Writer and loader enforce the same 256 KiB serialized receipt cap without discarding newest entries (R3 #3)
            java.util.LinkedHashMap<String, JSONObject> oversized = new java.util.LinkedHashMap<>();
            String longPath = "/data/local/agentos/work/" + "p".repeat(420) + ".glb";
            for (int i = 0; i < 64; i++) {
                JSONArray tenPaths = new JSONArray();
                for (int j = 0; j < 10; j++) {
                    tenPaths.put(new JSONObject().put("name", "f" + j + ".glb").put("path", longPath).put("bytes", 1234));
                }
                oversized.put("k" + i, new JSONObject()
                        .put("requestId", "big-" + i).put("accountSub", "user-sub-1")
                        .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                        .put("state", "succeeded").put("saved", tenPaths));
            }
            byte[] boundedJournal = TakuServices.serializeReceiptsBounded(oversized);
            check(boundedJournal.length <= TakuServices.MAX_RECEIPT_JOURNAL_BYTES,
                    "serialized receipt journal never exceeds 256 KiB loader limit (" + boundedJournal.length + " B)");
            check(new String(boundedJournal, StandardCharsets.UTF_8).contains("big-63"),
                    "receipt byte-cap eviction keeps newest receipts intact");

            // Receipt persistence failure BEFORE paid dispatch aborts with STORAGE_ERROR and zero upstream hits (R3 #3)
            Path roParent = Files.createDirectories(tempRoot.resolve("ro-receipts"));
            Path roStage = Files.createDirectories(roParent.resolve("stage"));
            roParent.toFile().setWritable(false, false);
            try {
                TakuServices roSvc = new TakuServices(
                        gateway.base(), supplier, Collections.singletonList(allowedDir.toFile()),
                        roStage.toFile(), true, InetAddress::getAllByName, null);
                int rodinBeforeRo = gateway.countPath("/service/hyper3d/rodin");
                JSONObject roIn = new JSONObject()
                        .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                        .put("fields", new JSONObject().put("tier", "Gen-2.5-High")).put("requestId", "req-ro-abort");
                TakuServices.PreparedCall roPrep = roSvc.prepareCall(roIn);
                expectFailure(() -> roSvc.control(new JSONObject(roIn.toString())
                        .put("confirmed", true).put("pin", roPrep.pin)),
                        "STORAGE_ERROR", "unwritable receipt journal aborts paid dispatch before contacting upstream");
                check(gateway.countPath("/service/hyper3d/rodin") == rodinBeforeRo,
                        "receipt persistence failure sends ZERO paid upstream requests");
                check(Files.list(roParent).noneMatch(p -> p.getFileName().toString().endsWith(".tmp")),
                        "failed receipt persistence leaks ZERO temporary files");
            } finally {
                roParent.toFile().setWritable(true, false);
            }

            // Partial multi-artifact downloads: free /download stages first (never touches saveDir on failure!);
            // paid call preserves & reports saved files — including when 2nd image times out (R3 #8, R4 #3, R4 #5)
            Path freePartialDir = allowedDir.resolve("3d/free-partial");
            gateway.failPreview500 = true;
            expectFailure(() -> services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/download")
                    .put("body", new JSONObject().put("task_uuid", "task-uuid-42"))
                    .put("saveDir", freePartialDir.toString())),
                    "DOWNLOAD_FAILED", "free /download failing on artifact 2 fails");
            check(!Files.exists(freePartialDir),
                    "two-phase free /download leaves saveDir completely untouched when artifact 2 fails");
            gateway.failPreview500 = false;
            JSONObject cleanRetry = services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/download")
                    .put("body", new JSONObject().put("task_uuid", "task-uuid-42"))
                    .put("saveDir", freePartialDir.toString()));
            check("base_basic_pbr.glb".equals(cleanRetry.getJSONArray("saved").getJSONObject(0).getString("name")),
                    "free /download retry after rollback writes clean filename with no _1 duplicate");

            Path paidPartialDir = allowedDir.resolve("images/paid-partial");
            JSONObject paidMultiIn = new JSONObject()
                    .put("action", "call").put("service", "images").put("method", "POST").put("path", "/multi")
                    .put("saveDir", paidPartialDir.toString()).put("requestId", "req-paid-partial-multi");
            TakuServices.PreparedCall paidMultiPrep = services.prepareCall(paidMultiIn);
            TakuServices.Failure paidMultiFail = expectFailure(() -> services.control(new JSONObject(paidMultiIn.toString())
                    .put("confirmed", true).put("pin", paidMultiPrep.pin)),
                    "PAID_SAVE_FAILED", "paid multi-artifact failing on image 2 returns PAID_SAVE_FAILED");
            check(Files.exists(paidPartialDir.resolve("img0.png")),
                    "paid multi-artifact failure preserves already-downloaded paid file");
            check(paidMultiFail.getMessage().contains("img0.png"),
                    "PAID_SAVE_FAILED message reports already-saved paid file paths");
            JSONObject partialReceipt = services.control(new JSONObject().put("action", "receipts").put("requestId", "req-paid-partial-multi"))
                    .getJSONArray("receipts").getJSONObject(0);
            check("save_failed".equals(partialReceipt.getString("state"))
                    && "img-job-9".equals(partialReceipt.getString("taskUuid"))
                    && partialReceipt.getJSONArray("saved").length() == 1
                    && partialReceipt.getJSONArray("saved").getJSONObject(0).getString("path").endsWith("img0.png"),
                    "save_failed receipt preserves taskUuid and already-saved partial artifacts");

            // Post-2xx paid multi-artifact TIMEOUT on 2nd image MUST keep PAID_SAVE_FAILED (not OUTCOME_UNKNOWN) (R4 #5)
            Path paidTimeoutDir = allowedDir.resolve("images/paid-timeout");
            JSONObject paidTimeoutIn = new JSONObject()
                    .put("action", "call").put("service", "images").put("method", "POST").put("path", "/multi")
                    .put("saveDir", paidTimeoutDir.toString()).put("requestId", "req-paid-timeout-multi");
            TakuServices.PreparedCall paidTimeoutPrep = services.prepareCall(paidTimeoutIn);
            gateway.trickleFailImage = true;
            TakuServices.Failure paidTimeoutFail = expectFailure(() -> services.control(new JSONObject(paidTimeoutIn.toString())
                    .put("confirmed", true).put("pin", paidTimeoutPrep.pin).put("deadlineMs", 1000)),
                    "PAID_SAVE_FAILED", "post-2xx paid artifact timeout preserves PAID_SAVE_FAILED instead of OUTCOME_UNKNOWN");
            gateway.trickleFailImage = false;
            check(paidTimeoutFail.getMessage().contains("img0.png") && Files.exists(paidTimeoutDir.resolve("img0.png")),
                    "post-2xx paid artifact timeout preserves and reports already-saved img0.png");

            // Generic paid artifact list exceeding 10 items MUST fail explicitly instead of silently dropping items 11+ (R4 #9)
            Path paidElevenDir = allowedDir.resolve("images/paid-eleven");
            JSONObject paidElevenIn = new JSONObject()
                    .put("action", "call").put("service", "images").put("method", "POST").put("path", "/eleven")
                    .put("saveDir", paidElevenDir.toString()).put("requestId", "req-paid-eleven");
            TakuServices.PreparedCall paidElevenPrep = services.prepareCall(paidElevenIn);
            TakuServices.Failure elevenFail = expectFailure(() -> services.control(new JSONObject(paidElevenIn.toString())
                    .put("confirmed", true).put("pin", paidElevenPrep.pin)),
                    "PAID_SAVE_FAILED", "generic paid list >10 artifacts fails explicitly instead of silently dropping");
            check(elevenFail.getMessage().contains("10"), "exceeded generic artifact list mentions 10-file cap");

            // Default allowed roots match SELinux-accessible taku_data_file paths only (R4 #4)
            List<File> defRoots = TakuServices.defaultAllowedRoots();
            check(defRoots.size() == 2
                    && "/data/local/agentos/work".equals(defRoots.get(0).getPath())
                    && "/data/local/agentos/tmp".equals(defRoots.get(1).getPath()),
                    "defaultAllowedRoots includes only SELinux-accessible /data/local/agentos/{work,tmp}");

            // Concurrent upload staging never drops shared stagingRoot permissions to 0000 (R4 #8)
            List<Thread> stageThreads = new ArrayList<>();
            AtomicReference<Throwable> stageErr = new AtomicReference<>();
            for (int t = 0; t < 6; t++) {
                Thread worker = new Thread(() -> {
                    try {
                        TakuServices.PreparedCall p = services.prepareCall(rodinInput, true, () -> false);
                        services.releaseStage(p.stageId);
                    } catch (Throwable err) {
                        stageErr.compareAndSet(null, err);
                    }
                });
                stageThreads.add(worker);
                worker.start();
            }
            for (Thread worker : stageThreads) worker.join(5000);
            check(stageErr.get() == null, "concurrent upload staging succeeds without permission race: " + stageErr.get());

            // Search-only parent directory (0111, simulating Android 0751 /data/local) allows child root upload & save (R3 #1)
            Path searchOnlyParent = Files.createDirectories(tempRoot.resolve("search-only-parent"));
            Path childRoot = Files.createDirectories(searchOnlyParent.resolve("work"));
            Path childInput = childRoot.resolve("in.png");
            Files.write(childInput, originalPng);
            searchOnlyParent.toFile().setReadable(false, false);
            try {
                TakuServices childRootSvc = new TakuServices(
                        gateway.base(), supplier, Collections.singletonList(childRoot.toFile()),
                        stagingDir.toFile(), true, InetAddress::getAllByName, null);
                TakuServices.PreparedCall childUp = childRootSvc.prepareCall(new JSONObject()
                        .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                        .put("files", new JSONArray().put(new JSONObject().put("field", "images").put("path", childInput.toString()))));
                check(childUp.files.size() == 1 && childUp.files.get(0).length == originalPng.length,
                        "upload succeeds under search-only (non-readable) parent directory");
                childRootSvc.releaseStage(childUp.stageId);
                JSONObject childDl = childRootSvc.control(new JSONObject()
                        .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/download")
                        .put("body", new JSONObject().put("task_uuid", "task-uuid-42"))
                        .put("saveDir", childRoot.resolve("out").toString()));
                check(childDl.getJSONArray("saved").length() == 2,
                        "artifact save succeeds under search-only (non-readable) parent directory");
            } finally {
                searchOnlyParent.toFile().setReadable(true, false);
            }

            // Stage TTL expiry is enforced at claim time even without concurrent calls
            TakuServices shortTtl = new TakuServices(
                    gateway.base(), supplier, Collections.singletonList(allowedDir.toFile()),
                    stagingDir.toFile(), true, InetAddress::getAllByName, null, TimeUnit.MILLISECONDS.toNanos(10), PhoneNetwork.SYSTEM);
            TakuServices.PreparedCall ttlPrep = shortTtl.prepareCall(rodinInput, true, () -> false);
            Thread.sleep(30);
            expectFailure(() -> shortTtl.control(new JSONObject(rodinInput.toString())
                    .put("confirmed", true).put("pin", ttlPrep.pin).put("stageId", ttlPrep.stageId)),
                    "STALE_CONFIRMATION", "expired staged upload rejected at claim time");
            check(!Files.exists(stagingDir.resolve(ttlPrep.stageId)), "expired stage cleaned on rejected claim");

            // 7. Paid GET + POST OUTCOME_UNKNOWN protection (#8)
            JSONObject paidGet = new JSONObject()
                    .put("action", "call")
                    .put("service", "airbnb")
                    .put("method", "GET")
                    .put("path", "/autocomplete")
                    .put("query", new JSONObject().put("q", "tokyo"));
            TakuServices.PreparedCall getPrep = services.prepareCall(paidGet);
            JSONObject getCard = PhoneConfirmation.validate(PhoneConfirmation.Origin.TAKU_SERVICE, TakuServiceTools.card(getPrep));
            check(getCard.toString().contains("tokyo"), "paid GET card shows full query parameters (#7)");
            check(getCard.getJSONArray("fields").getJSONObject(0).getString("value").equals("Billed in Taku credits"),
                    "a billable call without a known price keeps the card's billing notice");

            gateway.dropGetPaid = true;
            int reqsBeforeGetDrop = gateway.requests.size();
            JSONObject getDropIn = new JSONObject(paidGet.toString()).put("requestId", "req-get-drop");
            TakuServices.Failure getDropFail = expectFailure(() -> services.control(new JSONObject(getDropIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(getDropIn).pin)),
                    "OUTCOME_UNKNOWN", "paid GET dropped socket maps to OUTCOME_UNKNOWN");
            check(getDropFail.getMessage().contains("req-get-drop"), "paid GET OUTCOME_UNKNOWN includes requestId");
            for (int i = reqsBeforeGetDrop; i < gateway.requests.size(); i++) {
                check("req-get-drop".equals(gateway.requests.get(i).requestId),
                        "any transport-level GET attempt preserves identical X-Request-Id");
            }
            gateway.dropGetPaid = false;

            gateway.getPaidStatus = 502;
            int getBefore502 = gateway.countPath("/service/airbnb/autocomplete");
            JSONObject get502In = new JSONObject(paidGet.toString()).put("requestId", "req-get-502");
            expectFailure(() -> services.control(new JSONObject(get502In.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(get502In).pin)),
                    "OUTCOME_UNKNOWN", "paid GET 502 maps to OUTCOME_UNKNOWN");
            check(gateway.countPath("/service/airbnb/autocomplete") == getBefore502 + 1, "paid GET 502 never retries");
            gateway.getPaidStatus = 200;

            gateway.slowMs = 1500;
            int getBeforeTimeout = gateway.countPath("/service/airbnb/autocomplete");
            JSONObject getTimeoutIn = new JSONObject(paidGet.toString()).put("requestId", "req-get-timeout");
            TakuServices.Failure getTimeoutFail = expectFailure(() -> services.control(new JSONObject(getTimeoutIn.toString())
                    .put("confirmed", true).put("pin", services.prepareCall(getTimeoutIn).pin)
                    .put("deadlineMs", 1000)),
                    "OUTCOME_UNKNOWN", "paid GET timeout maps to OUTCOME_UNKNOWN");
            check(getTimeoutFail.getMessage().contains("req-get-timeout"), "paid GET timeout carries requestId");
            check(gateway.countPath("/service/airbnb/autocomplete") == getBeforeTimeout + 1, "paid GET timeout never retries");
            gateway.slowMs = 0;

            // Colliding raw keys, query vs field collisions, reversible whitespace/empty escaping, long keys, and overflow (R3 #5)
            String longKey = "very_long_parameter_name_exceeding_sixty_two_characters_1234567890_end";
            TakuServices.PreparedCall collidePrep = services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("query", new JSONObject().put("query", "qval").put("mode", "fast"))
                    .put("fields", new JSONObject()
                            .put("query", "fval")
                            .put("imageSize", "1024")
                            .put("image_size", "512")
                            .put("empty_param", "")
                            .put("literal_empty", "(empty)")
                            .put("space_param", "   ")
                            .put(longKey, "longVal")));
            JSONObject collideCard = PhoneConfirmation.validate(PhoneConfirmation.Origin.TAKU_SERVICE, TakuServiceTools.card(collidePrep));
            String cardText = collideCard.toString();
            check(cardText.contains("Query.query") && cardText.contains("qval")
                    && cardText.contains("Field.query") && cardText.contains("fval")
                    && cardText.contains("Field.imageSize") && cardText.contains("1024")
                    && cardText.contains("Field.image_size") && cardText.contains("512")
                    && cardText.contains("Field.empty_param") && cardText.contains("Field.literal_empty")
                    && cardText.contains("Field.space_param") && cardText.contains("\\\\u0020")
                    && cardText.contains("Field." + longKey) && cardText.contains("longVal"),
                    "confirmation card preserves all colliding raw keys, sources, escaped empty/whitespace values, and long keys");
            check(!cardText.contains("Other details"), "nine colliding parameters each keep a row of their own");

            // Distinct whitespace / empty / bidi values MUST render distinctly on confirmation cards (R3 #5)
            TakuServices.PreparedCall singleSpace = services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("fields", new JSONObject().put("prompt", "a b")));
            TakuServices.PreparedCall doubleSpace = services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("fields", new JSONObject().put("prompt", "a  b")));
            TakuServices.PreparedCall emptyVal = services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("fields", new JSONObject().put("prompt", "")));
            TakuServices.PreparedCall literalEmptyVal = services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("fields", new JSONObject().put("prompt", "(empty)")));
            check(!TakuServiceTools.card(singleSpace).toString().equals(TakuServiceTools.card(doubleSpace).toString()),
                    "confirmation card distinguishes single vs double spaces");
            check(!TakuServiceTools.card(emptyVal).toString().equals(TakuServiceTools.card(literalEmptyVal).toString()),
                    "confirmation card distinguishes empty string from literal (empty)");

            // Supplementary-plane Unicode Character.FORMAT (Tag char U+E0061) is escaped by code point (R4 #10)
            String tagEscaped = TakuServiceTools.escapeLiteral("hi\uDB40\uDC61!");
            check(tagEscaped.equals("\"hi\\udb40\\udc61!\""),
                    "supplementary-plane FORMAT code point U+E0061 is escaped cleanly: " + tagEscaped);

            // Escaped expansion counts toward card limit (2,000 spaces -> 12,002 escaped chars > 22 rows of 500)
            TakuServices.PreparedCall escapedOverflow = services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("fields", new JSONObject().put("prompt", " ".repeat(2000))));
            expectFailure(() -> TakuServiceTools.card(escapedOverflow), "TOO_LARGE_TO_CONFIRM",
                    "card enforces display limit after escaping");

            // Oversized prompt triggers TOO_LARGE_TO_CONFIRM (#7)
            StringBuilder hugePrompt = new StringBuilder();
            for (int i = 0; i < 12_000; i++) hugePrompt.append('a');
            TakuServices.PreparedCall hugePrep = services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("fields", new JSONObject().put("tier", "Gen-2.5-High").put("prompt", hugePrompt.toString())));
            expectFailure(() -> TakuServiceTools.card(hugePrep), "TOO_LARGE_TO_CONFIRM",
                    "card refuses rather than hiding parameters");

            // Unified 32 KiB UTF-8 byte body check across broker, model tool, and OpenAccess
            String multiByteJson = "{\"prompt\":\"" + "你".repeat(11_500) + "\"}"; // 11,514 chars < 32,000, but > 34,500 UTF-8 bytes
            expectFailure(() -> services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("body", new JSONObject(multiByteJson))),
                    "PAYLOAD_TOO_LARGE", "TakuServices enforces 32 KiB UTF-8 byte body limit");
            expectFailure(() -> TakuServiceTools.toCallControl(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("json_body", multiByteJson)),
                    "PAYLOAD_TOO_LARGE", "TakuServiceTools enforces 32 KiB UTF-8 byte body limit");
            expectIoError(() -> TakuServiceRequest.request("call", new JSONObject()
                    .put("service", "hyper3d").put("path", "/rodin")
                    .put("body", new JSONObject(multiByteJson))),
                    "PAYLOAD_TOO_LARGE", "TakuServiceRequest enforces 32 KiB UTF-8 byte body limit");

            // 8. Directory symlink swap during download rejected (#4)
            Path swapParent = allowedDir.resolve("swap-test");
            Files.createDirectories(swapParent);
            Path realSub = swapParent.resolve("out");
            Files.createDirectories(realSub);
            gateway.onDownloadArtifactHook = () -> {
                try {
                    // Swap directory to a symlink pointing outside allowedDir mid-download
                    Files.deleteIfExists(realSub);
                    Files.createSymbolicLink(realSub, outsideDir);
                } catch (IOException ignored) {
                }
            };
            expectFailure(() -> services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/download")
                    .put("body", new JSONObject().put("task_uuid", "task-uuid-42"))
                    .put("saveDir", realSub.toString())),
                    "PATH_NOT_ALLOWED", "parent directory swapped to symlink during download is rejected");
            gateway.onDownloadArtifactHook = null;
            check(Files.list(outsideDir).findAny().isEmpty(), "symlink swap wrote ZERO files outside allowedDir");

            // Path traversal & symlink upload rejected (#4)
            Path outsideFile = outsideDir.resolve("secret.png");
            Files.write(outsideFile, originalPng);
            Path symlinkUpload = allowedDir.resolve("escape.png");
            Files.createSymbolicLink(symlinkUpload, outsideFile);
            expectFailure(() -> services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("files", new JSONArray().put(new JSONObject().put("field", "images").put("path", symlinkUpload.toString())))),
                    "PATH_NOT_ALLOWED", "symlink upload rejected");
            expectFailure(() -> services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("files", new JSONArray().put(new JSONObject().put("field", "images")
                            .put("path", allowedDir.toString() + "/../outside/secret.png")))),
                    "PATH_NOT_ALLOWED", "dot-dot upload rejected");

            // 9. Pinned DNS SSRF defense & redirect rebinding (#10)
            testProxySetting(tempRoot);
            testAutomaticProxy(tempRoot);
            testPhoneProxy(gateway, supplier, allowedDir, tempRoot);
            testPublicPictures(gateway, tempRoot);
            TakuServices strictDefault = new TakuServices(
                    gateway.base(), supplier, Collections.singletonList(allowedDir.toFile()),
                    stagingDir.toFile(), false, InetAddress::getAllByName, null);
            expectFailure(() -> strictDefault.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/download")
                    .put("body", new JSONObject().put("task_uuid", "task-uuid-42"))
                    .put("saveDir", allowedDir.resolve("3d/strict").toString())),
                    "DOWNLOAD_BLOCKED", "strict mode blocks non-HTTPS loopback artifact URL");

            // Simulated HTTPS -> 302 redirect to DNS-rebound private IP
            HttpServer redirectTarget = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            redirectTarget.createContext("/start", ex -> {
                ex.getResponseHeaders().set("Location", "https://internal.rebind.example/secret.glb");
                ex.sendResponseHeaders(302, -1);
                ex.close();
            });
            redirectTarget.createContext("/downgrade", ex -> {
                ex.getResponseHeaders().set("Location", "http://cdn.public.example/a.glb");
                ex.sendResponseHeaders(302, -1);
                ex.close();
            });
            redirectTarget.start();
            try {
                TakuServices.DnsResolver fakeDns = host -> {
                    if ("cdn.public.example".equals(host)) return new InetAddress[]{InetAddress.getByName("1.1.1.1")};
                    if ("internal.rebind.example".equals(host)) return new InetAddress[]{InetAddress.getByName("127.0.0.1")};
                    if ("nat64.rebind.example".equals(host)) return new InetAddress[]{InetAddress.getByName("64:ff9b::a00:1")};
                    if ("sixtofour.rebind.example".equals(host)) return new InetAddress[]{InetAddress.getByName("2002:a00:1::")};
                    if ("v4compat.rebind.example".equals(host)) return new InetAddress[]{InetAddress.getByName("::a00:1")};
                    if ("future.rebind.example".equals(host)) return new InetAddress[]{InetAddress.getByName("240.0.0.1")};
                    if ("bcast.rebind.example".equals(host)) return new InetAddress[]{InetAddress.getByName("255.255.255.255")};
                    if ("ietf.rebind.example".equals(host)) return new InetAddress[]{InetAddress.getByName("192.0.0.1")};
                    if ("bench.rebind.example".equals(host)) return new InetAddress[]{InetAddress.getByName("198.18.0.1")};
                    throw new java.net.UnknownHostException(host);
                };
                TakuServices.DownloadConnector fakeConn = (uri, addrs, sockets) -> {
                    check("1.1.1.1".equals(addrs.get(0).getHostAddress()), "connector only called with validated public IP");
                    URI local = URI.create("http://127.0.0.1:" + redirectTarget.getAddress().getPort() + uri.getPath());
                    return (HttpURLConnection) local.toURL().openConnection(java.net.Proxy.NO_PROXY);
                };
                HttpServer manifestServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                AtomicReference<String> manifestUrl = new AtomicReference<>("https://cdn.public.example/start");
                manifestServer.createContext("/service/hyper3d/download", ex -> {
                    byte[] resp = ("{\"list\":[{\"name\":\"m.glb\",\"url\":\"" + manifestUrl.get() + "\"}]}")
                            .getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().set("Content-Type", "application/json");
                    ex.sendResponseHeaders(201, resp.length);
                    ex.getResponseBody().write(resp);
                    ex.close();
                });
                manifestServer.start();
                try {
                    TakuServices pinnedSvc = new TakuServices(
                            "http://127.0.0.1:" + manifestServer.getAddress().getPort(),
                            supplier, Collections.singletonList(allowedDir.toFile()),
                            stagingDir.toFile(), false, fakeDns, fakeConn);
                    expectFailure(() -> pinnedSvc.control(new JSONObject()
                            .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/download")
                            .put("body", new JSONObject().put("task_uuid", "t1"))
                            .put("saveDir", allowedDir.resolve("3d/redir1").toString())),
                            "DOWNLOAD_BLOCKED", "HTTPS redirect to private IP blocked");
                    manifestUrl.set("https://cdn.public.example/downgrade");
                    expectFailure(() -> pinnedSvc.control(new JSONObject()
                            .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/download")
                            .put("body", new JSONObject().put("task_uuid", "t1"))
                            .put("saveDir", allowedDir.resolve("3d/redir2").toString())),
                            "DOWNLOAD_BLOCKED", "HTTPS-to-HTTP redirect downgrade blocked");
                    String[] blockedArtifactUrls = new String[] {
                            "https://nat64.rebind.example/a.glb",
                            "https://sixtofour.rebind.example/a.glb",
                            "https://v4compat.rebind.example/a.glb",
                            "https://future.rebind.example/a.glb",
                            "https://bcast.rebind.example/a.glb",
                            "https://ietf.rebind.example/a.glb",
                            "https://bench.rebind.example/a.glb",
                            "https://user:pass@cdn.public.example/a.glb",
                            "https://cdn.public.example:8443/a.glb"
                    };
                    for (int uIdx = 0; uIdx < blockedArtifactUrls.length; uIdx++) {
                        manifestUrl.set(blockedArtifactUrls[uIdx]);
                        Path targetDir = allowedDir.resolve("3d/blk-" + uIdx);
                        expectFailure(() -> pinnedSvc.control(new JSONObject()
                                .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/download")
                                .put("body", new JSONObject().put("task_uuid", "t1"))
                                .put("saveDir", targetDir.toString())),
                                "DOWNLOAD_BLOCKED", "blocked artifact URL: " + blockedArtifactUrls[uIdx]);
                    }
                } finally {
                    manifestServer.stop(0);
                }
            } finally {
                redirectTarget.stop(0);
            }

            // 10. Active end-to-end deadline (slow trickle & token timeout budget) & cancellation (#9, #14, R3 #7)
            gateway.slowMs = 1500;
            lastTokenTimeoutMs.set(-1);
            expectFailure(() -> services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/status")
                    .put("body", new JSONObject().put("subscription_key", "k"))
                    .put("deadlineMs", 1000)),
                    "TIMEOUT", "free call exceeding deadlineMs returns TIMEOUT");
            check(lastTokenTimeoutMs.get() > 0 && lastTokenTimeoutMs.get() <= 1000,
                    "token lookup receives bounded remaining deadlineMs budget");
            gateway.slowMs = 0;

            gateway.trickleStatus = true;
            long trickleStart = System.nanoTime();
            expectFailure(() -> services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/status")
                    .put("body", new JSONObject().put("subscription_key", "k"))
                    .put("deadlineMs", 1000)),
                    "TIMEOUT", "slow trickle response is actively terminated at deadlineMs");
            long trickleElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - trickleStart);
            check(trickleElapsedMs < 2500, "active deadline aborted 4.5s slow trickle promptly (" + trickleElapsedMs + " ms)");
            gateway.trickleStatus = false;

            AtomicBoolean cancelled = new AtomicBoolean(true);
            int statusBeforeCancel = gateway.countPath("/service/hyper3d/status");
            expectFailure(() -> services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/status")
                    .put("body", new JSONObject().put("subscription_key", "k")), cancelled::get),
                    "TURN_NOT_ACTIVE", "cancelled turn aborts before sending");
            check(gateway.countPath("/service/hyper3d/status") == statusBeforeCancel, "cancelled call sent zero upstream requests");

            // Post-receipt-persist cancellation aborts BEFORE any network call and marks receipt failed (R4 #1)
            JSONObject cancelPostPersistIn = new JSONObject(paidGet.toString()).put("requestId", "req-cancel-post-persist");
            TakuServices.PreparedCall cancelPostPrep = services.prepareCall(cancelPostPersistIn);
            AtomicInteger cancelProbe = new AtomicInteger();
            int getBeforeCancelPersist = gateway.countPath("/service/airbnb/autocomplete");
            expectFailure(() -> services.control(new JSONObject(cancelPostPersistIn.toString())
                    .put("confirmed", true).put("pin", cancelPostPrep.pin), () -> cancelProbe.incrementAndGet() >= 5),
                    "TURN_NOT_ACTIVE", "cancellation after receipt fsync aborts before network send");
            check(gateway.countPath("/service/airbnb/autocomplete") == getBeforeCancelPersist,
                    "post-persist cancellation sent ZERO upstream requests");
            JSONObject cancelledRec = services.control(new JSONObject().put("action", "receipts").put("requestId", "req-cancel-post-persist"))
                    .getJSONArray("receipts").getJSONObject(0);
            check("failed".equals(cancelledRec.getString("state"))
                    && "TURN_NOT_ACTIVE".equals(cancelledRec.getString("errorCode")),
                    "post-persist cancellation settles receipt as failed (not stuck transmitted)");

            // Slow external DNS lookup is bounded by remaining deadlineMs (R4 #7)
            TakuServices slowDnsSvc = new TakuServices(
                    gateway.base(), supplier, Collections.singletonList(allowedDir.toFile()),
                    stagingDir.toFile(), true, host -> {
                        try {
                            Thread.sleep(3000);
                        } catch (InterruptedException ignored) {
                        }
                        return InetAddress.getAllByName(host);
                    }, null);
            long dnsStart = System.nanoTime();
            expectFailure(() -> slowDnsSvc.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/download")
                    .put("body", new JSONObject().put("task_uuid", "task-uuid-42"))
                    .put("saveDir", allowedDir.resolve("3d/slow-dns").toString())
                    .put("deadlineMs", 1000)),
                    "TIMEOUT", "slow external DNS lookup aborts at deadlineMs");
            check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - dnsStart) < 2500,
                    "bounded DNS lookup aborts promptly instead of waiting 3s");

            // Mid-download cancellation leaves zero partial files in saveDir
            Path cancelDir = allowedDir.resolve("3d/cancelled");
            AtomicBoolean cancelMid = new AtomicBoolean(false);
            gateway.onDownloadArtifactHook = () -> cancelMid.set(true);
            expectFailure(() -> services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/download")
                    .put("body", new JSONObject().put("task_uuid", "task-uuid-42"))
                    .put("saveDir", cancelDir.toString()), cancelMid::get),
                    "TURN_NOT_ACTIVE", "mid-download cancellation aborts cleanly");
            gateway.onDownloadArtifactHook = null;
            check(!Files.exists(cancelDir) || Files.list(cancelDir).findAny().isEmpty(),
                    "cancelled download leaves ZERO partial or .part files in saveDir");

            // 11. Permission mode rules on TakuServiceTools (#2)
            TakuServices.PreparedCall dlPrep = services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/download")
                    .put("body", new JSONObject().put("task_uuid", "task-uuid-42"))
                    .put("saveDir", allowedDir.resolve("3d/mode").toString()));
            TakuServices.PreparedCall stPrep = services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/status")
                    .put("body", new JSONObject().put("subscription_key", "k")));
            check(TakuServiceTools.refusal("readOnly", dlPrep) != null, "readOnly blocks disk-writing /download");
            check(TakuServiceTools.refusal("readOnly", stPrep) != null, "readOnly blocks free /status");
            check(TakuServiceTools.requiresConfirmation("ask", dlPrep), "ask mode confirms disk-writing /download");
            check(TakuServiceTools.requiresConfirmation("ask", stPrep), "ask mode confirms free /status");
            check(!TakuServiceTools.requiresConfirmation("full", dlPrep), "full mode runs free /download directly");
            check(!TakuServiceTools.requiresConfirmation("full", stPrep), "full mode runs free /status directly");
            check(TakuServiceTools.requiresConfirmation("full", getPrep), "full mode always confirms paid call");

            // 12. P0 UiConfirmationVouchers one-time consumption, binding & open-access bucket isolation (#1)
            String uiProtected = UiConfirmationVouchers.issue("ui-keep-1", "thread-ui", "turn-ui", "confirm");
            for (int i = 0; i < 70; i++) {
                UiConfirmationVouchers.issue("oa:burst-" + i, "open-access", "", "takuService:catalog");
            }
            check(UiConfirmationVouchers.consume("ui-keep-1", "thread-ui", "turn-ui", "confirm", uiProtected),
                    "OpenAccess voucher burst never evicts UI confirmation voucher");
            String voucher = UiConfirmationVouchers.issue("key-1", "thread-1", "turn-1", "confirm");
            check(voucher.length() == 64, "voucher is 256-bit hex");
            check(!UiConfirmationVouchers.consume("key-1", "thread-1", "turn-1", "confirm", "wrong"),
                    "wrong voucher rejected");
            check(!UiConfirmationVouchers.consume("key-1", "thread-2", "turn-1", "confirm", voucher),
                    "wrong threadId rejected without consuming valid entry");
            check(!UiConfirmationVouchers.consume("key-1", "thread-1", "turn-2", "confirm", voucher),
                    "wrong turnId rejected");
            check(!UiConfirmationVouchers.consume("key-1", "thread-1", "turn-1", "cancel", voucher),
                    "wrong decision rejected");
            check(UiConfirmationVouchers.consume("key-1", "thread-1", "turn-1", "confirm", voucher),
                    "exact UI voucher consumed once");
            check(!UiConfirmationVouchers.consume("key-1", "thread-1", "turn-1", "confirm", voucher),
                    "replayed UI voucher rejected");

            // 13. OpenAccess TakuServiceRequest & AgentOpenAccessPolicy (#1, #12, #14, #15)
            JSONObject normalizedReq = TakuServiceRequest.request("call", new JSONObject()
                    .put("service", "hyper3d").put("path", "/service/hyper3d/status")
                    .put("body", new JSONObject().put("subscription_key", "k")));
            check("/status".equals(normalizedReq.getString("path")), "OpenAccess normalizes full /service/<id>/... path");
            expectIoError(() -> TakuServiceRequest.request("call", new JSONObject()
                    .put("service", "hyper3d").put("path", "/rodin").put("confirmed", true)),
                    "UNSUPPORTED_PARAMETER", "OpenAccess rejects confirmed");
            expectIoError(() -> TakuServiceRequest.request("call", new JSONObject()
                    .put("service", "hyper3d").put("path", "/rodin").put("pin", "abc")),
                    "UNSUPPORTED_PARAMETER", "OpenAccess rejects pin");
            expectIoError(() -> TakuServiceRequest.request("call", new JSONObject()
                    .put("service", "hyper3d").put("path", "/rodin").put("stageId", "s1")),
                    "UNSUPPORTED_PARAMETER", "OpenAccess rejects stageId");
            expectIoError(() -> TakuServiceRequest.request("call", new JSONObject()
                    .put("service", "hyper3d").put("path", "/download").put("saveTo", "/sdcard/a")),
                    "UNSUPPORTED_PARAMETER", "OpenAccess rejects saveTo");
            expectIoError(() -> TakuServiceRequest.request("call", new JSONObject()
                    .put("service", "hyper3d").put("path", "/service/other/status")),
                    "INVALID_ARGUMENT", "OpenAccess rejects mismatched /service/<other>/ path");

            JSONObject receiptsReq = TakuServiceRequest.request("receipts", new JSONObject().put("requestId", "req-1"));
            check("receipts".equals(receiptsReq.getString("action")) && "req-1".equals(receiptsReq.getString("requestId")),
                    "OpenAccess accepts receipts action");
            check(TakuServiceRequest.isAllowedOpenAccessCaller(0)
                    && TakuServiceRequest.isAllowedOpenAccessCaller(2000)
                    && !TakuServiceRequest.isAllowedOpenAccessCaller(1000)
                    && !TakuServiceRequest.isAllowedOpenAccessCaller(10123),
                    "OpenAccess taku_service/* restricts callers to external root/shell (rejects SYSTEM_UID worker & apps)");
            check("taku.root".equals(AgentOpenAccessPolicy.requiredScope("taku_service/catalog")), "taku_service requires root scope");
            check("PERMISSION_DENIED".equals(AgentOpenAccessPolicy.denial("taku_service/call", false, s -> true)),
                    "third-party app denied even with root grant");
            check(AgentOpenAccessPolicy.denial("taku_service/call", true, s -> false) == null,
                    "trusted caller allowed for taku_service/call");

            verifyVinylBatch(tempRoot.resolve("vinyl-batch"));
            verifyClawBatches(tempRoot.resolve("cv"));
            verifyRodinSubmittedNotice(tempRoot.resolve("rodin-notice"));
            verifyClawPipeline(tempRoot.resolve("cp"));
            verifyAsyncClaw(tempRoot.resolve("async"));
            verifyClawBudget(tempRoot.resolve("cb"));
            verifyPendingWindow(tempRoot.resolve("wp"));
            verifyPngIntegrity(tempRoot.resolve("wi"));
            int caseNumber=0;
            for (String scenario : List.of("normal","image","opaque","capacity","conflict","charged","billing",
                    "repeated","credits","throttle","unknown","invalid","cancel","payment","header","key","subscription",
                    "parallel","outage","empty","incomplete","contradictory"))
                verifyModelWindow(tempRoot.resolve("w"+caseNumber++),scenario,false);
            for (int onDisk : List.of(0,3,4)) verifyClawCredits(tempRoot.resolve("c"+onDisk),onDisk);
            verifyRodinBatch(tempRoot.resolve("rodin-batch"));
            System.out.println("TakuServicesTest: " + checks + " checks passed");
        } finally {
            services.releaseAllStages();
            gateway.close();
            try (var walk = Files.walk(tempRoot)) {
                List<Path> paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
                for (Path p : paths) Files.deleteIfExists(p);
            }
        }
    }
}

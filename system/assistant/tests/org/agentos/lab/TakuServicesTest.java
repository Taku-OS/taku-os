package org.agentos.lab;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.agentos.assistant.AgentOpenAccessPolicy;
import org.agentos.assistant.TakuServiceRequest;
import org.agentos.assistant.UiConfirmationVouchers;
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
        final List<RecordedRequest> requests = new ArrayList<>();
        volatile String expectedToken;
        volatile int rodinStatus = 201;
        volatile boolean rodinUpstream401;
        volatile boolean dropRodin;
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
        volatile long slowMs;
        volatile Runnable onDownloadArtifactHook;

        FakeGateway(String token) throws Exception {
            this.expectedToken = token;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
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
                    sendBytes(exchange, 200, "image/webp", previewBytes);
                    return;
                }
                if (path.startsWith("/service/")) {
                    if (!("Bearer " + expectedToken).equals(auth)) {
                        // Exact taku-workers userAuth 401 response shape.
                        sendJson(exchange, 401, new JSONObject().put("error", "Unauthorized"));
                        return;
                    }
                    if (path.startsWith("/service/hyper3d/rodin")) {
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
                            sendJson(exchange, 409, new JSONObject().put("error", "request_id_conflict"));
                            return;
                        }
                        if (rodinStatus >= 400) {
                            sendJson(exchange, rodinStatus, new JSONObject().put("message", "upstream failed https://cdn.example/f?sig=leak999"));
                            return;
                        }
                        sendJson(exchange, rodinStatus, new JSONObject()
                                .put("uuid", "task-uuid-42")
                                .put("jobs", new JSONObject().put("subscription_key", "sub-key-99")));
                        return;
                    }
                    if (path.startsWith("/service/hyper3d/status")) {
                        if (dropStatus) {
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
                        if (getPaidStatus >= 400) {
                            sendJson(exchange, getPaidStatus, new JSONObject().put("message", "backend down"));
                            return;
                        }
                        sendJson(exchange, 200, new JSONObject().put("suggestions", new JSONArray().put("Tokyo")));
                        return;
                    }
                    if (path.startsWith("/service/audio/raw")) {
                        exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"clip.mp3\"");
                        sendBytes(exchange, 200, "audio/mpeg", "MP3-RAW-BYTES-OK".getBytes(StandardCharsets.UTF_8));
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

    public static void main(String[] args) throws Exception {
        Path tempRoot = Files.createTempDirectory("taku-services-test-").toRealPath();
        Path allowedDir = Files.createDirectories(tempRoot.resolve("work"));
        Path outsideDir = Files.createDirectories(tempRoot.resolve("outside"));
        Path stagingDir = Files.createDirectories(tempRoot.resolve("broker-stage"));
        String jwt1 = fakeJwt("user-sub-1", "jacky@taku.ai");
        String jwt2 = fakeJwt("user-sub-1", "jacky@taku.ai") + "2";
        String jwtOtherAccount = fakeJwt("user-sub-2", "other@taku.ai");
        String jwtNoSub = fakeJwt(null, "nosub@taku.ai");

        FakeGateway gateway = new FakeGateway(jwt1);
        AtomicReference<String> currentToken = new AtomicReference<>(jwt1);
        AtomicReference<String> refreshTargetToken = new AtomicReference<>(jwt2);
        AtomicInteger refreshCalls = new AtomicInteger();

        TakuProxyRelay.TokenSupplier supplier = forceRefresh -> {
            if (forceRefresh) {
                refreshCalls.incrementAndGet();
                currentToken.set(refreshTargetToken.get());
            }
            String tok = currentToken.get();
            return tok == null
                    ? TakuProxyRelay.TokenResult.error("ERR_NOT_SIGNED_IN")
                    : TakuProxyRelay.TokenResult.ok(tok);
        };

        TakuServices services = new TakuServices(
                gateway.base(),
                supplier,
                Collections.singletonList(allowedDir.toFile()),
                stagingDir.toFile(),
                true,
                InetAddress::getAllByName,
                null);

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

            // Unconfirmed paid call blocked
            expectFailure(() -> services.control(new JSONObject(rodinInput.toString())),
                    "CONFIRMATION_REQUIRED", "unconfirmed paid call rejected");
            check(gateway.countPath("/service/hyper3d/rodin") == 0, "unconfirmed call made zero upstream requests");

            // Retain broker-exclusive stage, then mutate source file in workspace with SAME length
            TakuServices.PreparedCall stagedPrep = services.prepareCall(rodinInput, true, () -> false);
            check(!stagedPrep.stageId.isEmpty(), "prepareCall retained broker stageId");
            check(Files.exists(stagingDir.resolve(stagedPrep.stageId)), "broker staging folder created");

            // Card shows full source path, contentType, hash prefix, and strips bidi override (#7)
            JSONObject card = PhoneConfirmation.validate(TakuServiceTools.card(stagedPrep));
            check(card.toString().contains(samplePng.toString()), "card shows real canonical source path");
            check(card.toString().contains("sha256:"), "card shows file digest prefix");
            check(!card.toString().contains("\u202E"), "card strips bidi override");

            Files.write(samplePng, tamperedSameLen); // worker tampers with workspace file after confirm!

            // Confirmed execution with stageId STILL uploads original immutable staged bytes!
            JSONObject stagedRes = services.control(new JSONObject(rodinInput.toString())
                    .put("confirmed", true)
                    .put("pin", stagedPrep.pin)
                    .put("stageId", stagedPrep.stageId)
                    .put("requestId", "req-rodin-staged"));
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

            // HTTP 409 -> REQUEST_CONFLICT (#13)
            gateway.rodinStatus = 409;
            expectFailure(() -> services.control(new JSONObject(rodinInput.toString())
                    .put("confirmed", true).put("pin", vendor401Prep.pin).put("requestId", "req-409")),
                    "REQUEST_CONFLICT", "HTTP 409 maps to REQUEST_CONFLICT");

            // HTTP 402 -> INSUFFICIENT_CREDITS; 400 error scrubs signed URLs (#5)
            gateway.rodinStatus = 402;
            expectFailure(() -> services.control(new JSONObject(rodinInput.toString())
                    .put("confirmed", true).put("pin", vendor401Prep.pin)),
                    "INSUFFICIENT_CREDITS", "HTTP 402 maps to INSUFFICIENT_CREDITS");
            gateway.rodinStatus = 400;
            TakuServices.Failure badReq = expectFailure(() -> services.control(new JSONObject(rodinInput.toString())
                    .put("confirmed", true).put("pin", vendor401Prep.pin)),
                    "BAD_REQUEST", "HTTP 400 maps to BAD_REQUEST");
            check(!badReq.getMessage().contains("leak999"), "error messages redact signed URLs");
            gateway.rodinStatus = 201;

            // 7. Paid GET + POST OUTCOME_UNKNOWN protection (#8)
            JSONObject paidGet = new JSONObject()
                    .put("action", "call")
                    .put("service", "airbnb")
                    .put("method", "GET")
                    .put("path", "/autocomplete")
                    .put("query", new JSONObject().put("q", "tokyo"));
            TakuServices.PreparedCall getPrep = services.prepareCall(paidGet);
            JSONObject getCard = PhoneConfirmation.validate(TakuServiceTools.card(getPrep));
            check(getCard.toString().contains("tokyo"), "paid GET card shows full query parameters (#7)");

            gateway.dropGetPaid = true;
            int reqsBeforeGetDrop = gateway.requests.size();
            TakuServices.Failure getDropFail = expectFailure(() -> services.control(new JSONObject(paidGet.toString())
                    .put("confirmed", true).put("pin", getPrep.pin).put("requestId", "req-get-drop")),
                    "OUTCOME_UNKNOWN", "paid GET dropped socket maps to OUTCOME_UNKNOWN");
            check(getDropFail.getMessage().contains("req-get-drop"), "paid GET OUTCOME_UNKNOWN includes requestId");
            for (int i = reqsBeforeGetDrop; i < gateway.requests.size(); i++) {
                check("req-get-drop".equals(gateway.requests.get(i).requestId),
                        "any transport-level GET attempt preserves identical X-Request-Id");
            }
            gateway.dropGetPaid = false;

            gateway.getPaidStatus = 502;
            int getBefore502 = gateway.countPath("/service/airbnb/autocomplete");
            expectFailure(() -> services.control(new JSONObject(paidGet.toString())
                    .put("confirmed", true).put("pin", getPrep.pin).put("requestId", "req-get-502")),
                    "OUTCOME_UNKNOWN", "paid GET 502 maps to OUTCOME_UNKNOWN");
            check(gateway.countPath("/service/airbnb/autocomplete") == getBefore502 + 1, "paid GET 502 never retries");
            gateway.getPaidStatus = 200;

            gateway.slowMs = 1500;
            int getBeforeTimeout = gateway.countPath("/service/airbnb/autocomplete");
            TakuServices.Failure getTimeoutFail = expectFailure(() -> services.control(new JSONObject(paidGet.toString())
                    .put("confirmed", true).put("pin", getPrep.pin).put("requestId", "req-get-timeout")
                    .put("deadlineMs", 1000)),
                    "OUTCOME_UNKNOWN", "paid GET timeout maps to OUTCOME_UNKNOWN");
            check(getTimeoutFail.getMessage().contains("req-get-timeout"), "paid GET timeout carries requestId");
            check(gateway.countPath("/service/airbnb/autocomplete") == getBeforeTimeout + 1, "paid GET timeout never retries");
            gateway.slowMs = 0;

            // Oversized prompt triggers TOO_LARGE_TO_CONFIRM (#7)
            StringBuilder hugePrompt = new StringBuilder();
            for (int i = 0; i < 3200; i++) hugePrompt.append('a');
            TakuServices.PreparedCall hugePrep = services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("fields", new JSONObject().put("tier", "Gen-2.5-High").put("prompt", hugePrompt.toString())));
            expectFailure(() -> TakuServiceTools.card(hugePrep), "TOO_LARGE_TO_CONFIRM",
                    "card refuses rather than hiding parameters");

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
                    throw new java.net.UnknownHostException(host);
                };
                TakuServices.DownloadConnector fakeConn = (uri, addrs) -> {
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
                } finally {
                    manifestServer.stop(0);
                }
            } finally {
                redirectTarget.stop(0);
            }

            // 10. End-to-end deadline & cancellation (#9, #14)
            gateway.slowMs = 1500;
            expectFailure(() -> services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/status")
                    .put("body", new JSONObject().put("subscription_key", "k"))
                    .put("deadlineMs", 1000)),
                    "TIMEOUT", "free call exceeding deadlineMs returns TIMEOUT");
            gateway.slowMs = 0;

            AtomicBoolean cancelled = new AtomicBoolean(true);
            int statusBeforeCancel = gateway.countPath("/service/hyper3d/status");
            expectFailure(() -> services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/status")
                    .put("body", new JSONObject().put("subscription_key", "k")), cancelled::get),
                    "TURN_NOT_ACTIVE", "cancelled turn aborts before sending");
            check(gateway.countPath("/service/hyper3d/status") == statusBeforeCancel, "cancelled call sent zero upstream requests");

            // 11. Permission mode rules on TakuServiceTools (#2)
            TakuServices.PreparedCall dlPrep = services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/download")
                    .put("body", new JSONObject().put("task_uuid", "task-uuid-42"))
                    .put("saveDir", allowedDir.resolve("3d/mode").toString()));
            TakuServices.PreparedCall stPrep = services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/status")
                    .put("body", new JSONObject().put("subscription_key", "k")));
            check(TakuServiceTools.refusal("readOnly", dlPrep) != null, "readOnly blocks disk-writing /download");
            check(TakuServiceTools.refusal("readOnly", stPrep) == null, "readOnly allows read-only /status");
            check(TakuServiceTools.requiresConfirmation("ask", dlPrep), "ask mode confirms disk-writing /download");
            check(!TakuServiceTools.requiresConfirmation("full", dlPrep), "full mode runs free /download directly");
            check(TakuServiceTools.requiresConfirmation("full", getPrep), "full mode always confirms paid call");

            // 12. P0 UiConfirmationVouchers one-time consumption & binding (#1)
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

            check("taku.root".equals(AgentOpenAccessPolicy.requiredScope("taku_service/catalog")), "taku_service requires root scope");
            check("PERMISSION_DENIED".equals(AgentOpenAccessPolicy.denial("taku_service/call", false, s -> true)),
                    "third-party app denied even with root grant");
            check(AgentOpenAccessPolicy.denial("taku_service/call", true, s -> false) == null,
                    "trusted caller allowed for taku_service/call");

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

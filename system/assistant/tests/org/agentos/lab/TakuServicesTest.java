package org.agentos.lab;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.agentos.assistant.AgentOpenAccessPolicy;
import org.agentos.assistant.TakuServiceRequest;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Host-only regression suite for {@link TakuServices}, {@link TakuServiceTools},
 * {@link TakuServiceRequest}, and {@link AgentOpenAccessPolicy} ({@code taku_service/*}).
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
        String payload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(new JSONObject().put("sub", sub).put("email", email).toString().getBytes(StandardCharsets.UTF_8));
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
        volatile boolean dropRodin;
        volatile boolean dropStatus;
        volatile int statusHttp = 201;
        volatile byte[] glbBytes = "glTF-BINARY-TEST-PAYLOAD-12345".getBytes(StandardCharsets.UTF_8);
        volatile byte[] previewBytes = "WEBP-PREVIEW-TEST-BYTES".getBytes(StandardCharsets.UTF_8);
        volatile boolean duplicateArtifactNames;
        volatile boolean nonHttpsArtifact;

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
                if (path.equals("/service/catalog/v1")) {
                    JSONObject catalog = new JSONObject().put("services", new JSONArray()
                            .put(new JSONObject()
                                    .put("id", "hyper3d")
                                    .put("title", "Hyper3D Rodin v2")
                                    .put("description", "Text/image to 3D GLB mesh generation")
                                    .put("base_path", "/service/hyper3d")
                                    .put("docs_path", "/service/docs/hyper3d.md")
                                    .put("endpoints", new JSONArray()
                                            .put(new JSONObject().put("id", "rodin").put("method", "POST").put("path", "/rodin").put("summary", "Generate 3D model"))
                                            .put(new JSONObject().put("id", "status").put("method", "POST").put("path", "/status").put("summary", "Poll status"))))
                            .put(new JSONObject()
                                    .put("id", "fal")
                                    .put("title", "FAL Media")
                                    .put("description", "Image and video models")
                                    .put("base_path", "/service/fal")
                                    .put("docs_path", "/service/docs/fal.md")
                                    .put("endpoints", new JSONArray())));
                    sendJson(exchange, 200, catalog);
                    return;
                }
                if (path.equals("/service/docs.md")) {
                    sendText(exchange, 200, "# Taku Services\n- hyper3d\n- fal\n");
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
                    sendBytes(exchange, 200, "model/gltf-binary", glbBytes);
                    return;
                }
                if (path.startsWith("/cdn/preview")) {
                    sendBytes(exchange, 200, "image/webp", previewBytes);
                    return;
                }
                if (path.startsWith("/service/")) {
                    if (!("Bearer " + expectedToken).equals(auth)) {
                        sendJson(exchange, 401, new JSONObject().put("error", "Unauthorized"));
                        return;
                    }
                    if (path.startsWith("/service/hyper3d/rodin")) {
                        if (dropRodin) {
                            exchange.close();
                            return;
                        }
                        if (rodinStatus == 402) {
                            sendJson(exchange, 402, new JSONObject().put("error", new JSONObject().put("message", "Insufficient credits (need 108)")));
                            return;
                        }
                        if (rodinStatus >= 400) {
                            sendJson(exchange, rodinStatus, new JSONObject().put("message", "upstream failed"));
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
                        String host = nonHttpsArtifact ? "http://127.0.0.1:" + server.getAddress().getPort() : base();
                        JSONArray list = new JSONArray();
                        list.put(new JSONObject()
                                .put("name", "base_basic_pbr.glb")
                                .put("url", host + "/cdn/model?sig=supersecret123"));
                        list.put(new JSONObject()
                                .put("name", duplicateArtifactNames ? "base_basic_pbr.glb" : "preview.webp")
                                .put("url", host + "/cdn/preview?sig=anothersecret456"));
                        sendJson(exchange, 201, new JSONObject().put("list", list));
                        return;
                    }
                    if (path.startsWith("/service/audio/raw")) {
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
        String jwt1 = fakeJwt("user-sub-1", "jacky@taku.ai");
        String jwt2 = fakeJwt("user-sub-1", "jacky@taku.ai") + "2";
        String jwtOtherAccount = fakeJwt("user-sub-2", "other@taku.ai");

        FakeGateway gateway = new FakeGateway(jwt1);
        AtomicReference<String> currentToken = new AtomicReference<>(jwt1);
        AtomicInteger refreshCalls = new AtomicInteger();

        TakuProxyRelay.TokenSupplier supplier = forceRefresh -> {
            if (forceRefresh) {
                refreshCalls.incrementAndGet();
                currentToken.set(gateway.expectedToken);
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
                true);

        try {
            // 1. Public catalog & docs (even when signed out)
            currentToken.set(null);
            JSONObject fullCatalog = services.control(new JSONObject().put("action", "catalog"));
            check(fullCatalog.getInt("total") == 2 && !fullCatalog.getBoolean("truncated"), "catalog returns all services");
            JSONObject filtered = services.control(new JSONObject().put("action", "catalog").put("query", "hyper3d"));
            check(filtered.getInt("total") == 1 && filtered.getJSONArray("services").getJSONObject(0).getString("id").equals("hyper3d"),
                    "catalog filters by query");
            JSONObject limited = services.control(new JSONObject().put("action", "catalog").put("limit", 1));
            check(limited.getJSONArray("services").length() == 1 && limited.getBoolean("truncated"), "catalog enforces limit and truncated flag");

            JSONObject docsIdx = services.control(new JSONObject().put("action", "docs"));
            check(docsIdx.getString("markdown").contains("hyper3d"), "docs index markdown loads");
            JSONObject h3dDocs = services.control(new JSONObject().put("action", "docs").put("service", "hyper3d"));
            check(h3dDocs.getString("markdown").contains("108 credits"), "hyper3d docs markdown loads");
            expectFailure(() -> services.control(new JSONObject().put("action", "docs").put("service", "missing")),
                    "SERVICE_NOT_FOUND", "unknown service docs");
            expectFailure(() -> services.control(new JSONObject().put("action", "docs").put("service", "../etc")),
                    "INVALID_ARGUMENT", "invalid service id");

            // 2. Signed-out check on call
            expectFailure(() -> services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/status")
                    .put("body", new JSONObject().put("subscription_key", "k"))),
                    "SIGN_IN_REQUIRED", "free call requires sign-in");
            expectFailure(() -> services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("fields", new JSONObject().put("tier", "Gen-2.5-High"))),
                    "SIGN_IN_REQUIRED", "paid prepareCall fails fast when signed out");

            currentToken.set(jwt1);

            // 3. Free /status call runs without confirmation
            JSONObject statusRes = services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/status")
                    .put("body", new JSONObject().put("subscription_key", "sub-key-99"))
                    .put("requestId", "req-status-1"));
            check(statusRes.getInt("status") == 201, "free status returns 201");
            check(statusRes.getJSONObject("data").getJSONArray("jobs").getJSONObject(0).getString("status").equals("Done"),
                    "free status returns job payload");
            RecordedRequest statusReq = gateway.last("/service/hyper3d/status");
            check("req-status-1".equals(statusReq.requestId), "X-Request-Id forwarded");
            check(("Bearer " + jwt1).equals(statusReq.auth), "Bearer token forwarded");

            // 4. Free /download with saveDir saves artifacts and strips signed URLs
            Path downloadOut = allowedDir.resolve("3d/task-uuid-42");
            JSONObject dlRes = services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/download")
                    .put("body", new JSONObject().put("task_uuid", "task-uuid-42"))
                    .put("saveDir", downloadOut.toString()));
            check(!dlRes.toString().contains("supersecret123") && !dlRes.toString().contains("anothersecret456"),
                    "signed CDN URLs stripped from response");
            JSONArray saved = dlRes.getJSONArray("saved");
            check(saved.length() == 2, "both artifacts downloaded");
            check(java.util.Arrays.equals(Files.readAllBytes(downloadOut.resolve("base_basic_pbr.glb")), gateway.glbBytes),
                    "glb bytes match");
            check(java.util.Arrays.equals(Files.readAllBytes(downloadOut.resolve("preview.webp")), gateway.previewBytes),
                    "preview bytes match");

            // Duplicate filename collision handled cleanly
            gateway.duplicateArtifactNames = true;
            Path dedupeOut = allowedDir.resolve("3d/dedupe");
            JSONObject dedupeRes = services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/download")
                    .put("body", new JSONObject().put("task_uuid", "task-uuid-42"))
                    .put("saveDir", dedupeOut.toString()));
            JSONArray deduped = dedupeRes.getJSONArray("saved");
            check(deduped.getJSONObject(0).getString("name").equals("base_basic_pbr.glb")
                    && deduped.getJSONObject(1).getString("name").equals("base_basic_pbr_1.glb"),
                    "duplicate artifact names disambiguated");
            gateway.duplicateArtifactNames = false;

            // 5. Raw binary saveTo
            Path rawOut = allowedDir.resolve("audio/out.mp3");
            TakuServices.PreparedCall audioPrep = services.prepareCall(new JSONObject()
                    .put("service", "audio").put("method", "POST").put("path", "/raw")
                    .put("saveTo", rawOut.toString()));
            JSONObject rawRes = services.control(new JSONObject()
                    .put("action", "call").put("service", "audio").put("method", "POST").put("path", "/raw")
                    .put("saveTo", rawOut.toString()).put("confirmed", true).put("pin", audioPrep.pin));
            check(rawRes.getJSONObject("saved").getLong("bytes") == "MP3-RAW-BYTES-OK".length(), "saveTo byte count matches");
            check("MP3-RAW-BYTES-OK".equals(Files.readString(rawOut)), "saveTo content matches");

            // 6. Paid /rodin streaming multipart + confirmation gate + pin integrity
            Path samplePng = allowedDir.resolve("input.png");
            byte[] pngPayload = new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3, 4, 5};
            Files.write(samplePng, pngPayload);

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

            // Prepare call -> validate confirmation card
            TakuServices.PreparedCall prepared = services.prepareCall(rodinInput);
            check(!prepared.free && prepared.estimatedCost.contains("108 credits"), "rodin cost estimate set");
            JSONObject card = PhoneConfirmation.validate(TakuServiceTools.card(prepared));
            check(card.getString("title").contains("hyper3d /rodin"), "card title names service and endpoint");
            check(card.getString("summary").contains("jacky@taku.ai"), "card summary names signed-in account");
            check(!card.toString().contains("\u202E"), "card strips bidi override chars");
            check(card.toString().contains("input.png"), "card lists attached filename");

            // Wrong pin rejected
            expectFailure(() -> services.control(new JSONObject(rodinInput.toString()).put("confirmed", true).put("pin", "wrong-pin")),
                    "STALE_CONFIRMATION", "wrong pin rejected");

            // Confirmed call with valid pin streams multipart cleanly
            JSONObject rodinRes = services.control(new JSONObject(rodinInput.toString())
                    .put("confirmed", true).put("pin", prepared.pin).put("requestId", "req-rodin-1"));
            check(rodinRes.getInt("status") == 201, "confirmed rodin returns 201");
            check("task-uuid-42".equals(rodinRes.getJSONObject("data").getString("uuid")), "rodin returns task uuid");
            RecordedRequest rodinReq = gateway.last("/service/hyper3d/rodin");
            check(rodinReq.contentType != null && rodinReq.contentType.startsWith("multipart/form-data; boundary="),
                    "rodin sends multipart/form-data");
            String bodyAscii = new String(rodinReq.body, StandardCharsets.ISO_8859_1);
            check(bodyAscii.contains("name=\"tier\"\r\n\r\nGen-2.5-High"), "multipart contains tier field");
            check(bodyAscii.contains("name=\"images\"; filename=\"input.png\""), "multipart contains file disposition");
            check(bodyAscii.contains("Content-Type: image/png"), "multipart detects image/png content type");
            check(containsSubarray(rodinReq.body, pngPayload), "multipart contains exact binary PNG bytes");

            // Tampering uploaded file invalidates pin (zero upstream request)
            int rodinBeforeTamper = gateway.countPath("/service/hyper3d/rodin");
            Files.write(samplePng, new byte[]{(byte) 0x89, 'P', 'N', 'G', 9, 9, 9});
            expectFailure(() -> services.control(new JSONObject(rodinInput.toString())
                    .put("confirmed", true).put("pin", prepared.pin)),
                    "STALE_CONFIRMATION", "mutated upload file invalidates pin");
            check(gateway.countPath("/service/hyper3d/rodin") == rodinBeforeTamper, "tampered file sent zero upstream requests");

            // Switching account invalidates pin
            Files.write(samplePng, pngPayload);
            currentToken.set(jwtOtherAccount);
            expectFailure(() -> services.control(new JSONObject(rodinInput.toString())
                    .put("confirmed", true).put("pin", prepared.pin)),
                    "STALE_CONFIRMATION", "different Taku account invalidates pin");
            currentToken.set(jwt1);

            // 7. 401 token refresh retries once and succeeds
            gateway.expectedToken = jwt2;
            currentToken.set(jwt1); // stale token
            int refreshesBefore = refreshCalls.get();
            TakuServices.PreparedCall refreshPrep = services.prepareCall(rodinInput);
            JSONObject refreshedRes = services.control(new JSONObject(rodinInput.toString())
                    .put("confirmed", true).put("pin", refreshPrep.pin));
            check(refreshedRes.getInt("status") == 201, "401 triggers single token refresh and succeeds");
            check(refreshCalls.get() == refreshesBefore + 1, "token refreshed exactly once");

            // 8. 402 insufficient credits, 429 rate limited, 5xx & dropped paid -> OUTCOME_UNKNOWN (no retry!)
            gateway.rodinStatus = 402;
            expectFailure(() -> services.control(new JSONObject(rodinInput.toString())
                    .put("confirmed", true).put("pin", refreshPrep.pin)),
                    "INSUFFICIENT_CREDITS", "HTTP 402 maps to INSUFFICIENT_CREDITS");

            gateway.rodinStatus = 502;
            int before502 = gateway.countPath("/service/hyper3d/rodin");
            TakuServices.Failure f502 = expectFailure(() -> services.control(new JSONObject(rodinInput.toString())
                    .put("confirmed", true).put("pin", refreshPrep.pin).put("requestId", "req-502")),
                    "OUTCOME_UNKNOWN", "paid 502 maps to OUTCOME_UNKNOWN");
            check(f502.getMessage().contains("req-502"), "OUTCOME_UNKNOWN includes requestId");
            check(gateway.countPath("/service/hyper3d/rodin") == before502 + 1, "paid 502 never retries upstream");

            gateway.rodinStatus = 201;
            gateway.dropRodin = true;
            int beforeDrop = gateway.countPath("/service/hyper3d/rodin");
            expectFailure(() -> services.control(new JSONObject(rodinInput.toString())
                    .put("confirmed", true).put("pin", refreshPrep.pin).put("requestId", "req-drop")),
                    "OUTCOME_UNKNOWN", "dropped paid socket maps to OUTCOME_UNKNOWN");
            check(gateway.countPath("/service/hyper3d/rodin") == beforeDrop + 1, "dropped paid call never retries");
            gateway.dropRodin = false;

            gateway.statusHttp = 429;
            expectFailure(() -> services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/status")
                    .put("body", new JSONObject().put("subscription_key", "k"))),
                    "RATE_LIMITED", "HTTP 429 maps to RATE_LIMITED");
            gateway.statusHttp = 201;

            gateway.dropStatus = true;
            expectFailure(() -> services.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/status")
                    .put("body", new JSONObject().put("subscription_key", "k"))),
                    "OFFLINE", "dropped free call maps to OFFLINE");
            gateway.dropStatus = false;

            // 9. Path sandboxing (outside root, traversal, symlink escape)
            Path outsideFile = outsideDir.resolve("secret.png");
            Files.write(outsideFile, pngPayload);
            expectFailure(() -> services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("files", new JSONArray().put(new JSONObject().put("field", "images").put("path", outsideFile.toString())))),
                    "PATH_NOT_ALLOWED", "outside upload path rejected");

            expectFailure(() -> services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("files", new JSONArray().put(new JSONObject().put("field", "images")
                            .put("path", allowedDir.toString() + "/../outside/secret.png")))),
                    "PATH_NOT_ALLOWED", "dot-dot traversal rejected");

            Path symlink = allowedDir.resolve("escape.png");
            Files.createSymbolicLink(symlink, outsideFile);
            expectFailure(() -> services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/rodin")
                    .put("files", new JSONArray().put(new JSONObject().put("field", "images").put("path", symlink.toString())))),
                    "PATH_NOT_ALLOWED", "symlink escape rejected");

            expectFailure(() -> services.prepareCall(new JSONObject()
                    .put("service", "hyper3d").put("method", "POST").put("path", "/download")
                    .put("saveDir", outsideDir.resolve("dump").toString())),
                    "PATH_NOT_ALLOWED", "outside saveDir rejected");

            // 10. Production SSRF guards (allowLoopbackDownloads=false)
            TakuServices strictServices = new TakuServices(
                    gateway.base(),
                    supplier,
                    Collections.singletonList(allowedDir.toFile()),
                    false);
            expectFailure(() -> strictServices.control(new JSONObject()
                    .put("action", "call").put("service", "hyper3d").put("method", "POST").put("path", "/download")
                    .put("body", new JSONObject().put("task_uuid", "task-uuid-42"))
                    .put("saveDir", allowedDir.resolve("3d/strict").toString())),
                    "DOWNLOAD_BLOCKED", "strict mode blocks http/loopback artifact downloads");

            check(TakuServices.isPrivateOrLocalAddress(InetAddress.getByName("127.0.0.1")), "127.0.0.1 blocked");
            check(TakuServices.isPrivateOrLocalAddress(InetAddress.getByName("10.0.0.5")), "10/8 blocked");
            check(TakuServices.isPrivateOrLocalAddress(InetAddress.getByName("192.168.1.1")), "192.168/16 blocked");
            check(TakuServices.isPrivateOrLocalAddress(InetAddress.getByName("100.64.0.1")), "100.64/10 CGNAT blocked");
            check(TakuServices.isPrivateOrLocalAddress(InetAddress.getByName("169.254.169.254")), "link-local metadata IP blocked");
            check(TakuServices.isPrivateOrLocalAddress(InetAddress.getByName("::1")), "IPv6 loopback blocked");
            check(TakuServices.isPrivateOrLocalAddress(InetAddress.getByName("fc00::1")), "IPv6 ULA blocked");
            check(!TakuServices.isPrivateOrLocalAddress(InetAddress.getByName("1.1.1.1")), "public IPv4 allowed");

            // 11. TakuServiceTools definitions, routing, readOnly refusal, redaction
            JSONObject def = TakuServiceTools.definition();
            check("taku_service".equals(def.getString("name")) && def.getJSONArray("tools").length() == 3,
                    "taku_service namespace exposes 3 tools");
            check(TakuServiceTools.handles(new JSONObject().put("tool", "taku_service.call")), "handles dot-qualified tool");
            check(TakuServiceTools.handles(new JSONObject().put("tool", "taku_service__read_docs")), "handles underscore-qualified tool");
            check(!TakuServiceTools.handles(new JSONObject().put("tool", "taku_service_other.call")), "ignores unrelated prefix");
            check("call".equals(TakuServiceTools.name(new JSONObject().put("tool", "taku_service.call"))), "extracts tool name");
            check(TakuServiceTools.refusal("readOnly", false, "hyper3d", "/rodin") != null, "readOnly blocks billable call");
            check(TakuServiceTools.refusal("readOnly", true, "hyper3d", "/status") == null, "readOnly allows free call");
            String redacted = TakuServiceTools.failure(new TakuServices.Failure("UPSTREAM_ERROR", "leaked Bearer abc123 and " + jwt1));
            check(!redacted.contains("abc123") && !redacted.contains(jwt1), "failure message redacts credentials");

            // 12. OpenAccess TakuServiceRequest & AgentOpenAccessPolicy
            JSONObject reqCatalog = TakuServiceRequest.request("catalog", new JSONObject().put("query", "hyper3d").put("limit", 10));
            check("takuService".equals(reqCatalog.getString("op")) && "catalog".equals(reqCatalog.getString("action")),
                    "OpenAccess catalog request maps to broker op");
            expectIoError(() -> TakuServiceRequest.request("call", new JSONObject()
                    .put("service", "hyper3d").put("path", "/rodin").put("confirmed", true)),
                    "UNSUPPORTED_PARAMETER", "OpenAccess rejects spoofed confirmed flag");
            expectIoError(() -> TakuServiceRequest.request("call", new JSONObject()
                    .put("service", "hyper3d").put("path", "/rodin").put("pin", "abc")),
                    "UNSUPPORTED_PARAMETER", "OpenAccess rejects spoofed pin");
            expectIoError(() -> TakuServiceRequest.request("call", new JSONObject()
                    .put("service", "hyper3d").put("method", "DELETE").put("path", "/rodin")),
                    "INVALID_ARGUMENT", "OpenAccess rejects DELETE method");
            expectIoError(() -> TakuServiceRequest.request("call", new JSONObject()
                    .put("service", "hyper3d").put("path", "/../admin")),
                    "INVALID_ARGUMENT", "OpenAccess rejects path traversal");

            check("taku.root".equals(AgentOpenAccessPolicy.requiredScope("taku_service/catalog")), "taku_service requires root scope");
            check("PERMISSION_DENIED".equals(AgentOpenAccessPolicy.denial("taku_service/catalog", false, s -> true)),
                    "third-party app denied even with root grant");
            check("PERMISSION_DENIED".equals(AgentOpenAccessPolicy.denial("taku_service/call", false, s -> true)),
                    "third-party app denied for taku_service/call");
            check(AgentOpenAccessPolicy.denial("taku_service/call", true, s -> false) == null,
                    "trusted caller allowed for taku_service/call");

            System.out.println("TakuServicesTest: " + checks + " checks passed");
        } finally {
            gateway.close();
            try (var walk = Files.walk(tempRoot)) {
                List<Path> paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
                for (Path p : paths) Files.deleteIfExists(p);
            }
        }
    }
}

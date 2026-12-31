package org.agentos.lab;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/**
 * Broker-owned loopback relay on 127.0.0.1:3426 that swaps TAKU_PROXY_RELAY_TOKEN for short-lived
 * Supabase JWTs fetched over the UID-restricted taku-account-token socket.
 */
final class TakuProxyRelay {
    static final int DEFAULT_PORT = 3426;
    static final String DEFAULT_AI_PROXY_BASE = "https://worker.taku.ai";
    static final String DEFAULT_WORKER_BASE = "https://worker.taku.ai";
    static final String TOKEN_SOCKET = "taku-account-token";
    static final String TOKEN_SOCKET_PATH = "/data/local/agentos/runtime/sockets/" + TOKEN_SOCKET;
    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final int MAX_BODY_BYTES = 4 * 1024 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 60_000;
    /** Covers a token refresh in the assistant (10s connect + 15s read) plus queueing. */
    static final int TOKEN_TIMEOUT_MS = 45_000;

    interface TokenSupplier {
        TokenResult getAccessToken(boolean forceRefresh) throws IOException;

        default TokenResult getAccessToken(boolean forceRefresh, int timeoutMs) throws IOException {
            return getAccessToken(forceRefresh);
        }

        /**
         * Returns the signed-in account's local subject ID ({@code sub}) without triggering a
         * network token refresh, or {@code null} if this supplier only supports JWT access tokens.
         */
        default TokenResult getLocalAccountSubject(int timeoutMs) throws IOException {
            return null;
        }
    }

    static final class TokenResult {
        final String accessToken;
        final String errorCode;

        private TokenResult(String accessToken, String errorCode) {
            this.accessToken = accessToken;
            this.errorCode = errorCode;
        }

        static TokenResult ok(String accessToken) {
            return new TokenResult(accessToken, null);
        }

        static TokenResult error(String errorCode) {
            return new TokenResult(null, errorCode);
        }
    }

    interface ProviderStoreBridge {
        void register(String relayToken) throws Exception;
        void unregister() throws Exception;
    }

    private enum AuthMode {
        BEARER_ONLY,
        BEARER_OR_X_API_KEY,
        BEARER_OR_X_GOOG_API_KEY
    }

    private enum DispatchKind {
        DIRECT,
        OPENAI_RESPONSES,
        MODEL_RESPONSES,
        MODEL_MESSAGES,
        GEMINI
    }

    private static final class RouteTarget {
        final String upstreamUrl;
        final String path;
        final String querySuffix;
        final AuthMode authMode;
        final DispatchKind dispatchKind;

        RouteTarget(
                String upstreamUrl,
                String path,
                String querySuffix,
                AuthMode authMode,
                DispatchKind dispatchKind) {
            this.upstreamUrl = upstreamUrl;
            this.path = path;
            this.querySuffix = querySuffix;
            this.authMode = authMode;
            this.dispatchKind = dispatchKind;
        }
    }

    private static final class DispatchPlan {
        final String upstreamUrl;
        final byte[] body;
        final String overrideAccept;

        DispatchPlan(String upstreamUrl, byte[] body, String overrideAccept) {
            this.upstreamUrl = upstreamUrl;
            this.body = body;
            this.overrideAccept = overrideAccept;
        }
    }

    private static final class ParsedRequest {
        final String method;
        final String target;
        final Map<String, List<String>> headers;
        final byte[] body;

        ParsedRequest(String method, String target, Map<String, List<String>> headers, byte[] body) {
            this.method = method;
            this.target = target;
            this.headers = headers;
            this.body = body;
        }
    }

    interface StartupProbe {
        boolean isProviderPersisted() throws Exception;
    }

    private static volatile TakuProxyRelay shared;
    private static volatile ProviderStoreBridge configuredBridge;
    private static volatile StartupProbe configuredStartupProbe;

    static void configureRuntime(ProviderStoreBridge bridge, StartupProbe probe) {
        configuredBridge = bridge;
        configuredStartupProbe = probe;
    }

    static synchronized void start() throws Exception {
        if (shared != null) return;
        ProviderStoreBridge bridge = configuredBridge != null
                ? configuredBridge
                : new ProviderStoreBridge() {
                    @Override
                    public void register(String relayToken) {
                        throw new IllegalStateException("RELAY_RUNTIME_NOT_CONFIGURED");
                    }

                    @Override
                    public void unregister() {
                        throw new IllegalStateException("RELAY_RUNTIME_NOT_CONFIGURED");
                    }
                };
        TakuProxyRelay relay =
                new TakuProxyRelay(
                        DEFAULT_PORT,
                        DEFAULT_AI_PROXY_BASE,
                        DEFAULT_WORKER_BASE,
                        new SocketTokenSupplier(),
                        bridge,
                        PhoneNetwork.SYSTEM);
        relay.startServer();
        shared = relay;
    }

    /**
     * A broker restart loses the in-memory relay token, so a taku-credits credential that survived
     * it is replaced with a fresh one. Runs after Magpie's startup reconcile; the assistant, which
     * owns the account, removes it again if the user had signed out while the broker was down.
     */
    static void restorePersisted() {
        StartupProbe probe = configuredStartupProbe;
        if (probe == null) return;
        try {
            if (!probe.isProviderPersisted()) return;
            start();
            shared.activate();
        } catch (Exception e) {
            System.err.println("Taku Credits restore: " + e.getMessage());
        }
    }

    /** Access tokens of the signed-in Taku account, from the assistant's UID-restricted token socket. */
    static TokenSupplier socketTokens() {
        return new SocketTokenSupplier();
    }

    static JSONObject control(JSONObject input) throws Exception {
        String action = input.getString("action");
        switch (action) {
            case "activate":
                start();
                shared.activate();
                return new JSONObject().put("activated", true);
            case "deactivate": {
                // Removing the provider must not depend on the relay being able to listen.
                TakuProxyRelay relay = shared;
                if (relay != null) {
                    relay.deactivate();
                } else {
                    ProviderStoreBridge bridge = configuredBridge;
                    if (bridge == null) throw new IOException("RELAY_RUNTIME_NOT_CONFIGURED");
                    bridge.unregister();
                }
                return new JSONObject().put("deactivated", true);
            }
            default:
                throw new IOException("UNSUPPORTED_TAKU_ACCOUNT_ACTION");
        }
    }

    private final int requestedPort;
    private final String aiProxyBase;
    private final String workerBase;
    private final TokenSupplier tokenSupplier;
    private final ProviderStoreBridge providerBridge;
    private final PhoneNetwork network;
    private final SecureRandom random = new SecureRandom();
    private final ExecutorService workers = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "taku-proxy-relay-worker");
        thread.setDaemon(true);
        return thread;
    });
    private final Object tokenLock = new Object();

    private ServerSocket serverSocket;
    private volatile boolean running;
    private volatile byte[] activeRelayTokenBytes;

    TakuProxyRelay(
            int port,
            String aiProxyBase,
            String workerBase,
            TokenSupplier tokenSupplier,
            ProviderStoreBridge providerBridge,
            PhoneNetwork network) {
        this.requestedPort = port;
        this.aiProxyBase = stripTrailingSlash(aiProxyBase);
        this.workerBase = stripTrailingSlash(workerBase);
        this.tokenSupplier = tokenSupplier;
        this.providerBridge = providerBridge;
        this.network = network;
    }

    void startServer() throws IOException {
        synchronized (this) {
            if (running) return;
            serverSocket = new ServerSocket(requestedPort, 50, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));
            running = true;
            Thread acceptThread = new Thread(this::acceptLoop, "taku-proxy-relay");
            acceptThread.setDaemon(true);
            acceptThread.start();
        }
    }

    void stopServer() {
        running = false;
        revokeRelayToken();
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
        }
        workers.shutdownNow();
    }

    int port() {
        return serverSocket == null ? requestedPort : serverSocket.getLocalPort();
    }

    String activate() throws Exception {
        String token = activateNewRelayToken();
        try {
            providerBridge.register(token);
        } catch (Exception e) {
            revokeRelayToken();
            throw e;
        }
        return token;
    }

    void deactivate() throws Exception {
        revokeRelayToken();
        providerBridge.unregister();
    }

    String activateNewRelayToken() {
        byte[] entropy = new byte[32];
        random.nextBytes(entropy);
        String token = "taku-relay-" + toLowerHex(entropy);
        Arrays.fill(entropy, (byte) 0);
        byte[] tokenBytes = token.getBytes(StandardCharsets.UTF_8);
        synchronized (tokenLock) {
            byte[] old = activeRelayTokenBytes;
            activeRelayTokenBytes = tokenBytes;
            if (old != null) Arrays.fill(old, (byte) 0);
        }
        return token;
    }

    void revokeRelayToken() {
        synchronized (tokenLock) {
            byte[] old = activeRelayTokenBytes;
            activeRelayTokenBytes = null;
            if (old != null) Arrays.fill(old, (byte) 0);
        }
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = serverSocket.accept();
                workers.execute(() -> handleConnection(client));
            } catch (IOException ignored) {
                if (!running) break;
            }
        }
    }

    private void handleConnection(Socket client) {
        // An error reply needs the open socket: one closed first reaches Magpie as a bare EOF.
        try (Socket socket = client) {
            OutputStream out = socket.getOutputStream();
            try {
                socket.setSoTimeout(15_000);
                answer(new BufferedInputStream(socket.getInputStream()), out);
            } catch (BodyTooLargeException tooLarge) {
                writeJsonError(out, 413, "Payload Too Large");
            } catch (Exception failed) {
                writeJsonError(out, 502, "Bad Gateway");
            }
        } catch (IOException clientGone) {
            // Nobody is left to answer.
        }
    }

    private void answer(BufferedInputStream in, OutputStream out) throws IOException {
        ParsedRequest request = readRequest(in);
        if (request == null) {
            writeJsonError(out, 400, "Bad Request");
            return;
        }
        RouteTarget route = resolveRoute(request.target);
        if (route == null) {
            writeJsonError(out, 404, "Not Found");
            return;
        }
        if (!verifyInboundToken(request, route.authMode)) {
            writeJsonError(out, 401, "Unauthorized");
            return;
        }
        DispatchPlan dispatch = resolveDispatch(request, route, out);
        if (dispatch == null) {
            return;
        }
        forwardWithSingleRetry(
                request, dispatch.upstreamUrl, dispatch.body, dispatch.overrideAccept, out);
    }

    private RouteTarget resolveRoute(String rawTarget) {
        int qIndex = rawTarget.indexOf('?');
        String path = qIndex >= 0 ? rawTarget.substring(0, qIndex) : rawTarget;
        String querySuffix = qIndex >= 0 ? rawTarget.substring(qIndex) : "";
        if (path.contains("..")) return null;

        if (path.equals("/openai/v1/responses")) {
            return new RouteTarget(
                    aiProxyBase + path + querySuffix,
                    path,
                    querySuffix,
                    AuthMode.BEARER_ONLY,
                    DispatchKind.OPENAI_RESPONSES);
        }
        if (path.startsWith("/openai/v1/")) {
            return new RouteTarget(
                    aiProxyBase + path + querySuffix,
                    path,
                    querySuffix,
                    AuthMode.BEARER_ONLY,
                    DispatchKind.DIRECT);
        }
        if (path.equals("/claude") || path.startsWith("/claude/")) {
            return new RouteTarget(
                    aiProxyBase + path + querySuffix,
                    path,
                    querySuffix,
                    AuthMode.BEARER_OR_X_API_KEY,
                    DispatchKind.DIRECT);
        }
        if (path.equals("/models/v1/responses")) {
            return new RouteTarget(
                    aiProxyBase + path + querySuffix,
                    path,
                    querySuffix,
                    AuthMode.BEARER_ONLY,
                    DispatchKind.MODEL_RESPONSES);
        }
        if (path.equals("/models/v1/messages")) {
            return new RouteTarget(
                    aiProxyBase + path + querySuffix,
                    path,
                    querySuffix,
                    AuthMode.BEARER_OR_X_API_KEY,
                    DispatchKind.MODEL_MESSAGES);
        }
        if (path.equals("/models/v1/messages/count_tokens")
                || path.equals("/models/v1/count_tokens")
                || path.equals("/models/v1/models")
                || path.startsWith("/models/v1/models/")) {
            String mappedPath = "/claude" + path.substring("/models".length());
            return new RouteTarget(
                    aiProxyBase + mappedPath + querySuffix,
                    path,
                    querySuffix,
                    AuthMode.BEARER_OR_X_API_KEY,
                    DispatchKind.DIRECT);
        }
        if (path.startsWith("/models/v1/")) {
            return new RouteTarget(
                    aiProxyBase + path + querySuffix,
                    path,
                    querySuffix,
                    path.startsWith("/models/v1/messages")
                            ? AuthMode.BEARER_OR_X_API_KEY
                            : AuthMode.BEARER_ONLY,
                    DispatchKind.DIRECT);
        }
        if (path.startsWith("/gemini/v1beta/")) {
            return new RouteTarget(
                    aiProxyBase + path + querySuffix,
                    path,
                    querySuffix,
                    AuthMode.BEARER_OR_X_GOOG_API_KEY,
                    DispatchKind.GEMINI);
        }
        if (path.equals("/decide/models") || path.equals("/decide/v1/models")) {
            return new RouteTarget(
                    workerBase + "/typesafe/v1/models" + querySuffix,
                    path,
                    querySuffix,
                    AuthMode.BEARER_ONLY,
                    DispatchKind.DIRECT);
        }
        if (path.equals("/decide/systemone") || path.equals("/decide/v1/systemone")) {
            return new RouteTarget(
                    workerBase + "/typesafe/v1/systemone" + querySuffix,
                    path,
                    querySuffix,
                    AuthMode.BEARER_ONLY,
                    DispatchKind.DIRECT);
        }
        return null;
    }

    private DispatchPlan resolveDispatch(
            ParsedRequest request, RouteTarget route, OutputStream clientOut) throws IOException {
        if (route.dispatchKind == DispatchKind.DIRECT || !"POST".equals(request.method)) {
            return new DispatchPlan(route.upstreamUrl, request.body, null);
        }
        if (route.dispatchKind == DispatchKind.OPENAI_RESPONSES) {
            JSONObject jsonBody = parseJsonObject(request.body);
            return new DispatchPlan(
                    route.upstreamUrl, request.body, responsesAcceptHeader(jsonBody));
        }
        if (route.dispatchKind == DispatchKind.MODEL_RESPONSES) {
            JSONObject jsonBody = parseJsonObject(request.body);
            String model = extractModelString(jsonBody);
            String upstreamPath = TakuCreditsCatalog.resolveResponsesUpstreamPath(model);
            if (upstreamPath == null) {
                writeUnsupportedApiError(clientOut, model, false);
                return null;
            }
            byte[] forwardBody = request.body;
            String canonical = TakuCreditsCatalog.canonicalizeResponsesModel(model);
            if (jsonBody != null && model != null && canonical != null && !canonical.equals(model)) {
                try {
                    jsonBody.put("model", canonical);
                    forwardBody = jsonBody.toString().getBytes(StandardCharsets.UTF_8);
                } catch (Exception ignored) {
                }
            }
            return new DispatchPlan(
                    aiProxyBase + upstreamPath + route.querySuffix,
                    forwardBody,
                    responsesAcceptHeader(jsonBody));
        }
        if (route.dispatchKind == DispatchKind.MODEL_MESSAGES) {
            String model = extractModelString(parseJsonObject(request.body));
            String upstreamPath = TakuCreditsCatalog.resolveMessagesUpstreamPath(model);
            if (upstreamPath == null) {
                writeUnsupportedApiError(
                        clientOut, model, TakuCreditsCatalog.supportsResponsesProtocol(model));
                return null;
            }
            return new DispatchPlan(aiProxyBase + upstreamPath + route.querySuffix, request.body, null);
        }
        if (route.dispatchKind == DispatchKind.GEMINI) {
            String model = extractGeminiGenerateModel(route.path);
            if (model != null
                    && TakuCreditsCatalog.isAllowedModel(model)
                    && !TakuCreditsCatalog.supportsGeminiProtocol(model)) {
                writeUnsupportedApiError(
                        clientOut, model, TakuCreditsCatalog.supportsResponsesProtocol(model));
                return null;
            }
            return new DispatchPlan(route.upstreamUrl, request.body, null);
        }
        return new DispatchPlan(route.upstreamUrl, request.body, null);
    }

    /**
     * Aligns the outbound Accept header on OpenAI Responses POST requests with the JSON body's
     * {@code stream} flag. Magpie sends {@code Accept: application/json, text/event-stream} on
     * every request, while worker.taku.ai's Responses handler treats any {@code Accept} containing
     * {@code text/event-stream} as streaming even when {@code stream} is false/omitted, causing
     * non-streaming JSON bodies to come back labeled {@code Content-Type: text/event-stream}.
     */
    private static String responsesAcceptHeader(JSONObject jsonBody) {
        if (jsonBody == null) return null;
        return Boolean.TRUE.equals(jsonBody.opt("stream"))
                ? "text/event-stream"
                : "application/json";
    }

    private boolean verifyInboundToken(ParsedRequest request, AuthMode authMode) {
        byte[] expected;
        synchronized (tokenLock) {
            expected = activeRelayTokenBytes == null
                    ? null
                    : Arrays.copyOf(activeRelayTokenBytes, activeRelayTokenBytes.length);
        }
        if (expected == null || expected.length == 0) {
            return false;
        }
        try {
            String bearerToken = extractSingleBearer(request.headers.get("authorization"));
            String xApiKey = extractSingleValue(request.headers.get("x-api-key"));
            String xGoogApiKey = extractSingleValue(request.headers.get("x-goog-api-key"));
            if (hasHeaderConflict(request.headers.get("authorization"), bearerToken)
                    || hasHeaderConflict(request.headers.get("x-api-key"), xApiKey)
                    || hasHeaderConflict(request.headers.get("x-goog-api-key"), xGoogApiKey)) {
                return false;
            }
            String presented;
            switch (authMode) {
                case BEARER_ONLY:
                    if (bearerToken == null || xApiKey != null || xGoogApiKey != null) {
                        return false;
                    }
                    presented = bearerToken;
                    break;
                case BEARER_OR_X_API_KEY:
                    if (xGoogApiKey != null) {
                        return false;
                    }
                    if (bearerToken != null && xApiKey != null && !bearerToken.equals(xApiKey)) {
                        return false;
                    }
                    presented = bearerToken != null ? bearerToken : xApiKey;
                    break;
                case BEARER_OR_X_GOOG_API_KEY:
                    if (xApiKey != null) {
                        return false;
                    }
                    if (bearerToken != null
                            && xGoogApiKey != null
                            && !bearerToken.equals(xGoogApiKey)) {
                        return false;
                    }
                    presented = bearerToken != null ? bearerToken : xGoogApiKey;
                    break;
                default:
                    return false;
            }
            if (presented == null) {
                return false;
            }
            return MessageDigest.isEqual(presented.getBytes(StandardCharsets.UTF_8), expected);
        } finally {
            Arrays.fill(expected, (byte) 0);
        }
    }

    private void forwardWithSingleRetry(
            ParsedRequest request,
            String upstreamUrl,
            byte[] body,
            String overrideAccept,
            OutputStream clientOut)
            throws IOException {
        TokenResult first = safeGetToken(false);
        if (first.accessToken == null) {
            writeTokenFailure(clientOut, first.errorCode);
            return;
        }
        HttpURLConnection conn = null;
        try {
            int status;
            try {
                conn = openUpstreamConnection(request, upstreamUrl, body, overrideAccept, first.accessToken);
                status = exchange(conn, body);
                if (status == 401) {
                    closeResponseStreams(conn);
                    conn.disconnect();
                    TokenResult retried = safeGetToken(true);
                    if (retried.accessToken == null) {
                        writeTokenFailure(clientOut, retried.errorCode);
                        return;
                    }
                    conn = openUpstreamConnection(request, upstreamUrl, body, overrideAccept, retried.accessToken);
                    status = exchange(conn, body);
                }
            } catch (IOException unreachable) {
                writeJsonError(clientOut, 502, "Upstream Unavailable");
                return;
            }
            streamUpstreamResponse(conn, status, request.method, clientOut);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** Sends the body and returns the upstream status; any failure to reach the upstream surfaces here. */
    private static int exchange(HttpURLConnection conn, byte[] body) throws IOException {
        if (body.length > 0) {
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body);
            }
        }
        return conn.getResponseCode();
    }

    private TokenResult safeGetToken(boolean forceRefresh) {
        try {
            return tokenSupplier.getAccessToken(forceRefresh);
        } catch (IOException e) {
            return TokenResult.error("ERR_TRANSIENT_OFFLINE");
        }
    }

    private static void writeTokenFailure(OutputStream out, String errorCode) throws IOException {
        if ("ERR_TOKEN_EXPIRED".equals(errorCode) || "ERR_NOT_SIGNED_IN".equals(errorCode)) {
            writeJsonError(out, 401, "Unauthorized");
        } else {
            writeJsonError(out, 503, "Service Unavailable");
        }
    }

    private HttpURLConnection openUpstreamConnection(
            ParsedRequest request,
            String upstreamUrl,
            byte[] body,
            String overrideAccept,
            String accessToken) throws IOException {
        HttpURLConnection conn = network.open(new URL(upstreamUrl));
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod(request.method);

        for (Map.Entry<String, List<String>> entry : request.headers.entrySet()) {
            String key = entry.getKey();
            if (isStrippedOutboundHeader(key)) continue;
            if (overrideAccept != null && "accept".equals(key)) continue;
            for (String value : entry.getValue()) {
                conn.addRequestProperty(key, value);
            }
        }
        if (overrideAccept != null) {
            conn.setRequestProperty("Accept", overrideAccept);
        }
        // Always replace inbound local auth with short-lived Taku JWT and fixed UA for Cloudflare edge.
        conn.setRequestProperty("Authorization", "Bearer " + accessToken);
        conn.setRequestProperty("User-Agent", "taku-os-relay/1");

        if (body.length > 0 || "POST".equals(request.method) || "PUT".equals(request.method)) {
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(body.length);
        }
        return conn;
    }

    private static void streamUpstreamResponse(
            HttpURLConnection conn,
            int status,
            String method,
            OutputStream clientOut) throws IOException {
        String reason = conn.getResponseMessage();
        if (reason == null || reason.isEmpty()) reason = defaultReason(status);

        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n");

        boolean bodyDisallowed = "HEAD".equals(method) || status == 204 || status == 304;
        for (int i = 1; ; i++) {
            String name = conn.getHeaderFieldKey(i);
            String value = conn.getHeaderField(i);
            if (name == null && value == null) break;
            if (name == null) continue;
            String lower = name.toLowerCase(Locale.ROOT);
            if ("transfer-encoding".equals(lower)
                    || "connection".equals(lower)
                    || "content-length".equals(lower)) {
                continue;
            }
            head.append(name).append(": ").append(value).append("\r\n");
        }
        head.append("Connection: close\r\n");
        if (bodyDisallowed) {
            head.append("Content-Length: 0\r\n\r\n");
            clientOut.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
            clientOut.flush();
            closeResponseStreams(conn);
            return;
        }
        // Opened before the head is sent, while a failure can still be answered with a 502.
        InputStream upstreamStream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        head.append("Transfer-Encoding: chunked\r\n\r\n");
        clientOut.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        clientOut.flush();

        if (upstreamStream != null) {
            try (InputStream in = upstreamStream) {
                byte[] buffer = new byte[4096];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    if (n == 0) continue;
                    writeChunk(clientOut, buffer, n);
                    clientOut.flush();
                }
            } catch (IOException ignored) {
                // Propagate end of stream cleanly if upstream terminated after headers.
            }
        }
        clientOut.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        clientOut.flush();
    }

    private static void writeChunk(OutputStream out, byte[] data, int length) throws IOException {
        String sizeLine = Integer.toHexString(length) + "\r\n";
        out.write(sizeLine.getBytes(StandardCharsets.US_ASCII));
        out.write(data, 0, length);
        out.write('\r');
        out.write('\n');
    }

    private static void writeJsonError(OutputStream out, int status, String message) throws IOException {
        byte[] body = ("{\"error\":\"" + message + "\"}").getBytes(StandardCharsets.UTF_8);
        writeJsonBody(out, status, body);
    }

    /**
     * Emits a wrong-endpoint 400 matching Magpie's catalog.WrongEndpoint phrases so Magpie marks
     * this protocol unfit for the model and immediately switches to its native protocol.
     */
    private static void writeUnsupportedApiError(
            OutputStream out, String model, boolean hintResponses) throws IOException {
        String message =
                "Model "
                        + model
                        + " does not support this protocol"
                        + (hintResponses ? "; use /v1/responses" : "");
        JSONObject payload = new JSONObject();
        try {
            payload.put(
                    "error",
                    new JSONObject()
                            .put("type", "invalid_request_error")
                            .put("code", "unsupported_api_for_model")
                            .put("message", message));
        } catch (Exception ignored) {
            writeJsonError(out, 400, "unsupported_api_for_model");
            return;
        }
        writeJsonBody(out, 400, payload.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void writeJsonBody(OutputStream out, int status, byte[] body) throws IOException {
        String headers =
                "HTTP/1.1 " + status + " " + defaultReason(status) + "\r\n"
                        + "Content-Type: application/json; charset=utf-8\r\n"
                        + "Content-Length: " + body.length + "\r\n"
                        + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    private static JSONObject parseJsonObject(byte[] body) {
        if (body == null || body.length == 0) return null;
        int start = 0;
        while (start < body.length && Character.isWhitespace((char) (body[start] & 0xFF))) {
            start++;
        }
        if (start >= body.length || body[start] != '{') return null;
        try {
            return new JSONObject(new String(body, StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String extractModelString(JSONObject obj) {
        if (obj == null) return null;
        Object model = obj.opt("model");
        if (model instanceof String) {
            String trimmed = ((String) model).trim();
            return trimmed.isEmpty() ? null : trimmed;
        }
        return null;
    }

    private static final String GEMINI_MODELS_PREFIX = "/gemini/v1beta/models/";

    private static String extractGeminiGenerateModel(String path) {
        if (path == null || !path.startsWith(GEMINI_MODELS_PREFIX)) return null;
        String rest = path.substring(GEMINI_MODELS_PREFIX.length());
        int colon = rest.indexOf(':');
        if (colon <= 0) return null;
        String action = rest.substring(colon + 1);
        if (!"generateContent".equals(action) && !"streamGenerateContent".equals(action)) {
            return null;
        }
        String rawModel = rest.substring(0, colon);
        try {
            String decoded =
                    URLDecoder.decode(rawModel.replace("+", "%2B"), StandardCharsets.UTF_8.name())
                            .trim();
            return decoded.isEmpty() ? null : decoded;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static ParsedRequest readRequest(BufferedInputStream in) throws IOException {
        String requestLine = readAsciiLine(in, 8192);
        if (requestLine == null || requestLine.isEmpty()) return null;
        String[] parts = requestLine.split(" ");
        if (parts.length < 3) return null;
        String method = parts[0].toUpperCase(Locale.ROOT);
        String target = parts[1];

        Map<String, List<String>> headers = new LinkedHashMap<>();
        int totalHeaderBytes = requestLine.length();
        String line;
        while ((line = readAsciiLine(in, 16384)) != null) {
            if (line.isEmpty()) break;
            totalHeaderBytes += line.length();
            if (totalHeaderBytes > MAX_HEADER_BYTES) return null;
            int colon = line.indexOf(':');
            if (colon <= 0) return null;
            String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            headers.computeIfAbsent(name, ignored -> new ArrayList<>()).add(value);
        }

        byte[] body;
        String te = extractSingleValue(headers.get("transfer-encoding"));
        if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
            body = readChunkedBody(in);
        } else {
            String cl = extractSingleValue(headers.get("content-length"));
            if (cl != null) {
                int contentLength;
                try {
                    contentLength = Integer.parseInt(cl);
                } catch (NumberFormatException e) {
                    return null;
                }
                if (contentLength < 0) return null;
                if (contentLength > MAX_BODY_BYTES) throw new BodyTooLargeException();
                body = readFixedBytes(in, contentLength);
            } else {
                body = new byte[0];
            }
        }
        return new ParsedRequest(method, target, headers, body);
    }

    private static String readAsciiLine(InputStream in, int maxLen) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') {
                out.write(b);
                if (out.size() > maxLen) throw new IOException("Line too long");
            }
        }
        if (b == -1 && out.size() == 0) return null;
        return out.toString(StandardCharsets.ISO_8859_1);
    }

    private static byte[] readFixedBytes(InputStream in, int length) throws IOException {
        byte[] buf = new byte[length];
        int offset = 0;
        while (offset < length) {
            int n = in.read(buf, offset, length - offset);
            if (n < 0) throw new IOException("Unexpected EOF");
            offset += n;
        }
        return buf;
    }

    private static byte[] readChunkedBody(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readAsciiLine(in, 256);
            if (sizeLine == null) throw new IOException("Unexpected chunk EOF");
            int semi = sizeLine.indexOf(';');
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
            int chunkSize = Integer.parseInt(hex, 16);
            if (chunkSize == 0) {
                while (true) {
                    String trailer = readAsciiLine(in, 4096);
                    if (trailer == null || trailer.isEmpty()) break;
                }
                return out.toByteArray();
            }
            if (out.size() + chunkSize > MAX_BODY_BYTES) throw new BodyTooLargeException();
            out.write(readFixedBytes(in, chunkSize));
            readAsciiLine(in, 16);
        }
    }

    private static boolean hasHeaderConflict(List<String> values, String extracted) {
        return values != null && !values.isEmpty() && extracted == null;
    }

    private static String extractSingleValue(List<String> values) {
        if (values == null || values.isEmpty()) return null;
        String resolved = null;
        for (String v : values) {
            String trimmed = v == null ? "" : v.trim();
            if (trimmed.isEmpty() || containsControlOrWhitespace(trimmed)) return null;
            if (resolved == null) resolved = trimmed;
            else if (!resolved.equals(trimmed)) return null;
        }
        return resolved;
    }

    private static String extractSingleBearer(List<String> values) {
        if (values == null || values.isEmpty()) return null;
        String resolved = null;
        for (String v : values) {
            String trimmed = v == null ? "" : v.trim();
            if (trimmed.length() <= 7 || !trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
                return null;
            }
            String token = trimmed.substring(7).trim();
            if (token.isEmpty() || containsControlOrWhitespace(token)) return null;
            if (resolved == null) resolved = token;
            else if (!resolved.equals(token)) return null;
        }
        return resolved;
    }

    private static boolean containsControlOrWhitespace(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c)) return true;
        }
        return false;
    }

    private static boolean isStrippedOutboundHeader(String lowerName) {
        return "host".equals(lowerName)
                || "content-length".equals(lowerName)
                || "connection".equals(lowerName)
                || "transfer-encoding".equals(lowerName)
                || "accept-encoding".equals(lowerName)
                || "authorization".equals(lowerName)
                || "user-agent".equals(lowerName)
                || "x-api-key".equals(lowerName)
                || "x-goog-api-key".equals(lowerName)
                || "cookie".equals(lowerName)
                || "proxy-authorization".equals(lowerName);
    }

    private static void closeResponseStreams(HttpURLConnection conn) {
        try {
            if (conn.getErrorStream() != null) conn.getErrorStream().close();
        } catch (IOException ignored) {
        }
        try {
            conn.getInputStream().close();
        } catch (IOException ignored) {
        }
    }

    private static String toLowerHex(byte[] bytes) {
        char[] hex = new char[bytes.length * 2];
        char[] alphabet = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int b = bytes[i] & 0xFF;
            hex[i * 2] = alphabet[b >>> 4];
            hex[i * 2 + 1] = alphabet[b & 0x0F];
        }
        return new String(hex);
    }

    private static String stripTrailingSlash(String value) {
        if (value == null) return "";
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') end--;
        return value.substring(0, end);
    }

    private static String defaultReason(int status) {
        switch (status) {
            case 200: return "OK";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 413: return "Payload Too Large";
            case 502: return "Bad Gateway";
            case 503: return "Service Unavailable";
            default: return "OK";
        }
    }

    private static final class BodyTooLargeException extends IOException {}

    /**
     * Atomically verifies and consumes a one-time UI confirmation voucher from {@code taku_system_app}
     * over the SELinux-protected {@code taku-account-token} socket. Fails closed on any error.
     */
    static boolean consumeUiVoucher(String key, String threadId, String turnId, String decision, String voucher) {
        if (key == null || key.isEmpty() || decision == null || decision.isEmpty()
                || voucher == null || voucher.isEmpty()) {
            return false;
        }
        try (LocalSocket socket = new LocalSocket()) {
            socket.connect(new LocalSocketAddress(TOKEN_SOCKET_PATH, LocalSocketAddress.Namespace.FILESYSTEM));
            int uid = socket.getPeerCredentials().getUid();
            if (uid != 0 && uid != 1000) return false;
            socket.setSoTimeout(5_000);
            JSONObject req = new JSONObject()
                    .put("action", "consumeUiVoucher")
                    .put("key", key)
                    .put("threadId", threadId == null ? "" : threadId)
                    .put("turnId", turnId == null ? "" : turnId)
                    .put("decision", decision)
                    .put("voucher", voucher);
            socket.getOutputStream().write(req.toString().getBytes(StandardCharsets.UTF_8));
            socket.shutdownOutput();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = socket.getInputStream().read(buf)) != -1) {
                out.write(buf, 0, n);
                if (out.size() > 4096) return false;
            }
            JSONObject resp = new JSONObject(out.toString(StandardCharsets.UTF_8));
            return resp.optBoolean("ok") && resp.optBoolean("valid");
        } catch (Exception e) {
            return false;
        }
    }

    private static final class SocketTokenSupplier implements TokenSupplier {
        private static final java.util.concurrent.ScheduledExecutorService TIMEOUT_WATCHER =
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "taku-token-timeout");
                    t.setDaemon(true);
                    return t;
                });

        @Override
        public TokenResult getAccessToken(boolean forceRefresh) throws IOException {
            return getAccessToken(forceRefresh, TOKEN_TIMEOUT_MS);
        }

        @Override
        public TokenResult getAccessToken(boolean forceRefresh, int timeoutMs) throws IOException {
            try {
                JSONObject req = new JSONObject()
                        .put("action", "getAccessToken")
                        .put("forceRefresh", forceRefresh);
                return sendSocketRequest(req, "accessToken", timeoutMs);
            } catch (Exception e) {
                return TokenResult.error("ERR_TRANSIENT_OFFLINE");
            }
        }

        @Override
        public TokenResult getLocalAccountSubject(int timeoutMs) throws IOException {
            try {
                JSONObject req = new JSONObject().put("action", "getAccountSubject");
                TokenResult res = sendSocketRequest(req, "accountSub", timeoutMs);
                if (res.accessToken == null && "UNKNOWN_ACTION".equals(res.errorCode)) {
                    return null;
                }
                return res;
            } catch (Exception e) {
                return TokenResult.error("ERR_TRANSIENT_OFFLINE");
            }
        }

        private TokenResult sendSocketRequest(JSONObject req, String responseField, int timeoutMs) {
            int effectiveMs = Math.max(1, Math.min(TOKEN_TIMEOUT_MS, timeoutMs));
            LocalSocket socket = new LocalSocket();
            java.util.concurrent.ScheduledFuture<?> abort = TIMEOUT_WATCHER.schedule(() -> {
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }, effectiveMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            try (LocalSocket s = socket) {
                s.connect(new LocalSocketAddress(TOKEN_SOCKET_PATH, LocalSocketAddress.Namespace.FILESYSTEM));
                int uid = s.getPeerCredentials().getUid();
                if (uid != 0 && uid != 1000) {
                    return TokenResult.error("ERR_INVALID_RUNTIME_IDENTITY");
                }
                s.setSoTimeout(effectiveMs);
                s.getOutputStream().write(req.toString().getBytes(StandardCharsets.UTF_8));
                s.shutdownOutput();
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[1024];
                int n;
                while ((n = s.getInputStream().read(buf)) != -1) {
                    out.write(buf, 0, n);
                    if (out.size() > 64 * 1024) {
                        return TokenResult.error("ERR_TRANSIENT_OFFLINE");
                    }
                }
                JSONObject resp = new JSONObject(out.toString(StandardCharsets.UTF_8));
                if (!resp.optBoolean("ok")) {
                    return TokenResult.error(resp.optString("code", "ERR_TRANSIENT_OFFLINE"));
                }
                String value = resp.optString(responseField, "").trim();
                return value.isEmpty()
                        ? TokenResult.error("ERR_TRANSIENT_OFFLINE")
                        : TokenResult.ok(value);
            } catch (Exception e) {
                return TokenResult.error("ERR_TRANSIENT_OFFLINE");
            } finally {
                abort.cancel(false);
            }
        }
    }
}

package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Broker loopback relays for confined Codex workers (3428) and hosted ACP runtimes (3431).
 * Each listener owns separate per-process tokens. Only the broker authenticates to Magpie (3425).
 */
final class MagpieWorkerRelay {
    static final int DEFAULT_PORT = 3428;
    static final int DEFAULT_UPSTREAM_PORT = 3425;
    static final String BASE_URL = "http://127.0.0.1:" + DEFAULT_PORT + "/v1";

    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final long MAX_BODY_BYTES = ScreenScreenshotWindow.MAX_BYTES;
    private static final int MAX_ACTIVE_WORKERS = 64;
    private static final int HEADER_TIMEOUT_MS = 15_000;
    private static final int BODY_TIMEOUT_MS = 60_000;
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int IO_BUF_BYTES = 16 * 1024;
    private static final int MIB = 1024 * 1024;
    private static final int SCREEN_PARSE_MIB = 16;
    private static final int SCREEN_BUFFER_WAIT_MS = 1500;
    // Budget the fixed-size body and the bounded parser's temporary metadata together.
    private static final Semaphore SCREEN_REWRITE_CAPACITY = new Semaphore(128, true);

    private static final Set<String> STRIPPED_HEADERS = Set.of(
            "host",
            "authorization",
            "x-api-key",
            "proxy-authorization",
            "connection",
            "keep-alive",
            "proxy-connection",
            "upgrade",
            "te",
            "trailer",
            "expect"
    );

    interface TokenProvider {
        String authorizationHeader() throws Exception;
    }

    private static final class HttpError extends IOException {
        final int status;
        final String reason;

        HttpError(int status, String reason, String message) {
            super(message);
            this.status = status;
            this.reason = reason;
        }
    }

    private static final class BufferedSocketInput {
        private final byte[] buf;
        private int pos;
        private final int end;
        private final InputStream raw;

        BufferedSocketInput(byte[] buf, int pos, int end, InputStream raw) {
            this.buf = buf;
            this.pos = pos;
            this.end = end;
            this.raw = raw;
        }

        int read(byte[] dst, int off, int len) throws IOException {
            if (pos < end) {
                int n = Math.min(len, end - pos);
                System.arraycopy(buf, pos, dst, off, n);
                pos += n;
                return n;
            }
            return raw.read(dst, off, len);
        }

        int readByte() throws IOException {
            if (pos < end) {
                return buf[pos++] & 0xff;
            }
            return raw.read();
        }

        String readCrlfLine(int maxLen) throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream(64);
            while (true) {
                int b = readByte();
                if (b < 0) {
                    throw new HttpError(400, "Bad Request", "Unexpected EOF while reading chunked body");
                }
                if (b == '\r') {
                    int next = readByte();
                    if (next != '\n') {
                        throw new HttpError(400, "Bad Request", "Malformed CRLF line in chunked body");
                    }
                    return line.toString(StandardCharsets.ISO_8859_1);
                }
                if (b == '\n' || b == 0) {
                    throw new HttpError(400, "Bad Request", "Invalid control byte in chunked body");
                }
                if (line.size() >= maxLen) {
                    throw new HttpError(400, "Bad Request", "Chunked metadata line too large");
                }
                line.write(b);
            }
        }
    }

    private static MagpieWorkerRelay shared;
    static final int ACP_PORT = 3431;
    static final String ACP_BASE_URL = "http://127.0.0.1:" + ACP_PORT;
    private static MagpieWorkerRelay acpRelay;

    // Separate listener and token namespace: the app UID has no access to the
    // worker relay or to Magpie itself. Bind only on a hosted Magpie launch.
    static synchronized MagpieWorkerRelay acp() throws IOException {
        if (acpRelay == null || !acpRelay.running) {
            MagpieWorkerRelay created = new MagpieWorkerRelay(ACP_PORT, DEFAULT_UPSTREAM_PORT,
                    () -> "Bearer " + MagpieGatewayAuth.waitForToken(5_000L), true);
            created.startServer();
            acpRelay = created;
        }
        return acpRelay;
    }

    static synchronized MagpieWorkerRelay shared() throws IOException {
        if (shared == null || !shared.running) {
            MagpieWorkerRelay created = new MagpieWorkerRelay(
                    DEFAULT_PORT,
                    DEFAULT_UPSTREAM_PORT,
                    () -> "Bearer " + MagpieGatewayAuth.waitForToken(5_000L));
            created.startServer();
            shared = created;
        }
        return shared;
    }

    static synchronized void revokeShared(String workerId) {
        if (shared != null && workerId != null) {
            shared.revokeWorkerToken(workerId);
        }
    }

    private final boolean acpOnly;
    private final int requestedPort;
    private final int upstreamPort;
    private final TokenProvider upstreamAuth;
    private final SecureRandom random = new SecureRandom();
    private final Object tokenLock = new Object();
    // On the ACP listener each process gets exactly one protocol. The Codex listener
    // never accepts these tokens and retains its existing allowlist.
    private record Grant(byte[] token, String messagesModel) {}
    private final Map<String, Grant> workerTokens = new HashMap<>();
    private final Semaphore capacity = new Semaphore(MAX_ACTIVE_WORKERS);
    private final ExecutorService workers = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "taku-magpie-worker-relay");
        thread.setDaemon(true);
        return thread;
    });

    private ServerSocket serverSocket;
    private volatile boolean running;

    MagpieWorkerRelay(int requestedPort, int upstreamPort, TokenProvider upstreamAuth) {
        this(requestedPort, upstreamPort, upstreamAuth, false);
    }

    MagpieWorkerRelay(int requestedPort, int upstreamPort, TokenProvider upstreamAuth, boolean acpOnly) {
        this.acpOnly = acpOnly;
        this.requestedPort = requestedPort;
        this.upstreamPort = upstreamPort;
        this.upstreamAuth = upstreamAuth;
    }

    void startServer() throws IOException {
        synchronized (this) {
            if (running) return;
            serverSocket = new ServerSocket(requestedPort, 64, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));
            running = true;
            Thread acceptThread = new Thread(this::acceptLoop, "taku-magpie-worker-relay-accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
        }
    }

    void stopServer() {
        running = false;
        synchronized (tokenLock) {
            for (Grant grant : workerTokens.values()) {
                Arrays.fill(grant.token, (byte) 0);
            }
            workerTokens.clear();
        }
        ServerSocket sock = serverSocket;
        if (sock != null) {
            try {
                sock.close();
            } catch (IOException ignored) {
            }
        }
        workers.shutdownNow();
    }

    int port() {
        return serverSocket == null ? requestedPort : serverSocket.getLocalPort();
    }

    String issueWorkerToken(String workerId) {
        return issueToken(workerId, null);
    }

    String issueMessagesToken(String workerId, String model) {
        if (!acpOnly || model == null || model.isBlank() || model.length() > 160 || model.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("Invalid Messages grant");
        return issueToken(workerId, model);
    }

    private String issueToken(String workerId, String model) {
        if (workerId == null || workerId.isEmpty()) {
            throw new IllegalArgumentException("workerId must not be empty");
        }
        byte[] entropy = new byte[32];
        random.nextBytes(entropy);
        String token = "taku-worker-" + toLowerHex(entropy);
        Arrays.fill(entropy, (byte) 0);
        byte[] tokenBytes = token.getBytes(StandardCharsets.UTF_8);
        synchronized (tokenLock) {
            Grant old = workerTokens.put(workerId, new Grant(tokenBytes, model));
            if (old != null) Arrays.fill(old.token, (byte) 0);
        }
        return token;
    }

    void revokeWorkerToken(String workerId) {
        if (workerId == null) return;
        synchronized (tokenLock) {
            Grant old = workerTokens.remove(workerId);
            if (old != null) Arrays.fill(old.token, (byte) 0);
        }
    }

    private Grant authorize(String authHeader, String apiKey) {
        String token = apiKey != null ? apiKey : extractBearerToken(authHeader);
        if (token == null) return null;
        byte[] presented = token.getBytes(StandardCharsets.UTF_8);
        Grant matched = null;
        synchronized (tokenLock) {
            for (Grant grant : workerTokens.values()) {
                if (MessageDigest.isEqual(presented, grant.token) && (apiKey == null || grant.messagesModel != null)) {
                    matched = grant;
                }
            }
        }
        Arrays.fill(presented, (byte) 0);
        return matched;
    }

    private void acceptLoop() {
        while (running) {
            Socket client = null;
            try {
                client = serverSocket.accept();
            } catch (IOException e) {
                if (!running) break;
                continue;
            }
            if (!capacity.tryAcquire()) {
                try {
                    client.setSoTimeout(2_000);
                    sendJsonError(client.getOutputStream(), 503, "Service Unavailable", "Too many concurrent requests");
                } catch (IOException ignored) {
                } finally {
                    closeQuietly(client);
                }
                continue;
            }
            final Socket accepted = client;
            try {
                workers.execute(() -> {
                    try {
                        handleClient(accepted);
                    } finally {
                        capacity.release();
                    }
                });
            } catch (RuntimeException rejected) {
                capacity.release();
                closeQuietly(accepted);
            }
        }
    }

    private void handleClient(Socket client) {
        Socket upstream = null;
        int bufferPermits = 0;
        try {
            client.setTcpNoDelay(true);
            client.setSoTimeout(HEADER_TIMEOUT_MS);
            InputStream clientIn = client.getInputStream();
            OutputStream clientOut = client.getOutputStream();

            byte[] headerBuf = new byte[MAX_HEADER_BYTES];
            int totalRead = 0;
            int headerEnd = -1;
            while (totalRead < headerBuf.length) {
                int n = clientIn.read(headerBuf, totalRead, headerBuf.length - totalRead);
                if (n < 0) break;
                totalRead += n;
                headerEnd = findHeaderEnd(headerBuf, totalRead);
                if (headerEnd > 0) break;
            }
            if (headerEnd < 0) {
                if (totalRead >= headerBuf.length) {
                    sendJsonError(clientOut, 431, "Request Header Fields Too Large", "Request headers exceed limit");
                } else {
                    sendJsonError(clientOut, 400, "Bad Request", "Malformed or incomplete HTTP headers");
                }
                return;
            }

            String headerText = new String(headerBuf, 0, headerEnd - 4, StandardCharsets.ISO_8859_1);
            String[] lines = headerText.split("\r\n", -1);
            if (lines.length == 0 || lines[0].isEmpty()) {
                sendJsonError(clientOut, 400, "Bad Request", "Missing HTTP request line");
                return;
            }

            String[] reqLine = lines[0].split(" ", -1);
            if (reqLine.length != 3) {
                sendJsonError(clientOut, 400, "Bad Request", "Malformed HTTP request line");
                return;
            }
            String method = reqLine[0];
            String target = reqLine[1];
            String version = reqLine[2];
            if (!isToken(method) || !("HTTP/1.1".equals(version) || "HTTP/1.0".equals(version))) {
                sendJsonError(clientOut, 400, "Bad Request", "Unsupported HTTP method or version");
                return;
            }
            String path = validateAndExtractPath(target);
            if (path == null) {
                sendJsonError(clientOut, 400, "Bad Request", "Invalid request target");
                return;
            }

            List<Map.Entry<String, String>> parsedHeaders = new ArrayList<>();
            String authHeader = null;
            String apiKey = null;
            boolean sawHost = false;
            boolean sawAuth = false;
            boolean sawContentLength = false;
            boolean sawTransferEncoding = false;
            boolean chunked = false;
            boolean expect100Continue = false;
            long contentLength = 0;
            Set<String> connectionTokens = new HashSet<>();

            for (int i = 1; i < lines.length; i++) {
                String line = lines[i];
                if (line.isEmpty()) {
                    sendJsonError(clientOut, 400, "Bad Request", "Unexpected empty header line");
                    return;
                }
                if (line.charAt(0) == ' ' || line.charAt(0) == '\t') {
                    sendJsonError(clientOut, 400, "Bad Request", "Obsolete header folding is rejected");
                    return;
                }
                int colon = line.indexOf(':');
                if (colon <= 0) {
                    sendJsonError(clientOut, 400, "Bad Request", "Malformed HTTP header");
                    return;
                }
                String name = line.substring(0, colon);
                if (!isToken(name)) {
                    sendJsonError(clientOut, 400, "Bad Request", "Invalid header name");
                    return;
                }
                String value = trimOws(line.substring(colon + 1));
                if (hasControlChars(value)) {
                    sendJsonError(clientOut, 400, "Bad Request", "Invalid control character in header value");
                    return;
                }
                String lower = name.toLowerCase(Locale.ROOT);
                switch (lower) {
                    case "host":
                        if (sawHost) {
                            sendJsonError(clientOut, 400, "Bad Request", "Duplicate Host header");
                            return;
                        }
                        sawHost = true;
                        break;
                    case "x-api-key":
                        if (!acpOnly) break;
                        if (apiKey != null) {
                            sendJsonError(clientOut, 400, "Bad Request", "Duplicate API key");
                            return;
                        }
                        apiKey = value;
                        break;
                    case "authorization":
                        if (sawAuth) {
                            sendJsonError(clientOut, 400, "Bad Request", "Duplicate Authorization header");
                            return;
                        }
                        sawAuth = true;
                        authHeader = value;
                        break;
                    case "content-length":
                        if (sawContentLength) {
                            sendJsonError(clientOut, 400, "Bad Request", "Duplicate Content-Length header");
                            return;
                        }
                        sawContentLength = true;
                        contentLength = parseNonNegativeLength(value);
                        if (contentLength < 0) {
                            sendJsonError(clientOut, 400, "Bad Request", "Invalid Content-Length");
                            return;
                        }
                        if (contentLength > MAX_BODY_BYTES) {
                            sendJsonError(clientOut, 413, "Payload Too Large", "Request body exceeds limit");
                            return;
                        }
                        break;
                    case "transfer-encoding":
                        if (sawTransferEncoding) {
                            sendJsonError(clientOut, 400, "Bad Request", "Duplicate Transfer-Encoding header");
                            return;
                        }
                        sawTransferEncoding = true;
                        if (!"chunked".equals(value.toLowerCase(Locale.ROOT))) {
                            sendJsonError(clientOut, 501, "Not Implemented", "Unsupported Transfer-Encoding");
                            return;
                        }
                        chunked = true;
                        break;
                    case "connection":
                        for (String tok : value.split(",")) {
                            String trimmed = trimOws(tok).toLowerCase(Locale.ROOT);
                            if (!trimmed.isEmpty()) connectionTokens.add(trimmed);
                        }
                        break;
                    case "expect":
                        if ("100-continue".equalsIgnoreCase(value)) {
                            expect100Continue = true;
                        }
                        break;
                    default:
                        break;
                }
                parsedHeaders.add(new AbstractMap.SimpleImmutableEntry<>(name, value));
            }

            if (sawContentLength && sawTransferEncoding) {
                sendJsonError(clientOut, 400, "Bad Request", "Conflicting Content-Length and Transfer-Encoding");
                return;
            }
            Grant grant = authorize(authHeader, apiKey);
            if (grant == null || (apiKey != null && sawAuth)) {
                sendJsonError(clientOut, 401, "Unauthorized", "Missing or invalid worker token");
                return;
            }
            boolean messages = grant.messagesModel != null;
            boolean allowed = messages
                    ? "POST".equals(method) && ("/v1/messages".equals(path) || "/v1/messages/count_tokens".equals(path))
                    : isAllowedRoute(method, path) && (!acpOnly || "/v1/responses".equals(path));
            if (!allowed) {
                sendJsonError(clientOut, 403, "Forbidden", "Route not permitted for worker");
                return;
            }

            boolean identityEncoding = true;
            for (Map.Entry<String, String> entry : parsedHeaders) {
                if (entry.getKey().equalsIgnoreCase("Content-Encoding")
                        && !entry.getValue().equalsIgnoreCase("identity")) identityEncoding = false;
            }
            // Pinned Messages clients send JSON with a known length. Never fall through
            // to their native model if the user's Magpie selection cannot be applied.
            if (messages && (chunked || !identityEncoding || contentLength <= 0)) {
                sendJsonError(clientOut, 400, "Bad Request", "Expected fixed-length Messages JSON");
                return;
            }
            if (messages || (!acpOnly && "POST".equals(method) && "/v1/responses".equals(path) && !chunked
                    && identityEncoding && contentLength > 0)) {
                int requested = (int) ((contentLength + MIB - 1) / MIB) + SCREEN_PARSE_MIB;
                if (!SCREEN_REWRITE_CAPACITY.tryAcquire(requested, SCREEN_BUFFER_WAIT_MS, TimeUnit.MILLISECONDS)) {
                    sendJsonError(clientOut, 503, "Service Unavailable", "Request buffer is busy. Retry the request.");
                    return;
                }
                bufferPermits = requested;
            }

            String upstreamBearer;
            try {
                upstreamBearer = upstreamAuth.authorizationHeader();
            } catch (Exception e) {
                sendJsonError(clientOut, 502, "Bad Gateway", "Upstream Magpie auth token unavailable");
                return;
            }
            if (upstreamBearer == null || upstreamBearer.isEmpty() || hasControlChars(upstreamBearer)) {
                sendJsonError(clientOut, 502, "Bad Gateway", "Upstream Magpie auth token unavailable");
                return;
            }

            upstream = new Socket();
            upstream.connect(
                    new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), upstreamPort),
                    CONNECT_TIMEOUT_MS);
            upstream.setTcpNoDelay(true);

            if (expect100Continue && "HTTP/1.1".equals(version)) {
                clientOut.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                clientOut.flush();
            }
            client.setSoTimeout(BODY_TIMEOUT_MS);
            BufferedSocketInput bodyIn = new BufferedSocketInput(headerBuf, headerEnd, totalRead, clientIn);
            ScreenScreenshotWindow.Rewrite rewritten = null;
            if (bufferPermits != 0) {
                byte[] body = readFixedBody(bodyIn, (int) contentLength);
                try {
                    rewritten = messages ? ScreenScreenshotWindow.withModel(body, grant.messagesModel)
                            : ScreenScreenshotWindow.plan(body, ScreenScreenshotWindow.KEEP);
                } catch (IllegalArgumentException invalid) {
                    sendJsonError(clientOut, 400, "Bad Request", "Invalid Messages request");
                    return;
                }
            }

            StringBuilder forward = new StringBuilder(1024);
            forward.append(method).append(' ').append(target).append(" HTTP/1.1\r\n");
            forward.append("Host: 127.0.0.1:").append(upstreamPort).append("\r\n");
            forward.append("Authorization: ").append(upstreamBearer).append("\r\n");
            forward.append("Connection: close\r\n");
            for (Map.Entry<String, String> entry : parsedHeaders) {
                String lower = entry.getKey().toLowerCase(Locale.ROOT);
                if (STRIPPED_HEADERS.contains(lower) || connectionTokens.contains(lower)
                        || rewritten != null && (lower.equals("content-length") || lower.equals("transfer-encoding"))) {
                    continue;
                }
                forward.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
            }
            if (rewritten != null) forward.append("Content-Length: ").append(rewritten.length()).append("\r\n");
            forward.append("\r\n");

            OutputStream upstreamOut = upstream.getOutputStream();
            upstreamOut.write(forward.toString().getBytes(StandardCharsets.ISO_8859_1));
            upstreamOut.flush();

            if (rewritten != null) {
                rewritten.writeTo(upstreamOut);
                // The following response stream may stay open long after the body is sent.
                rewritten = null;
                SCREEN_REWRITE_CAPACITY.release(bufferPermits);
                bufferPermits = 0;
            } else if (chunked) {
                copyChunkedBody(bodyIn, upstreamOut);
            } else if (contentLength > 0) {
                copyFixedBody(bodyIn, upstreamOut, contentLength);
            }
            upstreamOut.flush();

            client.setSoTimeout(0);
            InputStream upstreamIn = upstream.getInputStream();
            byte[] io = new byte[IO_BUF_BYTES];
            int n;
            while ((n = upstreamIn.read(io)) >= 0) {
                if (n > 0) {
                    clientOut.write(io, 0, n);
                    clientOut.flush();
                }
            }
        } catch (HttpError httpErr) {
            try {
                sendJsonError(client.getOutputStream(), httpErr.status, httpErr.reason, httpErr.getMessage());
            } catch (IOException ignored) {
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
        } finally {
            if (bufferPermits != 0) SCREEN_REWRITE_CAPACITY.release(bufferPermits);
            closeQuietly(upstream);
            closeQuietly(client);
        }
    }

    private static boolean isAllowedRoute(String method, String path) {
        if ("GET".equals(method)) {
            return "/v1/codex/models".equals(path);
        }
        if ("POST".equals(method)) {
            return "/v1/responses".equals(path) || "/v1/responses/compact".equals(path);
        }
        return false;
    }

    private static String validateAndExtractPath(String target) {
        if (target == null || target.isEmpty() || target.charAt(0) != '/') {
            return null;
        }
        if (hasControlChars(target)) return null;
        for (int i = 0; i < target.length(); i++) {
            char ch = target.charAt(i);
            if (ch == '#' || ch == '\\' || Character.isWhitespace(ch)) {
                return null;
            }
        }
        String lower = target.toLowerCase(Locale.ROOT);
        if (lower.contains("..") || lower.contains("//")
                || lower.contains("%2f") || lower.contains("%5c") || lower.contains("%2e")) {
            return null;
        }
        int q = target.indexOf('?');
        return q >= 0 ? target.substring(0, q) : target;
    }

    private static byte[] readFixedBody(BufferedSocketInput in, int contentLength) throws IOException {
        byte[] body = new byte[contentLength];
        byte[] io = new byte[Math.min(contentLength, IO_BUF_BYTES)];
        int offset = 0;
        while (offset < body.length) {
            int n = in.read(io, 0, Math.min(io.length, body.length - offset));
            if (n < 0) throw new HttpError(400, "Bad Request", "Truncated HTTP request body");
            System.arraycopy(io, 0, body, offset, n);
            offset += n;
        }
        return body;
    }

    private static void copyFixedBody(BufferedSocketInput in, OutputStream out, long contentLength) throws IOException {
        byte[] io = new byte[IO_BUF_BYTES];
        long remaining = contentLength;
        while (remaining > 0) {
            int want = (int) Math.min(io.length, remaining);
            int n = in.read(io, 0, want);
            if (n < 0) {
                throw new HttpError(400, "Bad Request", "Truncated HTTP request body");
            }
            if (n > 0) {
                out.write(io, 0, n);
                remaining -= n;
            }
        }
    }

    private static void copyChunkedBody(BufferedSocketInput in, OutputStream out) throws IOException {
        byte[] io = new byte[IO_BUF_BYTES];
        long total = 0;
        while (true) {
            String sizeLine = in.readCrlfLine(128);
            int semi = sizeLine.indexOf(';');
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine);
            if (hex.isEmpty()) {
                throw new HttpError(400, "Bad Request", "Empty chunk size");
            }
            long chunkSize;
            try {
                for (int i = 0; i < hex.length(); i++) {
                    char c = hex.charAt(i);
                    if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) {
                        throw new HttpError(400, "Bad Request", "Invalid hex digit in chunk size");
                    }
                }
                chunkSize = Long.parseLong(hex, 16);
            } catch (NumberFormatException e) {
                throw new HttpError(400, "Bad Request", "Invalid chunk size");
            }
            if (chunkSize < 0 || chunkSize > MAX_BODY_BYTES || total + chunkSize > MAX_BODY_BYTES) {
                throw new HttpError(413, "Payload Too Large", "Chunked request body exceeds limit");
            }
            out.write((sizeLine + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            if (chunkSize == 0) {
                for (int trailers = 0; trailers < 64; trailers++) {
                    String trailer = in.readCrlfLine(4096);
                    out.write((trailer + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                    if (trailer.isEmpty()) {
                        out.flush();
                        return;
                    }
                }
                throw new HttpError(400, "Bad Request", "Too many chunked trailers");
            }
            long left = chunkSize;
            while (left > 0) {
                int want = (int) Math.min(io.length, left);
                int n = in.read(io, 0, want);
                if (n < 0) {
                    throw new HttpError(400, "Bad Request", "Truncated chunk payload");
                }
                if (n > 0) {
                    out.write(io, 0, n);
                    left -= n;
                }
            }
            int cr = in.readByte();
            int lf = in.readByte();
            if (cr != '\r' || lf != '\n') {
                throw new HttpError(400, "Bad Request", "Missing CRLF after chunk payload");
            }
            out.write('\r');
            out.write('\n');
            out.flush();
            total += chunkSize;
        }
    }

    private static int findHeaderEnd(byte[] buf, int len) {
        for (int i = 3; i < len; i++) {
            if (buf[i - 3] == '\r' && buf[i - 2] == '\n' && buf[i - 1] == '\r' && buf[i] == '\n') {
                return i + 1;
            }
        }
        return -1;
    }

    private static boolean isToken(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) continue;
            if ("!#$%&'*+-.^_`|~".indexOf(c) >= 0) continue;
            return false;
        }
        return true;
    }

    private static boolean hasControlChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c < 0x20 && c != '\t') || c == 0x7f) return true;
        }
        return false;
    }

    private static String trimOws(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && (s.charAt(start) == ' ' || s.charAt(start) == '\t')) start++;
        while (end > start && (s.charAt(end - 1) == ' ' || s.charAt(end - 1) == '\t')) end--;
        return s.substring(start, end);
    }

    private static long parseNonNegativeLength(String value) {
        if (value == null || value.isEmpty()) return -1;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') return -1;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String extractBearerToken(String header) {
        if (header == null || header.length() < 8) return null;
        if (!header.regionMatches(true, 0, "Bearer ", 0, 7)) return null;
        int start = 7;
        while (start < header.length() && (header.charAt(start) == ' ' || header.charAt(start) == '\t')) {
            start++;
        }
        if (start >= header.length()) return null;
        for (int i = start; i < header.length(); i++) {
            char c = header.charAt(i);
            if (c <= 0x20 || c >= 0x7f) return null;
        }
        return header.substring(start);
    }

    private static void sendJsonError(OutputStream out, int status, String reason, String detail) throws IOException {
        String escaped = escapeJson(detail == null ? reason : detail);
        byte[] body = ("{\"error\":{\"message\":\"" + escaped + "\"}}").getBytes(StandardCharsets.UTF_8);
        String header = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + (status == 503 ? "Retry-After: 1\r\n" : "")
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static String escapeJson(String raw) {
        StringBuilder out = new StringBuilder(raw.length() + 8);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '"' || c == '\\') {
                out.append('\\').append(c);
            } else if (c < 0x20) {
                out.append(' ');
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static String toLowerHex(byte[] bytes) {
        char[] hex = new char[bytes.length * 2];
        final char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xff;
            hex[i * 2] = digits[v >>> 4];
            hex[i * 2 + 1] = digits[v & 0x0f];
        }
        return new String(hex);
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }
}

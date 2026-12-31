// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;
import org.json.*;

/**
 * Exchanges one WebRTC offer for Skydive's answer with the ChatGPT account the shared Codex app-server
 * is signed in with. The account file is only read here: Codex alone rotates its tokens, and which
 * model route the assistant uses is neither consulted nor changed. Nothing here is logged, and no
 * token, SDP or upstream error text leaves in a failure.
 *
 * A call belongs to one sign-in. The engine learns its {@link #authorization} when the call opens and
 * presents it with every offer, reconnects included; it stops being valid when the account changes or is
 * signed out, also if that happens while the service is still answering or the tokens are being renewed.
 * Signing in again is a new sign-in, whoever it is. Whether the phone is locked plays no part in it.
 */
final class SkydiveHandshake {
    /** Asks the owner of the account file to rotate its tokens. Success alone does not prove it did. */
    interface Refresher { void refresh() throws Exception; }
    interface Service { Reply post(Map<String, String> headers, byte[] body, long deadlineMs) throws IOException; }
    record Reply(int status, byte[] body) { }

    static final int MAX_SDP_CHARS = 48 * 1024;
    /** The offer escaped as JSON, with room for the goal. */
    static final int MAX_REQUEST_BYTES = 128 * 1024;
    private static final int MAX_AUTH_BYTES = 64 * 1024, MAX_REPLY_BYTES = 256 * 1024, MAX_GOAL_CHARS = 4000;
    private static final long REFRESH_BEFORE_MS = TimeUnit.MINUTES.toMillis(5), STALE_REFRESH_MS = TimeUnit.DAYS.toMillis(8);
    private static final long DEADLINE_MS = 28_000;
    private static final Set<String> FIELDS = Set.of("op", "authorization", "offerSdp", "goal", "effort", "display", "abilities", "replies");
    private static final Set<String> EFFORTS = Set.of("low", "medium", "high");

    /** Codex runs as system and keeps this file private to itself. */
    static final SkydiveHandshake SYSTEM = new SkydiveHandshake(Path.of("/data/local/agentos/home/.codex/auth.json"), 1000,
            () -> NativeBridge.askCodex("account/read", new JSONObject().put("refreshToken", true)), new ChatGptService(PhoneNetwork.SYSTEM), System::currentTimeMillis);

    private final Path account;
    private final int owner;
    private final Refresher refresher;
    private final Service service;
    private final LongSupplier clock;
    /** By authorization, so that nobody waits for the refresh of another sign-in. */
    private final Map<String, CompletableFuture<Void>> refreshes = new ConcurrentHashMap<>();
    /** No authorization outlives this process, which sees every change of the account. */
    private final String issuer = UUID.randomUUID().toString();
    private String signedIn;
    private long signIns;

    SkydiveHandshake(Path account, int owner, Refresher refresher, Service service, LongSupplier clock) {
        this.account = account; this.owner = owner; this.refresher = refresher; this.service = service; this.clock = clock;
    }

    private record Credentials(String token, String accountId, String user, long authenticatedAt, long expiresAt, long refreshedAt) {
        /** Rotated tokens name the same person, workspace and time of signing in (OpenID Connect Core 12.2); anything else is another sign-in. */
        String identity() { return new JSONArray().put(accountId).put(user).put(authenticatedAt).toString(); }
        boolean due(long now) {
            return expiresAt > 0 ? expiresAt - now < REFRESH_BEFORE_MS : now - refreshedAt > STALE_REFRESH_MS;
        }
    }

    /** Credentials together with the sign-in they belong to. */
    private record SignIn(Credentials credentials, String authorization) { }

    /** Whether the system holds a usable ChatGPT sign-in, whatever route the assistant itself uses. */
    boolean signedIn() { return current() != null; }

    /** Names the current sign-in without saying whose it is, or null while there is none. Signing in again gives a new one. */
    String authorization() {
        SignIn now = current();
        return now == null ? null : now.authorization();
    }

    /** Codex completed a sign-in: a new one, also when the same person signed out and in before anybody read the file. */
    synchronized void signedInAgain() { signIns++; }

    /** The saved sign-in, or null. The only way to the account file, so whoever reads it notices a change for everybody. */
    private synchronized SignIn current() {
        Credentials now = null;
        try { now = credentials(); }
        catch (JSONException unfinished) { return null; /* Codex rewrites the file in place: half a file is no sign-out. */ }
        catch (Exception signedOut) { /* Nobody. */ }
        String identity = now == null ? null : now.identity();
        if (!Objects.equals(identity, signedIn)) { signedIn = identity; signIns++; }
        return now == null ? null : new SignIn(now, issuer + ":" + signIns);
    }

    /** The credentials saved now, if they still are those of the sign-in [authorization] names. */
    private Credentials confirmed(String authorization) throws AudioConfigFailure {
        SignIn now = current();
        if (now == null || !now.authorization().equals(authorization)) throw failure("ACCOUNT_CHANGED");
        return now.credentials();
    }

    JSONObject exchange(JSONObject request) throws Exception {
        String offer = offer(request);
        if (!(request.opt("authorization") instanceof String authorization)) throw failure("INVALID_ARGUMENT");
        byte[] body = payload(request, offer).toString().getBytes(StandardCharsets.UTF_8);
        long deadline = clock.getAsLong() + DEADLINE_MS;
        if (!signedIn()) throw failure("LOGIN_REQUIRED");
        Credentials credentials = confirmed(authorization);
        if (credentials.due(clock.getAsLong())) credentials = refreshed(credentials, authorization);
        Reply reply = post(credentials, authorization, body, deadline);
        if (reply.status() == 401) reply = post(refreshed(credentials, authorization), authorization, body, deadline);
        confirmed(authorization);
        return new JSONObject().put("answerSdp", answer(reply));
    }

    private Reply post(Credentials credentials, String authorization, byte[] body, long deadline) throws AudioConfigFailure {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + credentials.token());
        headers.put("originator", "taku_live");
        if (!credentials.accountId().isEmpty()) headers.put("chatgpt-account-id", credentials.accountId());
        headers.put("User-Agent", "Skydive/1.0 (macOS) SkydiveEvents/1");
        headers.put("OAI-Client-Version", "26.1213.1002518");
        headers.put("Content-Type", "application/json");
        long left = deadline - clock.getAsLong();
        if (left <= 0) throw failure("NETWORK_ERROR");
        // The last thing before anything is sent.
        confirmed(authorization);
        try { return service.post(headers, body, left); }
        catch (IOException unreachable) { throw failure("NETWORK_ERROR"); }
    }

    private static String answer(Reply reply) throws AudioConfigFailure {
        int status = reply.status();
        if (status == 401) throw failure("LOGIN_REQUIRED");
        if (status == 403) throw failure("FORBIDDEN");
        if (status == 429) throw failure("RATE_LIMITED");
        if (status >= 500) throw failure("NETWORK_ERROR");
        // Redirects and other refusals are the service declining this offer; asking again changes nothing.
        if (status < 200 || status >= 300) throw failure("INVALID_SDP");
        String sdp = null;
        try { sdp = new JSONObject(new String(reply.body(), StandardCharsets.UTF_8)).getJSONObject("transport").getString("sdp"); }
        catch (JSONException unreadable) { /* Reported below. */ }
        return sdp(sdp);
    }

    /** Refreshes once for every caller of the same sign-in, then trusts only what the file says. */
    private Credentials refreshed(Credentials stale, String authorization) throws Exception {
        CompletableFuture<Void> mine = new CompletableFuture<>();
        CompletableFuture<Void> running = refreshes.putIfAbsent(authorization, mine);
        if (running == null) {
            try {
                if (rotated(stale, authorization) == null) refresher.refresh();
            } catch (Exception failed) { /* The file decides below, for this caller and those waiting. */ }
            finally { refreshes.remove(authorization, mine); mine.complete(null); }
        } else running.join();
        Credentials next = rotated(stale, authorization);
        if (next == null) throw failure("REFRESH_FAILED");
        return next;
    }

    /** The credentials now saved for the same sign-in, or null while they are still [stale]. */
    private Credentials rotated(Credentials stale, String authorization) throws AudioConfigFailure {
        Credentials next = confirmed(authorization);
        return next.token().equals(stale.token()) ? null : next;
    }

    private Credentials credentials() throws IOException, JSONException {
        JSONObject auth = new JSONObject(readAccount());
        if (!"chatgpt".equals(auth.opt("auth_mode"))) throw new IOException("Not a ChatGPT sign-in");
        JSONObject tokens = auth.getJSONObject("tokens");
        String token = header(tokens.get("access_token"));
        String accountId = tokens.isNull("account_id") ? "" : header(tokens.get("account_id"));
        JSONObject claims = claims(token);
        return new Credentials(token, accountId, claims.optString("sub"),
                claims(tokens.optString("id_token")).optLong("auth_time"), claims.optLong("exp") * 1000, refreshedAt(auth.opt("last_refresh")));
    }

    private String readAccount() throws IOException {
        PosixFileAttributes attributes = Files.readAttributes(account, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        Set<PosixFilePermission> allowed = EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
        if (!attributes.isRegularFile() || !allowed.containsAll(attributes.permissions())
                || !Objects.equals(Files.getAttribute(account, "unix:uid", LinkOption.NOFOLLOW_LINKS), owner))
            throw new IOException("Unexpected account file");
        try (SeekableByteChannel file = Files.newByteChannel(account, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
            ByteBuffer bytes = ByteBuffer.allocate(MAX_AUTH_BYTES + 1);
            while (bytes.hasRemaining() && file.read(bytes) >= 0) { }
            if (!bytes.hasRemaining()) throw new IOException("Unexpected account file size");
            return new String(bytes.array(), 0, bytes.position(), StandardCharsets.UTF_8);
        }
    }

    /** A value that can only ever be one header value. */
    private static String header(Object value) throws IOException {
        if (!(value instanceof String text) || text.isEmpty() || text.length() > 16 * 1024 || !text.chars().allMatch(c -> c > 32 && c < 127))
            throw new IOException("Unexpected account value");
        return text;
    }

    /** What the token says about itself: whose it is and when it ends. Empty for one that says nothing. */
    private static JSONObject claims(String token) {
        String[] parts = token.split("\\.");
        try { return parts.length == 3 ? new JSONObject(new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8)) : new JSONObject(); }
        catch (IllegalArgumentException | JSONException opaque) { return new JSONObject(); }
    }

    private static long refreshedAt(Object value) {
        try { return value instanceof String text ? Instant.parse(text).toEpochMilli() : 0; }
        catch (java.time.format.DateTimeParseException unknown) { return 0; }
    }

    private static String offer(JSONObject request) throws AudioConfigFailure {
        for (Iterator<String> keys = request.keys(); keys.hasNext();) if (!FIELDS.contains(keys.next())) throw failure("INVALID_ARGUMENT");
        return sdp(request.opt("offerSdp"));
    }

    private static String sdp(Object value) throws AudioConfigFailure {
        if (!(value instanceof String text) || text.length() > MAX_SDP_CHARS || !text.startsWith("v=0") || !text.contains("\nm=")
                || !text.chars().allMatch(c -> c >= 32 && c < 127 || c == '\r' || c == '\n')) throw failure("INVALID_SDP");
        return text;
    }

    static JSONObject payload(JSONObject request, String offer) throws Exception {
        Object goal = request.has("goal") ? request.get("goal") : "", effort = request.has("effort") ? request.get("effort") : "medium";
        if (!(goal instanceof String goalText) || goalText.length() > MAX_GOAL_CHARS || !EFFORTS.contains(effort)) throw failure("INVALID_ARGUMENT");
        String context;
        try { context = SkydivePrompt.context(request); }
        catch (IllegalArgumentException | JSONException invalid) { throw failure("INVALID_ARGUMENT"); }
        JSONObject computer = new JSONObject().put("platform", "macos").put("reasoning_effort", effort)
                .put("command_extensions", new JSONArray().put("hangup"))
                .put("timing", new JSONObject().put("sleep_mode", "relative").put("client_monotonic", true).put("client_action_freshness", true));
        if (SkydivePrompt.draws(request)) computer.put("drawing", new JSONObject().put("supported", new JSONArray().put("ink").put("annotations.clear")));
        JSONObject session = new JSONObject().put("type", "skydive").put("computer", computer).put("context", context);
        if (!goalText.isBlank()) session.put("input", new JSONArray().put(new JSONObject().put("type", "message").put("role", "user")
                .put("content", new JSONArray().put(new JSONObject().put("type", "input_text").put("text", goalText)))));
        return new JSONObject().put("session", session)
                .put("transport", new JSONObject().put("type", "webrtc").put("dcid", 0).put("sdp", offer));
    }

    private static AudioConfigFailure failure(String code) { return new AudioConfigFailure(code, code); }

    /** The one address these credentials may be sent to, over the phone's route to the internet. */
    static final class ChatGptService implements Service {
        private static final String ADDRESS = "https://chatgpt.com/realtime/sd";
        private static final int CONNECT_MS = 10_000;
        private final PhoneNetwork network;

        ChatGptService(PhoneNetwork network) { this.network = network; }

        @Override public Reply post(Map<String, String> headers, byte[] body, long deadlineMs) throws IOException {
            long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMs);
            HttpURLConnection connection = network.open(new URL(ADDRESS));
            try {
                connection.setInstanceFollowRedirects(false); connection.setUseCaches(false);
                connection.setConnectTimeout((int) Math.min(CONNECT_MS, deadlineMs)); connection.setReadTimeout((int) deadlineMs);
                connection.setRequestMethod("POST"); connection.setDoOutput(true);
                headers.forEach(connection::setRequestProperty);
                // A fresh connection and a streamed body: the platform cannot silently send the offer twice.
                connection.setRequestProperty("Connection", "close");
                connection.setFixedLengthStreamingMode(body.length);
                try (OutputStream out = connection.getOutputStream()) { out.write(body); }
                int status = connection.getResponseCode();
                if (status < 200 || status >= 300) return new Reply(status, new byte[0]);
                try (InputStream in = connection.getInputStream()) { return new Reply(status, read(in, end)); }
            } finally { connection.disconnect(); }
        }

        private static byte[] read(InputStream in, long end) throws IOException {
            ByteArrayOutputStream reply = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int count; (count = in.read(buffer)) >= 0;) {
                reply.write(buffer, 0, count);
                if (reply.size() > MAX_REPLY_BYTES || System.nanoTime() - end > 0) throw new IOException("Reply out of bounds");
            }
            return reply.toByteArray();
        }
    }
}

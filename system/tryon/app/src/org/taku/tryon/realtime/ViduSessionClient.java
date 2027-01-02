// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLParameters;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.drafts.Draft_6455;
import org.java_websocket.handshake.ServerHandshake;
import org.json.JSONObject;

/** Vidu S2-Editing control channel. The RTC transport owns camera, audio policy, and video frames. */
final class ViduSessionClient {
    static final String TRY_ON = "virtual_tryon";
    static final String REPLACE_SUBJECT = "subject_replacement";
    private static final int MAX_JSON_BYTES = 64 * 1024;
    private static final int MAX_REFERENCE_BYTES = 360 * 1024;
    private static final int MAX_INIT_ATTEMPTS = 6;
    private static final int MAX_CLOSE_POLLS = 3;
    private static final String JPEG_PREFIX = "data:image/jpeg;base64,";

    interface Listener {
        void onReady(Session session);
        void onFailure(String code);
        void onCleanup(boolean confirmed);
    }

    static final class Session {
        final String id, appId, channelId, token, userId, renderUid;
        final int maxDurationSeconds;

        Session(JSONObject response) throws Failure {
            JSONObject live = response.optJSONObject("live");
            JSONObject rtc = response.optJSONObject("rtc");
            id = field(live, "id", 40);
            if (!id.matches("[1-9][0-9]*") || rtc == null) throw new Failure("invalid_signal");
            if (!"agora".equals(field(rtc, "provider", 20))) throw new Failure("vidu_agora_unavailable");
            appId = field(rtc, "app_id", 128);
            channelId = field(rtc, "channel_id", 128);
            token = field(rtc, "token", 4096);
            userId = field(rtc, "user_id", 256);
            renderUid = field(response, "render_uid", 256);
            if (userId.equals(renderUid)) throw new Failure("invalid_signal");
            maxDurationSeconds = Math.max(0, live.optInt("live_duration", 0));
        }
    }

    static final class Failure extends Exception {
        final String code;
        Failure(String code) { super(code); this.code = code; }
    }

    interface SocketEvents {
        void opened();
        void message(String text);
        void disconnected(String code);
    }

    interface Socket {
        void connect();
        void send(String text);
        boolean isOpen();
        void close();
    }

    interface Wire {
        Session create(String authorization, String image, String editingType) throws Failure;
        Socket socket(String authorization, String liveId, String connectionId, SocketEvents events);
        boolean ended(String authorization, String liveId);
    }

    private final Listener listener;
    private final Wire wire;
    private final ScheduledThreadPoolExecutor actor = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "tryon-vidu-control");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicInteger queuedSignals = new AtomicInteger();
    private volatile boolean closeRequested;
    private boolean startRequested;
    // All of the state below belongs to the control actor.
    private boolean closing, finished, initMayBill, ready;
    private Session session;
    private Socket socket;
    private String authorization;
    private final String connectionId = UUID.randomUUID().toString();
    private int sequence = 1, expectedInitAck, initAttempts, closePolls;

    ViduSessionClient(String environment, Listener listener) {
        this(new Network(environment), listener);
    }

    ViduSessionClient(Wire wire, Listener listener) {
        this.wire = wire;
        this.listener = listener;
        actor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    synchronized void start(String credential, String referenceDataUri, String editingType) {
        if (startRequested || closeRequested) return;
        startRequested = true;
        schedule(() -> create(credential, referenceDataUri, editingType), 0);
    }

    synchronized void close() {
        if (closeRequested) return;
        closeRequested = true;
        schedule(this::beginClose, 0);
    }

    private void schedule(Runnable task, long delayMs) {
        try { actor.schedule(task, delayMs, TimeUnit.MILLISECONDS); }
        catch (RejectedExecutionException closed) { /* Session cleanup already completed. */ }
    }

    private void create(String credential, String reference, String editingType) {
        if (closeRequested) { beginClose(); return; }
        try {
            authorization = authorization(credential);
            validateReference(reference);
            if (!TRY_ON.equals(editingType) && !REPLACE_SUBJECT.equals(editingType)) throw new Failure("invalid_request");
            session = wire.create(authorization, reference, editingType);
            if (closeRequested) { beginClose(); return; }
            socket = wire.socket(authorization, session.id, connectionId, new SocketEvents() {
                @Override public void opened() { schedule(ViduSessionClient.this::sendInit, 0); }
                @Override public void message(String text) { receive(text); }
                @Override public void disconnected(String code) {
                    schedule(() -> { if (!closing && !finished) fail(code); }, 0);
                }
            });
            socket.connect();
            schedule(() -> { if (!ready && !closing && !finished) fail("websocket_open_failed"); }, 18_000);
        } catch (Failure failure) { fail(failure.code); }
        catch (RuntimeException ignored) { fail("websocket_open_failed"); }
    }

    private void sendInit() {
        if (closeRequested) { beginClose(); return; }
        if (closing || finished || ready || expectedInitAck != 0) return;
        if (!socket.isOpen()) { fail("websocket_open_failed"); return; }
        if (initAttempts >= MAX_INIT_ATTEMPTS) { fail("model_reported_error"); return; }
        int initSequence = sequence;
        sequence += 2; // Vidu uses the immediately following sequence number for the acknowledgement.
        initAttempts++;
        expectedInitAck = initSequence + 1;
        initMayBill = true;
        try { socket.send(signal(1, initSequence, "conn_init", object("version", 1)).toString()); }
        catch (RuntimeException ignored) { fail("websocket_error"); }
    }

    private void receive(String text) {
        if (text == null || text.length() > MAX_JSON_BYTES) return;
        int queued = queuedSignals.incrementAndGet();
        if (queued <= 8) {
            schedule(() -> {
                try { if (!finished) receiveInitAck(new JSONObject(text)); }
                catch (org.json.JSONException ignored) { /* Ignore non-protocol text. */ }
                finally { queuedSignals.decrementAndGet(); }
            }, 0);
        } else {
            queuedSignals.decrementAndGet();
        }
    }

    private void receiveInitAck(JSONObject message) {
        if (expectedInitAck == 0 || message.optInt("type", 0) != 2
                || message.optInt("seq_id", 0) != expectedInitAck
                || !session.id.equals(message.opt("live_id"))
                || !connectionId.equals(message.opt("conn_id"))) return;
        JSONObject payload = message.optJSONObject("payload");
        JSONObject ack = payload == null ? null : payload.optJSONObject("conn_init_ack");
        if (ack == null || !(ack.opt("success") instanceof Boolean)) return;
        expectedInitAck = 0;
        if (ack.optBoolean("success", false)) {
            if (closeRequested) { beginClose(); return; }
            ready = true;
            listener.onReady(session);
            return;
        }
        initMayBill = false;
        if (closing || closeRequested) { complete(true); return; }
        String reason = ack.optString("error_code", "");
        if ("NOT_READY".equals(reason)) {
            schedule(this::sendInit, 650);
        } else {
            fail("LIVE_ENDED".equals(reason) ? "session_limit" : "model_reported_error");
        }
    }

    private JSONObject signal(int type, int sequence, String name, JSONObject body) {
        return object("type", type, "live_id", session.id, "conn_id", connectionId,
                "seq_id", sequence, "payload", object(name, body));
    }

    private void fail(String code) {
        if (finished || closing) return;
        try { if (!closeRequested) listener.onFailure(code); }
        finally { beginClose(); }
    }

    private void beginClose() {
        closeRequested = true;
        if (closing || finished) return;
        closing = true;
        if (!initMayBill) { complete(true); return; }
        if (socket.isOpen()) {
            try { socket.send(signal(5, sequence, "hangup", object("hangup_reason", "user_hangup")).toString()); }
            catch (RuntimeException ignored) { /* The status query is authoritative. */ }
        }
        schedule(this::confirmClose, 200);
    }

    private void confirmClose() {
        if (finished) return;
        boolean ended = wire.ended(authorization, session.id);
        if (ended || ++closePolls >= MAX_CLOSE_POLLS) complete(ended);
        else schedule(this::confirmClose, 350);
    }

    private void complete(boolean confirmed) {
        if (finished) return;
        finished = true;
        authorization = null;
        session = null;
        try { if (socket != null) socket.close(); }
        finally {
            socket = null;
            actor.shutdown();
            listener.onCleanup(confirmed);
        }
    }

    private static String authorization(String credential) throws Failure {
        String key = credential == null ? "" : credential.trim();
        String secret = key.startsWith("vda_") ? key.substring(4) : key;
        if (secret.length() < 8 || secret.length() > 4096 || !secret.matches("[A-Za-z0-9_.~:/+=-]+"))
            throw new Failure("cloud_auth_failed");
        return "vda_" + secret;
    }

    private static void validateReference(String reference) throws Failure {
        if (reference == null || !reference.startsWith(JPEG_PREFIX)
                || reference.length() > JPEG_PREFIX.length() + 4 * ((MAX_REFERENCE_BYTES + 2) / 3))
            throw new Failure("invalid_reference");
        byte[] bytes;
        try { bytes = Base64.getDecoder().decode(reference.substring(JPEG_PREFIX.length())); }
        catch (IllegalArgumentException invalid) { throw new Failure("invalid_reference"); }
        try {
            if (bytes.length < 4 || bytes.length > MAX_REFERENCE_BYTES || bytes[0] != (byte) 0xff || bytes[1] != (byte) 0xd8)
                throw new Failure("invalid_reference");
        } finally { Arrays.fill(bytes, (byte) 0); }
    }

    private static String field(JSONObject json, String name, int maxLength) throws Failure {
        Object raw = json == null ? null : json.opt(name);
        if (!(raw instanceof String value) || value.isBlank() || value.length() > maxLength
                || value.codePoints().anyMatch(Character::isISOControl)) throw new Failure("invalid_signal");
        return value;
    }

    private static JSONObject object(Object... fields) {
        JSONObject result = new JSONObject();
        try {
            for (int index = 0; index < fields.length; index += 2) result.put((String) fields[index], fields[index + 1]);
            return result;
        } catch (org.json.JSONException ignored) { throw new IllegalArgumentException("invalid_request"); }
    }

    private static final class Network implements Wire {
        private final String host;

        Network(String environment) {
            if (!"china".equals(environment) && !"global".equals(environment))
                throw new IllegalArgumentException("invalid_request");
            host = "china".equals(environment) ? "api.vidu.cn" : "api.vidu.com";
        }

        @Override public Session create(String authorization, String image, String editingType) throws Failure {
            JSONObject request = object("image_url", image, "editing_type", editingType,
                    "managed_rtc", object("provider", "agora", "enable_recording", false));
            return new Session(request("POST", "/live/s_editing/realtime", authorization, request, 8_000));
        }

        @Override public Socket socket(String authorization, String liveId, String connectionId, SocketEvents events) {
            URI address = URI.create("wss://" + host + "/live/ws/live/connect?live_id=" + liveId + "&conn_id=" + connectionId);
            WebSocketClient client = new WebSocketClient(address, new Draft_6455(Collections.emptyList(), MAX_JSON_BYTES),
                    Map.of("Authorization", authorization), 8_000) {
                @Override public void onOpen(ServerHandshake handshake) { events.opened(); }
                @Override public void onMessage(String text) { events.message(text); }
                @Override public void onClose(int code, String reason, boolean remote) { events.disconnected("websocket_closed"); }
                @Override public void onError(Exception error) { events.disconnected("websocket_error"); }
                @Override protected void onSetSSLParameters(SSLParameters parameters) {
                    super.onSetSSLParameters(parameters);
                    parameters.setEndpointIdentificationAlgorithm("HTTPS");
                }
            };
            client.setConnectionLostTimeout(15);
            return new Socket() {
                @Override public void connect() { client.connect(); }
                @Override public void send(String text) { client.send(text); }
                @Override public boolean isOpen() { return client.isOpen(); }
                @Override public void close() { client.closeConnection(1000, ""); }
            };
        }

        @Override public boolean ended(String authorization, String liveId) {
            try {
                JSONObject live = request("GET", "/live/v1/lives/" + liveId, authorization, null, 800).optJSONObject("live");
                return live != null && liveId.equals(live.opt("id")) && "ended".equals(live.opt("status"));
            } catch (Failure ignored) { return false; }
        }

        private JSONObject request(String method, String path, String authorization, JSONObject body, int timeoutMs)
                throws Failure {
            HttpsURLConnection connection = null;
            try {
                connection = (HttpsURLConnection) new URL("https://" + host + path).openConnection();
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(timeoutMs);
                connection.setReadTimeout(timeoutMs);
                connection.setRequestMethod(method);
                connection.setRequestProperty("Accept", "application/json");
                connection.setRequestProperty("Authorization", authorization);
                if (body != null) {
                    byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                    try {
                        connection.setRequestProperty("Content-Type", "application/json");
                        connection.setDoOutput(true);
                        connection.setFixedLengthStreamingMode(bytes.length);
                        try (java.io.OutputStream output = connection.getOutputStream()) { output.write(bytes); }
                    } finally { Arrays.fill(bytes, (byte) 0); }
                }
                int status = connection.getResponseCode();
                if (status == 401 || status == 403) throw new Failure("cloud_auth_failed");
                if (status == 429) throw new Failure("vidu_session_busy");
                if (status == 503) throw new Failure("vidu_agora_unavailable");
                if (status == 402 || (status == 400 && insufficientCredits(connection.getErrorStream())))
                    throw new Failure("vidu_credits_insufficient");
                if (status < 200 || status >= 300) throw new Failure("model_reported_error");
                try (InputStream input = connection.getInputStream()) { return read(input); }
            } catch (Failure failure) { throw failure; }
            catch (org.json.JSONException invalid) { throw new Failure("invalid_signal"); }
            catch (Exception ignored) { throw new Failure("websocket_open_failed"); }
            finally { if (connection != null) connection.disconnect(); }
        }

        private static boolean insufficientCredits(InputStream error) {
            if (error == null) return false;
            try (error) {
                JSONObject body = read(error);
                return "CreditInsufficient".equals(body.opt("code")) || "CreditInsufficient".equals(body.opt("reason"));
            } catch (Exception ignored) { return false; }
        }

        private static JSONObject read(InputStream input) throws Exception {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (count > MAX_JSON_BYTES - output.size()) throw new Failure("invalid_signal");
                output.write(buffer, 0, count);
            }
            return new JSONObject(new String(output.toByteArray(), StandardCharsets.UTF_8));
        }
    }
}

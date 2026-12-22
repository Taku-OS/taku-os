// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant;

import android.content.Context;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import libcore.net.http.HttpURLConnectionFactory;
import org.json.JSONArray;
import org.json.JSONObject;

/** Standalone JVM. Exercise destination validation and Android factory configuration without network I/O. */
public final class SongGatewayTest {
    private static final Context CONTEXT = new Context();
    private static final TakuAuthManager AUTH = TakuAuthManager.get(CONTEXT);
    private static final SongGateway CLIENT = gateway(() -> {});
    private static final String BASE = "https://offline.invalid/service/shazam_core/recognize";
    private static final short[] QUERY = new short[16_000 * 8];
    private static final String TRACK = "0123456789ABCDEFGHIJKL";
    private static final int LIMIT = 128 * 1024;
    private static final String NO_MATCH = "{\"matches\":[]}";
    private static byte[] response = NO_MATCH.getBytes(StandardCharsets.UTF_8);
    private static int status = 200;
    private static IOException problem;
    private static Runnable onConnect, onWrite, onDisconnect;
    private static int opened;
    private static Call last;
    private static final java.util.Set<String> REQUEST_IDS = new java.util.HashSet<>();

    private static SongGateway gateway(SongGateway.Guard guard) {
        return new SongGateway(CONTEXT, AUTH.owner, guard, host -> {
            assert host.equals("offline.invalid");
            return new InetAddress[]{
                    InetAddress.getByAddress(new byte[]{1, 1, 1, 1}),
                    InetAddress.getByAddress(new byte[]{8, 8, 8, 8})};
        });
    }

    private static final class Call extends HttpURLConnection {
        final ByteArrayOutputStream sent = new ByteArrayOutputStream() {
            @Override public void write(byte[] data, int offset, int length) {
                super.write(data, offset, length);
                if (onWrite != null) onWrite.run();
            }
        };
        final ByteArrayInputStream reply = new ByteArrayInputStream(response);
        boolean disconnected;

        Call(URL url) { super(url); }
        @Override public void connect() { throw new AssertionError("Unexpected connection"); }
        @Override public boolean usingProxy() { return false; }
        @Override public void disconnect() {
            disconnected = true;
            if (onDisconnect != null) onDisconnect.run();
        }
        @Override public OutputStream getOutputStream() {
            if (onConnect != null) onConnect.run();
            return sent;
        }
        @Override public int getResponseCode() throws IOException {
            assert !getInstanceFollowRedirects() && !getUseCaches();
            assert getConnectTimeout() > 0 && getReadTimeout() > 0;
            assert ("Bearer " + AUTH.token).equals(getRequestProperty("Authorization"));
            assert "application/json".equals(getRequestProperty("Accept"));
            String id = getRequestProperty("X-Request-Id");
            assert java.util.UUID.fromString(id).toString().equals(id) && REQUEST_IDS.add(id);
            assert "close".equals(getRequestProperty("Connection"));
            assert getDoOutput() && url.toString().equals(BASE) && "POST".equals(getRequestMethod());
            assert getRequestProperty("Content-Type").startsWith("multipart/form-data; boundary=Taku-");
            assert fixedContentLength == sent.size() && sent.size() > 0 && sent.size() < 1_000_000;
            if (problem != null) throw problem;
            return status;
        }
        @Override public InputStream getInputStream() {
            assert status == 200 : "Do not parse HTTP error bodies";
            return reply;
        }
        @Override public InputStream getErrorStream() { throw new AssertionError("Error body requested"); }
    }

    private interface Action { void run() throws SongFailure; }

    private static void reject(String stage, String code, Action action) {
        try {
            action.run();
            throw new AssertionError("Expected " + code);
        } catch (SongFailure error) {
            assert error.stage.equals(stage) && error.code.equals(code) : error;
            assert error.getMessage().equals(code) && error.getCause() == null;
        }
    }

    private static void accessPolicy() {
        String probe = "song/capabilities";
        assert "taku.control".equals(AgentOpenAccessPolicy.requiredScope(probe));
        assert AgentOpenAccessPolicy.denial(probe, false, "taku.control"::equals) == null;
        assert "PERMISSION_DENIED".equals(AgentOpenAccessPolicy.denial(probe, false, scope -> false));
        for (String route : new String[]{"song/start", "song/present", "song/result", "song/cancel", "song/future"}) {
            assert "taku.root".equals(AgentOpenAccessPolicy.requiredScope(route));
            assert "PERMISSION_DENIED".equals(AgentOpenAccessPolicy.denial(route, false, scope -> true));
            assert AgentOpenAccessPolicy.denial(route, true, scope -> false) == null;
        }
    }

    private static void beforeSend() {
        for (short[] pcm : new short[][]{null, new short[0], new short[79_999], new short[160_001]}) {
            reject("encode", "SONG_INVALID_SAMPLE", () -> CLIENT.identify(pcm));
        }
        assert AUTH.reads == 0;
        String owner = AUTH.owner;
        assert owner.equals(SongGateway.owner(CONTEXT));
        AUTH.owner = null;
        assert SongGateway.owner(CONTEXT) == null;
        reject("auth", "SONG_SIGN_IN_REQUIRED", CLIENT::preflight);
        AUTH.owner = "another-owner";
        reject("auth", "SONG_SIGN_IN_REQUIRED", () -> CLIENT.identify(QUERY));
        assert AUTH.reads == 0;
        AUTH.owner = owner;
        AUTH.changeOwnerOnRead = true;
        reject("auth", "SONG_SIGN_IN_REQUIRED", () -> CLIENT.identify(QUERY));
        AUTH.changeOwnerOnRead = false;
        AUTH.owner = owner;
        AUTH.tokenFailure = new IOException("private token details");
        reject("auth", "SONG_SIGN_IN_REQUIRED", CLIENT::preflight);
        AUTH.tokenFailure = new IOException("ERR_TRANSIENT_OFFLINE", new IOException("private DNS details"));
        reject("gateway", "SONG_NETWORK_ERROR", CLIENT::preflight);
        reject("gateway", "SONG_NETWORK_ERROR", () -> CLIENT.identify(QUERY));
        AUTH.changeOwnerOnRead = true;
        reject("auth", "SONG_SIGN_IN_REQUIRED", CLIENT::preflight);
        AUTH.changeOwnerOnRead = false;
        AUTH.owner = owner;
        AUTH.tokenFailure = null;
        for (String token : new String[]{null, "", " ", "x y", "x\ry", "x\ny", "x\ty", "x\u007f", "xé"}) {
            AUTH.token = token;
            reject("auth", "SONG_SIGN_IN_REQUIRED", () -> CLIENT.identify(QUERY));
        }
        AUTH.token = "fixture-session";
        Thread.currentThread().interrupt();
        try {
            reject("gateway", "SONG_CANCELLED", () -> CLIENT.identify(QUERY));
        } finally {
            Thread.interrupted();
        }
        assert opened == 0;
    }

    private static void respond(String json) { response = json.getBytes(StandardCharsets.UTF_8); }

    private static void rejectedDestinations() throws IOException {
        InetAddress publicAddress = InetAddress.getByAddress(new byte[]{1, 1, 1, 1});
        InetAddress privateAddress = InetAddress.getLoopbackAddress();
        int before = opened;
        for (InetAddress[] answer : new InetAddress[][]{
                {}, {privateAddress}, {publicAddress, privateAddress}}) {
            SongGateway denied = new SongGateway(CONTEXT, AUTH.owner, () -> {}, host -> answer);
            reject("gateway", "SONG_NETWORK_ERROR", () -> denied.identify(QUERY));
            assert opened == before : "Never connect if any destination is disallowed";
        }
    }

    private static void verifyMultipart(short[] pcm) {
        String boundary = last.getRequestProperty("Content-Type").split("boundary=")[1];
        byte[] prefix = ("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"clip.wav\"\r\n"
                + "Content-Type: audio/wav\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        byte[] suffix = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII);
        byte[] sent = last.sent.toByteArray();
        assert sent.length == prefix.length + 44 + pcm.length * 2 + suffix.length;
        assert Arrays.equals(prefix, Arrays.copyOfRange(sent, 0, prefix.length));
        assert Arrays.equals(suffix, Arrays.copyOfRange(sent, sent.length - suffix.length, sent.length));
        ByteBuffer wav = ByteBuffer.wrap(sent).order(ByteOrder.LITTLE_ENDIAN).position(prefix.length);
        assert wav.getInt() == 0x46464952 && wav.getInt() == 36 + pcm.length * 2;
        assert wav.getInt() == 0x45564157 && wav.getInt() == 0x20746d66 && wav.getInt() == 16;
        assert wav.getShort() == 1 && wav.getShort() == 1 && wav.getInt() == 16_000 && wav.getInt() == 32_000;
        assert wav.getShort() == 2 && wav.getShort() == 16 && wav.getInt() == 0x61746164;
        assert wav.getInt() == pcm.length * 2;
        for (short sample : pcm) assert wav.getShort() == sample;
    }

    private static void roundTrip() throws SongFailure {
        CLIENT.preflight();
        assert opened == 0 : "Never bill or upload on the local check";
        String previousOwner = AUTH.owner;
        AUTH.owner = "new-account-after-probe";
        reject("auth", "SONG_SIGN_IN_REQUIRED", () -> CLIENT.identify(QUERY));
        assert opened == 0;
        AUTH.owner = previousOwner;
        AUTH.token = "refreshed-fixture";
        respond("""
                {"matches":[{"id":"mock"}],"track":{"title":" 晨光 ","subtitle":" One & Two ",
                "hub":{"providers":[{"type":"SPOTIFY","actions":[{"uri":"spotify:track:0123456789ABCDEFGHIJKL"}]}]}},
                "private":"ignored"}
                """);
        for (int i = 0; i < QUERY.length; i++) QUERY[i] = (short) i;
        JSONObject match = CLIENT.identify(QUERY);
        assert opened == 1 && last.disconnected;
        verifyMultipart(QUERY);
        assert match.similar(new JSONObject("""
                {"ok":true,"state":"complete","matched":true,"title":"晨光","artists":["One & Two"],
                "spotifyTrackId":"0123456789ABCDEFGHIJKL"}
                """));
        respond(NO_MATCH);
        for (int size : new int[]{80_000, 160_000}) {
            short[] samples = new short[size];
            JSONObject result = CLIENT.identify(samples);
            assert last.disconnected;
            verifyMultipart(samples);
            assert result.similar(new JSONObject("{\"ok\":true,\"state\":\"complete\",\"matched\":false}"));
        }
        respond(NO_MATCH + " ".repeat(LIMIT - NO_MATCH.length()));
        assert !CLIENT.identify(QUERY).getBoolean("matched");
        respond(NO_MATCH + " ".repeat(LIMIT + 10 - NO_MATCH.length()));
        reject("gateway", "SONG_INVALID_RESPONSE", () -> CLIENT.identify(QUERY));
        assert last.reply.available() == 9 && last.disconnected;
    }

    private static void failures() {
        respond("sensitive failure details");
        for (int http : new int[]{204, 307, 400, 401, 402, 403, 404, 409, 413, 415, 422, 429, 502, 503, 504}) {
            status = http;
            String code = switch (http) {
                case 400, 413, 415, 422 -> "SONG_INVALID_SAMPLE";
                case 401 -> "SONG_SIGN_IN_REQUIRED";
                case 402 -> "SONG_INSUFFICIENT_CREDITS";
                case 403, 404, 503 -> "SONG_SERVICE_UNAVAILABLE";
                case 409 -> "SONG_REQUEST_CONFLICT";
                case 429 -> "SONG_RATE_LIMITED";
                case 504 -> "SONG_LOOKUP_TIMEOUT";
                default -> "SONG_LOOKUP_FAILED";
            };
            int before = opened;
            String stage = switch (http) {
                case 400, 413, 415, 422 -> "encode";
                case 401 -> "auth";
                default -> "gateway";
            };
            reject(stage, code, () -> CLIENT.identify(QUERY));
            assert opened == before + 1 && last.disconnected;
        }
        status = 200;
        problem = new SocketTimeoutException("private timeout details");
        reject("gateway", "SONG_LOOKUP_TIMEOUT", () -> CLIENT.identify(QUERY));
        assert last.disconnected;
        problem = new IOException("private network details");
        reject("gateway", "SONG_NETWORK_ERROR", () -> CLIENT.identify(QUERY));
        assert last.disconnected;
        problem = null;
        onConnect = Thread.currentThread()::interrupt;
        try {
            reject("gateway", "SONG_CANCELLED", () -> CLIENT.identify(QUERY));
            assert last.disconnected && last.sent.size() == 0;
        } finally {
            Thread.interrupted();
            onConnect = null;
        }
    }

    private static void uploadGuards() {
        String owner = AUTH.owner;
        int before = opened;
        onConnect = () -> AUTH.owner = "changed-during-handshake";
        reject("auth", "SONG_SIGN_IN_REQUIRED", () -> CLIENT.identify(QUERY));
        assert opened == before + 1 && last.disconnected && last.sent.size() == 0;
        AUTH.owner = owner;

        boolean[] expired = {false};
        SongGateway timed = gateway(() -> {
            if (expired[0]) throw new SongFailure("request", "SONG_CANCELLED");
        });
        onConnect = () -> expired[0] = true;
        reject("request", "SONG_CANCELLED", () -> timed.identify(QUERY));
        assert opened == before + 2 && last.disconnected && last.sent.size() == 0;
        onConnect = null;

        // Even the multipart header write may block. Check again before sending the actual WAV.
        onWrite = () -> AUTH.owner = null;
        reject("auth", "SONG_SIGN_IN_REQUIRED", () -> CLIENT.identify(QUERY));
        assert opened == before + 3 && last.disconnected && last.sent.toString(StandardCharsets.US_ASCII).endsWith("\r\n\r\n");
        AUTH.owner = owner;

        expired[0] = false;
        onWrite = () -> expired[0] = last.sent.size() > 1024;
        reject("request", "SONG_CANCELLED", () -> timed.identify(QUERY));
        assert opened == before + 4 && last.disconnected && last.sent.size() < QUERY.length * 2;
        onWrite = null;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(3, TimeUnit.SECONDS)) throw new AssertionError("Stalled cancellation");
        } catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
    }

    private static void cancelWhileUploading(boolean duringWrite) throws Exception {
        int before = opened;
        SongGateway gateway = gateway(() -> {});
        CountDownLatch blocked = new CountDownLatch(1), disconnecting = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1), closed = new CountDownLatch(1);
        Runnable block = () -> {
            blocked.countDown();
            await(disconnecting); // Simulate blocking I/O that returns normally after disconnect.
        };
        if (duringWrite) onWrite = () -> { if (last.sent.size() > 1024) block.run(); };
        else onConnect = block;
        onDisconnect = () -> {
            disconnecting.countDown();
            await(cancelled); // A synchronous disconnect on the cancelling thread would deadlock.
            closed.countDown();
        };
        FutureTask<Void> worker = new FutureTask<>(() -> {
            reject("gateway", "SONG_CANCELLED", () -> gateway.identify(QUERY));
            return null;
        });
        new Thread(worker).start();
        await(blocked);
        gateway.cancel();
        cancelled.countDown();
        await(closed);
        worker.get(3, TimeUnit.SECONDS);
        onConnect = onWrite = onDisconnect = null;
        reject("gateway", "SONG_CANCELLED", () -> gateway.identify(QUERY));
        assert opened == before + 1 && last.disconnected;
        if (duringWrite) assert last.sent.size() > 1024 && last.sent.size() < QUERY.length * 2;
        else assert last.sent.size() == 0;
    }

    private static void invalidReplies() {
        String broken = "{\"track\":{\"title\":\"@\",\"subtitle\":\"One\"}}";
        respond(broken);
        response[broken.indexOf('@')] = (byte) 0x80; // An orphaned UTF-8 continuation byte.
        reject("gateway", "SONG_INVALID_RESPONSE", () -> CLIENT.identify(QUERY));
        assert last.disconnected;
        for (String body : new String[]{NO_MATCH + "garbage", NO_MATCH + " {}", NO_MATCH + "\0trailing",
                "{", "{}", "{\"matches\":true}", "{\"matches\":[{}]}", "{\"matches\":[],\"track\":{}}",
                "{\"matches\":[],\"message\":\"error\"}", "{\"track\":{\"title\":\"Morning\"}}"}) {
            reject("gateway", "SONG_INVALID_RESPONSE", () -> SongGateway.parse(body));
        }
        for (String failure : new String[]{"\"status\":\"error\"", "\"ok\":false", "\"success\":false",
                "\"error\":\"message\"", "\"errors\":[\"failure\"]", "\"code\":429"}) {
            reject("gateway", "SONG_LOOKUP_FAILED", () -> SongGateway.parse("{\"matches\":[]," + failure + "}"));
        }
        JSONObject track = new JSONObject();
        JSONObject match = new JSONObject().put("track", track);
        for (Object bad : new Object[]{42, JSONObject.NULL, " ", "line\nbreak", "x".repeat(513)}) {
            track.put("title", bad).put("subtitle", "One");
            reject("gateway", "SONG_INVALID_RESPONSE", () -> SongGateway.parse(match.toString()));
            track.put("title", "Morning").put("subtitle", bad);
            reject("gateway", "SONG_INVALID_RESPONSE", () -> SongGateway.parse(match.toString()));
        }
    }

    private static void safeTrack() throws SongFailure {
        JSONObject track = new JSONObject().put("title", "Morning").put("artist", "One");
        JSONObject match = new JSONObject().put("track", track);
        String open = "https://open.spotify.com/track/" + TRACK;
        for (String good : new String[]{open, open + "?si=ignored", "spotify:track:" + TRACK}) {
            track.put("spotify_url", good);
            assert TRACK.equals(SongGateway.parse(match.toString()).opt("spotifyTrackId"));
        }
        for (String bad : new String[]{open + "a", open + "/x", "https://open.spotify.com.evil/track/" + TRACK,
                "https://evil/track/" + TRACK, "spotify:search:" + TRACK, "spotify:album:" + TRACK, "spotify:track:"}) {
            track.put("spotify_url", bad);
            assert !SongGateway.parse(match.toString()).has("spotifyTrackId");
        }
        track.put("spotifyTrackId", TRACK);
        assert TRACK.equals(SongGateway.parse(match.toString()).opt("spotifyTrackId"));
        track.put("spotify_uri", "spotify:track:BBBBBBBBBBBBBBBBBBBBBB");
        assert !SongGateway.parse(match.toString()).has("spotifyTrackId") : "ambiguous ID";
    }

    private static JSONObject searchAction(String uri) {
        return new JSONObject().put("name", "hub:spotify:searchdeeplink").put("type", "uri").put("uri", uri);
    }

    private static void safeSearch() throws SongFailure {
        String search = "spotify:search:Light%20%26%20Shade%20Alice%20Green";
        JSONArray actions = new JSONArray().put(searchAction(search));
        JSONObject provider = new JSONObject().put("type", "SPOTIFY").put("actions", actions);
        JSONObject track = new JSONObject().put("title", "Light & Shade").put("subtitle", "Alice Green & Alice")
                .put("hub", new JSONObject().put("providers", new JSONArray().put(provider)));
        JSONObject body = new JSONObject().put("matches", new JSONArray().put(new JSONObject())).put("track", track);
        JSONObject result = SongGateway.parse(body.toString());
        assert result.getJSONArray("artists").getString(0).equals("Alice Green & Alice");
        assert "Alice Green".equals(result.getString("spotifySearchArtist")) && !result.has("spotifyTrackId");
        assert !result.toString().contains("spotify:search");
        for (String fake : new String[]{search + "?x", search + "%0A", search + "%26malicious", search + "X",
                "spotify:search:Light%20%26%20Shade%20Alice", "spotify:search:Different%20Alice%20Green",
                "https://open.spotify.com/search/Light%20%26%20Shade%20Alice%20Green",
                "spotify:track:" + TRACK, "https://example.invalid/" + search}) {
            actions.put(0, searchAction(fake));
            result = SongGateway.parse(body.toString());
            assert !result.has("spotifySearchArtist") && !result.has("spotifyTrackId");
        }
        actions.put(0, searchAction(search).put("name", "different"));
        assert !SongGateway.parse(body.toString()).has("spotifySearchArtist");
        actions.put(0, searchAction(search).put("type", "url"));
        assert !SongGateway.parse(body.toString()).has("spotifySearchArtist");
        actions.put(0, searchAction(search));
        provider.put("type", "OTHER");
        assert !SongGateway.parse(body.toString()).has("spotifySearchArtist");
        provider.put("type", "SPOTIFY");
        actions.put(searchAction("spotify:search:other"));
        assert !SongGateway.parse(body.toString()).has("spotifySearchArtist") : "conflicting searches";
        actions.put(1, new JSONObject().put("uri", "spotify:track:" + TRACK));
        result = SongGateway.parse(body.toString());
        assert TRACK.equals(result.getString("spotifyTrackId")) && !result.has("spotifySearchArtist");
    }

    public static void main(String[] args) throws Exception {
        URL.setURLStreamHandlerFactory(protocol -> switch (protocol) {
            case "http", "https" -> new URLStreamHandler() {
                @Override protected URLConnection openConnection(URL url) {
                    throw new AssertionError("Expected the pinned Android connection factory");
                }
                @Override protected URLConnection openConnection(URL url, Proxy proxy) {
                    assert BASE.equals(url.toString()) && proxy == Proxy.NO_PROXY;
                    assert HttpURLConnectionFactory.routedAddresses.stream().map(InetAddress::getHostAddress)
                            .toList().equals(List.of("1.1.1.1", "8.8.8.8"));
                    opened++;
                    return last = new Call(url);
                }
            };
            default -> null;
        });
        accessPolicy();
        beforeSend();
        rejectedDestinations();
        roundTrip();
        failures();
        uploadGuards();
        cancelWhileUploading(false);
        cancelWhileUploading(true);
        invalidReplies();
        safeTrack();
        safeSearch();
        System.out.println("Song gateway offline transport, auth, validation and access policy passed.");
    }
}

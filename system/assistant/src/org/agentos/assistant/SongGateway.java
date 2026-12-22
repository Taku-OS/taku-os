// SPDX-License-Identifier: Apache-2.0
package org.agentos.assistant;

import android.content.Context;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

/** One user-authenticated request to the Taku Worker. No supplier keys or arbitrary URLs on the device. */
final class SongGateway {
    interface Guard { void check() throws SongFailure; }

    private static final int WRITE_CHUNK = 64 * 1024;
    private static final int MAX_REPLY = 128 * 1024;
    private static final String ENDPOINT = TakuAccountClient.DEFAULT_WORKER_URL + "/service/shazam_core/recognize";
    private static final Pattern SPOTIFY_TRACK = Pattern.compile(
            "(?:spotify:track:|https://open[.]spotify[.]com/track/)([A-Za-z0-9]{22})(?:[?][^\\s]*)?");
    private final TakuAuthManager auth;
    private final String owner;
    private final Guard guard;
    private final MediaDownload.Resolver resolver;
    private final AtomicReference<HttpURLConnection> active = new AtomicReference<>();
    private volatile boolean cancelled;

    SongGateway(Context context, String owner, Guard guard) {
        this(context, owner, guard, InetAddress::getAllByName);
    }

    SongGateway(Context context, String owner, Guard guard, MediaDownload.Resolver resolver) {
        auth = TakuAuthManager.get(context);
        this.owner = owner;
        this.guard = guard;
        this.resolver = resolver;
    }

    // Called under the job lock, possibly on the main thread. Never wait for socket I/O here.
    void cancel() {
        cancelled = true;
        HttpURLConnection current = active.getAndSet(null);
        if (current != null) new Thread(() -> disconnect(current), "song-disconnect").start();
    }

    private static void disconnect(HttpURLConnection conn) {
        try { conn.disconnect(); } catch (RuntimeException ignored) { }
    }

    static String owner(Context context) {
        try { return TakuAuthManager.get(context).getLocalAccountSubject(); }
        catch (Exception unavailable) { return null; }
    }

    private String token() throws SongFailure {
        if (hasOwner()) {
            try {
                String token = auth.getValidAccessToken(false);
                if (hasOwner() && token != null && token.matches("[!-~]+")) return token;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception unavailable) {
                checkCancelled();
                if (unavailable instanceof IOException && "ERR_TRANSIENT_OFFLINE".equals(unavailable.getMessage())
                        && hasOwner()) {
                    throw new SongFailure("gateway", "SONG_NETWORK_ERROR");
                }
            }
        }
        checkCancelled();
        throw new SongFailure("auth", "SONG_SIGN_IN_REQUIRED");
    }

    private boolean hasOwner() {
        try { return owner.equals(auth.getLocalAccountSubject()); }
        catch (Exception unavailable) { return false; }
    }

    // Worker has no free capability probe. Check the local session before collecting audio.
    void preflight() throws SongFailure {
        checkCancelled();
        token();
        checkRequest();
    }

    private void checkRequest() throws SongFailure {
        checkCancelled();
        guard.check();
        // Neither a previously issued token nor a completed connection proves current ownership.
        if (!hasOwner()) throw new SongFailure("auth", "SONG_SIGN_IN_REQUIRED");
        checkCancelled();
    }

    private static byte[] wave(short[] pcm) throws SongFailure {
        // 16 kHz mono PCM16, 5–10 seconds. At most 320,044 bytes, well within 1 MB.
        if (pcm == null || pcm.length < 5 * 16000 || pcm.length > 10 * 16000)
            throw new SongFailure("encode", "SONG_INVALID_SAMPLE");
        int bytes = pcm.length * 2;
        ByteBuffer b = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0x46464952).putInt(36 + bytes).putInt(0x45564157); // RIFF, WAVE
        b.putInt(0x20746d66).putInt(16).putShort((short) 1).putShort((short) 1);
        b.putInt(16000).putInt(32000).putShort((short) 2).putShort((short) 16);
        b.putInt(0x61746164).putInt(bytes).asShortBuffer().put(pcm);
        return b.array();
    }

    JSONObject identify(short[] pcm) throws SongFailure {
        checkCancelled();
        byte[] clip = wave(pcm);
        HttpURLConnection conn = null;
        try {
            String token = token();
            checkCancelled();
            String boundary = "Taku-" + UUID.randomUUID();
            byte[] prefix = ("--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"file\"; filename=\"clip.wav\"\r\n"
                    + "Content-Type: audio/wav\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
            byte[] suffix = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII);
            URL url = new URL(ENDPOINT);
            // The platform client connects directly to these addresses with the Worker hostname for TLS.
            conn = PinnedMediaConnection.open(url, MediaDownload.publicAddresses(url, resolver));
            if (!active.compareAndSet(null, conn)) throw new SongFailure("gateway", "SONG_REQUEST_CONFLICT");
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setConnectTimeout(5_000);
            conn.setReadTimeout(25_000);
            conn.setRequestProperty("Authorization", "Bearer " + token);
            conn.setRequestProperty("Accept", "application/json");
            // One ID per confirmed upload. The Worker can deduplicate wire-level replays.
            conn.setRequestProperty("X-Request-Id", UUID.randomUUID().toString());
            conn.setRequestProperty("Connection", "close");
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            // Streaming mode disallows replay after an authentication challenge or redirect.
            conn.setFixedLengthStreamingMode(prefix.length + clip.length + suffix.length);
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            checkRequest();
            try (OutputStream stream = conn.getOutputStream()) {
                // Connecting and individual writes can block or consume a thread interrupt.
                checkRequest();
                stream.write(prefix);
                for (int offset = 0; offset < clip.length; offset += WRITE_CHUNK) {
                    checkRequest();
                    stream.write(clip, offset, Math.min(WRITE_CHUNK, clip.length - offset));
                }
                checkRequest();
                stream.write(suffix);
            }
            checkCancelled();
            checkStatus(conn.getResponseCode());
            try (InputStream stream = conn.getInputStream()) {
                byte[] bytes = stream.readNBytes(MAX_REPLY + 1);
                if (bytes.length > MAX_REPLY) throw invalid();
                checkRequest();
                return parse(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
            }
        } catch (CharacterCodingException malformed) {
            throw invalid();
        } catch (SocketTimeoutException timeout) {
            checkCancelled();
            throw new SongFailure("gateway", "SONG_LOOKUP_TIMEOUT");
        } catch (IOException e) {
            checkCancelled();
            throw new SongFailure("gateway", "SONG_NETWORK_ERROR");
        } finally {
            Arrays.fill(clip, (byte) 0);
            if (conn != null && active.compareAndSet(conn, null)) disconnect(conn);
        }
    }

    private void checkCancelled() throws SongFailure {
        if (cancelled || Thread.currentThread().isInterrupted()) throw new SongFailure("gateway", "SONG_CANCELLED");
    }

    static void checkStatus(int status) throws SongFailure {
        switch (status) {
            case 200: return;
            case 400: case 413: case 415: case 422: throw new SongFailure("encode", "SONG_INVALID_SAMPLE");
            case 401: throw new SongFailure("auth", "SONG_SIGN_IN_REQUIRED");
            case 402: throw new SongFailure("gateway", "SONG_INSUFFICIENT_CREDITS");
            case 409: throw new SongFailure("gateway", "SONG_REQUEST_CONFLICT");
            case 429: throw new SongFailure("gateway", "SONG_RATE_LIMITED");
            case 403: case 404: case 503: throw new SongFailure("gateway", "SONG_SERVICE_UNAVAILABLE");
            case 504: throw new SongFailure("gateway", "SONG_LOOKUP_TIMEOUT");
            default: throw new SongFailure("gateway", "SONG_LOOKUP_FAILED");
        }
    }

    static JSONObject parse(String body) throws SongFailure {
        try {
            if (body.indexOf(0) >= 0) throw invalid();
            JSONTokener parser = new JSONTokener(body);
            JSONObject data = new JSONObject(parser);
            if (parser.nextClean() != 0) throw invalid();
            // Do not confuse a provider error in an HTTP 200 body with an empty catalog match.
            if ((!data.isNull("error") && !Boolean.FALSE.equals(data.opt("error")))
                    || (!data.isNull("errors") && (data.optJSONArray("errors") == null
                            || data.optJSONArray("errors").length() != 0))
                    || Boolean.FALSE.equals(data.opt("success")) || Boolean.FALSE.equals(data.opt("ok"))
                    || data.has("status") && !data.optString("status").matches("(?i)ok|success|200")
                    || data.has("code") && !data.optString("code").matches("0|200"))
                throw new SongFailure("gateway", "SONG_LOOKUP_FAILED");

            JSONObject result = new JSONObject().put("ok", true).put("state", "complete");
            JSONArray matches = data.optJSONArray("matches");
            if (data.has("matches") && matches == null) throw invalid();
            if (matches != null && matches.length() == 0) {
                if (!data.isNull("track") || !data.isNull("message")) throw invalid();
                return result.put("matched", false);
            }
            JSONObject track = data.getJSONObject("track");
            String title = name(track.get("title"));
            String artist = name(!track.isNull("subtitle") ? track.get("subtitle") : track.get("artist"));
            result.put("matched", true).put("title", title).put("artists", new JSONArray().put(artist));
            addSpotify(result, track, title, artist);
            return result;
        } catch (JSONException e) {
            throw invalid();
        }
    }

    // A Shazam key, an artist ID or a playlist/search URL is not a Spotify track.
    private static void addSpotify(JSONObject result, JSONObject track, String title, String artist)
            throws JSONException {
        Set<String> ids = new HashSet<>();
        Set<String> searches = new HashSet<>();
        for (String key : new String[] {"spotifyTrackId", "spotify_track_id"}) {
            if (track.opt(key) instanceof String id && id.matches("[A-Za-z0-9]{22}")) ids.add(id);
        }
        for (String key : new String[] {"spotifyUrl", "spotify_url", "spotifyUri", "spotify_uri"})
            addLink(ids, track.opt(key));
        JSONObject hub = track.optJSONObject("hub");
        JSONArray providers = hub == null ? null : hub.optJSONArray("providers");
        for (int i = 0; providers != null && i < providers.length(); i++) {
            JSONObject provider = providers.optJSONObject(i);
            if (provider == null || !"spotify".equalsIgnoreCase(provider.optString("type"))) continue;
            JSONArray actions = provider.optJSONArray("actions");
            for (int j = 0; actions != null && j < actions.length(); j++) {
                JSONObject action = actions.optJSONObject(j);
                if (action == null) continue;
                String uri = action.optString("uri");
                boolean search = "hub:spotify:searchdeeplink".equals(action.opt("name"));
                if (search || uri.startsWith("spotify:search:")) {
                    searches.add(search && "uri".equals(action.opt("type")) ? uri : "");
                } else {
                    addLink(ids, uri);
                }
            }
        }
        if (ids.size() == 1) result.put("spotifyTrackId", ids.iterator().next());
        if (!ids.isEmpty() || searches.size() != 1) return;

        // Some Spotify searches omit co-credits. Accept only a byte-for-byte match to a
        // locally built query for the full title and first credited artist. Never rewrite
        // the displayed credits or forward provider URLs, search strings or arbitrary IDs.
        int divider = artist.indexOf(" & ");
        if (divider <= 0 || artist.substring(divider + 3).isBlank()) return;
        String first = artist.substring(0, divider);
        if (!first.equals(first.trim()) || first.isBlank()) return;
        try {
            String query = URLEncoder.encode(title + " " + first, "UTF-8").replace("+", "%20");
            if (searches.contains("spotify:search:" + query)) result.put("spotifySearchArtist", first);
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static void addLink(Set<String> ids, Object value) {
        if (value instanceof String link) {
            Matcher match = SPOTIFY_TRACK.matcher(link);
            if (match.matches()) ids.add(match.group(1));
        }
    }

    private static String name(Object value) throws SongFailure {
        if (!(value instanceof String)) throw invalid();
        String text = (String) value;
        if (text.isBlank() || text.length() > 512 || text.chars().anyMatch(Character::isISOControl)) throw invalid();
        return text.trim();
    }

    private static SongFailure invalid() { return new SongFailure("gateway", "SONG_INVALID_RESPONSE"); }
}

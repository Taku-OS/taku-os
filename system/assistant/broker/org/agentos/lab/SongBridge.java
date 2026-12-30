// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

/** One confirmed identification. No retries of start, no shell, no paths or audio in the arguments. */
final class SongBridge {
    interface Host {
        String command(long timeoutMs, String... args) throws Exception;
        default long now() { return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()); }
        default void pause(long ms) throws InterruptedException { Thread.sleep(ms); }
    }

    static final SongBridge DEVICE = new SongBridge(SongBridge::command);
    private final Host host;
    SongBridge(Host host) { this.host = host; }

    JSONObject execute(JSONObject input, boolean approved, Supplier<String> permission, SongAccess grant)
            throws JSONException {
        JSONObject args;
        try { args = OffDevicePolicy.songArguments(input); }
        catch (IOException invalid) { return error("validate", invalid.getMessage()); }
        boolean read = OffDevicePolicy.songCapabilities(args);
        args.remove("action");
        String attachment = args.has("attachmentId") ? args.getString("attachmentId") : null;
        boolean picker = attachment == null && "audio_file".equals(args.optString("source"));
        args.remove("attachmentId");
        boolean presented = false;
        long end = host.now() + 90_000;
        long deadline = end - 2_000; // Keep a bounded cancellation window even after polling times out.
        JSONObject pending = null;
        try {
            for (;;) {
                String mode = permission.get();
                if (mode.isEmpty()) return error("broker", "SONG_TURN_STOPPED");
                if (!read && !OffDevicePolicy.songAllowed(mode, approved)) {
                    return error("broker", "readOnly".equals(mode) ? "SONG_READ_ONLY" : "SONG_APPROVAL_REQUIRED");
                }
                if (!owner(deadline)) return error("broker", "SONG_USER_UNSUPPORTED");
                if (attachment != null) {
                    if (grant == null || !grant.current(attachment)) return error("validate", "SONG_ATTACHMENT_UNAVAILABLE");
                    args.put("attachmentTicket", grant.ticket);
                }
                String method = read ? "capabilities" : pending == null ? "start" : !presented ? "present" : "result";
                JSONObject reply = call(deadline, method, pending == null ? args : pending);
                if (!reply.getBoolean("ok")) {
                    pending = null;
                    return reply;
                }
                if (read || "complete".equals(reply.opt("state"))) {
                    if (!read && !presented) return invalidResponse();
                    JSONObject result = read ? capabilities(reply) : complete(reply);
                    if (!owner(deadline)) return error("broker", "SONG_USER_UNSUPPORTED");
                    pending = null;
                    return result;
                }
                if (pending == null) {
                    if (!(reply.opt("requestId") instanceof String id) || !id.matches(OffDevicePolicy.SONG_UUID))
                        return invalidResponse();
                    pending = new JSONObject().put("requestId", id);
                    if (!"prepared".equals(reply.opt("state"))) return invalidResponse();
                    continue; // Never open a dialog until we hold its cancellation handle.
                }
                if (!"pending".equals(reply.opt("state"))) return invalidResponse();
                if (!presented && picker) {
                    // Start once, after the Activity is presented. Allow both assistant clocks
                    // (85 s selection + 60 s processing), result delivery and bounded cleanup.
                    deadline = host.now() + 85_000 + 60_000 + 10_000;
                    end = deadline + 2_000;
                }
                presented = true;
                host.pause(Math.min(500, remaining(deadline)));
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return error("broker", "SONG_CANCELLED");
        } catch (TimeoutException timeout) {
            return error("broker", "SONG_BRIDGE_TIMEOUT");
        } catch (JSONException malformed) {
            return invalidResponse();
        } catch (Exception unavailable) {
            return error("broker", "SONG_PROVIDER_UNAVAILABLE");
        } finally {
            if (pending != null) {
                boolean interrupted = Thread.interrupted();
                try { call(Math.min(end, host.now() + 2_000), "cancel", pending); }
                catch (InterruptedException stopped) { interrupted = true; }
                catch (Exception ignored) { /* The provider also expires abandoned requests. */ }
                finally { if (interrupted) Thread.currentThread().interrupt(); }
            }
        }
    }

    private long remaining(long deadline) throws TimeoutException, InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        long ms = deadline - host.now();
        if (ms <= 0) throw new TimeoutException();
        return Math.min(5_000, ms);
    }

    private boolean owner(long deadline) throws Exception {
        return "0".equals(host.command(remaining(deadline), "/system/bin/am", "get-current-user").trim());
    }

    private JSONObject call(long deadline, String method, JSONObject args) throws Exception {
        String text = host.command(remaining(deadline), "/system/bin/content", "call", "--user", "0",
                "--uri", "content://org.agentos.assistant.open-access", "--method", "song/" + method,
                "--arg", args.toString()).trim();
        String prefix = text.startsWith("Result: ") ? "Result: Bundle[{result=" : "Bundle[{result=";
        if (!text.startsWith(prefix) || !text.endsWith("}]")) throw new IOException();
        JSONTokener parser = new JSONTokener(text.substring(prefix.length(), text.length() - 2));
        if (!(parser.nextValue() instanceof JSONObject response) || parser.nextClean() != 0
                || !(response.opt("ok") instanceof Boolean ok)) throw new JSONException("invalid provider reply");
        if (ok) return response;
        String code = response.optString("code");
        String stage = response.optString("stage", "broker");
        if (!code.matches("[A-Z][A-Z0-9_]{1,80}") || !stage.matches("[a-z][a-z0-9_]{0,40}"))
            throw new JSONException("invalid provider error");
        return error(stage, code);
    }

    private static JSONObject capabilities(JSONObject response) throws JSONException {
        if (!Integer.valueOf(2).equals(response.opt("version"))) return invalidResponse();
        if (!"shazam_core".equals(response.opt("provider"))) return invalidResponse();
        JSONObject result = new JSONObject().put("ok", true).put("version", 2).put("provider", "shazam_core");
        for (String key : new String[] {"signedIn", "microphonePermission"}) {
            if (!(response.opt(key) instanceof Boolean value)) return invalidResponse();
            result.put(key, value);
        }
        return result;
    }

    private static JSONObject complete(JSONObject response) throws JSONException {
        if (!(response.opt("matched") instanceof Boolean matched)) return invalidResponse();
        JSONObject result = new JSONObject().put("ok", true).put("state", "complete").put("matched", matched);
        if (!matched) return result;
        JSONArray artists = response.optJSONArray("artists");
        if (!name(response.opt("title")) || artists == null || artists.length() < 1 || artists.length() > 16)
            return invalidResponse();
        for (int i = 0; i < artists.length(); i++) if (!name(artists.opt(i))) return invalidResponse();
        String title = response.getString("title");
        result.put("title", title).put("artists", artists);
        if (response.opt("savedToNotebook") instanceof Boolean saved) result.put("savedToNotebook",saved);
        // Never forward URLs supplied by the provider. Build a Spotify link from a validated
        // track ID, or label it as a search when no exact track is known.
        if (response.opt("spotifyTrackId") instanceof String id && id.matches("[A-Za-z0-9]{22}")) {
            return result.put("spotifyTrackId", id).put("spotifyTrackUrl", "https://open.spotify.com/track/" + id);
        }
        try {
            String artist = artists.getString(0);
            int divider = artist.indexOf(" & ");
            if (divider > 0 && artist.substring(0, divider).equals(response.opt("spotifySearchArtist"))) {
                artist = artist.substring(0, divider);
            }
            String query = URLEncoder.encode(title + " " + artist, "UTF-8").replace("+", "%20");
            return result.put("spotifySearchUrl", "https://open.spotify.com/search/" + query);
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static boolean name(Object value) {
        return value instanceof String text && !text.isBlank() && text.length() <= 512
                && text.chars().noneMatch(Character::isISOControl);
    }

    private static JSONObject invalidResponse() throws JSONException {
        return error("broker", "SONG_PROVIDER_INVALID_RESPONSE");
    }

    private static JSONObject error(String stage, String code) throws JSONException {
        return new JSONObject().put("ok", false).put("stage", stage).put("code", code);
    }

    private static String command(long ms, String... args) throws Exception {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms);
        Process process = new ProcessBuilder(args).redirectError(new File("/dev/null")).start();
        FutureTask<String> read = new FutureTask<>(() -> {
            try (InputStream stdout = process.getInputStream()) {
                byte[] data = stdout.readNBytes(65_537);
                if (data.length > 65_536) throw new IOException();
                return new String(data, StandardCharsets.UTF_8);
            }
        });
        try {
            Thread reader = new Thread(read, "song-provider-read");
            reader.setDaemon(true);
            reader.start();
            if (!process.waitFor(end - System.nanoTime(), TimeUnit.NANOSECONDS)) throw new TimeoutException();
            if (process.exitValue() != 0) throw new IOException();
            return read.get(end - System.nanoTime(), TimeUnit.NANOSECONDS);
        } finally {
            process.destroyForcibly();
            read.cancel(true);
        }
    }
}

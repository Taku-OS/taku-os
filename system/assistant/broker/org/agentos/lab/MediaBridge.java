package org.agentos.lab;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Local library and MediaSession operations; ordinary writes follow the conversation mode. */
final class MediaBridge {
    private static final Set<String> READS = Set.of("tracks", "albums", "artists", "now_playing");
    private static final Map<String, Set<String>> FIELDS = Map.of(
            "tracks", Set.of("query", "artist", "album", "albumId", "artistId", "musicOnly", "sort", "limit", "offset"),
            "albums", Set.of("query", "artist", "musicOnly", "limit", "offset"),
            "artists", Set.of("query", "musicOnly", "limit", "offset"),
            "now_playing", Set.of("packageName"), "play", Set.of("packageName"), "pause", Set.of("packageName"),
            "next", Set.of("packageName"), "previous", Set.of("packageName"), "stop", Set.of("packageName"),
            "play_track", Set.of("trackId", "packageName"));
    record Approval(JSONObject arguments, JSONArray details) {}

    static boolean observation(JSONObject args) { return args != null && READS.contains(args.optString("action")); }
    static boolean requiresApproval(JSONObject args) { return false; }
    static String approvalReason(JSONObject args) { return "Allow this media playback command?"; }

    private static JSONObject payload(JSONObject input) throws Exception {
        if (input == null || !(input.opt("action") instanceof String action) || !FIELDS.containsKey(action))
            throw new IOException("MEDIA_ACTION_UNSUPPORTED");
        if (input.toString().length() > 32_000) throw new IOException("REQUEST_TOO_LARGE");
        JSONObject result = new JSONObject();
        for (var keys = input.keys(); keys.hasNext();) {
            String key = keys.next(); if (key.equals("action")) continue;
            if (!FIELDS.get(action).contains(key)) throw new IOException("INVALID_ARGUMENT");
            Object value = input.get(key);
            switch (key) {
                case "trackId", "albumId", "artistId", "limit", "offset" -> {
                    String code = switch (key) {
                        case "trackId" -> "INVALID_TRACK_ID"; case "limit" -> "INVALID_LIMIT";
                        case "offset" -> "INVALID_OFFSET"; default -> "INVALID_ARGUMENT";
                    };
                    if (!(value instanceof Integer || value instanceof Long)) throw new IOException(code);
                    long number = ((Number) value).longValue();
                    long min = key.equals("trackId") || key.equals("limit") ? 1 : 0;
                    long max = key.equals("limit") ? 50 : key.equals("offset") ? Integer.MAX_VALUE : Long.MAX_VALUE;
                    if (number < min || number > max) throw new IOException(code);
                }
                case "musicOnly" -> { if (!(value instanceof Boolean)) throw new IOException("INVALID_ARGUMENT"); }
                case "sort" -> {
                    if (!(value instanceof String) || !Set.of("recent", "title", "artist").contains(value)) throw new IOException("INVALID_SORT");
                }
                default -> {
                    if (!(value instanceof String text) || text.length() > 256 || text.indexOf(0) >= 0)
                        throw new IOException("INVALID_ARGUMENT");
                }
            }
            result.put(key, value);
        }
        if (action.equals("play_track") && !result.has("trackId")) throw new IOException("INVALID_TRACK_ID");
        return result;
    }
    static JSONArray approvalDetails(JSONObject args) throws Exception { return prepareApproval(args).details(); }
    static Approval prepareApproval(JSONObject args) throws Exception {
        JSONObject proposed = payload(args);
        String action = args.getString("action");
        if (READS.contains(action)) throw new IOException("MEDIA_ACTION_UNSUPPORTED");
        JSONArray details = new JSONArray().put("Command: " + action);
        if (action.equals("play_track")) {
            JSONObject track = callProvider("resolve_track", proposed);
            if (track.getLong("id") != proposed.getLong("trackId")) throw new IOException("MEDIA_PROVIDER_ERROR");
            pinPlayer(proposed, track.getString("playerPackage"));
            details.put("Track: " + display(track.getString("title"))).put("Artist: " + display(track.getString("artist")))
                    .put("Album: " + display(track.getString("album"))).put("Duration: " + track.getLong("durationMs") + " ms")
                    .put("Target Player: " + display(track.getString("playerPackage")));
        } else {
            JSONObject current = callProvider("now_playing", proposed).optJSONObject("activeSession");
            if (current == null) throw new IOException("MEDIA_NO_ACTIVE_SESSION");
            pinPlayer(proposed, current.getString("packageName"));
            details.put("Target Player: " + display(current.getString("appName")) + " (" + display(current.getString("packageName")) + ")")
                    .put("Track: " + display(current.getString("title"))).put("Artist: " + display(current.getString("artist")))
                    .put("Album: " + display(current.getString("album"))).put("Duration: " + current.getLong("durationMs") + " ms")
                    .put("State: " + display(current.getString("stateName")) + "; position: " + current.getLong("positionMs") + " ms");
        }
        for (int i = 0; i < details.length(); i++) if (details.getString(i).length() > OffDevicePolicy.DETAIL_CHARS)
            throw new IOException("TOO_LARGE_TO_CONFIRM");
        return new Approval(proposed.put("action", action), details);
    }
    private static void pinPlayer(JSONObject proposed, String target) throws Exception {
        if (target.isBlank() || target.length() > 256 || target.indexOf(0) >= 0
                || !proposed.optString("packageName").isEmpty() && !target.equals(proposed.optString("packageName")))
            throw new IOException("MEDIA_PROVIDER_ERROR");
        // Accepting an approval must not retarget a different player if the active session/default changes.
        proposed.put("packageName", target);
    }
    private static String display(String text) { return text.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]", " "); }
    static JSONObject control(JSONObject input) throws Exception {
        JSONObject args = payload(input);
        return callProvider(input.getString("action"), args);
    }
    private static JSONObject callProvider(String method, JSONObject args) throws Exception {
        String output = MemoryBridge.command("/system/bin/content", "call", "--user", Integer.toString(PhoneAppCatalog.currentUser()),
                "--uri", "content://org.agentos.assistant.media", "--method", method, "--arg", args.toString());
        JSONObject envelope = MemoryBridge.contentResult(output);
        if (envelope == null) throw new IOException("MEDIA_PROVIDER_UNAVAILABLE");
        if (!envelope.optBoolean("ok")) throw new IOException(envelope.optString("code", "MEDIA_PROVIDER_ERROR"));
        return envelope.getJSONObject("result");
    }
    static JSONObject definition() throws Exception {
        JSONObject fields = new JSONObject().put("action", choice("tracks", "albums", "artists", "now_playing", "play", "pause", "next", "previous", "stop", "play_track"))
                .put("sort", choice("recent", "title", "artist").put("default", "recent"))
                .put("musicOnly", new JSONObject().put("type", "boolean").put("default", true))
                .put("limit", integer(1, 50).put("default", 20)).put("offset", integer(0, Integer.MAX_VALUE).put("default", 0))
                .put("trackId", integer(1, Long.MAX_VALUE)).put("albumId", integer(0, Long.MAX_VALUE)).put("artistId", integer(0, Long.MAX_VALUE));
        for (String field : new String[]{"query", "artist", "album", "packageName"}) fields.put(field, PhoneNativeTools.string(256));
        return new JSONObject().put("type", "function").put("name", "media")
                .put("description", "Search local audio and control Android MediaSessions through the native provider; never open or screenshot Music/Twelve to browse. Complements Spotify-specific media_playback, which remains unchanged. tracks searches title/artist/album/displayName, supports artist/album substrings, albumId/artistId, sort recent (dateModifiedMs then id descending), title or artist; musicOnly=true excludes ringtones/notifications, false includes all indexed audio. albums accepts query/artist/musicOnly; artists accepts query/musicOnly; both aggregate filtered tracks alphabetically. Library reads use limit=20 (1..50), offset=0 and return items/total/nextOffset. now_playing returns sessions, activeSession and musicActive; optional packageName selects an exact player, otherwise prefers playing then paused/buffering. play/pause/next/previous/stop use the same selection. play_track requires positive trackId, prefers Twelve or an installed audio handler, and optionally targets packageName. Only local content URIs are accepted. All four reads work read-only; playback writes are blocked read-only, ask in ask mode with exact track/player metadata, and run without approval in full mode. Never call confirm_action separately. Session state is last reported, commands may be ignored by the player, and launched=true is not proof of playback. No session returns null on reads or MEDIA_NO_ACTIVE_SESSION on controls; access denial is MEDIA_SESSION_ACCESS_DENIED, never an empty library/session list.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties", fields)
                        .put("required", new JSONArray().put("action")).put("additionalProperties", false));
    }
    private static JSONObject choice(String... values) throws Exception { return new JSONObject().put("type", "string").put("enum", new JSONArray(values)); }
    private static JSONObject integer(long min, long max) throws Exception { return new JSONObject().put("type", "integer").put("minimum", min).put("maximum", max); }
    private MediaBridge() {}
}

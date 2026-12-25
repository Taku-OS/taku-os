package org.agentos.assistant;

import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.SystemClock;
import android.provider.MediaStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Public SDK adapter for the current user's MediaStore and live MediaSessions. */
final class MediaPlaybackStore {
    private static final Map<String, Set<String>> FIELDS = Map.ofEntries(
            Map.entry("tracks", Set.of("query", "artist", "album", "albumId", "artistId", "musicOnly", "sort", "limit", "offset")),
            Map.entry("albums", Set.of("query", "artist", "musicOnly", "limit", "offset")),
            Map.entry("artists", Set.of("query", "musicOnly", "limit", "offset")),
            Map.entry("now_playing", Set.of("packageName")), Map.entry("play", Set.of("packageName")),
            Map.entry("pause", Set.of("packageName")), Map.entry("next", Set.of("packageName")),
            Map.entry("previous", Set.of("packageName")), Map.entry("stop", Set.of("packageName")),
            Map.entry("play_track", Set.of("trackId", "packageName")), Map.entry("resolve_track", Set.of("trackId", "packageName")));
    private static final String[] PROJECTION = {MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.ALBUM, MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.ARTIST_ID, MediaStore.Audio.Media.DURATION, MediaStore.Audio.Media.TRACK,
            MediaStore.Audio.Media.YEAR, MediaStore.Audio.Media.MIME_TYPE, MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.RELATIVE_PATH, MediaStore.Audio.Media.SIZE, MediaStore.Audio.Media.DATE_MODIFIED,
            MediaStore.Audio.Media.IS_MUSIC, MediaStore.Audio.Media.IS_TRASHED};

    static JSONObject call(Context context, String method, JSONObject input, int uid) throws Exception {
        if (method == null || !FIELDS.containsKey(method)) throw new IllegalArgumentException("MEDIA_ACTION_UNSUPPORTED");
        for (var keys = input.keys(); keys.hasNext();)
            if (!FIELDS.get(method).contains(keys.next())) throw new IllegalArgumentException("INVALID_ARGUMENT");
        if (Set.of("tracks", "albums", "artists").contains(method))
            return MediaPlaybackQuery.read(uid, cancel -> library(context, method, input, cancel));
        String packageName = string(input, "packageName", 256);
        if (method.equals("play_track") || method.equals("resolve_track")) {
            long id = NativeAppAccess.integer(input.opt("trackId"), "INVALID_TRACK_ID");
            if (id <= 0) throw new IllegalArgumentException("INVALID_TRACK_ID");
            MediaPlaybackQuery query = new MediaPlaybackQuery(context.getContentResolver(), null, false, "MEDIA_SOURCE_UNAVAILABLE");
            query.equal("_id", id);
            MediaPlaybackLogic.Track track;
            try (Cursor cursor = query.query(PROJECTION, null, 1, 0)) {
                if (!cursor.moveToNext() || number(cursor, "_id") != id) throw new IllegalArgumentException("MEDIA_TRACK_NOT_FOUND");
                track = track(cursor);
            }
            Intent player = player(context, track, packageName);
            String target = player.getComponent().getPackageName();
            if (method.equals("resolve_track")) return new JSONObject().put("id", track.id()).put("title", track.title())
                    .put("artist", track.artist()).put("album", track.album()).put("durationMs", track.durationMs()).put("playerPackage", target);
            // Check access before launching: a denied observation must not hide a successful side effect.
            controllers(context);
            try { context.startActivity(player); }
            catch (ActivityNotFoundException | SecurityException unavailable) { throw new IllegalStateException("MEDIA_PLAYER_UNAVAILABLE"); }
            MediaPlaybackLogic.Session session = awaitPlayer(context, target);
            return new JSONObject().put("track", json(track)).put("launched", true).put("playerPackage", target)
                    .put("session", json(session));
        }
        List<MediaController> controllers = controllers(context);
        List<MediaPlaybackLogic.Session> sessions = new ArrayList<>();
        for (MediaController controller : controllers) sessions.add(session(context, controller));
        MediaPlaybackLogic.Session selected = MediaPlaybackLogic.pickSession(sessions, packageName);
        if (method.equals("now_playing")) {
            JSONArray all = new JSONArray(); for (MediaPlaybackLogic.Session session : sessions) all.put(json(session));
            return new JSONObject().put("sessions", all).put("activeSession", json(selected)).put("musicActive", musicActive(context));
        }
        if (selected == null) throw new IllegalStateException("MEDIA_NO_ACTIVE_SESSION");
        MediaController controller = controllers.get(sessions.indexOf(selected));
        MediaController.TransportControls controls = controller.getTransportControls();
        switch (method) {
            case "play" -> controls.play(); case "pause" -> controls.pause(); case "next" -> controls.skipToNext();
            case "previous" -> controls.skipToPrevious(); case "stop" -> controls.stop();
            default -> throw new IllegalArgumentException("MEDIA_ACTION_UNSUPPORTED");
        }
        MediaPlaybackLogic.Session current = awaitTransport(context, controller, method, selected);
        return new JSONObject().put("command", method).put("packageName", selected.packageName()).put("appName", selected.appName())
                .put("session", json(current)).put("musicActive", musicActive(context));
    }

    private static JSONObject library(Context context, String method, JSONObject input, CancellationSignal cancel) throws Exception {
        int limit = NativeAppAccess.parseLimit(input, 20, 50), offset = NativeAppAccess.parseOffset(input);
        MediaPlaybackQuery query = new MediaPlaybackQuery(context.getContentResolver(), cancel, false, "MEDIA_SOURCE_UNAVAILABLE");
        if (!input.has("musicOnly") || NativeAppAccess.flag(input, "musicOnly")) query.equal("is_music", 1L);
        query.equal("album_id", optionalId(input, "albumId"));
        query.equal("artist_id", optionalId(input, "artistId"));
        query.contains(string(input, "query", 256), "title", "artist", "album", "_display_name");
        query.contains(string(input, "artist", 256), "artist");
        query.contains(string(input, "album", 256), "album");

        JSONArray items = new JSONArray();
        int total;
        if (method.equals("tracks")) {
            String order = switch (input.has("sort") ? string(input, "sort", 16) : "recent") {
                case "recent" -> "date_modified DESC, _id DESC";
                case "title" -> "title COLLATE NOCASE ASC, _id ASC";
                case "artist" -> "artist COLLATE NOCASE ASC, title COLLATE NOCASE ASC, _id ASC";
                default -> throw new IllegalArgumentException("INVALID_SORT");
            };
            total = query.count();
            if (offset < total) try (Cursor cursor = query.query(PROJECTION, order, limit, offset)) {
                while (items.length() < limit && cursor.moveToNext()) items.put(json(track(cursor)));
            }
        } else {
            total = groups(query, cancel, method.equals("artists"), offset, limit, items);
        }
        long next = (long) offset + items.length();
        return new JSONObject().put("items", items).put("total", total)
                .put("nextOffset", items.length() > 0 && next < total ? next : JSONObject.NULL);
    }

    // Group in MediaStore order, keeping only the current group and the requested output page.
    // Artist rows are also ordered by album ID so distinct album counts need no unbounded set.
    private static int groups(MediaPlaybackQuery query, CancellationSignal cancel, boolean artists,
                              int offset, int limit, JSONArray items) throws Exception {
        final int maxRows = 100_000;
        String order = artists ? "artist COLLATE NOCASE ASC, artist_id ASC, album_id ASC, _id ASC"
                : "album COLLATE NOCASE ASC, album_id ASC, _id ASC";
        String[] columns = artists ? new String[]{"artist_id", "artist", "album_id"}
                : new String[]{"album_id", "album", "artist", "duration"};
        int groups = 0, visited = 0, tracks = 0, albums = 0;
        long group = 0, lastAlbum = 0, duration = 0;
        JSONObject item = null;
        try (Cursor cursor = query.query(columns, order, maxRows + 1, 0)) {
            while (cursor.moveToNext()) {
                if (++visited > maxRows) throw new IllegalArgumentException("RESULT_TOO_LARGE_NARROW_QUERY");
                cancel.throwIfCanceled();
                long id = cursor.getLong(0);
                if (groups == 0 || group != id) {
                    group = id;
                    tracks = albums = 0;
                    duration = 0;
                    item = null;
                    if (groups >= offset && items.length() < limit) {
                        item = new JSONObject().put(artists ? "artistId" : "albumId", id)
                                .put("artist", text(cursor, "artist"));
                        if (!artists) item.put("album", text(cursor, "album"));
                        items.put(item);
                    }
                    groups++;
                }
                if (item == null) continue;
                if (artists) {
                    long album = cursor.getLong(2);
                    if (tracks == 0 || album != lastAlbum) albums++;
                    lastAlbum = album;
                    item.put("albumCount", albums);
                } else {
                    duration += cursor.getLong(3);
                    item.put("totalDurationMs", duration);
                }
                item.put("trackCount", ++tracks);
            }
        }
        return groups;
    }

    private static MediaPlaybackLogic.Track track(Cursor cursor) {
        if (number(cursor, MediaStore.Audio.Media.IS_TRASHED) != 0)
            throw new IllegalArgumentException("MEDIA_TRACK_NOT_FOUND");
        return new MediaPlaybackLogic.Track(number(cursor, PROJECTION[0]), text(cursor, PROJECTION[1]),
                text(cursor, PROJECTION[2]), text(cursor, PROJECTION[3]), number(cursor, PROJECTION[4]),
                number(cursor, PROJECTION[5]), number(cursor, PROJECTION[6]), (int) number(cursor, PROJECTION[7]),
                (int) number(cursor, PROJECTION[8]), text(cursor, PROJECTION[9]), text(cursor, PROJECTION[10]),
                text(cursor, PROJECTION[11]), number(cursor, PROJECTION[12]), number(cursor, PROJECTION[13]) * 1000,
                number(cursor, PROJECTION[14]) != 0);
    }
    private static String text(Cursor cursor, String column) {
        int index = cursor.getColumnIndex(column); return index < 0 || cursor.isNull(index) ? "" : cursor.getString(index);
    }
    private static long number(Cursor cursor, String column) {
        int index = cursor.getColumnIndex(column); return index < 0 || cursor.isNull(index) ? 0 : cursor.getLong(index);
    }
    private static String string(JSONObject input, String key, int max) {
        if (!input.has(key)) return "";
        if (!(input.opt(key) instanceof String value) || value.length() > max || value.indexOf(0) >= 0)
            throw new IllegalArgumentException("INVALID_ARGUMENT");
        return value;
    }
    private static Long optionalId(JSONObject input, String key) {
        if (!input.has(key)) return null;
        long value = NativeAppAccess.integer(input.opt(key), "INVALID_ARGUMENT");
        if (value < 0) throw new IllegalArgumentException("INVALID_ARGUMENT");
        return value;
    }
    private static Uri uri(long id) { return ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id); }

    private static List<MediaController> controllers(Context context) {
        MediaSessionManager manager = context.getSystemService(MediaSessionManager.class);
        if (manager == null) throw new IllegalStateException("MEDIA_SOURCE_UNAVAILABLE");
        try { return manager.getActiveSessions(null); }
        catch (SecurityException denied) {
            try { return manager.getActiveSessions(new ComponentName(context, NotificationAccessService.class)); }
            catch (SecurityException stillDenied) { throw new IllegalStateException("MEDIA_SESSION_ACCESS_DENIED"); }
        }
    }
    private static MediaPlaybackLogic.Session session(Context context, MediaController controller) {
        PlaybackState state = controller.getPlaybackState(); MediaMetadata metadata = controller.getMetadata();
        int code = state == null ? PlaybackState.STATE_NONE : state.getState();
        String name = controller.getPackageName(), label = name;
        try { label = context.getPackageManager().getApplicationLabel(context.getPackageManager().getApplicationInfo(name, 0)).toString(); }
        catch (PackageManager.NameNotFoundException ignored) {}
        return new MediaPlaybackLogic.Session(name, label, code, MediaPlaybackLogic.stateName(code),
                state == null ? 0 : state.getPosition(), state == null ? 0 : state.getPlaybackSpeed(),
                state == null ? 0 : state.getLastPositionUpdateTime(), metadata(metadata, MediaMetadata.METADATA_KEY_TITLE),
                metadata(metadata, MediaMetadata.METADATA_KEY_ARTIST), metadata(metadata, MediaMetadata.METADATA_KEY_ALBUM),
                metadata == null ? 0 : metadata.getLong(MediaMetadata.METADATA_KEY_DURATION), actions(state == null ? 0 : state.getActions()));
    }
    private static String metadata(MediaMetadata metadata, String key) {
        CharSequence value = metadata == null ? null : metadata.getText(key); return value == null ? "" : value.toString();
    }
    private static List<String> actions(long mask) {
        long[] flags = {PlaybackState.ACTION_PLAY, PlaybackState.ACTION_PAUSE, PlaybackState.ACTION_SKIP_TO_NEXT,
                PlaybackState.ACTION_SKIP_TO_PREVIOUS, PlaybackState.ACTION_STOP, PlaybackState.ACTION_SEEK_TO,
                PlaybackState.ACTION_FAST_FORWARD, PlaybackState.ACTION_REWIND, PlaybackState.ACTION_PLAY_PAUSE,
                PlaybackState.ACTION_SKIP_TO_QUEUE_ITEM, PlaybackState.ACTION_PLAY_FROM_MEDIA_ID, PlaybackState.ACTION_PLAY_FROM_SEARCH,
                PlaybackState.ACTION_PLAY_FROM_URI, PlaybackState.ACTION_SET_RATING, PlaybackState.ACTION_PREPARE,
                PlaybackState.ACTION_PREPARE_FROM_MEDIA_ID, PlaybackState.ACTION_PREPARE_FROM_SEARCH,
                PlaybackState.ACTION_PREPARE_FROM_URI, PlaybackState.ACTION_SET_PLAYBACK_SPEED};
        String[] names = {"play", "pause", "next", "previous", "stop", "seek_to", "fast_forward", "rewind", "play_pause",
                "skip_to_queue_item", "play_from_media_id", "play_from_search", "play_from_uri", "set_rating", "prepare",
                "prepare_from_media_id", "prepare_from_search", "prepare_from_uri", "set_playback_speed"};
        List<String> actions = new ArrayList<>();
        for (int i = 0; i < flags.length; i++) if ((mask & flags[i]) != 0) actions.add(names[i]);
        return actions;
    }
    private static boolean musicActive(Context context) {
        AudioManager manager = context.getSystemService(AudioManager.class);
        if (manager == null) throw new IllegalStateException("MEDIA_SOURCE_UNAVAILABLE");
        return manager.isMusicActive();
    }
    private static MediaPlaybackLogic.Session awaitTransport(Context context, MediaController controller,
                                                             String command, MediaPlaybackLogic.Session before) {
        int expected = switch (command) {
            case "play" -> PlaybackState.STATE_PLAYING; case "pause" -> PlaybackState.STATE_PAUSED;
            case "stop" -> PlaybackState.STATE_STOPPED; default -> -1;
        };
        long deadline = SystemClock.elapsedRealtime() + (expected == -1 ? 250 : 800);
        while (true) {
            MediaPlaybackLogic.Session current = session(context, controller);
            if (current.state() == expected || expected == -1 && (!before.title().equals(current.title())
                    || !before.album().equals(current.album()) || current.positionMs() < before.positionMs())) return current;
            if (!pause(deadline)) return current;
        }
    }
    private static MediaPlaybackLogic.Session awaitPlayer(Context context, String packageName) {
        long deadline = SystemClock.elapsedRealtime() + 2000;
        while (true) {
            List<MediaPlaybackLogic.Session> sessions = new ArrayList<>();
            for (MediaController controller : controllers(context)) sessions.add(session(context, controller));
            MediaPlaybackLogic.Session selected = MediaPlaybackLogic.pickSession(sessions, packageName);
            if (selected != null || !pause(deadline)) return selected;
        }
    }
    private static boolean pause(long deadline) {
        long remaining = deadline - SystemClock.elapsedRealtime();
        if (remaining <= 0 || Thread.currentThread().isInterrupted()) return false;
        SystemClock.sleep(Math.min(50, remaining)); return true;
    }
    private static Intent player(Context context, MediaPlaybackLogic.Track track, String packageName) {
        Intent intent = new Intent(Intent.ACTION_VIEW).setDataAndType(uri(track.id()),
                track.mimeType().isEmpty() ? "audio/*" : track.mimeType())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        PackageManager manager = context.getPackageManager();
        ResolveInfo target;
        if (!packageName.isEmpty()) target = resolve(manager, new Intent(intent).setPackage(packageName));
        else {
            target = resolve(manager, new Intent(intent).setPackage("org.lineageos.twelve"));
            if (target == null) target = resolve(manager, intent);
        }
        if (target == null) throw new IllegalStateException("MEDIA_PLAYER_UNAVAILABLE");
        return intent.setComponent(new ComponentName(target.activityInfo.packageName, target.activityInfo.name));
    }
    private static ResolveInfo resolve(PackageManager manager, Intent intent) {
        List<ResolveInfo> handlers = manager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY).stream()
                .filter(r -> r.activityInfo != null && r.activityInfo.exported && r.activityInfo.enabled
                        && r.activityInfo.applicationInfo.enabled).toList();
        if (handlers.isEmpty()) return null;
        ResolveInfo preferred = manager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY);
        if (preferred != null && preferred.activityInfo != null) for (ResolveInfo handler : handlers)
            if (handler.activityInfo.packageName.equals(preferred.activityInfo.packageName)
                    && handler.activityInfo.name.equals(preferred.activityInfo.name)) return handler;
        // A resolver dialog has no player session; choose a concrete audio handler when no default exists.
        return handlers.get(0);
    }

    private static JSONObject json(MediaPlaybackLogic.Track track) throws Exception {
        return new JSONObject().put("id", track.id()).put("title", track.title()).put("artist", track.artist())
                .put("album", track.album()).put("albumId", track.albumId()).put("artistId", track.artistId())
                .put("durationMs", track.durationMs()).put("trackNumber", track.trackNumber()).put("year", track.year())
                .put("mimeType", track.mimeType()).put("displayName", track.displayName()).put("relativePath", track.relativePath())
                .put("sizeBytes", track.sizeBytes()).put("dateModifiedMs", track.dateModifiedMs()).put("isMusic", track.isMusic())
                .put("contentUri", uri(track.id()).toString());
    }
    private static Object json(MediaPlaybackLogic.Session session) throws Exception {
        if (session == null) return JSONObject.NULL;
        return new JSONObject().put("packageName", session.packageName()).put("appName", session.appName())
                .put("state", session.state()).put("stateName", session.stateName()).put("positionMs", session.positionMs())
                .put("speed", session.speed()).put("updatedElapsedMs", session.updatedElapsedMs()).put("title", session.title())
                .put("artist", session.artist()).put("album", session.album()).put("durationMs", session.durationMs())
                .put("supportedActions", new JSONArray(session.supportedActions()));
    }
    private MediaPlaybackStore() {}
}

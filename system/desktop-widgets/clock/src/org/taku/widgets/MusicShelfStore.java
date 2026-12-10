package org.taku.widgets;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaDescription;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.SystemClock;
import android.util.LruCache;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Local collections and cover cache shared by the widget, system shares and agent operations. */
public final class MusicShelfStore {
    private static final Object LOCK = new Object();
    private static final String PREFS = "music-shelf-v1";
    private static final String KEY = "state";
    private static JSONObject state;
    private static final Set<String> resolving = new HashSet<>();
    private static final ExecutorService NETWORK = Executors.newSingleThreadExecutor();
    private static final LruCache<String, Bitmap> ART = new LruCache<String, Bitmap>(8 * 1024 * 1024) {
        @Override protected int sizeOf(String key, Bitmap value) { return value.getAllocationByteCount(); }
    };

    private interface Work<T> { T run() throws Exception; }
    private static <T> T checked(Work<T> work) {
        try { return work.run(); }
        catch (RuntimeException e) { throw e; }
        catch (Exception e) { throw new IllegalStateException(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), e); }
    }
    private static JSONObject copy(JSONObject value) throws Exception { return new JSONObject(value.toString()); }
    private static SharedPreferences preferences(Context c) { return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE); }
    private static JSONObject data(Context c) throws Exception {
        if (state != null) return state;
        String raw = preferences(c).getString(KEY, null);
        if (raw != null) try {
            JSONObject loaded = new JSONObject(raw);
            if (loaded.optJSONArray("slots") != null && loaded.getJSONArray("slots").length() == ShelfSlots.COUNT && loaded.optJSONObject("known") != null) {
                for (Iterator<String> keys = loaded.getJSONObject("known").keys(); keys.hasNext();) {
                    JSONObject item = loaded.getJSONObject("known").getJSONObject(keys.next());
                    if (!item.has("sourcePackage")) item.put("sourcePackage", item.optString("package"));
                    if (!item.has("sourceUri")) item.put("sourceUri", item.optString("uri"));
                }
                loaded.remove("queue"); // Only a live session may advertise a queue.
                state = loaded;
            }
        } catch (Exception e) { android.util.Log.w("TakuMusicShelf", "Shelf state unavailable", e); }
        if (state == null) {
            JSONArray slots = new JSONArray();
            for (int i = 0; i < ShelfSlots.COUNT; i++) slots.put(JSONObject.NULL);
            state = new JSONObject().put("version", 1).put("revision", 0).put("slots", slots).put("known", new JSONObject());
        }
        return state;
    }
    private static void persist(Context c) throws Exception {
        state.put("revision", state.optLong("revision") + 1);
        if (!preferences(c).edit().putString(KEY, state.toString()).commit()) {
            state = null;
            throw new IllegalStateException("STATE_WRITE_FAILED");
        }
    }
    private static String hash(String value) throws Exception {
        byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        StringBuilder out = new StringBuilder();
        for (byte b : bytes) out.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
        return out.toString();
    }
    private static String text(CharSequence value) { return value == null ? "" : value.toString().trim(); }
    private static String text(MediaMetadata m, String key) {
        if (m == null) return "";
        try { return text(m.getText(key)); } catch (Exception ignored) { return ""; }
    }
    private static MusicSource.Track descriptionTrack(MusicSource source, MediaDescription d) {
        if (d == null) return null;
        MusicSource.Track track = source.sessionTrack(d.getMediaId());
        if (track == null && d.getMediaUri() != null) track = source.sessionTrack(d.getMediaUri().toString());
        return track;
    }

    private static String title(MediaMetadata meta) {
        String title = text(meta, MediaMetadata.METADATA_KEY_TITLE);
        return title.isEmpty() ? text(meta.getDescription().getTitle()) : title;
    }

    private static MusicSource.Track currentTrack(MusicSource source, MediaMetadata meta, List<MediaSession.QueueItem> queue) {
        MusicSource.Track track = descriptionTrack(source, meta.getDescription());
        if (track == null) track = source.sessionTrack(text(meta, MediaMetadata.METADATA_KEY_MEDIA_URI));
        if (track == null) {
            // Some Spotify sessions carry the canonical URI in a provider-specific metadata field.
            for (String key : meta.keySet()) {
                String name = key.toLowerCase(java.util.Locale.ROOT);
                if (!name.contains("uri") && !name.contains("media_id")) continue;
                track = source.sessionTrack(text(meta, key));
                if (track != null) break;
            }
        }
        if (track != null) return track;
        String title = title(meta), artist = text(meta, MediaMetadata.METADATA_KEY_ARTIST);
        for (MediaSession.QueueItem item : queue) {
            MediaDescription d = item.getDescription();
            if (title.isEmpty() || !title.equalsIgnoreCase(text(d.getTitle()))) continue;
            if (!artist.isEmpty() && !artist.equalsIgnoreCase(text(d.getSubtitle()))) continue;
            MusicSource.Track candidate = descriptionTrack(source, d);
            if (candidate == null) continue;
            if (track != null && !track.id.equals(candidate.id)) return null;
            track = candidate;
        }
        return track;
    }
    private static Bitmap metadataArt(MediaMetadata meta) {
        if (meta == null) return null;
        for (String key : new String[]{MediaMetadata.METADATA_KEY_ALBUM_ART, MediaMetadata.METADATA_KEY_ART, MediaMetadata.METADATA_KEY_DISPLAY_ICON}) {
            try { Bitmap bitmap = meta.getBitmap(key); if (bitmap != null && !bitmap.isRecycled()) return bitmap; } catch (Exception ignored) { }
        }
        return null;
    }
    private static JSONObject record(MusicSource source, MusicSource.Track track, String mediaId, String title,
            String artist, String album, String origin) throws Exception {
        String uri = track == null ? "" : track.uri();
        String identity = mediaId.isEmpty() ? title + "\n" + artist + "\n" + album : mediaId;
        String id = uri.isEmpty() ? "media:" + hash(source.packageName + "\n" + identity) : uri;
        return new JSONObject().put("id", id).put("title", title).put("artist", artist).put("album", album)
                .put("sourcePackage", source.packageName).put("sourceUri", uri)
                .put("package", source.packageName).put("uri", uri).put("mediaId", mediaId)
                .put("artPath", "").put("source", origin).put("updatedAt", System.currentTimeMillis());
    }
    private static File artDirectory(Context c) {
        File directory = new File(c.getApplicationContext().getFilesDir(), "music-shelf-art");
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) throw new IllegalStateException("ART_DIRECTORY_UNAVAILABLE");
        return directory;
    }
    private static String saveArt(Context c, String id, Bitmap bitmap) throws Exception {
        if (bitmap == null || bitmap.isRecycled()) return "";
        Bitmap scaled = bitmap;
        int longest = Math.max(bitmap.getWidth(), bitmap.getHeight());
        if (longest > 768) scaled = Bitmap.createScaledBitmap(bitmap, Math.max(1, bitmap.getWidth() * 768 / longest), Math.max(1, bitmap.getHeight() * 768 / longest), true);
        File file = new File(artDirectory(c), hash(id) + ".jpg"), temp = new File(file.getPath() + ".tmp");
        try (FileOutputStream output = new FileOutputStream(temp)) {
            if (!scaled.compress(Bitmap.CompressFormat.JPEG, 92, output)) throw new IllegalStateException("ART_WRITE_FAILED");
            output.flush();
        } finally { if (scaled != bitmap) scaled.recycle(); }
        if (!temp.renameTo(file)) { temp.delete(); throw new IllegalStateException("ART_WRITE_FAILED"); }
        ART.remove(file.getPath());
        return file.getPath();
    }
    public static Bitmap art(Context c, JSONObject record) {
        if (record == null) return null;
        return checked(() -> {
            String path = record.optString("artPath");
            if (path.isEmpty()) return null;
            File file = new File(path);
            if (!file.getCanonicalPath().startsWith(artDirectory(c).getCanonicalPath() + File.separator) || !file.isFile()) return null;
            Bitmap cached = ART.get(path);
            if (cached != null && !cached.isRecycled()) return cached;
            Bitmap image = BitmapFactory.decodeFile(path);
            if (image != null) ART.put(path, image);
            return image;
        });
    }

    private static final class SessionTracks {
        final MediaController controller;
        final List<String> queue = new ArrayList<>();
        String current = "";
        SessionTracks(MediaController controller) { this.controller = controller; }
    }
    private static final Map<MusicSource, SessionTracks> sessions = new EnumMap<>(MusicSource.class);

    static void refresh(Context c, MusicSource source, MediaController controller, boolean metadataChanged) {
        synchronized (LOCK) {
            SessionTracks previous = sessions.get(source);
            if (controller == null) { sessions.remove(source); return; }
            if (!metadataChanged && previous != null &&
                    controller.getSessionToken().equals(previous.controller.getSessionToken())) return;
            try {
                JSONObject root = data(c), known = root.getJSONObject("known");
                SessionTracks session = new SessionTracks(controller);
                List<MediaSession.QueueItem> queue = controller.getQueue();
                if (queue == null) queue = Collections.emptyList();
                MediaMetadata meta = controller.getMetadata();
                if (meta != null && !title(meta).isEmpty()) {
                    JSONObject item = record(source, currentTrack(source, meta, queue), text(meta, MediaMetadata.METADATA_KEY_MEDIA_ID),
                            title(meta), text(meta, MediaMetadata.METADATA_KEY_ARTIST),
                            text(meta, MediaMetadata.METADATA_KEY_ALBUM), "media-session");
                    item.put("durationMs", meta.getLong(MediaMetadata.METADATA_KEY_DURATION));
                    session.current = remember(c, known, item, metadataArt(meta));
                }
                Set<String> seen = new HashSet<>();
                for (MediaSession.QueueItem entry : queue) {
                    if (session.queue.size() >= 100) break;
                    MediaDescription d = entry.getDescription();
                    if (text(d.getTitle()).isEmpty()) continue;
                    JSONObject item = record(source, descriptionTrack(source, d), text(d.getMediaId()), text(d.getTitle()),
                            text(d.getSubtitle()), text(d.getDescription()), "current-queue");
                    String id = item.getString("id");
                    if (!seen.add(id)) continue;
                    if (!session.current.equals(id)) remember(c, known, item, d.getIconBitmap());
                    session.queue.add(id);
                }
                sessions.put(source, session);
                List<File> expiredCovers = prune(c, root);
                persist(c);
                for (File cover : expiredCovers) {
                    ART.remove(cover.getPath());
                    if (cover.exists() && !cover.delete()) android.util.Log.w("TakuMusicShelf", "Cannot remove expired cover");
                }
            } catch (Exception error) {
                state = null;
                sessions.remove(source);
                android.util.Log.w("TakuMusicShelf", "Cannot cache " + source.label + " session", error);
            }
        }
    }

    private static String remember(Context c, JSONObject known, JSONObject item, Bitmap bitmap) throws Exception {
        String id = item.getString("id");
        JSONObject previous = known.optJSONObject(id);
        if (previous != null) {
            for (String key : new String[]{"artPath", "everPinned", "lastPinnedAt", "metadataStatus"}) {
                if (previous.has(key)) item.put(key, previous.get(key));
            }
            for (String key : new String[]{"artist", "album", "mediaId", "durationMs"}) {
                if (item.optString(key).isEmpty() && previous.has(key)) item.put(key, previous.get(key));
            }
        }
        if (bitmap != null && (item.optString("artPath").isEmpty() || "media-session".equals(item.optString("source"))))
            item.put("artPath", saveArt(c, id, bitmap));
        known.put(id, item);
        return id;
    }

    private static List<File> prune(Context c, JSONObject root) throws Exception {
        JSONObject known = root.getJSONObject("known");
        if (known.length() <= 128) return Collections.emptyList();
        List<File> expiredCovers = new ArrayList<>();
        Set<String> kept = new HashSet<>(slotIds(root));
        for (SessionTracks session : sessions.values()) {
            kept.add(session.current);
            kept.addAll(session.queue);
        }
        for (JSONObject item : sortedKnown(known)) {
            String id = item.getString("id");
            if (item.optBoolean("everPinned") || kept.size() < 128) kept.add(id);
            else if (!kept.contains(id)) {
                known.remove(id);
                if (!item.optString("artPath").isEmpty()) expiredCovers.add(new File(artDirectory(c), hash(id) + ".jpg"));
            }
        }
        return expiredCovers;
    }

    private static List<JSONObject> sortedKnown(JSONObject known) throws Exception {
        List<JSONObject> result = new ArrayList<>();
        Iterator<String> keys = known.keys();
        while (keys.hasNext()) { JSONObject item = known.optJSONObject(keys.next()); if (item != null) result.add(item); }
        result.sort((a, b) -> Long.compare(b.optLong("updatedAt"), a.optLong("updatedAt")));
        return result;
    }
    private static List<String> slotIds(JSONObject root) throws Exception {
        JSONArray slots = root.getJSONArray("slots");
        List<String> ids = new ArrayList<>(ShelfSlots.COUNT);
        for (int i = 0; i < ShelfSlots.COUNT; i++) ids.add(slots.isNull(i) ? "" : slots.getString(i));
        return ids;
    }

    private static JSONObject live(JSONObject known, SessionTracks session) throws Exception {
        JSONObject item = known.optJSONObject(session.current);
        if (item == null) return null;
        PlaybackState state = session.controller.getPlaybackState();
        boolean playing = state != null && state.getState() == PlaybackState.STATE_PLAYING;
        long position = state == null ? 0 : state.getPosition();
        if (playing && state.getLastPositionUpdateTime() > 0)
            position += (long)((SystemClock.elapsedRealtime() - state.getLastPositionUpdateTime()) * state.getPlaybackSpeed());
        if (item.optLong("durationMs") > 0) position = Math.min(position, item.optLong("durationMs"));
        return copy(item).put("active", true).put("playing", playing).put("positionMs", Math.max(0, position));
    }

    private static JSONArray currentTracks(JSONObject known) throws Exception {
        JSONArray items = new JSONArray();
        for (SessionTracks session : sessions.values()) {
            JSONObject current = live(known, session);
            if (current != null) items.put(current);
        }
        return items;
    }

    private static JSONObject preferred(JSONArray currents) {
        for (int i = 0; i < currents.length(); i++) if (currents.optJSONObject(i).optBoolean("playing")) return currents.optJSONObject(i);
        return currents.optJSONObject(0);
    }

    private static JSONArray slots(JSONObject root) throws Exception {
        JSONArray result = new JSONArray();
        JSONObject known = root.getJSONObject("known");
        for (String id : slotIds(root)) {
            JSONObject item = known.optJSONObject(id);
            result.put(item == null ? JSONObject.NULL : copy(item));
        }
        return result;
    }

    static JSONArray slots(Context c) {
        synchronized (LOCK) { return checked(() -> slots(data(c))); }
    }

    public static JSONObject read(Context c) {
        synchronized (LOCK) {
            return checked(() -> {
                JSONObject root = data(c), known = root.getJSONObject("known");
                JSONArray currents = currentTracks(known), queue = new JSONArray(), history = new JSONArray();
                JSONObject current = preferred(currents), sources = new JSONObject();
                for (MusicSource source : MusicSource.values()) {
                    SessionTracks session = sessions.get(source);
                    sources.put(source.packageName, new JSONObject().put("name", source.label)
                            .put("installed", session != null || c.getPackageManager().getLaunchIntentForPackage(source.packageName) != null)
                            .put("session", session != null));
                    if (session != null) for (String id : session.queue) {
                        JSONObject item = known.optJSONObject(id);
                        if (item != null) queue.put(copy(item));
                    }
                }
                for (JSONObject item : sortedKnown(known)) history.put(copy(item));
                JSONObject spotify = sources.getJSONObject(MusicSource.SPOTIFY.packageName);
                return new JSONObject().put("revision", root.optLong("revision")).put("slots", slots(root))
                        .put("currents", currents).put("current", current == null ? JSONObject.NULL : current)
                        .put("queue", queue).put("known", history).put("sources", sources)
                        .put("spotifyInstalled", spotify.getBoolean("installed")).put("spotifySession", spotify.getBoolean("session"))
                        .put("likedImport", new JSONObject().put("available", false).put("reason", "SPOTIFY_CLIENT_ID_REQUIRED"));
            });
        }
    }

    public static JSONObject get(Context c, String id) {
        synchronized (LOCK) {
            return checked(() -> {
                JSONObject known = data(c).getJSONObject("known");
                JSONArray currents = currentTracks(known);
                if (id == null || id.isEmpty() || "current".equals(id)) {
                    JSONObject current = preferred(currents);
                    if (current == null) throw new IllegalStateException("NO_MEDIA_SESSION");
                    return current;
                }
                for (int i = 0; i < currents.length(); i++) {
                    JSONObject current = currents.getJSONObject(i);
                    if (id.equals(current.optString("id"))) return current;
                }
                JSONObject item = known.optJSONObject(id);
                if (item == null) throw new IllegalArgumentException("RECORD_NOT_FOUND");
                return copy(item).put("active", false).put("playing", false);
            });
        }
    }

    static JSONObject pinCurrent(Context c, int requested, String pkg, String expectedId) {
        JSONObject current;
        synchronized (LOCK) {
            if (pkg.isEmpty()) current = get(c, "current");
            else {
                MusicSource source = MusicSource.forPackage(pkg);
                if (source == null) throw new IllegalArgumentException("UNSUPPORTED_SOURCE");
                SessionTracks session = sessions.get(source);
                current = session == null ? null : checked(() -> live(data(c).getJSONObject("known"), session));
                if (current == null) throw new IllegalStateException("NO_MEDIA_SESSION");
            }
        }
        return pin(c, requested, current.optString("id"), expectedId);
    }

    static JSONObject pin(Context c, int requested, String id, String expectedId) {
        return pin(c, requested, id, null, expectedId);
    }

    static JSONObject addLink(Context c, int requested, String raw, String expectedId) {
        MusicSource.Track track = MusicSource.sharedTrack(raw);
        if (track == null) throw new IllegalArgumentException("TRACK_LINK_REQUIRED");
        return pin(c, requested, track.uri(), track, expectedId);
    }

    private static JSONObject pin(Context c, int requested, String id, MusicSource.Track shared, String expectedId) {
        JSONObject result;
        synchronized (LOCK) {
            result = checked(() -> {
                JSONObject root = data(c), known = root.getJSONObject("known"), item = known.optJSONObject(id);
                if (item == null && shared == null) throw new IllegalArgumentException("RECORD_NOT_FOUND");
                List<String> slots = slotIds(root);
                int index = ShelfSlots.target(slots, id, requested, expectedId);
                if (id.equals(slots.get(index))) return copy(item).put("slot", index).put("status", "already-pinned");
                if (item == null) {
                    item = record(shared.source, shared, "", shared.source.label + " track", "", "", "shared-track");
                    known.put(id, item);
                }
                item.put("everPinned", true).put("lastPinnedAt", System.currentTimeMillis());
                root.getJSONArray("slots").put(index, id);
                persist(c);
                return copy(item).put("slot", index).put("status", "pinned");
            });
        }
        if ("pinned".equals(result.optString("status"))) notifyChanged(c);
        resolveIfNeeded(c, result);
        return result;
    }

    private static void resolveIfNeeded(Context c, JSONObject item) {
        MusicSource source = MusicSource.forPackage(item.optString("sourcePackage"));
        if (source == null || (!item.optString("artPath").isEmpty() && !item.optString("title").equals(source.label + " track"))) return;
        MusicSource.Track track = source.sessionTrack(item.optString("sourceUri"));
        if (track != null) resolve(c, track);
    }

    static void resumeMissingMetadata(Context c) {
        JSONArray shelf = slots(c);
        for (int i = 0; i < shelf.length(); i++) {
            JSONObject item = shelf.optJSONObject(i);
            if (item != null) resolveIfNeeded(c, item);
        }
    }

    static JSONObject remove(Context c, int index, String expectedId) {
        JSONObject result;
        synchronized (LOCK) {
            result = checked(() -> {
                JSONObject root = data(c);
                ShelfSlots.check(slotIds(root), index, expectedId);
                JSONArray slots = root.getJSONArray("slots");
                Object previous = slots.get(index);
                slots.put(index, JSONObject.NULL);
                persist(c);
                return new JSONObject().put("slot", index).put("removed", previous).put("spotifyLibraryChanged", false);
            });
        }
        notifyChanged(c);
        return result;
    }
    static void notifyChanged(Context c) {
        MusicShelfWidget.update(c);
    }

    private static void resolve(Context c, MusicSource.Track track) {
        Context app = c.getApplicationContext();
        String id = track.uri();
        synchronized (LOCK) { if (!resolving.add(id)) return; }
        NETWORK.execute(() -> {
            Bitmap art = null;
            try {
                JSONObject embed = new JSONObject();
                try {
                    embed = new JSONObject(new String(download(track.embedUrl(), 256 * 1024), StandardCharsets.UTF_8));
                } catch (Exception error) { android.util.Log.w("TakuMusicShelf", "oEmbed unavailable", error); }
                String image = track.imageUrl(embed.optString("thumbnail_url"));
                if (!image.isEmpty()) try {
                    byte[] bytes = download(image, 3 * 1024 * 1024);
                    art = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                } catch (Exception error) { android.util.Log.w("TakuMusicShelf", "Cover unavailable", error); }
                if (embed.length() == 0 && art == null) return;
                synchronized (LOCK) {
                    JSONObject item = data(app).getJSONObject("known").optJSONObject(id);
                    if (item == null) return;
                    String title = item.optString("title");
                    if (!embed.optString("title").isEmpty() && (title.isEmpty() || title.equals(track.source.label + " track")))
                        item.put("title", embed.getString("title"));
                    if (item.optString("artist").isEmpty()) item.put("artist", embed.optString("author_name"));
                    if (art != null && item.optString("artPath").isEmpty()) item.put("artPath", saveArt(app, id, art));
                    item.put("metadataStatus", embed.length() > 0 && !item.optString("artPath").isEmpty() ? "resolved" : "partial");
                    persist(app);
                }
                notifyChanged(app);
            } catch (Exception error) { android.util.Log.w("TakuMusicShelf", "Cannot cache shared track", error); }
            finally {
                if (art != null) art.recycle();
                synchronized (LOCK) { resolving.remove(id); }
            }
        });
    }
    private static byte[] download(String address, int maximum) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(8000); connection.setReadTimeout(8000); connection.setRequestProperty("User-Agent", "TakuNowPlaying/1.0");
        try {
            if (connection.getResponseCode() != 200) throw new IllegalStateException("TRACK_METADATA_UNAVAILABLE");
            try (InputStream input = connection.getInputStream(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192]; int count;
                while ((count = input.read(buffer)) != -1) { if (output.size() + count > maximum) throw new IllegalStateException("TRACK_METADATA_TOO_LARGE"); output.write(buffer, 0, count); }
                return output.toByteArray();
            }
        } finally { connection.disconnect(); }
    }
    static MusicSource source(JSONObject record) {
        MusicSource source = MusicSource.forPackage(record.optString("sourcePackage"));
        if (source == null) throw new IllegalArgumentException("UNSUPPORTED_SOURCE");
        return source;
    }

    static void openApp(Context c, MusicSource source) {
        Intent launch = c.getPackageManager().getLaunchIntentForPackage(source.packageName);
        if (launch == null) throw new IllegalStateException("Install " + source.label + " first.");
        c.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private static void openRecord(Context c, JSONObject item, MusicSource source) {
        String uri = source.openUri(item.optString("sourceUri"), item.optString("title"), item.optString("artist"));
        if (!uri.isEmpty()) {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(uri)).setPackage(source.packageName);
            if (intent.resolveActivity(c.getPackageManager()) != null) {
                c.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return;
            }
        }
        openApp(c, source);
    }

    static void playback(Context c, String id, String action) {
        JSONObject item = get(c, id);
        MusicSource source = source(item);
        MediaController media = ClockData.controller(source);
        boolean dispatched = false;
        if (media != null) {
            PlaybackState playback = media.getPlaybackState();
            long actions = playback == null ? 0 : playback.getActions();
            MediaController.TransportControls controls = media.getTransportControls();
            String uri = item.optString("sourceUri"), mediaId = item.optString("mediaId");
            if (item.optBoolean("active")) {
                if ("toggle".equals(action) && item.optBoolean("playing")) controls.pause();
                else controls.play();
                dispatched = true;
            } else if (!uri.isEmpty() && (actions & PlaybackState.ACTION_PLAY_FROM_URI) != 0) {
                controls.playFromUri(Uri.parse(uri), null);
                dispatched = true;
            } else if (!mediaId.isEmpty() && (actions & PlaybackState.ACTION_PLAY_FROM_MEDIA_ID) != 0) {
                controls.playFromMediaId(mediaId, null);
                dispatched = true;
            } else if (uri.isEmpty() && (actions & PlaybackState.ACTION_PLAY_FROM_SEARCH) != 0) {
                controls.playFromSearch((item.optString("title") + " " + item.optString("artist")).trim(), null);
                dispatched = true;
            }
        }
        if ("open".equals(action) || !dispatched) openRecord(c, item, source);
    }
}

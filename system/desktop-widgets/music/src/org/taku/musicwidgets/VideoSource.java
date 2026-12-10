package org.taku.musicwidgets;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaDescription;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.net.Uri;
import java.text.Normalizer;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Keeps explicit MV choices, session identities and verified search results in order of preference. */
final class VideoSource {
    static final String UNAVAILABLE = "unavailable";
    static final String PREFS_NAME = "confirmed_videos";
    static final String PREFS_ENTRIES_KEY = "entries_v1";
    static final int MAX_CONFIRMED_LINKS = 64;

    private static final String SEARCH_ENTRIES = "search_entries_v1";
    private static final VideoLookup LOOKUP = new VideoLookup(YouTubeMusicSearch::find,
        java.util.concurrent.Executors.newSingleThreadExecutor(), android.os.SystemClock::elapsedRealtime,
        new android.os.Handler(android.os.Looper.getMainLooper())::postDelayed);
    private static final Pattern YOUTUBE_ID = Pattern.compile("[A-Za-z0-9_-]{11}");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern TRAILING_BRACKET = Pattern.compile("^(.+?)\\s*(?:\\([^()]*\\)|\\[[^\\[\\]]*\\])\\s*$");
    private static final Pattern TRAILING_FEAT = Pattern.compile("^(.+?)\\s+(?:feat\\.?|ft\\.?|featuring)\\s+.+$");
    private static final Pattern TRAILING_VIDEO_TAG = Pattern.compile(
        "^(.+?)\\s*[-\\u2013\\u2014]\\s*(?:official\\s+(?:music\\s+)?video|music\\s+video|official\\s+mv|mv|official\\s+audio|lyric\\s+video|video)\\s*$");
    private static final Pattern ARTIST_BULLET = Pattern.compile("^(.+?)\\s*[\\u2022\\u00B7]\\s*.+$");
    private static final Pattern ARTIST_TOPIC = Pattern.compile("^(.+?)\\s*[-\\u2013\\u2014]\\s*topic\\s*$");
    private static final Pattern ARTIST_SECONDARY = Pattern.compile("^(.+?)(?:\\s+(?:feat\\.?|ft\\.?|featuring|with)\\s+|\\s*[,;&]\\s*).+$");
    private static final Pattern SHARED_URL = Pattern.compile("https://[^\\s<>]+");
    private static final Pattern TRAILING_PUNCT = Pattern.compile("[.,;:!?)'\"\\]]+$");

    static final class Track {
        final MediaController controller;
        final String packageName, title, artist, label, key, searchKey;
        final Uri link;

        Track(MediaController controller, String packageName, String title, String artist,
              Uri link, String label, String key) {
            this.controller = controller;
            this.packageName = packageName;
            this.title = title;
            this.artist = artist;
            this.link = link;
            this.label = label;
            this.key = key;
            this.searchKey = "search\n" + YouTubeMusicSearch.text(title) + "\n" + YouTubeMusicSearch.text(artist);
        }
    }

    static boolean isValidYoutubeId(String id) {
        return id != null && YOUTUBE_ID.matcher(id).matches();
    }

    static String extractTitle(MediaMetadata meta) {
        if (meta == null) return "";
        for (String key : new String[]{
            MediaMetadata.METADATA_KEY_TITLE,
            MediaMetadata.METADATA_KEY_DISPLAY_TITLE
        }) {
            String value = Widget.field(meta, key).trim();
            if (!value.isEmpty()) return value;
        }
        MediaDescription desc = meta.getDescription();
        if (desc != null && desc.getTitle() != null) {
            String value = desc.getTitle().toString().trim();
            if (!value.isEmpty()) return value;
        }
        return "";
    }

    static String extractArtist(MediaMetadata meta) {
        if (meta == null) return "";
        for (String key : new String[]{
            MediaMetadata.METADATA_KEY_ARTIST,
            MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
            MediaMetadata.METADATA_KEY_AUTHOR,
            MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE
        }) {
            String value = Widget.field(meta, key).trim();
            if (!value.isEmpty()) return value;
        }
        MediaDescription desc = meta.getDescription();
        if (desc != null && desc.getSubtitle() != null) {
            String value = desc.getSubtitle().toString().trim();
            if (!value.isEmpty()) return value;
        }
        return "";
    }

    private static String collapseWhitespace(String value) {
        return WHITESPACE.matcher(value).replaceAll(" ").trim();
    }

    private static String canonicalText(String raw) {
        if (raw == null) return "";
        String normalized = Normalizer.normalize(raw, Normalizer.Form.NFKC);
        return collapseWhitespace(normalized.toLowerCase(Locale.ROOT));
    }

    private static String stripMatched(String value, Pattern pattern) {
        Matcher matcher = pattern.matcher(value);
        if (matcher.matches()) {
            String prefix = matcher.group(1).trim();
            if (!prefix.isEmpty()) return prefix;
        }
        return value;
    }

    private static String stripTrailingBrackets(String value) {
        String current = value;
        while (true) {
            String next = stripMatched(current, TRAILING_BRACKET);
            if (next.equals(current)) return current;
            current = next;
        }
    }

    static String normalizeTitle(String raw) {
        String base = canonicalText(raw);
        if (base.isEmpty()) return "";
        String s = stripTrailingBrackets(base);
        s = stripMatched(s, TRAILING_FEAT);
        s = stripMatched(s, TRAILING_VIDEO_TAG);
        s = stripTrailingBrackets(s);
        s = collapseWhitespace(s);
        return s.isEmpty() ? base : s;
    }

    static String normalizeArtist(String raw) {
        String base = canonicalText(raw);
        if (base.isEmpty()) return "";
        String s = stripMatched(base, ARTIST_BULLET);
        s = stripMatched(s, ARTIST_TOPIC);
        s = stripTrailingBrackets(s);
        s = stripMatched(s, ARTIST_SECONDARY);
        s = collapseWhitespace(s);
        return s.isEmpty() ? base : s;
    }

    static String trackKey(String packageName, String rawTitle, String rawArtist) {
        if (packageName == null || packageName.trim().isEmpty()) return "";
        String title = normalizeTitle(rawTitle);
        if (title.isEmpty()) return "";
        String artist = normalizeArtist(rawArtist);
        return packageName.trim() + "\n" + title + "\n" + artist;
    }

    static boolean sameTrack(Track a, Track b) {
        return a != null && b != null && !a.key.isEmpty() && a.key.equals(b.key);
    }

    static Track current(MediaController controller) {
        if (controller == null) return null;
        MediaMetadata meta = controller.getMetadata();
        if (meta == null) return null;
        String title = extractTitle(meta);
        if (title.isEmpty()) return null;
        String artist = extractArtist(meta);
        String source = controller.getPackageName();
        String key = trackKey(source, title, artist);
        if (key.isEmpty()) return null;
        Uri link = OpenPlayer.currentTrackLink(source, controller, meta);
        String label = artist.isEmpty() ? title : title + " — " + artist;
        return new Track(controller, source, title, artist, link, label, key);
    }

    private static SharedPreferences prefs(Context context) {
        Context app = context.getApplicationContext();
        Context target = app != null ? app : context;
        return target.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static LinkedHashMap<String, String> loadLinks(Context context, String collection) {
        LinkedHashMap<String, String> map = new LinkedHashMap<>();
        if (context == null) return map;
        String raw = prefs(context).getString(collection, "");
        if (raw == null || raw.isEmpty()) return map;
        try {
            JSONArray entries = new JSONArray(raw);
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.optJSONObject(i);
                if (entry == null) continue;
                String k = entry.optString("k", "");
                String v = entry.optString("v", "");
                if (!k.isEmpty() && isValidYoutubeId(v)) {
                    map.remove(k);
                    map.put(k, v);
                }
            }
        } catch (JSONException ignored) {
        }
        return map;
    }

    static synchronized void link(Context context, Track track, String id) {
        if (context == null || track == null || !Sessions.Y.equals(track.packageName)
                || track.key.isEmpty() || !isValidYoutubeId(id)) {
            return;
        }
        storeLink(context, PREFS_ENTRIES_KEY, track.key, id);
    }

    static synchronized boolean storeSearchResult(Context context, Track track, String id) {
        if (loadLinks(context, PREFS_ENTRIES_KEY).containsKey(track.key)) return false;
        return storeLink(context, SEARCH_ENTRIES, track.searchKey, id);
    }

    private static synchronized boolean storeLink(Context context, String collection, String key, String id) {
        if (key.isEmpty() || !isValidYoutubeId(id)) return false;
        LinkedHashMap<String, String> entries = loadLinks(context, collection);
        if (SEARCH_ENTRIES.equals(collection) && entries.containsKey(key)) return false;
        entries.remove(key);
        entries.put(key, id);
        while (entries.size() > MAX_CONFIRMED_LINKS) {
            Iterator<String> it = entries.keySet().iterator();
            if (!it.hasNext()) break;
            it.next();
            it.remove();
        }
        JSONArray out = new JSONArray();
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            try {
                out.put(new JSONObject().put("k", entry.getKey()).put("v", entry.getValue()));
            } catch (JSONException ignored) {
            }
        }
        if (!prefs(context).edit().putString(collection, out.toString()).commit())
            throw new Bindings.Failure("STATE_WRITE_FAILED", "Cannot save the MV link");
        return true;
    }

    static String spotifyId(Uri uri) {
        if (uri == null) return null;
        if (uri.toString().matches("spotify:track:[A-Za-z0-9]{22}")) return uri.toString().substring(14);
        if (!"https".equals(uri.getScheme()) || !"open.spotify.com".equals(uri.getHost())) return null;
        List<String> path = uri.getPathSegments();
        int first = path.size() == 3 && path.get(0).matches("intl-[a-zA-Z-]+") ? 1 : 0;
        if (path.size() != first + 2 || !"track".equals(path.get(first))) return null;
        String id = path.get(first + 1);
        return id.matches("[A-Za-z0-9]{22}") ? id : null;
    }

    static String youtubeId(Uri uri) {
        if (uri == null || !"https".equalsIgnoreCase(uri.getScheme())) return null;
        String host = uri.getHost();
        if (host == null) return null;
        String lowerHost = host.toLowerCase(Locale.ROOT);
        String id = null;
        if ("youtu.be".equals(lowerHost) && uri.getPathSegments().size() == 1) {
            id = uri.getLastPathSegment();
        } else if (("music.youtube.com".equals(lowerHost)
                || "www.youtube.com".equals(lowerHost)
                || "youtube.com".equals(lowerHost)
                || "m.youtube.com".equals(lowerHost))
                && "/watch".equals(uri.getPath())) {
            id = uri.getQueryParameter("v");
        }
        return isValidYoutubeId(id) ? id : null;
    }

    static String extractSharedYoutubeId(String sharedText) {
        if (sharedText == null || sharedText.isEmpty()) return null;
        Matcher url = SHARED_URL.matcher(sharedText);
        while (url.find()) {
            String candidate = TRAILING_PUNCT.matcher(url.group()).replaceFirst("");
            String id = youtubeId(Uri.parse(candidate));
            if (id != null) return id;
        }
        return null;
    }

    static JSONObject linkRequested(Context context, JSONObject args) throws JSONException {
        if (args.has("videoId") == args.has("url"))
            throw new Bindings.Failure("INVALID_ARGUMENT", "Supply either videoId or url");
        String id = args.has("url") ? youtubeId(Uri.parse(args.getString("url"))) : args.getString("videoId");
        if (!isValidYoutubeId(id)) throw new Bindings.Failure("INVALID_ARGUMENT", "Expected a YouTube watch URL or an 11-character videoId");
        String title = args.optString("title", "").trim(), artist = args.optString("artist", "").trim();
        if (title.isEmpty() || artist.isEmpty()) {
            Track current = current(Sessions.pick(context, Sessions.Y));
            if (current == null) throw new Bindings.Failure("NO_MEDIA_SESSION", "Play a track or supply its title and artist");
            if ((!title.isEmpty() && !normalizeTitle(title).equals(normalizeTitle(current.title))) ||
                (!artist.isEmpty() && !normalizeArtist(artist).equals(normalizeArtist(current.artist))))
                throw new Bindings.Failure("TRACK_CHANGED", "The active track does not match");
            title = current.title;
            artist = current.artist;
        }
        String key = trackKey(Sessions.Y, title, artist);
        storeLink(context, PREFS_ENTRIES_KEY, key, id);
        Widget.refreshVideo(context, key);
        return new JSONObject().put("videoId", id).put("title", title).put("artist", artist);
    }

    static String descriptor(Context context, MediaController controller) {
        return descriptor(context, controller, false);
    }

    static String widgetDescriptor(Context context, MediaController controller) {
        return descriptor(context, controller, true);
    }

    private static synchronized String descriptor(Context context, MediaController controller, boolean lookup) {
        if (controller == null || !Sessions.Y.equals(controller.getPackageName())) return UNAVAILABLE;
        Track t = current(controller);
        if (t == null) return UNAVAILABLE;
        String confirmed = loadLinks(context, PREFS_ENTRIES_KEY).get(t.key);
        if (isValidYoutubeId(confirmed)) return "youtube/" + confirmed;
        String sessionVideoId = youtubeId(t.link);
        if (isValidYoutubeId(sessionVideoId)) return "youtube/" + sessionVideoId;
        String cached = loadLinks(context, SEARCH_ENTRIES).get(t.searchKey);
        if (isValidYoutubeId(cached)) return "youtube/" + cached;
        if (lookup && !t.artist.isEmpty()) LOOKUP.request(context.getApplicationContext(), t);
        return UNAVAILABLE;
    }
}

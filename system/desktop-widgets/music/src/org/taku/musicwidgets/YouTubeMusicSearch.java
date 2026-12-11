package org.taku.musicwidgets;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONObject;

/** The Music web client's video catalogue distinguishes official videos (OMV) from audio and user uploads. */
final class YouTubeMusicSearch {
    private static final String SEARCH = "https://music.youtube.com/youtubei/v1/search?prettyPrint=false";
    private static final String VIDEOS_FILTER = "EgWKAQIQAWoKEAkQBRAKEAMQBA%3D%3D";
    private static final int RESPONSE_LIMIT = 1024 * 1024;

    static String text(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
            .replaceAll("\\s+", " ").trim();
    }

    private static String songTitle(String value) {
        // Strip the catalogue's presentation tag, preserving live, acoustic and remix versions.
        return text(value).replaceFirst("\\s*(?:\\((?:official (?:music )?video|official mv)\\)|\\[(?:official (?:music )?video|official mv)\\])$", "").trim();
    }

    static String find(String title, String artist) throws Exception {
        String version = "1." + LocalDate.now(ZoneOffset.UTC).format(DateTimeFormatter.BASIC_ISO_DATE) + ".01.00";
        JSONObject client = new JSONObject().put("clientName", "WEB_REMIX").put("clientVersion", version).put("hl", "en");
        JSONObject request = new JSONObject().put("context", new JSONObject().put("client", client))
            .put("query", title + " " + artist).put("params", VIDEOS_FILTER);
        String id = candidate(fetch(SEARCH, request), title, artist);
        if (id == null) return null;
        JSONObject embed = fetch("https://www.youtube.com/oembed?format=json&url=https%3A%2F%2Fwww.youtube.com%2Fwatch%3Fv%3D" + id, null);
        return offersEmbed(embed, id) ? id : null;
    }

    static boolean offersEmbed(JSONObject embed, String id) {
        String frame = "src=\"https://www.youtube.com/embed/" + id;
        String html = embed.optString("html");
        return "video".equals(embed.optString("type")) && (html.contains(frame + "?") || html.contains(frame + "\""));
    }

    private static JSONArray children(JSONObject parent, String... path) {
        for (int i = 0; i < path.length - 1 && parent != null; i++) parent = parent.optJSONObject(path[i]);
        JSONArray children = parent == null ? null : parent.optJSONArray(path[path.length - 1]);
        return children == null ? new JSONArray() : children;
    }

    static String candidate(JSONObject response, String title, String artist) {
        JSONArray tabs = children(response, "contents", "tabbedSearchResultsRenderer", "tabs");
        for (int t = 0; t < tabs.length(); t++) {
            JSONArray shelves = children(tabs.optJSONObject(t), "tabRenderer", "content", "sectionListRenderer", "contents");
            for (int s = 0; s < shelves.length(); s++) {
                JSONArray rows = children(shelves.optJSONObject(s), "musicShelfRenderer", "contents");
                for (int r = 0; r < rows.length(); r++) {
                    JSONArray cols = children(rows.optJSONObject(r), "musicResponsiveListItemRenderer", "flexColumns");
                    String id = match(cols, title, artist);
                    if (id != null) return id;
                }
            }
        }
        return null;
    }

    private static String match(JSONArray columns, String title, String artist) {
        JSONObject song = children(columns.optJSONObject(0), "musicResponsiveListItemFlexColumnRenderer", "text", "runs").optJSONObject(0);
        if (song == null || !songTitle(title).equals(songTitle(song.optString("text")))) return null;
        JSONObject endpoint = song.optJSONObject("navigationEndpoint");
        JSONObject watch = endpoint == null ? null : endpoint.optJSONObject("watchEndpoint");
        if (watch == null) return null;
        JSONObject config = watch.optJSONObject("watchEndpointMusicSupportedConfigs");
        JSONObject kind = config == null ? null : config.optJSONObject("watchEndpointMusicConfig");
        String id = watch.optString("videoId");
        if (kind == null || !"MUSIC_VIDEO_TYPE_OMV".equals(kind.optString("musicVideoType")) || !VideoSource.isValidYoutubeId(id)) return null;
        JSONArray credits = children(columns.optJSONObject(1), "musicResponsiveListItemFlexColumnRenderer", "text", "runs");
        for (int i = 0; i < credits.length(); i++) {
            JSONObject credit = credits.optJSONObject(i);
            if (credit == null) continue;
            String label = text(credit.optString("text"));
            if ("•".equals(label)) break; // Remaining groups contain views and duration.
            if (text(artist).equals(label)) return id;
        }
        return null;
    }

    private static JSONObject fetch(String address, JSONObject body) throws Exception {
        // Android's default connection uses the selected network and system ProxySelector (including PAC).
        HttpsURLConnection connection = (HttpsURLConnection) new URL(address).openConnection();
        try {
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(7000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) TakuMusic/1.5");
            if (body != null) {
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setRequestProperty("Origin", "https://music.youtube.com");
                connection.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = connection.getOutputStream()) { out.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
            }
            int status = connection.getResponseCode();
            if (status != 200) throw new IOException("HTTP " + status);
            try (InputStream in = connection.getInputStream(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                for (int count; (count = in.read(buffer)) != -1;) {
                    if (bytes.size() + count > RESPONSE_LIMIT) throw new IOException("Catalogue response too large");
                    bytes.write(buffer, 0, count);
                }
                return new JSONObject(bytes.toString("UTF-8"));
            }
        } finally {
            connection.disconnect();
        }
    }
}

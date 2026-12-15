package org.taku.widgets;

import java.net.URI;
import java.net.URLEncoder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A shelf record keeps its source even when the session only exposes a title or an opaque ID. */
enum MusicSource {
    SPOTIFY("com.spotify.music", "Spotify", "[A-Za-z0-9]{22}", "spotify:track:",
            "https://open.spotify.com/track/", "https://open.spotify.com/oembed?url=", "spotify:search:"),
    YOUTUBE_MUSIC("com.google.android.apps.youtube.music", "YouTube Music", "[A-Za-z0-9_-]{11}",
            "https://music.youtube.com/watch?v=", "https://www.youtube.com/watch?v=",
            "https://www.youtube.com/oembed?url=", "https://music.youtube.com/search?q=");

    final String packageName, label;
    private final Pattern idPattern;
    private final String trackPrefix, webPrefix, embedPrefix, searchPrefix;
    private static final Pattern LINK = Pattern.compile(
            "(?i)(?<![\\p{Alnum}_:/?=&%])(?:https?://|spotify:track:)[^\\s<>\"，。]+");
    private static final Pattern SPOTIFY_PATH = Pattern.compile("/(?:intl-[a-zA-Z-]+/)?track/([A-Za-z0-9]{22})/?");

    MusicSource(String pkg, String label, String ids, String track, String web, String embed, String search) {
        this.packageName = pkg;
        this.label = label;
        idPattern = Pattern.compile(ids);
        trackPrefix = track;
        webPrefix = web;
        embedPrefix = embed;
        searchPrefix = search;
    }

    static MusicSource forPackage(String pkg) {
        for (MusicSource source : values()) if (source.packageName.equals(pkg)) return source;
        return null;
    }

    static final class Track {
        final MusicSource source;
        final String id;
        Track(MusicSource source, String id) { this.source = source; this.id = id; }
        String uri() { return source.trackPrefix + id; }
        String embedUrl() {
            return source.embedPrefix + encode(source.webPrefix + id) + (source == YOUTUBE_MUSIC ? "&format=json" : "");
        }
        String imageUrl(String suggested) {
            if (source == YOUTUBE_MUSIC) return "https://i.ytimg.com/vi/" + id + "/hqdefault.jpg";
            try {
                URI image = URI.create(suggested);
                String host = image.getRawAuthority();
                if ("https".equals(image.getScheme()) && host != null && ("i.scdn.co".equals(host) ||
                        "mosaic.scdn.co".equals(host) || host.matches("image-cdn-[a-z]+\\.spotifycdn\\.com"))) return suggested;
            } catch (IllegalArgumentException ignored) { }
            return "";
        }
    }

    static Track sharedTrack(String text) {
        if (text == null) return null;
        Matcher links = LINK.matcher(text);
        while (links.find()) {
            String token = links.group().replaceFirst("[.,!?'\\)\\]）]+$", "");
            Track track = parseLink(token);
            if (track != null) return track;
        }
        return null;
    }

    private static Track parseLink(String token) {
        if (token.startsWith(SPOTIFY.trackPrefix)) {
            String value = token.substring(SPOTIFY.trackPrefix.length());
            return SPOTIFY.track(value.split("[?#]", 2)[0]);
        }
        try {
            URI url = URI.create(token);
            if (!"https".equalsIgnoreCase(url.getScheme()) && !"http".equalsIgnoreCase(url.getScheme())) return null;
            String host = url.getRawAuthority(), path = url.getRawPath();
            if ("open.spotify.com".equalsIgnoreCase(host)) {
                Matcher match = SPOTIFY_PATH.matcher(path);
                return match.matches() ? SPOTIFY.track(match.group(1)) : null;
            }
            if ("youtu.be".equalsIgnoreCase(host) && path.startsWith("/")) return YOUTUBE_MUSIC.track(path.substring(1));
            if (("music.youtube.com".equalsIgnoreCase(host) || "www.youtube.com".equalsIgnoreCase(host) ||
                    "youtube.com".equalsIgnoreCase(host)) && "/watch".equals(path) && url.getRawQuery() != null) {
                for (String param : url.getRawQuery().split("&")) {
                    if (param.startsWith("v=")) return YOUTUBE_MUSIC.track(param.substring(2));
                }
            }
        } catch (IllegalArgumentException ignored) { }
        return null;
    }

    private Track track(String id) { return idPattern.matcher(id).matches() ? new Track(this, id) : null; }

    Track sessionTrack(String value) {
        if (value == null || value.isEmpty()) return null;
        Track track = track(value);
        if (track == null) track = parseLink(value);
        return track != null && track.source == this ? track : null;
    }

    String openUri(String uri, String title, String artist) {
        Track track = sessionTrack(uri);
        if (track != null) return track.uri();
        if (title.isEmpty()) return "";
        return searchPrefix + encode((title + " " + artist).trim());
    }

    private static String encode(String value) {
        try { return URLEncoder.encode(value, "UTF-8").replace("+", "%20"); }
        catch (java.io.UnsupportedEncodingException impossible) { throw new AssertionError(impossible); }
    }
}

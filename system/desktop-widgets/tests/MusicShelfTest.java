package org.taku.widgets;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

public final class MusicShelfTest {
    static void equal(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
    }

    static void rejected(String error, Runnable action) {
        try { action.run(); }
        catch (RuntimeException e) { equal(error, e.getMessage()); return; }
        throw new AssertionError("Expected " + error);
    }

    public static void main(String[] args) {
        String spotifyId = "4uLU6hMCjMI75M1A2tKUQC", videoId = "dQw4w9WgXcQ";
        String spotify = "spotify:track:" + spotifyId, youtube = "https://music.youtube.com/watch?v=" + videoId;
        MusicSource.Track sp = MusicSource.sharedTrack(spotify);
        equal(spotify, sp.uri());
        equal(spotify, MusicSource.sharedTrack(spotify + "?si=abc").uri());
        for (String prefix : new String[]{"https://open.spotify.com/track/", "https://open.spotify.com/intl-de/track/"})
            equal(spotify, MusicSource.sharedTrack("Share " + prefix + spotifyId + "?si=abc").uri());
        for (String prefix : new String[]{"https://music.youtube.com/watch?v=", "https://www.youtube.com/watch?feature=share&v=",
                "https://youtube.com/watch?v=", "https://youtu.be/"}) {
            String suffix = prefix.contains("?") ? "&si=abc" : "?si=abc";
            equal(youtube, MusicSource.sharedTrack("Listen here: " + prefix + videoId + suffix + "\n").uri());
        }
        for (String input : new String[]{"https://music.youtube.com/playlist?list=abc", "https://open.spotify.com/album/" + spotifyId,
                "https://youtube.com.evil.invalid/watch?v=" + videoId, "https://youtube.com@evil.invalid/watch?v=" + videoId,
                "https://evil.invalid/?url=https://youtu.be/" + videoId, "https://youtube.com/watch?v=short", spotify + "A",
                "https://youtu.be/" + videoId + "/extra", videoId, "https://music.youtube.com/watch?list=abc",
                "https://open.spotify.com/track/" + spotifyId + "/extra"}) equal(null, MusicSource.sharedTrack(input));
        MusicSource yt = MusicSource.forPackage("com.google.android.apps.youtube.music");
        equal(MusicSource.YOUTUBE_MUSIC, yt);
        equal(null, MusicSource.forPackage("com.google.android.youtube"));
        MusicSource.Track video = yt.sessionTrack(videoId);
        equal(youtube, video.uri());
        equal(spotify, MusicSource.SPOTIFY.sessionTrack(spotifyId).uri());
        equal(null, yt.sessionTrack(spotify));
        equal(null, yt.sessionTrack("opaque:123"));
        equal("https://www.youtube.com/oembed?url=https%3A%2F%2Fwww.youtube.com%2Fwatch%3Fv%3DdQw4w9WgXcQ&format=json", video.embedUrl());
        equal("https://i.ytimg.com/vi/" + videoId + "/hqdefault.jpg", video.imageUrl(""));
        equal("", sp.imageUrl("https://i.scdn.co.evil.invalid/x"));
        equal("https://i.scdn.co/image/abc", sp.imageUrl("https://i.scdn.co/image/abc"));

        equal("https://image-cdn-fa.spotifycdn.com/image/abc", sp.imageUrl("https://image-cdn-fa.spotifycdn.com/image/abc"));

        List<String> slots = new ArrayList<>(Collections.nCopies(ShelfSlots.COUNT, ""));
        int first = ShelfSlots.target(slots, spotify, -1, "");
        slots.set(first, spotify);
        int second = ShelfSlots.target(slots, youtube, -1, "");
        slots.set(second, youtube);
        equal(0, first);
        equal(1, second);
        equal(second, ShelfSlots.target(slots, yt.sessionTrack(videoId).uri(), first, spotify));
        equal(first, ShelfSlots.target(slots, sp.uri(), -1, null));
        equal(second, ShelfSlots.target(slots, "new", second, youtube));
        rejected("SHELF_CHANGED", () -> ShelfSlots.target(slots, "new", second, spotify));
        rejected("INVALID_SLOT", () -> ShelfSlots.target(slots, spotify, 9, ""));
        Collections.fill(slots.subList(2, slots.size()), "occupied");
        rejected("SHELF_FULL", () -> ShelfSlots.target(slots, "new", -1, ""));
        equal(second, ShelfSlots.target(slots, youtube, -1, ""));
        equal(spotify, MusicSource.SPOTIFY.openUri(spotify, "Same title", ""));
        equal(youtube, yt.openUri(youtube, "Same title", ""));
        equal("https://music.youtube.com/search?q=Song%20A%26B", yt.openUri("", "Song", "A&B"));
        equal("", yt.openUri("", "", ""));
        System.out.println("PASS: share links, source identity, oEmbed/cover URLs, mixed slots, duplicates, stale writes, full shelf and open routes");
    }
}

package org.agentos.assistant;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Local audio filtering and session selection, independent of Android and JSON. */
final class MediaPlaybackLogic {
    static final Set<String> ERRORS = Set.of("MEDIA_PERMISSION_DENIED", "MEDIA_LIBRARY_BUSY", "MEDIA_LIBRARY_TIMEOUT", "MEDIA_PROVIDER_ERROR",
            "MEDIA_ACTION_UNSUPPORTED", "MEDIA_SOURCE_UNAVAILABLE", "MEDIA_SESSION_ACCESS_DENIED",
            "MEDIA_NO_ACTIVE_SESSION", "MEDIA_TRACK_NOT_FOUND", "MEDIA_PLAYER_UNAVAILABLE",
            "INVALID_ARGUMENT", "INVALID_TRACK_ID", "INVALID_LIMIT", "INVALID_OFFSET", "INVALID_SORT",
            "INVALID_JSON", "REQUEST_TOO_LARGE", "RESULT_TOO_LARGE_NARROW_QUERY");

    record Track(long id, String title, String artist, String album, long albumId, long artistId,
                 long durationMs, int trackNumber, int year, String mimeType, String displayName,
                 String relativePath, long sizeBytes, long dateModifiedMs, boolean isMusic) {
        Track {
            title = clean(title); artist = clean(artist); album = clean(album); mimeType = clean(mimeType);
            displayName = clean(displayName); relativePath = clean(relativePath);
        }
    }
    record Album(long albumId, String album, String artist, int trackCount, long totalDurationMs) {}
    record Artist(long artistId, String artist, int albumCount, int trackCount) {}
    record Session(String packageName, String appName, int state, String stateName, long positionMs,
                   float speed, long updatedElapsedMs, String title, String artist, String album,
                   long durationMs, List<String> supportedActions) {
        Session {
            packageName = clean(packageName); appName = clean(appName); title = clean(title);
            artist = clean(artist); album = clean(album);
            supportedActions = supportedActions == null ? List.of() : List.copyOf(supportedActions);
        }
    }
    record Page<T>(List<T> items, int total, Integer nextOffset) {}

    static Page<Track> tracks(List<Track> rows, String query, String artist, String album,
                              Long albumId, Long artistId, boolean musicOnly, String sort, int limit, int offset) {
        Comparator<Track> order = switch (clean(sort)) {
            case "", "recent" -> Comparator.comparingLong(Track::dateModifiedMs).reversed()
                    .thenComparing(Comparator.comparingLong(Track::id).reversed());
            case "title" -> Comparator.comparing(Track::title, String.CASE_INSENSITIVE_ORDER).thenComparingLong(Track::id);
            case "artist" -> Comparator.comparing(Track::artist, String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(Track::title, String.CASE_INSENSITIVE_ORDER).thenComparingLong(Track::id);
            default -> throw new IllegalArgumentException("INVALID_SORT");
        };
        return page(filter(rows, query, artist, musicOnly).stream()
                .filter(t -> contains(t.album(), album) && (albumId == null || t.albumId() == albumId)
                        && (artistId == null || t.artistId() == artistId)).sorted(order).toList(), limit, offset);
    }

    static Page<Album> albums(List<Track> rows, String query, String artist, boolean musicOnly, int limit, int offset) {
        Map<Long, List<Track>> groups = new LinkedHashMap<>();
        for (Track track : filter(rows, query, artist, musicOnly))
            groups.computeIfAbsent(track.albumId(), ignored -> new ArrayList<>()).add(track);
        List<Album> albums = new ArrayList<>();
        for (var group : groups.entrySet()) {
            List<Track> tracks = group.getValue(); Track first = tracks.get(0);
            albums.add(new Album(group.getKey(), first.album(), first.artist(), tracks.size(),
                    tracks.stream().mapToLong(Track::durationMs).sum()));
        }
        albums.sort(Comparator.comparing(Album::album, String.CASE_INSENSITIVE_ORDER).thenComparingLong(Album::albumId));
        return page(albums, limit, offset);
    }

    static Page<Artist> artists(List<Track> rows, String query, boolean musicOnly, int limit, int offset) {
        Map<Long, List<Track>> groups = new LinkedHashMap<>();
        for (Track track : filter(rows, query, "", musicOnly))
            groups.computeIfAbsent(track.artistId(), ignored -> new ArrayList<>()).add(track);
        List<Artist> artists = new ArrayList<>();
        for (var group : groups.entrySet()) {
            List<Track> tracks = group.getValue();
            artists.add(new Artist(group.getKey(), tracks.get(0).artist(),
                    (int) tracks.stream().map(Track::albumId).distinct().count(), tracks.size()));
        }
        artists.sort(Comparator.comparing(Artist::artist, String.CASE_INSENSITIVE_ORDER).thenComparingLong(Artist::artistId));
        return page(artists, limit, offset);
    }

    private static List<Track> filter(List<Track> rows, String query, String artist, boolean musicOnly) {
        return rows.stream().filter(t -> (!musicOnly || t.isMusic()) && contains(t.artist(), artist)
                && (contains(t.title(), query) || contains(t.artist(), query) || contains(t.album(), query)
                    || contains(t.displayName(), query))).toList();
    }
    private static <T> Page<T> page(List<T> rows, int limit, int offset) {
        if (limit < 1 || limit > 50) throw new IllegalArgumentException("INVALID_LIMIT");
        if (offset < 0) throw new IllegalArgumentException("INVALID_OFFSET");
        int start = Math.min(offset, rows.size()), end = (int) Math.min(rows.size(), (long) start + limit);
        return new Page<>(List.copyOf(rows.subList(start, end)), rows.size(), end < rows.size() ? end : null);
    }
    static Session pickSession(List<Session> sessions, String packageName) {
        List<Session> matches = sessions.stream().filter(s -> clean(packageName).isEmpty() || s.packageName().equals(packageName)).toList();
        for (Session session : matches) if (session.state() == 3) return session; // PlaybackState.STATE_PLAYING
        for (Session session : matches) if (session.state() == 2 || session.state() == 6) return session;
        return matches.isEmpty() ? null : matches.get(0);
    }
    static String stateName(int state) {
        return switch (state) {
            case 0 -> "none"; case 1 -> "stopped"; case 2 -> "paused"; case 3 -> "playing";
            case 4 -> "fast_forwarding"; case 5 -> "rewinding"; case 6 -> "buffering"; case 7 -> "error";
            case 8 -> "connecting"; case 9 -> "skipping_to_previous"; case 10 -> "skipping_to_next";
            case 11 -> "skipping_to_queue_item"; default -> "unknown";
        };
    }
    private static boolean contains(String value, String query) {
        return clean(value).toLowerCase(Locale.ROOT).contains(clean(query).toLowerCase(Locale.ROOT));
    }
    private static String clean(String value) { return value == null ? "" : value; }
    private MediaPlaybackLogic() {}
}

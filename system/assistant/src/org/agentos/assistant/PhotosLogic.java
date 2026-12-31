package org.agentos.assistant;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Media semantics shared by all provider operations, independent of Android and JSON. */
public final class PhotosLogic {
    public static final long MAX_BYTES = 64L * 1024 * 1024;

    public record Media(long mediaId, String mediaType, String displayName, String album,
            String relativePath, String mimeType, long sizeBytes, int width, int height,
            long durationMs, long dateTakenMs, long dateAddedSeconds, boolean isFavorite, boolean isTrashed,
            String volume, long generation) {
        public Media {
            displayName = text(displayName); album = text(album);
            relativePath = text(relativePath); mimeType = text(mimeType);
        }
        public long dateAddedMs() { return dateAddedSeconds * 1000L; }
        public long effectiveTimeMs() { return dateTakenMs > 0 ? dateTakenMs : dateAddedMs(); }
    }

    public record Window(long from, long to) {}
    public record Filter(String mediaType, String album, String query, Window window,
            boolean favoriteOnly, boolean includeTrashed) {
        public Filter {
            mediaType = PhotosLogic.mediaType(mediaType);
            query = text(query).toLowerCase(Locale.ROOT);
        }
    }
    public record Album(String album, String relativePath, int imageCount, int videoCount,
            int totalCount, long latestDateMs) {}
    public record Page<T>(List<T> items, int total, int limit, int offset, Integer nextOffset) {}
    public record ImageFormat(String mimeType, String extension) {}

    public static final Comparator<Media> NEWEST_FIRST = Comparator.comparingLong(Media::effectiveTimeMs)
            .reversed().thenComparing(Comparator.comparingLong(Media::mediaId).reversed())
            .thenComparing(Media::mediaType);

    static final Comparator<Media> ADDED_FIRST = Comparator.comparingLong(Media::dateAddedMs)
            .reversed().thenComparing(Comparator.comparingLong(Media::mediaId).reversed())
            .thenComparing(Media::mediaType);

    public static String mediaType(String value) {
        if (value == null) throw new IllegalArgumentException("INVALID_MEDIA_TYPE");
        String type = value.replaceAll("[\\s\\p{Z}]+", " ").trim().toLowerCase(Locale.ROOT);
        if (!List.of("all", "image", "video").contains(type)) throw new IllegalArgumentException("INVALID_MEDIA_TYPE");
        return type;
    }

    /** Null means unbounded; explicit ranges and local calendar presets are half-open. */
    public static Window timeWindow(String preset, Long from, Long to, ZoneId zone, long nowMs) {
        if (from != null || to != null) {
            if (preset != null || from == null || to == null || from >= to)
                throw new IllegalArgumentException("INVALID_TIME_RANGE");
            return new Window(from, to);
        }
        if (preset == null) return null;
        LocalDate today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate();
        LocalDate start = switch (preset) {
            case "today" -> today;
            case "yesterday" -> today.minusDays(1);
            case "last_7_days" -> today.minusDays(6);
            default -> throw new IllegalArgumentException("INVALID_PRESET");
        };
        LocalDate end = preset.equals("yesterday") ? today : today.plusDays(1);
        return new Window(start.atStartOfDay(zone).toInstant().toEpochMilli(),
                end.atStartOfDay(zone).toInstant().toEpochMilli());
    }

    public static boolean matches(Media row, Filter filter) {
        return matches(row, filter, row.effectiveTimeMs());
    }

    static boolean matches(Media row, Filter filter, long timeMs) {
        if (!filter.mediaType().equals("all") && !row.mediaType().equals(filter.mediaType())) return false;
        if (!filter.includeTrashed() && row.isTrashed() || filter.favoriteOnly() && !row.isFavorite()) return false;
        if (filter.album() != null && !row.album().equals(filter.album())) return false;
        if (filter.window() != null && (timeMs < filter.window().from()
                || timeMs >= filter.window().to())) return false;
        String query = filter.query();
        return query.isEmpty() || row.displayName().toLowerCase(Locale.ROOT).contains(query)
                || row.album().toLowerCase(Locale.ROOT).contains(query)
                || row.relativePath().toLowerCase(Locale.ROOT).contains(query);
    }

    public static Page<Media> list(List<Media> rows, Filter filter, int limit, int offset) {
        List<Media> matches = new ArrayList<>();
        for (Media row : rows) if (matches(row, filter)) matches.add(row);
        matches.sort(NEWEST_FIRST);
        return page(matches, limit, offset, 50);
    }

    public static Page<Album> albums(List<Media> rows, String type, int limit, int offset) {
        String selected = mediaType(type);
        Albums groups = new Albums();
        for (Media row : rows) {
            if (!row.isTrashed() && (selected.equals("all") || selected.equals(row.mediaType())))
                groups.add(row.album(), row.relativePath(), row.mediaType(), row.effectiveTimeMs());
        }
        return groups.page(limit, offset);
    }

    /** Keep counts and the newest timestamp per album, never the album's individual files. */
    static final class Albums {
        private record Key(String album, String path) {}
        private final Map<Key, Album> groups = new HashMap<>();

        void add(String album, String path, String kind, long time) {
            Key key = new Key(text(album), text(path));
            Album old = groups.get(key);
            int images = old == null ? 0 : old.imageCount(), videos = old == null ? 0 : old.videoCount();
            if (kind.equals("image")) images++; else videos++;
            groups.put(key, new Album(key.album(), key.path(), images, videos, images + videos,
                    old == null ? time : Math.max(old.latestDateMs(), time)));
        }

        Page<Album> page(int limit, int offset) {
            List<Album> albums = new ArrayList<>(groups.values());
            albums.sort(Comparator.comparingLong(Album::latestDateMs).reversed().thenComparing(Album::album)
                    .thenComparing(Album::relativePath));
            return PhotosLogic.page(albums, limit, offset, 100);
        }
    }

    private static <T> Page<T> page(List<T> rows, int limit, int offset, int max) {
        if (limit < 1 || limit > max) throw new IllegalArgumentException("INVALID_LIMIT");
        if (offset < 0) throw new IllegalArgumentException("INVALID_OFFSET");
        int start = Math.min(offset, rows.size()), end = (int) Math.min((long) start + limit, rows.size());
        return new Page<>(List.copyOf(rows.subList(start, end)), rows.size(), limit, offset,
                end < rows.size() ? end : null);
    }

    public static String saveAlbum(String value) {
        return value == null ? "Taku" : album(value);
    }

    public static String album(String value) {
        if (value == null) throw new IllegalArgumentException("INVALID_ALBUM");
        if (value.length() < 1 || value.length() > 64 || !value.matches("[A-Za-z0-9 \\-_\\p{IsHan}]+")
                || value.isBlank()) throw new IllegalArgumentException("INVALID_ALBUM");
        return value.trim();
    }

    /** MediaProvider permits images in Pictures/DCIM, videos in Movies/DCIM. */
    public static String albumRoot(String value, String mediaType) {
        String root = value == null ? ("video".equals(mediaType) ? "Movies" : "Pictures") : value;
        if (!List.of("Pictures", "Movies", "DCIM").contains(root)
                || "image".equals(mediaType) && root.equals("Movies")
                || "video".equals(mediaType) && root.equals("Pictures")) throw new IllegalArgumentException("INVALID_ALBUM_ROOT");
        return root;
    }

    public static String displayName(String value) {
        if (value == null) return null;
        if (value.length() < 1 || value.length() > 120 || value.isBlank() || value.startsWith(".")
                || value.contains("..") || value.contains("/") || value.contains("\\")
                || value.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT))
            throw new IllegalArgumentException("INVALID_DISPLAY_NAME");
        return value;
    }

    public static ImageFormat sniffImage(byte[] header) {
        if (starts(header, 0xff, 0xd8, 0xff)) return new ImageFormat("image/jpeg", "jpg");
        if (starts(header, 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)) return new ImageFormat("image/png", "png");
        if (starts(header, 'G', 'I', 'F', '8', '7', 'a') || starts(header, 'G', 'I', 'F', '8', '9', 'a'))
            return new ImageFormat("image/gif", "gif");
        if (starts(header, 'R', 'I', 'F', 'F') && header.length >= 16 && header[8] == 'W'
                && header[9] == 'E' && header[10] == 'B' && header[11] == 'P' && header[12] == 'V'
                && header[13] == 'P' && header[14] == '8' && (header[15] == ' ' || header[15] == 'L' || header[15] == 'X'))
            return new ImageFormat("image/webp", "webp");
        throw new IllegalArgumentException("PHOTO_UNSUPPORTED_FORMAT");
    }

    private static boolean starts(byte[] bytes, int... prefix) {
        if (bytes == null || bytes.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) if ((bytes[i] & 0xff) != prefix[i]) return false;
        return true;
    }

    private static String text(String value) { return value == null ? "" : value; }
    private PhotosLogic() {}
}

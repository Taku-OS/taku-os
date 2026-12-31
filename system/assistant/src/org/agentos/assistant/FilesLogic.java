package org.agentos.assistant;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Shared-file scope and search semantics, independent of Android and JSON. */
public final class FilesLogic {
    public static final long MAX_READ_BYTES = 32L * 1024 * 1024;
    public static final long MAX_COPY_BYTES = 64L * 1024 * 1024;
    public static final int MAX_TEXT_BYTES = 1024 * 1024;
    private static final Set<String> TEXT_EXTENSIONS = Set.of("txt", "md", "csv", "tsv", "json", "xml", "log", "yaml", "yml");

    public record FileItem(long fileId, String displayName, String relativePath, String mimeType,
            long sizeBytes, long dateAddedMs, long dateModifiedMs, boolean isTrashed, String volume, long generation) {
        public FileItem {
            displayName = text(displayName); relativePath = text(relativePath); mimeType = text(mimeType);
        }
        public String revision() { return volume + ":" + fileId + ":" + generation + ":" + (isTrashed ? 1 : 0); }
        public String collection() { return pathCollection(relativePath); }
        public String extension() { return extractExtension(displayName); }
        public long effectiveTimeMs() { return dateModifiedMs > 0 ? dateModifiedMs : dateAddedMs; }
        public boolean textReadable() { return isTextReadable(mimeType, extension()); }
    }
    public record Window(long from, long to) {}
    public record Filter(String collection, String query, String extension, String mimePrefix,
            Window window, boolean includeTrashed) {
        public Filter {
            collection = FilesLogic.collection(collection);
            query = text(query).toLowerCase(Locale.ROOT);
            extension = extension == null ? null : FilesLogic.extension(extension);
            mimePrefix = mimePrefix == null ? null : FilesLogic.mimePrefix(mimePrefix);
        }
    }
    public record Page(List<FileItem> items, int total, int limit, int offset, Integer nextOffset) {}
    public static final Comparator<FileItem> NEWEST_FIRST = Comparator.comparingLong(FileItem::effectiveTimeMs)
            .reversed().thenComparing(Comparator.comparingLong(FileItem::fileId).reversed());

    public static String collection(String value) {
        if (value == null) throw new IllegalArgumentException("INVALID_COLLECTION");
        String normalized = value.replaceAll("[\\s\\p{Z}]+", " ").trim().toLowerCase(Locale.ROOT);
        if (!Set.of("all", "downloads", "documents").contains(normalized)) throw new IllegalArgumentException("INVALID_COLLECTION");
        return normalized;
    }

    /** Validate before normalization: never silently repair traversal, empty or hidden segments. */
    public static String targetPath(String path) {
        if (path == null || path.isEmpty()) throw new IllegalArgumentException("INVALID_TARGET_PATH");
        String normalized = path.endsWith("/") ? path : path + "/";
        if (normalized.length() > 240) throw new IllegalArgumentException("INVALID_TARGET_PATH");
        String[] segments = normalized.substring(0, normalized.length() - 1).split("/", -1);
        if (segments.length > 8 || !(segments[0].equals("Download") || segments[0].equals("Documents")))
            throw new IllegalArgumentException("INVALID_TARGET_PATH");
        for (String segment : segments) if (!safeSegment(segment)) throw new IllegalArgumentException("INVALID_TARGET_PATH");
        return normalized;
    }

    public static String newName(String name) {
        if (name == null || name.length() > 200 || !safeSegment(name)) throw new IllegalArgumentException("INVALID_NEW_NAME");
        return name;
    }

    private static boolean safeSegment(String value) {
        return !value.isEmpty() && !value.isBlank() && !value.startsWith(".")
                && value.codePoints().noneMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                        || "/\\:*?\"<>|".indexOf(c) >= 0);
    }

    /** Existing rows use the same strict visible scope as mutation destinations. */
    public static String pathCollection(String path) {
        try {
            if (!targetPath(path).equals(path)) return null;
            return path.startsWith("Download/") ? "downloads" : "documents";
        } catch (IllegalArgumentException invalid) { return null; }
    }

    public static boolean inScope(FileItem row) {
        return row.fileId() > 0 && row.collection() != null && safeSegment(row.displayName())
                && row.sizeBytes() >= 0 && !(row.mimeType().isEmpty() && row.sizeBytes() == 0);
    }

    public static boolean sameDestination(FileItem row, String path, String name) {
        return folded(row.relativePath()).equals(folded(path)) && folded(row.displayName()).equals(folded(name));
    }

    static String folded(String value) {
        return java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFC).toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);
    }

    public static String extension(String value) {
        String normalized = text(value).toLowerCase(Locale.ROOT);
        if (!normalized.matches("[a-z0-9]{1,16}")) throw new IllegalArgumentException("INVALID_EXTENSION");
        return normalized;
    }

    public static String extractExtension(String name) {
        String value = text(name);
        int dot = value.lastIndexOf('.');
        if (dot <= 0 || dot == value.length() - 1) return "";
        String suffix = value.substring(dot + 1).toLowerCase(Locale.ROOT);
        return suffix.matches("[a-z0-9]{1,16}") ? suffix : "";
    }

    public static String mimePrefix(String value) {
        if (value == null || !value.matches("[a-zA-Z0-9.+/-]{1,128}")) throw new IllegalArgumentException("INVALID_MIME");
        return value.toLowerCase(Locale.ROOT);
    }

    public static boolean isTextReadable(String mimeType, String extension) {
        String mime = text(mimeType).toLowerCase(Locale.ROOT);
        return mime.startsWith("text/") || mime.equals("application/json") || mime.equals("application/xml")
                || TEXT_EXTENSIONS.contains(text(extension).toLowerCase(Locale.ROOT));
    }

    /** Null is unbounded. Explicit ranges and local-calendar presets are half-open. */
    public static Window timeWindow(String preset, Long from, Long to, ZoneId zone, long nowMs) {
        if (from != null || to != null) {
            if (preset != null || from == null || to == null || from >= to) throw new IllegalArgumentException("INVALID_TIME_RANGE");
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
        return new Window(start.atStartOfDay(zone).toInstant().toEpochMilli(), end.atStartOfDay(zone).toInstant().toEpochMilli());
    }

    public static boolean matches(FileItem row, Filter filter) {
        if (!inScope(row) || !filter.includeTrashed() && row.isTrashed()) return false;
        if (!filter.collection().equals("all") && !filter.collection().equals(row.collection())) return false;
        if (filter.extension() != null && !filter.extension().equals(row.extension())) return false;
        if (filter.mimePrefix() != null && !row.mimeType().toLowerCase(Locale.ROOT).startsWith(filter.mimePrefix())) return false;
        if (filter.window() != null && (row.effectiveTimeMs() < filter.window().from() || row.effectiveTimeMs() >= filter.window().to())) return false;
        return filter.query().isEmpty() || row.displayName().toLowerCase(Locale.ROOT).contains(filter.query())
                || row.relativePath().toLowerCase(Locale.ROOT).contains(filter.query())
                || row.mimeType().toLowerCase(Locale.ROOT).contains(filter.query());
    }

    public static Page list(List<FileItem> rows, Filter filter, int limit, int offset) {
        if (limit < 1 || limit > 50) throw new IllegalArgumentException("INVALID_LIMIT");
        if (offset < 0) throw new IllegalArgumentException("INVALID_OFFSET");
        List<FileItem> matches = new ArrayList<>();
        for (FileItem row : rows) if (matches(row, filter)) matches.add(row);
        matches.sort(NEWEST_FIRST);
        int start = Math.min(offset, matches.size()), end = (int) Math.min((long) start + limit, matches.size());
        return new Page(List.copyOf(matches.subList(start, end)), matches.size(), limit, offset, end < matches.size() ? end : null);
    }

    private static String text(String value) { return value == null ? "" : value; }
    private FilesLogic() {}
}

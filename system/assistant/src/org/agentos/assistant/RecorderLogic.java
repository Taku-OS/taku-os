package org.agentos.assistant;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Recording-library semantics, independent of Android and JSON. */
public final class RecorderLogic {
    public static final long MAX_BYTES = 64L * 1024 * 1024;
    public static final Set<String> ERRORS = Set.of("RECORDER_PERMISSION_DENIED", "MEDIA_LIBRARY_BUSY", "MEDIA_LIBRARY_TIMEOUT", "RECORDER_PROVIDER_ERROR",
            "RECORDER_ACTION_UNSUPPORTED", "RECORDER_CONFIRMATION_REQUIRED", "RECORDER_SOURCE_UNAVAILABLE", "RECORDER_UPDATE_NOT_VERIFIED",
            "RECORDER_SAVE_FAILED", "RECORDER_SAVE_PENDING", "RECORDING_CANCELLED", "CAPTURE_SILENCED", "RESOURCE_BUSY", "RECORDER_SAVE_NOT_VERIFIED", "MICROPHONE_PERMISSION_DENIED",
            "OPERATION_NOT_FOUND", "OPERATION_BUSY", "OPERATION_CANCELLED", "OPERATION_NOT_CANCELLABLE",
            "NO_ACTIVE_PLAYBACK", "RECORDER_PLAYBACK_FAILED", "RECORDING_IS_TRASHED", "INVALID_POSITION", "RECORDING_ALREADY_ACTIVE", "NO_ACTIVE_RECORDING", "RECORDING_SESSION_MISMATCH", "RECORDING_NOT_FOUND",
            "RECORDING_UNSUPPORTED", "RECORDING_UNAVAILABLE", "RECORDING_NOT_STARTED", "RECORDING_FAILED",
            "RECORDING_FINALIZE_TIMEOUT", "RECORDING_FINALIZE_FAILED", "RECORDER_SERVICE_UNAVAILABLE",
            "INVALID_RECORDING_ID", "INVALID_TITLE", "INVALID_MAX_DURATION", "INVALID_SESSION_ID", "INVALID_QUERY",
            "INVALID_ARGUMENT", "INVALID_LIMIT", "INVALID_OFFSET", "INVALID_JSON", "REQUEST_TOO_LARGE",
            "RESULT_TOO_LARGE_NARROW_QUERY");

    public record Recording(long id, String title, String displayName, String relativePath, String mimeType,
            long durationMs, long sizeBytes, long dateAddedMs, long dateModifiedMs, boolean isTrashed) {
        public Recording {
            title = text(title); displayName = text(displayName);
            relativePath = text(relativePath); mimeType = text(mimeType);
        }
    }
    public record ActiveSession(String sessionId, String title, long startedAtMs, int maxDurationSeconds) {}
    public record Page(List<Recording> items, int total, Integer nextOffset) {}

    public static boolean isRecordingPath(String relativePath) {
        if (relativePath == null) return false;
        List<String> parts = new ArrayList<>();
        for (String part : relativePath.replace('\\', '/').trim().split("/+")) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..")) {
                if (parts.isEmpty()) return false;
                parts.remove(parts.size() - 1);
            } else parts.add(part);
        }
        return !parts.isEmpty() && parts.get(0).equalsIgnoreCase("recordings");
    }

    public static String sanitizeTitle(String raw) {
        String title = text(raw).replaceAll("[\\p{Cc}\\p{Cf}/\\\\]", " ")
                .replace("..", " ").replaceAll("[\\s\\p{Z}]+", " ").trim();
        if (title.length() > 100) {
            int end = Character.isHighSurrogate(title.charAt(99)) ? 99 : 100;
            title = title.substring(0, end).trim();
        }
        return title.isEmpty() || title.equals(".") ? "Recording_" + System.currentTimeMillis() : title;
    }

    public static Page filterAndPage(List<Recording> rows, String query, boolean includeTrashed, int limit, int offset) {
        if (limit < 1 || limit > 50) throw new IllegalArgumentException("INVALID_LIMIT");
        if (offset < 0) throw new IllegalArgumentException("INVALID_OFFSET");
        String needle = text(query).toLowerCase(Locale.ROOT);
        List<Recording> matches = new ArrayList<>();
        for (Recording row : rows) {
            if (!isRecordingPath(row.relativePath()) || !includeTrashed && row.isTrashed()) continue;
            if (row.title().toLowerCase(Locale.ROOT).contains(needle)
                    || row.displayName().toLowerCase(Locale.ROOT).contains(needle)
                    || row.relativePath().toLowerCase(Locale.ROOT).contains(needle)) matches.add(row);
        }
        matches.sort(Comparator.comparingLong(Recording::dateModifiedMs).reversed()
                .thenComparing(Comparator.comparingLong(Recording::id).reversed()));
        int start = Math.min(offset, matches.size()), end = (int) Math.min((long) start + limit, matches.size());
        return new Page(List.copyOf(matches.subList(start, end)), matches.size(), end < matches.size() ? end : null);
    }
    private static String text(String value) { return value == null ? "" : value; }
    private RecorderLogic() {}
}

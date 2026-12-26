package org.agentos.assistant;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Shared Download/Documents files remain owned by MediaStore, including its system trash. */
final class FilesStore {
    interface Source {
        List<FilesLogic.FileItem> read(Long id, boolean includeTrashed);
        InputStream open(long id) throws IOException;
        int setTrashed(FilesLogic.FileItem selected, boolean trashed, Long expiresSeconds);
        default ZoneId zone() { return ZoneId.systemDefault(); }
        default long nowMs() { return System.currentTimeMillis(); }
    }

    static JSONObject call(Context context, String method, JSONObject input) throws Exception {
        return call(new Device(context.getContentResolver()), method, input);
    }

    static JSONObject call(Source source, String method, JSONObject input) throws Exception {
        try {
            return switch (method == null ? "" : method) {
                case "list" -> list(source, input);
                case "get" -> item(get(source, fileId(input), flag(input, "includeTrashed", true)));
                case "read_text" -> readText(source, input);
                case "trash", "restore" -> update(source, fileId(input), method.equals("trash"), input.opt("expectedRevision"));
                default -> throw new IllegalArgumentException("FILES_ACTION_UNSUPPORTED");
            };
        } catch (SecurityException denied) { throw new SecurityException("FILES_PERMISSION_DENIED"); }
    }

    private static JSONObject list(Source source, JSONObject input) throws Exception {
        int limit = NativeAppAccess.parseLimit(input, 20, 50), offset = NativeAppAccess.parseOffset(input);
        ZoneId zone = source.zone();
        FilesLogic.Window window = FilesLogic.timeWindow(text(input, "preset", null, 32, "INVALID_PRESET"),
                input.has("from") ? NativeAppAccess.integer(input.opt("from"), "INVALID_TIME_RANGE") : null,
                input.has("to") ? NativeAppAccess.integer(input.opt("to"), "INVALID_TIME_RANGE") : null, zone, source.nowMs());
        FilesLogic.Filter filter = new FilesLogic.Filter(text(input, "collection", "all", 32, "INVALID_COLLECTION"),
                text(input, "query", "", 256, "INVALID_QUERY"), text(input, "extension", null, 16, "INVALID_EXTENSION"),
                text(input, "mimePrefix", null, 128, "INVALID_MIME"), window, flag(input, "includeTrashed", false));
        FilesLogic.Page page = FilesLogic.list(source.read(null, filter.includeTrashed()), filter, limit, offset);
        JSONArray items = new JSONArray();
        for (FilesLogic.FileItem row : page.items()) items.put(item(row));
        return new JSONObject().put("items", items).put("total", page.total()).put("limit", limit).put("offset", offset)
                .put("nextOffset", page.nextOffset() == null ? JSONObject.NULL : page.nextOffset()).put("timezone", zone.getId());
    }

    static FilesLogic.FileItem get(Source source, long id, boolean includeTrashed) {
        for (FilesLogic.FileItem row : source.read(id, includeTrashed))
            if (row.fileId() == id && FilesLogic.inScope(row) && (includeTrashed || !row.isTrashed())) return row;
        throw new IllegalArgumentException("FILE_NOT_FOUND");
    }

    static JSONObject item(FilesLogic.FileItem row) throws Exception {
        JSONObject result = new JSONObject().put("fileId", row.fileId()).put("collection", row.collection())
                .put("displayName", row.displayName()).put("relativePath", row.relativePath()).put("mimeType", row.mimeType())
                .put("extension", row.extension()).put("sizeBytes", row.sizeBytes()).put("dateAddedMs", row.dateAddedMs())
                .put("dateModifiedMs", row.dateModifiedMs()).put("dateIso", Instant.ofEpochMilli(row.effectiveTimeMs()).toString())
                .put("isTrashed", row.isTrashed()).put("textReadable", row.textReadable()).put("revision", row.revision());
        if (!row.isTrashed()) result.put("readUri", "content://org.agentos.assistant.files/items/" + row.fileId());
        return result;
    }

    private static JSONObject readText(Source source, JSONObject input) throws Exception {
        long max = input.has("maxBytes") ? NativeAppAccess.integer(input.opt("maxBytes"), "INVALID_MAX_BYTES") : 65536;
        if (max < 1 || max > 131072) throw new IllegalArgumentException("INVALID_MAX_BYTES");
        FilesLogic.FileItem row = get(source, fileId(input), false);
        if (!row.textReadable()) throw new IllegalArgumentException("FILE_NOT_TEXT");
        if (row.sizeBytes() > FilesLogic.MAX_TEXT_BYTES) throw new IllegalArgumentException("FILE_TOO_LARGE");
        byte[] bytes;
        try (InputStream stream = source.open(row.fileId())) {
            if (stream == null) throw new FileNotFoundException();
            // Bound actual input too: stale size metadata must not admit an oversized file.
            bytes = stream.readNBytes(FilesLogic.MAX_TEXT_BYTES + 1);
        } catch (FileNotFoundException missing) { throw new IllegalArgumentException("FILE_NOT_FOUND"); }
        if (bytes.length > FilesLogic.MAX_TEXT_BYTES) throw new IllegalArgumentException("FILE_TOO_LARGE");
        if (bytes.length != row.sizeBytes() || !get(source, row.fileId(), false).equals(row))
            throw new IllegalStateException("FILE_CHANGED_DURING_READ");
        int count = Math.min(bytes.length, (int) max);
        boolean truncated = bytes.length > count;
        ByteBuffer buffer = ByteBuffer.wrap(bytes, 0, count);
        CharBuffer text = CharBuffer.allocate(count);
        // An incomplete trailing UTF-8 character is omitted only when clipping; malformed text fails.
        if (StandardCharsets.UTF_8.newDecoder().decode(buffer, text, !truncated).isError())
            throw new IllegalArgumentException("FILE_NOT_TEXT");
        text.flip();
        return new JSONObject().put("fileId", row.fileId()).put("displayName", row.displayName()).put("mimeType", row.mimeType())
                .put("sizeBytes", row.sizeBytes()).put("bytesRead", count).put("truncated", truncated).put("text", text.toString());
    }

    private static JSONObject update(Source source, long id, boolean trashed, Object expected) throws Exception {
        FilesLogic.FileItem selected = get(source, id, true);
        if (selected.isTrashed() == trashed || selected.volume() == null || selected.volume().isBlank()
                || selected.generation() < 0 || expected != null && !selected.revision().equals(expected))
            throw new IllegalStateException("FILE_CHANGED");
        int changed = source.setTrashed(selected, trashed, trashed ? source.nowMs() / 1000L + 30L * 86400L : null);
        if (changed == 0) throw new IllegalStateException("FILE_CHANGED");
        if (changed != 1) throw new IllegalStateException("FILE_UPDATE_NOT_VERIFIED");
        FilesLogic.FileItem after;
        try { after = get(source, id, true); }
        catch (IllegalArgumentException missing) { throw new IllegalStateException("FILE_UPDATE_NOT_VERIFIED"); }
        if (after.isTrashed() != trashed || !selected.volume().equals(after.volume())) throw new IllegalStateException("FILE_UPDATE_NOT_VERIFIED");
        return item(after);
    }

    static final class Device implements Source {
        private static final String[] COLUMNS = {"_id", "_display_name", "relative_path", "mime_type", "_size",
                "date_added", "date_modified", "is_trashed", "is_pending", "volume_name", "generation_modified"};
        private static final String SCOPE = "is_pending=0 AND (relative_path LIKE 'Download/%' OR relative_path LIKE 'Documents/%')"
                + " AND _size>=0 AND NOT (mime_type IS NULL AND _size=0)";
        private final ContentResolver resolver;
        Device(ContentResolver resolver) { this.resolver = resolver; }
        private static Uri collection() { return MediaStore.Files.getContentUri("external"); }

        @Override public List<FilesLogic.FileItem> read(Long id, boolean includeTrashed) {
            Bundle args = new Bundle();
            args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, SCOPE + (includeTrashed ? "" : " AND is_trashed=0")
                    + (id == null ? "" : " AND _id=?"));
            if (id != null) args.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[]{id.toString()});
            if (includeTrashed) args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
            return collect(args, includeTrashed, null, Integer.MAX_VALUE);
        }

        /** Filter in MediaStore before pagination. A file can retain a much older modification time. */
        List<FilesLogic.FileItem> additions(long from, long to, int maxRows) {
            Bundle args = new Bundle();
            args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, SCOPE
                    + " AND is_trashed=0 AND relative_path LIKE 'Download/%' AND date_added>=? AND date_added<?");
            args.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                    new String[]{Long.toString((from + 999) / 1000), Long.toString((to + 999) / 1000)});
            args.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "date_added DESC, _id DESC");
            return collect(args, false, new FilesLogic.Window(from, to), maxRows);
        }

        private List<FilesLogic.FileItem> collect(Bundle args, boolean includeTrashed, FilesLogic.Window added, int maxRows) {
            List<FilesLogic.FileItem> rows = new ArrayList<>();
            try (Cursor cursor = resolver.query(collection(), COLUMNS, args, null)) {
                if (cursor == null) throw new IllegalStateException("FILES_SOURCE_UNAVAILABLE");
                while (rows.size() < maxRows && cursor.moveToNext()) {
                    if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("OPERATION_CANCELLED");
                    if (cursor.getInt(8) != 0 || !includeTrashed && cursor.getInt(7) != 0) continue;
                    FilesLogic.FileItem row = new FilesLogic.FileItem(cursor.getLong(0), cursor.getString(1), cursor.getString(2),
                            cursor.getString(3), cursor.getLong(4), cursor.getLong(5) * 1000L, cursor.getLong(6) * 1000L, cursor.getInt(7) != 0,
                            cursor.getString(9), cursor.isNull(10) ? -1 : cursor.getLong(10));
                    if (added != null && (!"downloads".equals(row.collection()) || row.dateAddedMs() < added.from()
                            || row.dateAddedMs() >= added.to())) continue;
                    if (FilesLogic.inScope(row)) rows.add(row);
                }
            }
            return rows;
        }
        @Override public InputStream open(long id) throws IOException { return resolver.openInputStream(ContentUris.withAppendedId(collection(), id)); }
        @Override public int setTrashed(FilesLogic.FileItem selected, boolean trashed, Long expiresSeconds) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.IS_TRASHED, trashed ? 1 : 0);
            if (expiresSeconds == null) values.putNull(MediaStore.MediaColumns.DATE_EXPIRES);
            else values.put(MediaStore.MediaColumns.DATE_EXPIRES, expiresSeconds);
            // MediaProvider also applies its default trash exclusion to updates.
            Bundle args = new Bundle(); args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
            // Qualify the item by volume as well as ID. A move, edit or concurrent trash operation
            // must invalidate this write inside MediaStore, before the later readback.
            args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, SCOPE
                    + " AND volume_name=? AND _id=? AND generation_modified=? AND is_trashed=?");
            args.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[]{
                    selected.volume(), Long.toString(selected.fileId()), Long.toString(selected.generation()), selected.isTrashed() ? "1" : "0"});
            Uri item = ContentUris.withAppendedId(MediaStore.Files.getContentUri(selected.volume()), selected.fileId());
            return resolver.update(item, values, args);
        }
    }

    private static long fileId(JSONObject input) {
        long id = NativeAppAccess.integer(input.opt("fileId"), "INVALID_FILE_ID");
        if (id <= 0) throw new IllegalArgumentException("INVALID_FILE_ID");
        return id;
    }
    private static boolean flag(JSONObject input, String key, boolean fallback) { return input.has(key) ? NativeAppAccess.flag(input, key) : fallback; }
    private static String text(JSONObject input, String key, String fallback, int max, String code) {
        if (!input.has(key)) return fallback;
        if (!(input.opt(key) instanceof String text) || text.length() > max || text.indexOf('\0') >= 0) throw new IllegalArgumentException(code);
        return text;
    }
    private FilesStore() {}
}

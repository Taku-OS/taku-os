package org.agentos.assistant;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import android.webkit.MimeTypeMap;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Shared Download/Documents files remain owned by MediaStore, including its system trash. */
final class FilesStore {
    interface Source {
        List<FilesLogic.FileItem> read(Long id, boolean includeTrashed);
        InputStream open(long id) throws IOException;
        int setTrashed(FilesLogic.FileItem selected, boolean trashed, Long expiresSeconds);
        default int relocate(FilesLogic.FileItem selected, String path, String name, String mime) { throw new UnsupportedOperationException(); }
        default long insertPending(String path, String name, String mime) { throw new UnsupportedOperationException(); }
        default OutputStream output(long id) throws IOException { throw new UnsupportedOperationException(); }
        default int publish(long id) { throw new UnsupportedOperationException(); }
        default int delete(long id) { throw new UnsupportedOperationException(); }
        default String mimeType(String name) {
            String mime = java.net.URLConnection.guessContentTypeFromName(name);
            return mime == null ? "application/octet-stream" : mime;
        }
        default ZoneId zone() { return ZoneId.systemDefault(); }
        default long nowMs() { return System.currentTimeMillis(); }
    }

    private static final NativeProviderJobs COPIES = new NativeProviderJobs("FilesCopy", 2, 1);
    private static final Set<String> BUSY = new HashSet<>();

    static JSONObject dispatch(int uid, Source source, String method, JSONObject input) throws Exception {
        if ("copy".equals(method) || NativeProviderJobs.handles(method)) {
            long started = System.nanoTime();
            return COPIES.call(uid, method, input, null, true, () -> call(source, method, input, started));
        }
        return call(source, method, input);
    }

    static JSONObject call(Source source, String method, JSONObject input) throws Exception {
        return call(source, method, input, System.nanoTime());
    }

    private static JSONObject call(Source source, String method, JSONObject input, long started) throws Exception {
        try {
            return switch (method == null ? "" : method) {
                case "list" -> list(source, input);
                case "get" -> item(get(source, fileId(input), flag(input, "includeTrashed", true)));
                case "read_text" -> readText(source, input);
                case "trash", "restore" -> {
                    long id = fileId(input);
                    try (Reservation ignored = reserve(Set.of("id:" + id))) {
                        yield update(source, id, method.equals("trash"), input.opt("expectedRevision"));
                    }
                }
                case "prepare" -> prepare(source, text(input, "operation", "", 16, "FILES_ACTION_UNSUPPORTED"), input).details();
                case "rename", "move", "copy" -> relocate(source, method, input, started);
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

    private record Destination(FilesLogic.FileItem source, String path, String name, String mime,
            List<FilesLogic.FileItem> collisions, JSONObject details) {}

    private static JSONArray identity(FilesLogic.FileItem row) {
        return new JSONArray().put(row.revision()).put(row.fileId()).put(row.displayName()).put(row.relativePath()).put(row.mimeType())
                .put(row.sizeBytes()).put(row.dateAddedMs()).put(row.dateModifiedMs()).put(row.isTrashed());
    }

    private static Destination prepare(Source source, String method, JSONObject input) throws Exception {
        if (!List.of("rename", "move", "copy").contains(method)) throw new IllegalArgumentException("FILES_ACTION_UNSUPPORTED");
        FilesLogic.FileItem before = get(source, fileId(input), false);
        String path = FilesLogic.targetPath(method.equals("rename") ? before.relativePath()
                : text(input, "targetPath", null, 240, "INVALID_TARGET_PATH"));
        String name = FilesLogic.newName(text(input, "newName", method.equals("rename") ? null : before.displayName(), 200, "INVALID_NEW_NAME"));
        boolean overwrite = flag(input, "overwrite", false);
        if (method.equals("copy")) {
            if (before.sizeBytes() > FilesLogic.MAX_COPY_BYTES) throw new IllegalArgumentException("FILE_SIZE_LIMIT");
            if (FilesLogic.sameDestination(before, path, name)) throw new IllegalArgumentException("INVALID_DESTINATION");
        }
        List<FilesLogic.FileItem> collisions = new ArrayList<>();
        for (FilesLogic.FileItem row : source.read(null, false))
            if (!row.isTrashed() && row.fileId() != before.fileId() && FilesLogic.sameDestination(row, path, name)) collisions.add(row);
        collisions.sort(java.util.Comparator.comparingLong(FilesLogic.FileItem::fileId));
        if (!collisions.isEmpty() && !overwrite) throw new IllegalArgumentException("FILE_ALREADY_EXISTS");
        JSONArray targets = new JSONArray(), identities = new JSONArray();
        for (FilesLogic.FileItem row : collisions) { targets.put(item(row)); identities.put(identity(row)); }
        String state = new JSONArray().put(method).put(identity(before)).put(path).put(name).put(overwrite).put(identities).toString();
        JSONObject details = new JSONObject().put("source", item(before)).put("targetPath", path).put("newName", name)
                .put("overwrite", overwrite).put("collisions", targets).put("state", state);
        String mime = before.extension().equals(FilesLogic.extractExtension(name)) && !before.mimeType().isEmpty()
                ? before.mimeType() : source.mimeType(name);
        return new Destination(before, path, name, mime, collisions, details);
    }

    // Never hold the reservation lock across a MediaStore call or stream I/O.
    private record Reservation(Set<String> keys) implements AutoCloseable {
        @Override public void close() {
            synchronized (BUSY) { BUSY.removeAll(keys); }
        }
    }

    private static Reservation reserve(Set<String> keys) {
        synchronized (BUSY) {
            if (!java.util.Collections.disjoint(BUSY, keys)) throw new IllegalStateException("OPERATION_BUSY");
            BUSY.addAll(keys);
            return new Reservation(keys);
        }
    }

    private static JSONObject relocate(Source source, String method, JSONObject input, long started) throws Exception {
        Destination destination = prepare(source, method, input);
        if (input.has("expectedState") && (!(input.opt("expectedState") instanceof String state)
                || !state.equals(destination.details().getString("state")))) throw new IllegalStateException("FILE_CHANGED_SINCE_APPROVAL");
        FilesLogic.FileItem before = destination.source();
        Set<String> keys = new HashSet<>();
        keys.add("id:" + before.fileId());
        keys.add("path:" + FilesLogic.folded(destination.path() + destination.name()));
        for (FilesLogic.FileItem target : destination.collisions()) keys.add("id:" + target.fileId());
        try (Reservation ignored = reserve(keys)) {
            // A competing write may have completed while this operation was preparing.
            if (!prepare(source, method, input).details().getString("state").equals(destination.details().getString("state")))
                throw new IllegalStateException("FILE_CHANGED_SINCE_APPROVAL");
            boolean copy = method.equals("copy");
            if (!copy && before.relativePath().equals(destination.path()) && before.displayName().equals(destination.name()))
                return item(verify(source, before.fileId(), destination));
            for (FilesLogic.FileItem target : destination.collisions()) {
                if (copy) checkCopy(started);
                update(source, target.fileId(), true, target.revision());
            }
            if (copy) return copy(source, destination, started);
            if (source.relocate(before, destination.path(), destination.name(), destination.mime()) != 1)
                throw new IllegalStateException("FILE_UPDATE_NOT_VERIFIED");
            return item(verify(source, before.fileId(), destination));
        }
    }

    private static FilesLogic.FileItem verify(Source source, long id, Destination destination) {
        FilesLogic.FileItem after;
        try { after = get(source, id, true); }
        catch (IllegalArgumentException missing) { throw new IllegalStateException("FILE_UPDATE_NOT_VERIFIED"); }
        if (!after.relativePath().equals(destination.path()) || !after.displayName().equals(destination.name())
                || after.sizeBytes() != destination.source().sizeBytes() || after.isTrashed())
            throw new IllegalStateException("FILE_UPDATE_NOT_VERIFIED");
        return after;
    }

    private static void checkCopy(long started) throws IOException {
        NativeProviderJobs.checkCancelled();
        // Stop abandoned copies before the broker's 35 s polling deadline.
        if (System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(30)) throw new IOException("OPERATION_TIMEOUT");
    }

    private static JSONObject copy(Source source, Destination destination, long started) throws Exception {
        checkCopy(started);
        long id = source.insertPending(destination.path(), destination.name(), destination.mime());
        if (id <= 0) throw new IllegalStateException("FILE_COPY_FAILED");
        if (id == destination.source().fileId()) throw new IllegalStateException("FILE_UPDATE_NOT_VERIFIED");
        boolean verified = false;
        try {
            try (InputStream input = source.open(destination.source().fileId()); OutputStream output = source.output(id)) {
                if (input == null || output == null) throw new IOException("FILE_COPY_FAILED");
                byte[] buffer = new byte[32768];
                long total = 0;
                for (int count; (count = input.read(buffer)) != -1;) {
                    checkCopy(started);
                    total += count;
                    if (total > FilesLogic.MAX_COPY_BYTES) throw new IOException("FILE_SIZE_LIMIT");
                    if (total > destination.source().sizeBytes()) throw new IOException("FILE_CHANGED_DURING_COPY");
                    output.write(buffer, 0, count);
                }
                if (total != destination.source().sizeBytes()) throw new IOException("FILE_CHANGED_DURING_COPY");
            }
            // Close/flush can block too. Check the selection again at the publication boundary.
            checkCopy(started);
            for (FilesLogic.FileItem row : source.read(null, false))
                if (!row.isTrashed() && FilesLogic.sameDestination(row, destination.path(), destination.name()))
                    throw new IOException("FILE_CHANGED_DURING_COPY");
            if (!get(source, destination.source().fileId(), false).equals(destination.source()))
                throw new IOException("FILE_CHANGED_DURING_COPY");
            checkCopy(started);
            if (source.publish(id) != 1) throw new IllegalStateException("FILE_UPDATE_NOT_VERIFIED");
            JSONObject result = item(verify(source, id, destination)).put("sourceFileId", destination.source().fileId());
            verified = true;
            return result;
        } finally {
            if (!verified && source.delete(id) != 1) throw new IllegalStateException("FILE_COPY_CLEANUP_FAILED");
        }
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
        @Override public String mimeType(String name) {
            String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(FilesLogic.extractExtension(name));
            return mime == null ? "application/octet-stream" : mime;
        }
        private static ContentValues destination(String path, String name, String mime) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, path);
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            return values;
        }
        @Override public int relocate(FilesLogic.FileItem selected, String path, String name, String mime) {
            return updateSelected(selected, destination(path, name, mime));
        }
        @Override public long insertPending(String path, String name, String mime) {
            ContentValues values = destination(path, name, mime); values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = resolver.insert(MediaStore.Files.getContentUri("external_primary"), values);
            return uri == null ? 0 : ContentUris.parseId(uri);
        }
        @Override public OutputStream output(long id) throws IOException {
            return resolver.openOutputStream(ContentUris.withAppendedId(MediaStore.Files.getContentUri("external_primary"), id));
        }
        @Override public int publish(long id) {
            ContentValues values = new ContentValues(); values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            return resolver.update(ContentUris.withAppendedId(MediaStore.Files.getContentUri("external_primary"), id), values,
                    "is_pending=1 AND is_trashed=0", null);
        }
        @Override public int delete(long id) {
            return resolver.delete(ContentUris.withAppendedId(MediaStore.Files.getContentUri("external_primary"), id), null, null);
        }
        @Override public int setTrashed(FilesLogic.FileItem selected, boolean trashed, Long expiresSeconds) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.IS_TRASHED, trashed ? 1 : 0);
            if (expiresSeconds == null) values.putNull(MediaStore.MediaColumns.DATE_EXPIRES);
            else values.put(MediaStore.MediaColumns.DATE_EXPIRES, expiresSeconds);
            return updateSelected(selected, values);
        }
        private int updateSelected(FilesLogic.FileItem selected, ContentValues values) {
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

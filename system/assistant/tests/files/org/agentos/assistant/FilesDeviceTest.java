package org.agentos.assistant;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.provider.MediaStore;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.json.JSONObject;

/** Exercise the actual Android adapter's SQL, projection, seconds conversion and trash flags. */
public final class FilesDeviceTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private static final class Resolver extends ContentResolver {
        final List<Object[]> rows = new ArrayList<>();
        boolean denied, unavailable, moveOnUpdate, appendExtension;
        int deleted;
        int closed;
        ContentValues update;
        @Override public Cursor query(Uri uri, String[] columns, Bundle args, CancellationSignal signal) {
            check(uri.toString().equals("content://media/external/file"), "Files external collection only");
            check(Set.copyOf(Arrays.asList(columns)).equals(Set.of("_id", "_display_name", "relative_path", "mime_type", "_size", "date_added", "date_modified", "is_trashed", "is_pending", "volume_name", "generation_modified")), "Only public columns");
            if (denied) throw new SecurityException("private path");
            if (unavailable) return null;
            String sql = args.getString(QUERY_ARG_SQL_SELECTION);
            check(sql.contains("is_pending=0") && sql.contains("relative_path LIKE 'Download/%'") && sql.contains("relative_path LIKE 'Documents/%'"), "Published and folder restrictions in SQL");
            check(sql.contains("_size>=0") && sql.contains("NOT (mime_type IS NULL AND _size=0)"), "No directories in SQL");
            String[] parameters = args.getStringArray(QUERY_ARG_SQL_SELECTION_ARGS);
            List<Object[]> found = rows.stream().filter(row -> ((int) row[7] == 0 || args.getInt(MediaStore.QUERY_ARG_MATCH_TRASHED) == MediaStore.MATCH_INCLUDE)
                    && (sql.contains("date_added>=?") || parameters == null || ((long) row[0]) == Long.parseLong(parameters[0]))).toList();
            int[] at = {-1};
            return (Cursor) Proxy.newProxyInstance(Cursor.class.getClassLoader(), new Class<?>[]{Cursor.class}, (proxy, method, values) -> switch (method.getName()) {
                case "moveToNext" -> ++at[0] < found.size();
                case "getString" -> found.get(at[0])[(int) values[0]];
                case "isNull" -> found.get(at[0])[(int) values[0]] == null;
                case "getLong" -> ((Number) found.get(at[0])[(int) values[0]]).longValue();
                case "getInt" -> ((Number) found.get(at[0])[(int) values[0]]).intValue();
                case "close" -> { closed++; yield null; }
                default -> throw new AssertionError(method.getName());
            });
        }
        @Override public int update(Uri uri, ContentValues values, Bundle args) {
            check(uri.toString().equals("content://media/external_primary/file/1"), "Update by volume and ID");
            check(args.getInt(MediaStore.QUERY_ARG_MATCH_TRASHED) == MediaStore.MATCH_INCLUDE, "Restore update also matches trash");
            check(args.getString(QUERY_ARG_SQL_SELECTION).contains("volume_name=? AND _id=? AND generation_modified=? AND is_trashed=?"),
                    "The selected volume, ID, generation and prior trash state guard the write");
            String[] expected = args.getStringArray(QUERY_ARG_SQL_SELECTION_ARGS);
            for (Object[] row : rows) if (((long) row[0]) == ContentUris.parseId(uri)) {
                if (moveOnUpdate) {
                    row[2] = "Documents/Changed/";
                    row[10] = (long) row[10] + 1;
                }
                if (!Arrays.equals(expected, new String[]{(String)row[9], row[0].toString(), row[10].toString(), row[7].toString()})) return 0;
                update = values;
                if (values.containsKey("is_trashed")) row[7] = values.get("is_trashed");
                else {
                    row[1] = values.get("_display_name");
                    row[2] = values.get("relative_path");
                    row[3] = values.get("mime_type");
                }
                row[10] = (long) row[10] + 1;
                return 1;
            }
            return 0;
        }
        @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
            check("is_pending=1 AND is_trashed=0".equals(selection) && args == null, "Only publish our pending row");
            check(uri.toString().startsWith("content://media/external/file/") || uri.toString().startsWith("content://media/external_primary/file/"), "MediaStore owns all writes");
            update = values;
            for (Object[] row : rows) if (((long) row[0]) == ContentUris.parseId(uri)) {
                if (values.containsKey("_display_name")) row[1] = values.get("_display_name");
                if (values.containsKey("relative_path")) row[2] = values.get("relative_path");
                if (values.containsKey("mime_type")) row[3] = values.get("mime_type");
                if (values.containsKey("is_pending")) row[8] = values.get("is_pending");
                if (appendExtension) row[1] = row[1] + ".csv";
            }
            return 1;
        }
        @Override public Uri insert(Uri uri, ContentValues values) {
            check(uri.toString().equals("content://media/external_primary/file"), "Pending copy uses writable Files primary collection");
            check(values.get("is_pending").equals(1), "Pending before streaming");
            add(100, (String) values.get("_display_name"), (String) values.get("relative_path"), (String) values.get("mime_type"), 0, 0, 1);
            return ContentUris.withAppendedId(uri, 100);
        }
        @Override public java.io.OutputStream openOutputStream(Uri uri) {
            check(uri.toString().equals("content://media/external_primary/file/100"), "Copy writes through its inserted MediaStore URI");
            return new java.io.ByteArrayOutputStream() {
                @Override public void close() { for (Object[] row : rows) if (row[0].equals(100L)) row[4] = (long) size(); }
            };
        }
        @Override public int delete(Uri uri, String selection, String[] args) {
            check(uri.toString().equals("content://media/external_primary/file/100"), "Cleanup only the inserted row");
            deleted++; rows.removeIf(row -> row[0].equals(100L)); return 1;
        }
        @Override public InputStream openInputStream(Uri uri) {
            check(uri.toString().equals("content://media/external/file/1"), "Bytes from MediaStore by ID");
            return new ByteArrayInputStream(new byte[]{65});
        }
        void add(long id, String name, String path, String mime, long size, int trash, int pending) {
            rows.add(new Object[]{id, name, path, mime, size, 123L, 456L, trash, pending, "external_primary", 100L});
        }
    }

    public static void main(String[] args) throws Exception {
        Resolver resolver = new Resolver(); var device = new FilesStore.Device(resolver);
        resolver.add(1, "Note.txt", "Download/", "text/plain", 1, 0, 0);
        resolver.add(2, "Book.pdf", "Documents/", "application/pdf", 20, 1, 0);
        resolver.add(3, "Pending.txt", "Download/", "text/plain", 10, 0, 1);
        resolver.add(4, "Private.txt", "Android/data/", "text/plain", 10, 0, 0);
        resolver.add(5, "Directory", "Download/", null, 0, 0, 0);
        resolver.add(6, "Secret.txt", "Download/.hidden/", "text/plain", 10, 0, 0);
        var downloads = device.additions(122_001, 123_001, 50);
        check(downloads.size() == 1 && downloads.get(0).fileId() == 1, "Added window ignores modification date and excludes hidden, trashed and pending rows");
        check(device.additions(1, 123_000, 50).isEmpty() && device.additions(123_001, 500_000, 50).isEmpty(), "Half-open additions window");
        JSONObject result = FilesStore.call(device, "list", new JSONObject());
        check(result.getInt("total") == 1, "Defensive scope/pending/directory exclusion even if cursor ignores SQL");
        var item = result.getJSONArray("items").getJSONObject(0);
        check(item.getLong("dateAddedMs") == 123000 && item.getLong("dateModifiedMs") == 456000, "MediaStore seconds converted to milliseconds");
        check(FilesStore.call(device, "get", new JSONObject().put("fileId", 2)).getBoolean("isTrashed"), "Get finds implicitly excluded trash");
        check(FilesStore.call(device, "read_text", new JSONObject().put("fileId", 1)).getString("text").equals("A"), "Production byte adapter");
        check(FilesStore.call(device, "trash", new JSONObject().put("fileId", 1)).getBoolean("isTrashed"), "Trash readback requires MATCH_INCLUDE");
        long expiry = ((Number) resolver.update.get("date_expires")).longValue();
        check(Math.abs(expiry - System.currentTimeMillis() / 1000 - 30L * 86400) < 5, "Exact 30-day expiry");
        check(!FilesStore.call(device, "restore", new JSONObject().put("fileId", 1)).getBoolean("isTrashed"), "Restore finds and updates trash");
        check(resolver.update.containsKey("date_expires") && resolver.update.get("date_expires") == null, "Restore explicitly clears expiry");
        JSONObject approval = new JSONObject().put("fileId", 1).put("expectedRevision", item.getString("revision"));
        resolver.update = null;
        try { FilesStore.call(device, "trash", approval); throw new AssertionError("Expected stale approval"); }
        catch (IllegalStateException expected) { check("FILE_CHANGED".equals(expected.getMessage()), "Trash and restore invalidate the earlier approval"); }
        resolver.moveOnUpdate = true;
        for (String action : List.of("trash", "restore")) {
            resolver.rows.get(0)[7] = action.equals("trash") ? 0 : 1;
            approval.put("expectedRevision", FilesStore.call(device, "get", new JSONObject().put("fileId", 1)).getString("revision"));
            try { FilesStore.call(device, action, approval); throw new AssertionError("Expected concurrent move conflict"); }
            catch (IllegalStateException expected) { check("FILE_CHANGED".equals(expected.getMessage()), "Move during " + action + " aborts the conditional update"); }
            check(resolver.update == null, "No write to moved item");
        }
        check(resolver.closed >= 8, "Cursors closed after reads");
        resolver.rows.get(0)[7] = 0;
        resolver.rows.get(0)[2] = "Download/";
        try { FilesStore.call(device, "rename", new JSONObject().put("fileId", 1).put("newName", "stale.csv")); throw new AssertionError("Expected concurrent rename conflict"); }
        catch (IllegalStateException expected) { check("FILE_UPDATE_NOT_VERIFIED".equals(expected.getMessage()) && resolver.update == null, "Rename respects the selected generation"); }
        resolver.moveOnUpdate = false;
        resolver.rows.get(0)[2] = "Download/";
        JSONObject renamed = FilesStore.call(device, "rename", new JSONObject().put("fileId", 1).put("newName", "Renamed.csv"));
        check(renamed.getString("displayName").equals("Renamed.csv") && resolver.update.get("mime_type").equals("text/csv"), "Extension change updates MIME for MediaProvider");
        JSONObject moved = FilesStore.call(device, "move", new JSONObject().put("fileId", 1).put("targetPath", "Documents/Work"));
        check(moved.getString("relativePath").equals("Documents/Work/") && moved.getString("displayName").equals("Renamed.csv"), "Move normalizes folder and defaults name");
        JSONObject copied = FilesStore.call(device, "copy", new JSONObject().put("fileId", 1).put("targetPath", "Download/Archive/"));
        check(copied.getLong("fileId") == 100 && copied.getLong("sourceFileId") == 1 && copied.getLong("sizeBytes") == 1, "Real adapter copy verifies authoritative row");
        resolver.rows.removeIf(row -> row[0].equals(100L)); resolver.appendExtension = true;
        try { FilesStore.call(device, "copy", new JSONObject().put("fileId", 1).put("targetPath", "Download/Archive/")); throw new AssertionError("Expected verification failure"); }
        catch (IllegalStateException expected) { check(expected.getMessage().equals("FILE_UPDATE_NOT_VERIFIED") && resolver.deleted == 1, "MediaProvider extension mismatch removes published copy"); }
        resolver.appendExtension = false;
        resolver.denied = true;
        try { FilesStore.call(device, "list", new JSONObject()); throw new AssertionError("Expected denial"); }
        catch (SecurityException expected) { check(expected.getMessage().equals("FILES_PERMISSION_DENIED"), "Permission failure sanitized"); }
        resolver.denied = false; resolver.unavailable = true;
        try { FilesStore.call(device, "list", new JSONObject()); throw new AssertionError("Expected missing cursor"); }
        catch (IllegalStateException expected) { check(expected.getMessage().equals("FILES_SOURCE_UNAVAILABLE"), "Unavailable source is not empty data"); }
        System.out.println("FilesDeviceTest: " + checks + " checks passed (Android resolver double; no device actions)");
    }
}

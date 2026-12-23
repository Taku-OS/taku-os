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
        boolean denied, unavailable;
        int closed;
        ContentValues update;
        @Override public Cursor query(Uri uri, String[] columns, Bundle args, CancellationSignal signal) {
            check(uri.toString().equals("content://media/external/file"), "Files external collection only");
            check(Set.copyOf(Arrays.asList(columns)).equals(Set.of("_id", "_display_name", "relative_path", "mime_type", "_size", "date_added", "date_modified", "is_trashed", "is_pending")), "Only public columns");
            if (denied) throw new SecurityException("private path");
            if (unavailable) return null;
            String sql = args.getString(QUERY_ARG_SQL_SELECTION);
            check(sql.contains("is_pending=0") && sql.contains("relative_path LIKE 'Download/%'") && sql.contains("relative_path LIKE 'Documents/%'"), "Published and folder restrictions in SQL");
            check(sql.contains("_size>=0") && sql.contains("NOT (mime_type IS NULL AND _size=0)"), "No directories in SQL");
            String[] parameters = args.getStringArray(QUERY_ARG_SQL_SELECTION_ARGS);
            List<Object[]> found = rows.stream().filter(row -> ((int) row[7] == 0 || args.getInt(MediaStore.QUERY_ARG_MATCH_TRASHED) == MediaStore.MATCH_INCLUDE)
                    && (parameters == null || ((long) row[0]) == Long.parseLong(parameters[0]))).toList();
            int[] at = {-1};
            return (Cursor) Proxy.newProxyInstance(Cursor.class.getClassLoader(), new Class<?>[]{Cursor.class}, (proxy, method, values) -> switch (method.getName()) {
                case "moveToNext" -> ++at[0] < found.size();
                case "getString" -> found.get(at[0])[(int) values[0]];
                case "getLong" -> ((Number) found.get(at[0])[(int) values[0]]).longValue();
                case "getInt" -> ((Number) found.get(at[0])[(int) values[0]]).intValue();
                case "close" -> { closed++; yield null; }
                default -> throw new AssertionError(method.getName());
            });
        }
        @Override public int update(Uri uri, ContentValues values, Bundle args) {
            check(uri.toString().equals("content://media/external/file/1"), "Update by ID only");
            check(args.getInt(MediaStore.QUERY_ARG_MATCH_TRASHED) == MediaStore.MATCH_INCLUDE, "Restore update also matches trash");
            update = values;
            for (Object[] row : rows) if (((long) row[0]) == ContentUris.parseId(uri)) row[7] = values.get("is_trashed");
            return 1;
        }
        @Override public InputStream openInputStream(Uri uri) {
            check(uri.toString().equals("content://media/external/file/1"), "Bytes from MediaStore by ID");
            return new ByteArrayInputStream(new byte[]{65});
        }
        void add(long id, String name, String path, String mime, long size, int trash, int pending) {
            rows.add(new Object[]{id, name, path, mime, size, 123L, 456L, trash, pending});
        }
    }

    public static void main(String[] args) throws Exception {
        Resolver resolver = new Resolver(); var device = new FilesStore.Device(resolver);
        resolver.add(1, "Note.txt", "download/", "text/plain", 1, 0, 0);
        resolver.add(2, "Book.pdf", "Documents/", "application/pdf", 20, 1, 0);
        resolver.add(3, "Pending.txt", "Download/", "text/plain", 10, 0, 1);
        resolver.add(4, "Private.txt", "Android/data/", "text/plain", 10, 0, 0);
        resolver.add(5, "Directory", "Download/", null, 0, 0, 0);
        resolver.add(6, "Secret.txt", "Download/.hidden/", "text/plain", 10, 0, 0);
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
        check(resolver.closed >= 8, "Cursors closed after reads");
        resolver.denied = true;
        try { FilesStore.call(device, "list", new JSONObject()); throw new AssertionError("Expected denial"); }
        catch (SecurityException expected) { check(expected.getMessage().equals("FILES_PERMISSION_DENIED"), "Permission failure sanitized"); }
        resolver.denied = false; resolver.unavailable = true;
        try { FilesStore.call(device, "list", new JSONObject()); throw new AssertionError("Expected missing cursor"); }
        catch (IllegalStateException expected) { check(expected.getMessage().equals("FILES_SOURCE_UNAVAILABLE"), "Unavailable source is not empty data"); }
        System.out.println("FilesDeviceTest: " + checks + " checks passed (Android resolver double; no device actions)");
    }
}

package org.agentos.assistant;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.provider.MediaStore;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.json.JSONObject;

/** Exercise the production store against a narrow MediaProvider boundary, without a device. */
public final class PhotosStoreTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Action { void run() throws Exception; }
    private static void fails(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (IllegalArgumentException | IllegalStateException | SecurityException | IOException expected) {
            check(code.equals(expected.getMessage()), expected.toString());
        }
    }

    private static final class Resolver extends ContentResolver {
        final List<Object[]> images = new ArrayList<>(), videos = new ArrayList<>();
        final List<Bundle> queries = new ArrayList<>();
        ContentValues lastUpdate;
        Uri lastUri;
        boolean denied, nullCursor, ignoreWrite;
        int updated = 1, closed;
        boolean nullInsert, nullOutput, failOutput, incorrectSize;
        int deletes;
        byte[] savedBytes;

        @Override public Cursor query(Uri uri, String[] columns, Bundle args, CancellationSignal signal) {
            if (denied) throw new SecurityException("sensitive filename must not escape");
            if (nullCursor) return null;
            queries.add(args);
            Set<String> allowed = Set.of("_id", "_display_name", "datetaken", "date_added", "relative_path", "mime_type",
                    "_size", "bucket_display_name", "width", "height", "duration", "is_favorite", "is_trashed", "is_pending");
            for (String column : columns) check(allowed.contains(column), "Public projection only: " + column);
            boolean video = uri.toString().contains("/video/");
            check(video == List.of(columns).contains("duration"), "Duration only for Video collection");
            String selection = args.getString(QUERY_ARG_SQL_SELECTION);
            check(selection.contains("is_pending=0"), "Published items only");
            String[] parameters = args.getStringArray(QUERY_ARG_SQL_SELECTION_ARGS);
            List<Object[]> rows = new ArrayList<>();
            for (Object[] row : video ? videos : images) {
                // Emulate MediaProvider's implicit trash filter even when SQL asks for trash.
                if ((int) row[11] == 1 && args.getInt(MediaStore.QUERY_ARG_MATCH_TRASHED) != MediaStore.MATCH_INCLUDE) continue;
                if ((int) row[12] != 0) continue;
                if (selection.contains("is_trashed=0") && (int) row[11] != 0) continue;
                if (parameters != null && ((Number) row[0]).longValue() != Long.parseLong(parameters[0])) continue;
                rows.add(row);
            }
            int[] at = {-1};
            return (Cursor) Proxy.newProxyInstance(Cursor.class.getClassLoader(), new Class<?>[]{Cursor.class}, (proxy, method, values) -> switch (method.getName()) {
                case "moveToNext" -> ++at[0] < rows.size();
                case "getString" -> rows.get(at[0])[(int) values[0]];
                case "getLong" -> ((Number) rows.get(at[0])[(int) values[0]]).longValue();
                case "getInt" -> ((Number) rows.get(at[0])[(int) values[0]]).intValue();
                case "close" -> { closed++; yield null; }
                default -> throw new AssertionError("Unexpected cursor method " + method.getName());
            });
        }

        @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
            if (denied) throw new SecurityException("private data");
            check(selection == null && args == null, "Item-scoped update");
            lastUpdate = values; lastUri = uri;
            if (!ignoreWrite && updated == 1) {
                for (Object[] row : uri.toString().contains("/video/") ? videos : images) {
                    if (((Number) row[0]).longValue() != ContentUris.parseId(uri)) continue;
                    if (values.containsKey("is_favorite")) row[10] = values.get("is_favorite");
                    if (values.containsKey("is_trashed")) row[11] = values.get("is_trashed");
                    if (values.containsKey("is_pending")) row[12] = values.get("is_pending");
                }
            }
            return updated;
        }

        @Override public Uri insert(Uri uri, ContentValues values) {
            if (nullInsert) return null;
            check(uri.toString().endsWith("/images/media"), "Save into Images");
            check(values.get("is_pending").equals(1), "Save starts pending");
            Object[] row = row(100, false, 0, 1);
            row[1] = values.get("_display_name"); row[2] = "Taku";
            row[3] = values.get("relative_path") + "/"; row[4] = values.get("mime_type");
            images.add(row);
            return ContentUris.withAppendedId(uri, 100);
        }

        @Override public OutputStream openOutputStream(Uri uri) {
            if (nullOutput) return null;
            check(images.stream().anyMatch(row -> row[0].equals(100L) && row[12].equals(1)), "Byte copy only while pending");
            return new ByteArrayOutputStream() {
                @Override public void close() throws IOException {
                    savedBytes = toByteArray();
                    if (failOutput) throw new IOException("SIMULATED_OUTPUT_FAILURE");
                    for (Object[] row : images) if (row[0].equals(100L)) row[5] = (long) savedBytes.length + (incorrectSize ? 1 : 0);
                }
            };
        }

        @Override public int delete(Uri uri, String selection, String[] args) {
            check(ContentUris.parseId(uri) == 100, "Cleanup deletes only this save, never existing media");
            deletes++;
            images.removeIf(row -> row[0].equals(100L));
            return 1;
        }
    }

    private static Object[] row(long id, boolean video, int trash, int pending) {
        return new Object[]{id, "Trip.jpg", "Camera", "DCIM/Camera/", video ? "video/mp4" : "image/jpeg", 123L,
                100, 200, 0L, 100L, 0, trash, pending, 3000L};
    }
    private static JSONObject call(Resolver resolver, String method, JSONObject input) throws Exception {
        return PhotosStore.call(new Context(resolver), method, input);
    }

    public static void main(String[] args) throws Exception {
        Resolver resolver = new Resolver();
        resolver.images.add(row(1, false, 0, 0)); resolver.images.add(row(2, false, 1, 0));
        resolver.images.add(row(3, false, 0, 1)); resolver.videos.add(row(4, true, 0, 0));
        JSONObject list = call(resolver, "media/list", new JSONObject());
        check(list.getInt("total") == 2 && list.getInt("limit") == 20 && list.getJSONArray("items").getJSONObject(0).getLong("mediaId") == 4, "Both collections, pending/trash excluded, default pagination");
        check(call(resolver, "media/list", new JSONObject().put("includeTrashed", true)).getInt("total") == 3, "Trash explicitly included");
        check(call(resolver, "albums/list", new JSONObject()).getJSONArray("items").getJSONObject(0).getInt("totalCount") == 2, "Album aggregation uses published non-trash rows");
        JSONObject id = new JSONObject().put("mediaId", 2);
        check(call(resolver, "media/get", id).getBoolean("isTrashed"), "Get includes trash by default");
        fails("PHOTO_NOT_FOUND", () -> call(resolver, "media/get", new JSONObject(id.toString()).put("includeTrashed", false)));
        fails("PHOTO_NOT_FOUND", () -> call(resolver, "media/get", new JSONObject().put("mediaId", 3)));
        resolver.videos.add(row(1, true, 0, 0));
        fails("PHOTO_AMBIGUOUS_ID", () -> call(resolver, "media/get", new JSONObject().put("mediaId", 1)));
        check(call(resolver, "media/get", new JSONObject().put("mediaId", 1).put("mediaType", "video")).getString("mediaType").equals("video"), "Type disambiguation");
        fails("INVALID_MEDIA_TYPE", () -> call(resolver, "media/get", new JSONObject().put("mediaId", 1).put("mediaType", "all")));
        for (Object invalid : new Object[]{0, -1, "1", 1.5, JSONObject.NULL})
            fails("INVALID_MEDIA_ID", () -> call(resolver, "media/get", new JSONObject().put("mediaId", invalid)));

        JSONObject target = new JSONObject().put("mediaId", 4).put("mediaType", "video");
        check(call(resolver, "media/favorite", new JSONObject(target.toString()).put("favorite", true)).getBoolean("isFavorite"), "Favorite verified");
        check(resolver.lastUri.toString().endsWith("/video/media/4"), "Correct video update URI");
        fails("INVALID_ARGUMENT", () -> call(resolver, "media/favorite", target));
        fails("INVALID_ARGUMENT", () -> call(resolver, "media/favorite", new JSONObject(target.toString()).put("favorite", "true")));
        check(call(resolver, "media/trash", target).getBoolean("isTrashed"), "Trash verified through MATCH_INCLUDE");
        long expiry = (long) resolver.lastUpdate.get("date_expires");
        check(Math.abs(expiry - System.currentTimeMillis() / 1000L - 30L * 86400L) < 3, "30 day expiry");
        fails("PHOTO_NOT_FOUND", () -> call(resolver, "media/favorite", new JSONObject(target.toString()).put("favorite", false)));
        check(!call(resolver, "media/restore", target).getBoolean("isTrashed"), "Restore finds trash then verifies published row");
        check(resolver.lastUpdate.containsKey("date_expires") && resolver.lastUpdate.get("date_expires") == null, "Restore clears expiry");
        check(!call(resolver, "media/restore", target).getBoolean("isTrashed"), "Restore idempotent");
        resolver.ignoreWrite = true;
        fails("PHOTO_UPDATE_NOT_VERIFIED", () -> call(resolver, "media/trash", target));
        resolver.ignoreWrite = false; resolver.updated = 0;
        fails("PHOTO_UPDATE_NOT_VERIFIED", () -> call(resolver, "media/trash", target));
        resolver.updated = 1;
        for (JSONObject invalid : List.of(new JSONObject().put("includeTrashed", 1), new JSONObject().put("favoriteOnly", "true")))
            fails("INVALID_ARGUMENT", () -> call(resolver, "media/list", invalid));
        fails("INVALID_TIME_RANGE", () -> call(resolver, "media/list", new JSONObject().put("from", 1)));
        fails("INVALID_PRESET", () -> call(resolver, "media/list", new JSONObject().put("preset", JSONObject.NULL)));
        fails("INVALID_LIMIT", () -> call(resolver, "media/list", new JSONObject().put("limit", 100)));
        fails("PHOTO_ACTION_UNSUPPORTED", () -> call(resolver, "media/delete", target));
        check(resolver.closed == resolver.queries.size(), "All query cursors close");
        resolver.nullCursor = true;
        fails("PHOTO_SOURCE_UNAVAILABLE", () -> call(resolver, "media/list", new JSONObject()));
        resolver.nullCursor = false; resolver.denied = true;
        fails("PHOTO_PERMISSION_DENIED", () -> call(resolver, "media/list", new JSONObject()));
        fails("PHOTO_PERMISSION_DENIED", () -> call(resolver, "media/trash", target));
        saveChecks(Path.of(args[0]).toRealPath());
        System.out.println("PhotosStoreTest: " + checks + " checks passed (MediaStore boundary double)");
    }

    private static void saveChecks(Path temp) throws Exception {
        Path root = Files.createDirectories(temp.resolve("store-save"));
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10};
        Path path = Files.write(root.resolve("image.txt"), png);
        Resolver success = new Resolver();
        try (PhotosSource source = PhotosSource.openWithin(path.toString(), List.of(root))) {
            JSONObject saved = PhotosStore.publish(success, source, "Taku", null);
            check(saved.getString("displayName").endsWith(".png") && saved.getString("mimeType").equals("image/png"), "Generated filename and MIME from magic");
            check(saved.getString("relativePath").equals("Pictures/Taku/") && saved.getLong("sizeBytes") == png.length, "Published library record verified");
            check(java.util.Arrays.equals(success.savedBytes, png) && success.deletes == 0, "Bytes persisted; successful save retained");
        }
        String[] errors = {"PHOTO_SAVE_FAILED", "PHOTO_SAVE_FAILED", "SIMULATED_OUTPUT_FAILURE", "PHOTO_SAVE_NOT_VERIFIED", "PHOTO_SAVE_NOT_VERIFIED", "PHOTO_NOT_FOUND"};
        for (int scenario = 0; scenario < errors.length; scenario++) {
            Resolver failure = new Resolver();
            failure.images.add(row(7, false, 0, 0));
            failure.nullInsert = scenario == 0;
            failure.nullOutput = scenario == 1;
            failure.failOutput = scenario == 2;
            failure.updated = scenario == 3 ? 0 : 1;
            failure.incorrectSize = scenario == 4;
            failure.ignoreWrite = scenario == 5;
            String error = errors[scenario];
            try (PhotosSource source = PhotosSource.openWithin(path.toString(), List.of(root))) {
                fails(error, () -> PhotosStore.publish(failure, source, "Taku", "custom.png"));
            }
            check(failure.deletes == (scenario == 0 ? 0 : 1) && failure.images.size() == 1 && failure.images.get(0)[0].equals(7L), "Failed save cleans only its new row: " + scenario);
        }
    }
}

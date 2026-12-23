package org.agentos.assistant;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.Log;
import java.io.OutputStream;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/** Published local media, read and mutated only in the authoritative Android MediaStore. */
final class PhotosStore {
    private static final String[] IMAGE_COLUMNS = {"_id", "_display_name", "bucket_display_name", "relative_path",
            "mime_type", "_size", "width", "height", "datetaken", "date_added", "is_favorite", "is_trashed", "is_pending"};
    private static final String[] VIDEO_COLUMNS;
    static {
        VIDEO_COLUMNS = java.util.Arrays.copyOf(IMAGE_COLUMNS, IMAGE_COLUMNS.length + 1);
        VIDEO_COLUMNS[IMAGE_COLUMNS.length] = "duration";
    }

    static JSONObject call(Context context, String method, JSONObject input) throws Exception {
        ContentResolver resolver = context.getContentResolver();
        try {
            return switch (method == null ? "" : method) {
                case "media/list" -> list(resolver, input);
                case "media/get" -> item(get(resolver, mediaId(input), itemType(input), flag(input, "includeTrashed", true)));
                case "albums/list" -> albums(resolver, input);
                case "media/favorite", "media/trash", "media/restore" -> update(resolver, method, input);
                case "media/save" -> save(resolver, input);
                default -> throw new IllegalArgumentException("PHOTO_ACTION_UNSUPPORTED");
            };
        } catch (SecurityException denied) { throw new SecurityException("PHOTO_PERMISSION_DENIED"); }
    }

    private static JSONObject list(ContentResolver resolver, JSONObject input) throws Exception {
        String type = PhotosLogic.mediaType(text(input, "mediaType", "all", 32, "INVALID_MEDIA_TYPE"));
        int limit = NativeAppAccess.parseLimit(input, 20, 50), offset = NativeAppAccess.parseOffset(input);
        ZoneId zone = ZoneId.systemDefault();
        PhotosLogic.Window window = PhotosLogic.timeWindow(text(input, "preset", null, 32, "INVALID_PRESET"),
                input.has("from") ? NativeAppAccess.integer(input.opt("from"), "INVALID_TIME_RANGE") : null,
                input.has("to") ? NativeAppAccess.integer(input.opt("to"), "INVALID_TIME_RANGE") : null, zone, System.currentTimeMillis());
        PhotosLogic.Filter filter = new PhotosLogic.Filter(type, text(input, "album", null, 255, "INVALID_ALBUM"),
                text(input, "query", "", 256, "INVALID_QUERY"), window,
                flag(input, "favoriteOnly", false), flag(input, "includeTrashed", false));
        PhotosLogic.Page<PhotosLogic.Media> page = PhotosLogic.list(read(resolver, type, null, filter.includeTrashed()), filter, limit, offset);
        JSONArray items = new JSONArray();
        for (PhotosLogic.Media row : page.items()) items.put(item(row));
        return page(items, page).put("timezone", zone.getId());
    }

    private static JSONObject albums(ContentResolver resolver, JSONObject input) throws Exception {
        String type = PhotosLogic.mediaType(text(input, "mediaType", "all", 32, "INVALID_MEDIA_TYPE"));
        int limit = NativeAppAccess.parseLimit(input, 50, 100), offset = NativeAppAccess.parseOffset(input);
        PhotosLogic.Page<PhotosLogic.Album> page = PhotosLogic.albums(read(resolver, type, null, false), type, limit, offset);
        JSONArray items = new JSONArray();
        for (PhotosLogic.Album album : page.items()) items.put(new JSONObject().put("album", album.album())
                .put("relativePath", album.relativePath()).put("imageCount", album.imageCount()).put("videoCount", album.videoCount())
                .put("totalCount", album.totalCount()).put("latestDateMs", album.latestDateMs()));
        return page(items, page);
    }

    private static JSONObject page(JSONArray items, PhotosLogic.Page<?> page) throws Exception {
        return new JSONObject().put("items", items).put("total", page.total()).put("limit", page.limit()).put("offset", page.offset())
                .put("nextOffset", page.nextOffset() == null ? JSONObject.NULL : page.nextOffset());
    }

    private static List<PhotosLogic.Media> read(ContentResolver resolver, String type, Long id, boolean includeTrashed) {
        List<PhotosLogic.Media> rows = new ArrayList<>();
        for (String kind : type.equals("all") ? List.of("image", "video") : List.of(type)) {
            Bundle args = new Bundle();
            String selection = "is_pending=0" + (includeTrashed ? "" : " AND is_trashed=0") + (id == null ? "" : " AND _id=?");
            args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection);
            if (id != null) args.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[]{Long.toString(id)});
            // SQL alone cannot expose trash: MediaProvider otherwise adds its own exclusion.
            if (includeTrashed) args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
            boolean video = kind.equals("video");
            try (Cursor cursor = resolver.query(collection(kind), video ? VIDEO_COLUMNS : IMAGE_COLUMNS, args, null)) {
                if (cursor == null) throw new IllegalStateException("PHOTO_SOURCE_UNAVAILABLE");
                while (cursor.moveToNext()) {
                    if (cursor.getInt(12) != 0 || !includeTrashed && cursor.getInt(11) != 0) continue;
                    rows.add(new PhotosLogic.Media(cursor.getLong(0), kind, cursor.getString(1), cursor.getString(2),
                            cursor.getString(3), cursor.getString(4), cursor.getLong(5), cursor.getInt(6), cursor.getInt(7),
                            video ? cursor.getLong(13) : 0, cursor.getLong(8), cursor.getLong(9),
                            cursor.getInt(10) != 0, cursor.getInt(11) != 0));
                }
            }
        }
        return rows;
    }

    private static PhotosLogic.Media get(ContentResolver resolver, long id, String type, boolean includeTrashed) {
        List<PhotosLogic.Media> found = read(resolver, type, id, includeTrashed);
        if (found.isEmpty()) throw new IllegalArgumentException("PHOTO_NOT_FOUND");
        if (found.size() != 1) throw new IllegalArgumentException("PHOTO_AMBIGUOUS_ID");
        return found.get(0);
    }

    static JSONObject item(PhotosLogic.Media row) throws Exception {
        JSONObject result = new JSONObject().put("mediaId", row.mediaId()).put("mediaType", row.mediaType())
                .put("displayName", row.displayName()).put("album", row.album()).put("relativePath", row.relativePath())
                .put("mimeType", row.mimeType()).put("sizeBytes", row.sizeBytes()).put("width", row.width()).put("height", row.height())
                .put("durationMs", row.durationMs()).put("dateTakenMs", row.dateTakenMs()).put("dateAddedMs", row.dateAddedMs())
                .put("dateIso", Instant.ofEpochMilli(row.effectiveTimeMs()).toString())
                .put("isFavorite", row.isFavorite()).put("isTrashed", row.isTrashed());
        if (row.mediaType().equals("image") && !row.isTrashed())
            result.put("readUri", "content://org.agentos.assistant.photos/images/" + row.mediaId());
        return result;
    }

    private static JSONObject update(ContentResolver resolver, String method, JSONObject input) throws Exception {
        boolean favorite = method.equals("media/favorite");
        if (favorite && !input.has("favorite")) throw new IllegalArgumentException("INVALID_ARGUMENT");
        boolean desired = favorite ? flag(input, "favorite", false) : method.equals("media/trash");
        PhotosLogic.Media before = get(resolver, mediaId(input), itemType(input), !favorite);
        ContentValues values = new ContentValues();
        if (favorite) values.put(MediaStore.MediaColumns.IS_FAVORITE, desired ? 1 : 0);
        else {
            values.put(MediaStore.MediaColumns.IS_TRASHED, desired ? 1 : 0);
            if (desired) values.put(MediaStore.MediaColumns.DATE_EXPIRES, System.currentTimeMillis() / 1000L + 30L * 86400L);
            else values.putNull(MediaStore.MediaColumns.DATE_EXPIRES);
        }
        if (resolver.update(ContentUris.withAppendedId(collection(before.mediaType()), before.mediaId()), values, null, null) != 1)
            throw new IllegalStateException("PHOTO_UPDATE_NOT_VERIFIED");
        PhotosLogic.Media after = get(resolver, before.mediaId(), before.mediaType(), true);
        if ((favorite ? after.isFavorite() : after.isTrashed()) != desired || favorite && after.isTrashed())
            throw new IllegalStateException("PHOTO_UPDATE_NOT_VERIFIED");
        return item(after);
    }

    private static JSONObject save(ContentResolver resolver, JSONObject input) throws Exception {
        String album = PhotosLogic.saveAlbum(text(input, "album", null, 64, "INVALID_ALBUM"));
        String name = PhotosLogic.displayName(text(input, "displayName", null, 120, "INVALID_DISPLAY_NAME"));
        String path = text(input, "sourcePath", "", 4096, "PHOTO_INVALID_SOURCE");
        try (PhotosSource source = PhotosSource.open(path)) {
            return publish(resolver, source, album, name);
        }
    }

    /** Publish a validated open source, cleaning up only the new row if any step fails. */
    static JSONObject publish(ContentResolver resolver, PhotosSource source, String album, String name) throws Exception {
        if (name == null) name = "Taku-" + UUID.randomUUID() + "." + source.format.extension();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, source.format.mimeType());
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/" + album);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri pending = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (pending == null) throw new IllegalStateException("PHOTO_SAVE_FAILED");
        boolean published = false;
        try {
            try (OutputStream output = resolver.openOutputStream(pending)) {
                if (output == null) throw new IllegalStateException("PHOTO_SAVE_FAILED");
                source.copyTo(output);
            }
            ContentValues publish = new ContentValues(); publish.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(pending, publish, null, null) != 1) throw new IllegalStateException("PHOTO_SAVE_NOT_VERIFIED");
            PhotosLogic.Media saved = get(resolver, ContentUris.parseId(pending), "image", false);
            if (saved.sizeBytes() != source.size || !saved.mimeType().equals(source.format.mimeType())
                    || !saved.relativePath().equals("Pictures/" + album + "/"))
                throw new IllegalStateException("PHOTO_SAVE_NOT_VERIFIED");
            JSONObject result = item(saved);
            published = true;
            return result;
        } finally {
            if (!published) {
                try { resolver.delete(pending, null, null); }
                catch (Exception cleanup) { Log.w("TakuPhotos", "Failed to clean up an unpublished save (" + cleanup.getClass().getSimpleName() + ")"); }
            }
        }
    }

    private static Uri collection(String type) {
        return type.equals("image") ? MediaStore.Images.Media.EXTERNAL_CONTENT_URI : MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
    }
    private static long mediaId(JSONObject input) {
        long id = NativeAppAccess.integer(input.opt("mediaId"), "INVALID_MEDIA_ID");
        if (id <= 0) throw new IllegalArgumentException("INVALID_MEDIA_ID");
        return id;
    }
    private static String itemType(JSONObject input) {
        if (!input.has("mediaType")) return "all";
        String type = PhotosLogic.mediaType(text(input, "mediaType", null, 32, "INVALID_MEDIA_TYPE"));
        if (type.equals("all")) throw new IllegalArgumentException("INVALID_MEDIA_TYPE");
        return type;
    }
    private static boolean flag(JSONObject input, String key, boolean fallback) {
        return input.has(key) ? NativeAppAccess.flag(input, key) : fallback;
    }
    private static String text(JSONObject input, String key, String fallback, int max, String code) {
        if (!input.has(key)) return fallback;
        if (!(input.opt(key) instanceof String text) || text.length() > max || text.indexOf('\0') >= 0)
            throw new IllegalArgumentException(code);
        return text;
    }
    private PhotosStore() {}
}

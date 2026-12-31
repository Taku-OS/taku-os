package org.agentos.assistant;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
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
            "mime_type", "_size", "width", "height", "datetaken", "date_added", "is_favorite", "is_trashed", "is_pending",
            "volume_name", "generation_modified"};
    private static final String[] VIDEO_COLUMNS;
    static {
        VIDEO_COLUMNS = java.util.Arrays.copyOf(IMAGE_COLUMNS, IMAGE_COLUMNS.length + 1);
        VIDEO_COLUMNS[IMAGE_COLUMNS.length] = "duration";
    }

    private static final NativeProviderJobs JOBS = new NativeProviderJobs("PhotosQuery", 4, 2);

    static JSONObject dispatch(int uid, Context context, String method, JSONObject input) throws Exception {
        if ("media/list".equals(method) || "albums/list".equals(method) || "media/save".equals(method)
                || NativeProviderJobs.handles(method))
            return JOBS.call(uid, method, input, null, true, () -> call(context, method, input));
        return call(context, method, input);
    }

    static JSONObject call(Context context, String method, JSONObject input) throws Exception {
        ContentResolver resolver = context.getContentResolver();
        try {
            return switch (method == null ? "" : method) {
                case "media/list" -> list(resolver, input);
                case "media/get" -> {
                    PhotosLogic.Media row = get(resolver, mediaId(input), itemType(input), flag(input, "includeTrashed", true));
                    yield item(row).put("revision", identity(row));
                }
                case "albums/list" -> albums(resolver, input);
                case "albums/create" -> createAlbum(input);
                case "media/move" -> move(resolver, input);
                case "media/favorite", "media/trash", "media/restore" -> update(resolver, method, input);
                case "media/save" -> save(resolver, input);
                default -> throw new IllegalArgumentException("PHOTO_ACTION_UNSUPPORTED");
            };
        } catch (SecurityException denied) { throw new SecurityException("PHOTO_PERMISSION_DENIED"); }
    }

    private static JSONObject list(ContentResolver resolver, JSONObject input) throws Exception {
        return list(resolver, input, false);
    }

    /** Timeline order is the index time even when EXIF identifies an earlier capture. */
    static JSONObject additions(ContentResolver resolver, long from, long to, int limit, int offset) throws Exception {
        return list(resolver, new JSONObject().put("from", from).put("to", to)
                .put("limit", limit).put("offset", offset), true);
    }

    /** Stateful timeline stream over MediaStore additions so multi-page scans stay linear. */
    static Additions additions(ContentResolver resolver, long from, long to) {
        return new Additions(resolver, from, to);
    }

    static final class Additions {
        private final List<MediaRun> runs;
        private int emitted;

        private Additions(ContentResolver resolver, long from, long to) {
            PhotosLogic.Window window = PhotosLogic.timeWindow(null, from, to, ZoneId.systemDefault(), System.currentTimeMillis());
            PhotosLogic.Filter filter = new PhotosLogic.Filter("all", null, "", window, false, false);
            runs = List.of(
                    new MediaRun(resolver, "image", filter, DateColumn.ADDED, BATCH),
                    new MediaRun(resolver, "video", filter, DateColumn.ADDED, BATCH));
        }

        JSONObject page(int limit, int offset) throws Exception {
            checkCancelled();
            if (limit < 1 || offset != emitted) throw new IllegalStateException("INVALID_PAGE");
            JSONArray items = new JSONArray();
            while (items.length() < limit) {
                checkCancelled();
                MediaRun newest = null;
                for (MediaRun run : runs) {
                    if (run.head() != null && (newest == null || PhotosLogic.ADDED_FIRST.compare(run.head(), newest.head()) < 0))
                        newest = run;
                }
                if (newest == null) break;
                items.put(item(newest.pop()));
            }
            emitted += items.length();
            boolean more = false;
            if (items.length() == limit) {
                for (MediaRun run : runs) {
                    if (run.head() != null) { more = true; break; }
                }
            }
            return new JSONObject().put("items", items).put("nextOffset", more ? emitted : JSONObject.NULL);
        }
    }

    private static JSONObject list(ContentResolver resolver, JSONObject input, boolean additions) throws Exception {
        String type = PhotosLogic.mediaType(text(input, "mediaType", "all", 32, "INVALID_MEDIA_TYPE"));
        int limit = NativeAppAccess.parseLimit(input, 20, 50), offset = NativeAppAccess.parseOffset(input);
        ZoneId zone = ZoneId.systemDefault();
        PhotosLogic.Window window = PhotosLogic.timeWindow(text(input, "preset", null, 32, "INVALID_PRESET"),
                input.has("from") ? NativeAppAccess.integer(input.opt("from"), "INVALID_TIME_RANGE") : null,
                input.has("to") ? NativeAppAccess.integer(input.opt("to"), "INVALID_TIME_RANGE") : null, zone, System.currentTimeMillis());
        PhotosLogic.Filter filter = new PhotosLogic.Filter(type, text(input, "album", null, 255, "INVALID_ALBUM"),
                text(input, "query", "", 256, "INVALID_QUERY"), window,
                flag(input, "favoriteOnly", false), flag(input, "includeTrashed", false));
        // MediaStore exposes two date columns with different units. Merge independently sorted
        // runs instead of relying on a non-portable SQL expression or loading the full library.
        List<MediaRun> runs = new ArrayList<>();
        boolean search = !filter.query().isEmpty();
        int total = 0;
        var order = additions ? PhotosLogic.ADDED_FIRST : PhotosLogic.NEWEST_FIRST;
        var dates = additions ? List.of(DateColumn.ADDED) : List.of(DateColumn.TAKEN, DateColumn.FALLBACK);
        for (String kind : kinds(type)) for (DateColumn date : dates) {
            MediaRun run = new MediaRun(resolver, kind, filter, date, search ? BATCH : limit);
            runs.add(run);
            if (!search) total += run.count();
        }
        JSONArray items = new JSONArray();
        int matched = 0;
        while (search || (offset < total && items.length() < limit)) {
            MediaRun newest = null;
            for (MediaRun run : runs) {
                if (run.head() != null && (newest == null || order.compare(run.head(), newest.head()) < 0))
                    newest = run;
            }
            if (newest == null) break;
            PhotosLogic.Media row = newest.pop();
            if (matched++ >= offset && items.length() < limit) items.put(item(row));
        }
        // Unicode-aware substring queries cannot be delegated to SQLite's ASCII-only LIKE.
        if (search) total = matched;
        return page(items, total, limit, offset).put("timezone", zone.getId());
    }

    private static final int BATCH = 128;

    private static List<String> kinds(String type) {
        return type.equals("all") ? List.of("image", "video") : List.of(type);
    }

    private static void checkCancelled() {
        if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("OPERATION_CANCELLED");
    }

    private static Bundle selection(String sql, List<String> values, boolean includeTrashed) {
        Bundle args = new Bundle();
        args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, sql);
        if (!values.isEmpty()) args.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, values.toArray(new String[0]));
        if (includeTrashed) args.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE);
        return args;
    }

    private static Cursor query(ContentResolver resolver, String kind, String[] columns, Bundle args) {
        checkCancelled();
        Cursor cursor = resolver.query(collection(kind), columns, args, null);
        if (cursor == null) throw new IllegalStateException("PHOTO_SOURCE_UNAVAILABLE");
        return cursor;
    }

    private static PhotosLogic.Media media(Cursor cursor, String kind) {
        return new PhotosLogic.Media(cursor.getLong(0), kind, cursor.getString(1), cursor.getString(2),
                cursor.getString(3), cursor.getString(4), cursor.getLong(5), cursor.getInt(6), cursor.getInt(7),
                kind.equals("video") ? cursor.getLong(15) : 0, cursor.getLong(8), cursor.getLong(9),
                cursor.getInt(10) != 0, cursor.getInt(11) != 0, cursor.getString(13),
                cursor.isNull(14) ? -1 : cursor.getLong(14));
    }

    private enum DateColumn { TAKEN, FALLBACK, ADDED }

    private static final class MediaRun {
        final ContentResolver resolver;
        final String kind, date, sql;
        final PhotosLogic.Filter filter;
        final List<String> values = new ArrayList<>();
        final java.util.ArrayDeque<PhotosLogic.Media> rows = new java.util.ArrayDeque<>();
        final int batch;
        int offset;
        boolean done;

        MediaRun(ContentResolver resolver, String kind, PhotosLogic.Filter filter, DateColumn column, int batch) {
            this.resolver = resolver; this.kind = kind; this.filter = filter; this.batch = batch;
            boolean seconds = column != DateColumn.TAKEN;
            date = seconds ? "date_added" : "datetaken";
            String where = "is_pending=0" + (filter.includeTrashed() ? "" : " AND is_trashed=0");
            if (column == DateColumn.TAKEN) where += " AND datetaken>0";
            if (column == DateColumn.FALLBACK) where += " AND (datetaken IS NULL OR datetaken<=0)";
            if (filter.favoriteOnly()) where += " AND is_favorite=1";
            if (filter.album() != null) {
                where += filter.album().isEmpty() ? " AND (bucket_display_name IS NULL OR bucket_display_name=?)" : " AND bucket_display_name=?";
                values.add(filter.album());
            }
            if (filter.window() != null) {
                where += " AND " + date + ">=? AND " + date + "<?";
                for (long bound : new long[]{filter.window().from(), filter.window().to()})
                    values.add(Long.toString(seconds ? bound / 1000 + (bound % 1000 > 0 ? 1 : 0) : bound));
            }
            sql = where;
        }

        int count() {
            try (Cursor cursor = query(resolver, kind, new String[]{"_id"}, selection(sql, values, filter.includeTrashed()))) {
                return cursor.getCount();
            }
        }

        PhotosLogic.Media head() {
            while (rows.isEmpty() && !done) {
                Bundle args = selection(sql, values, filter.includeTrashed());
                args.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, date + " DESC, _id DESC");
                args.putInt(ContentResolver.QUERY_ARG_LIMIT, batch);
                args.putInt(ContentResolver.QUERY_ARG_OFFSET, offset);
                int read = 0;
                try (Cursor cursor = query(resolver, kind, kind.equals("video") ? VIDEO_COLUMNS : IMAGE_COLUMNS, args)) {
                    while (read < batch && cursor.moveToNext()) {
                        checkCancelled();
                        PhotosLogic.Media row = media(cursor, kind);
                        if (cursor.getInt(12) == 0 && PhotosLogic.matches(row, filter, date.equals("date_added") ? row.dateAddedMs() : row.dateTakenMs())) rows.add(row);
                        read++;
                    }
                }
                offset += read;
                done = read < batch;
            }
            return rows.peek();
        }

        PhotosLogic.Media pop() { return rows.remove(); }
    }

    private static JSONObject albums(ContentResolver resolver, JSONObject input) throws Exception {
        String type = PhotosLogic.mediaType(text(input, "mediaType", "all", 32, "INVALID_MEDIA_TYPE"));
        int limit = NativeAppAccess.parseLimit(input, 50, 100), offset = NativeAppAccess.parseOffset(input);
        PhotosLogic.Albums groups = new PhotosLogic.Albums();
        String[] columns = {"bucket_display_name", "relative_path", "datetaken", "date_added"};
        for (String kind : kinds(type)) {
            for (int start = 0; ; start += BATCH) {
                Bundle args = selection("is_pending=0 AND is_trashed=0", List.of(), false);
                args.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "_id DESC");
                args.putInt(ContentResolver.QUERY_ARG_LIMIT, BATCH);
                args.putInt(ContentResolver.QUERY_ARG_OFFSET, start);
                int read = 0;
                try (Cursor cursor = query(resolver, kind, columns, args)) {
                    while (read < BATCH && cursor.moveToNext()) {
                        checkCancelled();
                        long taken = cursor.getLong(2);
                        groups.add(cursor.getString(0), cursor.getString(1), kind, taken > 0 ? taken : cursor.getLong(3) * 1000);
                        read++;
                    }
                }
                if (read < BATCH) break;
            }
        }
        PhotosLogic.Page<PhotosLogic.Album> page = groups.page(limit, offset);
        JSONArray items = new JSONArray();
        for (PhotosLogic.Album album : page.items()) items.put(new JSONObject().put("album", album.album())
                .put("relativePath", album.relativePath()).put("imageCount", album.imageCount()).put("videoCount", album.videoCount())
                .put("totalCount", album.totalCount()).put("latestDateMs", album.latestDateMs()));
        return page(items, page.total(), limit, offset);
    }

    private static JSONObject page(JSONArray items, int total, int limit, int offset) throws Exception {
        long end = (long) offset + items.length();
        return new JSONObject().put("items", items).put("total", total).put("limit", limit).put("offset", offset)
                .put("nextOffset", end < total && items.length() > 0 ? end : JSONObject.NULL);
    }

    private static PhotosLogic.Media get(ContentResolver resolver, long id, String type, boolean includeTrashed) {
        PhotosLogic.Media found = null;
        for (String kind : kinds(type)) {
            Bundle args = selection("is_pending=0 AND _id=?" + (includeTrashed ? "" : " AND is_trashed=0"),
                    List.of(Long.toString(id)), includeTrashed);
            try (Cursor cursor = query(resolver, kind, kind.equals("video") ? VIDEO_COLUMNS : IMAGE_COLUMNS, args)) {
                while (cursor.moveToNext()) {
                    if (cursor.getInt(12) != 0 || !includeTrashed && cursor.getInt(11) != 0) continue;
                    if (found != null) throw new IllegalArgumentException("PHOTO_AMBIGUOUS_ID");
                    found = media(cursor, kind);
                }
            }
        }
        if (found == null) throw new IllegalArgumentException("PHOTO_NOT_FOUND");
        return found;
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

    private static JSONObject createAlbum(JSONObject input) throws Exception {
        return createAlbum(input, root -> Environment.getExternalStoragePublicDirectory(root).toPath(), new PhotosSource.AlbumIo() {});
    }

    static JSONObject createAlbum(JSONObject input, java.util.function.Function<String, java.nio.file.Path> roots,
            PhotosSource.AlbumIo io) throws Exception {
        String album = PhotosLogic.album(text(input, "album", null, 64, "INVALID_ALBUM"));
        String root = PhotosLogic.albumRoot(text(input, "root", null, 16, "INVALID_ALBUM_ROOT"), null);
        boolean created = PhotosSource.createAlbum(roots.apply(root), album, io);
        return new JSONObject().put("album", album).put("relativePath", root + "/" + album + "/")
                .put("created", created).put("alreadyExisted", !created);
    }

    private static JSONObject move(ContentResolver resolver, JSONObject input) throws Exception {
        String album = PhotosLogic.album(text(input, "album", null, 64, "INVALID_ALBUM"));
        PhotosLogic.Media before = get(resolver, mediaId(input), itemType(input), false);
        String root = PhotosLogic.albumRoot(text(input, "root", null, 16, "INVALID_ALBUM_ROOT"), before.mediaType());
        String path = root + "/" + album + "/";
        if (input.has("expectedMedia") && (!(input.opt("expectedMedia") instanceof String expected)
                || !expected.equals(identity(before)))) throw new IllegalStateException("PHOTO_CHANGED_SINCE_APPROVAL");
        ContentValues values = new ContentValues(); values.put(MediaStore.MediaColumns.RELATIVE_PATH, path);
        if (before.volume() == null || before.volume().isBlank() || before.generation() < 0)
            throw new IllegalStateException("PHOTO_CHANGED_SINCE_APPROVAL");
        Uri volume = before.mediaType().equals("video") ? MediaStore.Video.Media.getContentUri(before.volume())
                : MediaStore.Images.Media.getContentUri(before.volume());
        int changed = resolver.update(ContentUris.withAppendedId(volume, before.mediaId()), values,
                "volume_name=? AND _id=? AND generation_modified=? AND is_pending=0 AND is_trashed=0",
                new String[]{before.volume(), Long.toString(before.mediaId()), Long.toString(before.generation())});
        if (changed == 0) throw new IllegalStateException("PHOTO_CHANGED_SINCE_APPROVAL");
        if (changed != 1) throw new IllegalStateException("PHOTO_UPDATE_NOT_VERIFIED");
        PhotosLogic.Media after;
        try { after = get(resolver, before.mediaId(), before.mediaType(), true); }
        catch (IllegalArgumentException missing) { throw new IllegalStateException("PHOTO_UPDATE_NOT_VERIFIED"); }
        if (!before.volume().equals(after.volume()) || !after.relativePath().equals(path)
                || !after.album().equals(album) || after.isTrashed()
                || !after.displayName().equals(before.displayName()) || after.sizeBytes() != before.sizeBytes())
            throw new IllegalStateException("PHOTO_UPDATE_NOT_VERIFIED");
        return item(after).put("previousRelativePath", before.relativePath());
    }

    private static String identity(PhotosLogic.Media row) {
        return new JSONArray().put(row.mediaId()).put(row.mediaType()).put(row.displayName()).put(row.relativePath())
                .put(row.sizeBytes()).put(row.mimeType()).put(row.isTrashed()).put(row.volume()).put(row.generation()).toString();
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
            checkCancelled();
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

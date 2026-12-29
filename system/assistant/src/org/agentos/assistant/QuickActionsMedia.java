package org.agentos.assistant;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.provider.MediaStore;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.security.MessageDigest;
import org.json.JSONObject;

/** Pending MediaStore writes and immutable wallpaper snapshots; never exports private filesystem paths. */
final class QuickActionsMedia {
    static final File STAGING = new File("/data/local/agentos/runtime/quick-actions");
    record Image(byte[] bytes, JSONObject metadata) {}

    static File staged(String name, String extension) throws IOException {
        if (name == null || !name.matches("[a-f0-9-]{36}\\." + extension)) throw new IOException("INVALID_STAGED_FILE");
        File file = new File(STAGING, name);
        if (!STAGING.getCanonicalFile().equals(STAGING.getAbsoluteFile()) || !file.getCanonicalFile().equals(file.getAbsoluteFile())
                || !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) throw new IOException("INVALID_STAGED_FILE");
        return file;
    }
    static byte[] bounded(InputStream stream, int maximum) throws IOException {
        if (stream == null) throw new IOException("MEDIA_UNREADABLE");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(); byte[] buffer = new byte[16_384]; int count;
        while ((count = stream.read(buffer)) != -1) {
            if (bytes.size() > maximum - count) throw new IOException("MEDIA_UNREADABLE");
            bytes.write(buffer, 0, count);
        }
        if (bytes.size() == 0) throw new IOException("MEDIA_UNREADABLE");
        return bytes.toByteArray();
    }
    static BitmapFactory.Options bounds(byte[] bytes) throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options(); bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outWidth > QuickActionsLogic.MAX_DIMENSION
                || bounds.outHeight > QuickActionsLogic.MAX_DIMENSION || (long) bounds.outWidth * bounds.outHeight > 100_000_000L)
            throw new IOException("MEDIA_UNREADABLE");
        return bounds;
    }
    static String sha256(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder hex = new StringBuilder();
        for (byte b : digest) hex.append(Character.forDigit((b >>> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        return hex.toString();
    }
    static Image image(ContentResolver resolver, long id, String target) throws Exception {
        Uri uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
        String displayName; long size;
        try (Cursor row = resolver.query(uri, new String[]{"_id", "_display_name", "_size", "is_pending", "is_trashed", "mime_type"},
                "is_pending=0 AND is_trashed=0", null, null)) {
            if (row == null) throw new IOException("MEDIA_UNREADABLE");
            if (!row.moveToFirst() || row.getLong(0) != id || row.getInt(3) != 0 || row.getInt(4) != 0) throw new IOException("MEDIA_NOT_FOUND");
            displayName = row.getString(1); size = row.getLong(2);
            if (size <= 0 || size > QuickActionsLogic.MAX_IMAGE_BYTES || row.getString(5) == null || !row.getString(5).startsWith("image/"))
                throw new IOException("MEDIA_UNREADABLE");
        }
        byte[] bytes;
        try (InputStream stream = resolver.openInputStream(uri)) { bytes = bounded(stream, QuickActionsLogic.MAX_IMAGE_BYTES); }
        if (bytes.length != size) throw new IOException("MEDIA_CHANGED");
        BitmapFactory.Options bounds = bounds(bytes);
        return new Image(bytes, new JSONObject().put("mediaId", id).put("target", target).put("displayName", displayName)
                .put("width", bounds.outWidth).put("height", bounds.outHeight).put("imageSha256", sha256(bytes)));
    }
    static JSONObject screenshot(Context context, File file, long now) throws Exception {
        byte[] png;
        try (InputStream stream = new FileInputStream(file)) { png = bounded(stream, QuickActionsLogic.MAX_IMAGE_BYTES); }
        if (!QuickActionsLogic.png(png)) throw new IOException("SCREENSHOT_FAILED");
        BitmapFactory.Options bounds = bounds(png);
        return publish(context, file, false, "Screenshot_" + now + ".png", now, bounds.outWidth, bounds.outHeight, 0).put("captured", true);
    }
    static JSONObject video(Context context, File file, String title, long now) throws Exception {
        try (InputStream stream = new FileInputStream(file)) {
            if (!QuickActionsLogic.mp4(stream.readNBytes(32), file.length())) throw new IOException("RECORDING_FINALIZE_FAILED");
        }
        long duration; int width, height;
        try (MediaMetadataRetriever metadata = new MediaMetadataRetriever()) {
            metadata.setDataSource(file.getAbsolutePath());
            duration = Long.parseLong(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
            width = Integer.parseInt(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            height = Integer.parseInt(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
        }
        if (duration <= 0 || width <= 0 || height <= 0) throw new IOException("RECORDING_FINALIZE_FAILED");
        return publish(context, file, true, title + ".mp4", now, width, height, duration);
    }
    private static JSONObject publish(Context context, File file, boolean video, String name, long now, int width, int height, long duration) throws Exception {
        ContentResolver resolver = context.getContentResolver();
        String path = video ? "Movies/ScreenRecordings/" : "Pictures/Screenshots/", mime = video ? "video/mp4" : "image/png";
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, path); values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mime); values.put("datetaken", now);
        values.put(MediaStore.MediaColumns.WIDTH, width); values.put(MediaStore.MediaColumns.HEIGHT, height);
        if (video) values.put(MediaStore.Video.Media.DURATION, duration);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = resolver.insert(video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI : MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("MEDIA_SAVE_FAILED");
        boolean published = false; long size = file.length();
        try {
            try (InputStream source = new FileInputStream(file); OutputStream target = resolver.openOutputStream(uri)) {
                if (target == null) throw new IOException("MEDIA_SAVE_FAILED");
                source.transferTo(target);
            }
            ContentValues done = new ContentValues(); done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(uri, done, null, null) != 1) throw new IOException("MEDIA_SAVE_NOT_VERIFIED");
            String[] columns = {"_id", "_display_name", "relative_path", "mime_type", "_size", "width", "height", "datetaken", "is_pending", "is_trashed", video ? "duration" : "datetaken"};
            try (Cursor row = resolver.query(uri, columns, null, null, null)) {
                if (row == null || !row.moveToFirst() || row.getLong(0) != ContentUris.parseId(uri) || row.getLong(4) != size
                        || !path.equals(row.getString(2)) || !mime.equals(row.getString(3)) || row.getInt(8) != 0 || row.getInt(9) != 0
                        || row.getInt(5) != width || row.getInt(6) != height) throw new IOException("MEDIA_SAVE_NOT_VERIFIED");
                JSONObject result = new JSONObject().put("mediaId", row.getLong(0)).put("displayName", row.getString(1))
                        .put("relativePath", row.getString(2)).put("mimeType", row.getString(3)).put("sizeBytes", row.getLong(4))
                        .put("width", row.getInt(5)).put("height", row.getInt(6)).put("dateTakenMs", row.getLong(7)).put("contentUri", uri.toString());
                if (video) {
                    long savedDuration = row.getLong(10);
                    if (savedDuration <= 0) {
                        try (MediaMetadataRetriever metadata = new MediaMetadataRetriever()) {
                            metadata.setDataSource(context, uri);
                            savedDuration = Long.parseLong(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
                        }
                    }
                    if (savedDuration <= 0 || Math.abs(savedDuration - duration) > 1000) throw new IOException("MEDIA_SAVE_NOT_VERIFIED");
                    result.put("durationMs", savedDuration);
                } else result.put("readUri", "content://org.agentos.assistant.photos/images/" + row.getLong(0));
                if (row.moveToNext()) throw new IOException("MEDIA_SAVE_NOT_VERIFIED");
                published = true;
                return result;
            }
        } finally {
            if (!published) try { resolver.delete(uri, null, null); }
            catch (Exception failure) { android.util.Log.w("TakuQuickActions", "Could not remove failed media publication"); }
        }
    }
    private QuickActionsMedia() {}
}

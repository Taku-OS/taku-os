package org.agentos.assistant;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.graphics.BitmapFactory;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.provider.MediaStore;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.security.MessageDigest;
import org.agentos.lab.SensitiveActionConfirmation;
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
    private static byte[] bounded(InputStream stream, long expected) throws IOException {
        if (stream == null || expected <= 0 || expected > QuickActionsLogic.MAX_IMAGE_BYTES) throw new IOException("MEDIA_UNREADABLE");
        byte[] bytes = new byte[(int)expected];
        for (int offset = 0; offset < bytes.length;) {
            QuickActionsStore.checkActive();
            int count = stream.read(bytes, offset, Math.min(64 * 1024, bytes.length - offset));
            if (count <= 0) throw new IOException("MEDIA_CHANGED");
            offset += count;
        }
        if (stream.read() != -1) throw new IOException("MEDIA_CHANGED");
        return bytes;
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
    private record Source(String volume, long generation, String path, String name, String mime, long size) {}
    private static Source source(ContentResolver resolver, Uri uri, long id) throws IOException {
        String[] columns = {"_id", "_display_name", "_size", "is_pending", "is_trashed", "mime_type", "volume_name", "generation_modified", "relative_path"};
        try (Cursor row = resolver.query(uri, columns, "is_pending=0 AND is_trashed=0", null, null)) {
            if (row == null) throw new IOException("MEDIA_UNREADABLE");
            if (!row.moveToFirst() || row.getLong(0) != id || row.isNull(3) || row.isNull(4)
                    || row.getInt(3) != 0 || row.getInt(4) != 0) throw new IOException("MEDIA_NOT_FOUND");
            Source source = new Source(row.getString(6), row.getLong(7), row.getString(8), row.getString(1), row.getString(5), row.getLong(2));
            if (source.size <= 0 || source.size > QuickActionsLogic.MAX_IMAGE_BYTES || source.mime == null || !source.mime.startsWith("image/")
                    || source.volume == null || source.volume.isBlank() || source.generation <= 0 || source.name == null
                    || source.name.isBlank() || source.path == null || source.path.isBlank() || row.moveToNext()) throw new IOException("MEDIA_UNREADABLE");
            return source;
        }
    }
    static Image image(ContentResolver resolver, long id, String target) throws Exception {
        Uri uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
        Source before = source(resolver, uri, id);
        byte[] bytes;
        try (InputStream stream = resolver.openInputStream(uri)) { bytes = bounded(stream, before.size); }
        BitmapFactory.Options bounds = bounds(bytes);
        if (!before.mime.equals(bounds.outMimeType)) throw new IOException("MEDIA_UNREADABLE");
        String digest = sha256(bytes);
        if (!before.equals(source(resolver, uri, id))) throw new IOException("MEDIA_CHANGED");
        return new Image(bytes, new JSONObject().put("mediaId", id).put("target", target).put("displayName", before.name)
                .put("relativePath", before.path).put("volumeName", before.volume).put("generationModified", before.generation).put("mimeType", before.mime)
                .put("width", bounds.outWidth).put("height", bounds.outHeight).put("imageSha256", digest));
    }
    static JSONObject screenshot(Context context, File file, long now) throws Exception {
        byte[] png;
        try (InputStream stream = new FileInputStream(file)) { png = bounded(stream, file.length()); }
        if (!QuickActionsLogic.png(png)) throw new IOException("SCREENSHOT_FAILED");
        BitmapFactory.Options bounds = bounds(png);
        return publish(context, file, png, "Screenshot_" + now + ".png", now, bounds.outWidth, bounds.outHeight, 0).put("captured", true);
    }
    static JSONObject video(Context context, File file, String title, long now, int seconds) throws Exception {
        try (InputStream stream = new FileInputStream(file)) {
            if (!QuickActionsLogic.mp4(stream.readNBytes(32), file.length())) throw new IOException("RECORDING_FINALIZE_FAILED");
        }
        long duration; int width, height;
        try (MediaMetadataRetriever metadata = new MediaMetadataRetriever()) {
            metadata.setDataSource(file.getAbsolutePath());
            String audio = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO);
            if (audio != null && !"no".equalsIgnoreCase(audio)) throw new IOException("RECORDING_FINALIZE_FAILED");
            duration = Long.parseLong(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
            width = Integer.parseInt(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            height = Integer.parseInt(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
        } catch (RuntimeException invalid) { throw new IOException("RECORDING_FINALIZE_FAILED", invalid); }
        if (duration <= 0 || duration > seconds * 1000L + 1000 || width <= 0 || height <= 0) throw new IOException("RECORDING_FINALIZE_FAILED");
        return publish(context, file, null, title + ".mp4", now, width, height, duration);
    }
    // HAS_AUDIO is commonly absent for silent video. Require a positive track inventory
    // on the actual pending output, before other apps can see it.
    private static void verifySilent(Context context, Uri uri) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(context, uri, null);
            int count = extractor.getTrackCount();
            if (count != 1 && count != 3) throw new IOException("RECORDING_FINALIZE_FAILED");
            int videos = 0;
            for (int i = 0; i < count; i++) {
                String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.matches("video/[a-zA-Z0-9.+_-]+")) videos++;
                else if ("application/octet-stream".equals(mime)) extractor.selectTrack(i);
                else throw new IOException("RECORDING_FINALIZE_FAILED");
            }
            if (videos != 1) throw new IOException("RECORDING_FINALIZE_FAILED");
            if (count == 3) verifyWinscopeTimestamps(extractor);
        } catch (RuntimeException invalid) {
            throw new IOException("RECORDING_FINALIZE_FAILED", invalid);
        } finally { extractor.release(); }
    }
    // Android 16 screenrecord writes one Winscope v1 and one v2 sample. The MIME
    // alone is generic, so check both headers and their little-endian frame tables.
    private static void verifyWinscopeTimestamps(MediaExtractor extractor) throws IOException {
        int firstTrack = extractor.getSampleTrackIndex();
        int v1Frames = 0, v2Frames = 0;
        for (int i = 0; i < 2; i++) {
            long size = extractor.getSampleSize();
            if (size < 20 || size > 1024 * 1024 || (i == 1 && extractor.getSampleTrackIndex() == firstTrack))
                throw new IOException("RECORDING_FINALIZE_FAILED");
            ByteBuffer sample = ByteBuffer.allocate((int) size).order(ByteOrder.LITTLE_ENDIAN);
            if (extractor.readSampleData(sample, 0) != size) throw new IOException("RECORDING_FINALIZE_FAILED");
            String header = new String(sample.array(), 0, 16, StandardCharsets.US_ASCII);
            if ("#VV1NSC0PET1ME!#".equals(header)) {
                v1Frames = sample.getInt(16);
                if (v1Frames <= 0 || size != 20 + 8L * v1Frames) throw new IOException("RECORDING_FINALIZE_FAILED");
            } else if ("#VV1NSC0PET1ME2#".equals(header) && size >= 32 && sample.getInt(16) == 2) {
                v2Frames = sample.getInt(28);
                if (v2Frames <= 0 || size != 32 + 8L * v2Frames) throw new IOException("RECORDING_FINALIZE_FAILED");
            } else throw new IOException("RECORDING_FINALIZE_FAILED");
            if (extractor.advance() != (i == 0)) throw new IOException("RECORDING_FINALIZE_FAILED");
        }
        if (v1Frames != v2Frames) throw new IOException("RECORDING_FINALIZE_FAILED");
    }
    private static JSONObject publish(Context context, File file, byte[] png, String name, long now, int width, int height, long duration) throws Exception {
        ContentResolver resolver = context.getContentResolver();
        boolean video = png == null;
        String path = video ? SensitiveActionConfirmation.SCREEN_RECORD_FOLDER : "Pictures/Screenshots/", mime = video ? "video/mp4" : "image/png";
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, path); values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mime); values.put("datetaken", now);
        values.put(MediaStore.MediaColumns.WIDTH, width); values.put(MediaStore.MediaColumns.HEIGHT, height);
        if (video) values.put(MediaStore.Video.Media.DURATION, duration);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        QuickActionsStore.checkActive();
        Uri uri = resolver.insert(video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI : MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("MEDIA_SAVE_FAILED");
        boolean published = false; long size = video ? file.length() : png.length;
        try {
            try (InputStream source = video ? new FileInputStream(file) : new java.io.ByteArrayInputStream(png);
                    OutputStream target = resolver.openOutputStream(uri)) {
                if (target == null) throw new IOException("MEDIA_SAVE_FAILED");
                byte[] buffer = new byte[64 * 1024];
                long copied = 0;
                for (int count; (count = source.read(buffer)) != -1;) {
                    QuickActionsStore.checkActive();
                    if ((copied += count) > size) throw new IOException("MEDIA_CHANGED");
                    target.write(buffer, 0, count);
                }
                if (copied != size) throw new IOException("MEDIA_CHANGED");
            }
            QuickActionsStore.checkActive();
            if (video) verifySilent(context, uri);
            ContentValues done = new ContentValues(); done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            QuickActionsStore.requireForeground(context);
            QuickActionsStore.checkActive();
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
                    result.put("durationMs", savedDuration).put("withAudio", false);
                } else result.put("readUri", "content://org.agentos.assistant.photos/images/" + row.getLong(0));
                if (row.moveToNext()) throw new IOException("MEDIA_SAVE_NOT_VERIFIED");
                QuickActionsStore.checkActive();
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

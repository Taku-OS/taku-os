package org.agentos.assistant;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.database.Cursor;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.provider.MediaStore;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import org.json.JSONObject;

/** Snapshot the exact bounded published image bytes; send uses these same verified bytes. */
final class SmsMmsAttachment {
    record Image(long mediaId, String mimeType, byte[] bytes, int width, int height, String sha256) {
        // Both the confirmation card and the two PDU headers use only the verified format.
        String displayName() {
            return switch (mimeType) {
                case "image/jpeg" -> "image.jpg";
                case "image/png" -> "image.png";
                case "image/gif" -> "image.gif";
                case "image/webp" -> "image.webp";
                default -> throw new IllegalArgumentException("MMS_MEDIA_UNSUPPORTED");
            };
        }
        JSONObject metadata() throws Exception {
            return new JSONObject().put("mediaId", mediaId).put("displayName", displayName()).put("mimeType", mimeType)
                    .put("sizeBytes", bytes.length).put("width", width).put("height", height).put("attachmentSha256", sha256);
        }
    }
    static Image read(ContentResolver resolver, long id) throws Exception {
        if (id <= 0) throw new IllegalArgumentException("INVALID_MEDIA_ID");
        Uri uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
        String name, mime; long size;
        String[] columns = {"_id", "_display_name", "mime_type", "_size", "is_pending", "is_trashed"};
        try (Cursor row = resolver.query(uri, columns, null, null, null)) {
            if (row == null) throw new IllegalStateException("SMS_PROVIDER_UNAVAILABLE");
            if (!row.moveToFirst() || row.getLong(0) != id || row.getInt(4) != 0 || row.getInt(5) != 0)
                throw new IllegalArgumentException("MEDIA_NOT_FOUND");
            name = SmsMmsPdu.safeFilename(row.getString(1)); mime = row.getString(2); size = row.getLong(3);
            if (!SmsMmsPdu.IMAGE_TYPES.contains(mime)) throw new IllegalArgumentException("MMS_MEDIA_UNSUPPORTED");
            if (size < 1 || size > SmsMmsPdu.MAX_IMAGE_BYTES) throw new IllegalArgumentException("MMS_MEDIA_TOO_LARGE");
            if (row.moveToNext()) throw new IllegalArgumentException("INVALID_MEDIA");
        }
        byte[] bytes;
        try (InputStream input = resolver.openInputStream(uri); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            if (input == null) throw new IOException("MEDIA_NOT_FOUND");
            byte[] buffer = new byte[8192]; int count;
            while ((count = input.read(buffer)) != -1) {
                if (out.size() + count > SmsMmsPdu.MAX_IMAGE_BYTES) throw new IllegalArgumentException("MMS_MEDIA_TOO_LARGE");
                out.write(buffer, 0, count);
            }
            bytes = out.toByteArray();
        }
        if (bytes.length != size) throw new IllegalArgumentException("MEDIA_CHANGED");
        BitmapFactory.Options bounds = new BitmapFactory.Options(); bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || !mime.equals(bounds.outMimeType)) throw new IllegalArgumentException("INVALID_MEDIA");
        // Recheck publication after reading. Digest prevents a later byte swap from escaping approval.
        try (Cursor row = resolver.query(uri, columns, null, null, null)) {
            if (row == null || !row.moveToFirst() || row.getLong(0) != id || row.getInt(4) != 0 || row.getInt(5) != 0
                    || !name.equals(row.getString(1)) || !mime.equals(row.getString(2)) || row.getLong(3) != size)
                throw new IllegalArgumentException("MEDIA_CHANGED");
        }
        return new Image(id, mime, bytes, bounds.outWidth, bounds.outHeight, digest(bytes));
    }
    static String digest(byte[] bytes) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder result = new StringBuilder(64);
        for (byte b : hash) result.append(Character.forDigit((b >>> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
        return result.toString();
    }
    static void verify(Image image, String expected) {
        if (!image.sha256().equals(expected)) throw new IllegalArgumentException("MEDIA_CHANGED");
    }
    private SmsMmsAttachment() {}
}

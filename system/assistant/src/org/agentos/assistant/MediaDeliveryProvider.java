package org.agentos.assistant;

import android.content.*;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.provider.MediaStore;
import java.io.*;
import java.net.HttpURLConnection;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Permission-checked, reusable on-device video delivery. MediaStore IS_PENDING is the publication boundary. */
public final class MediaDeliveryProvider extends ContentProvider {
    private static final Object LOCK = new Object();
    private static final String PATH = "Movies/Taku/";
    @Override public boolean onCreate() { return true; }
    @Override public Bundle call(String method, String arg, Bundle extras) {
        Bundle out = new Bundle();
        try {
            Context context = getContext();
            AppPermissionProvider.enforceLocal(context, Binder.getCallingUid(), AppPermissionCatalog.SCOPE_TAKU_CONTROL);
            if (!"save".equals(method) || arg == null || arg.length() > 10000) throw new MediaDownload.Rejected("INVALID_ARGUMENT");
            JSONObject request = new JSONObject(arg);
            for (java.util.Iterator<String> keys = request.keys(); keys.hasNext(); )
                if (!java.util.Set.of("url", "stableId", "maxBytes").contains(keys.next())) throw new MediaDownload.Rejected("INVALID_ARGUMENT");
            if (!(request.opt("url") instanceof String) || !(request.opt("stableId") instanceof String))
                throw new MediaDownload.Rejected("INVALID_ARGUMENT");
            String url = request.getString("url"), id = request.getString("stableId");
            Object cap = request.opt("maxBytes");
            if (request.has("maxBytes") && (!(cap instanceof Number number) || number.doubleValue() != number.longValue()))
                throw new MediaDownload.Rejected("MEDIA_SIZE_LIMIT_INVALID");
            long max = request.optLong("maxBytes", MediaDownload.MAX_BYTES);
            MediaDownload.url(url); MediaDownload.limit(max);
            String name = MediaDownload.filename(id);
            long identity = Binder.clearCallingIdentity();
            try {
                synchronized (LOCK) {
                    out.putString("result", new JSONObject().put("ok", true).put("result", save(context, url, id, name, max)).toString());
                }
            } finally { Binder.restoreCallingIdentity(identity); }
        } catch (Exception failure) {
            String code = failure instanceof SecurityException ? "PERMISSION_DENIED" : failure.getMessage();
            if (code == null || !code.matches("[A-Z][A-Z0-9_]{2,63}")) code = "MEDIA_DELIVERY_FAILED";
            try { out.putString("result", new JSONObject().put("ok", false).put("code", code).toString()); } catch (Exception ignored) { }
        }
        return out;
    }
    private static JSONObject save(Context context, String url, String id, String name, long max) throws Exception {
        ContentResolver resolver = context.getContentResolver();
        Uri collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        Uri media = null; boolean reused = false;
        // Include our pending row: a process death before publication must not create a second video.
        Bundle query = new Bundle();
        query.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "_display_name=? AND relative_path=? AND owner_package_name=?");
        query.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[]{name, PATH, context.getPackageName()});
        query.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
        try (Cursor rows = resolver.query(collection, new String[]{"_id", "_size", "is_pending"}, query, null)) {
            if (rows != null && rows.moveToFirst()) {
                media = ContentUris.withAppendedId(collection, rows.getLong(0));
                if (rows.getInt(2) == 0) {
                    try (InputStream in = resolver.openInputStream(media)) {
                        reused = rows.getLong(1) <= max && MediaDownload.header(in, rows.getLong(1));
                    }
                    if (!reused) throw new MediaDownload.Rejected("MEDIA_EXISTING_INVALID");
                }
            }
        }
        File cache = new File(context.getCacheDir(), "media-delivery");
        File file = new File(cache, name);
        if (!reused) {
            file = MediaDownload.fetch(url, id, max, cache, address -> (HttpURLConnection) address.openConnection(), Thread::sleep);
            if (media == null) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, name); values.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, PATH); values.put(MediaStore.MediaColumns.IS_PENDING, 1);
                media = resolver.insert(collection, values);
                if (media == null) throw new IOException("MEDIA_INSERT_FAILED");
            }
            try (InputStream in = new FileInputStream(file); OutputStream output = resolver.openOutputStream(media, "wt")) {
                if (output == null) throw new IOException("MEDIA_WRITE_FAILED");
                byte[] buffer = new byte[65536]; int count;
                while ((count = in.read(buffer)) != -1) output.write(buffer, 0, count);
            }
            try (android.os.ParcelFileDescriptor descriptor = resolver.openFileDescriptor(media, "rw")) {
                if (descriptor == null || descriptor.getStatSize() != file.length()) throw new IOException("MEDIA_SIZE_MISMATCH");
                android.system.Os.fsync(descriptor.getFileDescriptor());
            }
            try (InputStream in = resolver.openInputStream(media)) {
                if (!MediaDownload.header(in, file.length())) throw new IOException("MEDIA_INVALID_MP4");
            }
            ContentValues complete = new ContentValues(); complete.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(media, complete, null, null) != 1) throw new IOException("MEDIA_PUBLISH_FAILED");
        }
        String path; long bytes;
        try (Cursor row = resolver.query(media, new String[]{"_data", "_size", "is_pending"}, null, null, null)) {
            if (row == null || !row.moveToFirst() || row.getInt(2) != 0) throw new IOException("MEDIA_VERIFY_FAILED");
            path = row.getString(0); bytes = row.getLong(1);
        }
        if (bytes < 16 || bytes > max || path == null) throw new IOException("MEDIA_VERIFY_FAILED");
        CountDownLatch scanned = new CountDownLatch(1);
        final Uri[] scannedUri = new Uri[1];
        MediaScannerConnection.scanFile(context, new String[]{path}, new String[]{"video/mp4"}, (p, uri) -> { scannedUri[0] = uri; scanned.countDown(); });
        if (!scanned.await(30, TimeUnit.SECONDS) || scannedUri[0] == null) throw new IOException("MEDIA_SCAN_FAILED");
        boolean notified = TaskNotificationReceiver.showMediaCompletion(context, media, name);
        Files.deleteIfExists(file.toPath());
        return new JSONObject().put("mediaUri", media.toString()).put("devicePath", path).put("bytes", bytes)
                .put("reused", reused).put("scanned", true).put("notificationPosted", notified);
    }
    @Override public Cursor query(Uri u,String[] p,String s,String[] a,String o) { throw new UnsupportedOperationException(); }
    @Override public String getType(Uri u) { return "application/vnd.taku.media-delivery+json"; }
    @Override public Uri insert(Uri u,ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u,String s,String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u,ContentValues v,String s,String[] a) { throw new UnsupportedOperationException(); }
}

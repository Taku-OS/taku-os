package org.agentos.assistant;

import android.content.*;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Log;
import java.io.*;
import java.net.InetAddress;
import java.net.URL;
import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Permission-checked background delivery. MediaStore IS_PENDING is the publication boundary. */
public final class MediaDeliveryProvider extends ContentProvider {
    private static final String PATH = "Movies/Taku/";
    private static final long CALLER_BYTES = 1024L * 1024 * 1024;
    private static final int CALLER_FILES = 128;
    private final MediaDeliveryJobs<JSONObject> jobs = new MediaDeliveryJobs<>();

    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        JSONObject response;
        try {
            Context context = getContext();
            int uid = Binder.getCallingUid();
            AppPermissionProvider.enforceLocal(context, uid, AppPermissionCatalog.SCOPE_TAKU_CONTROL);
            JSONObject result = switch (method) {
                case "save", "submit" -> submit(context, uid, arg);
                case "status" -> status(uid, arg);
                default -> throw new MediaDownload.Rejected("INVALID_ARGUMENT");
            };
            response = new JSONObject().put("ok", true).put("result", result);
        } catch (Exception failure) {
            String code = failure instanceof SecurityException ? "PERMISSION_DENIED" : failure.getMessage();
            if (code == null || !code.matches("[A-Z][A-Z0-9_]{2,63}")) code = "MEDIA_DELIVERY_FAILED";
            response = new JSONObject();
            try { response.put("ok", false).put("code", code); } catch (Exception ignored) { }
        }
        Bundle out = new Bundle();
        out.putString("result", response.toString());
        return out;
    }

    private JSONObject submit(Context context, int uid, String arg) throws Exception {
        if (arg == null || arg.length() > 10000) throw new MediaDownload.Rejected("INVALID_ARGUMENT");
        JSONObject request = new JSONObject(arg);
        for (var keys = request.keys(); keys.hasNext(); ) {
            if (!Set.of("url", "stableId", "maxBytes").contains(keys.next())) {
                throw new MediaDownload.Rejected("INVALID_ARGUMENT");
            }
        }
        if (!(request.opt("url") instanceof String) || !(request.opt("stableId") instanceof String)) {
            throw new MediaDownload.Rejected("INVALID_ARGUMENT");
        }
        Object cap = request.opt("maxBytes");
        if (request.has("maxBytes") && (!(cap instanceof Number number) || number.doubleValue() != number.longValue())) {
            throw new MediaDownload.Rejected("MEDIA_SIZE_LIMIT_INVALID");
        }
        long max = request.optLong("maxBytes", MediaDownload.MAX_BYTES);
        MediaDownload.limit(max);
        URL url = MediaDownload.url(request.getString("url"));
        String name = MediaDownload.filename(request.getString("stableId"));
        String jobId = jobs.start(uid, () -> save(context, uid, url, name, max));
        return new JSONObject().put("jobId", jobId).put("state", "pending");
    }

    private JSONObject status(int uid, String id) throws Exception {
        if (id == null || !id.matches("[a-f0-9-]{36}")) throw new MediaDownload.Rejected("INVALID_ARGUMENT");
        MediaDeliveryJobs.Outcome<JSONObject> outcome = jobs.status(uid, id);
        if (outcome == null) return new JSONObject().put("state", "pending");
        if (outcome.failure() != null) throw outcome.failure();
        return new JSONObject().put("state", "complete").put("receipt", outcome.result());
    }

    private static JSONObject save(Context context, int uid, URL url, String name, long max) throws Exception {
        ContentResolver resolver = context.getContentResolver();
        Uri collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        // The resident broker runs as root. Its directory includes deliveries made before
        // caller quotas were added. Other UIDs have independent MediaStore namespaces.
        String directory = uid == 0 ? PATH : PATH + "Caller-" + uid + "/";
        Bundle query = new Bundle();
        query.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "relative_path=? AND owner_package_name=?");
        query.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[]{directory, context.getPackageName()});
        query.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
        ArrayList<Uri> stale = new ArrayList<>();
        Uri media = null;
        int files = 0;
        long remaining = CALLER_BYTES;
        try (Cursor rows = resolver.query(collection, new String[]{"_id", "_size", "is_pending", "_display_name"}, query, null)) {
            if (rows == null) throw new IOException("MEDIA_STORAGE_UNAVAILABLE");
            while (rows.moveToNext()) {
                Uri item = ContentUris.withAppendedId(collection, rows.getLong(0));
                if (rows.getInt(2) != 0) {
                    // There is only one job per UID. Pending rows here are from an interrupted job.
                    stale.add(item);
                    continue;
                }
                if (name.equals(rows.getString(3))) media = item;
                files++;
                remaining -= Math.min(remaining, Math.max(0, rows.getLong(1)));
            }
        }
        for (Uri interrupted : stale) {
            if (resolver.delete(interrupted, null, null) != 1) throw new IOException("MEDIA_STORAGE_UNAVAILABLE");
        }
        boolean reused = media != null;
        if (reused) {
            verifyPublished(resolver, media, max);
        } else {
            if (files >= CALLER_FILES || remaining < 16) throw new MediaDownload.Rejected("MEDIA_STORAGE_QUOTA");
            media = download(resolver, collection, url, directory, name, max, remaining);
        }
        String path;
        long bytes;
        try (Cursor row = resolver.query(media, new String[]{"_data", "_size", "is_pending"}, null, null, null)) {
            if (row == null || !row.moveToFirst() || row.getInt(2) != 0) throw new IOException("MEDIA_VERIFY_FAILED");
            path = row.getString(0);
            bytes = row.getLong(1);
        }
        if (bytes < 16 || bytes > max || path == null) throw new IOException("MEDIA_VERIFY_FAILED");
        CountDownLatch scanned = new CountDownLatch(1);
        final Uri[] scannedUri = new Uri[1];
        MediaScannerConnection.scanFile(context, new String[]{path}, new String[]{"video/mp4"}, (p, uri) -> {
            scannedUri[0] = uri;
            scanned.countDown();
        });
        if (!scanned.await(30, TimeUnit.SECONDS) || scannedUri[0] == null) throw new IOException("MEDIA_SCAN_FAILED");
        boolean notified = TaskNotificationReceiver.showMediaCompletion(context, media, name);
        return new JSONObject().put("mediaUri", media.toString()).put("devicePath", path).put("bytes", bytes)
                .put("reused", reused).put("scanned", true).put("notificationPosted", notified);
    }

    private static Uri download(ContentResolver resolver, Uri collection, URL url, String directory,
                                String name, long max, long remaining) throws Exception {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, directory);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri media = resolver.insert(collection, values);
        if (media == null) throw new IOException("MEDIA_INSERT_FAILED");
        boolean published = false;
        try {
            try (Cursor row = resolver.query(media, new String[]{"_display_name"}, null, null, null)) {
                if (row == null || !row.moveToFirst() || !name.equals(row.getString(0))) {
                    throw new IOException("MEDIA_NAME_CONFLICT");
                }
            }
            MediaDownload.Target target = new MediaDownload.Target() {
                @Override public OutputStream open() throws IOException {
                    OutputStream output = resolver.openOutputStream(media, "wt");
                    if (output == null) throw new IOException("MEDIA_WRITE_FAILED");
                    return output;
                }

                @Override public void verify(long bytes) throws IOException {
                    try (ParcelFileDescriptor descriptor = resolver.openFileDescriptor(media, "rw")) {
                        if (descriptor == null || descriptor.getStatSize() != bytes) {
                            throw new IOException("MEDIA_SIZE_MISMATCH");
                        }
                        try {
                            android.system.Os.fsync(descriptor.getFileDescriptor());
                        } catch (android.system.ErrnoException error) {
                            throw new IOException("MEDIA_WRITE_FAILED", error);
                        }
                    }
                    try (InputStream input = resolver.openInputStream(media)) {
                        if (input == null || !MediaDownload.header(input, bytes)) throw new IOException("MEDIA_INVALID_MP4");
                    }
                }
            };
            try {
                MediaDownload.fetch(url, Math.min(max, remaining), target, InetAddress::getAllByName,
                        PinnedMediaConnection::open, Thread::sleep);
            } catch (MediaDownload.Rejected failure) {
                if (remaining < max && "MEDIA_TOO_LARGE".equals(failure.getMessage())) {
                    throw new MediaDownload.Rejected("MEDIA_STORAGE_QUOTA");
                }
                throw failure;
            }
            ContentValues complete = new ContentValues();
            complete.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(media, complete, null, null) != 1) throw new IOException("MEDIA_PUBLISH_FAILED");
            published = true;
            return media;
        } finally {
            if (!published) {
                try {
                    resolver.delete(media, null, null);
                } catch (RuntimeException cleanup) {
                    Log.w("MediaDelivery", "Could not remove interrupted pending video");
                }
            }
        }
    }

    private static void verifyPublished(ContentResolver resolver, Uri media, long max) throws IOException {
        try (ParcelFileDescriptor descriptor = resolver.openFileDescriptor(media, "r");
             InputStream input = resolver.openInputStream(media)) {
            long size = descriptor == null ? -1 : descriptor.getStatSize();
            if (input == null || size < 16 || size > max || !MediaDownload.header(input, size)) {
                throw new IOException("MEDIA_EXISTING_INVALID");
            }
        }
    }

    @Override public Cursor query(Uri u,String[] p,String s,String[] a,String o) { throw new UnsupportedOperationException(); }
    @Override public String getType(Uri u) { return "application/vnd.taku.media-delivery+json"; }
    @Override public Uri insert(Uri u,ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u,String s,String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u,ContentValues v,String s,String[] a) { throw new UnsupportedOperationException(); }
}

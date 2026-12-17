package org.agentos.assistant;

import android.content.*;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Environment;
import android.os.StatFs;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Log;
import java.io.*;
import java.net.InetAddress;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Permission-checked background delivery. MediaStore IS_PENDING is the publication boundary. */
public final class MediaDeliveryProvider extends ContentProvider {
    private static final String PATH = "Movies/Taku/";
    private static final long CALLER_BYTES = 1024L * 1024 * 1024;
    private static final int CALLER_FILES = 128;
    private static final long HEADROOM_BYTES = 64L * 1024 * 1024;
    private long reservedBytes;
    private final MediaDeliveryJobs<JSONObject> jobs = new MediaDeliveryJobs<>();

    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        JSONObject response;
        try {
            Context context = getContext();
            int uid = Binder.getCallingUid();
            AppPermissionProvider.enforceLocal(context, uid, AppPermissionCatalog.SCOPE_TAKU_CONTROL);
            JSONObject result = switch (method) {
                case "save", "submit" -> submit(context, uid, arg, false);
                case "submit_native" -> {
                    if (!AppPermissionCatalog.isSystemOrShellUid(uid)
                            && !AppPermissionCatalog.isPlatformSignedUid(context, uid)) throw new SecurityException();
                    yield submit(context, uid, arg, true);
                }
                case "status" -> status(uid, arg);
                case "cancel" -> new JSONObject().put("cancelled", jobs.cancel(uid, jobId(arg)));
                case "cancel_native" -> {
                    if (!AppPermissionCatalog.isSystemOrShellUid(uid)
                            && !AppPermissionCatalog.isPlatformSignedUid(context, uid)) throw new SecurityException();
                    yield new JSONObject().put("cancelled", jobs.cancel(uid, jobId(arg), true));
                }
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

    private JSONObject submit(Context context, int uid, String arg, boolean nativeCall) throws Exception {
        if (arg == null || arg.length() > 10000) throw new MediaDownload.Rejected("INVALID_ARGUMENT");
        JSONObject request = new JSONObject(arg);
        Set<String> fields = nativeCall ? Set.of("url", "stableId", "maxBytes", "thread", "jobId")
                : Set.of("url", "stableId", "maxBytes");
        for (var keys = request.keys(); keys.hasNext(); ) {
            if (!fields.contains(keys.next())) {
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
        String thread = nativeCall ? request.optString("thread") : "";
        if (nativeCall && !thread.matches("[A-Za-z0-9_-]{1,120}"))
            throw new MediaDownload.Rejected("INVALID_ARGUMENT");
        String id = nativeCall ? jobId(request.optString("jobId")) : UUID.randomUUID().toString();
        boolean shared = AppPermissionCatalog.isSystemOrShellUid(uid) || AppPermissionCatalog.isPlatformSignedUid(context, uid);
        String directory = shared ? PATH : privatePath(uid);
        String accepted = jobs.start(new MediaDeliveryJobs.Caller(uid, thread), id, directory + name,
                () -> save(context, uid, shared, directory, url, name, max));
        return new JSONObject().put("jobId", accepted).put("state", "pending");
    }

    private static String jobId(String id) throws MediaDownload.Rejected {
        if (id == null || !id.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"))
            throw new MediaDownload.Rejected("INVALID_ARGUMENT");
        return id;
    }

    private JSONObject status(int uid, String id) throws Exception {
        MediaDeliveryJobs.Outcome<JSONObject> outcome = jobs.status(uid, jobId(id));
        if (outcome == null) return new JSONObject().put("state", "pending");
        if (outcome.failure() != null) throw outcome.failure();
        return new JSONObject().put("state", "complete").put("receipt", outcome.result());
    }

    private static String privatePath(int uid) {
        return PATH + "Caller-" + uid + "/";
    }

    private JSONObject save(Context context, int uid, boolean shared, String directory,
                            URL url, String name, long max) throws Exception {
        requireActive();
        ContentResolver resolver = context.getContentResolver();
        Uri collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        Set<String> directories = new LinkedHashSet<>();
        directories.add(directory);
        if (shared) {
            // Before the common directory, shell and system could already have saved this ID.
            directories.add(privatePath(1000));
            directories.add(privatePath(2000));
            if (uid != 0) directories.add(privatePath(uid));
        }
        Bundle query = new Bundle();
        String parameters = String.join(",", Collections.nCopies(directories.size(), "?"));
        String where = "relative_path IN (" + parameters + ") AND owner_package_name=?";
        ArrayList<String> values = new ArrayList<>(directories);
        values.add(context.getPackageName());
        if (shared) {
            where += " AND _display_name=?";
            values.add(name);
        }
        query.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, where);
        query.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, values.toArray(new String[0]));
        query.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
        ArrayList<Uri> stale = new ArrayList<>();
        Uri media = null;
        int files = 0;
        long remaining = shared ? max : CALLER_BYTES;
        try (Cursor rows = resolver.query(collection,
                new String[]{"_id", "_size", "is_pending", "_display_name", "relative_path"}, query, null)) {
            if (rows == null) throw new IOException("MEDIA_STORAGE_UNAVAILABLE");
            while (rows.moveToNext()) {
                Uri item = ContentUris.withAppendedId(collection, rows.getLong(0));
                boolean sameName = name.equals(rows.getString(3));
                if (rows.getInt(2) != 0) {
                    // Never remove another active target's pending row in the common directory.
                    if (sameName) stale.add(item);
                    continue;
                }
                if (sameName && (media == null || directory.equals(rows.getString(4)))) media = item;
                if (!shared) {
                    files++;
                    remaining -= Math.min(remaining, Math.max(0, rows.getLong(1)));
                }
            }
        }
        requireActive();
        for (Uri interrupted : stale) {
            if (resolver.delete(interrupted, null, null) != 1) throw new IOException("MEDIA_STORAGE_UNAVAILABLE");
        }
        boolean reused = media != null;
        if (reused) {
            verifyPublished(resolver, media, max);
        } else {
            if (!shared && (files >= CALLER_FILES || remaining < 16))
                throw new MediaDownload.Rejected("MEDIA_STORAGE_QUOTA");
            long quota = Math.min(max, remaining);
            long booked = reserveStorage(quota);
            try {
                media = download(resolver, collection, url, directory, name, booked);
            } catch (MediaDownload.Rejected failure) {
                if ("MEDIA_TOO_LARGE".equals(failure.getMessage()) && booked < max) {
                    throw new MediaDownload.Rejected(booked < quota ? "MEDIA_STORAGE_LOW" : "MEDIA_STORAGE_QUOTA");
                }
                throw failure;
            } finally {
                releaseStorage(booked);
            }
        }
        requireActive();
        String path;
        String galleryPath;
        long bytes;
        try (Cursor row = resolver.query(media, new String[]{"_data", "_size", "is_pending", "relative_path", "_display_name"},
                null, null, null)) {
            if (row == null || !row.moveToFirst() || row.getInt(2) != 0) throw new IOException("MEDIA_VERIFY_FAILED");
            path = row.getString(0);
            bytes = row.getLong(1);
            galleryPath = row.getString(3) + row.getString(4);
        }
        if (bytes < 16 || bytes > max || path == null) throw new IOException("MEDIA_VERIFY_FAILED");
        CountDownLatch scanned = new CountDownLatch(1);
        final Uri[] scannedUri = new Uri[1];
        MediaScannerConnection.scanFile(context, new String[]{path}, new String[]{"video/mp4"}, (p, uri) -> {
            scannedUri[0] = uri;
            scanned.countDown();
        });
        if (!scanned.await(30, TimeUnit.SECONDS) || scannedUri[0] == null) throw new IOException("MEDIA_SCAN_FAILED");
        requireActive();
        boolean notified = TaskNotificationReceiver.showMediaCompletion(context, media, galleryPath);
        return new JSONObject().put("mediaUri", media.toString()).put("devicePath", path).put("bytes", bytes)
                .put("reused", reused).put("scanned", true).put("notificationPosted", notified);
    }

    private static void requireActive() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }

    private synchronized long reserveStorage(long requested) throws IOException {
        long bytes = new StatFs(Environment.getExternalStorageDirectory().getPath()).getAvailableBytes();
        long share = Math.min(requested, bytes - HEADROOM_BYTES - reservedBytes);
        if (share < 16) throw new MediaDownload.Rejected("MEDIA_STORAGE_LOW");
        reservedBytes += share;
        return share;
    }

    private synchronized void releaseStorage(long amount) {
        reservedBytes -= amount;
    }

    private static Uri download(ContentResolver resolver, Uri collection, URL url, String directory,
                                String name, long max) throws Exception {
        requireActive();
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
            MediaDownload.fetch(url, max, target, InetAddress::getAllByName,
                    PinnedMediaConnection::open, Thread::sleep);
            requireActive();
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

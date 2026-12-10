package org.agentos.assistant;

import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.system.Os;
import android.system.OsConstants;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.util.HashMap;
import java.io.File;
import java.io.FileOutputStream;
import java.util.concurrent.Semaphore;

/** Trusted callers read published images through the assistant's existing MediaStore access.
 * Materialize metadata and proxy bytes: never hand the worker MediaProvider Binder handles,
 * FUSE descriptors, filesystem access, writes, or a general-purpose privileged resolver.
 */
public final class PhotoLibraryProvider extends ContentProvider {
    private static final String AUTHORITY = "org.agentos.assistant.photos";
    private static final Uri IMAGES = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
    private final Semaphore readers = new Semaphore(2);

    @Override public boolean onCreate() { return true; }

    private void enforceCaller() {
        int uid = Binder.getCallingUid();
        if (uid != 0 && uid != android.os.Process.SYSTEM_UID && uid != android.os.Process.SHELL_UID
                && getContext().getPackageManager().checkSignatures(android.os.Process.SYSTEM_UID, uid)
                    != android.content.pm.PackageManager.SIGNATURE_MATCH)
            throw new SecurityException("PHOTO_TRUSTED_CALLER_REQUIRED");
    }

    private PhotoLibraryQuery scope(Uri uri, boolean item) {
        if (!"content".equals(uri.getScheme()) || !AUTHORITY.equals(uri.getAuthority())
                || uri.getFragment() != null) throw new IllegalArgumentException("PHOTO_INVALID_URI");
        var path = uri.getPathSegments();
        if (path.isEmpty() || !path.get(0).equals("images") || path.size() > 2 || item && path.size() != 2)
            throw new IllegalArgumentException("PHOTO_INVALID_URI");
        var params = new HashMap<String, String>();
        for (String key : uri.getQueryParameterNames()) {
            if (uri.getQueryParameters(key).size() != 1) throw new IllegalArgumentException("PHOTO_INVALID_FILTER");
            params.put(key, uri.getQueryParameter(key));
        }
        return new PhotoLibraryQuery(path.size() == 2 ? path.get(1) : null, params);
    }

    private Cursor read(PhotoLibraryQuery scope) {
        Bundle args = new Bundle();
        args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, scope.selection);
        args.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, scope.arguments);
        args.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "_id ASC");
        args.putInt(ContentResolver.QUERY_ARG_LIMIT, scope.limit);
        Cursor cursor = getContext().getContentResolver().query(IMAGES, PhotoLibraryQuery.COLUMNS, args, null);
        if (cursor == null) throw new IllegalStateException("PHOTO_SOURCE_UNAVAILABLE");
        return cursor;
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        enforceCaller();
        if (projection != null || selection != null || args != null || order != null)
            throw new IllegalArgumentException("PHOTO_USE_URI_FILTERS");
        PhotoLibraryQuery scope = scope(uri, false);
        long identity = Binder.clearCallingIdentity();
        try (Cursor source = read(scope)) {
            MatrixCursor result = new MatrixCursor(PhotoLibraryQuery.COLUMNS);
            while (result.getCount() < scope.limit && source.moveToNext()) {
                Object[] row = new Object[PhotoLibraryQuery.COLUMNS.length];
                for (int i = 0; i < row.length; i++) row[i] = source.isNull(i) ? null : source.getString(i);
                result.addRow(row);
            }
            return result;
        } finally { Binder.restoreCallingIdentity(identity); }
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        enforceCaller();
        if (!"r".equals(mode)) throw new FileNotFoundException("PHOTO_READ_ONLY");
        PhotoLibraryQuery scope = scope(uri, true);
        if (!readers.tryAcquire()) throw new FileNotFoundException("PHOTO_READ_BUSY");
        long identity = Binder.clearCallingIdentity();
        File temporary = null;
        ParcelFileDescriptor reader = null;
        try (Cursor source = read(scope)) {
            if (!source.moveToFirst()) throw new FileNotFoundException("PHOTO_NOT_FOUND");
            long size = source.getLong(5);
            if (size <= 0 || size > PhotoLibraryQuery.MAX_BYTES) throw new FileNotFoundException("PHOTO_SIZE_LIMIT");
            Uri media = ContentUris.withAppendedId(IMAGES, source.getLong(0));
            // A worker cannot read the app-domain FIFO or a FUSE fd under Enforcing.
            // Use the existing shared runtime data type, never broaden storage policy.
            // Unlink before copying so no named photo cache survives or can be reopened.
            File candidate = new File("/data/local/agentos/tmp", "photo-read-" + java.util.UUID.randomUUID());
            var writable = Os.open(candidate.getPath(), OsConstants.O_RDWR | OsConstants.O_CREAT
                    | OsConstants.O_EXCL | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC, 0600);
            temporary = candidate;
            try (FileOutputStream output = new FileOutputStream(writable);
                    InputStream input = getContext().getContentResolver().openInputStream(media)) {
                // The worker shares this directory. Never follow a substituted symlink,
                // and verify both fds refer to our exclusively created file before unlinking.
                var readable = Os.open(temporary.getPath(), OsConstants.O_RDONLY
                        | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC, 0);
                try {
                    var written = Os.fstat(writable); var opened = Os.fstat(readable);
                    if (written.st_dev != opened.st_dev || written.st_ino != opened.st_ino)
                        throw new java.io.IOException("PHOTO_STAGE_CHANGED");
                    reader = ParcelFileDescriptor.dup(readable);
                } finally { Os.close(readable); }
                if (!temporary.delete()) throw new java.io.IOException("PHOTO_STAGE_UNAVAILABLE");
                temporary = null;
                if (input == null) throw new FileNotFoundException("PHOTO_NOT_FOUND");
                byte[] buffer = new byte[32768]; long total = 0;
                for (int n; (n = input.read(buffer)) != -1;) {
                    total += n;
                    if (total > PhotoLibraryQuery.MAX_BYTES) throw new java.io.IOException("PHOTO_SIZE_LIMIT");
                    output.write(buffer, 0, n);
                }
                if (total != size) throw new java.io.IOException("PHOTO_CHANGED_DURING_READ");
                output.flush();
            }
            ParcelFileDescriptor result = reader;
            reader = null;
            return result;
        } catch (Exception error) {
            if (error instanceof FileNotFoundException) throw (FileNotFoundException) error;
            throw new FileNotFoundException("PHOTO_READ_UNAVAILABLE");
        } finally {
            if (reader != null) try { reader.close(); } catch (Exception ignored) { }
            if (temporary != null) temporary.delete();
            Binder.restoreCallingIdentity(identity);
            readers.release();
        }
    }

    @Override public String getType(Uri uri) { enforceCaller(); scope(uri, false); return "image/*"; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException("PHOTO_READ_ONLY"); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException("PHOTO_READ_ONLY"); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException("PHOTO_READ_ONLY"); }
}

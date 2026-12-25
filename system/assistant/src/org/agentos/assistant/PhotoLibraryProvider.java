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
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import java.io.Closeable;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.json.JSONObject;

/** Trusted callers use bounded MediaStore operations through call(). The legacy image reads
 * materialize metadata and proxy bytes: never hand the worker MediaProvider Binder handles,
 * FUSE descriptors, filesystem access, writable fds, or a general-purpose privileged resolver.
 */
public final class PhotoLibraryProvider extends ContentProvider {
    private static final String AUTHORITY = "org.agentos.assistant.photos";
    private static final Uri IMAGES = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
    private static final long READ_TIMEOUT_MS = 30_000;
    private static final long SPACE_RESERVE_BYTES = 64L * 1024 * 1024;
    private static final File STAGING = new File("/data/local/agentos/tmp/photos");
    private final ReadWorkers readers = new ReadWorkers();
    private final Object allocationLock = new Object();

    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        enforceCaller();
        JSONObject answer;
        try {
            int uid = Binder.getCallingUid();
            JSONObject input = NativeAppAccess.parseRequest(arg, 32_000);
            long identity = Binder.clearCallingIdentity();
            try { answer = NativeAppAccess.ok(PhotosStore.dispatch(uid, getContext(), method, input)); }
            finally { Binder.restoreCallingIdentity(identity); }
        } catch (Exception failure) {
            String code = failure instanceof SecurityException ? "PHOTO_PERMISSION_DENIED" : failure.getMessage();
            if (code == null || !code.matches("[A-Z][A-Z0-9_]{2,80}")) code = "PHOTO_PROVIDER_ERROR";
            // Exception messages and stack traces may contain user filenames or source paths.
            if (!(failure instanceof IllegalArgumentException || failure instanceof SecurityException))
                Log.w("TakuPhotos", "Media operation failed (" + failure.getClass().getSimpleName() + ")");
            answer = NativeAppAccess.error(code, code);
        }
        Bundle out = new Bundle(); out.putString("result", answer.toString()); return out;
    }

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
        long caller = ((long) Binder.getCallingUid() << 32) | Integer.toUnsignedLong(Binder.getCallingPid());
        // The dedicated worker starts with the assistant's identity, after checking the real caller above.
        return readers.read(caller, READ_TIMEOUT_MS, deadline -> copyPhoto(scope, deadline));
    }

    private ParcelFileDescriptor copyPhoto(PhotoLibraryQuery scope, ReadDeadline deadline)
            throws IOException {
        Uri media;
        long size;
        try (Cursor source = read(scope)) {
            deadline.check();
            if (!source.moveToFirst()) throw new FileNotFoundException("PHOTO_NOT_FOUND");
            size = source.getLong(5);
            if (size <= 0 || size > PhotoLibraryQuery.MAX_BYTES)
                throw new FileNotFoundException("PHOTO_SIZE_LIMIT");
            media = ContentUris.withAppendedId(IMAGES, source.getLong(0));
        }

        InputStream stream;
        try {
            deadline.check();
            stream = getContext().getContentResolver().openInputStream(media);
        } catch (FileNotFoundException unavailable) {
            deadline.check();
            throw new FileNotFoundException("PHOTO_NOT_FOUND");
        }
        if (stream == null) throw new FileNotFoundException("PHOTO_NOT_FOUND");

        File temporary = null;
        FileDescriptor writable = null;
        ParcelFileDescriptor reader = null;
        // Match the existing agent runtime file type. A worker cannot read a FUSE FD or an
        // app-domain pipe under Enforcing. Remove the staging name before allocating or copying.
        try {
            try (InputStream input = stream) {
                deadline.check();
                ensureStagingDirectory();
                File candidate = new File(STAGING, "photo-read-" + UUID.randomUUID());
                writable = Os.open(candidate.getPath(), OsConstants.O_RDWR | OsConstants.O_CREAT
                        | OsConstants.O_EXCL | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC, 0600);
                temporary = candidate;
                FileDescriptor readable = Os.open(candidate.getPath(), OsConstants.O_RDONLY
                        | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC, 0);
                try {
                    var written = Os.fstat(writable);
                    var opened = Os.fstat(readable);
                    if (written.st_dev != opened.st_dev || written.st_ino != opened.st_ino)
                        throw new FileNotFoundException("PHOTO_STAGE_CHANGED");
                    reader = ParcelFileDescriptor.dup(readable);
                } finally {
                    Os.close(readable);
                }
                if (!candidate.delete()) throw new FileNotFoundException("PHOTO_STAGE_UNAVAILABLE");
                temporary = null;
                reserveSpace(writable, size, deadline);

                try (FileOutputStream output = new FileOutputStream(writable)) {
                    byte[] buffer = new byte[32768];
                    long total = 0;
                    while (true) {
                        deadline.check();
                        int count = input.read(buffer);
                        deadline.check();
                        if (count == -1) break;
                        total += count;
                        if (total > size) throw new FileNotFoundException("PHOTO_CHANGED_DURING_READ");
                        output.write(buffer, 0, count);
                    }
                    if (total != size) throw new FileNotFoundException("PHOTO_CHANGED_DURING_READ");
                }
                deadline.check();
            }
            ParcelFileDescriptor result = reader;
            reader = null;
            return result;
        } catch (ErrnoException error) {
            String code = error.errno == OsConstants.ENOSPC || error.errno == OsConstants.EDQUOT
                    ? "PHOTO_NO_SPACE" : "PHOTO_STAGE_UNAVAILABLE";
            throw new FileNotFoundException(code);
        } finally {
            closeQuietly(reader);
            if (temporary != null) temporary.delete();
            // FileOutputStream does not own an externally supplied Android FileDescriptor.
            if (writable != null && writable.valid()) {
                try { Os.close(writable); } catch (ErrnoException ignored) { }
            }
        }
    }

    private static void ensureStagingDirectory() throws ErrnoException, FileNotFoundException {
        try {
            Os.mkdir(STAGING.getPath(), 0700);
        } catch (ErrnoException error) {
            if (error.errno != OsConstants.EEXIST) throw error;
        }
        var directory = Os.lstat(STAGING.getPath());
        if (!OsConstants.S_ISDIR(directory.st_mode) || directory.st_uid != android.os.Process.myUid()
                || (directory.st_mode & 0777) != 0700)
            throw new FileNotFoundException("PHOTO_STAGE_UNAVAILABLE");
    }

    private void reserveSpace(FileDescriptor writable, long size, ReadDeadline deadline)
            throws ErrnoException, FileNotFoundException {
        synchronized (allocationLock) {
            deadline.check();
            var storage = Os.fstatvfs(writable);
            if (storage.f_frsize <= 0 || storage.f_bavail < (size + SPACE_RESERVE_BYTES + storage.f_frsize - 1)
                    / storage.f_frsize) throw new FileNotFoundException("PHOTO_NO_SPACE");
            // Allocate under the same lock so simultaneous copies see each other's reservation.
            Os.posix_fallocate(writable, 0, size);
        }
    }

    private static void closeQuietly(Closeable descriptor) {
        if (descriptor != null) try { descriptor.close(); } catch (IOException ignored) { }
    }

    interface ReadDeadline {
        void check() throws FileNotFoundException;
    }

    interface SnapshotCopy<T extends Closeable> {
        T copy(ReadDeadline deadline) throws IOException;
    }

    static final class ReadWorkers {
        private static final int MAX_READS = 2;
        private final Semaphore capacity = new Semaphore(MAX_READS);
        private final Set<Long> activeCallers = ConcurrentHashMap.newKeySet();
        private final ExecutorService executor = Executors.newFixedThreadPool(MAX_READS, work -> {
            Thread thread = new Thread(work, "PhotoLibraryRead");
            thread.setDaemon(true);
            return thread;
        });

        <T extends Closeable> T read(long caller, long timeoutMs, SnapshotCopy<T> copy)
                throws FileNotFoundException {
            if (!activeCallers.add(caller)) throw new FileNotFoundException("PHOTO_READ_BUSY");
            if (!capacity.tryAcquire()) {
                activeCallers.remove(caller);
                throw new FileNotFoundException("PHOTO_READ_BUSY");
            }
            CompletableFuture<T> completed = new CompletableFuture<>();
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            executor.execute(() -> {
                try {
                    T descriptor;
                    try {
                        descriptor = copy.copy(() -> {
                            if (completed.isCancelled() || System.nanoTime() - deadline >= 0)
                                throw new FileNotFoundException("PHOTO_READ_TIMEOUT");
                        });
                    } finally {
                        capacity.release();
                        activeCallers.remove(caller);
                    }
                    if (!completed.complete(descriptor)) closeQuietly(descriptor);
                } catch (Exception error) {
                    completed.completeExceptionally(error);
                }
            });
            try {
                return completed.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            } catch (InterruptedException error) {
                discard(completed);
                Thread.currentThread().interrupt();
                throw new FileNotFoundException("PHOTO_READ_UNAVAILABLE");
            } catch (TimeoutException error) {
                discard(completed);
                throw new FileNotFoundException("PHOTO_READ_TIMEOUT");
            } catch (ExecutionException error) {
                if (error.getCause() instanceof FileNotFoundException expected) throw expected;
                if (error.getCause() instanceof IllegalStateException state
                        && "PHOTO_SOURCE_UNAVAILABLE".equals(state.getMessage()))
                    throw new FileNotFoundException("PHOTO_SOURCE_UNAVAILABLE");
                throw new FileNotFoundException("PHOTO_READ_UNAVAILABLE");
            }
        }

        private static <T extends Closeable> void discard(CompletableFuture<T> completed) {
            // A blocked MediaStore call can outlive the request. Its slot is held until it exits,
            // and its staged snapshot is closed if it finishes during or after the timeout.
            if (!completed.cancel(false)) {
                try { closeQuietly(completed.getNow(null)); } catch (CompletionException ignored) { }
            }
        }
    }

    @Override public String getType(Uri uri) { enforceCaller(); scope(uri, false); return "image/*"; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException("PHOTO_READ_ONLY"); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException("PHOTO_READ_ONLY"); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException("PHOTO_READ_ONLY"); }
}

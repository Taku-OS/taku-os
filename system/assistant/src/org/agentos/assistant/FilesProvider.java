package org.agentos.assistant;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.OperationCanceledException;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.json.JSONObject;

/** Trusted, scoped metadata and read-only snapshots; no raw MediaProvider descriptors escape. */
public final class FilesProvider extends ContentProvider {
    private static final File STAGING = new File("/data/local/agentos/tmp/files");
    private static final long SPACE_RESERVE_BYTES = 64L * 1024 * 1024;
    private static final FilesSnapshotBudget SNAPSHOTS = new FilesSnapshotBudget();
    private final Semaphore readers = new Semaphore(2);
    private final Object allocationLock = new Object();

    @Override public boolean onCreate() { return true; }

    private void enforceCaller() {
        NativeAppAccess.enforceTrustedCaller(getContext(), Binder.getCallingUid(), "FILES_PERMISSION_DENIED");
    }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        enforceCaller();
        JSONObject answer;
        try {
            int uid = Binder.getCallingUid();
            JSONObject input = NativeAppAccess.parseRequest(arg, 32_000);
            long identity = Binder.clearCallingIdentity();
            try { answer = NativeAppAccess.ok(FilesStore.dispatch(uid, new FilesStore.Device(getContext().getContentResolver()), method, input)); }
            finally { Binder.restoreCallingIdentity(identity); }
        } catch (Exception failure) {
            String code = errorCode(failure);
            answer = NativeAppAccess.error(code, code);
        }
        Bundle out = new Bundle(); out.putString("result", answer.toString()); return out;
    }

    static long itemId(Uri uri) {
        if (uri == null || !uri.toString().matches("content://org\\.agentos\\.assistant\\.files/items/[1-9][0-9]*"))
            throw new IllegalArgumentException("FILES_INVALID_URI");
        try { return Long.parseLong(uri.getLastPathSegment()); }
        catch (NumberFormatException invalid) { throw new IllegalArgumentException("FILES_INVALID_URI"); }
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        enforceCaller();
        return openSnapshot(uri, mode, null);
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode, CancellationSignal signal) throws FileNotFoundException {
        enforceCaller();
        return openSnapshot(uri, mode, signal);
    }

    private ParcelFileDescriptor openSnapshot(Uri uri, String mode, CancellationSignal signal) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("FILES_READ_ONLY");
        int uid = Binder.getCallingUid();
        long id = itemId(uri);
        if (signal != null) signal.throwIfCanceled();
        if (!readers.tryAcquire()) throw new FileNotFoundException("FILE_READ_BUSY");
        long identity = Binder.clearCallingIdentity();
        try {
            FilesStore.Source source = new FilesStore.Device(getContext().getContentResolver());
            FilesLogic.FileItem row = FilesStore.get(source, id, false);
            return SNAPSHOTS.open(uid, row.sizeBytes(), release -> snapshot(source, row, signal, release));
        } catch (OperationCanceledException cancelled) { throw cancelled; }
        catch (SecurityException denied) { throw new SecurityException("FILES_PERMISSION_DENIED"); }
        catch (Exception failure) { throw new FileNotFoundException(errorCode(failure)); }
        finally { Binder.restoreCallingIdentity(identity); readers.release(); }
    }

    private ParcelFileDescriptor snapshot(FilesStore.Source source, FilesLogic.FileItem row,
            CancellationSignal signal, Runnable release) throws IOException {
        long id = row.fileId(), size = row.sizeBytes();
        if (signal != null) signal.throwIfCanceled();
        File temporary = null;
        FileDescriptor writable = null;
        ParcelFileDescriptor reader = null;
        boolean complete = false;
        try {
            try (InputStream input = source.open(id)) {
                if (input == null) throw new FileNotFoundException("FILE_NOT_FOUND");
                ensureStagingDirectory();
                File candidate = new File(STAGING, "file-read-" + UUID.randomUUID());
                writable = Os.open(candidate.getPath(), OsConstants.O_RDWR | OsConstants.O_CREAT | OsConstants.O_EXCL
                        | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC, 0600);
                temporary = candidate;
                // A managed read-only descriptor signals remote close or process death. Verify
                // that the reopened file is still the inode we created before unlinking and writing.
                reader = ParcelFileDescriptor.open(candidate, ParcelFileDescriptor.MODE_READ_ONLY,
                        new Handler(Looper.getMainLooper()), error -> release.run());
                var written = Os.fstat(writable);
                var opened = Os.fstat(reader.getFileDescriptor());
                if (written.st_dev != opened.st_dev || written.st_ino != opened.st_ino) throw new FileNotFoundException("FILE_STAGE_CHANGED");
                if (!candidate.delete()) throw new FileNotFoundException("FILE_STAGE_UNAVAILABLE");
                temporary = null;
                synchronized (allocationLock) {
                    var storage = Os.fstatvfs(writable);
                    if (storage.f_frsize <= 0 || storage.f_bavail < (size + SPACE_RESERVE_BYTES + storage.f_frsize - 1) / storage.f_frsize)
                        throw new FileNotFoundException("FILE_NO_SPACE");
                    Os.posix_fallocate(writable, 0, size);
                }
                try (FileOutputStream output = new FileOutputStream(writable)) {
                    byte[] buffer = new byte[32768];
                    long total = 0;
                    for (int count; (count = input.read(buffer)) != -1;) {
                        if (signal != null) signal.throwIfCanceled();
                        total += count;
                        if (total > size) throw new FileNotFoundException("FILE_CHANGED_DURING_READ");
                        output.write(buffer, 0, count);
                    }
                    if (total != size || !FilesStore.get(source, id, false).equals(row))
                        throw new FileNotFoundException("FILE_CHANGED_DURING_READ");
                }
                // Close input before transferring ownership, so a failing close cannot leak the snapshot.
            }
            if (signal != null) signal.throwIfCanceled();
            complete = true;
            return reader;
        } catch (ErrnoException error) {
            throw new FileNotFoundException(error.errno == OsConstants.ENOSPC || error.errno == OsConstants.EDQUOT
                    ? "FILE_NO_SPACE" : "FILE_STAGE_UNAVAILABLE");
        } catch (IOException | RuntimeException failure) {
            if (failure instanceof FileNotFoundException && !String.valueOf(failure.getMessage()).matches("[A-Z][A-Z0-9_]{2,80}"))
                throw new FileNotFoundException("FILE_NOT_FOUND");
            throw failure;
        } finally {
            if (!complete && reader != null) try { reader.close(); } catch (IOException ignored) { }
            if (temporary != null) temporary.delete();
            // Android FileOutputStream does not own an externally supplied descriptor.
            if (writable != null && writable.valid()) try { Os.close(writable); } catch (ErrnoException ignored) { }
        }
    }

    private static void ensureStagingDirectory() throws ErrnoException, FileNotFoundException {
        try { Os.mkdir(STAGING.getPath(), 0700); }
        catch (ErrnoException error) { if (error.errno != OsConstants.EEXIST) throw error; }
        var directory = Os.lstat(STAGING.getPath());
        if (!OsConstants.S_ISDIR(directory.st_mode) || directory.st_uid != android.os.Process.myUid() || (directory.st_mode & 0777) != 0700)
            throw new FileNotFoundException("FILE_STAGE_UNAVAILABLE");
    }

    private static String errorCode(Exception failure) {
        String code = failure instanceof SecurityException ? "FILES_PERMISSION_DENIED" : failure.getMessage();
        boolean safe = code != null && code.matches("[A-Z][A-Z0-9_]{2,80}");
        // Never log arguments, filenames, paths, exception messages or stack traces.
        if (!safe || !(failure instanceof IllegalArgumentException || failure instanceof SecurityException || failure instanceof FileNotFoundException))
            Log.w("TakuFiles", "Files operation failed (" + failure.getClass().getSimpleName() + ")");
        return safe ? code : "FILES_PROVIDER_ERROR";
    }

    @Override public String getType(Uri uri) {
        enforceCaller();
        long id = itemId(uri), identity = Binder.clearCallingIdentity();
        try { return FilesStore.get(new FilesStore.Device(getContext().getContentResolver()), id, false).mimeType(); }
        catch (SecurityException denied) { throw new SecurityException("FILES_PERMISSION_DENIED"); }
        finally { Binder.restoreCallingIdentity(identity); }
    }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String sort) { enforceCaller(); throw new UnsupportedOperationException("Use call"); }
    @Override public Uri insert(Uri u, ContentValues v) { enforceCaller(); throw new UnsupportedOperationException("Use call"); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { enforceCaller(); throw new UnsupportedOperationException("Use call"); }
    @Override public int delete(Uri u, String s, String[] a) { enforceCaller(); throw new UnsupportedOperationException("Use call"); }
}

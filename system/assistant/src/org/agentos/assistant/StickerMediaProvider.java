package org.agentos.assistant;

import android.content.ContentProvider;
import android.content.ContentProviderClient;
import android.content.ContentValues;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.pm.Signature;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;
import android.os.UserHandle;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.UUID;

/**
 * System-side adapter for the separately authorized Sticker Lab test APK.
 * No file paths, caller-selected destinations, SQL, external cursors or foreign FDs cross the boundary.
 */
public final class StickerMediaProvider extends ContentProvider {
    private static final String AUTH = "org.agentos.assistant.stickers";
    private static final String TARGET = StickerMediaScope.TARGET;
    private static final String BASE = "content://" + TARGET;
    private static final File STAGING = new File("/data/local/agentos/tmp/photos");
    private static final long TIMEOUT = 30_000L;
    private final StickerMediaScope.Handles handles = new StickerMediaScope.Handles();
    private final PhotoLibraryProvider.ReadWorkers workers = new PhotoLibraryProvider.ReadWorkers();

    @Override public boolean onCreate() { return true; }

    private int caller(Uri uri) {
        int uid = Binder.getCallingUid();
        if (uid != 0 && uid != android.os.Process.SYSTEM_UID && uid != android.os.Process.SHELL_UID
                && (!UserHandle.getUserHandleForUid(uid).equals(android.os.Process.myUserHandle())
                || getContext().getPackageManager().checkSignatures(android.os.Process.SYSTEM_UID, uid)
                    != PackageManager.SIGNATURE_MATCH))
            throw new SecurityException("STICKER_TRUSTED_CALLER_REQUIRED");
        if (!"content".equals(uri.getScheme()) || !AUTH.equals(uri.getEncodedAuthority())
                || uri.getEncodedFragment() != null)
            throw new IllegalArgumentException("STICKER_BAD_URI");
        return uid;
    }

    private PackageInfo checkTarget() throws FileNotFoundException {
        PackageManager pm = getContext().getPackageManager();
        try {
            ProviderInfo info = pm.resolveContentProvider(TARGET, 0);
            PackageInfo pkg = pm.getPackageInfo(TARGET, PackageManager.GET_SIGNING_CERTIFICATES);
            if (info == null || info.applicationInfo == null || pkg.applicationInfo == null
                    || info.applicationInfo.uid != pkg.applicationInfo.uid || !info.enabled
                    || !info.exported || !TARGET.equals(pkg.packageName) || pkg.signingInfo == null)
                throw new FileNotFoundException("STICKER_HELPER_UNAVAILABLE");
            Signature[] signers = pkg.signingInfo.getApkContentsSigners();
            if (signers == null || signers.length != 1 || !StickerMediaScope.pinned(info.authority,
                    info.packageName, info.name, signers.length,
                    MessageDigest.getInstance("SHA-256").digest(signers[0].toByteArray())))
                throw new FileNotFoundException("STICKER_HELPER_UNTRUSTED");
            return pkg;
        } catch (PackageManager.NameNotFoundException | NoSuchAlgorithmException error) {
            throw new FileNotFoundException("STICKER_HELPER_UNAVAILABLE");
        }
    }

    private ContentProviderClient connect() throws FileNotFoundException {
        checkTarget();
        ContentProviderClient client = getContext().getContentResolver().acquireUnstableContentProviderClient(TARGET);
        if (client == null) throw new FileNotFoundException("STICKER_HELPER_UNAVAILABLE");
        return client;
    }

    private static FileNotFoundException failed(Exception error) {
        String detail = error.getMessage();
        if (detail != null && detail.matches("[A-Z_]{3,60}")) return new FileNotFoundException(detail);
        return new FileNotFoundException("STICKER_HELPER_TRANSACTION_FAILED");
    }

    private static long request(int uid) {
        return ((long) uid << 32) | Integer.toUnsignedLong(Binder.getCallingPid());
    }

    @Override public Cursor query(Uri uri, String[] columns, String sql, String[] args, String order) {
        int uid = caller(uri);
        return queryMedia(uid, uri, columns, sql, args, order, null);
    }

    @Override public Cursor query(Uri uri, String[] columns, String sql, String[] args, String order,
            CancellationSignal signal) {
        return queryMedia(caller(uri), uri, columns, sql, args, order, signal);
    }

    private Cursor queryMedia(int uid, Uri uri, String[] columns, String sql, String[] args, String order,
            CancellationSignal signal) {
        if (!"/media".equals(uri.getEncodedPath()) || columns != null || sql != null || args != null || order != null)
            throw new IllegalArgumentException("STICKER_USE_URI_FILTERS");
        var scope = new StickerMediaScope(uri.getEncodedQuery());
        // Use fresh workers so the downstream service always sees the assistant's own identity.
        try {
            return workers.read(request(uid), TIMEOUT, deadline -> list(uid, scope, cancellable(deadline, signal)));
        } catch (FileNotFoundException error) {
            throw new IllegalStateException(error.getMessage());
        }
    }

    private static PhotoLibraryProvider.ReadDeadline cancellable(PhotoLibraryProvider.ReadDeadline deadline,
            CancellationSignal signal) {
        return () -> {
            deadline.check();
            if (signal != null && signal.isCanceled()) throw new FileNotFoundException("STICKER_CANCELLED");
        };
    }

    private static void pause(PhotoLibraryProvider.ReadDeadline deadline) throws FileNotFoundException {
        deadline.check();
        try { Thread.sleep(50); }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new FileNotFoundException("STICKER_CANCELLED");
        }
        deadline.check();
    }

    private static void cancel(ContentProviderClient client, String job) {
        if (job == null) return;
        try { client.call("cancel", job, null); }
        catch (RemoteException | RuntimeException ignored) { } // The companion enforces its own deadline.
    }

    private MatrixCursor list(int uid, StickerMediaScope scope, PhotoLibraryProvider.ReadDeadline deadline)
            throws FileNotFoundException {
        Uri source = Uri.parse(BASE + "/media?" + scope.canonical);
        try (ContentProviderClient client = connect()) {
            long version = checkTarget().getLongVersionCode();
            if (version < 3 && scope.canonical.contains("&recent="))
                throw new FileNotFoundException("STICKER_HELPER_UPDATE_REQUIRED");
            String job = null;
            try {
                while (true) {
                    deadline.check();
                    try (Cursor rows = client.query(source, null, null, null, null)) {
                        if (rows == null) throw new FileNotFoundException("STICKER_BAD_CURSOR");
                        if (version >= 4 && Arrays.equals(new String[]{"job"}, rows.getColumnNames())) {
                            if (!rows.moveToFirst()) throw new FileNotFoundException("STICKER_BAD_JOB");
                            job = StickerMediaScope.job(rows.getString(0), job);
                            if (rows.moveToNext()) throw new FileNotFoundException("STICKER_BAD_JOB");
                            source = Uri.parse(BASE + "/jobs/" + job);
                        } else {
                            if (version >= 4 && job == null || !Arrays.equals(StickerMediaScope.COLUMNS, rows.getColumnNames()))
                                throw new FileNotFoundException("STICKER_BAD_CURSOR");
                            job = null; // A completed list is consumed exactly once.
                            return collect(uid, scope, rows, deadline);
                        }
                    }
                    pause(deadline);
                }
            } finally { cancel(client, job); }
        } catch (RemoteException | RuntimeException error) {
            throw failed(error);
        }
    }

    private MatrixCursor collect(int uid, StickerMediaScope scope, Cursor rows,
            PhotoLibraryProvider.ReadDeadline deadline) throws FileNotFoundException {
        MatrixCursor out = new MatrixCursor(StickerMediaScope.COLUMNS);
        while (rows.moveToNext()) {
            deadline.check();
            String original = rows.getString(0);
            long time = rows.getLong(1), bytes = rows.getLong(2);
            String digest = rows.getString(3), ext = rows.getString(4);
            scope.accept(original, time, bytes, digest, ext);
            String handle = handles.issue(uid, SystemClock.elapsedRealtime(), original);
            out.addRow(new Object[]{handle, time, bytes, digest, ext});
        }
        deadline.check();
        return out;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        int uid = caller(uri);
        if (!"r".equals(mode) || uri.getEncodedQuery() != null) throw new FileNotFoundException("STICKER_READ_ONLY");
        return openPng(uid, uri, null);
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        int uid = caller(uri);
        if (!"r".equals(mode) || uri.getEncodedQuery() != null) throw new FileNotFoundException("STICKER_READ_ONLY");
        return openPng(uid, uri, signal);
    }

    private ParcelFileDescriptor openPng(int uid, Uri uri, CancellationSignal signal) throws FileNotFoundException {
        String handle = StickerMediaScope.token(uri.getEncodedPath());
        return workers.read(request(uid), TIMEOUT, deadline -> copy(uid, handle, cancellable(deadline, signal)));
    }

    private ParcelFileDescriptor copy(int uid, String handle, PhotoLibraryProvider.ReadDeadline deadline)
            throws IOException {
        String original = handles.original(uid, SystemClock.elapsedRealtime(), handle);
        try (ContentProviderClient client = connect()) {
            long version = checkTarget().getLongVersionCode();
            if (version < 2) throw new FileNotFoundException("STICKER_HELPER_UPDATE_REQUIRED");
            deadline.check();
            // No app-private FDs enter the trusted process.
            byte[] png = readParts(client, original, version >= 4, deadline);
            deadline.check();
            StickerMediaScope.checkPng(png);
            handles.original(uid, SystemClock.elapsedRealtime(), handle);
            return snapshot(png, deadline);
        } catch (RemoteException | RuntimeException error) {
            throw failed(error);
        }
    }

    private static byte[] readParts(ContentProviderClient client, String handle, boolean async,
            PhotoLibraryProvider.ReadDeadline deadline) throws IOException, RemoteException {
        byte[] output = null;
        int at = 0;
        String job = null;
        try {
            while (true) {
                deadline.check();
                Bundle request = new Bundle();
                request.putInt("offset", at);
                if (job != null) request.putString("job", job);
                Bundle reply = client.call("pngPart", handle, request);
                if (reply == null) throw new FileNotFoundException("STICKER_EMPTY");
                if (async && at == 0 && reply.size() == 1 && reply.containsKey("job")) {
                    job = StickerMediaScope.job(reply.getString("job"), job);
                    pause(deadline);
                    continue;
                }
                int size = reply.getInt("size", -1);
                byte[] part = reply.getByteArray("part");
                if (async && job == null || size < 57 || size > StickerMediaScope.MAX_PNG
                        || output != null && output.length != size || reply.getInt("offset", -1) != at
                        || part == null || part.length != Math.min(32_768, size - at))
                    throw new FileNotFoundException("STICKER_BAD_PART");
                if (output == null) output = new byte[size];
                System.arraycopy(part, 0, output, at, part.length);
                at += part.length;
                if (at == size) {
                    job = null; // The final part releases the companion's transfer.
                    return output;
                }
            }
        } finally { cancel(client, job); }
    }

    // Match PhotoLibraryProvider's agent-readable file type and ownership, never pass the helper FD through.
    private static ParcelFileDescriptor snapshot(byte[] bytes, PhotoLibraryProvider.ReadDeadline deadline)
            throws IOException {
        FileDescriptor writable = null, readable = null;
        File temporary = null;
        try {
            try { Os.mkdir(STAGING.getPath(), 0700); }
            catch (ErrnoException e) { if (e.errno != OsConstants.EEXIST) throw e; }
            var dir = Os.lstat(STAGING.getPath());
            if (!OsConstants.S_ISDIR(dir.st_mode) || dir.st_uid != android.os.Process.myUid()
                    || (dir.st_mode & 0777) != 0700) throw new FileNotFoundException("STICKER_STAGE_UNAVAILABLE");
            File file = new File(STAGING, "sticker-" + UUID.randomUUID());
            int flags = OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC;
            writable = Os.open(file.getPath(), flags | OsConstants.O_CREAT | OsConstants.O_EXCL | OsConstants.O_WRONLY, 0600);
            temporary = file;
            readable = Os.open(file.getPath(), flags | OsConstants.O_RDONLY, 0);
            var writeInfo = Os.fstat(writable);
            var readInfo = Os.fstat(readable);
            if (writeInfo.st_ino != readInfo.st_ino || writeInfo.st_dev != readInfo.st_dev || !file.delete())
                throw new FileNotFoundException("STICKER_STAGE_CHANGED");
            temporary = null;
            var space = Os.fstatvfs(writable);
            if (space.f_frsize <= 0 || space.f_bavail < (bytes.length + 67_108_864L + space.f_frsize - 1) / space.f_frsize)
                throw new FileNotFoundException("STICKER_NO_SPACE");
            Os.posix_fallocate(writable, 0, bytes.length);
            int at = 0;
            while (at < bytes.length) {
                deadline.check();
                int count = Os.write(writable, bytes, at, bytes.length - at);
                if (count < 1) throw new FileNotFoundException("STICKER_STAGE_UNAVAILABLE");
                at += count;
            }
            deadline.check();
            return ParcelFileDescriptor.dup(readable);
        } catch (ErrnoException error) {
            throw new FileNotFoundException("STICKER_STAGE_UNAVAILABLE");
        } finally {
            if (temporary != null) temporary.delete();
            if (readable != null) try { Os.close(readable); } catch (ErrnoException ignored) { }
            if (writable != null) try { Os.close(writable); } catch (ErrnoException ignored) { }
        }
    }

    @Override public String getType(Uri uri) {
        caller(uri);
        if ("/media".equals(uri.getEncodedPath())) {
            new StickerMediaScope(uri.getEncodedQuery());
            return "vnd.android.cursor.dir/sticker";
        }
        if (uri.getEncodedQuery() != null) throw new IllegalArgumentException("STICKER_BAD_URI");
        StickerMediaScope.token(uri.getEncodedPath());
        return "image/png";
    }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException("STICKER_READ_ONLY"); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException("STICKER_READ_ONLY"); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException("STICKER_READ_ONLY"); }
}

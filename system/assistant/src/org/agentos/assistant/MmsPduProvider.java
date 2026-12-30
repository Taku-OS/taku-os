package org.agentos.assistant;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Non-exported, exact-URI read grants to the platform MMS service, never a general file bridge. */
public final class MmsPduProvider extends ContentProvider {
    private static final String AUTHORITY = "org.agentos.assistant.mms-pdu";
    private static final String SERVICE = "com.android.mms.service";
    private static final Map<String, File> STAGED = new ConcurrentHashMap<>();
    private static final java.util.concurrent.ScheduledExecutorService CLEANER = Executors.newSingleThreadScheduledExecutor(work -> {
        Thread thread = new Thread(work, "mms-pdu-expiry"); thread.setDaemon(true); return thread;
    });
    @Override public boolean onCreate() {
        // Entries cannot survive a process restart; remove only our own orphan PDU files.
        File[] files = new File(getContext().getCacheDir(), "mms-pdu").listFiles();
        if (files != null) for (File file : files) if (file.getName().matches("[a-f0-9-]{36}\\.pdu")) file.delete();
        return true;
    }
    static Uri stage(Context context, byte[] bytes) throws IOException {
        File directory = new File(context.getCacheDir(), "mms-pdu");
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("MMS_STAGE_FAILED");
        String id = UUID.randomUUID().toString();
        File file = new File(directory, id + ".pdu");
        Uri uri = Uri.parse("content://" + AUTHORITY + "/" + id);
        try {
            try (FileOutputStream out = new FileOutputStream(file)) { out.write(bytes); }
            STAGED.put(id, file);
            context.grantUriPermission(SERVICE, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Context app = context.getApplicationContext();
            CLEANER.schedule(() -> discard(app, uri), 10, TimeUnit.MINUTES);
            return uri;
        } catch (IOException | RuntimeException failure) { discard(context, uri); file.delete(); throw failure; }
    }
    static void discard(Context context, Uri uri) {
        File file = STAGED.remove(uri.getLastPathSegment());
        try { context.revokeUriPermission(SERVICE, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
        finally { if (file != null && !file.delete()) android.util.Log.w("TakuSms", "Could not remove staged MMS"); }
    }
    private File staged(Uri uri) throws FileNotFoundException {
        if (!"content".equals(uri.getScheme()) || !AUTHORITY.equals(uri.getAuthority()) || uri.getQuery() != null || uri.getFragment() != null
                || !uri.getPath().matches("/[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
                || !uri.toString().equals("content://" + AUTHORITY + uri.getPath())) throw new FileNotFoundException("MMS_PDU_NOT_FOUND");
        int uid = Binder.getCallingUid();
        if (uid != android.os.Process.myUid()) {
            String[] packages = getContext().getPackageManager().getPackagesForUid(uid);
            if (packages == null || !java.util.Arrays.asList(packages).contains(SERVICE)
                    || getContext().checkUriPermission(uri, Binder.getCallingPid(), uid, Intent.FLAG_GRANT_READ_URI_PERMISSION) != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("SMS_PERMISSION_DENIED");
        }
        File file = STAGED.get(uri.getLastPathSegment());
        if (file == null || !file.isFile()) throw new FileNotFoundException("MMS_PDU_NOT_FOUND");
        return file;
    }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new SecurityException("MMS_PDU_READ_ONLY");
        return ParcelFileDescriptor.open(staged(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }
    @Override public String getType(Uri uri) {
        try { staged(uri); return "application/vnd.wap.mms-message"; }
        catch (FileNotFoundException missing) { throw new IllegalArgumentException("MMS_PDU_NOT_FOUND"); }
    }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String sort) { throw new UnsupportedOperationException(); }
    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
}

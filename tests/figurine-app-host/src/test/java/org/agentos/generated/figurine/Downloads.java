package org.agentos.generated.figurine;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import org.robolectric.Robolectric;

/** MediaStore's Downloads collection: every insert is a row of its own, and it records which rows were published or removed. */
public final class Downloads extends ContentProvider {
    boolean openFails, updateThrows;
    int updated = 1;
    // While set, removing a row waits for it, holding the export worker at that point.
    volatile CountDownLatch deletesHeld;
    private final Map<Uri, File> files = new HashMap<>();
    private final List<Uri> published = new ArrayList<>(), deleted = new ArrayList<>();

    static Downloads install() {
        return Robolectric.setupContentProvider(Downloads.class, MediaStore.AUTHORITY);
    }

    static Uri row(int number) {
        return Uri.parse("content://media/external/downloads/" + number);
    }

    synchronized List<Uri> published() { return new ArrayList<>(published); }
    synchronized List<Uri> deleted() { return new ArrayList<>(deleted); }
    synchronized long length(Uri row) { return files.get(row).length(); }

    @Override public boolean onCreate() { return true; }
    @Override public synchronized Uri insert(Uri uri, ContentValues values) {
        Uri row = row(files.size() + 1);
        try {
            files.put(row, File.createTempFile("figurine", ".stl"));
        } catch (IOException e) { throw new IllegalStateException(e); }
        return row;
    }
    @Override public synchronized ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (openFails) throw new FileNotFoundException("volume unavailable");
        return ParcelFileDescriptor.open(files.get(uri), ParcelFileDescriptor.parseMode(mode));
    }
    @Override public synchronized int update(Uri uri, ContentValues values, String selection, String[] args) {
        if (updateThrows) throw new IllegalStateException("MediaStore is unavailable");
        if (updated == 1 && Integer.valueOf(0).equals(values.getAsInteger(MediaStore.MediaColumns.IS_PENDING))) published.add(uri);
        return updated;
    }
    @Override public int delete(Uri uri, String selection, String[] args) {
        CountDownLatch held = deletesHeld;
        try {
            if (held != null) held.await();
        } catch (InterruptedException e) { throw new IllegalStateException(e); }
        synchronized (this) { deleted.add(uri); }
        return 1;
    }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) { return null; }
    @Override public String getType(Uri uri) { return "model/stl"; }
}

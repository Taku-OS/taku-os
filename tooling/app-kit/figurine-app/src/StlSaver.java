package org.agentos.generated.figurine;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import java.io.IOException;
import java.io.OutputStream;

// Writes one binary STL into Downloads/Taku3D through MediaStore: no storage permission, and the
// file stays hidden (IS_PENDING) until every byte has landed, so a half export never shows up.
// A binary STL is an 80-byte header, a triangle count, then exactly 50 bytes per triangle.
final class StlSaver implements AutoCloseable {
    static final String FOLDER = Environment.DIRECTORY_DOWNLOADS + "/Taku3D";
    // The one export ceiling: the page checks it before triangulating (it is sent with every
    // request), and the saver enforces it on the bytes. 1.5 M faces is about 72 MiB of STL, what
    // a phone WebView can still hold while streaming; denser meshes need decimating first.
    static final int MAX_TRIANGLES = 1_500_000;
    static final long MAX_BYTES = 84L + 50L * MAX_TRIANGLES;
    private final ContentResolver resolver;
    private final Uri uri;
    private final OutputStream out;
    private final byte[] head = new byte[84];
    private long written;
    private boolean done;

    /** Why a save stopped, as a code the page words in the reader's language. */
    static final class Failure extends IOException {
        final String code;
        Failure(String code) {
            super(code);
            this.code = code;
        }
    }

    StlSaver(Context context, String name) throws IOException {
        resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "model/stl");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new Failure("create");
        OutputStream stream;
        try {
            stream = resolver.openOutputStream(uri, "w");
        } catch (IOException | RuntimeException unopened) {
            stream = null;
        }
        if (stream == null) {
            resolver.delete(uri, null, null);
            throw new Failure("create");
        }
        out = stream;
    }

    static String safeName(String requested) {
        String name = requested == null ? "" : requested.replaceAll("[^A-Za-z0-9._-]", "");
        if (!name.endsWith(".stl") || name.length() < 5 || name.length() > 80) name = "TakuFigurine.stl";
        return name;
    }

    void write(byte[] bytes, int length) throws IOException {
        if (written + length > MAX_BYTES) throw new Failure("too_large");
        if (written < head.length) System.arraycopy(bytes, 0, head, (int) written, (int) Math.min(length, head.length - written));
        out.write(bytes, 0, length);
        written += length;
    }

    // The declared triangle count must account for every byte written.
    void finish(long expected) throws IOException {
        out.close();
        long triangles = (head[80] & 255L) | (head[81] & 255L) << 8 | (head[82] & 255L) << 16 | (head[83] & 255L) << 24;
        if (expected != written || triangles == 0 || written != 84 + 50 * triangles) throw new Failure("incomplete");
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.IS_PENDING, 0);
        // A row still pending stays hidden from Downloads: report it as a failed save, and close() removes it.
        if (resolver.update(uri, values, null, null) != 1) throw new Failure("save");
        done = true;
    }

    @Override public void close() {
        if (done) return;
        try { out.close(); } catch (IOException ignored) { /* the row is removed below */ }
        resolver.delete(uri, null, null);
    }
}

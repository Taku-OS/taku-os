package org.agentos.generated.figurine;

import static org.junit.Assert.*;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import java.io.File;
import java.io.FileNotFoundException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, manifest = Config.NONE)
public class StlSaverTest {
    /** MediaStore's Downloads collection, holding one pending row. */
    public static final class Downloads extends ContentProvider {
        static final Uri ROW = Uri.parse("content://media/external/downloads/1");
        boolean openFails;
        int updated = 1;
        final List<Uri> deleted = new ArrayList<>();
        File file;

        @Override public boolean onCreate() { return true; }
        @Override public Uri insert(Uri uri, ContentValues values) { return ROW; }
        @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
            if (openFails) throw new FileNotFoundException("volume unavailable");
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode));
        }
        @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { return updated; }
        @Override public int delete(Uri uri, String selection, String[] args) { deleted.add(uri); return 1; }
        @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) { return null; }
        @Override public String getType(Uri uri) { return "model/stl"; }
    }

    private Downloads downloads;

    @Before public void provider() throws Exception {
        downloads = Robolectric.setupContentProvider(Downloads.class, MediaStore.AUTHORITY);
        downloads.file = File.createTempFile("figurine", ".stl");
    }

    // One triangle: an 80-byte header, the count, and 50 bytes of facet.
    private static byte[] stl() {
        return ByteBuffer.allocate(134).order(ByteOrder.LITTLE_ENDIAN).putInt(80, 1).array();
    }

    @Test public void savesAndPublishesTheRow() throws Exception {
        try (StlSaver saver = new StlSaver(RuntimeEnvironment.getApplication(), "TakuFigurine.stl")) {
            saver.write(stl(), 134);
            saver.finish(134);
        }
        assertTrue(downloads.deleted.isEmpty());
        assertEquals(134, downloads.file.length());
    }

    @Test public void removesTheRowWhenItCannotBeOpened() {
        downloads.openFails = true;
        StlSaver.Failure failure = assertThrows(StlSaver.Failure.class,
                () -> new StlSaver(RuntimeEnvironment.getApplication(), "TakuFigurine.stl"));
        assertEquals("create", failure.code);
        assertEquals(List.of(Downloads.ROW), downloads.deleted);
    }

    @Test public void reportsAndRemovesARowThatStaysPending() throws Exception {
        downloads.updated = 0;
        StlSaver saver = new StlSaver(RuntimeEnvironment.getApplication(), "TakuFigurine.stl");
        saver.write(stl(), 134);
        StlSaver.Failure failure = assertThrows(StlSaver.Failure.class, () -> saver.finish(134));
        assertEquals("save", failure.code);
        saver.close();
        assertEquals(List.of(Downloads.ROW), downloads.deleted);
    }
}

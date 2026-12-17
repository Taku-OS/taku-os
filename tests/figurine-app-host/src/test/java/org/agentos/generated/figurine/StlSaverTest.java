package org.agentos.generated.figurine;

import static org.junit.Assert.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, manifest = Config.NONE)
public class StlSaverTest {
    private Downloads downloads;

    @Before public void provider() {
        downloads = Downloads.install();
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
        assertEquals(List.of(Downloads.row(1)), downloads.published());
        assertTrue(downloads.deleted().isEmpty());
        assertEquals(134, downloads.length(Downloads.row(1)));
    }

    @Test public void removesTheRowWhenItCannotBeOpened() {
        downloads.openFails = true;
        StlSaver.Failure failure = assertThrows(StlSaver.Failure.class,
                () -> new StlSaver(RuntimeEnvironment.getApplication(), "TakuFigurine.stl"));
        assertEquals("create", failure.code);
        assertEquals(List.of(Downloads.row(1)), downloads.deleted());
    }

    @Test public void reportsAndRemovesARowThatStaysPending() throws Exception {
        downloads.updated = 0;
        StlSaver saver = new StlSaver(RuntimeEnvironment.getApplication(), "TakuFigurine.stl");
        saver.write(stl(), 134);
        StlSaver.Failure failure = assertThrows(StlSaver.Failure.class, () -> saver.finish(134));
        assertEquals("save", failure.code);
        saver.close();
        assertTrue(downloads.published().isEmpty());
        assertEquals(List.of(Downloads.row(1)), downloads.deleted());
    }
}

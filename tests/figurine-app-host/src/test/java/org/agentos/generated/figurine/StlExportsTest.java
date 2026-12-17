package org.agentos.generated.figurine;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import android.view.ViewGroup;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.FrameLayout;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowWebView;

/** The viewer's STL exports across the ways a page goes away: renderer loss, retry and Activity destruction. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, manifest = Config.NONE)
public class StlExportsTest {
    private static final Pattern BUILD = Pattern.compile("buildStl\\(\\{\"token\":\"([^\"]+)\"");
    private Downloads downloads;
    private ActivityController<MainActivity> controller;

    @Before public void viewer() {
        downloads = Downloads.install();
        controller = Robolectric.buildActivity(MainActivity.class).setup();
    }

    @After public void close() {
        if (!controller.get().isDestroyed()) controller.pause().stop().destroy();
    }

    // One triangle: an 80-byte header, the count, and 50 bytes of facet.
    private static byte[] stl() {
        return ByteBuffer.allocate(134).order(ByteOrder.LITTLE_ENDIAN).putInt(80, 1).array();
    }

    @Test public void aRendererLostAfterTheFirstChunkLeavesNoRowAndTheRetryExports() throws Exception {
        WebView first = loaded();
        String stale = export(first);
        assertTrue(chunk(first, stale, Arrays.copyOf(stl(), 84)));

        // The lost page's cancellation is held until the retried page is up, so its result arrives late.
        CountDownLatch held = new CountDownLatch(1);
        downloads.deletesHeld = held;
        ShadowWebView shadow = shadowOf(first);
        assertTrue(shadow.getWebViewClient().onRenderProcessGone(first, gone()));
        idle();
        Button retry = (Button) root().getChildAt(0);
        retry.performClick();
        idle();
        WebView second = loaded();
        assertNotSame(first, second);
        held.countDown();
        await(() -> !downloads.deleted().isEmpty());
        assertEquals(List.of(Downloads.row(1)), downloads.deleted());
        assertFalse(shadowOf(second).getLastEvaluatedJavascript().contains("stlSaved"));
        String token = export(second);

        // The lost page's late calls change nothing, here or on the new page.
        assertFalse(chunk(first, stale, Arrays.copyOfRange(stl(), 84, 134)));
        bridge(first, "stlEnd", stale, 134.0);
        assertFalse(chunk(second, stale, stl()));

        assertTrue(chunk(second, token, stl()));
        bridge(second, "stlEnd", token, 134.0);
        await(() -> !downloads.published().isEmpty());
        idle();
        assertEquals(List.of(Downloads.row(2)), downloads.published());
        assertEquals(List.of(Downloads.row(1)), downloads.deleted());
        assertEquals(134, downloads.length(Downloads.row(2)));
        assertTrue(shadowOf(second).getLastEvaluatedJavascript(),
                shadowOf(second).getLastEvaluatedJavascript().startsWith("window.TakuFigurineHost.stlSaved({\"ok\":true"));
        assertFalse(shadow.getLastEvaluatedJavascript().contains("stlSaved"));
    }

    @Test public void anExportFinishingAsItsPageIsLostIsSavedButReportedToNoOtherPage() throws Exception {
        WebView first = loaded();
        String token = export(first);
        assertTrue(chunk(first, token, stl()));
        bridge(first, "stlEnd", token, 134.0);
        shadowOf(first).getWebViewClient().onRenderProcessGone(first, gone());
        idle();
        ((Button) root().getChildAt(0)).performClick();
        idle();
        WebView second = loaded();
        export(second);
        idle();
        assertEquals(List.of(Downloads.row(1)), downloads.published());
        assertTrue(downloads.deleted().isEmpty());
        assertFalse(shadowOf(first).getLastEvaluatedJavascript().contains("stlSaved"));
        assertFalse(shadowOf(second).getLastEvaluatedJavascript().contains("stlSaved"));
    }

    @Test public void destroyingTheActivityFinishesQueuedExportsAndRemovesUnfinishedRows() throws Exception {
        WebView page = loaded();
        String finished = export(page), unfinished = export(page);
        assertTrue(chunk(page, finished, stl()));
        assertTrue(chunk(page, unfinished, Arrays.copyOf(stl(), 84)));
        bridge(page, "stlEnd", finished, 134.0);
        controller.pause().stop().destroy();
        await(() -> !downloads.published().isEmpty() && !downloads.deleted().isEmpty());
        assertEquals(List.of(Downloads.row(1)), downloads.published());
        assertEquals(List.of(Downloads.row(2)), downloads.deleted());
        // After destruction a late call is refused rather than reopening anything.
        assertFalse(chunk(page, unfinished, stl()));
    }

    private FrameLayout root() {
        return (FrameLayout) ((ViewGroup) controller.get().findViewById(android.R.id.content)).getChildAt(0);
    }

    // The page on screen once it has loaded and its host object answered.
    private WebView loaded() {
        WebView view = (WebView) root().getChildAt(0);
        ShadowWebView shadow = shadowOf(view);
        shadow.getWebViewClient().onPageFinished(view, ViewerAssets.HOME);
        shadow.getLastEvaluatedJavascriptCallback().onReceiveValue("true");
        idle();
        return view;
    }

    private String export(WebView view) throws Exception {
        bridge(view, "exportStl", "TakuFigurine.stl");
        idle();
        Matcher request = BUILD.matcher(shadowOf(view).getLastEvaluatedJavascript());
        assertTrue(shadowOf(view).getLastEvaluatedJavascript(), request.find());
        return request.group(1);
    }

    private boolean chunk(WebView view, String token, byte[] bytes) throws Exception {
        return (Boolean) bridge(view, "stlChunk", token, Base64.getEncoder().encodeToString(bytes));
    }

    // Calls the page bridge as the page's script would.
    private static Object bridge(WebView view, String method, Object... args) throws Exception {
        Object bridge = shadowOf(view).getJavascriptInterface("FigurineApp");
        for (Method candidate : bridge.getClass().getDeclaredMethods()) {
            if (!candidate.getName().equals(method)) continue;
            candidate.setAccessible(true);
            return candidate.invoke(bridge, args);
        }
        throw new NoSuchMethodException(method);
    }

    private static RenderProcessGoneDetail gone() {
        return new RenderProcessGoneDetail() {
            @Override public boolean didCrash() { return true; }
            @Override public int rendererPriorityAtExit() { return 0; }
        };
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }

    // The worker settles on its own thread; wait for it, then run what it posted.
    private static void await(BooleanSupplier condition) throws InterruptedException {
        for (long deadline = System.currentTimeMillis() + 5000; !condition.getAsBoolean(); ) {
            assertTrue("timed out", System.currentTimeMillis() < deadline);
            Thread.sleep(10);
        }
        idle();
    }
}

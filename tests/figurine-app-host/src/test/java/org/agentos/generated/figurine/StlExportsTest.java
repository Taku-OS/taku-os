package org.agentos.generated.figurine;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import android.os.Process;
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
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBinder;
import org.robolectric.shadows.ShadowWebView;

/**
 * The viewer's STL exports, from the export button and from the Agent, across the ways a page goes
 * away: renderer loss, retry and Activity destruction.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, manifest = Config.NONE)
public class StlExportsTest {
    private static final Pattern BUILD = Pattern.compile("buildStl\\(\\{\"token\":\"([^\"]+)\"");
    private Downloads downloads;
    private AgentProvider agent;
    private ActivityController<MainActivity> controller;

    @Before public void viewer() {
        downloads = Downloads.install();
        agent = Robolectric.setupContentProvider(AgentProvider.class, "org.agentos.generated.figurine.agent");
        ShadowBinder.setCallingUid(Process.SYSTEM_UID);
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

    @Test public void destroyingTheActivityFinishesAQueuedExport() throws Exception {
        WebView page = loaded();
        String token = export(page);
        assertTrue(chunk(page, token, stl()));
        bridge(page, "stlEnd", token, 134.0);
        controller.pause().stop().destroy();
        await(() -> !downloads.published().isEmpty());
        assertEquals(List.of(Downloads.row(1)), downloads.published());
        assertTrue(downloads.deleted().isEmpty());
    }

    @Test public void destroyingTheActivityRemovesAnUnfinishedRow() throws Exception {
        WebView page = loaded();
        String token = export(page);
        assertTrue(chunk(page, token, Arrays.copyOf(stl(), 84)));
        controller.pause().stop().destroy();
        await(() -> !downloads.deleted().isEmpty());
        assertEquals(List.of(Downloads.row(1)), downloads.deleted());
        assertTrue(downloads.published().isEmpty());
        // After destruction a late call is refused rather than reopening anything.
        assertFalse(chunk(page, token, stl()));
    }

    // The export button: the page's own settings snapshot names the file and is sent to the page.
    @Test public void theExportButtonCutsTheSavedSettings() throws Exception {
        WebView page = ready();
        assertTrue(call("set", "{\"height\":125,\"dish\":false}").getBoolean("ok"));
        bridge(page, "exportStl");
        idle();
        assertTrue(shadowOf(page).getLastEvaluatedJavascript().contains("\"height\":125,\"dish\":false"));
        String token = token(page);
        assertTrue(chunk(page, token, stl()));
        bridge(page, "stlEnd", token, 134.0);
        await(() -> !downloads.published().isEmpty());
        JSONObject result = saved(page);
        assertEquals("TakuFigurine-125mm.stl", result.getString("name"));
        assertEquals(125, result.getJSONObject("settings").getInt("height"));
    }

    // Cold start: the Agent waits for the model, then exports twice in a row on the open page; each
    // export keeps the settings it started with, whatever changes while it runs.
    @Test public void theAgentExportsOnceTheModelIsReadyFromASnapshot() throws Exception {
        WebView page = loaded();
        assertEquals("VIEWER_LOADING", call("export", null).getString("code"));
        assertEquals("loading", call("get", null).getJSONObject("result").getString("viewer"));
        bridge(page, "ready", true);
        idle();
        assertEquals("ready", call("get", null).getJSONObject("result").getString("viewer"));

        assertTrue(call("set", "{\"height\":120,\"dish\":false}").getBoolean("ok"));
        JSONObject first = exportForAgent(page);
        assertEquals("running", first.getString("state"));
        assertEquals("TakuFigurine-120mm.stl", first.getString("name"));
        assertTrue(shadowOf(page).getLastEvaluatedJavascript().contains("\"height\":120,\"dish\":false"));
        String token = token(page);
        assertTrue(call("set", "{\"height\":60,\"dish\":true}").getBoolean("ok"));
        assertTrue(chunk(page, token, stl()));
        bridge(page, "stlEnd", token, 134.0);
        JSONObject done = settle(first);
        assertEquals("saved", done.getString("state"));
        assertEquals(Downloads.row(1).toString(), done.getString("uri"));
        assertEquals(120, done.getJSONObject("settings").getInt("height"));
        assertFalse(done.getJSONObject("settings").getBoolean("dish"));
        assertEquals("TakuFigurine-120mm.stl", saved(page).getString("name"));

        JSONObject second = exportForAgent(page);
        assertEquals("TakuFigurine-60mm-dish.stl", second.getString("name"));
        String next = token(page);
        assertTrue(chunk(page, next, stl()));
        bridge(page, "stlEnd", next, 134.0);
        assertEquals(Downloads.row(2).toString(), settle(second).getString("uri"));
        assertEquals(List.of(Downloads.row(1), Downloads.row(2)), downloads.published());
    }

    // One export at a time, whoever asks; the button is told why.
    @Test public void anExportWaitsForTheRunningOne() throws Exception {
        WebView page = ready();
        exportForAgent(page);
        assertEquals("EXPORT_BUSY", call("export", null).getString("code"));
        bridge(page, "exportStl");
        idle();
        assertEquals("window.TakuFigurineHost.stlSaved({\"ok\":false,\"error\":\"busy\"})",
                shadowOf(page).getLastEvaluatedJavascript());
    }

    @Test public void aModelThatCannotBeShownCannotBeExported() throws Exception {
        WebView page = loaded();
        bridge(page, "ready", false);
        idle();
        assertEquals("MODEL_UNAVAILABLE", call("export", null).getString("code"));
    }

    // The page refuses a model over the triangle limit before streaming anything; any other failure
    // to cut the model is a build failure with the page's reason.
    @Test public void thePageReportsWhyItCouldNotCutTheModel() throws Exception {
        WebView page = ready();
        JSONObject dense = exportForAgent(page);
        bridge(page, "stlFailed", token(page), "too_large", "too_large");
        JSONObject tooLarge = settle(dense);
        assertEquals("TOO_LARGE", tooLarge.getString("code"));
        assertEquals(StlSaver.MAX_TRIANGLES, tooLarge.getInt("limit"));

        JSONObject broken = exportForAgent(page);
        bridge(page, "stlFailed", token(page), "build", "Model not loaded");
        JSONObject buildFailed = settle(broken);
        assertEquals("BUILD_FAILED", buildFailed.getString("code"));
        assertEquals("Model not loaded", buildFailed.getString("message"));
        assertTrue(downloads.deleted().isEmpty());
    }

    // MediaStore can fail unchecked while publishing: the export still settles, its row goes, and
    // the next export can start.
    @Test public void aPublishThatThrowsSettlesTheExportAndRemovesItsRow() throws Exception {
        WebView page = ready();
        JSONObject request = exportForAgent(page);
        String token = token(page);
        assertTrue(chunk(page, token, stl()));
        downloads.updateThrows = true;
        bridge(page, "stlEnd", token, 134.0);
        JSONObject failed = settle(request);
        assertEquals("SAVE_FAILED", failed.getString("code"));
        assertEquals(List.of(Downloads.row(1)), downloads.deleted());
        assertTrue(call("export", null).getBoolean("ok"));
    }

    // The result is the pipeline's: a cancelled export is VIEWER_CLOSED, a published one saved.
    @Test public void aPageLostDuringAnAgentExportClosesItUnlessItWasPublished() throws Exception {
        WebView page = ready();
        JSONObject cancelled = exportForAgent(page);
        assertTrue(chunk(page, token(page), Arrays.copyOf(stl(), 84)));
        shadowOf(page).getWebViewClient().onRenderProcessGone(page, gone());
        JSONObject closed = settle(cancelled);
        assertEquals("failed", closed.getString("state"));
        assertEquals("VIEWER_CLOSED", closed.getString("code"));
        assertEquals(List.of(Downloads.row(1)), downloads.deleted());
        assertEquals("model_unavailable", call("get", null).getJSONObject("result").getString("viewer"));

        ((Button) root().getChildAt(0)).performClick();
        idle();
        WebView retried = ready();
        JSONObject published = exportForAgent(retried);
        String token = token(retried);
        assertTrue(chunk(retried, token, stl()));
        bridge(retried, "stlEnd", token, 134.0);
        shadowOf(retried).getWebViewClient().onRenderProcessGone(retried, gone());
        assertEquals("saved", settle(published).getString("state"));
        assertEquals(List.of(Downloads.row(2)), downloads.published());

        controller.pause().stop().destroy();
        assertEquals("closed", call("get", null).getJSONObject("result").getString("viewer"));
    }

    // A change made elsewhere shows on the open page at once, and again when the Activity resumes.
    @Test public void thePageShowsSettingsChangedElsewhere() throws Exception {
        WebView page = ready();
        assertTrue(call("set", "{\"facing\":2}").getBoolean("ok"));
        idle();
        assertTrue(shadowOf(page).getLastEvaluatedJavascript(),
                shadowOf(page).getLastEvaluatedJavascript().startsWith("window.TakuFigurineHost.settings({\"height\":90"));
        controller.pause();
        assertTrue(call("set", "{\"height\":130}").getBoolean("ok"));
        controller.resume();
        idle();
        String shown = shadowOf(page).getLastEvaluatedJavascript();
        assertTrue(shown, shown.startsWith("window.TakuFigurineHost.settings({\"height\":130"));
        assertTrue(shown, shown.contains("\"facing\":2"));
        assertEquals(130, new JSONObject(bridge(page, "settings").toString()).getInt("height"));
        JSONObject refused = new JSONObject(bridge(page, "updateSettings", "{\"height\":131}").toString());
        assertEquals("INVALID_ARGUMENT", refused.getString("code"));
        assertEquals(130, refused.getJSONObject("settings").getInt("height"));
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

    // The page once its model is on stage.
    private WebView ready() throws Exception {
        WebView view = loaded();
        bridge(view, "ready", true);
        idle();
        return view;
    }

    private String export(WebView view) throws Exception {
        bridge(view, "exportStl");
        idle();
        return token(view);
    }

    // The token of the export the page was last asked to build.
    private static String token(WebView view) {
        Matcher request = BUILD.matcher(shadowOf(view).getLastEvaluatedJavascript());
        assertTrue(shadowOf(view).getLastEvaluatedJavascript(), request.find());
        return request.group(1);
    }

    private JSONObject call(String method, String arg) throws Exception {
        return new JSONObject(agent.call(method, arg, null).getString("result"));
    }

    private JSONObject exportForAgent(WebView view) throws Exception {
        JSONObject reply = call("export", null);
        assertTrue(reply.toString(), reply.getBoolean("ok"));
        idle();
        return reply.getJSONObject("result");
    }

    // The request once the export worker has settled it.
    private JSONObject settle(JSONObject request) throws Exception {
        String status = "{\"requestId\":\"" + request.getString("requestId") + "\"}";
        await(() -> {
            try {
                return !"running".equals(call("export/status", status).getJSONObject("result").getString("state"));
            } catch (Exception e) { throw new IllegalStateException(e); }
        });
        return call("export/status", status).getJSONObject("result");
    }

    // The successful result the page was last shown.
    private static JSONObject saved(WebView view) throws Exception {
        String shown = shadowOf(view).getLastEvaluatedJavascript();
        String prefix = "window.TakuFigurineHost.stlSaved(";
        assertTrue(shown, shown.startsWith(prefix + "{\"ok\":true"));
        return new JSONObject(shown.substring(prefix.length(), shown.length() - 1));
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

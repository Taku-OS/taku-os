package org.agentos.generated.figurine;

import static org.junit.Assert.*;

import static org.robolectric.Shadows.shadowOf;

import android.content.pm.PackageInfo;
import android.content.pm.Signature;
import android.os.Process;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBinder;

/** The Agent interface over the viewer's one copy of the settings, with no viewer open. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, manifest = Config.NONE)
public class AgentProviderTest {
    private AgentProvider agent;

    @Before public void provider() {
        agent = Robolectric.setupContentProvider(AgentProvider.class, "org.agentos.generated.figurine.agent");
        ShadowBinder.setCallingUid(Process.SYSTEM_UID);
    }

    private JSONObject call(String method, String arg) throws Exception {
        return new JSONObject(agent.call(method, arg, null).getString("result"));
    }

    private JSONObject settings() throws Exception {
        return call("get", null).getJSONObject("result").getJSONObject("settings");
    }

    @Test public void readsTheDefaultsTheViewerShows() throws Exception {
        JSONObject result = call("get", null).getJSONObject("result");
        assertEquals("Nailong", result.getString("title"));
        assertEquals(agent.getContext().getPackageName(), result.getString("package"));
        assertEquals("closed", result.getString("viewer"));
        JSONObject settings = result.getJSONObject("settings");
        assertEquals(90, settings.getInt("height"));
        assertTrue(settings.getBoolean("dish"));
        assertEquals("satin", settings.getString("finish"));
        assertEquals(0, settings.getInt("facing"));
        assertEquals(0, settings.getLong("revision"));
        // The calibration point: a 90 mm figure on its saucer is 42 g and 1 h 45 min.
        JSONObject estimate = settings.getJSONObject("estimate");
        assertEquals(42, estimate.getInt("grams"));
        assertEquals(105, estimate.getInt("minutes"));
        assertEquals(450, estimate.getInt("layers"));
    }

    @Test public void changesAreValidatedSavedAndRaiseTheRevision() throws Exception {
        JSONObject saved = call("set", "{\"height\":120,\"dish\":false,\"finish\":\"gloss\",\"facing\":3}");
        assertTrue(saved.toString(), saved.getBoolean("ok"));
        JSONObject settings = settings();
        assertEquals(120, settings.getInt("height"));
        assertFalse(settings.getBoolean("dish"));
        assertEquals("gloss", settings.getString("finish"));
        assertEquals(3, settings.getInt("facing"));
        assertEquals(1, settings.getLong("revision"));
        assertEquals(120, agent.getContext().getSharedPreferences("figurine", 0).getInt("height", 0));
        for (int height : new int[] {60, 150, 95}) {
            assertTrue(call("set", "{\"height\":" + height + "}").getBoolean("ok"));
        }
        assertEquals(95, settings().getInt("height"));
    }

    @Test public void refusesWhatTheViewerCannotShowAndChangesNothing() throws Exception {
        Map<String, String> invalid = new LinkedHashMap<>();
        invalid.put("{\"height\":62}", "height");
        invalid.put("{\"height\":55}", "height");
        invalid.put("{\"height\":155}", "height");
        invalid.put("{\"height\":\"90\"}", "height");
        invalid.put("{\"height\":90.5}", "height");
        invalid.put("{\"dish\":\"yes\"}", "dish");
        invalid.put("{\"finish\":\"shiny\"}", "finish");
        invalid.put("{\"facing\":4}", "facing");
        invalid.put("{\"facing\":-1}", "facing");
        invalid.put("{\"height\":100,\"scale\":2}", "scale");
        for (var change : invalid.entrySet()) {
            JSONObject refused = call("set", change.getKey());
            assertFalse(change.getKey(), refused.getBoolean("ok"));
            assertEquals(change.getKey(), "INVALID_ARGUMENT", refused.getString("code"));
            assertEquals(change.getKey(), change.getValue(), refused.getString("field"));
            assertEquals(change.getKey(), 90, refused.getJSONObject("settings").getInt("height"));
        }
        for (String malformed : new String[] {"{}", "not json", null}) {
            assertEquals("INVALID_ARGUMENT", call("set", malformed).getString("code"));
        }
        assertEquals(0, settings().getLong("revision"));
    }

    @Test public void aChangeAtAnOldRevisionIsRefused() throws Exception {
        assertTrue(call("set", "{\"height\":100,\"revision\":0}").getBoolean("ok"));
        JSONObject stale = call("set", "{\"height\":110,\"revision\":0}");
        assertEquals("SETTINGS_CHANGED", stale.getString("code"));
        assertEquals(100, stale.getJSONObject("settings").getInt("height"));
        assertEquals(1, stale.getJSONObject("settings").getLong("revision"));
    }

    @Test public void exportingWithoutAViewerSaysHowToOpenIt() throws Exception {
        JSONObject refused = call("export", null);
        assertEquals("VIEWER_REQUIRED", refused.getString("code"));
        assertEquals("am start -n " + agent.getContext().getPackageName() + "/.MainActivity", refused.getString("agentCommand"));
        assertEquals("EXPORT_NOT_FOUND", call("export/status", "{\"requestId\":\"missing\"}").getString("code"));
        assertEquals("INVALID_ARGUMENT", call("export/status", "{}").getString("code"));
        assertEquals("INVALID_ARGUMENT", call("export", "{\"height\":90}").getString("code"));
        assertEquals("UNKNOWN_METHOD", call("describe", null).getString("code"));
    }

    // Other apps are refused before anything is read or changed; a platform-signed one is served.
    @Test public void servesOnlyTrustedCallers() throws Exception {
        int ordinary = Process.FIRST_APPLICATION_UID + 4321, platform = Process.FIRST_APPLICATION_UID + 4322;
        install("android", Process.SYSTEM_UID, "a1");
        install("org.agentos.platformtool", platform, "a1");
        install("com.example.ordinary", ordinary, "b2");
        for (int uid : new int[] {0, Process.SYSTEM_UID, Process.SHELL_UID, Process.myUid(), platform}) {
            ShadowBinder.setCallingUid(uid);
            assertTrue(String.valueOf(uid), call("get", null).getBoolean("ok"));
        }
        ShadowBinder.setCallingUid(ordinary);
        for (String method : new String[] {"get", "set", "export", "export/status"}) {
            JSONObject denied = call(method, "set".equals(method) ? "{\"height\":120}" : null);
            assertEquals(method, "PERMISSION_DENIED", denied.getString("code"));
        }
        ShadowBinder.setCallingUid(Process.SYSTEM_UID);
        assertEquals(90, settings().getInt("height"));
    }

    private void install(String name, int uid, String certificate) {
        PackageInfo info = new PackageInfo();
        info.packageName = name;
        info.signatures = new Signature[] {new Signature(certificate)};
        var packages = shadowOf(agent.getContext().getPackageManager());
        packages.installPackage(info);
        packages.setPackagesForUid(uid, name);
    }
}

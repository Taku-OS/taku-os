package org.agentos.assistant;

import android.content.Context;
import android.provider.Settings;
import org.json.JSONArray;
import org.json.JSONObject;

/** Jev's settings operations as the gateway runs them, from a phone where Jev was never set up. */
public final class JevSettingsTest {
    private static final String CONFIG = "taku_system_ai_config";
    private static final String CREDITS = "taku-credits/jev-latest";
    private static Context context;

    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
    private static void same(Object expected, Object actual) { check(expected.equals(actual), "expected " + expected + ", got " + actual); }

    private static JSONObject decision(String id) throws Exception {
        return new JSONObject().put("id", id).put("kind", "decision").put("textInput", true);
    }
    /** A phone where Magpie serves [models], with Jev off and bound to [binding] ("" = never chosen). */
    private static void phone(String binding, JSONObject... models) throws Exception {
        context = new Context();
        NativeClient.catalog = new JSONArray(models);
        NativeClient.catalogReachable = NativeClient.decisionsAnswer = true;
        JSONObject scenes = new JSONObject().put("memory.text", "group/text");
        if (!binding.isEmpty()) scenes.put("jev", binding);
        Settings.Global.values.put(CONFIG, new JSONObject().put("scenes", scenes).put("groups", new JSONArray()
                .put(new JSONObject().put("id", "text").put("members", new JSONArray().put("chat/model")))
                .put(new JSONObject().put("id", "mine").put("members", new JSONArray().put("byok/jev-1").put(CREDITS)))).toString());
    }
    private static JSONObject manage(String operation) throws Exception { return call("manageSystemAi", new JSONObject().put("operation", operation)); }
    private static JSONObject setJev(boolean enabled) throws Exception {
        return call("manageSystemAi", new JSONObject().put("operation", "setJev").put("enabled", enabled));
    }
    private static JSONObject call(String action, JSONObject input) throws Exception { return SystemAiUiBridge.execute(context, action, input); }

    private interface Call { Object run() throws Exception; }
    /** [call] fails with [code], which the gateway passes on, and changes no setting. */
    private static void fails(String code, Call call) throws Exception {
        String config = Settings.Global.values.get(CONFIG);
        boolean enabled = enabled();
        try { call.run(); }
        catch (Exception failure) {
            same(code, failure.getMessage());
            check(code.matches("[A-Z][A-Z_]{2,80}"), code + " would reach the app as RUNTIME_UNAVAILABLE");
            same(config, Settings.Global.values.get(CONFIG));
            same(enabled, enabled());
            return;
        }
        throw new AssertionError("expected " + code);
    }
    private static boolean enabled() { return context.getSharedPreferences("agent-settings", 0).getBoolean("jevEnabled", false); }
    private static String binding() throws Exception { return SceneRoutes.get(context, "jev"); }
    private static String members(String binding) throws Exception {
        JSONArray groups = SceneRoutes.groups(context);
        for (int i = 0; i < groups.length(); i++)
            if (binding.equals("group/" + groups.getJSONObject(i).getString("id"))) return groups.getJSONObject(i).getJSONArray("members").toString();
        throw new AssertionError("no group for " + binding);
    }

    public static void main(String[] args) throws Exception {
        // Reported on a phone: Taku Credits serves jev-latest, nothing was chosen, and switching on failed.
        phone("", decision("other/decider"), decision(CREDITS));
        same("", manage("readJev").getString("selected"));
        same(true, setJev(true).getBoolean("enabled"));
        check(enabled(), "Jev is on");
        same("[\"" + CREDITS + "\"]", members(binding()));
        same("group/text", SceneRoutes.get(context, "memory.text"));

        // A chosen model is kept although jev-latest is listed too.
        phone("group/mine", decision(CREDITS), decision("group/mine"));
        setJev(true);
        same("group/mine", binding());
        same(true, manage("testJev").getBoolean("connected"));

        // A chosen model that is gone is reported, never replaced by the default.
        phone("group/mine", decision(CREDITS));
        fails("JEV_MODEL_UNAVAILABLE", () -> setJev(true));
        fails("JEV_MODEL_UNAVAILABLE", () -> manage("testJev"));

        // Nothing chosen and no Jev to default to: the user has to choose.
        phone("", decision("other/decider"));
        fails("JEV_MODEL_REQUIRED", () -> setJev(true));
        fails("JEV_MODEL_REQUIRED", () -> manage("testJev"));

        // Switching off never needs the catalog.
        phone("group/mine", decision("group/mine"));
        setJev(true);
        NativeClient.decisionsAnswer = false;
        fails("JEV_TEST_FAILED", () -> manage("testJev"));
        NativeClient.catalogReachable = false;
        fails("MAGPIE_UNAVAILABLE", () -> manage("readJev"));
        fails("MAGPIE_UNAVAILABLE", () -> setJev(true));
        same(false, setJev(false).getBoolean("enabled"));
        check(!enabled(), "Jev is off");

        // The model can be chosen while Jev is off, also one that no group serves yet, and undone.
        phone("", decision("other/decider"), new JSONObject().put("id", "chat/model").put("textInput", true));
        JSONObject choice = new JSONObject().put("scene", "jev").put("model", "other/decider");
        JSONObject undo = call("bindSystemAiModel", choice).getJSONObject("undo");
        same("[\"other/decider\"]", members(binding()));
        same(binding(), undo.getString("after"));
        check(!enabled(), "choosing a model does not switch Jev on");
        call("restoreSystemAi", new JSONObject().put("undo", undo));
        same("", binding());
        fails("MODEL_UNAVAILABLE", () -> call("bindSystemAi", new JSONObject().put("scene", "jev").put("group", "text")));
        fails("MODEL_UNAVAILABLE", () -> call("bindSystemAiModel", new JSONObject().put("scene", "jev").put("model", "chat/model")));
        System.out.println("PASS JevSettingsTest: default and explicit models, choosing while off, error codes");
    }
}

package org.agentos.assistant;

import android.content.Context;
import android.net.LocalSocket;
import android.provider.Settings;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.json.JSONArray;
import org.json.JSONObject;

/** Jev's settings operations and onboarding as the gateway runs them, from a phone where Jev was never set up. */
public final class JevSettingsTest {
    private static final String CONFIG = "taku_system_ai_config";
    private static final String CREDITS = "taku-credits/jev-latest";
    private static Context context;
    private static HostBroker broker;

    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
    private static void same(Object expected, Object actual) { check(expected.equals(actual), "expected " + expected + ", got " + actual); }

    private static JSONObject decision(String id) throws Exception {
        return new JSONObject().put("id", id).put("kind", "decision").put("textInput", true).put("imageInput", true);
    }
    private static JSONObject textOnly(String id) throws Exception { return decision(id).put("imageInput", false); }
    /** A phone where Magpie serves [models], with Jev off and bound to [binding] ("" = never chosen). */
    private static void phone(String binding, JSONObject... models) throws Exception {
        context = new Context();
        broker = new HostBroker().install();
        broker.catalog = new JSONArray(models);
        JevCredentialStore.key = null;
        JSONObject scenes = new JSONObject().put("memory.text", "group/text");
        if (!binding.isEmpty()) scenes.put("jev", binding);
        Settings.Global.values.put(CONFIG, new JSONObject().put("providers", new JSONArray()).put("models", new JSONObject()).put("scenes", scenes).put("groups", new JSONArray()
                .put(new JSONObject().put("id", "text").put("members", new JSONArray().put("chat/model")))
                .put(new JSONObject().put("id", "mine").put("members", new JSONArray().put("byok/jev-1").put(CREDITS)))).toString());
    }
    private static JSONObject manage(String operation) throws Exception { return call("manageSystemAi", new JSONObject().put("operation", operation)); }
    private static JSONObject setJev(boolean enabled) throws Exception {
        return call("manageSystemAi", new JSONObject().put("operation", "setJev").put("enabled", enabled));
    }
    private static JSONObject call(String action, JSONObject input) throws Exception { return SystemAiUiBridge.execute(context, action, input); }

    private interface Call { Object run() throws Exception; }
    /** The groups and scenes, which only the user changes; importing a key adds its provider beside them. */
    private static String choices() throws Exception {
        JSONObject config = new JSONObject(Settings.Global.values.get(CONFIG));
        return config.getJSONArray("groups") + " " + config.getJSONObject("scenes");
    }
    /** [call] fails with [code], which the gateway passes on, and changes no choice and not the switch. */
    private static void fails(String code, Call call) throws Exception {
        String before = choices();
        boolean enabled = enabled();
        try { call.run(); }
        catch (Exception failure) {
            same(code, failure.getMessage());
            check(code.matches("[A-Z][A-Z_]{2,80}"), code + " would reach the app as RUNTIME_UNAVAILABLE");
            same(before, choices());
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

        for (Call enable : new Call[] {() -> setJev(true), JevSettingsTest::onboard}) aChosenGroupIsKept(enable);
        phone("group/mine", decision(CREDITS));
        JevSettings.INSTANCE.saveEnabled(context, true);
        fails("JEV_MODEL_UNAVAILABLE", () -> manage("testJev"));

        // A group Magpie never lists is reported when the wait ends, and so is a gateway that stays away.
        phone("group/mine", decision("byok/jev-1"), decision(CREDITS));
        fails("JEV_MODEL_UNAVAILABLE", () -> JevSettings.setEnabled(context, true, new Deadline(1_000)));
        for (int read = 0; read < 9; read++) broker.nextCatalogs.add(read == 0 ? broker.catalog : null);
        fails("MAGPIE_UNAVAILABLE", () -> JevSettings.setEnabled(context, true, new Deadline(1_000)));

        // The default takes text, as a chosen model must, and the screen: a text-only jev-latest is passed over,
        // and named as the problem when no Jev takes images. A model the user chose may be text-only.
        for (Call enable : new Call[] {() -> setJev(true), JevSettingsTest::onboard}) {
            phone("", textOnly(CREDITS), decision("other/decider"), decision("byok/jev-1"));
            enable.run();
            check(enabled(), "Jev is on");
            same("[\"byok/jev-1\"]", members(binding()));
            phone("", textOnly(CREDITS), decision("other/decider"));
            fails("JEV_IMAGE_MODEL_REQUIRED", enable);
            phone("group/mine", textOnly("group/mine"), decision(CREDITS));
            enable.run();
            same("group/mine", binding());
        }
        phone("", decision(CREDITS).put("textInput", false), decision("byok/jev-1"));
        setJev(true);
        same("[\"byok/jev-1\"]", members(binding()));
        phone("", decision(CREDITS).put("textInput", false));
        fails("JEV_MODEL_REQUIRED", () -> setJev(true));

        // Nothing chosen and no Jev to default to: the user has to choose, or to give onboarding a key.
        phone("", decision("other/decider"));
        fails("JEV_MODEL_REQUIRED", () -> setJev(true));
        fails("NO_DECISION_MODEL", JevSettingsTest::onboard);
        JevSettings.INSTANCE.saveEnabled(context, true);
        fails("JEV_MODEL_REQUIRED", () -> manage("testJev"));

        // Switching off never needs the catalog.
        phone("group/mine", decision("group/mine"));
        setJev(true);
        broker.decisionsAnswer = false;
        fails("JEV_TEST_FAILED", () -> manage("testJev"));
        broker.catalogReachable = false;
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

        // Undoing the first choice would leave Jev on without a model; undoing a later one does not.
        phone("", decision(CREDITS), decision("group/mine"), decision("group/route-jev"));
        JSONObject first = call("bindSystemAiModel", new JSONObject().put("scene", "jev").put("model", CREDITS)).getJSONObject("undo");
        setJev(true);
        fails("SETTINGS_CHANGED", () -> call("restoreSystemAi", new JSONObject().put("undo", first)));
        JSONObject second = call("bindSystemAi", new JSONObject().put("scene", "jev").put("group", "mine")).getJSONObject("undo");
        call("restoreSystemAi", new JSONObject().put("undo", second));
        same("group/route-jev", binding());
        setJev(false);
        call("restoreSystemAi", new JSONObject().put("undo", first));
        same("", binding());
        // Jev left on without a model by an earlier version: its first choice offers no undo.
        JevSettings.INSTANCE.saveEnabled(context, true);
        check(!call("bindSystemAiModel", choice.put("model", CREDITS)).has("undo"), "an undo that would be refused");

        changesDuringAnOperation();
        aStalledModelGatewayHoldsUpNothingElse();
        changesAtTheSameTimeAreAllKept();
        changesDuringAKeyImportAreKept();
        onboardingWithTheKeyBeingImportedAddsItOnce();
        aGroupTakenByDefaultIsStillTheOneChecked();
        everyStepSharesOneLimit();
        entryPointsGiveUpAfterTenSeconds();
        System.out.println("PASS JevSettingsTest: default and explicit models, a group Magpie has yet to list, onboarding, image capability, choosing while off, undo, changes meanwhile and during a key import, onboarding with the key being imported, a default group changed or deleted, a stalled gateway, time limits, error codes");
        System.exit(0); // The client's idle threads outlive the test.
    }

    private static JSONObject onboard() throws Exception { return AiConnections.enableJev(context); }

    /** [enable], from the settings page or onboarding, waits for the chosen group or reports it, and never replaces it. */
    private static void aChosenGroupIsKept(Call enable) throws Exception {
        // Removed from Magpie, or from Settings too, which is not waited for even if Magpie comes to list it.
        phone("group/mine", decision(CREDITS));
        fails("JEV_MODEL_UNAVAILABLE", enable);
        phone("group/gone", decision(CREDITS));
        broker.nextCatalogs.add(broker.catalog);
        broker.catalog = new JSONArray().put(decision(CREDITS)).put(decision("group/gone"));
        fails("JEV_MODEL_UNAVAILABLE", enable);

        // Chosen moments ago, so in Settings before Magpie lists it; a read that fails meanwhile is not the answer.
        phone("", decision(CREDITS), decision("other/jev-latest"));
        call("bindSystemAiModel", new JSONObject().put("scene", "jev").put("model", CREDITS));
        String chosen = binding();
        JSONArray unsynced = broker.catalog;
        broker.catalog = new JSONArray().put(decision("other/jev-latest")).put(decision(CREDITS)).put(decision(chosen));
        for (JSONArray read : new JSONArray[]{unsynced, unsynced, null}) broker.nextCatalogs.add(read);
        enable.run();
        check(broker.nextCatalogs.isEmpty() && enabled(), "enabled once Magpie listed the group");
        same(chosen, binding());
        // The same after switching off and on again, and for a test, before Magpie lists the group.
        setJev(false);
        broker.nextCatalogs.add(unsynced);
        enable.run();
        broker.nextCatalogs.add(unsynced);
        same(true, manage("testJev").getBoolean("connected"));
        same(chosen, binding());
    }

    /** Settings written by something other than the bridge, such as onboarding or `settings put`. */
    private static void rebind(String group) throws Exception { SceneRoutes.bind(context, "jev", group, true); }

    /** [call] fails with [code] after the group became group/mine meanwhile, and leaves that choice and the switch alone. */
    private static void yields(String code, boolean enabled, Call call) throws Exception {
        try { call.run(); }
        catch (Exception failure) {
            same(code, failure.getMessage());
            same("group/mine", binding());
            same(enabled, enabled());
            return;
        }
        throw new AssertionError("expected " + code);
    }

    private static void changesDuringAnOperation() throws Exception {
        // Another group chosen while Magpie is asked, whether Jev had none, a listed one or one still to be listed.
        for (String before : new String[] {"", "group/text", "group/new"}) {
            phone(before, decision(CREDITS), decision("group/text"), decision("group/mine"));
            JSONObject config = new JSONObject(Settings.Global.values.get(CONFIG));
            config.getJSONArray("groups").put(new JSONObject().put("id", "new").put("members", new JSONArray().put(CREDITS)));
            Settings.Global.values.put(CONFIG, config.toString());
            // The second read is the first one made while waiting for group/new.
            broker.during("decision/models", () -> { if (!before.equals("group/new") || broker.count("decision/models") == 2) rebind("group/mine"); });
            yields("SETTINGS_CHANGED", false, () -> setJev(true));
        }
        // A test answers for the group that is chosen and on, and does not start for one that is not.
        phone("group/text", decision("group/text"), decision("group/mine"));
        fails("JEV_DISABLED", () -> manage("testJev"));
        check(broker.received.isEmpty(), "a Jev that is off is not asked");
        setJev(true);
        broker.during("decision/models", () -> rebind("group/mine"));
        yields("SETTINGS_CHANGED", true, () -> manage("testJev"));
        same(0, broker.count("decision/decide"));
        broker.during("decision/decide", () -> JevSettings.INSTANCE.saveEnabled(context, false));
        yields("JEV_DISABLED", false, () -> manage("testJev"));
        // Switching off wins over a switching on that was still waiting, with a chosen model or the default.
        for (String before : new String[] {"group/mine", ""}) {
            phone(before, decision(CREDITS), decision("group/mine"));
            broker.during("decision/models", () -> setJev(false));
            fails("SETTINGS_CHANGED", () -> setJev(true));
            check(!enabled(), "Jev stays off");
        }
        // A choice saved before Magpie is moved over first, so enabling finds it chosen.
        phone("", decision("byok/jev-1"), decision(CREDITS), decision("group/route-jev"));
        context.getSharedPreferences("agent-settings", 0).edit().putString("jevModel", "byok/jev-1").commit();
        setJev(true);
        same("[\"byok/jev-1\"]", members(binding()));
    }

    /** [call] fails with [code] no later than its [limitMs], give or take the host's scheduling. */
    private static void givesUp(String code, int limitMs, Call call) throws Exception {
        long started = System.nanoTime();
        fails(code, call);
        long took = (System.nanoTime() - started) / 1_000_000;
        check(took <= limitMs + 400, code + " after " + took + " ms of " + limitMs);
    }
    /** An exchange that gave up left no open socket and no thread still working on it. */
    private static void nothingLeftBehind() {
        same(0, LocalSocket.openSockets());
        Thread.getAllStackTraces().forEach((thread, stack) -> {
            for (StackTraceElement frame : stack)
                check(!frame.getClassName().equals(NativeClient.class.getName()), thread.getName() + " is still in " + frame);
        });
    }

    private static void everyStepSharesOneLimit() throws Exception {
        int limit = 600;
        // Each step alone hangs; then each is only slow, and together they are too much.
        for (long[] slow : new long[][] {{3_000, 0, 0}, {0, 3_000, 0}, {0, 0, 3_000}, {250, 250, 250}}) {
            phone("group/mine", decision("group/mine"));
            JevSettings.INSTANCE.saveEnabled(context, true);
            LocalSocket.acceptMs = slow[0]; LocalSocket.takeMs = slow[1]; LocalSocket.answerMs = slow[2];
            for (Call operation : new Call[] {() -> JevSettings.read(context, new Deadline(limit)),
                    () -> JevSettings.setEnabled(context, true, new Deadline(limit)), () -> JevSettings.testConnection(context, new Deadline(limit))}) {
                givesUp("MAGPIE_UNAVAILABLE", limit, operation);
                nothingLeftBehind();
            }
            // The first frame of a chat and a notification's snooze share the client and its limit.
            long started = System.nanoTime();
            try { NativeClient.state(HostBroker.THREAD, limit); throw new AssertionError("expected a timeout"); }
            catch (java.net.SocketTimeoutException expected) { check(System.nanoTime() - started <= (limit + 400) * 1_000_000L, "a late timeout"); }
            nothingLeftBehind();
        }
        // A long request taken bit by bit: each write is in time, all of them are not.
        phone("group/mine", decision("group/mine"));
        LocalSocket.takeMs = 250;
        try {
            NativeClient.exchangeWhole(new JSONObject().put("op", "state").put("padding", "x".repeat(200_000)), limit);
            throw new AssertionError("expected a timeout");
        } catch (java.net.SocketTimeoutException expected) { check(broker.received.isEmpty(), "a request cut short is not answered"); }
        nothingLeftBehind();
        // The import, which takes two requests, the catalog and the test come out of the same limit.
        int longer = 900;
        phone("group/mine", decision("group/mine"));
        JevSettings.INSTANCE.saveEnabled(context, true);
        JevCredentialStore.key = "legacy";
        LocalSocket.answerMs = 250;
        givesUp("JEV_TEST_FAILED", longer, () -> JevSettings.testConnection(context, new Deadline(longer)));
        same(List.of("decision/importLegacy", "decision/importLegacy", "decision/models", "decision/decide"), List.copyOf(broker.received));
        JevCredentialStore.key = "legacy";
        context = new Context();
        givesUp("KEY_NOT_SAVED", 100, () -> JevSettings.read(context, new Deadline(100)));
        // A connection accepted only after the limit sends nothing: nobody waits for what it would do.
        phone("group/mine", decision("group/mine"));
        LocalSocket.acceptMs = 400;
        givesUp("MAGPIE_UNAVAILABLE", 200, () -> JevSettings.read(context, new Deadline(200)));
        Thread.sleep(400);
        check(broker.received.isEmpty(), "sent after the limit: " + broker.received);
    }

    private static CompletableFuture<Void> start(Call call) {
        return CompletableFuture.runAsync(() -> {
            try { call.run(); } catch (Exception failure) { throw new java.util.concurrent.CompletionException(failure); }
        }, NativeClient.io);
    }
    private static void awaitConnections(int count) throws Exception {
        for (int waited = 0; LocalSocket.openSockets() < count; waited++) {
            check(waited < 400, "only " + LocalSocket.openSockets() + " of " + count + " connections");
            Thread.sleep(5);
        }
    }

    private static void aStalledModelGatewayHoldsUpNothingElse() throws Exception {
        JSONObject choice = new JSONObject().put("scene", "jev").put("group", "mine");
        Map<String, Call> stalls = Map.of("readJev", () -> manage("readJev"), "testJev", () -> manage("testJev"),
                "setJev", () -> setJev(true), "enableJev", JevSettingsTest::onboard, "bindSystemAi", () -> call("bindSystemAi", choice));
        for (Map.Entry<String, Call> stall : stalls.entrySet()) {
            phone("group/mine", decision("group/mine"));
            JevSettings.INSTANCE.saveEnabled(context, true);
            LocalSocket.acceptMs = 1_500;
            CompletableFuture<Void> stalled = start(stall.getValue());
            awaitConnections(1);
            long started = System.nanoTime();
            same(false, setJev(false).getBoolean("enabled"));
            check(!enabled(), "Jev is off");
            // Other settings wait for their turn among themselves only.
            if (!stall.getKey().equals("bindSystemAi"))
                call("manageSystemAi", new JSONObject().put("operation", "saveGroup").put("id", "fresh").put("name", "Fresh")
                        .put("members", new JSONArray().put("chat/model")).put("create", true));
            long took = (System.nanoTime() - started) / 1_000_000;
            check(took < 500 && !stalled.isDone(), "switched off after " + took + " ms while " + stall.getKey() + " waits");
            try { stalled.join(); }
            catch (java.util.concurrent.CompletionException failure) {
                same(stall.getKey().equals("testJev") ? "JEV_DISABLED" : "SETTINGS_CHANGED", failure.getCause().getMessage());
            }
            check(!enabled(), "Jev stays off after " + stall.getKey());
        }
    }

    /** Operations that no longer take turns still change one configuration: none may write over another's change. */
    private static void changesAtTheSameTimeAreAllKept() throws Exception {
        for (int round = 0; round < 300; round++) {
            phone("", decision(CREDITS), decision("group/mine"));
            CompletableFuture<Void> group = start(() -> call("manageSystemAi", new JSONObject().put("operation", "saveGroup")
                    .put("id", "fresh").put("name", "Fresh").put("members", new JSONArray().put("chat/model")).put("create", true)));
            CompletableFuture<Void> scene = start(() -> call("bindSystemAi", new JSONObject().put("scene", "memory.text").put("group", "mine")));
            CompletableFuture<Void> jev = start(round % 2 == 0 ? () -> setJev(true) : JevSettingsTest::onboard);
            CompletableFuture.allOf(group, scene, jev).join();
            same("[\"chat/model\"]", members("group/fresh"));
            same("group/mine", SceneRoutes.get(context, "memory.text"));
            same("[\"" + CREDITS + "\"]", members(binding()));
            check(enabled(), "Jev is on");
        }
    }

    /** A group saved and bound while the pre-Magpie key is on its way to Magpie; Jev can be switched off all along. */
    private static void changesDuringAKeyImportAreKept() throws Exception {
        for (boolean enabling : new boolean[] {false, true}) {
            phone("group/mine", decision("group/mine"), new JSONObject().put("id", "group/fresh").put("textInput", true));
            JevSettings.INSTANCE.saveEnabled(context, true);
            JevCredentialStore.key = "legacy";
            java.util.concurrent.CountDownLatch stalled = new java.util.concurrent.CountDownLatch(1), changed = new java.util.concurrent.CountDownLatch(1);
            broker.during("decision/importLegacy", () -> {
                stalled.countDown();
                check(changed.await(5, java.util.concurrent.TimeUnit.SECONDS), "the changes waited for the import");
            });
            CompletableFuture<Void> importing = start(enabling ? () -> setJev(true) : () -> manage("readJev"));
            check(stalled.await(5, java.util.concurrent.TimeUnit.SECONDS), "the import never reached the broker");
            long started = System.nanoTime();
            setJev(false);
            check(!enabled(), "Jev is off");
            long took = (System.nanoTime() - started) / 1_000_000;
            check(took < 500 && !importing.isDone(), "switched off after " + took + " ms of an import");
            call("manageSystemAi", new JSONObject().put("operation", "saveGroup").put("id", "fresh").put("name", "Fresh")
                    .put("members", new JSONArray().put("chat/model")).put("create", true));
            call("bindSystemAi", new JSONObject().put("scene", "memory.text").put("group", "fresh"));
            changed.countDown();
            try { importing.join(); check(!enabling, "enabled after it was switched off"); }
            catch (java.util.concurrent.CompletionException failure) {
                same("SETTINGS_CHANGED", failure.getCause().getMessage());
                check(enabling, "reading failed");
            }
            check(!enabled(), "Jev stays off");
            same("[\"chat/model\"]", members("group/fresh"));
            same("group/fresh", SceneRoutes.get(context, "memory.text"));
            same("group/mine", binding());
            // The key arrived too, once, and without being published.
            JSONArray providers = new JSONObject(Settings.Global.values.get(CONFIG)).getJSONArray("providers");
            same(1, providers.length());
            same("taku-jev-import", providers.getJSONObject(0).getString("credentialRef"));
            check(!providers.toString().contains("legacy"), "the key is in Settings");
            check(JevCredentialStore.key == null, "the private copy is removed");
        }
    }

    /** Onboarding is given the pre-Magpie key after the broker stored it and before its provider is in Settings. */
    private static void onboardingWithTheKeyBeingImportedAddsItOnce() throws Exception {
        phone("", decision(CREDITS));
        JevCredentialStore.key = "legacy";
        broker.during("decision/importLegacy", () -> {
            if (broker.count("decision/importLegacy") == 1) AiConnections.connectJev(context, "legacy");
        });
        manage("readJev");
        same(List.of("decision/importLegacy", "decision/connect", "decision/importLegacy", "decision/models"), List.copyOf(broker.received));
        JSONArray providers = new JSONObject(Settings.Global.values.get(CONFIG)).getJSONArray("providers");
        same(1, providers.length());
        same(java.util.Set.of(providers.getJSONObject(0).getString("credentialRef")), broker.magpie.credentials());
        check(enabled() && JevCredentialStore.key == null, "Jev is on and the private copy is removed");
    }

    /** A group taken because none was chosen, changed or deleted while the catalog was read, is not switched on. */
    private static void aGroupTakenByDefaultIsStillTheOneChecked() throws Exception {
        for (Call enable : new Call[] {() -> setJev(true), JevSettingsTest::onboard}) {
            Map<String, Call> changes = Map.of(
                    "deleted", () -> call("deleteSystemAiGroup", new JSONObject().put("group", "jev-seeing")),
                    "another model", () -> saveMembers("jev-seeing", "chat/model"),
                    "one more model", () -> saveMembers("jev-seeing", "byok/jev-1", "chat/model"));
            for (Map.Entry<String, Call> change : changes.entrySet()) {
                aPhoneWithAJevGroup();
                broker.during("decision/models", () -> change.getValue().run());
                try { enable.run(); throw new AssertionError("enabled with a group that was changed: " + change.getKey()); }
                catch (java.io.IOException failure) { same("SETTINGS_CHANGED", failure.getMessage()); }
                check(!enabled(), "Jev stays off");
                same("", binding());
                same(false, AiConnections.jevStatus(context).getBoolean("ready"));
            }
            // Changes to anything else do not matter.
            aPhoneWithAJevGroup();
            broker.during("decision/models", () -> saveMembers("mine", "chat/model"));
            enable.run();
            check(enabled(), "Jev is on");
            same("group/jev-seeing", binding());
        }
    }
    /** Nothing chosen, and the only Jev Magpie lists is a group. */
    private static void aPhoneWithAJevGroup() throws Exception {
        phone("", decision("group/jev-seeing"));
        call("manageSystemAi", new JSONObject().put("operation", "saveGroup").put("id", "jev-seeing").put("name", "Jev")
                .put("members", new JSONArray().put("byok/jev-1")).put("create", true));
    }
    private static JSONObject saveMembers(String id, String... members) throws Exception {
        return call("manageSystemAi", new JSONObject().put("operation", "saveGroup").put("id", id).put("name", "Changed")
                .put("members", new JSONArray(members)).put("create", false));
    }

    /** The limit the operations themselves set, all at once, with a broker that accepts no connection. */
    private static void entryPointsGiveUpAfterTenSeconds() throws Exception {
        phone("group/mine", decision("group/mine"));
        JevSettings.INSTANCE.saveEnabled(context, true);
        LocalSocket.acceptMs = 15_000;
        List<CompletableFuture<Void>> running = new java.util.ArrayList<>();
        Map<String, Call> operations = Map.of("readJev", () -> manage("readJev"), "setJev", () -> setJev(true),
                "testJev", () -> manage("testJev"), "enableJev", JevSettingsTest::onboard);
        operations.forEach((name, call) -> running.add(CompletableFuture.runAsync(() -> {
            try { givesUp("MAGPIE_UNAVAILABLE", 10_000, call); }
            catch (Exception failure) { throw new AssertionError(name, failure); }
        }, NativeClient.io)));
        for (CompletableFuture<Void> one : running) one.join();
    }
}

package org.agentos.assistant;

import android.content.Context;
import android.net.LocalSocket;
import android.provider.Settings;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/** Settings operations side by side, as the gateway's Binder threads run them. */
public final class SystemAiUiBridgeTest {
    private static final String CONFIG = "taku_system_ai_config", JEV = "taku-credits/jev-latest";
    private static final Set<String> REFUSALS = Set.of("GROUP_IN_USE", "GROUP_NOT_FOUND", "SETTINGS_CHANGED");
    private static Context context;
    private static Broker broker;

    private interface Call { Object run() throws Exception; }

    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
    private static void same(Object expected, Object actual) { check(expected.equals(actual), "expected " + expected + ", got " + actual); }

    /** The Broker behind the actual client. Selecting Magpie binds the assistant as `MagpieSettings.bindModel` does:
     * it reads the configuration and writes all of it back. */
    private static final class Broker implements LocalSocket.Broker {
        private record Moment(String operation, Call call) {}
        private final AtomicReference<Moment> next = new AtomicReference<>();
        private final Object switching = new Object();
        private volatile String mode = "magpie";
        private volatile boolean enabled = true;
        /** Whether Magpie lists a Jev model for a key that onboarding connects. */
        private volatile boolean listed = true;

        /** Runs [call] once, when [operation] next has its answer but has not written or sent it yet. */
        void during(String operation, Call call) { next.set(new Moment(operation, call)); }
        private void reached(String operation) throws Exception {
            Moment moment = next.get();
            if (moment != null && moment.operation.equals(operation) && next.compareAndSet(moment, null)) moment.call.run();
        }

        @Override public String answer(String text) {
            try {
                return new JSONObject().put("ok", true).put("result", result(new JSONObject(text))).toString();
            } catch (Exception failure) {
                return new JSONObject(Map.of("ok", false, "message", String.valueOf(failure.getMessage()))).toString();
            }
        }
        private JSONObject result(JSONObject request) throws Exception {
            String operation = request.getString("op") + "/" + request.optString("action", request.optString("method"));
            // No connection request is answered while the Broker switches.
            if (request.getString("op").equals("modelConnection"))
                synchronized (switching) {
                    if (operation.endsWith("select")) return select(operation, request);
                }
            JSONObject answer = switch (operation) {
                case "systemAi/read" -> new JSONObject().put("enabled", enabled).put("connected", true).put("models", catalog())
                        .put("apps", new JSONObject().put("memory", true));
                case "systemAi/configure", "rpc/account/rateLimits/read", "rpc/account/usage/read" -> new JSONObject();
                case "modelConnection/read" -> new JSONObject().put("mode", mode).put("model", mode.equals("magpie") ? binding("assistant") : "");
                case "decision/connect" -> new JSONObject().put("model", listed ? JEV : "");
                case "decision/models" -> new JSONObject().put("models", catalog());
                case "rpc/account/read" -> new JSONObject().put("account", new JSONObject().put("type", "chatgpt"));
                case "rpc/model/list" -> new JSONObject().put("data", new JSONArray());
                default -> throw new AssertionError("Unexpected broker request " + operation);
            };
            reached(operation);
            JSONObject patch = request.optJSONObject("patch");
            if (patch != null && patch.has("enabled")) enabled = patch.getBoolean("enabled");
            return answer;
        }
        private JSONObject select(String operation, JSONObject request) throws Exception {
            JSONObject config = config();
            Thread.yield();
            reached(operation);
            if (request.getString("mode").equals("magpie")) {
                config.getJSONObject("scenes").put("assistant", request.getString("model"));
                Settings.Global.values.put(CONFIG, config.toString());
            }
            mode = request.getString("mode");
            return new JSONObject().put("mode", mode).put("model", request.getString("model"));
        }
        /** As Magpie last loaded it: a group deleted since is still listed. */
        private static JSONArray catalog() throws Exception {
            JSONArray models = new JSONArray().put(model(JEV, "decision"));
            for (String id : List.of("chat/model", "group/text", "group/mine", "group/spare")) models.put(model(id, "generation"));
            return models;
        }
        private static JSONObject model(String id, String kind) throws Exception {
            return new JSONObject().put("id", id).put("kind", kind).put("textInput", true).put("imageInput", true);
        }
    }

    /** A phone in Magpie mode with three groups, the assistant bound to group/mine, and Jev never set up. */
    private static void phone() throws Exception {
        context = new Context();
        broker = new Broker();
        LocalSocket.broker = broker;
        Settings.Global.values.put(CONFIG, new JSONObject()
                .put("providers", new JSONArray().put(new JSONObject().put("name", "Mine").put("credentialRef", "mine")))
                .put("models", new JSONObject())
                .put("scenes", new JSONObject().put("assistant", "group/mine").put("memory.text", "group/text"))
                .put("groups", new JSONArray().put(group("text", "chat/model")).put(group("mine", "a/model", "b/model"))
                        .put(group("spare", "c/model")))
                .toString());
        manage("readConnection");
    }
    private static JSONObject group(String id, String... members) throws Exception {
        return new JSONObject().put("id", id).put("name", id).put("members", new JSONArray(members)).put("routing", "order");
    }

    private static JSONObject call(String action, JSONObject input) throws Exception { return SystemAiUiBridge.execute(context, action, input); }
    private static JSONObject manage(String operation) throws Exception { return manage(operation, new JSONObject()); }
    private static JSONObject manage(String operation, JSONObject input) throws Exception {
        return call("manageSystemAi", input.put("operation", operation));
    }
    private static JSONObject read() throws Exception { return call("readSystemAi", new JSONObject()); }
    private static JSONObject save(String id, boolean create, String... members) throws Exception {
        return manage("saveGroup", new JSONObject().put("id", id).put("name", "Saved").put("members", new JSONArray(members)).put("create", create));
    }
    private static JSONObject delete(String id) throws Exception { return call("deleteSystemAiGroup", new JSONObject().put("group", id)); }
    private static JSONObject bind(String scene, String id) throws Exception {
        return call("bindSystemAi", new JSONObject().put("scene", scene).put("group", id));
    }
    private static JSONObject bindModel(String scene, String model) throws Exception {
        return call("bindSystemAiModel", new JSONObject().put("scene", scene).put("model", model));
    }
    private static JSONObject select(String mode, String model) throws Exception {
        return manage("selectConnection", new JSONObject().put("mode", mode).put("model", model));
    }
    private static JSONObject set(String operation, boolean enabled) throws Exception {
        return manage(operation, new JSONObject().put("enabled", enabled));
    }
    private static JSONObject setSystemAi(boolean enabled) throws Exception { return call("setSystemAi", new JSONObject().put("enabled", enabled)); }

    private static JSONObject config() throws Exception { return new JSONObject(Settings.Global.values.get(CONFIG)); }
    private static String binding(String scene) throws Exception { return config().getJSONObject("scenes").optString(scene); }
    /** The members of the group [binding] names, or null when there is none. */
    private static String members(String binding) throws Exception {
        JSONArray groups = config().getJSONArray("groups");
        for (int i = 0; i < groups.length(); i++)
            if (binding.equals("group/" + groups.getJSONObject(i).getString("id"))) return groups.getJSONObject(i).getJSONArray("members").toString();
        return null;
    }
    private static void everyBindingHasItsGroup() throws Exception {
        for (String scene : config().getJSONObject("scenes").keySet())
            check(members(binding(scene)) != null, scene + " is bound to the missing " + binding(scene));
    }

    private static CompletableFuture<Object> start(Call call) {
        return CompletableFuture.supplyAsync(() -> {
            try { return call.run(); } catch (Exception failure) { throw new CompletionException(failure); }
        }, NativeClient.io);
    }
    /** What [running] returned; not ending means that operations wait for each other. */
    private static Object ended(String name, CompletableFuture<Object> running) throws Exception {
        try { return running.get(10, TimeUnit.SECONDS); }
        catch (TimeoutException stuck) {
            Thread.getAllStackTraces().forEach((thread, stack) -> { if (thread.getName().startsWith("pool")) System.err.println(thread + " " + List.of(stack)); });
            throw new AssertionError(name + " still waits");
        }
        catch (java.util.concurrent.ExecutionException failure) {
            if (failure.getCause() instanceof Error error) throw error;
            throw (Exception) failure.getCause();
        }
    }
    private static void fails(String code, Call call) throws Exception {
        try { call.run(); }
        catch (Exception failure) { same(code, failure.getMessage()); return; }
        throw new AssertionError("expected " + code);
    }

    /** [running], which has reached [operation] at the Broker and stays there until [release]. */
    private record Stalled(CompletableFuture<Object> running, CountDownLatch released) {
        static Stalled at(String operation, Call call) throws Exception {
            CountDownLatch reached = new CountDownLatch(1), released = new CountDownLatch(1);
            broker.during(operation, () -> {
                reached.countDown();
                check(released.await(30, TimeUnit.SECONDS), "never released");
                return null;
            });
            CompletableFuture<Object> running = start(call);
            check(reached.await(10, TimeUnit.SECONDS), "never reached " + operation);
            return new Stalled(running, released);
        }
        Object release() throws Exception {
            released.countDown();
            return ended("the stalled operation", running);
        }
    }

    public static void main(String[] args) {
        try { run(); }
        catch (Throwable failure) { failure.printStackTrace(); System.exit(1); }
        System.out.println("PASS SystemAiUiBridgeTest: one configuration read, readings beside slow operations, the default connection, bindings checked again, concurrent groups, a connection switch beside other changes, Jev switched off meanwhile, also while onboarding connects it, the Taku AI switch, all changes at once");
        System.exit(0); // The client's idle threads outlive the test.
    }
    private static void run() throws Exception {
        aReadingTakesTheConfigurationOnce();
        aSlowOperationHoldsUpNoReading();
        theDefaultConnectionIsKnownOnceRead();
        aBindingIsCheckedAgainInItsTurn();
        theAssistantIsBoundInMagpieModeOnly();
        groupsSavedAtTheSameTimeAreAllKept();
        aSwitchKeepsWhatIsChangedMeanwhile();
        switchingJevOffEndsASwitchingOnThatWaitsForItsTurn();
        switchingJevOffEndsAConnectionWithAKey();
        aGroupIsNotDeletedWhileItIsSelected();
        theTakuAiSwitchReportsWhatItReplaced();
        everyChangeAtOnce();
        theTurnComesFirst();
    }

    private static void aReadingTakesTheConfigurationOnce() throws Exception {
        phone();
        Settings.Global.reads.set(0);
        JSONObject state = read();
        same(1, Settings.Global.reads.get());
        JSONObject provider = state.getJSONArray("providers").getJSONObject(0);
        check(provider.getString("name").equals("Mine") && provider.getBoolean("configured") && provider.length() == 2, "the provider is " + provider);
        same(3, state.getJSONArray("groups").length());
        same("group/mine", state.getJSONObject("bindings").getString("assistant"));
        same("magpie", state.getString("assistantMode"));
    }

    private static void aSlowOperationHoldsUpNoReading() throws Exception {
        Map<String, Call> readings = new LinkedHashMap<>();
        readings.put("readSystemAi", SystemAiUiBridgeTest::read);
        for (String operation : List.of("readAccount", "readLimits", "readComposerScreenshots", "readJev", "readConnection"))
            readings.put(operation, () -> manage(operation));
        // Settings that have nothing to do with the Broker do not wait for it either.
        readings.put("setComposerScreenshots", () -> set("setComposerScreenshots", true));
        readings.put("setAssistScreenshots", () -> set("setAssistScreenshots", true));
        readings.put("switching Jev off", () -> set("setJev", false));

        Map<String, Map.Entry<String, Call>> slow = new LinkedHashMap<>();
        slow.put("selectConnection", Map.entry("modelConnection/select", () -> select("magpie", "group/text")));
        slow.put("setSystemAi", Map.entry("systemAi/configure", () -> setSystemAi(false)));
        slow.put("setApp", Map.entry("systemAi/configure", () -> manage("setApp", new JSONObject().put("app", "memory").put("enabled", false))));
        slow.put("bindSystemAi", Map.entry("systemAi/read", () -> bind("memory.text", "mine")));
        slow.put("binding the assistant", Map.entry("modelConnection/read", () -> bind("assistant", "text")));
        slow.put("readSystemAi", Map.entry("systemAi/read", SystemAiUiBridgeTest::read));
        slow.put("readConnection", Map.entry("modelConnection/read", () -> manage("readConnection")));
        slow.put("readAccount", Map.entry("rpc/account/read", () -> manage("readAccount")));
        slow.put("readLimits", Map.entry("rpc/account/usage/read", () -> manage("readLimits")));
        slow.put("readJev", Map.entry("decision/models", () -> manage("readJev")));
        for (Map.Entry<String, Map.Entry<String, Call>> one : slow.entrySet()) {
            phone();
            Stalled stalled = Stalled.at(one.getValue().getKey(), one.getValue().getValue());
            for (Map.Entry<String, Call> reading : readings.entrySet()) {
                // Reading the connection itself waits for a switch or reading of it that is under way.
                if (reading.getKey().equals("readConnection") && Set.of("selectConnection", "readConnection").contains(one.getKey())) continue;
                Object result = ended(reading.getKey() + " beside " + one.getKey(), start(reading.getValue()));
                if (reading.getKey().equals("readSystemAi")) same("magpie", ((JSONObject) result).getString("assistantMode"));
            }
            check(!stalled.running().isDone(), one.getKey() + " did not wait");
            stalled.release();
        }
    }

    /** ChatGPT, which nobody had to select: reading it the first time records it, and changes nothing sends depend on. */
    private static void theDefaultConnectionIsKnownOnceRead() throws Exception {
        phone();
        context = new Context();
        broker.mode = "openai";
        long generation = ComposerOptions.INSTANCE.getConnectionGeneration();
        for (String known : List.of("unknown", "openai")) {
            Stalled reading = Stalled.at("modelConnection/read", () -> manage("readConnection"));
            JSONObject state = (JSONObject) ended("readSystemAi beside readConnection", start(SystemAiUiBridgeTest::read));
            check(!reading.running().isDone(), "readConnection did not wait");
            same(known, state.getString("assistantMode"));
            same("openai", ((JSONObject) reading.release()).getString("mode"));
        }
        same(generation, ComposerOptions.INSTANCE.getConnectionGeneration());
    }

    private static void aBindingIsCheckedAgainInItsTurn() throws Exception {
        Map<String, Call> bindings = Map.of("the group", () -> bind("memory.text", "spare"), "its catalog entry", () -> bindModel("memory.text", "group/spare"));
        for (Call binding : bindings.values()) {
            phone();
            broker.during("systemAi/read", () -> delete("spare"));
            fails("GROUP_NOT_FOUND", binding);
            same("group/text", binding("memory.text"));
            phone();
            broker.during("systemAi/read", () -> save("spare", false, "other/model"));
            fails("SETTINGS_CHANGED", binding);
            same("group/text", binding("memory.text"));
            // Another name, or a change to another group, does not matter.
            phone();
            broker.during("systemAi/read", () -> { save("mine", false, "other/model"); return save("spare", false, "c/model"); });
            binding.run();
            same("group/spare", binding("memory.text"));
        }
        // A model keeps no group that was deleted or changed meanwhile: it gets one that serves it alone.
        for (Call change : new Call[] {() -> delete("only"), () -> save("only", false, "other/model")}) {
            phone();
            save("only", true, JEV);
            broker.during("systemAi/read", change);
            bindModel("jev", JEV);
            same("group/route-jev", binding("jev"));
            same("[\"" + JEV + "\"]", members("group/route-jev"));
        }
    }

    private static void theAssistantIsBoundInMagpieModeOnly() throws Exception {
        phone();
        bind("assistant", "text");
        same("group/text", binding("assistant"));
        broker.during("systemAi/read", () -> select("openai", ""));
        fails("ASSISTANT_MODE_NOT_MAGPIE", () -> bind("assistant", "mine"));
        same("group/text", binding("assistant"));
    }

    private static void groupsSavedAtTheSameTimeAreAllKept() throws Exception {
        phone();
        List<CompletableFuture<Object>> writers = new ArrayList<>();
        CountDownLatch together = new CountDownLatch(1);
        for (int thread = 0; thread < 8; thread++) {
            int writer = thread;
            writers.add(start(() -> {
                together.await();
                for (int i = 0; i < 50; i++) save("w" + writer + "-" + i, true, "chat/model");
                return null;
            }));
        }
        together.countDown();
        for (CompletableFuture<Object> writer : writers) ended("saveGroup", writer);
        same(3 + 8 * 50, config().getJSONArray("groups").length());
    }

    /** The Broker has read the configuration and is about to write it back with the assistant's new binding. */
    private static void aSwitchKeepsWhatIsChangedMeanwhile() throws Exception {
        phone();
        Stalled switching = Stalled.at("modelConnection/select", () -> select("magpie", "group/text"));
        Map<String, CompletableFuture<Object>> changes = Map.of("saveGroup", start(() -> save("fresh", true, "chat/model")),
                "bindSystemAi", start(() -> bind("memory.text", "mine")), "setJev", start(() -> set("setJev", true)));
        // Jev's own limit covers the wait for a turn too.
        fails("SETTINGS_CHANGED", () -> JevSettings.setEnabled(context, true, new Deadline(300)));
        for (Map.Entry<String, CompletableFuture<Object>> change : changes.entrySet())
            check(!change.getValue().isDone(), change.getKey() + " did not wait for the switch");
        switching.release();
        for (Map.Entry<String, CompletableFuture<Object>> change : changes.entrySet()) ended(change.getKey(), change.getValue());
        same("group/text", binding("assistant"));
        same("[\"chat/model\"]", members("group/fresh"));
        same("group/mine", binding("memory.text"));
        same("[\"" + JEV + "\"]", members(binding("jev")));
        check(JevSettings.enabled(context), "Jev is on");
    }

    /** Jev's model from before Magpie is moved over in a turn; switching Jev off does not wait for that turn and still counts. */
    private static void switchingJevOffEndsASwitchingOnThatWaitsForItsTurn() throws Exception {
        phone();
        android.content.SharedPreferences preferences = context.getSharedPreferences("agent-settings", 0);
        preferences.edit().putString("jevModel", "group/spare").commit();
        Stalled switching = Stalled.at("modelConnection/select", () -> select("magpie", "group/text"));
        AtomicReference<Thread> enabler = new AtomicReference<>();
        CompletableFuture<Object> enabling = start(() -> { enabler.set(Thread.currentThread()); return set("setJev", true); });
        awaitWaitingIn("migrateLegacyModel", Thread.State.TIMED_WAITING, enabler);
        ended("switching Jev off", start(() -> set("setJev", false)));
        check(!switching.running().isDone() && !enabling.isDone(), "switching Jev off waited for the switch");
        switching.release();
        fails("SETTINGS_CHANGED", () -> ended("setJev", enabling));
        check(!JevSettings.enabled(context), "Jev was switched on again");
        // The model was moved over all the same, and a later request switches Jev on.
        same("group/spare", binding("jev"));
        check(!preferences.contains("jevModel"), "the old model choice is still there");
        set("setJev", true);
        check(JevSettings.enabled(context), "Jev is on");
    }
    /** Onboarding connects with a key: whatever that waits for, Jev switched off meanwhile stays off with the model it had. */
    private static void switchingJevOffEndsAConnectionWithAKey() throws Exception {
        Call onboarding = () -> AiConnections.connectJev(context, "apikey_test");
        for (String before : List.of("", "mine")) {
            // The key is saved and the connection waits for its turn to bind the model.
            phone();
            if (!before.isEmpty()) SceneRoutes.bind(context, "jev", "group/" + before, true);
            Stalled switching = Stalled.at("modelConnection/select", () -> select("magpie", "group/text"));
            AtomicReference<Thread> connector = new AtomicReference<>();
            CompletableFuture<Object> connecting = start(() -> { connector.set(Thread.currentThread()); return onboarding.run(); });
            awaitWaitingIn("switchOn", Thread.State.TIMED_WAITING, connector);
            endsWithJevOff(Map.of("connectJev", connecting), switching);
            // The Broker still adds the key, and another connection waits for that one. A model that is not listed yet
            // must not be the answer either: onboarding would go on to switch Jev on once it is.
            for (boolean listed : new boolean[] {false, true}) {
                broker.listed = listed;
                Stalled first = Stalled.at("decision/connect", onboarding);
                AtomicReference<Thread> next = new AtomicReference<>();
                CompletableFuture<Object> second = start(() -> { next.set(Thread.currentThread()); return onboarding.run(); });
                awaitWaitingIn("connectJev", Thread.State.BLOCKED, next);
                endsWithJevOff(Map.of("the first connectJev", first.running(), "the second connectJev", second), first);
            }
            // Connecting again, after it was switched off, switches Jev on.
            onboarding.run();
            check(JevSettings.enabled(context), "Jev is on");
            same("[\"" + JEV + "\"]", members(binding("jev")));
        }
    }
    /** Jev, switched off while [connecting] waits for [stalled], stays off with its binding and groups as they were. */
    private static void endsWithJevOff(Map<String, CompletableFuture<Object>> connecting, Stalled stalled) throws Exception {
        String binding = binding("jev"), groups = config().getJSONArray("groups").toString();
        ended("switching Jev off", start(() -> set("setJev", false)));
        for (Map.Entry<String, CompletableFuture<Object>> one : connecting.entrySet()) check(!one.getValue().isDone(), one.getKey() + " did not wait");
        stalled.released().countDown();
        ended("the stalled operation", stalled.running().exceptionally(refused -> null));
        for (Map.Entry<String, CompletableFuture<Object>> one : connecting.entrySet()) fails("SETTINGS_CHANGED", () -> ended(one.getKey(), one.getValue()));
        check(!JevSettings.enabled(context), "Jev was switched on again");
        same(binding, binding("jev"));
        same(groups, config().getJSONArray("groups").toString());
    }
    /** Returns once [thread] is in [state] within [method]. */
    private static void awaitWaitingIn(String method, Thread.State state, AtomicReference<Thread> thread) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Thread waiting = thread.get();
            if (waiting != null && waiting.getState() == state)
                for (StackTraceElement frame : waiting.getStackTrace()) if (frame.getMethodName().equals(method)) return;
            Thread.sleep(5);
        }
        throw new AssertionError("nothing waits in " + method);
    }

    private static void aGroupIsNotDeletedWhileItIsSelected() throws Exception {
        phone();
        Stalled switching = Stalled.at("modelConnection/select", () -> select("magpie", "group/spare"));
        CompletableFuture<Object> deleting = start(() -> delete("spare"));
        switching.release();
        fails("GROUP_IN_USE", () -> ended("deleteSystemAiGroup", deleting));
        everyBindingHasItsGroup();
        // Deleted first: the Broker's catalog still lists it.
        phone();
        delete("spare");
        fails("GROUP_NOT_FOUND", () -> select("magpie", "group/spare"));
        same("group/mine", binding("assistant"));
    }

    private static void theTakuAiSwitchReportsWhatItReplaced() throws Exception {
        for (int round = 0; round < 100; round++) {
            phone();
            CompletableFuture<Object> one = start(() -> setSystemAi(false)), other = start(() -> setSystemAi(false));
            List<JSONObject> receipts = new ArrayList<>();
            for (CompletableFuture<Object> each : List.of(one, other)) receipts.add(((JSONObject) ended("setSystemAi", each)).getJSONObject("undo"));
            check(receipts.get(0).getBoolean("before") != receipts.get(1).getBoolean("before"), "both switched Taku AI off");
        }
    }

    private static void everyChangeAtOnce() throws Exception {
        for (int round = 0; round < 300; round++) {
            phone();
            JSONObject undo = bind("memory.text", "mine").getJSONObject("undo");
            Map<String, Call> changes = new LinkedHashMap<>();
            changes.put("saveGroup", () -> save("fresh", true, "chat/model"));
            changes.put("deleteSystemAiGroup", () -> delete("spare"));
            changes.put("bindSystemAi", () -> bind("org.agentos.assistant.text", "spare"));
            changes.put("bindSystemAiModel", () -> bindModel("screen", "chat/model"));
            changes.put("setJev", () -> set("setJev", true));
            changes.put("selectConnection", () -> select("magpie", "group/spare"));
            changes.put("setSystemAi", () -> setSystemAi(false));
            changes.put("restoreSystemAi", () -> call("restoreSystemAi", new JSONObject().put("undo", undo)));
            changes.put("readSystemAi", SystemAiUiBridgeTest::read);
            Map<String, CompletableFuture<Object>> running = new LinkedHashMap<>();
            changes.forEach((name, change) -> running.put(name, start(change)));
            Map<String, Boolean> done = new LinkedHashMap<>();
            for (Map.Entry<String, CompletableFuture<Object>> one : running.entrySet()) {
                try { ended(one.getKey(), one.getValue()); done.put(one.getKey(), true); }
                catch (java.io.IOException refused) {
                    check(REFUSALS.contains(refused.getMessage()), one.getKey() + " failed with " + refused.getMessage());
                    done.put(one.getKey(), false);
                }
            }
            // Only the changes around the deleted group may be refused; every other one is there.
            for (String name : List.of("saveGroup", "bindSystemAiModel", "setJev", "setSystemAi", "restoreSystemAi", "readSystemAi"))
                check(done.get(name), name + " was refused");
            everyBindingHasItsGroup();
            same("[\"chat/model\"]", members("group/fresh"));
            same("group/text", binding("memory.text"));
            same("[\"chat/model\"]", members(binding("screen")));
            same("[\"" + JEV + "\"]", members(binding("jev")));
            same(done.get("deleteSystemAiGroup"), members("group/spare") == null);
            same(done.get("selectConnection") ? "group/spare" : "group/mine", binding("assistant"));
            same(done.get("bindSystemAi") ? "group/spare" : "", binding("org.agentos.assistant.text"));
        }
    }

    /** Waiting for a turn under the monitor would hold up those who have the turn and need the monitor. */
    private static void theTurnComesFirst() throws Exception {
        phone();
        synchronized (SceneRoutes.class) {
            for (Call change : new Call[] {() -> SceneRoutes.bind(context, "jev", "group/mine", true), () -> SceneRoutes.change(100, () -> null)})
                fails("The turn comes before the monitor", change);
        }
        same("", binding("jev"));
    }
}

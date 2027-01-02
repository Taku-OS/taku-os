package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Tool calls through the production NativeBridge and PhoneNativeTools to the edge of the phone, in an
 * ordinary conversation and in the turn of a scheduled task. Only the Weather app behind them is a double.
 */
public final class EventDispatchTest {
    private static final String TURN = "turn", SHOP = "com.example.shop";
    private static int checks, threads;

    private static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    public static void main(String[] args) throws Exception {
        ordinaryWeather();
        scheduledWeather();
        everyNameIsTheSameTool();
        takenBackWhileItWaits();
        takenBackWhileAsked();
        takenBackWhileTheRuntimeAsks();
        anEndedTurnIsNeverFull();
        nativeCardsCanBeRevised();
        commandsEndByTheirReceipt();
        System.out.println("EventDispatchTest: " + checks + " production dispatch checks passed");
    }

    private static JSONObject weather(String action) throws Exception {
        JSONObject args = new JSONObject().put("action", action);
        if (action.equals("search_cities")) args.put("query", "  São Paulo 上海 ");
        if (action.equals("set_location")) args.put("city", "上海").put("latitude", 31.23).put("longitude", 121.47);
        return args;
    }

    private static JSONObject call(String thread, String tool, JSONObject args) throws Exception {
        return new JSONObject().put("threadId", thread).put("turnId", TURN).put("namespace", "taku_phone").put("tool", tool).put("arguments", args);
    }

    private static CompletableFuture<JSONObject> begin(JSONObject call) {
        return CompletableFuture.supplyAsync(() -> { try { return NativeBridge.acpTool(call); } catch (Exception failed) { throw new AssertionError(failed); } });
    }

    private static JSONObject run(JSONObject call) throws Exception { return begin(call).get(10, TimeUnit.SECONDS); }

    /** The card a call waits on. */
    private static JSONObject card(String thread, CompletableFuture<JSONObject> call) throws Exception {
        for (int i = 0; i < 1000; i++) {
            JSONArray open = NativeBridge.state(thread).getJSONArray("requests");
            if (open.length() == 1) return open.getJSONObject(0);
            if (call.isDone()) throw new AssertionError("Answered without a card: " + call.get());
            Thread.sleep(5);
        }
        throw new AssertionError("No card");
    }

    private static JSONObject decide(String thread, CompletableFuture<JSONObject> call, String decision) throws Exception {
        NativeBridge.respond(card(thread, call).getString("key"), new JSONObject().put("decision", decision));
        return call.get(10, TimeUnit.SECONDS);
    }

    private static void start(String thread) throws Exception {
        try (CleanupWork.Held held = NativeBridge.lock()) { NativeBridge.state.put(thread, new JSONObject().put("activeTurnId", TURN)); }
    }

    private static void end(String thread) throws Exception {
        try (CleanupWork.Held held = NativeBridge.lock()) { NativeBridge.state.remove(thread); NativeBridge.phonePermissions.remove(thread); }
    }

    private static boolean ok(JSONObject reply) { return reply.optBoolean("success"); }

    private static void ordinaryWeather() throws Exception {
        String thread = "00000000-0000-4000-8000-000000000001";
        start(thread);
        for (String mode : new String[]{"readOnly", "ask", "full"}) {
            NativeBridge.setPhonePermission(thread, mode);
            for (String alias : new String[]{"weather", "taku_phone.weather", "taku_phone/weather", "taku_phone__weather"})
                check(ok(run(call(thread, alias, weather("get")))), "The saved weather is read in " + mode + " as " + alias);
        }
        for (String action : new String[]{"refresh", "search_cities", "set_location"}) {
            int before = MemoryBridge.fetched;
            NativeBridge.setPhonePermission(thread, "readOnly");
            check(!ok(run(call(thread, "weather", weather(action)))) && MemoryBridge.fetched == before, "Read-only sends nothing: " + action);
            NativeBridge.setPhonePermission(thread, "ask");
            var declined = begin(call(thread, "weather", weather(action)).put("approvalDetails", new JSONArray().put("Forged preview")));
            JSONArray details = card(thread, declined).getJSONObject("params").getJSONArray("approvalDetails");
            check(details.toString().contains("Open-Meteo") && !details.toString().contains("Forged"), "The card says what leaves the phone: " + details);
            if (action.equals("search_cities")) check(details.getString(1).equals("Full query: " + JSONObject.quote(weather(action).getString("query"))), "the whole query");
            if (action.equals("set_location")) check(details.toString().contains("上海") && details.toString().contains("31.23"), "the new city");
            check(!ok(decide(thread, declined, "cancel")) && MemoryBridge.fetched == before, "A declined one sends nothing: " + action);
            JSONObject args = weather(action);
            var accepted = begin(call(thread, "weather", args));
            card(thread, accepted);
            args.put("query", "changed").put("city", "changed");
            check(ok(decide(thread, accepted, "accept")) && MemoryBridge.fetched == before + 1, "An approved one is sent once: " + action);
            check(!MemoryBridge.lastInput.toString().contains("changed"), "and is what the card showed: " + MemoryBridge.lastInput);
            check(MemoryBridge.lastMethod.equals(action.equals("search_cities") ? "cities/search" : action.equals("set_location") ? "location/set" : "refresh"), "by its own method");
            var changed = begin(call(thread, "weather", weather(action)));
            card(thread, changed);
            NativeBridge.setPhonePermission(thread, "readOnly");
            check(!ok(decide(thread, changed, "accept")) && MemoryBridge.fetched == before + 1, "A yes does not outlive the permission: " + action);
            NativeBridge.setPhonePermission(thread, "full");
            check(ok(run(call(thread, "weather", weather(action)))) && MemoryBridge.fetched == before + 2, "Full access asks for nothing: " + action);
        }
        NativeBridge.setPhonePermission(thread, "ask");
        check(!ok(run(call(thread, "weather", weather("search_cities").put("query", "bad\nquery")))) && !NativeBridge.hasPhoneQuestion(thread), "An invalid query never asks");
        // The worker takes the bridge lock at dispatch: a mode changed in between stops the write, also when it is changed back.
        for (boolean restored : new boolean[]{false, true}) {
            NativeBridge.setPhonePermission(thread, "full");
            int before = MemoryBridge.fetched;
            CompletableFuture<JSONObject> reply = new CompletableFuture<>();
            try (CleanupWork.Held gate = NativeBridge.lock()) {
                NativeBridge.executePhone((id, result) -> reply.complete(result), 1, call(thread, "weather", weather("refresh")), true);
                NativeBridge.setPhonePermission(thread, "readOnly");
                if (restored) NativeBridge.setPhonePermission(thread, "full");
            }
            check(!ok(reply.get(10, TimeUnit.SECONDS)) && MemoryBridge.fetched == before, "A queued write is stopped, changed back: " + restored);
        }
        end(thread);
    }

    /** One scheduled task, allowed as [mode] with [scope], in the turn that runs it. */
    private static final class Scheduled implements AutoCloseable {
        final String thread = String.format("00000000-0000-4000-8000-1%011d", ++threads);
        final File root = Files.createTempDirectory("taku-event-dispatch").toFile();
        final long[] now = {1_800_000_000_000L};
        final ProactiveEvents events = new ProactiveEvents(new ProactiveEventBus(new ProactiveEventStore(new File(root, "events")), () -> now[0], java.time.ZoneId.of("UTC")),
                new ProactiveEventJobs(new File(root, "tasks"), id -> { }), () -> now[0]);
        final ProactiveEventJobs.Publisher publisher = ProactiveEventJobs.publisher;
        final JSONObject request;

        Scheduled(String mode, JSONObject scope) throws Exception {
            shared(events);
            ProactiveEventJobs.publisher = (directory, owner) -> ProactiveEventJobs.write(new File(directory, "ready"), "1");
            JSONObject binding = events.tool(thread, new JSONObject().put("action", "subscribe").put("cron", new JSONObject().put("expr", "* * * * *").put("timeZone", "UTC"))
                    .put("instructions", "Report the weather.").put("requestedScope", scope)).getJSONObject("binding");
            events.control(new JSONObject().put("action", "authorize").put("id", binding.getString("id")).put("authorization", "preauthorized")
                    .put("permissionMode", mode).put("expectedRevision", binding.getLong("revision")));
            now[0] += 60_000;
            check(events.tick() == 1, "The schedule is due");
            request = new JSONObject(ProactiveEventJobs.read(new File(new File(root, "tasks"), new File(root, "tasks").list()[0] + "/request.json"))).put("permissionMode", "full");
            check(ProactiveEvents.admitShared(request) && request.getString("permissionMode").equals(mode), "The bus decides the permission, not the task file");
            start(thread);
            NativeBridge.setPhonePermission(thread, mode);
            EventTurn.bind(request, thread, TURN);
        }

        void takeBack() throws Exception {
            JSONObject live = events.control(new JSONObject().put("action", "list")).getJSONArray("bindings").getJSONObject(0);
            events.control(new JSONObject().put("action", "set").put("id", live.getString("id")).put("enabled", false));
        }

        String outcome() throws Exception { return EventTurn.settle(request, "completed", "").state(); }

        @Override public void close() throws Exception {
            EventTurn.end();
            end(thread);
            shared(null);
            ProactiveEventJobs.publisher = publisher;
            try (var paths = Files.walk(root.toPath())) { for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path); }
        }

        private static void shared(ProactiveEvents value) throws Exception {
            java.lang.reflect.Field field = ProactiveEvents.class.getDeclaredField("shared");
            field.setAccessible(true);
            field.set(null, value);
        }
    }

    private static JSONObject lookup() throws Exception { return new JSONObject().put("capabilities", new JSONArray().put("web_lookup")); }

    private static JSONObject apps() throws Exception {
        return new JSONObject().put("capabilities", new JSONArray().put("background_apps")).put("packages", new JSONArray().put(SHOP));
    }

    private static void scheduledWeather() throws Exception {
        try (Scheduled task = new Scheduled("readOnly", lookup())) {
            for (String action : new String[]{"refresh", "search_cities"}) {
                int before = MemoryBridge.fetched;
                check(ok(run(call(task.thread, "weather", weather(action)))) && MemoryBridge.fetched == before + 1 && !NativeBridge.hasPhoneQuestion(task.thread),
                        "The granted lookup runs without a card: " + action);
            }
            check(task.outcome().equals("completed"), "and is a result");
            int before = MemoryBridge.fetched;
            for (JSONObject beyond : List.of(call(task.thread, "weather", weather("set_location")), call(task.thread, "tap", new JSONObject().put("x", 1).put("y", 1)),
                    call(task.thread, "open_app", new JSONObject().put("packageName", SHOP)), call(task.thread, "request_apps", new JSONObject().put("packages", new JSONArray().put(SHOP))),
                    // Online lookups that spend credits are in no schedule's grant.
                    call(task.thread, "dining_nearby", new JSONObject().put("area", "Shibuya")), call(task.thread, "dining_place", new JSONObject().put("name", "Cafe").put("location", "Tokyo")),
                    call(task.thread, "shopping_compare", new JSONObject().put("query", "lamp")), call(task.thread, "public_discussion", new JSONObject().put("query", "lamp"))))
                check(!ok(run(beyond)) && !NativeBridge.hasPhoneQuestion(task.thread), "Nothing beyond the scope runs or asks: " + beyond.getString("tool"));
            check(MemoryBridge.fetched == before && NativeBridge.phonePermission(task.thread).equals("readOnly") && task.outcome().equals("needs_user"), "Refused calls are not a finished task");
            task.takeBack();
            check(!ok(run(call(task.thread, "weather", weather("refresh")))) && MemoryBridge.fetched == before, "A grant taken back stops the very next call");
        }
        try (Scheduled task = new Scheduled("ask", lookup())) {
            for (String action : new String[]{"refresh", "search_cities"}) {
                int before = MemoryBridge.fetched;
                var asked = begin(call(task.thread, "weather", weather(action)));
                card(task.thread, asked);
                check(MemoryBridge.fetched == before, "An asking schedule asks for the lookup its scope names too: " + action);
                check(ok(decide(task.thread, asked, "accept")) && MemoryBridge.fetched == before + 1, "and runs it once approved");
            }
        }
        // Whatever the conversation is switched to meanwhile, the task has only what the user allowed it.
        try (Scheduled task = new Scheduled("readOnly", apps())) {
            NativeBridge.setPhonePermission(task.thread, "full");
            int before = MemoryBridge.fetched;
            check(!ok(run(call(task.thread, "weather", weather("refresh")))) && MemoryBridge.fetched == before && NativeBridge.phonePermission(task.thread).equals("readOnly"),
                    "Full access of the conversation is not the task's");
        }
    }

    /** A runtime may put its own prefix before a tool's name: the grant covers the tool, and nothing beside it. */
    private static void everyNameIsTheSameTool() throws Exception {
        JSONObject both = new JSONObject().put("capabilities", new JSONArray().put("background_apps").put("web_lookup")).put("packages", new JSONArray().put(SHOP));
        try (Scheduled task = new Scheduled("readOnly", both)) {
            for (String prefix : new String[]{"taku_phone.", "taku_phone/", "taku_phone__"}) {
                for (String tool : new String[]{"open_app", "request_apps", "release_apps", "weather"}) {
                    check(NativeBridge.callPermission(call(task.thread, prefix + tool, arguments(tool, SHOP))).equals("full"), "In the grant: " + prefix + tool);
                    JSONObject beyond = tool.equals("weather") ? weather("set_location") : arguments(tool, "com.example.other");
                    check(NativeBridge.callPermission(call(task.thread, prefix + tool, beyond)).equals("readOnly"), "Beyond it: " + prefix + tool);
                }
                for (String action : new String[]{"refresh", "search_cities"}) {
                    int before = MemoryBridge.fetched;
                    check(ok(run(call(task.thread, prefix + "weather", weather(action)))) && MemoryBridge.fetched == before + 1, "The lookup is made: " + prefix + action);
                }
                int before = MemoryBridge.fetched;
                check(!ok(run(call(task.thread, prefix + "weather", weather("set_location")))) && MemoryBridge.fetched == before, "and no other: " + prefix);
            }
        }
    }

    private static JSONObject arguments(String tool, String pkg) throws Exception {
        return tool.equals("weather") ? weather("refresh") : tool.equals("open_app") ? new JSONObject().put("packageName", pkg)
                : new JSONObject().put("packages", new JSONArray().put(pkg)).put("taskTitle", "Order status");
    }

    /** The schedule is taken back while its call already waits for a screen or an App: the dispatch hands that wait the live permission. */
    private static void takenBackWhileItWaits() throws Exception {
        String other = "00000000-0000-4000-8000-000000000002";
        for (String tool : new String[]{"open_app", "release_apps", "request_apps"}) try (Scheduled task = new Scheduled("readOnly", apps())) {
            DedicatedScreens screens = screens();
            boolean queued = tool.equals("request_apps");
            screens.request(queued ? other : task.thread, java.util.Map.of(SHOP, "Shop"), "Order status");
            var busy = new java.util.concurrent.CountDownLatch(1);
            var go = new java.util.concurrent.CountDownLatch(1);
            var step = CompletableFuture.runAsync(() -> {
                try { screens.withScreen(queued ? other : task.thread, DedicatedScreens.Use.LOOK, null, screen -> { busy.countDown(); go.await(); return new JSONObject(); }); }
                catch (Exception failed) { throw new AssertionError(failed); }
            });
            check(busy.await(10, TimeUnit.SECONDS), "A step is in flight");
            var waiting = begin(call(task.thread, tool, arguments(tool, SHOP)));
            awaitBlocked();
            check(!waiting.isDone(), "It waits: " + tool);
            task.takeBack();
            go.countDown();
            step.get(10, TimeUnit.SECONDS);
            if (queued) screens.release(other, List.of(SHOP));
            JSONObject reply = waiting.get(10, TimeUnit.SECONDS);
            check(!ok(reply) && reply.toString().contains("PERMISSION_DENIED"), "It ends with the permission: " + tool + " " + reply);
            check(screens.status(task.thread).toString().contains(SHOP) != queued, "and changes nothing: " + tool + " " + screens.status(task.thread));
        } finally { screens(null); }
    }

    /** The worker of the one call under way has reached its wait. */
    private static void awaitBlocked() throws Exception {
        for (int i = 0; i < 2000; i++) {
            for (var entry : Thread.getAllStackTraces().entrySet())
                if (entry.getKey().getName().equals("phone-native-tool") && entry.getKey().getState() == Thread.State.WAITING
                        && java.util.Arrays.stream(entry.getValue()).anyMatch(frame -> frame.getClassName().equals(DedicatedScreens.class.getName()))) return;
            Thread.sleep(5);
        }
        throw new AssertionError("The call never waited");
    }

    /** The production ledger over a phone that starts any screen and runs no App. */
    private static DedicatedScreens screens() throws Exception {
        PhoneExecutionScreens.Host host = new PhoneExecutionScreens.Host() {
            private final java.util.Map<String, JSONObject> running = new java.util.concurrent.ConcurrentHashMap<>();
            @Override public JSONObject start(String key) throws Exception {
                running.put(key, new JSONObject().put("screenKey", key).put("generation", java.util.UUID.randomUUID().toString()).put("displayId", running.size() + 2));
                return status(key);
            }
            @Override public JSONObject status(String key) throws Exception { return new JSONObject(running.get(key).toString()); }
            @Override public void stop(String key, String generation) { running.remove(key); }
        };
        PhoneTasks tasks = new PhoneTasks() {
            @Override public List<Task> list() { return List.of(); }
            @Override public List<AppActivity> appActivities() { return List.of(); }
            @Override public void remove(int id) { throw new AssertionError("No task to close"); }
        };
        DedicatedScreens.Clock clock = new DedicatedScreens.Clock() {
            @Override public long now() { return System.nanoTime() / 1_000_000; }
            @Override public void after(long ms, Runnable run) { }
        };
        DedicatedScreens screens = new DedicatedScreens(host, tasks, clock, (method, params) -> method.equals("thread/read")
                ? new JSONObject().put("thread", new JSONObject().put("id", params.getString("threadId")).put("source", "appServer")) : new JSONObject(), () -> "en", System.err::println);
        screens(screens);
        return screens;
    }

    private static void screens(DedicatedScreens value) throws Exception {
        java.lang.reflect.Field field = DedicatedScreensOnDevice.class.getDeclaredField("shared");
        field.setAccessible(true);
        field.set(null, value);
    }

    /** The user allows one action and takes the schedule back before it runs. */
    private static void takenBackWhileAsked() throws Exception {
        for (String tool : new String[]{"weather", "request_apps", "release_apps", "open_app"}) try (Scheduled task = new Scheduled("ask", apps())) {
            JSONObject args = tool.equals("weather") ? weather("refresh") : tool.equals("open_app") ? new JSONObject().put("packageName", SHOP) : new JSONObject().put("packages", new JSONArray().put(SHOP));
            int before = MemoryBridge.fetched;
            var asked = begin(call(task.thread, tool, args));
            card(task.thread, asked);
            task.takeBack();
            JSONObject reply = decide(task.thread, asked, "accept");
            check(!ok(reply) && MemoryBridge.fetched == before, "An approval does not outlive the schedule it was given in: " + tool + " " + reply);
            check(task.outcome().equals("needs_user"), "and the refusal is on record: " + tool);
            check(NativeBridge.callPermission(call(task.thread, tool, args)).equals("readOnly"), "Nothing else of the turn acts either");
        }
    }

    /** The runtime's own actions, which it carries out itself on the answer to its card. */
    private static void takenBackWhileTheRuntimeAsks() throws Exception {
        for (boolean standing : new boolean[]{true, false}) for (String kind : new String[]{"commandExecution", "fileChange", "permissions"})
            try (Scheduled task = new Scheduled("ask", apps())) {
                var asked = begin(call(task.thread, "weather", weather("refresh")));
                // The same open card, as one the runtime raised: its params carry no mark of the broker's.
                JSONObject request = NativeBridge.requests.get(card(task.thread, asked).getString("key"));
                request.put("method", "item/" + kind + "/requestApproval").put("params", new JSONObject().put("threadId", task.thread).put("turnId", TURN));
                if (!standing) task.takeBack();
                JSONObject yes = kind.equals("permissions") ? new JSONObject().put("permissions", new JSONObject().put("network", new JSONObject().put("enabled", true))).put("scope", "session")
                        : new JSONObject().put("decision", "accept");
                NativeBridge.respond(request.getString("key"), yes);
                JSONObject reply = asked.get(10, TimeUnit.SECONDS);
                check(standing ? reply.similar(yes) : kind.equals("permissions") ? reply.getJSONObject("permissions").isEmpty() : reply.getString("decision").equals("decline"),
                        "A yes to the runtime holds only while the schedule does: " + kind + " " + reply);
            }
    }

    private static void anEndedTurnIsNeverFull() throws Exception {
        try (Scheduled task = new Scheduled("readOnly", lookup())) {
            CompletableFuture<JSONObject> reply = new CompletableFuture<>();
            int before = MemoryBridge.fetched;
            // A worker that reaches its action only after the event turn is over and the conversation has full access.
            try (CleanupWork.Held gate = NativeBridge.lock()) {
                NativeBridge.executePhone((id, result) -> reply.complete(result), 1, call(task.thread, "weather", weather("refresh")).put("_eventCall", "act"), false);
                EventTurn.end();
                NativeBridge.setPhonePermission(task.thread, "full");
            }
            check(!ok(reply.get(10, TimeUnit.SECONDS)) && MemoryBridge.fetched == before, "A late call of an event turn never becomes one of the conversation");
        }
    }

    private static void command(Scheduled task, String command, String status, Integer exitCode) throws Exception {
        NativeBridge.event(new JSONObject().put("method", "item/completed").put("params", new JSONObject().put("threadId", task.thread).put("turnId", TURN)
                .put("item", new JSONObject().put("id", "cmd").put("type", "commandExecution").put("command", command).put("status", status)
                        .put("exitCode", exitCode == null ? JSONObject.NULL : exitCode))));
    }

    /** What the runtime ran itself counts by its status and exit code together, until the same command works. */
    private static void commandsEndByTheirReceipt() throws Exception {
        String sync = "sync-orders --today", list = "ls /sdcard";
        for (Object[] broken : new Object[][]{{"failed", 1}, {"failed", null}, {"completed", 2}}) try (Scheduled task = new Scheduled("readOnly", lookup())) {
            String status = (String) broken[0];
            Integer exitCode = (Integer) broken[1];
            String receipt = status + " " + exitCode;
            command(task, list, "completed", 0);
            check(task.outcome().equals("completed"), "A command that worked is a result");
            command(task, sync, status, exitCode);
            EventOutcome.Verdict end = EventTurn.settle(task.request, "completed", "");
            check(end.state().equals("failed") && EventOutcome.Obstacle.fromMessage(end.message()) == EventOutcome.Obstacle.EVENT_TOOL_FAILED, "A failed command is not a finished task: " + receipt);
            command(task, list, "completed", 0);
            check(task.outcome().equals("failed"), "Another command does not answer for it: " + receipt);
            command(task, sync, "completed", 2);
            command(task, sync, "completed", null);
            check(task.outcome().equals("failed"), "Nor does a retry that failed or does not say: " + receipt);
            command(task, sync, "completed", 0);
            check(task.outcome().equals("completed"), "The same command working does: " + receipt);
        }
        try (Scheduled task = new Scheduled("ask", lookup())) {
            command(task, sync, "declined", null);
            command(task, list, "failed", 1);
            EventOutcome.Verdict end = EventTurn.settle(task.request, "completed", "");
            check(end.state().equals("needs_user") && EventOutcome.Obstacle.fromMessage(end.message()) == EventOutcome.Obstacle.EVENT_NEEDS_PERMISSION, "A declined command still needs the user");
            command(task, list, "completed", 0);
            check(task.outcome().equals("needs_user"), "whatever else worked");
            command(task, sync, "completed", 0);
            check(task.outcome().equals("completed"), "until it was let through");
        }
    }

    /** A card that carries out its own action answers for the change, not with a failure of its tool. */
    private static void nativeCardsCanBeRevised() throws Exception {
        try (Scheduled task = new Scheduled("ask", lookup())) {
            JSONObject play = new JSONObject().put("action", "local_control").put("command", "pause");
            var first = begin(call(task.thread, "spotify", new JSONObject(play.toString())));
            String id = card(task.thread, first).getString("key");
            JSONObject reply = decide(task.thread, first, "modify");
            check(!ok(reply) && reply.toString().contains(id), "The model is told which confirmation to revise: " + reply);
            check(task.outcome().equals("needs_user"), "A change is not a failed task");
            var unrelated = begin(call(task.thread, "spotify", new JSONObject(play.toString()).put("command", "play")));
            decide(task.thread, unrelated, "cancel");
            check(task.outcome().equals("needs_user"), "Another card does not settle it");
            var second = begin(call(task.thread, "spotify", new JSONObject(play.toString()).put(PhoneConfirmation.REVISES, id)));
            check(!card(task.thread, second).toString().contains(PhoneConfirmation.REVISES), "The tool itself never sees the link");
            check(!ok(decide(task.thread, second, "modify")) && task.outcome().equals("needs_user"), "Changed again, still open");
        }
    }
}

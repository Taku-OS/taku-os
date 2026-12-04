package org.agentos.lab;

import java.io.IOException;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.*;

import static org.agentos.lab.ObservedActionTest.*;
import static org.agentos.lab.PhoneSubgoalActorTest.*;

public final class NativeBridgeSubgoalTest {
    private static final CodexAppServer server = new CodexAppServer();
    private static final AtomicInteger ids = new AtomicInteger();

    record Request(int id, Thread worker) {
        void join() throws Exception {
            if (worker != null) {
                worker.join(12000);
                check(!worker.isAlive(), "phone worker exited");
            }
        }
        JSONObject reply() throws Exception {
            join();
            return server.replies.get(id);
        }
    }

    private static Request request(Fixture fixture, JSONObject params) throws Exception {
        int id = ids.incrementAndGet();
        try (CleanupWork.Held held = NativeBridge.lock()) {
            String owner = thread + "\n" + turn;
            var before = new HashSet<>(NativeBridge.phoneWorkers.getOrDefault(owner, Set.of()));
            NativeBridge.request(server, new JSONObject().put("id", id).put("method", "item/tool/call").put("params", params),
                    fixture::bind);
            Thread worker = NativeBridge.phoneWorkers.getOrDefault(owner, Set.of()).stream()
                    .filter(candidate -> !before.contains(candidate)).findFirst().orElse(null);
            return new Request(id, worker);
        }
    }

    private static Request start(Fixture fixture) throws Exception {
        return request(fixture, call("act_subgoal", args()));
    }

    private static void schema() throws Exception {
        var request = new NativeBridge.Call("thread/start", new JSONObject());
        check(NativeBridge.enqueue(request), "thread/start enqueued");
        NativeBridge.tick();
        JSONArray definitions = request.params.getJSONArray("dynamicTools").getJSONObject(0).getJSONArray("tools");
        JSONObject subgoal = null;
        for (int i = 0; i < definitions.length(); i++) {
            JSONObject tool = definitions.getJSONObject(i);
            if ("act_subgoal".equals(tool.getString("name"))) subgoal = tool.getJSONObject("inputSchema");
        }
        check(subgoal != null && !subgoal.getBoolean("additionalProperties")
                && subgoal.getJSONArray("required").similar(new JSONArray().put("goal")), "real thread/start exposes strict dynamic schema");
        JSONObject properties = subgoal.getJSONObject("properties");
        check(properties.length() == 6 && properties.getJSONObject("maxSteps").getInt("default") == 6
                && properties.getJSONObject("maxSteps").getInt("maximum") == 16
                && properties.getJSONObject("timeoutMs").getInt("default") == 25000
                && properties.getJSONObject("timeoutMs").getInt("maximum") == 60000
                && properties.getJSONObject("model").getString("default").equals("chatgpt-api/gpt-6.1-terra")
                && properties.getJSONObject("effort").getString("default").equals("low")
                && properties.getJSONObject("returnFinalFrame").getBoolean("default"), "all dynamic schema defaults");
        cases++;
    }

    private static void threeStepsAndNoReplay() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.model(tap(100, 200), SWIPE, tap(320, 420), DONE);
            JSONObject call = call("act_subgoal", args());
            JSONObject result = request(fixture, call).reply();
            JSONObject text = expect(result, "done", "GOAL_VISIBLE", 3, "dispatched", true);
            check(fixture.delivered.equals(List.of("tap 100,200", "swipe", "tap 320,420")) && fixture.inputCount() == 3
                    && phases.get(0).startsWith("DOWN") && phases.get(phases.size() - 1).startsWith("UP"), "tap, real swipe state machine, tap");
            check(text.getJSONArray("trace").getString(2).contains("320,420") && fixture.bodies.size() == 4, "three receipts and terminal decision");
            check(new HashSet<>(fixture.requestIds).size() == 4 && new HashSet<>(fixture.sessions).size() == 1, "ledger IDs scope one actor");
            for (int i = 0; i < 4; i++) requestShape(fixture.bodies.get(i), "chatgpt-api/gpt-6.1-terra", "low", Math.min(i, 2));
            expect(request(fixture, call).reply(), "rejected_before_input", "DUPLICATE_CALL", 0, "unknown", false);
            check(fixture.inputCount() == 3 && fixture.bodies.size() == 4, "same callId replay sends neither HTTP nor input");

            JSONObject resultWithLostReply = call("act_subgoal", args());
            fixture.model(tap(100, 200), DONE);
            AtomicInteger deliveryAttempts = new AtomicInteger();
            server.replyHook = (id, reply) -> {
                deliveryAttempts.incrementAndGet();
                throw new IOException("fixture reply delivery unknown");
            };
            try { request(fixture, resultWithLostReply).join(); }
            finally { server.replyHook = null; }
            expect(request(fixture, resultWithLostReply).reply(), "rejected_before_input", "DUPLICATE_CALL", 0, "unknown", false);
            check(deliveryAttempts.get() == 1 && fixture.inputCount() == 4, "reply failure cannot trigger another reply or injection");
        }
        cases++;
    }

    private static void guardPreflight() throws Exception {
        try (var fixture = new Fixture()) {
            JSONObject call = call("act_subgoal", args());
            JSONObject noId = new JSONObject(call.toString()).put("callId", "");
            expect(request(fixture, noId).reply(), "rejected_before_input", "ACTION_CALL_ID_REQUIRED", 0, "rejected_before_input", false);
            var ledger = DedicatedScreensOnDevice.shared();
            NativeBridge.setPhonePermission(thread, "readOnly");
            expect(request(fixture, call).reply(), "rejected_before_input", "ACTION_PERMISSION_CHANGED", 0, "rejected_before_input", false);
            NativeBridge.setPhonePermission(thread, "ask");
            expect(request(fixture, call).reply(), "needs_brain", "ASK_REQUIRES_SINGLE_ACTION", 0, "rejected_before_input", false);
            check(NativeBridge.requests.isEmpty(), "ask does not create a batch approval");
            NativeBridge.setPhonePermission(thread, "full");
            NativeBridge.requests.put("pending-card", new JSONObject().put("method", "phone/askUser")
                    .put("params", new JSONObject().put("threadId", thread)));
            expect(request(fixture, call).reply(), "rejected_before_input", "ACTION_PERMISSION_CHANGED", 0, "rejected_before_input", false);
            NativeBridge.requests.remove("pending-card");

            CodexAppServer.activeThread = thread;
            CodexAppServer.currentRequest = new JSONObject().put("id", "booking-task").put("diningBookingKey", "booking");
            try {
                PhoneNativeTools.bookingTurnStarted(thread, turn);
                CodexAppServer.currentRequest = null;
                expect(request(fixture, call).reply(), "needs_brain", "BOOKING_USE_GUARDED_TOOL", 0, "rejected_before_input", false);
            } finally { CodexAppServer.activeThread = ""; PhoneNativeTools.clearBookingTurns(); }

            PhoneTextInput.AUTOMATION_LOCK.lock();
            try {
                expect(start(fixture).reply(), "needs_brain", "INPUT_BUSY", 0, "rejected_before_input", false);
            } finally { PhoneTextInput.AUTOMATION_LOCK.unlock(); }

            fixture.unsafe = true;
            expect(start(fixture).reply(), "needs_brain", "SURFACE_UNVERIFIED", 0, "rejected_before_input", false);
            fixture.unsafe = false;
            fixture.taskMissing = true;
            expect(start(fixture).reply(), "rejected_before_input", "APP_NOT_HELD", 0, "rejected_before_input", false);
            ledger.release(thread, List.of(DiningBookingInput.PACKAGE));
            expect(start(fixture).reply(), "rejected_before_input", "APPS_NOT_REQUESTED", 0, "rejected_before_input", false);
            CompletableFuture<String> policy = NativeBridge.phonePolicyChanged(thread);
            check(policy != null && !policy.isDone(), "policy has not finished cleaning up");
            expect(request(fixture, call).reply(), "rejected_before_input", "ACTION_PERMISSION_CHANGED", 0,
                    "rejected_before_input", false);
            check(fixture.frames.get() == 0 && fixture.inputCount() == 0 && fixture.bodies.isEmpty(), "guards run before frames and HTTP");
        }
        cases++;
    }

    private static void unsafeProbeStaysLocal() throws Exception {
        String pkg = DiningBookingInput.PACKAGE;
        try (var fixture = new Fixture()) {
            fixture.probeTimeout = true;
            expect(start(fixture).reply(), "needs_brain", "SURFACE_UNVERIFIED", 0, "rejected_before_input", false);
            fixture.probeTimeout = false;
            fixture.probeFailure = new IOException("synthetic framework failure");
            expect(start(fixture).reply(), "needs_brain", "SURFACE_UNVERIFIED", 0, "rejected_before_input", false);
            fixture.probeFailure = null;
            fixture.allowAuxiliary = true;
            for (String flag : List.of("password", "sensitive", "labelsTruncated")) {
                var unsafe = scene(pkg, true);
                nodes(unsafe).getJSONObject(2).put(flag, true);
                fixture.probeScene = unsafe;
                expect(start(fixture).reply(), "needs_brain", "SURFACE_UNVERIFIED", 0, "rejected_before_input", false);
            }
            for (String keyword : List.of("Sign in", "Payment", "Subscribe", "Pro", "Delete account",
                    "Allow access", "Share", "Publish")) {
                var unsafe = scene(pkg, true);
                nodes(unsafe).getJSONObject(2).put("contentDesc", keyword).put("enabled", false);
                fixture.probeScene = unsafe;
                expect(start(fixture).reply(), "needs_brain", "SURFACE_UNVERIFIED", 0, "rejected_before_input", false);
            }
            fixture.probeScene = scene(pkg, true);
            JSONArray windows = fixture.probeScene.getJSONArray("windows");
            windows.put(new JSONObject(windows.getJSONObject(0).toString()).put("windowId", 23).put("layer", 1)
                    .put("type", 3).put("packageName", "com.android.permissioncontroller"));
            expect(start(fixture).reply(), "needs_brain", "SURFACE_UNVERIFIED", 0, "rejected_before_input", false);
            check(fixture.frames.get() == 0 && fixture.bodies.isEmpty() && fixture.inputCount() == 0,
                    "unsafe first probe supplies neither a model image nor a final image");
            fixture.probeScene = scene(pkg, true);
            fixture.reply(exchange -> {
                var unsafe = scene(pkg, true);
                nodes(unsafe).getJSONObject(2).put("sensitive", true);
                fixture.probeScene = unsafe;
                send(exchange, 200, envelope(BACK));
            });
            expect(start(fixture).reply(), "needs_brain", "SURFACE_UNVERIFIED", 0, "rejected_before_input", false);
            check(fixture.bodies.size() == 1 && fixture.inputCount() == 0, "a newly sensitive scene sends no second image or input");
        }
        cases++;
    }

    private static void boundedBackAndType() throws Exception {
        String pkg = DiningBookingInput.PACKAGE;
        try (var fixture = new Fixture()) {
            fixture.allowAuxiliary = true;
            fixture.probeScene = scene(pkg, true);
            fixture.model(BACK, TYPE, DONE);
            JSONObject params = call("act_subgoal", captionGoal());
            JSONObject result = request(fixture, params).reply();
            JSONObject outcome = expect(result, "done", "GOAL_VISIBLE", 2, "dispatched", true);
            check(fixture.delivered.equals(List.of("back", "type_text")) && fixture.inputCount() == 2
                    && !outcome.toString().contains("東京") && bookingCalls == 0, "auxiliary input has receipts without plaintext or booking dispatch");
            expect(request(fixture, params).reply(), "rejected_before_input", "DUPLICATE_CALL", 0, "unknown", false);

            fixture.model(TYPE, TYPE);
            expect(request(fixture, call("act_subgoal", captionGoal())).reply(),
                    "blocked", "REPEATED_ACTION", 1, "dispatched", true);
            check(fixture.inputCount() == 3, "identical text input on the same page is never replayed");

            fixture.tapFailure = 1;
            fixture.model(BACK);
            JSONObject lost = call("act_subgoal", args());
            expect(request(fixture, lost).reply(), "needs_brain", "INPUT_UNCERTAIN", 1, "unknown", false);
            expect(request(fixture, lost).reply(), "rejected_before_input", "DUPLICATE_CALL", 0, "unknown", false);
            check(fixture.inputCount() == 4, "uncertain back delivery consumes its receipt");
        }
        try (var fixture = new Fixture()) {
            fixture.probeScene = scene(pkg, true);
            fixture.model(BACK, TYPE);
            expect(start(fixture).reply(), "needs_brain", "ACTION_REQUIRES_BRAIN", 0, "rejected_before_input", true);
            expect(request(fixture, call("act_subgoal", captionGoal())).reply(),
                    "needs_brain", "ACTION_REQUIRES_BRAIN", 0, "rejected_before_input", true);
            fixture.allowAuxiliary = true;
            fixture.probeScene = scene(pkg, false);
            fixture.model(TYPE);
            expect(request(fixture, call("act_subgoal", captionGoal())).reply(),
                    "needs_brain", "ACTION_REQUIRES_BRAIN", 0, "rejected_before_input", true);
            fixture.probeScene = scene(pkg, true);
            for (String goal : List.of("Type the caption", "TEXT_JSON=" + JSONObject.quote(CAPTION + " "),
                    "TEXT_JSON=" + JSONObject.quote(CAPTION) + "\nTEXT_JSON=" + JSONObject.quote(CAPTION))) {
                fixture.model(TYPE);
                expect(request(fixture, call("act_subgoal", args().put("goal", goal))).reply(),
                        "needs_brain", "MODEL_INVALID", 0, "rejected_before_input", true);
            }
            fixture.reply(exchange -> {
                var moved = scene(pkg, true);
                nodes(moved).getJSONObject(2).put("bounds", rect(41, 350, 300, 430));
                fixture.probeScene = moved;
                send(exchange, 200, envelope(TYPE));
            });
            expect(request(fixture, call("act_subgoal", captionGoal())).reply(),
                    "needs_brain", "SCENE_CHANGED", 0, "rejected_before_input", false);
            check(fixture.inputCount() == 0, "unverified editor, unapproved actions and mismatched text never dispatch");
        }
        cases++;
    }

    private static void pauseThenFinish(DedicatedScreens ledger, JSONObject screen) throws Exception {
        ledger.beginControl(thread, screen.getString("screenKey"), screen.getString("generation"),
                screen.getString("allocationId"), screen.getLong("controlRevision"), false);
        JSONObject result = ledger.finishControl(thread, screen.getString("screenKey"), generation, "user");
        check(result.getString("controlOwner").equals("user"), "takeover becomes effective during the HTTP wait");
    }

    private static void whileModelWaits() throws Exception {
        try (var fixture = new Fixture()) {
            CountDownLatch arrived = new CountDownLatch(1), release = new CountDownLatch(1);
            fixture.reply(exchange -> {
                arrived.countDown();
                if (release.await(10, TimeUnit.SECONDS)) send(exchange, 200, envelope(tap(100, 200)));
            });
            JSONObject original = call("act_subgoal", args());
            Request running = request(fixture, original);
            awaitLatch(arrived);
            try {
                expect(request(fixture, original).reply(), "rejected_before_input", "DUPLICATE_CALL", 0, "unknown", false);
                expect(start(fixture).reply(), "rejected_before_input", "ACTOR_BUSY", 0, "rejected_before_input", false);
                DedicatedScreens ledger = DedicatedScreensOnDevice.shared();
                JSONObject screen = ledger.describe(thread);
                FutureTask<Void> other = new FutureTask<>(() -> {
                    try (CleanupWork.Held bridge = NativeBridge.lock(); CleanupWork.Held state = ledger.lock()) {
                        check(PhoneTextInput.AUTOMATION_LOCK.tryLock(), "global automation unlocked during HTTP");
                        PhoneTextInput.AUTOMATION_LOCK.unlock();
                    }
                    pauseThenFinish(ledger, screen);
                    return null;
                });
                new Thread(other, "model-wait-takeover").start();
                other.get(2, TimeUnit.SECONDS);
                check(!server.replies.containsKey(running.id), "HTTP response is still held after taking control");
            } finally {
                release.countDown();
            }
            expect(running.reply(), "takeover", "CONTROL_CHANGED", 0, "rejected_before_input", false);
            check(fixture.inputCount() == 0 && fixture.bodies.size() == 1, "late model proposal after takeover cannot inject");
        }
        cases++;
    }

    private static void pixelsChangeWhileModelWaits() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.probeScene = scene(DiningBookingInput.PACKAGE, false);
            fixture.still = true;
            fixture.reply(exchange -> {
                fixture.localMotion = true;
                send(exchange, 200, envelope(tap(100, 200)));
            });
            fixture.model(DONE);
            expect(start(fixture).reply(), "done", "GOAL_VISIBLE", 1, "dispatched", true);
            check(fixture.delivered.equals(List.of("tap 100,200")),
                    "pixel changes under the tap during model inference permit exactly one input");
        }
        cases++;
    }

    private static void revokedSceneAndPermission() throws Exception {
        String pkg = DiningBookingInput.PACKAGE;
        for (String change : List.of("interleaved", "page", "window", "region", "overlay", "risk", "permission", "card", "policy")) {
            try (var fixture = new Fixture()) {
                if (!change.equals("page")) fixture.probeScene = scene(pkg, false);
                CountDownLatch arrived = new CountDownLatch(1), release = new CountDownLatch(1);
                fixture.reply(exchange -> {
                    arrived.countDown();
                    if (release.await(8, TimeUnit.SECONDS)) send(exchange, 200, envelope(tap(100, 200)));
                });
                Request running = start(fixture);
                awaitLatch(arrived);
                String reason;
                try {
                    reason = switch (change) {
                        case "interleaved" -> {
                            JSONObject legacy = PhoneNativeTools.execute(call("tap", new JSONObject().put("x", 100).put("y", 200)));
                            check(legacy.getBoolean("success"), "legacy tap makes progress while actor HTTP is unresolved");
                            yield "SCENE_CHANGED";
                        }
                        case "page" -> { fixture.page++; yield "SCENE_CHANGED"; }
                        case "window" -> {
                            fixture.probeScene.getJSONArray("windows").getJSONObject(0).put("windowId", 23);
                            yield "SCENE_CHANGED";
                        }
                        case "region" -> {
                            nodes(fixture.probeScene).getJSONObject(1).put("bounds", rect(50, 160, 280, 250));
                            yield "SCENE_CHANGED";
                        }
                        case "overlay" -> {
                            JSONArray windows = fixture.probeScene.getJSONArray("windows");
                            windows.put(new JSONObject(windows.getJSONObject(0).toString()).put("windowId", 23)
                                    .put("layer", 1).put("type", 3).put("packageName", "com.android.permissioncontroller"));
                            yield "SURFACE_UNVERIFIED";
                        }
                        case "risk" -> {
                            nodes(fixture.probeScene).getJSONObject(2).put("contentDesc", "Subscribe");
                            yield "SURFACE_UNVERIFIED";
                        }
                        case "permission" -> {
                            NativeBridge.setPhonePermission(thread, "readOnly");
                            NativeBridge.setPhonePermission(thread, "full");
                            yield "ACTION_PERMISSION_CHANGED";
                        }
                        case "card" -> {
                            request(fixture, call("ask_user", new JSONObject().put("question", "Continue?")
                                    .put("options", new JSONArray().put("Yes").put("No")))).join();
                            check(NativeBridge.requests.size() == 1, "real card queued");
                            NativeBridge.requests.clear();
                            yield "ACTION_PERMISSION_CHANGED";
                        }
                        case "policy" -> {
                            check(NativeBridge.phonePolicyChanged(thread) != null, "policy invalidates the current turn grant");
                            yield "ACTION_PERMISSION_CHANGED";
                        }
                        default -> throw new AssertionError(change);
                    };
                } finally { release.countDown(); }
                expect(running.reply(), "needs_brain", reason, 0, "rejected_before_input", false);
                check(fixture.inputCount() == (change.equals("interleaved") ? 1 : 0), "stale scene or grant blocks model decision");
            }
        }
        cases++;
    }

    private static void stopTurn() throws Exception {
        try (var fixture = new Fixture()) {
            CountDownLatch arrived = new CountDownLatch(1), release = new CountDownLatch(1);
            fixture.reply(exchange -> {
                arrived.countDown();
                if (release.await(8, TimeUnit.SECONDS)) send(exchange, 200, envelope(tap(100, 200)));
            });
            Request running = start(fixture);
            awaitLatch(arrived);
            try {
                NativeBridge.stopPhoneTurn(thread, turn);
                running.join();
                check(!server.replies.containsKey(running.id), "sealed turn does not receive actor cancellation or a late response");
            } finally { release.countDown(); }
            check(fixture.inputCount() == 0, "stopped actor sends no input");
        }
        cases++;
    }

    private static void timeLimitsAndUnconfirmed() throws Exception {
        for (boolean partialBody : List.of(false, true)) {
            try (var fixture = new Fixture()) {
                CountDownLatch sent = new CountDownLatch(1);
                fixture.reply(exchange -> {
                    if (partialBody) {
                        exchange.sendResponseHeaders(200, 0);
                        exchange.getResponseBody().write("{\"status\":".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        exchange.getResponseBody().flush();
                    }
                    sent.await(3, TimeUnit.SECONDS);
                });
                Request call = request(fixture, call("act_subgoal", args().put("timeoutMs", 1000)));
                try {
                    JSONObject result = call.reply();
                    JSONObject body = expect(result, "budget_exhausted", "TIME_LIMIT", 0, "rejected_before_input",
                            !body(result).isNull("finalFrame"));
                    check(body.getLong("elapsedMs") < 2000 && fixture.inputCount() == 0 && fixture.bodies.size() == 1,
                            "total budget covers stalled headers or body");
                } finally { sent.countDown(); }
            }
        }
        try (var fixture = new Fixture()) {
            CountDownLatch release = new CountDownLatch(1);
            fixture.reply(exchange -> release.await(12, TimeUnit.SECONDS));
            try {
                JSONObject text = expect(start(fixture).reply(), "needs_brain", "UPSTREAM_TIMEOUT", 0, "rejected_before_input", true);
                check(text.getLong("elapsedMs") >= 7500 && text.getLong("elapsedMs") < 10000, "8 s cap expires before the 25 s call budget");
            } finally { release.countDown(); }
        }
        try (var fixture = new Fixture()) {
            var replySeen = new CountDownLatch(1);
            fixture.holdTap = new CountDownLatch(1);
            fixture.tapEntered = new CountDownLatch(1);
            fixture.model(tap(100, 200));
            server.replyHook = (id, reply) -> replySeen.countDown();
            Request running = request(fixture, call("act_subgoal", args().put("timeoutMs", 1000)));
            try {
                awaitLatch(fixture.tapEntered);
                awaitLatch(replySeen);
                check(running.worker.isAlive(), "deadline can reply while uncertain input retains the worker and screen lock");
            } finally {
                fixture.holdTap.countDown();
                server.replyHook = null;
            }
            expect(running.reply(), "budget_exhausted", "TIME_LIMIT", 1, "unknown", false);
            check(fixture.inputCount() == 1 && fixture.bodies.size() == 1, "no input retry past deadline");
        }
        try (var fixture = new Fixture()) {
            java.lang.Process process = new ProcessBuilder("/bin/cat").start();
            try {
                fixture.unconfirmedProcess = process;
                fixture.tapFailure = 1;
                fixture.model(tap(100, 200));
                expect(start(fixture).reply(), "needs_brain", "INPUT_UNCERTAIN", 1, "unknown", false);
                var ledger = DedicatedScreensOnDevice.shared();
                var screen = ledger.describe(thread);
                ledger.beginPause(thread, screen.getString("screenKey"), generation);
                try {
                    ledger.finishControl(thread, screen.getString("screenKey"), generation, "user");
                    throw new AssertionError("unconfirmed input must leave takeover paused");
                } catch (IOException denied) {
                    check(denied.getMessage().equals("SCREEN_INPUT_NOT_QUIESCENT"), "unconfirmed process fences user input");
                }
                process.getOutputStream().close();
                check(process.waitFor(2, TimeUnit.SECONDS), "fixture process exited");
                check(ledger.finishControl(thread, screen.getString("screenKey"), generation, "user")
                        .getString("controlOwner").equals("user"), "confirmed exit releases takeover");
            } finally { process.destroyForcibly(); }
        }
        cases++;
    }

    private static void takeoverDuringSwipe() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.model(SWIPE);
            DedicatedScreens ledger = DedicatedScreensOnDevice.shared();
            JSONObject screen = ledger.describe(thread);
            CountDownLatch moved = new CountDownLatch(1), taken = new CountDownLatch(1);
            FutureTask<Void> take = new FutureTask<>(() -> {
                awaitLatch(moved);
                ledger.beginPause(thread, screen.getString("screenKey"), generation);
                taken.countDown();
                return null;
            });
            new Thread(take, "actor-swipe-takeover").start();
            phaseHook = phase -> {
                if (phase.equals("MOVE")) {
                    moved.countDown();
                    awaitLatch(taken);
                }
            };
            expect(start(fixture).reply(), "takeover", "CONTROL_CHANGED", 1, "unknown", false);
            take.get(2, TimeUnit.SECONDS);
            check(phases.size() == 3 && phases.get(0).startsWith("DOWN") && phases.get(1).startsWith("MOVE")
                    && phases.get(2).startsWith("CANCEL") && PhoneGestures.pointer.state() == null, "takeover cancels without extra MOVE or UP");
            JSONObject owner = ledger.finishControl(thread, screen.getString("screenKey"), generation, "user");
            check(owner.getString("controlOwner").equals("user"), "control releases after pointer quiescence");
        }
        cases++;
    }

    private static void batchedRouting() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.model(batch(tap(100, 200), SWIPE, tap(320, 420)), DONE);
            var request = call("act_subgoal", args().put("maxSteps", 2));
            var result = expect(request(fixture, request).reply(), "done", "GOAL_VISIBLE", 2, "dispatched", true);
            check(fixture.delivered.equals(List.of("tap 100,200", "swipe")) && fixture.frames.get() == 2
                    && fixture.bodies.size() == 2 && result.getJSONArray("trace").getString(0).endsWith("→ batched"),
                    "remaining action budget truncates the batch and preserves per-input receipts");
            var last = fixture.bodies.get(1).getJSONArray("input").getJSONObject(1).getJSONArray("content").getJSONObject(0);
            check(last.getString("text").contains("Remaining steps: 0"), "final model call can only report a verdict");
            expect(request(fixture, request).reply(), "rejected_before_input", "DUPLICATE_CALL", 0, "unknown", false);
            check(fixture.inputCount() == 2, "batch receipts prevent replay");
        }
        try (var fixture = new Fixture()) {
            fixture.beforeInput = () -> {
                try (CleanupWork.Held held = NativeBridge.lock()) { NativeBridge.phonePermissions.put(thread, "readOnly"); }
            };
            fixture.model(batch(tap(100, 200), tap(320, 420)));
            expect(start(fixture).reply(), "needs_brain", "ACTION_PERMISSION_CHANGED", 1, "dispatched", false);
            check(fixture.inputCount() == 1 && fixture.frames.get() == 1, "permission revoked between actions stops the batch");
        }
        try (var fixture = new Fixture()) {
            fixture.beforeInput = () -> fixture.page++;
            fixture.model(batch(tap(100, 200), tap(320, 420)), DONE);
            expect(start(fixture).reply(), "done", "GOAL_VISIBLE", 1, "dispatched", true);
            check(fixture.inputCount() == 1 && fixture.frames.get() == 2 && fixture.bodies.size() == 2,
                    "a different verified page requires a new model frame before more input");
        }
        cases++;
    }

    public static void main(String[] args) throws Exception {
        TaskBroker.ROOT = Files.createTempDirectory("native-subgoal-").toFile();
        CodexAppServer.shared = server;
        try {
            schema();
            threeStepsAndNoReplay();
            batchedRouting();
            guardPreflight();
            unsafeProbeStaysLocal();
            boundedBackAndType();
            whileModelWaits();
            pixelsChangeWhileModelWaits();
            revokedSceneAndPermission();
            stopTurn();
            timeLimitsAndUnconfirmed();
            takeoverDuringSwipe();
        } finally {
            SkillUninstall.deleteTree(TaskBroker.ROOT.toPath());
        }
        System.out.println("NativeBridgeSubgoalTest: " + cases + " cases, " + checks + " host checks passed");
    }
}

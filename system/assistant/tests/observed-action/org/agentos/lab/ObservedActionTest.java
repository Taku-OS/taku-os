package org.agentos.lab;

import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import javax.imageio.ImageIO;
import org.json.*;

/** Runs the registered phone tools and real screen ledger. Android sockets and commands are fixtures. */
public final class ObservedActionTest {
    static String thread, turn;
    static final String generation = UUID.randomUUID().toString();
    static int checks, injections, captures;
    static final String unicode = "東京 café 👩🏽‍💻";
    static final List<String> phases = new ArrayList<>();
    static boolean cancelSwipe, stopAfterInput, automationBusy;
    static String enteredText;
    static long lastInputNanos;
    static int bookingCalls;
    static boolean timeout, uncertainInput, supported = true, revokeAfterInput;
    interface PhaseHook { void onPhase(String phase) throws Exception; }
    static PhaseHook phaseHook;

    static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }

    static JSONObject call(String name, JSONObject args) {
        return new JSONObject().put("threadId", thread).put("turnId", turn)
                .put("callId", UUID.randomUUID().toString()).put("tool", "taku_phone." + name).put("arguments", args);
    }

    static JSONObject body(JSONObject result) {
        return new JSONObject(result.getJSONArray("contentItems").getJSONObject(0).getString("text"));
    }

    static void states(JSONObject result, String action, String observation) {
        JSONObject text = body(result);
        check(action.equals(text.getString("actionState")), text.toString());
        check(observation.equals(text.getString("observationState")), text.toString());
        check(result.getJSONArray("contentItems").length() == (observation.equals("fresh_frame") ? 2 : 1),
                "only a fresh frame adds an image");
    }

    static void inspectImage(JSONObject response, String mime) throws Exception {
        JSONObject frame = body(response).getJSONObject("frame");
        String url = response.getJSONArray("contentItems").getJSONObject(1).getString("imageUrl");
        String prefix = "data:" + mime + ";base64,";
        check(url.startsWith(prefix) && frame.getString("mime").equals(mime), "image MIME matches the packet");
        byte[] image = Base64.getDecoder().decode(url.substring(prefix.length()));
        BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(image));
        check(decoded != null && decoded.getWidth() == 720 && decoded.getHeight() == 1280
                && decoded.getWidth() == frame.getInt("width") && decoded.getHeight() == frame.getInt("height")
                && image.length == frame.getInt("bytes"), "decoded full-size image and byte count");
        check(frame.getString("generation").equals(generation) && frame.getInt("displayId") == 7
                && frame.getLong("frameSequence") == 13 && frame.getLong("frameElapsedMs") == 250,
                "metadata belongs to the encoded frame");
    }

    static JSONObject options(JSONObject args) {
        return new JSONObject(args.toString()).put("after", "observe");
    }

    static void startTurn() throws Exception {
        thread = UUID.randomUUID().toString();
        turn = UUID.randomUUID().toString();
        NativeBridge.state.put(thread, new JSONObject().put("activeTurnId", turn));
        DedicatedScreens ledger = DedicatedScreensOnDevice.reset();
        ledger.nativeTurnStarted(thread, turn, false);
        ledger.request(thread, Map.of(DiningBookingInput.PACKAGE, "OpenTable"), "test", turn);
    }

    static void injected() throws IOException {
        injections++;
        lastInputNanos = System.nanoTime();
        if (uncertainInput) throw new IOException("fixture lost input acknowledgment");
    }

    static void checkAction(String name, JSONObject args) throws Exception {
        startTurn();
        phases.clear();
        JSONObject observed = options(args);
        int before = injections, images = captures;
        JSONObject legacy = PhoneNativeTools.execute(call(name, args));
        JSONObject original = body(legacy);
        if (name.equals("swipe")) {
            check(original.length() == 3 && !original.getBoolean("held") && original.getInt("displayId") == 7
                    && original.getInt("idleReleaseMs") == 15000, "original released swipe receipt");
            check(phases.get(0).equals("DOWN:100,200") && phases.contains("MOVE:250,400")
                    && phases.get(phases.size()-1).equals("UP:250,400"), "original continuous pointer stream");
        } else {
            check(original.getString("action").equals(name) && original.getBoolean("ok")
                    && !original.has("actionState"), "original text receipt " + name);
        }
        if (name.equals("type_text")) check(unicode.equals(enteredText), "Unicode text arrived intact");
        check(legacy.getBoolean("success") && legacy.getJSONArray("contentItems").length() == 1
                && injections == ++before && captures == images, "legacy dispatch without capture");

        for (String mode : List.of("compact", "full", "default")) {
            JSONObject parameters = options(args);
            if (!mode.equals("default")) parameters.put("mode",mode);
            JSONObject request = call(name,parameters);
            JSONObject fresh = PhoneNativeTools.execute(request);
            states(fresh,"dispatched","fresh_frame");
            inspectImage(fresh, mode.equals("compact") ? "image/jpeg" : "image/png");
            check(body(fresh).getString("callId").equals(request.getString("callId"))
                    && body(fresh).getString("action").equals(name) && body(fresh).getLong("frameSequence") == 13
                    && injections == ++before, "fresh frame follows exactly one "+name);
            states(PhoneNativeTools.execute(request),"unknown","unavailable");
            request.put("arguments",args);
            JSONObject replay = PhoneNativeTools.execute(request);
            states(replay,"unknown","unavailable");
            check(body(replay).getString("error").contains("observe_background") && injections == before,
                    "removing observation options cannot replay "+name);
        }

        timeout = true;
        JSONObject request = call(name,observed);
        JSONObject timedOut = PhoneNativeTools.execute(request);
        states(timedOut,"dispatched","no_new_frame");
        check(body(timedOut).getLong("frameSequence") == 12 && injections == ++before,"timeout preserves baseline");
        timeout = false;
        states(PhoneNativeTools.execute(request),"unknown","unavailable");
        inspectImage(PhoneNativeTools.execute(call("observe_background", new JSONObject().put("mode","compact"))),"image/jpeg");
        check(injections == before,"observation fallback sends no input");

        supported = false;
        states(PhoneNativeTools.execute(call(name,observed)),"rejected_before_input","unavailable");
        supported = true;
        JSONObject badArgs = options(args);
        switch (name) {
            case "tap" -> badArgs.put("x",720);
            case "swipe" -> badArgs.put("durationMs",99);
            case "type_text" -> badArgs.put("text","a".repeat(4001));
        }
        for (JSONObject invalid : List.of(badArgs,new JSONObject(args.toString()).put("mode","compact"),
                options(args).put("mode",JSONObject.NULL),options(args).put("after","again"))) {
            states(PhoneNativeTools.execute(call(name,invalid)),"rejected_before_input","unavailable");
        }
        for (String mode : List.of("readOnly","ask")) {
            NativeBridge.setPhonePermission(thread,mode);
            states(PhoneNativeTools.execute(call(name,observed)),"rejected_before_input","unavailable");
        }
        NativeBridge.setPhonePermission(thread,"full");
        NativeBridge.requests.put("card", new JSONObject().put("method","phone/askUser")
                .put("params",new JSONObject().put("threadId",thread)));
        states(PhoneNativeTools.execute(call(name,observed)),"rejected_before_input","unavailable");
        NativeBridge.requests.remove("card");
        NativeBridge.state.get(thread).put("phoneStoppedTurnId",turn);
        states(PhoneNativeTools.execute(call(name,observed)),"rejected_before_input","unavailable");
        NativeBridge.state.get(thread).remove("phoneStoppedTurnId");
        automationBusy = true;
        states(PhoneNativeTools.execute(call(name,observed)),"rejected_before_input","unavailable");
        automationBusy = false;
        PhoneGestures.pointer.touch(thread,7,"DOWN",20,30);
        int heldCount = injections;
        states(PhoneNativeTools.execute(call(name,observed)),"rejected_before_input","unavailable");
        check(injections == heldCount && PhoneGestures.pointer.state() != null,"held pointer preserved");
        PhoneGestures.pointer.touch(thread,7,"CANCEL",20,30);
        check(injections == ++before,"only the fixture's held pointer was injected");

        NativeBridge.setPhonePermission(thread,"ask");
        JSONObject approved = PhoneNativeTools.bindActionTarget(call(name,observed));
        states(PhoneNativeTools.bindForDispatch(approved,true).run(),"dispatched","fresh_frame");
        JSONObject stale = PhoneNativeTools.bindActionTarget(call(name,observed));
        stale.getJSONObject("actionTarget").put("allocationId","previous allocation");
        states(PhoneNativeTools.bindForDispatch(stale,true).run(),"rejected_before_input","unavailable");
        NativeBridge.setPhonePermission(thread,"full");
        check(injections == ++before,"approval covers only the original allocation");

        CodexAppServer.currentRequest = new JSONObject().put("id","1234567890123")
                .put("diningBookingKey","booking:"+"a".repeat(40));
        CodexAppServer.activeThread = thread;
        CodexAppServer.activeTurn = turn;
        JSONObject guarded = PhoneNativeTools.execute(call(name, options(args).put("extra",true)));
        states(guarded,"rejected_before_input","unavailable");
        check(body(guarded).getString("error").contains("BOOKING_SAFE_INPUT_INVALID") && injections == before,
                "typed booking validation precedes delivery");
        int callbacks = bookingCalls;
        JSONObject booking = call(name,observed);
        states(PhoneNativeTools.execute(booking),"dispatched","fresh_frame");
        states(PhoneNativeTools.execute(booking),"unknown","unavailable");
        check(bookingCalls == callbacks + 1 && injections == before,"booking input uses its dedicated callback once");
        CodexAppServer.currentRequest = null;
        CodexAppServer.activeThread = "";

        uncertainInput = true;
        JSONObject uncertain = call(name,observed);
        states(PhoneNativeTools.execute(uncertain),"unknown","unavailable");
        uncertainInput = false;
        states(PhoneNativeTools.execute(uncertain),"unknown","unavailable");
        check(injections == ++before,"lost acknowledgment never repeats "+name);

        if (name.equals("swipe")) {
            phases.clear();
            cancelSwipe = true;
            JSONObject cancelled = call(name,observed);
            states(PhoneNativeTools.execute(cancelled),"unknown","unavailable");
            cancelSwipe = false;
            NativeBridge.state.get(thread).remove("phoneStoppedTurnId");
            states(PhoneNativeTools.execute(cancelled),"unknown","unavailable");
            check(injections == ++before && phases.size() == 3 && phases.get(2).startsWith("CANCEL:")
                    && PhoneGestures.pointer.state() == null,"stopped swipe cancels its pointer once");
            phases.clear();
            phaseHook = phase -> { if (phase.equals("MOVE")) Thread.currentThread().interrupt(); };
            try {
                states(PhoneNativeTools.execute(call(name,observed)),"unknown","unavailable");
                check(Thread.currentThread().isInterrupted(), "interrupted swipe suppresses the worker reply");
            } finally {
                Thread.interrupted();
                phaseHook = null;
            }
            check(injections == ++before && phases.size() == 3 && phases.get(2).startsWith("CANCEL:")
                    && PhoneGestures.pointer.state() == null, "interrupted swipe cancels its pointer once");
        }
        stopAfterInput = true;
        states(PhoneNativeTools.execute(call(name,observed)),"dispatched","unavailable");
        stopAfterInput = false;
        NativeBridge.state.get(thread).remove("phoneStoppedTurnId");
        revokeAfterInput = true;
        JSONObject takenOver = call(name,observed);
        JSONObject late = PhoneNativeTools.execute(takenOver);
        states(late,"dispatched","unavailable");
        check(name.equals("swipe") ? !body(late).getBoolean("held") : body(late).getBoolean("ok"),
                "observation failure preserves the executor receipt");
        revokeAfterInput = false;
        JSONObject replayAfterTakeover = PhoneNativeTools.execute(takenOver);
        states(replayAfterTakeover,"unknown","unavailable");
        check(body(replayAfterTakeover).getString("error").contains("observe_background"),"observe after a replay on a paused screen");
        states(PhoneNativeTools.execute(call(name,observed)),"rejected_before_input","unavailable");
        check(injections == before + 2,"takeover and cancellation suppress the late image and prevent further input");
    }

    static JSONObject observedSwipe(int durationMs) {
        return call("swipe", options(new JSONObject().put("fromX",100).put("fromY",200)
                .put("toX",250).put("toY",400).put("durationMs",durationMs)));
    }

    static void await(CountDownLatch latch) throws InterruptedException {
        if (!latch.await(3, TimeUnit.SECONDS)) throw new AssertionError("gesture fixture timed out");
    }

    static void swipeDuringBridgeContention() throws Exception {
        startTurn();
        CountDownLatch down = new CountDownLatch(1), locked = new CountDownLatch(1);
        AtomicLong releaseTime = new AtomicLong();
        FutureTask<Void> holder = new FutureTask<>(() -> {
            await(down);
            try (CleanupWork.Held held = NativeBridge.lock()) {
                locked.countDown();
                Thread.sleep(300);
                releaseTime.set(System.nanoTime());
            }
            return null;
        });
        new Thread(holder, "contended-bridge").start();
        List<Long> times = new ArrayList<>();
        phaseHook = phase -> {
            if (phase.equals("DOWN")) {
                times.add(System.nanoTime());
                down.countDown();
                await(locked);
            } else if (phase.equals("MOVE") && releaseTime.get() == 0) times.add(System.nanoTime());
        };
        try {
            states(PhoneNativeTools.execute(observedSwipe(450)), "dispatched", "fresh_frame");
            holder.get(3, TimeUnit.SECONDS);
            check(times.size() >= 5, "at least four MOVE events delivered while the bridge lock was held");
            int moves = times.size() - 1;
            times.add(releaseTime.get());
            long maxGap = 0;
            for (int i = 1; i < times.size(); i++) maxGap = Math.max(maxGap, times.get(i) - times.get(i-1));
            check(maxGap < TimeUnit.MILLISECONDS.toNanos(150), "DOWN/MOVE cadence stalled under contention");
            System.out.println("300 ms bridge hold: " + moves + " MOVE, largest interval "
                    + TimeUnit.NANOSECONDS.toMillis(maxGap) + " ms");
        } finally { phaseHook = null; }
    }

    static void swipeDuringTakeover() throws Exception {
        startTurn();
        DedicatedScreens ledger = DedicatedScreensOnDevice.shared();
        JSONObject screen = ledger.describe(thread);
        CountDownLatch moved = new CountDownLatch(1), taken = new CountDownLatch(1);
        FutureTask<Void> takeover = new FutureTask<>(() -> {
            await(moved);
            ledger.beginControl(thread, screen.getString("screenKey"), generation,
                    screen.getString("allocationId"), screen.getLong("controlRevision"), false);
            taken.countDown();
            return null;
        });
        new Thread(takeover, "swipe-takeover").start();
        List<String> events = new ArrayList<>();
        List<Long> times = new ArrayList<>();
        phaseHook = phase -> {
            events.add(phase);
            if (phase.equals("MOVE")) {
                moved.countDown();
                await(taken);
                times.add(System.nanoTime());
            } else if (phase.equals("CANCEL")) times.add(System.nanoTime());
        };
        try {
            JSONObject request = observedSwipe(1000);
            states(PhoneNativeTools.execute(request), "unknown", "unavailable");
            takeover.get(3, TimeUnit.SECONDS);
            check(ledger.describe(thread).getLong("controlRevision") > screen.getLong("controlRevision"),
                    "beginControl advanced the allocation revision");
            check(events.equals(List.of("DOWN","MOVE","CANCEL")) && PhoneGestures.pointer.state() == null,
                    "one CANCEL releases the pointer immediately after takeover");
            long delay = TimeUnit.NANOSECONDS.toMillis(times.get(1) - times.get(0));
            check(delay < 150, "CANCEL did not wait for the remaining swipe duration");
            states(PhoneNativeTools.execute(request), "unknown", "unavailable");
            check(events.size() == 3, "replaying a cancelled swipe sends no input");
            System.out.println("beginControl during MOVE: CANCEL after " + delay + " ms");
        } finally { phaseHook = null; }
    }

    /** Prepares a native vault_fill of one password field on the held App, as the bridge does. */
    static PhoneVault.PreparedFill prepareVaultFill() throws Exception {
        PhoneVaultProvider.calls.clear();
        PhoneVaultProvider.handler = (method, args) -> {
            if (method.equals("internal/prepareFill")) {
                check(args.getString("allocationId").equals(DedicatedScreensOnDevice.shared().describe(thread).getString("allocationId")),
                        "prepare binds the screen's allocation");
                return new JSONObject().put("ok", true).put("result", new JSONObject().put("decision", "confirm")
                        .put("targetOriginOrPkg", args.getString("originOrPkg")).put("label", "Bank").put("maskedHint", "me"));
            }
            if (method.equals("internal/authorizeFill"))
                return new JSONObject().put("ok", true).put("result", new JSONObject().put("grantNonce", "vgrant_test"));
            throw new AssertionError("unexpected Vault call " + method);
        };
        JSONObject args = new JSONObject().put("vaultId", "vlt_test").put("target", "native")
                .put("mappings", new JSONArray().put(new JSONObject().put("field", "password").put("resourceId", "pw")));
        return PhoneVault.prepareFill(call("vault_fill", args));
    }

    static String vaultCode(JSONObject result) {
        check(!result.getBoolean("success"), "Vault fill refused: " + result);
        return body(result).getString("code");
    }

    static void vaultNativeFill() throws Exception {
        // Allowed: the Vault compares the grant with the lease as it is at fill time.
        startTurn();
        PhoneVault.PreparedFill prepared = prepareVaultFill();
        JSONObject screen = DedicatedScreensOnDevice.shared().describe(thread);
        List<JSONObject> resolved = new ArrayList<>();
        PhoneVaultProvider.Handler approve = PhoneVaultProvider.handler;
        PhoneVaultProvider.handler = (method, args) -> {
            if (!method.equals("internal/resolveFill")) return approve.call(method, args);
            resolved.add(args);
            return new JSONObject().put("ok", true).put("result", new JSONObject()
                    .put("values", new JSONObject().put("password", "fixture-secret-1"))
                    .put("secretFields", new JSONArray().put("password")));
        };
        int fills = PhoneVaultNativeFill.fills;
        JSONObject done = PhoneVault.executeFill(prepared, true, false);
        check(done.getBoolean("success") && PhoneVaultNativeFill.fills == fills + 1, "approved native fill typed once: " + done);
        check(resolved.size() == 1 && resolved.get(0).getString("allocationId").equals(screen.getString("allocationId"))
                && resolved.get(0).getLong("controlRevision") == screen.getLong("controlRevision")
                && resolved.get(0).getString("originOrPkg").equals(DiningBookingInput.PACKAGE),
                "resolveFill gets the live lease and foreground App");

        // The user takes the screen over while the approval card is up.
        startTurn();
        prepared = prepareVaultFill();
        JSONObject taken = DedicatedScreensOnDevice.shared().describe(thread);
        DedicatedScreensOnDevice.shared().beginControl(thread, taken.getString("screenKey"), generation,
                taken.getString("allocationId"), taken.getLong("controlRevision"), false);
        String code = vaultCode(PhoneVault.executeFill(prepared, true, false));
        check(code.equals("SCREEN_AGENT_PAUSED") || code.equals("ACTION_CONTROL_CHANGED"), "takeover refuses: " + code);
        check(PhoneVaultNativeFill.fills == fills + 1, "nothing typed after a takeover");
        check(!PhoneVaultProvider.calls.contains("internal/resolveFill"), "grant left unused after a takeover");

        // The turn that was approved has ended; a later turn may not use its grant.
        startTurn();
        prepared = prepareVaultFill();
        DedicatedScreensOnDevice.shared().nativeTurnStarted(thread, UUID.randomUUID().toString(), false);
        code = vaultCode(PhoneVault.executeFill(prepared, true, false));
        check(code.equals("ACTION_CONTROL_CHANGED") || code.equals("TURN_NOT_ACTIVE"), "ended turn refuses: " + code);
        check(PhoneVaultNativeFill.fills == fills + 1 && !PhoneVaultProvider.calls.contains("internal/resolveFill"),
                "nothing resolved or typed for an ended turn");

        // Taken over while the Vault resolved the grant: the secret is never typed.
        startTurn();
        prepared = prepareVaultFill();
        JSONObject racing = DedicatedScreensOnDevice.shared().describe(thread);
        PhoneVaultProvider.Handler authorize = PhoneVaultProvider.handler;
        PhoneVaultProvider.handler = (method, args) -> {
            if (!method.equals("internal/resolveFill")) return authorize.call(method, args);
            DedicatedScreensOnDevice.shared().beginControl(thread, racing.getString("screenKey"), generation,
                    racing.getString("allocationId"), racing.getLong("controlRevision"), false);
            return new JSONObject().put("ok", true).put("result", new JSONObject()
                    .put("values", new JSONObject().put("password", "fixture-secret-2"))
                    .put("secretFields", new JSONArray().put("password")));
        };
        code = vaultCode(PhoneVault.executeFill(prepared, true, false));
        check(code.equals("ACTION_CONTROL_CHANGED"), "takeover during resolve refuses: " + code);
        check(PhoneVaultNativeFill.fills == fills + 1, "nothing typed after a takeover during resolve");
        PhoneVaultProvider.handler = null;
    }

    /**
     * A screen Taku Vault filled stays masked. Here masking always fails (android.jar's Bitmap is a
     * stub), so any frame that would leave unmasked is refused instead.
     */
    static void vaultMasks() throws Exception {
        startTurn();
        VaultSecretScrubber.registerDisplayMask(7, VaultSecretScrubber.ownerKey(thread, turn),
                List.of(new VaultSecretScrubber.RedactionRect(20, 30, 40, 10)));
        try {
            int before = injections;
            JSONObject tapped = PhoneNativeTools.execute(call("tap", options(new JSONObject().put("x", 100).put("y", 200))));
            check(tapped.getBoolean("success"), "a performed tap is not reported as failed: " + tapped);
            states(tapped, "dispatched", "unavailable");
            check(body(tapped).getString("error").equals("VAULT_REDACTION_FAILED") && !body(tapped).has("frame")
                    && injections == before + 1, "the unmaskable picture is withheld, the tap receipt kept");

            // A launch that never happens leaves the filled screen showing, so its mask stays.
            try {
                JSONObject refused = PhoneNativeTools.execute(call("open_url",
                        new JSONObject().put("packageName", DiningBookingInput.PACKAGE).put("url", "javascript:alert(1)")));
                check(!refused.getBoolean("success"), "an invalid address is refused: " + refused);
            } catch (IOException expected) {
                check(expected.getMessage().equals("INVALID_WEB_URL"), expected.toString());
            }
            try {
                PhoneNativeTools.execute(call("observe_background", new JSONObject().put("mode", "compact")));
                throw new AssertionError("an unmasked frame left the screen after a failed launch");
            } catch (IOException expected) {
                check(NativeBridge.publicError(expected).equals("VAULT_REDACTION_FAILED"),
                        "callers see the documented code: " + NativeBridge.publicError(expected));
            }

            JSONObject crop = PhoneNativeTools.cropCardImage(7, "raw frame".getBytes(), new JSONArray().put(0).put(0).put(100).put(100));
            check(!crop.getBoolean("success") && crop.getJSONArray("contentItems").getJSONObject(0).getString("text")
                    .equals("VAULT_REDACTION_FAILED"), "a card crop is cut from the masked frame or refused: " + crop);
        } finally {
            VaultSecretScrubber.clearTurn(thread, null);
        }
    }

    static void run() throws Exception {
        TaskBroker.TASKS = new File(TaskBroker.ROOT,"tasks");
        File task = new File(TaskBroker.TASKS,"1234567890123");
        Files.createDirectories(task.toPath());
        Files.createFile(new File(task,"ready").toPath());
        checkAction("tap",new JSONObject().put("x",100).put("y",200));
        checkAction("swipe",new JSONObject().put("fromX",100).put("fromY",200).put("toX",250).put("toY",400).put("durationMs",100));
        checkAction("type_text",new JSONObject().put("text",unicode));
        swipeDuringBridgeContention();
        swipeDuringTakeover();
        vaultNativeFill();
        vaultMasks();
        startTurn();
        NativeBridge.setPhonePermission(thread,"readOnly");
        inspectImage(PhoneNativeTools.execute(call("observe_background",new JSONObject().put("mode","compact"))),"image/jpeg");
        for (JSONObject full : List.of(new JSONObject(),new JSONObject().put("mode","full"))) {
            try { PhoneNativeTools.execute(call("observe_background",full)); throw new AssertionError("expected legacy CLI"); }
            catch (IOException expected) { check(expected.getMessage().equals("fixture legacy PNG capture"),expected.toString()); }
        }
    }

    public static void main(String[] args) throws Exception {
        TaskBroker.ROOT = Files.createTempDirectory("observed-action-").toFile();
        try { run(); }
        finally { SkillUninstall.deleteTree(TaskBroker.ROOT.toPath()); }
        System.out.println("ObservedActionTest: " + checks + " host checks passed");
    }
}

final class DedicatedScreensOnDevice {
    private static DedicatedScreens ledger;
    static DedicatedScreens reset() {
        return ledger = new DedicatedScreens(PhoneExecutionScreens.DEVICE_HOST, PhoneTasks.DEVICE,
            new DedicatedScreens.Clock() {
                public long now() { return 1000; }
                public void after(long ms, Runnable run) {}
            }, (method, params) -> new JSONObject().put("thread", new JSONObject().put("id", params.getString("threadId"))),
            () -> "en", System.err::println);
    }
    static DedicatedScreens shared() { return ledger; }
}

final class TaskBroker {
    static File ROOT, TASKS;
    static String command(String... argv) throws Exception {
        List<String> args = List.of(argv);
        if (args.contains("get-current-user")) return "0";
        if (args.contains("/system/bin/getprop")) return "en";
        if (args.contains("stack") && args.contains("list")) return "";
        if (args.contains("/system_ext/bin/phone-display")) {
            if (args.get(1).equals("capture")) throw new IOException("fixture legacy PNG capture");
            return new JSONObject().put("screenKey",args.get(2)).put("displayId",7)
                    .put("generation",ObservedActionTest.generation).toString();
        }
        if (args.equals(List.of("/system/bin/dumpsys","activity","activities")))
            return "Display #7 (activities from top to bottom):\n"
                    + "  topResumedActivity=ActivityRecord{1 u0 " + DiningBookingInput.PACKAGE + "/.Main t42}\n";
        if (args.equals(List.of("/system/bin/input","-d","7","tap","100","200"))) {
            ObservedActionTest.injected();
            return "";
        }
        throw new AssertionError("unexpected fixture command " + args);
    }
    static String read(File file) throws IOException { return Files.readString(file.toPath()); }
}

/** The Vault's provider transport: scripted per step, and every call is recorded. */
final class PhoneVaultProvider {
    interface Guard { void check() throws Exception; }
    interface Handler { JSONObject call(String method, JSONObject args) throws Exception; }
    static Handler handler;
    static final List<String> calls = new ArrayList<>();
    static JSONObject call(int user, String method, JSONObject args, Guard guard) throws Exception {
        calls.add(method);
        if (handler == null) throw new AssertionError("unexpected Vault call " + method);
        return handler.call(method, args);
    }
}

/** Counts native credential fills instead of typing with UiAutomation. */
final class PhoneVaultNativeFill {
    static int fills;
    static JSONObject fill(int displayId, String expectedPackage, JSONArray entries) {
        ObservedActionTest.check(displayId == 7 && expectedPackage.equals(DiningBookingInput.PACKAGE),
                "native fill on the held App's screen");
        fills++;
        return new JSONObject().put("ok", true).put("filledFields", new JSONArray().put("password"));
    }
}

/** Replaces only the Android gesture/socket endpoint; packets use the production host and broker codec. */
final class PhoneGestures {
    static void wake(PhoneExecutionScreens.Screen screen) {}
    static long now() { return System.nanoTime()/1_000_000L; }
    static final PhoneGestureSession pointer = new PhoneGestureSession(PhoneGestures::now,(display,down,at,phase,x,y,pressure)->{
        ObservedActionTest.phases.add(phase+":"+x+","+y);
        if (phase.equals("DOWN")) ObservedActionTest.injected();
        if (phase.equals("UP")) ObservedActionTest.lastInputNanos = System.nanoTime();
        if (ObservedActionTest.cancelSwipe && phase.equals("MOVE"))
            NativeBridge.sealReviewInputs(new JSONObject().put("threadId",ObservedActionTest.thread)
                    .put("turnId",ObservedActionTest.turn));
        if (ObservedActionTest.phaseHook != null) ObservedActionTest.phaseHook.onPhase(phase);
    });
    static void prepare(PhoneExecutionScreens.Screen screen) { pointer.startOwner(ObservedActionTest.thread); }
    static void endTurn(String thread, String turn) throws Exception { pointer.endOwner(thread); }
    static void cancelAll() throws Exception { pointer.close(); }
    static void requireIdle(int display) throws Exception { pointer.requireIdle(); }
    static JSONObject swipe(JSONObject call,int display,PhoneSwipe swipe,PhoneActionObservation observation) throws Exception {
        swipe.dispatch(pointer,call.getString("threadId"),display,PhoneGestures::now,observation);
        return new JSONObject().put("held",pointer.state()!=null).put("displayId",display).put("idleReleaseMs",PhoneGestureSession.HOLD_MS);
    }
    static void requireLive(PhoneExecutionScreens.Screen screen) {}
    static long observationSequence(PhoneExecutionScreens.Screen screen) throws IOException {
        if (!ObservedActionTest.supported) throw new IOException("MODEL_CAPTURE_UNAVAILABLE");
        return 12;
    }
    static PhoneExecutionScreens.Frame capture(PhoneExecutionScreens.Screen screen,String mode,long sequence,long end) throws Exception {
        ObservedActionTest.captures++;
        ObservedActionTest.check(sequence < 0 || end >= ObservedActionTest.lastInputNanos,
                "frame fence follows final input acknowledgment");
        ObservedActionTest.check(!PhoneTextInput.AUTOMATION_LOCK.isHeldByCurrentThread(),
                "global Unicode input lock released before capture");
        if (ObservedActionTest.stopAfterInput)
            NativeBridge.sealReviewInputs(new JSONObject().put("threadId",ObservedActionTest.thread)
                    .put("turnId",ObservedActionTest.turn));

        if (ObservedActionTest.revokeAfterInput)
            DedicatedScreensOnDevice.shared().beginPause(ObservedActionTest.thread, screen.screenKey, screen.generation);
        ModelCapture options = ModelCapture.parse(new String[]{"model-capture",screen.generation,mode,
                Long.toString(sequence),Long.toString(end)});
        ObservedActionTest.check(!NativeBridge.lockHeld(), "broker state lock released during capture");
        if (ObservedActionTest.timeout) {
            long start = System.nanoTime();
            ObservedActionTest.check(!options.awaitSelection(new java.util.concurrent.CountDownLatch(1)), "real host selection deadline");
            ObservedActionTest.check(System.nanoTime() - start < 2_000_000_000L, "static screen has a bounded wait");
            return PhoneExecutionScreens.Frame.decode("error: NO_NEW_FRAME".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    screen,41,0,mode,sequence,end);
        }
        long now = System.nanoTime();
        ObservedActionTest.check(sequence == -1 || sequence == 12 && end > 0, "pre-input sequence and dispatch fence");
        ObservedActionTest.check(options.accepts(13, now, now), "host accepts a newer produced frame");
        BufferedImage frame = new BufferedImage(720,1280,BufferedImage.TYPE_INT_RGB);
        frame.setRGB(360,640,0xffffff);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ImageIO.write(frame, "jpeg", bytes);
        JSONObject meta = screen.json().put("pid",41).put("uid",0).put("name","Taku-Independent-Screen-"+screen.screenKey)
                .put("width",720).put("height",1280).put("frameSequence",13).put("frameTimestampNanos",now)
                .put("frameElapsedMs",250).put("captureRequestId","host-capture").put("displayState","ON");
        byte[] packet = options.packet(meta, bytes.toByteArray(), out -> {
            ObservedActionTest.check(mode.equals("full"), "compact reuses cached JPEG without a PNG encode");
            ImageIO.write(frame, "png", out);
        });
        return PhoneExecutionScreens.Frame.decode(packet,screen,41,0,mode,sequence,end);
    }
}


final class PhoneTextInput {
    static final java.util.concurrent.locks.ReentrantLock AUTOMATION_LOCK = new java.util.concurrent.locks.ReentrantLock();
    static void enter(int display,String value) throws IOException {
        ObservedActionTest.check(display == 7 && AUTOMATION_LOCK.isHeldByCurrentThread(),"locked Unicode input on assigned display");
        ObservedActionTest.enteredText = value;
        ObservedActionTest.injected();
    }
}

/** Fixtures for the device task inventory and the dedicated OpenTable provider. */
final class DiningPollInput {
    static void requireAutomationAvailable() throws IOException {
        if (ObservedActionTest.automationBusy) throw new IOException("AUTOMATION_CLEANUP_UNVERIFIED");
    }
    static JSONArray taskInventory() { return new JSONArray().put(new JSONObject().put("taskId",42)); }
    static JSONObject visibleTask(JSONArray tasks,int display,int user,String pkg) {
        ObservedActionTest.check(display == 7 && user == 0 && pkg.equals("com.opentable"),"bound booking target");
        return tasks.getJSONObject(0);
    }
    static JSONObject nativeCall(JSONObject callback) {
        JSONObject input = callback.getJSONObject("input");
        ObservedActionTest.check("booking-safe-input".equals(callback.getString("action"))
                && callback.getInt("taskId") == 42 && !input.has("after") && !input.has("mode")
                && PhoneTextInput.AUTOMATION_LOCK.isHeldByCurrentThread(),"dedicated safe-input callback");
        ObservedActionTest.bookingCalls++;
        ObservedActionTest.lastInputNanos = System.nanoTime();
        return new JSONObject().put("inputApplied",true);
    }
}

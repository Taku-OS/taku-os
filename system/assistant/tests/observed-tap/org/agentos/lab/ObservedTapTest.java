package org.agentos.lab;

import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.Files;
import java.util.*;
import javax.imageio.ImageIO;
import org.json.*;

/** Runs the registered phone tools and real screen ledger. Android sockets and commands are fixtures. */
public final class ObservedTapTest {
    static final String thread = UUID.randomUUID().toString(), turn = UUID.randomUUID().toString();
    static final String generation = UUID.randomUUID().toString();
    static int checks, injections, captures;
    static boolean timeout, uncertainInput, supported = true, revokeAfterInput;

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

    static void run() throws Exception {
        DedicatedScreens ledger = DedicatedScreensOnDevice.shared();
        NativeBridge.state.put(thread, new JSONObject().put("activeTurnId", turn));
        ledger.nativeTurnStarted(thread, turn, false);
        ledger.request(thread, Map.of(DiningBookingInput.PACKAGE, "OpenTable"), "test", turn);
        JSONObject xy = new JSONObject().put("x", 100).put("y", 200);
        JSONObject options = new JSONObject(xy.toString()).put("after", "observe").put("mode", "compact");
        JSONObject legacy = PhoneNativeTools.execute(call("tap", xy));
        JSONObject original = body(legacy);
        check(legacy.getBoolean("success") && original.getBoolean("ok") && original.getString("action").equals("tap")
                && !original.has("actionState") && legacy.getJSONArray("contentItems").length() == 1
                && captures == 0 && injections == 1, "legacy text-only tap");

        JSONObject request = call("tap", options);
        JSONObject fresh = PhoneNativeTools.execute(request);
        states(fresh, "dispatched", "fresh_frame");
        inspectImage(fresh, "image/jpeg");
        check(body(fresh).getString("callId").equals(request.getString("callId"))
                && body(fresh).getLong("frameSequence") == 13 && injections == 2, "one dispatch");
        states(PhoneNativeTools.execute(request), "unknown", "unavailable");
        check(injections == 2 && captures == 1, "a replay cannot send a second tap");

        timeout = true;
        JSONObject timedOut = PhoneNativeTools.execute(call("tap", options));
        states(timedOut, "dispatched", "no_new_frame");
        check(body(timedOut).getLong("frameSequence") == 12 && injections == 3, "timeout preserves input and baseline");
        timeout = false;
        inspectImage(PhoneNativeTools.execute(call("observe_background", new JSONObject().put("mode","compact"))), "image/jpeg");
        check(injections == 3, "observation fallback does not issue input");
        inspectImage(PhoneNativeTools.execute(call("tap", new JSONObject(xy.toString()).put("after","observe"))), "image/png");

        for (JSONObject full : List.of(new JSONObject(), new JSONObject().put("mode", "full"))) {
            try { PhoneNativeTools.execute(call("observe_background", full)); throw new AssertionError("expected legacy CLI"); }
            catch (IOException expected) { check(expected.getMessage().equals("fixture legacy PNG capture"), expected.toString()); }
        }
        int before = injections;
        supported = false;
        states(PhoneNativeTools.execute(call("tap", options)), "rejected_before_input", "unavailable");
        supported = true;
        states(PhoneNativeTools.execute(call("tap", new JSONObject(options.toString()).put("x",720))),
                "rejected_before_input", "unavailable");
        for (JSONObject invalid : List.of(new JSONObject(xy.toString()).put("mode","compact"),
                new JSONObject(options.toString()).put("mode",JSONObject.NULL))) {
            states(PhoneNativeTools.execute(call("tap",invalid)), "rejected_before_input", "unavailable");
        }
        for (String mode : List.of("readOnly","ask")) {
            NativeBridge.setPhonePermission(thread,mode);
            states(PhoneNativeTools.execute(call("tap",options)), "rejected_before_input", "unavailable");
        }
        NativeBridge.setPhonePermission(thread,"readOnly");
        inspectImage(PhoneNativeTools.execute(call("observe_background",new JSONObject().put("mode","compact"))),"image/jpeg");
        NativeBridge.setPhonePermission(thread,"full");
        NativeBridge.requests.put("card", new JSONObject().put("method","phone/askUser")
                .put("params",new JSONObject().put("threadId",thread)));
        states(PhoneNativeTools.execute(call("tap",options)),"rejected_before_input","unavailable");
        NativeBridge.requests.remove("card");
        NativeBridge.state.get(thread).put("phoneStoppedTurnId",turn);
        states(PhoneNativeTools.execute(call("tap",options)),"rejected_before_input","unavailable");
        NativeBridge.state.get(thread).remove("phoneStoppedTurnId");
        check(injections == before, "invalid, old-host, stopped, pending and unapproved calls inject zero times");

        NativeBridge.setPhonePermission(thread,"ask");
        JSONObject approved = PhoneNativeTools.bindTapTarget(call("tap", options));
        states(PhoneNativeTools.bindForDispatch(approved,true).run(), "dispatched", "fresh_frame");
        JSONObject staleGrant = PhoneNativeTools.bindTapTarget(call("tap", options));
        staleGrant.getJSONObject("tapTarget").put("allocationId","previous allocation");
        states(PhoneNativeTools.bindForDispatch(staleGrant,true).run(), "rejected_before_input", "unavailable");
        NativeBridge.setPhonePermission(thread,"full");
        before++;
        check(injections == before, "approval covers one unchanged allocation");
        CodexAppServer.currentRequest = new JSONObject().put("id","1234567890123").put("diningBookingKey","booking:test");
        CodexAppServer.activeThread = thread;
        JSONObject guarded = PhoneNativeTools.execute(call("tap",new JSONObject(options.toString()).put("x","100")));
        states(guarded,"rejected_before_input","unavailable");
        check(body(guarded).getString("error").contains("BOOKING_SAFE_INPUT_INVALID") && injections == before,
                "typed booking validation runs before input");
        CodexAppServer.currentRequest = null;
        CodexAppServer.activeThread = "";

        uncertainInput = true;
        JSONObject uncertain = call("tap", options);
        states(PhoneNativeTools.execute(uncertain), "unknown", "unavailable");
        uncertainInput = false;
        states(PhoneNativeTools.execute(uncertain), "unknown", "unavailable");
        check(injections == before + 1, "lost injection acknowledgment is never retried");
        revokeAfterInput = true;
        states(PhoneNativeTools.execute(call("tap", options)), "dispatched", "unavailable");
        check(injections == before + 2, "a takeover suppresses the late image without resending input");
        states(PhoneNativeTools.execute(call("tap", options)), "rejected_before_input", "unavailable");
        check(injections == before + 2, "a paused workspace receives no new input");
    }

    public static void main(String[] args) throws Exception {
        TaskBroker.ROOT = Files.createTempDirectory("observed-tap-").toFile();
        try { run(); }
        finally { SkillUninstall.deleteTree(TaskBroker.ROOT.toPath()); }
        System.out.println("ObservedTapTest: " + checks + " host checks passed");
    }
}

final class DedicatedScreensOnDevice {
    private static final DedicatedScreens ledger = new DedicatedScreens(PhoneExecutionScreens.DEVICE_HOST, PhoneTasks.DEVICE,
            new DedicatedScreens.Clock() {
                public long now() { return 1000; }
                public void after(long ms, Runnable run) {}
            }, (method, params) -> new JSONObject().put("thread", new JSONObject().put("id", params.getString("threadId"))),
            () -> "en", System.err::println);
    static DedicatedScreens shared() { return ledger; }
}

final class TaskBroker {
    static File ROOT;
    static String command(String... argv) throws Exception {
        List<String> args = List.of(argv);
        if (args.contains("get-current-user")) return "0";
        if (args.contains("/system/bin/getprop")) return "en";
        if (args.contains("stack") && args.contains("list")) return "";
        if (args.contains("/system_ext/bin/phone-display")) {
            if (args.get(1).equals("capture")) throw new IOException("fixture legacy PNG capture");
            return new JSONObject().put("screenKey",args.get(2)).put("displayId",7)
                    .put("generation",ObservedTapTest.generation).toString();
        }
        if (args.equals(List.of("/system/bin/input","-d","7","tap","100","200"))) {
            ObservedTapTest.injections++;
            if (ObservedTapTest.uncertainInput) throw new IOException("fixture lost input acknowledgment");
            return "";
        }
        throw new AssertionError("unexpected fixture command " + args);
    }
    static String read(File file) throws IOException { return Files.readString(file.toPath()); }
}

/** Replaces only the Android gesture/socket endpoint; packets use the production host and broker codec. */
final class PhoneGestures {
    static void wake(PhoneExecutionScreens.Screen screen) {}
    static void prepare(PhoneExecutionScreens.Screen screen) {}
    static void requireIdle(int display) {}
    static void requireLive(PhoneExecutionScreens.Screen screen) {}
    static long observationSequence(PhoneExecutionScreens.Screen screen) throws IOException {
        if (!ObservedTapTest.supported) throw new IOException("MODEL_CAPTURE_UNAVAILABLE");
        return 12;
    }
    static PhoneExecutionScreens.Frame capture(PhoneExecutionScreens.Screen screen,String mode,long sequence,long end) throws Exception {
        ObservedTapTest.captures++;

        if (ObservedTapTest.revokeAfterInput)
            DedicatedScreensOnDevice.shared().beginPause(ObservedTapTest.thread, screen.screenKey, screen.generation);
        ModelCapture options = ModelCapture.parse(new String[]{"model-capture",screen.generation,mode,
                Long.toString(sequence),Long.toString(end)});
        ObservedTapTest.check(!NativeBridge.lockHeld(), "broker state lock released during capture");
        if (ObservedTapTest.timeout) {
            long start = System.nanoTime();
            ObservedTapTest.check(!options.awaitSelection(new java.util.concurrent.CountDownLatch(1)), "real host selection deadline");
            ObservedTapTest.check(System.nanoTime() - start < 2_000_000_000L, "static screen has a bounded wait");
            return PhoneExecutionScreens.Frame.decode("error: NO_NEW_FRAME".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    screen,41,0,mode,sequence,end);
        }
        long now = System.nanoTime();
        ObservedTapTest.check(sequence == -1 || sequence == 12 && end > 0, "pre-input sequence and dispatch fence");
        ObservedTapTest.check(options.accepts(13, now, now), "host accepts a newer produced frame");
        BufferedImage frame = new BufferedImage(720,1280,BufferedImage.TYPE_INT_RGB);
        frame.setRGB(360,640,0xffffff);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ImageIO.write(frame, "jpeg", bytes);
        JSONObject meta = screen.json().put("pid",41).put("uid",0).put("name","Taku-Independent-Screen-"+screen.screenKey)
                .put("width",720).put("height",1280).put("frameSequence",13).put("frameTimestampNanos",now)
                .put("frameElapsedMs",250).put("captureRequestId","host-capture").put("displayState","ON");
        byte[] packet = options.packet(meta, bytes.toByteArray(), out -> {
            ObservedTapTest.check(mode.equals("full"), "compact reuses cached JPEG without a PNG encode");
            ImageIO.write(frame, "png", out);
        });
        return PhoneExecutionScreens.Frame.decode(packet,screen,41,0,mode,sequence,end);
    }
}

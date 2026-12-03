package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.json.JSONObject;

/** Tracks the single dispatch boundary independently of the subsequent screenshot. */
final class PhoneTapObservation {
    private final JSONObject call;
    private final boolean approved;
    private final File receipts;
    private String actionState = "rejected_before_input";
    private long beforeSequence = -1, dispatchEndNanos;
    PhoneExecutionScreens.Screen screen;

    PhoneTapObservation(JSONObject call, boolean approved, File receipts) {
        this.call = call;
        this.approved = approved;
        this.receipts = receipts;
    }

    static JSONObject bindTarget(JSONObject call) throws Exception {
        JSONObject target = DedicatedScreensOnDevice.shared().tapTarget(call.getString("threadId"), call.getString("turnId"));
        return new JSONObject(call.toString()).put("tapTarget", target);
    }

    static boolean requested(JSONObject call) {
        JSONObject args = call.optJSONObject("arguments");
        return NativeBridge.matchesTool(call.optString("tool"), "tap") && args != null
                && (args.has("after") || args.has("mode"));
    }

    private static String key(String value) {
        return UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static File turnDirectory(File root, String thread, String turn) {
        return new File(root, key(thread + "\n" + turn));
    }

    static void turnEnded(File root, String thread, String turn) {
        File directory = turnDirectory(root, thread, turn);
        if (directory.isDirectory()) {
            try { SkillUninstall.deleteTree(directory.toPath()); }
            catch (IOException error) { System.err.println("Tap receipt cleanup: " + error); }
        }
    }

    private void requireControl() throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        String thread = call.getString("threadId");
        try (CleanupWork.Held held = NativeBridge.lock()) {
            String mode = NativeBridge.phonePermissions.getOrDefault(thread, "full");
            if (!NativeBridge.phoneTurnActive(call) || NativeBridge.hasPhoneQuestion(thread)
                    || mode.equals("readOnly") || (mode.equals("ask") && !approved))
                throw new IOException("TAP_PERMISSION_CHANGED");
        }
        DedicatedScreensOnDevice.shared().requireTapControl(thread, call.getString("turnId"), screen, call.getJSONObject("tapTarget"));
    }

    void beforeInput() throws Exception {
        String thread = call.getString("threadId"), turn = call.getString("turnId"), id = call.getString("callId");
        if (thread.isEmpty() || turn.isEmpty() || id.isEmpty()) throw new IOException("TAP_CALL_ID_REQUIRED");
        beforeSequence = PhoneGestures.observationSequence(screen);
        if (beforeSequence < 0) throw new IOException("INVALID_FRAME_SEQUENCE");
        requireControl();
        File directory = turnDirectory(receipts, thread, turn);
        if (!directory.mkdirs() && !directory.isDirectory()) throw new IOException("TAP_RECEIPT_UNAVAILABLE");
        if (!new File(directory, key(id)).createNewFile()) {
            actionState = "unknown";
            throw new IOException("TAP_ALREADY_ATTEMPTED: observe_background before deciding what to do");
        }
        requireControl();
        actionState = "unknown";
    }

    void dispatched() throws InterruptedException {
        dispatchEndNanos = System.nanoTime();
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Tap delivery interrupted");
        actionState = "dispatched";
    }

    JSONObject observe(JSONObject action, String mode) throws Exception {
        PhoneExecutionScreens.Frame frame;
        try {
            requireControl();
            frame = PhoneGestures.capture(screen, mode, beforeSequence, dispatchEndNanos);
            requireControl();
        } catch (Exception error) {
            return failed(NativeBridge.publicError(error)).put("success", true);
        }
        JSONObject result = receipt(action, frame == null ? "no_new_frame" : "fresh_frame");
        if (frame == null) return PhoneNativeTools.text(result.toString());
        result.put("frameSequence", frame.metadata().getLong("frameSequence")).put("frame", frame.metadata());
        return PhoneNativeTools.image(result, frame.metadata().getString("mime"), frame.image());
    }

    JSONObject failed(String message) throws Exception {
        JSONObject result = receipt(screen == null ? new JSONObject() : screen.json(), "unavailable").put("error", message);
        return PhoneNativeTools.failure(result.toString());
    }

    private JSONObject receipt(JSONObject value, String observation) throws Exception {
        return value.put("action", "tap").put("actionState", actionState).put("observationState", observation)
                .put("callId", call.opt("callId") == null ? JSONObject.NULL : call.opt("callId"))
                .put("generation", screen == null ? JSONObject.NULL : screen.generation)
                .put("frameSequence", beforeSequence < 0 ? JSONObject.NULL : beforeSequence);
    }
}

package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;

/** Tracks the single dispatch boundary independently of the subsequent screenshot. */
final class PhoneActionObservation {
    private static final String REPLAY_ADVICE = "ACTION_ALREADY_ATTEMPTED: observe_background before deciding what to do";
    private final JSONObject call;
    private final boolean approved;
    private final File receipts;
    private boolean claimed;
    private BooleanSupplier swipeTurn, swipeScreen;
    private String actionState = "rejected_before_input";
    private long beforeSequence = -1, dispatchEndNanos;
    PhoneExecutionScreens.Screen screen;

    PhoneActionObservation(JSONObject call, boolean approved, File receipts) {
        this.call = call;
        this.approved = approved;
        this.receipts = receipts;
    }

    static JSONObject bindTarget(JSONObject call) throws Exception {
        JSONObject target = DedicatedScreensOnDevice.shared().actionTarget(call.getString("threadId"), call.getString("turnId"));
        return new JSONObject(call.toString()).put("actionTarget", target);
    }

    static boolean requested(JSONObject call) {
        JSONObject args = call.optJSONObject("arguments");
        return supports(call) && args != null
                && (args.has("after") || args.has("mode"));
    }

    static boolean supports(JSONObject call) {
        return switch (PhoneNativeTools.toolName(call)) {
            case "tap", "swipe", "type_text" -> true;
            default -> false;
        };
    }

    private static String key(String value) {
        return UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static File turnDirectory(File root, String thread, String turn) {
        return new File(root, key(thread + "\n" + turn));
    }

    static void turnEnded(File root, String thread, String turn) {
        clearReceipts(turnDirectory(root, thread, turn));
    }

    static void clearReceipts(File directory) {
        if (directory.isDirectory()) {
            try { SkillUninstall.deleteTree(directory.toPath()); }
            catch (IOException error) { System.err.println("Action receipt cleanup: " + error); }
        }
    }

    private void requirePhonePermission(String thread) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        String mode = NativeBridge.phonePermissions.getOrDefault(thread, "full");
        if (!NativeBridge.phoneTurnActive(call) || NativeBridge.hasPhoneQuestion(thread)
                || mode.equals("readOnly") || (mode.equals("ask") && !approved))
            throw new IOException("ACTION_PERMISSION_CHANGED");
    }

    private BooleanSupplier requireScreenControl() throws Exception {
        return DedicatedScreensOnDevice.shared().requireActionControl(call.getString("threadId"), call.getString("turnId"),
                screen, call.getJSONObject("actionTarget"));
    }

    BooleanSupplier requireControl() throws Exception {
        try (CleanupWork.Held held = NativeBridge.lock()) {
            requirePhonePermission(call.getString("threadId"));
        }
        return requireScreenControl();
    }

    void requireSwipeGrant() throws Exception {
        if (Thread.interrupted()) throw new InterruptedException();
        if (!swipeTurn.getAsBoolean()) throw new IOException("ACTION_PERMISSION_CHANGED");
        if (!swipeScreen.getAsBoolean()) throw new IOException("ACTION_CONTROL_CHANGED");
    }

    private static File receiptFile(File root, JSONObject call) {
        return new File(turnDirectory(root, call.optString("threadId"), call.optString("turnId")),
                key(call.optString("callId")));
    }

    static boolean attempted(File root, JSONObject call) {
        return supports(call) && !call.optString("callId").isEmpty() && receiptFile(root, call).isFile();
    }

    JSONObject replay() throws Exception {
        actionState = "unknown";
        return failureReceipt(REPLAY_ADVICE);
    }

    void beforeInput() throws Exception {
        String thread = call.getString("threadId"), turn = call.getString("turnId"), id = call.getString("callId");
        if (thread.isEmpty() || turn.isEmpty() || id.isEmpty()) throw new IOException("ACTION_CALL_ID_REQUIRED");
        beforeSequence = PhoneGestures.observationSequence(screen);
        if (beforeSequence < 0) throw new IOException("INVALID_FRAME_SEQUENCE");
        requireScreenControl();
        // Turn cleanup and the last possible claim for that turn share the bridge lock.
        try (CleanupWork.Held held = NativeBridge.lock()) {
            requirePhonePermission(thread);
            File marker = receiptFile(receipts, call);
            File directory = marker.getParentFile();
            if (!directory.mkdirs() && !directory.isDirectory()) throw new IOException("ACTION_RECEIPT_UNAVAILABLE");
            if (!marker.createNewFile()) {
                actionState = "unknown";
                throw new IOException(REPLAY_ADVICE);
            }
            claimed = true;
            if (PhoneNativeTools.toolName(call).equals("swipe")) swipeTurn = NativeBridge.swipeGrant(thread);
        }
        swipeScreen = requireControl();
        actionState = "unknown";
    }

    void dispatched() throws InterruptedException {
        dispatchEndNanos = System.nanoTime();
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Input delivery interrupted");
        actionState = "dispatched";
    }

    JSONObject observe(JSONObject action, String mode) throws Exception {
        PhoneExecutionScreens.Frame frame;
        try {
            requireControl();
            frame = PhoneGestures.capture(screen, mode, beforeSequence, dispatchEndNanos);
            requireControl();
        } catch (Exception error) {
            JSONObject result = receipt(action, "unavailable").put("error", NativeBridge.publicError(error));
            return PhoneNativeTools.text(result.toString());
        }
        JSONObject result = receipt(action, frame == null ? "no_new_frame" : "fresh_frame");
        if (frame == null) return PhoneNativeTools.text(result.toString());
        JSONObject metadata = frame.metadata();
        try {
            return PhoneNativeTools.screenImage(screen.displayId, new JSONObject(result.toString())
                    .put("frameSequence", metadata.getLong("frameSequence")).put("frame", metadata), metadata.getString("mime"), frame.image());
        } catch (IOException error) {
            // The input already happened: a picture that cannot be masked is withheld, never the receipt.
            return PhoneNativeTools.text(receipt(action, "unavailable").put("error", NativeBridge.publicError(error)).toString());
        }
    }

    JSONObject failed(String message) throws Exception {
        if (!claimed && attempted(receipts, call)) return replay();
        return failureReceipt(message);
    }

    private JSONObject failureReceipt(String message) throws Exception {
        JSONObject result = receipt(screen == null ? new JSONObject() : screen.json(), "unavailable").put("error", message);
        return PhoneNativeTools.failure(result.toString());
    }

    private JSONObject receipt(JSONObject value, String observation) throws Exception {
        return value.put("action", PhoneNativeTools.toolName(call)).put("actionState", actionState).put("observationState", observation)
                .put("callId", call.opt("callId") == null ? JSONObject.NULL : call.opt("callId"))
                .put("generation", screen == null ? JSONObject.NULL : screen.generation)
                .put("frameSequence", beforeSequence < 0 ? JSONObject.NULL : beforeSequence);
    }
}

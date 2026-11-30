package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Produces a native confirmation card from the verified Yelp and booking target. */
final class DiningPhoneInput {
    private static final long OFFER_MS = 5 * 60_000;
    private static Offer pending;
    private static Offer awaitingAnswer;

    private record Offer(String key, String thread, String turn, long expires, JSONObject target, JSONObject card) {}

    private DiningPhoneInput() {}

    static JSONObject prepare(JSONObject call, JSONObject args, PhoneExecutionScreens.Screen screen) throws Exception {
        String watch = args.getString("watchId"), reservationName = args.getString("reservationName");
        if (args.length() != 2 || !watch.matches("watch:[a-f0-9]{40}") || reservationName.length() > 80) {
            throw new IOException("DINING_PHONE_INVALID_ARGUMENT");
        }
        if (!PhoneTextInput.AUTOMATION_LOCK.tryLock(3, TimeUnit.SECONDS)) {
            throw new IOException("DINING_PHONE_CAPTURE_BUSY");
        }
        try {
            String task = current(call);
            String thread = call.getString("threadId"), turn = call.getString("turnId");
            DiningPollInput.requireAutomationAvailable();
            WorkspacePolicy.requireAppAllowed(PhoneYelpSearchRoute.PACKAGE);
            PhoneGestures.requireIdle(screen.displayId);
            DedicatedScreens registry = DedicatedScreensOnDevice.shared();
            PhoneExecutionScreens.Lease lease = registry.exact(thread, screen.screenKey, screen.generation);
            int appTask = verifyYelp(registry, lease, screen, call);
            JSONObject target = new JSONObject().put("watchId", watch).put("bookingTaskId", task)
                    .put("executionThreadId", thread).put("turnId", turn);
            JSONObject evidence = new JSONObject(target.toString()).put("action", "phone-prepare")
                    .put("displayId", screen.displayId).put("userId", screen.userId).put("taskId", appTask)
                    .put("packageName", PhoneYelpSearchRoute.PACKAGE).put("reservationName", reservationName);
            JSONObject prepared = DiningPollInput.nativeCall(evidence);
            if (prepared.optBoolean("cancelled") || verifyYelp(registry, lease, screen, call) != appTask) {
                throw new IOException("DINING_YELP_TASK_CHANGED");
            }
            String attempt = prepared.getString("attempt");
            String bookingKey = prepared.getString("bookingKey"), evidenceId = prepared.getString("evidenceId");
            DiningBookingInput.requirePhoneSeal(task, bookingKey, evidenceId);
            target.put("bookingKey", bookingKey).put("evidenceId", evidenceId)
                    .put("nativeProof", prepared.getString("nativeProof"));
            remember(new Offer(attempt, thread, turn, System.currentTimeMillis() + OFFER_MS,
                    target.put("attempt", attempt), PhoneConfirmation.validate(prepared.getJSONObject("card"))));
            return new JSONObject().put("prepared", true).put("confirmationKey", attempt);
        } finally {
            PhoneTextInput.AUTOMATION_LOCK.unlock();
        }
    }

    private static synchronized void remember(Offer offer) {
        pending = offer;
    }

    static synchronized JSONObject takeOffer(JSONObject call) throws Exception {
        JSONObject arguments = call.getJSONObject("arguments");
        if (arguments.length() != 1 || pending == null || System.currentTimeMillis() > pending.expires()
                || !pending.key().equals(arguments.optString("confirmationKey"))
                || !pending.thread().equals(call.optString("threadId"))
                || !pending.turn().equals(call.optString("turnId"))
                || !pending.target().getString("bookingTaskId").equals(current(call))) {
            throw new IOException("DINING_PHONE_OFFER_EXPIRED");
        }
        awaitingAnswer = pending;
        pending = null;
        return new JSONObject().put("target", new JSONObject().put("attempt", awaitingAnswer.key()))
                .put("card", awaitingAnswer.card());
    }

    private static synchronized JSONObject consumeAnswer(JSONObject call, String task) throws Exception {
        if (awaitingAnswer == null || System.currentTimeMillis() > awaitingAnswer.expires()
                || !awaitingAnswer.key().equals(call.getJSONObject("diningPhoneTarget").optString("attempt"))
                || !awaitingAnswer.thread().equals(call.optString("threadId"))
                || !awaitingAnswer.turn().equals(call.optString("turnId"))
                || !awaitingAnswer.target().getString("bookingTaskId").equals(task)) {
            throw new IOException("DINING_PHONE_TARGET_CHANGED");
        }
        JSONObject target = awaitingAnswer.target();
        awaitingAnswer = null;
        return target;
    }

    static JSONObject answer(JSONObject call) throws Exception {
        JSONObject target = consumeAnswer(call, current(call));
        boolean accepted = call.getBoolean("diningPhoneAccepted");
        if (accepted) {
            DiningBookingInput.requirePhoneSeal(target.getString("bookingTaskId"), target.getString("bookingKey"),
                    target.getString("evidenceId"));
            NativeBridge.sealReviewInputs(call);
        }
        JSONObject request = new JSONObject(target.toString()).put("action", "phone-answer").put("accepted", accepted);
        return PhoneNativeTools.text(DiningPollInput.nativeCall(request).toString());
    }

    private static int verifyYelp(DedicatedScreens registry, PhoneExecutionScreens.Lease lease,
            PhoneExecutionScreens.Screen screen, JSONObject call) throws Exception {
        current(call);
        registry.validate(lease);
        JSONObject info = registry.describe(call.getString("threadId"));
        if (screen.legacy || screen.displayId <= 0 || !info.optBoolean("admitted") || info.optBoolean("stopping")
                || !"agent".equals(info.optString("controlOwner")) || PhoneAppCatalog.currentUser() != screen.userId) {
            throw new IOException("DINING_YELP_TASK_CHANGED");
        }
        return DiningPollInput.visibleTask(DiningPollInput.taskInventory(), screen.displayId, screen.userId,
                PhoneYelpSearchRoute.PACKAGE).getInt("taskId");
    }

    private static String current(JSONObject call) throws Exception {
        try (CleanupWork.Held held = NativeBridge.lock()) {
            JSONObject request = CodexAppServer.currentRequest;
            String thread = call.getString("threadId"), turn = call.getString("turnId");
            String task = request == null ? "" : request.optString("id");
            if (Thread.currentThread().isInterrupted() || !task.matches("[0-9]{13,17}")
                    || !thread.equals(CodexAppServer.activeThread) || !turn.equals(CodexAppServer.activeTurn)
                    || !NativeBridge.phoneTurnActive(call)
                    || new File(new File(TaskBroker.TASKS, task), "cancel").exists()) {
                throw new IOException("DINING_PHONE_TARGET_CHANGED");
            }
            if (!"full".equals(NativeBridge.phonePermissions.getOrDefault(thread, "full"))
                    || !"full".equals(request.optString("permissionMode", "full"))) {
                throw new IOException("DINING_PHONE_PERMISSION_DENIED");
            }
            return task;
        }
    }
}

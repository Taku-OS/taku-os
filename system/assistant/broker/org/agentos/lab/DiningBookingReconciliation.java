package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.json.JSONArray;
import org.json.JSONObject;

/** Recovers a native OpenTable receipt after the exact booking task ends. */
final class DiningBookingReconciliation {
    private static final String PACKAGE = DiningBookingInput.PACKAGE;
    // Leave room in Assistant's 90 s recovery RPC for teardown and the bounded
    // command runner's admission and forced termination waits.
    static final long WORK_LIMIT_MS = 50_000;
    static final long CLEANUP_LIMIT_MS = 8_000;
    static final long STEP_LIMIT_MS = 7_000;
    private static final String TIMEOUT = "BOOKING_RECOVERY_TIMEOUT";

    private DiningBookingReconciliation() {}

    record Target(String screenKey, String generation, String turnId, int taskId, int displayId, int userId) {
        boolean foreground() { return displayId == 0; }

        boolean matchesLease(JSONObject descriptor) {
            return descriptor.optBoolean("admitted") && !descriptor.optBoolean("stopping")
                    && screenKey.equals(descriptor.opt("screenKey"))
                    && generation.equals(descriptor.opt("generation"))
                    && displayId == descriptor.optInt("displayId", -1) && userId == descriptor.optInt("userId", -1);
        }

        JSONObject callback(JSONObject input, String task) throws Exception {
            JSONObject result = new JSONObject(input.toString());
            result.remove("binding");
            return result.put("requestId", task).put("turnId", turnId)
                    .put("screenKey", screenKey).put("generation", generation)
                    .put("displayId", displayId).put("userId", userId).put("taskId", taskId)
                    .put("packageName", PACKAGE).put("legacy", false)
                    .put("readOnlyBooking", true).put("readOnlyForeground", foreground());
        }
    }

    static Target original(JSONObject binding) throws IOException {
        if (binding == null) return null;
        if (binding.length() != 6) throw error("BOOKING_RECONCILE_INVALID_BINDING");
        return new Target(text(binding, "screenKey", "task-[a-f0-9]{20}"),
                text(binding, "generation", "[a-f0-9-]{36}"), text(binding, "turnId", "[a-zA-Z0-9_-]{1,160}"),
                number(binding, "taskId", 0), number(binding, "displayId", 1), number(binding, "userId", 0));
    }

    private static String text(JSONObject value, String field, String pattern) throws IOException {
        if (!(value.opt(field) instanceof String text) || !text.matches(pattern))
            throw error("BOOKING_RECONCILE_INVALID_BINDING");
        return text;
    }

    private static int number(JSONObject value, String field, int minimum) throws IOException {
        if (!(value.opt(field) instanceof Integer number) || number < minimum)
            throw error("BOOKING_RECONCILE_INVALID_BINDING");
        return number;
    }

    static Target foreground(JSONArray inventory, int userId) throws Exception {
        JSONObject top = null;
        int visibleOpenTable = 0;
        for (int i = 0; i < inventory.length(); i++) {
            JSONObject task = inventory.getJSONObject(i);
            if (task.getInt("displayId") != 0 || task.getInt("userId") != userId
                    || !Boolean.TRUE.equals(task.opt("visible"))) continue;
            if (top == null) top = task;
            if (PACKAGE.equals(task.opt("packageName")) || PACKAGE.equals(task.opt("topPackage")))
                visibleOpenTable++;
        }
        if (top == null || visibleOpenTable != 1 || !PACKAGE.equals(top.opt("packageName"))
                || !PACKAGE.equals(top.opt("topPackage")) || top.getInt("taskId") < 0)
            throw error("BOOKING_RECEIPT_NOT_VISIBLE");
        return new Target("", "", "", top.getInt("taskId"), 0, userId);
    }

    static JSONObject control(JSONObject input, DiningBookingInput.Request request) throws Exception {
        if (!DiningBookingInput.RECOVER.equals(input.optString("action")))
            return control(input, request, 0);
        long deadline = deadlineAfter(WORK_LIMIT_MS);
        try (CleanupWork waits = boundedWaits(deadline)) {
            return control(input, request, deadline);
        } catch (TimeoutException expired) {
            throw new IOException(TIMEOUT, expired);
        } catch (CleanupWork.WaitFailed failed) {
            if (failed.getCause() instanceof TimeoutException) throw new IOException(TIMEOUT, failed);
            throw failed;
        }
    }

    private static JSONObject control(JSONObject input, DiningBookingInput.Request request, long deadline)
            throws Exception {
        Target original = original(input.optJSONObject("binding"));
        File directory = new File(TaskBroker.TASKS, request.task());
        requireEnded(directory);
        JSONObject saved = new JSONObject(TaskBroker.read(new File(directory, "request.json")));
        DiningBookingInput.requireBooking(request, saved, saved.optString("conversationId"));
        requireIdle(request.thread());

        int user = PhoneAppCatalog.currentUser();
        WorkspacePolicy.requireAppAllowed(PACKAGE);
        if (DiningBookingInput.RECOVER.equals(input.optString("action"))) {
            if (!"full".equals(saved.optString("permissionMode", "full"))) {
                throw error("BOOKING_PERMISSION_DENIED");
            }
            return recover(input, request, directory, user, deadline);
        }
        JSONArray tasks = DiningPollInput.taskInventory();
        DedicatedScreens registry = DedicatedScreensOnDevice.shared();
        if (original != null && original.userId() == user
                && original.matchesLease(registry.describe(request.thread())) && visibleOriginal(original, tasks)) {
            return registry.withScreen(request.thread(), DedicatedScreens.Use.LOOK_HELD, PACKAGE, screen -> {
                if (!original.screenKey().equals(screen.screenKey) || !original.generation().equals(screen.generation)
                        || original.displayId() != screen.displayId || original.userId() != screen.userId)
                    throw error("BOOKING_RECEIPT_TARGET_CHANGED");
                PhoneExecutionScreens.Lease lease = registry.exact(request.thread(), screen.screenKey, screen.generation);
                return read(input, request, directory, original, registry, lease);
            });
        }
        return read(input, request, directory, foreground(tasks, user), null, null);
    }

    private static JSONObject recover(JSONObject input, DiningBookingInput.Request request, File directory,
            int user, long deadline) throws Exception {
        var automation = PhoneTextInput.AUTOMATION_LOCK;
        if (!automation.tryLock(Math.min(3_000, remainingMillis(deadline)), TimeUnit.MILLISECONDS))
            throw error("BOOKING_RECEIPT_BUSY");
        try {
            DiningBookingRecoveryScreen.Guard guard = () -> {
                remainingMillis(deadline);
                requireIdle(request.thread());
                requireEnded(directory);
                try (CleanupWork.Held held = NativeBridge.lock()) {
                    if (!"full".equals(NativeBridge.phonePermissions.getOrDefault(request.thread(), "full"))) {
                        throw error("BOOKING_PERMISSION_DENIED");
                    }
                }
                DiningBookingRecoveryScreen.requireAvailable(user);
            };
            guard.verify();
            DiningPollInput.requireAutomationAvailable();
            try (DiningBookingRecoveryScreen screen = DiningBookingRecoveryScreen.open(user)) {
                Target target = screen.launch(guard);
                guard.verify();
                screen.verify(target);
                JSONObject result = DiningPollInput.nativeCall(
                        target.callback(input, request.task()).put("recoveryScreen", true), deadline);
                guard.verify();
                screen.verify(target);
                if (result.optBoolean("cancelled")) throw error("BOOKING_RECEIPT_TARGET_CHANGED");
                return result;
            }
        } finally {
            automation.unlock();
        }
    }

    static long deadlineAfter(long millis) {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
    }

    static long remainingMillis(long deadline) throws TimeoutException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new TimeoutException(TIMEOUT);
        return Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining));
    }

    static CleanupWork boundedWaits(long deadline) {
        return new CleanupWork(() -> {
            try {
                return Math.min(STEP_LIMIT_MS, remainingMillis(deadline));
            } catch (TimeoutException expired) {
                throw new CleanupWork.WaitFailed(expired);
            }
        });
    }

    private static boolean visibleOriginal(Target original, JSONArray tasks) throws Exception {
        try {
            return DiningPollInput.visibleTask(tasks, original.displayId(), original.userId(), PACKAGE)
                    .getInt("taskId") == original.taskId();
        } catch (IOException unavailable) {
            return false;
        }
    }

    private static JSONObject read(JSONObject input, DiningBookingInput.Request request, File directory, Target target,
            DedicatedScreens registry, PhoneExecutionScreens.Lease lease) throws Exception {
        var automation = PhoneTextInput.AUTOMATION_LOCK;
        if (!automation.tryLock(3, TimeUnit.SECONDS)) throw error("BOOKING_RECEIPT_BUSY");
        try {
            DiningPollInput.requireAutomationAvailable();
            verify(request, directory, target, registry, lease);
            JSONObject result = DiningPollInput.nativeCall(target.callback(input, request.task()));
            verify(request, directory, target, registry, lease);
            if (result.optBoolean("cancelled")) throw error("BOOKING_RECEIPT_TARGET_CHANGED");
            return result;
        } finally {
            automation.unlock();
        }
    }

    private static void verify(DiningBookingInput.Request request, File directory, Target target,
            DedicatedScreens registry, PhoneExecutionScreens.Lease lease) throws Exception {
        requireIdle(request.thread());
        requireEnded(directory);
        if (PhoneAppCatalog.currentUser() != target.userId()) throw error("ANDROID_USER_CHANGED");
        WorkspacePolicy.requireAppAllowed(PACKAGE);
        JSONArray tasks = DiningPollInput.taskInventory();
        if (target.foreground()) {
            if (!target.equals(foreground(tasks, target.userId()))) throw error("BOOKING_RECEIPT_TARGET_CHANGED");
        } else {
            registry.validate(lease);
            if (registry.exact(request.thread(), target.screenKey(), target.generation()) != lease
                    || !target.matchesLease(registry.describe(request.thread())) || !visibleOriginal(target, tasks))
                throw error("BOOKING_RECEIPT_TARGET_CHANGED");
        }
        PhoneGestures.requireIdle();
    }

    private static void requireEnded(File directory) throws IOException {
        if (!new File(directory, "done").isFile()) throw error("BOOKING_RECONCILE_TASK_NOT_ENDED");
    }

    private static void requireIdle(String thread) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        try (CleanupWork.Held held = NativeBridge.lock()) {
            if (SessionRemovalRuntime.pending(thread) || CodexAppServer.currentRequest != null
                    || !CodexAppServer.activeThread.isEmpty() || !CodexAppServer.activeTurn.isEmpty()
                    || !NativeBridge.phoneWorkers.isEmpty()) throw error("BOOKING_RECEIPT_BUSY");
            for (JSONObject state : NativeBridge.state.values()) {
                String active = state.optString("activeTurnId");
                if (!active.isEmpty() && !active.equals(state.optString("phoneStoppedTurnId")))
                    throw error("BOOKING_RECEIPT_BUSY");
            }
        }
    }

    private static IOException error(String code) { return new IOException(code); }
}

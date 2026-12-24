package org.agentos.lab;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.agentos.assistant.DiningWatchFixture;
import org.json.JSONArray;
import org.json.JSONObject;

public final class DiningBrokerTest {
    private static final String WHATSAPP = "com.whatsapp";
    private static final String INTENT = "11111111-1111-4111-8111-111111111111";
    private static final String THREAD = "22222222-2222-4222-8222-222222222222";

    @FunctionalInterface interface Operation { void run() throws Exception; }

    private static void check(boolean holds, String detail) {
        if (!holds) throw new AssertionError(detail);
    }

    private static void rejects(String code, Operation operation) throws Exception {
        try {
            operation.run();
            throw new AssertionError("expected " + code);
        } catch (IOException expected) {
            check(code.equals(expected.getMessage()), "wrong error: " + expected.getMessage());
        }
    }

    private static JSONObject appTask(int id, int user, int display, String pkg) throws Exception {
        return new JSONObject().put("taskId", id).put("userId", user).put("displayId", display)
                .put("packageName", pkg).put("topPackage", pkg).put("visible", true);
    }

    private static void pollRequestUsesConfirmedTaskOnly() throws Exception {
        JSONObject input = new JSONObject().put("op", "diningPollInput").put("action", "bind")
                .put("intentId", INTENT);
        DiningPollInput.Request request = DiningPollInput.request(input);
        JSONObject confirmedTask = new JSONObject().put("pollSendIntentId", INTENT);
        DiningPollInput.requireIntent(request, confirmedTask, THREAD);
        rejects("DINING_POLL_EXECUTION_OWNER_CHANGED",
                () -> DiningPollInput.requireIntent(request, new JSONObject(), THREAD));
        rejects("DINING_POLL_EXECUTION_OWNER_CHANGED",
                () -> DiningPollInput.requireIntent(request, confirmedTask, ""));
        DiningPollInput.Request explicitlyScoped = DiningPollInput.request(input.put("executionThreadId", THREAD));
        rejects("DINING_POLL_EXECUTION_OWNER_CHANGED",
                () -> DiningPollInput.requireIntent(explicitlyScoped, confirmedTask, INTENT));
        rejects("DINING_POLL_INPUT_INVALID",
                () -> DiningPollInput.request(new JSONObject(input.toString()).put("taskId", 8)));
        rejects("DINING_POLL_INPUT_INVALID",
                () -> DiningPollInput.request(new JSONObject(input.toString()).put("action", "observe")));
    }

    private static void acceptsOnlyExactVisibleWhatsAppTask() throws Exception {
        JSONObject correct = appTask(51, 1, 6, WHATSAPP);
        JSONArray tasks = new JSONArray().put(correct);
        check(DiningPollInput.visibleTask(tasks, 6, 1).getInt("taskId") == 51, "only visible held task qualifies");
        rejects("DINING_POLL_SCREEN_UNAVAILABLE", () -> DiningPollInput.visibleTask(tasks, 0, 1));
        rejects("DINING_POLL_SCREEN_UNAVAILABLE", () -> DiningPollInput.visibleTask(tasks, 6, 7));
        rejects("DINING_POLL_SCREEN_UNAVAILABLE", () -> DiningPollInput.visibleTask(
                new JSONArray().put(appTask(49, 1, 6, "com.example.other")).put(correct), 6, 1));
        rejects("DINING_POLL_SCREEN_UNAVAILABLE", () -> DiningPollInput.visibleTask(
                new JSONArray().put(correct).put(appTask(52, 1, 6, WHATSAPP)), 6, 1));
        rejects("DINING_POLL_SCREEN_UNAVAILABLE", () -> DiningPollInput.visibleTask(
                new JSONArray().put(appTask(51, 1, 6, WHATSAPP).put("visible", false)), 6, 1));
    }

    private static void yelpUriEncodesExactUntrustedFields() throws Exception {
        JSONObject query = new JSONObject().put("query", "Tacos & noodles").put("location", "New York, NY");
        check(PhoneYelpSearchRoute.uri(query).equals(
                "https://www.yelp.com/search?find_desc=Tacos%20%26%20noodles&find_loc=New%20York%2C%20NY"),
                "fixed destination with both inputs encoded");
        rejects("YELP_SEARCH_ARGUMENTS_INVALID",
                () -> PhoneYelpSearchRoute.uri(new JSONObject(query.toString()).put("packageName", "com.other")));
        rejects("YELP_SEARCH_ARGUMENTS_INVALID",
                () -> PhoneYelpSearchRoute.uri(new JSONObject(query.toString()).put("location", "Paris\nFrance")));
    }

    private static void cleanupEvidenceBelongsToTheCurrentOperation() throws Exception {
        Path receipt = Files.createTempFile("dining-broker-cleanup-", ".json");
        try {
            JSONObject wrongToken = new JSONObject().put("operationToken", THREAD).put("cleanupConfirmed", true);
            Files.writeString(receipt, wrongToken.toString());
            check(!DiningPollInput.cleanupConfirmed(receipt.toFile(), INTENT), "another operation cannot release the input fence");

            JSONObject current = new JSONObject().put("operationToken", INTENT).put("cleanupConfirmed", true);
            Files.writeString(receipt, current.toString());
            check(DiningPollInput.cleanupConfirmed(receipt.toFile(), INTENT), "the matching cleanup confirms release");
            check(DiningPollInput.parseReply("Result: Bundle[{result=" + current + "}]")
                    .getString("operationToken").equals(INTENT), "only the CLI envelope is decoded");
            rejects("DINING_POLL_NATIVE_REPLY_INVALID", () -> DiningPollInput.parseReply(
                    "Result: Bundle[{result=" + current + " trailing bytes}]"));
        } finally {
            Files.deleteIfExists(receipt);
        }
    }

    private static void operationFenceNeedsAReleasedLock() throws Exception {
        Path lockPath = Files.createTempFile("dining-broker-fence-", ".lock");
        try {
            try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.WRITE);
                    FileLock lock = channel.lock()) {
                check(!DiningPollInput.operationUnlocked(lockPath.toFile()), "live input keeps the file lock");
            }
            check(DiningPollInput.operationUnlocked(lockPath.toFile()), "released input admits a cleanup probe");
        } finally {
            Files.deleteIfExists(lockPath);
        }
        check(!DiningPollInput.operationUnlocked(lockPath.toFile()), "missing lock file does not prove cleanup");
    }

    private static void unconfirmedCleanupOnlyExposesTheExactSentReceipt() throws Exception {
        JSONObject argument = new JSONObject().put("action", "inspect").put("intentId", INTENT);
        JSONObject sent = new JSONObject().put("intentId", INTENT).put("status", "sent")
                .put("sent", true).put("anchor", "message-anchor");
        JSONObject envelope = new JSONObject().put("ok", true).put("operationToken", THREAD)
                .put("result", sent);
        JSONObject result = DiningPollInput.nativeResult(envelope, argument, THREAD, false);
        check(result.optBoolean("sent") && Boolean.FALSE.equals(result.opt("cleanupConfirmed")),
                "a durable sent outcome is distinguishable from its unconfirmed cleanup");
        rejects("DINING_POLL_CLEANUP_UNVERIFIED",
                () -> DiningPollInput.nativeResult(envelope, argument, INTENT, false));
        argument.put("intentId", THREAD);
        rejects("DINING_POLL_CLEANUP_UNVERIFIED",
                () -> DiningPollInput.nativeResult(envelope, argument, THREAD, false));
        argument.put("intentId", INTENT).put("action", "bind");
        rejects("DINING_POLL_CLEANUP_UNVERIFIED",
                () -> DiningPollInput.nativeResult(envelope, argument, THREAD, false));
        argument.put("action", "send");
        sent.put("status", "unknown").put("sent", false).remove("anchor");
        rejects("DINING_POLL_CLEANUP_UNVERIFIED",
                () -> DiningPollInput.nativeResult(envelope, argument, THREAD, false));
    }

    private static void passiveObservationNeverAdoptsAnotherVisibleTaskForInput() throws Exception {
        JSONObject binding = new JSONObject().put("screenKey", "task-" + "a".repeat(20))
                .put("generation", INTENT).put("turnId", "original-turn")
                .put("taskId", 51).put("displayId", 6).put("userId", 1);
        JSONObject input = new JSONObject().put("op", "diningPollInput").put("action", "observe")
                .put("intentId", INTENT).put("executionThreadId", THREAD).put("binding", binding);
        DiningPollObservationInput.Binding original = DiningPollObservationInput.decode(input);
        check(DiningPollObservationInput.foregroundTask(original,
                        new JSONArray().put(appTask(51, 1, 0, WHATSAPP))) == 51,
                "original task can be recognized on the foreground display");
        JSONObject foreground = original.callback(51, true);
        check(foreground.getBoolean("readOnlyForeground") && !foreground.has("readOnlyRebound")
                        && foreground.getInt("originalDisplayId") == 6,
                "original task still receives foreground read-only scope");

        JSONArray replacement = new JSONArray().put(appTask(92, 1, 0, WHATSAPP));
        check(DiningPollObservationInput.foregroundTask(original, replacement) == 92,
                "replacement may be proposed only when the old task disappeared");
        JSONObject rebound = original.callback(92, true);
        check(rebound.getBoolean("readOnlyForeground") && rebound.getBoolean("readOnlyRebound")
                        && rebound.getInt("originalTaskId") == 51
                        && "observe".equals(rebound.getString("action")),
                "replacement is strictly passively reidentified by the native poll receipt");
        replacement.put(appTask(51, 1, 6, WHATSAPP).put("visible", false));
        check(DiningPollObservationInput.foregroundTask(original, replacement) == null,
                "even a hidden original dedicated task prevents rebound");
        rejects("DINING_POLL_SCREEN_UNAVAILABLE", () -> DiningPollObservationInput.foregroundTask(original,
                new JSONArray().put(appTask(92, 1, 0, WHATSAPP)).put(appTask(93, 1, 0, WHATSAPP))));
        rejects("DINING_POLL_TARGET_CHANGED", () -> DiningPollObservationInput.foregroundTask(original,
                new JSONArray().put(appTask(51, 5, 0, WHATSAPP)).put(appTask(92, 1, 0, WHATSAPP))));
        rejects("DINING_POLL_OBSERVATION_INVALID", () -> DiningPollObservationInput.decode(
                new JSONObject(input.toString()).put("readOnlyRebound", true)));
        rejects("DINING_POLL_OBSERVATION_INVALID", () -> DiningPollObservationInput.decode(
                new JSONObject(input.toString()).put("binding", new JSONObject(binding.toString()).put("displayId", "6"))));
    }

    private static void bookingEvidenceRequiresTheMatchingConfirmedTask() throws Exception {
        String key = "booking:" + "a".repeat(40), taskId = "1795450000001";
        JSONObject input = new JSONObject().put("op", "diningPollInput").put("action", "booking-begin-submit")
                .put("watchId", DiningWatchFixture.watchId(INTENT)).put("intentId", INTENT).put("bookingKey", key)
                .put("bookingTaskId", taskId).put("executionThreadId", THREAD);
        DiningBookingInput.Request request = DiningBookingInput.request(input);
        JSONObject confirmed = new JSONObject().put("id", taskId).put("diningBookingKey", key);
        DiningBookingInput.requireBooking(request, confirmed, THREAD);
        rejects("BOOKING_EXECUTION_CHANGED", () -> DiningBookingInput.requireBooking(request, confirmed, INTENT));
        rejects("BOOKING_EXECUTION_CHANGED", () -> DiningBookingInput.requireBooking(request,
                new JSONObject().put("id", taskId), THREAD));
        rejects("BOOKING_EXECUTION_CHANGED", () -> DiningBookingInput.requireBooking(request,
                new JSONObject(confirmed.toString()).put("id", "1795450000002"), THREAD));
        rejects("BOOKING_RECEIPT_INVALID_ARGUMENT", () -> DiningBookingInput.request(
                new JSONObject(input.toString()).put("operationToken", INTENT)));
        rejects("BOOKING_RECEIPT_INVALID_ARGUMENT", () -> DiningBookingInput.request(
                new JSONObject(input.toString()).put("bookingTaskId", 1795450000001L)));
        JSONArray screen = new JSONArray().put(appTask(81, 1, 6, "com.opentable"));
        check(DiningPollInput.visibleTask(screen, 6, 1, "com.opentable").getInt("taskId") == 81,
                "receipt reads use the real visible OpenTable task");
        rejects("DINING_POLL_SCREEN_UNAVAILABLE",
                () -> DiningPollInput.visibleTask(screen, 6, 1, WHATSAPP));
    }

    private static void bookingInputStaysScopedAfterDispatch() throws Exception {
        String key = "booking:" + "a".repeat(40), taskId = "1795450000001";
        JSONObject call = new JSONObject().put("threadId", THREAD).put("turnId", "booking-turn");
        JSONObject active = new JSONObject().put("id", taskId).put("diningBookingKey", key);
        DiningBookingInput.Request captured = DiningBookingInput.scope(call, active, THREAD);
        check(captured != null && key.equals(captured.bookingKey()), "the marked task is captured when dispatch starts");
        check(DiningBookingInput.scope(call, active, INTENT) == null, "different active threads keep their normal tool behavior");
        check(DiningBookingInput.scope(call, new JSONObject().put("id", taskId), THREAD) == null,
                "ordinary tasks keep their normal tool behavior");
        DiningBookingInput.Turns turns = new DiningBookingInput.Turns();
        turns.started(THREAD, "booking-turn", active, THREAD);
        check(captured.equals(turns.scope(call, null, "")),
                "a late tool stays guarded if the locally active record was cleared before native completion");
        check(turns.scope(new JSONObject(call.toString()).put("turnId", "subsequent-turn"), null, "") == null,
                "unrelated later turns do not inherit the booking guard");
        active.remove("diningBookingKey");
        rejects("BOOKING_EXECUTION_CHANGED", () -> DiningBookingInput.requireBooking(captured, active, THREAD));
        for (String tool : new String[]{"tap", "touch", "swipe", "type_text"}) {
            check(DiningBookingInput.guards(tool, new JSONObject()), "every generic mutation is guarded: " + tool);
        }
        check(!DiningBookingInput.guards("touch", new JSONObject().put("phase", "CANCEL")),
                "cancel can safely release an existing pointer without applying input");
        rejects("BOOKING_UNSAFE_INPUT", () -> DiningBookingInput.safeInput("touch",
                new JSONObject().put("phase", "UP").put("x", 2).put("y", 7)));
        JSONObject tap = new JSONObject().put("x", 12).put("y", 724);
        check("tap".equals(DiningBookingInput.safeInput("tap", tap).getString("tool")),
                "proved navigation receives a bounded typed tap, not a caller-supplied scope");
        rejects("BOOKING_SAFE_INPUT_INVALID", () -> DiningBookingInput.safeInput("tap",
                new JSONObject().put("x", 720).put("y", 12)));
        rejects("BOOKING_SAFE_INPUT_INVALID", () -> DiningBookingInput.safeInput("tap",
                new JSONObject(tap.toString()).put("packageName", "com.opentable")));
    }

    private static void bookingRecoveryIsReadOnlyAndBoundToVisibleScope() throws Exception {
        String key = "booking:" + "a".repeat(40), taskId = "1795450000001";
        JSONObject base = new JSONObject().put("op", "diningPollInput").put("action", "booking-reconcile")
                .put("watchId", DiningWatchFixture.watchId(INTENT)).put("intentId", INTENT).put("bookingKey", key)
                .put("bookingTaskId", taskId).put("executionThreadId", THREAD);
        JSONObject original = new JSONObject().put("screenKey", "task-" + "a".repeat(20))
                .put("generation", INTENT).put("turnId", "booking-turn")
                .put("taskId", 51).put("displayId", 6).put("userId", 1);
        DiningBookingInput.request(base);
        DiningBookingInput.request(new JSONObject(base.toString()).put("binding", original));
        rejects("BOOKING_RECEIPT_INVALID_ARGUMENT", () -> DiningBookingInput.request(
                new JSONObject(base.toString()).put("action", "booking-begin-submit").put("binding", original)));
        rejects("BOOKING_RECEIPT_INVALID_ARGUMENT", () -> DiningBookingInput.request(
                new JSONObject(base.toString()).put("watchId", "meal:" + "a".repeat(40))));
        rejects("BOOKING_RECEIPT_INVALID_ARGUMENT", () -> DiningBookingInput.request(
                new JSONObject(base.toString()).put("readOnlyBooking", true)));
        DiningBookingReconciliation.Target retained = DiningBookingReconciliation.original(original);
        JSONObject identity = new JSONObject(original.toString()).put("admitted", true);
        check(retained.matchesLease(identity), "retained display matches the original generation and Android user");
        check(!retained.matchesLease(identity.put("generation", THREAD)), "a replacement lease cannot recover the old screen");
        JSONObject callback = retained.callback(new JSONObject(base.toString()).put("binding", original), taskId);
        check(callback.getBoolean("readOnlyBooking") && !callback.getBoolean("readOnlyForeground")
                        && !callback.has("binding") && callback.getInt("taskId") == 51,
                "retained validation grants only a read-only callback to the exact original task");
        JSONArray visible = new JSONArray().put(appTask(91, 1, 0, "com.opentable"));
        DiningBookingReconciliation.Target foreground = DiningBookingReconciliation.foreground(visible, 1);
        callback = foreground.callback(base, taskId);
        check(callback.getBoolean("readOnlyBooking") && callback.getBoolean("readOnlyForeground")
                        && callback.getInt("displayId") == 0 && callback.getString("screenKey").isEmpty(),
                "user-opened receipt read cannot inherit the booking display's input lease");
        rejects("BOOKING_RECEIPT_NOT_VISIBLE", () -> DiningBookingReconciliation.foreground(visible, 7));
        rejects("BOOKING_RECEIPT_NOT_VISIBLE", () -> DiningBookingReconciliation.foreground(
                new JSONArray().put(appTask(92, 1, 0, WHATSAPP)).put(appTask(91, 1, 0, "com.opentable")), 1));
        rejects("BOOKING_RECEIPT_NOT_VISIBLE", () -> DiningBookingReconciliation.foreground(
                new JSONArray().put(appTask(91, 1, 0, "com.opentable").put("visible", false)), 1));
    }

    private static void bookingLookupRequiresItsOwnReadOnlyBackgroundTask() throws Exception {
        JSONObject input = new JSONObject().put("op", "diningPollInput").put("action", "booking-recover")
                .put("watchId", DiningWatchFixture.watchId(INTENT)).put("intentId", INTENT)
                .put("bookingKey", "booking:" + "a".repeat(40))
                .put("bookingTaskId", "1795450000001").put("executionThreadId", THREAD);
        check(DiningBookingInput.handles("booking-recover"), "broker dispatches the dedicated lookup action");
        DiningBookingInput.request(input);
        for (String field : new String[]{"recoveryScreen", "readOnlyBooking", "readOnlyForeground",
                "packageName", "taskId", "binding"}) {
            rejects("BOOKING_RECEIPT_INVALID_ARGUMENT", () -> DiningBookingInput.request(
                    new JSONObject(input.toString()).put(field, new JSONObject())));
        }
        check(!NativeBridge.isCallerAuthorized(10001, input, uid -> true),
                "third-party root-socket grants do not authorize callbacks or booking lookup");
        check(!NativeBridge.isCallerAuthorized(2000, input, uid -> true),
                "shell callers must go through Assistant's public interface");
        String openTable = "com.opentable";
        JSONObject tagged = appTask(81, 0, 9, openTable).put("recoveryOwned", true);
        JSONObject existing = appTask(82, 0, 0, openTable);
        check(DiningBookingRecoveryScreen.ownedTask(new JSONArray().put(existing).put(tagged), 9, 0, true) == 81,
                "lookup sees only the tagged task, leaving foreground OpenTable alone");
        check(DiningBookingRecoveryScreen.ownedTask(new JSONArray().put(existing), 9, 0, true) == -1,
                "no task on the dedicated display is not confirmation");
        rejects("BOOKING_RECEIPT_TARGET_CHANGED", () -> DiningBookingRecoveryScreen.ownedTask(
                new JSONArray().put(tagged).put(appTask(83, 0, 0, openTable).put("recoveryOwned", true)), 9, 0, true));
        rejects("BOOKING_RECOVERY_SCREEN_BUSY", () -> DiningBookingRecoveryScreen.ownedTask(
                new JSONArray().put(tagged).put(appTask(82, 0, 9, openTable)), 9, 0, false));
        rejects("BOOKING_RECOVERY_SCREEN_BUSY", () -> DiningBookingRecoveryScreen.ownedTask(
                new JSONArray().put(new JSONObject(tagged.toString()).put("userId", 10)), 9, 0, true));
        rejects("BOOKING_RECEIPT_TARGET_CHANGED", () -> DiningBookingRecoveryScreen.ownedTask(
                new JSONArray().put(new JSONObject(tagged.toString()).put("topPackage", WHATSAPP)), 9, 0, true));
        JSONObject loading = new JSONObject(tagged.toString()).put("visible", false);
        check(DiningBookingRecoveryScreen.ownedTask(new JSONArray().put(loading), 9, 0, true) == -1,
                "wait until the tagged task actually becomes visible");
        rejects("BOOKING_RECOVERY_SCREEN_BUSY", () -> DiningBookingRecoveryScreen.ownedTask(
                new JSONArray().put(loading).put(appTask(82, 0, 9, WHATSAPP)), 9, 0, true));
    }

    private static final class RecoveryHost implements PhoneExecutionScreens.Host {
        private static final int DISPLAY = 9;
        private final List<JSONObject> inventory = new ArrayList<>();
        private final List<String> stopped = new ArrayList<>();
        private String generation;
        private int starts;

        @Override public JSONObject start(String key) {
            check(generation == null, "old generation must be released before starting another");
            generation = new UUID(0, ++starts).toString();
            return statusRecord(key);
        }

        @Override public JSONObject status(String key) throws IOException {
            if (generation == null) throw new IOException("phone-display: No live host in this slot");
            return statusRecord(key);
        }

        private JSONObject statusRecord(String key) {
            check(DiningBookingRecoveryScreen.KEY.equals(key), "only resolve the recovery slot");
            return new JSONObject().put("screenKey", key).put("generation", generation)
                    .put("displayId", DISPLAY);
        }

        @Override public String removalState(String key, String expected) {
            check(DiningBookingRecoveryScreen.KEY.equals(key), "only inspect the recovery slot");
            if (generation == null) return "gone";
            return generation.equals(expected) ? "current" : "replaced";
        }

        @Override public void stop(String key, String expected) {
            check(DiningBookingRecoveryScreen.KEY.equals(key) && expected.equals(generation),
                    "only release the exact owned recovery generation");
            check(CleanupWork.active() && CleanupWork.timeout() > 0,
                    "teardown receives a fresh cleanup budget even when lookup has expired");
            stopped.add(expected);
            // Model Android removing only the contents of the closed virtual display.
            inventory.removeIf(task -> task.optInt("displayId") == DISPLAY);
            generation = null;
        }
    }

    private static void bookingRecoveryReleasesCollidedScreenAndPreservesOtherDisplays()
            throws Exception {
        var host = new RecoveryHost();
        JSONObject foreground = appTask(87, 0, 0, "com.opentable");
        JSONObject unrelated = appTask(88, 0, 7, WHATSAPP);
        host.inventory.addAll(List.of(foreground, unrelated));
        var reading = DiningBookingRecoveryScreen.open(host, 0);
        try (var expired = DiningBookingReconciliation.boundedWaits(System.nanoTime() - 1); reading) {
            host.inventory.add(appTask(89, 0, RecoveryHost.DISPLAY, "com.android.chrome"));
            rejects("BOOKING_RECOVERY_SCREEN_BUSY", () -> DiningBookingRecoveryScreen.ownedTask(
                    new JSONArray(host.inventory), RecoveryHost.DISPLAY, 0, true));
        }
        check(host.stopped.size() == 1 && host.inventory.equals(List.of(foreground, unrelated)),
                "an unexpected task blocks reading but cleanup releases only the recovery display");

        var interrupted = DiningBookingRecoveryScreen.open(host, 0);
        String stranded = host.generation;
        host.inventory.add(appTask(90, 0, RecoveryHost.DISPLAY, "com.android.chrome"));
        try (var next = DiningBookingRecoveryScreen.open(host, 0)) {
            check(host.stopped.size() == 2 && host.stopped.get(1).equals(stranded)
                            && host.inventory.equals(List.of(foreground, unrelated)),
                    "a retry reclaims the previous collided generation before reading");
            String replacement = host.generation;
            interrupted.close();
            check(replacement.equals(host.generation) && host.stopped.size() == 2,
                    "stale cleanup leaves the new generation alone even when Android reuses the display ID");
        }
        check(host.stopped.size() == 3 && host.inventory.equals(List.of(foreground, unrelated)),
                "both successful and failed recovery runs preserve other displays");
    }

    private static void bookingRecoveryBudgetBoundsCallbackAndLeavesTimeForCleanup() throws Exception {
        long started = System.nanoTime();
        long shortDeadline = started + TimeUnit.SECONDS.toNanos(2);
        check(DiningPollInput.callbackDeadline(started, shortDeadline) == shortDeadline,
                "slow startup leaves the callback only the remaining recovery budget");
        check(DiningPollInput.callbackDeadline(started, Long.MAX_VALUE) - started == TimeUnit.SECONDS.toNanos(35),
                "ordinary poll IPC keeps its existing timeout");
        try (var waits = DiningBookingReconciliation.boundedWaits(
                DiningBookingReconciliation.deadlineAfter(DiningBookingReconciliation.WORK_LIMIT_MS))) {
            check(CleanupWork.timeout() == DiningBookingReconciliation.STEP_LIMIT_MS,
                    "no single command or lock receives the full recovery budget");
        }
        try {
            DiningPollInput.nativeCall(new JSONObject(), started - 1);
            throw new AssertionError("an expired recovery budget must never start a native callback");
        } catch (TimeoutException expected) {
            check("BOOKING_RECOVERY_TIMEOUT".equals(expected.getMessage()), "the timeout is diagnosed");
        }
        check(DiningBookingReconciliation.WORK_LIMIT_MS + DiningBookingReconciliation.CLEANUP_LIMIT_MS
                + 4 * DiningBookingReconciliation.STEP_LIMIT_MS < 90_000,
                "command admission and forced termination grace stay below the client socket timeout");
    }

    private static void uberEvidenceRequiresNativeRideDispatch() throws Exception {
        JSONObject nativeDispatch = new JSONObject().put("diningRideKey", INTENT).put("composerRequestId", INTENT);
        check(PhoneRideReview.authorizedRideRequest(nativeDispatch), "native ride task carries the exact dispatch key");
        check(!PhoneRideReview.authorizedRideRequest(new JSONObject().put("composerRequestId", INTENT)),
                "an ordinary composer request cannot inspect or hand off a ride");
        check(!PhoneRideReview.authorizedRideRequest(new JSONObject(nativeDispatch.toString()).put("composerRequestId", THREAD)),
                "another task cannot reuse the ride authorization");
        check(!PhoneRideReview.authorizedRideRequest(new JSONObject().put("diningRideKey", "invalid")
                .put("composerRequestId", "invalid")), "a malformed dispatch key grants no ride access");
    }

    private static void rideCalendarObservationUsesBrokerForegroundScope() throws Exception {
        JSONObject meal = new JSONObject().put("restaurant", "Allora Fifth Ave").put("start", 1795450000000L);
        JSONObject input = new JSONObject()
                .put("op", "diningPollInput")
                .put("action", DiningRideCalendarObservation.ACTION)
                .put("taskId", 77)
                .put("eventId", 42L)
                .put("exactEvent", true)
                .put("clock24", true)
                .put("meal", meal);
        check(DiningRideCalendarObservation.handles(DiningRideCalendarObservation.ACTION),
                "broker routes ride calendar observation");
        DiningRideCalendarObservation.Request parsed = DiningRideCalendarObservation.decode(input);
        check(parsed.taskId() == 77 && parsed.eventId() == 42L && parsed.exactEvent() && parsed.clock24(),
                "valid calendar observation decodes exact fields");
        JSONObject callback = DiningRideCalendarObservation.callback(parsed, 0);
        check(callback.getBoolean("readOnlyForeground")
                        && callback.getInt("displayId") == 0
                        && DiningRideCalendarObservation.PACKAGE.equals(callback.getString("packageName"))
                        && callback.getInt("taskId") == 77,
                "calendar callback stays strictly read-only on display 0");
        rejects("DINING_RIDE_CALENDAR_OBSERVATION_INVALID", () -> DiningRideCalendarObservation.decode(
                new JSONObject(input.toString()).put("extra", true)));
        rejects("DINING_RIDE_CALENDAR_OBSERVATION_INVALID", () -> DiningRideCalendarObservation.decode(
                new JSONObject(input.toString()).put("taskId", 0)));
        rejects("DINING_RIDE_CALENDAR_OBSERVATION_INVALID", () -> DiningRideCalendarObservation.decode(
                new JSONObject(input.toString()).put("meal", new JSONObject())));
        JSONArray calendarVisible = new JSONArray().put(appTask(77, 0, 0, DiningRideCalendarObservation.PACKAGE));
        check(DiningRideCalendarObservation.foregroundTask(calendarVisible, 0, 77) == 77,
                "exact visible foreground Calendar task qualifies");
        rejects("DINING_RIDE_CALENDAR_NOT_VISIBLE",
                () -> DiningRideCalendarObservation.foregroundTask(calendarVisible, 0, 78));
        rejects("DINING_RIDE_CALENDAR_NOT_VISIBLE",
                () -> DiningRideCalendarObservation.foregroundTask(calendarVisible, 10, 77));
        rejects("DINING_RIDE_CALENDAR_NOT_VISIBLE",
                () -> DiningRideCalendarObservation.foregroundTask(
                        new JSONArray()
                                .put(appTask(80, 0, 0, WHATSAPP))
                                .put(appTask(77, 0, 0, DiningRideCalendarObservation.PACKAGE)),
                        0, 77));
        rejects("DINING_RIDE_CALENDAR_NOT_VISIBLE",
                () -> DiningRideCalendarObservation.foregroundTask(
                        new JSONArray().put(appTask(77, 0, 0, DiningRideCalendarObservation.PACKAGE).put("visible", false)),
                        0, 77));
    }

    private static void slackDispatchUsesTheLocalExtractor() throws Exception {
        JSONObject call = new JSONObject().put("tool", "taku_phone__slack").put("arguments", new JSONObject()
                .put("action", "extract_signals").put("messages",
                        new JSONArray().put(new JSONObject().put("text", "Please review by Friday"))));
        JSONObject reply = PhoneNativeTools.bindForDispatch(call, false).run();
        JSONObject result = new JSONObject(reply.getJSONArray("contentItems").getJSONObject(0).getString("text"));
        check(reply.getBoolean("success") && result.getJSONObject("summary").getInt("todos") == 1
                && "supplied_messages_only".equals(result.getString("coverage")) && !result.getBoolean("dispatched"),
                "The production Slack dispatch runs only the local extractor");
        call.getJSONObject("arguments").put("action", "unsupported");
        rejects("SLACK_UNSUPPORTED_ACTION", () -> PhoneNativeTools.bindForDispatch(call, true).run());
    }

    private static void taskMessageCodeKeepsTheSafeFailureCategory() {
        for (TurnFailure failure : TurnFailure.values()) {
            check(failure.name().equals(TaskBroker.messageCode(failure.message)), "The task keeps the broker's precise code");
            check(TaskBroker.messageCode(failure.message + " provider text") == null, "A diagnostic with added text is not trusted");
        }
        check("TURN_FAILED".equals(TaskBroker.messageCode("This turn failed. Please retry.")),
                "The existing generic error still has its own code");
        for (RuntimeStartFailure failure : RuntimeStartFailure.values()) {
            check(failure.name().equals(TaskBroker.messageCode(failure.message)), "A runtime that cannot start keeps its code");
        }
        check("BACKGROUND_FAILED".equals(TaskBroker.messageCode("Background execution failed. Check the results before retrying.")),
                "Any other background failure keeps the generic code");
    }

    private static void rejectsSurf(JSONObject input, String detail) {
        try {
            PhoneSurf.validate(input);
        } catch (Exception expected) {
            check("INVALID_ARGUMENT".equals(expected.getMessage()), detail + ": " + expected.getMessage());
            return;
        }
        throw new AssertionError("FAIL: " + detail);
    }

    /**
     * The scoped Surf model tool carries the provider's tab operations: list filters and pages,
     * groups and cleanup. Mutations are writes (readOnly refuses them, ask asks), and each call goes
     * out with its own allocation's lease, so two allocations list, update and clean up only their own.
     */
    private static void surfToolSessionsAndCleanup() throws Exception {
        for (PhoneSurf.Action write : List.of(PhoneSurf.Action.session_update, PhoneSurf.Action.sessions_deduplicate,
                PhoneSurf.Action.sessions_close_group, PhoneSurf.Action.sessions_close_inactive, PhoneSurf.Action.sessions_close_all,
                PhoneSurf.Action.session_create)) {
            check(write.write && write.scoped, "Surf tab change is a scoped write: " + write);
        }
        check(!PhoneSurf.Action.session_groups.write && PhoneSurf.Action.session_groups.scoped, "Group summary is a scoped read");
        check(!PhoneSurf.Action.sessions_list.write && PhoneSurf.Action.sessions_list.scoped, "Session list is a scoped read");

        JSONObject definition = PhoneSurf.definition();
        JSONObject properties = definition.getJSONObject("inputSchema").getJSONObject("properties");
        List<Object> actions = properties.getJSONObject("action").getJSONArray("enum").toList();
        for (String name : List.of("session_update", "session_groups", "sessions_deduplicate", "sessions_close_group", "sessions_close_inactive"))
            check(actions.contains(name), "The Surf tool offers " + name);
        for (String field : List.of("limit", "offset", "query", "group", "pinnedOnly", "pinned", "includePinned", "olderThanMs"))
            check(properties.has(field), "The Surf tool schema declares " + field);
        check(properties.getJSONObject("limit").getInt("maximum") == 500, "Pages hold at most 500 sessions");
        String description = definition.getString("description");
        check(description.contains("sessions_list(limit?,offset?,query?,group?,pinnedOnly?)")
                && description.contains("session_create(url?,group?,pinned?)") && description.contains("nextOffset"),
                "The tool describes paging and the new fields: " + description);

        PhoneSurf.Request list = PhoneSurf.validate(new JSONObject().put("action", "sessions_list").put("limit", 50)
                .put("offset", 100).put("query", "docs").put("group", " Research ").put("pinnedOnly", false));
        JSONObject listArgs = new JSONObject(list.arguments());
        check(listArgs.getInt("offset") == 100 && listArgs.getInt("limit") == 50 && "Research".equals(listArgs.getString("group"))
                && !listArgs.getBoolean("pinnedOnly"), "List filters and paging pass through: " + listArgs);
        PhoneSurf.validate(new JSONObject().put("action", "session_create").put("url", "https://example.org/").put("group", "Work").put("pinned", true));
        PhoneSurf.validate(new JSONObject().put("action", "session_update").put("sessionId", "s").put("group", JSONObject.NULL));
        PhoneSurf.validate(new JSONObject().put("action", "sessions_close_group").put("group", "Work").put("includePinned", true));
        PhoneSurf.validate(new JSONObject().put("action", "sessions_close_inactive").put("olderThanMs", 604800000L));
        PhoneSurf.validate(new JSONObject().put("action", "sessions_close_all").put("includePinned", false));
        PhoneSurf.validate(new JSONObject().put("action", "sessions_deduplicate"));
        PhoneSurf.validate(new JSONObject().put("action", "session_groups"));

        rejectsSurf(new JSONObject().put("action", "sessions_list").put("limit", 0), "limit below 1");
        rejectsSurf(new JSONObject().put("action", "sessions_list").put("limit", 501), "limit above 500");
        rejectsSurf(new JSONObject().put("action", "sessions_list").put("offset", -1), "negative offset");
        rejectsSurf(new JSONObject().put("action", "sessions_list").put("pinnedOnly", "yes"), "non-boolean flag");
        rejectsSurf(new JSONObject().put("action", "sessions_list").put("group", JSONObject.NULL), "null group outside update");
        rejectsSurf(new JSONObject().put("action", "sessions_list").put("query", "q".repeat(513)), "query too long");
        rejectsSurf(new JSONObject().put("action", "session_create").put("group", "g".repeat(41)), "group too long");
        rejectsSurf(new JSONObject().put("action", "session_create").put("group", "bad\nname"), "control character in group");
        rejectsSurf(new JSONObject().put("action", "session_update").put("sessionId", "s"), "update without a change");
        rejectsSurf(new JSONObject().put("action", "sessions_close_group"), "close group without a group");
        rejectsSurf(new JSONObject().put("action", "sessions_close_inactive").put("olderThanMs", 1.5), "fractional age");
        rejectsSurf(new JSONObject().put("action", "session_groups").put("group", "Work"), "unexpected field");
        rejectsSurf(new JSONObject().put("action", "sessions_close_all").put("sessionId", "s"), "close all takes no session");

        // Two allocations: each call carries its own lease, so Surf scopes list, update and cleanup to it.
        PhoneSurf.Lease first = new PhoneSurf.Lease("thread-a", "turn-a", "screen-a", "g1", "alloc-a", 3, 7, 0);
        PhoneSurf.Lease second = new PhoneSurf.Lease("thread-b", "turn-b", "screen-b", "g1", "alloc-b", 5, 8, 0);
        for (PhoneSurf.Request request : List.of(list,
                PhoneSurf.validate(new JSONObject().put("action", "session_update").put("sessionId", "s").put("pinned", true)),
                PhoneSurf.validate(new JSONObject().put("action", "sessions_close_group").put("group", "Work")))) {
            JSONObject a = PhoneSurf.providerCall(request, first, 0), b = PhoneSurf.providerCall(request, second, 0);
            check("agent/execute".equals(a.getString("method")) && "agent/execute".equals(b.getString("method")),
                    "Scoped Surf calls go through the Broker lease: " + request.action());
            check(request.action().method.equals(a.getJSONObject("args").getString("method"))
                    && new JSONObject(request.arguments()).similar(a.getJSONObject("args").getJSONObject("args")),
                    "The provider receives the validated arguments: " + a);
            check("alloc-a".equals(a.getJSONObject("args").getJSONObject("lease").getString("allocationId"))
                    && "alloc-b".equals(b.getJSONObject("args").getJSONObject("lease").getString("allocationId"))
                    && b.getJSONObject("args").getJSONObject("lease").getInt("displayId") == 8,
                    "Each allocation's call carries its own lease: " + a + " " + b);
        }
    }

    public static void main(String[] args) throws Exception {
        check(PhoneSurf.Action.webapp_inspect.write, "Surf manifest/icon preview requires write permission");
        surfToolSessionsAndCleanup();
        for(PhoneSurf.Action local : List.of(PhoneSurf.Action.settings_read, PhoneSurf.Action.sessions_list,
                PhoneSurf.Action.navigation_history, PhoneSurf.Action.webapps_list, PhoneSurf.Action.webapps_layout)){
            check(!local.write,"Local Surf observation remains a read: "+local);
        }
        taskMessageCodeKeepsTheSafeFailureCategory();
        slackDispatchUsesTheLocalExtractor();
        pollRequestUsesConfirmedTaskOnly();
        acceptsOnlyExactVisibleWhatsAppTask();
        yelpUriEncodesExactUntrustedFields();
        cleanupEvidenceBelongsToTheCurrentOperation();
        operationFenceNeedsAReleasedLock();
        unconfirmedCleanupOnlyExposesTheExactSentReceipt();
        passiveObservationNeverAdoptsAnotherVisibleTaskForInput();
        bookingEvidenceRequiresTheMatchingConfirmedTask();
        bookingInputStaysScopedAfterDispatch();
        bookingRecoveryIsReadOnlyAndBoundToVisibleScope();
        bookingLookupRequiresItsOwnReadOnlyBackgroundTask();
        bookingRecoveryReleasesCollidedScreenAndPreservesOtherDisplays();
        bookingRecoveryBudgetBoundsCallbackAndLeavesTimeForCleanup();
        uberEvidenceRequiresNativeRideDispatch();
        rideCalendarObservationUsesBrokerForegroundScope();
        System.out.println("DiningBrokerTest: Yelp routing, poll ownership and observation, OpenTable binding, Uber dispatch, calendar probe, and cleanup passed");
    }
}

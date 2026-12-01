package org.agentos.assistant;

import static org.agentos.assistant.DiningPollBookingFlow.*;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Returns a terminal task with no checkout evidence to its original poll watcher. */
final class DiningBookingRetry {
    private static final Set<String> TERMINAL = Set.of("completed", "failed");
    private static final List<String> TASK_FENCES =
            List.of("cancel", "dining-opentable-possible-submit", "dining-opentable-armed.json",
                    "dining-opentable-phone.json", "dining-opentable-user-control");
    private static final List<String> WATCH_FENCES =
            List.of("openTableSubmission", "openTableReceiptBinding", "dateProof",
                    "openTableArmed", "openTableFailure", "phoneFallback", "feedCardId");

    private DiningBookingRetry() {}

    static boolean needsProfileCheck(JSONObject watch, State state) {
        if (state.phase() != Phase.WORKING || state.booking() == null
                || state.booking().taskId() == null || state.receipt() != null
                || WATCH_FENCES.stream().anyMatch(watch::has)) return false;
        JSONObject previous = watch.optJSONObject("lastUnsubmittedBooking");
        if (previous == null) return false;
        String previousTask = previous.optString("taskId");
        return previousTask.matches("[0-9]{13,17}")
                && !previousTask.equals(state.booking().taskId())
                && state.meal().sourceThreadId().equals(previous.optString("threadId"))
                && TERMINAL.contains(previous.optString("terminal"));
    }

    static boolean idleRuntime(JSONObject runtime) {
        return Boolean.TRUE.equals(runtime.opt("ready"))
                && (runtime.isNull("activeTurnId") || "".equals(runtime.opt("activeTurnId")))
                && (runtime.isNull("activeTaskId") || "".equals(runtime.opt("activeTaskId")))
                && runtime.optJSONArray("requests") != null
                && runtime.optJSONArray("requests").length() == 0;
    }

    static boolean restore(File tasks, JSONObject watch, Instant now) throws Exception {
        State previous = DiningPollBookingCodec.state(watch.getJSONObject("state"));
        Booking booking = previous.booking();
        if (previous.phase() != Phase.WORKING || booking == null || previous.receipt() != null
                || (watch.has("dispatching") && !Boolean.FALSE.equals(watch.opt("dispatching")))
                || !watch.optBoolean("active", true)
                || !Boolean.TRUE.equals(watch.opt("sendConfirmed"))
                || watch.optString("anchor").isBlank()
                || WATCH_FENCES.stream().anyMatch(watch::has)
                || !previous.meal().hasSchedule()
                || !previous.meal().when().toInstant().isAfter(now)) return false;
        String taskId = booking.taskId();
        if (taskId == null || !taskId.matches("[0-9]{13,17}")
                || !taskId.equals(watch.opt("taskId"))
                || !(watch.opt("bookingRequestId") instanceof String requestId)
                || requestId.isBlank()) return false;
        JSONObject confirmation = watch.optJSONObject("confirmation");
        if (confirmation == null || !"started".equals(confirmation.opt("status"))
                || confirmation.optString("key").isBlank()) return false;

        JSONArray effects = watch.getJSONArray("outbox"), retained = new JSONArray();
        JSONObject start = null;
        for (int i = 0; i < effects.length(); i++) {
            JSONObject effect = effects.getJSONObject(i);
            if (Kind.START_BOOKING.name().equals(effect.opt("kind"))) {
                if (start != null
                        || !booking.key().equals(effect.opt("key"))
                        || !confirmation.getString("key").equals(effect.opt("decisionKey"))
                        || !Boolean.TRUE.equals(effect.opt("done"))) return false;
                start = effect;
            } else retained.put(effect);
        }
        if (start == null) return false;

        JSONObject evidence = evidence(tasks, taskId, requestId, booking);
        if (evidence == null) return false;
        State restored = new State(previous.meal(), Phase.WATCHING, previous.votes(), null, null,
                null, previous.offerSequence(), previous.declined(), null, false, null, false, false);
        JSONObject audit = evidence.put("recoveredAt", now.toEpochMilli()).put("startEffect", start);
        JSONArray attempts = watch.optJSONArray("unsubmittedBookingAudit");
        if (attempts == null) {
            attempts = new JSONArray();
            JSONObject earlier = watch.optJSONObject("lastUnsubmittedBooking");
            if (earlier != null) attempts.put(earlier);
        }
        attempts.put(audit);
        watch.put("lastUnsubmittedBooking", audit)
                .put("unsubmittedBookingAudit", attempts)
                .put("outbox", retained)
                .put("state", DiningPollBookingCodec.state(restored));
        for (String field : List.of("taskId", "bookingRequestId", "dispatching", "confirmation",
                "bookingAddress")) watch.remove(field);
        return true;
    }

    private static JSONObject evidence(File tasks, String id, String requestId, Booking booking) {
        try {
            File directory = new File(tasks.getCanonicalFile(), id);
            if (!Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)
                    || !directory.equals(directory.getCanonicalFile())
                    || !Files.isRegularFile(directory.toPath().resolve("ready"),
                            LinkOption.NOFOLLOW_LINKS)) return null;
            String terminal = record(directory, "done", 32).strip();
            if (!TERMINAL.contains(terminal)) return null;
            JSONObject state = new JSONObject(record(directory, "state.json", 65_536));
            JSONObject task = new JSONObject(record(directory, "request.json", 262_144));
            JSONObject runtime = new JSONObject(record(directory, "runtime-info.json", 16_384));
            String thread = booking.meal().sourceThreadId();
            if (!id.equals(state.opt("id")) || !terminal.equals(state.opt("state"))
                    || !id.equals(task.opt("id")) || !thread.equals(task.opt("conversationId"))
                    || !"Taku dining booking".equals(task.opt("foreground"))
                    || !requestId.equals(task.opt("composerRequestId"))
                    || !booking.key().equals(task.opt("diningBookingKey"))
                    || !id.equals(runtime.opt("taskId")) || !thread.equals(runtime.opt("threadId"))
                    || (runtime.has("conversationId") && !thread.equals(runtime.opt("conversationId")))
                    || !Boolean.TRUE.equals(runtime.opt("turnStarted"))
                    || !(runtime.opt("turnId") instanceof String turnId)
                    || turnId.isBlank() || turnId.length() > 160) return null;
            for (String fence : TASK_FENCES) {
                if (!Files.notExists(directory.toPath().resolve(fence), LinkOption.NOFOLLOW_LINKS))
                    return null;
            }
            return new JSONObject().put("taskId", id).put("requestId", requestId)
                    .put("threadId", thread).put("turnId", turnId).put("terminal", terminal)
                    .put("bookingKey", booking.key());
        } catch (Exception unavailable) {
            return null;
        }
    }

    private static String record(File directory, String name, long max) throws IOException {
        Path path = directory.toPath().resolve(name);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > max)
            throw new IOException("BOOKING_RETRY_NOT_SAFE");
        return Files.readString(path);
    }
}

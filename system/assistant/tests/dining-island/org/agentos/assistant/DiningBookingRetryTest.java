package org.agentos.assistant;

import static org.agentos.assistant.DiningPollBookingFlow.*;
import static org.agentos.assistant.DiningPollIslandTest.check;
import static org.agentos.assistant.DiningPollIslandTest.checks;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.Comparator;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

public final class DiningBookingRetryTest {
    private static final Instant NOW = Instant.parse("2026-11-20T17:00:00Z");
    private static final String TASK = "1700000000000";
    private static final String REQUEST = "booking-request:test";
    private static final Meal MEAL = new Meal("meal:test", "thread:test", "group:test", "Dinner",
            "poll:test", "Where should we eat?", ZonedDateTime.parse(
                    "2026-11-29T19:15-05:00[America/New_York]"), 3,
            List.of(new Restaurant("first", "Harbor Cafe"), new Restaurant("second", "Stone Bistro")));

    private static Votes votes(long sequence) {
        return new Votes(MEAL.groupId(), MEAL.pollId(), MEAL.pollQuestion(),
                List.of("first", "second"), List.of(1, 0), null, true, sequence,
                new Evidence(Source.WHATSAPP_POLL_UI, "observation:" + sequence, NOW));
    }

    private static void reject(Path tasks, JSONObject watch, String reason) throws Exception {
        String original = watch.toString();
        check(!DiningBookingRetry.restore(tasks.toFile(), watch, NOW), reason);
        check(original.equals(watch.toString()), "Rejected recovery changes no watch fields");
    }

    public static void main(String[] args) throws Exception {
        State offered = observe(State.start(MEAL), votes(1), NOW).state();
        String decision = offered.offer().key();
        State accepted = respond(offered, decision, true, NOW).state();
        String booking = accepted.booking().key();
        State working = started(accepted, booking, TASK).state();
        JSONObject ask = new JSONObject().put("kind", "ASK_BOOKING").put("key", decision);
        JSONObject start = new JSONObject().put("kind", "START_BOOKING")
                .put("key", booking).put("decisionKey", decision).put("done", true);
        JSONObject previousAudit = new JSONObject().put("taskId", "1600000000000");
        JSONObject watch = new JSONObject()
                .put("state", DiningPollBookingCodec.state(working))
                .put("taskId", TASK).put("bookingRequestId", REQUEST).put("sendConfirmed", true)
                .put("confirmation", new JSONObject().put("status", "started").put("key", decision))
                .put("anchor", "anchor:test").put("outbox", new JSONArray().put(ask).put(start))
                .put("lastUnsubmittedBooking", previousAudit);
        JSONObject request = new JSONObject().put("id", TASK)
                .put("conversationId", MEAL.sourceThreadId()).put("composerRequestId", REQUEST)
                .put("foreground", "Taku dining booking").put("diningBookingKey", booking);
        JSONObject runtime = new JSONObject().put("taskId", TASK)
                .put("threadId", MEAL.sourceThreadId()).put("turnId", "turn:test").put("turnStarted", true);

        Path tasks = Files.createTempDirectory("taku-dining-retry");
        try {
            Path dir = Files.createDirectory(tasks.resolve(TASK));
            Files.writeString(dir.resolve("ready"), "1");
            reject(tasks, watch, "A ready task without a terminal marker is still in flight");
            Files.writeString(dir.resolve("done"), "completed");
            Files.writeString(dir.resolve("state.json"),
                    new JSONObject().put("id", TASK).put("state", "working").toString());
            Files.writeString(dir.resolve("request.json"), request.toString());
            Files.writeString(dir.resolve("runtime-info.json"), runtime.toString());
            reject(tasks, watch, "A terminal marker must agree with the exact task state");
            Files.writeString(dir.resolve("state.json"),
                    new JSONObject().put("id", TASK).put("state", "completed").toString());
            for (String field : List.of("id", "conversationId", "composerRequestId",
                    "diningBookingKey", "foreground")) {
                Files.writeString(dir.resolve("request.json"),
                        new JSONObject(request.toString()).put(field, "different").toString());
                reject(tasks, watch, "Recovery requires the exact request " + field);
            }
            Files.writeString(dir.resolve("request.json"), request.toString());
            Files.writeString(dir.resolve("runtime-info.json"),
                    new JSONObject(runtime.toString()).put("turnStarted", false).toString());
            reject(tasks, watch, "An unverified runtime turn cannot reopen a booking");
            Files.writeString(dir.resolve("runtime-info.json"), runtime.toString());
            for (String fence : List.of("cancel", "dining-opentable-possible-submit")) {
                Files.writeString(dir.resolve(fence), "1");
                reject(tasks, watch, "A fenced attempt cannot be restored: " + fence);
                Files.delete(dir.resolve(fence));
            }
            for (String field : List.of("openTableSubmission", "dateProof", "openTableReceiptBinding"))
                reject(tasks, new JSONObject(watch.toString()).put(field, new JSONObject()),
                        "Existing checkout or receipt evidence prohibits recovery: " + field);
            reject(tasks, new JSONObject(watch.toString()).put("state",
                            DiningPollBookingCodec.state(submissionUnknown(working, booking).state())),
                    "An uncertain submission outcome cannot reopen the booking");
            reject(tasks, new JSONObject(watch.toString()).put("dispatching", true),
                    "An in-flight task cannot reopen the booking");

            check(DiningBookingRetry.restore(tasks.toFile(), watch, NOW),
                    "A completed attempt without checkout evidence can be recovered");
            State restored = DiningPollBookingCodec.state(watch.getJSONObject("state"));
            check(restored.phase() == Phase.WATCHING && restored.offer() == null && restored.booking() == null
                            && restored.meal().equals(MEAL) && restored.votes().equals(votes(1)),
                    "Recovery preserves poll identity, schedule and votes but does not make an offer yet");
            check("anchor:test".equals(watch.opt("anchor")) && !watch.has("taskId")
                            && !watch.has("bookingRequestId") && !watch.has("confirmation"),
                    "Only active attempt pointers are cleared");
            check(watch.getJSONArray("outbox").toString().equals(new JSONArray().put(ask).toString()),
                    "The consumed start effect is removed and prior effects are preserved");
            check(watch.getJSONArray("unsubmittedBookingAudit").length() == 2
                            && TASK.equals(watch.getJSONObject("lastUnsubmittedBooking").opt("taskId"))
                            && Files.readString(dir.resolve("done")).equals("completed"),
                    "Audit and original task files survive recovery");
            Change fresh = observe(restored, votes(2), NOW);
            check(!fresh.state().offer().key().equals(decision)
                            && fresh.effects().size() == 1 && fresh.effects().get(0).kind() == Kind.ASK_BOOKING,
                    "Fresh votes create a new explicit user decision without dispatching a booking");
            State acceptedRetry = respond(fresh.state(), fresh.state().offer().key(), true, NOW).state();
            State retry = started(acceptedRetry, acceptedRetry.booking().key(), "1700000000001").state();
            check(DiningBookingRetry.needsProfileCheck(watch, retry),
                    "New confirmed retry checks Profile following a verified unsubmitted task");
            check(!DiningBookingRetry.needsProfileCheck(watch, working),
                    "The archived task cannot run the new Profile check");
            check(!DiningBookingRetry.needsProfileCheck(watch, acceptedRetry),
                    "A pending booking has no authorization for Profile navigation");
            JSONObject otherThread = new JSONObject(watch.toString());
            otherThread.getJSONObject("lastUnsubmittedBooking").put("threadId", "thread:other");
            check(!DiningBookingRetry.needsProfileCheck(otherThread, retry),
                    "The previous attempt must belong to the same poll conversation");
            check(!DiningBookingRetry.needsProfileCheck(new JSONObject(), retry),
                    "A regular first booking does not add automatic navigation");
            check(!DiningBookingRetry.needsProfileCheck(new JSONObject(watch.toString())
                            .put("openTableSubmission", new JSONObject()), retry),
                    "A prior checkout fence prevents automatic navigation");
            reject(tasks, watch, "Repeating recovery must not issue a second reset");
        } finally {
            try (var paths = Files.walk(tasks)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }

        JSONObject idle = new JSONObject().put("ready", true).put("requests", new JSONArray());
        check(DiningBookingRetry.idleRuntime(idle), "A ready idle runtime may be recovered");
        check(!DiningBookingRetry.idleRuntime(new JSONObject(idle.toString()).put("activeTurnId", "turn:other")),
                "An active turn prevents recovery");
        check(!DiningBookingRetry.idleRuntime(new JSONObject(idle.toString()).put("activeTaskId", "task:other")),
                "An active task prevents recovery");
        check(!DiningBookingRetry.idleRuntime(new JSONObject(idle.toString()).put("requests", new JSONArray().put("ask"))),
                "An in-flight request prevents recovery");
        System.out.println("Dining booking recovery: " + checks + " checks passed");
    }
}

package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import org.agentos.assistant.TaskDetails;
import org.json.JSONObject;

/** The production task queue after the broker died between any two records of an event job. */
public final class EventRecoveryTest {
    private static final String THREAD = "00000000-0000-4000-8000-000000000086";
    private static int checks;

    private static void check(boolean value, String reason) { checks++; if (!value) throw new AssertionError(reason); }

    public static void main(String[] args) throws Exception {
        for (String step : new String[]{"queued", "admitted", "running", "concluded", "state", "withdrawn", "revoked", "damaged", "damaged-concluded", "no-bus-entry"}) recover(step);
        unanswered();
        System.out.println("EventRecoveryTest: " + checks + " recovery checks passed");
    }

    private static JSONObject json(File file) throws Exception { return new JSONObject(TaskBroker.read(file)); }

    private static void recover(String step) throws Exception {
        File root = Files.createTempDirectory("taku-event-recovery").toFile(), tasks = new File(root, "tasks");
        long[] now = {1_800_000_000_000L};
        java.lang.reflect.Field shared = ProactiveEvents.class.getDeclaredField("shared");
        shared.setAccessible(true);
        ProactiveEventJobs.Publisher publisher = ProactiveEventJobs.publisher;
        ProactiveEventJobs.publisher = (directory, thread) -> ProactiveEventJobs.write(new File(directory, "ready"), "1");
        try {
            ProactiveEvents events = open(root, tasks, now);
            shared.set(null, events);
            JSONObject binding = events.control(new JSONObject().put("action", "set").put("threadId", THREAD).put("authorization", "preauthorized").put("instructions", "Report.")
                    .put("cron", new JSONObject().put("expr", "* * * * *").put("timeZone", "UTC"))).getJSONObject("binding");
            now[0] += 60_000;
            check(events.tick() == 1, "The schedule is due");
            File job = new File(tasks, tasks.list()[0]);
            JSONObject request = json(new File(job, "request.json"));
            if (!step.equals("queued") && !step.equals("revoked") && !step.equals("damaged")) check(ProactiveEvents.admitShared(request), "Admitted: " + step);
            if (step.equals("running") || step.equals("no-bus-entry")) TaskBroker.state(job, request, "running", "Working");
            EventOutcome.Verdict reached = new EventOutcome.Verdict("needs_user", EventOutcome.Obstacle.EVENT_NEEDS_SIGN_IN.message);
            if (step.contains("concluded") || step.equals("state")) EventTurn.conclude(request, reached.state(), reached.message());
            if (step.equals("state")) TaskBroker.state(job, request, reached.state(), reached.message());
            // The process ends before the withdrawal reaches the files.
            if (step.equals("withdrawn") || step.equals("revoked")) events.bus.authorize(ProactiveEventBus.Caller.user(), binding.getString("id"), "proposal", "", binding.getLong("revision"), null);
            if (step.startsWith("damaged")) Files.writeString(new File(job, "state.json").toPath(), "{not json");
            if (step.equals("no-bus-entry")) for (File file : new File(root, "events").listFiles()) Files.delete(file.toPath());

            ProactiveEvents restarted = open(root, tasks, now);
            shared.set(null, restarted);
            TaskBroker.recoverInterrupted(tasks);
            File done = new File(job, "done");
            if (step.equals("queued")) {
                check(!done.exists() && ProactiveEvents.admitShared(request) && !ProactiveEvents.admitShared(request), "What never started is left to the queue, once");
                return;
            }
            String expected = switch (step) {
                case "concluded", "state", "damaged-concluded" -> "needs_user";
                case "withdrawn", "revoked" -> "cancelled";
                default -> "failed";
            };
            JSONObject state = json(new File(job, "state.json"));
            check(done.isFile() && state.getString("state").equals(expected), step + " ends as " + expected + ": " + state);
            if (expected.equals("needs_user")) check(state.getString("messageCode").equals("EVENT_NEEDS_SIGN_IN"), "with the result it had: " + state);
            if (step.equals("admitted") || step.equals("running")) check(state.getString("messageCode").equals("BROKER_RESTARTED"), "with what is known: " + state);
            check(!ProactiveEvents.admitShared(request), "It never runs again: " + step);
            long written = done.lastModified();
            TaskBroker.recoverInterrupted(tasks);
            check(done.lastModified() == written, "A second restart has nothing left to do: " + step);
            now[0] += 1000;
            restarted.tick();
            if (!step.equals("no-bus-entry")) {
                JSONObject wake = restarted.bus.wake(job.getName());
                check(wake.getString("state").equals(step.equals("revoked") ? "revoked" : "finished")
                        && (step.equals("revoked") || wake.getString("outcome").equals(expected)), "The bus says the same: " + step + " " + wake);
            }
        } finally {
            shared.set(null, null);
            ProactiveEventJobs.publisher = publisher;
            try (var paths = Files.walk(root.toPath())) { for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path); }
        }
    }

    /** A day without an answer, then a restart: the bus and the gateway's {@code readTaskDetail} say the same. */
    private static void unanswered() throws Exception {
        File home = Files.createTempDirectory("taku-event-expiry").toFile(), runtime = new File(home, "runtime"), tasks = new File(runtime, "tasks");
        long[] now = {1_800_000_000_000L};
        try {
            ProactiveEvents events = open(runtime, tasks, now);
            events.tool(THREAD, new JSONObject().put("action", "subscribe").put("source", "agenda").put("matchKey", "*"));
            events.control(new JSONObject().put("action", "publish").put("source", "agenda").put("matchKey", "work").put("payload", new JSONObject()));
            now[0] += 1000;
            check(events.tick() == 1, "The proposal is due");
            String id = tasks.list()[0];
            check(TaskDetails.read(home, id).getString("state").equals("needs_user"), "It asks the user");
            now[0] += ProactiveEventBus.PROPOSAL_TTL_MS;
            events.tick();
            ProactiveEvents restarted = open(runtime, tasks, now);
            now[0] += 1000;
            restarted.tick();
            check(restarted.bus.wake(id).getString("state").equals("expired"), "The bus closed it");
            for (ProactiveEvents reopened : new ProactiveEvents[]{restarted, open(runtime, tasks, now)}) {
                JSONObject detail = TaskDetails.read(home, id);
                check(reopened.bus.wake(id).getString("state").equals("expired") && detail.getString("state").equals("cancelled")
                        && detail.getString("messageCode").equals("EVENT_PROPOSAL_EXPIRED") && detail.getString("message").equals(ProactiveEventJobs.EXPIRED), "and so did its task: " + detail);
            }
            check(TaskBroker.read(new File(tasks, id + "/done")).equals("expired"), "with its terminal marker");
        } finally {
            try (var paths = Files.walk(home.toPath())) { for (var path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path); }
        }
    }

    private static ProactiveEvents open(File root, File tasks, long[] now) throws Exception {
        return new ProactiveEvents(new ProactiveEventBus(new ProactiveEventStore(new File(root, "events")), () -> now[0], java.time.ZoneId.of("UTC")),
                new ProactiveEventJobs(tasks, id -> { }), () -> now[0]);
    }
}

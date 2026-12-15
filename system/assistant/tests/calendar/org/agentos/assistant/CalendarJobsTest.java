package org.agentos.assistant;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Verifies a blocked cloud call leaves the provider free to return status and admit other work. */
public final class CalendarJobsTest {
    private static final int OWNER = 2000;
    private static final int OTHER_CALLER = 1000;

    public static void main(String[] args) throws Exception {
        require(CalendarJobs.kind("find_free_slots", new JSONObject()) == null, "on-device FreeBusy remains synchronous");
        require(CalendarJobs.kind("find_free_slots", new JSONObject().put("emails", new JSONArray())) == CalendarJobs.Kind.FREE_BUSY,
                "FreeBusy with emails uses a worker");
        require(CalendarJobs.kind("respond", new JSONObject()) == CalendarJobs.Kind.RESPOND, "RSVP uses a worker");
        require(CalendarJobs.kind("oauth_complete", new JSONObject()) == CalendarJobs.Kind.OAUTH_COMPLETE, "OAuth exchange uses a worker");

        CalendarJobs jobs = new CalendarJobs();
        JSONObject expected = new JSONObject().put("ok", true).put("result", new JSONObject());
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread caller = Thread.currentThread();
        JSONObject submitted = jobs.submit(OWNER, CalendarJobs.Kind.FREE_BUSY, () -> {
            require(Thread.currentThread() != caller, "cloud call must execute on another thread");
            started.countDown();
            try {
                require(release.await(10, TimeUnit.SECONDS), "test did not release blocked job");
            } catch (InterruptedException interrupted) {
                throw new AssertionError(interrupted);
            }
            return expected;
        });
        try {
            require(started.await(5, TimeUnit.SECONDS), "worker did not start");
            require(submitted.getBoolean("pending"), "submit returns before cloud completion");
            JSONObject request = poll(submitted);
            require(jobs.status(OWNER, request).getBoolean("pending"), "status returns before cloud completion");
            rejects("CALENDAR_JOB_NOT_FOUND", () -> jobs.status(OTHER_CALLER, request));
            rejects("CALENDAR_JOB_BUSY", () -> jobs.submit(OWNER, CalendarJobs.Kind.FREE_BUSY, () -> expected));
            JSONObject rsvp = jobs.submit(OWNER, CalendarJobs.Kind.RESPOND, () -> expected);
            require(await(jobs, poll(rsvp)) == expected, "another kind proceeds while FreeBusy is blocked");
        } finally {
            release.countDown();
        }
        JSONObject request = poll(submitted);
        require(await(jobs, request) == expected, "terminal envelope is returned unchanged");
        require(jobs.status(OWNER, request) == expected, "results can be retrieved again");
        rejects("CALENDAR_JOB_NOT_FOUND", () -> jobs.status(OTHER_CALLER, request));
        rejects("CALENDAR_JOB_ID_INVALID", () -> jobs.status(OWNER, new JSONObject().put("jobId", "invalid")));
        System.out.println("CalendarJobsTest: async admission, polling and caller isolation passed");
    }

    private static JSONObject poll(JSONObject submission) throws Exception {
        return new JSONObject().put("jobId", submission.getString("jobId"));
    }

    private static JSONObject await(CalendarJobs jobs, JSONObject status) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            JSONObject result = jobs.status(OWNER, status);
            if (!result.optBoolean("pending")) return result;
            Thread.sleep(10);
        }
        throw new AssertionError("calendar job did not finish");
    }

    private static void rejects(String code, CheckedOperation operation) throws Exception {
        try {
            operation.run();
            throw new AssertionError("Expected " + code);
        } catch (IllegalArgumentException | IllegalStateException expected) {
            require(code.equals(expected.getMessage()), "Unexpected error: " + expected.getMessage());
        }
    }

    private static void require(boolean check, String message) {
        if (!check) throw new AssertionError(message);
    }

    private interface CheckedOperation { void run() throws Exception; }
}

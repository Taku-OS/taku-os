package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.agentos.lab.ProactiveEventsTest.*;

/** Paired replay through the real file-backed bus. The shadow side can only read inputs and route metadata. */
public final class ProactiveDecisionCoordinatorTest {
    private static final String ID = UUID.randomUUID().toString();
    private static final String PRIVATE = "Synthetic private invitation";
    private static int checks;

    private static void expect(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    private static JSONObject item(long revision, String state, int hits, boolean ordinary) throws Exception {
        return new JSONObject().put("occurrenceId", ID).put("sourceRevision", revision)
                .put("matchCount", hits).put("evidenceRevision", 1).put("comparison", state)
                .put("validUntil", clock.get() + 3600000).put("ordinary", ordinary).put("receiptMs", 10)
                .put("body", PRIVATE).put("sender", PRIVATE);
    }

    private static JSONObject frame(JSONObject... rows) throws Exception {
        return new JSONObject().put("version", 1).put("items", new JSONArray(rows)).put("key", PRIVATE);
    }

    private static JSONObject inspect(ProactiveEvents events) throws Exception {
        JSONObject result = events.control(new JSONObject().put("action", "shadow"));
        expect(result.getString("mode").equals("shadow") && !result.toString().contains(PRIVATE), "only shadow metadata");
        return result;
    }

    private static JSONObject decision(ProactiveEvents events) throws Exception {
        JSONArray items = inspect(events).getJSONArray("decisions");
        expect(items.length() == 1, "one decision per occurrence");
        return items.getJSONObject(0);
    }

    private static JSONObject publish(ProactiveEvents events, String source, JSONObject fields) throws Exception {
        return events.produce(new JSONObject().put("source", source).put("producer", ProactiveEventSources.MEMORY_APP)
                .put("fields", fields));
    }

    private static void bind(ProactiveEvents events, String thread, String source, String cadence) throws Exception {
        events.control(new JSONObject().put("action", "set").put("source", source).put("threadId", thread)
                .put("matchKey", "*").put("authorization", "proposal").put("cadence", cadence));
    }

    private static void replay(File root, String thread, String cadence) throws Exception {
        Files.createDirectories(new File(root, "tasks").toPath());
        ProactiveEvents base = open(root);
        AtomicReference<JSONObject> state = new AtomicReference<>(frame());
        ProactiveEvents events = new ProactiveEvents(base.bus, base.jobs, clock::get, state::get);
        boolean subscribed = thread != null;
        if (subscribed) {
            bind(events, A, "notification", "batch");
            bind(events, thread, "memory_nudge", cadence);
        }
        JSONObject notification = publish(events, "notification", new JSONObject().put("key", PRIVATE)
                .put("packageName", "com.example.chat").put("text", PRIVATE).put("compareSchedule", true));
        JSONObject reminder = publish(events, "memory_nudge", new JSONObject().put("nudgeId", 17)
                .put("kind", "message").put("body", PRIVATE).put("title", PRIVATE));
        expect(notification.has("notificationVersion") && notification.isNull("eventId") == !subscribed,
                "unbound comparisons keep their normalized version");
        JSONObject input = item(1, "conflict", 2, true).put("notificationEvent", notification.opt("eventId"))
                .put("reminderEvent", reminder.opt("eventId"));
        state.set(frame(input));
        int notices = notified.size();
        String before = events.control(new JSONObject().put("action", "log")).toString();
        events.shadow.changed();
        JSONObject row = decision(events);
        expect(row.getBoolean("sharedTarget") == (A.equals(thread) && !cadence.equals("silent_buffer")),
                "only two wake paths to the same conversation count as a shared target");
        expect(row.getBoolean("wouldMerge") && row.getInt("matchCount") == 2
                && row.getString("outcome").equals("would_suggest_conflict"), "one hypothetical conflict");
        expect(!row.toString().contains("evt_") && !row.toString().contains(A), "no event or conversation IDs exported");
        expect(before.equals(events.control(new JSONObject().put("action", "log")).toString()),
                "shadow evaluation does not change event log or deliveries");
        expect(notified.size() == notices && new File(root,"tasks").list().length == 0,
                "shadow creates no tasks, notices or proposals");
        expect(row.toString().equals(decision(events).toString()), "repeat inspection is idempotent");
        tick(events);
        clock.addAndGet(301000);
        tick(events);
        int legacy = !subscribed ? 0 : cadence.equals("silent_buffer") ? 1 : 2;
        expect(notified.size() - notices == legacy && new File(root,"tasks").list().length == legacy,
                "old tasks still belong exclusively to the original subscriptions");
        expect(events.control(new JSONObject().put("action","proposals")).getJSONArray("proposals").length() == legacy,
                "no proposal approved by shadow");
        for (File dir : new File(root,"tasks").listFiles()) {
            expect(!new File(dir, "ready").exists(), "preserve approval");
            JSONObject request = read(new File(dir,"request.json"));
            expect(!request.toString().contains(ID) && !events.context(request).toString().contains(ID),
                    "do not inject diagnostic IDs into task prompts or Harness");
        }
    }

    private static void lifecycle(File root) throws Exception {
        ProactiveEvents base = open(root);
        var input = new AtomicReference<>(frame(item(1, "pending", 0, false)));
        var e = new ProactiveEvents(base.bus, base.jobs, clock::get, input::get);
        var initial = decision(e);
        expect(initial.getString("outcome").equals("pending"), "unresolved comparison");
        input.set(frame(item(1, "conflict", 2, false)));
        var clash = decision(e);
        expect(clash.getString("decisionId").equals(initial.getString("decisionId"))
                && clash.getLong("decisionRevision") > initial.getLong("decisionRevision"), "stable ID, changed basis");
        input.set(frame(item(1, "awaiting_receipt", 0, false)));
        expect(decision(e).getString("outcome").equals("pending"), "provisional replacement hides the conflict");
        input.set(frame(item(1, "conflict", 2, false)));
        expect(decision(e).toString().equals(clash.toString()), "identical repost preserves confirmed decision revision");
        input.set(frame(item(1, "conflict", 2, false).put("evidenceRevision", 2)));
        expect(decision(e).getLong("decisionRevision") > clash.getLong("decisionRevision"), "same count, changed plan");
        input.set(frame(item(1, "expired", 0, true)));
        expect(decision(e).getString("outcome").equals("would_keep_reminder"), "confirmed expiry preserves a reminder");
        input.set(frame(item(2, "unavailable", 0, true)));
        expect(decision(e).getString("outcome").equals("would_keep_reminder"), "comparison error preserves ordinary reminder");
        input.set(frame(item(2, "no_overlap", 0, false)));
        expect(decision(e).getString("outcome").equals("silent"), "no actionable input");
        input.set(frame());
        JSONObject gone = inspect(e);
        expect(gone.getJSONArray("decisions").length()==0 && gone.getInt("withdrawals")==1, "withdrawal removes old references");
        input.set(frame(item(3, PRIVATE, 0, true)));
        expect(inspect(e).getString("state").equals("unavailable"), "untrusted reason never echoed");
        input.set(frame(item(3, "pending", 0, false),item(3, "pending", 0, false)));
        expect(!inspect(e).has("decisions"), "malformed snapshot cannot expose previous results");
        rejects("UNSUPPORTED_PARAMETER", ()->e.control(new JSONObject().put("action","shadow").put("execute",true)));
    }

    private static void expiry(File root) throws Exception {
        var base = open(root);
        var calls = new AtomicInteger();
        var events = new ProactiveEvents(base.bus, base.jobs, clock::get, () -> {
            if (calls.incrementAndGet() == 1) {
                JSONObject pair = item(1, "conflict", 2, true).put("validUntil", clock.get() + 10);
                clock.addAndGet(10); // First plan ends in transit. Only Memory knows which plan survived.
                return frame(pair);
            }
            return frame(item(1, "conflict", 1, true).put("evidenceRevision", 2));
        });
        JSONObject result = inspect(events);
        JSONObject row = result.getJSONArray("decisions").getJSONObject(0);
        expect(row.getInt("matchCount") == 1 && row.getBoolean("wouldMerge")
                && row.getString("outcome").equals("would_suggest_conflict"), "keep the second live plan");
        expect(calls.get() == 2 && result.getInt("transitions") == 1 && row.getInt("decisionRevision") == 1,
                "refresh once without committing the expired frame");

        var repeated = new AtomicInteger();
        var expired = new ProactiveEvents(base.bus, base.jobs, clock::get, () -> {
            repeated.incrementAndGet();
            return frame(item(1, "conflict", 1, true).put("validUntil", clock.get()));
        });
        JSONObject unknown = inspect(expired);
        expect(repeated.get() == 2 && unknown.getString("state").equals("unavailable") && !unknown.has("decisions"),
                "a second stale projection cannot authorize a prediction or spin");

        var resume = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        var stalled = new ProactiveEvents(base.bus, base.jobs, clock::get, () -> {
            if (attempts.incrementAndGet() == 1)
                return frame(item(1, "conflict", 2, true).put("validUntil", clock.get()));
            if (!resume.await(5, TimeUnit.SECONDS)) throw new AssertionError("refresh was never released");
            return frame(item(1, "conflict", 1, true));
        });
        try {
            JSONObject timeout = inspect(stalled);
            expect(attempts.get() == 2 && timeout.getString("state").equals("unavailable") && !timeout.has("decisions"),
                    "a stalled refresh cannot substitute an ordinary reminder");
        } finally { resume.countDown(); }
    }

    private static JSONObject[] window(int size) throws Exception {
        JSONObject[] rows = new JSONObject[size];
        for (int i = 0; i < size; i++)
            rows[i] = item(1, "pending", 0, false).put("occurrenceId", UUID.randomUUID().toString());
        return rows;
    }

    private static void truncation(File root) throws Exception {
        var base = open(root);
        JSONObject[] original = window(32);
        var state = new AtomicReference<>(frame(original));
        var events = new ProactiveEvents(base.bus, base.jobs, clock::get, state::get);
        inspect(events);
        original[31].put("comparison", "no_overlap");
        JSONObject oldest = inspect(events).getJSONArray("decisions").getJSONObject(31);
        expect(oldest.getInt("decisionRevision") == 2, "oldest has an established revision");
        JSONObject[] overflow = new JSONObject[32];
        System.arraycopy(original, 0, overflow, 1, 31);
        overflow[0] = window(1)[0];
        state.set(frame(overflow).put("truncated", true));
        JSONObject clipped = inspect(events);
        expect(clipped.getJSONArray("decisions").length() == 32 && clipped.getInt("withdrawals") == 0
                && !clipped.toString().contains(oldest.getString("occurrenceId")), "omission is invisible and unresolved");
        state.set(frame(original)); // The 33rd ticket was removed.
        JSONObject restored = inspect(events);
        JSONObject again = restored.getJSONArray("decisions").getJSONObject(31);
        expect(again.getString("decisionId").equals(oldest.getString("decisionId"))
                && again.getInt("decisionRevision") == 2 && restored.getInt("transitions") == 34,
                "an unchanged ticket returning to the window is not a new transition");
        expect(restored.getInt("withdrawals") == 1, "only the removed 33rd ticket was withdrawn");

        overflow[0] = window(1)[0];
        state.set(frame(overflow).put("truncated", true));
        inspect(events);
        state.set(frame(overflow)); // This time the hidden ticket was removed.
        expect(inspect(events).getInt("withdrawals") == 2 && inspect(events).getInt("withdrawals") == 2,
                "an omitted ticket missing from the next complete frame is withdrawn exactly once");
        state.set(frame(window(32)).put("truncated", true));
        inspect(events);
        state.set(frame(window(32)).put("truncated", true));
        JSONObject rotated = inspect(events);
        expect(rotated.getLong("continuityEvictions") == 32 && rotated.getInt("withdrawals") == 2,
                "bounded history eviction is distinct from withdrawal");
        state.set(frame());
        expect(inspect(events).getInt("withdrawals") == 66, "only retained identities can be withdrawn");
    }

    private static void concurrent(File root) throws Exception {
        var base = open(root);
        var started = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var events = new ProactiveEvents(base.bus, base.jobs, clock::get, () -> {
            switch (calls.incrementAndGet()) {
                case 1:
                    started.countDown();
                    if (!resume.await(5,TimeUnit.SECONDS)) throw new AssertionError("blocked bus");
                    return frame(item(1,"conflict",1,false));
                case 2: case 3: return frame();
                default: throw new IOException(PRIVATE);
            }
        });
        events.shadow.changed();
        expect(started.await(2,TimeUnit.SECONDS), "automatic shadow worker runs without an inspection");
        for(int i=0;i<200;i++)events.shadow.changed();
        try {
            expect(events.control(new JSONObject().put("action","list")).has("bindings") && tick(events)==0,
                    "slow Memory does not block event processing");
            expect(inspect(events).getString("state").equals("unavailable") && calls.get()==1,
                    "bounded inspection with one stalled Binder read");
        } finally {resume.countDown();}
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
        while(calls.get()<2 && System.nanoTime()<deadline)Thread.sleep(5);
        expect(calls.get()==2,"coalesce invalidations into one follow-up");
        JSONObject empty = inspect(events);
        expect(empty.getLong("transitions")==0 && empty.getLong("withdrawals")==0,
                "a late positive snapshot was discarded before committing");
        expect(!inspect(events).has("decisions"), "failed authority must not return a cached result");
    }

    public static void main(String[] args)throws Exception {
        File root = Files.createTempDirectory("shadow-test").toFile();
        try {
            replay(new File(root,"unbound"),null,"immediate");
            replay(new File(root,"same"),A,"immediate");
            replay(new File(root,"other"),B,"immediate");
            replay(new File(root,"silent"),A,"silent_buffer");
            lifecycle(new File(root,"lifecycle"));
            expiry(new File(root,"expiry"));
            truncation(new File(root,"truncation"));
            concurrent(new File(root,"concurrent"));
        } finally {delete(root);}
        System.out.println("ProactiveDecisionCoordinatorTest: "+checks+" checks passed");
    }
}

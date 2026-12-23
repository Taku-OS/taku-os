package org.agentos.memory;

import java.util.ArrayDeque;

/** Advance a single worker deterministically, including changes during a Broker call. */
public final class ShadowSignalsHostTests {
    private record Job(long delay, Runnable task) {}
    private final ArrayDeque<Job> jobs = new ArrayDeque<>();
    private boolean available = true;
    private Runnable duringSend;
    private int deliveries;
    private final ScheduleDecisions.ShadowSignals signals = new ScheduleDecisions.ShadowSignals(
            (delay, task) -> jobs.add(new Job(delay, task)), () -> {
                if (duringSend != null) {
                    Runnable change = duringSend;
                    duringSend = null;
                    change.run();
                }
                if (available) deliveries++;
                return available;
            });

    private void run(long expected) {
        if (jobs.size() != 1) throw new AssertionError("expected one queued change, got " + jobs.size());
        Job job = jobs.remove();
        if (job.delay != expected) throw new AssertionError("expected " + expected + " ms, got " + job.delay);
        job.task.run();
    }

    private void idle(int expected) {
        if (!jobs.isEmpty() || deliveries != expected) throw new AssertionError("unexpected sends or queued work");
    }

    private void test() {
        signals.changed(false);
        idle(0);
        signals.changed(true);
        run(0);
        available = false;
        signals.changed(false);
        run(0);
        run(250);
        available = true;
        run(500); // No new post, change signal or inspection after withdrawal.
        idle(2);
        signals.changed(false);
        idle(2);

        // The success of a send already in progress cannot acknowledge a later withdrawal.
        signals.changed(true);
        duringSend = () -> signals.changed(false);
        run(0);
        run(0);
        idle(4);

        available = false;
        signals.changed(true);
        run(0);
        for (int i = 0; i < 200; i++) signals.changed(i % 2 == 0);
        for (long delay : new long[]{250, 500, 1000, 2000, 4000, 8000, 16000, 30000}) run(delay);
        available = true;
        run(30000);
        idle(5);
        signals.changed(true);
        run(0);
        idle(6);

        // A new Memory process has no live handles to withdraw locally.
        var restarted = new ScheduleDecisions.ShadowSignals((delay, task) -> jobs.add(new Job(delay, task)),
                () -> { if (available) deliveries++; return available; });
        available = false;
        restarted.refresh();
        restarted.changed(false);
        run(0);
        available = true;
        run(250);
        idle(7);
    }

    public static void main(String[] args) {
        new ShadowSignalsHostTests().test();
        System.out.println("ShadowSignalsHostTests passed");
    }
}

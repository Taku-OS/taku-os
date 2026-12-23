package org.agentos.assistant;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.agentos.assistant.GatewayAdmission.Lane;

/** The gateway's three admission lanes, as AgentGatewayProvider uses them for call and openFile. */
public final class GatewayAdmissionTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static List<GatewayAdmission.Pass> fill(GatewayAdmission admission, Lane lane, int count) {
        List<GatewayAdmission.Pass> passes = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            GatewayAdmission.Pass pass = admission.enter(lane);
            check(pass != null, lane + " admits call " + (i + 1));
            passes.add(pass);
        }
        return passes;
    }

    private static void close(List<GatewayAdmission.Pass> passes) {
        for (GatewayAdmission.Pass pass : passes) pass.close();
    }

    private static long millis(Runnable run) {
        long start = System.nanoTime();
        run.run();
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    /** A full Broker lane never delays a local draft read, and refuses its fifth call at once. */
    private static void brokerFullLocalAdmitted() {
        GatewayAdmission admission = new GatewayAdmission();
        List<GatewayAdmission.Pass> broker = fill(admission, Lane.BROKER, 4);
        long refused = millis(() -> check(admission.enter(Lane.BROKER) == null, "fifth Broker call is BUSY"));
        check(refused < 50, "Broker refuses without waiting: " + refused + " ms");
        GatewayAdmission.Pass[] local = new GatewayAdmission.Pass[1];
        long admitted = millis(() -> local[0] = admission.enter(Lane.LOCAL));
        check(local[0] != null && admitted < 50, "LOCAL admits at once while the Broker lane is full: " + admitted + " ms");
        local[0].close();
        close(broker);
    }

    /** A third local call waits for a running one; it is admitted if one finishes within 250 ms. */
    private static void localWaitsBriefly() throws Exception {
        GatewayAdmission admission = new GatewayAdmission();
        List<GatewayAdmission.Pass> running = fill(admission, Lane.LOCAL, 2);
        Thread finisher = new Thread(() -> {
            try { Thread.sleep(80); } catch (InterruptedException ignored) { }
            running.get(0).close();
        });
        finisher.start();
        GatewayAdmission.Pass[] waited = new GatewayAdmission.Pass[1];
        long elapsed = millis(() -> waited[0] = admission.enter(Lane.LOCAL));
        finisher.join();
        check(waited[0] != null, "a waiting local call takes the room a finished one left");
        check(elapsed >= 60 && elapsed < GatewayAdmission.LOCAL_WAIT_MS, "waited for the finished call: " + elapsed + " ms");
        waited[0].close();
        running.get(1).close();

        List<GatewayAdmission.Pass> stuck = fill(admission, Lane.LOCAL, 2);
        GatewayAdmission.Pass[] late = new GatewayAdmission.Pass[1];
        long timeout = millis(() -> late[0] = admission.enter(Lane.LOCAL));
        check(late[0] == null, "a local call with no room after 250 ms is BUSY");
        check(timeout >= GatewayAdmission.LOCAL_WAIT_MS - 10 && timeout < GatewayAdmission.LOCAL_WAIT_MS + 200,
                "local wait is bounded by 250 ms: " + timeout + " ms");
        close(stuck);
    }

    /** At most two local calls wait; a fifth is refused at once instead of holding a binder thread. */
    private static void localQueueBounded() throws Exception {
        GatewayAdmission admission = new GatewayAdmission();
        List<GatewayAdmission.Pass> running = fill(admission, Lane.LOCAL, 2);
        CountDownLatch waiting = new CountDownLatch(2);
        List<Thread> waiters = new ArrayList<>();
        AtomicInteger refusedWaiters = new AtomicInteger();
        for (int i = 0; i < 2; i++) {
            Thread waiter = new Thread(() -> {
                waiting.countDown();
                if (admission.enter(Lane.LOCAL) == null) refusedWaiters.incrementAndGet();
            });
            waiters.add(waiter);
            waiter.start();
        }
        check(waiting.await(5, TimeUnit.SECONDS), "waiters started");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline && waiters.stream().anyMatch(t -> t.getState() != Thread.State.TIMED_WAITING)) Thread.yield();
        check(waiters.stream().allMatch(t -> t.getState() == Thread.State.TIMED_WAITING), "two local calls wait for room");
        long refused = millis(() -> check(admission.enter(Lane.LOCAL) == null, "a fifth local call is BUSY"));
        check(refused < 50, "a full local queue refuses at once: " + refused + " ms");
        for (Thread waiter : waiters) waiter.join(5000);
        check(refusedWaiters.get() == 2, "waiters with no room time out as BUSY");
        close(running);
    }

    /** Previews and thumbnails take their own two; they neither take nor wait for draft or Broker room. */
    private static void resourceIsolated() {
        GatewayAdmission admission = new GatewayAdmission();
        List<GatewayAdmission.Pass> resources = fill(admission, Lane.RESOURCE, 2);
        long refused = millis(() -> check(admission.enter(Lane.RESOURCE) == null, "a third resource read is BUSY"));
        check(refused < 50, "RESOURCE refuses without waiting: " + refused + " ms");
        List<GatewayAdmission.Pass> others = fill(admission, Lane.LOCAL, 2);
        others.addAll(fill(admission, Lane.BROKER, 4));
        close(others);
        close(resources);
        List<GatewayAdmission.Pass> again = fill(admission, Lane.RESOURCE, 2);
        close(again);
    }

    /** With every lane full a card's sources still open and close; only its single readings have a limit, and they do not wait on the Broker. */
    private static void sourcesUnhindered() {
        GatewayAdmission admission = new GatewayAdmission();
        List<GatewayAdmission.Pass> full = fill(admission, Lane.BROKER, 4);
        full.addAll(fill(admission, Lane.LOCAL, 2));
        full.addAll(fill(admission, Lane.RESOURCE, 2));
        full.addAll(fill(admission, Lane.SOURCE, 3));
        long admitted = millis(() -> close(fill(admission, null, 64)));
        check(admitted < 50, "a call without a lane neither waits nor is refused: " + admitted + " ms");
        close(full);
    }

    /** A call that throws still gives its room back, and closing twice does not add room. */
    private static void failureReleases() {
        GatewayAdmission admission = new GatewayAdmission();
        for (int i = 0; i < 10; i++) {
            try (GatewayAdmission.Pass pass = admission.enter(Lane.BROKER)) {
                check(pass != null, "room after failed calls");
                throw new IllegalStateException("call failed");
            } catch (IllegalStateException expected) { }
        }
        GatewayAdmission.Pass pass = admission.enter(Lane.BROKER);
        pass.close();
        pass.close();
        List<GatewayAdmission.Pass> full = fill(admission, Lane.BROKER, 4);
        check(admission.enter(Lane.BROKER) == null, "a double close adds no room");
        close(full);
    }

    /** Under contention from every lane at most eleven calls run, and the limits hold at most fourteen binder threads. */
    private static void totalBounded() throws Exception {
        GatewayAdmission admission = new GatewayAdmission();
        AtomicInteger running = new AtomicInteger(), peakRunning = new AtomicInteger();
        Lane[] lanes = Lane.values();
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> callers = new ArrayList<>();
        for (int i = 0; i < 48; i++) {
            Lane lane = lanes[i % lanes.length];
            Thread caller = new Thread(() -> {
                try { start.await(); } catch (InterruptedException ignored) { return; }
                for (int round = 0; round < 20; round++) {
                    GatewayAdmission.Pass pass = admission.enter(lane);
                    if (pass != null) {
                        peakRunning.accumulateAndGet(running.incrementAndGet(), Math::max);
                        try { Thread.sleep(2); } catch (InterruptedException ignored) { }
                        running.decrementAndGet();
                        pass.close();
                    }
                }
            });
            callers.add(caller);
            caller.start();
        }
        start.countDown();
        for (Thread caller : callers) caller.join(30_000);
        check(peakRunning.get() <= 11, "at most 2 + 2 + 3 + 4 calls run at once: " + peakRunning.get());
        check(running.get() == 0 && callers.stream().noneMatch(Thread::isAlive), "every caller finished");
        List<GatewayAdmission.Pass> all = fill(admission, Lane.LOCAL, 2);
        all.addAll(fill(admission, Lane.RESOURCE, 2));
        all.addAll(fill(admission, Lane.SOURCE, 3));
        all.addAll(fill(admission, Lane.BROKER, 4));
        close(all);
        // Waiting is the only other way to hold a binder thread, and only LOCAL (two at most) and SOURCE (one) wait.
        int occupied = GatewayAdmission.DEFAULT_LIMITS.values().stream().mapToInt(limit -> limit.getRunning() + limit.getWaiting()).sum();
        check(occupied == 14, "lane limits hold at most fourteen binder threads: " + occupied);
    }

    public static void main(String[] args) throws Exception {
        brokerFullLocalAdmitted();
        localWaitsBriefly();
        localQueueBounded();
        resourceIsolated();
        sourcesUnhindered();
        failureReleases();
        totalBounded();
        System.out.println("PASS GatewayAdmissionTest: Broker-full local admission, 250 ms local wait and timeout, bounded queue, resource isolation, release on failure, total occupancy");
    }
}

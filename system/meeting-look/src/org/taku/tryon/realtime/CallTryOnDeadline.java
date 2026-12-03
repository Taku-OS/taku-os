// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Independent monotonic safety actor. It never relies on an Activity/Main Looper or an IO queue. */
final class CallTryOnDeadline implements AutoCloseable {
    interface Clock { long now(); }
    interface Listener {
        void closed(long epoch, String reason);
        default void rebind(long epoch) { }
    }
    private final CallTryOnState state;
    private final Clock clock;
    private final Listener listener;
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "tryon-hard-deadline"); thread.setDaemon(true); return thread;
    });
    private ScheduledFuture<?> waiting, cloud, monitor;
    CallTryOnDeadline(CallTryOnState state, Clock clock, Listener listener) {
        this.state = state; this.clock = clock; this.listener = listener;
        timer.setRemoveOnCancelPolicy(true);
        timer.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }
    synchronized void start(long epoch) {
        cancelTimers();
        waiting = timer.schedule(() -> check(epoch), state.waitingRemaining(clock.now()), TimeUnit.MILLISECONDS);
        monitor(epoch);
    }
    private synchronized void monitor(long epoch) {
        if (!state.accepts(epoch) || timer.isShutdown()) return;
        monitor = timer.schedule(() -> { check(epoch); monitor(epoch); }, Math.min(100, state.stallMs), TimeUnit.MILLISECONDS);
    }
    /** Called by the bridge IO worker at receipt, before posting any Main/UI callbacks. */
    boolean source(long epoch, long receivedAt) {
        return source(epoch, 0, receivedAt, false);
    }
    boolean sourceSegment(long epoch, long segment, long receivedAt) {
        return source(epoch, segment, receivedAt, true);
    }
    private boolean source(long epoch, long segment, long receivedAt, boolean requireSegment) {
        String expired;
        long observedSegment;
        boolean accepted = false, first = false;
        synchronized (state) {
            if (requireSegment && !state.acceptsSegment(epoch, segment)) return false;
            observedSegment = state.segment();
            expired = state.expired(epoch, receivedAt);
            if (expired == null && state.source(epoch, receivedAt)) {
                accepted = true;
                first = state.startCloud(epoch, receivedAt);
            }
        }
        if ("camera_stalled".equals(expired) && rebindIfStalled(epoch, observedSegment)) return false;
        if (expired != null) { stopExpiredSegment(epoch, observedSegment); return false; }
        if (first) scheduleCloud(epoch);
        return accepted && state.acceptsSegment(epoch, observedSegment);
    }
    private synchronized void scheduleCloud(long epoch) {
        if (!state.accepts(epoch) || timer.isShutdown()) return;
        if (cloud != null) cloud.cancel(false);
        cloud = timer.schedule(() -> check(epoch), state.cloudRemaining(clock.now()), TimeUnit.MILLISECONDS);
    }
    void check(long epoch) { check(epoch, 0, false); }
    /** Used for a queued frame that is obsolete; a healthy newer producer must not be disturbed. */
    void checkSegment(long epoch, long expectedSegment) { check(epoch, expectedSegment, true); }
    private void check(long epoch, long expectedSegment, boolean requireSegment) {
        String expired;
        long observedSegment;
        synchronized (state) {
            if (requireSegment && !state.acceptsSegment(epoch, expectedSegment)) return;
            observedSegment = state.segment();
            expired = state.expired(epoch, clock.now());
        }
        if ("camera_stalled".equals(expired) && rebindIfStalled(epoch, observedSegment)) return;
        if (expired != null) stopExpiredSegment(epoch, observedSegment);
    }
    /** Identity change is an explicit observation about this exact producer; it need not already be stalled. */
    boolean rebind(long epoch, long expectedSegment) { return rebind(epoch, expectedSegment, false); }
    private boolean rebindIfStalled(long epoch, long expectedSegment) { return rebind(epoch, expectedSegment, true); }
    private boolean rebind(long epoch, long expectedSegment, boolean requireStall) {
        if (!state.beginExternalRecovery(epoch, expectedSegment, clock.now(), requireStall)) return false;
        listener.rebind(epoch); return true;
    }
    /** Validate the segment and current expiry atomically before retiring any network callbacks. */
    private void stopExpiredSegment(long epoch, long expectedSegment) {
        String reason;
        synchronized (state) {
            if (!state.acceptsSegment(epoch, expectedSegment)) return;
            reason = state.expired(epoch, clock.now());
            if (reason == null || !state.stopSegment(epoch, expectedSegment)) return;
        }
        synchronized (this) { cancelTimers(); }
        listener.closed(epoch, reason);
    }
    synchronized void cancelFinished() { if (!state.active()) cancelTimers(); }
    private void cancelTimers() {
        if (waiting != null) waiting.cancel(false);
        if (cloud != null) cloud.cancel(false);
        if (monitor != null) monitor.cancel(false);
        waiting = cloud = monitor = null;
    }
    @Override public synchronized void close() { cancelTimers(); timer.shutdownNow(); }
}

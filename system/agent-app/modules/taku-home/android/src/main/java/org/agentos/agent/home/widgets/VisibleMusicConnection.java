package org.agentos.agent.home.widgets;

import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** A visible Home owns one unstable provider client. A healthy connection has no timer. */
final class VisibleMusicConnection {
    interface Connector { AutoCloseable open(Runnable onDeath) throws Exception; }
    interface Delay { Runnable schedule(Runnable task, long milliseconds); }

    private final Executor worker;
    private final Delay delay;
    private final Connector connector;
    private boolean visible;
    private long generation;
    private AutoCloseable client;
    private Runnable cancelRetry;
    private long retryMs = 1000;

    static VisibleMusicConnection create(Connector connector) {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1);
        executor.setRemoveOnCancelPolicy(true);
        return new VisibleMusicConnection(executor, (task, ms) -> {
            ScheduledFuture<?> retry = executor.schedule(task, ms, TimeUnit.MILLISECONDS);
            return () -> retry.cancel(false);
        }, connector);
    }

    VisibleMusicConnection(Executor serialWorker, Delay delay, Connector connector) {
        this.worker = serialWorker;
        this.delay = delay;
        this.connector = connector;
    }

    void setVisible(boolean needed) {
        worker.execute(() -> {
            if (visible == needed) return;
            visible = needed;
            if (needed) connect();
            else {
                generation++;
                if (cancelRetry != null) cancelRetry.run();
                cancelRetry = null;
                retryMs = 1000;
                close();
            }
        });
    }

    private void connect() {
        if (!visible) return;
        long attempt = ++generation;
        try {
            client = connector.open(() -> worker.execute(() -> {
                if (attempt != generation || !visible) return;
                close();
                connect();
            }));
        } catch (Exception unavailable) {
            android.util.Log.w("TakuWidgets", "Cannot connect to Taku Music", unavailable);
        }
        if (client != null) {
            retryMs = 1000;
            return;
        }
        cancelRetry = delay.schedule(() -> {
            if (!visible || generation != attempt) return;
            cancelRetry = null;
            connect();
        }, retryMs);
        retryMs = Math.min(30_000, retryMs * 2);
    }

    private void close() {
        if (client == null) return;
        try { client.close(); }
        catch (Exception unavailable) { android.util.Log.w("TakuWidgets", "Cannot close music client", unavailable); }
        client = null;
    }
}

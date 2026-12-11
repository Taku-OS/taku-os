package org.agentos.agent.home;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Claim and cancellation compete for the same transition; a running mutation has one result. */
public final class MainMutation<T> implements Runnable {
    private final AtomicBoolean claimed = new AtomicBoolean();
    private final FutureTask<T> result;

    public MainMutation(Callable<T> block) { result = new FutureTask<>(block); }

    @Override public void run() {
        if (claimed.compareAndSet(false, true)) result.run();
    }

    public T await(Long queueTimeoutMs) throws ExecutionException, TimeoutException {
        boolean interrupted = false;
        try {
            if (queueTimeoutMs != null) {
                try { return result.get(queueTimeoutMs, TimeUnit.MILLISECONDS); }
                catch (TimeoutException timeout) {
                    if (claimed.compareAndSet(false, true)) throw timeout;
                } catch (InterruptedException stop) {
                    interrupted = true;
                    if (claimed.compareAndSet(false, true)) throw new TimeoutException("Dispatch interrupted");
                }
            }
            for (;;) {
                try { return result.get(); }
                catch (InterruptedException stop) { interrupted = true; }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}

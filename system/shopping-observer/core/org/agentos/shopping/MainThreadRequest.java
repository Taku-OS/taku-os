// SPDX-License-Identifier: Apache-2.0
package org.agentos.shopping;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/** A caller may abandon queued work, but a started action must report its actual result. */
final class MainThreadRequest<T> extends FutureTask<T> {
    private final AtomicBoolean claimed = new AtomicBoolean();

    MainThreadRequest(Callable<T> action) { super(action); }

    @Override public void run() {
        if (claimed.compareAndSet(false, true)) super.run();
    }

    T awaitStart(long timeout, TimeUnit unit) throws ExecutionException, TimeoutException {
        boolean interrupted = false;
        try {
            try { return get(timeout, unit); }
            catch (InterruptedException interruption) { interrupted = true; }
            catch (TimeoutException expired) { }

            if (claimed.compareAndSet(false, true)) {
                cancel(false);
                throw new TimeoutException();
            }
            for (;;) {
                try { return get(); }
                catch (InterruptedException interruption) { interrupted = true; }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}

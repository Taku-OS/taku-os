// SPDX-License-Identifier: Apache-2.0
package org.agentos.shopping;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

public final class MainThreadRequestTest {
    public static void main(String[] args) throws Exception {
        AtomicBoolean ran = new AtomicBoolean();
        MainThreadRequest<Boolean> queued = new MainThreadRequest<>(() -> {
            ran.set(true);
            return true;
        });
        try {
            queued.awaitStart(0, TimeUnit.MILLISECONDS);
            throw new AssertionError("Queued command must report timeout");
        } catch (TimeoutException expected) { }
        queued.run();
        if (ran.get()) throw new AssertionError("Timed-out queued command still ran");

        CountDownLatch running = new CountDownLatch(1), finish = new CountDownLatch(1);
        MainThreadRequest<String> started = new MainThreadRequest<>(() -> {
            running.countDown();
            if (!finish.await(5, TimeUnit.SECONDS)) throw new AssertionError("Release did not arrive");
            return "started";
        });
        Thread main = new Thread(started);
        main.start();
        try {
            if (!running.await(5, TimeUnit.SECONDS)) throw new AssertionError("Command did not start");
            FutureTask<String> reply = new FutureTask<>(() -> started.awaitStart(0, TimeUnit.MILLISECONDS));
            new Thread(reply).start();
            finish.countDown();
            if (!"started".equals(reply.get(5, TimeUnit.SECONDS)))
                throw new AssertionError("In-flight command did not report its actual result");
        } finally {
            finish.countDown();
            main.join(5_000);
        }
        System.out.println("Queued and in-flight command results passed");
    }
}

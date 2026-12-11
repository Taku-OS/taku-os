package org.agentos.agent.home.widgets;

import org.agentos.agent.home.MainMutation;
import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

public final class MusicConnectionTest {
    public static void main(String[] args) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        MainMutation<Integer> queued = new MainMutation<>(calls::incrementAndGet);
        try { queued.await(0L); throw new AssertionError("Waiting task did not time out"); }
        catch (TimeoutException expected) {}
        queued.run();
        assert calls.get() == 0;

        CountDownLatch started = new CountDownLatch(1), finish = new CountDownLatch(1);
        MainMutation<Integer> running = new MainMutation<>(() -> {
            started.countDown();
            finish.await();
            return calls.incrementAndGet();
        });
        new Thread(running).start();
        assert started.await(2, TimeUnit.SECONDS);
        FutureTask<Integer> reply = new FutureTask<>(() -> running.await(0L));
        new Thread(reply).start();
        finish.countDown();
        assert reply.get(2, TimeUnit.SECONDS) == 1;

        ArrayDeque<Runnable> worker = new ArrayDeque<>(), retries = new ArrayDeque<>(), deaths = new ArrayDeque<>();
        AtomicInteger opens = new AtomicInteger(), closes = new AtomicInteger();
        VisibleMusicConnection connection = new VisibleMusicConnection(worker::add, (task, delay) -> {
            retries.add(task);
            return () -> retries.remove(task);
        }, died -> {
            if (opens.incrementAndGet() == 2) return null;
            deaths.add(died);
            return closes::incrementAndGet;
        });
        connection.setVisible(true);
        assert opens.get() == 0;
        worker.remove().run();
        assert opens.get() == 1 && retries.isEmpty();
        Runnable stale = deaths.remove();
        stale.run();
        worker.remove().run();
        assert closes.get() == 1 && opens.get() == 2 && retries.size() == 1;
        retries.remove().run();
        assert opens.get() == 3 && retries.isEmpty();
        stale.run();
        worker.remove().run();
        assert opens.get() == 3;
        connection.setVisible(false);
        deaths.remove().run();
        while (!worker.isEmpty()) worker.remove().run();
        assert closes.get() == 2 && opens.get() == 3 && retries.isEmpty();
    }
}

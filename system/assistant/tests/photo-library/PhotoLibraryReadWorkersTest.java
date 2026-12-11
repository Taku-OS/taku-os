package org.agentos.assistant;

import java.io.Closeable;
import java.io.FileNotFoundException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class PhotoLibraryReadWorkersTest {
    private static final long TEST_WAIT_MS = 5_000;

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(TEST_WAIT_MS, TimeUnit.MILLISECONDS))
                throw new AssertionError("Timed out waiting for test worker");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        }
    }

    private static void expectCode(String code, PhotoLibraryProvider.ReadWorkers workers,
            long caller, long timeoutMs, PhotoLibraryProvider.SnapshotCopy<Closeable> copy) {
        try {
            workers.read(caller, timeoutMs, copy);
            throw new AssertionError("Expected " + code);
        } catch (FileNotFoundException error) {
            if (!code.equals(error.getMessage())) throw new AssertionError(error);
        }
    }

    public static void main(String[] args) throws Exception {
        PhotoLibraryProvider.ReadWorkers workers = new PhotoLibraryProvider.ReadWorkers();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        CountDownLatch finishFirst = new CountDownLatch(1);
        CountDownLatch finishSecond = new CountDownLatch(1);
        CountDownLatch lateSnapshotClosed = new CountDownLatch(1);

        CompletableFuture<Void> timedOut = CompletableFuture.runAsync(() ->
            expectCode("PHOTO_READ_TIMEOUT", workers, 100, 1_000, deadline -> {
                firstStarted.countDown();
                await(finishFirst);
                return lateSnapshotClosed::countDown;
            }));
        await(firstStarted);

        PhotoLibraryProvider.SnapshotCopy<Closeable> unexpected = deadline -> {
            throw new AssertionError("Read should be rejected before starting");
        };
        expectCode("PHOTO_READ_BUSY", workers, 100, TEST_WAIT_MS, unexpected);
        Closeable successfulSnapshot = () -> { };
        CompletableFuture<Closeable> second = CompletableFuture.supplyAsync(() -> {
            try {
                return workers.read(200, TEST_WAIT_MS, deadline -> {
                    secondStarted.countDown();
                    await(finishSecond);
                    deadline.check();
                    return successfulSnapshot;
                });
            } catch (FileNotFoundException error) {
                throw new AssertionError(error);
            }
        });
        await(secondStarted);
        expectCode("PHOTO_READ_BUSY", workers, 300, TEST_WAIT_MS, unexpected);
        timedOut.get(TEST_WAIT_MS, TimeUnit.MILLISECONDS);
        // Caller timeout does not grant another slot while the underlying read is still blocked.
        expectCode("PHOTO_READ_BUSY", workers, 100, TEST_WAIT_MS, unexpected);
        expectCode("PHOTO_READ_BUSY", workers, 300, TEST_WAIT_MS, unexpected);

        finishFirst.countDown();
        await(lateSnapshotClosed);
        finishSecond.countDown();
        if (second.get(TEST_WAIT_MS, TimeUnit.MILLISECONDS) != successfulSnapshot)
            throw new AssertionError("Successful snapshot should be delivered intact");
        second.get().close();
        try (Closeable recovered = workers.read(100, TEST_WAIT_MS, deadline -> successfulSnapshot)) {
            if (recovered != successfulSnapshot) throw new AssertionError("Caller slot did not recover");
        }
        System.out.println("PhotoLibraryReadWorkersTest: admission, deadline and descriptor cleanup passed");
    }
}

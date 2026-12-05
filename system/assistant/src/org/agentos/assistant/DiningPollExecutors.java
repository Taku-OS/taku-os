package org.agentos.assistant;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Separate the poll ledger from the serialized broker reads that can wait for OpenTable. */
final class DiningPollExecutors {
    static final ExecutorService LEDGER = Executors.newSingleThreadExecutor();
    static final ExecutorService RECEIPTS = Executors.newSingleThreadExecutor(action -> {
        Thread worker = new Thread(action, "TakuDiningRecovery");
        worker.setDaemon(true);
        return worker;
    });

    private DiningPollExecutors() {}
}

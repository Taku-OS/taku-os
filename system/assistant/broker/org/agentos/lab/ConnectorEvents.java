package org.agentos.lab;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Brings what the user's connected apps report (a new email, a direct message) onto the proactive
 * event bus as source {@code connector}. Nothing pushes to the phone: the gateway queues the events
 * of the triggers the user switched on, and this reads the queue ({@link Connectors#pull}) and
 * publishes each event through {@link ProactiveEventSources}, which bounds it and applies the bus's
 * rules. Which conversation hears of an event, and whether it wakes, is the bus's and its bindings'.
 *
 * The same events make the Home Feed's cards ({@link ConnectorFeed}), which need no binding: a
 * switched-on trigger is what the user asked to see.
 *
 * So the queue is read every {@link #POLL_MS} while the account has a trigger on as far as this
 * device knows. While none is known to be on it is read only if a switched-on binding listens to
 * {@code connector}, every {@link #IDLE_POLL_MS}, which is how a trigger switched on from another
 * device is noticed. A failed read is tried again later, further apart each time up to
 * {@link #MAX_RETRY_MS}. It has its own thread: the requests must hold up neither the task loop
 * nor the bus timer.
 */
final class ConnectorEvents {
    static final long POLL_MS = 3 * 60_000L, IDLE_POLL_MS = 60 * 60_000L, MAX_RETRY_MS = 30 * 60_000L;
    private static final long LOOK_SECONDS = 30;
    private static boolean installed;

    private final Connectors connectors;
    private final ProactiveEvents events;
    private final LongSupplier clock;
    /** When the queue was last read (or the read last tried), and when the triggers were last looked up; zero before the first. */
    private long polledAt, lookedAt;
    private boolean expecting;
    private int failures;

    ConnectorEvents(Connectors connectors, ProactiveEvents events, LongSupplier clock) {
        this.connectors = connectors;
        this.events = events;
        this.clock = clock;
    }

    /** Called once by TaskBroker after the bus is installed; without a bus there is nowhere to publish and nothing starts. */
    static synchronized void install() {
        if (installed) return;
        ConnectorEvents reader;
        try {
            Connectors connectors = Connectors.shared();
            connectors.attach(ConnectorFeedOnDevice.create());
            reader = new ConnectorEvents(connectors, ProactiveEvents.shared(), System::currentTimeMillis);
        } catch (Exception unavailable) {
            System.err.println("Connector events unavailable: " + unavailable.getMessage());
            return;
        }
        installed = true;
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "connector-events");
            thread.setDaemon(true);
            return thread;
        });
        timer.scheduleWithFixedDelay(reader::run, LOOK_SECONDS, LOOK_SECONDS, TimeUnit.SECONDS);
    }

    /** Timer hook: reads the queue when it is time. Never throws, so the timer keeps running. */
    void run() {
        try {
            long now = clock.getAsLong();
            // Whether a trigger is on asks the account's token and a file: once per short interval is enough.
            if (lookedAt == 0 || now < lookedAt || now - lookedAt >= POLL_MS) {
                lookedAt = now;
                expecting = connectors.expectsEvents();
                connectors.tendFeed();
            }
            if (!expecting && !events.bound(ProactiveEventSources.CONNECTOR)) {
                // The next binding is served at once rather than a whole interval later; a trigger at the next look.
                polledAt = 0;
                return;
            }
            if (!due(now)) return;
            polledAt = now;
            connectors.pull(event -> {
                try {
                    events.connectorEvent(event);
                } catch (IllegalArgumentException malformed) {
                    // The event itself cannot be published, now or later: it is passed over, not offered again.
                    System.err.println("Connector event not published: " + malformed.getMessage());
                }
            });
            failures = 0;
        } catch (Throwable failure) {
            failures++;
            System.err.println("Connector events not read: " + (failure instanceof Connectors.Failure known ? known.code : failure.getMessage()));
        }
    }

    private boolean due(long now) {
        // A clock set back counts as time passed.
        if (polledAt == 0 || now < polledAt) return true;
        long wait = expecting ? POLL_MS : IDLE_POLL_MS;
        if (failures > 0) wait = Math.max(wait, Math.min(MAX_RETRY_MS, POLL_MS << Math.min(failures, 4)));
        return now - polledAt >= wait;
    }
}

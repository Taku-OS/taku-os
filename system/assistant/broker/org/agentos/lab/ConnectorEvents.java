package org.agentos.lab;

import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Brings what the user's connected apps report (a new email, a direct message) onto the proactive
 * event bus as source {@code connector}, and runs automatic reminders. Nothing pushes to the phone:
 * the gateway queues the events of the triggers that are on, and this reads the queue
 * ({@link Connectors#pull}) and publishes each event through {@link ProactiveEventSources}, which
 * bounds it and applies the bus's rules. Apps without usable triggers are read with their tools
 * every ten minutes ({@link Connectors#poll}). Which conversation hears of an event, and whether it
 * wakes, is the bus's and its bindings'.
 *
 * <p>Every {@link #RECONCILE_MS} (at once after an app was connected or disconnected) it brings
 * each app's default triggers in line with its reminders switch ({@link Connectors#reconcile}) and
 * keeps the automatic reminders conversation, its sources and its subscriptions ({@link FeedAgent#ensure}).
 * A reconcile that fails (offline, say, after a switch was saved on the phone) is tried again after
 * {@link #POLL_MS}, then further apart each time, up to {@link #RECONCILE_MS}.
 * Every {@link #POLL_MS} it also tends the Feed cards: their time windows, the user's actions, and
 * tracked items due for another look. Items with a card are then looked up in their own app when it
 * is their turn, and at once when their app just reported something ({@link FeedAgent#recheck}), so a
 * cancellation whose event never arrived still takes its card down. Every run it asks whether the
 * device's time zone changed ({@link FeedAgent#followZone}).
 *
 * <p>The queue is read every {@link #POLL_MS} while a trigger is on as far as this device knows;
 * while none is, every {@link #IDLE_POLL_MS} and only if something listens (an app's reminders, or
 * a switched-on binding on {@code connector}), which is how a trigger switched on from another
 * device is noticed. A failed read is tried again later, further apart each time up to
 * {@link #MAX_RETRY_MS}. It has its own thread: the requests must hold up neither the task loop
 * nor the bus timer.
 */
final class ConnectorEvents {
    static final long POLL_MS = 3 * 60_000L, IDLE_POLL_MS = 60 * 60_000L, MAX_RETRY_MS = 30 * 60_000L, RECONCILE_MS = 15 * 60_000L;
    private static final long LOOK_SECONDS = 30;
    private static boolean installed;

    private final Connectors connectors;
    private final ProactiveEvents events;
    private final FeedAgent agent;
    private final LongSupplier clock;
    /** When the queue was last read (or tried), the triggers last looked up, and reminders last reconciled; zero before the first. */
    private long polledAt, lookedAt, reconciledAt;
    private boolean expecting;
    private int failures, reconcileFailures;
    /** Connected apps whose reminders are on, as of the last reconcile. */
    private Set<String> on = new TreeSet<>();
    /** Apps that an event was read from in this run. */
    private final Set<String> reported = new TreeSet<>();

    ConnectorEvents(Connectors connectors, ProactiveEvents events, FeedAgent agent, LongSupplier clock) {
        this.connectors = connectors;
        this.events = events;
        this.agent = agent;
        this.clock = clock;
    }

    /** Called once by TaskBroker after the bus is installed; without a bus there is nowhere to publish and nothing starts. */
    static synchronized void install() {
        if (installed) return;
        ConnectorEvents reader;
        try {
            Connectors connectors = Connectors.shared();
            FeedAgent agent = FeedAgentOnDevice.create(connectors);
            FeedAgent.install(agent);
            connectors.attach(agent);
            agent.switchedOn(connectors::remindersOn);
            reader = new ConnectorEvents(connectors, ProactiveEvents.shared(), agent, System::currentTimeMillis);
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

    /** Timer hook: reconciles, tends, reads the queue and polls when it is time. Never throws, so the timer keeps running. */
    void run() {
        long now = clock.getAsLong();
        reported.clear();
        boolean tended = false;
        try {
            if (agent != null) agent.followZone();
        } catch (Throwable failure) {
            System.err.println("Time zone not followed: " + message(failure));
        }
        if (connectors.takeReconcileSoon() || reconciledAt == 0 || now < reconciledAt || now - reconciledAt >= RECONCILE_MS) {
            reconciledAt = now;
            try {
                on = connectors.reconcile();
                if (agent != null) agent.ensure(connectors.reminderSources());
                reconcileFailures = 0;
            } catch (Throwable failure) {
                // Tried again further apart each time; what was on stays on meanwhile, and a switch saved off stays off on the phone.
                reconcileFailures++;
                reconciledAt = now - RECONCILE_MS + Math.min(RECONCILE_MS, POLL_MS << Math.min(reconcileFailures - 1, 4));
                System.err.println("Automatic reminders not reconciled: " + message(failure));
            }
        }
        try {
            // Whether a trigger is on asks the account's token and a file: once per short interval is enough.
            if (lookedAt == 0 || now < lookedAt || now - lookedAt >= POLL_MS) {
                lookedAt = now;
                expecting = connectors.expectsEvents();
                if (agent != null) agent.tend(events);
                tended = true;
            }
            if (expecting || !on.isEmpty() || events.bound(ProactiveEventSources.CONNECTOR)) {
                if (due(now)) {
                    polledAt = now;
                    connectors.pull(this::publish);
                    failures = 0;
                }
            } else {
                // The next binding is served at once rather than a whole interval later; a trigger at the next look.
                polledAt = 0;
            }
        } catch (Throwable failure) {
            failures++;
            System.err.println("Connector events not read: " + message(failure));
        }
        try {
            if (!on.isEmpty()) connectors.poll(on, this::publish);
        } catch (Throwable failure) {
            System.err.println("Connected apps not polled: " + message(failure));
        }
        try {
            // An app that just reported may have reported less than happened there; every tend looks anyway.
            if (agent != null && !on.isEmpty() && (tended || !reported.isEmpty())) agent.recheck(reported, connectors::presence);
        } catch (Throwable failure) {
            System.err.println("Feed cards not checked at their source: " + message(failure));
        }
    }

    private void publish(org.json.JSONObject event) throws Exception {
        reported.add(event.optString("app"));
        try {
            events.connectorEvent(event);
        } catch (IllegalArgumentException malformed) {
            // The event itself cannot be published, now or later: it is passed over, not offered again.
            System.err.println("Connector event not published: " + malformed.getMessage());
        }
    }

    private static String message(Throwable failure) {
        return failure instanceof Connectors.Failure known ? known.code : failure.getMessage();
    }

    private boolean due(long now) {
        // A clock set back counts as time passed.
        if (polledAt == 0 || now < polledAt) return true;
        long wait = expecting || !on.isEmpty() ? POLL_MS : IDLE_POLL_MS;
        if (failures > 0) wait = Math.max(wait, Math.min(MAX_RETRY_MS, POLL_MS << Math.min(failures, 4)));
        return now - polledAt >= wait;
    }
}

package org.agentos.lab;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;

/**
 * Debounce and cooldown for the `device_context` source. Android reports a raw state change the moment
 * it happens (a loose charging cable or a car head unit reconnecting fires several in a second); the
 * agent should hear about a transition only once the new state has held for {@link #SETTLE_MS}, and at
 * most once per {@link #COOLDOWN_MS} per channel.
 *
 * <p>A channel is one signal (and, for Bluetooth, one device). {@link #observe} records the latest raw
 * state; {@link #due} (called from the bus timer every second) releases transitions that settled. A
 * state that flips back to the last published state before it settles is discarded, so a flap produces
 * no event at all. State lives in memory only: after a task-service restart the first settled state of
 * each channel is published once more, which costs at most one extra event.
 */
final class DeviceContextGate {
    static final long SETTLE_MS = 10_000, COOLDOWN_MS = 60_000;
    static final int MAX_CHANNELS = 64;

    /** One raw observation waiting to settle, with the normalized event it becomes. */
    record Observation(String producer, String channel, String state, String matchKey, JSONObject payload, long at) {}

    /** A settled transition ready to publish: the observation plus the state it replaced. */
    record Transition(Observation observation, String previous, long settledAt) {}

    private final Map<String, String> published = new HashMap<>();
    private final Map<String, Long> publishedAt = new HashMap<>();
    private final Map<String, Observation> pending = new HashMap<>();

    /** Record a raw state. Returns {@code unchanged} (already the published state) or {@code settling}. */
    synchronized String observe(Observation observation) {
        String channel = observation.channel();
        if (observation.state().equals(published.get(channel))) {
            pending.remove(channel);
            return "unchanged";
        }
        Observation waiting = pending.get(channel);
        // The same state reported again keeps its first observation time: it settles from when it began.
        if (waiting != null && waiting.state().equals(observation.state())) return "settling";
        if (waiting == null && pending.size() >= MAX_CHANNELS) return "capacity";
        pending.put(channel, observation);
        return "settling";
    }

    /** Transitions whose state held for {@link #SETTLE_MS} and whose channel is out of cooldown, oldest first. */
    synchronized List<Transition> due(long now) {
        List<Transition> ready = new ArrayList<>();
        for (Iterator<Map.Entry<String, Observation>> it = pending.entrySet().iterator(); it.hasNext(); ) {
            Observation observation = it.next().getValue();
            String channel = observation.channel();
            long last = publishedAt.getOrDefault(channel, Long.MIN_VALUE / 2);
            if (now < Math.max(observation.at() + SETTLE_MS, last + COOLDOWN_MS)) continue;
            it.remove();
            // Bounded memory: forgetting old channels only means their next settled state is published again.
            if (published.size() >= 4 * MAX_CHANNELS && !published.containsKey(channel)) { published.clear(); publishedAt.clear(); }
            ready.add(new Transition(observation, published.getOrDefault(channel, "unknown"), now));
            published.put(channel, observation.state());
            publishedAt.put(channel, now);
        }
        ready.sort((a, b) -> Long.compare(a.observation().at(), b.observation().at()));
        return ready;
    }

    /** Observations still waiting to settle. For tests and diagnostics. */
    synchronized int pending() { return pending.size(); }
}

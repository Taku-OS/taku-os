package org.agentos.lab;

import org.json.JSONObject;

/**
 * The resolved System AI configuration, kept for a short time so one Live connect or one voice
 * credential read does not re-read Settings.Global several times. Local writes and Settings change
 * events drop it at once; the TTL bounds how long a change nobody reported can stay unseen.
 * No lock is held while loading, so a loader may take other locks or write settings.
 */
final class SystemAiConfigCache {
    interface Clock { long now(); }
    interface Loader { JSONObject load() throws Exception; }

    private final long ttlMillis;
    private final Clock clock;
    private String value;
    private long until;
    private long generation;

    SystemAiConfigCache(long ttlMillis, Clock clock) {
        this.ttlMillis = ttlMillis;
        this.clock = clock;
    }

    /** Returns a copy the caller may change. */
    JSONObject get(Loader loader) throws Exception {
        long started;
        synchronized (this) {
            if (value != null && clock.now() < until) return new JSONObject(value);
            started = generation;
        }
        JSONObject loaded = loader.load();
        String text = loaded.toString();
        synchronized (this) {
            // A write or change event during the load may not be in what was read.
            if (started == generation) {
                value = text;
                until = clock.now() + ttlMillis;
            }
        }
        return new JSONObject(text);
    }

    synchronized void invalidate() {
        generation++;
        value = null;
    }
}

package org.agentos.lab;

import java.io.IOException;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/** Frame/owner state machine. The Android adapter supplies independently checked system facts. */
final class ForegroundSession {
    record State(int uid, int user, String app, String activity, String window, long keys, long focus,
                 int width, int height, int rotation, String protection) {
        void requireSafe() throws IOException {
            if (!"OK".equals(protection)) throw new IOException(protection);
            if (uid < 0 || user < 0 || app.isBlank() || window.isBlank() || width <= 0 || height <= 0
                    || rotation < 0 || rotation > 3 || keys < 0 || focus < 0)
                throw new IOException("FOREGROUND_UNAVAILABLE");
        }
    }
    record Frame(String id, String owner, State state, String content, long expires, long epoch) {}
    private final AtomicLong epoch = new AtomicLong();
    private volatile String owner = "";
    private volatile State state;
    private volatile String reason = "NOT_STARTED";
    private Frame frame;
    private long startedEpoch;

    synchronized Frame observed(String actor, State current, String content, long now) throws IOException {
        current.requireSafe();
        frame = new Frame(UUID.randomUUID().toString(), actor, current, content, now + 30_000, epoch.get());
        return frame;
    }
    synchronized Frame requireFrame(String actor, String id, State current, String content, long now) throws IOException {
        current.requireSafe();
        if (frame == null || !Objects.equals(actor, frame.owner()) || !Objects.equals(id, frame.id()))
            throw new IOException("FRAME_UNKNOWN");
        if (frame.epoch() != epoch.get()) throw new IOException("FRAME_REVOKED");
        if (now >= frame.expires()) throw new IOException("FRAME_EXPIRED");
        if (!frame.state().equals(current) || !frame.content().equals(content)) throw new IOException("FRAME_CHANGED");
        return frame;
    }
    synchronized void start(String actor, String id, State current, String content, long now) throws IOException {
        requireFrame(actor, id, current, content, now);
        if (!owner.isEmpty() && !owner.equals(actor)) throw new IOException("FOREGROUND_BUSY");
        state = current;
        startedEpoch = frame.epoch();
        owner = actor;
        reason = "WORKING";
    }
    synchronized long consume(String actor, String id, State current, String content, long now) throws IOException {
        requireOwner(actor, current);
        requireFrame(actor, id, current, content, now);
        frame = null; // Even an uncertain input result may never replay this frame.
        return startedEpoch;
    }
    void requireOwner(String actor, State current) throws IOException {
        current.requireSafe();
        if (owner.isEmpty() || !owner.equals(actor) || epoch.get() != startedEpoch)
            throw new IOException("FOREGROUND_NOT_OWNED");
        if (!current.equals(state)) {
            stop("FOREGROUND_CHANGED");
            throw new IOException("FOREGROUND_CHANGED");
        }
    }
    void requireEpoch(long expected) throws IOException {
        if (owner.isEmpty() || epoch.get() != expected) throw new IOException("FOREGROUND_STOPPED");
    }
    // Stop never waits for an input/capture lock. In-flight multi-event actions see this epoch.
    void stop(String why) { epoch.incrementAndGet(); owner = ""; reason = why; }
    String owner() { return epoch.get() == startedEpoch ? owner : ""; }
    String reason() { return reason; }
    State state() { return state; }
}

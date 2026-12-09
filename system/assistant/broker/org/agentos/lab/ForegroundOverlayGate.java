package org.agentos.lab;

import java.util.function.Supplier;

/**
 * Serializes every broker call to the Take Over overlay ({@code foreground/overlay}) and owns the
 * overlay owner. Android-free so host tests cover it.
 *
 * <p>Pixel 9 regression: start() showed the overlay and published its owner before
 * SESSION.start() ran. The protection monitor saw "overlay shown, no session owner", forked a
 * hide, and that {@code active:false} reached the app after the session had started. The next
 * heartbeat then found the controls gone and revoked the turn as TAKEN_OVER.
 *
 * <p>Calls run one at a time under one lock, so a hide and a heartbeat cannot reach the app out
 * of order. While a start is in flight, idle cleanup never hides its overlay; the start itself
 * hides on failure.
 */
final class ForegroundOverlayGate {
    interface Call<T> { T run() throws Exception; }
    interface Hide { void run(String owner) throws Exception; }

    private final Object lock = new Object();
    private String owner = "";
    private String starting = "";

    String owner() { synchronized (lock) { return owner; } }

    /** One overlay call (heartbeat or dispatch check), never interleaved with another. */
    <T> T call(Call<T> overlay) throws Exception { synchronized (lock) { return overlay.run(); } }

    /** Shows the overlay for a start in progress; idle cleanup leaves it alone until finish(). */
    <T> T begin(String actor, Call<T> show) throws Exception {
        synchronized (lock) {
            starting = actor;
            try {
                T shown = show.run();
                owner = actor;
                return shown;
            } catch (Exception failure) {
                starting = "";
                throw failure;
            }
        }
    }

    /** The start has either set the session owner or hidden its overlay. */
    void finish() { synchronized (lock) { starting = ""; } }

    /** Hides the overlay unconditionally (Stop, a failed start). */
    void hide(Hide hide) throws Exception {
        synchronized (lock) {
            if (owner.isEmpty()) return;
            hide.run(owner);
            owner = "";
        }
    }

    /** Hides an overlay that no session owns and no start is setting up. */
    boolean hideIfIdle(Supplier<String> sessionOwner, Hide hide) throws Exception {
        synchronized (lock) {
            if (!starting.isEmpty() || owner.isEmpty() || !sessionOwner.get().isEmpty()) return false;
            hide.run(owner);
            owner = "";
            return true;
        }
    }
}

/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island;

/**
 * When a notification-pipeline render should recompute the island's lock-screen exposure. The pipeline
 * renders often while the keyguard shows, and each recompute asks every notification-backed activity
 * for its redaction (and, for a separate work challenge, whether that profile is locked). So: only
 * while the keyguard shows and the store holds notification-backed activities, at most one recompute
 * pending at a time, and the island re-renders only when the exposure signature differs from what it
 * last rendered. Main thread only; pure Java for host tests.
 */
public final class IslandLockScreenRefresh {
    private boolean pending;
    private String rendered;

    /** A pipeline render happened: whether to post a recompute now. */
    public boolean request(boolean keyguardShowing, boolean notificationBacked) {
        if (!keyguardShowing || !notificationBacked || pending) return false;
        pending = true;
        return true;
    }

    /**
     * The posted recompute runs with the current exposure [signature]: whether the island must render
     * it. Afterwards a new render may be requested again.
     */
    public boolean run(String signature) {
        pending = false;
        return !signature.equals(rendered);
    }

    /** The island rendered with this exposure [signature]. */
    public void rendered(String signature) {
        rendered = signature;
    }

    /** The island rendered for another reason; the next recompute renders whatever it finds. */
    public void invalidate() {
        rendered = null;
    }

    public boolean pending() {
        return pending;
    }
}

// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import java.util.concurrent.atomic.AtomicInteger;

/** Metadata only. A permission result can authorize one still-visible user action, never media by itself. */
final class MeetingLookPermissionGate {
    enum Action { VOICE, PREVIEW }
    static final class Intent {
        final Action action;
        final String draft;
        final int requestCode;
        private boolean resolved, granted;
        Intent(Action action, String draft, int requestCode) {
            this.action = action; this.draft = draft; this.requestCode = requestCode;
        }
        boolean granted() { return resolved && granted; }
    }
    private static final AtomicInteger CODES = new AtomicInteger();
    private Intent pending;

    Intent begin(Action action, String draft) {
        if (pending != null || action == null || draft == null || draft.length() > 1000 || draft.indexOf('\u0000') >= 0)
            throw new IllegalStateException("invalid_permission_intent");
        // Distinct codes also reject an old Activity's callback after a new page or request starts.
        pending = new Intent(action, draft, 0x5000 + (CODES.getAndIncrement() & 0x1fff));
        return pending;
    }
    boolean resolve(int requestCode, boolean granted) {
        if (pending == null || pending.requestCode != requestCode || pending.resolved) return false;
        pending.resolved = true; pending.granted = granted; return true;
    }
    boolean waiting() { return pending != null; }
    boolean voiceWaiting() { return pending != null && pending.action == Action.VOICE; }
    String actionName() { return pending == null ? "" : pending.action == Action.VOICE ? "voice" : "preview"; }
    Intent takeResolved(boolean visible, boolean resumed, boolean unlocked) {
        if (pending == null || !pending.resolved || !visible || !resumed || !unlocked) return null;
        Intent result = pending; pending = null; return result;
    }
    Intent cancel() { Intent result = pending; pending = null; return result; }
}

// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

/** Monotonic session/phase gate. No Android dependency, pixels, credentials or persistence. */
final class CallTryOnState {
    // A brief producer/IPC pause must not retire a healthy session. Keep this below
    // the native bridge's four-second source watchdog; old frames still expire sooner.
    static final long WAIT_MS = 25_000L, CLOUD_MS = 60_000L, STALL_MS = 3_000L;
    static final long FRAME_MAX_AGE_MS = 750L;
    final long waitMs, cloudMs, stallMs;
    CallTryOnState() { this(WAIT_MS, CLOUD_MS, STALL_MS); }
    CallTryOnState(long waitMs, long cloudMs, long stallMs) {
        if (waitMs < 1 || cloudMs < 1 || stallMs < 1) throw new IllegalArgumentException();
        this.waitMs = waitMs; this.cloudMs = cloudMs; this.stallMs = stallMs;
    }
    private long epoch, segment, waitingUntil, cloudUntil, lastSourceAt, begunAt, phaseStartedAt, hardUntil, handoffAt;
    private boolean active, sourceSeen, cloudStarted, handoffWaiting, external, restoreConfirmed, awaitingCameraRelease;
    private boolean previewMode, callPhase, handoffUsed, shoppingRecovery;
    private int recoveries;
    static final int MAX_EXTERNAL_RECOVERIES = 2;

    /** Legacy direct-call sessions keep one 60-second first-source budget. */
    synchronized long begin(long now) { return begin(now, false); }
    synchronized long begin(long now, boolean preview) {
        if (active) throw new IllegalStateException("already_running");
        active = true; sourceSeen = false; cloudStarted = false;
        handoffWaiting = external = restoreConfirmed = awaitingCameraRelease = false; recoveries = 0;
        previewMode = preview; callPhase = !preview; handoffUsed = shoppingRecovery = false;
        begunAt = now; phaseStartedAt = handoffAt = -1;
        // Preview + one explicit 25-second handoff + call; all initial waits and recoveries count here.
        hardUntil = preview ? now + cloudMs * 2 + waitMs : Long.MAX_VALUE;
        waitingUntil = now + waitMs; cloudUntil = 0; lastSourceAt = 0;
        ++segment;
        return ++epoch;
    }
    synchronized boolean accepts(long candidate) { return active && candidate == epoch; }
    synchronized long segment() { return segment; }
    synchronized boolean acceptsSegment(long candidate, long candidateSegment) {
        return accepts(candidate) && segment == candidateSegment;
    }
    synchronized boolean active() { return active; }
    static boolean freshFrame(long receivedAt, long now) {
        return now >= receivedAt && now - receivedAt <= FRAME_MAX_AGE_MS;
    }
    synchronized boolean source(long candidate, long now) {
        if (!accepts(candidate) || now >= hardUntil || (cloudStarted && now >= cloudUntil) ||
                (handoffWaiting && (!restoreConfirmed || awaitingCameraRelease)) ||
                ((!sourceSeen || handoffWaiting) && now >= waitingUntil) ||
                (sourceSeen && !handoffWaiting && now - lastSourceAt > stallMs)) return false;
        sourceSeen = true; handoffWaiting = false; lastSourceAt = now; return true;
    }
    /** Runs once for preview and once for the explicitly approved call phase, never for a rebind. */
    synchronized boolean startCloud(long candidate, long now) {
        if (!accepts(candidate) || !sourceSeen || cloudStarted || handoffWaiting || now >= hardUntil ||
                now - lastSourceAt > stallMs) return false;
        cloudStarted = true; phaseStartedAt = now; cloudUntil = Math.min(now + cloudMs, hardUntil); return true;
    }
    synchronized String expired(long candidate, long now) {
        if (!accepts(candidate)) return null;
        if (now >= hardUntil) return "session_wall_limit";
        if (cloudStarted && now >= cloudUntil) return "duration_complete";
        if (handoffWaiting) return now >= waitingUntil ?
                (awaitingCameraRelease ? "handoff_prepare_timeout" : "handoff_wait_timeout") : null;
        if (!sourceSeen && now >= waitingUntil) return "camera_wait_timeout";
        if (sourceSeen && now - lastSourceAt > stallMs) return "camera_stalled";
        return null;
    }
    synchronized boolean beginHandoff(long candidate, long now) {
        if (!accepts(candidate) || !previewMode || handoffUsed || !cloudStarted || !sourceSeen ||
                handoffWaiting || expired(candidate, now) != null) return false;
        handoffUsed = true; callPhase = true; handoffAt = now;
        // Synchronously retire the preview phase before any queued preview deadline/token callback runs.
        cloudStarted = false; cloudUntil = 0; phaseStartedAt = -1;
        invalidateSegment(now); awaitingCameraRelease = true; return true;
    }
    synchronized boolean confirmRestore(long candidate, long candidateSegment, boolean restored) {
        if (!acceptsSegment(candidate, candidateSegment) || !handoffWaiting || !restored) return false;
        restoreConfirmed = true; return true;
    }
    synchronized boolean completeHandoff(long candidate, long now) {
        if (!accepts(candidate) || !handoffWaiting || !restoreConfirmed || !awaitingCameraRelease || expired(candidate, now) != null) return false;
        external = true; awaitingCameraRelease = false;
        // Slow exact-bridge restoration/CameraDevice.onClosed must not consume the user
        // window for opening the target camera. Only this one-shot explicit release may reset it.
        waitingUntil = Math.min(now + waitMs, hardUntil); return true;
    }
    /** Only the confirmed shopping flow may recover its own camera without a cross-app handoff. */
    synchronized boolean allowShoppingRecovery(long candidate) {
        if (!accepts(candidate) || !previewMode || callPhase || handoffUsed) return false;
        shoppingRecovery = true; return true;
    }
    /** Finite recovery preserves the current cloud deadline; network/provider failures never enter here. */
    synchronized boolean beginExternalRecovery(long candidate, long expectedSegment, long now) {
        return beginExternalRecovery(candidate, expectedSegment, now, false);
    }
    synchronized boolean beginExternalRecovery(long candidate, long expectedSegment, long now, boolean requireStall) {
        if (!acceptsSegment(candidate, expectedSegment) || (!external && !shoppingRecovery) || handoffWaiting || !cloudStarted ||
                now >= hardUntil || now >= cloudUntil || recoveries >= MAX_EXTERNAL_RECOVERIES ||
                (requireStall && !"camera_stalled".equals(expired(candidate, now)))) return false;
        recoveries++; invalidateSegment(now); return true;
    }
    private void invalidateSegment(long now) {
        ++segment; handoffWaiting = true; restoreConfirmed = awaitingCameraRelease = false;
        waitingUntil = Math.min(now + waitMs, hardUntil);
        if (cloudStarted) waitingUntil = Math.min(waitingUntil, cloudUntil);
    }
    synchronized boolean handoffWaiting() { return active && handoffWaiting; }
    synchronized boolean previewMode() { return previewMode; }
    synchronized String phase() { return callPhase ? "call" : "preview"; }
    synchronized int recoveries() { return recoveries; }
    synchronized long waitingRemaining(long now) { return Math.max(0, Math.min(waitingUntil, hardUntil) - now); }
    synchronized long cloudRemaining(long now) { return Math.max(0, Math.min(cloudStarted ? cloudUntil : now + cloudMs, hardUntil) - now); }
    synchronized long runAge(long now) { return Math.max(0, now - begunAt); }
    synchronized long phaseAge(long now) { return phaseStartedAt < 0 ? 0 : Math.max(0, now - phaseStartedAt); }
    synchronized long handoffAge(long now) { return handoffAt < 0 ? 0 : Math.max(0, now - handoffAt); }
    synchronized long sourceAge(long now) { return sourceSeen ? Math.max(0, now - lastSourceAt) : -1; }
    synchronized long hardRemaining(long now) { return hardUntil == Long.MAX_VALUE ? -1 : Math.max(0, hardUntil - now); }
    synchronized boolean stop(long candidate) {
        if (!accepts(candidate)) return false;
        active = false; ++epoch; ++segment; return true;
    }
    synchronized boolean stopSegment(long candidate, long candidateSegment) {
        return acceptsSegment(candidate, candidateSegment) && stop(candidate);
    }
}

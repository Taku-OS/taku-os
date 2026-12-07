// SPDX-License-Identifier: Apache-2.0
package org.agentos.hardware;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Every camera stream and every actuator port is held through a lease. A lease that misses its heartbeat
 * expires, and expiring, closing or emergency-stopping a lease always runs its safe stop (for a servo bus:
 * write the registered torque-off frame, then close the port) before the resource is released.
 *
 * Actuator resources are exclusive and need a recorded user confirmation for that caller and resource.
 * While the device is locked no new camera or actuator lease is granted, and locking revokes camera
 * leases. An emergency stop revokes everything and stays latched until the user clears it.
 */
public final class Leases {
    public static final String KIND_CAMERA = "camera.stream";
    public static final String KIND_SERIAL = "serial";
    public static final long MIN_TTL_MS = 200;
    public static final long MAX_TTL_MS = 10_000;

    /** Brings the resource to a safe state. Must not block for long; failures are recorded, not thrown. */
    public interface SafeStop {
        void run() throws Exception;
    }

    public static final class Lease {
        public final String id;
        public final String kind;
        public final String resource;
        public final int uid;
        public final boolean actuator;
        final long ttlNanos;
        final SafeStop safeStop;
        long lastBeat;
        /** Still being set up (e.g. the camera is opening): revocable, but its TTL has not started. */
        boolean pending;

        Lease(String id, String kind, String resource, int uid, boolean actuator, long ttlNanos, SafeStop safeStop, long now) {
            this.id = id;
            this.kind = kind;
            this.resource = resource;
            this.uid = uid;
            this.actuator = actuator;
            this.ttlNanos = ttlNanos;
            this.safeStop = safeStop;
            this.lastBeat = now;
        }
    }

    /** What an emergency stop did, for the audit log and the UI. */
    public static final class StopReport {
        public final List<String> revoked = new ArrayList<>();
        public final List<String> failed = new ArrayList<>();
        public long elapsedNanos;
    }

    private final Clock clock;
    private final Map<String, Lease> leases = new LinkedHashMap<>();
    private final Set<String> confirmations = new HashSet<>();
    private long nextId = 1;
    private boolean locked;
    private String estopReason;

    public Leases(Clock clock) {
        this.clock = clock;
    }

    public synchronized void confirm(int uid, String resource) {
        confirmations.add(uid + "|" + resource);
    }

    public Lease open(String kind, String resource, int uid, boolean actuator, long ttlMs, SafeStop safeStop) throws HardwareError {
        return open(kind, resource, uid, actuator, ttlMs, safeStop, false);
    }

    /**
     * Like {@link #open} but the TTL does not run until {@link #activate}: setup that waits on hardware
     * cannot expire the lease, while an emergency stop, locking or close still revoke it.
     */
    public Lease openPending(String kind, String resource, int uid, boolean actuator, long ttlMs, SafeStop safeStop) throws HardwareError {
        return open(kind, resource, uid, actuator, ttlMs, safeStop, true);
    }

    /** Starts the TTL from now. False when the lease was revoked meanwhile. */
    public synchronized boolean activate(String id) {
        return activate(id, 0);
    }

    /**
     * Starts the TTL, but allows at least [firstWindowMs] until the first heartbeat (e.g. for a caller
     * to start the process that opens the stream). Later heartbeats get the normal TTL.
     */
    public synchronized boolean activate(String id, long firstWindowMs) {
        Lease lease = leases.get(id);
        if (lease == null) return false;
        lease.pending = false;
        long extra = Math.max(0, firstWindowMs * 1_000_000L - lease.ttlNanos);
        lease.lastBeat = clock.nanos() + extra;
        return true;
    }

    private Lease open(String kind, String resource, int uid, boolean actuator, long ttlMs, SafeStop safeStop, boolean pending) throws HardwareError {
        if (ttlMs < MIN_TTL_MS || ttlMs > MAX_TTL_MS) throw new HardwareError(HardwareError.INVALID_ARGUMENT, "ttlMs out of range");
        synchronized (this) {
            if (estopReason != null) throw new HardwareError(HardwareError.ESTOP_ACTIVE, estopReason);
            if (locked && (actuator || KIND_CAMERA.equals(kind))) throw new HardwareError(HardwareError.DEVICE_LOCKED, "unlock the phone first");
            if (actuator && !confirmations.contains(uid + "|" + resource)) {
                throw new HardwareError(HardwareError.CONFIRMATION_REQUIRED, "the user has not confirmed physical control of " + resource);
            }
            if (actuator) {
                for (Lease held : leases.values()) {
                    if (held.actuator && held.resource.equals(resource)) throw new HardwareError(HardwareError.RESOURCE_BUSY, resource + " is held by " + held.id);
                }
            }
            Lease lease = new Lease("L" + nextId++, kind, resource, uid, actuator, ttlMs * 1_000_000L, safeStop, clock.nanos());
            lease.pending = pending;
            leases.put(lease.id, lease);
            return lease;
        }
    }

    public synchronized void heartbeat(String id) throws HardwareError {
        Lease lease = leases.get(id);
        if (lease == null) throw new HardwareError(HardwareError.LEASE_NOT_FOUND, id);
        long now = clock.nanos();
        if (!lease.pending && now - lease.lastBeat > lease.ttlNanos) throw new HardwareError(HardwareError.LEASE_EXPIRED, id);
        lease.lastBeat = now;
    }

    /** Checks the lease before each actuator write or frame read. */
    public synchronized Lease require(String id, int uid) throws HardwareError {
        if (estopReason != null) throw new HardwareError(HardwareError.ESTOP_ACTIVE, estopReason);
        Lease lease = leases.get(id);
        if (lease == null || lease.uid != uid) throw new HardwareError(HardwareError.LEASE_NOT_FOUND, id);
        if (!lease.pending && clock.nanos() - lease.lastBeat > lease.ttlNanos) throw new HardwareError(HardwareError.LEASE_EXPIRED, id);
        return lease;
    }

    public synchronized boolean owns(String id, int uid) {
        Lease lease = leases.get(id);
        return lease != null && lease.uid == uid;
    }

    public boolean close(String id) {
        Lease lease;
        synchronized (this) {
            lease = leases.remove(id);
        }
        if (lease == null) return false;
        runSafeStop(lease, null);
        return true;
    }

    /** Watchdog pass: expires every lease that missed its heartbeat and runs its safe stop. Returns the expired ids. */
    public List<String> expireOverdue() {
        List<Lease> overdue = new ArrayList<>();
        synchronized (this) {
            long now = clock.nanos();
            leases.values().removeIf(lease -> {
                if (lease.pending || now - lease.lastBeat <= lease.ttlNanos) return false;
                overdue.add(lease);
                return true;
            });
        }
        List<String> ids = new ArrayList<>();
        for (Lease lease : overdue) {
            runSafeStop(lease, null);
            ids.add(lease.id);
        }
        return ids;
    }

    /** Locking the device revokes camera leases; actuator leases keep running under their own watchdog. */
    public List<String> setLocked(boolean locked) {
        List<Lease> camera = new ArrayList<>();
        synchronized (this) {
            this.locked = locked;
            if (locked) {
                leases.values().removeIf(lease -> {
                    if (!KIND_CAMERA.equals(lease.kind)) return false;
                    camera.add(lease);
                    return true;
                });
            }
        }
        List<String> ids = new ArrayList<>();
        for (Lease lease : camera) {
            runSafeStop(lease, null);
            ids.add(lease.id);
        }
        return ids;
    }

    /** Revokes every lease and refuses new ones until {@link #clearEmergencyStop()}. Safe stops run actuators first. */
    public StopReport emergencyStop(String reason) {
        long start = clock.nanos();
        List<Lease> all;
        synchronized (this) {
            estopReason = reason == null || reason.isEmpty() ? "emergency stop" : reason;
            all = new ArrayList<>(leases.values());
            leases.clear();
            confirmations.clear();
        }
        all.sort((a, b) -> Boolean.compare(b.actuator, a.actuator));
        StopReport report = new StopReport();
        for (Lease lease : all) runSafeStop(lease, report);
        report.elapsedNanos = clock.nanos() - start;
        return report;
    }

    /** Only the user clears an emergency stop (GUI or the same provider call from UID 0/1000/2000). */
    public synchronized void clearEmergencyStop() {
        estopReason = null;
    }

    public synchronized String emergencyStopReason() {
        return estopReason;
    }

    public synchronized List<Lease> snapshot() {
        return new ArrayList<>(leases.values());
    }

    /** Milliseconds until the lease expires without a heartbeat; negative once overdue, -1 if unknown. */
    public synchronized long expiresInMs(String id) {
        Lease lease = leases.get(id);
        if (lease == null) return -1;
        return (lease.lastBeat + lease.ttlNanos - clock.nanos()) / 1_000_000L;
    }

    public synchronized boolean emergencyStopped() {
        return estopReason != null;
    }

    public synchronized int size() {
        return leases.size();
    }

    private static void runSafeStop(Lease lease, StopReport report) {
        try {
            if (lease.safeStop != null) lease.safeStop.run();
            if (report != null) report.revoked.add(lease.id);
        } catch (Exception error) {
            if (report != null) report.failed.add(lease.id + ": " + error.getMessage());
        }
    }
}

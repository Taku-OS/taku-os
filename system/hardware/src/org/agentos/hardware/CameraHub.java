// SPDX-License-Identifier: Apache-2.0
package org.agentos.hardware;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * One owner of the back camera, fanning one capture session out to every consumer.
 *
 * Two kinds of output exist. Consumer surfaces (Live Talk's MediaCodec input surface, handed over
 * Binder with a death token) are present only while their owner is attached; when the owner process
 * dies the hub drops its output so nobody else notices. The frame reader (`ImageReader`) is configured
 * whenever the camera is open, so snapshots and agent streams never need a new session: they only add
 * or remove the reader from the repeating request.
 *
 * Changing the set of surfaces reconfigures the session (a short frame gap, the device stays open);
 * changing who listens only rewrites the repeating request. The device closes when nobody needs it.
 */
public final class CameraHub {
    public static final String READER = "reader";

    /** Camera2 as the hub uses it. On device: CameraManager/CameraDevice/CameraCaptureSession on one handler thread. */
    public interface Backend {
        void open() throws HardwareError;

        /** createCaptureSession(SessionConfiguration(REGULAR, outputs)); consumer outputs use their id. */
        void configure(List<String> outputs) throws HardwareError;

        /** setRepeatingRequest with exactly these targets; an empty list stops the repeating request. */
        void repeat(List<String> targets) throws HardwareError;

        void close();

        /**
         * Whether a consumer's output can still be configured. A consumer whose registration was already
         * removed (its release is queued) is pruned instead of failing every later configuration.
         */
        default boolean available(String consumerId) {
            return true;
        }
    }

    /** Told about changes the hub decided itself; never about changes its caller asked for. */
    public interface Listener {
        /** A change failed beyond repair: the device closed and every registration was dropped. */
        void lost(String reason);

        /** A consumer's output was no longer available and was pruned; its owner should be told. */
        default void pruned(String consumerId) {}
    }

    private final Backend backend;
    private final Listener listener;
    private boolean open;
    /** Copies for readers that must never wait on a camera operation (the watchdog, the indicator, status). */
    private volatile boolean openView;
    private volatile int readersView;
    private volatile int consumersView;
    private int recoveries;
    /** Set when a failed recovery dropped every output; reported once the hub lock is released. */
    private String pendingLoss;
    /** Consumers pruned during a change; reported once the hub lock is released. */
    private final List<String> pendingPruned = new ArrayList<>();
    private List<String> configured = List.of();
    private List<String> repeating = List.of();
    private final Set<String> consumers = new LinkedHashSet<>();
    private final Set<String> readers = new LinkedHashSet<>();

    public CameraHub(Backend backend, Listener listener) {
        this.backend = backend;
        this.listener = listener;
    }

    /** A process attached its own surface (Live Talk's encoder). [id] names the output in [Backend.configure]. */
    public void attach(String id) throws HardwareError {
        if (READER.equals(id)) throw new HardwareError(HardwareError.INVALID_ARGUMENT, "reserved output id");
        try {
            synchronized (this) {
                consumers.add(id);
                try {
                    apply();
                } catch (HardwareError error) {
                    consumers.remove(id);
                    rollback();
                    throw error;
                }
            }
        } finally {
            reportLoss();
        }
    }

    /** Detach on request, or from the consumer's Binder death notification: the session drops its orphaned output. */
    public void detach(String id) throws HardwareError {
        try {
            synchronized (this) {
                if (!consumers.remove(id)) return;
                try {
                    apply();
                } catch (HardwareError error) {
                    rollback();
                    throw error;
                }
            }
        } finally {
            reportLoss();
        }
    }

    /** A snapshot request or a stream lease wants frames from the reader. */
    public void subscribe(String leaseId) throws HardwareError {
        try {
            synchronized (this) {
                readers.add(leaseId);
                try {
                    apply();
                } catch (HardwareError error) {
                    readers.remove(leaseId);
                    rollback();
                    throw error;
                }
            }
        } finally {
            reportLoss();
        }
    }

    public void unsubscribe(String leaseId) throws HardwareError {
        try {
            synchronized (this) {
                if (!readers.remove(leaseId)) return;
                try {
                    apply();
                } catch (HardwareError error) {
                    rollback();
                    throw error;
                }
            }
        } finally {
            reportLoss();
        }
    }

    /**
     * After a failed change: bring the device in line with what remains registered (one more attempt),
     * or close it and drop every registration, reporting the loss. Never leaves a device open that no
     * registration owns, and never a published state that differs from the device.
     */
    private void rollback() {
        try {
            apply();
        } catch (HardwareError stillFailing) {
            closeDevice();
            consumers.clear();
            readers.clear();
            if (pendingLoss == null) pendingLoss = stillFailing.code;
            publish();
        }
    }

    private void reportLoss() {
        String reason;
        List<String> pruned;
        synchronized (this) {
            reason = pendingLoss;
            pendingLoss = null;
            pruned = new ArrayList<>(pendingPruned);
            pendingPruned.clear();
        }
        for (String id : pruned) listener.pruned(id);
        if (reason != null) listener.lost(reason);
    }

    /**
     * The camera is gone (reported by Camera2 to the caller): forget every output and registration. The
     * caller owns telling consumers and readers, so this does not call the listener.
     */
    public void disconnected(String reason) {
        synchronized (this) {
            backend.close();
            open = false;
            configured = List.of();
            repeating = List.of();
            consumers.clear();
            readers.clear();
            publish();
        }
    }

    public boolean isOpen() {
        return openView;
    }

    public synchronized List<String> outputs() {
        return configured;
    }

    public synchronized List<String> consumers() {
        return List.copyOf(consumers);
    }

    /** How often a failed reconfiguration was repaired by reopening the device. */
    public synchronized int recoveries() {
        return recoveries;
    }

    /** Lock-free. */
    public int consumerCount() {
        return consumersView;
    }

    /** Lock-free. */
    public int readers() {
        return readersView;
    }

    public synchronized List<String> targets() {
        return repeating;
    }

    private void publish() {
        openView = open;
        readersView = readers.size();
        consumersView = consumers.size();
    }

    private void apply() throws HardwareError {
        try {
            applyLocked();
        } finally {
            publish();
        }
    }

    private void applyLocked() throws HardwareError {
        boolean needed = !consumers.isEmpty() || !readers.isEmpty();
        if (!needed) {
            if (open) {
                backend.close();
                open = false;
                configured = List.of();
                repeating = List.of();
            }
            return;
        }
        try {
            reconcile();
        } catch (HardwareError wedged) {
            // A consumer that stopped taking buffers can wedge a reconfiguration. Start the device over
            // once with the outputs that remain; a second failure is a real loss for everyone.
            closeDevice();
            recoveries++;
            try {
                reconcile();
            } catch (HardwareError lost) {
                closeDevice();
                throw lost;
            }
        }
    }

    private void closeDevice() {
        backend.close();
        open = false;
        configured = List.of();
        repeating = List.of();
    }

    /**
     * Releases the camera whatever is registered. The broker calls this after an emergency stop has
     * revoked every lease and consumer, so anything still here has no owner.
     */
    public synchronized void shutdown() {
        if (open) closeDevice();
        consumers.clear();
        readers.clear();
        publish();
    }

    /**
     * Drops every registration not in [owned] and brings the device in line (closing it when nothing is
     * left). Used after an emergency stop with the owners that exist when it runs, so a request admitted
     * after the stop was cleared keeps its camera.
     */
    public void retainOnly(java.util.Set<String> owned) {
        try {
            synchronized (this) {
                consumers.removeIf(id -> !owned.contains(id));
                readers.removeIf(id -> !owned.contains(id));
                try {
                    apply();
                } catch (HardwareError error) {
                    rollback();
                }
            }
        } finally {
            reportLoss();
        }
    }

    private void reconcile() throws HardwareError {
        consumers.removeIf(id -> {
            if (backend.available(id)) return false;
            pendingPruned.add(id);
            return true;
        });
        if (consumers.isEmpty() && readers.isEmpty()) {
            if (open) closeDevice();
            return;
        }
        if (!open) {
            backend.open();
            open = true;
        }
        List<String> outputs = new ArrayList<>(consumers);
        outputs.add(READER);
        if (!outputs.equals(configured)) {
            backend.configure(outputs);
            configured = List.copyOf(outputs);
            repeating = List.of();
        }
        List<String> targets = new ArrayList<>(consumers);
        if (!readers.isEmpty()) targets.add(READER);
        if (!targets.equals(repeating)) {
            backend.repeat(targets);
            repeating = List.copyOf(targets);
        }
    }
}

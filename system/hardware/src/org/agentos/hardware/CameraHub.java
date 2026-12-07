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
    }

    /** Told when the camera is lost for everyone (another client with higher priority, sensor privacy, error). */
    public interface Listener {
        void lost(String reason);
    }

    private final Backend backend;
    private final Listener listener;
    private boolean open;
    /** Copies for readers that must never wait on a camera operation (the watchdog, the indicator, status). */
    private volatile boolean openView;
    private volatile int readersView;
    private volatile int consumersView;
    private int recoveries;
    private List<String> configured = List.of();
    private List<String> repeating = List.of();
    private final Set<String> consumers = new LinkedHashSet<>();
    private final Set<String> readers = new LinkedHashSet<>();

    public CameraHub(Backend backend, Listener listener) {
        this.backend = backend;
        this.listener = listener;
    }

    /** A process attached its own surface (Live Talk's encoder). [id] names the output in [Backend.configure]. */
    public synchronized void attach(String id) throws HardwareError {
        if (READER.equals(id)) throw new HardwareError(HardwareError.INVALID_ARGUMENT, "reserved output id");
        consumers.add(id);
        try {
            apply();
        } catch (HardwareError error) {
            consumers.remove(id);
            throw error;
        }
    }

    /** Detach on request, or from the consumer's Binder death notification: the session drops its orphaned output. */
    public synchronized void detach(String id) throws HardwareError {
        if (consumers.remove(id)) apply();
    }

    /** A snapshot request or a stream lease wants frames from the reader. */
    public synchronized void subscribe(String leaseId) throws HardwareError {
        readers.add(leaseId);
        try {
            apply();
        } catch (HardwareError error) {
            readers.remove(leaseId);
            throw error;
        }
    }

    public synchronized void unsubscribe(String leaseId) throws HardwareError {
        if (readers.remove(leaseId)) apply();
    }

    /** CameraDevice.StateCallback.onDisconnected/onError: every consumer loses the camera at once. */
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
        listener.lost(reason);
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
            // once with the outputs that remain; a second failure is a real loss.
            backend.close();
            open = false;
            configured = List.of();
            repeating = List.of();
            recoveries++;
            reconcile();
        }
    }

    private void reconcile() throws HardwareError {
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

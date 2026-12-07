// SPDX-License-Identifier: Apache-2.0
package org.agentos.hardware;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * One owner of the back camera, fanning one capture session out to every consumer.
 *
 * Two kinds of output exist. The Live encoder surface (MediaCodec input, at most 720p, the encoder
 * itself drops to 2 fps) is present only while Live Talk shares the camera. The frame reader
 * (`ImageReader`, YUV_420_888) is configured whenever the camera is open, so snapshots and agent streams
 * never need a new session: they only add or remove the reader from the repeating request.
 *
 * Changing the set of surfaces reconfigures the session (a short frame gap, the device stays open);
 * changing who listens only rewrites the repeating request. The device closes when nobody needs it.
 */
public final class CameraHub {
    public static final String ENCODER = "encoder";
    public static final String READER = "reader";

    /** Camera2 as the hub uses it. On device: CameraManager/CameraDevice/CameraCaptureSession on one handler thread. */
    public interface Backend {
        void open() throws HardwareError;

        /** createCaptureSession(SessionConfiguration(REGULAR, outputs)) */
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
    private List<String> configured = List.of();
    private List<String> repeating = List.of();
    private boolean encoder;
    private final Set<String> readers = new LinkedHashSet<>();

    public CameraHub(Backend backend, Listener listener) {
        this.backend = backend;
        this.listener = listener;
    }

    public synchronized void attachEncoder() throws HardwareError {
        encoder = true;
        apply();
    }

    public synchronized void detachEncoder() throws HardwareError {
        encoder = false;
        apply();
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
            encoder = false;
            readers.clear();
        }
        listener.lost(reason);
    }

    public synchronized boolean isOpen() {
        return open;
    }

    public synchronized List<String> outputs() {
        return configured;
    }

    public synchronized List<String> targets() {
        return repeating;
    }

    private void apply() throws HardwareError {
        boolean needed = encoder || !readers.isEmpty();
        if (!needed) {
            if (open) {
                backend.close();
                open = false;
                configured = List.of();
                repeating = List.of();
            }
            return;
        }
        if (!open) {
            backend.open();
            open = true;
        }
        List<String> outputs = new ArrayList<>();
        if (encoder) outputs.add(ENCODER);
        outputs.add(READER);
        if (!outputs.equals(configured)) {
            backend.configure(outputs);
            configured = List.copyOf(outputs);
            repeating = List.of();
        }
        List<String> targets = new ArrayList<>();
        if (encoder) targets.add(ENCODER);
        if (!readers.isEmpty()) targets.add(READER);
        if (!targets.equals(repeating)) {
            backend.repeat(targets);
            repeating = List.copyOf(targets);
        }
    }
}

// SPDX-License-Identifier: Apache-2.0
package org.agentos.hardware;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The one hardware owner in this process: the camera hub, every lease, the watchdog and the emergency
 * stop. The provider, the island notification and the confirm screen all act through this object, so
 * the GUI and agents share the same state and checks.
 *
 * Lifecycle rules:
 * - Admission (emergency stop, lock) and registration of a lease or consumer happen together under
 *   {@link #state}; the emergency stop and lock transitions take the same lock, so nothing registers
 *   after a stop has swept the registrations.
 * - Camera2 work never runs under {@link #state}. After it returns, the registration is checked again
 *   under the lock; a registration revoked meanwhile is undone and the call fails.
 * - Every camera reader (snapshot or stream) is revocable: revoking stops its frames at once, wakes
 *   whoever waits on it, cancels its pipe writer and then releases the camera off the safety thread.
 */
final class HardwareBroker {
    static final String TAG = "TakuHardware";
    static final String CAMERA = "camera:back";
    static final long WATCHDOG_MS = 50;
    static final long SNAPSHOT_WAIT_MS = 4000;
    static final long SNAPSHOT_KEEP_MS = 60_000;
    static final long SNAPSHOT_WRITE_MS = 10_000;
    /** Time to open a stream URI after it is handed out (starting `content read` can take seconds). */
    static final long STREAM_OPEN_WINDOW_MS = 10_000;
    static final int MAX_CONSUMERS = 2;
    /**
     * A consumer that stops taking buffers (frozen, hung) stalls the shared repeating request for everyone.
     * When agent readers get no frame for this long while consumers are attached, the consumers are dropped.
     */
    static final long STALL_MS = 2500;
    private static final Uri PERMISSIONS = Uri.parse("content://org.agentos.assistant.permissions");

    private static HardwareBroker instance;

    static synchronized HardwareBroker get(Context context) {
        if (instance == null) instance = new HardwareBroker(context.getApplicationContext());
        return instance;
    }

    /** One end-to-end pipe: the read end goes to the caller, the broker writes the sink. */
    static final class Pipe {
        final ParcelFileDescriptor read;
        final FrameSink sink;

        Pipe(ParcelFileDescriptor read, FrameSink sink) {
            this.read = read;
            this.sink = sink;
        }
    }

    interface Pipes {
        Pipe create() throws IOException;
    }

    static final class Consumer {
        final String id;
        final int uid;
        final Surface surface;
        final IBinder token;
        final Messenger events;
        IBinder.DeathRecipient death;
        int lostBuffers;

        Consumer(String id, int uid, Surface surface, IBinder token, Messenger events) {
            this.id = id;
            this.uid = uid;
            this.surface = surface;
            this.token = token;
            this.events = events;
        }
    }

    /** A snapshot or stream reading frames; owned by its lease. */
    static final class Reader {
        final String id;
        final FrameFanout.Subscriber subscriber;
        volatile boolean revoked;
        /** Why a stop, lock or loss revoked this request; null when it ended on its own (normal cleanup). */
        volatile String revokedBy;
        /** Set before the request's own cleanup, so that cleanup is not mistaken for a revocation. */
        volatile boolean finishing;
        StreamWriter writer;

        Reader(String id, FrameFanout.Subscriber subscriber) {
            this.id = id;
            this.subscriber = subscriber;
        }
    }

    static final class Snapshot {
        final int uid;
        final byte[] record;
        final long expiresAt;

        Snapshot(int uid, byte[] record, long expiresAt) {
            this.uid = uid;
            this.record = record;
            this.expiresAt = expiresAt;
        }
    }

    final Context context;
    final Leases leases;
    final FrameFanout fanout = new FrameFanout();
    final Camera2Backend camera;
    final CameraHub hub;
    final AccessGate gate;
    volatile Pipes pipes = PipeSink::create;
    /** Admission and registration; see the class comment. Never held across Camera2 work. */
    private final Object state = new Object();
    private final Map<String, Consumer> consumers = new ConcurrentHashMap<>();
    private final Map<String, Reader> readers = new ConcurrentHashMap<>();
    private final Map<String, Snapshot> snapshots = new ConcurrentHashMap<>();
    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "hardware-watchdog"));
    /** Camera changes started by safety paths run here, so the watchdog and the emergency stop never wait on Camera2. */
    private final ExecutorService cameraOps = Executors.newSingleThreadExecutor(r -> new Thread(r, "hardware-camera-ops"));
    private final SecureRandom random = new SecureRandom();
    private int nextConsumer = 1;
    private volatile boolean locked;
    private volatile String lastLoss = "";
    private volatile JSONObject lastStop;
    /** When the reader last went from no subscribers to some; stall checks start from here. */
    private volatile long readerSinceNanos;

    private HardwareBroker(Context context) {
        this.context = context;
        Clock clock = SystemClock::elapsedRealtimeNanos;
        leases = new Leases(clock);
        camera = new Camera2Backend(context, id -> {
            Consumer consumer = consumers.get(id);
            return consumer == null ? null : consumer.surface;
        }, fanout, reason -> new Thread(() -> cameraLost(reason), "hardware-camera-lost").start());
        hub = new CameraHub(camera, new CameraHub.Listener() {
            @Override public void lost(String reason) {
                new Thread(() -> cameraLost(reason), "hardware-camera-lost").start();
            }

            @Override public void pruned(String consumerId) {
                // Its surface became invalid while its process lives on (e.g. a codec swap): release it
                // and its slot, and tell it, instead of leaving it registered without frames.
                Consumer consumer = consumers.get(consumerId);
                if (consumer != null) dropConsumer(consumer, "CONSUMER_DIED");
            }
        });
        camera.onBufferLost(this::consumerBufferLost);
        gate = new AccessGate(this::permissionCenterAllows, this::trustedUid);
        watchdog.scheduleWithFixedDelay(this::tick, WATCHDOG_MS, WATCHDOG_MS, TimeUnit.MILLISECONDS);
    }

    // ---- caller identity ----

    /** Agents, ADB and platform-signed (or same-certificate) system components. */
    boolean trustedUid(int uid) {
        if (uid == 0 || uid == Process.SYSTEM_UID || uid == Process.SHELL_UID || uid == Process.myUid()) return true;
        PackageManager pm = context.getPackageManager();
        String[] packages = pm.getPackagesForUid(uid);
        if (packages == null) return false;
        for (String name : packages) {
            if (pm.checkSignatures("android", name) == PackageManager.SIGNATURE_MATCH) return true;
            if (pm.checkSignatures(context.getPackageName(), name) == PackageManager.SIGNATURE_MATCH) return true;
        }
        return false;
    }

    private boolean permissionCenterAllows(int uid, String scope) throws Exception {
        long token = Binder.clearCallingIdentity();
        try {
            JSONObject request = new JSONObject().put("uid", uid).put("scope", scope);
            Bundle response = context.getContentResolver().call(PERMISSIONS, "check", request.toString(), null);
            if (response == null) return false;
            JSONObject result = new JSONObject(response.getString("result", "{}"));
            return result.optBoolean("ok") && result.optBoolean("allowed");
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    // ---- watchdog ----

    private void tick() {
        try {
            for (String id : leases.expireOverdue()) Log.i(TAG, "lease expired " + id);
            boolean nowLocked = context.getSystemService(KeyguardManager.class).isDeviceLocked();
            if (nowLocked != locked) setLocked(nowLocked);
            long now = SystemClock.elapsedRealtime();
            snapshots.values().removeIf(s -> s.expiresAt < now);
            checkStall();
            indicator();
        } catch (Throwable error) {
            Log.e(TAG, "watchdog", error);
        }
    }

    /** Locking revokes every camera lease and every camera consumer; actuator leases keep their watchdog. */
    private void setLocked(boolean nowLocked) {
        List<Consumer> dropped = new ArrayList<>();
        List<String> revoked;
        synchronized (state) {
            locked = nowLocked;
            revoked = leases.setLocked(nowLocked);
            if (nowLocked) dropped.addAll(removeAllConsumers());
        }
        for (Consumer consumer : dropped) releaseConsumer(consumer, "DEVICE_LOCKED");
        Log.i(TAG, "locked=" + nowLocked + " revoked=" + revoked + " consumers=" + dropped.size());
    }

    /** Three lost buffers in a row on one consumer's surface: that consumer is not taking frames. */
    private void consumerBufferLost(String id) {
        Consumer consumer = consumers.get(id);
        if (consumer == null) return;
        if (++consumer.lostBuffers < 3) return;
        Log.w(TAG, "consumer " + id + " lost " + consumer.lostBuffers + " buffers; dropping it");
        dropConsumer(consumer, "CONSUMER_STALLED");
    }

    /**
     * Fallback when Camera2 reports nothing: agent readers starve while consumers are attached. A fresh
     * subscription gets twice the time, since a session reconfiguration delays the first frame. Readers
     * stay alive meanwhile: their leases follow the reader's pipe, not the camera's frames.
     */
    private void checkStall() {
        if (hub.readers() == 0 || consumers.isEmpty()) return;
        long nowNanos = SystemClock.elapsedRealtimeNanos();
        long last = fanout.lastImageNanos;
        boolean flowing = last > readerSinceNanos;
        long since = flowing ? last : readerSinceNanos;
        long limit = (flowing ? STALL_MS : 2 * STALL_MS) * 1_000_000L;
        if (since == 0 || nowNanos - since < limit) return;
        Log.w(TAG, "no reader frame for " + (nowNanos - since) / 1_000_000L + " ms with " + consumers.size() + " consumer(s); dropping them");
        for (Consumer consumer : new ArrayList<>(consumers.values())) dropConsumer(consumer, "CONSUMER_STALLED");
        readerSinceNanos = nowNanos;
    }

    private void readerSubscribed() {
        if (hub.readers() == 1) readerSinceNanos = SystemClock.elapsedRealtimeNanos();
    }

    /** The camera is gone for everyone (device error, or a failed recovery dropped every output). */
    private void cameraLost(String reason) {
        lastLoss = reason;
        hub.disconnected(reason);
        List<Consumer> dropped;
        synchronized (state) {
            dropped = removeAllConsumers();
        }
        for (Consumer consumer : dropped) releaseConsumer(consumer, reason);
        for (Leases.Lease lease : leases.snapshot()) {
            if (Leases.KIND_CAMERA.equals(lease.kind)) leases.close(lease.id);
        }
        indicator();
    }

    // ---- status ----

    JSONObject status() throws Exception {
        JSONObject cameraState = new JSONObject()
                .put("open", hub.isOpen())
                .put("consumers", hub.consumerCount())
                .put("readers", hub.readers())
                .put("lastLoss", lastLoss);
        Size size = camera.size();
        if (size != null) cameraState.put("width", size.getWidth()).put("height", size.getHeight());
        return ok().put("estop", leases.emergencyStopped() ? leases.emergencyStopReason() : JSONObject.NULL)
                .put("locked", locked)
                .put("leases", new JSONArray(leaseList()))
                .put("camera", cameraState)
                .put("lastStop", lastStop == null ? JSONObject.NULL : lastStop);
    }

    List<JSONObject> leaseList() {
        List<JSONObject> out = new ArrayList<>();
        for (Leases.Lease lease : leases.snapshot()) {
            try {
                out.add(new JSONObject().put("leaseId", lease.id).put("kind", lease.kind).put("resource", lease.resource)
                        .put("uid", lease.uid).put("expiresInMs", leases.expiresInMs(lease.id)));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    JSONObject cameraInfo() throws Exception {
        JSONArray sizes = new JSONArray();
        for (Size s : camera.consumerSizes()) sizes.put(s.getWidth() + "x" + s.getHeight());
        return ok().put("consumerSizes", sizes).put("maxReaderLongSide", Camera2Backend.MAX_LONG_SIDE)
                .put("sensorOrientation", camera.sensorOrientation())
                .put("timestampSource", camera.timestampSource() == 1 ? "realtime" : camera.timestampSource() == 0 ? "unknown" : "not-open");
    }

    // ---- camera readers (snapshots and streams) ----

    /**
     * Admits and registers a reader in one step. The lease is pending: camera start-up cannot expire it,
     * but an emergency stop or locking revokes it like any other.
     */
    private Reader admitReader(int uid, String format, int fps, int queue, long ttlMs) throws HardwareError {
        synchronized (state) {
            if (leases.emergencyStopped()) throw new HardwareError(HardwareError.ESTOP_ACTIVE, leases.emergencyStopReason());
            if (locked) throw new HardwareError(HardwareError.DEVICE_LOCKED, "unlock the phone first");
            final Reader[] holder = new Reader[1];
            Leases.Lease lease = leases.openPending(Leases.KIND_CAMERA, CAMERA, uid, false, ttlMs, () -> revokeReader(holder[0]));
            Reader reader = new Reader(lease.id, new FrameFanout.Subscriber(format, fps, queue));
            holder[0] = reader;
            readers.put(reader.id, reader);
            fanout.add(reader.id, reader.subscriber);
            return reader;
        }
    }

    /** The lease's safe stop: frames stop now, waiters wake, the writer is cancelled, the camera is released later. */
    private void revokeReader(Reader reader) {
        if (reader == null) return;
        if (!reader.finishing && reader.revokedBy == null) {
            // Captured now: the stop or lock may be cleared again before the request looks.
            reader.revokedBy = leases.emergencyStopped() ? HardwareError.ESTOP_ACTIVE
                    : locked ? HardwareError.DEVICE_LOCKED : HardwareError.CAMERA_UNAVAILABLE;
        }
        reader.revoked = true;
        readers.remove(reader.id, reader);
        fanout.remove(reader.id);
        reader.subscriber.ring.close();
        StreamWriter writer;
        synchronized (reader) {
            writer = reader.writer;
        }
        if (writer != null) writer.cancel();
        cameraOps.execute(() -> {
            try { hub.unsubscribe(reader.id); } catch (HardwareError ignored) {}
            indicator();
        });
    }

    /** Starts the camera for [reader]; afterwards the registration must still stand, or it is undone. */
    private void startReader(Reader reader) throws HardwareError {
        try {
            hub.subscribe(reader.id);
        } catch (HardwareError error) {
            leases.close(reader.id);
            throw error;
        }
        readerSubscribed();
        indicator();
        if (reader.revoked) {
            // Revoked while the camera was starting; its release may have run before the subscribe did.
            try { hub.unsubscribe(reader.id); } catch (HardwareError ignored) {}
            indicator();
            throw revokedError(reader);
        }
    }

    private HardwareError revokedError(Reader reader) {
        String code = reader.revokedBy;
        if (code == null) return revokedError();
        return new HardwareError(code, HardwareError.ESTOP_ACTIVE.equals(code) ? "stopped while the camera request was in progress"
                : HardwareError.DEVICE_LOCKED.equals(code) ? "the phone was locked" : "the camera request was cancelled");
    }

    private HardwareError revokedError() {
        if (leases.emergencyStopped()) return new HardwareError(HardwareError.ESTOP_ACTIVE, leases.emergencyStopReason());
        if (locked) return new HardwareError(HardwareError.DEVICE_LOCKED, "the phone was locked");
        return new HardwareError(HardwareError.CAMERA_UNAVAILABLE, "the camera request was cancelled");
    }

    JSONObject snapshot(int uid, JSONObject request) throws Exception {
        gate.require(uid, AccessGate.SCOPE_CAMERA_READ);
        String format = format(request);
        Reader reader = admitReader(uid, format, 30, 1, 10_000);
        FrameRing.Frame frame = null;
        try {
            startReader(reader);
            FrameRing ring = reader.subscriber.ring;
            frame = ring.poll(SNAPSHOT_WAIT_MS);
            // The first frames after a cold open are often dark while auto-exposure settles; skip a few.
            if (frame != null && request.optBoolean("settle", true) && hub.readers() == 1 && !reader.revoked) {
                for (int i = 0; i < 4 && !reader.revoked; i++) {
                    FrameRing.Frame next = ring.poll(500);
                    if (next == null) break;
                    frame = next;
                }
            }
        } finally {
            reader.finishing = true;
            leases.close(reader.id);
            revokeReader(reader);
        }
        synchronized (state) {
            // Revoked by a stop, lock or loss while waiting (even if cleared again since): nothing is handed out.
            if (reader.revokedBy != null) throw revokedError(reader);
            if (leases.emergencyStopped() || locked) throw revokedError();
            if (frame == null) throw new HardwareError(HardwareError.CAMERA_UNAVAILABLE, "no frame within " + SNAPSHOT_WAIT_MS + " ms");
            String token = HexFormat.of().formatHex(bytes(12));
            snapshots.put(token, new Snapshot(uid, FrameRing.encode(frame), SystemClock.elapsedRealtime() + SNAPSHOT_KEEP_MS));
            return ok().put("uri", "content://org.agentos.hardware.open-access/camera/snapshot/" + token)
                    .put("width", frame.width).put("height", frame.height).put("format", format)
                    .put("bytes", frame.payload.length).put("timestampNanos", frame.timestampNanos);
        }
    }

    JSONObject streamOpen(int uid, JSONObject request) throws Exception {
        gate.require(uid, AccessGate.SCOPE_CAMERA_READ);
        String format = format(request);
        int fps = request.optInt("fps", 10);
        int queue = request.optInt("queue", 2);
        long ttl = request.optLong("ttlMs", 2000);
        if (fps < 1 || fps > 30 || queue < 1 || queue > 8) throw new HardwareError(HardwareError.INVALID_ARGUMENT, "fps 1-30, queue 1-8");
        if (ttl < Leases.MIN_TTL_MS || ttl > Leases.MAX_TTL_MS) throw new HardwareError(HardwareError.INVALID_ARGUMENT, "ttlMs out of range");
        Reader reader = admitReader(uid, format, fps, queue, ttl);
        startReader(reader);
        synchronized (state) {
            // The time to open the pipe starts now that the camera delivers, not when the request arrived.
            if (reader.revoked || !leases.activate(reader.id, STREAM_OPEN_WINDOW_MS)) throw revokedError(reader);
        }
        return ok().put("leaseId", reader.id).put("uri", "content://org.agentos.hardware.open-access/camera/stream/" + reader.id)
                .put("ttlMs", ttl).put("fps", fps).put("format", format);
    }

    JSONObject heartbeat(int uid, JSONObject request) throws Exception {
        String id = request.getString("leaseId");
        leases.require(id, uid);
        leases.heartbeat(id);
        return ok().put("expiresInMs", leases.expiresInMs(id));
    }

    JSONObject close(int uid, JSONObject request) throws Exception {
        String id = request.getString("leaseId");
        if (!leases.owns(id, uid)) throw new HardwareError(HardwareError.LEASE_NOT_FOUND, id);
        leases.close(id);
        return ok();
    }

    ParcelFileDescriptor openSnapshot(int uid, String token) throws Exception {
        Snapshot snapshot = snapshots.get(token);
        if (snapshot == null || snapshot.uid != uid || !snapshots.remove(token, snapshot)) {
            throw new HardwareError(HardwareError.LEASE_NOT_FOUND, "snapshot");
        }
        Pipe pipe = pipes.create();
        new Thread(() -> {
            if (!StreamWriter.writeOnce(pipe.sink, snapshot.record, SNAPSHOT_WRITE_MS)) Log.i(TAG, "snapshot reader closed or stalled");
        }, "hardware-snapshot").start();
        return pipe.read;
    }

    /**
     * One pipe per stream lease. The lease owns the writer: revoking the lease cancels it within one
     * slice and closes the pipe even if the reader holds it without reading.
     */
    ParcelFileDescriptor openStream(int uid, String id) throws Exception {
        Reader reader;
        Pipe pipe;
        StreamWriter writer;
        synchronized (state) {
            leases.require(id, uid);
            reader = readers.get(id);
            if (reader == null || reader.revoked) throw new HardwareError(HardwareError.LEASE_NOT_FOUND, id);
            synchronized (reader) {
                if (reader.writer != null) throw new HardwareError(HardwareError.RESOURCE_BUSY, "stream " + id + " is already open");
                leases.heartbeat(id);
                pipe = pipes.create();
                writer = new StreamWriter(reader.subscriber.ring, pipe.sink, new StreamWriter.Owner() {
                    @Override public boolean alive() {
                        return !reader.revoked && leases.owns(id, uid);
                    }

                    @Override public void healthy() {
                        try { leases.heartbeat(id); } catch (HardwareError expired) { /* the watchdog ends it */ }
                    }

                    @Override public void ended(String reason) {
                        Log.i(TAG, "stream " + id + " ended: " + reason);
                        leases.close(id);
                    }
                });
                reader.writer = writer;
            }
        }
        new Thread(writer, "hardware-stream-" + id).start();
        return pipe.read;
    }

    // ---- consumers (Live Talk's encoder surface) ----

    JSONObject attachConsumer(int uid, Bundle extras) throws Exception {
        if (!trustedUid(uid)) throw new HardwareError(HardwareError.PERMISSION_DENIED, "consumers must be system components");
        Surface surface = extras == null ? null : extras.getParcelable("surface", Surface.class);
        IBinder token = extras == null ? null : extras.getBinder("token");
        Messenger events = extras == null ? null : extras.getParcelable("events", Messenger.class);
        if (surface == null || !surface.isValid() || token == null) throw new HardwareError(HardwareError.INVALID_ARGUMENT, "surface and token are required");
        Consumer consumer;
        synchronized (state) {
            if (leases.emergencyStopped()) throw new HardwareError(HardwareError.ESTOP_ACTIVE, leases.emergencyStopReason());
            if (locked) throw new HardwareError(HardwareError.DEVICE_LOCKED, "unlock the phone first");
            if (consumers.size() >= MAX_CONSUMERS) throw new HardwareError(HardwareError.RESOURCE_BUSY, "too many consumers");
            consumer = new Consumer("C" + nextConsumer++, uid, surface, token, events);
            consumers.put(consumer.id, consumer);
        }
        String id = consumer.id;
        consumer.death = () -> {
            Log.i(TAG, "consumer " + id + " died; dropping its output");
            dropConsumer(consumer, "CONSUMER_DIED");
        };
        try {
            token.linkToDeath(consumer.death, 0);
        } catch (RemoteException alreadyDead) {
            consumers.remove(id, consumer);
            throw new HardwareError(HardwareError.INVALID_ARGUMENT, "the consumer is already gone");
        }
        try {
            hub.attach(id);
        } catch (HardwareError error) {
            consumers.remove(id, consumer);
            unlink(consumer);
            indicator();
            throw leases.emergencyStopped() || locked ? revokedError() : error;
        }
        boolean stands;
        synchronized (state) {
            stands = consumers.get(id) == consumer && !leases.emergencyStopped() && !locked;
        }
        if (!stands) {
            // Stopped, locked or dead while the camera was configuring; its release may have run first.
            consumers.remove(id, consumer);
            unlink(consumer);
            try { hub.detach(id); } catch (HardwareError ignored) {}
            indicator();
            throw revokedError();
        }
        indicator();
        return ok().put("consumerId", id);
    }

    JSONObject detachConsumer(int uid, JSONObject request) throws Exception {
        Consumer consumer = consumers.get(request.getString("consumerId"));
        if (consumer == null || consumer.uid != uid) throw new HardwareError(HardwareError.LEASE_NOT_FOUND, "consumer");
        dropConsumer(consumer, null);
        return ok();
    }

    private void dropConsumer(Consumer consumer, String reason) {
        boolean removed;
        synchronized (state) {
            removed = consumers.remove(consumer.id, consumer);
        }
        if (removed) releaseConsumer(consumer, reason);
    }

    /** Every reader and consumer currently registered. */
    private java.util.Set<String> owners() {
        synchronized (state) {
            java.util.Set<String> owned = new java.util.HashSet<>(readers.keySet());
            owned.addAll(consumers.keySet());
            return owned;
        }
    }

    /** Call with {@link #state} held. */
    private List<Consumer> removeAllConsumers() {
        List<Consumer> all = new ArrayList<>(consumers.values());
        for (Consumer consumer : all) consumers.remove(consumer.id, consumer);
        return all;
    }

    /** After removal from the registry: unlink, release the output off the safety thread, tell the consumer. */
    private void releaseConsumer(Consumer consumer, String reason) {
        unlink(consumer);
        cameraOps.execute(() -> {
            try { hub.detach(consumer.id); } catch (HardwareError error) { Log.w(TAG, "detach " + consumer.id, error); }
            indicator();
        });
        if (reason != null && consumer.events != null) {
            Message message = Message.obtain(null, 1);
            Bundle data = new Bundle();
            data.putString("reason", reason);
            message.setData(data);
            try { consumer.events.send(message); } catch (Exception ignored) {}
        }
    }

    private static void unlink(Consumer consumer) {
        try { if (consumer.death != null) consumer.token.unlinkToDeath(consumer.death, 0); } catch (Exception ignored) {}
    }

    // ---- emergency stop ----

    /**
     * Revokes every lease (actuator safe stops first) and every consumer under the admission lock, then,
     * off the safety thread, releases every camera output that no registration owns at that moment.
     * `elapsedMs` covers revocation; `cameraClosedMs` is filled in when Camera2 has closed.
     */
    JSONObject emergencyStop(String reason) throws Exception {
        long start = SystemClock.elapsedRealtimeNanos();
        Leases.StopReport report;
        List<Consumer> dropped;
        synchronized (state) {
            report = leases.emergencyStop(reason);
            dropped = removeAllConsumers();
        }
        for (Consumer consumer : dropped) releaseConsumer(consumer, "ESTOP");
        long elapsed = SystemClock.elapsedRealtimeNanos() - start;
        JSONObject stop = new JSONObject().put("reason", reason).put("revoked", new JSONArray(report.revoked))
                .put("failed", new JSONArray(report.failed)).put("elapsedMs", elapsed / 1e6);
        lastStop = stop;
        cameraOps.execute(() -> {
            // Release what nothing owns when this runs, not everything: the user may have cleared the
            // stop and an agent opened a new stream while slower camera work was still queued ahead.
            hub.retainOnly(owners());
            try { stop.put("cameraClosedMs", (SystemClock.elapsedRealtimeNanos() - start) / 1e6).put("cameraOpen", hub.isOpen()); }
            catch (Exception ignored) {}
            Log.w(TAG, "emergency stop: " + stop);
            indicator();
        });
        indicator();
        return ok().put("revoked", new JSONArray(report.revoked)).put("failed", new JSONArray(report.failed))
                .put("elapsedMs", elapsed / 1e6);
    }

    /** Anyone may ask; it only takes effect when the user confirms on screen. */
    JSONObject requestClear() throws Exception {
        if (!leases.emergencyStopped()) return ok().put("confirmed", true).put("pending", false);
        long token = Binder.clearCallingIdentity();
        try {
            context.startActivity(new Intent(context, ConfirmActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception blocked) {
            Log.w(TAG, "confirm screen not shown directly; the notification offers it", blocked);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
        return ok().put("confirmed", false).put("pending", true).put("message", "waiting for the user to confirm on screen");
    }

    void clearConfirmedByUser() {
        synchronized (state) {
            leases.clearEmergencyStop();
        }
        Log.i(TAG, "emergency stop cleared by the user");
        indicator();
    }

    // ---- indicator ----

    private volatile String shown = "";

    private void indicator() {
        String state = leases.emergencyStopped() ? "estop" : hub.isOpen() ? "camera:" + hub.readers() + ":" + hub.consumerCount() : "idle";
        if (state.equals(shown)) return;
        shown = state;
        HardwareService.update(context, state.startsWith("camera") ? hub.readers() : 0, hub.consumerCount(), leases.emergencyStopped(), hub.isOpen());
    }

    // ---- helpers ----

    private static String format(JSONObject request) throws HardwareError {
        String format = request.optString("format", FrameFanout.JPEG);
        if (!FrameFanout.JPEG.equals(format) && !FrameFanout.YUV.equals(format)) throw new HardwareError(HardwareError.INVALID_ARGUMENT, "format jpeg or yuv");
        return format;
    }

    private byte[] bytes(int n) {
        byte[] out = new byte[n];
        random.nextBytes(out);
        return out;
    }

    static JSONObject ok() throws Exception {
        return new JSONObject().put("ok", true);
    }
}

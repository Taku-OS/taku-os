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
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The one hardware owner in this process: the camera hub, every lease, the watchdog and the emergency
 * stop. The provider, the island notification and the confirm screen all act through this object, so
 * the GUI and agents share the same state and checks.
 */
final class HardwareBroker {
    static final String TAG = "TakuHardware";
    static final String CAMERA = "camera:back";
    static final long WATCHDOG_MS = 50;
    static final long SNAPSHOT_WAIT_MS = 4000;
    static final long SNAPSHOT_KEEP_MS = 60_000;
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
    private final Map<String, Consumer> consumers = new ConcurrentHashMap<>();
    private final Map<String, Snapshot> snapshots = new ConcurrentHashMap<>();
    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "hardware-watchdog"));
    /** Camera changes started by safety paths run here, so the watchdog and the emergency stop never wait on Camera2. */
    private final java.util.concurrent.ExecutorService cameraOps = Executors.newSingleThreadExecutor(r -> new Thread(r, "hardware-camera-ops"));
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
        }, fanout, this::cameraLost);
        hub = new CameraHub(camera, reason -> lastLoss = reason);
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
            if (nowLocked != locked) {
                locked = nowLocked;
                List<String> revoked = leases.setLocked(nowLocked);
                Log.i(TAG, "locked=" + nowLocked + " revoked=" + revoked);
            }
            long now = SystemClock.elapsedRealtime();
            snapshots.values().removeIf(s -> s.expiresAt < now);
            checkStall();
            indicator();
        } catch (Throwable error) {
            Log.e(TAG, "watchdog", error);
        }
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
     * subscription gets twice the time, since a session reconfiguration delays the first frame.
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

    private void cameraLost(String reason) {
        hub.disconnected(reason);
        for (Consumer consumer : new ArrayList<>(consumers.values())) dropConsumer(consumer, reason);
        // Every stream lease ends; its safe stop removes the subscriber.
        for (JSONObject lease : leaseList()) {
            if (Leases.KIND_CAMERA.equals(lease.optString("kind"))) leases.close(lease.optString("leaseId"));
        }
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

    // ---- snapshot and streams ----

    JSONObject snapshot(int uid, JSONObject request) throws Exception {
        gate.require(uid, AccessGate.SCOPE_CAMERA_READ);
        String format = format(request);
        Leases.Lease lease = leases.open(Leases.KIND_CAMERA, CAMERA, uid, false, 10_000, null);
        FrameFanout.Subscriber subscriber = new FrameFanout.Subscriber(format, 30, 1);
        FrameRing.Frame frame;
        try {
            fanout.add(lease.id, subscriber);
            hub.subscribe(lease.id);
            readerSubscribed();
            cameraChanged();
            // The first frames after a cold open are often dark while auto-exposure settles; skip a few.
            frame = subscriber.ring.poll(SNAPSHOT_WAIT_MS);
            if (frame != null && request.optBoolean("settle", true) && hub.readers() == 1) {
                for (int i = 0; i < 4; i++) {
                    FrameRing.Frame next = subscriber.ring.poll(500);
                    if (next == null) break;
                    frame = next;
                }
            }
        } finally {
            fanout.remove(lease.id);
            try { hub.unsubscribe(lease.id); } catch (HardwareError ignored) {}
            leases.close(lease.id);
            cameraChanged();
        }
        if (frame == null) throw new HardwareError(HardwareError.CAMERA_UNAVAILABLE, "no frame within " + SNAPSHOT_WAIT_MS + " ms");
        String token = HexFormat.of().formatHex(bytes(12));
        snapshots.put(token, new Snapshot(uid, FrameRing.encode(frame), SystemClock.elapsedRealtime() + SNAPSHOT_KEEP_MS));
        return ok().put("uri", "content://org.agentos.hardware.open-access/camera/snapshot/" + token)
                .put("width", frame.width).put("height", frame.height).put("format", format)
                .put("bytes", frame.payload.length).put("timestampNanos", frame.timestampNanos);
    }

    JSONObject streamOpen(int uid, JSONObject request) throws Exception {
        gate.require(uid, AccessGate.SCOPE_CAMERA_READ);
        String format = format(request);
        int fps = request.optInt("fps", 10);
        int queue = request.optInt("queue", 2);
        long ttl = request.optLong("ttlMs", 2000);
        if (fps < 1 || fps > 30 || queue < 1 || queue > 8) throw new HardwareError(HardwareError.INVALID_ARGUMENT, "fps 1-30, queue 1-8");
        final String[] id = new String[1];
        Leases.Lease lease = leases.open(Leases.KIND_CAMERA, CAMERA, uid, false, ttl, () -> {
            // Frames stop at once; the camera itself is released off the safety thread.
            fanout.remove(id[0]);
            cameraOps.execute(() -> {
                try { hub.unsubscribe(id[0]); } catch (HardwareError ignored) {}
                cameraChanged();
            });
        });
        id[0] = lease.id;
        fanout.add(lease.id, new FrameFanout.Subscriber(format, fps, queue));
        try {
            hub.subscribe(lease.id);
        } catch (HardwareError error) {
            leases.close(lease.id);
            throw error;
        }
        readerSubscribed();
        cameraChanged();
        return ok().put("leaseId", lease.id).put("uri", "content://org.agentos.hardware.open-access/camera/stream/" + lease.id)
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
        Snapshot snapshot = snapshots.remove(token);
        if (snapshot == null || snapshot.uid != uid) throw new HardwareError(HardwareError.LEASE_NOT_FOUND, "snapshot");
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        new Thread(() -> {
            try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                out.write(snapshot.record);
            } catch (IOException readerGone) {
                Log.i(TAG, "snapshot reader closed early");
            }
        }, "hardware-snapshot").start();
        return pipe[0];
    }

    /** Frames leave on a pipe. Each frame written counts as a heartbeat; a closed reader ends the lease. */
    ParcelFileDescriptor openStream(int uid, String id) throws Exception {
        leases.require(id, uid);
        FrameFanout.Subscriber subscriber = fanout.get(id);
        if (subscriber == null) throw new HardwareError(HardwareError.LEASE_NOT_FOUND, id);
        leases.heartbeat(id);
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        new Thread(() -> {
            long opened = SystemClock.elapsedRealtime();
            boolean first = true;
            try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                while (fanout.get(id) == subscriber) {
                    FrameRing.Frame frame = subscriber.ring.poll(250);
                    if (frame == null) continue;
                    if (first) {
                        first = false;
                        Log.i(TAG, "stream " + id + " first frame after " + (SystemClock.elapsedRealtime() - opened) + " ms");
                    }
                    FrameRing.write(out, frame);
                    try { leases.heartbeat(id); } catch (HardwareError expired) { break; }
                }
            } catch (IOException | InterruptedException readerGone) {
                Log.i(TAG, "stream " + id + " reader closed");
            } finally {
                if (fanout.get(id) == subscriber) leases.close(id);
            }
        }, "hardware-stream-" + id).start();
        return pipe[0];
    }

    // ---- consumers (Live Talk's encoder surface) ----

    JSONObject attachConsumer(int uid, Bundle extras) throws Exception {
        if (!trustedUid(uid)) throw new HardwareError(HardwareError.PERMISSION_DENIED, "consumers must be system components");
        if (leases.emergencyStopped()) throw new HardwareError(HardwareError.ESTOP_ACTIVE, leases.emergencyStopReason());
        if (locked) throw new HardwareError(HardwareError.DEVICE_LOCKED, "unlock the phone first");
        Surface surface = extras == null ? null : extras.getParcelable("surface", Surface.class);
        IBinder token = extras == null ? null : extras.getBinder("token");
        Messenger events = extras == null ? null : extras.getParcelable("events", Messenger.class);
        if (surface == null || !surface.isValid() || token == null) throw new HardwareError(HardwareError.INVALID_ARGUMENT, "surface and token are required");
        if (consumers.size() >= MAX_CONSUMERS) throw new HardwareError(HardwareError.RESOURCE_BUSY, "too many consumers");
        String id;
        synchronized (this) { id = "C" + nextConsumer++; }
        Consumer consumer = new Consumer(id, uid, surface, token, events);
        consumer.death = () -> {
            Log.i(TAG, "consumer " + id + " died; dropping its output");
            dropConsumer(consumer, "CONSUMER_DIED");
        };
        token.linkToDeath(consumer.death, 0);
        consumers.put(id, consumer);
        try {
            hub.attach(id);
        } catch (HardwareError error) {
            consumers.remove(id);
            token.unlinkToDeath(consumer.death, 0);
            throw error;
        }
        cameraChanged();
        return ok().put("consumerId", id);
    }

    JSONObject detachConsumer(int uid, JSONObject request) throws Exception {
        Consumer consumer = consumers.get(request.getString("consumerId"));
        if (consumer == null || consumer.uid != uid) throw new HardwareError(HardwareError.LEASE_NOT_FOUND, "consumer");
        dropConsumer(consumer, null);
        return ok();
    }

    private void dropConsumer(Consumer consumer, String reason) {
        if (consumers.remove(consumer.id) == null) return;
        try { consumer.token.unlinkToDeath(consumer.death, 0); } catch (Exception ignored) {}
        cameraOps.execute(() -> {
            try { hub.detach(consumer.id); } catch (HardwareError error) { Log.w(TAG, "detach " + consumer.id, error); }
            cameraChanged();
        });
        if (reason != null && consumer.events != null) {
            Message message = Message.obtain(null, 1);
            Bundle data = new Bundle();
            data.putString("reason", reason);
            message.setData(data);
            try { consumer.events.send(message); } catch (Exception ignored) {}
        }
        cameraChanged();
    }

    // ---- emergency stop ----

    /**
     * Revokes every lease (actuator safe stops run inline, first) and every consumer, then releases the
     * camera. `elapsedMs` covers revocation; `cameraClosedMs` is filled in when Camera2 has closed.
     */
    JSONObject emergencyStop(String reason) throws Exception {
        long start = SystemClock.elapsedRealtimeNanos();
        Leases.StopReport report = leases.emergencyStop(reason);
        for (Consumer consumer : new ArrayList<>(consumers.values())) dropConsumer(consumer, "ESTOP");
        long elapsed = SystemClock.elapsedRealtimeNanos() - start;
        JSONObject stop = new JSONObject().put("reason", reason).put("revoked", new JSONArray(report.revoked))
                .put("failed", new JSONArray(report.failed)).put("elapsedMs", elapsed / 1e6);
        lastStop = stop;
        cameraOps.execute(() -> {
            try { stop.put("cameraClosedMs", (SystemClock.elapsedRealtimeNanos() - start) / 1e6).put("cameraOpen", hub.isOpen()); }
            catch (Exception ignored) {}
            Log.w(TAG, "emergency stop: " + stop);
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
        leases.clearEmergencyStop();
        Log.i(TAG, "emergency stop cleared by the user");
        indicator();
    }

    // ---- indicator ----

    private void cameraChanged() {
        indicator();
    }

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

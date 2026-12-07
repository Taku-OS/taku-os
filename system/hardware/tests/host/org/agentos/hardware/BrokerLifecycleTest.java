// SPDX-License-Identifier: Apache-2.0
package org.agentos.hardware;

import android.content.Context;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Messenger;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * The production HardwareBroker against scripted Android stand-ins (tests/host/stubs): registration,
 * revocation, expiry, recovery and the data-plane writer. Camera2 timing and real pipe FDs are covered by
 * the emulator acceptance run, not here. Each case named Mxx failed on the first reviewed version.
 */
public final class BrokerLifecycleTest {
    private static int passed;

    /** A bounded in-memory pipe: writes wait (up to their timeout) for space, like a non-blocking pipe. */
    static final class TestSink implements FrameSink {
        final int capacity;
        final ByteArrayOutputStream delivered = new ByteArrayOutputStream();
        int buffered;
        volatile boolean readerGone;
        volatile boolean closed;
        volatile int writesAfterClose;

        TestSink(int capacity) { this.capacity = capacity; }

        @Override public synchronized int write(byte[] data, int offset, int length, long timeoutMs) {
            if (closed) { writesAfterClose++; return -1; }
            if (readerGone) return -1;
            long end = System.currentTimeMillis() + timeoutMs;
            while (buffered >= capacity) {
                long left = end - System.currentTimeMillis();
                if (left <= 0 || closed) return 0;
                try { wait(left); } catch (InterruptedException e) { return 0; }
            }
            int n = Math.min(length, capacity - buffered);
            delivered.write(data, offset, n);
            buffered += n;
            return n;
        }

        /** The reader takes everything buffered. */
        synchronized byte[] drain() {
            buffered = 0;
            notifyAll();
            return delivered.toByteArray();
        }

        @Override public boolean readerGone() { return readerGone; }

        @Override public synchronized void close() { closed = true; notifyAll(); }
    }

    public static void main(String[] args) throws Exception {
        run("snapshotHappyPath", BrokerLifecycleTest::snapshotHappyPath);
        run("liveAndStreamHappyPath", BrokerLifecycleTest::liveAndStreamHappyPath);
        run("m01StopDuringSnapshotWaitStopsCameraAndPublishesNothing", BrokerLifecycleTest::m01StopDuringSnapshotWaitStopsCameraAndPublishesNothing);
        run("m01LockDuringSnapshotWaitStopsCamera", BrokerLifecycleTest::m01LockDuringSnapshotWaitStopsCamera);
        run("m02LockDropsSurfaceConsumers", BrokerLifecycleTest::m02LockDropsSurfaceConsumers);
        run("m03DefaultStreamSurvivesFrozenConsumerAndRecovers", BrokerLifecycleTest::m03DefaultStreamSurvivesFrozenConsumerAndRecovers);
        run("m04FailedAttachLeavesNoOwnerlessCamera", BrokerLifecycleTest::m04FailedAttachLeavesNoOwnerlessCamera);
        run("m04FailedAttachKeepsExistingStream", BrokerLifecycleTest::m04FailedAttachKeepsExistingStream);
        run("m04PersistentFailureEndsEveryoneExplicitly", BrokerLifecycleTest::m04PersistentFailureEndsEveryoneExplicitly);
        run("m05SlowCameraStartStillHandsOutALiveStream", BrokerLifecycleTest::m05SlowCameraStartStillHandsOutALiveStream);
        run("m05StopDuringCameraStartFailsAndReleases", BrokerLifecycleTest::m05StopDuringCameraStartFailsAndReleases);
        run("m06StopBetweenAdmissionAndAttachWins", BrokerLifecycleTest::m06StopBetweenAdmissionAndAttachWins);
        run("m06DeathDuringAttachWins", BrokerLifecycleTest::m06DeathDuringAttachWins);
        run("m07StopCancelsBlockedWriterWithoutLaterBytes", BrokerLifecycleTest::m07StopCancelsBlockedWriterWithoutLaterBytes);
        run("m07StalledReaderExpiresAndWriterEnds", BrokerLifecycleTest::m07StalledReaderExpiresAndWriterEnds);
        run("readerClosingIdlePipeEndsLease", BrokerLifecycleTest::readerClosingIdlePipeEndsLease);
        run("secondOpenOfOneStreamIsRefused", BrokerLifecycleTest::secondOpenOfOneStreamIsRefused);
        run("staleConsumerIsPrunedNotFatal", BrokerLifecycleTest::staleConsumerIsPrunedNotFatal);
        run("unopenedStreamExpiresAfterItsWindow", BrokerLifecycleTest::unopenedStreamExpiresAfterItsWindow);
        run("m08CameraLossEndsOnceAndCameraWorksAgain", BrokerLifecycleTest::m08CameraLossEndsOnceAndCameraWorksAgain);
        run("m08HubLossEndsOnce", BrokerLifecycleTest::m08HubLossEndsOnce);
        run("m09StopClearThenNewStreamSurvivesQueuedRelease", BrokerLifecycleTest::m09StopClearThenNewStreamSurvivesQueuedRelease);
        run("m01StopAndClearDuringSettleStillRefused", BrokerLifecycleTest::m01StopAndClearDuringSettleStillRefused);
        run("m10PrunedConsumerIsToldAndFreesItsSlot", BrokerLifecycleTest::m10PrunedConsumerIsToldAndFreesItsSlot);
        System.out.println("broker lifecycle: " + passed + " checks passed");
        System.exit(0);
    }

    interface Case { void run() throws Exception; }

    /** Each case gets 30 s; a hang is reported as a failure of that case, not a stuck build. */
    static void run(String name, Case body) throws Exception {
        if (System.getenv("VERBOSE") != null) System.out.println("case " + name);
        ExecutorService runner = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "case-" + name); t.setDaemon(true); return t; });
        try {
            runner.submit(() -> { body.run(); return null; }).get(30, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException hung) {
            System.out.println("FAIL " + name + ": timed out");
            System.exit(1);
        } catch (java.util.concurrent.ExecutionException failed) {
            System.out.println("FAIL " + name + ": " + failed.getCause());
            failed.getCause().printStackTrace();
            System.exit(1);
        } finally {
            runner.shutdownNow();
        }
    }

    // ---- harness ----

    static Context context;
    static TestSink lastSink;

    static HardwareBroker broker() throws Exception {
        context = new Context();
        Constructor<HardwareBroker> ctor = HardwareBroker.class.getDeclaredConstructor(Context.class);
        ctor.setAccessible(true);
        HardwareBroker broker = ctor.newInstance(context);
        executor(broker, "watchdog").shutdownNow();
        broker.pipes = () -> {
            lastSink = new TestSink(1024 * 1024);
            return new HardwareBroker.Pipe(new android.os.ParcelFileDescriptor(), lastSink);
        };
        return broker;
    }

    static void smallPipes(HardwareBroker broker, int capacity) {
        broker.pipes = () -> {
            lastSink = new TestSink(capacity);
            return new HardwareBroker.Pipe(new android.os.ParcelFileDescriptor(), lastSink);
        };
    }

    static ExecutorService executor(HardwareBroker broker, String field) throws Exception {
        Field f = HardwareBroker.class.getDeclaredField(field);
        f.setAccessible(true);
        return (ExecutorService) f.get(broker);
    }

    static void tick(HardwareBroker broker) throws Exception {
        Method m = HardwareBroker.class.getDeclaredMethod("tick");
        m.setAccessible(true);
        m.invoke(broker);
    }

    /** Waits for queued camera work (releases run off the safety thread). */
    static void settle(HardwareBroker broker) throws Exception {
        executor(broker, "cameraOps").submit(() -> {}).get(3, TimeUnit.SECONDS);
    }

    /** Every case ends with a stop, so no writer thread outlives its case. */
    static void done(HardwareBroker broker) throws Exception {
        broker.emergencyStop("teardown");
        settle(broker);
        executor(broker, "cameraOps").shutdownNow();
    }

    @SuppressWarnings("unchecked")
    static StreamWriter writer(HardwareBroker broker, String id) throws Exception {
        Field f = HardwareBroker.class.getDeclaredField("readers");
        f.setAccessible(true);
        HardwareBroker.Reader reader = ((java.util.Map<String, HardwareBroker.Reader>) f.get(broker)).get(id);
        synchronized (reader) {
            return reader.writer;
        }
    }

    static Bundle surface(Binder token, Messenger events) {
        Bundle extras = new Bundle();
        extras.putParcelable("surface", new android.view.Surface());
        extras.putBinder("token", token);
        if (events != null) extras.putParcelable("events", events);
        return extras;
    }

    static FrameRing.Frame frame(int bytes) {
        return new FrameRing.Frame(1, SystemClock.elapsedRealtimeNanos(), 640, 480, FrameRing.FORMAT_JPEG, new byte[bytes]);
    }

    static void eventually(BooleanSupplier condition, String what) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) throw new AssertionError("timed out: " + what);
            Thread.sleep(5);
        }
        passed++;
    }

    static void check(boolean condition, String what) {
        if (!condition) throw new AssertionError(what);
        passed++;
    }

    static String code(Exception error) {
        Throwable cause = error;
        while (cause != null && !(cause instanceof HardwareError)) cause = cause.getCause();
        return cause == null ? error.toString() : ((HardwareError) cause).code;
    }

    interface Call { Object run() throws Exception; }

    static void refuses(String expected, Call call, String what) {
        try {
            call.run();
        } catch (Exception error) {
            check(expected.equals(code(error)), what + ": expected " + expected + ", got " + code(error));
            return;
        }
        throw new AssertionError(what + ": expected " + expected + ", call succeeded");
    }

    // ---- normal journeys ----

    static void snapshotHappyPath() throws Exception {
        HardwareBroker broker = broker();
        broker.camera.afterRepeat = () -> {
            FrameFanout.Subscriber sub = broker.fanout.get("L1");
            if (sub != null) sub.ring.offer(new FrameRing.Frame(11, SystemClock.elapsedRealtimeNanos(), 2, 2, FrameRing.FORMAT_JPEG, new byte[] {1, 2, 3}));
        };
        JSONObject shot = broker.snapshot(2000, new JSONObject().put("settle", false));
        String uri = shot.getString("uri");
        broker.openSnapshot(2000, uri.substring(uri.lastIndexOf('/') + 1));
        eventually(() -> lastSink.closed, "snapshot pipe written and closed");
        FrameRing.Frame got = FrameRing.read(new ByteArrayInputStream(lastSink.drain()));
        check(got.sequence == 11 && got.payload.length == 3, "snapshot record intact");
        settle(broker);
        check(!broker.hub.isOpen() && broker.leases.size() == 0, "camera closed after the snapshot");
        refuses(HardwareError.LEASE_NOT_FOUND, () -> broker.openSnapshot(2000, uri.substring(uri.lastIndexOf('/') + 1)), "snapshot URI is one-shot");
        done(broker);
    }

    static void liveAndStreamHappyPath() throws Exception {
        HardwareBroker broker = broker();
        Binder token = new Binder();
        String consumer = broker.attachConsumer(2000, surface(token, null)).getString("consumerId");
        String id = broker.streamOpen(2000, new JSONObject()).getString("leaseId");
        broker.openStream(2000, id);
        broker.fanout.get(id).ring.offer(frame(8192));
        eventually(() -> lastSink.delivered.size() == 36 + 8192, "first frame delivered");
        broker.detachConsumer(2000, new JSONObject().put("consumerId", consumer));
        settle(broker);
        broker.fanout.get(id).ring.offer(frame(8192));
        eventually(() -> lastSink.delivered.size() == 2 * (36 + 8192), "frames continue after Live detaches");
        check(broker.hub.isOpen() && broker.hub.consumerCount() == 0, "camera stays open for the agent");
        lastSink.readerGone = true;
        eventually(() -> broker.leases.size() == 0, "closing the reader ends the lease");
        settle(broker);
        check(!broker.hub.isOpen(), "and releases the camera");
        done(broker);
    }

    // ---- review findings ----

    static void m01StopDuringSnapshotWaitStopsCameraAndPublishesNothing() throws Exception {
        HardwareBroker broker = broker();
        ExecutorService call = Executors.newSingleThreadExecutor();
        Future<JSONObject> shot = call.submit(() -> broker.snapshot(2000, new JSONObject().put("settle", false)));
        eventually(() -> broker.hub.readers() == 1, "snapshot waiting for a frame");
        long started = System.nanoTime();
        broker.emergencyStop("test");
        try {
            shot.get(2, TimeUnit.SECONDS);
            throw new AssertionError("M01: snapshot succeeded after the emergency stop");
        } catch (java.util.concurrent.ExecutionException refused) {
            check(HardwareError.ESTOP_ACTIVE.equals(code(refused)), "M01: snapshot fails with ESTOP_ACTIVE, got " + code(refused));
        }
        check(System.nanoTime() - started < TimeUnit.MILLISECONDS.toNanos(1000), "M01: the waiting snapshot wakes at once");
        settle(broker);
        check(!broker.hub.isOpen() && broker.fanout.get("L1") == null, "M01: camera and subscriber released");
        call.shutdownNow();
        done(broker);
    }

    static void m01LockDuringSnapshotWaitStopsCamera() throws Exception {
        HardwareBroker broker = broker();
        ExecutorService call = Executors.newSingleThreadExecutor();
        Future<JSONObject> shot = call.submit(() -> broker.snapshot(2000, new JSONObject().put("settle", false)));
        eventually(() -> broker.hub.readers() == 1, "snapshot waiting");
        context.keyguard.locked = true;
        tick(broker);
        try {
            shot.get(2, TimeUnit.SECONDS);
            throw new AssertionError("M01: snapshot succeeded after locking");
        } catch (java.util.concurrent.ExecutionException refused) {
            check(HardwareError.DEVICE_LOCKED.equals(code(refused)), "M01: snapshot fails with DEVICE_LOCKED, got " + code(refused));
        }
        settle(broker);
        check(!broker.hub.isOpen(), "M01: camera released on lock");
        call.shutdownNow();
        done(broker);
    }

    static void m02LockDropsSurfaceConsumers() throws Exception {
        HardwareBroker broker = broker();
        Messenger events = new Messenger();
        Binder token = new Binder();
        broker.attachConsumer(2000, surface(token, events));
        String id = broker.streamOpen(2000, new JSONObject()).getString("leaseId");
        context.keyguard.locked = true;
        tick(broker);
        settle(broker);
        check(broker.hub.consumerCount() == 0 && broker.hub.readers() == 0 && !broker.hub.isOpen(), "M02: lock drops the Surface and the stream, camera closed");
        check(events.reasons.contains("DEVICE_LOCKED"), "M02: the consumer is told why");
        check(token.linked == null, "M02: death link released");
        check(!broker.leases.owns(id, 2000), "M02: stream lease revoked");
        refuses(HardwareError.DEVICE_LOCKED, () -> broker.attachConsumer(2000, surface(new Binder(), null)), "M02: no attach while locked");
        context.keyguard.locked = false;
        tick(broker);
        broker.attachConsumer(2000, surface(new Binder(), null));
        check(broker.hub.isOpen(), "M02: a new request reopens after unlock");
        done(broker);
    }

    static void m03DefaultStreamSurvivesFrozenConsumerAndRecovers() throws Exception {
        HardwareBroker broker = broker();
        Messenger events = new Messenger();
        broker.attachConsumer(2000, surface(new Binder(), events));
        // Exactly the documented defaults.
        String id = broker.streamOpen(2000, new JSONObject().put("fps", 10).put("queue", 2).put("ttlMs", 2000)).getString("leaseId");
        broker.openStream(2000, id);
        broker.fanout.lastImageNanos = SystemClock.elapsedRealtimeNanos();
        // Live freezes: no frames for anyone. Time passes beyond the TTL and the stall threshold.
        for (int i = 0; i < 6; i++) {
            SystemClock.advance(1000);
            Thread.sleep(StreamWriter.SLICE_MS * 2);
            tick(broker);
        }
        settle(broker);
        check(broker.leases.owns(id, 2000), "M03: the idle reader's lease survives the default TTL");
        check(broker.hub.consumerCount() == 0 && events.reasons.contains("CONSUMER_STALLED"), "M03: the frozen consumer is dropped");
        check(broker.hub.readers() == 1 && broker.hub.isOpen(), "M03: the agent reader still subscribed");
        broker.fanout.get(id).ring.offer(frame(100));
        eventually(() -> lastSink.delivered.size() == 136, "M03: the same reader gets new frames without reopening");
        done(broker);
    }

    static void m04FailedAttachLeavesNoOwnerlessCamera() throws Exception {
        HardwareBroker broker = broker();
        broker.camera.failConfigures = 10;
        refuses(HardwareError.CAMERA_UNAVAILABLE, () -> broker.attachConsumer(2000, surface(new Binder(), null)), "M04: attach fails");
        settle(broker);
        check(!broker.hub.isOpen() && !broker.camera.open && broker.hub.consumerCount() == 0, "M04: no ownerless camera, published state matches");
        done(broker);
    }

    static void m04FailedAttachKeepsExistingStream() throws Exception {
        HardwareBroker broker = broker();
        String id = broker.streamOpen(2000, new JSONObject().put("ttlMs", 10000)).getString("leaseId");
        broker.camera.failConfigures = 2;
        refuses(HardwareError.CAMERA_UNAVAILABLE, () -> broker.attachConsumer(2000, surface(new Binder(), null)), "M04: attach fails twice");
        check(broker.hub.isOpen() && broker.camera.open && broker.hub.readers() == 1 && broker.hub.consumerCount() == 0,
                "M04: the existing stream comes back on a fresh session");
        check(broker.leases.owns(id, 2000), "M04: its lease is untouched");
        done(broker);
    }

    static void m04PersistentFailureEndsEveryoneExplicitly() throws Exception {
        HardwareBroker broker = broker();
        String id = broker.streamOpen(2000, new JSONObject().put("ttlMs", 10000)).getString("leaseId");
        broker.camera.failConfigures = 20;
        refuses(HardwareError.CAMERA_UNAVAILABLE, () -> broker.attachConsumer(2000, surface(new Binder(), null)), "M04: attach fails for good");
        eventually(() -> !broker.leases.owns(id, 2000), "M04: the stream ends explicitly");
        settle(broker);
        check(!broker.hub.isOpen() && !broker.camera.open && broker.hub.readers() == 0, "M04: nothing left open");
        broker.camera.failConfigures = 0;
        broker.emergencyStop("after loss");
        settle(broker);
        check(!broker.camera.open, "M04: E-Stop after a loss leaves the camera closed");
        done(broker);
    }

    static void m05SlowCameraStartStillHandsOutALiveStream() throws Exception {
        HardwareBroker broker = broker();
        broker.camera.beforeOpen = () -> {
            SystemClock.advance(2100);
            broker.leases.expireOverdue();
        };
        JSONObject stream = broker.streamOpen(2000, new JSONObject());
        String id = stream.getString("leaseId");
        check(broker.leases.expiresInMs(id) > 9900, "M05: the open window starts when the stream is handed out");
        broker.openStream(2000, id);
        check(broker.leases.owns(id, 2000), "M05: the handed-out URI is readable");
        done(broker);
    }

    static void m05StopDuringCameraStartFailsAndReleases() throws Exception {
        HardwareBroker broker = broker();
        broker.camera.beforeOpen = () -> {
            try { broker.emergencyStop("during start"); } catch (Exception e) { throw new RuntimeException(e); }
        };
        refuses(HardwareError.ESTOP_ACTIVE, () -> broker.streamOpen(2000, new JSONObject()), "M05: stop during start fails the open");
        settle(broker);
        check(!broker.hub.isOpen() && broker.leases.size() == 0, "M05: and releases the camera");
        done(broker);
    }

    static void m06StopBetweenAdmissionAndAttachWins() throws Exception {
        HardwareBroker broker = broker();
        Binder token = new Binder() {
            @Override public void linkToDeath(IBinder.DeathRecipient recipient, int flags) throws android.os.RemoteException {
                super.linkToDeath(recipient, flags);
                try { broker.emergencyStop("interleaved"); } catch (Exception e) { throw new RuntimeException(e); }
            }
        };
        refuses(HardwareError.ESTOP_ACTIVE, () -> broker.attachConsumer(2000, surface(token, null)), "M06: attach after a completed stop fails");
        settle(broker);
        check(broker.hub.consumerCount() == 0 && !broker.hub.isOpen(), "M06: no new target, camera closed");
        check(token.linked == null, "M06: death link released");
        done(broker);
    }

    static void m06DeathDuringAttachWins() throws Exception {
        HardwareBroker broker = broker();
        Binder token = new Binder();
        broker.camera.beforeOpen = token::die;
        refuses(HardwareError.CAMERA_UNAVAILABLE, () -> broker.attachConsumer(2000, surface(token, null)), "M06: a consumer dying mid-attach is not attached");
        settle(broker);
        check(broker.hub.consumerCount() == 0 && !broker.hub.isOpen(), "M06: its output is gone");
        done(broker);
    }

    static void m07StopCancelsBlockedWriterWithoutLaterBytes() throws Exception {
        HardwareBroker broker = broker();
        smallPipes(broker, 1024);
        String id = broker.streamOpen(2000, new JSONObject()).getString("leaseId");
        broker.openStream(2000, id);
        TestSink sink = lastSink;
        broker.fanout.get(id).ring.offer(frame(8192));
        eventually(() -> sink.delivered.size() == 1024, "M07: pipe full, reader not reading");
        StreamWriter writer = writer(broker, id);
        broker.emergencyStop("pipe");
        eventually(writer::finished, "M07: the blocked writer ends within its slice");
        check(sink.closed, "M07: the pipe is closed");
        int before = sink.delivered.size();
        sink.drain();
        Thread.sleep(StreamWriter.SLICE_MS * 2);
        check(sink.delivered.size() == before && sink.writesAfterClose == 0, "M07: nothing written after the stop");
        done(broker);
    }

    static void m07StalledReaderExpiresAndWriterEnds() throws Exception {
        HardwareBroker broker = broker();
        smallPipes(broker, 1024);
        String id = broker.streamOpen(2000, new JSONObject()).getString("leaseId");
        broker.openStream(2000, id);
        TestSink sink = lastSink;
        broker.fanout.get(id).ring.offer(frame(8192));
        eventually(() -> sink.delivered.size() == 1024, "pipe full");
        Thread.sleep(StreamWriter.SLICE_MS * 3);
        SystemClock.advance(2500);
        tick(broker);
        check(!broker.leases.owns(id, 2000), "M07: a reader that stopped draining loses its lease");
        eventually(() -> sink.closed, "M07: and its writer closes the pipe");
        settle(broker);
        check(!broker.hub.isOpen(), "M07: camera released");
        done(broker);
    }

    static void readerClosingIdlePipeEndsLease() throws Exception {
        HardwareBroker broker = broker();
        String id = broker.streamOpen(2000, new JSONObject()).getString("leaseId");
        broker.openStream(2000, id);
        lastSink.readerGone = true;
        eventually(() -> !broker.leases.owns(id, 2000), "a closed reader ends an idle stream without waiting for frames");
        done(broker);
    }

    /** A dead consumer whose release is still queued must not break the next attach (seen on the emulator). */
    static void staleConsumerIsPrunedNotFatal() throws Exception {
        HardwareBroker broker = broker();
        Binder old = new Binder();
        broker.attachConsumer(2000, surface(old, null));
        executor(broker, "cameraOps").submit(() -> { try { Thread.sleep(300); } catch (InterruptedException ignored) {} });
        old.die();
        Messenger events = new Messenger();
        JSONObject fresh = broker.attachConsumer(2000, surface(new Binder(), events));
        check(fresh.getBoolean("ok") && events.reasons.isEmpty(), "a new consumer attaches while the old one's release is queued");
        settle(broker);
        check(broker.hub.consumerCount() == 1 && broker.hub.isOpen(), "only the new consumer remains");
        done(broker);
    }

    static void unopenedStreamExpiresAfterItsWindow() throws Exception {
        HardwareBroker broker = broker();
        String id = broker.streamOpen(2000, new JSONObject()).getString("leaseId");
        SystemClock.advance(HardwareBroker.STREAM_OPEN_WINDOW_MS - 500);
        tick(broker);
        check(broker.leases.owns(id, 2000), "a slow-starting reader can still open the stream");
        SystemClock.advance(1000);
        tick(broker);
        check(!broker.leases.owns(id, 2000), "a stream nobody opens expires after its window");
        settle(broker);
        check(!broker.hub.isOpen(), "and releases the camera");
        done(broker);
    }

    static long lostThreadsAlive() {
        return Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().equals("hardware-camera-lost") && t.isAlive()).count();
    }

    static void m08CameraLossEndsOnceAndCameraWorksAgain() throws Exception {
        HardwareBroker broker = broker();
        String before = broker.streamOpen(2000, new JSONObject()).getString("leaseId");
        Method lost = HardwareBroker.class.getDeclaredMethod("cameraLost", String.class);
        lost.setAccessible(true);
        lost.invoke(broker, "CAMERA_UNAVAILABLE");
        Thread.sleep(300);
        check(lostThreadsAlive() == 0, "M08: one loss does not keep spawning loss handlers");
        check(!broker.leases.owns(before, 2000), "M08: the loss ended the stream that existed");
        String after = broker.streamOpen(2000, new JSONObject()).getString("leaseId");
        broker.openStream(2000, after);
        Thread.sleep(300);
        check(broker.leases.owns(after, 2000) && broker.hub.isOpen(), "M08: a stream opened after the loss stays");
        broker.fanout.get(after).ring.offer(frame(10));
        eventually(() -> lastSink.delivered.size() == 46, "M08: and gets frames");
        done(broker);
    }

    static void m08HubLossEndsOnce() throws Exception {
        HardwareBroker broker = broker();
        broker.streamOpen(2000, new JSONObject().put("ttlMs", 10000));
        broker.camera.failConfigures = 20;
        refuses(HardwareError.CAMERA_UNAVAILABLE, () -> broker.attachConsumer(2000, surface(new Binder(), null)), "attach fails for good");
        broker.camera.failConfigures = 0;
        Thread.sleep(300);
        check(lostThreadsAlive() == 0, "M08: a loss found by the hub is handled once");
        String after = broker.streamOpen(2000, new JSONObject()).getString("leaseId");
        Thread.sleep(200);
        check(broker.leases.owns(after, 2000) && broker.hub.isOpen(), "M08: the camera works again afterwards");
        done(broker);
    }

    static void m09StopClearThenNewStreamSurvivesQueuedRelease() throws Exception {
        HardwareBroker broker = broker();
        broker.attachConsumer(2000, surface(new Binder(), null));
        java.util.concurrent.CountDownLatch slow = new java.util.concurrent.CountDownLatch(1);
        executor(broker, "cameraOps").submit(() -> { try { slow.await(); } catch (InterruptedException ignored) {} });
        broker.emergencyStop("user");
        broker.clearConfirmedByUser();
        String id = broker.streamOpen(2000, new JSONObject()).getString("leaseId");
        broker.openStream(2000, id);
        slow.countDown();
        settle(broker);
        check(broker.hub.isOpen() && broker.hub.readers() == 1 && broker.hub.consumerCount() == 0,
                "M09: the stop's queued release keeps the stream opened after Clear and drops only the old consumer");
        broker.fanout.get(id).ring.offer(frame(10));
        eventually(() -> lastSink.delivered.size() == 46, "M09: the new stream gets frames");
        done(broker);
    }

    static void m01StopAndClearDuringSettleStillRefused() throws Exception {
        HardwareBroker broker = broker();
        broker.camera.afterRepeat = () -> {
            FrameFanout.Subscriber sub = broker.fanout.get("L1");
            if (sub != null) sub.ring.offer(new FrameRing.Frame(1, SystemClock.elapsedRealtimeNanos(), 2, 2, FrameRing.FORMAT_JPEG, new byte[] {1}));
        };
        Field stateField = HardwareBroker.class.getDeclaredField("state");
        stateField.setAccessible(true);
        Object state = stateField.get(broker);
        // Stop and Clear as one step under the broker's lock: when the snapshot reaches its final check,
        // the global state is clear again, so only the request's own record can refuse it.
        Thread stopper = new Thread(() -> {
            try {
                Thread.sleep(150);
                synchronized (state) {
                    broker.emergencyStop("user");
                    Thread.sleep(100);
                    broker.clearConfirmedByUser();
                }
            } catch (Exception ignored) {
            }
        });
        stopper.start();
        refuses(HardwareError.ESTOP_ACTIVE, () -> broker.snapshot(2000, new JSONObject()),
                "M01: a snapshot stopped while settling is refused even after Clear");
        stopper.join();
        done(broker);
    }

    static void m10PrunedConsumerIsToldAndFreesItsSlot() throws Exception {
        HardwareBroker broker = broker();
        Messenger events = new Messenger();
        Bundle first = surface(new Binder(), events);
        broker.attachConsumer(2000, first);
        broker.attachConsumer(2000, surface(new Binder(), null));
        first.getParcelable("surface", android.view.Surface.class).valid = false;
        broker.streamOpen(2000, new JSONObject());
        eventually(() -> events.reasons.contains("CONSUMER_DIED"), "m10: a consumer whose surface became invalid is told");
        settle(broker);
        check(broker.hub.consumerCount() == 1, "m10: its output is gone");
        JSONObject again = broker.attachConsumer(2000, surface(new Binder(), null));
        check(again.getBoolean("ok"), "m10: its consumer slot is free again");
        done(broker);
    }

    static void secondOpenOfOneStreamIsRefused() throws Exception {
        HardwareBroker broker = broker();
        String id = broker.streamOpen(2000, new JSONObject()).getString("leaseId");
        broker.openStream(2000, id);
        refuses(HardwareError.RESOURCE_BUSY, () -> broker.openStream(2000, id), "one pipe per stream");
        refuses(HardwareError.LEASE_NOT_FOUND, () -> broker.openStream(2001, id), "another caller cannot open it");
        done(broker);
    }
}

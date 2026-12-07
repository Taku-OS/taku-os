// SPDX-License-Identifier: Apache-2.0
package org.agentos.hardware;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** Host checks for the hardware broker spike. Run with system/hardware/test.sh; no Android or device needed. */
public final class HardwareSpikeTest {
    private static int passed;

    public static void main(String[] args) throws Exception {
        cameraHubSharesOneDevice();
        snapshotsNeverReconfigureTheLiveSession();
        cameraLossReachesEveryConsumer();
        deadConsumerLeavesAgentStreamRunning();
        wedgedReconfigureReopensOnce();
        failedAddRollsBackOrReportsLoss();
        pendingLeaseIgnoresTtlUntilActivated();
        frameRingDropsOldest();
        frameRecordsRoundTrip();
        ch343IsCdcAcmAndVendorChipsAreNot();
        lineCodingForTwoMegabaud();
        cdcAcmClaimsWithForceAndSetsLine();
        watchdogSendsSafeStopOnMissedHeartbeat();
        heartbeatKeepsLeaseAlive();
        emergencyStopRevokesEverythingUnder100ms();
        actuatorNeedsConfirmationAndIsExclusive();
        lockedDeviceRefusesCameraAndActuators();
        thirdPartyAppsAreDeniedByDefault();
        System.out.println("hardware spike: " + passed + " checks passed");
    }

    // ---- Camera hub ----

    static final class FakeCamera implements CameraHub.Backend {
        int opens, closes, configures, repeats;
        int failConfigures;
        final List<String> log = new ArrayList<>();
        @Override public void open() { opens++; log.add("open"); }
        @Override public void configure(List<String> outputs) throws HardwareError {
            configures++;
            log.add("configure" + outputs);
            if (failConfigures > 0) { failConfigures--; throw new HardwareError(HardwareError.CAMERA_UNAVAILABLE, "configure timed out"); }
        }
        @Override public void repeat(List<String> targets) { repeats++; log.add("repeat" + targets); }
        @Override public void close() { closes++; log.add("close"); }
    }

    static void cameraHubSharesOneDevice() throws Exception {
        FakeCamera camera = new FakeCamera();
        CameraHub hub = new CameraHub(camera, reason -> {});
        hub.attach("live");
        hub.subscribe("L1");
        check(camera.opens == 1, "Live and an agent stream share one open");
        check(camera.closes == 0, "adding an agent stream never closes the Live camera");
        check(hub.targets().equals(List.of("live", CameraHub.READER)), "both targets repeat");
        hub.detach("live");
        check(camera.closes == 0 && hub.isOpen(), "ending Live keeps the agent stream open");
        check(hub.outputs().equals(List.of(CameraHub.READER)), "encoder surface removed");
        hub.unsubscribe("L1");
        check(camera.closes == 1 && !hub.isOpen(), "last consumer closes the camera");
    }

    static void snapshotsNeverReconfigureTheLiveSession() throws Exception {
        FakeCamera camera = new FakeCamera();
        CameraHub hub = new CameraHub(camera, reason -> {});
        hub.attach("live");
        int configures = camera.configures;
        for (int i = 0; i < 10; i++) {
            hub.subscribe("snap" + i);
            hub.unsubscribe("snap" + i);
        }
        check(camera.configures == configures, "snapshots only change the repeating request");
        check(camera.opens == 1 && camera.closes == 0, "snapshots never reopen the camera");
    }

    static void cameraLossReachesEveryConsumer() throws Exception {
        FakeCamera camera = new FakeCamera();
        List<String> lost = new ArrayList<>();
        CameraHub hub = new CameraHub(camera, lost::add);
        hub.attach("live");
        hub.subscribe("L1");
        hub.disconnected("CAMERA_UNAVAILABLE");
        check(!hub.isOpen() && hub.readers() == 0 && hub.consumerCount() == 0, "a lost camera forgets every output");
        check(lost.isEmpty(), "the caller reported the loss, so the hub does not echo it back");
        hub.subscribe("L2");
        check(camera.opens == 2, "a new consumer reopens after loss");
    }

    static void deadConsumerLeavesAgentStreamRunning() throws Exception {
        FakeCamera camera = new FakeCamera();
        List<String> lost = new ArrayList<>();
        CameraHub hub = new CameraHub(camera, lost::add);
        hub.attach("live");
        hub.subscribe("L1");
        int repeats = camera.repeats;
        hub.detach("live");
        check(camera.opens == 1 && camera.closes == 0, "a crashed Live process never closes the camera");
        check(hub.outputs().equals(List.of(CameraHub.READER)) && hub.targets().equals(List.of(CameraHub.READER)), "orphaned output dropped, reader keeps repeating");
        check(camera.repeats == repeats + 1 && lost.isEmpty(), "agent stream sees one request change, no loss");
        hub.detach("live");
        check(camera.configures == 2, "a second death notice is a no-op");
        expect(HardwareError.INVALID_ARGUMENT, () -> hub.attach(CameraHub.READER));
    }

    static void wedgedReconfigureReopensOnce() throws Exception {
        FakeCamera camera = new FakeCamera();
        List<String> lost = new ArrayList<>();
        CameraHub hub = new CameraHub(camera, lost::add);
        hub.attach("live");
        hub.subscribe("L1");
        camera.failConfigures = 1;
        hub.detach("live");
        check(hub.recoveries() == 1 && camera.closes == 1 && camera.opens == 2, "a wedged reconfigure reopens the device once");
        check(hub.isOpen() && hub.targets().equals(List.of(CameraHub.READER)) && lost.isEmpty(), "the agent stream comes back on the fresh session");
        hub.attach("live");
        camera.failConfigures = 2;
        expect(HardwareError.CAMERA_UNAVAILABLE, () -> hub.detach("live"));
        check(hub.recoveries() == 2, "a second failure is reported, not retried forever");
    }

    static void failedAddRollsBackOrReportsLoss() throws Exception {
        FakeCamera camera = new FakeCamera();
        List<String> lost = new ArrayList<>();
        CameraHub hub = new CameraHub(camera, lost::add);
        camera.failConfigures = 99;
        expect(HardwareError.CAMERA_UNAVAILABLE, () -> hub.attach("live"));
        check(!hub.isOpen() && camera.opens == camera.closes && hub.consumerCount() == 0, "a failed first attach leaves nothing open");
        camera.failConfigures = 0;
        hub.subscribe("L1");
        camera.failConfigures = 2;
        expect(HardwareError.CAMERA_UNAVAILABLE, () -> hub.attach("live"));
        check(hub.isOpen() && hub.targets().equals(List.of(CameraHub.READER)) && hub.readers() == 1, "the existing reader is restored without the failed consumer");
        camera.failConfigures = 99;
        expect(HardwareError.CAMERA_UNAVAILABLE, () -> hub.attach("live"));
        check(!hub.isOpen() && hub.readers() == 0 && lost.size() >= 1, "a failure that cannot be repaired closes the device and reports the loss");
        camera.failConfigures = 0;
        hub.subscribe("L2");
        hub.shutdown();
        check(!hub.isOpen() && hub.readers() == 0, "shutdown releases whatever is registered");
    }

    static void pendingLeaseIgnoresTtlUntilActivated() throws Exception {
        FakeClock clock = new FakeClock();
        Leases leases = new Leases(clock);
        Leases.Lease lease = leases.openPending(Leases.KIND_CAMERA, "camera:back", 2000, false, 1000, null);
        clock.advanceMs(5000);
        check(leases.expireOverdue().isEmpty(), "a pending lease does not expire while setup waits on hardware");
        check(leases.activate(lease.id) && leases.expiresInMs(lease.id) == 1000, "activation starts the full TTL");
        clock.advanceMs(1001);
        check(leases.expireOverdue().equals(List.of(lease.id)), "after activation the TTL applies");
        Leases.Lease revoked = leases.openPending(Leases.KIND_CAMERA, "camera:back", 2000, false, 1000, null);
        leases.emergencyStop("test");
        check(!leases.activate(revoked.id), "a pending lease revoked by a stop cannot be activated");
    }

    // ---- Frames ----

    static void frameRingDropsOldest() throws Exception {
        FrameRing ring = new FrameRing(2);
        for (int i = 1; i <= 5; i++) ring.offer(frame(i));
        check(ring.dropped() == 3, "three oldest frames dropped");
        check(ring.poll(10).sequence == 4 && ring.poll(10).sequence == 5, "consumer gets the newest frames");
        check(ring.poll(5) == null, "empty ring times out");
    }

    static void frameRecordsRoundTrip() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        FrameRing.write(out, frame(7));
        FrameRing.write(out, frame(8));
        ByteArrayInputStream in = new ByteArrayInputStream(out.toByteArray());
        FrameRing.Frame a = FrameRing.read(in);
        FrameRing.Frame b = FrameRing.read(in);
        check(a.sequence == 7 && b.sequence == 8 && a.width == 640 && Arrays.equals(a.payload, frame(7).payload), "records round-trip");
        check(FrameRing.read(in) == null, "clean end of stream");
        check(FrameRing.encode(frame(1)).length == FrameRing.HEADER_BYTES + 3, "header is fixed size");
    }

    static FrameRing.Frame frame(long sequence) {
        return new FrameRing.Frame(sequence, sequence * 33_333_333L, 640, 480, FrameRing.FORMAT_JPEG, new byte[] {1, 2, (byte) sequence});
    }

    // ---- Serial ----

    static void ch343IsCdcAcmAndVendorChipsAreNot() {
        List<Integer> cdc = List.of(Serial.CLASS_COMM, Serial.CLASS_CDC_DATA);
        check(Serial.DRIVER_CDC_ACM.equals(Serial.driverFor(0x1A86, 0x55D3, cdc)), "WCH CH343 1a86:55d3 is CDC-ACM");
        check(Serial.DRIVER_CH34X.equals(Serial.driverFor(0x1A86, 0x7523, List.of(0xFF))), "CH340 needs its vendor driver");
        check(Serial.DRIVER_FTDI.equals(Serial.driverFor(0x0403, 0x6001, List.of(0xFF))), "FTDI needs its vendor driver");
        check(Serial.driverFor(0x046D, 0xC52B, List.of(0x03)) == null, "a HID mouse is not serial");
    }

    static void lineCodingForTwoMegabaud() throws Exception {
        byte[] coding = Serial.lineCoding(2_000_000);
        check(Arrays.equals(coding, new byte[] {(byte) 0x80, (byte) 0x84, 0x1E, 0x00, 0, 0, 8}), "2 Mbaud 8N1 line coding");
        check(Serial.lineCoding(1_000_000)[2] == 0x0F, "1 Mbaud encodes");
        expect(HardwareError.INVALID_ARGUMENT, () -> Serial.lineCoding(7_000_000));
    }

    static final class FakeUsb implements Serial.UsbTransport {
        final List<String> log = new ArrayList<>();
        final ByteArrayOutputStream written = new ByteArrayOutputStream();
        boolean closed;
        @Override public boolean claimInterface(int iface, boolean force) { log.add("claim" + iface + (force ? ":force" : "")); return true; }
        @Override public int controlTransfer(int type, int request, int value, int index, byte[] data, int timeoutMs) {
            log.add(String.format("ctrl %02x %02x %d %d", type, request, value, index));
            return data == null ? 0 : data.length;
        }
        @Override public int bulkOut(byte[] data, int timeoutMs) { written.writeBytes(data); return data.length; }
        @Override public int bulkIn(byte[] buffer, int timeoutMs) { return 0; }
        @Override public void close() { closed = true; log.add("close"); }
    }

    static void cdcAcmClaimsWithForceAndSetsLine() throws Exception {
        FakeUsb usb = new FakeUsb();
        Serial.Port port = Serial.openCdcAcm(usb, 0, 1, 1_000_000);
        check(usb.log.subList(0, 2).equals(List.of("claim0:force", "claim1:force")), "claims detach the kernel cdc_acm driver");
        check(usb.log.contains("ctrl 21 20 0 0") && usb.log.contains("ctrl 21 22 3 0"), "SET_LINE_CODING then DTR|RTS");
        port.write(new byte[] {(byte) 0xFF, (byte) 0xFF});
        check(usb.written.size() == 2, "bulk write reaches the device");
    }

    // ---- Leases, watchdog, E-Stop ----

    static final class FakeClock implements Clock {
        final AtomicLong now = new AtomicLong(1_000_000_000L);
        @Override public long nanos() { return now.get(); }
        void advanceMs(long ms) { now.addAndGet(ms * 1_000_000L); }
    }

    static final String TORQUE_OFF = "FFFF FE04 0328 00D3";

    static SerialBroker broker(Leases leases, List<FakeUsb> devices) {
        AccessGate gate = new AccessGate((uid, scope) -> false, uid -> false);
        return new SerialBroker(leases, gate, (device, baud) -> {
            FakeUsb usb = new FakeUsb();
            devices.add(usb);
            return Serial.openCdcAcm(usb, 0, 1, baud);
        });
    }

    static void watchdogSendsSafeStopOnMissedHeartbeat() throws Exception {
        FakeClock clock = new FakeClock();
        Leases leases = new Leases(clock);
        List<FakeUsb> devices = new ArrayList<>();
        SerialBroker serial = broker(leases, devices);
        leases.confirm(2000, "usb:1a86:55d3:arm");
        String id = serial.open(2000, "usb:1a86:55d3:arm", 1_000_000, 1000, TORQUE_OFF);
        serial.write(2000, id, new byte[] {1, 2, 3});
        clock.advanceMs(1001);
        check(leases.expireOverdue().equals(List.of(id)), "missed heartbeat expires the lease");
        FakeUsb usb = devices.get(0);
        byte[] all = usb.written.toByteArray();
        byte[] tail = Arrays.copyOfRange(all, all.length - 8, all.length);
        check(Arrays.equals(tail, Serial.hex(TORQUE_OFF)), "safe-stop frame written last");
        check(usb.closed, "port closed after safe stop");
        expect(HardwareError.LEASE_NOT_FOUND, () -> serial.write(2000, id, new byte[] {9}));
    }

    static void heartbeatKeepsLeaseAlive() throws Exception {
        FakeClock clock = new FakeClock();
        Leases leases = new Leases(clock);
        Leases.Lease lease = leases.open(Leases.KIND_CAMERA, "camera:back", 2000, false, 1000, null);
        for (int i = 0; i < 5; i++) {
            clock.advanceMs(900);
            leases.heartbeat(lease.id);
            check(leases.expireOverdue().isEmpty(), "beating lease survives pass " + i);
        }
        clock.advanceMs(1200);
        expect(HardwareError.LEASE_EXPIRED, () -> leases.heartbeat(lease.id));
    }

    static void emergencyStopRevokesEverythingUnder100ms() throws Exception {
        Leases leases = new Leases(Clock.SYSTEM);
        List<FakeUsb> devices = new ArrayList<>();
        SerialBroker serial = broker(leases, devices);
        List<String> order = new ArrayList<>();
        for (int i = 0; i < 40; i++) leases.open(Leases.KIND_CAMERA, "camera:back", 2000, false, 5000, () -> order.add("camera"));
        for (int i = 0; i < 8; i++) {
            leases.confirm(2000, "usb:arm" + i);
            serial.open(2000, "usb:arm" + i, 1_000_000, 5000, TORQUE_OFF);
        }
        leases.open(Leases.KIND_CAMERA, "camera:back", 2000, false, 5000, () -> { throw new IllegalStateException("stuck"); });
        Leases.StopReport report = leases.emergencyStop("user pressed stop");
        check(report.elapsedNanos < 100_000_000L, "E-Stop finished in " + report.elapsedNanos / 1000 + " us");
        check(report.revoked.size() == 48 && report.failed.size() == 1, "every lease revoked, a failing safe stop does not block others");
        check(leases.size() == 0, "no lease survives");
        check(devices.stream().allMatch(usb -> usb.closed), "every port got its safe stop and closed");
        check(order.size() == 40, "camera leases released after actuators");
        expect(HardwareError.ESTOP_ACTIVE, () -> leases.open(Leases.KIND_CAMERA, "camera:back", 2000, false, 1000, null));
        leases.clearEmergencyStop();
        expect(HardwareError.CONFIRMATION_REQUIRED, () -> serial.open(2000, "usb:arm0", 1_000_000, 1000, TORQUE_OFF));
    }

    static void actuatorNeedsConfirmationAndIsExclusive() throws Exception {
        Leases leases = new Leases(new FakeClock());
        SerialBroker serial = broker(leases, new ArrayList<>());
        expect(HardwareError.CONFIRMATION_REQUIRED, () -> serial.open(2000, "usb:arm", 1_000_000, 1000, TORQUE_OFF));
        leases.confirm(2000, "usb:arm");
        serial.open(2000, "usb:arm", 1_000_000, 1000, TORQUE_OFF);
        expect(HardwareError.RESOURCE_BUSY, () -> serial.open(2000, "usb:arm", 1_000_000, 1000, TORQUE_OFF));
        expect(HardwareError.INVALID_ARGUMENT, () -> serial.open(2000, "usb:arm2", 1_000_000, 1000, "F"));
    }

    static void lockedDeviceRefusesCameraAndActuators() throws Exception {
        Leases leases = new Leases(new FakeClock());
        List<String> stopped = new ArrayList<>();
        leases.open(Leases.KIND_CAMERA, "camera:back", 2000, false, 1000, () -> stopped.add("camera"));
        leases.confirm(2000, "usb:arm");
        leases.open(Leases.KIND_SERIAL, "usb:arm", 2000, true, 1000, () -> stopped.add("arm"));
        check(leases.setLocked(true).size() == 1 && stopped.equals(List.of("camera")), "locking revokes camera leases only");
        expect(HardwareError.DEVICE_LOCKED, () -> leases.open(Leases.KIND_CAMERA, "camera:back", 2000, false, 1000, null));
        leases.confirm(2000, "usb:arm2");
        expect(HardwareError.DEVICE_LOCKED, () -> leases.open(Leases.KIND_SERIAL, "usb:arm2", 2000, true, 1000, null));
        leases.setLocked(false);
        leases.open(Leases.KIND_CAMERA, "camera:back", 2000, false, 1000, null);
    }

    static void thirdPartyAppsAreDeniedByDefault() throws Exception {
        AccessGate deny = new AccessGate((uid, scope) -> false, uid -> uid == 10050);
        deny.require(0, AccessGate.SCOPE_CAMERA_READ);
        deny.require(1000, AccessGate.SCOPE_PERIPHERAL_IO);
        deny.require(2000, AccessGate.SCOPE_SENSOR_READ);
        deny.require(10050, AccessGate.SCOPE_PERIPHERAL_IO);
        expect(HardwareError.PERMISSION_DENIED, () -> deny.require(10123, AccessGate.SCOPE_CAMERA_READ));
        AccessGate broken = new AccessGate((uid, scope) -> { throw new IllegalStateException("provider down"); }, uid -> false);
        expect(HardwareError.PERMISSION_DENIED, () -> broken.require(10123, AccessGate.SCOPE_PERIPHERAL_IO));
        AccessGate granted = new AccessGate((uid, scope) -> AccessGate.SCOPE_SENSOR_READ.equals(scope), uid -> false);
        granted.require(10123, AccessGate.SCOPE_SENSOR_READ);
        expect(HardwareError.PERMISSION_DENIED, () -> granted.require(10123, AccessGate.SCOPE_PERIPHERAL_IO));
        Leases leases = new Leases(new FakeClock());
        SerialBroker serial = new SerialBroker(leases, deny, (device, baud) -> { throw new AssertionError("must not open"); });
        expect(HardwareError.PERMISSION_DENIED, () -> serial.open(10123, "usb:arm", 1_000_000, 1000, TORQUE_OFF));
    }

    // ---- harness ----

    interface Body { void run() throws Exception; }

    static void expect(String code, Body body) {
        try {
            body.run();
        } catch (HardwareError error) {
            check(code.equals(error.code), "expected " + code + ", got " + error.code);
            return;
        } catch (Exception other) {
            throw new AssertionError("expected " + code + ", got " + other, other);
        }
        throw new AssertionError("expected " + code + ", nothing thrown");
    }

    static void check(boolean condition, String what) {
        if (!condition) throw new AssertionError(what);
        passed++;
    }
}

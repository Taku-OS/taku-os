// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

public final class TryOnModeGateTest {
    private static int checks;
    public static void main(String[] args) {
        StartAdmission nativeRun = new StartAdmission(); TryOnModeGate gate = new TryOnModeGate();
        long first = gate.reserveNative(nativeRun, false);
        check(first > 0, "native reserve stays available without a meeting");
        check(gate.reserveMeetingCamera(nativeRun) == 0, "meeting cannot open over an admitted native camera");
        nativeRun.cancel(first);
        check(gate.reserveMeetingCamera(nativeRun) == 0, "cancel acknowledgement does not mean CameraDevice is closed");
        nativeRun.release(first);
        long meeting = gate.reserveMeetingCamera(nativeRun);
        check(meeting > 0 && gate.meetingCameraBusy(), "meeting reserves before camera open is queued");
        check(gate.reserveNative(nativeRun, false) == 0, "native cannot steal a pending meeting camera");
        check(gate.reserveMeetingCamera(nativeRun) == 0, "a second meeting camera cannot replace the first");
        gate.meetingCameraClosed(meeting + 1);
        check(gate.reserveNative(nativeRun, false) == 0, "late wrong-owner closure cannot unlock the current camera");
        gate.meetingCameraClosed(meeting);
        check(!gate.meetingCameraBusy(), "actual matching camera closure releases its admission");
        check(gate.reserveNative(nativeRun, true) == 0, "Zoom handoff stays exclusive while original meeting transport is active");
        long next = gate.reserveNative(nativeRun, false);
        check(next > first && nativeRun.accepted(next), "native admission resumes after meeting cleanup");
        gate.meetingCameraClosed(meeting);
        check(nativeRun.accepted(next), "old meeting callbacks cannot affect a new native generation");
        System.out.println("TryOnModeGateTest: " + checks + " cross-mode camera/handoff/late-callback assertions passed");
    }
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
}

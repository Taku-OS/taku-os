// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

/** Shared admission only; camera/RTC readiness remains with each original owner. */
final class TryOnModeGate {
    private long sequence, meetingCamera;
    synchronized long reserveNative(StartAdmission nativeAdmission, boolean meetingRunning) {
        return meetingCamera != 0 || meetingRunning ? 0 : nativeAdmission.reserve();
    }
    synchronized long reserveMeetingCamera(StartAdmission nativeAdmission) {
        if (meetingCamera != 0 || nativeAdmission.busy()) return 0;
        meetingCamera = ++sequence;
        return meetingCamera;
    }
    synchronized void meetingCameraClosed(long owner) {
        if (owner != 0 && owner == meetingCamera) meetingCamera = 0;
    }
    synchronized boolean meetingCameraBusy() { return meetingCamera != 0; }
}

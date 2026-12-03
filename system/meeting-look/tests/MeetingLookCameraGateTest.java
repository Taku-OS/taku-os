// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

public final class MeetingLookCameraGateTest {
    private static int checks;
    public static void main(String[] args) {
        MeetingLookCameraGate gate = new MeetingLookCameraGate();
        long first = gate.begin(100);
        check(!gate.admit(first, 101, true, true), "an existing camera flag without this opening callback never starts a model");
        check(!gate.admit(first, 101, true, false), "no actual camera never starts a model");
        check(gate.ready(first, 102), "actual ready callback belongs to current opening");
        check(!gate.admit(first, 103, true, false), "ready callback alone cannot bypass Camera2 ownership");
        check(!gate.admit(first, 103, false, true), "hidden page cannot use a ready callback");
        check(gate.admit(first, 104, true, true), "current visible open camera admits one model request");
        check(!gate.admit(first, 105, true, true), "camera readiness never duplicates a model request");
        long late = gate.begin(200); gate.close();
        check(!gate.ready(late, 201), "cancel drops late camera readiness");
        check(!gate.admit(late, 202, true, true), "cancelled camera cannot submit after reopening the page");
        long fresh = gate.begin(300);
        check(!gate.ready(first, 301) && !gate.ready(late, 301), "old camera callbacks cannot ready a new request");
        check(gate.ready(fresh, 302) && gate.admit(fresh, 303, true, true), "new request has an independent camera lease");
        long timeout = gate.begin(400);
        check(!gate.ready(timeout, 8_401), "camera readiness is bounded to eight seconds");
        check(!gate.admit(timeout, 8_402, true, true), "late camera cannot start after opening timeout");
        long expiredReady = gate.begin(500); check(gate.ready(expiredReady, 501), "early actual readiness accepted");
        check(!gate.admit(expiredReady, 8_501, true, true), "delayed queued submit also respects the opening deadline");
        System.out.println("Meeting look camera startup: " + checks + " checks passed");
    }
    private static void check(boolean value, String label) { checks++; if (!value) throw new AssertionError(label); }
}

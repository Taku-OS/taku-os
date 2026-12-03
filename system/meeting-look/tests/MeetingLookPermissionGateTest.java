// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

public final class MeetingLookPermissionGateTest {
    private static int checks;
    public static void main(String[] args) {
        MeetingLookPermissionGate gate = new MeetingLookPermissionGate();
        MeetingLookPermissionGate.Intent voice = gate.begin(MeetingLookPermissionGate.Action.VOICE, "existing draft");
        check(gate.waiting() && gate.voiceWaiting(), "the visible microphone action owns a permission intent");
        check(gate.takeResolved(true, false, true) == null, "pause cannot consume or start permission intent");
        check(gate.resolve(voice.requestCode, true), "the actual result is recorded before resume");
        check(gate.takeResolved(true, false, true) == null, "grant while paused cannot start voice");
        check(gate.takeResolved(false, true, true) == null, "hidden page cannot use a grant");
        check(gate.takeResolved(true, true, false) == null, "locked page cannot use a grant");
        MeetingLookPermissionGate.Intent resumed = gate.takeResolved(true, true, true);
        check(resumed == voice && resumed.granted(), "only resumed visible unlocked page consumes that action");
        check("existing draft".equals(resumed.draft), "draft survives permission dialog");
        check(!gate.waiting() && gate.takeResolved(true, true, true) == null, "a grant is one shot");
        check(!gate.resolve(voice.requestCode, true), "duplicate callback cannot restart voice");
        MeetingLookPermissionGate.Intent camera = gate.begin(MeetingLookPermissionGate.Action.PREVIEW, "A navy suit");
        check(camera.requestCode != voice.requestCode, "new permission action has a distinct request code");
        check(!gate.voiceWaiting() && "preview".equals(gate.actionName()), "preview and microphone actions remain distinct");
        check(!gate.resolve(voice.requestCode, true), "obsolete microphone result cannot authorize a preview");
        check(gate.resolve(camera.requestCode, false), "denial is represented without an action start");
        resumed = gate.takeResolved(true, true, true);
        check(resumed != null && !resumed.granted() && "A navy suit".equals(resumed.draft), "denial retains the exact message for explicit retry");
        MeetingLookPermissionGate.Intent cancelled = gate.begin(MeetingLookPermissionGate.Action.PREVIEW, "Keep my request");
        check(gate.cancel() == cancelled && !gate.waiting(), "Home stop cancels the pending authorization");
        check(!gate.resolve(cancelled.requestCode, true), "grant after Home cannot resurrect preview");
        voice = gate.begin(MeetingLookPermissionGate.Action.VOICE, ""); gate.cancel();
        check(!gate.resolve(voice.requestCode, true), "lock or cancel makes late microphone grant inert");
        MeetingLookPermissionGate.Intent fresh = gate.begin(MeetingLookPermissionGate.Action.VOICE, "new context");
        check(!gate.resolve(voice.requestCode, true), "new meeting never receives an old permission result");
        check(gate.resolve(fresh.requestCode, true) && gate.takeResolved(true, true, true) == fresh, "fresh explicit retry has its own one-shot action");
        System.out.println("Meeting look permission gate: " + checks + " checks passed; no media");
    }
    private static void check(boolean value, String label) { checks++; if (!value) throw new AssertionError(label); }
}

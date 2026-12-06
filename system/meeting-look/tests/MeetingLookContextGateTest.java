// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

public final class MeetingLookContextGateTest {
    static int checks;
    static void check(boolean condition, String why) { checks++; if (!condition) throw new AssertionError(why); }
    public static void main(String[] args) {
        MeetingLookContextGate gate = new MeetingLookContextGate(); Object first = new Object(), second = new Object();
        check(!gate.pending(), "no meeting dialog before a real look confirmation");
        long request = gate.begin(first, 10);
        check(gate.pending() && gate.current(request, first, 10, true), "same approved visible generation may supply its real meeting");
        check(!gate.current(request, second, 10, true), "replaced approved selection cannot inherit dialog");
        check(!gate.current(request, first, 11, true), "new generated look needs new confirmation");
        check(!gate.current(request, first, 10, false), "ended or background preview cannot navigate");
        check(!gate.consume(request, first, 10, false) && gate.pending(), "failed readiness cannot consume or authorize meeting navigation");
        check(!gate.consume(request, second, 10, true), "selection identity is authoritative");
        check(gate.consume(request, first, 10, true) && !gate.pending(), "one valid action consumes only its context");
        check(!gate.consume(request, first, 10, true), "repeated callback cannot navigate twice");
        request = gate.begin(first, 10); check(gate.cancel() && !gate.pending(), "return-to-try-on clears metadata without applying a meeting");
        check(!gate.consume(request, first, 10, true), "late positive callback after cancel is inert");
        check(!gate.cancel(), "idempotent dismissal stays idle");
        long previous = gate.begin(first, 10), latest = gate.begin(first, 10);
        check(!gate.consume(previous, first, 10, true), "older dialog cannot authorize a reopened dialog for the same frame");
        check(gate.consume(latest, first, 10, true), "new explicit confirmation remains available");
        try { gate.begin(null, 10); throw new AssertionError("null approval accepted"); } catch (IllegalArgumentException expected) { checks++; }
        try { gate.begin(first, 0); throw new AssertionError("missing generation accepted"); } catch (IllegalArgumentException expected) { checks++; }
        System.out.println("Meeting context gate: " + checks + " checks passed; no media/network/navigation");
    }
}

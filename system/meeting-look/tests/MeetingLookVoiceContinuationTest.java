// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

public final class MeetingLookVoiceContinuationTest {
    private static int checks;

    public static void main(String[] args) {
        MeetingLookVoiceContinuation voice = new MeetingLookVoiceContinuation();
        rejected(() -> voice.acceptFinal("Late callback"), IllegalStateException.class, "no final is admitted before a real session");
        voice.begin();
        check(voice.finalText().isEmpty(), "new utterance has no retained final");
        check("A partial guess".equals(voice.textForDisplay("A partial guess")) && voice.finalText().isEmpty(),
                "partial text only displays and never enters final storage");
        voice.requestContinuation(); voice.requestContinuation();
        check(voice.acceptFinal("A navy jacket") == MeetingLookVoiceContinuation.Outcome.NEXT_SEGMENT
                && "A navy jacket".equals(voice.finalText()), "repeated Keep talking requests advance only one segment with the actual final");
        rejected(() -> voice.acceptFinal("Duplicate old final"), IllegalStateException.class,
                "duplicate final cannot submit while the next provider has not started");
        voice.beginNextSegment();
        check("A navy jacket with a shirt".equals(voice.textForDisplay("with a shirt"))
                && "A navy jacket".equals(voice.finalText()), "next partial joins the final prefix for display without mutating it");
        check(voice.acceptFinal("with a white shirt") == MeetingLookVoiceContinuation.Outcome.SUBMIT
                && "A navy jacket with a white shirt".equals(voice.finalText()), "submission contains only the two actual finals");
        rejected(() -> voice.acceptFinal("Duplicate completion"), IllegalStateException.class, "submitted utterance cannot submit twice");
        check("A navy jacket with a white shirt".equals(voice.textForDisplay("Late partial")), "terminal partial cannot alter the submitted display");
        voice.begin(); voice.requestContinuation(); voice.acceptFinal("Canceled prefix"); voice.beginNextSegment(); voice.clear();
        check(voice.finalText().isEmpty() && voice.textForDisplay("Late partial").isEmpty(), "cancel clears prefix, continuation and late display");
        rejected(() -> voice.acceptFinal("Late after cancel"), IllegalStateException.class, "cancel rejects a late actual final");
        voice.begin();
        check(voice.acceptFinal("x".repeat(1000)) == MeetingLookVoiceContinuation.Outcome.SUBMIT,
                "a request exactly at the existing 1000-character boundary may submit");
        voice.begin(); voice.requestContinuation(); voice.acceptFinal("x".repeat(999)); voice.beginNextSegment();
        check(voice.acceptFinal("y") == MeetingLookVoiceContinuation.Outcome.TOO_LONG && voice.finalText().length() == 1001
                && voice.finalText().endsWith(" y"), "joined separator counts toward the limit and overflow remains an editable real-final draft");
        rejected(voice::requestContinuation, IllegalStateException.class, "overflow cannot silently resume or auto-submit");
        voice.begin();
        rejected(() -> voice.acceptFinal(null), IllegalArgumentException.class, "null final is rejected");
        rejected(() -> voice.acceptFinal("  \u2003 "), IllegalArgumentException.class, "blank final is rejected");
        rejected(() -> voice.acceptFinal("Hidden\u0000control"), IllegalArgumentException.class, "control characters are rejected");
        check(voice.finalText().isEmpty() && voice.acceptFinal("  深蓝色西装  ") == MeetingLookVoiceContinuation.Outcome.SUBMIT
                && "深蓝色西装".equals(voice.finalText()), "rejected input never poisons a later actual final and normal Unicode is retained");
        System.out.println("Meeting look voice continuation: " + checks + " checks passed");
    }

    private static void rejected(Runnable action, Class<? extends RuntimeException> expected, String label) {
        try { action.run(); throw new AssertionError(label); }
        catch (RuntimeException failure) { check(expected.isInstance(failure), label); }
    }

    private static void check(boolean value, String label) {
        checks++; if (!value) throw new AssertionError(label);
    }
}

// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

/** Joins only real ASR final results; partial hypotheses never become a request. */
final class MeetingLookVoiceContinuation {
    enum Outcome { NEXT_SEGMENT, SUBMIT, TOO_LONG }

    private static final int MAX_REQUEST_LENGTH = 1000;
    private String finals = "";
    private boolean active, awaitingFinal, continueRequested;

    /** Starts a new utterance and its first recognition segment. */
    void begin() {
        clear(); active = awaitingFinal = true;
    }

    /** Repeated presses apply once to the current segment, including while finalizing. */
    void requestContinuation() {
        requireCurrentSegment(); continueRequested = true;
    }

    /**
     * Call only from an actual final-result callback. Consumes this segment before
     * returning, so duplicate callbacks cannot submit the accumulated request.
     * An overlong result is retained for explicit text editing, never submitted.
     */
    Outcome acceptFinal(String actualFinal) {
        requireCurrentSegment();
        String value = validated(actualFinal);
        finals = joined(finals, value);
        boolean next = continueRequested;
        awaitingFinal = continueRequested = false;
        if (finals.length() > MAX_REQUEST_LENGTH) {
            active = false; return Outcome.TOO_LONG;
        }
        if (next) return Outcome.NEXT_SEGMENT;
        active = false; return Outcome.SUBMIT;
    }

    /** Start the next real provider only after NEXT_SEGMENT, with a fresh callback epoch. */
    void beginNextSegment() {
        if (!active || awaitingFinal) throw new IllegalStateException("No next recognition segment is pending");
        awaitingFinal = true;
    }

    /** Current partial text is transient and is never written into finals. */
    String textForDisplay(String currentPartial) {
        if (!active || !awaitingFinal || currentPartial == null || currentPartial.isBlank()) return finals;
        return joined(finals, validated(currentPartial));
    }

    String finalText() { return finals; }

    /** Cancelling also invalidates any result that arrives before a new begin(). */
    void clear() {
        finals = ""; active = awaitingFinal = continueRequested = false;
    }

    private void requireCurrentSegment() {
        if (!active || !awaitingFinal) throw new IllegalStateException("No recognition segment is awaiting a final result");
    }

    private static String validated(String text) {
        if (text == null || text.isBlank()) throw new IllegalArgumentException("Recognition text is empty");
        for (int offset = 0; offset < text.length();) {
            int point = text.codePointAt(offset); offset += Character.charCount(point);
            if (Character.isISOControl(point)) throw new IllegalArgumentException("Recognition text contains a control character");
        }
        return text.strip();
    }

    private static String joined(String prefix, String segment) {
        return prefix.isEmpty() ? segment : prefix + " " + segment;
    }
}

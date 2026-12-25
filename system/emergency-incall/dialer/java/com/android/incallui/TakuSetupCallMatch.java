// SPDX-License-Identifier: Apache-2.0
package com.android.incallui;

/**
 * Binds one verified TeleService announcement to the emergency call it placed. Plain Java so the
 * host tests run it as is. Used on the main thread only (receiver and pre-draw callbacks).
 */
final class TakuSetupCallMatch {
    /** TeleService announces right after Telecom accepted the call. */
    static final long WINDOW_MS = 30_000;

    private String mDigits;
    private long mAnnouncedAt;
    private String mCallId;

    /** A new verified announcement replaces any earlier one and its call. */
    void announce(String digits, long now) {
        String clean = digitsOf(digits);
        if (clean.isEmpty()) return;
        mDigits = clean;
        mAnnouncedAt = now;
        mCallId = null;
    }

    /** Whether anything could match. Lets ordinary calls skip every other check. */
    boolean pending() {
        return mDigits != null || mCallId != null;
    }

    /**
     * The bound call matches for its whole life. Otherwise bind the first emergency call to the
     * announced number seen within the window; {@code setupIncomplete} is only asked then.
     */
    boolean matches(String callId, boolean emergency, String number, long now,
            java.util.function.BooleanSupplier setupIncomplete) {
        if (callId == null) return false;
        if (mCallId != null) return mCallId.equals(callId);
        if (mDigits == null || !emergency || now < mAnnouncedAt || now - mAnnouncedAt > WINDOW_MS
                || !mDigits.equals(digitsOf(number)) || !setupIncomplete.getAsBoolean()) {
            return false;
        }
        mCallId = callId;
        mDigits = null;
        return true;
    }

    static String digitsOf(String number) {
        if (number == null) return "";
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < number.length(); i++) {
            char c = number.charAt(i);
            if ((c >= '0' && c <= '9') || c == '*' || c == '#' || c == '+') digits.append(c);
        }
        return digits.toString();
    }
}

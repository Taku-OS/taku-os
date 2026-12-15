// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.data;

/** What one provider accepts as a key. The GUI and the Agent credential pipe both store through this check. */
public final class KeyRules {
    private static final int MIN_KEY_LENGTH = 8;
    public final int maxLength;
    private final String characters, formatError;

    public KeyRules(int maxLength, String characters, String formatError) {
        this.maxLength = maxLength; this.characters = characters; this.formatError = formatError;
    }

    /** The trimmed key to store, or IllegalArgumentException for a wrong length or character. */
    public String validate(String value) {
        String key = value == null ? "" : value.trim();
        if (key.length() < MIN_KEY_LENGTH || key.length() > maxLength || !key.matches(characters))
            throw new IllegalArgumentException(formatError);
        return key;
    }
}

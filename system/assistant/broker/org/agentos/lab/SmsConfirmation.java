package org.agentos.lab;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Shared validation and exact recipient/body binding for UI-minted, single-use SMS approvals. */
public final class SmsConfirmation {
    public static String body(Object value) {
        if (!(value instanceof String text) || text.length() > 1000)
            throw new IllegalArgumentException("INVALID_SMS_BODY");
        // Validate before trimming: even a leading/trailing NUL must fail closed.
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == 0 || Character.getType(c) == Character.FORMAT
                    || Character.isHighSurrogate(c) && (i + 1 == text.length() || !Character.isLowSurrogate(text.charAt(++i)))
                    || Character.isLowSurrogate(c)) throw new IllegalArgumentException("INVALID_SMS_BODY");
        }
        text = text.replaceAll("^[\\s\\p{Z}]+|[\\s\\p{Z}]+$", "");
        if (text.isEmpty()) throw new IllegalArgumentException("INVALID_SMS_BODY");
        return text;
    }

    /** Captions may be omitted/empty; unlike SMS text, all control/format characters are rejected. */
    public static String mmsBody(Object value) {
        if (value == null) return "";
        if (!(value instanceof String text) || text.length() > 1000
                || text.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT))
            throw new IllegalArgumentException("INVALID_SMS_BODY");
        return text.isEmpty() ? "" : body(text);
    }

    public static String address(Object value) {
        if (!(value instanceof String text) || text.length() > 128 || !text.matches("[+0-9\\s\\p{Z}().-]+")
                || text.trim().startsWith("-")) throw new IllegalArgumentException("INVALID_SMS_ADDRESS");
        String address = text.replaceAll("[\\s\\p{Z}().-]+", "");
        if (!address.matches("\\+?[0-9]{1,32}")) throw new IllegalArgumentException("INVALID_SMS_ADDRESS");
        return address;
    }

    /** Canonical values only: changing even one character invalidates the confirmation. */
    public static String decision(String address, String body) {
        if (!address(address).equals(address) || !body(body).equals(body))
            throw new IllegalArgumentException("SMS_CONFIRMATION_REQUIRED");
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((address + "\0" + body).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder("sms:send:");
            for (byte b : digest) hex.append(Character.forDigit((b >>> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private SmsConfirmation() {}
}

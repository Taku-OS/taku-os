package org.agentos.assistant;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.agentos.lab.SmsConfirmation;
import org.json.JSONObject;

/**
 * In-memory, one-time confirmation vouchers minted exclusively inside {@code org.agentos.assistant}
 * ({@code taku_system_app}) when the user interacts with a trusted UI confirmation surface
 * ({@link AgentGatewayProvider}, {@link BackgroundScreenTasks}, or {@link ConversationQuestionCardsService}).
 *
 * <p>{@code taku_broker} verifies and atomically consumes a voucher over the SELinux-protected
 * {@code taku-account-token} socket ({@code neverallow}-blocked for both {@code taku_agent_worker}
 * and {@code shell}) before executing a confirmed {@code taku_service} call.
 */
public final class UiConfirmationVouchers {
    private static final long TTL_NANOS = TimeUnit.SECONDS.toNanos(60);
    private static final int MAX_LIVE = 64;
    private static final SecureRandom RNG = new SecureRandom();
    private static final LinkedHashMap<String, Entry> LIVE_UI = new LinkedHashMap<>();
    private static final LinkedHashMap<String, Entry> LIVE_OPEN_ACCESS = new LinkedHashMap<>();

    private static LinkedHashMap<String, Entry> bucketFor(String threadId) {
        return "open-access".equals(threadId) ? LIVE_OPEN_ACCESS : LIVE_UI;
    }

    private static final class Entry {
        final String threadId;
        final String turnId;
        final String decision;
        final byte[] tokenUtf8;
        final long expiresAtNanos;

        Entry(String threadId, String turnId, String decision, byte[] tokenUtf8, long expiresAtNanos) {
            this.threadId = threadId;
            this.turnId = turnId;
            this.decision = decision;
            this.tokenUtf8 = tokenUtf8;
            this.expiresAtNanos = expiresAtNanos;
        }
    }

    private UiConfirmationVouchers() {}

    /** Called only by trusted UI action handlers using the broker's frozen pending-card arguments. */
    public static String smsDecision(JSONObject params) {
        String tool = params.optString("tool");
        if (!(tool.equals("sms") || tool.endsWith(".sms") || tool.endsWith("/sms") || tool.endsWith("__sms"))) return null;
        JSONObject args = params.optJSONObject("arguments");
        if (args == null || !"send".equals(args.optString("action"))) return null;
        if (!(args.opt("address") instanceof String address) || !(args.opt("body") instanceof String body)
                || args.has("contactId") || args.has("threadId")) throw new IllegalArgumentException("SMS_CONFIRMATION_REQUIRED");
        return SmsConfirmation.decision(address, body);
    }

    public static synchronized String issue(String key, String threadId, String turnId, String decision) {
        if (key == null || key.isBlank() || decision == null || decision.isBlank()) {
            throw new IllegalArgumentException("key and decision required");
        }
        long now = System.nanoTime();
        LinkedHashMap<String, Entry> bucket = bucketFor(threadId);
        pruneExpired(bucket, now);
        byte[] raw = new byte[32];
        RNG.nextBytes(raw);
        String token = toHex(raw);
        while (bucket.size() >= MAX_LIVE) {
            Iterator<String> oldest = bucket.keySet().iterator();
            if (!oldest.hasNext()) break;
            oldest.next();
            oldest.remove();
        }
        bucket.put(key, new Entry(
                threadId == null ? "" : threadId,
                turnId == null ? "" : turnId,
                decision,
                token.getBytes(StandardCharsets.UTF_8),
                now + TTL_NANOS));
        return token;
    }

    public static synchronized boolean consume(
            String key, String threadId, String turnId, String decision, String voucher) {
        long now = System.nanoTime();
        LinkedHashMap<String, Entry> bucket = bucketFor(threadId);
        pruneExpired(bucket, now);
        if (key == null || key.isEmpty() || decision == null || decision.isEmpty()
                || voucher == null || voucher.isEmpty()) {
            return false;
        }
        Entry entry = bucket.get(key);
        if (entry == null) return false;
        String t = threadId == null ? "" : threadId;
        String turn = turnId == null ? "" : turnId;
        if (!entry.threadId.equals(t) || !entry.turnId.equals(turn) || !entry.decision.equals(decision)) {
            return false;
        }
        byte[] supplied = voucher.getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(entry.tokenUtf8, supplied)) {
            return false;
        }
        bucket.remove(key);
        return true;
    }

    private static void pruneExpired(LinkedHashMap<String, Entry> bucket, long now) {
        Iterator<Map.Entry<String, Entry>> it = bucket.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue().expiresAtNanos <= now) it.remove();
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >>> 4) & 15, 16))
                    .append(Character.forDigit(b & 15, 16));
        }
        return sb.toString();
    }
}

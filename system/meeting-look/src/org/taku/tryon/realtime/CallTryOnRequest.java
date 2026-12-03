// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** One-shot, short-lived in-process handoff; Intent contains only an opaque request ID. */
final class CallTryOnRequest {
    static final String MODE_ZOOM_OUTFIT_PREJOIN = "zoom_outfit_prejoin";
    private static final long TTL_MS = 15_000L;
    private static final int MAX_PENDING = 2;
    private static final Map<String, CallTryOnRequest> PENDING = new LinkedHashMap<>();
    enum Receipt { PENDING, CONSUMED, EXPIRED, DISCARDED, UNKNOWN }
    private static final int MAX_RECEIPTS = 32;
    // Opaque IDs and disposition only. No prompt, reference, pixels or model state.
    private static final Map<String, Receipt> RECEIPTS = new LinkedHashMap<>();
    final String prompt, reference;
    final boolean zoomCharacter, zoomOutfitPrejoin;
    final String environment;
    private final long expiresAt;

    private CallTryOnRequest(String prompt, String reference, long now, boolean zoomCharacter,
            boolean zoomOutfitPrejoin, String environment) {
        validate(prompt, reference);
        if (zoomCharacter && zoomOutfitPrejoin) throw new IllegalArgumentException("invalid_call_mode");
        if (zoomCharacter && !"global".equals(environment))
            throw new IllegalArgumentException("invalid_realtime_configuration");
        if (zoomCharacter && reference == null) throw new IllegalArgumentException("invalid_reference");
        this.zoomCharacter = zoomCharacter; this.zoomOutfitPrejoin = zoomOutfitPrejoin;
        this.environment = environment;
        this.prompt = prompt; this.reference = reference; expiresAt = now + TTL_MS;
    }
    /** Shared input contract; validation neither selects a provider nor starts a request. */
    static void validate(String prompt, String reference) {
        if (prompt == null || prompt.isBlank() || prompt.length() > 2000 || prompt.indexOf('\u0000') >= 0)
            throw new IllegalArgumentException("invalid_prompt");
        if (reference != null && (reference.length() > 500 * 1024 ||
                !reference.matches("data:image/jpeg;base64,[A-Za-z0-9+/=]+")))
            throw new IllegalArgumentException("invalid_reference");
    }
    static synchronized String put(String prompt, String reference, long now) {
        return put(prompt, reference, now, false, false, null);
    }
    static synchronized String putZoomCharacter(String prompt, String reference, String environment, long now) {
        return put(prompt, reference, now, true, false, environment);
    }
    /** A raw outfit description. The service binds the clothing-only preset before opening media. */
    static synchronized String putZoomOutfitPrejoin(String description, String reference, long now) {
        return put(description, reference, now, false, true, null);
    }
    private static String put(String prompt, String reference, long now, boolean zoomCharacter,
            boolean zoomOutfitPrejoin, String environment) {
        expire(now);
        if (PENDING.size() >= MAX_PENDING) throw new IllegalStateException("request_busy");
        String id = UUID.randomUUID().toString();
        PENDING.put(id, new CallTryOnRequest(prompt, reference, now, zoomCharacter, zoomOutfitPrejoin, environment));
        remember(id, Receipt.PENDING);
        return id;
    }
    static synchronized CallTryOnRequest take(String id, long now) {
        expire(now);
        CallTryOnRequest request = id == null ? null : PENDING.remove(id);
        if (request != null) remember(id, Receipt.CONSUMED);
        return request;
    }
    /** Reads this exact start capability's disposition; unrelated service snapshots cannot acknowledge it. */
    static synchronized Receipt receipt(String id, long now) {
        expire(now);
        if (PENDING.containsKey(id)) return Receipt.PENDING;
        return id == null ? Receipt.UNKNOWN : RECEIPTS.getOrDefault(id, Receipt.UNKNOWN);
    }
    static synchronized void discard(String id) {
        if (id != null && PENDING.remove(id) != null) remember(id, Receipt.DISCARDED);
    }
    private static void remember(String id, Receipt receipt) {
        RECEIPTS.remove(id); RECEIPTS.put(id, receipt);
        while (RECEIPTS.size() > MAX_RECEIPTS) RECEIPTS.remove(RECEIPTS.keySet().iterator().next());
    }
    private static void expire(long now) {
        Iterator<Map.Entry<String, CallTryOnRequest>> iterator = PENDING.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, CallTryOnRequest> entry = iterator.next();
            if (entry.getValue().expiresAt <= now) { remember(entry.getKey(), Receipt.EXPIRED); iterator.remove(); }
        }
    }
}
